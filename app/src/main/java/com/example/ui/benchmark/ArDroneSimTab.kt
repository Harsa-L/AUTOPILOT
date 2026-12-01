package com.example.ui.benchmark

import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusWeak
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.designsystem.TelemetryPill
import com.autopilot.designsystem.VirtualStickPad
import com.autopilot.designsystem.rememberOledBurnInOffset
import com.autopilot.vision.NormalizedPromptBox
import com.autopilot.vision.OpenVocabPromptMode
import com.autopilot.vision.TrackedTarget
import com.autopilot.vision.VisionFrameResult
import com.autopilot.visionbenchmark.ArCockpitUiState
import com.autopilot.visionbenchmark.ArDroneSimEngine
import com.autopilot.visionbenchmark.ArFlipDirection
import com.autopilot.visionbenchmark.ArHudSlotConfig
import com.autopilot.visionbenchmark.ArSimFlightState
import com.autopilot.visionbenchmark.ArStickInputMode
import com.autopilot.visionbenchmark.BenchmarkLifecycleState
import com.example.ui.components.OpenVocabQuickPromptDock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

@Composable
fun ArDroneSimTab(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val simState by vm.arDroneSimState.collectAsStateWithLifecycle()
  val degBitmap by vm.degradedPreview.collectAsStateWithLifecycle()
  val origBitmap by vm.originalPreview.collectAsStateWithLifecycle()
  val visionResult by vm.latestVisionResult.collectAsStateWithLifecycle()
  val lifecycle by vm.lifecycleState.collectAsStateWithLifecycle()
  val arSpatialEnabled by vm.arSpatialEnabled.collectAsStateWithLifecycle()

  var fullCockpitOpen by remember { mutableStateOf(false) }

  LaunchedEffect(Unit) {
    vm.arDroneSim.startSimulationLoopIfNeeded()
    vm.setOriginalPreviewNeeded(true)
  }

  DisposableEffect(Unit) {
    onDispose {
      vm.arDroneSim.stopSimulationLoop()
    }
  }

  val activeBackdrop = degBitmap ?: origBitmap
  val isBenchRunning = lifecycle == BenchmarkLifecycleState.Running

  if (fullCockpitOpen) {
    Dialog(
      onDismissRequest = { fullCockpitOpen = false },
      properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
    ) {
      ArFullScreenCockpit(
        vm = vm,
        backdrop = activeBackdrop,
        simState = simState,
        visionResult = visionResult,
        isBenchRunning = isBenchRunning,
        onExit = { fullCockpitOpen = false },
      )
    }
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize().testTag("ar_drone_sim_tab"),
    contentPadding = PaddingValues(12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    item {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TelemetryPill("AR Alt", "${"%.2f".format(simState.telemetry.yMeters)} m", Modifier.weight(1f), StatusTone.INFO)
        TelemetryPill("State", simState.flightState.label, Modifier.weight(1f), if (simState.flightState == ArSimFlightState.EMERGENCY) StatusTone.EMERGENCY else StatusTone.NOMINAL)
        TelemetryPill(
          "Clearance",
          simState.nearestObstacleMeters?.let { "${"%.1f".format(it)} m" } ?: "Clear",
          Modifier.weight(1f),
          if (simState.obstacleWarningActive) StatusTone.WARNING else StatusTone.NOMINAL,
        )
        TelemetryPill("AR Bat", "${simState.telemetry.batteryPct}%", Modifier.weight(1f), StatusTone.NOMINAL)
      }
    }

    item {
      AutopilotCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Column(modifier = Modifier.weight(1f)) {
            Text("Sandboxed AR Drone Simulation", style = MaterialTheme.typography.titleSmall, color = theme.colors.textPrimary)
            Text(
              "${simState.selectedProfile.displayName} · ${simState.arSpatialSourceLabel} · ${if (activeBackdrop != null) "${activeBackdrop.width}×${activeBackdrop.height}" else "Horizon Grid"}",
              style = MaterialTheme.typography.labelSmall,
              color = theme.colors.textSecondary,
            )
          }
          StatusBadge(label = if (arSpatialEnabled) "AR DEPTH" else "ISOLATED 6-DOF", tone = StatusTone.INFO)
        }
        Spacer(Modifier.height(6.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text("AR Depth & Surface Recognition", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
          Switch(
            checked = arSpatialEnabled,
            onCheckedChange = { vm.setArSpatialEnabled(it) },
            modifier = Modifier.testTag("ar_tab_spatial_switch"),
          )
        }
        Spacer(Modifier.height(6.dp))
        Box(
          modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
        ) {
          ArDroneViewportCanvas(
            backdropBitmap = activeBackdrop,
            simState = simState,
            visionResult = visionResult,
            showArPlanes = arSpatialEnabled,
            modifier = Modifier.fillMaxSize(),
          )
        }
      }
    }

    item {
      AutopilotCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          val connected = simState.flightState != ArSimFlightState.DISCONNECTED
          AutopilotButton(
            text = if (connected) "Disconnect" else "Connect Sim",
            onClick = { if (connected) vm.arDroneSim.disconnect() else vm.arDroneSim.connect() },
            tone = if (connected) AutopilotButtonTone.SECONDARY else AutopilotButtonTone.PRIMARY,
            compact = true,
            modifier = Modifier.weight(1f),
            tag = "ar_tab_connect_button",
          )
          AutopilotButton(
            text = "Recenter",
            onClick = { vm.arDroneSim.recenterDroneInFrontOfCamera() },
            icon = Icons.Default.MyLocation,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            tag = "ar_tab_recenter_button",
          )
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          AutopilotButton(
            text = if (simState.flightState == ArSimFlightState.FLYING) "Land" else "Takeoff",
            onClick = {
              if (simState.flightState == ArSimFlightState.FLYING) vm.arDroneSim.land()
              else vm.arDroneSim.takeoff()
            },
            enabled = simState.flightState != ArSimFlightState.DISCONNECTED && !simState.selectedProfile.isVideoOnly,
            tone = AutopilotButtonTone.PRIMARY,
            compact = true,
            modifier = Modifier.weight(1f),
            tag = "ar_tab_takeoff_land_button",
          )
          AutopilotButton(
            text = "Expand Full Cockpit",
            onClick = {
              if (simState.flightState == ArSimFlightState.DISCONNECTED) vm.arDroneSim.connect()
              fullCockpitOpen = true
            },
            icon = Icons.Default.Fullscreen,
            tone = AutopilotButtonTone.PRIMARY,
            compact = true,
            modifier = Modifier.weight(1.3f),
            tag = "ar_expand_cockpit_button",
          )
        }
        simState.safetyNotice?.let { notice ->
          Spacer(Modifier.height(6.dp))
          Text(notice, style = MaterialTheme.typography.labelSmall, color = theme.colors.accent)
        }
        Spacer(Modifier.height(6.dp))
        Text(
          "Hint: Start Benchmark Camera or Video File above to project the live AR quadcopter & CV boxes onto real video.",
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
        )
        if (!isBenchRunning) {
          Spacer(Modifier.height(6.dp))
          AutopilotButton(
            text = "Start Live Feed Backdrop",
            onClick = {
              Toast.makeText(context, "Starting configured benchmark source...", Toast.LENGTH_SHORT).show()
              vm.startBenchmark()
            },
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            modifier = Modifier.fillMaxWidth(),
            tag = "ar_start_feed_button",
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun ArFullScreenCockpit(
  vm: VisionBenchmarkViewModel,
  backdrop: Bitmap?,
  simState: ArCockpitUiState,
  visionResult: VisionFrameResult?,
  isBenchRunning: Boolean,
  onExit: () -> Unit,
) {
  val context = LocalContext.current
  val theme = LocalResolvedTheme.current
  val sim = vm.arDroneSim
  val openVocabConfig by vm.openVocabConfig.collectAsStateWithLifecycle()
  val arSpatialEnabled by vm.arSpatialEnabled.collectAsStateWithLifecycle()
  val burnInOffset = rememberOledBurnInOffset()

  var showAircraftSheet by remember { mutableStateOf(false) }
  var showModesSheet by remember { mutableStateOf(false) }
  var showTrimDialog by remember { mutableStateOf(false) }
  var showEmergencyDialog by remember { mutableStateOf(false) }
  var showCvQuickDrawer by remember { mutableStateOf(false) }
  var visualRoiDrawActive by remember { mutableStateOf(false) }
  var showDepthHeatmap by remember { mutableStateOf(false) }
  var draftRoiNorm by remember { mutableStateOf<NormalizedPromptBox?>(null) }
  var targetModalSubject by remember { mutableStateOf<TrackedTarget?>(null) }
  var viewportSize by remember { mutableStateOf(IntSize.Zero) }
  var scaleLockMultiplier by remember(simState.selectedTargetId) { mutableFloatStateOf(1f) }

  // Isolated gravity tilt sensor listener inside benchmark AR cockpit only (display-rotation-aware)
  val sensorMgr = remember { context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager }
  val rotSensor = remember(sensorMgr) {
    sensorMgr?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sensorMgr?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
  }
  DisposableEffect(simState.gravityActive, rotSensor) {
    if (!simState.gravityActive || rotSensor == null || sensorMgr == null) {
      onDispose {}
    } else {
      @Suppress("DEPRECATION")
      fun currentDisplayRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          runCatching { context.display?.rotation }.getOrNull() ?: Surface.ROTATION_0
        } else {
          (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
            ?: Surface.ROTATION_0
        }

      val listener =
        object : SensorEventListener {
          override fun onSensorChanged(ev: SensorEvent) {
            val rot = currentDisplayRotation()
            if (ev.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
              val rawMat = FloatArray(9)
              val remapped = FloatArray(9)
              val ori = FloatArray(3)
              SensorManager.getRotationMatrixFromVector(rawMat, ev.values)
              val (axX, axY) =
                when (rot) {
                  Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                  Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                  Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                  else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
                }
              SensorManager.remapCoordinateSystem(rawMat, axX, axY, remapped)
              SensorManager.getOrientation(remapped, ori)
              val rollNorm = (ori[2] / 0.65f).coerceIn(-1f, 1f)
              val pitchNorm = (-ori[1] / 0.65f).coerceIn(-1f, 1f)
              sim.updateGravitySensor(rollNorm, pitchNorm)
            } else {
              val rawX = ev.values[0]
              val rawY = ev.values[1]
              val (sx, sy) =
                when (rot) {
                  Surface.ROTATION_90 -> -rawY to rawX
                  Surface.ROTATION_180 -> -rawX to -rawY
                  Surface.ROTATION_270 -> rawY to -rawX
                  else -> rawX to rawY
                }
              val rx = (-sx / 5.5f).coerceIn(-1f, 1f)
              val ry = ((sy - 4.5f) / 5.5f).coerceIn(-1f, 1f)
              sim.updateGravitySensor(rx, ry)
            }
          }
          override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
      sensorMgr.registerListener(listener, rotSensor, SensorManager.SENSOR_DELAY_GAME)
      onDispose { sensorMgr.unregisterListener(listener) }
    }
  }

  BackHandler {
    when {
      visualRoiDrawActive -> {
        visualRoiDrawActive = false
        draftRoiNorm = null
      }
      showCvQuickDrawer -> showCvQuickDrawer = false
      simState.hudEditingMode -> sim.exitHudEditingMode()
      simState.trajectoryDrawMode -> sim.setTrajectoryDrawMode(false)
      else -> onExit()
    }
  }

  val isConnected = simState.flightState != ArSimFlightState.DISCONNECTED
  val caps = simState.selectedProfile
  val slots = remember(simState.hudSlots) { simState.hudSlots.associateBy { it.id } }

  BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black).onSizeChanged { viewportSize = it }) {
    val stickSize = if (maxWidth >= 700.dp) 128.dp else 104.dp

    val frameW = backdrop?.takeIf { !it.isRecycled }?.width ?: 0
    val frameH = backdrop?.takeIf { !it.isRecycled }?.height ?: 0
    fun handleBackdropTap(pos: Offset) {
      if (!simState.targetSelectionEnabled) return
      val norm =
        mapArTapToCropNormalizedFrame(
          tap = pos,
          viewportWidth = viewportSize.width.toFloat(),
          viewportHeight = viewportSize.height.toFloat(),
          frameWidth = frameW,
          frameHeight = frameH,
        )
      sim.selectTargetAtNormalized(norm.x, norm.y)
    }

    fun handleBackdropLongPress(pos: Offset) {
      if (!simState.targetSelectionEnabled) return
      val norm =
        mapArTapToCropNormalizedFrame(
          tap = pos,
          viewportWidth = viewportSize.width.toFloat(),
          viewportHeight = viewportSize.height.toFloat(),
          frameWidth = frameW,
          frameHeight = frameH,
        )
      val hit = sim.selectTargetAtNormalized(norm.x, norm.y)
      if (hit != null) targetModalSubject = hit
    }

    // 1. Live Backdrop + 3D Drone + Trajectory + Multi-Task Detections & AR Planes Canvas
    Box(
      modifier = Modifier
        .fillMaxSize()
        .pointerInput(visualRoiDrawActive, simState.trajectoryDrawMode, simState.targetSelectionEnabled, visionResult, viewportSize, frameW, frameH) {
          if (visualRoiDrawActive) {
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val startNorm =
                mapArTapToCropNormalizedFrame(
                  tap = down.position,
                  viewportWidth = viewportSize.width.toFloat(),
                  viewportHeight = viewportSize.height.toFloat(),
                  frameWidth = frameW,
                  frameHeight = frameH,
                )
              down.consume()
              var curNorm = startNorm
              draftRoiNorm = NormalizedPromptBox(startNorm.x, startNorm.y, (startNorm.x + 0.02f).coerceAtMost(1f), (startNorm.y + 0.02f).coerceAtMost(1f))
              while (true) {
                val ev = awaitPointerEvent()
                val ch = ev.changes.firstOrNull { it.id == down.id }
                if (ch == null || !ch.pressed) {
                  ch?.consume()
                  break
                }
                val endNorm =
                  mapArTapToCropNormalizedFrame(
                    tap = ch.position,
                    viewportWidth = viewportSize.width.toFloat(),
                    viewportHeight = viewportSize.height.toFloat(),
                    frameWidth = frameW,
                    frameHeight = frameH,
                  )
                curNorm = endNorm
                draftRoiNorm = NormalizedPromptBox(minOf(startNorm.x, curNorm.x), minOf(startNorm.y, curNorm.y), maxOf(startNorm.x, curNorm.x), maxOf(startNorm.y, curNorm.y))
                ch.consume()
              }
              val finished = NormalizedPromptBox(minOf(startNorm.x, curNorm.x), minOf(startNorm.y, curNorm.y), maxOf(startNorm.x, curNorm.x), maxOf(startNorm.y, curNorm.y))
              draftRoiNorm = null
              if ((finished.right - finished.left) >= 0.04f && (finished.bottom - finished.top) >= 0.04f) {
                vm.updateOpenVocabPromptConfig { cfg ->
                  cfg.copy(
                    promptMode = OpenVocabPromptMode.VISUAL_ROI,
                    visualPromptBoxes = (cfg.visualPromptBoxes + finished).take(8),
                  )
                }
                visualRoiDrawActive = false
              }
            }
          } else if (simState.trajectoryDrawMode) {
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val w = viewportSize.width.coerceAtLeast(1).toFloat()
              val h = viewportSize.height.coerceAtLeast(1).toFloat()
              sim.addTrajectoryPoint((down.position.x / w).coerceIn(0f, 1f), (down.position.y / h).coerceIn(0f, 1f))
              down.consume()
              while (true) {
                val ev = awaitPointerEvent()
                var anyDown = false
                ev.changes.forEach { ch ->
                  if (ch.pressed) {
                    anyDown = true
                    sim.addTrajectoryPoint((ch.position.x / w).coerceIn(0f, 1f), (ch.position.y / h).coerceIn(0f, 1f))
                    ch.consume()
                  }
                }
                if (!anyDown) break
              }
            }
          } else {
            val longPressTimeout = viewConfiguration.longPressTimeoutMillis
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val startPos = down.position
              var movedTooFar = false
              var pinched = false
              var lastUpPos = startPos
              val liftedQuickly =
                withTimeoutOrNull(longPressTimeout) {
                  var lifted = false
                  while (!lifted) {
                    val ev = awaitPointerEvent()
                    val pressed = ev.changes.filter { it.pressed }
                    if (pressed.size >= 2 && simState.targetSelectionEnabled && simState.selectedTargetId != null) {
                      pinched = true
                      val curSpan = (pressed[0].position - pressed[1].position).getDistance()
                      val prevSpan = (pressed[0].previousPosition - pressed[1].previousPosition).getDistance()
                      if (curSpan > 8f && prevSpan > 8f) {
                        val ratio = (curSpan / prevSpan).coerceIn(0.82f, 1.22f)
                        scaleLockMultiplier = (scaleLockMultiplier * ratio).coerceIn(0.55f, 2.0f)
                        vm.setTargetScaleLock(simState.selectedTargetId, scaleLockMultiplier)
                      }
                      pressed.forEach { it.consume() }
                    } else if (pressed.size == 1) {
                      val ch = pressed.first()
                      if ((ch.position - startPos).getDistance() > touchSlop) movedTooFar = true
                      lastUpPos = ch.position
                    } else if (pressed.isEmpty()) {
                      ev.changes.firstOrNull()?.let { lastUpPos = it.position }
                      lifted = true
                    }
                  }
                  true
                }
              if (!pinched && liftedQuickly == null) {
                if (!movedTooFar) handleBackdropLongPress(startPos)
                while (true) {
                  val ev = awaitPointerEvent()
                  val pressed = ev.changes.filter { it.pressed }
                  if (pressed.size >= 2 && simState.targetSelectionEnabled && simState.selectedTargetId != null) {
                    val curSpan = (pressed[0].position - pressed[1].position).getDistance()
                    val prevSpan = (pressed[0].previousPosition - pressed[1].previousPosition).getDistance()
                    if (curSpan > 8f && prevSpan > 8f) {
                      val ratio = (curSpan / prevSpan).coerceIn(0.82f, 1.22f)
                      scaleLockMultiplier = (scaleLockMultiplier * ratio).coerceIn(0.55f, 2.0f)
                      vm.setTargetScaleLock(simState.selectedTargetId, scaleLockMultiplier)
                    }
                    pressed.forEach { it.consume() }
                  }
                  if (pressed.isEmpty()) break
                }
              } else if (!pinched && !movedTooFar) {
                handleBackdropTap(lastUpPos)
              }
            }
          }
        },
    ) {
      ArDroneViewportCanvas(
        backdropBitmap = backdrop,
        simState = simState,
        visionResult = visionResult,
        showDepthHeatmap = showDepthHeatmap,
        showArPlanes = arSpatialEnabled,
        visualPromptBoxes = openVocabConfig?.visualPromptBoxes.orEmpty(),
        draftRoiNormalized = draftRoiNorm,
        modifier = Modifier.fillMaxSize(),
      )
    }

    // 2. ATC Dual-Touch Floating / Hybrid Multitouch Pad when selected (forwards non-drag taps to CV target selection)
    if (!caps.isVideoOnly && simState.stickInputMode != ArStickInputMode.FIXED_STICKS && !simState.hudEditingMode && !simState.trajectoryDrawMode && !visualRoiDrawActive) {
      ArAtcDualTouchOverlay(
        isHybrid = simState.stickInputMode == ArStickInputMode.ATC_HYBRID_GRAVITY,
        onLeftAxes = { x, y -> sim.setLeftStick(x, y) },
        onRightAxes = { x, y -> sim.setRightStick(x, y) },
        onTap = ::handleBackdropTap,
        onLongPress = ::handleBackdropLongPress,
      )
    }

    // 3. Trajectory Draw Mode Banner
    if (simState.trajectoryDrawMode) {
      Surface(
        modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 56.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xCC0D1422),
      ) {
        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          Text("Draw AR Path (${simState.trajectoryPoints.size} pts)", style = MaterialTheme.typography.labelMedium, color = Color.White)
          AutopilotButton(text = "Fly", onClick = { sim.executeTrajectory() }, enabled = simState.trajectoryPoints.size >= 2, tone = AutopilotButtonTone.PRIMARY, compact = true, tag = "ar_traj_fly_button")
          AutopilotButton(text = "Clear", onClick = { sim.clearTrajectory() }, tone = AutopilotButtonTone.SECONDARY, compact = true, tag = "ar_traj_clear_button")
          AutopilotButton(text = "Done", onClick = { sim.setTrajectoryDrawMode(false) }, tone = AutopilotButtonTone.SECONDARY, compact = true, tag = "ar_traj_done_button")
        }
      }
    } else if (visualRoiDrawActive) {
      Surface(
        modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 56.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xCC0D1422),
      ) {
        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          Text("Drag rectangle on feed to set Visual ROI", style = MaterialTheme.typography.labelSmall, color = Color.White)
          TextButton(onClick = { visualRoiDrawActive = false; draftRoiNorm = null }) {
            Text("Cancel", style = MaterialTheme.typography.labelSmall, color = theme.colors.accent)
          }
        }
      }
    } else if (simState.targetSelectionEnabled && simState.selectedTargetId != null) {
      val target = visionResult?.trackedTargets?.firstOrNull { it.trackId == simState.selectedTargetId }
      if (target != null) {
        val extras = buildString {
          if (target.isOccludedPredicted) append(" · COASTING")
          else if (target.isReidentified) append(" · RE-ID")
          target.scaleLockRatio?.let { append(" · LOCK ${"%.2f".format(it)}x") }
        }
        Surface(
          modifier =
            Modifier.align(Alignment.TopCenter)
              .windowInsetsPadding(WindowInsets.safeDrawing)
              .padding(top = 56.dp)
              .clickable { targetModalSubject = target }
              .testTag("ar_locked_target_pill"),
          shape = RoundedCornerShape(14.dp),
          color = Color(0xCC0D1422),
          border = BorderStroke(0.75.dp, if (target.isReidentified) Color(0xFF00E676) else theme.colors.accent.copy(alpha = 0.7f)),
        ) {
          Row(
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Text(
              text = "#${target.trackId} ${target.label}$extras",
              style = MaterialTheme.typography.labelSmall,
              color = if (target.isReidentified) Color(0xFF00E676) else theme.colors.accent,
            )
            if (target.scaleLockRatio != null) {
              IconButton(
                onClick = {
                  scaleLockMultiplier = 1f
                  vm.setTargetScaleLock(target.trackId, null)
                },
                modifier = Modifier.size(30.dp).minimumInteractiveComponentSize().testTag("ar_clear_scale_lock"),
              ) {
                Icon(Icons.Default.Close, contentDescription = "Reset scale lock", tint = Color.White, modifier = Modifier.size(14.dp))
              }
            }
          }
        }
      }
    }

    // 4. Placed HUD Elements (with OLED Burn-In Micro-Shift)
    Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).offset { burnInOffset }) {
      slots["top_left"]?.takeIf { it.visible }?.let { slot ->
        ArPlacedSlot(slot) {
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
              shape = RoundedCornerShape(14.dp),
              color = Color(0x880B1220),
              modifier = Modifier.clickable { showAircraftSheet = true }.testTag("ar_cockpit_aircraft_button"),
            ) {
              Text(caps.displayName, style = MaterialTheme.typography.labelMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp))
            }
            Surface(
              shape = RoundedCornerShape(14.dp),
              color = if (isConnected) Color(0x991E6F50) else Color(0x9937474F),
              modifier = Modifier.clickable { if (isConnected) sim.disconnect() else sim.connect() }.testTag("ar_cockpit_connect_button"),
            ) {
              Text(if (isConnected) simState.flightState.label else "Connect", style = MaterialTheme.typography.labelMedium, color = Color.White, modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp))
            }
            if (simState.gravityActive) {
              Surface(
                shape = RoundedCornerShape(14.dp),
                color = theme.colors.accent.copy(alpha = 0.28f),
                modifier = Modifier.clickable { sim.recenterGravity() }.testTag("ar_gravity_zero_button"),
              ) {
                Text("Zero Tilt", style = MaterialTheme.typography.labelSmall, color = Color.White, modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp))
              }
            }
          }
        }
      }

      slots["top_right"]?.takeIf { it.visible }?.let { slot ->
        ArPlacedSlot(slot) {
          Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(
              onClick = { sim.toggleTargetSelection(!simState.targetSelectionEnabled) },
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_target_select_toggle"),
            ) {
              Icon(Icons.Default.CenterFocusWeak, contentDescription = "Toggle CV target selection", tint = if (simState.targetSelectionEnabled) theme.colors.accent else Color.White, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = { showCvQuickDrawer = !showCvQuickDrawer },
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_cv_drawer_toggle"),
            ) {
              Icon(Icons.Default.CropFree, contentDescription = "Quick CV prompts & depth planes", tint = if (showCvQuickDrawer || visualRoiDrawActive) theme.colors.accent else Color.White, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = { sim.recenterDroneInFrontOfCamera() },
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_recenter_button"),
            ) {
              Icon(Icons.Default.MyLocation, contentDescription = "Recenter AR drone", tint = Color.White, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = {
                val bmp = createArCompositeSnapshotBitmap(backdrop, simState, visionResult)
                vm.saveArSnapshot(bmp) { f ->
                  bmp.recycle()
                  Toast.makeText(context, if (f != null) "Snapshot saved: ${f.name}" else "Snapshot failed", Toast.LENGTH_SHORT).show()
                }
              },
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_snapshot_button"),
            ) {
              Icon(Icons.Default.PhotoCamera, contentDescription = "Capture AR snapshot", tint = Color.White, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = { if (isBenchRunning) vm.stopBenchmark() else vm.startBenchmark() },
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_record_toggle_button"),
            ) {
              Icon(Icons.Default.FiberManualRecord, contentDescription = "Toggle benchmark recording", tint = if (isBenchRunning) Color(0xFFFF5252) else Color.White, modifier = Modifier.size(18.dp))
            }
            IconButton(
              onClick = onExit,
              modifier = Modifier.size(36.dp).minimumInteractiveComponentSize().background(Color(0x880B1220), RoundedCornerShape(10.dp)).testTag("ar_exit_cockpit_button"),
            ) {
              Icon(Icons.Default.Close, contentDescription = "Exit full AR cockpit", tint = Color.White, modifier = Modifier.size(18.dp))
            }
          }
        }
      }

      if (showCvQuickDrawer) {
        Surface(
          modifier = Modifier.align(Alignment.TopEnd).padding(top = 56.dp, end = 8.dp).widthIn(max = 360.dp).heightIn(max = 370.dp).testTag("ar_cv_quick_drawer"),
          shape = RoundedCornerShape(12.dp),
          color = theme.colors.surface.copy(alpha = 0.94f),
          border = BorderStroke(1.dp, theme.colors.borderSubtle),
        ) {
          Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
              FilterChip(
                selected = arSpatialEnabled,
                onClick = { vm.setArSpatialEnabled(!arSpatialEnabled) },
                label = { Text("AR Planes", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("ar_cockpit_planes_chip"),
              )
              FilterChip(
                selected = showDepthHeatmap,
                onClick = { showDepthHeatmap = !showDepthHeatmap },
                label = { Text("Depth Map", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("ar_cockpit_depth_chip"),
              )
            }
            OpenVocabQuickPromptDock(
              config = openVocabConfig,
              visualRoiDrawActive = visualRoiDrawActive,
              onToggleVisualRoiDraw = {
                visualRoiDrawActive = !visualRoiDrawActive
                if (visualRoiDrawActive) showCvQuickDrawer = false
              },
              onUpdateConfig = { vm.updateOpenVocabPromptConfig(it) },
              compactMode = true,
            )
          }
        }
      }

      slots["modifiers"]?.takeIf { it.visible }?.let { slot ->
        ArPlacedSlot(slot) {
          ArModifiersBar(
            simState = simState,
            sim = sim,
            onOpenTrim = { showTrimDialog = true },
            onOpenModes = { showModesSheet = true },
          )
        }
      }

      slots["primary"]?.takeIf { it.visible }?.let { slot ->
        ArPlacedSlot(slot) {
          if (caps.isVideoOnly) {
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0x880B1220)) {
              Text("Video-Only Observer (Flight Controls Disabled)", color = theme.colors.statusWarning, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
          } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.widthIn(max = 540.dp)) {
              AutopilotButton(
                text = if (simState.flightState == ArSimFlightState.EMERGENCY) "Reset" else "Arm",
                onClick = { sim.armOrReset() },
                enabled = isConnected && (simState.flightState == ArSimFlightState.READY || simState.flightState == ArSimFlightState.EMERGENCY),
                tone = AutopilotButtonTone.SECONDARY,
                compact = true,
                tag = "ar_arm_button",
              )
              AutopilotButton(
                text = "Takeoff",
                onClick = { sim.takeoff() },
                enabled = isConnected && (simState.flightState == ArSimFlightState.READY || simState.flightState == ArSimFlightState.ARMED),
                tone = AutopilotButtonTone.PRIMARY,
                compact = true,
                tag = "ar_takeoff_button",
              )
              AutopilotButton(
                text = "Land",
                onClick = { sim.land() },
                enabled = simState.flightState == ArSimFlightState.FLYING || simState.flightState == ArSimFlightState.TAKING_OFF,
                tone = AutopilotButtonTone.SECONDARY,
                compact = true,
                tag = "ar_land_button",
              )
              AutopilotButton(
                text = "Stop",
                onClick = { sim.motorStop() },
                enabled = isConnected,
                tone = AutopilotButtonTone.SECONDARY,
                compact = true,
                tag = "ar_motor_stop_button",
              )
              AutopilotButton(
                text = "E-STOP",
                onClick = { showEmergencyDialog = true },
                enabled = isConnected,
                tone = AutopilotButtonTone.EMERGENCY,
                compact = true,
                tag = "ar_estop_button",
              )
            }
          }
        }
      }

      if (!caps.isVideoOnly && simState.stickInputMode == ArStickInputMode.FIXED_STICKS) {
        val sticksEnabled = !simState.hudEditingMode && !simState.trajectoryDrawMode
        slots["left_stick"]?.takeIf { it.visible }?.let { slot ->
          ArPlacedSlot(slot) {
            VirtualStickPad(
              label = "THR / YAW",
              horizontalAxisLabel = "Yaw",
              verticalAxisLabel = "Throttle",
              autoCenterY = false,
              onAxesChanged = { x, y -> sim.setLeftStick(x, y) },
              size = stickSize,
              hudOverlay = true,
              enabled = sticksEnabled,
              tag = "ar_left_stick_pad",
            )
          }
        }
        slots["right_stick"]?.takeIf { it.visible }?.let { slot ->
          ArPlacedSlot(slot) {
            VirtualStickPad(
              label = "ROLL / PITCH",
              horizontalAxisLabel = "Roll",
              verticalAxisLabel = "Pitch",
              autoCenterY = true,
              onAxesChanged = { x, y -> sim.setRightStick(x, y) },
              size = stickSize,
              hudOverlay = true,
              enabled = sticksEnabled,
              tag = "ar_right_stick_pad",
            )
          }
        }
      }

      if (simState.hudEditingMode) {
        ArHudEditorOverlay(simState, viewportSize, sim)
      }
    }
  }

  if (showModesSheet) {
    ArFlightModesSheet(simState, sim, rotSensor != null) { showModesSheet = false }
  }
  if (showAircraftSheet) {
    ArAircraftPickerSheet(simState, { sim.selectProfile(it) }) { showAircraftSheet = false }
  }
  ArTrimAndEstopDialogs(
    showTrimDialog = showTrimDialog,
    showEmergencyDialog = showEmergencyDialog,
    simState = simState,
    sim = sim,
    onDismissTrim = { showTrimDialog = false },
    onDismissEmergency = { showEmergencyDialog = false },
  )
  targetModalSubject?.let { tgt ->
    ArTargetActionModal(tgt, simState, sim) { targetModalSubject = null }
  }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ArModifiersBar(
  simState: ArCockpitUiState,
  sim: ArDroneSimEngine,
  onOpenTrim: () -> Unit,
  onOpenModes: () -> Unit,
) {
  val caps = simState.selectedProfile
  val isConnected = simState.flightState != ArSimFlightState.DISCONNECTED
  var showFlipMenu by remember { mutableStateOf(false) }

  FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    val speedLabel = when (simState.speedTier) { 2 -> "Fast"; 1 -> "M"; else -> "L" }
    ArMiniChip(speedLabel, true, { sim.cycleSpeedTier() }, "ar_speed_chip")
    if (caps.supportsHeadlessMode) ArMiniChip("Hdls", isConnected, { sim.toggleHeadless() }, "ar_headless_chip", simState.headlessMode)
    if (caps.supportsLightControl) ArMiniChip("Light", isConnected, { sim.toggleLight() }, "ar_light_chip", simState.telemetry.lightOn)
    if (caps.supportsFixedHeightFlag) ArMiniChip("AltBit", isConnected, { sim.toggleAltHold() }, "ar_alt_chip", simState.altHoldMode)

    if (caps.supportsFlip) {
      Box {
        Surface(
          shape = RoundedCornerShape(10.dp),
          color = Color(0x880B1220),
          modifier = Modifier.testTag("ar_flip_chip").defaultMinSize(minHeight = 30.dp).combinedClickable(
            enabled = simState.flightState == ArSimFlightState.FLYING,
            onClick = { sim.triggerFlip(ArFlipDirection.DEFAULT) },
            onLongClick = { showFlipMenu = true },
          ),
        ) {
          Row(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Icon(Icons.Default.FlipCameraAndroid, contentDescription = "360 Flip", tint = Color.White, modifier = Modifier.size(13.dp))
            Text("Flip", style = MaterialTheme.typography.labelSmall, color = Color.White)
          }
        }
        DropdownMenu(expanded = showFlipMenu, onDismissRequest = { showFlipMenu = false }) {
          ArFlipDirection.entries.forEach { d ->
            DropdownMenuItem(text = { Text("${d.label} 360°") }, onClick = { showFlipMenu = false; sim.triggerFlip(d) })
          }
        }
      }
    }

    if (caps.supportsCameraTilt) {
      Surface(shape = RoundedCornerShape(10.dp), color = Color(0x880B1220)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          IconButton(onClick = { sim.tiltCamera(-1) }, enabled = isConnected, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Tilt camera down", tint = Color.White, modifier = Modifier.size(15.dp))
          }
          Text("Tilt", style = MaterialTheme.typography.labelSmall, color = Color.White)
          IconButton(onClick = { sim.tiltCamera(1) }, enabled = isConnected, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Tilt camera up", tint = Color.White, modifier = Modifier.size(15.dp))
          }
        }
      }
    }

    if (caps.supportsCameraSwitch) ArMiniChip("Cam ${simState.telemetry.activeCamIndex}", isConnected, { sim.switchCamera() }, "ar_cam_switch_chip")
    if (caps.supportsGyroCalibration) ArMiniChip("Gyro", isConnected, { sim.calibrateGyro() }, "ar_gyro_chip")
    if (!caps.isVideoOnly) ArMiniChip("Trim", true, onOpenTrim, "ar_trim_chip", simState.trimRoll != 0f || simState.trimPitch != 0f)
    ArMiniChip("Mode", true, onOpenModes, "ar_modes_chip", simState.gravityActive || simState.trajectoryDrawMode)
  }
}

@Composable
private fun ArMiniChip(
  label: String,
  enabled: Boolean,
  onClick: () -> Unit,
  tag: String,
  active: Boolean = false,
) {
  val theme = LocalResolvedTheme.current
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = if (active) theme.colors.accent.copy(alpha = 0.30f) else Color(0x880B1220),
    border = if (active) BorderStroke(1.dp, theme.colors.accent) else null,
    modifier = Modifier.testTag(tag).defaultMinSize(minHeight = 30.dp).clickable(enabled = enabled, onClick = onClick),
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall,
      color = if (!enabled) Color.White.copy(alpha = 0.4f) else Color.White,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
    )
  }
}

@Composable
private fun ArPlacedSlot(config: ArHudSlotConfig, content: @Composable () -> Unit) {
  Layout(
    content = {
      Box(
        modifier =
          Modifier.graphicsLayer {
            alpha = config.opacity
            scaleX = config.scale
            scaleY = config.scale
          }
      ) {
        content()
      }
    }
  ) { measurables, constraints ->
    val m = measurables.firstOrNull() ?: return@Layout layout(constraints.maxWidth, constraints.maxHeight) {}
    val placeable = m.measure(constraints.copy(minWidth = 0, minHeight = 0))
    val mw = (placeable.width * config.scale).roundToInt()
    val mh = (placeable.height * config.scale).roundToInt()
    val rawCx = (config.normX * constraints.maxWidth).roundToInt()
    val rawCy = (config.normY * constraints.maxHeight).roundToInt()
    val minCx = (mw / 2 + 8).coerceAtMost(constraints.maxWidth / 2)
    val maxCx = (constraints.maxWidth - mw / 2 - 8).coerceAtLeast(minCx)
    val minCy = (mh / 2 + 8).coerceAtMost(constraints.maxHeight / 2)
    val maxCy = (constraints.maxHeight - mh / 2 - 8).coerceAtLeast(minCy)
    val cx = rawCx.coerceIn(minCx, maxCx)
    val cy = rawCy.coerceIn(minCy, maxCy)
    val x = cx - placeable.width / 2
    val y = cy - placeable.height / 2
    layout(constraints.maxWidth, constraints.maxHeight) {
      placeable.placeRelative(x, y)
    }
  }
}

private data class AtcTouchTrack(
  val anchor: Offset,
  val thumb: Offset,
  val downUptimeMs: Long,
  val dragged: Boolean,
)

@Composable
private fun ArAtcDualTouchOverlay(
  isHybrid: Boolean,
  onLeftAxes: (Float, Float) -> Unit,
  onRightAxes: (Float, Float) -> Unit,
  onTap: (Offset) -> Unit,
  onLongPress: (Offset) -> Unit,
) {
  val theme = LocalResolvedTheme.current
  val tracks = remember { mutableStateMapOf<Int, AtcTouchTrack>() }
  var boxSize by remember { mutableStateOf(IntSize.Zero) }

  Box(
    modifier = Modifier
      .fillMaxSize()
      .onSizeChanged { boxSize = it }
      .testTag("ar_atc_touch_overlay")
      .pointerInput(isHybrid, boxSize) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
          while (true) {
            val ev = awaitPointerEvent()
            if (ev.type == PointerEventType.Exit) continue
            val halfW = (boxSize.width / 2f).coerceAtLeast(1f)
            val radius = 120f
            ev.changes.forEach { ch ->
              val pid = ch.id.value.toInt()
              if (ch.pressed && !ch.previousPressed) {
                tracks[pid] = AtcTouchTrack(ch.position, ch.position, ch.uptimeMillis, dragged = false)
                ch.consume()
              } else if (ch.pressed && ch.previousPressed) {
                val prev = tracks[pid] ?: AtcTouchTrack(ch.position, ch.position, ch.uptimeMillis, dragged = false)
                val anchor = prev.anchor
                val rawDx = ch.position.x - anchor.x
                val rawDy = ch.position.y - anchor.y
                val isDragged = prev.dragged || kotlin.math.hypot(rawDx, rawDy) > touchSlop
                val dx = rawDx.coerceIn(-radius, radius)
                val dy = rawDy.coerceIn(-radius, radius)
                tracks[pid] = prev.copy(thumb = Offset(anchor.x + dx, anchor.y + dy), dragged = isDragged)
                if (isDragged) {
                  if (anchor.x < halfW) {
                    onLeftAxes(dx / radius, -dy / radius)
                  } else if (!isHybrid) {
                    onRightAxes(dx / radius, -dy / radius)
                  }
                }
                ch.consume()
              } else if (!ch.pressed && ch.previousPressed) {
                val track = tracks.remove(pid)
                if (track != null) {
                  if (track.dragged) {
                    if (track.anchor.x < halfW) onLeftAxes(0f, 0f) else onRightAxes(0f, 0f)
                  } else {
                    val heldMs = ch.uptimeMillis - track.downUptimeMs
                    if (heldMs >= viewConfiguration.longPressTimeoutMillis) {
                      onLongPress(ch.position)
                    } else {
                      onTap(ch.position)
                    }
                  }
                }
                ch.consume()
              }
            }
            if (ev.changes.none { it.pressed }) {
              tracks.clear()
              break
            }
          }
        }
      },
  ) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      tracks.values.filter { it.dragged }.forEach { track ->
        drawCircle(color = theme.colors.accent.copy(alpha = 0.55f), radius = 110f, center = track.anchor, style = Stroke(width = 3f))
        drawCircle(color = theme.colors.accent, radius = 28f, center = track.thumb)
      }
    }
  }
}
