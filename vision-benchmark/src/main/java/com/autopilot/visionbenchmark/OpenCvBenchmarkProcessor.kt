package com.autopilot.visionbenchmark

import android.graphics.Bitmap
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlinx.serialization.Serializable
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.features2d.ORB
import org.opencv.imgproc.CLAHE
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video

@Serializable
enum class OpenCvFlowMode(val label: String) {
  NONE("Off"),
  SPARSE_LK("Sparse LK"),
  DENSE_FARNEBACK("Dense Farneback"),
}

@Serializable
data class OpenCvProcessingConfig(
  val enabled: Boolean = false,
  val claheEnabled: Boolean = false,
  val claheClipLimit: Float = 2.8f,
  val stabilizationEnabled: Boolean = false,
  val orbKeypointsEnabled: Boolean = false,
  val orbMaxFeatures: Int = 120,
  val opticalFlowMode: OpenCvFlowMode = OpenCvFlowMode.NONE,
  val cannyEdgeOverlayEnabled: Boolean = false,
  val cannyLowThreshold: Int = 65,
  val undistortParityEnabled: Boolean = false,
) {
  val anyEffectActive: Boolean
    get() =
      enabled &&
        (claheEnabled ||
          stabilizationEnabled ||
          orbKeypointsEnabled ||
          opticalFlowMode != OpenCvFlowMode.NONE ||
          cannyEdgeOverlayEnabled ||
          undistortParityEnabled)
}

@Serializable
data class OpenCvPointNorm(val x: Float, val y: Float)

@Serializable
data class OpenCvFlowVecNorm(val x: Float, val y: Float, val dx: Float, val dy: Float)

@Serializable
data class OpenCvFrameDiagnostics(
  val openCvAvailable: Boolean = false,
  val openCvVersion: String = "unavailable",
  val keypointCount: Int = 0,
  val keypointsNorm: List<OpenCvPointNorm> = emptyList(),
  val flowVectorsNorm: List<OpenCvFlowVecNorm> = emptyList(),
  val stabDxPx: Float = 0f,
  val stabDyPx: Float = 0f,
  val stabAngleDeg: Float = 0f,
  val edgeDensityPct: Float = 0f,
  val processMs: Float = 0f,
  val statusNote: String = "OpenCV disabled",
)

data class OpenCvFrameResult(
  val outputBitmap: Bitmap,
  val diagnostics: OpenCvFrameDiagnostics,
)

/**
 * Native OpenCV 4.12.0 processor running on the degraded/simulated drone stream:
 * - Real-time digital stabilization (`goodFeaturesToTrack` + `calcOpticalFlowPyrLK` + `estimateAffinePartial2D` + `warpAffine`)
 * - CLAHE adaptive luminance contrast enhancement (`Lab` L-channel equalization)
 * - ORB feature detection
 * - Dense Farneback & Sparse Lucas-Kanade optical flow grids
 * - Canny structural edge density & cyan edge visualization blend
 * - Radial lens undistort parity calibration check (`Calib3d` / `Imgproc.undistort`)
 */
class OpenCvBenchmarkProcessor : AutoCloseable {

  @Volatile private var openCvReady: Boolean? = null
  private var prevGrayMat: Mat? = null
  private var cumDx = 0.0
  private var cumDy = 0.0
  private var cumAngleRad = 0.0
  private var cachedUndistortMapSize: Pair<Int, Int>? = null
  private var cachedUndistortK1: Double = Double.NaN
  private var undistortMapX: Mat? = null
  private var undistortMapY: Mat? = null
  private var cachedClahe: CLAHE? = null
  private var cachedClaheClip: Double = Double.NaN
  private var cachedOrb: ORB? = null
  private var cachedOrbFeatures: Int = -1

  private fun ensureOpenCvLoaded(): Boolean {
    openCvReady?.let { return it }
    val ok =
      runCatching {
        OpenCVLoader.initLocal()
      }.getOrElse { err ->
        AutopilotLog.warn(SubsystemTag.VISION, "OpenCV initLocal unavailable: ${err.message}")
        false
      }
    openCvReady = ok
    return ok
  }

  @Synchronized
  fun resetTemporalState() {
    prevGrayMat?.release()
    prevGrayMat = null
    cumDx = 0.0
    cumDy = 0.0
    cumAngleRad = 0.0
  }

  @Synchronized
  fun process(
    inputBitmap: Bitmap,
    config: OpenCvProcessingConfig,
    lensDistortionHint: Float = 0f,
  ): OpenCvFrameResult {
    if (!config.anyEffectActive) {
      return OpenCvFrameResult(
        outputBitmap = inputBitmap,
        diagnostics =
          OpenCvFrameDiagnostics(
            openCvAvailable = openCvReady ?: false,
            openCvVersion = if (openCvReady == true) runCatching { Core.VERSION }.getOrDefault("4.12.0") else "standby",
            statusNote = if (config.enabled) "OpenCV active (no filters enabled)" else "OpenCV bypassed",
          ),
      )
    }

    if (!ensureOpenCvLoaded()) {
      return OpenCvFrameResult(
        outputBitmap = inputBitmap,
        diagnostics =
          OpenCvFrameDiagnostics(
            openCvAvailable = false,
            openCvVersion = "unavailable",
            statusNote = "OpenCV native runtime unavailable on host/device",
          ),
      )
    }

    val startNs = System.nanoTime()
    val w = inputBitmap.width
    val h = inputBitmap.height
    val rgbaMat = Mat(h, w, CvType.CV_8UC4)
    val bgrMat = Mat(h, w, CvType.CV_8UC3)
    val grayMat = Mat(h, w, CvType.CV_8UC1)
    val keypointsNorm = mutableListOf<OpenCvPointNorm>()
    val flowVecsNorm = mutableListOf<OpenCvFlowVecNorm>()
    var keypointCount = 0
    var stabDx = 0f
    var stabDy = 0f
    var stabAngle = 0f
    var edgePct = 0f

    try {
      Utils.bitmapToMat(inputBitmap, rgbaMat)
      Imgproc.cvtColor(rgbaMat, bgrMat, Imgproc.COLOR_RGBA2BGR)

      // 1. Optional Radial Undistort Parity (Cached initUndistortRectifyMap + remap)
      if (config.undistortParityEnabled && lensDistortionHint > 0.02f) {
        val k1 = -(lensDistortionHint.toDouble() * 0.45)
        val sizeKey = w to h
        if (
          undistortMapX == null ||
            undistortMapY == null ||
            cachedUndistortMapSize != sizeKey ||
            abs(cachedUndistortK1 - k1) > 0.005
        ) {
          undistortMapX?.release()
          undistortMapY?.release()
          val camMatrix = Mat.eye(3, 3, CvType.CV_64F).apply {
            val focal = maxOf(w, h).toDouble()
            put(0, 0, focal)
            put(1, 1, focal)
            put(0, 2, w / 2.0)
            put(1, 2, h / 2.0)
          }
          val distCoeffs = Mat.zeros(1, 5, CvType.CV_64F).apply { put(0, 0, k1) }
          val rectifyEye = Mat.eye(3, 3, CvType.CV_64F)
          val mapX = Mat(h, w, CvType.CV_32FC1)
          val mapY = Mat(h, w, CvType.CV_32FC1)
          Calib3d.initUndistortRectifyMap(
            camMatrix,
            distCoeffs,
            rectifyEye,
            camMatrix,
            Size(w.toDouble(), h.toDouble()),
            CvType.CV_32FC1,
            mapX,
            mapY,
          )
          camMatrix.release()
          distCoeffs.release()
          rectifyEye.release()
          undistortMapX = mapX
          undistortMapY = mapY
          cachedUndistortMapSize = sizeKey
          cachedUndistortK1 = k1
        }
        val mapX = undistortMapX
        val mapY = undistortMapY
        if (mapX != null && mapY != null) {
          val undistorted = Mat()
          Imgproc.remap(bgrMat, undistorted, mapX, mapY, Imgproc.INTER_LINEAR)
          undistorted.copyTo(bgrMat)
          undistorted.release()
        }
      }

      // 2. CLAHE Adaptive Luminance Enhancement (reused CLAHE instance)
      if (config.claheEnabled) {
        val lab = Mat()
        Imgproc.cvtColor(bgrMat, lab, Imgproc.COLOR_BGR2Lab)
        val channels = ArrayList<Mat>(3)
        Core.split(lab, channels)
        if (channels.size >= 3) {
          val clip = config.claheClipLimit.toDouble().coerceIn(1.0, 8.0)
          val clahe =
            cachedClahe?.takeIf { abs(cachedClaheClip - clip) < 0.05 }
              ?: Imgproc.createCLAHE(clip, Size(8.0, 8.0)).also {
                cachedClahe = it
                cachedClaheClip = clip
              }
          val eqL = Mat()
          clahe.apply(channels[0], eqL)
          eqL.copyTo(channels[0])
          eqL.release()
          Core.merge(channels, lab)
          Imgproc.cvtColor(lab, bgrMat, Imgproc.COLOR_Lab2BGR)
        }
        channels.forEach { it.release() }
        lab.release()
      }

      Imgproc.cvtColor(bgrMat, grayMat, Imgproc.COLOR_BGR2GRAY)

      // 3. Real-time Affine Video Stabilization
      val prev = prevGrayMat
      if (config.stabilizationEnabled && prev != null && prev.rows() == h && prev.cols() == w) {
        val corners = MatOfPoint()
        Imgproc.goodFeaturesToTrack(prev, corners, 80, 0.02, 16.0)
        val ptsPrevArr = corners.toArray()
        if (ptsPrevArr.size >= 6) {
          val ptsPrev = MatOfPoint2f(*ptsPrevArr)
          val ptsCurr = MatOfPoint2f()
          val status = MatOfByte()
          val err = MatOfFloat()
          Video.calcOpticalFlowPyrLK(prev, grayMat, ptsPrev, ptsCurr, status, err)

          val stArr = status.toArray()
          val currArr = ptsCurr.toArray()
          val goodPrev = mutableListOf<Point>()
          val goodCurr = mutableListOf<Point>()
          for (i in stArr.indices) {
            if (stArr[i].toInt() == 1 && i < currArr.size) {
              goodPrev.add(ptsPrevArr[i])
              goodCurr.add(currArr[i])
            }
          }
          if (goodPrev.size >= 5) {
            val mPrev = MatOfPoint2f(*goodPrev.toTypedArray())
            val mCurr = MatOfPoint2f(*goodCurr.toTypedArray())
            val affine = Calib3d.estimateAffinePartial2D(mCurr, mPrev)
            if (!affine.empty() && affine.rows() == 2 && affine.cols() == 3) {
              val dx = affine.get(0, 2)[0]
              val dy = affine.get(1, 2)[0]
              val da = atan2(affine.get(1, 0)[0], affine.get(0, 0)[0])
              // Exponentially damped smoothing to cancel high-freq toy-drone vibration without drifting off-screen
              cumDx = (cumDx * 0.85 + dx).coerceIn(-w * 0.12, w * 0.12)
              cumDy = (cumDy * 0.85 + dy).coerceIn(-h * 0.12, h * 0.12)
              cumAngleRad = (cumAngleRad * 0.85 + da).coerceIn(-0.18, 0.18)

              val smoothAffine = Mat.zeros(2, 3, CvType.CV_64F).apply {
                val c = kotlin.math.cos(cumAngleRad)
                val s = kotlin.math.sin(cumAngleRad)
                put(0, 0, c); put(0, 1, -s); put(0, 2, cumDx)
                put(1, 0, s); put(1, 1, c); put(1, 2, cumDy)
              }
              val warped = Mat()
              Imgproc.warpAffine(bgrMat, warped, smoothAffine, Size(w.toDouble(), h.toDouble()), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
              warped.copyTo(bgrMat)
              Imgproc.cvtColor(bgrMat, grayMat, Imgproc.COLOR_BGR2GRAY)
              stabDx = cumDx.toFloat()
              stabDy = cumDy.toFloat()
              stabAngle = Math.toDegrees(cumAngleRad).toFloat()
              warped.release()
              smoothAffine.release()
            }
            affine.release()
            mPrev.release()
            mCurr.release()
          }
          ptsPrev.release()
          ptsCurr.release()
          status.release()
          err.release()
        }
        corners.release()
      }

      // 4. ORB Keypoints (reused ORB instance)
      if (config.orbKeypointsEnabled) {
        val maxFeat = config.orbMaxFeatures.coerceIn(25, 400)
        val orb =
          cachedOrb?.takeIf { cachedOrbFeatures == maxFeat }
            ?: ORB.create(maxFeat).also {
              cachedOrb = it
              cachedOrbFeatures = maxFeat
            }
        val kpMat = MatOfKeyPoint()
        orb.detect(grayMat, kpMat)
        val kpArr = kpMat.toArray()
        keypointCount = kpArr.size
        val invW = 1f / w.coerceAtLeast(1)
        val invH = 1f / h.coerceAtLeast(1)
        kpArr.take(160).forEach { kp ->
          keypointsNorm.add(OpenCvPointNorm((kp.pt.x.toFloat() * invW).coerceIn(0f, 1f), (kp.pt.y.toFloat() * invH).coerceIn(0f, 1f)))
        }
        kpMat.release()
      }

      // 5. Dense Farneback / Sparse LK Optical Flow Diagnostics
      if (config.opticalFlowMode != OpenCvFlowMode.NONE && prev != null && prev.rows() == h && prev.cols() == w) {
        if (config.opticalFlowMode == OpenCvFlowMode.DENSE_FARNEBACK) {
          val smallPrev = Mat()
          val smallCurr = Mat()
          val sw = 160
          val sh = 120
          Imgproc.resize(prev, smallPrev, Size(sw.toDouble(), sh.toDouble()))
          Imgproc.resize(grayMat, smallCurr, Size(sw.toDouble(), sh.toDouble()))
          val flow = Mat(sh, sw, CvType.CV_32FC2)
          Video.calcOpticalFlowFarneback(smallPrev, smallCurr, flow, 0.5, 3, 13, 3, 5, 1.1, 0)
          val step = 16
          for (gy in step / 2 until sh step step) {
            for (gx in step / 2 until sw step step) {
              val v = flow.get(gy, gx) ?: continue
              val mag = hypot(v[0], v[1])
              if (mag > 0.35 && mag < 40.0) {
                flowVecsNorm.add(
                  OpenCvFlowVecNorm(
                    x = gx.toFloat() / sw,
                    y = gy.toFloat() / sh,
                    dx = (v[0].toFloat() / sw),
                    dy = (v[1].toFloat() / sh),
                  )
                )
              }
            }
          }
          flow.release()
          smallPrev.release()
          smallCurr.release()
        } else {
          // Sparse LK grid
          val gridPts = mutableListOf<Point>()
          for (gy in 1..4) {
            for (gx in 1..6) {
              gridPts.add(Point((gx * w) / 7.0, (gy * h) / 5.0))
            }
          }
          val p0 = MatOfPoint2f(*gridPts.toTypedArray())
          val p1 = MatOfPoint2f()
          val st = MatOfByte()
          val err = MatOfFloat()
          Video.calcOpticalFlowPyrLK(prev, grayMat, p0, p1, st, err)
          val stA = st.toArray()
          val p1A = p1.toArray()
          for (i in stA.indices) {
            if (stA[i].toInt() == 1 && i < p1A.size) {
              val dx = ((p1A[i].x - gridPts[i].x) / w).toFloat()
              val dy = ((p1A[i].y - gridPts[i].y) / h).toFloat()
              if (hypot(dx, dy) > 0.002f) {
                flowVecsNorm.add(
                  OpenCvFlowVecNorm(
                    x = (gridPts[i].x / w).toFloat(),
                    y = (gridPts[i].y / h).toFloat(),
                    dx = dx,
                    dy = dy,
                  )
                )
              }
            }
          }
          p0.release(); p1.release(); st.release(); err.release()
        }
      }

      // 6. Canny Edge Density & Cyan Blend
      if (config.cannyEdgeOverlayEnabled) {
        val edges = Mat()
        val low = config.cannyLowThreshold.toDouble().coerceIn(20.0, 180.0)
        Imgproc.Canny(grayMat, edges, low, low * 2.3)
        val nonZero = Core.countNonZero(edges)
        edgePct = (nonZero * 100f) / (w * h).coerceAtLeast(1)
        val edgeColor = Mat(h, w, CvType.CV_8UC3, org.opencv.core.Scalar(255.0, 210.0, 0.0)) // BGR cyan
        edgeColor.copyTo(bgrMat, edges)
        edgeColor.release()
        edges.release()
      }

      // Preserve current grayscale frame for next temporal step
      prevGrayMat?.release()
      prevGrayMat = grayMat.clone()

      Imgproc.cvtColor(bgrMat, rgbaMat, Imgproc.COLOR_BGR2RGBA)
      val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      Utils.matToBitmap(rgbaMat, outBmp)
      val elapsedMs = (System.nanoTime() - startNs) / 1_000_000f

      return OpenCvFrameResult(
        outputBitmap = outBmp,
        diagnostics =
          OpenCvFrameDiagnostics(
            openCvAvailable = true,
            openCvVersion = Core.VERSION,
            keypointCount = keypointCount,
            keypointsNorm = keypointsNorm,
            flowVectorsNorm = flowVecsNorm,
            stabDxPx = stabDx,
            stabDyPx = stabDy,
            stabAngleDeg = stabAngle,
            edgeDensityPct = edgePct,
            processMs = elapsedMs,
            statusNote = "OpenCV ${Core.VERSION} (${"%.1f".format(elapsedMs)} ms)",
          ),
      )
    } catch (t: Throwable) {
      AutopilotLog.warn(SubsystemTag.VISION, "OpenCV frame pass error: ${t.message}")
      return OpenCvFrameResult(
        outputBitmap = inputBitmap,
        diagnostics =
          OpenCvFrameDiagnostics(
            openCvAvailable = false,
            openCvVersion = "error",
            statusNote = "OpenCV pass error: ${t.message}",
          ),
      )
    } finally {
      rgbaMat.release()
      bgrMat.release()
      grayMat.release()
    }
  }

  @Synchronized
  override fun close() {
    resetTemporalState()
    undistortMapX?.release()
    undistortMapY?.release()
    undistortMapX = null
    undistortMapY = null
    cachedUndistortMapSize = null
    cachedUndistortK1 = Double.NaN
    cachedClahe = null
    cachedClaheClip = Double.NaN
    cachedOrb = null
    cachedOrbFeatures = -1
  }
}
