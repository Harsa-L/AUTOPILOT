package com.autopilot.vision

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import java.io.File
import kotlinx.serialization.json.Json

object OpenVocabPresets {
  val COCO_80 =
    listOf(
      "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
      "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
      "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
      "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
      "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
      "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
      "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair",
      "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
      "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator",
      "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
    )

  val DRONE_AND_OBSTACLES =
    listOf(
      "person",
      "drone",
      "quadcopter",
      "landing pad",
      "car",
      "truck",
      "tree",
      "power line",
      "building",
      "backpack",
    )

  val INDOOR_SEARCH =
    listOf(
      "person",
      "chair",
      "table",
      "door",
      "backpack",
      "box",
      "bottle",
      "laptop",
      "phone",
      "hazard cone",
    )

  val PERIMETER_SECURITY =
    listOf(
      "person",
      "vehicle",
      "motorcycle",
      "bicycle",
      "drone",
      "dog",
      "gate",
      "package",
    )

  val ALL: Map<String, List<String>> =
    linkedMapOf(
      "Drone & Obstacles" to DRONE_AND_OBSTACLES,
      "Indoor Search" to INDOOR_SEARCH,
      "Perimeter" to PERIMETER_SECURITY,
      "COCO-80" to COCO_80,
    )
}

/**
 * Per-model persistence store for YOLOE and YOLO-WORLD open-vocabulary prompts,
 * companion text-encoder .tflite paths, pre-exported .npy/.json/.bin embeddings,
 * and YOLOE visual prompt bounding boxes inside noBackupFilesDir/models/prompts.
 */
object OpenVocabConfigStore {
  private val json = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
    encodeDefaults = true
  }

  private fun promptsDir(context: Context): File =
    File(context.noBackupFilesDir, "models/prompts").apply { mkdirs() }

  private fun companionsDir(context: Context): File =
    File(context.noBackupFilesDir, "models/companions").apply { mkdirs() }

  private fun configFile(context: Context, modelId: String): File {
    val safeId = modelId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
    return File(promptsDir(context), "$safeId.json")
  }

  fun load(context: Context, modelId: String): OpenVocabPromptConfig {
    val file = configFile(context, modelId)
    if (!file.isFile) return OpenVocabPromptConfig(modelId = modelId)
    return runCatching { json.decodeFromString<OpenVocabPromptConfig>(file.readText()) }
      .getOrElse { OpenVocabPromptConfig(modelId = modelId) }
  }

  fun save(context: Context, config: OpenVocabPromptConfig) {
    runCatching {
      configFile(context, config.modelId).writeText(json.encodeToString(config))
    }.onFailure { err ->
      AutopilotLog.warn(SubsystemTag.VISION, "Failed saving prompt config: ${err.message}")
    }
  }

  fun importCompanionFile(
    context: Context,
    modelId: String,
    uri: Uri,
    kindPrefix: String,
  ): String? {
    return runCatching {
        val rawName = queryDisplayName(context, uri)
        val leaf = rawName.substringAfterLast('/').substringAfterLast('\\')
        val clean = leaf.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "${kindPrefix}.bin" }
        val safeId = modelId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
        val target = File(companionsDir(context), "${safeId}_${kindPrefix}_$clean")
        context.contentResolver.openInputStream(uri)?.use { input ->
          target.outputStream().use { out -> input.copyTo(out) }
        } ?: return null
        if (target.length() <= 0L) {
          target.delete()
          return null
        }
        target.absolutePath
      }
      .getOrElse { err ->
        AutopilotLog.warn(SubsystemTag.VISION, "Companion file import failed: ${err.message}")
        null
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
    return candidate ?: uri.lastPathSegment ?: "companion"
  }
}
