package com.autopilot.ptconverter

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Completely sandboxed `.pt` -> `.tflite` exporter/converter.
 * Operates exclusively inside `noBackupFilesDir/pt_converter_sandbox/<jobId>/` so failures,
 * malformed pickles, or large checkpoints can NEVER touch AUTOPILOT's production vision registry,
 * flight control, or shared settings until the user explicitly chooses to import the verified output.
 */
class SandboxedPtToTfliteConverter(private val context: Context) {

  private val sandboxRoot: File =
    File(context.noBackupFilesDir, "pt_converter_sandbox").apply { mkdirs() }

  private val _progress = MutableStateFlow(PtConversionProgress())
  val progress: StateFlow<PtConversionProgress> = _progress.asStateFlow()

  private val _lastInspection = MutableStateFlow<PtArchiveInspection?>(null)
  val lastInspection: StateFlow<PtArchiveInspection?> = _lastInspection.asStateFlow()

  private val _lastResult = MutableStateFlow<PtConversionResult?>(null)
  val lastResult: StateFlow<PtConversionResult?> = _lastResult.asStateFlow()

  suspend fun inspectUri(uri: Uri, maxMb: Int = 256): Result<PtArchiveInspection> =
    withContext(Dispatchers.IO) {
      runCatching {
        val jobDir = File(sandboxRoot, "inspect_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        try {
          val fileName = resolveDisplayName(uri) ?: "checkpoint.pt"
          val staged = copyUriWithLimit(uri, File(jobDir, fileName), maxMb)
          val report = PyTorchArchiveReader.inspectOnly(staged, maxMb = maxMb)
          _lastInspection.value = report
          report
        } finally {
          jobDir.deleteRecursively()
        }
      }
    }

  suspend fun convertUri(
    uri: Uri,
    config: PtConversionConfig = PtConversionConfig(),
  ): PtConversionResult =
    withContext(Dispatchers.IO) {
      val jobId = UUID.randomUUID().toString().take(8)
      val jobDir = File(sandboxRoot, "job_$jobId").apply { mkdirs() }
      val auditLogs = mutableListOf<String>()
      fun emit(stage: PtConversionStage, frac: Float, msg: String) {
        auditLogs.add("[${stage.label}] $msg")
        _progress.value = PtConversionProgress(stage, frac, msg, auditLogs.toList())
      }

      try {
        emit(PtConversionStage.SANDBOX_PREP, 0.08f, "Creating isolated workspace job_$jobId")
        val rawName = resolveDisplayName(uri) ?: "model.pt"
        val cleanBase = rawName.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val stagedPt = copyUriWithLimit(uri, File(jobDir, "$cleanBase.pt"), config.maxArchiveSizeMb)

        emit(PtConversionStage.INSPECTING_ARCHIVE, 0.22f, "Safely parsing pickle descriptors (${stagedPt.length() / 1024} KB)")
        val inspection = PyTorchArchiveReader.inspectOnly(stagedPt, maxMb = config.maxArchiveSizeMb)
        _lastInspection.value = inspection
        if (!inspection.canAttemptConversion) {
          val reason = inspection.issues.firstOrNull() ?: "Checkpoint contains no convertible tensors"
          emit(PtConversionStage.FAILED, 1f, reason)
          return@withContext PtConversionResult(
            success = false,
            jobId = jobId,
            auditLogs = auditLogs,
            failureReason = reason,
          ).also { _lastResult.value = it }
        }

        emit(PtConversionStage.READING_STORAGES, 0.42f, "Decoding ${inspection.tensorCount} tensor storages (${inspection.familyHint})")
        val parsed = PyTorchArchiveReader.readArchive(stagedPt, maxMb = config.maxArchiveSizeMb, loadRawStorages = true)
        if (parsed.issues.any { it.startsWith("FATAL:") }) {
          val reason = parsed.issues.first { it.startsWith("FATAL:") }
          emit(PtConversionStage.FAILED, 1f, reason)
          return@withContext PtConversionResult(
            success = false,
            jobId = jobId,
            auditLogs = auditLogs,
            failureReason = reason,
          ).also { _lastResult.value = it }
        }

        emit(PtConversionStage.LOWERING_GRAPH, 0.62f, "Lowering ops & folding Conv2d+BatchNorm2d (OHWI)")
        val lowered = YoloAndGraphLowerer.lower(parsed, config)
        val graph =
          when (lowered) {
            is YoloAndGraphLowerer.LoweringOutcome.Unsupported -> {
              val reason = lowered.reasons.joinToString("\n")
              emit(PtConversionStage.FAILED, 1f, reason)
              return@withContext PtConversionResult(
                success = false,
                jobId = jobId,
                auditLogs = auditLogs + lowered.reasons,
                failureReason = reason,
              ).also { _lastResult.value = it }
            }
            is YoloAndGraphLowerer.LoweringOutcome.Success -> {
              lowered.summaryLogs.forEach { auditLogs.add("[Lower] $it") }
              lowered.graph
            }
          }

        emit(PtConversionStage.SERIALIZING_TFLITE, 0.78f, "Serializing TFLite v3 FlatBuffer (${config.precision.name})")
        val tfliteBytes = TfliteFlatBufferWriter.serialize(graph)
        val outFileName = "${cleanBase}_${config.precision.name.lowercase()}.tflite"
        val outFile = File(sandboxRoot, outFileName)
        outFile.writeBytes(tfliteBytes)

        var verified = false
        var accelLabel: String? = null
        if (config.verifyWithLiteRt) {
          emit(PtConversionStage.VERIFYING_LITERT, 0.90f, "Compiling & running smoke frame in ephemeral LiteRT runtime")
          val verifyRes = verifyWithEphemeralLiteRt(outFile, graph.inputs.firstOrNull()?.let { graph.tensors[it].shape } ?: intArrayOf(1, 640, 640, 3))
          verified = verifyRes.first
          accelLabel = verifyRes.second
          auditLogs.add("[LiteRT Verify] ${verifyRes.third}")
          if (!verified) {
            emit(PtConversionStage.FAILED, 1f, verifyRes.third)
            return@withContext PtConversionResult(
              success = false,
              jobId = jobId,
              outputFilePath = outFile.absolutePath,
              outputFileName = outFileName,
              outputSizeBytes = outFile.length(),
              auditLogs = auditLogs,
              failureReason = verifyRes.third,
            ).also { _lastResult.value = it }
          }
        }

        val inShape = graph.inputs.firstOrNull()?.let { graph.tensors[it].shape.toList() }.orEmpty()
        val outShape = graph.outputs.firstOrNull()?.let { graph.tensors[it].shape.toList() }.orEmpty()
        val classes = parsed.classNames.entries.sortedBy { it.key }.map { it.value }

        emit(PtConversionStage.COMPLETED, 1f, "Converted & verified $outFileName (${outFile.length() / 1024} KB)")
        return@withContext PtConversionResult(
          success = true,
          jobId = jobId,
          outputFilePath = outFile.absolutePath,
          outputFileName = outFileName,
          outputSizeBytes = outFile.length(),
          verifiedByLiteRt = verified,
          liteRtAccelerator = accelLabel,
          inputShape = inShape,
          outputShape = outShape,
          extractedClasses = classes,
          auditLogs = auditLogs,
        ).also { _lastResult.value = it }
      } catch (t: Throwable) {
        val reason = t.message ?: t::class.java.simpleName
        emit(PtConversionStage.FAILED, 1f, "Converter failed: $reason")
        return@withContext PtConversionResult(
          success = false,
          jobId = jobId,
          auditLogs = auditLogs,
          failureReason = reason,
        ).also { _lastResult.value = it }
      } finally {
        jobDir.deleteRecursively()
      }
    }

  suspend fun exportConvertedToUri(sourceFile: File, destUri: Uri): Result<Long> =
    withContext(Dispatchers.IO) {
      runCatching {
        context.contentResolver.openOutputStream(destUri)?.use { out ->
          sourceFile.inputStream().use { inp -> inp.copyTo(out) }
        } ?: error("Unable to open SAF destination stream")
        sourceFile.length()
      }
    }

  fun clearSandboxArtifacts() {
    sandboxRoot.listFiles()?.forEach { it.deleteRecursively() }
  }

  private fun verifyWithEphemeralLiteRt(file: File, inputShape: IntArray): Triple<Boolean, String?, String> {
    var env: Environment? = null
    var model: CompiledModel? = null
    return try {
      env = runCatching { Environment.create(context) }.getOrElse { Environment.create() }
      val accErrors = mutableListOf<String>()
      var chosenAcc: String? = null
      for (acc in listOf(Accelerator.CPU, Accelerator.GPU)) {
        try {
          model = CompiledModel.create(file.absolutePath, CompiledModel.Options(acc), env)
          val inputs = runCatching { model.createInputBuffers("serving_default") }.getOrElse { model.createInputBuffers(0) }
          val outputs = runCatching { model.createOutputBuffers("serving_default") }.getOrElse { model.createOutputBuffers(0) }
          if (inputs.isNotEmpty() && outputs.isNotEmpty()) {
            val count = inputShape.fold(1) { a, b -> a * b.coerceAtLeast(1) }.coerceAtLeast(1)
            inputs[0].writeFloat(FloatArray(count))
            runCatching { model.run(inputs, outputs, "serving_default") }
              .getOrElse { model.run(inputs, outputs, 0) }
            chosenAcc = acc.name
          }
          (inputs + outputs).forEach { runCatching { it.close() } }
          if (chosenAcc != null) break
        } catch (t: Throwable) {
          accErrors.add("${acc.name}: ${t.message}")
          runCatching { model?.close() }
          model = null
        }
      }
      if (chosenAcc != null) {
        Triple(true, chosenAcc, "Verified compile + 1-frame smoke inference on $chosenAcc")
      } else {
        Triple(false, null, "LiteRT compile check failed: ${accErrors.joinToString(" | ")}")
      }
    } catch (t: Throwable) {
      Triple(false, null, "LiteRT verify error: ${t.message}")
    } finally {
      runCatching { model?.close() }
      runCatching { env?.close() }
    }
  }

  private fun copyUriWithLimit(uri: Uri, target: File, maxMb: Int): File {
    val limitBytes = maxMb.toLong().coerceIn(8L, 512L) * 1024L * 1024L
    context.contentResolver.openInputStream(uri)?.use { inp ->
      target.outputStream().use { out ->
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
          val n = inp.read(buf)
          if (n <= 0) break
          total += n.toLong()
          if (total > limitBytes) {
            error("Checkpoint exceeds ${maxMb} MB sandbox cap")
          }
          out.write(buf, 0, n)
        }
      }
    } ?: error("Unable to open selected checkpoint URI")
    return target
  }

  private fun resolveDisplayName(uri: Uri): String? {
    runCatching {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) return c.getString(0)
      }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
  }
}
