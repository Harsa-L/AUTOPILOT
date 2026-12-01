package com.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import com.autopilot.core.common.AutopilotDispatchers
import com.autopilot.core.common.CloseableDispatcher
import com.autopilot.nativecore.AutopilotNativeBridge
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Isolated frame-input adapter boundary for feeding frames into AUTOPILOT's
 * production CV pipeline (LiteRT + C++20 NativeVisionEngine) without touching
 * flight control or sharing mutable session state.
 */
interface VisionFrameInputAdapter : AutoCloseable {
  val latestResult: StateFlow<VisionFrameResult?>
  val availability: StateFlow<DetectorAvailability>
  val calibration: StateFlow<CameraCalibrationConfig>

  fun initializeAsync()
  fun setEnabled(active: Boolean)
  fun updateCalibration(focalLengthPx: Float, isCalibrated: Boolean)
  fun updateConfidenceThreshold(threshold: Float)
  fun selectModel(spec: VisionModelSpec?, preferGpu: Boolean = true)
  fun submitFrame(bitmap: Bitmap, isSynthetic: Boolean)
  suspend fun processFrameSynchronously(
    bitmap: Bitmap,
    isSynthetic: Boolean,
    frameTimestampUs: Long = 0L,
  ): VisionFrameResult
}

/**
 * Coordinates the bounded-queue vision pipeline on a dedicated single-thread dispatcher.
 * Combines framework-independent ObjectDetector (LiteRT YOLO/YOLOE/YOLO-WORLD) with
 * C++20 NativeVisionEngine (Lucas-Kanade optical flow, multi-object tracking, monocular depth).
 *
 * Each instance owns an isolated native handle, detector, dispatcher, and state flows so
 * production flight CV, Vision Benchmark Studio, and AR Drone Sim never share mutable state.
 */
class VisionPipelineCoordinator(
  private val appContext: Context,
  private val dispatchers: AutopilotDispatchers,
  preferGpu: Boolean = true,
  initialModelSpec: VisionModelSpec? = null,
  private val sessionName: String = "production",
) : VisionFrameInputAdapter {

  private val detector = LiteRtYolo26Detector(appContext, preferGpu, initialModelSpec)
  private val auxiliaryDetectors = mutableListOf<Pair<AuxiliaryModelConfig, LiteRtYolo26Detector>>()
  private val arSpatialAnalyzer = ArSpatialAnalyzer(appContext)
  private val reIdTracker = OpticalFlowTargetReIdTracker()
  private val visionDispatcher: CloseableDispatcher =
    dispatchers.newSingleThreadVisionDispatcher("autopilot-litert-$sessionName")
  private val visionScope = CoroutineScope(visionDispatcher.dispatcher)

  private val _latestResult = MutableStateFlow<VisionFrameResult?>(null)
  override val latestResult: StateFlow<VisionFrameResult?> = _latestResult.asStateFlow()

  private val _availability = MutableStateFlow(detector.availability)
  override val availability: StateFlow<DetectorAvailability> = _availability.asStateFlow()

  private val _calibration = MutableStateFlow(CameraCalibrationConfig())
  override val calibration: StateFlow<CameraCalibrationConfig> = _calibration.asStateFlow()

  private val _inspectionReport = MutableStateFlow<TfliteModelInspectionReport?>(null)
  val inspectionReport: StateFlow<TfliteModelInspectionReport?> = _inspectionReport.asStateFlow()

  private val _openVocabConfig = MutableStateFlow<OpenVocabPromptConfig?>(null)
  val openVocabConfig: StateFlow<OpenVocabPromptConfig?> = _openVocabConfig.asStateFlow()

  private val _blendConfig = MutableStateFlow(MultiModelBlendConfig())
  val blendConfig: StateFlow<MultiModelBlendConfig> = _blendConfig.asStateFlow()

  private val _slotStatuses = MutableStateFlow<List<MultiModelSlotStatus>>(emptyList())
  val slotStatuses: StateFlow<List<MultiModelSlotStatus>> = _slotStatuses.asStateFlow()

  private val _delegateBenchmarks = MutableStateFlow(DelegateBenchmarkStore.loadAll(appContext))
  val delegateBenchmarks: StateFlow<Map<String, DelegateBenchmarkRecord>> = _delegateBenchmarks.asStateFlow()

  private val _arSpatialEnabled = MutableStateFlow(false)
  val arSpatialEnabled: StateFlow<Boolean> = _arSpatialEnabled.asStateFlow()

  private val _availableModels = MutableStateFlow<List<VisionModelSpec>>(emptyList())
  val availableModels: StateFlow<List<VisionModelSpec>> = _availableModels.asStateFlow()

  val activeModelSpec: VisionModelSpec?
    get() = detector.activeModelSpec

  @Volatile private var lockedTargetId: Int? = null

  private val enabled = AtomicBoolean(false)
  private val frameQueue =
    Channel<Triple<Bitmap, Boolean, Long>>(
      capacity = 1,
      onBufferOverflow = BufferOverflow.DROP_OLDEST,
      onUndeliveredElement = { dropped ->
        if (!dropped.first.isRecycled) dropped.first.recycle()
      },
    )
  private var workerJob: Job? = null
  private var nativeVisionHandle: Long = 0L
  @Volatile private var confidenceThreshold: Float = 0.40f
  @Volatile private var preferGpuFlag: Boolean = preferGpu

  private val flowWidth = 160
  private val flowHeight = 120
  private val rgbDirectBuffer = ByteBuffer.allocateDirect(flowWidth * flowHeight * 3)
  private val flowPixels = IntArray(flowWidth * flowHeight)
  private val flowBitmap = Bitmap.createBitmap(flowWidth, flowHeight, Bitmap.Config.ARGB_8888)
  private val flowCanvas = Canvas(flowBitmap)
  private val flowDstRect = Rect(0, 0, flowWidth, flowHeight)

  override fun initializeAsync() {
    visionScope.launch {
      _availableModels.value = VisionModelRegistry.discoverModels(appContext)
      ensureInitializedOnWorker()
    }
  }

  fun refreshAvailableModels() {
    visionScope.launch {
      _availableModels.value = VisionModelRegistry.discoverModels(appContext)
    }
  }

  override fun selectModel(spec: VisionModelSpec?, preferGpu: Boolean) {
    visionScope.launch {
      preferGpuFlag = preferGpu
      applyModelSelectionOnWorker(spec, preferGpu)
    }
  }

  suspend fun selectModelSync(spec: VisionModelSpec?, preferGpu: Boolean): DetectorAvailability =
    withContext(visionDispatcher.dispatcher) {
      preferGpuFlag = preferGpu
      applyModelSelectionOnWorker(spec, preferGpu)
    }

  fun updateOpenVocabPromptConfig(config: OpenVocabPromptConfig) {
    visionScope.launch {
      detector.updateOpenVocabConfig(config)
      auxiliaryDetectors.forEach { (_, auxDet) ->
        if (auxDet.activeModelSpec?.id == config.modelId || auxDet.activeModelSpec?.supportsOpenVocab == true) {
          auxDet.updateOpenVocabConfig(config.copy(modelId = auxDet.activeModelSpec?.id ?: config.modelId))
        }
      }
      _openVocabConfig.value = detector.activeOpenVocabConfig
    }
  }

  fun setBlendConfig(config: MultiModelBlendConfig, preferGpu: Boolean = preferGpuFlag) {
    visionScope.launch {
      preferGpuFlag = preferGpu
      val sanitizedSlots = config.auxiliarySlots.distinctBy { it.modelId }.take(2)
      val cleanConfig = config.copy(auxiliarySlots = sanitizedSlots)
      val prevPrimaryPolicy = _blendConfig.value.primaryDelegatePolicy
      _blendConfig.value = cleanConfig
      if (prevPrimaryPolicy != cleanConfig.primaryDelegatePolicy) {
        detector.setDelegatePolicy(cleanConfig.primaryDelegatePolicy)
        detector.setPreferGpu(preferGpu)
        _availability.value = detector.initialize()
      }
      rebuildAuxiliaryDetectorsOnWorker(cleanConfig, preferGpu)
      publishSlotStatusesOnWorker(emptyMap())
    }
  }

  fun setSlotDelegatePolicy(
    modelId: String,
    isPrimary: Boolean,
    policy: HardwareDelegatePolicy,
  ) {
    visionScope.launch {
      if (isPrimary) {
        _blendConfig.value = _blendConfig.value.copy(primaryDelegatePolicy = policy)
        detector.setDelegatePolicy(policy)
        detector.setPreferGpu(preferGpuFlag)
        _availability.value = detector.initialize()
      } else {
        val nextSlots =
          _blendConfig.value.auxiliarySlots.map { slot ->
            if (slot.modelId == modelId) slot.copy(delegatePolicy = policy) else slot
          }
        _blendConfig.value = _blendConfig.value.copy(auxiliarySlots = nextSlots)
        rebuildAuxiliaryDetectorsOnWorker(_blendConfig.value, preferGpuFlag)
      }
      publishSlotStatusesOnWorker(emptyMap())
    }
  }

  fun benchmarkActiveModels(
    frameBudgetMs: Float = _blendConfig.value.frameBudgetMs,
    onComplete: (List<DelegateBenchmarkRecord>) -> Unit = {},
  ) {
    visionScope.launch {
      val records = ArrayList<DelegateBenchmarkRecord>(3)
      detector.benchmarkDelegates(frameBudgetMs)?.let { rec ->
        records.add(rec)
      }
      _availability.value = detector.availability
      _inspectionReport.value = detector.lastInspectionReport

      val nextSlots = ArrayList<AuxiliaryModelConfig>(_blendConfig.value.auxiliarySlots.size)
      for ((cfg, auxDet) in auxiliaryDetectors) {
        if (cfg.enabled) {
          val rec = auxDet.benchmarkDelegates(frameBudgetMs)
          if (rec != null) records.add(rec)
          nextSlots.add(cfg.copy(delegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET))
        } else {
          nextSlots.add(cfg)
        }
      }
      _blendConfig.value =
        _blendConfig.value.copy(
          primaryDelegatePolicy = HardwareDelegatePolicy.AUTO_BUDGET,
          frameBudgetMs = frameBudgetMs,
          auxiliarySlots = if (nextSlots.isNotEmpty()) nextSlots else _blendConfig.value.auxiliarySlots,
        )
      _delegateBenchmarks.value = DelegateBenchmarkStore.loadAll(appContext)
      publishSlotStatusesOnWorker(emptyMap())
      withContext(dispatchers.main) { onComplete(records) }
    }
  }

  fun setLockedTargetId(trackId: Int?) {
    lockedTargetId = trackId
  }

  fun setTargetScaleLock(trackId: Int?, scaleRatio: Float?) {
    visionScope.launch {
      reIdTracker.setScaleLock(trackId, scaleRatio)
    }
  }

  fun setEnabledTasks(tasks: Set<VisionTaskType>) {
    _blendConfig.value = _blendConfig.value.copy(enabledTasks = tasks)
  }

  fun setArSpatialEnabled(active: Boolean) {
    _arSpatialEnabled.value = active
  }

  private fun rebuildAuxiliaryDetectorsOnWorker(
    config: MultiModelBlendConfig,
    preferGpu: Boolean,
  ) {
    auxiliaryDetectors.forEach { (_, det) -> runCatching { det.close() } }
    auxiliaryDetectors.clear()
    if (!config.enabled || config.blendMode == MultiModelBlendMode.PRIMARY_ONLY) return
    val catalog = VisionModelRegistry.discoverModels(appContext).also { _availableModels.value = it }
    for (slot in config.auxiliarySlots.take(2)) {
      if (!slot.enabled) continue
      val spec = catalog.firstOrNull { it.id == slot.modelId } ?: continue
      val auxDet = LiteRtYolo26Detector(appContext, preferGpu, spec)
      auxDet.setDelegatePolicy(slot.delegatePolicy)
      auxDet.initialize()
      auxiliaryDetectors.add(slot to auxDet)
    }
  }

  private fun applyModelSelectionOnWorker(
    spec: VisionModelSpec?,
    preferGpu: Boolean,
  ): DetectorAvailability {
    detector.setPreferGpu(preferGpu)
    detector.setDelegatePolicy(_blendConfig.value.primaryDelegatePolicy)
    detector.setModelSpec(spec)
    reIdTracker.clearAll()
    if (nativeVisionHandle != 0L && AutopilotNativeBridge.isNativeLoaded) {
      AutopilotNativeBridge.nativeResetVisionEngine(nativeVisionHandle)
    }
    val av = detector.initialize()
    _availability.value = av
    _inspectionReport.value = detector.lastInspectionReport
    _openVocabConfig.value = detector.activeOpenVocabConfig
    _availableModels.value = VisionModelRegistry.discoverModels(appContext)
    _delegateBenchmarks.value = DelegateBenchmarkStore.loadAll(appContext)
    publishSlotStatusesOnWorker(emptyMap())
    return av
  }

  fun importYoloModel(uri: Uri, onResult: (Boolean) -> Unit) {
    visionScope.launch {
      val ok = detector.importModelFromUri(uri)
      if (ok) {
        _availability.value = detector.initialize()
        _inspectionReport.value = detector.lastInspectionReport
        _openVocabConfig.value = detector.activeOpenVocabConfig
        _availableModels.value = VisionModelRegistry.discoverModels(appContext)
        publishSlotStatusesOnWorker(emptyMap())
      }
      onResult(ok)
    }
  }

  override fun updateCalibration(focalLengthPx: Float, isCalibrated: Boolean) {
    _calibration.value = CameraCalibrationConfig(focalLengthPx, isCalibrated)
  }

  override fun updateConfidenceThreshold(threshold: Float) {
    confidenceThreshold = threshold.coerceIn(0.15f, 0.90f)
  }

  override fun setEnabled(active: Boolean) {
    enabled.set(active)
    if (active && workerJob == null) {
      startWorker()
    } else if (!active) {
      drainFrameQueue()
      _latestResult.value = null
    }
  }

  private fun drainFrameQueue() {
    while (true) {
      val dropped = frameQueue.tryReceive().getOrNull() ?: break
      if (!dropped.first.isRecycled) {
        dropped.first.recycle()
      }
    }
  }

  override fun submitFrame(bitmap: Bitmap, isSynthetic: Boolean) {
    submitFrameWithTimestamp(bitmap, isSynthetic, frameTimestampUs = 0L)
  }

  fun submitFrameWithTimestamp(bitmap: Bitmap, isSynthetic: Boolean, frameTimestampUs: Long) {
    if (!enabled.get()) return
    val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
    val result = frameQueue.trySend(Triple(copy, isSynthetic, frameTimestampUs))
    if (result.isFailure) {
      copy.recycle()
    }
  }

  override suspend fun processFrameSynchronously(
    bitmap: Bitmap,
    isSynthetic: Boolean,
    frameTimestampUs: Long,
  ): VisionFrameResult =
    withContext(visionDispatcher.dispatcher) {
      ensureInitializedOnWorker()
      executeSingleFrame(bitmap, isSynthetic, frameTimestampUs, recycleFrame = false)
    }

  fun resetTrackerStateAsync() {
    visionScope.launch {
      reIdTracker.clearAll()
      if (nativeVisionHandle != 0L && AutopilotNativeBridge.isNativeLoaded) {
        AutopilotNativeBridge.nativeResetVisionEngine(nativeVisionHandle)
      }
      _latestResult.value = null
    }
  }

  private fun ensureInitializedOnWorker() {
    if (nativeVisionHandle == 0L && AutopilotNativeBridge.isNativeLoaded) {
      nativeVisionHandle = AutopilotNativeBridge.nativeCreateVisionEngine()
    }
    if (detector.availability !is DetectorAvailability.Ready) {
      _availability.value = detector.initialize()
      _inspectionReport.value = detector.lastInspectionReport
      _openVocabConfig.value = detector.activeOpenVocabConfig
      publishSlotStatusesOnWorker(emptyMap())
    }
  }

  private fun startWorker() {
    workerJob =
      visionScope.launch {
        ensureInitializedOnWorker()
        for ((frame, isSynthetic, timestampUs) in frameQueue) {
          if (!enabled.get()) {
            frame.recycle()
            continue
          }
          _latestResult.value =
            executeSingleFrame(frame, isSynthetic, timestampUs, recycleFrame = true)
        }
      }
  }

  private fun executeSingleFrame(
    frame: Bitmap,
    isSynthetic: Boolean,
    frameTimestampUs: Long,
    recycleFrame: Boolean,
  ): VisionFrameResult {
    val startNs = System.nanoTime()
    val mlExecuted = detector.availability is DetectorAvailability.Ready
    val (primaryOut, detTimings) =
      if (mlExecuted) {
        detector.detectAllTasksWithTimings(frame, confidenceThreshold)
      } else {
        FullDecodedOutputs() to VisionStageTimingsMs()
      }

    val perSlotInferenceMs = HashMap<String, Float>()
    detector.activeModelSpec?.id?.let { perSlotInferenceMs[it] = detTimings.inferenceMs }

    val blendCfg = _blendConfig.value
    val auxOutputs = ArrayList<Triple<VisionModelSpec, AuxiliaryModelConfig, FullDecodedOutputs>>(2)
    var totalInfMs = detTimings.inferenceMs
    if (blendCfg.enabled && blendCfg.blendMode != MultiModelBlendMode.PRIMARY_ONLY) {
      for ((auxCfg, auxDet) in auxiliaryDetectors) {
        if (!auxCfg.enabled || auxDet.availability !is DetectorAvailability.Ready) continue
        val spec = auxDet.activeModelSpec ?: continue
        val (out, timings) = auxDet.detectAllTasksWithTimings(frame, confidenceThreshold)
        totalInfMs += timings.inferenceMs
        perSlotInferenceMs[spec.id] = timings.inferenceMs
        auxOutputs.add(Triple(spec, auxCfg, out))
      }
    }

    val fused =
      MultiModelFusionEngine.fuse(
        primarySpec = detector.activeModelSpec,
        primaryOutputs = primaryOut,
        auxiliaryOutputs = auxOutputs,
        blendConfig = blendCfg,
      )

    val spatialResult =
      if (_arSpatialEnabled.value) {
        arSpatialAnalyzer.analyzeBitmapFrame(frame, fused.depthMap)
      } else {
        null
      }

    val trackStartNs = System.nanoTime()
    packRgb24ForFlow(frame)

    val detections = fused.detections
    val packedDets = FloatArray(detections.size * 6)
    detections.forEachIndexed { idx, d ->
      val base = idx * 6
      packedDets[base] = d.classId.toFloat()
      packedDets[base + 1] = d.confidence
      packedDets[base + 2] = d.boxNormalized.left
      packedDets[base + 3] = d.boxNormalized.top
      packedDets[base + 4] = d.boxNormalized.right
      packedDets[base + 5] = d.boxNormalized.bottom
    }

    val cal = _calibration.value
    val nativeOut =
      if (nativeVisionHandle != 0L && AutopilotNativeBridge.isNativeLoaded) {
        AutopilotNativeBridge.nativeProcessVisionFrame(
          handle = nativeVisionHandle,
          rgb24DirectBuffer = rgbDirectBuffer,
          width = flowWidth,
          height = flowHeight,
          detectionsPacked = packedDets,
          focalLengthPx = cal.focalLengthPx,
          isCalibrated = cal.isCalibrated,
        )
      } else {
        FloatArray(0)
      }

    val endNs = System.nanoTime()
    val elapsedMs = (endNs - startNs) / 1_000_000f
    val trackMs = (endNs - trackStartNs) / 1_000_000f
    val fullTimings = detTimings.copy(inferenceMs = totalInfMs, trackingFlowMs = trackMs, totalMs = elapsedMs)
    val honestModelId =
      if (mlExecuted) (detector.activeModelSpec?.id ?: "litert_model") else "none"
    val anyMlExecuted = mlExecuted || auxOutputs.isNotEmpty()
    val statuses = buildSlotStatusesOnWorker(perSlotInferenceMs)
    _slotStatuses.value = statuses

    val result =
      unpackVisionResult(
        frameBitmap = frame,
        packed = nativeOut,
        rawDetections = detections,
        fusedOutputs = fused,
        spatialResult = spatialResult,
        slotStatuses = statuses,
        inferenceMs = if (anyMlExecuted) totalInfMs else 0f,
        isSynthetic = isSynthetic,
        isCalibrated = cal.isCalibrated,
        stageTimings = fullTimings,
        modelId = honestModelId,
        frameTimestampUs = frameTimestampUs,
        mlInferenceExecuted = anyMlExecuted,
      )
    if (recycleFrame && !frame.isRecycled) {
      frame.recycle()
    }
    return result
  }

  private fun publishSlotStatusesOnWorker(perSlotInferenceMs: Map<String, Float>) {
    _slotStatuses.value = buildSlotStatusesOnWorker(perSlotInferenceMs)
  }

  private fun buildSlotStatusesOnWorker(
    perSlotInferenceMs: Map<String, Float>,
  ): List<MultiModelSlotStatus> {
    val list = ArrayList<MultiModelSlotStatus>(3)
    val budget = _blendConfig.value.frameBudgetMs.coerceAtLeast(8f)
    val activeSlotCount = (1 + auxiliaryDetectors.count { it.first.enabled }).coerceAtLeast(1)
    val perSlotBudget = budget / activeSlotCount
    val pSpec = detector.activeModelSpec
    val pInf = pSpec?.id?.let { perSlotInferenceMs[it] } ?: 0f
    val pBench = detector.lastBenchmarkRecord
    val pActiveAcc =
      detector.activeAcceleratorName.ifBlank {
        (detector.availability as? DetectorAvailability.Ready)?.acceleratorLabel.orEmpty()
      }
    val pBenchMs =
      when (pActiveAcc.uppercase()) {
        "NPU" -> pBench?.npuMs
        "GPU" -> pBench?.gpuMs
        "CPU" -> pBench?.cpuMs
        else -> null
      }
    list.add(
      MultiModelSlotStatus(
        slotIndex = 0,
        modelId = pSpec?.id ?: "primary",
        displayName = pSpec?.displayName ?: "Primary Model",
        tasks = pSpec?.supportedTasks ?: setOf(VisionTaskType.DETECTION),
        availability = detector.availability,
        inferenceMs = pInf,
        weight = 1.0f,
        activeDelegate = pActiveAcc,
        delegatePolicy = _blendConfig.value.primaryDelegatePolicy,
        benchmarkedLatencyMs = pBenchMs,
        withinFrameBudget = pInf <= 0f || pInf <= perSlotBudget,
      )
    )
    auxiliaryDetectors.forEachIndexed { idx, (cfg, auxDet) ->
      val aSpec = auxDet.activeModelSpec
      val aInf = aSpec?.id?.let { perSlotInferenceMs[it] } ?: 0f
      val aBench = auxDet.lastBenchmarkRecord
      val aActiveAcc =
        auxDet.activeAcceleratorName.ifBlank {
          (auxDet.availability as? DetectorAvailability.Ready)?.acceleratorLabel.orEmpty()
        }
      val aBenchMs =
        when (aActiveAcc.uppercase()) {
          "NPU" -> aBench?.npuMs
          "GPU" -> aBench?.gpuMs
          "CPU" -> aBench?.cpuMs
          else -> null
        }
      list.add(
        MultiModelSlotStatus(
          slotIndex = idx + 1,
          modelId = aSpec?.id ?: cfg.modelId,
          displayName = aSpec?.displayName ?: cfg.modelId,
          tasks = aSpec?.supportedTasks ?: setOf(VisionTaskType.DETECTION),
          availability = auxDet.availability,
          inferenceMs = aInf,
          weight = cfg.weight,
          activeDelegate = aActiveAcc,
          delegatePolicy = cfg.delegatePolicy,
          benchmarkedLatencyMs = aBenchMs,
          withinFrameBudget = aInf <= 0f || aInf <= perSlotBudget,
        )
      )
    }
    return list
  }

  private fun packRgb24ForFlow(src: Bitmap) {
    flowCanvas.drawBitmap(src, null, flowDstRect, null)
    flowBitmap.getPixels(flowPixels, 0, flowWidth, 0, 0, flowWidth, flowHeight)
    rgbDirectBuffer.clear()
    for (p in flowPixels) {
      rgbDirectBuffer.put(((p shr 16) and 0xFF).toByte())
      rgbDirectBuffer.put(((p shr 8) and 0xFF).toByte())
      rgbDirectBuffer.put((p and 0xFF).toByte())
    }
    rgbDirectBuffer.flip()
  }

  private fun unpackVisionResult(
    frameBitmap: Bitmap?,
    packed: FloatArray,
    rawDetections: List<VisionDetection>,
    fusedOutputs: FullDecodedOutputs,
    spatialResult: ArSpatialResult?,
    slotStatuses: List<MultiModelSlotStatus>,
    inferenceMs: Float,
    isSynthetic: Boolean,
    isCalibrated: Boolean,
    stageTimings: VisionStageTimingsMs,
    modelId: String,
    frameTimestampUs: Long,
    mlInferenceExecuted: Boolean,
  ): VisionFrameResult {
    val effectiveDepth = fusedOutputs.depthMap ?: spatialResult?.depthMap
    val delegateSummary =
      slotStatuses
        .filter { it.availability is DetectorAvailability.Ready && it.activeDelegate.isNotBlank() }
        .joinToString(" · ") { "S${it.slotIndex + 1}:${it.activeDelegate}" }
        .ifBlank { null }

    if (packed.size < 4) {
      // Even if native optical flow handle isn't loaded (e.g. unit test), surface detections cleanly
      val fallbackTracks =
        rawDetections.mapIndexed { idx, det ->
          val depthDist = effectiveDepth?.sampleMetersAtBox(det.boxNormalized)
          TrackedTarget(
            trackId = idx + 1,
            classId = det.classId,
            label = det.label,
            confidence = det.confidence,
            boxNormalized = det.boxNormalized,
            velocityXNorm = 0f,
            velocityYNorm = 0f,
            estimatedDistanceMeters = depthDist,
            uncertaintyMeters = if (depthDist != null) depthDist * 0.12f else null,
            isDistanceCalibrated = isCalibrated || (effectiveDepth?.isMetric == true),
            segmentationMask = det.segmentationMask,
            obbAngleDeg = det.obbAngleDeg,
            poseKeypoints = det.poseKeypoints,
            sourceModelId = det.sourceModelId,
            sourceModelName = det.sourceModelName,
          )
        }
      val (reIdTracks, reIdCount) =
        reIdTracker.reconcile(
          frameBitmap = frameBitmap,
          rawTracks = fallbackTracks,
          globalFlowDx = 0f,
          globalFlowDy = 0f,
          lockedTrackId = lockedTargetId,
        )
      return VisionFrameResult(
        timestampMs = System.currentTimeMillis(),
        detectorAvailability = _availability.value,
        inferenceTimeMs = inferenceMs,
        globalFlowDxNorm = 0f,
        globalFlowDyNorm = 0f,
        flowVectors = emptyList(),
        trackedTargets = reIdTracks,
        isSyntheticInput = isSynthetic,
        stageTimingsMs = stageTimings,
        modelId = modelId,
        frameTimestampUs = frameTimestampUs,
        mlInferenceExecuted = mlInferenceExecuted,
        activeOpenVocabSummary = detector.activeEmbeddingStatus,
        semanticSegGrid = fusedOutputs.semanticSegGrid,
        depthMap = effectiveDepth,
        classifications = fusedOutputs.classifications,
        activeTasks = fusedOutputs.detectedTasks,
        modelSlotStatuses = slotStatuses,
        arSpatialResult = spatialResult,
        reidentifiedTrackCount = reIdCount,
        delegateAutoSummary = delegateSummary,
      )
    }

    val globalDx = packed[0]
    val globalDy = packed[1]
    val flowCount = packed[2].toInt().coerceAtLeast(0)
    val trackCount = packed[3].toInt().coerceAtLeast(0)

    var idx = 4
    val flows = ArrayList<OpticalFlowVector>(flowCount)
    for (i in 0 until flowCount) {
      if (idx + 4 >= packed.size) break
      flows.add(
        OpticalFlowVector(
          normX = packed[idx],
          normY = packed[idx + 1],
          dxNorm = packed[idx + 2],
          dyNorm = packed[idx + 3],
          confidence = packed[idx + 4],
        )
      )
      idx += 5
    }

    val tracks = ArrayList<TrackedTarget>(trackCount)
    for (i in 0 until trackCount) {
      if (idx + 10 >= packed.size) break
      val classId = packed[idx + 1].toInt()
      val box = RectF(packed[idx + 3], packed[idx + 4], packed[idx + 5], packed[idx + 6])
      val nativeDistM = packed[idx + 9].takeIf { it > 0f }
      val depthDistM = effectiveDepth?.sampleMetersAtBox(box)
      val distM =
        when {
          depthDistM != null && (effectiveDepth.isMetric || !isCalibrated || nativeDistM == null) -> depthDistM
          else -> nativeDistM ?: depthDistM
        }
      val uncM = packed[idx + 10].takeIf { it > 0f } ?: depthDistM?.let { it * 0.14f }
      val matchedDet = matchDetectionForTrack(classId, box, rawDetections)
      tracks.add(
        TrackedTarget(
          trackId = packed[idx].toInt(),
          classId = classId,
          label = matchedDet?.label ?: detector.labelForActiveModel(classId),
          confidence = packed[idx + 2],
          boxNormalized = box,
          velocityXNorm = packed[idx + 7],
          velocityYNorm = packed[idx + 8],
          estimatedDistanceMeters = distM,
          uncertaintyMeters = uncM,
          isDistanceCalibrated = isCalibrated || (effectiveDepth?.isMetric == true),
          segmentationMask = matchedDet?.segmentationMask,
          obbAngleDeg = matchedDet?.obbAngleDeg,
          poseKeypoints = matchedDet?.poseKeypoints.orEmpty(),
          sourceModelId = matchedDet?.sourceModelId ?: modelId,
          sourceModelName = matchedDet?.sourceModelName ?: (detector.activeModelSpec?.displayName ?: ""),
        )
      )
      idx += 11
    }

    val (reIdTracks, reIdCount) =
      reIdTracker.reconcile(
        frameBitmap = frameBitmap,
        rawTracks = tracks,
        globalFlowDx = globalDx,
        globalFlowDy = globalDy,
        lockedTrackId = lockedTargetId,
      )

    val rotOmega = if (idx < packed.size) packed[idx++] else 0f
    val validFlowCount =
      if (idx < packed.size) packed[idx].toInt().coerceAtLeast(0)
      else flows.count { it.confidence > 0.1f }

    return VisionFrameResult(
      timestampMs = System.currentTimeMillis(),
      detectorAvailability = _availability.value,
      inferenceTimeMs = inferenceMs,
      globalFlowDxNorm = globalDx,
      globalFlowDyNorm = globalDy,
      flowVectors = flows,
      trackedTargets = reIdTracks,
      isSyntheticInput = isSynthetic,
      rotationalYawOmega = rotOmega,
      validFlowCount = validFlowCount,
      stageTimingsMs = stageTimings,
      modelId = modelId,
      frameTimestampUs = frameTimestampUs,
      mlInferenceExecuted = mlInferenceExecuted,
      activeOpenVocabSummary = detector.activeEmbeddingStatus,
      semanticSegGrid = fusedOutputs.semanticSegGrid,
      depthMap = effectiveDepth,
      classifications = fusedOutputs.classifications,
      activeTasks = fusedOutputs.detectedTasks,
      modelSlotStatuses = slotStatuses,
      arSpatialResult = spatialResult,
      reidentifiedTrackCount = reIdCount,
      delegateAutoSummary = delegateSummary,
    )
  }

  private fun matchDetectionForTrack(
    classId: Int,
    trackBox: RectF,
    detections: List<VisionDetection>,
  ): VisionDetection? {
    var best: VisionDetection? = null
    var bestIou = 0.2f
    for (d in detections) {
      if (d.classId != classId) continue
      val il = max(trackBox.left, d.boxNormalized.left)
      val it = max(trackBox.top, d.boxNormalized.top)
      val ir = min(trackBox.right, d.boxNormalized.right)
      val ib = min(trackBox.bottom, d.boxNormalized.bottom)
      val inter = max(0f, ir - il) * max(0f, ib - it)
      if (inter <= 0f) continue
      val area =
        max(1e-6f, trackBox.width() * trackBox.height() + d.boxNormalized.width() * d.boxNormalized.height() - inter)
      val iou = inter / area
      if (iou > bestIou) {
        bestIou = iou
        best = d
      }
    }
    return best ?: detections.firstOrNull { it.classId == classId }
  }

  override fun close() {
    enabled.set(false)
    workerJob?.cancel()
    drainFrameQueue()
    frameQueue.close()
    visionScope.launch {
      detector.close()
      auxiliaryDetectors.forEach { (_, auxDet) -> runCatching { auxDet.close() } }
      auxiliaryDetectors.clear()
      arSpatialAnalyzer.close()
      flowBitmap.recycle()
      if (nativeVisionHandle != 0L && AutopilotNativeBridge.isNativeLoaded) {
        AutopilotNativeBridge.nativeDestroyVisionEngine(nativeVisionHandle)
        nativeVisionHandle = 0L
      }
      visionDispatcher.close()
    }
  }
}
