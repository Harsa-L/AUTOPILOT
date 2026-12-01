package com.autopilot.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.autopilot.core.common.AutopilotDispatchers
import com.autopilot.core.common.AutopilotLog
import com.autopilot.core.common.SubsystemTag
import com.autopilot.drone.protocolapi.VideoTransportType
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure chunk-level JPEG SOI (FF D8) .. EOI (FF D9) extractor for HTTP MJPEG multipart streams
 * and raw TCP/UDP JPEG cameras. Unit-testable without sockets.
 */
class JpegBoundaryExtractor {
  private var buffer = ByteArray(16384)
  private var size = 0

  fun feed(chunk: ByteArray, length: Int = chunk.size, onJpegFrame: (ByteArray) -> Unit) {
    if (length <= 0) return
    ensureCapacity(size + length)
    System.arraycopy(chunk, 0, buffer, size, length)
    size += length

    var searchFrom = 0
    while (true) {
      val soi = findMarker(0xD8, searchFrom)
      if (soi < 0) {
        // Keep trailing 0xFF byte if chunk ended right before D8
        if (size > 0 && buffer[size - 1] == 0xFF.toByte()) {
          buffer[0] = 0xFF.toByte()
          size = 1
        } else {
          size = 0
        }
        return
      }
      val eoi = findMarker(0xD9, soi + 2)
      if (eoi < 0) {
        if (soi > 0) {
          val rem = size - soi
          System.arraycopy(buffer, soi, buffer, 0, rem)
          size = rem
        }
        return
      }
      val frameEnd = eoi + 2
      val frameLen = frameEnd - soi
      if (frameLen > 64) {
        val frame = ByteArray(frameLen)
        System.arraycopy(buffer, soi, frame, 0, frameLen)
        onJpegFrame(frame)
      }
      searchFrom = frameEnd
      if (searchFrom >= size) {
        size = 0
        return
      }
    }
  }

  fun reset() {
    size = 0
  }

  private fun findMarker(secondByte: Int, startIdx: Int): Int {
    val limit = size - 1
    var i = startIdx.coerceAtLeast(0)
    while (i < limit) {
      if ((buffer[i].toInt() and 0xFF) == 0xFF && (buffer[i + 1].toInt() and 0xFF) == secondByte) {
        return i
      }
      i++
    }
    return -1
  }

  private fun ensureCapacity(needed: Int) {
    if (needed <= buffer.size) return
    if (needed > MAX_BUFFER_BYTES) {
      // Drop oldest unframed garbage safely
      size = 0
      return
    }
    val nextCap = maxOf(buffer.size * 2, needed)
    val next = ByteArray(nextCap)
    if (size > 0) System.arraycopy(buffer, 0, next, 0, size)
    buffer = next
  }

  companion object {
    private const val MAX_BUFFER_BYTES = 2 * 1024 * 1024
  }
}

/**
 * Multi-protocol Remote IP / Wi-Fi Camera receiver supporting:
 * - RTSP (TCP interleaved RTP & UDP fallback) for H.264, H.265, and MJPEG
 * - HTTP MJPEG (`multipart/x-mixed-replace`) & single-frame JPEG snapshot polling
 * - Raw UDP JPEG / Annex-B H.264 listeners
 */
class RemoteCameraStreamSource(
  private val scope: CoroutineScope,
  private val dispatchers: AutopilotDispatchers,
) : AutoCloseable {

  private val _streamState = MutableStateFlow<VideoStreamState>(VideoStreamState.Idle)
  val streamState: StateFlow<VideoStreamState> = _streamState.asStateFlow()

  @Volatile private var frameTransform: VideoFrameTransform = VideoFrameTransform()
  private var streamJob: Job? = null
  private var annexBDecoder: AnnexBVideoDecoder? = null

  private var sequence = 0L
  private var fpsWindowStartMs = 0L
  private var framesInWindow = 0
  private var currentFps = 0f

  fun updateFrameTransform(transform: VideoFrameTransform) {
    frameTransform = transform
  }

  fun start(
    profile: CameraSourceProfile,
    onFrame: (Bitmap) -> Unit,
  ) {
    stop()
    val url = profile.remoteUrl.trim()
    if (url.isBlank()) {
      _streamState.value = VideoStreamState.Error("Enter an RTSP, HTTP MJPEG, or UDP camera URL")
      return
    }

    val effectiveProtocol = resolveProtocol(url, profile.protocolHint)
    sequence = 0L
    framesInWindow = 0
    currentFps = 0f
    fpsWindowStartMs = System.currentTimeMillis()

    _streamState.value =
      VideoStreamState.WaitingForKeyframe(
        transport = VideoTransportType.RTSP_MJPEG,
        detail = "Connecting ${profile.displayName} ($effectiveProtocol)...",
      )

    streamJob =
      scope.launch(dispatchers.io) {
        when (effectiveProtocol) {
          RemoteCameraProtocolHint.HTTP_MJPEG -> runHttpMjpegLoop(url, profile.displayName, onFrame)
          RemoteCameraProtocolHint.RTSP -> runRtspLoop(url, profile.displayName, onFrame)
          RemoteCameraProtocolHint.UDP_STREAM,
          RemoteCameraProtocolHint.AUTO -> runUdpStreamLoop(url, profile.displayName, onFrame)
        }
      }
  }

  private suspend fun runHttpMjpegLoop(
    rawUrl: String,
    camLabel: String,
    onFrame: (Bitmap) -> Unit,
  ) {
    val extractor = JpegBoundaryExtractor()
    while (currentCoroutineContext().isActive) {
      var conn: HttpURLConnection? = null
      try {
        val parsed = URL(rawUrl)
        conn =
          (parsed.openConnection() as HttpURLConnection).apply {
            connectTimeout = 4500
            readTimeout = 5000
            requestMethod = "GET"
            setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*")
            parsed.userInfo?.takeIf { it.contains(":") }?.let { creds ->
              val encoded = Base64.encodeToString(creds.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
              setRequestProperty("Authorization", "Basic $encoded")
            }
          }
        conn.connect()
        val code = conn.responseCode
        if (code !in 200..299) {
          _streamState.value = VideoStreamState.Error("$camLabel HTTP $code")
          delay(1500L)
          continue
        }
        val contentType = conn.contentType?.lowercase().orEmpty()
        val input = BufferedInputStream(conn.inputStream, 32768)
        if (contentType.startsWith("image/jpeg") || !contentType.contains("multipart")) {
          // Read single JPEG snapshot and poll smoothly if stream closes
          val singleBytes = input.readBytes()
          if (singleBytes.isNotEmpty()) {
            decodeJpegBytesAndEmit(singleBytes, "$camLabel (HTTP Snapshot)", onFrame)
            // Keep polling snapshot endpoint
            while (currentCoroutineContext().isActive) {
              delay(60L)
              val snapConn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                parsed.userInfo?.takeIf { it.contains(":") }?.let { creds ->
                  val enc = Base64.encodeToString(creds.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
                  setRequestProperty("Authorization", "Basic $enc")
                }
              }
              try {
                if (snapConn.responseCode in 200..299) {
                  val bytes = snapConn.inputStream.use { it.readBytes() }
                  decodeJpegBytesAndEmit(bytes, "$camLabel (HTTP Snapshot)", onFrame)
                }
              } finally {
                snapConn.disconnect()
              }
            }
          }
        }
        extractor.reset()
        val chunk = ByteArray(16384)
        while (currentCoroutineContext().isActive) {
          val n = input.read(chunk)
          if (n <= 0) break
          extractor.feed(chunk, n) { jpeg ->
            decodeJpegBytesAndEmit(jpeg, "$camLabel (HTTP MJPEG)", onFrame)
          }
        }
      } catch (t: Throwable) {
        if (!currentCoroutineContext().isActive) break
        _streamState.value = VideoStreamState.Error("$camLabel: ${t.message ?: "HTTP connection lost"}")
        delay(1500L)
      } finally {
        runCatching { conn?.disconnect() }
      }
    }
  }

  private suspend fun runRtspLoop(
    rawUrl: String,
    camLabel: String,
    onFrame: (Bitmap) -> Unit,
  ) {
    val uri = runCatching { URI(rawUrl) }.getOrNull()
    val host = uri?.host
    if (host.isNullOrBlank()) {
      _streamState.value = VideoStreamState.Error("$camLabel: Invalid RTSP URL")
      return
    }
    val port = if ((uri.port) > 0) uri.port else 554
    val cleanUri =
      buildString {
        append("rtsp://")
        append(host)
        append(":")
        append(port)
        append(uri.rawPath?.takeIf { it.isNotBlank() } ?: "/")
        uri.rawQuery?.let { append("?").append(it) }
      }
    val userInfoParts =
      uri.userInfo?.takeIf { it.contains(":") }?.let { creds ->
        val idx = creds.indexOf(':')
        creds.substring(0, idx) to creds.substring(idx + 1)
      }
    var activeDigestChallenge: RtspDigestAuth.DigestChallenge? = null
    val basicAuthHeader =
      userInfoParts?.let { (u, p) ->
        "Basic " + Base64.encodeToString("$u:$p".toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
      }

    while (currentCoroutineContext().isActive) {
      var socket: Socket? = null
      var udpRtpSocket: DatagramSocket? = null
      try {
        socket = Socket().apply {
          soTimeout = 5000
          tcpNoDelay = true
          connect(InetSocketAddress(host, port), 4500)
        }
        val input = BufferedInputStream(socket.getInputStream(), 65536)
        val output = socket.getOutputStream()
        var cseq = 1

        fun sendRawRtsp(
          method: String,
          target: String,
          extraHeaders: Map<String, String> = emptyMap(),
          authOverride: String? = null,
        ): RtspResponse {
          val resolvedAuth =
            authOverride
              ?: activeDigestChallenge?.let { ch ->
                userInfoParts?.let { (u, p) ->
                  RtspDigestAuth.buildDigestHeader(ch, u, p, method, target)
                }
              }
              ?: basicAuthHeader
          val req =
            buildString {
              append("$method $target RTSP/1.0\r\n")
              append("CSeq: ${cseq++}\r\n")
              append("User-Agent: AUTOPILOT-FPV/1.0\r\n")
              resolvedAuth?.let { append("Authorization: $it\r\n") }
              extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
              append("\r\n")
            }
          output.write(req.toByteArray(StandardCharsets.US_ASCII))
          output.flush()
          return readRtspResponse(input)
        }

        fun sendRtsp(method: String, target: String, extraHeaders: Map<String, String> = emptyMap()): RtspResponse {
          var resp = sendRawRtsp(method, target, extraHeaders)
          if (resp.statusCode == 401 && userInfoParts != null) {
            val challengeHeader = resp.headers["www-authenticate"].orEmpty()
            val parsedDigest = RtspDigestAuth.parseDigestChallenge(challengeHeader)
            if (parsedDigest != null) {
              activeDigestChallenge = parsedDigest
              val digestAuth =
                RtspDigestAuth.buildDigestHeader(
                  challenge = parsedDigest,
                  username = userInfoParts.first,
                  password = userInfoParts.second,
                  method = method,
                  digestUri = target,
                )
              resp = sendRawRtsp(method, target, extraHeaders, authOverride = digestAuth)
            } else if (challengeHeader.startsWith("Basic", ignoreCase = true) && basicAuthHeader != null) {
              resp = sendRawRtsp(method, target, extraHeaders, authOverride = basicAuthHeader)
            }
          }
          return resp
        }

        sendRtsp("OPTIONS", cleanUri)
        val descResp = sendRtsp("DESCRIBE", cleanUri, mapOf("Accept" to "application/sdp"))
        if (descResp.statusCode !in 200..299) {
          _streamState.value = VideoStreamState.Error("$camLabel RTSP DESCRIBE ${descResp.statusCode}")
          delay(1500L)
          continue
        }

        val sdp = parseSdpVideoInfo(descResp.body, cleanUri)
        val isHevc = sdp.codec.equals("H265", true) || sdp.codec.equals("HEVC", true)
        val isMjpeg = sdp.codec.equals("JPEG", true) || sdp.payloadType == 26
        annexBDecoder?.release()
        annexBDecoder = if (!isMjpeg) AnnexBVideoDecoder(isHevc = isHevc) else null

        var setupResp =
          sendRtsp(
            "SETUP",
            sdp.controlUrl,
            mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"),
          )
        var useUdp = false
        if (setupResp.statusCode == 461) {
          val rtpSock = DatagramSocket(0).apply { soTimeout = 4000 }
          udpRtpSocket = rtpSock
          val rtpPort = rtpSock.localPort
          setupResp =
            sendRtsp(
              "SETUP",
              sdp.controlUrl,
              mapOf("Transport" to "RTP/AVP;unicast;client_port=$rtpPort-${rtpPort + 1}"),
            )
          useUdp = setupResp.statusCode in 200..299
        }
        if (setupResp.statusCode !in 200..299) {
          _streamState.value = VideoStreamState.Error("$camLabel RTSP SETUP ${setupResp.statusCode}")
          delay(1500L)
          continue
        }

        val sessionId = setupResp.headers["session"]?.substringBefore(";")?.trim()
        val playHeaders =
          buildMap {
            sessionId?.let { put("Session", it) }
            put("Range", "npt=0.000-")
          }
        val playResp = sendRtsp("PLAY", cleanUri, playHeaders)
        if (playResp.statusCode !in 200..299) {
          _streamState.value = VideoStreamState.Error("$camLabel RTSP PLAY ${playResp.statusCode}")
          delay(1500L)
          continue
        }

        // Seed SPS/PPS/VPS if provided in SDP
        sdp.csdAnnexB?.let { csd ->
          annexBDecoder?.decodeAccessUnit(csd, 0L)
        }

        val fuBuffer = ByteArrayOutputStream(65536)
        val rtpJpegDepacketizer = RtpJpegDepacketizer()
        var lastKeepaliveMs = System.currentTimeMillis()
        val udpBuf = ByteArray(8192)

        while (currentCoroutineContext().isActive) {
          val now = System.currentTimeMillis()
          if (sessionId != null && now - lastKeepaliveMs > 18_000L) {
            lastKeepaliveMs = now
            runCatching {
              val kaAuth =
                activeDigestChallenge?.let { ch ->
                  userInfoParts?.let { (u, p) ->
                    RtspDigestAuth.buildDigestHeader(ch, u, p, "GET_PARAMETER", cleanUri)
                  }
                } ?: basicAuthHeader
              val ka =
                buildString {
                  append("GET_PARAMETER $cleanUri RTSP/1.0\r\nCSeq: ${cseq++}\r\nSession: $sessionId\r\n")
                  kaAuth?.let { append("Authorization: $it\r\n") }
                  append("\r\n")
                }
              output.write(ka.toByteArray(StandardCharsets.US_ASCII))
              output.flush()
            }
          }

          val rtpPayload: ByteArray =
            if (useUdp && udpRtpSocket != null) {
              val pkt = DatagramPacket(udpBuf, udpBuf.size)
              udpRtpSocket.receive(pkt)
              udpBuf.copyOf(pkt.length)
            } else {
              val b0 = input.read()
              if (b0 < 0) break
              if (b0 != '$'.code) continue
              val ch = input.read()
              val lenHi = input.read()
              val lenLo = input.read()
              if (ch < 0 || lenHi < 0 || lenLo < 0) break
              val pktLen = ((lenHi and 0xFF) shl 8) or (lenLo and 0xFF)
              val pkt = readExact(input, pktLen) ?: break
              if (ch != 0) continue // Ignore RTCP on ch=1
              pkt
            }

          if (rtpPayload.size < 12) continue
          val marker = (rtpPayload[1].toInt() and 0x80) != 0
          val csrcCount = rtpPayload[0].toInt() and 0x0F
          var off = 12 + csrcCount * 4
          val hasExt = (rtpPayload[0].toInt() and 0x10) != 0
          if (hasExt && off + 4 <= rtpPayload.size) {
            val extWords = ((rtpPayload[off + 2].toInt() and 0xFF) shl 8) or (rtpPayload[off + 3].toInt() and 0xFF)
            off += 4 + extWords * 4
          }
          if (off >= rtpPayload.size) continue
          val body = rtpPayload.copyOfRange(off, rtpPayload.size)

          if (isMjpeg) {
            val reconstructedJpg = rtpJpegDepacketizer.pushRtpPayload(body, marker)
            if (reconstructedJpg != null) {
              decodeJpegBytesAndEmit(reconstructedJpg, "$camLabel (RTSP MJPEG)", onFrame)
            }
          } else {
            val nalUs = depacketizeRtpVideo(body, marker, isHevc, fuBuffer)
            for (nal in nalUs) {
              val startNs = System.nanoTime()
              val bmp = annexBDecoder?.decodeAccessUnit(nal, System.nanoTime() / 1000L)
              if (bmp != null) {
                emitDecodedBitmap(bmp, startNs, VideoTransportType.RTSP_H264, "$camLabel (RTSP)", onFrame)
              }
            }
          }
        }
      } catch (t: Throwable) {
        if (!currentCoroutineContext().isActive) break
        _streamState.value = VideoStreamState.Error("$camLabel RTSP: ${t.message ?: "disconnected"}")
        delay(1500L)
      } finally {
        runCatching { socket?.close() }
        runCatching { udpRtpSocket?.close() }
      }
    }
  }

  private suspend fun runUdpStreamLoop(
    rawUrl: String,
    camLabel: String,
    onFrame: (Bitmap) -> Unit,
  ) {
    val port =
      runCatching {
        val u = URI(if (rawUrl.contains("://")) rawUrl else "udp://$rawUrl")
        if (u.port > 0) u.port else rawUrl.substringAfterLast(":").toIntOrNull() ?: 8080
      }.getOrDefault(8080)

    var sock: DatagramSocket? = null
    val extractor = JpegBoundaryExtractor()
    annexBDecoder?.release()
    annexBDecoder = AnnexBVideoDecoder(isHevc = false)
    try {
      sock = DatagramSocket(port).apply { soTimeout = 2500 }
      val buf = ByteArray(65536)
      val pkt = DatagramPacket(buf, buf.size)
      while (currentCoroutineContext().isActive) {
        runCatching { sock.receive(pkt) }.onSuccess {
          val data = buf.copyOf(pkt.length)
          if (data.size > 4 && (data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xFF) == 0xD8) {
            decodeJpegBytesAndEmit(data, "$camLabel (UDP JPEG:$port)", onFrame)
          } else if (data.size > 4 && data[0] == 0.toByte() && data[1] == 0.toByte()) {
            val startNs = System.nanoTime()
            val bmp = annexBDecoder?.decodeAccessUnit(data, System.nanoTime() / 1000L)
            if (bmp != null) {
              emitDecodedBitmap(bmp, startNs, VideoTransportType.RAW_UDP_H264, "$camLabel (UDP H.264:$port)", onFrame)
            }
          } else {
            extractor.feed(data, data.size) { jpeg ->
              decodeJpegBytesAndEmit(jpeg, "$camLabel (UDP MJPEG:$port)", onFrame)
            }
          }
        }
      }
    } catch (t: Throwable) {
      if (currentCoroutineContext().isActive) {
        _streamState.value = VideoStreamState.Error("$camLabel UDP:$port: ${t.message}")
      }
    } finally {
      runCatching { sock?.close() }
    }
  }

  private fun decodeJpegBytesAndEmit(
    jpeg: ByteArray,
    codecInfo: String,
    onFrame: (Bitmap) -> Unit,
  ) {
    val startNs = System.nanoTime()
    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
    val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return
    emitDecodedBitmap(raw, startNs, VideoTransportType.RTSP_MJPEG, codecInfo, onFrame)
  }

  private fun emitDecodedBitmap(
    rawBitmap: Bitmap,
    startNs: Long,
    transport: VideoTransportType,
    codecInfo: String,
    onFrame: (Bitmap) -> Unit,
  ) {
    val transformed = VideoPipelineController.applyVideoTransform(rawBitmap, frameTransform)
    if (transformed !== rawBitmap) rawBitmap.recycle()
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
            transport = transport,
            codecHardwareInfo = codecInfo,
          ),
        isSyntheticHarness = false,
      )
    onFrame(transformed)
  }

  private fun depacketizeRtpVideo(
    payload: ByteArray,
    marker: Boolean,
    isHevc: Boolean,
    fuBuffer: ByteArrayOutputStream,
  ): List<ByteArray> {
    if (payload.isEmpty()) return emptyList()
    val out = ArrayList<ByteArray>(2)
    if (!isHevc) {
      val hdr = payload[0].toInt() and 0xFF
      val type = hdr and 0x1F
      when (type) {
        in 1..23 -> {
          val unit = ByteArray(4 + payload.size)
          unit[3] = 1
          System.arraycopy(payload, 0, unit, 4, payload.size)
          out.add(unit)
        }
        24 -> {
          // STAP-A
          var pos = 1
          while (pos + 2 <= payload.size) {
            val nalLen = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
            pos += 2
            if (nalLen <= 0 || pos + nalLen > payload.size) break
            val unit = ByteArray(4 + nalLen)
            unit[3] = 1
            System.arraycopy(payload, pos, unit, 4, nalLen)
            out.add(unit)
            pos += nalLen
          }
        }
        28 -> {
          // FU-A
          if (payload.size < 2) return out
          val fuHeader = payload[1].toInt() and 0xFF
          val start = (fuHeader and 0x80) != 0
          val end = (fuHeader and 0x40) != 0
          val nalType = fuHeader and 0x1F
          val reconstructedHdr = ((hdr and 0xE0) or nalType).toByte()
          if (start) {
            fuBuffer.reset()
            fuBuffer.write(byteArrayOf(0, 0, 0, 1, reconstructedHdr))
          }
          if (fuBuffer.size() > 0) {
            fuBuffer.write(payload, 2, payload.size - 2)
            if (end || marker) {
              out.add(fuBuffer.toByteArray())
              fuBuffer.reset()
            }
          }
        }
      }
    } else {
      if (payload.size < 2) return out
      val nalType = (payload[0].toInt() shr 1) and 0x3F
      when (nalType) {
        49 -> {
          // HEVC FU
          if (payload.size < 3) return out
          val fuHdr = payload[2].toInt() and 0xFF
          val start = (fuHdr and 0x80) != 0
          val end = (fuHdr and 0x40) != 0
          val origType = fuHdr and 0x3F
          if (start) {
            fuBuffer.reset()
            fuBuffer.write(byteArrayOf(0, 0, 0, 1))
            fuBuffer.write(((payload[0].toInt() and 0x81) or (origType shl 1)))
            fuBuffer.write(payload[1].toInt() and 0xFF)
          }
          if (fuBuffer.size() > 0) {
            fuBuffer.write(payload, 3, payload.size - 3)
            if (end || marker) {
              out.add(fuBuffer.toByteArray())
              fuBuffer.reset()
            }
          }
        }
        48 -> {
          // HEVC AP
          var pos = 2
          while (pos + 2 <= payload.size) {
            val nalLen = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
            pos += 2
            if (nalLen <= 0 || pos + nalLen > payload.size) break
            val unit = ByteArray(4 + nalLen)
            unit[3] = 1
            System.arraycopy(payload, pos, unit, 4, nalLen)
            out.add(unit)
            pos += nalLen
          }
        }
        else -> {
          val unit = ByteArray(4 + payload.size)
          unit[3] = 1
          System.arraycopy(payload, 0, unit, 4, payload.size)
          out.add(unit)
        }
      }
    }
    return out
  }

  private data class RtspResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: String,
  )

  private data class SdpVideoInfo(
    val codec: String,
    val payloadType: Int,
    val controlUrl: String,
    val csdAnnexB: ByteArray?,
  )

  private fun readRtspResponse(input: InputStream): RtspResponse {
    val headerBuf = ByteArrayOutputStream(1024)
    var prev3 = 0
    var prev2 = 0
    var prev1 = 0
    while (true) {
      val b = input.read()
      if (b < 0) break
      headerBuf.write(b)
      if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
      prev3 = prev2
      prev2 = prev1
      prev1 = b
      if (headerBuf.size() > 16384) break
    }
    val rawHeader = headerBuf.toString(StandardCharsets.US_ASCII.name())
    val lines = rawHeader.split("\r\n")
    val statusCode = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
    val headers = HashMap<String, String>()
    for (line in lines.drop(1)) {
      val idx = line.indexOf(':')
      if (idx > 0) {
        headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
      }
    }
    val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 128 * 1024) ?: 0
    val body =
      if (contentLen > 0) {
        readExact(input, contentLen)?.toString(StandardCharsets.UTF_8).orEmpty()
      } else ""
    return RtspResponse(statusCode, headers, body)
  }

  private fun readExact(input: InputStream, count: Int): ByteArray? {
    val out = ByteArray(count)
    var read = 0
    while (read < count) {
      val n = input.read(out, read, count - read)
      if (n <= 0) return null
      read += n
    }
    return out
  }

  private fun parseSdpVideoInfo(sdp: String, baseUri: String): SdpVideoInfo {
    var inVideo = false
    var codec = "H264"
    var pt = 96
    var control = "$baseUri/trackID=0"
    val csdList = mutableListOf<ByteArray>()

    sdp.lines().forEach { rawLine ->
      val line = rawLine.trim()
      when {
        line.startsWith("m=video") -> {
          inVideo = true
          pt = line.split(" ").lastOrNull()?.toIntOrNull() ?: 96
          if (pt == 26) codec = "JPEG"
        }
        line.startsWith("m=") -> inVideo = false
        inVideo && line.startsWith("a=rtpmap:") -> {
          val right = line.substringAfter(" ")
          codec = right.substringBefore("/").uppercase()
        }
        inVideo && line.startsWith("a=control:") -> {
          val ctrl = line.substringAfter("a=control:").trim()
          control =
            if (ctrl.startsWith("rtsp://")) ctrl
            else baseUri.trimEnd('/') + "/" + ctrl.trimStart('/')
        }
        inVideo && line.contains("sprop-parameter-sets=") -> {
          val params = line.substringAfter("sprop-parameter-sets=").substringBefore(";").trim()
          params.split(",").forEach { b64 ->
            runCatching { Base64.decode(b64.trim(), Base64.DEFAULT) }.getOrNull()?.let { nal ->
              if (nal.isNotEmpty()) csdList.add(byteArrayOf(0, 0, 0, 1) + nal)
            }
          }
        }
      }
    }
    val combinedCsd =
      if (csdList.isNotEmpty()) {
        val total = csdList.sumOf { it.size }
        ByteArray(total).also { arr ->
          var p = 0
          csdList.forEach { part ->
            System.arraycopy(part, 0, arr, p, part.size)
            p += part.size
          }
        }
      } else null
    return SdpVideoInfo(codec, pt, control, combinedCsd)
  }

  private fun resolveProtocol(url: String, hint: RemoteCameraProtocolHint): RemoteCameraProtocolHint {
    if (hint != RemoteCameraProtocolHint.AUTO) return hint
    val lower = url.lowercase()
    return when {
      lower.startsWith("rtsp://") -> RemoteCameraProtocolHint.RTSP
      lower.startsWith("http://") || lower.startsWith("https://") -> RemoteCameraProtocolHint.HTTP_MJPEG
      lower.startsWith("udp://") -> RemoteCameraProtocolHint.UDP_STREAM
      else -> RemoteCameraProtocolHint.HTTP_MJPEG
    }
  }

  fun stop() {
    streamJob?.cancel()
    streamJob = null
    annexBDecoder?.release()
    annexBDecoder = null
    _streamState.value = VideoStreamState.Idle
  }

  override fun close() = stop()
}
