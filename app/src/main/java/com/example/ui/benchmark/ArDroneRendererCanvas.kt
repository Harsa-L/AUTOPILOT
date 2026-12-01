package com.example.ui.benchmark

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import com.autopilot.vision.ArPlaneKind
import com.autopilot.vision.NormalizedPromptBox
import com.autopilot.vision.PoseSkeletonEdges
import com.autopilot.vision.VisionFrameResult
import com.autopilot.visionbenchmark.ArCockpitUiState
import com.autopilot.visionbenchmark.ArFlipDirection
import com.autopilot.visionbenchmark.ArMvFilterPreset
import com.autopilot.visionbenchmark.ArSimFlightState
import com.example.ui.components.VisionMultiTaskCanvasOverlay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

fun computeArCropDrawRect(
  viewportWidth: Float,
  viewportHeight: Float,
  frameWidth: Int,
  frameHeight: Int,
): Rect {
  if (viewportWidth <= 0f || viewportHeight <= 0f) return Rect.Zero
  if (frameWidth <= 0 || frameHeight <= 0) {
    return Rect(0f, 0f, viewportWidth, viewportHeight)
  }
  val viewAspect = viewportWidth / viewportHeight
  val frameAspect = frameWidth.toFloat() / frameHeight.toFloat()
  val renderedW: Float
  val renderedH: Float
  val offsetX: Float
  val offsetY: Float
  if (frameAspect > viewAspect) {
    renderedH = viewportHeight
    renderedW = renderedH * frameAspect
    offsetX = (viewportWidth - renderedW) / 2f
    offsetY = 0f
  } else {
    renderedW = viewportWidth
    renderedH = renderedW / frameAspect
    offsetX = 0f
    offsetY = (viewportHeight - renderedH) / 2f
  }
  return Rect(offsetX, offsetY, offsetX + renderedW, offsetY + renderedH)
}

fun mapArTapToCropNormalizedFrame(
  tap: Offset,
  viewportWidth: Float,
  viewportHeight: Float,
  frameWidth: Int,
  frameHeight: Int,
): Offset {
  val rect = computeArCropDrawRect(viewportWidth, viewportHeight, frameWidth, frameHeight)
  if (rect.width <= 0f || rect.height <= 0f) {
    return Offset(
      (tap.x / viewportWidth.coerceAtLeast(1f)).coerceIn(0f, 1f),
      (tap.y / viewportHeight.coerceAtLeast(1f)).coerceIn(0f, 1f),
    )
  }
  return Offset(
    ((tap.x - rect.left) / rect.width).coerceIn(0f, 1f),
    ((tap.y - rect.top) / rect.height).coerceIn(0f, 1f),
  )
}

private fun mvColorMatrixArray(preset: ArMvFilterPreset): FloatArray? =
  when (preset) {
    ArMvFilterPreset.NONE -> null
    ArMvFilterPreset.MONO -> ColorMatrix().apply { setToSaturation(0f) }.values
    ArMvFilterPreset.NIGHT_GREEN ->
      floatArrayOf(
        0.18f, 0.35f, 0.12f, 0f, 0f,
        0.35f, 1.15f, 0.25f, 0f, 16f,
        0.12f, 0.28f, 0.14f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
      )
    ArMvFilterPreset.THERMAL ->
      floatArrayOf(
        1.45f, -0.25f, 0f, 0f, 36f,
        0.25f, 0.85f, -0.35f, 0f, 0f,
        -0.30f, -0.10f, 1.35f, 0f, 18f,
        0f, 0f, 0f, 1f, 0f,
      )
    ArMvFilterPreset.HIGH_CONTRAST ->
      floatArrayOf(
        1.45f, 0f, 0f, 0f, -45f,
        0f, 1.45f, 0f, 0f, -45f,
        0f, 0f, 1.45f, 0f, -45f,
        0f, 0f, 0f, 1f, 0f,
      )
  }

fun mvColorFilterFor(preset: ArMvFilterPreset): ColorFilter? =
  mvColorMatrixArray(preset)?.let { ColorFilter.colorMatrix(ColorMatrix(it)) }

@Composable
fun ArDroneViewportCanvas(
  backdropBitmap: Bitmap?,
  simState: ArCockpitUiState,
  visionResult: VisionFrameResult?,
  showDepthHeatmap: Boolean = false,
  showArPlanes: Boolean = true,
  visualPromptBoxes: List<NormalizedPromptBox> = emptyList(),
  draftRoiNormalized: NormalizedPromptBox? = null,
  modifier: Modifier = Modifier,
) {
  val filter = remember(simState.mvFilterPreset) { mvColorFilterFor(simState.mvFilterPreset) }

  BoxWithConstraints(modifier = modifier.background(Color(0xFF060B14))) {
    val frameW = backdropBitmap?.takeIf { !it.isRecycled }?.width ?: 0
    val frameH = backdropBitmap?.takeIf { !it.isRecycled }?.height ?: 0
    val videoDrawRect =
      computeArCropDrawRect(
        viewportWidth = constraints.maxWidth.toFloat(),
        viewportHeight = constraints.maxHeight.toFloat(),
        frameWidth = frameW,
        frameHeight = frameH,
      )

    if (backdropBitmap != null && !backdropBitmap.isRecycled) {
      val img = remember(backdropBitmap) { backdropBitmap.asImageBitmap() }
      Image(
        bitmap = img,
        contentDescription = "AR drone simulation camera backdrop",
        contentScale = ContentScale.Crop,
        colorFilter = filter,
        modifier = Modifier.fillMaxSize(),
      )
    }

    VisionMultiTaskCanvasOverlay(
      visionResult = visionResult,
      drawRect = videoDrawRect,
      selectedTargetId = simState.selectedTargetId,
      activeTaskLabelForId = { tid ->
        simState.activeTargetTask?.takeIf { it.targetId == tid }?.action?.title
      },
      showDepthHeatmap = showDepthHeatmap,
      showArPlanes = showArPlanes,
      visualPromptBoxes = visualPromptBoxes,
      draftRoiNormalized = draftRoiNormalized,
      accentColor = Color(0xFF00E5FF),
      showFloatingBadges = false,
      modifier = Modifier.fillMaxSize(),
    )

    Canvas(modifier = Modifier.fillMaxSize()) {
      val w = size.width
      val h = size.height

      // Ground perspective grid overlay when no camera/video frame is running yet
      if (backdropBitmap == null || backdropBitmap.isRecycled) {
        drawArStandbyHorizonGrid(w, h)
      }

      // Drawn user trajectory ribbon
      if (simState.trajectoryPoints.size >= 2) {
        val path = Path()
        simState.trajectoryPoints.forEachIndexed { idx, pt ->
          val sx = pt.x * w
          val sy = pt.y * h
          if (idx == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
        }
        drawPath(
          path = path,
          color = Color(0xFF00E5FF),
          style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
      }

      // 3D AR Drone projection snapped to recognized AR ground floor Y when detected
      drawProjected3dQuadcopter(w, h, simState, videoDrawRect)
    }
  }
}

private fun DrawScope.drawArStandbyHorizonGrid(w: Float, h: Float) {
  val horizonY = h * 0.46f
  drawLine(
    color = Color(0xFF1F3B5C),
    start = Offset(0f, horizonY),
    end = Offset(w, horizonY),
    strokeWidth = 2f,
  )
  for (i in -6..6) {
    val startX = w * 0.5f + i * (w * 0.04f)
    val endX = w * 0.5f + i * (w * 0.24f)
    drawLine(
      color = Color(0xFF13263E),
      start = Offset(startX, horizonY),
      end = Offset(endX, h),
      strokeWidth = 1.5f,
    )
  }
  for (r in 1..6) {
    val t = (r / 6f)
    val y = horizonY + t * t * (h - horizonY)
    drawLine(
      color = Color(0xFF13263E),
      start = Offset(0f, y),
      end = Offset(w, y),
      strokeWidth = 1.5f,
    )
  }
}

private data class Vec3(val x: Float, val y: Float, val z: Float)

private fun DrawScope.drawProjected3dQuadcopter(
  w: Float,
  h: Float,
  state: ArCockpitUiState,
  videoDrawRect: Rect = Rect(0f, 0f, w, h),
) {
  val tel = state.telemetry
  val zDist = tel.zMeters.coerceIn(0.9f, 10f)
  val focal = w.coerceAtMost(h) * 1.15f
  val groundYOffset = -0.35f // Camera eye height above ground reference
  val baseHorizonY =
    state.detectedGroundYNorm?.let { gNorm ->
      (videoDrawRect.top + gNorm * videoDrawRect.height - (groundYOffset / zDist) * focal).coerceIn(h * 0.35f, h * 0.78f)
    } ?: (h * 0.56f)

  fun projectWorld(wx: Float, wy: Float, wz: Float): Offset {
    val dz = wz.coerceAtLeast(0.4f)
    val sx = w * 0.5f + (wx / dz) * focal
    val sy = baseHorizonY - ((wy + groundYOffset) / dz) * focal
    return Offset(sx, sy)
  }

  // Ground shadow directly beneath drone on recognized AR ground plane
  val shadowCenter = projectWorld(tel.xMeters, 0f, zDist)
  val shadowR = ((0.38f / zDist) * focal * (1f / (1f + tel.yMeters * 0.4f))).coerceIn(8f, 120f)
  drawOval(
    color = Color.Black.copy(alpha = 0.44f),
    topLeft = Offset(shadowCenter.x - shadowR, shadowCenter.y - shadowR * 0.35f),
    size = Size(shadowR * 2f, shadowR * 0.7f),
  )
  if (state.detectedGroundYNorm != null) {
    drawOval(
      color = Color(0xFF00E676).copy(alpha = 0.35f),
      topLeft = Offset(shadowCenter.x - shadowR * 1.1f, shadowCenter.y - shadowR * 0.38f),
      size = Size(shadowR * 2.2f, shadowR * 0.76f),
      style = Stroke(width = 1.6f),
    )
  }

  // Flip rotation offsets on top of roll/pitch/yaw
  val flipAngleDeg =
    when {
      tel.flipProgress <= 0f -> 0f
      else -> tel.flipProgress * 360f
    }
  val extraPitch =
    when (tel.flipDirection) {
      ArFlipDirection.FORWARD -> -flipAngleDeg
      ArFlipDirection.BACKWARD -> flipAngleDeg
      else -> 0f
    }
  val extraRoll =
    when (tel.flipDirection) {
      ArFlipDirection.LEFT -> -flipAngleDeg
      ArFlipDirection.RIGHT, ArFlipDirection.DEFAULT -> flipAngleDeg
      else -> 0f
    }

  val pitch = (tel.pitchDeg + extraPitch) * PI.toFloat() / 180f
  val roll = (tel.rollDeg + extraRoll) * PI.toFloat() / 180f
  val yaw = tel.yawDeg * PI.toFloat() / 180f

  fun localToScreen(lx: Float, ly: Float, lz: Float): Offset {
    // Roll (Z axis), Pitch (X axis), Yaw (Y axis)
    val x1 = lx * cos(roll) - ly * sin(roll)
    val y1 = lx * sin(roll) + ly * cos(roll)
    val z1 = lz

    val y2 = y1 * cos(pitch) - z1 * sin(pitch)
    val z2 = y1 * sin(pitch) + z1 * cos(pitch)
    val x2 = x1

    val x3 = x2 * cos(yaw) + z2 * sin(yaw)
    val z3 = -x2 * sin(yaw) + z2 * cos(yaw)
    val y3 = y2

    return projectWorld(tel.xMeters + x3, tel.yMeters + y3, zDist + z3)
  }

  val armHalf = 0.24f
  val rotorRadiusWorld = 0.11f
  val rotorPx = ((rotorRadiusWorld / zDist) * focal).coerceIn(8f, 75f)
  val motors =
    listOf(
      Vec3(-armHalf, 0.02f, armHalf),  // Front-Left
      Vec3(armHalf, 0.02f, armHalf),   // Front-Right
      Vec3(-armHalf, 0.02f, -armHalf), // Rear-Left
      Vec3(armHalf, 0.02f, -armHalf),  // Rear-Right
    )

  val bodyCenter = localToScreen(0f, 0f, 0f)
  val frontTip = localToScreen(0f, 0f, 0.16f)
  val rearTip = localToScreen(0f, 0f, -0.16f)
  val camRayEnd = localToScreen(0f, sin(tel.cameraTiltDeg * PI.toFloat() / 180f) * 0.35f, 0.42f)

  val bodyColor =
    when (state.flightState) {
      ArSimFlightState.DISCONNECTED -> Color(0xFF78909C)
      ArSimFlightState.EMERGENCY -> Color(0xFFFF5252)
      ArSimFlightState.FLYING, ArSimFlightState.TAKING_OFF -> Color(0xFF00E5FF)
      else -> Color(0xFFB0BEC5)
    }

  // Motor arms
  motors.forEachIndexed { idx, m ->
    val mp = localToScreen(m.x, m.y, m.z)
    val isFront = idx < 2
    drawLine(
      color = if (isFront) bodyColor else bodyColor.copy(alpha = 0.78f),
      start = bodyCenter,
      end = mp,
      strokeWidth = 6f,
      cap = StrokeCap.Round,
    )
    // Spinning rotor disc & blade
    drawCircle(
      color = if (tel.propRpmNorm > 0.1f) Color(0xFF00E5FF).copy(alpha = 0.16f) else Color.White.copy(alpha = 0.08f),
      radius = rotorPx,
      center = mp,
    )
    drawCircle(
      color = if (isFront) Color(0xFF69F0AE) else Color(0xFFFFAB40),
      radius = rotorPx,
      center = mp,
      style = Stroke(width = 2.5f),
    )
    val bladeAngle = tel.propPhaseRad + idx * 1.1f
    val bx = cos(bladeAngle) * rotorPx * 0.92f
    val by = sin(bladeAngle) * rotorPx * 0.42f
    drawLine(
      color = Color.White.copy(alpha = if (tel.propRpmNorm > 0.2f) 0.55f else 0.9f),
      start = Offset(mp.x - bx, mp.y - by),
      end = Offset(mp.x + bx, mp.y + by),
      strokeWidth = 3f,
      cap = StrokeCap.Round,
    )
  }

  // Fuselage spine & camera cone
  drawLine(color = bodyColor, start = rearTip, end = frontTip, strokeWidth = 10f, cap = StrokeCap.Round)
  drawCircle(color = Color(0xFF102030), radius = (rotorPx * 0.42f).coerceAtLeast(8f), center = bodyCenter)
  drawCircle(color = bodyColor, radius = (rotorPx * 0.42f).coerceAtLeast(8f), center = bodyCenter, style = Stroke(width = 3f))

  // Camera gimbal direction ray
  drawLine(
    color = Color(0xFFFFD54F).copy(alpha = 0.65f),
    start = frontTip,
    end = camRayEnd,
    strokeWidth = 2.5f,
  )

  // Front LED / Spotlight
  if (tel.lightOn) {
    drawCircle(
      color = Color(0xFFFFF59D).copy(alpha = 0.35f),
      radius = rotorPx * 1.4f,
      center = frontTip,
    )
    drawCircle(
      color = Color.White,
      radius = 5f,
      center = frontTip,
    )
  }
}

fun createArCompositeSnapshotBitmap(
  backdrop: Bitmap?,
  state: ArCockpitUiState,
  visionResult: VisionFrameResult? = null,
): Bitmap {
  val w = backdrop?.takeIf { !it.isRecycled && it.width > 0 }?.width ?: 960
  val h = backdrop?.takeIf { !it.isRecycled && it.height > 0 }?.height ?: 540
  val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
  val canvas = android.graphics.Canvas(out)
  if (backdrop != null && !backdrop.isRecycled) {
    val bgPaint =
      mvColorMatrixArray(state.mvFilterPreset)?.let { matrix ->
        Paint().apply {
          colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(matrix))
        }
      }
    canvas.drawBitmap(backdrop, 0f, 0f, bgPaint)
  } else {
    canvas.drawColor(android.graphics.Color.rgb(6, 11, 20))
    val gridPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.rgb(31, 59, 92)
        strokeWidth = 2f
      }
    val horizonY = h * 0.46f
    canvas.drawLine(0f, horizonY, w.toFloat(), horizonY, gridPaint)
    for (i in -6..6) {
      canvas.drawLine(w * 0.5f + i * w * 0.04f, horizonY, w * 0.5f + i * w * 0.24f, h.toFloat(), gridPaint)
    }
  }

  val labelPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = android.graphics.Color.WHITE
      textSize = (w * 0.022f).coerceIn(18f, 28f)
      typeface = Typeface.MONOSPACE
    }

  // Render AR Spatial Floor / Obstacle Planes
  state.arSpatialResult?.takeIf { it.enabled }?.planes?.forEach { plane ->
    if (plane.polygonNorm.size >= 3) {
      val color =
        when (plane.kind) {
          ArPlaneKind.FLOOR_HORIZONTAL -> android.graphics.Color.argb(65, 0, 230, 118)
          ArPlaneKind.WALL_VERTICAL -> android.graphics.Color.argb(65, 255, 171, 64)
          ArPlaneKind.CEILING_DOWNWARD -> android.graphics.Color.argb(55, 64, 196, 255)
        }
      val polyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
      val poly = android.graphics.Path()
      plane.polygonNorm.forEachIndexed { i, (nx, ny) ->
        if (i == 0) poly.moveTo(nx * w, ny * h) else poly.lineTo(nx * w, ny * h)
      }
      poly.close()
      canvas.drawPath(poly, polyPaint)
    }
  }

  // Render CV tracked detections (including OBB & Pose keypoints)
  visionResult?.trackedTargets?.forEach { t ->
    val isSel = t.trackId == state.selectedTargetId
    val rgb = if (isSel) android.graphics.Color.rgb(255, 213, 79) else android.graphics.Color.rgb(0, 229, 255)
    val boxPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = rgb
        style = Paint.Style.STROKE
        strokeWidth = if (isSel) 4f else 2.5f
      }
    val left = t.boxNormalized.left * w
    val top = t.boxNormalized.top * h
    val right = t.boxNormalized.right * w
    val bottom = t.boxNormalized.bottom * h
    val obbDeg = t.obbAngleDeg
    if (obbDeg != null) {
      val cx = (left + right) * 0.5f
      val cy = (top + bottom) * 0.5f
      val hw = (right - left) * 0.5f
      val hh = (bottom - top) * 0.5f
      val rad = obbDeg * PI.toFloat() / 180f
      val c = cos(rad)
      val s = sin(rad)
      val obb = android.graphics.Path()
      obb.moveTo(cx - hw * c + hh * s, cy - hw * s - hh * c)
      obb.lineTo(cx + hw * c + hh * s, cy + hw * s - hh * c)
      obb.lineTo(cx + hw * c - hh * s, cy + hw * s + hh * c)
      obb.lineTo(cx - hw * c - hh * s, cy - hw * s + hh * c)
      obb.close()
      canvas.drawPath(obb, boxPaint)
    } else {
      canvas.drawRect(left, top, right, bottom, boxPaint)
    }
    if (t.poseKeypoints.isNotEmpty()) {
      val kps = t.poseKeypoints
      val skPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.rgb(105, 240, 174)
        strokeWidth = 2.4f
      }
      PoseSkeletonEdges.COCO_17.forEach { (a, b) ->
        if (a < kps.size && b < kps.size && kps[a].confidence >= 0.25f && kps[b].confidence >= 0.25f) {
          canvas.drawLine(kps[a].x * w, kps[a].y * h, kps[b].x * w, kps[b].y * h, skPaint)
        }
      }
    }
    val distSuffix = t.estimatedDistanceMeters?.let { " ${"%.1f".format(it)}m" }.orEmpty()
    canvas.drawText("#${t.trackId} ${t.label}$distSuffix", left + 4f, (top - 8f).coerceAtLeast(24f), labelPaint)
  }

  // Render drawn trajectory ribbon
  if (state.trajectoryPoints.size >= 2) {
    val trajPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.rgb(0, 229, 255)
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
      }
    val trajPath = android.graphics.Path()
    state.trajectoryPoints.forEachIndexed { idx, pt ->
      val px = pt.x * w
      val py = pt.y * h
      if (idx == 0) trajPath.moveTo(px, py) else trajPath.lineTo(px, py)
    }
    canvas.drawPath(trajPath, trajPaint)
  }

  // Render full 3D quadcopter arms, rotors, blades, fuselage, and status LED
  val tel = state.telemetry
  val zDist = tel.zMeters.coerceIn(0.9f, 10f)
  val focal = minOf(w, h) * 1.15f
  val groundYOffset = -0.35f

  fun projectWorld(wx: Float, wy: Float, wz: Float): Pair<Float, Float> {
    val dz = wz.coerceAtLeast(0.4f)
    return (w * 0.5f + (wx / dz) * focal) to (h * 0.56f - ((wy + groundYOffset) / dz) * focal)
  }

  val flipAngleDeg = if (tel.flipProgress <= 0f) 0f else tel.flipProgress * 360f
  val extraPitch =
    when (tel.flipDirection) {
      ArFlipDirection.FORWARD -> -flipAngleDeg
      ArFlipDirection.BACKWARD -> flipAngleDeg
      else -> 0f
    }
  val extraRoll =
    when (tel.flipDirection) {
      ArFlipDirection.LEFT -> -flipAngleDeg
      ArFlipDirection.RIGHT, ArFlipDirection.DEFAULT -> flipAngleDeg
      else -> 0f
    }
  val pitch = (tel.pitchDeg + extraPitch) * PI.toFloat() / 180f
  val roll = (tel.rollDeg + extraRoll) * PI.toFloat() / 180f
  val yaw = tel.yawDeg * PI.toFloat() / 180f

  fun localToScreen(lx: Float, ly: Float, lz: Float): Pair<Float, Float> {
    val x1 = lx * cos(roll) - ly * sin(roll)
    val y1 = lx * sin(roll) + ly * cos(roll)
    val y2 = y1 * cos(pitch) - lz * sin(pitch)
    val z2 = y1 * sin(pitch) + lz * cos(pitch)
    val x3 = x1 * cos(yaw) + z2 * sin(yaw)
    val z3 = -x1 * sin(yaw) + z2 * cos(yaw)
    return projectWorld(tel.xMeters + x3, tel.yMeters + y2, zDist + z3)
  }

  val (shX, shY) = projectWorld(tel.xMeters, 0f, zDist)
  val shadowR = ((0.38f / zDist) * focal * (1f / (1f + tel.yMeters * 0.4f))).coerceIn(8f, 120f)
  val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(110, 0, 0, 0) }
  canvas.drawOval(shX - shadowR, shY - shadowR * 0.35f, shX + shadowR, shY + shadowR * 0.35f, shadowPaint)

  val bodyRgb =
    when (state.flightState) {
      ArSimFlightState.DISCONNECTED -> android.graphics.Color.rgb(120, 144, 156)
      ArSimFlightState.EMERGENCY -> android.graphics.Color.rgb(255, 82, 82)
      ArSimFlightState.FLYING, ArSimFlightState.TAKING_OFF -> android.graphics.Color.rgb(0, 229, 255)
      else -> android.graphics.Color.rgb(176, 190, 197)
    }
  val armPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = bodyRgb
      strokeWidth = 6f
      strokeCap = Paint.Cap.ROUND
    }
  val rotorRingPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      style = Paint.Style.STROKE
      strokeWidth = 2.5f
    }
  val bladePaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = android.graphics.Color.argb(210, 255, 255, 255)
      strokeWidth = 3f
      strokeCap = Paint.Cap.ROUND
    }

  val armHalf = 0.24f
  val rotorPx = ((0.11f / zDist) * focal).coerceIn(8f, 75f)
  val motors =
    listOf(
      Vec3(-armHalf, 0.02f, armHalf),
      Vec3(armHalf, 0.02f, armHalf),
      Vec3(-armHalf, 0.02f, -armHalf),
      Vec3(armHalf, 0.02f, -armHalf),
    )
  val (bcX, bcY) = localToScreen(0f, 0f, 0f)
  val (ftX, ftY) = localToScreen(0f, 0f, 0.16f)
  val (rtX, rtY) = localToScreen(0f, 0f, -0.16f)

  motors.forEachIndexed { idx, m ->
    val (mx, my) = localToScreen(m.x, m.y, m.z)
    canvas.drawLine(bcX, bcY, mx, my, armPaint)
    rotorRingPaint.color =
      if (idx < 2) android.graphics.Color.rgb(105, 240, 174) else android.graphics.Color.rgb(255, 171, 64)
    canvas.drawCircle(mx, my, rotorPx, rotorRingPaint)
    val bladeAngle = tel.propPhaseRad + idx * 1.1f
    val bx = cos(bladeAngle) * rotorPx * 0.92f
    val by = sin(bladeAngle) * rotorPx * 0.42f
    canvas.drawLine(mx - bx, my - by, mx + bx, my + by, bladePaint)
  }

  armPaint.strokeWidth = 10f
  canvas.drawLine(rtX, rtY, ftX, ftY, armPaint)
  if (tel.lightOn) {
    val ledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(110, 255, 245, 157) }
    canvas.drawCircle(ftX, ftY, rotorPx * 1.3f, ledPaint)
  }

  val bannerPaint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = android.graphics.Color.CYAN
      textSize = (w * 0.024f).coerceIn(20f, 30f)
      typeface = Typeface.MONOSPACE
    }
  canvas.drawText(
    "AR SIM: ${state.selectedProfile.displayName} | Alt=${"%.2f".format(tel.yMeters)}m | Bat=${tel.batteryPct}%",
    20f,
    38f,
    bannerPaint,
  )
  return out
}
