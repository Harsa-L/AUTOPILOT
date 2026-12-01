package com.autopilot.visionbenchmark

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.autopilot.core.common.AutopilotDispatchers
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.DefaultAutopilotDispatchers
import com.autopilot.core.common.SubsystemTag
import com.autopilot.ptconverter.PtArchiveInspection
import com.autopilot.ptconverter.PtConversionConfig
import com.autopilot.ptconverter.PtConversionProgress
import com.autopilot.ptconverter.PtConversionResult
import com.autopilot.ptconverter.SandboxedPtToTfliteConverter
import com.autopilot.vision.AuxiliaryModelConfig
import com.autopilot.vision.DelegateBenchmarkRecord
import com.autopilot.vision.DelegateBenchmarkStore
import com.autopilot.vision.DetectorAvailability
import com.autopilot.vision.HardwareDelegatePolicy
import com.autopilot.vision.MultiModelBlendConfig
import com.autopilot.vision.MultiModelBlendMode
import com.autopilot.vision.MultiModelSlotStatus
import com.autopilot.vision.OpenVocabConfigStore
import com.autopilot.vision.OpenVocabPromptConfig
import com.autopilot.vision.TfliteModelInspectionReport
import com.autopilot.vision.TrackedTarget
import com.autopilot.vision.VisionFrameResult
import com.autopilot.vision.VisionModelRegistry
import com.autopilot.vision.VisionModelSpec
import com.autopilot.vision.VisionPipelineCoordinator
import com.autopilot.vision.VisionTaskType
import kotlin.math.hypot
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Completely isolated Vision Benchmark Studio orchestrator.
 * Reuses AUTOPILOT's production VisionPipelineCoordinator (LiteRT + C++20 NativeVisionEngine)
 * via its VisionFrameInputAdapter boundary in a dedicated session ("benchmark"), with ZERO
 * references or dependencies on flight control, trajectory planners, or drone links.
 */
class VisionBenchmarkController(
  private val context: Context,
  private val dispatchers: AutopilotDispatchers = DefaultAutopilotDispatchers(),
) : AutoCloseable {

  private data class PendingLinkFrame(
    val degradedBitmap: Bitmap,
    val cleanWidth: Int,
    val cleanHeight: Int,
    val degradedWidth: Int,
    val degradedHeight: Int,
    val effectiveConfig: ManualDegradationConfig,
    val frameSeed: Long,
    val transformMs: Float,
    val stageLabel: String,
    val ptsUs: Long,
  )

  private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
  private val repository = BenchmarkRepository(context)
  private val metricsCollector = BenchmarkMetricsCollector(context)
  private val degradationEngine = DegradationEngine()
  private val codecSimulator = CodecCompressionSimulator()
  private val openCvProcessor = OpenCvBenchmarkProcessor()
  private val transmissionSimulator = TransmissionSimulator()
  private val recordingCoordinator = BenchmarkRecordingCoordinator()
  private val ptConverter = SandboxedPtToTfliteConverter(context)
  private val recordingLock = Any()
  private val annotatedCacheLock = Any()
  private val annotatedFrameCache = LinkedHashMap<Long, Bitmap>(8)

  val arDroneSim: ArDroneSimEngine = ArDroneSimEngine(scope)

  private var visionCoordinator: VisionPipelineCoordinator? = null
  private var videoSource: BenchmarkVideoSource? = null
  private var metricsTickerJob: Job? = null
  private var comparisonJob: Job? = null
  private var linkChannel: Channel<PendingLinkFrame>? = null
  private var linkWorkerJob: Job? = null

  private val _lifecycleState =
    MutableStateFlow<BenchmarkLifecycleState>(BenchmarkLifecycleState.Inactive)
  val lifecycleState: StateFlow<BenchmarkLifecycleState> = _lifecycleState.asStateFlow()

  private val _sourceMode = MutableStateFlow(BenchmarkSourceMode.PHONE_CAMERA)
  val sourceMode: StateFlow<BenchmarkSourceMode> = _sourceMode.asStateFlow()

  private val _videoPlaybackState = MutableStateFlow(VideoPlaybackState())
  val videoPlaybackState: StateFlow<VideoPlaybackState> = _videoPlaybackState.asStateFlow()

  private val _openCvConfig = MutableStateFlow(OpenCvProcessingConfig())
  val openCvConfig: StateFlow<OpenCvProcessingConfig> = _openCvConfig.asStateFlow()

  private val _openCvDiagnostics = MutableStateFlow(OpenCvFrameDiagnostics())
  val openCvDiagnostics: StateFlow<OpenCvFrameDiagnostics> = _openCvDiagnostics.asStateFlow()

  private val _cameras = MutableStateFlow<List<CameraDeviceInfo>>(emptyList())
  val cameras: StateFlow<List<CameraDeviceInfo>> = _cameras.asStateFlow()

  private val _cameraConfig = MutableStateFlow(CameraCaptureConfig())
  val cameraConfig: StateFlow<CameraCaptureConfig> = _cameraConfig.asStateFlow()

  private val _availableModels = MutableStateFlow<List<VisionModelSpec>>(emptyList())
  val availableModels: StateFlow<List<VisionModelSpec>> = _availableModels.asStateFlow()

  private val _selectedModel = MutableStateFlow<VisionModelSpec?>(null)
  val selectedModel: StateFlow<VisionModelSpec?> = _selectedModel.asStateFlow()

  private val _preferGpu = MutableStateFlow(true)
  val preferGpu: StateFlow<Boolean> = _preferGpu.asStateFlow()

  private val _confidenceThreshold = MutableStateFlow(0.40f)
  val confidenceThreshold: StateFlow<Float> = _confidenceThreshold.asStateFlow()

  private val _cvEnabled = MutableStateFlow(true)
  val cvEnabled: StateFlow<Boolean> = _cvEnabled.asStateFlow()

  private val _detectorAvailability =
    MutableStateFlow<DetectorAvailability>(
      DetectorAvailability.ModelNotProvisioned("Discovering LiteRT models...")
    )
  val detectorAvailability: StateFlow<DetectorAvailability> = _detectorAvailability.asStateFlow()

  private val _inspectionReport = MutableStateFlow<TfliteModelInspectionReport?>(null)
  val inspectionReport: StateFlow<TfliteModelInspectionReport?> = _inspectionReport.asStateFlow()

  private val _openVocabConfig = MutableStateFlow<OpenVocabPromptConfig?>(null)
  val openVocabConfig: StateFlow<OpenVocabPromptConfig?> = _openVocabConfig.asStateFlow()

  private val _blendConfig = MutableStateFlow(MultiModelBlendConfig())
  val blendConfig: StateFlow<MultiModelBlendConfig> = _blendConfig.asStateFlow()

  private val _slotStatuses = MutableStateFlow<List<MultiModelSlotStatus>>(emptyList())
  val slotStatuses: StateFlow<List<MultiModelSlotStatus>> = _slotStatuses.asStateFlow()

  private val _delegateBenchmarks = MutableStateFlow(DelegateBenchmarkStore.loadAll(context))
  val delegateBenchmarks: StateFlow<Map<String, DelegateBenchmarkRecord>> = _delegateBenchmarks.asStateFlow()

  private val _isBenchmarkingDelegates = MutableStateFlow(false)
  val isBenchmarkingDelegates: StateFlow<Boolean> = _isBenchmarkingDelegates.asStateFlow()

  private val _liveSelectedTargetId = MutableStateFlow<Int?>(null)
  val liveSelectedTargetId: StateFlow<Int?> = _liveSelectedTargetId.asStateFlow()

  private val _arSpatialEnabled = MutableStateFlow(true)
  val arSpatialEnabled: StateFlow<Boolean> = _arSpatialEnabled.asStateFlow()

  val ptInspection: StateFlow<PtArchiveInspection?> = ptConverter.lastInspection
  val ptProgress: StateFlow<PtConversionProgress> = ptConverter.progress
  val ptResult: StateFlow<PtConversionResult?> = ptConverter.lastResult

  private val _profiles = MutableStateFlow<List<DegradationProfile>>(emptyList())
  val profiles: StateFlow<List<DegradationProfile>> = _profiles.asStateFlow()

  private val _activeProfile = MutableStateFlow(BuiltInDegradationProfiles.defaultProfile())
  val activeProfile: StateFlow<DegradationProfile> = _activeProfile.asStateFlow()

  private val _manualConfig = MutableStateFlow(BuiltInDegradationProfiles.defaultProfile().config)
  val manualConfig: StateFlow<ManualDegradationConfig> = _manualConfig.asStateFlow()

  private val _autoConfig = MutableStateFlow(AutoDegradationConfig())
  val autoConfig: StateFlow<AutoDegradationConfig> = _autoConfig.asStateFlow()

  private val _recordingSelection = MutableStateFlow(RecordingSelection(recordDegraded = true))
  val recordingSelection: StateFlow<RecordingSelection> = _recordingSelection.asStateFlow()

  private val _originalPreview = MutableStateFlow<Bitmap?>(null)
  val originalPreview: StateFlow<Bitmap?> = _originalPreview.asStateFlow()

  private val _degradedPreview = MutableStateFlow<Bitmap?>(null)
  val degradedPreview: StateFlow<Bitmap?> = _degradedPreview.asStateFlow()

  private val _latestVisionResult = MutableStateFlow<VisionFrameResult?>(null)
  val latestVisionResult: StateFlow<VisionFrameResult?> = _latestVisionResult.asStateFlow()

  private val _metrics = MutableStateFlow(BenchmarkMetricsSnapshot())
  val metrics: StateFlow<BenchmarkMetricsSnapshot> = _metrics.asStateFlow()

  private val _savedSessions = MutableStateFlow<List<BenchmarkSessionMetadata>>(emptyList())
  val savedSessions: StateFlow<List<BenchmarkSessionMetadata>> = _savedSessions.asStateFlow()

  private val _lastCompletedSession = MutableStateFlow<BenchmarkSessionMetadata?>(null)
  val lastCompletedSession: StateFlow<BenchmarkSessionMetadata?> =
    _lastCompletedSession.asStateFlow()

  private val _comparisonResults = MutableStateFlow<List<ModelComparisonEntry>>(emptyList())
  val comparisonResults: StateFlow<List<ModelComparisonEntry>> = _comparisonResults.asStateFlow()

  private val _isComparingModels = MutableStateFlow(false)
  val isComparingModels: StateFlow<Boolean> = _isComparingModels.asStateFlow()

  private val _comparisonProgressText = MutableStateFlow<String?>(null)
  val comparisonProgressText: StateFlow<String?> = _comparisonProgressText.asStateFlow()

  val supportedCodecs: Set<CodecType>
    get() = codecSimulator.supportedCodecs

  private val isProcessingFrame = AtomicBoolean(false)
  private var sessionStartMs: Long = 0L
  private var frameCounter: Long = 0L
  private var currentSessionId: String? = null
  private var currentSessionDir: File? = null
  @Volatile private var recordingInitialized = false
  @Volatile private var originalPreviewWanted = true
  private var visionObserverJob: Job? = null

  fun initializeStudio() {
    if (_lifecycleState.value == BenchmarkLifecycleState.Running) return
    _lifecycleState.value = BenchmarkLifecycleState.Initializing

    val cams = Camera2VideoSource.enumerateCameras(context)
    _cameras.value = cams
    if (cams.isNotEmpty()) {
      val currentId = _cameraConfig.value.cameraId
      val matched = cams.firstOrNull { it.cameraId == currentId } ?: cams.first()
      val (w, h) = parseResolution(matched.supportedResolutions.firstOrNull())
      _cameraConfig.value =
        CameraCaptureConfig(
          cameraId = matched.cameraId,
          captureWidth = w,
          captureHeight = h,
          targetMinFps = 15,
          targetMaxFps = 30,
        )
    }

    _profiles.value = repository.loadAllProfiles()
    _savedSessions.value = repository.listSessions()
    refreshModels()

    val coord = ensureVisionCoordinator()
    coord.initializeAsync()

    _lifecycleState.value = BenchmarkLifecycleState.Ready
  }

  fun refreshModels() {
    val models = VisionModelRegistry.discoverModels(context)
    _availableModels.value = models
    val curr = _selectedModel.value
    if (curr == null || models.none { it.id == curr.id }) {
      _selectedModel.value = models.firstOrNull()
    }
  }

  fun importModelUri(uri: Uri, onComplete: (Boolean) -> Unit) {
    scope.launch(dispatchers.io) {
      val spec = VisionModelRegistry.importModelFromUri(context, uri)
      if (spec != null) {
        val models = VisionModelRegistry.discoverModels(context)
        _availableModels.value = models
        selectModel(spec)
        withContext(dispatchers.main) { onComplete(true) }
      } else {
        withContext(dispatchers.main) { onComplete(false) }
      }
    }
  }

  fun selectModel(spec: VisionModelSpec?) {
    _selectedModel.value = spec
    visionCoordinator?.selectModel(spec, _preferGpu.value)
  }

  fun setPreferGpu(preferGpu: Boolean) {
    _preferGpu.value = preferGpu
    visionCoordinator?.selectModel(_selectedModel.value, preferGpu)
  }

  fun setConfidenceThreshold(threshold: Float) {
    val clamped = threshold.coerceIn(0.15f, 0.90f)
    _confidenceThreshold.value = clamped
    visionCoordinator?.updateConfidenceThreshold(clamped)
  }

  fun setCvEnabled(enabled: Boolean) {
    _cvEnabled.value = enabled
    visionCoordinator?.setEnabled(enabled && _lifecycleState.value == BenchmarkLifecycleState.Running)
    if (!enabled) _latestVisionResult.value = null
  }

  fun updateOpenVocabPromptConfig(transform: (OpenVocabPromptConfig) -> OpenVocabPromptConfig) {
    val modelId = _selectedModel.value?.id ?: return
    val current = _openVocabConfig.value ?: OpenVocabConfigStore.load(context, modelId)
    val updated = transform(current)
    _openVocabConfig.value = updated
    val coord = visionCoordinator
    if (coord != null) {
      coord.updateOpenVocabPromptConfig(updated)
    } else {
      scope.launch(dispatchers.io) {
        OpenVocabConfigStore.save(context, updated)
      }
    }
  }

  fun toggleAuxiliaryModel(spec: VisionModelSpec, enabled: Boolean) {
    val cur = _blendConfig.value
    val nextSlots =
      if (enabled) {
        val cleaned = cur.auxiliarySlots.filterNot { it.modelId == spec.id }.take(1)
        cleaned + AuxiliaryModelConfig(modelId = spec.id, enabled = true, weight = 0.75f)
      } else {
        cur.auxiliarySlots.filterNot { it.modelId == spec.id }
      }
    val nextCfg = cur.copy(enabled = nextSlots.isNotEmpty(), auxiliarySlots = nextSlots)
    _blendConfig.value = nextCfg
    visionCoordinator?.setBlendConfig(nextCfg, _preferGpu.value)
  }

  fun setBlendMode(mode: MultiModelBlendMode) {
    val nextCfg = _blendConfig.value.copy(blendMode = mode)
    _blendConfig.value = nextCfg
    visionCoordinator?.setBlendConfig(nextCfg, _preferGpu.value)
  }

  fun setAuxiliarySlotWeight(modelId: String, weight: Float) {
    val nextSlots =
      _blendConfig.value.auxiliarySlots.map { slot ->
        if (slot.modelId == modelId) slot.copy(weight = weight.coerceIn(0.1f, 2.0f)) else slot
      }
    val nextCfg = _blendConfig.value.copy(auxiliarySlots = nextSlots)
    _blendConfig.value = nextCfg
    visionCoordinator?.setBlendConfig(nextCfg, _preferGpu.value)
  }

  fun setEnabledTasks(tasks: Set<VisionTaskType>) {
    val nextCfg = _blendConfig.value.copy(enabledTasks = tasks)
    _blendConfig.value = nextCfg
    visionCoordinator?.setEnabledTasks(tasks)
  }

  fun setSlotDelegatePolicy(
    modelId: String,
    isPrimary: Boolean,
    policy: HardwareDelegatePolicy,
  ) {
    val cur = _blendConfig.value
    val nextCfg =
      if (isPrimary) {
        cur.copy(primaryDelegatePolicy = policy)
      } else {
        cur.copy(
          auxiliarySlots =
            cur.auxiliarySlots.map { slot ->
              if (slot.modelId == modelId) slot.copy(delegatePolicy = policy) else slot
            }
        )
      }
    _blendConfig.value = nextCfg
    visionCoordinator?.setSlotDelegatePolicy(modelId, isPrimary, policy)
  }

  fun benchmarkActiveDelegates(frameBudgetMs: Float = _blendConfig.value.frameBudgetMs) {
    if (_isBenchmarkingDelegates.value) return
    val coord = ensureVisionCoordinator()
    _isBenchmarkingDelegates.value = true
    coord.benchmarkActiveModels(frameBudgetMs) {
      _isBenchmarkingDelegates.value = false
    }
  }

  fun selectLiveTargetAtNormalized(normX: Float, normY: Float): TrackedTarget? {
    val targets = _latestVisionResult.value?.trackedTargets.orEmpty()
    if (targets.isEmpty()) {
      _liveSelectedTargetId.value = null
      visionCoordinator?.setLockedTargetId(null)
      return null
    }
    val hit =
      targets.firstOrNull { t ->
        normX in (t.boxNormalized.left - 0.04f)..(t.boxNormalized.right + 0.04f) &&
          normY in (t.boxNormalized.top - 0.04f)..(t.boxNormalized.bottom + 0.04f)
      } ?: targets.minByOrNull { t ->
        hypot(t.boxNormalized.centerX() - normX, t.boxNormalized.centerY() - normY)
      }?.takeIf { t ->
        hypot(t.boxNormalized.centerX() - normX, t.boxNormalized.centerY() - normY) < 0.18f
      }
    val nextId = hit?.trackId
    _liveSelectedTargetId.value = nextId
    visionCoordinator?.setLockedTargetId(nextId)
    return hit
  }

  fun setTargetScaleLock(trackId: Int?, scaleRatio: Float?) {
    visionCoordinator?.setTargetScaleLock(trackId, scaleRatio)
  }

  fun setArSpatialEnabled(enabled: Boolean) {
    _arSpatialEnabled.value = enabled
    visionCoordinator?.setArSpatialEnabled(enabled)
  }

  fun importCompanionEncoderUri(uri: Uri, onComplete: (Boolean) -> Unit) {
    val modelId = _selectedModel.value?.id ?: run {
      onComplete(false)
      return
    }
    scope.launch(dispatchers.io) {
      val path = OpenVocabConfigStore.importCompanionFile(context, modelId, uri, "encoder.tflite")
      val ok = path != null
      if (ok) {
        updateOpenVocabPromptConfig { it.copy(textEncoderPath = path) }
      }
      withContext(dispatchers.main) { onComplete(ok) }
    }
  }

  fun importCompanionEmbeddingsUri(uri: Uri, onComplete: (Boolean) -> Unit) {
    val modelId = _selectedModel.value?.id ?: run {
      onComplete(false)
      return
    }
    scope.launch(dispatchers.io) {
      val path = OpenVocabConfigStore.importCompanionFile(context, modelId, uri, "embeddings.bin")
      val ok = path != null
      if (ok) {
        updateOpenVocabPromptConfig { it.copy(embeddingFilePath = path) }
      }
      withContext(dispatchers.main) { onComplete(ok) }
    }
  }

  fun inspectPtUri(uri: Uri) {
    scope.launch(dispatchers.io) {
      ptConverter.inspectUri(uri)
    }
  }

  fun convertPtUri(uri: Uri, config: PtConversionConfig = PtConversionConfig()) {
    scope.launch(dispatchers.io) {
      ptConverter.convertUri(uri, config)
    }
  }

  fun exportConvertedTflite(destUri: Uri, onComplete: (Result<Long>) -> Unit) {
    val outPath = ptResult.value?.outputFilePath
    val outFile = outPath?.let { File(it) }
    if (outFile == null || !outFile.exists()) {
      onComplete(Result.failure(IllegalStateException("No converted .tflite output available")))
      return
    }
    exportFile(outFile, destUri, onComplete)
  }

  fun importConvertedToRegistry(onComplete: (VisionModelSpec?) -> Unit) {
    val outPath = ptResult.value?.outputFilePath
    val outFile = outPath?.let { File(it) }
    if (outFile == null || !outFile.exists()) {
      onComplete(null)
      return
    }
    scope.launch(dispatchers.io) {
      val spec = VisionModelRegistry.importLocalFile(context, outFile)
      if (spec != null) {
        _availableModels.value = VisionModelRegistry.discoverModels(context)
        selectModel(spec)
      }
      withContext(dispatchers.main) { onComplete(spec) }
    }
  }

  fun clearPtSandbox() {
    scope.launch(dispatchers.io) {
      ptConverter.clearSandboxArtifacts()
    }
  }

  fun setSourceMode(mode: BenchmarkSourceMode) {
    if (_sourceMode.value == mode) return
    val wasRunning = _lifecycleState.value == BenchmarkLifecycleState.Running
    if (wasRunning) stopBenchmark()
    _sourceMode.value = mode
  }

  fun selectVideoFileUri(uri: Uri, onComplete: (VideoFileMetadata?) -> Unit) {
    scope.launch(dispatchers.io) {
      runCatching {
        context.contentResolver.takePersistableUriPermission(
          uri,
          android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
      }
      val meta = VideoFileBenchmarkSource.probeMetadata(context, uri)
      if (meta != null) {
        _videoPlaybackState.value =
          _videoPlaybackState.value.copy(
            selectedFile = meta,
            durationMs = meta.durationMs,
            positionMs = 0L,
            isPlaying = false,
            isPaused = false,
          )
        _sourceMode.value = BenchmarkSourceMode.VIDEO_FILE
      }
      withContext(dispatchers.main) { onComplete(meta) }
    }
  }

  fun toggleVideoPause() {
    val src = videoSource as? VideoFileBenchmarkSource ?: return
    val next = !_videoPlaybackState.value.isPaused
    src.setPaused(next)
    _videoPlaybackState.value = _videoPlaybackState.value.copy(isPaused = next, isPlaying = !next)
  }

  fun seekVideoToMs(ms: Long) {
    val dur = _videoPlaybackState.value.durationMs.coerceAtLeast(1L)
    val clamped = ms.coerceIn(0L, dur)
    (videoSource as? VideoFileBenchmarkSource)?.seekToMs(clamped)
    _videoPlaybackState.value = _videoPlaybackState.value.copy(positionMs = clamped)
  }

  fun setVideoLoopEnabled(loop: Boolean) {
    _videoPlaybackState.value = _videoPlaybackState.value.copy(loopEnabled = loop)
    (videoSource as? VideoFileBenchmarkSource)?.setLoopEnabled(loop)
  }

  fun setVideoPlaybackSpeed(speed: Float) {
    val clamped = speed.coerceIn(0.25f, 2.0f)
    _videoPlaybackState.value = _videoPlaybackState.value.copy(playbackSpeed = clamped)
    (videoSource as? VideoFileBenchmarkSource)?.setPlaybackSpeed(clamped)
  }

  fun updateOpenCvConfig(transform: (OpenCvProcessingConfig) -> OpenCvProcessingConfig) {
    val next = transform(_openCvConfig.value)
    _openCvConfig.value = next
    if (!next.anyEffectActive) {
      openCvProcessor.resetTemporalState()
      _openCvDiagnostics.value = OpenCvFrameDiagnostics(statusNote = if (next.enabled) "OpenCV ready" else "OpenCV bypassed")
    }
  }

  fun saveArSnapshot(bitmap: Bitmap, onComplete: (File?) -> Unit) {
    scope.launch(dispatchers.io) {
      val saved =
        runCatching {
          val dir = File(context.filesDir, "vision_benchmark/ar_snapshots").apply { mkdirs() }
          val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
          val outFile = File(dir, "ar_sim_$ts.png")
          FileOutputStream(outFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 95, fos)
          }
          arDroneSim.recordSnapshotSaved()
          outFile
        }.getOrNull()
      withContext(dispatchers.main) { onComplete(saved) }
    }
  }

  fun setOriginalPreviewNeeded(needed: Boolean) {
    originalPreviewWanted = needed
  }

  fun selectCamera(cameraId: String) {
    val cam = _cameras.value.firstOrNull { it.cameraId == cameraId } ?: return
    val (w, h) = parseResolution(cam.supportedResolutions.firstOrNull())
    val wasRunning = _lifecycleState.value == BenchmarkLifecycleState.Running
    if (wasRunning) stopBenchmark()
    _cameraConfig.value =
      _cameraConfig.value.copy(cameraId = cam.cameraId, captureWidth = w, captureHeight = h)
    if (wasRunning) startBenchmark()
  }

  fun selectCameraResolution(resString: String) {
    val (w, h) = parseResolution(resString)
    val wasRunning = _lifecycleState.value == BenchmarkLifecycleState.Running
    if (wasRunning) stopBenchmark()
    _cameraConfig.value = _cameraConfig.value.copy(captureWidth = w, captureHeight = h)
    if (wasRunning) startBenchmark()
  }

  fun selectProfile(profile: DegradationProfile) {
    _activeProfile.value = profile
    _manualConfig.value = profile.config
    _autoConfig.value = profile.autoConfig
  }

  fun updateManualConfig(transform: (ManualDegradationConfig) -> ManualDegradationConfig) {
    _manualConfig.value = transform(_manualConfig.value)
  }

  fun updateAutoConfig(transform: (AutoDegradationConfig) -> AutoDegradationConfig) {
    _autoConfig.value = transform(_autoConfig.value)
  }

  fun updateRecordingSelection(transform: (RecordingSelection) -> RecordingSelection) {
    _recordingSelection.value = transform(_recordingSelection.value)
  }

  fun saveCurrentAsCustomProfile(name: String, description: String) {
    val saved =
      repository.saveCustomProfile(
        name = name,
        description = description,
        config = _manualConfig.value,
        autoConfig = _autoConfig.value,
      )
    _profiles.value = repository.loadAllProfiles()
    _activeProfile.value = saved
  }

  fun duplicateProfile(source: DegradationProfile, newName: String) {
    val dup = repository.duplicateProfile(source, newName)
    _profiles.value = repository.loadAllProfiles()
    _activeProfile.value = dup
    _manualConfig.value = dup.config
    _autoConfig.value = dup.autoConfig
  }

  fun deleteCustomProfile(profileId: String) {
    if (repository.deleteCustomProfile(profileId)) {
      _profiles.value = repository.loadAllProfiles()
      if (_activeProfile.value.id == profileId) {
        selectProfile(BuiltInDegradationProfiles.defaultProfile())
      }
    }
  }

  fun startBenchmark() {
    if (_lifecycleState.value == BenchmarkLifecycleState.Running) return
    val mode = _sourceMode.value
    val selectedVideo = _videoPlaybackState.value.selectedFile
    if (mode == BenchmarkSourceMode.PHONE_CAMERA) {
      if (_cameras.value.isEmpty()) {
        _cameras.value = Camera2VideoSource.enumerateCameras(context)
      }
      if (_cameras.value.isEmpty()) {
        _lifecycleState.value = BenchmarkLifecycleState.Failed("No Camera2 device available")
        return
      }
    } else if (selectedVideo == null) {
      _lifecycleState.value = BenchmarkLifecycleState.Failed("Select a video file first")
      return
    }

    metricsCollector.reset()
    transmissionSimulator.reset()
    degradationEngine.ensureInitialized()
    degradationEngine.resetTemporalState()
    openCvProcessor.resetTemporalState()

    val sessionId =
      SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) +
        "_" +
        UUID.randomUUID().toString().take(4)
    currentSessionId = sessionId
    currentSessionDir = repository.createSessionDir(sessionId)
    recordingInitialized = false
    frameCounter = 0L
    sessionStartMs = SystemClock.elapsedRealtime()

    val coord = ensureVisionCoordinator()
    coord.resetTrackerStateAsync()
    coord.setEnabled(_cvEnabled.value)

    _lifecycleState.value = BenchmarkLifecycleState.Running
    startLinkWorker()
    startMetricsTicker()

    val newSource: BenchmarkVideoSource =
      if (mode == BenchmarkSourceMode.VIDEO_FILE && selectedVideo != null) {
        val pb = _videoPlaybackState.value
        _videoPlaybackState.value = pb.copy(isPlaying = true, isPaused = false, positionMs = 0L)
        VideoFileBenchmarkSource(
          context = context,
          fileMeta = selectedVideo,
          initialLoop = pb.loopEnabled,
          initialSpeed = pb.playbackSpeed,
          onFrame = { img, tsNs, rotDeg, isFront ->
            handleCameraFrame(img, tsNs, rotDeg, isFront)
          },
          onPositionUpdate = { posMs ->
            _videoPlaybackState.value = _videoPlaybackState.value.copy(positionMs = posMs)
          },
          onCompleted = {
            scope.launch(dispatchers.main) {
              _videoPlaybackState.value = _videoPlaybackState.value.copy(isPlaying = false)
              stopInternal(failedReason = null)
            }
          },
          onError = { err ->
            AutopilotLog.error(SubsystemTag.VIDEO, "Benchmark video file error: $err")
            scope.launch(dispatchers.main) {
              _videoPlaybackState.value = _videoPlaybackState.value.copy(isPlaying = false)
              stopInternal(failedReason = err)
            }
          },
        )
      } else {
        Camera2VideoSource(
          context = context,
          captureConfig = _cameraConfig.value,
          onFrame = { img, tsNs, rotDeg, isFront ->
            handleCameraFrame(img, tsNs, rotDeg, isFront)
          },
          onError = { err ->
            AutopilotLog.error(SubsystemTag.VISION, "Benchmark camera error: $err")
            scope.launch(dispatchers.main) {
              stopInternal(failedReason = err)
            }
          },
        )
      }
    videoSource = newSource
    if (!newSource.start()) {
      stopInternal(failedReason = "Unable to start ${newSource.sourceLabel}")
    }
  }

  fun pauseBenchmark() {
    if (_lifecycleState.value == BenchmarkLifecycleState.Running) {
      _lifecycleState.value = BenchmarkLifecycleState.Paused
      val src = videoSource as? VideoFileBenchmarkSource
      if (src != null) {
        src.setPaused(true)
        _videoPlaybackState.value = _videoPlaybackState.value.copy(isPaused = true, isPlaying = false)
      }
    }
  }

  fun resumeBenchmark() {
    if (_lifecycleState.value == BenchmarkLifecycleState.Paused) {
      _lifecycleState.value = BenchmarkLifecycleState.Running
      val src = videoSource as? VideoFileBenchmarkSource
      if (src != null) {
        src.setPaused(false)
        _videoPlaybackState.value = _videoPlaybackState.value.copy(isPaused = false, isPlaying = true)
      }
    }
  }

  fun stopBenchmark() {
    stopInternal(failedReason = null)
  }

  private fun stopInternal(failedReason: String?) {
    val current = _lifecycleState.value
    if (
      current == BenchmarkLifecycleState.Inactive ||
        current == BenchmarkLifecycleState.Stopping ||
        current == BenchmarkLifecycleState.Ready
    ) {
      if (failedReason != null) {
        _lifecycleState.value = BenchmarkLifecycleState.Failed(failedReason)
      }
      return
    }

    _lifecycleState.value = BenchmarkLifecycleState.Stopping
    metricsTickerJob?.cancel()
    metricsTickerJob = null

    videoSource?.stop()
    videoSource?.close()
    videoSource = null

    linkWorkerJob?.cancel()
    linkWorkerJob = null
    linkChannel?.close()
    linkChannel = null

    visionCoordinator?.setEnabled(false)
    codecSimulator.releaseCodecs()
    openCvProcessor.resetTemporalState()
    transmissionSimulator.reset()
    degradationEngine.resetTemporalState()
    clearAnnotatedFrameCache()
    _videoPlaybackState.value = _videoPlaybackState.value.copy(isPlaying = false, isPaused = false)

    val recordedFiles =
      synchronized(recordingLock) {
        val out =
          if (recordingInitialized) recordingCoordinator.stopAndFinalize() else emptyList()
        recordingInitialized = false
        out
      }

    val sessId = currentSessionId
    val finalSnapshot = metricsCollector.snapshot()
    _metrics.value = finalSnapshot

    if (sessId != null && (finalSnapshot.sourceFramesCount > 0L || recordedFiles.isNotEmpty())) {
      val camLabel =
        if (_sourceMode.value == BenchmarkSourceMode.VIDEO_FILE) {
          "Video: ${_videoPlaybackState.value.selectedFile?.displayName ?: "clip"}"
        } else {
          _cameras.value.firstOrNull { it.cameraId == _cameraConfig.value.cameraId }?.displayLabel
            ?: _cameraConfig.value.cameraId
        }
      val model = _selectedModel.value
      val metadata =
        BenchmarkSessionMetadata(
          sessionId = sessId,
          createdAtIso =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()),
          createdAtMs = System.currentTimeMillis(),
          deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
          cameraLabel = camLabel,
          modelId = model?.id ?: "none",
          modelName = model?.displayName ?: "No Model (Optical Flow only)",
          profileId = _activeProfile.value.id,
          profileName = _activeProfile.value.name,
          autoScenarioMode = _autoConfig.value.mode,
          autoSeed = _autoConfig.value.seed,
          config = _manualConfig.value,
          metricsSummary = finalSnapshot,
          recordedFiles = recordedFiles,
        )
      repository.saveSessionMetadata(metadata)
      _lastCompletedSession.value = metadata
      _savedSessions.value = repository.listSessions()
    }

    _lifecycleState.value =
      if (failedReason != null) {
        BenchmarkLifecycleState.Failed(failedReason)
      } else {
        BenchmarkLifecycleState.Completed(sessId)
      }
  }

  fun deleteSession(sessionId: String) {
    repository.deleteSession(sessionId)
    _savedSessions.value = repository.listSessions()
    if (_lastCompletedSession.value?.sessionId == sessionId) {
      _lastCompletedSession.value = null
    }
  }

  fun exportFile(sourceFile: File, destUri: Uri, onComplete: (Result<Long>) -> Unit) {
    scope.launch(dispatchers.io) {
      val res = repository.exportFileToUri(sourceFile, destUri)
      withContext(dispatchers.main) { onComplete(res) }
    }
  }

  fun exportComparisonJson(destUri: Uri, onComplete: (Result<Long>) -> Unit) {
    scope.launch(dispatchers.io) {
      val res =
        runCatching {
          val payload = repository.encodeComparisonReportJson(_comparisonResults.value)
          context.contentResolver.openOutputStream(destUri)?.use { out ->
            out.write(payload.toByteArray(Charsets.UTF_8))
          } ?: error("Unable to open output stream")
          payload.length.toLong()
        }
      withContext(dispatchers.main) { onComplete(res) }
    }
  }

  /**
   * Controlled Model Comparison: replays the exact recorded degraded MP4 video sequentially
   * across every selected YOLO model (or GPU vs CPU for a single model, or Optical Flow clean
   * vs degraded baseline when no `.tflite` weights are imported) through AUTOPILOT's shared
   * VisionPipelineCoordinator.
   */
  fun runControlledModelComparison(
    degradedVideoFile: File,
    models: List<VisionModelSpec>,
    maxFrames: Int = 120,
    originalVideoFile: File? = null,
  ) {
    if (_isComparingModels.value || !degradedVideoFile.exists()) return
    comparisonJob?.cancel()
    _isComparingModels.value = true
    _comparisonResults.value = emptyList()

    comparisonJob =
      scope.launch(dispatchers.io) {
        try {
          val coord = ensureVisionCoordinator()
          coord.setEnabled(false)
          coord.updateConfidenceThreshold(_confidenceThreshold.value)
          val results = mutableListOf<ModelComparisonEntry>()

          if (models.size >= 2) {
            for ((idx, model) in models.withIndex()) {
              _comparisonProgressText.value =
                "Evaluating ${model.displayName} (${idx + 1}/${models.size})..."
              val av = coord.selectModelSync(model, _preferGpu.value)
              results.add(
                evaluateReplayTarget(
                  coord = coord,
                  videoFile = degradedVideoFile,
                  entryId = model.id,
                  entryName = model.displayName,
                  availability = av,
                  requireMl = true,
                  maxFrames = maxFrames,
                )
              )
              _comparisonResults.value = results.toList()
            }
            _comparisonProgressText.value = "Comparison complete (${results.size} models)"
          } else if (models.size == 1) {
            val single = models.first()
            val targets = listOf(true to "GPU", false to "CPU")
            for ((idx, pair) in targets.withIndex()) {
              val (gpu, accLabel) = pair
              _comparisonProgressText.value =
                "Evaluating ${single.displayName} ($accLabel, ${idx + 1}/2)..."
              val av = coord.selectModelSync(single, gpu)
              results.add(
                evaluateReplayTarget(
                  coord = coord,
                  videoFile = degradedVideoFile,
                  entryId = "${single.id}_${accLabel.lowercase(Locale.US)}",
                  entryName = "${single.displayName} ($accLabel)",
                  availability = av,
                  requireMl = true,
                  maxFrames = maxFrames,
                )
              )
              _comparisonResults.value = results.toList()
            }
            _comparisonProgressText.value =
              "Accelerator comparison complete (${single.displayName}: GPU vs CPU)"
          } else {
            val av = coord.selectModelSync(null, _preferGpu.value)
            val replayTargets =
              buildList {
                add("degraded_flow" to ("Optical Flow (Degraded MP4)" to degradedVideoFile))
                if (originalVideoFile != null && originalVideoFile.exists()) {
                  add("original_flow" to ("Optical Flow (Original MP4)" to originalVideoFile))
                }
              }
            for ((idx, item) in replayTargets.withIndex()) {
              val (id, labelFile) = item
              val (label, file) = labelFile
              _comparisonProgressText.value =
                "Benchmarking $label (${idx + 1}/${replayTargets.size})..."
              results.add(
                evaluateReplayTarget(
                  coord = coord,
                  videoFile = file,
                  entryId = id,
                  entryName = label,
                  availability = av,
                  requireMl = false,
                  maxFrames = maxFrames,
                )
              )
              _comparisonResults.value = results.toList()
            }
            _comparisonProgressText.value =
              "Optical Flow baseline complete (import .tflite weights to benchmark YOLO models)"
          }
        } finally {
          _isComparingModels.value = false
        }
      }
  }

  private fun evaluateReplayTarget(
    coord: VisionPipelineCoordinator,
    videoFile: File,
    entryId: String,
    entryName: String,
    availability: DetectorAvailability,
    requireMl: Boolean,
    maxFrames: Int,
  ): ModelComparisonEntry {
    val latencies = mutableListOf<Float>()
    var detTotal = 0
    var confSum = 0f
    var confCount = 0
    var skipped = 0
    val runStartNs = System.nanoTime()

    val decoded =
      RecordedMp4FrameReader.readAllFrames(videoFile, maxFrames = maxFrames) { _, bmp, ptsUs ->
        val res =
          kotlinx.coroutines.runBlocking {
            coord.processFrameSynchronously(
              bitmap = bmp,
              isSynthetic = false,
              frameTimestampUs = ptsUs,
            )
          }
        if (!requireMl || res.mlInferenceExecuted) {
          latencies.add(
            if (requireMl) res.stageTimingsMs.totalMs else res.stageTimingsMs.trackingFlowMs
          )
          detTotal += res.trackedTargets.size
          res.trackedTargets.forEach { t ->
            confSum += t.confidence
            confCount++
          }
        } else {
          skipped++
        }
      }

    val totalElapsedSec = ((System.nanoTime() - runStartNs) / 1_000_000_000f).coerceAtLeast(0.001f)
    val stats = PercentileStats.fromValues(latencies)
    return ModelComparisonEntry(
      modelId = entryId,
      modelName = entryName,
      framesProcessed = decoded,
      totalDetections = detTotal,
      avgDetectionsPerFrame = if (decoded > 0) detTotal.toFloat() / decoded else 0f,
      avgConfidence = if (confCount > 0) confSum / confCount else 0f,
      avgInferenceMs = stats.avg,
      p50InferenceMs = stats.p50,
      p95InferenceMs = stats.p95,
      p99InferenceMs = stats.p99,
      achievedFps = latencies.size.toFloat() / totalElapsedSec,
      skippedFrames = skipped,
      statusLabel =
        if (!requireMl) {
          "Flow-only baseline (No .tflite loaded)"
        } else {
          when (availability) {
            is DetectorAvailability.Ready -> "OK (${availability.acceleratorLabel})"
            is DetectorAvailability.ModelNotProvisioned -> "Missing weights"
            is DetectorAvailability.Unavailable -> availability.reason
          }
        },
    )
  }

  private fun startLinkWorker() {
    linkWorkerJob?.cancel()
    linkChannel?.close()
    val ch =
      Channel<PendingLinkFrame>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { dropped -> dropped.degradedBitmap.recycle() },
      )
    linkChannel = ch
    linkWorkerJob =
      scope.launch(dispatchers.default) {
        for (item in ch) {
          var codecBitmap: Bitmap? = null
          var cvBitmap: Bitmap? = null
          var finalBitmap: Bitmap? = null
          var dupBitmap: Bitmap? = null
          try {
            if (_lifecycleState.value != BenchmarkLifecycleState.Running) {
              continue
            }
            val codecResult =
              codecSimulator.applyIfEnabled(
                input = item.degradedBitmap,
                config = item.effectiveConfig,
                seed = item.frameSeed,
              )
            codecBitmap = codecResult.bitmap

            val cvCfg = _openCvConfig.value
            val cvResult =
              openCvProcessor.process(
                inputBitmap = codecResult.bitmap,
                config = cvCfg,
                lensDistortionHint = item.effectiveConfig.lensDistortion,
              )
            cvBitmap = cvResult.outputBitmap
            _openCvDiagnostics.value = cvResult.diagnostics

            val evalNowMs = SystemClock.elapsedRealtime()
            val txDecision =
              transmissionSimulator.evaluate(
                sourceBitmap = cvResult.outputBitmap,
                nowMs = evalNowMs,
                config = item.effectiveConfig,
                seed = item.frameSeed,
              )

            val jitterMs = txDecision.simulatedJitterDelayMs.coerceIn(0L, 250L)
            if (jitterMs > 0L) {
              delay(jitterMs)
            }
            if (_lifecycleState.value != BenchmarkLifecycleState.Running) {
              continue
            }

            val arrivalMs = SystemClock.elapsedRealtime()
            metricsCollector.recordTransmissionOutcome(
              outcome = txDecision.outcome,
              transformMs = item.transformMs,
              codecMs = codecResult.elapsedMs,
              codecStatus = codecResult.statusLabel,
              stageLabel = item.stageLabel,
              nowMs = arrivalMs,
            )

            val resolvedFinal = txDecision.outputBitmap ?: continue
            finalBitmap = resolvedFinal
            dupBitmap = txDecision.duplicatedExtraBitmap
            _degradedPreview.value = resolvedFinal.copy(Bitmap.Config.ARGB_8888, false)

            val recSel = _recordingSelection.value
            ensureRecordingStarted(
              recSel = recSel,
              cleanW = item.cleanWidth,
              cleanH = item.cleanHeight,
              degW = item.degradedWidth,
              degH = item.degradedHeight,
              targetFps = item.effectiveConfig.targetFps,
            )
            if (recordingInitialized && recSel.recordDegraded) {
              recordingCoordinator.enqueueDegraded(resolvedFinal, item.ptsUs)
            }

            val coord = visionCoordinator
            if (_cvEnabled.value && coord != null) {
              if (recordingInitialized && recSel.recordAnnotated) {
                putAnnotatedFrame(item.ptsUs, resolvedFinal)
              }
              coord.submitFrameWithTimestamp(
                resolvedFinal,
                isSynthetic = false,
                frameTimestampUs = item.ptsUs,
              )
              val duplicate = txDecision.duplicatedExtraBitmap
              if (duplicate != null) {
                if (recordingInitialized && recSel.recordAnnotated) {
                  putAnnotatedFrame(item.ptsUs + 1000L, duplicate)
                }
                coord.submitFrameWithTimestamp(
                  duplicate,
                  isSynthetic = false,
                  frameTimestampUs = item.ptsUs + 1000L,
                )
              }
            } else if (recordingInitialized && recSel.recordAnnotated) {
              recordingCoordinator.enqueueAnnotated(resolvedFinal, null, item.stageLabel, item.ptsUs)
            }
          } finally {
            if (
              cvBitmap != null &&
                cvBitmap !== codecBitmap &&
                cvBitmap !== item.degradedBitmap &&
                cvBitmap !== finalBitmap &&
                cvBitmap !== dupBitmap &&
                !cvBitmap.isRecycled
            ) {
              cvBitmap.recycle()
            }
            if (
              codecBitmap != null &&
                codecBitmap !== item.degradedBitmap &&
                codecBitmap !== finalBitmap &&
                codecBitmap !== dupBitmap &&
                !codecBitmap.isRecycled
            ) {
              codecBitmap.recycle()
            }
            if (
              item.degradedBitmap !== finalBitmap &&
                item.degradedBitmap !== dupBitmap &&
                !item.degradedBitmap.isRecycled
            ) {
              item.degradedBitmap.recycle()
            }
          }
        }
      }
  }

  private fun putAnnotatedFrame(ptsUs: Long, src: Bitmap) {
    val copy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return
    synchronized(annotatedCacheLock) {
      annotatedFrameCache.put(ptsUs, copy)?.let { prev ->
        if (prev !== copy && !prev.isRecycled) prev.recycle()
      }
      while (annotatedFrameCache.size > 6) {
        val it = annotatedFrameCache.entries.iterator()
        if (!it.hasNext()) break
        val oldest = it.next()
        it.remove()
        if (!oldest.value.isRecycled) oldest.value.recycle()
      }
    }
  }

  private fun takeAnnotatedFrame(ptsUs: Long): Bitmap? {
    synchronized(annotatedCacheLock) {
      val exact = annotatedFrameCache.remove(ptsUs)
      val it = annotatedFrameCache.entries.iterator()
      while (it.hasNext()) {
        val entry = it.next()
        if (entry.key < ptsUs) {
          it.remove()
          if (!entry.value.isRecycled) entry.value.recycle()
        } else {
          break
        }
      }
      return exact
    }
  }

  private fun clearAnnotatedFrameCache() {
    synchronized(annotatedCacheLock) {
      annotatedFrameCache.values.forEach { bmp ->
        if (!bmp.isRecycled) bmp.recycle()
      }
      annotatedFrameCache.clear()
    }
  }

  private fun ensureRecordingStarted(
    recSel: RecordingSelection,
    cleanW: Int,
    cleanH: Int,
    degW: Int,
    degH: Int,
    targetFps: Int,
  ) {
    if (recordingInitialized || !recSel.anyEnabled) return
    val dir = currentSessionDir ?: return
    synchronized(recordingLock) {
      if (!recordingInitialized && _lifecycleState.value == BenchmarkLifecycleState.Running) {
        recordingInitialized = true
        recordingCoordinator.startSession(
          sessionDir = dir,
          selection = recSel,
          originalW = cleanW,
          originalH = cleanH,
          degradedW = degW,
          degradedH = degH,
          targetFps = targetFps,
        )
      }
    }
  }

  private fun handleCameraFrame(
    image: android.media.Image,
    timestampNs: Long,
    rotationDeg: Int,
    isFrontFacing: Boolean,
  ) {
    if (_lifecycleState.value != BenchmarkLifecycleState.Running) return
    val nowMs = SystemClock.elapsedRealtime()
    metricsCollector.recordSourceFrame(nowMs)

    if (!isProcessingFrame.compareAndSet(false, true)) {
      return
    }
    try {
      val idx = frameCounter++
      val elapsedMs = (nowMs - sessionStartMs).coerceAtLeast(0L)
      val scheduled =
        AutoDegradationScheduler.evaluate(_manualConfig.value, _autoConfig.value, elapsedMs, idx)

      val oscBoost =
        transmissionSimulator.oscillationCompressionBoost(
          scheduled.effectiveConfig.transmission.qualityOscillationEnabled,
          elapsedMs,
        )
      val effectiveConfig =
        scheduled.effectiveConfig.copy(
          compressionBlockStrength =
            (scheduled.effectiveConfig.compressionBlockStrength + oscBoost).coerceIn(0f, 1f)
        )

      val recSel = _recordingSelection.value
      val needClean = recSel.recordOriginal || originalPreviewWanted
      val degOutput =
        degradationEngine.processCameraImage(
          image = image,
          rotationDeg = rotationDeg,
          mirrorH = isFrontFacing,
          config = effectiveConfig,
          frameSeed = scheduled.frameSeed,
          needCleanOutput = needClean,
        ) ?: return

      val orientedW =
        if (rotationDeg == 90 || rotationDeg == 270) image.height else image.width
      val orientedH =
        if (rotationDeg == 90 || rotationDeg == 270) image.width else image.height
      val ptsUs = (timestampNs / 1000L).coerceAtLeast(idx * 33_333L)

      val cleanBmp = degOutput.cleanBitmap
      if (cleanBmp != null) {
        if (originalPreviewWanted) {
          _originalPreview.value = cleanBmp.copy(Bitmap.Config.ARGB_8888, false)
        }
        if (recSel.recordOriginal) {
          ensureRecordingStarted(
            recSel = recSel,
            cleanW = cleanBmp.width,
            cleanH = cleanBmp.height,
            degW = degOutput.width,
            degH = degOutput.height,
            targetFps = effectiveConfig.targetFps,
          )
          if (recordingInitialized) {
            recordingCoordinator.enqueueOriginal(cleanBmp, ptsUs)
          }
        }
      }

      val degCopy = degOutput.degradedBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
      val enqueued =
        linkChannel?.trySend(
          PendingLinkFrame(
            degradedBitmap = degCopy,
            cleanWidth = cleanBmp?.width ?: orientedW,
            cleanHeight = cleanBmp?.height ?: orientedH,
            degradedWidth = degOutput.width,
            degradedHeight = degOutput.height,
            effectiveConfig = effectiveConfig,
            frameSeed = scheduled.frameSeed,
            transformMs = degOutput.transformAndDegradeMs,
            stageLabel = scheduled.stageLabel,
            ptsUs = ptsUs,
          )
        )
      if (enqueued?.isSuccess != true) {
        degCopy.recycle()
      }
    } finally {
      isProcessingFrame.set(false)
    }
  }

  private fun ensureVisionCoordinator(): VisionPipelineCoordinator {
    visionCoordinator?.let { return it }
    val created =
      VisionPipelineCoordinator(
        appContext = context,
        dispatchers = dispatchers,
        preferGpu = _preferGpu.value,
        initialModelSpec = _selectedModel.value,
        sessionName = "benchmark",
      )
    created.updateConfidenceThreshold(_confidenceThreshold.value)
    created.setBlendConfig(_blendConfig.value, _preferGpu.value)
    created.setArSpatialEnabled(_arSpatialEnabled.value)
    visionCoordinator = created

    visionObserverJob?.cancel()
    visionObserverJob =
      scope.launch {
        launch {
          created.availability.collect { av -> _detectorAvailability.value = av }
        }
        launch {
          created.inspectionReport.collect { rep -> _inspectionReport.value = rep }
        }
        launch {
          created.openVocabConfig.collect { cfg -> _openVocabConfig.value = cfg }
        }
        launch {
          created.slotStatuses.collect { statuses -> _slotStatuses.value = statuses }
        }
        launch {
          created.delegateBenchmarks.collect { map -> _delegateBenchmarks.value = map }
        }
        launch {
          created.blendConfig.collect { cfg -> _blendConfig.value = cfg }
        }
        launch {
          arDroneSim.state.collect { simSt ->
            created.setLockedTargetId(simSt.selectedTargetId ?: _liveSelectedTargetId.value)
          }
        }
        launch {
          created.latestResult.collect { res ->
            if (res == null) return@collect
            _latestVisionResult.value = res
            arDroneSim.feedVisionResult(res)
            val detCount = res.trackedTargets.size
            val avgConf =
              if (detCount > 0) res.trackedTargets.map { it.confidence }.average().toFloat() else 0f
            val modelLabel =
              when (val av = res.detectorAvailability) {
                is DetectorAvailability.Ready -> av.modelLabel
                else -> _selectedModel.value?.displayName ?: "No .tflite loaded (Flow only)"
              }
            metricsCollector.recordVisionResult(
              mlExecuted = res.mlInferenceExecuted,
              modelLabel = modelLabel,
              preprocessMs = res.stageTimingsMs.preprocessMs,
              inferenceMs = res.stageTimingsMs.inferenceMs,
              postprocessMs = res.stageTimingsMs.postprocessMs,
              trackFlowMs = res.stageTimingsMs.trackingFlowMs,
              totalStageMs = res.stageTimingsMs.totalMs,
              detectionCount = detCount,
              trackCount = detCount,
              avgConfidence = avgConf,
              queueDepth = if (isProcessingFrame.get()) 1 else 0,
            )
            if (recordingInitialized && _recordingSelection.value.recordAnnotated) {
              val syncedFrame = takeAnnotatedFrame(res.frameTimestampUs)
              val frameToRender = syncedFrame ?: _degradedPreview.value
              if (frameToRender != null && !frameToRender.isRecycled) {
                recordingCoordinator.enqueueAnnotated(
                  degradedBitmap = frameToRender,
                  visionResult = res,
                  stageLabel = _metrics.value.activeStageLabel,
                  ptsUs = res.frameTimestampUs,
                )
              }
              if (syncedFrame != null && !syncedFrame.isRecycled) {
                syncedFrame.recycle()
              }
            }
          }
        }
      }
    return created
  }

  private fun startMetricsTicker() {
    metricsTickerJob?.cancel()
    metricsTickerJob =
      scope.launch {
        while (isActive) {
          if (_lifecycleState.value == BenchmarkLifecycleState.Running) {
            _metrics.value = metricsCollector.snapshot()
          }
          delay(250L)
        }
      }
  }

  private fun parseResolution(text: String?): Pair<Int, Int> {
    if (text.isNullOrBlank()) return 1280 to 720
    val parts = text.split("x", "×")
    val w = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 1280
    val h = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 720
    return w.coerceIn(320, 1920) to h.coerceIn(240, 1080)
  }

  override fun close() {
    stopInternal(failedReason = null)
    arDroneSim.stopSimulationLoop()
    comparisonJob?.cancel()
    visionObserverJob?.cancel()
    visionCoordinator?.close()
    visionCoordinator = null
    degradationEngine.close()
    codecSimulator.close()
    openCvProcessor.close()
    scope.cancel()
    _lifecycleState.value = BenchmarkLifecycleState.Inactive
  }
}
