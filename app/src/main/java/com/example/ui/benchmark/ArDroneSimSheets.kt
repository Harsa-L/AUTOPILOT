package com.example.ui.benchmark

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.CenterFocusWeak
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.vision.TrackedTarget
import com.autopilot.visionbenchmark.ArCockpitUiState
import com.autopilot.visionbenchmark.ArDroneProfilesCatalog
import com.autopilot.visionbenchmark.ArDroneSimEngine
import com.autopilot.visionbenchmark.ArMvFilterPreset
import com.autopilot.visionbenchmark.ArSimFlightState
import com.autopilot.visionbenchmark.ArSpinnerMode
import com.autopilot.visionbenchmark.ArStickInputMode
import com.autopilot.visionbenchmark.ArTargetActionType
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ArFlightModesSheet(
  simState: ArCockpitUiState,
  sim: ArDroneSimEngine,
  gravitySensorAvailable: Boolean,
  onDismiss: () -> Unit,
) {
  val theme = LocalResolvedTheme.current
  val isConnected = simState.flightState != ArSimFlightState.DISCONNECTED
  val canFlyAuto = simState.flightState == ArSimFlightState.ARMED || simState.flightState == ArSimFlightState.FLYING

  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = theme.colors.surface,
    contentColor = theme.colors.textPrimary,
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text("AR Flight Modes, Sticks & Filters", style = MaterialTheme.typography.titleMedium, color = theme.colors.textPrimary)

      Text("Stick Control Profile", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ArStickInputMode.entries.forEach { mode ->
          FilterChip(
            selected = simState.stickInputMode == mode,
            onClick = { sim.setStickInputMode(mode) },
            label = { Text(mode.label) },
            modifier = Modifier.testTag("ar_stick_mode_${mode.name.lowercase()}"),
          )
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
          Icon(Icons.Default.ScreenRotation, contentDescription = null, tint = theme.colors.accent, modifier = Modifier.size(20.dp))
          Column {
            Text("Gravity Tilt Steering", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Text(
              if (gravitySensorAvailable) "Tilt phone to pitch & roll around grip angle" else "Accelerometer/Rotation sensor unavailable",
              style = MaterialTheme.typography.bodySmall,
              color = theme.colors.textSecondary,
            )
          }
        }
        Switch(
          checked = simState.gravityActive,
          enabled = isConnected && gravitySensorAvailable,
          onCheckedChange = {
            sim.setGravityActive(it)
            if (it) onDismiss()
          },
          modifier = Modifier.testTag("ar_mode_gravity_switch"),
        )
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
          Icon(Icons.Default.CenterFocusWeak, contentDescription = null, tint = theme.colors.accent, modifier = Modifier.size(20.dp))
          Column {
            Text("Optical-Flow Hover Assist", style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Text("PD drift damping using benchmark CV optical flow", style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
          }
        }
        Switch(
          checked = simState.hoverAssistEnabled,
          enabled = !simState.selectedProfile.isVideoOnly,
          onCheckedChange = { sim.setHoverAssistEnabled(it) },
          modifier = Modifier.testTag("ar_mode_hover_assist_switch"),
        )
      }

      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
          selected = simState.trajectoryDrawMode,
          onClick = { sim.setTrajectoryDrawMode(true); onDismiss() },
          leadingIcon = { Icon(Icons.Default.Gesture, contentDescription = null, modifier = Modifier.size(16.dp)) },
          label = { Text("Trajectory Draw") },
          modifier = Modifier.testTag("ar_mode_trajectory_button"),
        )
        FilterChip(
          selected = simState.spinnerMode == ArSpinnerMode.ROTATION,
          enabled = canFlyAuto || simState.spinnerMode == ArSpinnerMode.ROTATION,
          onClick = { sim.toggleSpinner(ArSpinnerMode.ROTATION); onDismiss() },
          leadingIcon = { Icon(Icons.AutoMirrored.Filled.RotateRight, contentDescription = null, modifier = Modifier.size(16.dp)) },
          label = { Text("Rot Spin") },
          modifier = Modifier.testTag("ar_mode_rot_spinner_chip"),
        )
        FilterChip(
          selected = simState.spinnerMode == ArSpinnerMode.LATERAL,
          enabled = canFlyAuto || simState.spinnerMode == ArSpinnerMode.LATERAL,
          onClick = { sim.toggleSpinner(ArSpinnerMode.LATERAL); onDismiss() },
          label = { Text("Lat Spin") },
          modifier = Modifier.testTag("ar_mode_lat_spinner_chip"),
        )
        FilterChip(
          selected = simState.hudEditingMode,
          onClick = { sim.enterHudEditingMode(); onDismiss() },
          leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp)) },
          label = { Text("Edit HUD") },
          modifier = Modifier.testTag("ar_mode_hud_edit_button"),
        )
      }

      Text("MV Visual Filter", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ArMvFilterPreset.entries.forEach { preset ->
          FilterChip(
            selected = simState.mvFilterPreset == preset,
            onClick = { sim.setMvFilterPreset(preset) },
            label = { Text(preset.label) },
            modifier = Modifier.testTag("ar_mv_${preset.name.lowercase()}"),
          )
        }
      }

      Text("Timed Flight Macros", style = MaterialTheme.typography.labelMedium, color = theme.colors.textSecondary)
      sim.builtInMacros.forEach { macro ->
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("ar_macro_${macro.id}").clickable(enabled = canFlyAuto) {
            sim.startMacro(macro)
            onDismiss()
          },
          shape = RoundedCornerShape(10.dp),
          color = theme.colors.canvas,
          border = BorderStroke(1.dp, theme.colors.borderSubtle),
        ) {
          Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text(macro.title, style = MaterialTheme.typography.bodyMedium, color = if (canFlyAuto) theme.colors.textPrimary else theme.colors.textSecondary)
            Text(macro.subtitle, style = MaterialTheme.typography.bodySmall, color = theme.colors.textSecondary)
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArAircraftPickerSheet(
  simState: ArCockpitUiState,
  onSelect: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  val theme = LocalResolvedTheme.current
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    containerColor = theme.colors.surface,
    contentColor = theme.colors.textPrimary,
  ) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("Select Simulated Aircraft", style = MaterialTheme.typography.titleMedium, color = theme.colors.textPrimary)
      ArDroneProfilesCatalog.all.forEach { prof ->
        val isCurr = prof.id == simState.selectedProfile.id
        Surface(
          modifier = Modifier.fillMaxWidth().testTag("ar_aircraft_${prof.id}").clickable {
            onSelect(prof.id)
            onDismiss()
          },
          shape = RoundedCornerShape(10.dp),
          color = if (isCurr) theme.colors.surfaceElevated else theme.colors.surface,
          border = BorderStroke(if (isCurr) 1.5.dp else 1.dp, if (isCurr) theme.colors.accent else theme.colors.borderSubtle),
        ) {
          Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(prof.displayName, style = MaterialTheme.typography.bodyMedium, color = theme.colors.textPrimary)
            Text(prof.knownModels, style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
          }
        }
      }
    }
  }
}

@Composable
fun ArTrimAndEstopDialogs(
  showTrimDialog: Boolean,
  showEmergencyDialog: Boolean,
  simState: ArCockpitUiState,
  sim: ArDroneSimEngine,
  onDismissTrim: () -> Unit,
  onDismissEmergency: () -> Unit,
) {
  if (showTrimDialog) {
    AlertDialog(
      onDismissRequest = onDismissTrim,
      title = { Text("AR Roll & Pitch Trim") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text("Roll Trim: ${"%.2f".format(simState.trimRoll)}", style = MaterialTheme.typography.bodySmall)
          Slider(value = simState.trimRoll, onValueChange = { sim.updateTrim(it, simState.trimPitch) }, valueRange = -0.25f..0.25f)
          Text("Pitch Trim: ${"%.2f".format(simState.trimPitch)}", style = MaterialTheme.typography.bodySmall)
          Slider(value = simState.trimPitch, onValueChange = { sim.updateTrim(simState.trimRoll, it) }, valueRange = -0.25f..0.25f)
        }
      },
      confirmButton = { TextButton(onClick = onDismissTrim) { Text("Done") } },
      dismissButton = { TextButton(onClick = { sim.updateTrim(0f, 0f) }) { Text("Reset") } },
    )
  }

  if (showEmergencyDialog) {
    AlertDialog(
      onDismissRequest = onDismissEmergency,
      title = { Text("Confirm AR Emergency Stop") },
      text = { Text("Emergency Stop immediately cuts simulated motor drive and drops the AR aircraft.") },
      confirmButton = {
        AutopilotButton(
          text = "Cut Motors",
          onClick = { onDismissEmergency(); sim.emergencyStop() },
          tone = AutopilotButtonTone.EMERGENCY,
          tag = "ar_confirm_estop_button",
        )
      },
      dismissButton = { TextButton(onClick = onDismissEmergency) { Text("Cancel") } },
    )
  }
}

@Composable
fun ArTargetActionModal(
  target: TrackedTarget,
  simState: ArCockpitUiState,
  sim: ArDroneSimEngine,
  onDismiss: () -> Unit,
) {
  val theme = LocalResolvedTheme.current
  var minDist by remember { mutableFloatStateOf(simState.activeTargetTask?.minDistanceMeters ?: 2.5f) }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("#${target.trackId} ${target.label}") },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val meta = buildList {
          add("Conf ${(target.confidence * 100).toInt()}%")
          target.estimatedDistanceMeters?.let { add("~${"%.1f".format(it)}m") }
          target.obbAngleDeg?.let { add("OBB ${it.toInt()}°") }
          if (target.poseKeypoints.isNotEmpty()) add("${target.poseKeypoints.size} kpts")
          if (target.sourceModelName.isNotBlank()) add(target.sourceModelName)
        }
        Text(meta.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
        Text("Min Standoff Distance: ${"%.1f".format(minDist)} m", style = MaterialTheme.typography.labelMedium)
        Slider(value = minDist, onValueChange = { minDist = it }, valueRange = 1.0f..6.0f)
        ArTargetActionType.entries.forEach { act ->
          Surface(
            modifier = Modifier.fillMaxWidth().clickable {
              sim.startTargetAction(target, act, minDist)
              onDismiss()
            },
            shape = RoundedCornerShape(8.dp),
            color = theme.colors.surfaceElevated,
            border = BorderStroke(1.dp, theme.colors.borderSubtle),
          ) {
            Column(modifier = Modifier.padding(8.dp)) {
              Text(act.title, style = MaterialTheme.typography.labelLarge, color = theme.colors.textPrimary)
              Text(act.summary, style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    dismissButton = {
      TextButton(onClick = { sim.clearSelectedTarget(); onDismiss() }) { Text("Deselect") }
    },
  )
}

@Composable
fun ArHudEditorOverlay(
  simState: ArCockpitUiState,
  viewportSize: IntSize,
  sim: ArDroneSimEngine,
) {
  val theme = LocalResolvedTheme.current
  val selected = simState.hudSlots.firstOrNull { it.id == simState.selectedHudSlotId } ?: simState.hudSlots.first()
  val w = viewportSize.width.coerceAtLeast(1).toFloat()
  val h = viewportSize.height.coerceAtLeast(1).toFloat()

  Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)).testTag("ar_hud_editor_overlay")) {
    simState.hudSlots.forEach { slot ->
      val isSel = slot.id == selected.id
      Box(
        modifier = Modifier
          .offset { IntOffset((slot.normX * w).roundToInt() - 60, (slot.normY * h).roundToInt() - 22) }
          .pointerInput(slot.id, w, h) {
            detectDragGestures { change, drag ->
              change.consume()
              sim.moveHudSlot(slot.id, drag.x / w, drag.y / h)
            }
          }
          .clickable { sim.selectHudSlot(slot.id) }
          .background(
            color = if (isSel) theme.colors.accent.copy(alpha = 0.35f) else Color(0xAA0E1524),
            shape = RoundedCornerShape(8.dp),
          )
          .padding(horizontal = 8.dp, vertical = 6.dp),
      ) {
        Text(
          text = if (slot.visible) slot.label else "${slot.label} (Hidden)",
          style = MaterialTheme.typography.labelSmall,
          color = Color.White,
        )
      }
    }

    Surface(
      modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
      shape = RoundedCornerShape(14.dp),
      color = theme.colors.surface.copy(alpha = 0.94f),
      border = BorderStroke(1.dp, theme.colors.borderSubtle),
    ) {
      Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("HUD Slot: ${selected.label}", style = MaterialTheme.typography.labelLarge, color = theme.colors.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
          TextButton(onClick = { sim.scaleHudSlot(selected.id, -0.1f) }) { Text("Scale -") }
          TextButton(onClick = { sim.scaleHudSlot(selected.id, 0.1f) }) { Text("Scale +") }
          TextButton(onClick = { sim.opacityHudSlot(selected.id, -0.15f) }) { Text("Alpha -") }
          TextButton(onClick = { sim.opacityHudSlot(selected.id, 0.15f) }) { Text("Alpha +") }
          TextButton(onClick = { sim.toggleHudSlotVisibility(selected.id) }) { Text(if (selected.visible) "Hide" else "Show") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
          IconButton(onClick = { sim.toggleHudSlotLock(selected.id) }) {
            Icon(if (selected.locked) Icons.Default.Lock else Icons.Default.LockOpen, contentDescription = "Toggle lock")
          }
          IconButton(onClick = { sim.undoHudLayout() }, enabled = sim.canUndoHud) {
            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo HUD change")
          }
          IconButton(onClick = { sim.redoHudLayout() }, enabled = sim.canRedoHud) {
            Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo HUD change")
          }
          IconButton(onClick = { sim.resetHudLayout() }) {
            Icon(Icons.Default.RestartAlt, contentDescription = "Reset HUD layout")
          }
          Spacer(Modifier.weight(1f))
          AutopilotButton(
            text = "Done",
            onClick = { sim.exitHudEditingMode() },
            icon = Icons.Default.Check,
            tone = AutopilotButtonTone.PRIMARY,
            compact = true,
            tag = "ar_hud_edit_done_button",
          )
        }
      }
    }
  }
}
