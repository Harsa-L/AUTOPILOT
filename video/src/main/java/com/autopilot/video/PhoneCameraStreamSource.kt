package com.autopilot.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import android.view.WindowManager
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import com.autopilot.drone.protocolapi.VideoTransportType
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.atan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Production Android Camera2 capture pipeline for Phone Rear/Front/External camera acquisition
 * and continuous target CV tracking + handoff.
 */
class PhoneCameraStreamSource(
  private val context: Context,
) : AutoCloseable {

  private val _streamState = MutableStateFlow<VideoStreamState>(VideoStreamState.Idle)
  val streamState: StateFlow<VideoStreamState> = _streamState.asStateFlow()

  @Volatile var estimatedHorizontalFovDeg: Float = 66f
    private set

  @Volatile private var frameTransform: VideoFrameTransform = VideoFrameTransform()
  @Volatile private var frameCallback: ((Bitmap) -> Unit)? = null

  private val cameraManager =
    context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
  private val isOpen = AtomicBoolean(false)
  private var handlerThread: HandlerThread? = null
  private var handler: Handler? = null
  private var imageReader: ImageReader? = null
  private var cameraDevice: CameraDevice? = null
  private var captureSession: CameraCaptureSession? = null

  private var sensorOrientationDeg = 90
  private var frontFacing = false
  private var argbScratch = IntArray(0)
  private var sequence = 0L
  private var fpsWindowStartMs = 0L
  private var framesInWindow = 0
  private var currentFps = 0f

  fun updateFrameTransform(transform: VideoFrameTransform) {
    frameTransform = transform
  }

  @SuppressLint("MissingPermission")
  fun start(
    preferFront: Boolean,
    cameraIdHint: String = "",
    onFrame: (Bitmap) -> Unit,
  ): Boolean {
    stop()
    frameCallback = onFrame
    val mgr = cameraManager
    if (mgr == null) {
      _streamState.value = VideoStreamState.Error("Camera2 service unavailable")
      return false
    }

    val targetId = resolveCameraId(mgr, preferFront, cameraIdHint)
    if (targetId == null) {
      _streamState.value = VideoStreamState.Error("No matching phone camera detected")
      return false
    }

    return runCatching {
      val chars = mgr.getCameraCharacteristics(targetId)
      sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
      val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
      frontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT
      estimatedHorizontalFovDeg = computeHorizontalFovDeg(chars)

      val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
      val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
      val chosenSize =
        sizes
          ?.filter { it.width in 320..1280 && it.height in 240..720 }
          ?.minByOrNull { kotlin.math.abs(it.width * it.height - 640 * 480) }
          ?: sizes?.firstOrNull()
      val w = (chosenSize?.width ?: 640).coerceAtLeast(320)
      val h = (chosenSize?.height ?: 480).coerceAtLeast(240)

      val fpsRange =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
          ?.sortedWith(compareByDescending<Range<Int>> { it.upper <= 30 }.thenByDescending { it.upper })
          ?.firstOrNull()

      val thread = HandlerThread("AutopilotPhoneCam").apply { start() }
      val hdl = Handler(thread.looper)
      handlerThread = thread
      handler = hdl

      sequence = 0L
      framesInWindow = 0
      currentFps = 0f
      fpsWindowStartMs = System.currentTimeMillis()

      _streamState.value =
        VideoStreamState.WaitingForKeyframe(
          transport = VideoTransportType.NONE,
          detail = "Starting ${if (frontFacing) "Front" else "Rear"} Phone Camera (#$targetId)...",
        )

      val reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3)
      reader.setOnImageAvailableListener(
        { ir ->
          if (!isOpen.get()) return@setOnImageAvailableListener
          val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
          val startNs = System.nanoTime()
          try {
            val rawBmp = yuv420ToBitmap(img) ?: return@setOnImageAvailableListener
            val oriented = orientPhoneBitmap(rawBmp)
            if (oriented !== rawBmp) rawBmp.recycle()
            val transformed = VideoPipelineController.applyVideoTransform(oriented, frameTransform)
            if (transformed !== oriented) oriented.recycle()

            sequence++
            framesInWindow++
            val now = System.currentTimeMillis()
            val elapsed = now - fpsWindowStartMs
            if (elapsed >= 1000L) {
              currentFps = (framesInWindow * 1000f) / elapsed.toFloat()
              framesInWindow = 0
              fpsWindowStartMs = now
            }
            val decodeMs = (System.nanoTime() - startNs) / 1_000_000f
            _streamState.value =
              VideoStreamState.ActiveFrame(
                bitmap = transformed,
                sequence = sequence,
                metrics =
                  VideoMetrics(
                    fps = currentFps,
                    decodeLatencyMs = decodeMs,
                    frameWidth = transformed.width,
                    frameHeight = transformed.height,
                    framesDecoded = sequence,
                    transport = VideoTransportType.NONE,
                    codecHardwareInfo = "Camera2 #$targetId (${if (frontFacing) "Front" else "Rear"})",
                  ),
                isSyntheticHarness = false,
              )
            frameCallback?.invoke(transformed)
          } finally {
            runCatching { img.close() }
          }
        },
        hdl,
      )
      imageReader = reader
      isOpen.set(true)

      mgr.openCamera(
        targetId,
        object : CameraDevice.StateCallback() {
          override fun onOpened(camera: CameraDevice) {
            if (!isOpen.get()) {
              camera.close()
              return
            }
            cameraDevice = camera
            createPreviewSession(camera, reader, fpsRange, hdl)
          }

          override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            cameraDevice = null
            _streamState.value = VideoStreamState.Error("Phone camera disconnected")
          }

          override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            cameraDevice = null
            _streamState.value = VideoStreamState.Error("Phone camera error ($error)")
          }
        },
        hdl,
      )
      true
    }.getOrElse { err ->
      AutopilotLog.warn(SubsystemTag.VIDEO, "Phone camera start failed: ${err.message}")
      stop()
      _streamState.value = VideoStreamState.Error(err.message ?: "Camera permission or hardware error")
      false
    }
  }

  private fun createPreviewSession(
    camera: CameraDevice,
    reader: ImageReader,
    fpsRange: Range<Int>?,
    hdl: Handler,
  ) {
    runCatching {
      @Suppress("DEPRECATION")
      camera.createCaptureSession(
        listOf(reader.surface),
        object : CameraCaptureSession.StateCallback() {
          override fun onConfigured(session: CameraCaptureSession) {
            if (!isOpen.get()) {
              session.close()
              return
            }
            captureSession = session
            runCatching {
              val req =
                camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                  addTarget(reader.surface)
                  set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                  if (fpsRange != null) {
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                  }
                }
              session.setRepeatingRequest(req.build(), null, hdl)
            }.onFailure { err ->
              _streamState.value = VideoStreamState.Error("Camera capture request failed: ${err.message}")
            }
          }

          override fun onConfigureFailed(session: CameraCaptureSession) {
            _streamState.value = VideoStreamState.Error("Phone camera session configuration failed")
          }
        },
        hdl,
      )
    }.onFailure { err ->
      _streamState.value = VideoStreamState.Error("Camera session error: ${err.message}")
    }
  }

  private fun orientPhoneBitmap(src: Bitmap): Bitmap {
    val displayDeg = currentDisplayRotationDeg()
    val rotationDeg =
      if (frontFacing) {
        (360 - ((sensorOrientationDeg + displayDeg) % 360)) % 360
      } else {
        (sensorOrientationDeg - displayDeg + 360) % 360
      }
    if (rotationDeg == 0 && !frontFacing) return src
    val matrix = Matrix().apply {
      if (rotationDeg != 0) postRotate(rotationDeg.toFloat())
      if (frontFacing) postScale(-1f, 1f)
    }
    return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, false)
  }

  @Suppress("DEPRECATION")
  private fun currentDisplayRotationDeg(): Int {
    val rot =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        runCatching { context.display?.rotation }.getOrNull()
      } else {
        (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
      }
    return when (rot) {
      Surface.ROTATION_90 -> 90
      Surface.ROTATION_180 -> 180
      Surface.ROTATION_270 -> 270
      else -> 0
    }
  }

  private fun yuv420ToBitmap(image: Image): Bitmap? {
    if (image.planes.size < 3) return null
    val w = image.width
    val h = image.height
    if (w <= 0 || h <= 0) return null
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer
    val uBuf = uPlane.buffer
    val vBuf = vPlane.buffer

    val yStride = yPlane.rowStride
    val uStride = uPlane.rowStride
    val uPixStride = uPlane.pixelStride
    val vStride = vPlane.rowStride
    val vPixStride = vPlane.pixelStride

    val total = w * h
    if (argbScratch.size != total) {
      argbScratch = IntArray(total)
    }

    for (row in 0 until h) {
      val yOff = row * yStride
      val uvRow = row shr 1
      val uOff = uvRow * uStride
      val vOff = uvRow * vStride
      val outOff = row * w
      for (col in 0 until w) {
        val uvCol = col shr 1
        val y = (yBuf.get(yOff + col).toInt() and 0xFF) - 16
        val u = (uBuf.get(uOff + uvCol * uPixStride).toInt() and 0xFF) - 128
        val v = (vBuf.get(vOff + uvCol * vPixStride).toInt() and 0xFF) - 128
        val c = if (y < 0) 0 else y
        val r = ((298 * c + 409 * v + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * c + 516 * u + 128) shr 8).coerceIn(0, 255)
        argbScratch[outOff + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
    }
    return Bitmap.createBitmap(argbScratch, w, h, Bitmap.Config.ARGB_8888)
  }

  private fun resolveCameraId(
    mgr: CameraManager,
    preferFront: Boolean,
    hint: String,
  ): String? {
    val ids = runCatching { mgr.cameraIdList }.getOrNull() ?: return null
    if (hint.isNotBlank() && ids.contains(hint)) return hint
    val targetFacing =
      if (preferFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    return ids.firstOrNull { id ->
      runCatching { mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing }
        .getOrDefault(false)
    } ?: ids.firstOrNull()
  }

  fun stop() {
    isOpen.set(false)
    frameCallback = null
    runCatching { captureSession?.stopRepeating() }
    runCatching { captureSession?.close() }
    captureSession = null
    runCatching { cameraDevice?.close() }
    cameraDevice = null
    runCatching { imageReader?.close() }
    imageReader = null
    runCatching { handlerThread?.quitSafely() }
    handlerThread = null
    handler = null
    _streamState.value = VideoStreamState.Idle
  }

  override fun close() = stop()

  companion object {
    fun enumeratePhoneCameras(context: Context): List<PhoneCameraDescriptor> {
      val mgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
      return runCatching {
        mgr.cameraIdList.map { id ->
          val chars = mgr.getCameraCharacteristics(id)
          val facing = chars.get(CameraCharacteristics.LENS_FACING)
          val facingText =
            when (facing) {
              CameraCharacteristics.LENS_FACING_BACK -> "Rear"
              CameraCharacteristics.LENS_FACING_FRONT -> "Front"
              CameraCharacteristics.LENS_FACING_EXTERNAL -> "External"
              else -> "Camera"
            }
          PhoneCameraDescriptor(
            cameraId = id,
            label = "$facingText (#$id)",
            isFront = facing == CameraCharacteristics.LENS_FACING_FRONT,
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            horizontalFovDeg = computeHorizontalFovDeg(chars),
          )
        }
      }.getOrDefault(emptyList())
    }

    private fun computeHorizontalFovDeg(chars: CameraCharacteristics): Float {
      val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
      val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
      if (focals == null || focals.isEmpty() || sensorSize == null || focals[0] <= 0f) {
        return 66f
      }
      val rad = 2.0 * atan((sensorSize.width / (2.0 * focals[0])))
      return Math.toDegrees(rad).toFloat().coerceIn(35f, 130f)
    }
  }
}
