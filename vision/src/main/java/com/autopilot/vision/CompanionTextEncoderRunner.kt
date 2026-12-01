package com.autopilot.vision

import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves text/class embeddings for dual-input YOLO-WORLD and YOLOE models using:
 * 1) A companion LiteRT text-encoder `.tflite` file (if bound),
 * 2) Pre-exported `.npy` (NumPy v1/v2 float32/float16), `.json`, or raw `.bin` embeddings, or
 * 3) Deterministic normalized subword-hashed CLIP-width projection fallback with honest diagnostic status.
 */
class CompanionTextEncoderRunner : AutoCloseable {

  enum class EmbeddingSourceMode(val label: String) {
    COMPANION_TFLITE("Companion Text-Encoder .tflite"),
    IMPORTED_EMBEDDINGS("Pre-Exported Embeddings File"),
    HASH_PROJECTION_FALLBACK("Deterministic Prompt Projection (Attach encoder/npy for semantic accuracy)"),
  }

  var activeMode: EmbeddingSourceMode = EmbeddingSourceMode.HASH_PROJECTION_FALLBACK
    private set

  private var textModel: CompiledModel? = null
  private var textModelPath: String? = null
  private var textReport: TfliteModelInspectionReport? = null

  private var cachedKey: String? = null
  private var cachedEmbeddings: FloatArray? = null
  private var cachedVocabDir: String? = null
  private var cachedVocabMap: Map<String, Int> = emptyMap()

  fun invalidateCache() {
    cachedKey = null
    cachedEmbeddings = null
  }

  fun resolveEmbeddings(
    classes: List<String>,
    numSlots: Int,
    embedDim: Int,
    config: OpenVocabPromptConfig,
    environment: Environment,
  ): FloatArray {
    val safeSlots = numSlots.coerceAtLeast(1)
    val safeDim = embedDim.coerceAtLeast(16)
    val cacheKey =
      "${safeSlots}x${safeDim}|${config.textEncoderPath.orEmpty()}|${config.embeddingFilePath.orEmpty()}|${classes.joinToString(",")}"
    val existing = cachedEmbeddings
    if (cacheKey == cachedKey && existing != null && existing.size == safeSlots * safeDim) {
      return existing
    }

    // 1. Try pre-exported .npy / .json / .bin embeddings file
    val embPath = config.embeddingFilePath
    if (!embPath.isNullOrBlank()) {
      val parsed = loadEmbeddingsFile(File(embPath), safeSlots, safeDim)
      if (parsed != null) {
        activeMode = EmbeddingSourceMode.IMPORTED_EMBEDDINGS
        cachedKey = cacheKey
        cachedEmbeddings = parsed
        return parsed
      }
    }

    // 2. Try companion LiteRT text encoder `.tflite`
    val encPath = config.textEncoderPath
    if (!encPath.isNullOrBlank()) {
      val encoded = runCompanionTextEncoder(File(encPath), classes, safeSlots, safeDim, environment)
      if (encoded != null) {
        activeMode = EmbeddingSourceMode.COMPANION_TFLITE
        cachedKey = cacheKey
        cachedEmbeddings = encoded
        return encoded
      }
    }

    // 3. Deterministic L2-normalized character n-gram projection (non-zero unit embeddings so graph runs deterministically)
    activeMode = EmbeddingSourceMode.HASH_PROJECTION_FALLBACK
    val fallback = buildDeterministicProjection(classes, safeSlots, safeDim)
    cachedKey = cacheKey
    cachedEmbeddings = fallback
    return fallback
  }

  private fun runCompanionTextEncoder(
    file: File,
    classes: List<String>,
    slots: Int,
    embedDim: Int,
    environment: Environment,
  ): FloatArray? {
    if (!file.isFile) return null
    return runCatching {
        if (textModel == null || textModelPath != file.absolutePath) {
          closeTextModel()
          textReport = TfliteFlatBufferInspector.inspectFile(file)
          textModel =
            CompiledModel.create(
              file.absolutePath,
              CompiledModel.Options(Accelerator.CPU),
              environment,
            )
          textModelPath = file.absolutePath
          loadOptionalSiblingVocab(file)
        }
        val model = textModel ?: return null
        val report = textReport
        val sig = report?.signatureKey
        val inputs = if (sig != null) model.createInputBuffers(sig) else model.createInputBuffers(0)
        val outputs = if (sig != null) model.createOutputBuffers(sig) else model.createOutputBuffers(0)
        try {
          if (inputs.isEmpty() || outputs.isEmpty()) return null
          val inInfo = report?.inputs?.firstOrNull()
          val inShape = inInfo?.shape ?: intArrayOf(1, 77)
          val seqLen = inShape.lastOrNull()?.coerceIn(4, 256) ?: 77
          val batchSize = if (inShape.size >= 2) inShape.first().coerceIn(1, slots) else 1
          val result = FloatArray(slots * embedDim)
          val activeLabels = classes.take(slots)

          if (batchSize >= slots) {
            writeTokensToBuffer(inputs[0], inInfo?.elementType ?: VisionTensorType.INT32, activeLabels, batchSize, seqLen)
            if (sig != null) model.run(inputs, outputs, sig) else model.run(inputs, outputs, 0)
            val rawOut = outputs[0].readFloat()
            val copyCount = minOf(rawOut.size, result.size)
            System.arraycopy(rawOut, 0, result, 0, copyCount)
          } else {
            for (i in activeLabels.indices) {
              writeTokensToBuffer(inputs[0], inInfo?.elementType ?: VisionTensorType.INT32, listOf(activeLabels[i]), 1, seqLen)
              if (sig != null) model.run(inputs, outputs, sig) else model.run(inputs, outputs, 0)
              val rawOut = outputs[0].readFloat()
              val rowLen = minOf(embedDim, rawOut.size)
              System.arraycopy(rawOut, 0, result, i * embedDim, rowLen)
            }
          }
          normalizeRows(result, slots, embedDim)
          result
        } finally {
          (inputs + outputs).forEach { runCatching { it.close() } }
        }
      }
      .getOrElse { err ->
        AutopilotLog.warn(SubsystemTag.VISION, "Companion text encoder error: ${err.message}")
        null
      }
  }

  private fun writeTokensToBuffer(
    buffer: com.google.ai.edge.litert.TensorBuffer,
    elementType: VisionTensorType,
    prompts: List<String>,
    batch: Int,
    seqLen: Int,
  ) {
    val total = batch * seqLen
    when (elementType) {
      VisionTensorType.INT64 -> {
        val tokens = LongArray(total)
        for (b in 0 until batch) {
          val p = prompts.getOrNull(b).orEmpty()
          encodeClipStyleTokens(p, seqLen) { pos, tok -> tokens[b * seqLen + pos] = tok.toLong() }
        }
        buffer.writeLong(tokens)
      }
      VisionTensorType.FLOAT32 -> {
        val floats = FloatArray(total)
        for (b in 0 until batch) {
          val p = prompts.getOrNull(b).orEmpty()
          encodeClipStyleTokens(p, seqLen) { pos, tok -> floats[b * seqLen + pos] = tok.toFloat() }
        }
        buffer.writeFloat(floats)
      }
      else -> {
        val tokens = IntArray(total)
        for (b in 0 until batch) {
          val p = prompts.getOrNull(b).orEmpty()
          encodeClipStyleTokens(p, seqLen) { pos, tok -> tokens[b * seqLen + pos] = tok }
        }
        buffer.writeInt(tokens)
      }
    }
  }

  private fun loadOptionalSiblingVocab(encoderFile: File) {
    val parent = encoderFile.parentFile ?: return
    val dirKey = parent.absolutePath
    if (dirKey == cachedVocabDir) return
    cachedVocabDir = dirKey
    val candidates = listOf(
      File(parent, "${encoderFile.nameWithoutExtension}_vocab.json"),
      File(parent, "vocab.json"),
    )
    val vocabFile = candidates.firstOrNull { it.isFile && it.length() in 2L..(8L * 1024L * 1024L) }
    cachedVocabMap =
      if (vocabFile == null) {
        emptyMap()
      } else {
        runCatching {
          val obj = JSONObject(vocabFile.readText())
          val map = HashMap<String, Int>(obj.length())
          val keys = obj.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            map[k.lowercase()] = obj.getInt(k)
          }
          map
        }.getOrDefault(emptyMap())
      }
  }

  private inline fun encodeClipStyleTokens(prompt: String, seqLen: Int, put: (Int, Int) -> Unit) {
    if (seqLen <= 0) return
    val cleaned = prompt.trim().lowercase()
    if (cleaned.isEmpty()) return
    // SOT = 49406, EOT = 49407 in OpenAI CLIP BPE conventions
    put(0, 49406)
    val words = Regex("[a-z0-9']+|[.,!?;:\\-]").findAll(cleaned).map { it.value }.toList()
    var cursor = 1
    for (w in words) {
      if (cursor >= seqLen - 1) break
      val vocabId = cachedVocabMap["$w</w>"] ?: cachedVocabMap[w]
      val tok = vocabId ?: ((w.hashCode() and 0x7FFF) % 48000 + 256)
      put(cursor++, tok)
    }
    if (cursor < seqLen) {
      put(cursor, 49407)
    }
  }

  internal fun loadEmbeddingsFile(file: File, slots: Int, embedDim: Int): FloatArray? {
    if (!file.isFile || file.length() <= 0L || file.length() > 64L * 1024L * 1024L) return null
    val lower = file.name.lowercase()
    return runCatching {
      val flat: FloatArray? =
        when {
          lower.endsWith(".npy") -> parseNpyFloatArray(file.readBytes())
          lower.endsWith(".json") -> parseJsonFloatArray(file.readText())
          else -> {
            val raw = file.readBytes()
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            FloatArray(raw.size / 4) { bb.getFloat() }
          }
        }
      if (flat == null || flat.isEmpty()) return null
      val out = FloatArray(slots * embedDim)
      System.arraycopy(flat, 0, out, 0, minOf(flat.size, out.size))
      normalizeRows(out, slots, embedDim)
      out
    }.getOrNull()
  }

  internal fun parseNpyFloatArray(bytes: ByteArray): FloatArray? {
    if (bytes.size < 12) return null
    // Magic: \x93NUMPY
    if (bytes[0] != 0x93.toByte() ||
      bytes[1] != 'N'.code.toByte() ||
      bytes[2] != 'U'.code.toByte() ||
      bytes[3] != 'M'.code.toByte() ||
      bytes[4] != 'P'.code.toByte() ||
      bytes[5] != 'Y'.code.toByte()
    ) {
      return null
    }
    val major = bytes[6].toInt() and 0xFF
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val headerLen: Int
    val headerOffset: Int
    if (major == 1) {
      headerLen = bb.getShort(8).toInt() and 0xFFFF
      headerOffset = 10
    } else if (major == 2 || major == 3) {
      headerLen = bb.getInt(8)
      headerOffset = 12
    } else {
      return null
    }
    if (headerLen <= 0 || headerLen > bytes.size - headerOffset) return null
    val dataOffset = headerOffset + headerLen
    if (dataOffset >= bytes.size) return null
    val header = String(bytes, headerOffset, headerLen, Charsets.US_ASCII)
    val lowerHeader = header.lowercase()
    // Reject unsupported Fortran memory layout or big-endian descriptors
    if (lowerHeader.contains("'fortran_order': true") || lowerHeader.contains("\"fortran_order\": true")) {
      return null
    }
    if (lowerHeader.contains("'>f") || lowerHeader.contains("\">f")) {
      return null
    }
    val isFloat16 = lowerHeader.contains("'<f2'") || lowerHeader.contains("\"<f2\"") || lowerHeader.contains("float16")
    val remaining = bytes.size - dataOffset
    bb.position(dataOffset)
    return if (isFloat16) {
      FloatArray(remaining / 2) { float16ToFloat32(bb.getShort().toInt() and 0xFFFF) }
    } else {
      FloatArray(remaining / 4) { bb.getFloat() }
    }
  }

  private fun parseJsonFloatArray(text: String): FloatArray? {
    val trimmed = text.trim()
    val values = mutableListOf<Float>()
    val rootArr =
      if (trimmed.startsWith("[")) JSONArray(trimmed)
      else JSONObject(trimmed).optJSONArray("embeddings") ?: return null

    fun flatten(arr: JSONArray) {
      for (i in 0 until arr.length()) {
        val elem = arr.get(i)
        if (elem is JSONArray) flatten(elem)
        else if (elem is Number) values.add(elem.toFloat())
      }
    }
    flatten(rootArr)
    return values.toFloatArray()
  }

  private fun buildDeterministicProjection(
    classes: List<String>,
    slots: Int,
    embedDim: Int,
  ): FloatArray {
    val out = FloatArray(slots * embedDim)
    val limit = minOf(classes.size, slots)
    for (r in 0 until limit) {
      val text = classes[r].trim().lowercase()
      if (text.isEmpty()) continue
      val base = r * embedDim
      for (idx in text.indices) {
        val trigram = text.substring(idx, minOf(idx + 3, text.length))
        val h = trigram.hashCode()
        val dim1 = (h and 0x7FFFFFFF) % embedDim
        val dim2 = ((h ushr 7) and 0x7FFFFFFF) % embedDim
        out[base + dim1] += 1.0f
        out[base + dim2] += if ((h and 1) == 0) 0.5f else -0.5f
      }
    }
    normalizeRows(out, slots, embedDim)
    return out
  }

  private fun normalizeRows(arr: FloatArray, rows: Int, dim: Int) {
    for (r in 0 until rows) {
      val base = r * dim
      var sq = 0f
      for (c in 0 until dim) {
        val v = arr[base + c]
        sq += v * v
      }
      if (sq > 1e-8f) {
        val inv = 1f / sqrt(sq)
        for (c in 0 until dim) arr[base + c] *= inv
      }
    }
  }

  private fun float16ToFloat32(bits: Int): Float {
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

  private fun closeTextModel() {
    runCatching { textModel?.close() }
    textModel = null
    textModelPath = null
    textReport = null
  }

  override fun close() {
    closeTextModel()
    invalidateCache()
  }
}
