package com.autopilot.visionbenchmark

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.OpenableColumns
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class BenchmarkSourceMode(val label: String) {
  PHONE_CAMERA("Phone Camera"),
  VIDEO_FILE("Video File"),
}

@Serializable
data class VideoFileMetadata(
  val uriString: String,
  val displayName: String,
  val width: Int,
  val height: Int,
  val durationMs: Long,
  val rotationDeg: Int,
  val mimeType: String,
)

@Serializable
data class VideoPlaybackState(
  val selectedFile: VideoFileMetadata? = null,
  val isPlaying: Boolean = false,
  val isPaused: Boolean = false,
  val loopEnabled: Boolean = true,
  val playbackSpeed: Float = 1.0f,
  val positionMs: Long = 0L,
  val durationMs: Long = 0L,
)

/**
 * Universal SAF video file decoder supporting any Android MediaExtractor/MediaCodec container
 * (MP4, MKV, MOV, AVI, WebM, 3GP, M4V, TS). Outputs ImageReader YUV_420_888 frames synchronously
 * so it feeds AUTOPILOT's DegradationEngine -> OpenCV -> Codec -> Transmission -> CV Pipeline
 * identically to live Camera2 capture.
 */
class VideoFileBenchmarkSource(
  private val context: Context,
  private val fileMeta: VideoFileMetadata,
  private val initialLoop: Boolean = true,
  private val initialSpeed: Float = 1.0f,
  private val onFrame: (image: Image, timestampNs: Long, rotationDeg: Int, isFrontFacing: Boolean) -> Unit,
  private val onPositionUpdate: (positionMs: Long) -> Unit,
  private val onCompleted: () -> Unit,
  private val onError: (String) -> Unit,
) : BenchmarkVideoSource {

  override val sourceLabel: String
    get() = "Video File (${fileMeta.displayName})"

  private val running = AtomicBoolean(false)
  private val paused = AtomicBoolean(false)
  private val loopFlag = AtomicBoolean(initialLoop)
  @Volatile private var speed: Float = initialSpeed.coerceIn(0.25f, 2.0f)
  private val pendingSeekUs = AtomicLong(-1L)
  private var decodeThread: Thread? = null

  fun setPaused(isPaused: Boolean) {
    paused.set(isPaused)
  }

  fun setLoopEnabled(loop: Boolean) {
    loopFlag.set(loop)
  }

  fun setPlaybackSpeed(multiplier: Float) {
    speed = multiplier.coerceIn(0.25f, 2.0f)
  }

  fun seekToMs(ms: Long) {
    pendingSeekUs.set((ms.coerceAtLeast(0L)) * 1000L)
  }

  override fun start(): Boolean {
    if (running.get()) return true
    running.set(true)
    val t =
      Thread({ decodeLoop() }, "BenchmarkVideoFileDecoder").apply {
        isDaemon = true
      }
    decodeThread = t
    t.start()
    return true
  }

  private fun decodeLoop() {
    val uri = Uri.parse(fileMeta.uriString)
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    var reader: ImageReader? = null
    var readerThread: HandlerThread? = null

    try {
      extractor.setDataSource(context, uri, null)
      val trackIdx =
        (0 until extractor.trackCount).firstOrNull { idx ->
          extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: run {
          onError("No video track found in ${fileMeta.displayName}")
          return
        }

      extractor.selectTrack(trackIdx)
      val format = extractor.getTrackFormat(trackIdx)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
        onError("Missing video MIME type in ${fileMeta.displayName}")
        return
      }
      val w = format.getInteger(MediaFormat.KEY_WIDTH).coerceIn(64, 3840)
      val h = format.getInteger(MediaFormat.KEY_HEIGHT).coerceIn(64, 2160)
      val rotDeg =
        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
          format.getInteger(MediaFormat.KEY_ROTATION)
        } else {
          fileMeta.rotationDeg
        }

      val ht = HandlerThread("BenchmarkVideoImageReader").apply { start() }
      readerThread = ht
      var frameDeliveredLatch = CountDownLatch(1)
      val r = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3)
      r.setOnImageAvailableListener(
        { ir ->
          val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
          try {
            if (running.get()) {
              onFrame(img, SystemClock.elapsedRealtimeNanos(), rotDeg, false)
            }
          } finally {
            runCatching { img.close() }
            frameDeliveredLatch.countDown()
          }
        },
        Handler(ht.looper),
      )
      reader = r

      val mc = MediaCodec.createDecoderByType(mime)
      mc.configure(format, r.surface, null, 0)
      mc.start()
      codec = mc

      val info = MediaCodec.BufferInfo()
      var inputDone = false
      var firstPtsUs = -1L
      var wallBaseNs = System.nanoTime()

      while (running.get()) {
        if (paused.get()) {
          Thread.sleep(25L)
          // Reset wall pacing base after pause so playback doesn't rush forward
          firstPtsUs = -1L
          continue
        }

        val seekTarget = pendingSeekUs.getAndSet(-1L)
        if (seekTarget >= 0L) {
          extractor.seekTo(seekTarget, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
          runCatching { mc.flush() }
          inputDone = false
          firstPtsUs = -1L
          onPositionUpdate(seekTarget / 1000L)
        }

        if (!inputDone) {
          val inIdx = mc.dequeueInputBuffer(10_000L)
          if (inIdx >= 0) {
            val inBuf: ByteBuffer? = mc.getInputBuffer(inIdx)
            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
            if (sampleSize < 0) {
              mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              mc.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
              extractor.advance()
            }
          }
        }

        val outIdx = mc.dequeueOutputBuffer(info, 10_000L)
        if (outIdx >= 0) {
          val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
          val render = info.size > 0 && !isEos
          if (render) {
            // Pace output to real-time / playbackSpeed
            val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
            if (firstPtsUs < 0L) {
              firstPtsUs = ptsUs
              wallBaseNs = System.nanoTime()
            } else {
              val expectedElapsedNs = (((ptsUs - firstPtsUs) * 1000L) / speed).toLong()
              val actualElapsedNs = System.nanoTime() - wallBaseNs
              val waitMs = ((expectedElapsedNs - actualElapsedNs) / 1_000_000L).coerceIn(0L, 120L)
              if (waitMs > 1L) Thread.sleep(waitMs)
            }
            frameDeliveredLatch = CountDownLatch(1)
            mc.releaseOutputBuffer(outIdx, true)
            frameDeliveredLatch.await(150L, TimeUnit.MILLISECONDS)
            onPositionUpdate(ptsUs / 1000L)
          } else {
            mc.releaseOutputBuffer(outIdx, false)
          }

          if (isEos) {
            if (loopFlag.get() && running.get()) {
              extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
              runCatching { mc.flush() }
              inputDone = false
              firstPtsUs = -1L
              onPositionUpdate(0L)
            } else {
              onCompleted()
              break
            }
          }
        } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
          Thread.sleep(10L)
        }
      }
    } catch (t: Throwable) {
      AutopilotLog.error(SubsystemTag.VIDEO, "Video file decoder error: ${t.message}")
      if (running.get()) {
        onError(t.message ?: "Unable to decode video file ${fileMeta.displayName}")
      }
    } finally {
      running.set(false)
      runCatching { codec?.stop() }
      runCatching { codec?.release() }
      runCatching { reader?.close() }
      runCatching { readerThread?.quitSafely() }
      runCatching { extractor.release() }
    }
  }

  override fun stop() {
    running.set(false)
    decodeThread?.interrupt()
    runCatching { decodeThread?.join(500L) }
    decodeThread = null
  }

  override fun close() = stop()

  companion object {
    fun probeMetadata(context: Context, uri: Uri): VideoFileMetadata? {
      return runCatching {
        val name = resolveDisplayName(context, uri) ?: "video_clip.mp4"
        val retriever = MediaMetadataRetriever()
        try {
          retriever.setDataSource(context, uri)
          val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 640
          val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 480
          val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
          val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
          val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: "video/*"
          VideoFileMetadata(
            uriString = uri.toString(),
            displayName = name,
            width = w,
            height = h,
            durationMs = dur,
            rotationDeg = rot,
            mimeType = mime,
          )
        } finally {
          runCatching { retriever.release() }
        }
      }.getOrNull()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
      runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
          if (c.moveToFirst()) return c.getString(0)
        }
      }
      return uri.lastPathSegment?.substringAfterLast('/')
    }
  }
}
