package com.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.LiteRtException
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import kotlin.math.roundToInt

/**
 * LiteRT CompiledModel detector supporting:
 * - YOLO26n/s, YOLO11/YOLOv10/YOLOv8
 * - YOLO-WORLD (single-input reparameterized OR dual-input [images, text_embeddings])
 * - YOLOE (prompt-free, text-prompted, visual-ROI prompted, and segmentation prototype heads)
 * - `.pt`-exported `.tflite` models with arbitrary signature keys, no SignatureDef, NCHW/NHWC,
 *   and quantized INT8/UINT8 affine scale/zeroPoint tensors.
 *
 * Uses pre-compile FlatBuffer inspection to discover exact tensor contracts and exposes detailed
 * per-accelerator failure diagnostics instead of opaque generic compile failures.
 */
class LiteRtYolo26Detector(
  private val context: Context,
  @Volatile private var preferGpu: Boolean = true,
  initialModelSpec: VisionModelSpec? = null,
) : ObjectDetector {

  companion object {
    const val DEFAULT_INPUT_WIDTH = 640
    const val DEFAULT_INPUT_HEIGHT = 640
    const val INPUT_WIDTH = DEFAULT_INPUT_WIDTH
    const val INPUT_HEIGHT = DEFAULT_INPUT_HEIGHT
    const val INPUT_FLOAT_COUNT = INPUT_WIDTH * INPUT_HEIGHT * 3
    private const val MODEL_ASSET_PATH = "models/yolo26n.tflite"
    private const val STAGED_FILE_NAME = "v1-yolo26n.tflite"

    private val LETTERBOX_BG = Color.rgb(114, 114, 114)

    fun labelFor(classId: Int): String =
      OpenVocabPresets.COCO_80.getOrElse(classId) { "class_$classId" }
  }

  @Volatile private var environmentInitialized = false
  private val environment: Environment by lazy {
    environmentInitialized = true
    runCatching { Environment.create(context) }.getOrElse { Environment.create() }
  }
  private val companionTextRunner = CompanionTextEncoderRunner()

  private var compiledModel: CompiledModel? = null
  private var activeSignatureKey: String? = null
  private val inputBuffers = mutableListOf<TensorBuffer>()
  private val outputBuffers = mutableListOf<TensorBuffer>()
  private var inputTensorInfos: List<TfliteTensorInfo> = emptyList()
  private var outputTensorInfos: List<TfliteTensorInfo> = emptyList()

  private var imageInputIndex = 0
  private var inputWidth = DEFAULT_INPUT_WIDTH
  private var inputHeight = DEFAULT_INPUT_HEIGHT
  private var isNchwInput = false
  private var inputElementType = VisionTensorType.FLOAT32
  private var inputQuant = TensorQuantization()
  private var postprocessMode = YoloPostprocessMode.AUTO

  private var inputFloats = FloatArray(DEFAULT_INPUT_WIDTH * DEFAULT_INPUT_HEIGHT * 3)
  private var inputBytes = ByteArray(0)
  private var pixelScratch = IntArray(DEFAULT_INPUT_WIDTH * DEFAULT_INPUT_HEIGHT)

  private var letterboxBitmap: Bitmap? = null
  private var letterboxCanvas: Canvas? = null
  private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val dstRectF = RectF()
  private var lastLetterbox = LetterboxTransform()

  @Volatile
  var activeModelSpec: VisionModelSpec? = initialModelSpec
    private set

  @Volatile
  var lastInspectionReport: TfliteModelInspectionReport? = null
    private set

  @Volatile
  var activeOpenVocabConfig: OpenVocabPromptConfig? = null
    private set

  @Volatile
  var activeEmbeddingStatus: String? = null
    private set

  @Volatile
  var delegatePolicy: HardwareDelegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET
    private set

  @Volatile
  var activeAcceleratorName: String = ""
    private set

  @Volatile
  var lastBenchmarkRecord: DelegateBenchmarkRecord? = null
    private set

  @Volatile
  override var availability: DetectorAvailability =
    DetectorAvailability.ModelNotProvisioned(
      "Import a .tflite YOLO / YOLOE / YOLO-WORLD model in CV & Models or convert a .pt file."
    )
    private set

  fun setPreferGpu(prefer: Boolean) {
    preferGpu = prefer
  }

  fun setDelegatePolicy(policy: HardwareDelegatePolicy) {
    delegatePolicy = policy
  }

  fun setModelSpec(spec: VisionModelSpec?) {
    activeModelSpec = spec
  }

  fun updateOpenVocabConfig(config: OpenVocabPromptConfig) {
    OpenVocabConfigStore.save(context, config)
    activeOpenVocabConfig = config
    companionTextRunner.invalidateCache()
  }

  fun labelForActiveModel(classId: Int): String {
    val cfg = activeOpenVocabConfig
    if (cfg != null && cfg.promptMode == OpenVocabPromptMode.VISUAL_ROI && cfg.visualPromptBoxes.isNotEmpty() && classId == 0) {
      return cfg.classes.firstOrNull()?.ifBlank { null } ?: "roi_target"
    }
    if (cfg != null && cfg.promptMode != OpenVocabPromptMode.PROMPT_FREE && cfg.classes.isNotEmpty()) {
      return cfg.classes.getOrElse(classId) { "class_$classId" }
    }
    val embedded = lastInspectionReport?.embeddedLabels
    if (!embedded.isNullOrEmpty()) {
      return embedded.getOrElse(classId) { "class_$classId" }
    }
    return labelFor(classId)
  }

  fun importModelFromUri(uri: Uri): Boolean {
    val imported = VisionModelRegistry.importModelFromUri(context, uri)
    if (imported != null) {
      activeModelSpec = imported
      return true
    }
    return false
  }

  override fun initialize(): DetectorAvailability {
    closeModelResources()

    val resolvedSpec = activeModelSpec ?: VisionModelRegistry.findById(context, null)
    val modelFile = resolveOrStageModelFile(resolvedSpec)
    if (modelFile == null || !modelFile.isFile) {
      activeModelSpec = null
      lastInspectionReport = null
      val missing =
        DetectorAvailability.ModelNotProvisioned(
          "No .tflite weights found. C++ Optical Flow remains active; import or convert a YOLO/YOLOE/YOLO-WORLD .tflite file."
        )
      availability = missing
      return missing
    }

    val modelLabel = resolvedSpec?.displayName ?: modelFile.nameWithoutExtension
    val inspection = TfliteFlatBufferInspector.inspectFile(modelFile)
    lastInspectionReport = inspection

    if (!inspection.isValidTfliteHeader) {
      val reason = "Invalid .tflite binary ($modelLabel): ${inspection.diagnosticSummary}"
      val failed = DetectorAvailability.Unavailable(reason)
      availability = failed
      return failed
    }

    val modelId = resolvedSpec?.id ?: VisionModelRegistry.normalizeModelId(modelFile.name)
    var promptCfg = OpenVocabConfigStore.load(context, modelId)
    if (promptCfg.classes.isEmpty() && inspection.embeddedLabels.isNotEmpty()) {
      promptCfg =
        promptCfg.copy(
          classes = inspection.embeddedLabels,
          activePresetName = "Embedded Metadata",
        )
      OpenVocabConfigStore.save(context, promptCfg)
    }
    activeOpenVocabConfig = promptCfg

    postprocessMode = resolvedSpec?.postprocessMode ?: YoloPostprocessMode.AUTO
    val cachedBench = DelegateBenchmarkStore.load(context, modelId, modelFile.length())
    lastBenchmarkRecord = cachedBench
    val accelerators =
      DelegateBenchmarkStore.orderedAccelerators(
        policy = delegatePolicy,
        cachedRecord = cachedBench,
        preferGpuFallback = preferGpu,
      )

    val failureNotes = mutableListOf<String>()
    if (inspection.unsupportedOps.isNotEmpty()) {
      failureNotes.add("Custom/Flex ops: ${inspection.unsupportedOps.joinToString(",")}")
    }

    for (acc in accelerators) {
      try {
        val options =
          CompiledModel.Options(acc).apply {
            if (acc == Accelerator.CPU) {
              cpuOptions = CompiledModel.CpuOptions(numThreads = 4, xnnPackFlags = null, xnnPackWeightCachePath = null)
            }
          }
        val model =
          CompiledModel.create(
            modelFile.absolutePath,
            options,
            environment,
          )

        val sigKey = inspection.signatureKey
        val createdPair = createBuffersForModel(model, sigKey)
        val inputs = createdPair.first
        val outputs = createdPair.second
        val usedSig = createdPair.third

        if (inputs.isEmpty() || outputs.isEmpty()) {
          (inputs + outputs).forEach { runCatching { it.close() } }
          runCatching { model.close() }
          failureNotes.add("${acc.name}: zero I/O buffers created")
          continue
        }

        configureFromInspectionAndRuntime(model, usedSig, inspection, inputs.size, outputs.size)

        // Populate all input buffers for mandatory warm-up inference
        writeZeroImageInput(inputs[imageInputIndex])
        populateAuxiliaryInputs(inputs, promptCfg)

        if (usedSig != null) {
          model.run(inputs, outputs, usedSig)
        } else {
          model.run(inputs, outputs, 0)
        }

        compiledModel = model
        activeSignatureKey = usedSig
        inputBuffers += inputs
        outputBuffers += outputs
        activeAcceleratorName = acc.name

        val resolvedClasses = inferNumClasses(outputTensorInfos, resolvedSpec?.numClasses ?: 80, inspection)
        val isOpenVocab =
          (resolvedSpec?.supportsOpenVocab == true) ||
            inspection.hasMultiInputOpenVocab ||
            resolvedSpec?.family == VisionModelFamily.YOLO_WORLD ||
            resolvedSpec?.family == VisionModelFamily.YOLOE_DET ||
            resolvedSpec?.family == VisionModelFamily.YOLOE_SEG ||
            resolvedSpec?.family == VisionModelFamily.YOLOE_PROMPT_FREE
        val isSeg =
          (resolvedSpec?.supportsSegmentation == true) || inspection.hasSegmentationPrototypes

        activeModelSpec =
          (resolvedSpec
            ?: VisionModelSpec(
              id = modelId,
              displayName = modelLabel,
              source = VisionModelSource.IMPORTED_FILE,
              location = modelFile.absolutePath,
              fileSizeBytes = modelFile.length(),
            ))
            .copy(
              inputWidth = inputWidth,
              inputHeight = inputHeight,
              tensorType = inputElementType,
              postprocessMode = postprocessMode,
              numClasses = resolvedClasses,
              supportsOpenVocab = isOpenVocab,
              supportsSegmentation = isSeg,
              inspectionSummary = inspection.diagnosticSummary,
            )

        val ready =
          DetectorAvailability.Ready(
            acc.name,
            "$modelLabel (${inputWidth}×${inputHeight}${if (isSeg) " Seg" else ""})",
          )
        availability = ready
        AutopilotLog.info(
          SubsystemTag.VISION,
          "Initialized $modelLabel (${inputWidth}x${inputHeight} $inputElementType, nchw=$isNchwInput, in=${inputs.size}, out=${outputs.size}) on LiteRT ${acc.name}",
        )
        return ready
      } catch (e: LiteRtException) {
        val msg = e.message ?: e::class.java.simpleName
        failureNotes.add("${acc.name}: $msg")
        AutopilotLog.warn(
          SubsystemTag.VISION,
          "LiteRT ${acc.name} initialization failed ($msg); trying fallback.",
        )
        closeModelResources()
      } catch (t: Throwable) {
        val msg = t.message ?: t::class.java.simpleName
        failureNotes.add("${acc.name}: $msg")
        AutopilotLog.error(SubsystemTag.VISION, "Unexpected LiteRT load error ($msg)")
        closeModelResources()
      }
    }

    val diagTail =
      if (failureNotes.isNotEmpty()) failureNotes.joinToString(" | ")
      else inspection.diagnosticSummary
    activeAcceleratorName = ""
    val failed =
      DetectorAvailability.Unavailable(
        "Unable to compile $modelLabel on NPU/GPU/CPU ($diagTail)"
      )
    availability = failed
    return failed
  }

  /**
   * Benchmarks the active model across NPU, GPU, and XNNPACK CPU (warm-up + 3 timed runs each),
   * persists the winning budget-compliant delegate to [DelegateBenchmarkStore], and re-initializes
   * using that optimal delegate.
   */
  fun benchmarkDelegates(frameBudgetMs: Float = 33.3f): DelegateBenchmarkRecord? {
    val resolvedSpec = activeModelSpec ?: VisionModelRegistry.findById(context, null)
    val modelFile = resolveOrStageModelFile(resolvedSpec) ?: return null
    val inspection = TfliteFlatBufferInspector.inspectFile(modelFile)
    if (!inspection.isValidTfliteHeader) return null
    val modelId = resolvedSpec?.id ?: VisionModelRegistry.normalizeModelId(modelFile.name)
    val promptCfg = activeOpenVocabConfig ?: OpenVocabConfigStore.load(context, modelId)

    closeModelResources()

    var npuMs: Float? = null
    var gpuMs: Float? = null
    var cpuMs: Float? = null
    val notes = mutableListOf<String>()

    for (acc in listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)) {
      var probeModel: CompiledModel? = null
      var ins: List<TensorBuffer> = emptyList()
      var outs: List<TensorBuffer> = emptyList()
      try {
        val options =
          CompiledModel.Options(acc).apply {
            if (acc == Accelerator.CPU) {
              cpuOptions = CompiledModel.CpuOptions(numThreads = 4, xnnPackFlags = null, xnnPackWeightCachePath = null)
            }
          }
        probeModel = CompiledModel.create(modelFile.absolutePath, options, environment)
        val created = createBuffersForModel(probeModel, inspection.signatureKey)
        ins = created.first
        outs = created.second
        val usedSig = created.third
        if (ins.isEmpty() || outs.isEmpty()) {
          notes.add("${acc.name}:0buf")
          continue
        }
        configureFromInspectionAndRuntime(probeModel, usedSig, inspection, ins.size, outs.size)
        writeZeroImageInput(ins[imageInputIndex])
        populateAuxiliaryInputs(ins, promptCfg)

        // 1 warm-up + 3 timed passes
        if (usedSig != null) probeModel.run(ins, outs, usedSig) else probeModel.run(ins, outs, 0)
        var accNs = 0L
        repeat(3) {
          val s = System.nanoTime()
          if (usedSig != null) probeModel.run(ins, outs, usedSig) else probeModel.run(ins, outs, 0)
          accNs += (System.nanoTime() - s)
        }
        val avgMs = (accNs / 3f) / 1_000_000f
        when (acc) {
          Accelerator.NPU -> npuMs = avgMs
          Accelerator.GPU -> gpuMs = avgMs
          Accelerator.CPU -> cpuMs = avgMs
          else -> Unit
        }
        notes.add("${acc.name}:${"%.1f".format(avgMs)}ms")
      } catch (t: Throwable) {
        notes.add("${acc.name}:fail")
        AutopilotLog.warn(SubsystemTag.VISION, "Delegate probe failed for $modelId on ${acc.name}: ${t.message}")
      } finally {
        (ins + outs).forEach { runCatching { it.close() } }
        runCatching { probeModel?.close() }
      }
    }

    val winner = DelegateBenchmarkStore.selectOptimalDelegate(npuMs, gpuMs, cpuMs, frameBudgetMs)
    val record =
      DelegateBenchmarkRecord(
        modelId = modelId,
        fileSizeBytes = modelFile.length(),
        selectedDelegate = winner,
        npuMs = npuMs,
        gpuMs = gpuMs,
        cpuMs = cpuMs,
        frameBudgetMs = frameBudgetMs,
        benchmarkedAtMs = System.currentTimeMillis(),
        notes = notes.joinToString(" · "),
      )
    DelegateBenchmarkStore.save(context, record)
    lastBenchmarkRecord = record
    delegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET
    initialize()
    return record
  }

  override fun detect(bitmap: Bitmap, confidenceThreshold: Float): List<VisionDetection> =
    detectWithTimings(bitmap, confidenceThreshold).first

  fun detectWithTimings(
    bitmap: Bitmap,
    confidenceThreshold: Float,
  ): Pair<List<VisionDetection>, VisionStageTimingsMs> {
    val (full, timings) = detectAllTasksWithTimings(bitmap, confidenceThreshold)
    return full.detections to timings
  }

  fun detectAllTasksWithTimings(
    bitmap: Bitmap,
    confidenceThreshold: Float,
  ): Pair<FullDecodedOutputs, VisionStageTimingsMs> {
    val model = compiledModel ?: return FullDecodedOutputs() to VisionStageTimingsMs()
    if (inputBuffers.isEmpty() || outputBuffers.isEmpty()) {
      return FullDecodedOutputs() to VisionStageTimingsMs()
    }

    val t0 = System.nanoTime()
    preprocessBitmap(bitmap)
    writePreparedImageInput(inputBuffers[imageInputIndex])
    activeOpenVocabConfig?.let { cfg ->
      populateAuxiliaryInputs(inputBuffers, cfg)
    }
    val t1 = System.nanoTime()

    val sig = activeSignatureKey
    if (sig != null) {
      model.run(inputBuffers, outputBuffers, sig)
    } else {
      model.run(inputBuffers, outputBuffers, 0)
    }

    val decodedOutputs =
      outputBuffers.mapIndexed { idx, buf ->
        val info = outputTensorInfos.getOrNull(idx)
        readTensorAsFloats(buf, info) to info?.shape
      }
    val t2 = System.nanoTime()

    val primary = decodedOutputs.firstOrNull()
    val rawDecoded =
      if (primary != null) {
        val secondary = if (decodedOutputs.size > 1) decodedOutputs.drop(1) else emptyList()
        YoloOutputDecoder.decodeAllTasks(
          output = primary.first,
          inputWidth = inputWidth,
          inputHeight = inputHeight,
          threshold = confidenceThreshold,
          mode = postprocessMode,
          outputDims = primary.second,
          numClassesHint = activeModelSpec?.numClasses ?: 80,
          letterbox = lastLetterbox,
          labelLookup = ::labelForActiveModel,
          secondaryOutputs = secondary,
        )
      } else {
        FullDecodedOutputs()
      }

    // If user is in Visual ROI prompt mode on a model without a dedicated visual-box tensor,
    // boost/label detections overlapping the selected ROI so visual target selection always works cleanly.
    val activeCfg = activeOpenVocabConfig
    val decoded =
      if (activeCfg != null && activeCfg.promptMode == OpenVocabPromptMode.VISUAL_ROI && activeCfg.visualPromptBoxes.isNotEmpty() && !hasVisualInputTensor()) {
        val roiFiltered =
          rawDecoded.detections.filter { det ->
            activeCfg.visualPromptBoxes.any { roi ->
              val il = maxOf(det.boxNormalized.left, roi.left)
              val it = maxOf(det.boxNormalized.top, roi.top)
              val ir = minOf(det.boxNormalized.right, roi.right)
              val ib = minOf(det.boxNormalized.bottom, roi.bottom)
              val inter = maxOf(0f, ir - il) * maxOf(0f, ib - it)
              inter > 0f
            }
          }
        rawDecoded.copy(detections = roiFiltered.ifEmpty { rawDecoded.detections })
      } else {
        rawDecoded
      }

    val t3 = System.nanoTime()

    val timings =
      VisionStageTimingsMs(
        preprocessMs = (t1 - t0) / 1_000_000f,
        inferenceMs = (t2 - t1) / 1_000_000f,
        postprocessMs = (t3 - t2) / 1_000_000f,
        totalMs = (t3 - t0) / 1_000_000f,
      )
    return decoded to timings
  }

  private fun hasVisualInputTensor(): Boolean =
    inputTensorInfos.any { info ->
      val lower = info.name.lowercase()
      info.shape.lastOrNull() == 4 && (lower.contains("box") || lower.contains("vpe") || lower.contains("visual"))
    }

  override fun close() {
    closeModelResources()
    companionTextRunner.close()
    if (environmentInitialized) {
      runCatching { environment.close() }
      environmentInitialized = false
    }
  }

  private fun createBuffersForModel(
    model: CompiledModel,
    preferredSig: String?,
  ): Triple<List<TensorBuffer>, List<TensorBuffer>, String?> {
    if (!preferredSig.isNullOrBlank()) {
      val bySig =
        runCatching {
          val ins = model.createInputBuffers(preferredSig)
          val outs = model.createOutputBuffers(preferredSig)
          if (ins.isNotEmpty() && outs.isNotEmpty()) Triple(ins, outs, preferredSig) else null
        }.getOrNull()
      if (bySig != null) return bySig
    }
    val bySubgraph =
      runCatching {
        val ins = model.createInputBuffers(0)
        val outs = model.createOutputBuffers(0)
        Triple<List<TensorBuffer>, List<TensorBuffer>, String?>(ins, outs, null)
      }.getOrNull()
    if (bySubgraph != null && bySubgraph.first.isNotEmpty() && bySubgraph.second.isNotEmpty()) {
      return bySubgraph
    }
    val defaultIns = model.createInputBuffers()
    val defaultOuts = model.createOutputBuffers()
    return Triple(defaultIns, defaultOuts, null)
  }

  private fun configureFromInspectionAndRuntime(
    model: CompiledModel,
    sigKey: String?,
    inspection: TfliteModelInspectionReport,
    runtimeInCount: Int,
    runtimeOutCount: Int,
  ) {
    // Refine FlatBuffer tensor info with LiteRT runtime TensorType when signature matches
    inputTensorInfos =
      (0 until runtimeInCount).map { idx ->
        val fbInfo = inspection.inputs.getOrNull(idx)
        val rtType =
          if (sigKey != null && fbInfo != null) {
            runCatching { model.getInputTensorType(sigKey, fbInfo.name) }.getOrNull()
          } else {
            null
          }
        val dims = rtType?.layout?.dimensions?.toIntArray()?.takeIf { it.isNotEmpty() }
          ?: fbInfo?.shape
          ?: intArrayOf(1, DEFAULT_INPUT_HEIGHT, DEFAULT_INPUT_WIDTH, 3)
        val normalizedDims = normalizeDynamicDims(dims, isImageHint = idx == 0)
        TfliteTensorInfo(
          index = idx,
          name = fbInfo?.name ?: "input_$idx",
          shape = normalizedDims,
          elementType = fbInfo?.elementType ?: mapRtElementType(rtType?.elementType),
          quantization = fbInfo?.quantization ?: TensorQuantization(),
        )
      }

    outputTensorInfos =
      (0 until runtimeOutCount).map { idx ->
        val fbInfo = inspection.outputs.getOrNull(idx)
        val rtType =
          if (sigKey != null && fbInfo != null) {
            runCatching { model.getOutputTensorType(sigKey, fbInfo.name) }.getOrNull()
          } else {
            null
          }
        val dims = rtType?.layout?.dimensions?.toIntArray()?.takeIf { it.isNotEmpty() }
          ?: fbInfo?.shape
          ?: IntArray(0)
        TfliteTensorInfo(
          index = idx,
          name = fbInfo?.name ?: "output_$idx",
          shape = dims,
          elementType = fbInfo?.elementType ?: mapRtElementType(rtType?.elementType),
          quantization = fbInfo?.quantization ?: TensorQuantization(),
        )
      }

    imageInputIndex =
      inputTensorInfos.indexOfFirst { it.shape.size == 4 && (it.shape[1] == 3 || it.shape[3] == 3) }
        .takeIf { it >= 0 } ?: 0
    val imgInfo = inputTensorInfos.getOrNull(imageInputIndex)
    val dims = imgInfo?.shape
    if (dims != null && dims.size == 4) {
      if (dims[1] == 3 && dims[2] > 3 && dims[3] > 3) {
        isNchwInput = true
        inputHeight = dims[2]
        inputWidth = dims[3]
      } else if (dims[3] == 3 && dims[1] > 3 && dims[2] > 3) {
        isNchwInput = false
        inputHeight = dims[1]
        inputWidth = dims[2]
      } else if (dims[1] > 3 && dims[2] > 3) {
        isNchwInput = false
        inputHeight = dims[1]
        inputWidth = dims[2]
      } else {
        isNchwInput = false
        inputWidth = DEFAULT_INPUT_WIDTH
        inputHeight = DEFAULT_INPUT_HEIGHT
      }
    } else {
      isNchwInput = false
      inputWidth = DEFAULT_INPUT_WIDTH
      inputHeight = DEFAULT_INPUT_HEIGHT
    }

    inputElementType = imgInfo?.elementType ?: VisionTensorType.FLOAT32
    inputQuant = imgInfo?.quantization ?: TensorQuantization()

    val pixelCount = inputWidth * inputHeight
    if (pixelScratch.size != pixelCount) pixelScratch = IntArray(pixelCount)
    when (inputElementType) {
      VisionTensorType.INT8,
      VisionTensorType.UINT8 -> {
        if (inputBytes.size != pixelCount * 3) inputBytes = ByteArray(pixelCount * 3)
        inputFloats = FloatArray(0)
      }
      VisionTensorType.FLOAT16 -> {
        if (inputBytes.size != pixelCount * 6) inputBytes = ByteArray(pixelCount * 6)
        inputFloats = FloatArray(0)
      }
      else -> {
        if (inputFloats.size != pixelCount * 3) inputFloats = FloatArray(pixelCount * 3)
        inputBytes = ByteArray(0)
      }
    }
    ensureLetterboxResources(inputWidth, inputHeight)
  }

  private fun normalizeDynamicDims(raw: IntArray, isImageHint: Boolean): IntArray {
    if (raw.none { it <= 0 }) return raw
    val copy = raw.copyOf()
    for (i in copy.indices) {
      if (copy[i] <= 0) {
        copy[i] =
          when {
            i == 0 -> 1
            isImageHint && copy.size == 4 && (i == 2 || i == 1) -> DEFAULT_INPUT_HEIGHT
            isImageHint && copy.size == 4 && (i == 3 || i == 2) -> DEFAULT_INPUT_WIDTH
            else -> 1
          }
      }
    }
    return copy
  }

  private fun mapRtElementType(rt: com.google.ai.edge.litert.TensorType.ElementType?): VisionTensorType =
    when (rt) {
      com.google.ai.edge.litert.TensorType.ElementType.INT8 -> VisionTensorType.INT8
      com.google.ai.edge.litert.TensorType.ElementType.INT -> VisionTensorType.INT32
      com.google.ai.edge.litert.TensorType.ElementType.INT64 -> VisionTensorType.INT64
      com.google.ai.edge.litert.TensorType.ElementType.BOOLEAN -> VisionTensorType.BOOL
      else -> VisionTensorType.FLOAT32
    }

  private fun writeZeroImageInput(buffer: TensorBuffer) {
    if (
      inputElementType == VisionTensorType.INT8 ||
        inputElementType == VisionTensorType.UINT8 ||
        inputElementType == VisionTensorType.FLOAT16
    ) {
      buffer.writeInt8(inputBytes)
    } else {
      buffer.writeFloat(inputFloats)
    }
  }

  private fun writePreparedImageInput(buffer: TensorBuffer) {
    if (
      inputElementType == VisionTensorType.INT8 ||
        inputElementType == VisionTensorType.UINT8 ||
        inputElementType == VisionTensorType.FLOAT16
    ) {
      buffer.writeInt8(inputBytes)
    } else {
      buffer.writeFloat(inputFloats)
    }
  }

  private fun populateAuxiliaryInputs(
    buffers: List<TensorBuffer>,
    promptCfg: OpenVocabPromptConfig,
  ) {
    var statusLabel: String? = null
    for (idx in buffers.indices) {
      if (idx == imageInputIndex) continue
      val info = inputTensorInfos.getOrNull(idx) ?: continue
      val shape = info.shape
      val buf = buffers[idx]
      val lowerName = info.name.lowercase()
      val isVisualBoxTensor =
        shape.lastOrNull() == 4 &&
          (lowerName.contains("box") || lowerName.contains("vpe") || lowerName.contains("visual"))

      if (isVisualBoxTensor) {
        val total = shape.fold(1) { acc, v -> acc * v.coerceAtLeast(1) }
        val arr = FloatArray(total)
        val boxes =
          if (promptCfg.promptMode == OpenVocabPromptMode.PROMPT_FREE) emptyList()
          else promptCfg.visualPromptBoxes
        val slots = total / 4
        for (b in 0 until minOf(boxes.size, slots)) {
          val bx = boxes[b]
          arr[b * 4] = bx.left * inputWidth
          arr[b * 4 + 1] = bx.top * inputHeight
          arr[b * 4 + 2] = bx.right * inputWidth
          arr[b * 4 + 3] = bx.bottom * inputHeight
        }
        writeAuxiliaryTensor(buf, info, arr)
        if (boxes.isNotEmpty()) {
          statusLabel = "Visual ROI (${boxes.size})"
        }
      } else if (shape.size >= 2) {
        val embedDim = shape.last().coerceAtLeast(16)
        val slots =
          if (shape.size >= 3) shape[shape.size - 2].coerceAtLeast(1)
          else shape[0].coerceAtLeast(1)
        val classes =
          when (promptCfg.promptMode) {
            OpenVocabPromptMode.PROMPT_FREE ->
              lastInspectionReport?.embeddedLabels?.takeIf { it.isNotEmpty() }
                ?: OpenVocabPresets.COCO_80.take(slots)
            OpenVocabPromptMode.TEXT,
            OpenVocabPromptMode.VISUAL_ROI ->
              promptCfg.classes.ifEmpty {
                lastInspectionReport?.embeddedLabels?.takeIf { it.isNotEmpty() }
                  ?: OpenVocabPresets.COCO_80.take(slots)
              }
          }
        val vec = companionTextRunner.resolveEmbeddings(classes, slots, embedDim, promptCfg, environment)
        statusLabel =
          when (promptCfg.promptMode) {
            OpenVocabPromptMode.PROMPT_FREE -> "Prompt-Free"
            OpenVocabPromptMode.VISUAL_ROI -> "Visual ROI + ${companionTextRunner.activeMode.label}"
            OpenVocabPromptMode.TEXT -> companionTextRunner.activeMode.label
          }
        writeAuxiliaryTensor(buf, info, vec)
      } else {
        val total = shape.fold(1) { acc, v -> acc * v.coerceAtLeast(1) }.coerceAtLeast(1)
        writeAuxiliaryTensor(buf, info, FloatArray(total))
      }
    }
    if (statusLabel == null) {
      statusLabel =
        when (promptCfg.promptMode) {
          OpenVocabPromptMode.PROMPT_FREE -> "Prompt-Free"
          OpenVocabPromptMode.VISUAL_ROI ->
            if (promptCfg.visualPromptBoxes.isNotEmpty()) "Visual ROI (${promptCfg.visualPromptBoxes.size})" else "Visual ROI"
          OpenVocabPromptMode.TEXT ->
            if (promptCfg.classes.isNotEmpty()) "Text (${promptCfg.classes.size})" else null
        }
    }
    activeEmbeddingStatus = statusLabel
  }

  private fun writeAuxiliaryTensor(
    buffer: TensorBuffer,
    info: TfliteTensorInfo,
    floats: FloatArray,
  ) {
    when (info.elementType) {
      VisionTensorType.INT32 -> buffer.writeInt(IntArray(floats.size) { floats[it].roundToInt() })
      VisionTensorType.INT64 -> buffer.writeLong(LongArray(floats.size) { floats[it].toLong() })
      VisionTensorType.FLOAT16 -> buffer.writeInt8(floatsToFloat16LeBytes(floats))
      VisionTensorType.INT8,
      VisionTensorType.UINT8 -> {
        val scale = info.quantization.primaryScale.takeIf { it > 0f } ?: (1f / 127f)
        val zp = info.quantization.primaryZeroPoint
        val bytes = ByteArray(floats.size) { i -> quantizeFloat(floats[i], scale, zp, info.elementType == VisionTensorType.UINT8) }
        buffer.writeInt8(bytes)
      }
      else -> buffer.writeFloat(floats)
    }
  }

  private fun readTensorAsFloats(buffer: TensorBuffer, info: TfliteTensorInfo?): FloatArray {
    val type = info?.elementType ?: VisionTensorType.FLOAT32
    val quant = info?.quantization ?: TensorQuantization()
    if (type == VisionTensorType.FLOAT16) {
      val expectedCount =
        info?.shape?.takeIf { it.isNotEmpty() }?.fold(1) { acc, v -> acc * v.coerceAtLeast(1) } ?: 0
      val bytes = runCatching { buffer.readInt8() }.getOrNull()
      if (bytes != null && bytes.size >= 2 && (expectedCount == 0 || bytes.size == expectedCount * 2)) {
        return float16LeBytesToFloats(bytes)
      }
      return runCatching { buffer.readFloat() }.getOrDefault(FloatArray(0))
    }
    if (type == VisionTensorType.INT8 || type == VisionTensorType.UINT8) {
      val bytes =
        runCatching { buffer.readInt8() }.getOrElse {
          return runCatching { buffer.readFloat() }.getOrDefault(FloatArray(0))
        }
      return dequantizeBytes(bytes, quant, isUint8 = type == VisionTensorType.UINT8)
    }
    return try {
      buffer.readFloat()
    } catch (_: LiteRtException) {
      runCatching {
        val bytes = buffer.readInt8()
        dequantizeBytes(bytes, quant, isUint8 = false)
      }.getOrDefault(FloatArray(0))
    }
  }

  private fun dequantizeBytes(
    bytes: ByteArray,
    quant: TensorQuantization,
    isUint8: Boolean,
  ): FloatArray {
    val scale = quant.primaryScale
    val zp = quant.primaryZeroPoint
    val out = FloatArray(bytes.size)
    if (scale > 0f) {
      for (i in bytes.indices) {
        val raw = if (isUint8) (bytes[i].toInt() and 0xFF) else bytes[i].toInt()
        out[i] = (raw - zp.toInt()) * scale
      }
    } else if (isUint8) {
      for (i in bytes.indices) {
        out[i] = (bytes[i].toInt() and 0xFF) / 255.0f
      }
    } else {
      for (i in bytes.indices) {
        out[i] = (bytes[i].toInt() + 128) / 255.0f
      }
    }
    return out
  }

  private fun quantizeFloat(v: Float, scale: Float, zeroPoint: Long, isUint8: Boolean): Byte {
    val q = (v / scale).roundToInt() + zeroPoint.toInt()
    return if (isUint8) q.coerceIn(0, 255).toByte() else q.coerceIn(-128, 127).toByte()
  }

  private fun inferNumClasses(
    outputs: List<TfliteTensorInfo>,
    fallback: Int,
    inspection: TfliteModelInspectionReport,
  ): Int {
    val dims = outputs.firstOrNull()?.shape ?: return fallback
    if (dims.size < 2) return fallback
    val d1 = dims[dims.size - 2]
    val d2 = dims.last()
    val maskOffset = if (inspection.hasSegmentationPrototypes) 32 else 0
    return when {
      d2 == 6 -> inspection.embeddedLabels.size.takeIf { it > 0 } ?: fallback
      d1 in 5..1024 && d2 > d1 -> (d1 - 4 - maskOffset).coerceAtLeast(1)
      d2 in 5..1024 && d1 > d2 -> (d2 - 4 - maskOffset).coerceAtLeast(1)
      else -> inspection.embeddedLabels.size.takeIf { it > 0 } ?: fallback
    }
  }

  private fun ensureLetterboxResources(w: Int, h: Int) {
    val existing = letterboxBitmap
    if (existing == null || existing.isRecycled || existing.width != w || existing.height != h) {
      existing?.recycle()
      val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      letterboxBitmap = bmp
      letterboxCanvas = Canvas(bmp)
    }
  }

  private fun closeModelResources() {
    (inputBuffers + outputBuffers).forEach { runCatching { it.close() } }
    inputBuffers.clear()
    outputBuffers.clear()
    inputTensorInfos = emptyList()
    outputTensorInfos = emptyList()
    activeSignatureKey = null
    runCatching { compiledModel?.close() }
    compiledModel = null
    letterboxBitmap?.recycle()
    letterboxBitmap = null
    letterboxCanvas = null
  }

  private fun resolveOrStageModelFile(spec: VisionModelSpec?): File? {
    if (spec != null) {
      return when (spec.source) {
        VisionModelSource.IMPORTED_FILE -> File(spec.location).takeIf { it.isFile && it.length() > 0L }
        VisionModelSource.BUNDLED_ASSET -> stageAssetModel(spec.location, "staged-${spec.id}.tflite")
      }
    }
    val dir = File(context.noBackupFilesDir, "models")
    val staged = File(dir, STAGED_FILE_NAME)
    if (staged.isFile && staged.length() > 0L) {
      return staged
    }
    return stageAssetModel(MODEL_ASSET_PATH, STAGED_FILE_NAME)
  }

  private fun stageAssetModel(assetPath: String, stagedName: String): File? {
    val dir = File(context.noBackupFilesDir, "models")
    val staged = File(dir, stagedName)
    if (staged.isFile && staged.length() > 0L) return staged
    return runCatching {
        context.assets.open(assetPath).use { input ->
          dir.mkdirs()
          val tmp = File("${staged.path}.tmp")
          tmp.outputStream().use { output -> input.copyTo(output) }
          if (!tmp.renameTo(staged)) {
            tmp.copyTo(staged, overwrite = true)
            tmp.delete()
          }
          staged
        }
      }
      .getOrNull()
  }

  private fun preprocessBitmap(bitmap: Bitmap) {
    ensureLetterboxResources(inputWidth, inputHeight)
    val lbBmp = letterboxBitmap ?: return
    val canvas = letterboxCanvas ?: return
    val lb = LetterboxTransform.compute(bitmap.width, bitmap.height, inputWidth, inputHeight)
    lastLetterbox = lb

    canvas.drawColor(LETTERBOX_BG)
    val drawnW = bitmap.width * lb.scale
    val drawnH = bitmap.height * lb.scale
    dstRectF.set(lb.padX, lb.padY, lb.padX + drawnW, lb.padY + drawnH)
    canvas.drawBitmap(bitmap, null, dstRectF, letterboxPaint)

    lbBmp.getPixels(pixelScratch, 0, inputWidth, 0, 0, inputWidth, inputHeight)
    val planeSize = inputWidth * inputHeight
    if (inputElementType == VisionTensorType.FLOAT32) {
      if (!isNchwInput) {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          val base = i * 3
          inputFloats[base] = ((p shr 16) and 0xFF) / 255.0f
          inputFloats[base + 1] = ((p shr 8) and 0xFF) / 255.0f
          inputFloats[base + 2] = (p and 0xFF) / 255.0f
        }
      } else {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          inputFloats[i] = ((p shr 16) and 0xFF) / 255.0f
          inputFloats[planeSize + i] = ((p shr 8) and 0xFF) / 255.0f
          inputFloats[planeSize * 2 + i] = (p and 0xFF) / 255.0f
        }
      }
    } else if (inputElementType == VisionTensorType.FLOAT16) {
      if (!isNchwInput) {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          val r = ((p shr 16) and 0xFF) / 255.0f
          val g = ((p shr 8) and 0xFF) / 255.0f
          val b = (p and 0xFF) / 255.0f
          val base = i * 6
          writeFloat16Le(inputBytes, base, r)
          writeFloat16Le(inputBytes, base + 2, g)
          writeFloat16Le(inputBytes, base + 4, b)
        }
      } else {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          val r = ((p shr 16) and 0xFF) / 255.0f
          val g = ((p shr 8) and 0xFF) / 255.0f
          val b = (p and 0xFF) / 255.0f
          writeFloat16Le(inputBytes, i * 2, r)
          writeFloat16Le(inputBytes, (planeSize + i) * 2, g)
          writeFloat16Le(inputBytes, (planeSize * 2 + i) * 2, b)
        }
      }
    } else {
      val isUint8 = inputElementType == VisionTensorType.UINT8
      val hasQuant = inputQuant.isQuantized
      val scale = inputQuant.primaryScale.takeIf { it > 0f } ?: (1f / 255f)
      val zp = if (hasQuant) inputQuant.primaryZeroPoint else if (isUint8) 0L else -128L

      if (!isNchwInput) {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          val r = ((p shr 16) and 0xFF) / 255.0f
          val g = ((p shr 8) and 0xFF) / 255.0f
          val b = (p and 0xFF) / 255.0f
          val base = i * 3
          inputBytes[base] = quantizeFloat(r, scale, zp, isUint8)
          inputBytes[base + 1] = quantizeFloat(g, scale, zp, isUint8)
          inputBytes[base + 2] = quantizeFloat(b, scale, zp, isUint8)
        }
      } else {
        for (i in 0 until planeSize) {
          val p = pixelScratch[i]
          val r = ((p shr 16) and 0xFF) / 255.0f
          val g = ((p shr 8) and 0xFF) / 255.0f
          val b = (p and 0xFF) / 255.0f
          inputBytes[i] = quantizeFloat(r, scale, zp, isUint8)
          inputBytes[planeSize + i] = quantizeFloat(g, scale, zp, isUint8)
          inputBytes[planeSize * 2 + i] = quantizeFloat(b, scale, zp, isUint8)
        }
      }
    }
  }

  private fun writeFloat16Le(dst: ByteArray, offset: Int, value: Float) {
    val bits = float32ToFloat16Bits(value)
    dst[offset] = (bits and 0xFF).toByte()
    dst[offset + 1] = ((bits ushr 8) and 0xFF).toByte()
  }

  private fun floatsToFloat16LeBytes(floats: FloatArray): ByteArray {
    val out = ByteArray(floats.size * 2)
    for (i in floats.indices) {
      writeFloat16Le(out, i * 2, floats[i])
    }
    return out
  }

  private fun float16LeBytesToFloats(bytes: ByteArray): FloatArray {
    val count = bytes.size / 2
    val out = FloatArray(count)
    for (i in 0 until count) {
      val lo = bytes[i * 2].toInt() and 0xFF
      val hi = bytes[i * 2 + 1].toInt() and 0xFF
      out[i] = float16BitsToFloat32((hi shl 8) or lo)
    }
    return out
  }

  private fun float32ToFloat16Bits(f: Float): Int {
    val bits = java.lang.Float.floatToIntBits(f)
    val sign = (bits ushr 16) and 0x8000
    var valBits = (bits and 0x7FFFFFFF) + 0x1000
    if (valBits >= 0x47800000) {
      return if ((bits and 0x7FFFFFFF) >= 0x47800000) {
        if (valBits < 0x7F800000) sign or 0x7C00 else sign or 0x7C00 or ((bits and 0x007FFFFF) ushr 13)
      } else {
        sign or 0x7BFF
      }
    }
    if (valBits >= 0x38800000) {
      return sign or ((valBits - 0x38000000) ushr 13)
    }
    if (valBits < 0x33000000) return sign
    valBits = (bits and 0x7FFFFFFF) ushr 23
    return sign or ((((bits and 0x007FFFFF) or 0x00800000) + (0x00800000 ushr (valBits - 102))) ushr (126 - valBits))
  }

  private fun float16BitsToFloat32(bits: Int): Float {
    val sign = (bits and 0x8000) shl 16
    val exp = (bits ushr 10) and 0x1F
    val mant = bits and 0x03FF
    return when (exp) {
      0 -> {
        if (mant == 0) java.lang.Float.intBitsToFloat(sign)
        else {
          var m = mant
          var e = -14
          while ((m and 0x0400) == 0) {
            m = m shl 1
            e--
          }
          m = m and 0x03FF
          java.lang.Float.intBitsToFloat(sign or ((e + 127) shl 23) or (m shl 13))
        }
      }
      31 -> java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
      else -> java.lang.Float.intBitsToFloat(sign or ((exp + 112) shl 23) or (mant shl 13))
    }
  }
}
