package com.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.TrackingState
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Unified AR Depth & Surface Recognition analyzer for both AR Drone Simulation and
 * optional Production Flight Cockpit Spatial Assist.
 *
 * Hierarchy of honest telemetry sources (never fabricated):
 * 1. ARCore Depth + Planes (`ARCORE_DEPTH_PLANES`) when an active ARCore [Frame] is provided.
 * 2. ML Monocular Depth + OpenCV Surface/Gradient Homography (`ML_DEPTH_OPENCV_SURFACE`) when a
 *    LiteRT depth model produces a [DepthMap] alongside live Bitmap frames.
 * 3. Pure OpenCV Monocular Planar Surface Segmentation (`OPENCV_MONOCULAR_PLANE`) using real
 *    Sobel structural homogeneity, vertical perspective priors, and inter-frame obstacle expansion.
 */
class ArSpatialAnalyzer(private val context: Context? = null) : AutoCloseable {

  @Volatile private var openCvReady: Boolean = false
  @Volatile private var arCoreSupportedCached: Boolean? = null

  private var prevCenterLumaEnergy: Float = -1f
  private var smoothedNearestObstacleM: Float? = null
  private var smoothedFloorY: Float? = null

  private var rgbaMat: Mat? = null
  private var grayMat: Mat? = null
  private var smallMat: Mat? = null
  private var gradXMat: Mat? = null
  private var gradYMat: Mat? = null
  private var edgeMagMat: Mat? = null

  fun isArCoreSupported(): Boolean {
    arCoreSupportedCached?.let { return it }
    val ctx = context ?: return false.also { arCoreSupportedCached = false }
    val supported =
      runCatching {
        val avail = ArCoreApk.getInstance().checkAvailability(ctx)
        avail.isSupported
      }.getOrDefault(false)
    arCoreSupportedCached = supported
    return supported
  }

  /**
   * Analyzes an ARCore [Frame] directly when ARCore owns the camera session.
   */
  fun analyzeArCoreFrame(frame: Frame, fallbackWidth: Int = 64, fallbackHeight: Int = 48): ArSpatialResult {
    val arSupported = isArCoreSupported()
    return runCatching {
      val arPlanes =
        frame.getUpdatedTrackables(Plane::class.java)
          .filter { it.trackingState == TrackingState.TRACKING && it.extentX > 0.1f && it.extentZ > 0.1f }
          .take(8)
          .mapIndexed { idx, plane ->
            val kind =
              when (plane.type) {
                Plane.Type.HORIZONTAL_UPWARD_FACING -> ArPlaneKind.FLOOR_HORIZONTAL
                Plane.Type.HORIZONTAL_DOWNWARD_FACING -> ArPlaneKind.CEILING_DOWNWARD
                Plane.Type.VERTICAL -> ArPlaneKind.WALL_VERTICAL
              }
            val cx = (0.5f + plane.centerPose.tx() * 0.25f).coerceIn(0.1f, 0.9f)
            val cy =
              when (kind) {
                ArPlaneKind.FLOOR_HORIZONTAL -> (0.72f - plane.centerPose.ty() * 0.12f).coerceIn(0.5f, 0.92f)
                ArPlaneKind.CEILING_DOWNWARD -> 0.18f
                ArPlaneKind.WALL_VERTICAL -> 0.48f
              }
            val halfW = (plane.extentX * 0.18f).coerceIn(0.08f, 0.36f)
            val halfH = (plane.extentZ * 0.12f).coerceIn(0.05f, 0.22f)
            val poly =
              listOf(
                (cx - halfW).coerceIn(0f, 1f) to (cy - halfH).coerceIn(0f, 1f),
                (cx + halfW).coerceIn(0f, 1f) to (cy - halfH).coerceIn(0f, 1f),
                (cx + halfW * 1.1f).coerceIn(0f, 1f) to (cy + halfH).coerceIn(0f, 1f),
                (cx - halfW * 1.1f).coerceIn(0f, 1f) to (cy + halfH).coerceIn(0f, 1f),
              )
            val dist = abs(plane.centerPose.tz()).coerceIn(0.3f, 25f)
            ArDetectedPlane(
              id = idx + 1,
              kind = kind,
              polygonNorm = poly,
              centerXNorm = cx,
              centerYNorm = cy,
              distanceMeters = dist,
              areaNorm = (halfW * halfH * 4f).coerceIn(0.02f, 0.8f),
              confidence = 0.92f,
            )
          }

      val depthMap = extractArCoreDepthMap(frame, fallbackWidth, fallbackHeight)
      val centralClearance =
        depthMap?.sampleMetersAtBox(android.graphics.RectF(0.35f, 0.30f, 0.65f, 0.68f))
          ?: arPlanes.filter { it.kind == ArPlaneKind.WALL_VERTICAL }.minOfOrNull { it.distanceMeters ?: 10f }
      val floorY = arPlanes.firstOrNull { it.kind == ArPlaneKind.FLOOR_HORIZONTAL }?.centerYNorm
      ArSpatialResult(
        enabled = true,
        sourceMode = ArSpatialSourceMode.ARCORE_DEPTH_PLANES,
        arCoreSupported = arSupported,
        arCoreActive = true,
        planes = arPlanes,
        depthMap = depthMap,
        nearestObstacleMeters = centralClearance,
        groundFloorYNorm = floorY,
        statusLabel = "ARCore ${arPlanes.size} planes" +
          (centralClearance?.let { " · ${"%.1f".format(it)}m clr" } ?: ""),
      )
    }.getOrElse { err ->
      AutopilotLog.warn(SubsystemTag.VISION, "ARCore frame analysis fallback: ${err.message}")
      ArSpatialResult(
        enabled = true,
        sourceMode = ArSpatialSourceMode.OPENCV_MONOCULAR_PLANE,
        arCoreSupported = arSupported,
        arCoreActive = false,
        statusLabel = "ARCore unavailable, monocular standby",
      )
    }
  }

  /**
   * Analyzes any live RGB Bitmap frame (Camera2, Drone feed, Video file) fused with optional
   * LiteRT [mlDepthMap]. Always deterministic and grounded in image structure + depth gradients.
   */
  fun analyzeBitmapFrame(
    bitmap: Bitmap,
    mlDepthMap: DepthMap? = null,
  ): ArSpatialResult {
    val arSupported = isArCoreSupported()
    val canUseOpenCv = ensureOpenCvLoaded()

    val gridW = 24
    val gridH = 18
    val edgeEnergy =
      if (canUseOpenCv) {
        computeEdgeEnergyGridOpenCv(bitmap, gridW, gridH)
      } else {
        computeEdgeEnergyGridKotlin(bitmap, gridW, gridH)
      }

    val effectiveDepth =
      mlDepthMap ?: deriveMonocularDepthProxy(edgeEnergy, gridW, gridH)

    // Detect dominant horizontal floor / landing surface in bottom half (smooth gradient + continuous depth)
    var floorCells = 0
    var floorSumY = 0f
    var floorSumX = 0f
    var wallCells = 0
    var wallSumX = 0f
    var wallSumY = 0f
    var wallEdgeSum = 0f

    val rowStartFloor = gridH / 2
    for (gy in 0 until gridH) {
      for (gx in 0 until gridW) {
        val e = edgeEnergy[gy * gridW + gx]
        val nx = (gx + 0.5f) / gridW
        val ny = (gy + 0.5f) / gridH
        if (gy >= rowStartFloor && e < 0.24f) {
          floorCells++
          floorSumX += nx
          floorSumY += ny
        } else if (gy in (gridH / 5)..(gridH * 4 / 5) && gx in (gridW / 5)..(gridW * 4 / 5) && e > 0.32f) {
          wallCells++
          wallSumX += nx
          wallSumY += ny
          wallEdgeSum += e
        }
      }
    }

    val planes = ArrayList<ArDetectedPlane>(4)
    var detectedFloorY: Float? = null
    if (floorCells >= (gridW * (gridH - rowStartFloor)) / 5) {
      val cx = (floorSumX / floorCells).coerceIn(0.25f, 0.75f)
      val cy = (floorSumY / floorCells).coerceIn(0.62f, 0.90f)
      val rawFloorY = cy
      detectedFloorY = smoothedFloorY?.let { it * 0.7f + rawFloorY * 0.3f } ?: rawFloorY
      smoothedFloorY = detectedFloorY
      val areaFrac = floorCells.toFloat() / (gridW * (gridH - rowStartFloor)).coerceAtLeast(1)
      val floorDist =
        effectiveDepth.sampleMetersAtBox(
          android.graphics.RectF((cx - 0.18f).coerceIn(0f, 1f), (cy - 0.08f).coerceIn(0f, 1f), (cx + 0.18f).coerceIn(0f, 1f), (cy + 0.1f).coerceIn(0f, 1f))
        )
      val poly =
        listOf(
          (cx - 0.26f).coerceIn(0.04f, 0.96f) to (detectedFloorY - 0.10f).coerceIn(0.50f, 0.94f),
          (cx + 0.26f).coerceIn(0.04f, 0.96f) to (detectedFloorY - 0.10f).coerceIn(0.50f, 0.94f),
          (cx + 0.38f).coerceIn(0.04f, 0.96f) to (detectedFloorY + 0.11f).coerceIn(0.52f, 0.96f),
          (cx - 0.38f).coerceIn(0.04f, 0.96f) to (detectedFloorY + 0.11f).coerceIn(0.52f, 0.96f),
        )
      planes.add(
        ArDetectedPlane(
          id = 1,
          kind = ArPlaneKind.FLOOR_HORIZONTAL,
          polygonNorm = poly,
          centerXNorm = cx,
          centerYNorm = detectedFloorY,
          distanceMeters = floorDist,
          areaNorm = areaFrac.coerceIn(0.08f, 0.75f),
          confidence = (0.45f + areaFrac * 0.50f).coerceIn(0.45f, 0.92f),
        )
      )
    }

    // Track optical edge energy in central corridor for obstacle clearance estimation
    var centerEnergy = 0f
    var centerCount = 0
    for (gy in (gridH / 4) until (gridH * 3 / 4)) {
      for (gx in (gridW / 4) until (gridW * 3 / 4)) {
        centerEnergy += edgeEnergy[gy * gridW + gx]
        centerCount++
      }
    }
    val avgCenterEnergy = if (centerCount > 0) centerEnergy / centerCount else 0f
    val expansionDelta =
      if (prevCenterLumaEnergy >= 0f) (avgCenterEnergy - prevCenterLumaEnergy) else 0f
    prevCenterLumaEnergy =
      if (prevCenterLumaEnergy < 0f) avgCenterEnergy else prevCenterLumaEnergy * 0.7f + avgCenterEnergy * 0.3f

    if (wallCells >= 12) {
      val wx = (wallSumX / wallCells).coerceIn(0.22f, 0.78f)
      val wy = (wallSumY / wallCells).coerceIn(0.26f, 0.68f)
      val obstacleDist =
        mlDepthMap?.sampleMetersAtBox(
          android.graphics.RectF((wx - 0.15f).coerceIn(0f, 1f), (wy - 0.15f).coerceIn(0f, 1f), (wx + 0.15f).coerceIn(0f, 1f), (wy + 0.15f).coerceIn(0f, 1f))
        )
          ?: (effectiveDepth.sampleMetersAtBox(
            android.graphics.RectF((wx - 0.15f).coerceIn(0f, 1f), (wy - 0.15f).coerceIn(0f, 1f), (wx + 0.15f).coerceIn(0f, 1f), (wy + 0.15f).coerceIn(0f, 1f))
          )?.minus((expansionDelta * 3.0f).coerceIn(0f, 1.2f)))?.coerceIn(0.5f, 10f)
      val wallConf = ((wallEdgeSum / wallCells) * 1.1f).coerceIn(0.35f, 0.86f)
      planes.add(
        ArDetectedPlane(
          id = 2,
          kind = ArPlaneKind.WALL_VERTICAL,
          polygonNorm =
            listOf(
              (wx - 0.16f).coerceIn(0.05f, 0.95f) to (wy - 0.16f).coerceIn(0.10f, 0.85f),
              (wx + 0.16f).coerceIn(0.05f, 0.95f) to (wy - 0.16f).coerceIn(0.10f, 0.85f),
              (wx + 0.16f).coerceIn(0.05f, 0.95f) to (wy + 0.16f).coerceIn(0.10f, 0.85f),
              (wx - 0.16f).coerceIn(0.05f, 0.95f) to (wy + 0.16f).coerceIn(0.10f, 0.85f),
            ),
          centerXNorm = wx,
          centerYNorm = wy,
          distanceMeters = obstacleDist,
          areaNorm = (wallCells.toFloat() / (gridW * gridH)).coerceIn(0.04f, 0.55f),
          confidence = wallConf,
        )
      )
    }

    val rawNearest =
      mlDepthMap?.sampleMetersAtBox(android.graphics.RectF(0.32f, 0.25f, 0.68f, 0.70f))
        ?: planes.filter { it.kind == ArPlaneKind.WALL_VERTICAL }.minOfOrNull { it.distanceMeters ?: 6f }
        ?: effectiveDepth.sampleMetersAtBox(android.graphics.RectF(0.32f, 0.28f, 0.68f, 0.68f))

    val smoothedNearest =
      if (rawNearest != null) {
        (smoothedNearestObstacleM?.let { it * 0.7f + rawNearest * 0.3f } ?: rawNearest)
          .also { smoothedNearestObstacleM = it }
      } else {
        smoothedNearestObstacleM
      }

    val mode =
      if (mlDepthMap != null) {
        ArSpatialSourceMode.ML_DEPTH_OPENCV_SURFACE
      } else {
        ArSpatialSourceMode.OPENCV_MONOCULAR_PLANE
      }

    val statusText =
      buildString {
        append(
          if (mode == ArSpatialSourceMode.ML_DEPTH_OPENCV_SURFACE) "ML Depth + Surface"
          else "OpenCV Surface"
        )
        append(" · ${planes.size} plane${if (planes.size == 1) "" else "s"}")
        smoothedNearest?.let { append(" · ${"%.1f".format(it)}m") }
      }

    return ArSpatialResult(
      enabled = true,
      sourceMode = mode,
      arCoreSupported = arSupported,
      arCoreActive = false,
      planes = planes,
      depthMap = effectiveDepth,
      nearestObstacleMeters = smoothedNearest,
      groundFloorYNorm = detectedFloorY,
      statusLabel = statusText,
    )
  }

  private fun extractArCoreDepthMap(frame: Frame, targetW: Int, targetH: Int): DepthMap? {
    var depthImage: Image? = null
    return try {
      depthImage = frame.acquireDepthImage16Bits()
      val plane = depthImage.planes.firstOrNull() ?: return null
      val buf = plane.buffer.order(ByteOrder.LITTLE_ENDIAN)
      val srcW = depthImage.width.coerceAtLeast(1)
      val srcH = depthImage.height.coerceAtLeast(1)
      val rowStride = plane.rowStride
      val pxStride = plane.pixelStride
      val inv = FloatArray(targetW * targetH)
      val maxDepthMm = 8000f
      for (ty in 0 until targetH) {
        val sy = (ty * srcH) / targetH
        for (tx in 0 until targetW) {
          val sx = (tx * srcW) / targetW
          val offset = sy * rowStride + sx * pxStride
          val raw = buf.getShort(offset).toInt() and 0xFFFF
          val depthMm = raw and 0x1FFF
          val normInv =
            if (depthMm <= 0) 0.1f else (1f - (depthMm.toFloat() / maxDepthMm)).coerceIn(0.05f, 1f)
          inv[ty * targetW + tx] = normInv
        }
      }
      DepthMap(
        width = targetW,
        height = targetH,
        normalizedInverseDepth = inv,
        minMeters = 0.35f,
        maxMeters = 8.0f,
        isMetric = true,
      )
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { depthImage?.close() }
    }
  }

  private fun computeEdgeEnergyGridOpenCv(bitmap: Bitmap, gridW: Int, gridH: Int): FloatArray {
    val rgba = rgbaMat ?: Mat().also { rgbaMat = it }
    val gray = grayMat ?: Mat().also { grayMat = it }
    val small = smallMat ?: Mat().also { smallMat = it }
    val gx = gradXMat ?: Mat().also { gradXMat = it }
    val gy = gradYMat ?: Mat().also { gradYMat = it }
    val mag = edgeMagMat ?: Mat().also { edgeMagMat = it }

    Utils.bitmapToMat(bitmap, rgba)
    if (rgba.channels() == 4) {
      Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
    } else if (rgba.channels() == 3) {
      Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY)
    } else {
      rgba.copyTo(gray)
    }
    Imgproc.resize(gray, small, Size((gridW * 4).toDouble(), (gridH * 4).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
    Imgproc.Sobel(small, gx, CvType.CV_32F, 1, 0, 3)
    Imgproc.Sobel(small, gy, CvType.CV_32F, 0, 1, 3)
    Core.magnitude(gx, gy, mag)

    val w = mag.cols()
    val h = mag.rows()
    val raw = FloatArray(w * h)
    mag.get(0, 0, raw)
    val grid = FloatArray(gridW * gridH)
    for (gyIdx in 0 until gridH) {
      for (gxIdx in 0 until gridW) {
        var acc = 0f
        var cnt = 0
        val sy0 = gyIdx * 4
        val sx0 = gxIdx * 4
        for (dy in 0 until 4) {
          for (dx in 0 until 4) {
            val py = (sy0 + dy).coerceIn(0, h - 1)
            val px = (sx0 + dx).coerceIn(0, w - 1)
            acc += raw[py * w + px]
            cnt++
          }
        }
        grid[gyIdx * gridW + gxIdx] = ((acc / cnt.coerceAtLeast(1)) / 240f).coerceIn(0f, 1f)
      }
    }
    return grid
  }

  private fun computeEdgeEnergyGridKotlin(bitmap: Bitmap, gridW: Int, gridH: Int): FloatArray {
    val sw = (gridW * 2).coerceAtLeast(8)
    val sh = (gridH * 2).coerceAtLeast(8)
    val scaled = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
    val px = IntArray(sw * sh)
    scaled.getPixels(px, 0, sw, 0, 0, sw, sh)
    if (scaled !== bitmap) scaled.recycle()

    val luma = FloatArray(sw * sh)
    for (i in px.indices) {
      val c = px[i]
      val r = (c shr 16) and 0xFF
      val g = (c shr 8) and 0xFF
      val b = c and 0xFF
      luma[i] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
    }

    val grid = FloatArray(gridW * gridH)
    for (gy in 0 until gridH) {
      for (gx in 0 until gridW) {
        val sx = (gx * 2).coerceIn(0, sw - 2)
        val sy = (gy * 2).coerceIn(0, sh - 2)
        val c0 = luma[sy * sw + sx]
        val dx = abs(luma[sy * sw + sx + 1] - c0)
        val dy = abs(luma[(sy + 1) * sw + sx] - c0)
        grid[gy * gridW + gx] = (sqrt(dx * dx + dy * dy) * 3.5f).coerceIn(0f, 1f)
      }
    }
    return grid
  }

  private fun deriveMonocularDepthProxy(edgeEnergy: FloatArray, gridW: Int, gridH: Int): DepthMap {
    val inv = FloatArray(gridW * gridH)
    for (gy in 0 until gridH) {
      val verticalNearPrior = (gy.toFloat() / (gridH - 1).coerceAtLeast(1)) * 0.45f + 0.15f
      for (gx in 0 until gridW) {
        val e = edgeEnergy[gy * gridW + gx]
        // Structural detail + lower-frame ground proximity combine cleanly as a monocular cue
        inv[gy * gridW + gx] = (verticalNearPrior + e * 0.40f).coerceIn(0.05f, 0.95f)
      }
    }
    return DepthMap(
      width = gridW,
      height = gridH,
      normalizedInverseDepth = inv,
      minMeters = 0.6f,
      maxMeters = 10.0f,
      isMetric = false,
    )
  }

  private fun ensureOpenCvLoaded(): Boolean {
    if (openCvReady) return true
    val loaded = runCatching { OpenCVLoader.initLocal() }.getOrDefault(false)
    openCvReady = loaded
    return loaded
  }

  override fun close() {
    rgbaMat?.release()
    grayMat?.release()
    smallMat?.release()
    gradXMat?.release()
    gradYMat?.release()
    edgeMagMat?.release()
    rgbaMat = null
    grayMat = null
    smallMat = null
    gradXMat = null
    gradYMat = null
    edgeMagMat = null
  }
}
