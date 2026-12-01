package com.autopilot.vision

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Zero-JNI FlatBuffer v3 binary inspector for `.tflite` files.
 * Extracts exact SignatureDefs, SubGraph[0] tensor shapes/dtypes/quantization,
 * built-in vs custom/Flex operator lists, and Ultralytics appended metadata/class names
 * BEFORE LiteRT CompiledModel compilation so `.pt`-exported models never fail due to
 * guessed tensor names, signature keys, or unquantized input writes.
 */
object TfliteFlatBufferInspector {

  private const val MAX_INSPECT_BYTES = 192 * 1024 * 1024

  fun inspectFile(file: File): TfliteModelInspectionReport {
    if (!file.isFile || file.length() < 16L) {
      return invalidReport("File missing or empty (${file.name})")
    }
    if (file.length() > MAX_INSPECT_BYTES) {
      return invalidReport("File exceeds 192 MB inspection cap")
    }
    return runCatching { inspectBytes(file.readBytes()) }.getOrElse { err ->
      invalidReport("Inspector read error: ${err.message}")
    }
  }

  fun inspectBytes(bytes: ByteArray): TfliteModelInspectionReport {
    if (bytes.size < 16) return invalidReport("Truncated .tflite buffer (${bytes.size} bytes)")
    val magic = String(bytes, 4, 4, Charsets.US_ASCII)
    if (magic != "TFL3") {
      return invalidReport("Missing 'TFL3' FlatBuffer magic header (found '$magic')")
    }

    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val rootTable = safeInt(bb, 0)
    if (rootTable <= 0 || rootTable >= bytes.size - 4) {
      return invalidReport("Corrupt FlatBuffer root offset $rootTable")
    }

    // Schema Model fields:
    // 0: version (uint32)
    // 1: operator_codes ([OperatorCode])
    // 2: subgraphs ([SubGraph])
    // 3: description (string)
    // 4: buffers ([Buffer])
    // 5: metadata_buffer ([int])
    // 6: metadata ([Metadata])
    // 7: signature_defs ([SignatureDef])
    val version = readUintField(bb, rootTable, 0, 3)

    val opCodes = parseOperatorCodes(bb, rootTable)
    val unsupportedOps =
      opCodes.filter { name ->
        name.startsWith("Flex", ignoreCase = true) ||
          name.startsWith("CUSTOM:", ignoreCase = true)
      }

    val subgraphOff = vectorTableAt(bb, rootTable, 2, 0)
    val allTensors =
      if (subgraphOff > 0) parseTensors(bb, subgraphOff) else emptyList()
    val sgInputIndices =
      if (subgraphOff > 0) readIntVectorField(bb, subgraphOff, 1) else IntArray(0)
    val sgOutputIndices =
      if (subgraphOff > 0) readIntVectorField(bb, subgraphOff, 2) else IntArray(0)

    val signatures = parseSignatureDefs(bb, rootTable)
    val primarySig = signatures.firstOrNull()

    val resolvedInputs =
      if (primarySig != null && primarySig.inputs.isNotEmpty()) {
        primarySig.inputs.mapNotNull { (sigName, tensorIdx) ->
          allTensors.getOrNull(tensorIdx)?.let { info ->
            if (sigName.isNotBlank()) info.copy(name = sigName) else info
          }
        }
      } else {
        sgInputIndices.toList().mapNotNull { idx -> allTensors.getOrNull(idx) }
      }

    val resolvedOutputs =
      if (primarySig != null && primarySig.outputs.isNotEmpty()) {
        primarySig.outputs.mapNotNull { (sigName, tensorIdx) ->
          allTensors.getOrNull(tensorIdx)?.let { info ->
            if (sigName.isNotBlank()) info.copy(name = sigName) else info
          }
        }
      } else {
        sgOutputIndices.toList().mapNotNull { idx -> allTensors.getOrNull(idx) }
      }

    val (hasZipMeta, embeddedLabels) = extractEmbeddedMetadataLabels(bytes)

    val summary = buildString {
      append("TFLite v$version")
      append(" · sig=${primarySig?.key ?: "<none>"}")
      if (resolvedInputs.isNotEmpty()) {
        append(" · in=${resolvedInputs.joinToString(",") { "${it.name}${it.shapeString()}:${it.elementType.name}" }}")
      }
      if (resolvedOutputs.isNotEmpty()) {
        append(" · out=${resolvedOutputs.joinToString(",") { "${it.name}${it.shapeString()}:${it.elementType.name}" }}")
      }
      if (unsupportedOps.isNotEmpty()) {
        append(" · CUSTOM/FLEX=${unsupportedOps.joinToString(",")}")
      }
    }

    return TfliteModelInspectionReport(
      isValidTfliteHeader = true,
      schemaVersion = version,
      signatureKey = primarySig?.key,
      inputs = resolvedInputs,
      outputs = resolvedOutputs,
      operatorNames = opCodes,
      unsupportedOps = unsupportedOps,
      embeddedLabels = embeddedLabels,
      diagnosticSummary = summary,
      hasAppendedMetadataZip = hasZipMeta,
    )
  }

  private fun invalidReport(msg: String) =
    TfliteModelInspectionReport(
      isValidTfliteHeader = false,
      schemaVersion = 0,
      signatureKey = null,
      inputs = emptyList(),
      outputs = emptyList(),
      operatorNames = emptyList(),
      unsupportedOps = emptyList(),
      embeddedLabels = emptyList(),
      diagnosticSummary = msg,
    )

  private data class ParsedSignature(
    val key: String,
    val inputs: List<Pair<String, Int>>,
    val outputs: List<Pair<String, Int>>,
  )

  private fun parseSignatureDefs(bb: ByteBuffer, rootTable: Int): List<ParsedSignature> {
    val count = vectorLength(bb, rootTable, 7)
    if (count <= 0) return emptyList()
    val result = ArrayList<ParsedSignature>(count)
    for (i in 0 until count) {
      val sigTable = vectorTableAt(bb, rootTable, 7, i)
      if (sigTable <= 0) continue
      // SignatureDef fields: 0: inputs [TensorMap], 1: outputs [TensorMap], 2: signature_key, 4: subgraph_index
      val key = readStringField(bb, sigTable, 2).orEmpty().ifBlank { "serving_default" }
      val inputs = parseTensorMaps(bb, sigTable, 0)
      val outputs = parseTensorMaps(bb, sigTable, 1)
      result.add(ParsedSignature(key, inputs, outputs))
    }
    return result
  }

  private fun parseTensorMaps(bb: ByteBuffer, sigTable: Int, field: Int): List<Pair<String, Int>> {
    val n = vectorLength(bb, sigTable, field)
    if (n <= 0) return emptyList()
    val list = ArrayList<Pair<String, Int>>(n)
    for (i in 0 until n) {
      val tm = vectorTableAt(bb, sigTable, field, i)
      if (tm <= 0) continue
      val name = readStringField(bb, tm, 0).orEmpty()
      val idx = readUintField(bb, tm, 1, -1)
      if (idx >= 0) list.add(name to idx)
    }
    return list
  }

  private fun parseOperatorCodes(bb: ByteBuffer, rootTable: Int): List<String> {
    val count = vectorLength(bb, rootTable, 1)
    if (count <= 0) return emptyList()
    val out = ArrayList<String>(count)
    for (i in 0 until count) {
      val op = vectorTableAt(bb, rootTable, 1, i)
      if (op <= 0) continue
      // 0: deprecated_builtin_code (int8), 1: custom_code (string), 3: builtin_code (int32)
      val deprecatedCode = readByteField(bb, op, 0, 0).toInt() and 0xFF
      val builtinCode = readIntField(bb, op, 3, deprecatedCode)
      val customCode = readStringField(bb, op, 1)
      val name =
        if (builtinCode == 32 && !customCode.isNullOrBlank()) {
          if (customCode.startsWith("Flex", ignoreCase = true)) customCode else "CUSTOM:$customCode"
        } else {
          builtinOpName(builtinCode)
        }
      out.add(name)
    }
    return out.distinct()
  }

  private fun parseTensors(bb: ByteBuffer, subgraphTable: Int): List<TfliteTensorInfo> {
    val count = vectorLength(bb, subgraphTable, 0)
    if (count <= 0) return emptyList()
    val list = ArrayList<TfliteTensorInfo>(count)
    for (i in 0 until count) {
      val t = vectorTableAt(bb, subgraphTable, 0, i)
      if (t <= 0) continue
      // Tensor fields: 0: shape [int], 1: type (int8/byte), 2: buffer, 3: name, 4: quantization
      val shape = readIntVectorField(bb, t, 0)
      val typeByte = readByteField(bb, t, 1, 0).toInt() and 0xFF
      val name = readStringField(bb, t, 3).orEmpty().ifBlank { "tensor_$i" }
      val quantTable = readTableField(bb, t, 4)
      val quant =
        if (quantTable > 0) {
          val scales = readFloatVectorField(bb, quantTable, 2)
          val zeroPoints = readLongVectorField(bb, quantTable, 3)
          TensorQuantization(scales = scales, zeroPoints = zeroPoints)
        } else {
          TensorQuantization()
        }
      list.add(
        TfliteTensorInfo(
          index = i,
          name = name,
          shape = shape,
          elementType = mapTensorType(typeByte),
          quantization = quant,
        )
      )
    }
    return list
  }

  private fun mapTensorType(code: Int): VisionTensorType =
    when (code) {
      0 -> VisionTensorType.FLOAT32
      1 -> VisionTensorType.FLOAT16
      2 -> VisionTensorType.INT32
      3 -> VisionTensorType.UINT8
      4 -> VisionTensorType.INT64
      6 -> VisionTensorType.BOOL
      9 -> VisionTensorType.INT8
      else -> VisionTensorType.FLOAT32
    }

  private fun extractEmbeddedMetadataLabels(bytes: ByteArray): Pair<Boolean, List<String>> {
    // Ultralytics & TFLite Metadata Writer append a ZIP archive (`PK\x03\x04`) at the end of `.tflite`.
    val zipOffset = findLastZipHeaderOffset(bytes)
    if (zipOffset < 0) return false to emptyList()
    val labels = mutableListOf<String>()
    runCatching {
      ZipInputStream(ByteArrayInputStream(bytes, zipOffset, bytes.size - zipOffset)).use { zis ->
        var entry = zis.nextEntry
        var guard = 0
        while (entry != null && guard++ < 32) {
          if (!entry.isDirectory) {
            val lower = entry.name.lowercase()
            if (lower.endsWith(".txt") || lower.endsWith(".json") || lower.contains("names") || lower.contains("label")) {
              val content = zis.readNBytesCompat(512 * 1024).toString(Charsets.UTF_8)
              if (lower.endsWith(".json") || content.trimStart().startsWith("{")) {
                parseLabelsFromJsonOrYaml(content, labels)
              } else {
                content.lineSequence()
                  .map { it.trim() }
                  .filter { it.isNotEmpty() && !it.startsWith("#") }
                  .forEach { line ->
                    val cleaned = line.substringAfter(':').trim().trim('\'', '"')
                    if (cleaned.isNotEmpty()) labels.add(cleaned)
                  }
              }
            }
          }
          if (labels.isNotEmpty()) break
          entry = zis.nextEntry
        }
      }
    }
    return true to labels
  }

  private fun parseLabelsFromJsonOrYaml(content: String, out: MutableList<String>) {
    runCatching {
      val root = JSONObject(content)
      val namesObj = root.optJSONObject("names")
      if (namesObj != null) {
        val sorted = namesObj.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
        sorted.forEach { k ->
          val v = namesObj.optString(k).trim()
          if (v.isNotEmpty()) out.add(v)
        }
        return
      }
      val labelsArr = root.optJSONArray("labels") ?: root.optJSONArray("names")
      if (labelsArr != null) {
        for (i in 0 until labelsArr.length()) {
          val v = labelsArr.optString(i).trim()
          if (v.isNotEmpty()) out.add(v)
        }
      }
    }
  }

  private fun findLastZipHeaderOffset(bytes: ByteArray): Int {
    // Search tail up to 2 MB for PK\x03\x04 local file header appended after FlatBuffer
    val startSearch = (bytes.size - 2 * 1024 * 1024).coerceAtLeast(16)
    for (i in startSearch until bytes.size - 4) {
      if (bytes[i] == 0x50.toByte() &&
        bytes[i + 1] == 0x4B.toByte() &&
        bytes[i + 2] == 0x03.toByte() &&
        bytes[i + 3] == 0x04.toByte()
      ) {
        return i
      }
    }
    return -1
  }

  private fun ZipInputStream.readNBytesCompat(maxBytes: Int): ByteArray {
    val buf = ByteArray(4096)
    val out = java.io.ByteArrayOutputStream()
    var total = 0
    while (total < maxBytes) {
      val n = read(buf, 0, minOf(buf.size, maxBytes - total))
      if (n <= 0) break
      out.write(buf, 0, n)
      total += n
    }
    return out.toByteArray()
  }

  // --- Low-level Bounds-Checked FlatBuffer Primitives ---

  private fun fieldOffset(bb: ByteBuffer, tablePos: Int, fieldId: Int): Int {
    if (tablePos < 4 || tablePos + 4 > bb.limit()) return 0
    val vtableOffset = safeInt(bb, tablePos)
    val vtablePos = tablePos - vtableOffset
    if (vtablePos < 0 || vtablePos + 4 > bb.limit()) return 0
    val vtableLen = safeShort(bb, vtablePos)
    val entryPos = vtablePos + 4 + fieldId * 2
    if (4 + fieldId * 2 >= vtableLen || entryPos + 2 > bb.limit()) return 0
    val rel = safeShort(bb, entryPos)
    return if (rel == 0) 0 else tablePos + rel
  }

  private fun readIntField(bb: ByteBuffer, tablePos: Int, fieldId: Int, default: Int): Int {
    val off = fieldOffset(bb, tablePos, fieldId)
    return if (off <= 0 || off + 4 > bb.limit()) default else bb.getInt(off)
  }

  private fun readUintField(bb: ByteBuffer, tablePos: Int, fieldId: Int, default: Int): Int =
    readIntField(bb, tablePos, fieldId, default)

  private fun readByteField(bb: ByteBuffer, tablePos: Int, fieldId: Int, default: Byte): Byte {
    val off = fieldOffset(bb, tablePos, fieldId)
    return if (off <= 0 || off + 1 > bb.limit()) default else bb.get(off)
  }

  private fun readTableField(bb: ByteBuffer, tablePos: Int, fieldId: Int): Int {
    val off = fieldOffset(bb, tablePos, fieldId)
    if (off <= 0 || off + 4 > bb.limit()) return 0
    val target = off + bb.getInt(off)
    return if (target in 4 until bb.limit()) target else 0
  }

  private fun readStringField(bb: ByteBuffer, tablePos: Int, fieldId: Int): String? {
    val off = fieldOffset(bb, tablePos, fieldId)
    if (off <= 0 || off + 4 > bb.limit()) return null
    val strPos = off + bb.getInt(off)
    if (strPos < 0 || strPos + 4 > bb.limit()) return null
    val len = bb.getInt(strPos)
    if (len < 0 || strPos + 4 + len > bb.limit()) return null
    val arr = ByteArray(len)
    for (i in 0 until len) arr[i] = bb.get(strPos + 4 + i)
    return String(arr, Charsets.UTF_8)
  }

  private fun vectorStart(bb: ByteBuffer, tablePos: Int, fieldId: Int): Int {
    val off = fieldOffset(bb, tablePos, fieldId)
    if (off <= 0 || off + 4 > bb.limit()) return 0
    val vecPos = off + bb.getInt(off)
    return if (vecPos in 0 until bb.limit() - 4) vecPos else 0
  }

  private fun vectorLength(bb: ByteBuffer, tablePos: Int, fieldId: Int): Int {
    val vecPos = vectorStart(bb, tablePos, fieldId)
    if (vecPos <= 0 || vecPos + 4 > bb.limit()) return 0
    return bb.getInt(vecPos).coerceIn(0, 65536)
  }

  private fun vectorTableAt(bb: ByteBuffer, tablePos: Int, fieldId: Int, index: Int): Int {
    val vecPos = vectorStart(bb, tablePos, fieldId)
    if (vecPos <= 0) return 0
    val len = bb.getInt(vecPos)
    if (index < 0 || index >= len) return 0
    val elemOff = vecPos + 4 + index * 4
    if (elemOff + 4 > bb.limit()) return 0
    val target = elemOff + bb.getInt(elemOff)
    return if (target in 4 until bb.limit()) target else 0
  }

  private fun readIntVectorField(bb: ByteBuffer, tablePos: Int, fieldId: Int): IntArray {
    val vecPos = vectorStart(bb, tablePos, fieldId)
    if (vecPos <= 0) return IntArray(0)
    val len = bb.getInt(vecPos).coerceIn(0, 4096)
    if (vecPos + 4 + len * 4 > bb.limit()) return IntArray(0)
    return IntArray(len) { idx -> bb.getInt(vecPos + 4 + idx * 4) }
  }

  private fun readFloatVectorField(bb: ByteBuffer, tablePos: Int, fieldId: Int): FloatArray {
    val vecPos = vectorStart(bb, tablePos, fieldId)
    if (vecPos <= 0) return FloatArray(0)
    val len = bb.getInt(vecPos).coerceIn(0, 4096)
    if (vecPos + 4 + len * 4 > bb.limit()) return FloatArray(0)
    return FloatArray(len) { idx -> bb.getFloat(vecPos + 4 + idx * 4) }
  }

  private fun readLongVectorField(bb: ByteBuffer, tablePos: Int, fieldId: Int): LongArray {
    val vecPos = vectorStart(bb, tablePos, fieldId)
    if (vecPos <= 0) return LongArray(0)
    val len = bb.getInt(vecPos).coerceIn(0, 4096)
    if (vecPos + 4 + len * 8 > bb.limit()) return LongArray(0)
    return LongArray(len) { idx -> bb.getLong(vecPos + 4 + idx * 8) }
  }

  private fun safeInt(bb: ByteBuffer, pos: Int): Int =
    if (pos >= 0 && pos + 4 <= bb.limit()) bb.getInt(pos) else 0

  private fun safeShort(bb: ByteBuffer, pos: Int): Int =
    if (pos >= 0 && pos + 2 <= bb.limit()) bb.getShort(pos).toInt() and 0xFFFF else 0

  private fun builtinOpName(code: Int): String =
    when (code) {
      0 -> "ADD"
      1 -> "AVERAGE_POOL_2D"
      2 -> "CONCATENATION"
      3 -> "CONV_2D"
      4 -> "DEPTHWISE_CONV_2D"
      6 -> "DEQUANTIZE"
      9 -> "FULLY_CONNECTED"
      14 -> "LOGISTIC"
      17 -> "MAX_POOL_2D"
      18 -> "MUL"
      19 -> "RELU"
      21 -> "RELU6"
      22 -> "RESHAPE"
      23 -> "RESIZE_BILINEAR"
      25 -> "SOFTMAX"
      32 -> "CUSTOM"
      34 -> "PAD"
      39 -> "TRANSPOSE"
      40 -> "MEAN"
      41 -> "SUB"
      42 -> "DIV"
      43 -> "SQUEEZE"
      45 -> "STRIDED_SLICE"
      49 -> "SPLIT"
      53 -> "CAST"
      65 -> "SLICE"
      77 -> "SHAPE"
      83 -> "PACK"
      88 -> "UNPACK"
      97 -> "RESIZE_NEAREST_NEIGHBOR"
      98 -> "LEAKY_RELU"
      117 -> "HARD_SWISH"
      163 -> "GELU"
      else -> "OP_$code"
    }
}
