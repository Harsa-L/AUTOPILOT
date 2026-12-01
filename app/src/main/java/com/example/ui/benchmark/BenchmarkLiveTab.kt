package com.example.ui.benchmark

import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.designsystem.TelemetryPill
import com.autopilot.vision.DetectorAvailability
import com.autopilot.vision.NormalizedPromptBox
import com.autopilot.vision.OpenVocabPromptMode
import com.autopilot.vision.VisionFrameResult
import com.autopilot.visionbenchmark.OpenCvFrameDiagnostics
import com.example.ui.components.OpenVocabQuickPromptDock
import com.example.ui.components.VisionMultiTaskCanvasOverlay

private enum class LivePreviewLayout(val label: String) {
  SIDE_BY_SIDE("Side by Side"),
  SPLIT_COMPARE("Split Wipe"),
  DEGRADED_CV("Degraded + CV"),
  ORIGINAL_ONLY("Original"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BenchmarkLiveTab(vm: VisionBenchmarkViewModel) {
  val theme = LocalResolvedTheme.current
  val context = LocalContext.current
  val origBitmap by vm.originalPreview.collectAsStateWithLifecycle()
  val degBitmap by vm.degradedPreview.collectAsStateWithLifecycle()
  val visionResult by vm.latestVisionResult.collectAsStateWithLifecycle()
  val availability by vm.detectorAvailability.collectAsStateWithLifecycle()
  val metrics by vm.metrics.collectAsStateWithLifecycle()
  val manualConfig by vm.manualConfig.collectAsStateWithLifecycle()
  val openCvDiagnostics by vm.openCvDiagnostics.collectAsStateWithLifecycle()
  val openCvConfig by vm.openCvConfig.collectAsStateWithLifecycle()
  val openVocabConfig by vm.openVocabConfig.collectAsStateWithLifecycle()
  val arSpatialEnabled by vm.arSpatialEnabled.collectAsStateWithLifecycle()
  val selectedTargetId by vm.liveSelectedTargetId.collectAsStateWithLifecycle()

  var layoutMode by remember { mutableStateOf(LivePreviewLayout.SIDE_BY_SIDE) }
  var splitFraction by remember { mutableFloatStateOf(0.5f) }
  var visualRoiDrawActive by remember { mutableStateOf(false) }
  var showDepthHeatmap by remember { mutableStateOf(false) }
  var scaleLockMultiplier by remember(selectedTargetId) { mutableFloatStateOf(1f) }

  LaunchedEffect(layoutMode) {
    vm.setOriginalPreviewNeeded(layoutMode != LivePreviewLayout.DEGRADED_CV)
  }

  val inlineModelPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        vm.importModelUri(uri) { ok ->
          Toast.makeText(
            context,
            if (ok) "LiteRT .tflite model loaded into pipeline" else "Invalid .tflite file",
            Toast.LENGTH_SHORT,
          ).show()
        }
      }
    }

  fun onRoiBoxDrawn(box: NormalizedPromptBox) {
    vm.updateOpenVocabPromptConfig { cfg ->
      cfg.copy(
        promptMode = OpenVocabPromptMode.VISUAL_ROI,
        visualPromptBoxes = (cfg.visualPromptBoxes + box).take(8),
      )
    }
    visualRoiDrawActive = false
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize().testTag("live_tab_list"),
    contentPadding = PaddingValues(12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        TelemetryPill(
          label = "Source FPS",
          value = "${"%.1f".format(metrics.sourceFps)}",
          modifier = Modifier.weight(1f),
          tone = StatusTone.INFO,
        )
        TelemetryPill(
          label = "Degraded FPS",
          value = "${"%.1f".format(metrics.degradedFps)}",
          modifier = Modifier.weight(1f),
          tone = StatusTone.MUTED,
        )
        TelemetryPill(
          label = "ML Infer",
          value = if (metrics.mlModelLoaded) "${"%.1f".format(metrics.inferenceFps)}" else "No Model",
          modifier = Modifier.weight(1f),
          tone = if (metrics.mlModelLoaded && metrics.inferenceFps > 0f) StatusTone.NOMINAL else StatusTone.WARNING,
        )
        TelemetryPill(
          label = "Flow FPS",
          value = "${"%.1f".format(metrics.flowFps)}",
          modifier = Modifier.weight(1f),
          tone = if (metrics.flowFps > 0f) StatusTone.INFO else StatusTone.MUTED,
        )
      }
    }

    item {
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        LivePreviewLayout.entries.forEach { mode ->
          FilterChip(
            selected = layoutMode == mode,
            onClick = { layoutMode = mode },
            label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("live_mode_${mode.name}"),
          )
        }
        FilterChip(
          selected = showDepthHeatmap,
          onClick = { showDepthHeatmap = !showDepthHeatmap },
          label = { Text("Depth Map", style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("live_depth_heatmap_chip"),
        )
        FilterChip(
          selected = arSpatialEnabled,
          onClick = { vm.setArSpatialEnabled(!arSpatialEnabled) },
          label = { Text("AR Planes", style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("live_ar_planes_chip"),
        )
      }
    }

    item {
      BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isWide = maxWidth >= 640.dp
        val visualBoxes = openVocabConfig?.visualPromptBoxes.orEmpty()
        when (layoutMode) {
          LivePreviewLayout.SIDE_BY_SIDE -> {
            if (isWide) {
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                FeedCard(
                  title = "Original Source Feed",
                  subtitle =
                    if (origBitmap != null) "${origBitmap!!.width}×${origBitmap!!.height}" else "Waiting",
                  bitmap = origBitmap,
                  visionResult = null,
                  visualPromptBoxes = visualBoxes,
                  roiDrawEnabled = visualRoiDrawActive,
                  onRoiBoxDrawn = ::onRoiBoxDrawn,
                  modifier = Modifier.weight(1f),
                )
                FeedCard(
                  title = if (metrics.mlModelLoaded) "Degraded + Multi-Task CV" else "Degraded + Optical Flow",
                  subtitle =
                    if (degBitmap != null) {
                      "${degBitmap!!.width}×${degBitmap!!.height} · ${metrics.activeStageLabel}"
                    } else {
                      manualConfig.resolutionPreset.label
                    },
                  bitmap = degBitmap,
                  visionResult = visionResult,
                  selectedTargetId = selectedTargetId,
                  openCvDiagnostics = if (openCvConfig.anyEffectActive) openCvDiagnostics else null,
                  showDepthHeatmap = showDepthHeatmap,
                  showArPlanes = arSpatialEnabled,
                  visualPromptBoxes = visualBoxes,
                  roiDrawEnabled = visualRoiDrawActive,
                  onRoiBoxDrawn = ::onRoiBoxDrawn,
                  onTapNormalized = { nx, ny -> vm.selectLiveTargetAtNormalized(nx, ny) },
                  onPinchScaleLock = { deltaFactor ->
                    val next = (scaleLockMultiplier * deltaFactor).coerceIn(0.55f, 2.0f)
                    scaleLockMultiplier = next
                    vm.setTargetScaleLock(selectedTargetId, next)
                  },
                  modifier = Modifier.weight(1f),
                )
              }
            } else {
              Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FeedCard(
                  title = if (metrics.mlModelLoaded) "Degraded + Multi-Task CV" else "Degraded + Optical Flow",
                  subtitle =
                    if (degBitmap != null) {
                      "${degBitmap!!.width}×${degBitmap!!.height} · ${metrics.activeStageLabel}"
                    } else {
                      manualConfig.resolutionPreset.label
                    },
                  bitmap = degBitmap,
                  visionResult = visionResult,
                  selectedTargetId = selectedTargetId,
                  openCvDiagnostics = if (openCvConfig.anyEffectActive) openCvDiagnostics else null,
                  showDepthHeatmap = showDepthHeatmap,
                  showArPlanes = arSpatialEnabled,
                  visualPromptBoxes = visualBoxes,
                  roiDrawEnabled = visualRoiDrawActive,
                  onRoiBoxDrawn = ::onRoiBoxDrawn,
                  onTapNormalized = { nx, ny -> vm.selectLiveTargetAtNormalized(nx, ny) },
                  onPinchScaleLock = { deltaFactor ->
                    val next = (scaleLockMultiplier * deltaFactor).coerceIn(0.55f, 2.0f)
                    scaleLockMultiplier = next
                    vm.setTargetScaleLock(selectedTargetId, next)
                  },
                  modifier = Modifier.fillMaxWidth(),
                )
                FeedCard(
                  title = "Original Source Feed",
                  subtitle =
                    if (origBitmap != null) "${origBitmap!!.width}×${origBitmap!!.height}" else "Waiting",
                  bitmap = origBitmap,
                  visionResult = null,
                  visualPromptBoxes = visualBoxes,
                  roiDrawEnabled = visualRoiDrawActive,
                  onRoiBoxDrawn = ::onRoiBoxDrawn,
                  modifier = Modifier.fillMaxWidth(),
                )
              }
            }
          }

          LivePreviewLayout.SPLIT_COMPARE -> {
            AutopilotCard(modifier = Modifier.fillMaxWidth()) {
              Text(
                text = "Split Wipe Comparison (Left: Original | Right: Degraded + CV)",
                style = MaterialTheme.typography.labelMedium,
                color = theme.colors.textPrimary,
              )
              Spacer(Modifier.height(8.dp))
              val refBmp = degBitmap ?: origBitmap
              val splitRatio =
                if (refBmp != null && !refBmp.isRecycled && refBmp.height > 0) {
                  (refBmp.width.toFloat() / refBmp.height.toFloat()).coerceIn(0.6f, 2.1f)
                } else {
                  4f / 3f
                }
              Box(
                modifier =
                  Modifier.fillMaxWidth()
                    .aspectRatio(splitRatio)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black),
              ) {
                if (degBitmap != null) {
                  AnnotatedFeedSurface(
                    bitmap = degBitmap!!,
                    visionResult = visionResult,
                    selectedTargetId = selectedTargetId,
                    openCvDiagnostics = if (openCvConfig.anyEffectActive) openCvDiagnostics else null,
                    showDepthHeatmap = showDepthHeatmap,
                    showArPlanes = arSpatialEnabled,
                    visualPromptBoxes = visualBoxes,
                    roiDrawEnabled = visualRoiDrawActive,
                    onRoiBoxDrawn = ::onRoiBoxDrawn,
                    onTapNormalized = { nx, ny -> vm.selectLiveTargetAtNormalized(nx, ny) },
                    onPinchScaleLock = { deltaFactor ->
                      val next = (scaleLockMultiplier * deltaFactor).coerceIn(0.55f, 2.0f)
                      scaleLockMultiplier = next
                      vm.setTargetScaleLock(selectedTargetId, next)
                    },
                    modifier = Modifier.fillMaxSize(),
                  )
                }
                if (origBitmap != null) {
                  Box(
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                  ) {
                    Image(
                      bitmap = origBitmap!!.asImageBitmap(),
                      contentDescription = "Original split preview",
                      contentScale = ContentScale.Fit,
                      modifier =
                        Modifier.fillMaxWidth(splitFraction.coerceIn(0.05f, 0.95f))
                          .fillMaxSize()
                          .align(Alignment.CenterStart),
                    )
                  }
                }
              }
              Spacer(Modifier.height(6.dp))
              Slider(
                value = splitFraction,
                onValueChange = { splitFraction = it },
                valueRange = 0.05f..0.95f,
              )
            }
          }

          LivePreviewLayout.DEGRADED_CV -> {
            FeedCard(
              title = if (metrics.mlModelLoaded) "Degraded + Multi-Task CV" else "Degraded + Optical Flow",
              subtitle = "${metrics.activeStageLabel} · ${metrics.codecStatusLabel}",
              bitmap = degBitmap,
              visionResult = visionResult,
              selectedTargetId = selectedTargetId,
              openCvDiagnostics = if (openCvConfig.anyEffectActive) openCvDiagnostics else null,
              showDepthHeatmap = showDepthHeatmap,
              showArPlanes = arSpatialEnabled,
              visualPromptBoxes = visualBoxes,
              roiDrawEnabled = visualRoiDrawActive,
              onRoiBoxDrawn = ::onRoiBoxDrawn,
              onTapNormalized = { nx, ny -> vm.selectLiveTargetAtNormalized(nx, ny) },
              onPinchScaleLock = { deltaFactor ->
                val next = (scaleLockMultiplier * deltaFactor).coerceIn(0.55f, 2.0f)
                scaleLockMultiplier = next
                vm.setTargetScaleLock(selectedTargetId, next)
              },
              modifier = Modifier.fillMaxWidth(),
            )
          }

          LivePreviewLayout.ORIGINAL_ONLY -> {
            FeedCard(
              title = "Original Phone Camera / Video Feed",
              subtitle = if (origBitmap != null) "${origBitmap!!.width}×${origBitmap!!.height}" else "Waiting",
              bitmap = origBitmap,
              visionResult = null,
              visualPromptBoxes = visualBoxes,
              roiDrawEnabled = visualRoiDrawActive,
              onRoiBoxDrawn = ::onRoiBoxDrawn,
              modifier = Modifier.fillMaxWidth(),
            )
          }
        }
      }
    }

    item {
      val lockedTarget = selectedTargetId?.let { id ->
        visionResult?.trackedTargets?.firstOrNull { it.trackId == id }
      }
      if (selectedTargetId != null) {
        AutopilotCard(modifier = Modifier.fillMaxWidth()) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            val stateDesc =
              when {
                lockedTarget == null -> "Locked #$selectedTargetId (searching)"
                lockedTarget.isOccludedPredicted -> "Locked #${lockedTarget.trackId} ${lockedTarget.label} · Optical Coasting"
                lockedTarget.isReidentified -> "Locked #${lockedTarget.trackId} ${lockedTarget.label} · Re-Identified"
                else -> "Locked #${lockedTarget.trackId} ${lockedTarget.label}"
              }
            val scaleDesc = lockedTarget?.scaleLockRatio?.let { " · ${"%.2f".format(it)}x" }.orEmpty()
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
              Text(
                text = "$stateDesc$scaleDesc",
                style = MaterialTheme.typography.labelMedium,
                color = if (lockedTarget?.isReidentified == true) Color(0xFF00E676) else theme.colors.accent,
              )
              Text(
                text = "Pinch 2 fingers on the feed to adjust framing scale lock, or tap another box.",
                style = MaterialTheme.typography.labelSmall,
                color = theme.colors.textSecondary,
              )
            }
            FilterChip(
              selected = false,
              onClick = {
                vm.setTargetScaleLock(selectedTargetId, null)
                vm.selectLiveTargetAtNormalized(-1f, -1f)
              },
              label = { Text("Unlock", style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("live_clear_target_lock"),
            )
          }
        }
      }
    }

    item {
      OpenVocabQuickPromptDock(
        config = openVocabConfig,
        visualRoiDrawActive = visualRoiDrawActive,
        onToggleVisualRoiDraw = { visualRoiDrawActive = !visualRoiDrawActive },
        onUpdateConfig = { transform -> vm.updateOpenVocabPromptConfig(transform) },
        compactMode = true,
      )
    }

    item {
      AutopilotCard(modifier = Modifier.fillMaxWidth()) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "Pipeline & Detector Status",
            style = MaterialTheme.typography.titleSmall,
            color = theme.colors.textPrimary,
          )
          StatusBadge(
            label = "Drops: ${metrics.droppedFramesCount} · Jitter: ${"%.0f".format(metrics.frameJitterMs)}ms",
            tone = if (metrics.droppedFramesCount > 0L) StatusTone.WARNING else StatusTone.MUTED,
          )
        }
        Spacer(Modifier.height(6.dp))
        Text(
          text =
            when (val a = availability) {
              is DetectorAvailability.Ready ->
                "Model: ${a.modelLabel} (${a.acceleratorLabel}) · Detections: ${metrics.detectionCount} · Avg Conf: ${(metrics.avgConfidence * 100).toInt()}% · LiteRT: ${"%.1f".format(metrics.inferenceMs)} ms · Flow: ${"%.1f".format(metrics.trackingFlowMs)} ms"
              is DetectorAvailability.ModelNotProvisioned ->
                "No .tflite YOLO weights loaded — only C++20 Lucas-Kanade Optical Flow (${"%.1f".format(metrics.trackingFlowMs)} ms) is running; ML inference FPS stays 0.0 until a YOLO .tflite model is imported."
              is DetectorAvailability.Unavailable -> "Detector unavailable: ${a.reason}"
            },
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
        )
        visionResult?.arSpatialResult?.takeIf { it.enabled }?.let { ar ->
          Spacer(Modifier.height(4.dp))
          val near = ar.nearestObstacleMeters?.let { " · Clearance ${"%.1f".format(it)}m" }.orEmpty()
          Text(
            text = "AR Spatial: ${ar.statusLabel}$near",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.accent,
          )
        }
        visionResult?.activeOpenVocabSummary?.takeIf { it.isNotBlank() }?.let { ov ->
          Spacer(Modifier.height(4.dp))
          Text(
            text = "Open-Vocab Prompt: $ov",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.accent,
          )
        }
        if (openCvConfig.anyEffectActive) {
          Spacer(Modifier.height(4.dp))
          Text(
            text = "OpenCV ${openCvDiagnostics.openCvVersion} · ORB=${openCvDiagnostics.keypointCount} · Flow=${openCvDiagnostics.flowVectorsNorm.size} · Edge=${"%.1f".format(openCvDiagnostics.edgeDensityPct)}% · Stab=(${"%.1f".format(openCvDiagnostics.stabDxPx)},${"%.1f".format(openCvDiagnostics.stabDyPx)})px",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.textSecondary,
          )
        }
        if (availability is DetectorAvailability.ModelNotProvisioned) {
          Spacer(Modifier.height(8.dp))
          AutopilotButton(
            text = "Import .tflite Model (YOLO26 / YOLOE / YOLO-WORLD)",
            onClick = { inlineModelPicker.launch(arrayOf("*/*")) },
            icon = Icons.Default.UploadFile,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            modifier = Modifier.fillMaxWidth(),
            tag = "live_import_model_button",
          )
        }
      }
    }
  }
}

@Composable
private fun FeedCard(
  title: String,
  subtitle: String,
  bitmap: Bitmap?,
  visionResult: VisionFrameResult?,
  selectedTargetId: Int? = null,
  openCvDiagnostics: OpenCvFrameDiagnostics? = null,
  showDepthHeatmap: Boolean = false,
  showArPlanes: Boolean = true,
  visualPromptBoxes: List<NormalizedPromptBox> = emptyList(),
  roiDrawEnabled: Boolean = false,
  onRoiBoxDrawn: (NormalizedPromptBox) -> Unit = {},
  onTapNormalized: ((Float, Float) -> Unit)? = null,
  onPinchScaleLock: ((Float) -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val aspect =
    if (bitmap != null && !bitmap.isRecycled && bitmap.height > 0) {
      (bitmap.width.toFloat() / bitmap.height.toFloat()).coerceIn(0.6f, 2.1f)
    } else {
      4f / 3f
    }
  AutopilotCard(modifier = modifier) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = theme.colors.textPrimary,
      )
      Text(
        text = if (roiDrawEnabled) "Drag ROI box on feed" else subtitle,
        style = MaterialTheme.typography.labelSmall,
        color = if (roiDrawEnabled) theme.colors.statusWarning else theme.colors.textSecondary,
      )
    }
    Spacer(Modifier.height(8.dp))
    Box(
      modifier =
        Modifier.fillMaxWidth()
          .aspectRatio(aspect)
          .clip(RoundedCornerShape(8.dp))
          .background(Color.Black),
      contentAlignment = Alignment.Center,
    ) {
      if (bitmap != null && !bitmap.isRecycled) {
        AnnotatedFeedSurface(
          bitmap = bitmap,
          visionResult = visionResult,
          selectedTargetId = selectedTargetId,
          openCvDiagnostics = openCvDiagnostics,
          showDepthHeatmap = showDepthHeatmap,
          showArPlanes = showArPlanes,
          visualPromptBoxes = visualPromptBoxes,
          roiDrawEnabled = roiDrawEnabled,
          onRoiBoxDrawn = onRoiBoxDrawn,
          onTapNormalized = onTapNormalized,
          onPinchScaleLock = onPinchScaleLock,
          modifier = Modifier.fillMaxSize(),
        )
      } else {
        Text(
          text = "Press Start Benchmark to capture live frames or load a video file",
          style = MaterialTheme.typography.bodySmall,
          color = Color.LightGray,
        )
      }
    }
  }
}

private fun computeFitDrawRect(
  viewportWidth: Float,
  viewportHeight: Float,
  frameWidth: Int,
  frameHeight: Int,
): Rect {
  val bw = frameWidth.toFloat().coerceAtLeast(1f)
  val bh = frameHeight.toFloat().coerceAtLeast(1f)
  val scale = minOf(viewportWidth / bw, viewportHeight / bh)
  val drawnW = bw * scale
  val drawnH = bh * scale
  val offX = (viewportWidth - drawnW) / 2f
  val offY = (viewportHeight - drawnH) / 2f
  return Rect(offX, offY, offX + drawnW, offY + drawnH)
}

@Composable
private fun AnnotatedFeedSurface(
  bitmap: Bitmap,
  visionResult: VisionFrameResult?,
  selectedTargetId: Int? = null,
  openCvDiagnostics: OpenCvFrameDiagnostics? = null,
  showDepthHeatmap: Boolean = false,
  showArPlanes: Boolean = true,
  visualPromptBoxes: List<NormalizedPromptBox> = emptyList(),
  roiDrawEnabled: Boolean = false,
  onRoiBoxDrawn: (NormalizedPromptBox) -> Unit = {},
  onTapNormalized: ((Float, Float) -> Unit)? = null,
  onPinchScaleLock: ((Float) -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val imgBitmap = remember(bitmap) { bitmap.asImageBitmap() }
  var surfaceSize by remember { mutableStateOf(IntSize.Zero) }
  var draftRoi by remember { mutableStateOf<NormalizedPromptBox?>(null) }

  fun mapToNorm(pos: Offset): Pair<Float, Float>? {
    if (surfaceSize.width <= 0 || surfaceSize.height <= 0) return null
    val r = computeFitDrawRect(surfaceSize.width.toFloat(), surfaceSize.height.toFloat(), bitmap.width, bitmap.height)
    if (r.width <= 1f || r.height <= 1f) return null
    val nx = ((pos.x - r.left) / r.width).coerceIn(0f, 1f)
    val ny = ((pos.y - r.top) / r.height).coerceIn(0f, 1f)
    return nx to ny
  }

  BoxWithConstraints(
    modifier =
      modifier
        .onSizeChanged { surfaceSize = it }
        .pointerInput(roiDrawEnabled, surfaceSize, bitmap.width, bitmap.height, onTapNormalized, onPinchScaleLock) {
          if (roiDrawEnabled) {
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val (sx, sy) = mapToNorm(down.position) ?: return@awaitEachGesture
              down.consume()
              var ex = sx
              var ey = sy
              draftRoi = NormalizedPromptBox(sx, sy, (sx + 0.02f).coerceAtMost(1f), (sy + 0.02f).coerceAtMost(1f))
              while (true) {
                val ev = awaitPointerEvent()
                val ch = ev.changes.firstOrNull { it.id == down.id }
                if (ch == null || !ch.pressed) {
                  ch?.consume()
                  break
                }
                mapToNorm(ch.position)?.let { (nx, ny) ->
                  ex = nx
                  ey = ny
                  draftRoi = NormalizedPromptBox(minOf(sx, ex), minOf(sy, ey), maxOf(sx, ex), maxOf(sy, ey))
                }
                ch.consume()
              }
              val finished = NormalizedPromptBox(minOf(sx, ex), minOf(sy, ey), maxOf(sx, ex), maxOf(sy, ey))
              draftRoi = null
              if ((finished.right - finished.left) >= 0.04f && (finished.bottom - finished.top) >= 0.04f) {
                onRoiBoxDrawn(finished)
              }
            }
          } else if (onTapNormalized != null || onPinchScaleLock != null) {
            val touchSlop = viewConfiguration.touchSlop
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val startPos = down.position
              var movedTooFar = false
              var pinched = false
              var lastUpPos = startPos
              while (true) {
                val ev = awaitPointerEvent()
                val pressed = ev.changes.filter { it.pressed }
                if (pressed.size >= 2 && onPinchScaleLock != null) {
                  pinched = true
                  val curSpan = (pressed[0].position - pressed[1].position).getDistance()
                  val prevSpan = (pressed[0].previousPosition - pressed[1].previousPosition).getDistance()
                  if (curSpan > 8f && prevSpan > 8f) {
                    val deltaRatio = (curSpan / prevSpan).coerceIn(0.82f, 1.22f)
                    onPinchScaleLock(deltaRatio)
                  }
                  pressed.forEach { it.consume() }
                } else if (pressed.size == 1) {
                  val ch = pressed.first()
                  if ((ch.position - startPos).getDistance() > touchSlop) {
                    movedTooFar = true
                  }
                  lastUpPos = ch.position
                }
                if (pressed.isEmpty()) {
                  ev.changes.firstOrNull()?.let { lastUpPos = it.position }
                  break
                }
              }
              if (!pinched && !movedTooFar) {
                mapToNorm(lastUpPos)?.let { (nx, ny) -> onTapNormalized?.invoke(nx, ny) }
              }
            }
          }
        },
  ) {
    val drawRect =
      computeFitDrawRect(
        viewportWidth = constraints.maxWidth.toFloat(),
        viewportHeight = constraints.maxHeight.toFloat(),
        frameWidth = bitmap.width,
        frameHeight = bitmap.height,
      )

    Image(
      bitmap = imgBitmap,
      contentDescription = "Benchmark video frame",
      contentScale = ContentScale.Fit,
      modifier = Modifier.fillMaxSize(),
    )

    if (openCvDiagnostics != null) {
      Canvas(modifier = Modifier.fillMaxSize()) {
        for (kp in openCvDiagnostics.keypointsNorm) {
          drawCircle(
            color = Color(0xFFFFD54F),
            radius = 3f,
            center = Offset(drawRect.left + kp.x * drawRect.width, drawRect.top + kp.y * drawRect.height),
          )
        }
        for (fv in openCvDiagnostics.flowVectorsNorm) {
          val sx = drawRect.left + fv.x * drawRect.width
          val sy = drawRect.top + fv.y * drawRect.height
          drawLine(
            color = Color(0xFFFF9100),
            start = Offset(sx, sy),
            end = Offset(sx + fv.dx * drawRect.width * 3.5f, sy + fv.dy * drawRect.height * 3.5f),
            strokeWidth = 2f,
          )
        }
      }
    }

    VisionMultiTaskCanvasOverlay(
      visionResult = visionResult,
      drawRect = drawRect,
      selectedTargetId = selectedTargetId,
      showDepthHeatmap = showDepthHeatmap,
      showArPlanes = showArPlanes,
      visualPromptBoxes = visualPromptBoxes,
      draftRoiNormalized = draftRoi,
      accentColor = theme.colors.accent,
      showFloatingBadges = true,
      modifier = Modifier.fillMaxSize(),
    )
  }
}

