package com.autopilot.visionbenchmark

import kotlinx.serialization.Serializable

@Serializable
sealed interface BenchmarkLifecycleState {
  @Serializable data object Inactive : BenchmarkLifecycleState

  @Serializable data object Initializing : BenchmarkLifecycleState

  @Serializable data object Ready : BenchmarkLifecycleState

  @Serializable data object Running : BenchmarkLifecycleState

  @Serializable data object Paused : BenchmarkLifecycleState

  @Serializable data object Stopping : BenchmarkLifecycleState

  @Serializable data class Completed(val sessionId: String? = null) : BenchmarkLifecycleState

  @Serializable data class Failed(val reason: String) : BenchmarkLifecycleState
}

@Serializable
enum class ResolutionPreset(val label: String, val width: Int, val height: Int) {
  ORIGINAL("Original", 0, 0),
  RES_1080P("1920×1080", 1920, 1080),
  RES_720P("1280×720", 1280, 720),
  RES_480P("854×480", 854, 480),
  RES_VGA("640×480", 640, 480),
  RES_360P("640×360", 640, 360),
  RES_240P("426×240", 426, 240),
  RES_QVGA("320×240", 320, 240),
  CUSTOM("Custom", 640, 480),
}

@Serializable
enum class AspectMode(val nativeCode: Int, val label: String) {
  COVER_CROP(0, "Cover / Crop"),
  LETTERBOX(1, "Letterbox"),
  STRETCH(2, "Stretch"),
}

@Serializable
enum class CodecType(val label: String, val mimeType: String?) {
  NONE("Raw / None", null),
  H264_AVC("H.264 (AVC)", "video/avc"),
  H265_HEVC("H.265 (HEVC)", "video/hevc"),
}

@Serializable
enum class AutoScenarioMode(val label: String) {
  MANUAL("Manual"),
  PROGRESSIVE_DEGRADATION("Progressive Degradation"),
  RANDOMIZED_BOUNDED("Randomized Bounded"),
  TIME_BASED_SCHEDULE("Time-Based Schedule"),
  MULTI_DEFECT_STRESS("Multi-Defect Stress"),
}

@Serializable
data class TransmissionConfig(
  val packetLossPct: Float = 0f,
  val jitterMs: Int = 0,
  val freezeProbabilityPct: Float = 0f,
  val freezeDurationMs: Int = 350,
  val blackoutBurstPct: Float = 0f,
  val blackoutDurationMs: Int = 450,
  val duplicateFramePct: Float = 0f,
  val qualityOscillationEnabled: Boolean = false,
  val keyframeDropEnabled: Boolean = false,
)

@Serializable
data class ManualDegradationConfig(
  val resolutionPreset: ResolutionPreset = ResolutionPreset.RES_VGA,
  val customWidth: Int = 640,
  val customHeight: Int = 480,
  val aspectMode: AspectMode = AspectMode.COVER_CROP,
  val cropZoom: Float = 1.0f,
  val targetFps: Int = 25,
  val codecType: CodecType = CodecType.NONE,
  val codecLoopbackEnabled: Boolean = false,
  val bitrateKbps: Int = 1500,
  val iFrameIntervalSec: Int = 1,
  val compressionBlockStrength: Float = 0f,
  val gaussianBlur: Float = 0f,
  val motionBlurPx: Float = 0f,
  val motionBlurAngleDeg: Float = 0f,
  val noiseStrength: Float = 0f,
  val pixelationBlock: Int = 1,
  val sharpenAmount: Float = 0f,
  val exposureEv: Float = 0f,
  val contrast: Float = 1.0f,
  val brightness: Float = 0f,
  val saturation: Float = 1.0f,
  val colorDistortion: Float = 0f,
  val dynamicRangeBits: Int = 8,
  val chromaSubsample: Int = 1,
  // Cheap Chinese toy-drone optical, rolling-shutter, and wireless corruption artifacts
  val lensDistortion: Float = 0f,
  val vignetteStrength: Float = 0f,
  val chromaticAberrationPx: Float = 0f,
  val rollingShutterWobble: Float = 0f,
  val sliceCorruptionPct: Float = 0f,
  val temporalSmearStrength: Float = 0f,
  val sensorBandingStrength: Float = 0f,
  val colorCastWarmth: Float = 0f,
  val transmission: TransmissionConfig = TransmissionConfig(),
) {
  fun resolveTargetDimensions(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> {
    val rawW =
      when (resolutionPreset) {
        ResolutionPreset.ORIGINAL -> sourceWidth.coerceAtLeast(64)
        ResolutionPreset.CUSTOM -> customWidth.coerceIn(128, 3840)
        else -> resolutionPreset.width
      }
    val rawH =
      when (resolutionPreset) {
        ResolutionPreset.ORIGINAL -> sourceHeight.coerceAtLeast(64)
        ResolutionPreset.CUSTOM -> customHeight.coerceIn(96, 2160)
        else -> resolutionPreset.height
      }
    // Keep even dimensions so MediaCodec H.264/H.265 encoders & recorders stay aligned.
    return ((rawW / 2) * 2).coerceAtLeast(64) to ((rawH / 2) * 2).coerceAtLeast(64)
  }
}

@Serializable
data class AutoDegradationConfig(
  val mode: AutoScenarioMode = AutoScenarioMode.MANUAL,
  val seed: Long = 20261128L,
  val cycleDurationSec: Int = 30,
  val stepIntervalMs: Int = 500,
  val stressIntensity: Float = 0.75f,
)

@Serializable
data class DegradationProfile(
  val id: String,
  val name: String,
  val description: String,
  val isBuiltIn: Boolean,
  val notes: String = "",
  val config: ManualDegradationConfig,
  val autoConfig: AutoDegradationConfig = AutoDegradationConfig(),
)

object BuiltInDegradationProfiles {
  val all: List<DegradationProfile> =
    listOf(
      DegradationProfile(
        id = "reference_drone",
        name = "FLOW-UFO (BL60x)",
        description = "Simulated BL60x Wi-Fi toy drone (640×360 MJPEG UDP fragments, plastic lens, mild jello).",
        isBuiltIn = true,
        notes =
          "Simulated approximation of BL60x FLOW-UFO streams (640×360 @ 18 FPS, YCbCr 8×8 DCT blocks, 1KB UDP slice glitches, barrel optics, rolling-shutter wobble); not measured from a physical drone.",
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_360P,
            targetFps = 18,
            bitrateKbps = 650,
            compressionBlockStrength = 0.45f,
            gaussianBlur = 0.6f,
            motionBlurPx = 2.0f,
            noiseStrength = 0.05f,
            contrast = 1.06f,
            saturation = 0.90f,
            chromaSubsample = 2,
            lensDistortion = 0.32f,
            vignetteStrength = 0.35f,
            chromaticAberrationPx = 1.6f,
            rollingShutterWobble = 0.24f,
            sliceCorruptionPct = 0.08f,
            sensorBandingStrength = 0.14f,
            transmission =
              TransmissionConfig(
                packetLossPct = 3.5f,
                jitterMs = 24,
                freezeProbabilityPct = 0.8f,
                freezeDurationMs = 240,
              ),
          ),
      ),
      DegradationProfile(
        id = "jieli_yl3",
        name = "Jieli AC79 / YL3",
        description = "Low-bitrate 320×240 JPEG chunks with warm reddish cast, 4× chroma bleed, and slice glitches.",
        isBuiltIn = true,
        notes =
          "Simulated approximation of Jieli AC79 / YL3 ~2KB JPEG UDP 2224 chunks (blocky, warm/reddish cast, CMOS row banding, and partial-slice decode glitches); not measured from a physical drone.",
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_QVGA,
            targetFps = 15,
            bitrateKbps = 240,
            compressionBlockStrength = 0.72f,
            gaussianBlur = 0.9f,
            motionBlurPx = 3.0f,
            noiseStrength = 0.10f,
            contrast = 1.12f,
            saturation = 0.95f,
            colorDistortion = 0.18f,
            dynamicRangeBits = 6,
            chromaSubsample = 4,
            lensDistortion = 0.25f,
            vignetteStrength = 0.46f,
            chromaticAberrationPx = 1.4f,
            rollingShutterWobble = 0.18f,
            sliceCorruptionPct = 0.14f,
            sensorBandingStrength = 0.26f,
            colorCastWarmth = 0.55f,
            transmission =
              TransmissionConfig(
                packetLossPct = 5.0f,
                jitterMs = 36,
                freezeProbabilityPct = 1.5f,
                freezeDurationMs = 280,
              ),
          ),
      ),
      DegradationProfile(
        id = "cooingdv_rtsp",
        name = "CooingDV KY-UFO",
        description = "640×480 RTSP toy-cam feed with wide plastic barrel optics, chromatic fringe, and freezes.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_VGA,
            targetFps = 20,
            bitrateKbps = 750,
            compressionBlockStrength = 0.36f,
            gaussianBlur = 0.5f,
            motionBlurPx = 3.5f,
            noiseStrength = 0.06f,
            saturation = 0.88f,
            chromaSubsample = 2,
            lensDistortion = 0.44f,
            vignetteStrength = 0.38f,
            chromaticAberrationPx = 2.2f,
            rollingShutterWobble = 0.30f,
            sliceCorruptionPct = 0.04f,
            sensorBandingStrength = 0.12f,
            transmission =
              TransmissionConfig(
                packetLossPct = 4.0f,
                jitterMs = 32,
                freezeProbabilityPct = 1.8f,
                freezeDurationMs = 260,
              ),
          ),
      ),
      DegradationProfile(
        id = "lewei_visuo",
        name = "Lewei VISUO 720p",
        description = "720p H.264 TCP stream (~950 kbps) with P-frame macroblock smear and prop jello.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_720P,
            targetFps = 20,
            codecType = CodecType.H264_AVC,
            codecLoopbackEnabled = true,
            bitrateKbps = 950,
            iFrameIntervalSec = 2,
            compressionBlockStrength = 0.30f,
            chromaSubsample = 2,
            lensDistortion = 0.28f,
            vignetteStrength = 0.24f,
            chromaticAberrationPx = 1.2f,
            rollingShutterWobble = 0.20f,
            temporalSmearStrength = 0.38f,
            transmission = TransmissionConfig(keyframeDropEnabled = true, jitterMs = 22),
          ),
      ),
      DegradationProfile(
        id = "severe_compression",
        name = "Bitrate Collapse",
        description = "Starved H.264 (~180 kbps), heavy 8×8 YCbCr DCT ringing, P-frame smear, and keyframe drops.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_VGA,
            targetFps = 18,
            codecType = CodecType.H264_AVC,
            codecLoopbackEnabled = true,
            bitrateKbps = 180,
            iFrameIntervalSec = 3,
            compressionBlockStrength = 0.85f,
            chromaSubsample = 4,
            temporalSmearStrength = 0.65f,
            transmission = TransmissionConfig(keyframeDropEnabled = true, jitterMs = 24),
          ),
      ),
      DegradationProfile(
        id = "unstable_transmission",
        name = "RF Interference",
        description = "Heavy 2.4 GHz congestion: UDP slice corruption, 14% packet loss, freeze holds, blackouts.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_VGA,
            targetFps = 20,
            compressionBlockStrength = 0.34f,
            sliceCorruptionPct = 0.35f,
            temporalSmearStrength = 0.30f,
            transmission =
              TransmissionConfig(
                packetLossPct = 14f,
                jitterMs = 95,
                freezeProbabilityPct = 5f,
                freezeDurationMs = 520,
                blackoutBurstPct = 3f,
                blackoutDurationMs = 420,
                duplicateFramePct = 6f,
                qualityOscillationEnabled = true,
              ),
          ),
      ),
      DegradationProfile(
        id = "poor_lighting",
        name = "Dusk / Low Light",
        description = "Cheap CMOS sensor at -1.8 EV: horizontal row banding, heavy grain, vignette, 5-bit DR.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_VGA,
            targetFps = 20,
            exposureEv = -1.8f,
            brightness = -0.06f,
            contrast = 0.82f,
            saturation = 0.65f,
            colorDistortion = 0.25f,
            noiseStrength = 0.22f,
            dynamicRangeBits = 5,
            vignetteStrength = 0.50f,
            sensorBandingStrength = 0.38f,
            colorCastWarmth = -0.20f,
          ),
      ),
      DegradationProfile(
        id = "motion_blur",
        name = "Motor Jello + Shake",
        description = "Unbalanced prop vibration: rolling-shutter scanline jello + directional yaw smear.",
        isBuiltIn = true,
        config =
          ManualDegradationConfig(
            resolutionPreset = ResolutionPreset.RES_VGA,
            targetFps = 20,
            motionBlurPx = 12f,
            motionBlurAngleDeg = 16f,
            gaussianBlur = 0.4f,
            noiseStrength = 0.05f,
            lensDistortion = 0.25f,
            rollingShutterWobble = 0.80f,
          ),
      ),
      DegradationProfile(
        id = "custom",
        name = "Clean Baseline",
        description = "Un-degraded 640×480 reference stream ready for manual tuning or baseline runs.",
        isBuiltIn = true,
        config = ManualDegradationConfig(resolutionPreset = ResolutionPreset.RES_VGA, targetFps = 25),
      ),
    )

  fun defaultProfile(): DegradationProfile = all.first()
}

@Serializable
data class CameraDeviceInfo(
  val cameraId: String,
  val lensFacingLabel: String,
  val displayLabel: String,
  val sensorOrientationDeg: Int,
  val isFrontFacing: Boolean,
  val supportedResolutions: List<String>,
  val supportedFpsRanges: List<String>,
)

@Serializable
data class CameraCaptureConfig(
  val cameraId: String = "0",
  val captureWidth: Int = 1280,
  val captureHeight: Int = 720,
  val targetMinFps: Int = 15,
  val targetMaxFps: Int = 30,
)

@Serializable
data class MetricsSample(
  val timestampMs: Long,
  val sourceFps: Float,
  val degradedFps: Float,
  val inferenceFps: Float,
  val flowFps: Float = 0f,
  val inferenceLatencyMs: Float,
  val e2eLatencyMs: Float,
)

@Serializable
data class BenchmarkMetricsSnapshot(
  val sourceFps: Float = 0f,
  val degradedFps: Float = 0f,
  val inferenceFps: Float = 0f,
  val flowFps: Float = 0f,
  val transformAndDegradeMs: Float = 0f,
  val codecLoopbackMs: Float = 0f,
  val preprocessMs: Float = 0f,
  val inferenceMs: Float = 0f,
  val postprocessMs: Float = 0f,
  val trackingFlowMs: Float = 0f,
  val avgLatencyMs: Float = 0f,
  val minLatencyMs: Float = 0f,
  val maxLatencyMs: Float = 0f,
  val p50LatencyMs: Float = 0f,
  val p95LatencyMs: Float = 0f,
  val p99LatencyMs: Float = 0f,
  val frameJitterMs: Float = 0f,
  val queueDepth: Int = 0,
  val sourceFramesCount: Long = 0L,
  val degradedFramesCount: Long = 0L,
  val droppedFramesCount: Long = 0L,
  val duplicatedFramesCount: Long = 0L,
  val frozenFramesCount: Long = 0L,
  val blackoutFramesCount: Long = 0L,
  val inferenceFramesCount: Long = 0L,
  val flowFramesCount: Long = 0L,
  val mlModelLoaded: Boolean = false,
  val activeModelLabel: String = "No .tflite loaded (Flow only)",
  val detectionCount: Int = 0,
  val trackCount: Int = 0,
  val avgConfidence: Float = 0f,
  val cpuUsagePercent: Float = 0f,
  val memoryUsageMb: Float = 0f,
  val thermalStatusLabel: String = "Nominal",
  val gpuMetricsNote: String = "GPU % unavailable via standard Android SDK",
  val codecStatusLabel: String = "Bypassed",
  val activeStageLabel: String = "Idle",
  val historySamples: List<MetricsSample> = emptyList(),
)

@Serializable
data class RecordingSelection(
  val recordOriginal: Boolean = false,
  val recordDegraded: Boolean = false,
  val recordAnnotated: Boolean = false,
) {
  val anyEnabled: Boolean
    get() = recordOriginal || recordDegraded || recordAnnotated
}

@Serializable
data class RecordedFileInfo(
  val role: String,
  val filePath: String,
  val fileName: String,
  val durationMs: Long,
  val frameCount: Long,
  val width: Int,
  val height: Int,
  val fileSizeBytes: Long,
  val integrityPassed: Boolean,
  val notes: String = "",
)

@Serializable
data class BenchmarkSessionMetadata(
  val sessionId: String,
  val createdAtIso: String,
  val createdAtMs: Long,
  val deviceModel: String,
  val cameraLabel: String,
  val modelId: String,
  val modelName: String,
  val profileId: String,
  val profileName: String,
  val autoScenarioMode: AutoScenarioMode,
  val autoSeed: Long,
  val config: ManualDegradationConfig,
  val metricsSummary: BenchmarkMetricsSnapshot,
  val recordedFiles: List<RecordedFileInfo>,
)

@Serializable
data class ModelComparisonEntry(
  val modelId: String,
  val modelName: String,
  val framesProcessed: Int,
  val totalDetections: Int,
  val avgDetectionsPerFrame: Float,
  val avgConfidence: Float,
  val avgInferenceMs: Float,
  val p50InferenceMs: Float,
  val p95InferenceMs: Float,
  val p99InferenceMs: Float,
  val achievedFps: Float,
  val skippedFrames: Int,
  val statusLabel: String,
)
