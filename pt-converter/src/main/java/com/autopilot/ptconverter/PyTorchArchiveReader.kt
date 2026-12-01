package com.autopilot.ptconverter

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Isolated reader for PyTorch `.pt` / `.pth` / TorchScript ZIP checkpoints.
 * Enforces strict Zip-Slip and Zip-Bomb limits, parses pickled tensor graphs via [SafePickleVm],
 * decodes FP32/FP16/BF16 little-endian storages into float tensors, and extracts embedded class names
 * or TorchScript Python IR.
 */
object PyTorchArchiveReader {

  data class LoadedTensor(
    val name: String,
    val shape: List<Int>,
    val dtype: String,
    val data: FloatArray,
  ) {
    val elementCount: Long get() = shape.fold(1L) { a, b -> a * b.coerceAtLeast(1) }
  }

  data class ParsedPtArchive(
    val fileName: String,
    val fileSizeBytes: Long,
    val detectedFormat: String,
    val familyHint: String,
    val tensors: LinkedHashMap<String, LoadedTensor>,
    val classNames: Map<Int, String>,
    val torchScriptSources: Map<String, String>,
    val issues: List<String>,
  )

  fun inspectOnly(archiveFile: File, maxMb: Int = 256): PtArchiveInspection {
    val parsed = readArchive(archiveFile, maxMb = maxMb, loadRawStorages = false)
    val paramCount = parsed.tensors.values.sumOf { it.elementCount }
    val samples =
      parsed.tensors.values.take(18).map { t ->
        PtTensorInfo(t.name, t.shape, t.dtype, t.elementCount)
      }
    val convertible =
      parsed.tensors.isNotEmpty() &&
        parsed.issues.none { it.startsWith("FATAL:") }
    return PtArchiveInspection(
      fileName = parsed.fileName,
      fileSizeBytes = parsed.fileSizeBytes,
      detectedFormat = parsed.detectedFormat,
      familyHint = parsed.familyHint,
      tensorCount = parsed.tensors.size,
      parameterCount = paramCount,
      hasTorchScriptCode = parsed.torchScriptSources.isNotEmpty(),
      classNames = parsed.classNames,
      sampleTensors = samples,
      issues = parsed.issues,
      canAttemptConversion = convertible,
    )
  }

  fun readArchive(
    archiveFile: File,
    maxMb: Int = 256,
    loadRawStorages: Boolean = true,
  ): ParsedPtArchive {
    val issues = mutableListOf<String>()
    if (!archiveFile.isFile || archiveFile.length() < 16L) {
      return ParsedPtArchive(
        fileName = archiveFile.name,
        fileSizeBytes = archiveFile.length(),
        detectedFormat = "Invalid",
        familyHint = "Unknown",
        tensors = LinkedHashMap(),
        classNames = emptyMap(),
        torchScriptSources = emptyMap(),
        issues = listOf("FATAL: Archive missing or smaller than 16 bytes"),
      )
    }

    val maxBytes = maxMb.toLong().coerceIn(8L, 512L) * 1024L * 1024L
    if (archiveFile.length() > maxBytes) {
      return ParsedPtArchive(
        fileName = archiveFile.name,
        fileSizeBytes = archiveFile.length(),
        detectedFormat = "Oversized",
        familyHint = "Unknown",
        tensors = LinkedHashMap(),
        classNames = emptyMap(),
        torchScriptSources = emptyMap(),
        issues = listOf("FATAL: File exceeds sandbox size limit (${maxMb} MB)"),
      )
    }

    val header = ByteArray(4)
    archiveFile.inputStream().use { it.read(header) }
    val isZip =
      header[0] == 0x50.toByte() &&
        header[1] == 0x4B.toByte() &&
        header[2] == 0x03.toByte() &&
        header[3] == 0x04.toByte()

    val pickleBlobs = LinkedHashMap<String, ByteArray>()
    val storageBlobs = LinkedHashMap<String, ByteArray>()
    val codeBlobs = LinkedHashMap<String, String>()
    var metadataJson: String? = null

    if (isZip) {
      var totalRead = 0L
      val maxUncompressed = maxBytes * 2L
      try {
        ZipInputStream(archiveFile.inputStream().buffered()).use { zis ->
          var entry = zis.nextEntry
          var entryGuard = 0
          while (entry != null && entryGuard++ < 4096) {
            val rawName = entry.name
            if (rawName.contains("..") || rawName.startsWith("/") || rawName.startsWith("\\")) {
              issues.add("FATAL: Blocked unsafe Zip-Slip path '$rawName'")
              break
            }
            if (!entry.isDirectory) {
              val remaining = (maxUncompressed - totalRead).coerceAtMost(128L * 1024L * 1024L).toInt()
              if (remaining <= 0) {
                issues.add("FATAL: Exceeded uncompressed sandbox cap (${maxMb * 2} MB)")
                break
              }
              val norm = rawName.trimStart('.', '/')
              val wantBytes =
                norm.endsWith(".pkl") ||
                  norm.endsWith(".py") ||
                  norm.endsWith("metadata.json") ||
                  (loadRawStorages && norm.contains("/data/"))
              if (wantBytes) {
                val data = readZipEntryCapped(zis, remaining)
                totalRead += data.size.toLong()
                when {
                  norm.endsWith(".pkl") -> pickleBlobs[norm] = data
                  norm.endsWith(".py") -> codeBlobs[norm] = data.toString(Charsets.UTF_8)
                  norm.endsWith("metadata.json") -> metadataJson = data.toString(Charsets.UTF_8)
                  norm.contains("/data/") -> {
                    val key = norm.substringAfterLast("/data/")
                    storageBlobs[key] = data
                  }
                }
              }
            }
            entry = zis.nextEntry
          }
        }
      } catch (t: Throwable) {
        issues.add("FATAL: Corrupt ZIP container: ${t.message}")
      }
    } else {
      // Legacy single-pickle file fallback
      runCatching {
        val raw = archiveFile.readBytes()
        pickleBlobs["legacy_data.pkl"] = raw
      }.onFailure { err ->
        issues.add("FATAL: Unable to read legacy pickle: ${err.message}")
      }
    }

    val formatLabel =
      when {
        !isZip -> "Legacy Pickle (Unsupported external storages)"
        codeBlobs.isNotEmpty() -> "TorchScript ZIP (.pt)"
        pickleBlobs.keys.any { it.endsWith("data.pkl") } -> "PyTorch ZIP Checkpoint (.pt)"
        else -> "Unknown ZIP"
      }

    val tensorMap = LinkedHashMap<String, LoadedTensor>()
    val classNames = LinkedHashMap<Int, String>()
    var detectedArchHint = ""

    metadataJson?.let { parseClassNamesFromMetadata(it, classNames) }

    val orderedPickles =
      pickleBlobs.entries.sortedBy { (k, _) ->
        when {
          k.endsWith("constants.pkl") -> 0
          k.endsWith("data.pkl") -> 1
          else -> 2
        }
      }

    for ((pklName, pklBytes) in orderedPickles) {
      val root =
        runCatching { SafePickleVm.load(pklBytes) }
          .onFailure { err -> issues.add("Pickle '$pklName' warning: ${err.message}") }
          .getOrNull() ?: continue

      extractFromPickledRoot(
        node = root,
        prefix = "",
        storageBlobs = storageBlobs,
        loadData = loadRawStorages,
        outTensors = tensorMap,
        outClassNames = classNames,
        archHintCallback = { hint -> if (detectedArchHint.isBlank()) detectedArchHint = hint },
      )
    }

    val familyHint =
      inferFamilyHint(
        fileName = archiveFile.name,
        tensorNames = tensorMap.keys,
        torchScriptSources = codeBlobs,
        archHint = detectedArchHint,
        numClasses = classNames.size,
      )

    if (tensorMap.isEmpty() && issues.none { it.startsWith("FATAL:") }) {
      issues.add("No PyTorch tensor descriptors extracted from checkpoint")
    }

    return ParsedPtArchive(
      fileName = archiveFile.name,
      fileSizeBytes = archiveFile.length(),
      detectedFormat = formatLabel,
      familyHint = familyHint,
      tensors = tensorMap,
      classNames = classNames,
      torchScriptSources = codeBlobs,
      issues = issues,
    )
  }

  private fun extractFromPickledRoot(
    node: Any?,
    prefix: String,
    storageBlobs: Map<String, ByteArray>,
    loadData: Boolean,
    outTensors: MutableMap<String, LoadedTensor>,
    outClassNames: MutableMap<Int, String>,
    archHintCallback: (String) -> Unit,
    depth: Int = 0,
  ) {
    if (node == null || depth > 18) return
    when (node) {
      is SafePickleVm.TorchTensorDesc -> {
        val name = prefix.ifBlank { "tensor_${outTensors.size}" }
        val data =
          if (loadData) decodeStorage(node, storageBlobs) else FloatArray(0)
        outTensors[name] =
          LoadedTensor(
            name = name,
            shape = node.shape,
            dtype = node.storage.dtype,
            data = data,
          )
      }
      is Map<*, *> -> {
        for ((k, v) in node) {
          val keyStr = k?.toString() ?: continue
          if (keyStr == "names" && v is Map<*, *>) {
            for ((idxObj, labelObj) in v) {
              val idx = (idxObj as? Number)?.toInt() ?: idxObj?.toString()?.toIntOrNull()
              val lbl = labelObj?.toString()?.trim()
              if (idx != null && !lbl.isNullOrEmpty()) outClassNames[idx] = lbl
            }
          } else if (keyStr == "names" && v is List<*>) {
            v.forEachIndexed { idx, labelObj ->
              val lbl = labelObj?.toString()?.trim()
              if (!lbl.isNullOrEmpty()) outClassNames[idx] = lbl
            }
          }
          val nextPrefix =
            when {
              prefix.isBlank() && (keyStr == "state_dict" || keyStr == "model" || keyStr == "ema") -> ""
              prefix.isBlank() -> keyStr
              keyStr == "_parameters" || keyStr == "_buffers" || keyStr == "_modules" -> prefix
              else -> "$prefix.$keyStr"
            }
          extractFromPickledRoot(v, nextPrefix, storageBlobs, loadData, outTensors, outClassNames, archHintCallback, depth + 1)
        }
      }
      is SafePickleVm.GenericObject -> {
        if (node.className.contains("yolo", ignoreCase = true) ||
          node.className.contains("ultralytics", ignoreCase = true)
        ) {
          archHintCallback(node.className)
        }
        val nestedMap =
          node.state["model"]
            ?: node.state["_modules"]
            ?: node.state
        extractFromPickledRoot(
          node.state,
          prefix,
          storageBlobs,
          loadData,
          outTensors,
          outClassNames,
          archHintCallback,
          depth + 1,
        )
        if (nestedMap !== node.state) {
          extractFromPickledRoot(nestedMap, prefix, storageBlobs, loadData, outTensors, outClassNames, archHintCallback, depth + 1)
        }
      }
      is List<*> -> {
        if (node.size <= 512) {
          node.forEachIndexed { idx, child ->
            if (child is SafePickleVm.TorchTensorDesc || child is SafePickleVm.GenericObject || child is Map<*, *>) {
              val next = if (prefix.isBlank()) "$idx" else "$prefix.$idx"
              extractFromPickledRoot(child, next, storageBlobs, loadData, outTensors, outClassNames, archHintCallback, depth + 1)
            }
          }
        }
      }
    }
  }

  private fun decodeStorage(
    desc: SafePickleVm.TorchTensorDesc,
    storageBlobs: Map<String, ByteArray>,
  ): FloatArray {
    val raw = storageBlobs[desc.storage.key] ?: return FloatArray(0)
    val count = desc.shape.fold(1L) { a, b -> a * b.coerceAtLeast(1) }.toInt().coerceIn(0, 64_000_000)
    if (count == 0) return FloatArray(0)
    val dtype = desc.storage.dtype
    val elemBytes =
      when {
        dtype.contains("Double", ignoreCase = true) || dtype.contains("Long", ignoreCase = true) -> 8
        dtype.contains("Half", ignoreCase = true) ||
          dtype.contains("BFloat16", ignoreCase = true) ||
          dtype.contains("Short", ignoreCase = true) -> 2
        dtype.contains("Byte", ignoreCase = true) || dtype.contains("Bool", ignoreCase = true) -> 1
        else -> 4
      }
    val startByte = desc.storageOffset * elemBytes
    val availElems = ((raw.size - startByte) / elemBytes).coerceIn(0, count)
    val out = FloatArray(count)
    val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)

    for (i in 0 until availElems) {
      val off = startByte + i * elemBytes
      out[i] =
        when {
          dtype.contains("BFloat16", ignoreCase = true) -> {
            val bits16 = bb.getShort(off).toInt() and 0xFFFF
            Float.fromBits(bits16 shl 16)
          }
          dtype.contains("Half", ignoreCase = true) -> float16BitsToFloat(bb.getShort(off).toInt() and 0xFFFF)
          dtype.contains("Double", ignoreCase = true) -> bb.getDouble(off).toFloat()
          dtype.contains("Long", ignoreCase = true) -> bb.getLong(off).toFloat()
          dtype.contains("Int", ignoreCase = true) -> bb.getInt(off).toFloat()
          dtype.contains("Short", ignoreCase = true) -> bb.getShort(off).toFloat()
          dtype.contains("Byte", ignoreCase = true) || dtype.contains("Bool", ignoreCase = true) ->
            (bb.get(off).toInt() and 0xFF).toFloat()
          else -> bb.getFloat(off)
        }
    }
    return out
  }

  private fun float16BitsToFloat(h: Int): Float {
    val sign = (h and 0x8000) shl 16
    val exp = (h ushr 10) and 0x1F
    val mant = h and 0x03FF
    val bits =
      when {
        exp == 0 -> {
          if (mant == 0) sign
          else {
            var m = mant
            var e = -1
            while ((m and 0x0400) == 0) {
              m = m shl 1
              e--
            }
            m = m and 0x03FF
            val e32 = 127 - 15 + 1 + e
            sign or (e32 shl 23) or (m shl 13)
          }
        }
        exp == 31 -> sign or 0x7F800000 or (mant shl 13)
        else -> sign or ((exp - 15 + 127) shl 23) or (mant shl 13)
      }
    return Float.fromBits(bits)
  }

  private fun parseClassNamesFromMetadata(json: String, out: MutableMap<Int, String>) {
    runCatching {
      val root = JSONObject(json)
      val names = root.optJSONObject("names") ?: return
      names.keys().forEach { k ->
        val idx = k.toIntOrNull()
        val v = names.optString(k).trim()
        if (idx != null && v.isNotEmpty()) out[idx] = v
      }
    }
  }

  private fun inferFamilyHint(
    fileName: String,
    tensorNames: Set<String>,
    torchScriptSources: Map<String, String>,
    archHint: String,
    numClasses: Int,
  ): String {
    val lower = fileName.lowercase()
    val hasYoloLayers = tensorNames.any { it.startsWith("model.0.") || it.contains(".cv1.") || it.contains(".dfl.") }
    val hasProto = tensorNames.any { it.contains("proto") }
    return when {
      lower.contains("yoloe") -> if (hasProto) "YOLOE Seg" else "YOLOE Det"
      lower.contains("yolo") && lower.contains("world") -> "YOLO-WORLD"
      lower.contains("yolo26") -> if (hasProto) "YOLO26-Seg" else "YOLO26"
      lower.contains("yolo11") || lower.contains("yolov11") -> "YOLO11"
      hasYoloLayers && hasProto -> "Ultralytics YOLO Seg ($numClasses cls)"
      hasYoloLayers -> "Ultralytics YOLO ($numClasses cls)"
      torchScriptSources.isNotEmpty() -> "TorchScript Graph"
      archHint.isNotBlank() -> archHint.substringAfterLast('.')
      else -> "PyTorch StateDict"
    }
  }

  private fun readZipEntryCapped(zis: ZipInputStream, maxBytes: Int): ByteArray {
    val buf = ByteArray(16 * 1024)
    val out = java.io.ByteArrayOutputStream()
    var total = 0
    while (total < maxBytes) {
      val n = zis.read(buf, 0, minOf(buf.size, maxBytes - total))
      if (n <= 0) break
      out.write(buf, 0, n)
      total += n
    }
    return out.toByteArray()
  }
}
