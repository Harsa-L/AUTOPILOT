package com.example.ui.components

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CropFree
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.autopilot.designsystem.AutopilotButton
import com.autopilot.designsystem.AutopilotButtonTone
import com.autopilot.designsystem.AutopilotCard
import com.autopilot.designsystem.LocalResolvedTheme
import com.autopilot.designsystem.StatusBadge
import com.autopilot.designsystem.StatusTone
import com.autopilot.vision.ArPlaneKind
import com.autopilot.vision.DelegateBenchmarkRecord
import com.autopilot.vision.DepthMap
import com.autopilot.vision.DetectorAvailability
import com.autopilot.vision.HardwareDelegatePolicy
import com.autopilot.vision.MultiModelBlendConfig
import com.autopilot.vision.MultiModelBlendMode
import com.autopilot.vision.MultiModelSlotStatus
import com.autopilot.vision.NormalizedPromptBox
import com.autopilot.vision.OpenVocabPresets
import com.autopilot.vision.OpenVocabPromptConfig
import com.autopilot.vision.OpenVocabPromptMode
import com.autopilot.vision.PoseSkeletonEdges
import com.autopilot.vision.TrackedTarget
import com.autopilot.vision.VisionFrameResult
import com.autopilot.vision.VisionModelSpec
import com.autopilot.vision.VisionTaskType
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val SemanticClassPalette = listOf(
  Color(0x00000000),
  Color(0xFF00E5FF),
  Color(0xFF69F0AE),
  Color(0xFFFFD54F),
  Color(0xFFFF7043),
  Color(0xFFAB47BC),
  Color(0xFF42A5F5),
  Color(0xFFEC407A),
  Color(0xFFAEEA00),
)

@Composable
fun VisionMultiTaskCanvasOverlay(
  visionResult: VisionFrameResult?,
  drawRect: Rect,
  selectedTargetId: Int? = null,
  activeTaskLabelForId: ((Int) -> String?)? = null,
  showDepthHeatmap: Boolean = false,
  showArPlanes: Boolean = true,
  visualPromptBoxes: List<NormalizedPromptBox> = emptyList(),
  draftRoiNormalized: NormalizedPromptBox? = null,
  accentColor: Color = Color(0xFF00E5FF),
  showFloatingBadges: Boolean = true,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  val labelPaint = remember {
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = android.graphics.Color.WHITE
      textSize = 23f
      typeface = Typeface.MONOSPACE
    }
  }
  val labelBgPaint = remember {
    Paint().apply {
      color = android.graphics.Color.argb(180, 8, 12, 22)
      style = Paint.Style.FILL
    }
  }
  val roiDash = remember { PathEffect.dashPathEffect(floatArrayOf(14f, 8f), 0f) }
  val coastDash = remember { PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f) }

  Box(modifier = modifier) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      if (drawRect.width <= 1f || drawRect.height <= 1f) return@Canvas

      // 1. Optional Monocular / AR Depth Heatmap
      val activeDepth: DepthMap? =
        if (showDepthHeatmap) {
          visionResult?.depthMap ?: visionResult?.arSpatialResult?.depthMap
        } else null
      activeDepth?.let { depth ->
        drawDepthHeatmap(depth, drawRect)
      }

      // 2. Semantic Segmentation Grid Overlay
      visionResult?.semanticSegGrid?.let { grid ->
        if (grid.width > 0 && grid.height > 0 && grid.classIds.size >= grid.width * grid.height) {
          val cellW = drawRect.width / grid.width
          val cellH = drawRect.height / grid.height
          for (gy in 0 until grid.height) {
            for (gx in 0 until grid.width) {
              val clsId = grid.classIds[gy * grid.width + gx]
              if (clsId <= 0) continue
              val col = SemanticClassPalette[clsId % SemanticClassPalette.size]
              drawRect(
                color = col.copy(alpha = 0.28f),
                topLeft = Offset(drawRect.left + gx * cellW, drawRect.top + gy * cellH),
                size = Size(cellW + 0.5f, cellH + 0.5f),
              )
            }
          }
        }
      }

      // 3. AR Surface / Plane Recognition Overlay (Floor & Obstacles)
      val arSpatial = visionResult?.arSpatialResult
      if (showArPlanes && arSpatial != null && arSpatial.enabled) {
        arSpatial.planes.forEach { plane ->
          if (plane.polygonNorm.size >= 3) {
            val planeColor =
              when (plane.kind) {
                ArPlaneKind.FLOOR_HORIZONTAL -> Color(0xFF00E676)
                ArPlaneKind.WALL_VERTICAL -> Color(0xFFFFAB40)
                ArPlaneKind.CEILING_DOWNWARD -> Color(0xFF40C4FF)
              }
            val poly =
              Path().apply {
                plane.polygonNorm.forEachIndexed { idx, (nx, ny) ->
                  val px = drawRect.left + nx * drawRect.width
                  val py = drawRect.top + ny * drawRect.height
                  if (idx == 0) moveTo(px, py) else lineTo(px, py)
                }
                close()
              }
            drawPath(poly, color = planeColor.copy(alpha = 0.14f))
            drawPath(
              poly,
              color = planeColor.copy(alpha = 0.65f),
              style = Stroke(width = 2f, pathEffect = roiDash),
            )
            val cx = drawRect.left + plane.centerXNorm * drawRect.width
            val cy = drawRect.top + plane.centerYNorm * drawRect.height
            val planeTag =
              buildString {
                append(
                  when (plane.kind) {
                    ArPlaneKind.FLOOR_HORIZONTAL -> "FLOOR"
                    ArPlaneKind.WALL_VERTICAL -> "OBSTACLE"
                    ArPlaneKind.CEILING_DOWNWARD -> "CEIL"
                  }
                )
                plane.distanceMeters?.let { append(" ${"%.1f".format(it)}m") }
              }
            drawContext.canvas.nativeCanvas.drawText(planeTag, cx - 36f, cy, labelPaint)
          }
        }
      }

      // 4. Visual Prompt ROI Boxes (Active & Interactive Drag Draft)
      visualPromptBoxes.forEachIndexed { idx, box ->
        drawRoiPromptBox(
          box = box,
          drawRect = drawRect,
          color = Color(0xFFFFD54F),
          dash = roiDash,
          label = "ROI #${idx + 1}",
          labelPaint = labelPaint,
        )
      }
      draftRoiNormalized?.let { draft ->
        drawRoiPromptBox(
          box = draft,
          drawRect = drawRect,
          color = Color(0xFF69F0AE),
          dash = roiDash,
          label = "Selecting ROI",
          labelPaint = labelPaint,
        )
      }

      // 5. Optical Flow Vectors
      visionResult?.flowVectors?.forEach { fv ->
        if (fv.confidence >= 0.12f) {
          val sx = drawRect.left + fv.normX * drawRect.width
          val sy = drawRect.top + fv.normY * drawRect.height
          drawLine(
            color = Color(0xFF69F0AE).copy(alpha = 0.72f),
            start = Offset(sx, sy),
            end = Offset(sx + fv.dxNorm * drawRect.width * 2.2f, sy + fv.dyNorm * drawRect.height * 2.2f),
            strokeWidth = 1.8f,
          )
        }
      }

      // 6. Multi-Task Tracked Targets (Detection / OBB / Pose / Instance Seg)
      visionResult?.trackedTargets?.forEach { target ->
        val isSelected = target.trackId == selectedTargetId
        val boxColor = if (isSelected) Color(0xFFFFD54F) else accentColor
        drawTrackedTargetOverlay(
          target = target,
          drawRect = drawRect,
          boxColor = boxColor,
          isSelected = isSelected,
          activeTaskTitle = activeTaskLabelForId?.invoke(target.trackId),
          coastDash = coastDash,
          labelPaint = labelPaint,
          labelBgPaint = labelBgPaint,
        )
      }
    }

    if (showFloatingBadges && visionResult != null) {
      Column(
        modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        visionResult.classifications.firstOrNull()?.let { topCls ->
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = Color(0xB8080D18),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.55f)),
          ) {
            Text(
              text = "Scene: ${topCls.label} ${(topCls.confidence * 100).toInt()}%",
              style = MaterialTheme.typography.labelSmall,
              color = Color.White,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
        val semLabels = visionResult.semanticSegGrid?.topLabels
        if (!semLabels.isNullOrEmpty()) {
          Surface(
            shape = RoundedCornerShape(8.dp),
            color = Color(0xB8080D18),
          ) {
            Text(
              text = "SemSeg: ${semLabels.values.take(3).joinToString(" · ")}",
              style = MaterialTheme.typography.labelSmall,
              color = theme.colors.accent,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            )
          }
        }
      }
    }
  }
}

private fun DrawScope.drawDepthHeatmap(depth: DepthMap, drawRect: Rect) {
  if (depth.width <= 0 || depth.height <= 0 || depth.normalizedInverseDepth.isEmpty()) return
  val cw = drawRect.width / depth.width
  val ch = drawRect.height / depth.height
  for (y in 0 until depth.height) {
    for (x in 0 until depth.width) {
      val inv = depth.normalizedInverseDepth[y * depth.width + x].coerceIn(0f, 1f)
      // Near = warm amber/red, Mid = green/cyan, Far = deep blue
      val color =
        when {
          inv > 0.66f -> Color(1f, (1f - inv) * 2.2f, 0.15f, 0.28f)
          inv > 0.33f -> Color((0.66f - inv) * 2.5f, 0.85f, 0.55f, 0.22f)
          else -> Color(0.12f, 0.35f + inv, 0.95f, 0.18f)
        }
      drawRect(
        color = color,
        topLeft = Offset(drawRect.left + x * cw, drawRect.top + y * ch),
        size = Size(cw + 0.5f, ch + 0.5f),
      )
    }
  }
}

private fun DrawScope.drawRoiPromptBox(
  box: NormalizedPromptBox,
  drawRect: Rect,
  color: Color,
  dash: PathEffect,
  label: String,
  labelPaint: Paint,
) {
  val l = drawRect.left + box.left * drawRect.width
  val t = drawRect.top + box.top * drawRect.height
  val w = ((box.right - box.left) * drawRect.width).coerceAtLeast(6f)
  val h = ((box.bottom - box.top) * drawRect.height).coerceAtLeast(6f)
  drawRect(
    color = color.copy(alpha = 0.12f),
    topLeft = Offset(l, t),
    size = Size(w, h),
  )
  drawRect(
    color = color,
    topLeft = Offset(l, t),
    size = Size(w, h),
    style = Stroke(width = 3f, pathEffect = dash),
  )
  drawContext.canvas.nativeCanvas.drawText(label, l + 6f, (t - 6f).coerceAtLeast(20f), labelPaint)
}

private fun DrawScope.drawTrackedTargetOverlay(
  target: TrackedTarget,
  drawRect: Rect,
  boxColor: Color,
  isSelected: Boolean,
  activeTaskTitle: String?,
  coastDash: PathEffect,
  labelPaint: Paint,
  labelBgPaint: Paint,
) {
  val l = drawRect.left + target.boxNormalized.left * drawRect.width
  val t = drawRect.top + target.boxNormalized.top * drawRect.height
  val w = ((target.boxNormalized.right - target.boxNormalized.left) * drawRect.width).coerceAtLeast(4f)
  val h = ((target.boxNormalized.bottom - target.boxNormalized.top) * drawRect.height).coerceAtLeast(4f)

  val effectiveBoxColor =
    when {
      target.isOccludedPredicted -> Color(0xFFFFAB40).copy(alpha = 0.78f)
      target.isReidentified -> Color(0xFF00E676)
      else -> boxColor
    }
  val boxStrokeStyle =
    if (target.isOccludedPredicted) {
      Stroke(width = if (isSelected) 3.6f else 2.2f, pathEffect = coastDash)
    } else {
      Stroke(width = if (isSelected) 4f else 2.2f)
    }

  // Instance Segmentation Alpha Mask
  target.segmentationMask?.let { mask ->
    if (mask.width > 0 && mask.height > 0 && mask.alphaMask.size >= mask.width * mask.height) {
      val cellW = w / mask.width
      val cellH = h / mask.height
      for (my in 0 until mask.height) {
        for (mx in 0 until mask.width) {
          val alpha = (mask.alphaMask[my * mask.width + mx].toInt() and 0xFF) / 255f
          if (alpha > 0.16f) {
            drawRect(
              color = effectiveBoxColor.copy(alpha = (alpha * 0.38f).coerceIn(0.05f, 0.44f)),
              topLeft = Offset(l + mx * cellW, t + my * cellH),
              size = Size(cellW + 0.5f, cellH + 0.5f),
            )
          }
        }
      }
    }
  }

  // Oriented Bounding Box (OBB) or standard axis-aligned box
  val obbDeg = target.obbAngleDeg
  if (obbDeg != null) {
    val cx = l + w * 0.5f
    val cy = t + h * 0.5f
    val hw = w * 0.5f
    val hh = h * 0.5f
    val rad = obbDeg * PI.toFloat() / 180f
    val c = cos(rad)
    val s = sin(rad)
    fun rot(dx: Float, dy: Float) = Offset(cx + dx * c - dy * s, cy + dx * s + dy * c)
    val p1 = rot(-hw, -hh)
    val p2 = rot(hw, -hh)
    val p3 = rot(hw, hh)
    val p4 = rot(-hw, hh)
    val obbPath = Path().apply {
      moveTo(p1.x, p1.y)
      lineTo(p2.x, p2.y)
      lineTo(p3.x, p3.y)
      lineTo(p4.x, p4.y)
      close()
    }
    drawPath(obbPath, color = effectiveBoxColor, style = boxStrokeStyle)
  } else {
    drawRect(
      color = effectiveBoxColor,
      topLeft = Offset(l, t),
      size = Size(w, h),
      style = boxStrokeStyle,
    )
  }

  // Scale-lock outer confirmation framing brackets
  val scaleLock = target.scaleLockRatio
  if (scaleLock != null || target.isReidentified) {
    val pad = (8f * (scaleLock ?: 1f)).coerceIn(5f, 16f)
    val bl = (minOf(w, h) * 0.24f).coerceIn(10f, 24f)
    val bracketColor = if (target.isReidentified) Color(0xFF00E676) else Color(0xFFFFD54F)
    val fl = l - pad
    val ft = t - pad
    val fr = l + w + pad
    val fb = t + h + pad
    drawLine(bracketColor, Offset(fl, ft), Offset(fl + bl, ft), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fl, ft), Offset(fl, ft + bl), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fr, ft), Offset(fr - bl, ft), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fr, ft), Offset(fr, ft + bl), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fl, fb), Offset(fl + bl, fb), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fl, fb), Offset(fl, fb - bl), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fr, fb), Offset(fr - bl, fb), strokeWidth = 3f)
    drawLine(bracketColor, Offset(fr, fb), Offset(fr, fb - bl), strokeWidth = 3f)
  }

  // 17-Point COCO Pose Skeleton
  if (target.poseKeypoints.isNotEmpty()) {
    val kps = target.poseKeypoints
    PoseSkeletonEdges.COCO_17.forEach { (a, b) ->
      if (a < kps.size && b < kps.size && kps[a].confidence >= 0.25f && kps[b].confidence >= 0.25f) {
        drawLine(
          color = Color(0xFF69F0AE),
          start = Offset(drawRect.left + kps[a].x * drawRect.width, drawRect.top + kps[a].y * drawRect.height),
          end = Offset(drawRect.left + kps[b].x * drawRect.width, drawRect.top + kps[b].y * drawRect.height),
          strokeWidth = 2.4f,
        )
      }
    }
    kps.forEach { kp ->
      if (kp.confidence >= 0.25f) {
        drawCircle(
          color = Color(0xFFFFD54F),
          radius = 3.5f,
          center = Offset(drawRect.left + kp.x * drawRect.width, drawRect.top + kp.y * drawRect.height),
        )
      }
    }
  }

  val distSuffix = target.estimatedDistanceMeters?.let { " ${"%.1f".format(it)}m" }.orEmpty()
  val obbSuffix = obbDeg?.let { " ${it.toInt()}°" }.orEmpty()
  val reIdSuffix =
    when {
      target.isOccludedPredicted -> " · COAST"
      target.isReidentified -> " · RE-ID"
      else -> ""
    }
  val lockSuffix = scaleLock?.let { " · ${"%.2f".format(it)}x" }.orEmpty()
  val taskSuffix = activeTaskTitle?.let { " · $it" }.orEmpty()
  val caption = "#${target.trackId} ${target.label} ${(target.confidence * 100).toInt()}%$distSuffix$obbSuffix$reIdSuffix$lockSuffix$taskSuffix"
  val tw = labelPaint.measureText(caption)
  val textTop = (t - 26f).coerceAtLeast(drawRect.top)
  drawContext.canvas.nativeCanvas.drawRect(
    l,
    textTop,
    (l + tw + 10f).coerceAtMost(size.width),
    textTop + 24f,
    labelBgPaint,
  )
  drawContext.canvas.nativeCanvas.drawText(caption, l + 5f, textTop + 18f, labelPaint)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenVocabQuickPromptDock(
  config: OpenVocabPromptConfig?,
  visualRoiDrawActive: Boolean,
  onToggleVisualRoiDraw: () -> Unit,
  onUpdateConfig: ((OpenVocabPromptConfig) -> OpenVocabPromptConfig) -> Unit,
  modifier: Modifier = Modifier,
  compactMode: Boolean = true,
) {
  val theme = LocalResolvedTheme.current
  var draftText by remember { mutableStateOf("") }

  AutopilotCard(modifier = modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text(
          text = "YOLOE & YOLO-WORLD Prompts",
          style = MaterialTheme.typography.titleSmall,
          color = theme.colors.textPrimary,
        )
        Text(
          text =
            when (config?.promptMode) {
              OpenVocabPromptMode.PROMPT_FREE -> "Zero-prompt open-vocabulary vocabulary active"
              OpenVocabPromptMode.VISUAL_ROI ->
                "Drag a box on the live feed/video to lock a visual exemplar (${config.visualPromptBoxes.size} ROI)"
              else -> "${config?.classes?.size ?: 0} active text classes (${config?.activePresetName ?: "Default"})"
            },
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
      }
      StatusBadge(
        label = config?.promptMode?.label ?: "Text",
        tone =
          when (config?.promptMode) {
            OpenVocabPromptMode.VISUAL_ROI -> StatusTone.WARNING
            OpenVocabPromptMode.PROMPT_FREE -> StatusTone.NOMINAL
            else -> StatusTone.INFO
          },
      )
    }

    if (config == null) {
      Spacer(Modifier.height(6.dp))
      Text(
        text = "Load any YOLO, YOLOE, or YOLO-WORLD .tflite model to configure prompt-free, text, or live visual ROI prompts.",
        style = MaterialTheme.typography.bodySmall,
        color = theme.colors.textSecondary,
      )
      return@AutopilotCard
    }

    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      OpenVocabPromptMode.entries.forEach { mode ->
        val selected = config.promptMode == mode
        FilterChip(
          selected = selected,
          onClick = { onUpdateConfig { it.copy(promptMode = mode) } },
          label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
          leadingIcon =
            if (selected) {
              { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp)) }
            } else null,
          modifier = Modifier.testTag("prompt_mode_${mode.name.lowercase()}"),
        )
      }
    }

    when (config.promptMode) {
      OpenVocabPromptMode.TEXT -> {
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          OpenVocabPresets.ALL.forEach { (presetName, presetList) ->
            FilterChip(
              selected = config.activePresetName == presetName,
              onClick = {
                onUpdateConfig { it.copy(classes = presetList, activePresetName = presetName) }
              },
              label = { Text(presetName, style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("quick_preset_${presetName.replace(" ", "_").lowercase()}"),
            )
          }
        }
        Spacer(Modifier.height(6.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          OutlinedTextField(
            value = draftText,
            onValueChange = { draftText = it },
            label = { Text("Target prompt (e.g. red car)") },
            singleLine = true,
            modifier = Modifier.weight(1f).testTag("quick_prompt_input"),
          )
          AutopilotButton(
            text = "Add",
            onClick = {
              val clean = draftText.trim()
              if (clean.isNotEmpty()) {
                onUpdateConfig {
                  it.copy(classes = (it.classes + clean).distinct(), activePresetName = "Custom")
                }
                draftText = ""
              }
            },
            icon = Icons.Default.Add,
            compact = true,
            tag = "quick_prompt_add_button",
          )
        }
        if (config.classes.isNotEmpty()) {
          Spacer(Modifier.height(6.dp))
          FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            config.classes.take(if (compactMode) 10 else 18).forEach { cls ->
              InputChip(
                selected = true,
                onClick = {
                  onUpdateConfig {
                    it.copy(classes = it.classes.filterNot { item -> item == cls }, activePresetName = "Custom")
                  }
                },
                label = { Text(cls, style = MaterialTheme.typography.labelSmall) },
                trailingIcon = {
                  Icon(Icons.Default.Close, contentDescription = "Remove $cls", modifier = Modifier.size(13.dp))
                },
              )
            }
          }
        }
      }

      OpenVocabPromptMode.VISUAL_ROI -> {
        Spacer(Modifier.height(8.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          AutopilotButton(
            text = if (visualRoiDrawActive) "Drawing ROI on Feed..." else "Select ROI on Feed",
            onClick = onToggleVisualRoiDraw,
            icon = Icons.Default.CropFree,
            tone = if (visualRoiDrawActive) AutopilotButtonTone.WARNING else AutopilotButtonTone.PRIMARY,
            compact = true,
            modifier = Modifier.weight(1f),
            tag = "quick_roi_draw_toggle",
          )
          AutopilotButton(
            text = "Clear (${config.visualPromptBoxes.size})",
            onClick = { onUpdateConfig { it.copy(visualPromptBoxes = emptyList()) } },
            icon = Icons.Default.DeleteSweep,
            tone = AutopilotButtonTone.SECONDARY,
            compact = true,
            enabled = config.visualPromptBoxes.isNotEmpty(),
            tag = "quick_roi_clear_button",
          )
        }
      }

      OpenVocabPromptMode.PROMPT_FREE -> {
        Spacer(Modifier.height(6.dp))
        Text(
          text = "Running prompt-free recognition using embedded model vocabulary and COCO-80 fallback labels.",
          style = MaterialTheme.typography.bodySmall,
          color = theme.colors.textSecondary,
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultiModelBlendCard(
  models: List<VisionModelSpec>,
  selectedModel: VisionModelSpec?,
  blendConfig: MultiModelBlendConfig,
  slotStatuses: List<MultiModelSlotStatus>,
  onRefreshModels: () -> Unit,
  onSelectPrimary: (VisionModelSpec) -> Unit,
  onToggleAuxiliary: (VisionModelSpec, Boolean) -> Unit,
  onSelectBlendMode: (MultiModelBlendMode) -> Unit,
  onAuxWeightChange: (String, Float) -> Unit,
  onUpdateEnabledTasks: (Set<VisionTaskType>) -> Unit,
  delegateBenchmarks: Map<String, DelegateBenchmarkRecord> = emptyMap(),
  isBenchmarkingDelegates: Boolean = false,
  onBenchmarkDelegates: (() -> Unit)? = null,
  onSelectSlotDelegatePolicy: ((modelId: String, isPrimary: Boolean, policy: HardwareDelegatePolicy) -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val theme = LocalResolvedTheme.current
  AutopilotCard(modifier = modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Default.Layers, contentDescription = null, tint = theme.colors.accent, modifier = Modifier.size(18.dp))
        Column {
          Text(
            text = "Multi-Model & Multi-Task Pipeline",
            style = MaterialTheme.typography.titleSmall,
            color = theme.colors.textPrimary,
          )
          Text(
            text = "Primary + up to 2 auxiliary models (${slotStatuses.size} active · ${"%.0f".format(blendConfig.frameBudgetMs)}ms budget)",
            style = MaterialTheme.typography.labelSmall,
            color = theme.colors.textSecondary,
          )
        }
      }
      IconButton(
        onClick = onRefreshModels,
        modifier = Modifier.minimumInteractiveComponentSize().testTag("refresh_models_button"),
      ) {
        Icon(Icons.Default.Refresh, contentDescription = "Refresh model registry", tint = theme.colors.textPrimary)
      }
    }

    Spacer(Modifier.height(8.dp))
    if (models.isEmpty()) {
      Text(
        text = "No .tflite models loaded yet. Import any YOLO, YOLOE, YOLO-WORLD, Pose, OBB, Seg, or Depth model.",
        style = MaterialTheme.typography.bodySmall,
        color = theme.colors.textSecondary,
      )
    } else {
      Text(
        text = "Primary Model",
        style = MaterialTheme.typography.labelSmall,
        color = theme.colors.textSecondary,
      )
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        models.forEach { spec ->
          val tasksStr = spec.supportedTasks.joinToString("/") { it.shortLabel }
          FilterChip(
            selected = selectedModel?.id == spec.id,
            onClick = { onSelectPrimary(spec) },
            label = { Text("${spec.displayName} ($tasksStr)", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("blend_primary_${spec.id}"),
          )
        }
      }

      if (models.size >= 2) {
        Spacer(Modifier.height(8.dp))
        Text(
          text = "Auxiliary Concurrent Models (Max 2)",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          models.filter { it.id != selectedModel?.id }.forEach { spec ->
            val auxEnabled = blendConfig.auxiliarySlots.any { it.modelId == spec.id && it.enabled }
            FilterChip(
              selected = auxEnabled,
              onClick = { onToggleAuxiliary(spec, !auxEnabled) },
              label = { Text("+ ${spec.displayName}", style = MaterialTheme.typography.labelSmall) },
              leadingIcon =
                if (auxEnabled) {
                  { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(14.dp)) }
                } else null,
              modifier = Modifier.testTag("blend_aux_${spec.id}"),
            )
          }
        }
      }

      if (blendConfig.auxiliarySlots.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        Text(
          text = "Blending Strategy",
          style = MaterialTheme.typography.labelSmall,
          color = theme.colors.textSecondary,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          MultiModelBlendMode.entries.forEach { mode ->
            FilterChip(
              selected = blendConfig.blendMode == mode,
              onClick = { onSelectBlendMode(mode) },
              label = { Text(mode.displayLabel, style = MaterialTheme.typography.labelSmall) },
              modifier = Modifier.testTag("blend_mode_${mode.name.lowercase()}"),
            )
          }
        }
        blendConfig.auxiliarySlots.forEach { slot ->
          val label = models.firstOrNull { it.id == slot.modelId }?.displayName ?: slot.modelId
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text("$label Weight", style = MaterialTheme.typography.labelSmall, color = theme.colors.textSecondary)
            Text("${"%.2f".format(slot.weight)}x", style = MaterialTheme.typography.labelSmall, color = theme.colors.textPrimary)
          }
          Slider(
            value = slot.weight,
            onValueChange = { onAuxWeightChange(slot.modelId, it) },
            valueRange = 0.25f..1.75f,
          )
        }
      }

      if (onBenchmarkDelegates != null) {
        Spacer(Modifier.height(6.dp))
        AutopilotButton(
          text = if (isBenchmarkingDelegates) "Benchmarking NPU / GPU / CPU..." else "Benchmark NPU / GPU / CPU Delegates",
          onClick = onBenchmarkDelegates,
          enabled = !isBenchmarkingDelegates,
          tone = AutopilotButtonTone.SECONDARY,
          compact = true,
          modifier = Modifier.fillMaxWidth(),
          tag = "benchmark_delegates_button",
        )
      }
    }

    if (slotStatuses.isNotEmpty()) {
      Spacer(Modifier.height(6.dp))
      HorizontalDivider(color = theme.colors.borderSubtle)
      Spacer(Modifier.height(6.dp))
      slotStatuses.forEach { st ->
        val delegateTag = st.activeDelegate.ifBlank { st.delegatePolicy.shortLabel }
        val stateTxt =
          when (st.availability) {
            is DetectorAvailability.Ready -> {
              val ms = st.inferenceMs.takeIf { it > 0f } ?: st.benchmarkedLatencyMs ?: 0f
              val msPart = if (ms > 0f) "${"%.1f".format(ms)}ms" else "Ready"
              val budgetTag = if (!st.withinFrameBudget) " · OVER BUDGET" else ""
              "$delegateTag · $msPart$budgetTag"
            }
            is DetectorAvailability.ModelNotProvisioned -> "Unloaded"
            is DetectorAvailability.Unavailable -> "Error"
          }
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Slot ${st.slotIndex + 1}: ${st.displayName} [${st.tasks.joinToString(",") { it.shortLabel }}]",
              style = MaterialTheme.typography.labelSmall,
              color = theme.colors.textPrimary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            Text(
              text = stateTxt,
              style = MaterialTheme.typography.labelSmall,
              fontWeight = FontWeight.Medium,
              color =
                when {
                  st.availability !is DetectorAvailability.Ready -> theme.colors.statusWarning
                  !st.withinFrameBudget -> theme.colors.statusWarning
                  else -> theme.colors.accent
                },
            )
          }
          val rec = delegateBenchmarks[st.modelId]
          if (rec != null) {
            val npuStr = rec.npuMs?.let { "${"%.1f".format(it)}ms" } ?: "--"
            val gpuStr = rec.gpuMs?.let { "${"%.1f".format(it)}ms" } ?: "--"
            val cpuStr = rec.cpuMs?.let { "${"%.1f".format(it)}ms" } ?: "--"
            Text(
              text = "Probe: NPU $npuStr · GPU $gpuStr · CPU $cpuStr (Auto -> ${rec.selectedDelegate})",
              style = MaterialTheme.typography.labelSmall,
              color = theme.colors.textSecondary,
            )
          }
          if (onSelectSlotDelegatePolicy != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              HardwareDelegatePolicy.entries.forEach { pol ->
                FilterChip(
                  selected = st.delegatePolicy == pol,
                  onClick = { onSelectSlotDelegatePolicy(st.modelId, st.slotIndex == 0, pol) },
                  label = { Text(pol.shortLabel, style = MaterialTheme.typography.labelSmall) },
                  modifier = Modifier.testTag("slot_delegate_${st.slotIndex}_${pol.name.lowercase()}"),
                )
              }
            }
          }
        }
      }
    }

    Spacer(Modifier.height(8.dp))
    Text(
      text = "Active CV Tasks",
      style = MaterialTheme.typography.labelSmall,
      color = theme.colors.textSecondary,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      VisionTaskType.entries.forEach { task ->
        val active = task in blendConfig.enabledTasks
        FilterChip(
          selected = active,
          onClick = {
            val next = if (active) blendConfig.enabledTasks - task else blendConfig.enabledTasks + task
            onUpdateEnabledTasks(if (next.isEmpty()) setOf(VisionTaskType.DETECTION) else next)
          },
          label = { Text(task.shortLabel, style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("cv_task_chip_${task.name.lowercase()}"),
        )
      }
    }
  }
}
