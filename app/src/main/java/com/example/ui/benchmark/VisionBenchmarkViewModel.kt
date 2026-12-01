package com.example.ui.benchmark

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.autopilot.core.common.DefaultAutopilotDispatchers
import com.autopilot.ptconverter.PtConversionConfig
import com.autopilot.vision.HardwareDelegatePolicy
import com.autopilot.vision.MultiModelBlendMode
import com.autopilot.vision.OpenVocabPromptConfig
import com.autopilot.vision.VisionModelSpec
import com.autopilot.vision.VisionTaskType
import com.autopilot.visionbenchmark.AutoDegradationConfig
import com.autopilot.visionbenchmark.BenchmarkSessionMetadata
import com.autopilot.visionbenchmark.BenchmarkSourceMode
import com.autopilot.visionbenchmark.CodecType
import com.autopilot.visionbenchmark.DegradationProfile
import com.autopilot.visionbenchmark.ManualDegradationConfig
import com.autopilot.visionbenchmark.OpenCvProcessingConfig
import com.autopilot.visionbenchmark.RecordingSelection
import com.autopilot.visionbenchmark.VideoFileMetadata
import com.autopilot.visionbenchmark.VisionBenchmarkController
import java.io.File

/**
 * Isolated ViewModel for Vision Benchmark Studio.
 * Owns its own VisionBenchmarkController (including isolated ArDroneSimEngine and
 * SandboxedPtToTfliteConverter) and has zero references to flight control,
 * trajectory, or drone protocol classes.
 */
class VisionBenchmarkViewModel(application: Application) : AndroidViewModel(application) {

  private val controller =
    VisionBenchmarkController(application.applicationContext, DefaultAutopilotDispatchers())

  val lifecycleState = controller.lifecycleState
  val sourceMode = controller.sourceMode
  val videoPlaybackState = controller.videoPlaybackState
  val openCvConfig = controller.openCvConfig
  val openCvDiagnostics = controller.openCvDiagnostics
  val cameras = controller.cameras
  val cameraConfig = controller.cameraConfig
  val availableModels = controller.availableModels
  val selectedModel = controller.selectedModel
  val preferGpu = controller.preferGpu
  val confidenceThreshold = controller.confidenceThreshold
  val cvEnabled = controller.cvEnabled
  val detectorAvailability = controller.detectorAvailability
  val inspectionReport = controller.inspectionReport
  val openVocabConfig = controller.openVocabConfig
  val blendConfig = controller.blendConfig
  val slotStatuses = controller.slotStatuses
  val delegateBenchmarks = controller.delegateBenchmarks
  val isBenchmarkingDelegates = controller.isBenchmarkingDelegates
  val liveSelectedTargetId = controller.liveSelectedTargetId
  val arSpatialEnabled = controller.arSpatialEnabled
  val ptInspection = controller.ptInspection
  val ptProgress = controller.ptProgress
  val ptResult = controller.ptResult
  val profiles = controller.profiles
  val activeProfile = controller.activeProfile
  val manualConfig = controller.manualConfig
  val autoConfig = controller.autoConfig
  val recordingSelection = controller.recordingSelection
  val originalPreview = controller.originalPreview
  val degradedPreview = controller.degradedPreview
  val latestVisionResult = controller.latestVisionResult
  val metrics = controller.metrics
  val savedSessions = controller.savedSessions
  val lastCompletedSession = controller.lastCompletedSession
  val comparisonResults = controller.comparisonResults
  val isComparingModels = controller.isComparingModels
  val comparisonProgressText = controller.comparisonProgressText

  val arDroneSim = controller.arDroneSim
  val arDroneSimState = controller.arDroneSim.state

  val supportedCodecs: Set<CodecType>
    get() = controller.supportedCodecs

  fun initializeStudio() = controller.initializeStudio()

  fun refreshModels() = controller.refreshModels()

  fun importModelUri(uri: Uri, onComplete: (Boolean) -> Unit) =
    controller.importModelUri(uri, onComplete)

  fun selectModel(spec: VisionModelSpec?) = controller.selectModel(spec)

  fun setPreferGpu(preferGpu: Boolean) = controller.setPreferGpu(preferGpu)

  fun setConfidenceThreshold(threshold: Float) = controller.setConfidenceThreshold(threshold)

  fun setCvEnabled(enabled: Boolean) = controller.setCvEnabled(enabled)

  fun updateOpenVocabPromptConfig(transform: (OpenVocabPromptConfig) -> OpenVocabPromptConfig) =
    controller.updateOpenVocabPromptConfig(transform)

  fun toggleAuxiliaryModel(spec: VisionModelSpec, enabled: Boolean) =
    controller.toggleAuxiliaryModel(spec, enabled)

  fun setBlendMode(mode: MultiModelBlendMode) = controller.setBlendMode(mode)

  fun setAuxiliarySlotWeight(modelId: String, weight: Float) =
    controller.setAuxiliarySlotWeight(modelId, weight)

  fun setEnabledTasks(tasks: Set<VisionTaskType>) = controller.setEnabledTasks(tasks)

  fun setSlotDelegatePolicy(modelId: String, isPrimary: Boolean, policy: HardwareDelegatePolicy) =
    controller.setSlotDelegatePolicy(modelId, isPrimary, policy)

  fun benchmarkActiveDelegates() = controller.benchmarkActiveDelegates()

  fun selectLiveTargetAtNormalized(normX: Float, normY: Float) =
    controller.selectLiveTargetAtNormalized(normX, normY)

  fun setTargetScaleLock(trackId: Int?, scaleRatio: Float?) =
    controller.setTargetScaleLock(trackId, scaleRatio)

  fun setArSpatialEnabled(enabled: Boolean) = controller.setArSpatialEnabled(enabled)

  fun importCompanionEncoderUri(uri: Uri, onComplete: (Boolean) -> Unit) =
    controller.importCompanionEncoderUri(uri, onComplete)

  fun importCompanionEmbeddingsUri(uri: Uri, onComplete: (Boolean) -> Unit) =
    controller.importCompanionEmbeddingsUri(uri, onComplete)

  fun inspectPtUri(uri: Uri) = controller.inspectPtUri(uri)

  fun convertPtUri(uri: Uri, config: PtConversionConfig = PtConversionConfig()) =
    controller.convertPtUri(uri, config)

  fun exportConvertedTflite(destUri: Uri, onComplete: (Result<Long>) -> Unit) =
    controller.exportConvertedTflite(destUri, onComplete)

  fun importConvertedToRegistry(onComplete: (VisionModelSpec?) -> Unit) =
    controller.importConvertedToRegistry(onComplete)

  fun clearPtSandbox() = controller.clearPtSandbox()

  fun setSourceMode(mode: BenchmarkSourceMode) = controller.setSourceMode(mode)

  fun selectVideoFileUri(uri: Uri, onComplete: (VideoFileMetadata?) -> Unit) =
    controller.selectVideoFileUri(uri, onComplete)

  fun toggleVideoPause() = controller.toggleVideoPause()

  fun seekVideoToMs(ms: Long) = controller.seekVideoToMs(ms)

  fun setVideoLoopEnabled(loop: Boolean) = controller.setVideoLoopEnabled(loop)

  fun setVideoPlaybackSpeed(speed: Float) = controller.setVideoPlaybackSpeed(speed)

  fun updateOpenCvConfig(transform: (OpenCvProcessingConfig) -> OpenCvProcessingConfig) =
    controller.updateOpenCvConfig(transform)

  fun saveArSnapshot(bitmap: Bitmap, onComplete: (File?) -> Unit) =
    controller.saveArSnapshot(bitmap, onComplete)

  fun setOriginalPreviewNeeded(needed: Boolean) = controller.setOriginalPreviewNeeded(needed)

  fun selectCamera(cameraId: String) = controller.selectCamera(cameraId)

  fun selectCameraResolution(res: String) = controller.selectCameraResolution(res)

  fun selectProfile(profile: DegradationProfile) = controller.selectProfile(profile)

  fun updateManualConfig(transform: (ManualDegradationConfig) -> ManualDegradationConfig) =
    controller.updateManualConfig(transform)

  fun updateAutoConfig(transform: (AutoDegradationConfig) -> AutoDegradationConfig) =
    controller.updateAutoConfig(transform)

  fun updateRecordingSelection(transform: (RecordingSelection) -> RecordingSelection) =
    controller.updateRecordingSelection(transform)

  fun saveCustomProfile(name: String, description: String) =
    controller.saveCurrentAsCustomProfile(name, description)

  fun duplicateProfile(source: DegradationProfile, newName: String) =
    controller.duplicateProfile(source, newName)

  fun deleteCustomProfile(profileId: String) = controller.deleteCustomProfile(profileId)

  fun startBenchmark() = controller.startBenchmark()

  fun pauseBenchmark() = controller.pauseBenchmark()

  fun resumeBenchmark() = controller.resumeBenchmark()

  fun stopBenchmark() = controller.stopBenchmark()

  fun deleteSession(sessionId: String) = controller.deleteSession(sessionId)

  fun exportFile(sourceFile: File, destUri: Uri, onComplete: (Result<Long>) -> Unit) =
    controller.exportFile(sourceFile, destUri, onComplete)

  fun exportComparisonJson(destUri: Uri, onComplete: (Result<Long>) -> Unit) =
    controller.exportComparisonJson(destUri, onComplete)

  fun runControlledModelComparison(session: BenchmarkSessionMetadata, models: List<VisionModelSpec>) {
    val degraded =
      session.recordedFiles.firstOrNull { it.role.equals("Degraded", ignoreCase = true) }
        ?: session.recordedFiles.firstOrNull()
        ?: return
    val original =
      session.recordedFiles.firstOrNull { it.role.equals("Original", ignoreCase = true) }
    controller.runControlledModelComparison(
      degradedVideoFile = File(degraded.filePath),
      models = models,
      originalVideoFile = original?.let { File(it.filePath) },
    )
  }

  override fun onCleared() {
    controller.close()
    super.onCleared()
  }
}
