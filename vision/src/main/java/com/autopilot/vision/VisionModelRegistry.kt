package com.autopilot.vision

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import java.io.File

/**
 * Shared dynamic YOLO / YOLOE / YOLO-WORLD LiteRT model registry used by both
 * production flight CV and Vision Benchmark Studio. Discovers actual `.tflite`
 * models in `assets/models/` and `noBackupFilesDir/models/`, inspects FlatBuffer
 * signatures/tensors/embedded labels, and seeds per-model open-vocab prompt configs.
 */
object VisionModelRegistry {

  private const val ASSET_DIR = "models"
  private const val LOCAL_DIR = "models"

  fun modelsDir(context: Context): File =
    File(context.noBackupFilesDir, LOCAL_DIR).apply { mkdirs() }

  fun discoverModels(context: Context): List<VisionModelSpec> {
    val specs = linkedMapOf<String, VisionModelSpec>()

    // 1. Discover bundled asset `.tflite` models
    runCatching {
      context.assets.list(ASSET_DIR)?.filter { it.endsWith(".tflite", ignoreCase = true) }?.forEach { fileName ->
        val assetPath = "$ASSET_DIR/$fileName"
        val size =
          runCatching { context.assets.openFd(assetPath).use { it.length } }
            .getOrElse {
              runCatching { context.assets.open(assetPath).use { it.available().toLong() } }.getOrDefault(0L)
            }
        val id = normalizeModelId(fileName)
        specs[id] = buildSpecFromName(fileName, id, VisionModelSource.BUNDLED_ASSET, assetPath, size, null)
      }
    }

    // 2. Discover imported / staged `.tflite` models in noBackupFilesDir/models
    runCatching {
      val dir = modelsDir(context)
      dir.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".tflite", ignoreCase = true) && it.length() > 0L }
        ?.sortedBy { it.name.lowercase() }
        ?.forEach { file ->
          val id = normalizeModelId(file.name)
          val report = TfliteFlatBufferInspector.inspectFile(file)
          val spec =
            buildSpecFromName(
              fileName = file.name,
              id = id,
              source = VisionModelSource.IMPORTED_FILE,
              location = file.absolutePath,
              fileSizeBytes = file.length(),
              report = report,
            )
          specs[id] = spec
          if (report.embeddedLabels.isNotEmpty()) {
            val existing = OpenVocabConfigStore.load(context, id)
            if (existing.classes.isEmpty()) {
              OpenVocabConfigStore.save(
                context,
                existing.copy(
                  classes = report.embeddedLabels,
                  activePresetName = "Embedded Metadata",
                ),
              )
            }
          }
        }
    }

    return specs.values.toList()
  }

  fun findById(context: Context, modelId: String?): VisionModelSpec? {
    val all = discoverModels(context)
    if (modelId.isNullOrBlank()) return all.firstOrNull()
    return all.firstOrNull { it.id == modelId } ?: all.firstOrNull()
  }

  fun importModelFromUri(
    context: Context,
    uri: Uri,
    explicitFileName: String? = null,
  ): VisionModelSpec? {
    return runCatching {
        val resolvedName = sanitizeTfliteFileName(explicitFileName ?: queryDisplayName(context, uri))
        val dir = modelsDir(context)
        val target = File(dir, resolvedName)
        val tmp = File("${target.path}.tmp")
        context.contentResolver.openInputStream(uri)?.use { input ->
          tmp.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        if (tmp.length() <= 0L) {
          tmp.delete()
          return null
        }
        if (!tmp.renameTo(target)) {
          tmp.copyTo(target, overwrite = true)
          tmp.delete()
        }
        val id = normalizeModelId(target.name)
        val report = TfliteFlatBufferInspector.inspectFile(target)
        val spec =
          buildSpecFromName(
            fileName = target.name,
            id = id,
            source = VisionModelSource.IMPORTED_FILE,
            location = target.absolutePath,
            fileSizeBytes = target.length(),
            report = report,
          )
        if (report.embeddedLabels.isNotEmpty()) {
          val existing = OpenVocabConfigStore.load(context, id)
          if (existing.classes.isEmpty()) {
            OpenVocabConfigStore.save(
              context,
              existing.copy(
                classes = report.embeddedLabels,
                activePresetName = "Embedded Metadata",
              ),
            )
          }
        } else if (spec.supportsOpenVocab) {
          val existing = OpenVocabConfigStore.load(context, id)
          if (existing.classes.isEmpty()) {
            OpenVocabConfigStore.save(
              context,
              existing.copy(
                classes = OpenVocabPresets.DRONE_AND_OBSTACLES,
                activePresetName = "Drone & Obstacles",
              ),
            )
          }
        }
        spec
      }
      .getOrElse { err ->
        AutopilotLog.error(SubsystemTag.VISION, "Failed to import .tflite model: ${err.message}")
        null
      }
  }

  fun importLocalFile(context: Context, sourceFile: File, explicitFileName: String? = null): VisionModelSpec? {
    if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
    return runCatching {
      val resolvedName = sanitizeTfliteFileName(explicitFileName ?: sourceFile.name)
      val target = File(modelsDir(context), resolvedName)
      if (sourceFile.canonicalPath != target.canonicalPath) {
        sourceFile.copyTo(target, overwrite = true)
      }
      val id = normalizeModelId(target.name)
      val report = TfliteFlatBufferInspector.inspectFile(target)
      val spec =
        buildSpecFromName(
          fileName = target.name,
          id = id,
          source = VisionModelSource.IMPORTED_FILE,
          location = target.absolutePath,
          fileSizeBytes = target.length(),
          report = report,
        )
      if (report.embeddedLabels.isNotEmpty()) {
        val existing = OpenVocabConfigStore.load(context, id)
        if (existing.classes.isEmpty()) {
          OpenVocabConfigStore.save(
            context,
            existing.copy(classes = report.embeddedLabels, activePresetName = "Embedded Metadata"),
          )
        }
      }
      spec
    }.getOrNull()
  }

  private fun buildSpecFromName(
    fileName: String,
    id: String,
    source: VisionModelSource,
    location: String,
    fileSizeBytes: Long,
    report: TfliteModelInspectionReport?,
  ): VisionModelSpec {
    var family = inferModelFamily(fileName)
    var postMode = inferPostprocessMode(fileName)

    var width = 640
    var height = 640
    var dtype = VisionTensorType.FLOAT32
    var numClasses = 80
    var supportsSeg = family == VisionModelFamily.YOLOE_SEG || fileName.lowercase().contains("-seg")
    var supportsOpenVocab =
      family == VisionModelFamily.YOLO_WORLD ||
        family == VisionModelFamily.YOLOE_DET ||
        family == VisionModelFamily.YOLOE_SEG ||
        family == VisionModelFamily.YOLOE_PROMPT_FREE

    val tasks = LinkedHashSet<VisionTaskType>()

    if (report != null && report.isValidTfliteHeader) {
      val imageInput = report.inputs.firstOrNull { it.shape.size == 4 } ?: report.inputs.firstOrNull()
      if (imageInput != null && imageInput.shape.size == 4) {
        val s = imageInput.shape
        if (s[1] == 3 && s[2] > 3 && s[3] > 3) {
          height = s[2]
          width = s[3]
        } else if (s[3] == 3 && s[1] > 3 && s[2] > 3) {
          height = s[1]
          width = s[2]
        } else if (s[1] > 3 && s[2] > 3) {
          height = s[1]
          width = s[2]
        }
        dtype = imageInput.elementType
      }
      if (report.hasMultiInputOpenVocab && family == VisionModelFamily.AUTO) {
        family = VisionModelFamily.YOLO_WORLD
        postMode = YoloPostprocessMode.YOLO_WORLD_NMS
        supportsOpenVocab = true
      }

      val primaryOut = report.outputs.firstOrNull()?.shape
      if (report.hasSegmentationPrototypes) {
        supportsSeg = true
        tasks.add(VisionTaskType.INSTANCE_SEG)
        tasks.add(VisionTaskType.DETECTION)
        if (family == VisionModelFamily.YOLOE_DET || family == VisionModelFamily.AUTO) {
          family = VisionModelFamily.YOLOE_SEG
        }
        if (postMode == YoloPostprocessMode.AUTO || postMode == YoloPostprocessMode.YOLOE_DET_NMS) {
          postMode = YoloPostprocessMode.YOLOE_SEG_NMS
        }
      } else if (primaryOut != null && primaryOut.size == 2 && primaryOut[0] == 1 && primaryOut[1] in 2..2000 && report.outputs.size == 1) {
        if (family == VisionModelFamily.AUTO) family = VisionModelFamily.YOLO_CLASSIFY
        if (postMode == YoloPostprocessMode.AUTO) postMode = YoloPostprocessMode.YOLO_CLASSIFY
        tasks.add(VisionTaskType.CLASSIFICATION)
        numClasses = primaryOut[1]
      } else if (primaryOut != null && primaryOut.size == 4 && report.outputs.size == 1) {
        val d1 = primaryOut[1]
        val d2 = primaryOut[2]
        val d3 = primaryOut[3]
        if ((d3 == 1 && d1 >= 32 && d2 >= 32) || (d1 == 1 && d2 >= 32 && d3 >= 32)) {
          if (family == VisionModelFamily.AUTO) family = VisionModelFamily.YOLO_DEPTH
          if (postMode == YoloPostprocessMode.AUTO) postMode = YoloPostprocessMode.DEPTH_ESTIMATION
          tasks.add(VisionTaskType.DEPTH)
          numClasses = 1
        } else if ((d3 in 2..200 && d1 >= 16 && d2 >= 16) || (d1 in 2..200 && d2 >= 16 && d3 >= 16)) {
          if (family == VisionModelFamily.AUTO) family = VisionModelFamily.YOLO_SEMANTIC_SEG
          if (postMode == YoloPostprocessMode.AUTO) postMode = YoloPostprocessMode.SEMANTIC_SEG
          tasks.add(VisionTaskType.SEMANTIC_SEG)
          numClasses = if (d3 in 2..200) d3 else d1
        }
      } else if (report.outputs.size >= 3 && postMode == YoloPostprocessMode.AUTO) {
        postMode = YoloPostprocessMode.YOLO_SPLIT_HEADS
        tasks.add(VisionTaskType.DETECTION)
      }

      if (primaryOut != null && primaryOut.size >= 3 && VisionTaskType.DEPTH !in tasks && VisionTaskType.SEMANTIC_SEG !in tasks) {
        val d1 = primaryOut[primaryOut.size - 2]
        val d2 = primaryOut.last()
        val ch = minOf(d1, d2)
        val anchors = maxOf(d1, d2)
        if ((ch == 56 || ch == 55 || ch == 57) && anchors >= 100 && postMode == YoloPostprocessMode.AUTO) {
          family = VisionModelFamily.YOLO_POSE
          postMode = YoloPostprocessMode.YOLO_POSE_NMS
          tasks.add(VisionTaskType.POSE)
          tasks.add(VisionTaskType.DETECTION)
          numClasses = 1
        } else {
          val maskOffset = if (supportsSeg) 32 else 0
          numClasses =
            when {
              d2 == 6 -> report.embeddedLabels.size.takeIf { it > 0 } ?: 80
              d1 in 5..4096 && d2 > d1 -> (d1 - 4 - maskOffset).coerceAtLeast(1)
              d2 in 5..4096 && d1 > d2 -> (d2 - 4 - maskOffset).coerceAtLeast(1)
              else -> report.embeddedLabels.size.takeIf { it > 0 } ?: 80
            }
        }
      } else if (report.embeddedLabels.isNotEmpty() && tasks.isEmpty()) {
        numClasses = report.embeddedLabels.size
      }
    }

    when (family) {
      VisionModelFamily.YOLO_OBB -> {
        tasks.add(VisionTaskType.OBB)
        tasks.add(VisionTaskType.DETECTION)
      }
      VisionModelFamily.YOLO_POSE -> {
        tasks.add(VisionTaskType.POSE)
        tasks.add(VisionTaskType.DETECTION)
      }
      VisionModelFamily.YOLO_CLASSIFY -> tasks.add(VisionTaskType.CLASSIFICATION)
      VisionModelFamily.YOLO_DEPTH -> tasks.add(VisionTaskType.DEPTH)
      VisionModelFamily.YOLO_SEMANTIC_SEG -> tasks.add(VisionTaskType.SEMANTIC_SEG)
      VisionModelFamily.YOLOE_SEG -> {
        tasks.add(VisionTaskType.INSTANCE_SEG)
        tasks.add(VisionTaskType.DETECTION)
      }
      else -> {
        if (supportsSeg) tasks.add(VisionTaskType.INSTANCE_SEG)
        if (tasks.isEmpty()) tasks.add(VisionTaskType.DETECTION)
      }
    }

    return VisionModelSpec(
      id = id,
      displayName = formatDisplayName(fileName),
      source = source,
      location = location,
      fileSizeBytes = fileSizeBytes,
      inputWidth = width,
      inputHeight = height,
      tensorType = dtype,
      postprocessMode = postMode,
      family = family,
      numClasses = numClasses,
      supportsOpenVocab = supportsOpenVocab,
      supportsSegmentation = supportsSeg,
      supportedTasks = tasks.toSet(),
      inspectionSummary = report?.diagnosticSummary.orEmpty(),
    )
  }

  internal fun normalizeModelId(fileName: String): String {
    val base = fileName.removeSuffix(".tflite").removePrefix("v1-").lowercase()
    return base.replace(Regex("[^a-z0-9_.-]"), "_")
  }

  internal fun inferModelFamily(fileName: String): VisionModelFamily {
    val lower = fileName.lowercase()
    return when {
      lower.contains("yoloe") && (lower.contains("pf") || lower.contains("prompt_free") || lower.contains("prompt-free")) ->
        VisionModelFamily.YOLOE_PROMPT_FREE
      lower.contains("yoloe") && lower.contains("seg") -> VisionModelFamily.YOLOE_SEG
      lower.contains("yoloe") -> VisionModelFamily.YOLOE_DET
      lower.contains("world") -> VisionModelFamily.YOLO_WORLD
      lower.contains("-obb") || lower.contains("_obb") -> VisionModelFamily.YOLO_OBB
      lower.contains("-pose") || lower.contains("_pose") -> VisionModelFamily.YOLO_POSE
      lower.contains("-cls") || lower.contains("_cls") || lower.contains("classify") -> VisionModelFamily.YOLO_CLASSIFY
      lower.contains("depth") || lower.contains("midas") -> VisionModelFamily.YOLO_DEPTH
      lower.contains("semseg") || lower.contains("deeplab") -> VisionModelFamily.YOLO_SEMANTIC_SEG
      lower.contains("yolo26") -> VisionModelFamily.YOLO26
      lower.contains("yolo11") || lower.contains("yolov8") || lower.contains("yolov10") ->
        VisionModelFamily.YOLO11_V8_V10
      else -> VisionModelFamily.AUTO
    }
  }

  internal fun inferPostprocessMode(fileName: String): YoloPostprocessMode {
    val lower = fileName.lowercase()
    return when {
      lower.contains("yoloe") && lower.contains("seg") -> YoloPostprocessMode.YOLOE_SEG_NMS
      lower.contains("yoloe") -> YoloPostprocessMode.YOLOE_DET_NMS
      lower.contains("world") -> YoloPostprocessMode.YOLO_WORLD_NMS
      lower.contains("-obb") || lower.contains("_obb") -> YoloPostprocessMode.YOLO_OBB_NMS
      lower.contains("-pose") || lower.contains("_pose") -> YoloPostprocessMode.YOLO_POSE_NMS
      lower.contains("-cls") || lower.contains("_cls") || lower.contains("classify") -> YoloPostprocessMode.YOLO_CLASSIFY
      lower.contains("depth") || lower.contains("midas") -> YoloPostprocessMode.DEPTH_ESTIMATION
      lower.contains("semseg") || lower.contains("deeplab") -> YoloPostprocessMode.SEMANTIC_SEG
      lower.contains("yolo26") -> YoloPostprocessMode.YOLO26_NMS_FREE
      lower.contains("yolo11") || lower.contains("yolov8") || lower.contains("yolov10") ->
        YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
      else -> YoloPostprocessMode.AUTO
    }
  }

  internal fun formatDisplayName(fileName: String): String {
    val clean = fileName.removeSuffix(".tflite").removePrefix("v1-")
    return when {
      clean.equals("yolo26n", ignoreCase = true) -> "YOLO26n"
      clean.equals("yolo26s", ignoreCase = true) -> "YOLO26s"
      clean.equals("yolo11n", ignoreCase = true) -> "YOLO11n"
      clean.equals("yolo11s", ignoreCase = true) -> "YOLO11s"
      clean.equals("yoloe_v8s", ignoreCase = true) -> "YOLOE-v8s"
      clean.equals("yoloe_11s", ignoreCase = true) -> "YOLOE-11s"
      clean.equals("yolov8s_world", ignoreCase = true) -> "YOLO-World-v8s"
      else -> clean
    }
  }

  private fun queryDisplayName(context: Context, uri: Uri): String {
    var candidate: String? = null
    runCatching {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
          if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) candidate = cursor.getString(idx)
          }
        }
    }
    return candidate ?: uri.lastPathSegment ?: "v1-yolo26n.tflite"
  }

  private fun sanitizeTfliteFileName(raw: String): String {
    val leaf = raw.substringAfterLast('/').substringAfterLast('\\')
    val clean = leaf.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "imported_model.tflite" }
    return if (clean.endsWith(".tflite", ignoreCase = true)) clean else "$clean.tflite"
  }
}
