package com.autopilot.video

import android.content.Context
import android.graphics.Bitmap
import com.autopilot.core.common.AutopilotDispatchers
import com.autopilot.drone.protocolapi.DroneProtocol
import com.autopilot.drone.protocolapi.VideoTransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates simultaneous Drone Onboard camera streaming + Scout Acquisition cameras
 * (Phone Rear/Front or Remote IP/Wi-Fi RTSP/HTTP-MJPEG/UDP streams) with live switching,
 * Picture-in-Picture, and blended composite viewing.
 */
class MultiCameraCoordinator(
  private val context: Context,
  private val scope: CoroutineScope,
  private val dispatchers: AutopilotDispatchers,
) : AutoCloseable {

  val droneVideoPipeline = VideoPipelineController(scope, dispatchers)
  private val phoneCameraSource = PhoneCameraStreamSource(context)
  private val remoteCameraSource = RemoteCameraStreamSource(scope, dispatchers)
  private val auxRemoteCameraSource = RemoteCameraStreamSource(scope, dispatchers)
  val lanCameraDiscovery = RemoteCameraDiscovery(context, scope, dispatchers)

  private val _savedRemoteProfiles = MutableStateFlow<List<CameraSourceProfile>>(emptyList())
  val savedRemoteProfiles: StateFlow<List<CameraSourceProfile>> = _savedRemoteProfiles.asStateFlow()

  private val _detectedPhoneCameras = MutableStateFlow<List<PhoneCameraDescriptor>>(emptyList())
  val detectedPhoneCameras: StateFlow<List<PhoneCameraDescriptor>> = _detectedPhoneCameras.asStateFlow()

  private val _activeProfile =
    MutableStateFlow(CameraSourceProfilesCodec.defaultDroneProfile())
  val activeProfile: StateFlow<CameraSourceProfile> = _activeProfile.asStateFlow()

  private val _auxRemoteProfile = MutableStateFlow<CameraSourceProfile?>(null)
  val auxRemoteProfile: StateFlow<CameraSourceProfile?> = _auxRemoteProfile.asStateFlow()

  val auxRemoteStreamState: StateFlow<VideoStreamState> = auxRemoteCameraSource.streamState
  val discoveredLanCameras: StateFlow<List<DiscoveredLanCamera>> = lanCameraDiscovery.discovered
  val isScanningLanCameras: StateFlow<Boolean> = lanCameraDiscovery.isScanning

  private val _layoutMode = MutableStateFlow(MultiCamLayoutMode.SINGLE_PRIMARY)
  val layoutMode: StateFlow<MultiCamLayoutMode> = _layoutMode.asStateFlow()

  private val _blendAlpha = MutableStateFlow(0.45f)
  val blendAlpha: StateFlow<Float> = _blendAlpha.asStateFlow()

  private val _primaryDisplayState = MutableStateFlow<VideoStreamState>(VideoStreamState.Idle)
  val primaryDisplayState: StateFlow<VideoStreamState> = _primaryDisplayState.asStateFlow()

  private val _secondaryPipState = MutableStateFlow<VideoStreamState>(VideoStreamState.Idle)
  val secondaryPipState: StateFlow<VideoStreamState> = _secondaryPipState.asStateFlow()

  private val _scoutStreamState = MutableStateFlow<VideoStreamState>(VideoStreamState.Idle)
  val scoutStreamState: StateFlow<VideoStreamState> = _scoutStreamState.asStateFlow()

  @Volatile private var droneFrameListener: ((Bitmap, Boolean) -> Unit)? = null
  @Volatile private var scoutFrameListener: ((Bitmap, CameraSourceProfile) -> Unit)? = null
  @Volatile private var auxScoutFrameListener: ((Bitmap, CameraSourceProfile) -> Unit)? = null

  private var stateAggregatorJob: Job? = null

  init {
    refreshPhoneCameras()
    observeStreamMerging()
  }

  fun setFrameListeners(
    onDroneFrame: (Bitmap, Boolean) -> Unit,
    onScoutFrame: (Bitmap, CameraSourceProfile) -> Unit,
    onAuxScoutFrame: ((Bitmap, CameraSourceProfile) -> Unit)? = null,
  ) {
    droneFrameListener = onDroneFrame
    scoutFrameListener = onScoutFrame
    auxScoutFrameListener = onAuxScoutFrame
  }

  fun startLanDiscovery() = lanCameraDiscovery.startDiscovery()

  fun stopLanDiscovery() = lanCameraDiscovery.stopDiscovery()

  fun loadSavedRemoteProfiles(rawJson: String) {
    _savedRemoteProfiles.value = CameraSourceProfilesCodec.decodeRemoteProfiles(rawJson)
  }

  fun refreshPhoneCameras() {
    _detectedPhoneCameras.value = PhoneCameraStreamSource.enumeratePhoneCameras(context)
  }

  fun allAvailableProfiles(): List<CameraSourceProfile> =
    listOf(CameraSourceProfilesCodec.defaultDroneProfile()) +
      CameraSourceProfilesCodec.builtInPhoneProfiles() +
      _savedRemoteProfiles.value

  fun addOrUpdateRemoteProfile(profile: CameraSourceProfile): String {
    val clean = profile.copy(kind = CameraFeedKind.REMOTE_IP_WIFI)
    val next =
      _savedRemoteProfiles.value.filterNot { it.id == clean.id } + clean
    _savedRemoteProfiles.value = next
    if (_activeProfile.value.id == clean.id) {
      selectCameraSource(clean)
    }
    return CameraSourceProfilesCodec.encodeRemoteProfiles(next)
  }

  fun removeRemoteProfile(profileId: String): String {
    val next = _savedRemoteProfiles.value.filterNot { it.id == profileId }
    _savedRemoteProfiles.value = next
    if (_activeProfile.value.id == profileId) {
      selectCameraSource(CameraSourceProfilesCodec.defaultDroneProfile())
    }
    if (_auxRemoteProfile.value?.id == profileId) {
      setAuxRemoteCamera(null)
    }
    return CameraSourceProfilesCodec.encodeRemoteProfiles(next)
  }

  fun setAuxRemoteCamera(profile: CameraSourceProfile?) {
    if (profile == null || profile.kind != CameraFeedKind.REMOTE_IP_WIFI || profile.id == _activeProfile.value.id) {
      auxRemoteCameraSource.stop()
      _auxRemoteProfile.value = null
      recomputeDisplayStates()
      return
    }
    _auxRemoteProfile.value = profile
    auxRemoteCameraSource.start(profile) { bmp ->
      auxScoutFrameListener?.invoke(bmp, profile)
    }
    if (_layoutMode.value == MultiCamLayoutMode.SINGLE_PRIMARY) {
      _layoutMode.value =
        if (_activeProfile.value.isScoutCamera) MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY
        else MultiCamLayoutMode.DUAL_PIP_DRONE_PRIMARY
    }
    recomputeDisplayStates()
  }

  fun attachDroneProtocol(
    protocol: DroneProtocol,
    transportOverride: VideoTransportType? = null,
  ) {
    droneVideoPipeline.attachToProtocol(protocol, transportOverride) { bmp, isSynth ->
      droneFrameListener?.invoke(bmp, isSynth)
    }
  }

  fun detachDroneProtocol() {
    droneVideoPipeline.detach()
  }

  fun updateVideoTransform(transform: VideoFrameTransform) {
    droneVideoPipeline.updateFrameTransform(transform)
    val scoutTransform = VideoFrameTransform(rotationDeg = 0, mirrorHorizontal = false, mvFilter = transform.mvFilter)
    phoneCameraSource.updateFrameTransform(scoutTransform)
    remoteCameraSource.updateFrameTransform(scoutTransform)
    auxRemoteCameraSource.updateFrameTransform(scoutTransform)
  }

  fun selectCameraSource(profile: CameraSourceProfile) {
    if (_auxRemoteProfile.value?.id == profile.id) {
      setAuxRemoteCamera(null)
    }
    _activeProfile.value = profile
    when (profile.kind) {
      CameraFeedKind.DRONE_ONBOARD -> {
        stopScoutStreams()
        if (_auxRemoteProfile.value == null) {
          _layoutMode.value = MultiCamLayoutMode.SINGLE_PRIMARY
        }
      }
      CameraFeedKind.PHONE_REAR,
      CameraFeedKind.PHONE_FRONT -> {
        remoteCameraSource.stop()
        val front = profile.kind == CameraFeedKind.PHONE_FRONT
        phoneCameraSource.start(preferFront = front, cameraIdHint = profile.camera2IdHint) { bmp ->
          val updatedProfile =
            if (phoneCameraSource.estimatedHorizontalFovDeg > 0f) {
              profile.copy(fovHorizontalDeg = phoneCameraSource.estimatedHorizontalFovDeg)
            } else profile
          scoutFrameListener?.invoke(bmp, updatedProfile)
        }
        if (_layoutMode.value == MultiCamLayoutMode.SINGLE_PRIMARY &&
          (droneVideoPipeline.streamState.value !is VideoStreamState.Idle || _auxRemoteProfile.value != null)
        ) {
          _layoutMode.value = MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY
        }
      }
      CameraFeedKind.REMOTE_IP_WIFI -> {
        phoneCameraSource.stop()
        remoteCameraSource.start(profile) { bmp ->
          scoutFrameListener?.invoke(bmp, profile)
        }
        if (_layoutMode.value == MultiCamLayoutMode.SINGLE_PRIMARY &&
          (droneVideoPipeline.streamState.value !is VideoStreamState.Idle || _auxRemoteProfile.value != null)
        ) {
          _layoutMode.value = MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY
        }
      }
    }
    recomputeDisplayStates()
  }

  fun setLayoutMode(mode: MultiCamLayoutMode) {
    _layoutMode.value =
      if (!_activeProfile.value.isScoutCamera && _auxRemoteProfile.value == null) MultiCamLayoutMode.SINGLE_PRIMARY
      else mode
    recomputeDisplayStates()
  }

  fun setBlendAlpha(alpha: Float) {
    _blendAlpha.value = alpha.coerceIn(0.15f, 0.85f)
  }

  fun swapPrimaryAndPip() {
    if (!_activeProfile.value.isScoutCamera && _auxRemoteProfile.value == null) return
    val next =
      when (_layoutMode.value) {
        MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY -> MultiCamLayoutMode.DUAL_PIP_DRONE_PRIMARY
        MultiCamLayoutMode.DUAL_PIP_DRONE_PRIMARY -> MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY
        else -> MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY
      }
    _layoutMode.value = next
    recomputeDisplayStates()
  }

  fun stopScoutStreams() {
    phoneCameraSource.stop()
    remoteCameraSource.stop()
    _scoutStreamState.value = VideoStreamState.Idle
    recomputeDisplayStates()
  }

  private fun observeStreamMerging() {
    stateAggregatorJob?.cancel()
    stateAggregatorJob =
      scope.launch {
        launch {
          droneVideoPipeline.streamState.collect { recomputeDisplayStates() }
        }
        launch {
          auxRemoteCameraSource.streamState.collect { recomputeDisplayStates() }
        }
        launch {
          phoneCameraSource.streamState.collect { st ->
            if (_activeProfile.value.kind == CameraFeedKind.PHONE_REAR ||
              _activeProfile.value.kind == CameraFeedKind.PHONE_FRONT
            ) {
              _scoutStreamState.value = st
              recomputeDisplayStates()
            }
          }
        }
        launch {
          remoteCameraSource.streamState.collect { st ->
            if (_activeProfile.value.kind == CameraFeedKind.REMOTE_IP_WIFI) {
              _scoutStreamState.value = st
              recomputeDisplayStates()
            }
          }
        }
      }
  }

  private fun recomputeDisplayStates() {
    val active = _activeProfile.value
    val droneSt = droneVideoPipeline.streamState.value
    val scoutSt = _scoutStreamState.value
    val auxSt = auxRemoteCameraSource.streamState.value
    val hasAux = _auxRemoteProfile.value != null

    if (!active.isScoutCamera) {
      if (!hasAux || _layoutMode.value == MultiCamLayoutMode.SINGLE_PRIMARY) {
        _primaryDisplayState.value = droneSt
        _secondaryPipState.value = VideoStreamState.Idle
      } else if (_layoutMode.value == MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY) {
        _primaryDisplayState.value = auxSt
        _secondaryPipState.value = droneSt
      } else {
        _primaryDisplayState.value = droneSt
        _secondaryPipState.value = auxSt
      }
      return
    }

    val companionFeed =
      if (droneSt is VideoStreamState.Idle && hasAux) auxSt
      else droneSt

    when (_layoutMode.value) {
      MultiCamLayoutMode.SINGLE_PRIMARY -> {
        _primaryDisplayState.value = scoutSt
        _secondaryPipState.value = VideoStreamState.Idle
      }
      MultiCamLayoutMode.DUAL_PIP_SCOUT_PRIMARY,
      MultiCamLayoutMode.BLENDED_OVERLAY -> {
        _primaryDisplayState.value = scoutSt
        _secondaryPipState.value = companionFeed
      }
      MultiCamLayoutMode.DUAL_PIP_DRONE_PRIMARY -> {
        _primaryDisplayState.value = companionFeed
        _secondaryPipState.value = scoutSt
      }
    }
  }

  override fun close() {
    stateAggregatorJob?.cancel()
    lanCameraDiscovery.close()
    auxRemoteCameraSource.close()
    stopScoutStreams()
    droneVideoPipeline.detach()
  }
}
