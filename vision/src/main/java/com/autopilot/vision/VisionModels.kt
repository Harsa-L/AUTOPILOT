package com.autopilot.vision

import android.graphics.Bitmap
import android.graphics.RectF
import kotlinx.serialization.Serializable

sealed interface DetectorAvailability {
  data class Ready(val acceleratorLabel: String, val modelLabel: String) : DetectorAvailability

  data class ModelNotProvisioned(val guidance: String) : DetectorAvailability

  data class Unavailable(val reason: String) : DetectorAvailability
}

/**
 * Downsampled normalized instance segmentation alpha mask aligned inside a detection's
 * unmapped bounding box ([0..255] confidence per cell on a compact [width x height] grid).
 */
class SegmentationMask(
  val width: Int,
  val height: Int,
  val alphaMask: ByteArray,
) {
  fun alphaAt(normXInBox: Float, normYInBox: Float): Int {
    if (width <= 0 || height <= 0 || alphaMask.isEmpty()) return 0
    val gx = (normXInBox * (width - 1)).toInt().coerceIn(0, width - 1)
    val gy = (normYInBox * (height - 1)).toInt().coerceIn(0, height - 1)
    return alphaMask[gy * width + gx].toInt() and 0xFF
  }
}

enum class VisionTaskType(val shortLabel: String) {
  DETECTION("Det"),
  OBB("OBB"),
  POSE("Pose"),
  INSTANCE_SEG("Mask"),
  SEMANTIC_SEG("SemSeg"),
  DEPTH("Depth"),
  CLASSIFICATION("Cls"),
}

enum class OpenVocabPromptMode(val label: String) {
  PROMPT_FREE("Prompt-Free"),
  TEXT("Text"),
  VISUAL_ROI("Visual ROI"),
}

enum class MultiModelBlendMode(val displayLabel: String) {
  COMPOSITE_TASKS("Composite Tasks"),
  WEIGHTED_BOX_FUSION("Weighted Box Fusion"),
  NMS_MERGE("NMS Merge"),
  PRIMARY_ONLY("Primary Only"),
}

data class PoseKeypointNorm(
  val x: Float,
  val y: Float,
  val confidence: Float,
)

object PoseSkeletonEdges {
  val COCO_17: List<Pair<Int, Int>> = listOf(
    0 to 1, 0 to 2, 1 to 3, 2 to 4,
    5 to 6, 5 to 7, 7 to 9, 6 to 8, 8 to 10,
    5 to 11, 6 to 12, 11 to 12,
    11 to 13, 13 to 15, 12 to 14, 14 to 16,
  )
}

data class ClassificationPrediction(
  val classId: Int,
  val label: String,
  val confidence: Float,
)

class SemanticSegGrid(
  val width: Int,
  val height: Int,
  val classIds: IntArray,
  val topLabels: Map<Int, String> = emptyMap(),
) {
  fun classAt(normX: Float, normY: Float): Int {
    if (width <= 0 || height <= 0 || classIds.isEmpty()) return 0
    val gx = (normX * (width - 1)).toInt().coerceIn(0, width - 1)
    val gy = (normY * (height - 1)).toInt().coerceIn(0, height - 1)
    return classIds[gy * width + gx]
  }
}

class DepthMap(
  val width: Int,
  val height: Int,
  /** Higher value = closer / inverse depth in [0f..1f]. */
  val normalizedInverseDepth: FloatArray,
  val minMeters: Float = 0.4f,
  val maxMeters: Float = 12.0f,
  val isMetric: Boolean = false,
) {
  fun normalizedDepthAt(normX: Float, normY: Float): Float {
    if (width <= 0 || height <= 0 || normalizedInverseDepth.isEmpty()) return 0f
    val gx = (normX * (width - 1)).toInt().coerceIn(0, width - 1)
    val gy = (normY * (height - 1)).toInt().coerceIn(0, height - 1)
    return normalizedInverseDepth[gy * width + gx].coerceIn(0f, 1f)
  }

  fun inverseDepthToMeters(inv: Float): Float {
    val clamped = inv.coerceIn(0.02f, 1f)
    return if (isMetric) {
      (minMeters + (1f - clamped) * (maxMeters - minMeters)).coerceIn(minMeters, maxMeters)
    } else {
      val span = (maxMeters - minMeters).coerceAtLeast(0.5f)
      (minMeters + (1f - clamped) * span).coerceIn(minMeters, maxMeters)
    }
  }

  fun sampleMetersAtBox(box: RectF): Float? {
    if (width <= 0 || height <= 0 || normalizedInverseDepth.isEmpty()) return null
    val x0 = (box.left * (width - 1)).toInt().coerceIn(0, width - 1)
    val x1 = (box.right * (width - 1)).toInt().coerceIn(x0, width - 1)
    val y0 = (box.top * (height - 1)).toInt().coerceIn(0, height - 1)
    val y1 = (box.bottom * (height - 1)).toInt().coerceIn(y0, height - 1)
    val samples = ArrayList<Float>(((x1 - x0 + 1) * (y1 - y0 + 1)).coerceAtMost(256))
    val stepX = ((x1 - x0) / 4).coerceAtLeast(1)
    val stepY = ((y1 - y0) / 4).coerceAtLeast(1)
    var y = y0
    while (y <= y1) {
      var x = x0
      while (x <= x1) {
        samples.add(normalizedInverseDepth[y * width + x])
        x += stepX
      }
      y += stepY
    }
    if (samples.isEmpty()) return null
    samples.sort()
    val medianInv = samples[samples.size / 2]
    return inverseDepthToMeters(medianInv)
  }
}

enum class ArSpatialSourceMode(val displayLabel: String) {
  OFF("AR Off"),
  ARCORE_DEPTH_PLANES("ARCore Depth + Planes"),
  ML_DEPTH_OPENCV_SURFACE("ML Depth + OpenCV Surface"),
  OPENCV_MONOCULAR_PLANE("OpenCV Monocular Surface"),
}

enum class ArPlaneKind {
  FLOOR_HORIZONTAL,
  CEILING_DOWNWARD,
  WALL_VERTICAL,
}

data class ArDetectedPlane(
  val id: Int,
  val kind: ArPlaneKind,
  val polygonNorm: List<Pair<Float, Float>>,
  val centerXNorm: Float,
  val centerYNorm: Float,
  val distanceMeters: Float?,
  val areaNorm: Float,
  val confidence: Float,
)

data class ArSpatialResult(
  val enabled: Boolean = false,
  val sourceMode: ArSpatialSourceMode = ArSpatialSourceMode.OFF,
  val arCoreSupported: Boolean = false,
  val arCoreActive: Boolean = false,
  val planes: List<ArDetectedPlane> = emptyList(),
  val depthMap: DepthMap? = null,
  val nearestObstacleMeters: Float? = null,
  val groundFloorYNorm: Float? = null,
  val statusLabel: String = "AR Spatial Off",
)

enum class HardwareDelegatePolicy(val displayLabel: String, val shortLabel: String) {
  AUTO_BUDGET("Auto (Frame Budget)", "Auto"),
  NPU("NPU / NNAPI", "NPU"),
  GPU("GPU Delegate", "GPU"),
  CPU_XNNPACK("XNNPACK CPU", "CPU"),
}

@Serializable
data class DelegateBenchmarkRecord(
  val modelId: String,
  val fileSizeBytes: Long,
  val selectedDelegate: String,
  val npuMs: Float? = null,
  val gpuMs: Float? = null,
  val cpuMs: Float? = null,
  val frameBudgetMs: Float = 33.3f,
  val benchmarkedAtMs: Long = 0L,
  val notes: String = "",
)

data class AuxiliaryModelConfig(
  val modelId: String,
  val enabled: Boolean = true,
  val weight: Float = 0.75f,
  val overlayAlpha: Float = 0.85f,
  val delegatePolicy: HardwareDelegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET,
)

data class MultiModelBlendConfig(
  val enabled: Boolean = false,
  val blendMode: MultiModelBlendMode = MultiModelBlendMode.COMPOSITE_TASKS,
  val auxiliarySlots: List<AuxiliaryModelConfig> = emptyList(),
  val enabledTasks: Set<VisionTaskType> = VisionTaskType.entries.toSet(),
  val primaryDelegatePolicy: HardwareDelegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET,
  val frameBudgetMs: Float = 33.3f,
)

data class MultiModelSlotStatus(
  val slotIndex: Int,
  val modelId: String,
  val displayName: String,
  val tasks: Set<VisionTaskType>,
  val availability: DetectorAvailability,
  val inferenceMs: Float = 0f,
  val weight: Float = 1f,
  val activeDelegate: String = "",
  val delegatePolicy: HardwareDelegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET,
  val benchmarkedLatencyMs: Float? = null,
  val withinFrameBudget: Boolean = true,
)

data class VisionDetection(
  val classId: Int,
  val label: String,
  val confidence: Float,
  val boxNormalized: RectF,
  val segmentationMask: SegmentationMask? = null,
  val obbAngleDeg: Float? = null,
  val poseKeypoints: List<PoseKeypointNorm> = emptyList(),
  val classifications: List<ClassificationPrediction> = emptyList(),
  val sourceModelId: String = "primary",
  val sourceModelName: String = "",
)

data class FullDecodedOutputs(
  val detections: List<VisionDetection> = emptyList(),
  val semanticSegGrid: SemanticSegGrid? = null,
  val depthMap: DepthMap? = null,
  val classifications: List<ClassificationPrediction> = emptyList(),
  val detectedTasks: Set<VisionTaskType> = emptySet(),
)

data class OpticalFlowVector(
  val normX: Float,
  val normY: Float,
  val dxNorm: Float,
  val dyNorm: Float,
  val confidence: Float,
)

data class TrackedTarget(
  val trackId: Int,
  val classId: Int,
  val label: String,
  val confidence: Float,
  val boxNormalized: RectF,
  val velocityXNorm: Float,
  val velocityYNorm: Float,
  val estimatedDistanceMeters: Float?,
  val uncertaintyMeters: Float?,
  val isDistanceCalibrated: Boolean,
  val segmentationMask: SegmentationMask? = null,
  val obbAngleDeg: Float? = null,
  val poseKeypoints: List<PoseKeypointNorm> = emptyList(),
  val sourceModelId: String = "primary",
  val sourceModelName: String = "",
  val isOccludedPredicted: Boolean = false,
  val isReidentified: Boolean = false,
  val scaleLockRatio: Float? = null,
)

data class CameraCalibrationConfig(
  val focalLengthPx: Float = 520f,
  val isCalibrated: Boolean = false,
)

enum class VisionModelSource {
  BUNDLED_ASSET,
  IMPORTED_FILE,
}

enum class VisionTensorType {
  FLOAT32,
  FLOAT16,
  INT8,
  UINT8,
  INT32,
  INT64,
  BOOL,
}

enum class VisionModelFamily(val displayLabel: String) {
  AUTO("Auto Detect"),
  YOLO26("YOLO26 (NMS-Free)"),
  YOLO11_V8_V10("YOLO11 / v10 / v8"),
  YOLO_OBB("YOLO-OBB (Oriented)"),
  YOLO_POSE("YOLO-Pose (Keypoints)"),
  YOLO_CLASSIFY("YOLO-Cls (Classify)"),
  YOLO_DEPTH("Monocular Depth"),
  YOLO_SEMANTIC_SEG("Semantic Seg"),
  YOLO_WORLD("YOLO-WORLD (Open-Vocab)"),
  YOLOE_DET("YOLOE (Open-Vocab Det)"),
  YOLOE_SEG("YOLOE (Open-Vocab + Mask)"),
  YOLOE_PROMPT_FREE("YOLOE (Prompt-Free)"),
}

enum class YoloPostprocessMode {
  AUTO,
  YOLO26_NMS_FREE,
  YOLO_ANCHOR_FREE_NMS,
  YOLO_OBB_NMS,
  YOLO_POSE_NMS,
  YOLO_CLASSIFY,
  SEMANTIC_SEG,
  DEPTH_ESTIMATION,
  YOLO_WORLD_NMS,
  YOLOE_DET_NMS,
  YOLOE_SEG_NMS,
  YOLO_SPLIT_HEADS,
}

data class TensorQuantization(
  val scales: FloatArray = FloatArray(0),
  val zeroPoints: LongArray = LongArray(0),
) {
  val isQuantized: Boolean
    get() = scales.isNotEmpty() && scales[0] != 0f

  val primaryScale: Float
    get() = scales.firstOrNull()?.takeIf { it != 0f } ?: 0f

  val primaryZeroPoint: Long
    get() = zeroPoints.firstOrNull() ?: 0L
}

data class TfliteTensorInfo(
  val index: Int,
  val name: String,
  val shape: IntArray,
  val elementType: VisionTensorType,
  val quantization: TensorQuantization = TensorQuantization(),
) {
  fun shapeString(): String = if (shape.isEmpty()) "[]" else shape.joinToString("×", prefix = "[", postfix = "]")
}

data class TfliteModelInspectionReport(
  val isValidTfliteHeader: Boolean,
  val schemaVersion: Int,
  val signatureKey: String?,
  val inputs: List<TfliteTensorInfo>,
  val outputs: List<TfliteTensorInfo>,
  val operatorNames: List<String>,
  val unsupportedOps: List<String>,
  val embeddedLabels: List<String>,
  val diagnosticSummary: String,
  val hasAppendedMetadataZip: Boolean = false,
) {
  val hasMultiInputOpenVocab: Boolean
    get() = inputs.size >= 2

  val hasSegmentationPrototypes: Boolean
    get() = outputs.size >= 2 && outputs.any { it.shape.size == 4 && (it.shape[1] in 16..64 || it.shape[3] in 16..64) }
}

@Serializable
data class NormalizedPromptBox(
  val left: Float,
  val top: Float,
  val right: Float,
  val bottom: Float,
)

@Serializable
data class OpenVocabPromptConfig(
  val modelId: String,
  val classes: List<String> = emptyList(),
  val textEncoderPath: String? = null,
  val embeddingFilePath: String? = null,
  val visualPromptBoxes: List<NormalizedPromptBox> = emptyList(),
  val activePresetName: String = "Default",
  val promptMode: OpenVocabPromptMode = OpenVocabPromptMode.TEXT,
)

data class VisionModelSpec(
  val id: String,
  val displayName: String,
  val source: VisionModelSource,
  val location: String,
  val fileSizeBytes: Long,
  val inputWidth: Int = 640,
  val inputHeight: Int = 640,
  val tensorType: VisionTensorType = VisionTensorType.FLOAT32,
  val postprocessMode: YoloPostprocessMode = YoloPostprocessMode.AUTO,
  val family: VisionModelFamily = VisionModelFamily.AUTO,
  val numClasses: Int = 80,
  val supportsOpenVocab: Boolean = false,
  val supportsSegmentation: Boolean = false,
  val supportedTasks: Set<VisionTaskType> = setOf(VisionTaskType.DETECTION),
  val inspectionSummary: String = "",
)

data class VisionStageTimingsMs(
  val preprocessMs: Float = 0f,
  val inferenceMs: Float = 0f,
  val postprocessMs: Float = 0f,
  val trackingFlowMs: Float = 0f,
  val totalMs: Float = 0f,
)

data class VisionFrameResult(
  val timestampMs: Long,
  val detectorAvailability: DetectorAvailability,
  val inferenceTimeMs: Float,
  val globalFlowDxNorm: Float,
  val globalFlowDyNorm: Float,
  val flowVectors: List<OpticalFlowVector>,
  val trackedTargets: List<TrackedTarget>,
  val isSyntheticInput: Boolean,
  val rotationalYawOmega: Float = 0f,
  val validFlowCount: Int = 0,
  val stageTimingsMs: VisionStageTimingsMs = VisionStageTimingsMs(),
  val modelId: String = "none",
  val frameTimestampUs: Long = 0L,
  val mlInferenceExecuted: Boolean = false,
  val activeOpenVocabSummary: String? = null,
  val semanticSegGrid: SemanticSegGrid? = null,
  val depthMap: DepthMap? = null,
  val classifications: List<ClassificationPrediction> = emptyList(),
  val activeTasks: Set<VisionTaskType> = emptySet(),
  val modelSlotStatuses: List<MultiModelSlotStatus> = emptyList(),
  val arSpatialResult: ArSpatialResult? = null,
  val reidentifiedTrackCount: Int = 0,
  val delegateAutoSummary: String? = null,
)

/**
 * Framework-independent inference interface.
 * Concrete engines (LiteRT YOLO / YOLOE / YOLO-WORLD, etc.) implement this contract
 * without leaking runtime types into the vision domain or UI.
 */
interface ObjectDetector : AutoCloseable {
  val availability: DetectorAvailability

  fun initialize(): DetectorAvailability

  fun detect(bitmap: Bitmap, confidenceThreshold: Float = 0.35f): List<VisionDetection>
}
