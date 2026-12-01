package com.example.ui.benchmark

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.visionbenchmark.BenchmarkSourceMode
import com.autopilot.visionbenchmark.OpenCvFlowMode

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BenchmarkInputSourceCard(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val sourceMode by vm.sourceMode.collectAsStateWithLifecycle()
  val videoState by vm.videoPlaybackState.collectAsStateWithLifecycle()
  val cameras by vm.cameras.collectAsStateWithLifecycle()
  val cameraConfig by vm.cameraConfig.collectAsStateWithLifecycle()

  val videoPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        vm.selectVideoFileUri(uri) { meta ->
          Toast.makeText(
            context,
            if (meta != null) "Loaded ${meta.displayName} (${meta.width}×${meta.height})"
            else "Unable to probe video file",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = "Benchmark Input Source",
        style = MaterialTheme.typography.titleSmall,
        color = theme.colors.textPrimary,
      )
      StatusBadge(
        label = sourceMode.label.uppercase(),
        tone = if (sourceMode == BenchmarkSourceMode.VIDEO_FILE) StatusTone.INFO else StatusTone.NOMINAL,
      )
    }
    Spacer(Modifier.height(6.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      BenchmarkSourceMode.entries.forEach { mode ->
        FilterChip(
          selected = sourceMode == mode,
          onClick = { vm.setSourceMode(mode) },
          label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("source_mode_${mode.name}"),
        )
      }
    }
    Spacer(Modifier.height(8.dp))

    if (sourceMode == BenchmarkSourceMode.PHONE_CAMERA) {
      if (cameras.isEmpty()) {
        Text(
          text = "No Camera2 devices enumerated yet.",
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
        )
      } else {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          cameras.forEach { cam ->
            FilterChip(
              selected = cam.cameraId == cameraConfig.cameraId,
              onClick = { vm.selectCamera(cam.cameraId) },
              label = { Text(cam.displayLabel, style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("camera_chip_${cam.cameraId}"),
            )
          }
        }
        val selectedCam = cameras.firstOrNull { it.cameraId == cameraConfig.cameraId }
        if (selectedCam != null) {
          Spacer(Modifier.height(6.dp))
          Text(
            text = "Capture Resolution",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.textSecondary,
          )
          FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            selectedCam.supportedResolutions.forEach { res ->
              val activeRes = "${cameraConfig.captureWidth}x${cameraConfig.captureHeight}"
              FilterChip(
                selected = res == activeRes,
                onClick = { vm.selectCameraResolution(res) },
                label = { Text(res, style = MaterialTheme.typography.labelSmall) },
              )
            }
          }
        }
      }
    } else {
      AutopilotButton(
        text =
          videoState.selectedFile?.let { "Video: ${it.displayName} (${it.width}×${it.height})" }
            ?: "Select Video File (MP4, MKV, MOV, AVI, WebM)",
        onClick = { videoPicker.launch(arrayOf("video/*", "*/*")) },
        icon = Icons.Default.VideoFile,
        tone = AutopilotButtonTone.SECONDARY,
        compact = true,
        modifier = Modifier.fillMaxWidth(),
        tag = "select_video_file_button",
      )
      videoState.selectedFile?.let { meta ->
        Spacer(Modifier.height(8.dp))
        val durSec = (meta.durationMs / 1000f).coerceAtLeast(0.1f)
        val posSec = (videoState.positionMs / 1000f).coerceIn(0f, durSec)
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "${"%.1f".format(posSec)}s / ${"%.1f".format(durSec)}s · ${meta.mimeType}",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.textSecondary,
          )
          AutopilotButton(
            text = if (videoState.isPaused) "Resume Video" else "Pause Video",
            onClick = { vm.toggleVideoPause() },
            enabled = videoState.isPlaying || videoState.isPaused,
            icon = if (videoState.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            tag = "video_pause_toggle_button",
          )
        }
        if (meta.durationMs > 0L) {
          Slider(
            value = videoState.positionMs.toFloat().coerceIn(0f, meta.durationMs.toFloat()),
            onValueChange = { vm.seekVideoToMs(it.toLong()) },
            valueRange = 0f..meta.durationMs.toFloat().coerceAtLeast(1f),
          )
        }
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text("Loop Video", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
          Switch(
            checked = videoState.loopEnabled,
            onCheckedChange = { vm.setVideoLoopEnabled(it) },
            modifier = Modifier.testTag("video_loop_switch"),
          )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          listOf(0.25f, 0.5f, 1.0f, 1.5f, 2.0f).forEach { spd ->
            FilterChip(
              selected = kotlin.math.abs(videoState.playbackSpeed - spd) < 0.05f,
              onClick = { vm.setVideoPlaybackSpeed(spd) },
              label = { Text("${spd}x", style = MaterialTheme.typography.labelSmall) },
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BenchmarkOpenCvProcessingCard(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val ocvCfg by vm.openCvConfig.collectAsStateWithLifecycle()
  val ocvDiag by vm.openCvDiagnostics.collectAsStateWithLifecycle()

  AutopilotCard(modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "OpenCV Native Processing (v4.12)",
          style = MaterialTheme.typography.titleSmall,
          color = theme.colors.textPrimary,
        )
        Text(
          text = ocvDiag.statusNote,
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
      Switch(
        checked = ocvCfg.enabled,
        onCheckedChange = { on -> vm.updateOpenCvConfig { it.copy(enabled = on) } },
        modifier = Modifier.testTag("opencv_enable_switch"),
      )
    }

    if (ocvCfg.enabled) {
      Spacer(Modifier.height(6.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("Affine Video Stabilization (LK + Warp)", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
        Switch(
          checked = ocvCfg.stabilizationEnabled,
          onCheckedChange = { v -> vm.updateOpenCvConfig { it.copy(stabilizationEnabled = v) } },
          modifier = Modifier.testTag("opencv_stabilization_switch"),
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("CLAHE Contrast Enhancement", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
        Switch(
          checked = ocvCfg.claheEnabled,
          onCheckedChange = { v -> vm.updateOpenCvConfig { it.copy(claheEnabled = v) } },
          modifier = Modifier.testTag("opencv_clahe_switch"),
        )
      }
      if (ocvCfg.claheEnabled) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
          Text("CLAHE Clip Limit", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
          Text("${"%.1f".format(ocvCfg.claheClipLimit)}", style = MaterialTheme.typography.labelSmall, color = theme.colors.textPrimary)
        }
        Slider(
          value = ocvCfg.claheClipLimit,
          onValueChange = { v -> vm.updateOpenCvConfig { it.copy(claheClipLimit = v) } },
          valueRange = 1.0f..6.0f,
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("ORB Feature Keypoints", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
        Switch(
          checked = ocvCfg.orbKeypointsEnabled,
          onCheckedChange = { v -> vm.updateOpenCvConfig { it.copy(orbKeypointsEnabled = v) } },
          modifier = Modifier.testTag("opencv_orb_switch"),
        )
      }
      if (ocvCfg.orbKeypointsEnabled) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
          Text("ORB Max Features", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
          Text("${ocvCfg.orbMaxFeatures}", style = MaterialTheme.typography.labelSmall, color = theme.colors.textPrimary)
        }
        Slider(
          value = ocvCfg.orbMaxFeatures.toFloat(),
          onValueChange = { v -> vm.updateOpenCvConfig { it.copy(orbMaxFeatures = v.toInt()) } },
          valueRange = 40f..300f,
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("Canny Structural Edge Overlay", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
        Switch(
          checked = ocvCfg.cannyEdgeOverlayEnabled,
          onCheckedChange = { v -> vm.updateOpenCvConfig { it.copy(cannyEdgeOverlayEnabled = v) } },
          modifier = Modifier.testTag("opencv_canny_switch"),
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("Lens Undistort Parity (Calib3d)", style = MaterialTheme.typography.bodySmall, color = theme.colors.textPrimary)
        Switch(
          checked = ocvCfg.undistortParityEnabled,
          onCheckedChange = { v -> vm.updateOpenCvConfig { it.copy(undistortParityEnabled = v) } },
          modifier = Modifier.testTag("opencv_undistort_switch"),
        )
      }
      Spacer(Modifier.height(4.dp))
      Text("Optical Flow Mode", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OpenCvFlowMode.entries.forEach { mode ->
          FilterChip(
            selected = ocvCfg.opticalFlowMode == mode,
            onClick = { vm.updateOpenCvConfig { it.copy(opticalFlowMode = mode) } },
            label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("opencv_flow_${mode.name}"),
          )
        }
      }
    }
  }
}
