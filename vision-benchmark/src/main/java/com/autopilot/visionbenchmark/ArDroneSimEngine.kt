package com.autopilot.visionbenchmark

import com.autopilot.vision.ArSpatialResult
import com.autopilot.vision.TrackedTarget
import com.autopilot.vision.VisionFrameResult
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
enum class ArSimFlightState(val label: String) {
  DISCONNECTED("Disconnected"),
  CONNECTING("Connecting"),
  READY("Ready"),
  ARMED("Armed"),
  TAKING_OFF("Taking Off"),
  FLYING("Flying"),
  LANDING("Landing"),
  EMERGENCY("E-STOP"),
}

@Serializable
enum class ArStickInputMode(val label: String) {
  FIXED_STICKS("Fixed Sticks"),
  ATC_DUAL_TOUCH("ATC Floating"),
  ATC_HYBRID_GRAVITY("ATC Hybrid"),
}

@Serializable
enum class ArSpinnerMode(val label: String) {
  NONE("Off"),
  ROTATION("Rot Spin"),
  LATERAL("Lat Spin"),
}

@Serializable
enum class ArFlipDirection(val label: String) {
  DEFAULT("Default"),
  FORWARD("Forward"),
  BACKWARD("Backward"),
  LEFT("Left"),
  RIGHT("Right"),
}

@Serializable
enum class ArMvFilterPreset(val label: String) {
  NONE("Normal"),
  THERMAL("Thermal"),
  NIGHT_GREEN("Night NVG"),
  HIGH_CONTRAST("Contrast+"),
  MONO("Monochrome"),
}

@Serializable
enum class ArTargetActionType(val title: String, val summary: String) {
  TRACK_TARGET("Track Target", "Lock onto selected target without commanding flight."),
  CENTER_IN_VIEW("Center in View", "Yaw & tilt simulated drone toward target center."),
  FOLLOW_TARGET("Follow Target", "Maintain heading & standoff distance to target."),
  MAINTAIN_DISTANCE("Maintain Distance", "Hold forward/back standoff distance."),
  HOVER_HOLD("Hover / Hold", "Hold altitude & damp horizontal drift."),
}

@Serializable
data class ArDroneProfile(
  val id: String,
  val displayName: String,
  val knownModels: String,
  val supportsTakeoff: Boolean = true,
  val supportsControlledLanding: Boolean = true,
  val supportsMotorStop: Boolean = true,
  val supportsEmergencyMotorStop: Boolean = true,
  val supportsFlip: Boolean = true,
  val supportsHeadlessMode: Boolean = true,
  val supportsLightControl: Boolean = true,
  val supportsFixedHeightFlag: Boolean = true,
  val supportsSpeedTiers: Boolean = true,
  val supportsFastFly: Boolean = true,
  val supportsCameraTilt: Boolean = true,
  val supportsCameraSwitch: Boolean = true,
  val supportsGyroCalibration: Boolean = true,
  val supportsAltitudeHold: Boolean = true,
  val supportsUnlockCommand: Boolean = false,
  val isVideoOnly: Boolean = false,
)

object ArDroneProfilesCatalog {
  val all: List<ArDroneProfile> = listOf(
    ArDroneProfile("ky_ufo_x32", "KY-UFO / X32 (Sim)", "KY-UFO, CooingDV, X32", supportsCameraTilt = true, supportsCameraSwitch = false),
    ArDroneProfile("bl60x_flow", "FLOW-UFO BL60x (Sim)", "S99, K911, FLOW-UFO", supportsCameraTilt = true, supportsCameraSwitch = true),
    ArDroneProfile("jieli_ac79", "Jieli AC79 / YL3 (Sim)", "YL3, E88, S159", supportsCameraTilt = false, supportsCameraSwitch = true, supportsUnlockCommand = true),
    ArDroneProfile("lewei_visuo", "Lewei VISUO (Sim)", "XS816, VISUO 720p", supportsCameraTilt = true, supportsCameraSwitch = false),
    ArDroneProfile("rtsp_video_only", "Generic RTSP Cam (Vid)", "Video-Only Observer", supportsTakeoff = false, isVideoOnly = true),
  )
}

data class ArFlightMacro(
  val id: String,
  val title: String,
  val subtitle: String,
  val durationSec: Float,
)

@Serializable
data class ArTrajectoryPoint(val x: Float, val y: Float)

@Serializable
data class ArSimTelemetry(
  val xMeters: Float = 0f,
  val yMeters: Float = 0f,
  val zMeters: Float = 2.6f, // Forward camera offset in AR world
  val vxMps: Float = 0f,
  val vyMps: Float = 0f,
  val vzMps: Float = 0f,
  val yawDeg: Float = 0f,
  val pitchDeg: Float = 0f,
  val rollDeg: Float = 0f,
  val propPhaseRad: Float = 0f,
  val propRpmNorm: Float = 0f,
  val flipProgress: Float = 0f,
  val flipDirection: ArFlipDirection = ArFlipDirection.DEFAULT,
  val batteryPct: Int = 96,
  val cameraTiltDeg: Int = 0,
  val activeCamIndex: Int = 1,
  val lightOn: Boolean = false,
  val gyroCalibrating: Boolean = false,
  val opticalFlowLocked: Boolean = false,
)

data class ArTargetTaskState(
  val targetId: Int,
  val targetLabel: String,
  val action: ArTargetActionType,
  val minDistanceMeters: Float = 2.5f,
)

data class ArHudSlotConfig(
  val id: String,
  val label: String,
  val normX: Float,
  val normY: Float,
  val scale: Float = 1.0f,
  val opacity: Float = 1.0f,
  val visible: Boolean = true,
  val locked: Boolean = false,
)

data class ArCockpitUiState(
  val selectedProfile: ArDroneProfile = ArDroneProfilesCatalog.all.first(),
  val flightState: ArSimFlightState = ArSimFlightState.DISCONNECTED,
  val telemetry: ArSimTelemetry = ArSimTelemetry(),
  val speedTier: Int = 0, // 0=L, 1=M, 2=Fast
  val headlessMode: Boolean = false,
  val altHoldMode: Boolean = true,
  val stickInputMode: ArStickInputMode = ArStickInputMode.FIXED_STICKS,
  val gravityActive: Boolean = false,
  val gravityRollNorm: Float = 0f,
  val gravityPitchNorm: Float = 0f,
  val hoverAssistEnabled: Boolean = false,
  val spinnerMode: ArSpinnerMode = ArSpinnerMode.NONE,
  val trimRoll: Float = 0f,
  val trimPitch: Float = 0f,
  val trajectoryDrawMode: Boolean = false,
  val trajectoryPoints: List<ArTrajectoryPoint> = emptyList(),
  val trajectoryExecuting: Boolean = false,
  val activeMacroTitle: String? = null,
  val macroStepText: String? = null,
  val mvFilterPreset: ArMvFilterPreset = ArMvFilterPreset.NONE,
  val targetSelectionEnabled: Boolean = true,
  val selectedTargetId: Int? = null,
  val activeTargetTask: ArTargetTaskState? = null,
  val hudEditingMode: Boolean = false,
  val selectedHudSlotId: String = "left_stick",
  val hudSlots: List<ArHudSlotConfig> = defaultHudSlots(),
  val safetyNotice: String? = null,
  val snapshotCount: Int = 0,
  val arSpatialResult: ArSpatialResult? = null,
  val detectedGroundYNorm: Float? = null,
  val nearestObstacleMeters: Float? = null,
  val arSpatialSourceLabel: String = "AR Off",
  val obstacleWarningActive: Boolean = false,
) {
  companion object {
    fun defaultHudSlots(): List<ArHudSlotConfig> = listOf(
      ArHudSlotConfig("top_left", "Aircraft & Link", 0.18f, 0.08f),
      ArHudSlotConfig("top_right", "Camera & Tools", 0.82f, 0.08f),
      ArHudSlotConfig("modifiers", "Flight Modifiers", 0.50f, 0.20f),
      ArHudSlotConfig("primary", "Primary Actions", 0.50f, 0.88f),
      ArHudSlotConfig("left_stick", "Left Stick (THR/YAW)", 0.16f, 0.72f),
      ArHudSlotConfig("right_stick", "Right Stick (ROLL/PITCH)", 0.84f, 0.72f),
    )
  }
}

/**
 * 100% isolated 60 Hz AR Drone physics & full cockpit state engine.
 * Operates strictly inside Vision Benchmark Studio against the live camera/video feed and
 * benchmark CV pipeline, with ZERO imports or calls to `:flight:control` or `:drone:*`.
 */
class ArDroneSimEngine(
  private val scope: CoroutineScope,
) {
  val builtInMacros: List<ArFlightMacro> = listOf(
    ArFlightMacro("box_orbit", "Box Perimeter Patrol", "4-leg rectangular flight in AR space", 8.0f),
    ArFlightMacro("surge_retreat", "Forward / Back Sweep", "Smooth pitch surge & return pass", 4.5f),
    ArFlightMacro("yaw_360", "360° Horizon Scan", "Controlled yaw sweep for CV coverage", 5.0f),
    ArFlightMacro("elevator_hover", "Vertical Climb & Hold", "Ascend +0.8m, pause, descend cleanly", 5.0f),
  )

  private val _state = MutableStateFlow(ArCockpitUiState())
  val state: StateFlow<ArCockpitUiState> = _state.asStateFlow()

  private var loopJob: Job? = null
  private var leftYaw = 0f
  private var leftThrottle = 0f
  private var rightRoll = 0f
  private var rightPitch = 0f
  private var targetHoverAltMeters = 0.9f
  private var macroStartMs = 0L
  private var activeMacroId: String? = null
  private var trajStartMs = 0L
  private var lastVisionResult: VisionFrameResult? = null
  private var batteryDrainAccumulator = 0f
  private var gravityZeroRoll = 0f
  private var gravityZeroPitch = 0f
  private val hudUndoStack = ArrayDeque<List<ArHudSlotConfig>>()
  private val hudRedoStack = ArrayDeque<List<ArHudSlotConfig>>()

  fun startSimulationLoopIfNeeded() {
    if (loopJob?.isActive == true) return
    loopJob =
      scope.launch {
        var lastNs = System.nanoTime()
        while (isActive) {
          val nowNs = System.nanoTime()
          val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.005f, 0.05f)
          lastNs = nowNs
          stepPhysics(dt)
          delay(16L)
        }
      }
  }

  fun stopSimulationLoop() {
    loopJob?.cancel()
    loopJob = null
  }

  fun feedVisionResult(res: VisionFrameResult?) {
    lastVisionResult = res
    val arRes = res?.arSpatialResult
    val cur = _state.value
    if (arRes != null) {
      val clr = arRes.nearestObstacleMeters
      _state.value =
        cur.copy(
          arSpatialResult = arRes,
          detectedGroundYNorm = arRes.groundFloorYNorm,
          nearestObstacleMeters = clr,
          arSpatialSourceLabel = arRes.statusLabel,
          obstacleWarningActive = clr != null && clr < 1.15f,
        )
    } else if (cur.arSpatialResult != null) {
      _state.value =
        cur.copy(
          arSpatialResult = null,
          detectedGroundYNorm = null,
          nearestObstacleMeters = null,
          arSpatialSourceLabel = "AR Off",
          obstacleWarningActive = false,
        )
    }
  }

  fun selectProfile(profileId: String) {
    val found = ArDroneProfilesCatalog.all.firstOrNull { it.id == profileId } ?: return
    disconnect()
    _state.value = _state.value.copy(selectedProfile = found, safetyNotice = "Selected ${found.displayName} (Sandbox)")
  }

  fun connect() {
    val cur = _state.value
    if (cur.flightState != ArSimFlightState.DISCONNECTED) return
    startSimulationLoopIfNeeded()
    _state.value = cur.copy(flightState = ArSimFlightState.READY, safetyNotice = "AR Link Simulated (Zero hardware RF)")
  }

  fun disconnect() {
    leftYaw = 0f; leftThrottle = 0f; rightRoll = 0f; rightPitch = 0f
    activeMacroId = null
    _state.value =
      _state.value.copy(
        flightState = ArSimFlightState.DISCONNECTED,
        trajectoryExecuting = false,
        activeMacroTitle = null,
        macroStepText = null,
        spinnerMode = ArSpinnerMode.NONE,
        activeTargetTask = null,
        telemetry = _state.value.telemetry.copy(propRpmNorm = 0f, yMeters = 0f, vxMps = 0f, vyMps = 0f, vzMps = 0f),
      )
  }

  fun armOrReset() {
    val cur = _state.value
    if (cur.selectedProfile.isVideoOnly) return
    when (cur.flightState) {
      ArSimFlightState.READY ->
        _state.value = cur.copy(
          flightState = ArSimFlightState.ARMED,
          telemetry = cur.telemetry.copy(propRpmNorm = 0.25f),
          safetyNotice = "AR Motors Armed",
        )
      ArSimFlightState.EMERGENCY ->
        _state.value = cur.copy(
          flightState = ArSimFlightState.READY,
          telemetry = cur.telemetry.copy(xMeters = 0f, yMeters = 0f, zMeters = 2.6f, pitchDeg = 0f, rollDeg = 0f, propRpmNorm = 0f),
          safetyNotice = "Emergency Reset -> Ready",
        )
      else -> Unit
    }
  }

  fun takeoff() {
    val cur = _state.value
    if (cur.selectedProfile.isVideoOnly) return
    if (cur.flightState == ArSimFlightState.READY || cur.flightState == ArSimFlightState.ARMED) {
      targetHoverAltMeters = 0.9f
      _state.value = cur.copy(
        flightState = ArSimFlightState.TAKING_OFF,
        telemetry = cur.telemetry.copy(propRpmNorm = 0.85f),
        safetyNotice = "AR Auto-Takeoff",
      )
    }
  }

  fun land() {
    val cur = _state.value
    if (cur.flightState == ArSimFlightState.FLYING || cur.flightState == ArSimFlightState.TAKING_OFF) {
      activeMacroId = null
      _state.value = cur.copy(
        flightState = ArSimFlightState.LANDING,
        trajectoryExecuting = false,
        activeMacroTitle = null,
        spinnerMode = ArSpinnerMode.NONE,
        activeTargetTask = null,
        safetyNotice = "AR Controlled Landing",
      )
    }
  }

  fun motorStop() {
    leftThrottle = 0f
    activeMacroId = null
    val cur = _state.value
    _state.value = cur.copy(
      flightState = if (cur.flightState == ArSimFlightState.DISCONNECTED) ArSimFlightState.DISCONNECTED else ArSimFlightState.READY,
      trajectoryExecuting = false,
      activeMacroTitle = null,
      spinnerMode = ArSpinnerMode.NONE,
      activeTargetTask = null,
      telemetry = cur.telemetry.copy(propRpmNorm = 0f, yMeters = 0f, vxMps = 0f, vyMps = 0f, vzMps = 0f, pitchDeg = 0f, rollDeg = 0f),
      safetyNotice = "Motors Stopped (AR Reset to Ground)",
    )
  }

  fun emergencyStop() {
    leftYaw = 0f; leftThrottle = 0f; rightRoll = 0f; rightPitch = 0f
    activeMacroId = null
    val cur = _state.value
    _state.value = cur.copy(
      flightState = ArSimFlightState.EMERGENCY,
      trajectoryExecuting = false,
      activeMacroTitle = null,
      spinnerMode = ArSpinnerMode.NONE,
      activeTargetTask = null,
      gravityActive = false,
      telemetry = cur.telemetry.copy(propRpmNorm = 0f, vyMps = -2.2f),
      safetyNotice = "E-STOP Engaged! Tap Reset to recover.",
    )
  }

  fun setLeftStick(yaw: Float, throttle: Float) {
    leftYaw = yaw.coerceIn(-1f, 1f)
    leftThrottle = throttle.coerceIn(-1f, 1f)
  }

  fun setRightStick(roll: Float, pitch: Float) {
    rightRoll = roll.coerceIn(-1f, 1f)
    rightPitch = pitch.coerceIn(-1f, 1f)
  }

  fun cycleSpeedTier() {
    val cur = _state.value
    val next = (cur.speedTier + 1) % 3
    _state.value = cur.copy(speedTier = next)
  }

  fun toggleHeadless() = _state.value.let { _state.value = it.copy(headlessMode = !it.headlessMode) }

  fun toggleAltHold() = _state.value.let { _state.value = it.copy(altHoldMode = !it.altHoldMode) }

  fun toggleLight() =
    _state.value.let {
      _state.value = it.copy(telemetry = it.telemetry.copy(lightOn = !it.telemetry.lightOn))
    }

  fun triggerFlip(dir: ArFlipDirection) {
    val cur = _state.value
    if (cur.flightState != ArSimFlightState.FLYING) return
    _state.value = cur.copy(
      telemetry = cur.telemetry.copy(flipProgress = 0.01f, flipDirection = dir),
      safetyNotice = "AR 360° ${dir.label} Flip!",
    )
  }

  fun tiltCamera(delta: Int) {
    val cur = _state.value
    val nextTilt = (cur.telemetry.cameraTiltDeg + delta * 15).coerceIn(-45, 45)
    _state.value = cur.copy(telemetry = cur.telemetry.copy(cameraTiltDeg = nextTilt))
  }

  fun switchCamera() {
    val cur = _state.value
    val nextCam = if (cur.telemetry.activeCamIndex == 1) 2 else 1
    _state.value = cur.copy(telemetry = cur.telemetry.copy(activeCamIndex = nextCam))
  }

  fun calibrateGyro() {
    val cur = _state.value
    _state.value = cur.copy(
      telemetry = cur.telemetry.copy(gyroCalibrating = true, pitchDeg = 0f, rollDeg = 0f),
      safetyNotice = "AR Gyro Calibrated",
    )
    scope.launch {
      delay(650L)
      _state.value = _state.value.copy(telemetry = _state.value.telemetry.copy(gyroCalibrating = false))
    }
  }

  fun updateTrim(roll: Float, pitch: Float) {
    _state.value = _state.value.copy(trimRoll = roll.coerceIn(-0.25f, 0.25f), trimPitch = pitch.coerceIn(-0.25f, 0.25f))
  }

  fun setStickInputMode(mode: ArStickInputMode) {
    _state.value = _state.value.copy(stickInputMode = mode)
  }

  fun setGravityActive(active: Boolean) {
    _state.value = _state.value.copy(gravityActive = active)
  }

  fun updateGravitySensor(rawRollNorm: Float, rawPitchNorm: Float) {
    val adjRoll = (rawRollNorm - gravityZeroRoll).coerceIn(-1f, 1f)
    val adjPitch = (rawPitchNorm - gravityZeroPitch).coerceIn(-1f, 1f)
    _state.value = _state.value.copy(gravityRollNorm = adjRoll, gravityPitchNorm = adjPitch)
  }

  fun recenterGravity(currentRawRoll: Float = _state.value.gravityRollNorm + gravityZeroRoll, currentRawPitch: Float = _state.value.gravityPitchNorm + gravityZeroPitch) {
    gravityZeroRoll = currentRawRoll
    gravityZeroPitch = currentRawPitch
    _state.value = _state.value.copy(gravityRollNorm = 0f, gravityPitchNorm = 0f, safetyNotice = "Gravity Horizon Zeroed")
  }

  fun setHoverAssistEnabled(enabled: Boolean) {
    _state.value = _state.value.copy(hoverAssistEnabled = enabled)
  }

  fun toggleSpinner(mode: ArSpinnerMode) {
    val cur = _state.value
    val next = if (cur.spinnerMode == mode) ArSpinnerMode.NONE else mode
    _state.value = cur.copy(spinnerMode = next)
  }

  fun setTrajectoryDrawMode(active: Boolean) {
    _state.value = _state.value.copy(trajectoryDrawMode = active)
  }

  fun addTrajectoryPoint(nx: Float, ny: Float) {
    val cur = _state.value
    val pts = cur.trajectoryPoints
    if (pts.isNotEmpty()) {
      val last = pts.last()
      if (hypot(nx - last.x, ny - last.y) < 0.025f) return
    }
    _state.value = cur.copy(trajectoryPoints = (pts + ArTrajectoryPoint(nx, ny)).takeLast(80))
  }

  fun executeTrajectory() {
    val cur = _state.value
    if (cur.trajectoryPoints.size < 2 || (cur.flightState != ArSimFlightState.FLYING && cur.flightState != ArSimFlightState.ARMED)) return
    if (cur.flightState == ArSimFlightState.ARMED) takeoff()
    trajStartMs = System.currentTimeMillis()
    _state.value = _state.value.copy(trajectoryDrawMode = false, trajectoryExecuting = true, safetyNotice = "Flying AR Trajectory")
  }

  fun clearTrajectory() {
    _state.value = _state.value.copy(trajectoryPoints = emptyList(), trajectoryExecuting = false)
  }

  fun startMacro(macro: ArFlightMacro) {
    val cur = _state.value
    if (cur.flightState != ArSimFlightState.FLYING && cur.flightState != ArSimFlightState.ARMED) return
    if (cur.flightState == ArSimFlightState.ARMED) takeoff()
    activeMacroId = macro.id
    macroStartMs = System.currentTimeMillis()
    _state.value = _state.value.copy(activeMacroTitle = macro.title, macroStepText = "Starting...")
  }

  fun stopAllAutomation() {
    activeMacroId = null
    _state.value = _state.value.copy(
      spinnerMode = ArSpinnerMode.NONE,
      trajectoryExecuting = false,
      activeMacroTitle = null,
      macroStepText = null,
      activeTargetTask = null,
    )
  }

  fun setMvFilterPreset(preset: ArMvFilterPreset) {
    _state.value = _state.value.copy(mvFilterPreset = preset)
  }

  fun toggleTargetSelection(enabled: Boolean) {
    _state.value = _state.value.copy(targetSelectionEnabled = enabled)
  }

  fun selectTargetAtNormalized(nx: Float, ny: Float): TrackedTarget? {
    val targets = lastVisionResult?.trackedTargets.orEmpty()
    val hit =
      targets.firstOrNull { t ->
        nx in (t.boxNormalized.left - 0.04f)..(t.boxNormalized.right + 0.04f) &&
          ny in (t.boxNormalized.top - 0.04f)..(t.boxNormalized.bottom + 0.04f)
      }
    _state.value = _state.value.copy(selectedTargetId = hit?.trackId)
    return hit
  }

  fun startTargetAction(target: TrackedTarget, action: ArTargetActionType, minDistanceM: Float = 2.5f) {
    _state.value = _state.value.copy(
      selectedTargetId = target.trackId,
      activeTargetTask = ArTargetTaskState(target.trackId, target.label, action, minDistanceM),
      safetyNotice = "${action.title} -> #${target.trackId} ${target.label}",
    )
  }

  fun stopTargetAction() {
    _state.value = _state.value.copy(activeTargetTask = null)
  }

  fun clearSelectedTarget() {
    _state.value = _state.value.copy(selectedTargetId = null, activeTargetTask = null)
  }

  fun enterHudEditingMode() {
    _state.value = _state.value.copy(hudEditingMode = true)
  }

  fun exitHudEditingMode() {
    _state.value = _state.value.copy(hudEditingMode = false)
  }

  fun selectHudSlot(id: String) {
    _state.value = _state.value.copy(selectedHudSlotId = id)
  }

  fun moveHudSlot(id: String, dxNorm: Float, dyNorm: Float) {
    pushUndoSnapshot()
    val updated =
      _state.value.hudSlots.map { slot ->
        if (slot.id == id && !slot.locked) {
          slot.copy(
            normX = (slot.normX + dxNorm).coerceIn(0.06f, 0.94f),
            normY = (slot.normY + dyNorm).coerceIn(0.06f, 0.94f),
          )
        } else slot
      }
    _state.value = _state.value.copy(hudSlots = updated)
  }

  fun scaleHudSlot(id: String, delta: Float) {
    pushUndoSnapshot()
    val updated =
      _state.value.hudSlots.map { slot ->
        if (slot.id == id && !slot.locked) slot.copy(scale = (slot.scale + delta).coerceIn(0.65f, 1.45f)) else slot
      }
    _state.value = _state.value.copy(hudSlots = updated)
  }

  fun opacityHudSlot(id: String, delta: Float) {
    pushUndoSnapshot()
    val updated =
      _state.value.hudSlots.map { slot ->
        if (slot.id == id && !slot.locked) slot.copy(opacity = (slot.opacity + delta).coerceIn(0.30f, 1.0f)) else slot
      }
    _state.value = _state.value.copy(hudSlots = updated)
  }

  fun toggleHudSlotVisibility(id: String) {
    pushUndoSnapshot()
    val updated = _state.value.hudSlots.map { if (it.id == id) it.copy(visible = !it.visible) else it }
    _state.value = _state.value.copy(hudSlots = updated)
  }

  fun toggleHudSlotLock(id: String) {
    val updated = _state.value.hudSlots.map { if (it.id == id) it.copy(locked = !it.locked) else it }
    _state.value = _state.value.copy(hudSlots = updated)
  }

  fun undoHudLayout() {
    if (hudUndoStack.isEmpty()) return
    hudRedoStack.addLast(_state.value.hudSlots)
    _state.value = _state.value.copy(hudSlots = hudUndoStack.removeLast())
  }

  fun redoHudLayout() {
    if (hudRedoStack.isEmpty()) return
    hudUndoStack.addLast(_state.value.hudSlots)
    _state.value = _state.value.copy(hudSlots = hudRedoStack.removeLast())
  }

  fun resetHudLayout() {
    pushUndoSnapshot()
    _state.value = _state.value.copy(hudSlots = ArCockpitUiState.defaultHudSlots())
  }

  val canUndoHud: Boolean get() = hudUndoStack.isNotEmpty()
  val canRedoHud: Boolean get() = hudRedoStack.isNotEmpty()

  fun recordSnapshotSaved() {
    _state.value = _state.value.copy(snapshotCount = _state.value.snapshotCount + 1, safetyNotice = "AR Snapshot Saved")
  }

  fun recenterDroneInFrontOfCamera() {
    val cur = _state.value
    _state.value =
      cur.copy(
        telemetry = cur.telemetry.copy(xMeters = 0f, zMeters = 2.6f, yMeters = if (cur.flightState == ArSimFlightState.FLYING) 0.9f else 0f, yawDeg = 0f, pitchDeg = 0f, rollDeg = 0f),
        safetyNotice = "AR Drone Recentered in View",
      )
  }

  private fun pushUndoSnapshot() {
    if (hudUndoStack.size >= 24) hudUndoStack.removeFirst()
    hudUndoStack.addLast(_state.value.hudSlots)
    hudRedoStack.clear()
  }

  private fun stepPhysics(dt: Float) {
    val cur = _state.value
    val tel = cur.telemetry
    if (cur.flightState == ArSimFlightState.DISCONNECTED) return

    var stateOut = cur.flightState
    var x = tel.xMeters
    var y = tel.yMeters
    var z = tel.zMeters
    var vx = tel.vxMps
    var vy = tel.vyMps
    var vz = tel.vzMps
    var yaw = tel.yawDeg
    var rpm = tel.propRpmNorm
    var flipProg = tel.flipProgress
    var macroTitle = cur.activeMacroTitle
    var macroStep = cur.macroStepText
    var trajExec = cur.trajectoryExecuting
    var camTilt = tel.cameraTiltDeg

    // Speed authority multiplier
    val speedGain =
      when (cur.speedTier) {
        2 -> 2.4f
        1 -> 1.6f
        else -> 1.0f
      }

    // Aggregate control inputs (Manual sticks + Gravity + Automations + CV Target Actions)
    var cmdRoll = rightRoll + cur.trimRoll
    var cmdPitch = rightPitch + cur.trimPitch
    var cmdYaw = leftYaw
    var cmdThr = leftThrottle

    if (cur.gravityActive) {
      cmdRoll = (cmdRoll + cur.gravityRollNorm * 0.85f).coerceIn(-1f, 1f)
      cmdPitch = (cmdPitch + cur.gravityPitchNorm * 0.85f).coerceIn(-1f, 1f)
    }

    if (cur.spinnerMode == ArSpinnerMode.ROTATION) {
      cmdYaw = 0.72f
    } else if (cur.spinnerMode == ArSpinnerMode.LATERAL) {
      val t = (System.currentTimeMillis() % 4000L) / 4000f * (2f * PI.toFloat())
      cmdRoll = cos(t) * 0.5f
      cmdPitch = sin(t) * 0.5f
    }

    // Active Timed Flight Macro
    val mId = activeMacroId
    if (mId != null && stateOut == ArSimFlightState.FLYING) {
      val elapsed = (System.currentTimeMillis() - macroStartMs) / 1000f
      val macro = builtInMacros.firstOrNull { it.id == mId }
      if (macro == null || elapsed >= macro.durationSec) {
        activeMacroId = null
        macroTitle = null
        macroStep = null
      } else {
        when (mId) {
          "box_orbit" -> {
            val leg = ((elapsed / macro.durationSec) * 4f).toInt().coerceIn(0, 3)
            macroStep = "Leg ${leg + 1}/4"
            when (leg) {
              0 -> cmdRoll = 0.55f
              1 -> cmdPitch = 0.55f
              2 -> cmdRoll = -0.55f
              else -> cmdPitch = -0.55f
            }
          }
          "surge_retreat" -> {
            macroStep = if (elapsed < macro.durationSec / 2f) "Forward" else "Return"
            cmdPitch = if (elapsed < macro.durationSec / 2f) 0.6f else -0.6f
          }
          "yaw_360" -> {
            macroStep = "${((elapsed / macro.durationSec) * 360f).toInt()}°"
            cmdYaw = 0.85f
          }
          "elevator_hover" -> {
            macroStep = if (elapsed < macro.durationSec * 0.4f) "Climb" else if (elapsed > macro.durationSec * 0.65f) "Descend" else "Hold"
            cmdThr = if (elapsed < macro.durationSec * 0.4f) 0.45f else if (elapsed > macro.durationSec * 0.65f) -0.45f else 0f
          }
        }
      }
    }

    // Active Trajectory Follow
    if (trajExec && cur.trajectoryPoints.size >= 2 && stateOut == ArSimFlightState.FLYING) {
      val pts = cur.trajectoryPoints
      val totalSec = 5.5f
      val p = ((System.currentTimeMillis() - trajStartMs) / 1000f) / totalSec
      if (p >= 1.0f) {
        trajExec = false
      } else {
        val segFloat = p * (pts.size - 1)
        val idx0 = segFloat.toInt().coerceIn(0, pts.size - 2)
        val frac = segFloat - idx0
        val wp = ArTrajectoryPoint(
          pts[idx0].x + (pts[idx0 + 1].x - pts[idx0].x) * frac,
          pts[idx0].y + (pts[idx0 + 1].y - pts[idx0].y) * frac,
        )
        // Map normalized screen coordinates into AR camera frustum coordinates
        val goalX = (wp.x - 0.5f) * 3.2f
        val goalY = ((0.5f - wp.y) * 1.8f + 0.9f).coerceIn(0.2f, 2.2f)
        cmdRoll = ((goalX - x) * 1.6f).coerceIn(-0.85f, 0.85f)
        cmdThr = ((goalY - y) * 1.4f).coerceIn(-0.7f, 0.7f)
      }
    }

    // Optical-Flow Hover Assist (uses live benchmark CV global flow)
    var flowLocked = false
    val visionRes = lastVisionResult
    if (cur.hoverAssistEnabled && visionRes != null && visionRes.validFlowCount >= 4 && abs(cmdRoll) < 0.08f && abs(cmdPitch) < 0.08f) {
      flowLocked = true
      cmdRoll = (-visionRes.globalFlowDxNorm * 4f).coerceIn(-0.22f, 0.22f)
      cmdPitch = (-visionRes.globalFlowDyNorm * 4f).coerceIn(-0.22f, 0.22f)
    }

    // Live CV Target Tracking / Action
    val task = cur.activeTargetTask
    if (task != null && visionRes != null && stateOut == ArSimFlightState.FLYING) {
      val target = visionRes.trackedTargets.firstOrNull { it.trackId == task.targetId }
      if (target != null) {
        val errX = target.boxNormalized.centerX() - 0.5f
        val errY = target.boxNormalized.centerY() - 0.5f
        if (task.action == ArTargetActionType.CENTER_IN_VIEW || task.action == ArTargetActionType.FOLLOW_TARGET) {
          if (abs(errX) > 0.06f) cmdYaw = (errX * 1.2f).coerceIn(-0.55f, 0.55f)
          if (cur.selectedProfile.supportsCameraTilt && abs(errY) > 0.08f) {
            camTilt = (camTilt + if (errY < 0f) 1 else -1).coerceIn(-45, 45)
          }
        }
        if (task.action == ArTargetActionType.FOLLOW_TARGET || task.action == ArTargetActionType.MAINTAIN_DISTANCE) {
          val dist = target.estimatedDistanceMeters ?: 2.5f
          val dErr = dist - task.minDistanceMeters
          if (abs(dErr) > 0.35f) cmdPitch = (dErr * 0.28f).coerceIn(-0.45f, 0.45f)
        }
      }
    }

    when (stateOut) {
      ArSimFlightState.TAKING_OFF -> {
        rpm = 0.88f
        vy = 0.85f
        y += vy * dt
        if (y >= 0.9f) {
          y = 0.9f
          vy = 0f
          stateOut = ArSimFlightState.FLYING
        }
      }
      ArSimFlightState.FLYING -> {
        rpm = (0.72f + abs(cmdThr) * 0.18f + (abs(cmdRoll) + abs(cmdPitch)) * 0.08f).coerceIn(0.6f, 1.0f)
        yaw = (yaw + cmdYaw * 120f * dt) % 360f
        val rad = if (cur.headlessMode) 0f else (yaw * PI.toFloat() / 180f)
        val axWorld = (cmdRoll * cos(rad) + cmdPitch * sin(rad)) * 2.4f * speedGain
        val azWorld = (cmdPitch * cos(rad) - cmdRoll * sin(rad)) * 2.4f * speedGain
        vx = (vx + axWorld * dt) * (1f - 2.6f * dt)
        vz = (vz + azWorld * dt) * (1f - 2.6f * dt)
        if (cur.altHoldMode && abs(cmdThr) < 0.08f) {
          vy *= (1f - 5.0f * dt)
        } else {
          vy = (vy + cmdThr * 2.2f * dt) * (1f - 2.5f * dt)
        }
        x = (x + vx * dt).coerceIn(-4.5f, 4.5f)
        z = (z + vz * dt).coerceIn(0.9f, 9.0f)
        y = (y + vy * dt).coerceIn(0.15f, 3.2f)

        if (flipProg > 0f) {
          flipProg += dt * 1.85f
          if (flipProg >= 1f) flipProg = 0f
        }
      }
      ArSimFlightState.LANDING -> {
        rpm = 0.52f
        vy = -0.65f
        vx *= 0.9f
        vz *= 0.9f
        y = (y + vy * dt).coerceAtLeast(0f)
        if (y <= 0.02f) {
          y = 0f
          vy = 0f
          rpm = 0f
          stateOut = ArSimFlightState.READY
        }
      }
      ArSimFlightState.EMERGENCY -> {
        rpm = 0f
        vy -= 6.0f * dt
        y = (y + vy * dt).coerceAtLeast(0f)
        if (y == 0f) vy = 0f
      }
      ArSimFlightState.ARMED -> rpm = 0.30f
      else -> rpm = 0f
    }

    val propPhase = (tel.propPhaseRad + rpm * 38f * dt) % (2f * PI.toFloat())
    if (rpm > 0.2f) batteryDrainAccumulator += dt * rpm * 0.25f
    val batPct = (96 - batteryDrainAccumulator.toInt()).coerceIn(5, 100)

    _state.value =
      cur.copy(
        flightState = stateOut,
        trajectoryExecuting = trajExec,
        activeMacroTitle = macroTitle,
        macroStepText = macroStep,
        telemetry =
          tel.copy(
            xMeters = x,
            yMeters = y,
            zMeters = z,
            vxMps = vx,
            vyMps = vy,
            vzMps = vz,
            yawDeg = yaw,
            pitchDeg = cmdPitch * 18f,
            rollDeg = cmdRoll * 22f,
            propPhaseRad = propPhase,
            propRpmNorm = rpm,
            flipProgress = flipProg,
            batteryPct = batPct,
            cameraTiltDeg = camTilt,
            opticalFlowLocked = flowLocked,
          ),
      )
  }
}
