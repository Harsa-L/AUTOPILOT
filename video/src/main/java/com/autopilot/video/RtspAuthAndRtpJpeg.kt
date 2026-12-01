package com.autopilot.video

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin RFC 2617 / 7617 RTSP Digest & Basic authentication challenge responder.
 * Keeps credentials strictly in memory during active RTSP sessions.
 */
object RtspDigestAuth {

  data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val qop: String?,
    val opaque: String?,
    val algorithm: String,
  )

  private val nonceCounter = AtomicInteger(1)

  fun parseDigestChallenge(wwwAuthenticateHeader: String): DigestChallenge? {
    val trimmed = wwwAuthenticateHeader.trim()
    if (!trimmed.startsWith("Digest ", ignoreCase = true)) return null
    val body = trimmed.substringAfter(" ", "").trim()
    val params = parseAuthParams(body)
    val realm = params["realm"] ?: return null
    val nonce = params["nonce"] ?: return null
    return DigestChallenge(
      realm = realm,
      nonce = nonce,
      qop = params["qop"],
      opaque = params["opaque"],
      algorithm = params["algorithm"] ?: "MD5",
    )
  }

  fun buildDigestHeader(
    challenge: DigestChallenge,
    username: String,
    password: String,
    method: String,
    digestUri: String,
    cnonceOverride: String? = null,
    ncOverride: String? = null,
  ): String {
    val useSha256 = challenge.algorithm.equals("SHA-256", ignoreCase = true)
    val hashAlg = if (useSha256) "SHA-256" else "MD5"
    val ha1 = hashHex("$username:${challenge.realm}:$password", hashAlg)
    val ha2 = hashHex("$method:$digestUri", hashAlg)

    val qopToken =
      challenge.qop
        ?.split(",")
        ?.map { it.trim() }
        ?.firstOrNull { it.equals("auth", ignoreCase = true) }

    val nc = ncOverride ?: "%08x".format(nonceCounter.getAndIncrement())
    val cnonce = cnonceOverride ?: hashHex("${System.nanoTime()}-$nc", "MD5").take(16)

    val response =
      if (qopToken != null) {
        hashHex("$ha1:${challenge.nonce}:$nc:$cnonce:$qopToken:$ha2", hashAlg)
      } else {
        hashHex("$ha1:${challenge.nonce}:$ha2", hashAlg)
      }

    return buildString {
      append("Digest ")
      append("username=\"").append(username).append("\", ")
      append("realm=\"").append(challenge.realm).append("\", ")
      append("nonce=\"").append(challenge.nonce).append("\", ")
      append("uri=\"").append(digestUri).append("\", ")
      if (!challenge.algorithm.equals("MD5", ignoreCase = true)) {
        append("algorithm=").append(challenge.algorithm).append(", ")
      }
      if (qopToken != null) {
        append("qop=").append(qopToken).append(", ")
        append("nc=").append(nc).append(", ")
        append("cnonce=\"").append(cnonce).append("\", ")
      }
      challenge.opaque?.let { append("opaque=\"").append(it).append("\", ") }
      append("response=\"").append(response).append("\"")
    }
  }

  private fun parseAuthParams(raw: String): Map<String, String> {
    val map = LinkedHashMap<String, String>()
    var i = 0
    while (i < raw.length) {
      while (i < raw.length && (raw[i] == ',' || raw[i].isWhitespace())) i++
      if (i >= raw.length) break
      val eq = raw.indexOf('=', i)
      if (eq <= i) break
      val key = raw.substring(i, eq).trim().lowercase()
      var vStart = eq + 1
      while (vStart < raw.length && raw[vStart].isWhitespace()) vStart++
      if (vStart >= raw.length) break
      val value: String
      if (raw[vStart] == '"') {
        vStart++
        val close = raw.indexOf('"', vStart)
        if (close < 0) {
          value = raw.substring(vStart)
          i = raw.length
        } else {
          value = raw.substring(vStart, close)
          i = close + 1
        }
      } else {
        val comma = raw.indexOf(',', vStart)
        if (comma < 0) {
          value = raw.substring(vStart).trim()
          i = raw.length
        } else {
          value = raw.substring(vStart, comma).trim()
          i = comma + 1
        }
      }
      map[key] = value
    }
    return map
  }

  private fun hashHex(input: String, algorithm: String): String {
    val digest = MessageDigest.getInstance(algorithm).digest(input.toByteArray(StandardCharsets.UTF_8))
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
      val v = b.toInt() and 0xFF
      if (v < 16) sb.append('0')
      sb.append(Integer.toHexString(v))
    }
    return sb.toString()
  }
}

/**
 * Pure Kotlin RFC 2435 RTP-JPEG (Payload Type 26) de-packetizer & baseline JPEG header reconstructor.
 * Also supports cameras that embed complete raw SOI..EOI JPEG bytes directly inside PT=26 packets.
 */
class RtpJpegDepacketizer {

  private val scanData = ByteArrayOutputStream(65536)
  private var customQtTables: ByteArray? = null
  private var currentWidth = 0
  private var currentHeight = 0
  private var currentType = 1
  private var currentQ = 50
  private var currentDri = 0
  private var receivingFrame = false

  fun reset() {
    scanData.reset()
    customQtTables = null
    receivingFrame = false
  }

  /**
   * Feeds a single RTP payload (header already stripped). Returns a complete valid JPEG byte array when
   * [marker] indicates the final fragment of the frame.
   */
  fun pushRtpPayload(payload: ByteArray, marker: Boolean): ByteArray? {
    if (payload.size < 8) return null

    // Fallback: some IP cameras send raw FF D8 JPEG directly in RTP payload without RFC 2435 header
    if ((payload[0].toInt() and 0xFF) == 0xFF && (payload[1].toInt() and 0xFF) == 0xD8 && !receivingFrame) {
      if ((payload[payload.size - 2].toInt() and 0xFF) == 0xFF &&
        (payload[payload.size - 1].toInt() and 0xFF) == 0xD9
      ) {
        return payload
      }
    }

    val fragOffset =
      ((payload[1].toInt() and 0xFF) shl 16) or
        ((payload[2].toInt() and 0xFF) shl 8) or
        (payload[3].toInt() and 0xFF)
    val type = payload[4].toInt() and 0xFF
    val q = payload[5].toInt() and 0xFF
    val width = (payload[6].toInt() and 0xFF) * 8
    val height = (payload[7].toInt() and 0xFF) * 8
    if (width <= 0 || height <= 0) return null

    var off = 8
    var dri = 0
    if (type in 64..127) {
      if (off + 4 > payload.size) return null
      dri = ((payload[off].toInt() and 0xFF) shl 8) or (payload[off + 1].toInt() and 0xFF)
      off += 4
    }

    if (fragOffset == 0) {
      scanData.reset()
      customQtTables = null
      currentWidth = width
      currentHeight = height
      currentType = type and 0x3F
      currentQ = q
      currentDri = dri
      receivingFrame = true

      if (q >= 128) {
        if (off + 4 > payload.size) {
          reset()
          return null
        }
        val qtLen = ((payload[off + 2].toInt() and 0xFF) shl 8) or (payload[off + 3].toInt() and 0xFF)
        off += 4
        if (qtLen > 0 && off + qtLen <= payload.size) {
          customQtTables = payload.copyOfRange(off, off + qtLen)
          off += qtLen
        }
      }
    } else if (!receivingFrame) {
      return null
    }

    if (off < payload.size) {
      scanData.write(payload, off, payload.size - off)
    }

    if (!marker) return null
    val complete = buildJpegFrame()
    reset()
    return complete
  }

  private fun buildJpegFrame(): ByteArray? {
    val body = scanData.toByteArray()
    if (body.size < 16) return null

    val out = ByteArrayOutputStream(body.size + 1024)
    // SOI
    out.write(0xFF)
    out.write(0xD8)

    // APP0 JFIF
    out.write(
      byteArrayOf(
        0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
        'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
        0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
      )
    )

    // DQT
    val qTables = customQtTables
    if (qTables != null && qTables.size >= 128) {
      writeDqtSegment(out, 0, qTables, 0)
      writeDqtSegment(out, 1, qTables, 64)
    } else if (qTables != null && qTables.size >= 64) {
      writeDqtSegment(out, 0, qTables, 0)
      writeDqtSegment(out, 1, buildScaledQuantTable(STD_CHROMA_Q, currentQ), 0)
    } else {
      writeDqtSegment(out, 0, buildScaledQuantTable(STD_LUMA_Q, currentQ), 0)
      writeDqtSegment(out, 1, buildScaledQuantTable(STD_CHROMA_Q, currentQ), 0)
    }

    // DRI if restart intervals active
    if (currentDri > 0) {
      out.write(byteArrayOf(0xFF.toByte(), 0xDD.toByte(), 0x00, 0x04, ((currentDri shr 8) and 0xFF).toByte(), (currentDri and 0xFF).toByte()))
    }

    // SOF0 Baseline DCT (YUV 4:2:0 when type==1, else 4:2:2 when type==0)
    val ySampling = if (currentType == 0) 0x21 else 0x22
    out.write(
      byteArrayOf(
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
        ((currentHeight shr 8) and 0xFF).toByte(), (currentHeight and 0xFF).toByte(),
        ((currentWidth shr 8) and 0xFF).toByte(), (currentWidth and 0xFF).toByte(),
        0x03,
        0x01, ySampling.toByte(), 0x00,
        0x02, 0x11, 0x01,
        0x03, 0x11, 0x01,
      )
    )

    // Standard ITU-T T.81 DHT tables
    writeDht(out, 0x00, LUM_DC_BITS, LUM_DC_VALS)
    writeDht(out, 0x10, LUM_AC_BITS, LUM_AC_VALS)
    writeDht(out, 0x01, CHROM_DC_BITS, CHROM_DC_VALS)
    writeDht(out, 0x11, CHROM_AC_BITS, CHROM_AC_VALS)

    // SOS
    out.write(
      byteArrayOf(
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x0C, 0x03,
        0x01, 0x00,
        0x02, 0x11,
        0x03, 0x11,
        0x00, 0x3F, 0x00,
      )
    )

    out.write(body)
    if (body.size < 2 || (body[body.size - 2].toInt() and 0xFF) != 0xFF || (body[body.size - 1].toInt() and 0xFF) != 0xD9) {
      out.write(0xFF)
      out.write(0xD9)
    }
    return out.toByteArray()
  }

  private fun writeDqtSegment(out: ByteArrayOutputStream, tableId: Int, table: ByteArray, offset: Int) {
    out.write(0xFF)
    out.write(0xDB)
    out.write(0x00)
    out.write(0x43)
    out.write(tableId and 0x0F)
    out.write(table, offset, 64)
  }

  private fun buildScaledQuantTable(base: IntArray, quality: Int): ByteArray {
    val q = max(1, min(99, quality))
    val factor = if (q < 50) 5000 / q else 200 - q * 2
    val out = ByteArray(64)
    for (i in 0 until 64) {
      val v = ((base[i] * factor + 50) / 100).coerceIn(1, 255)
      out[i] = v.toByte()
    }
    return out
  }

  private fun writeDht(out: ByteArrayOutputStream, tableClassAndId: Int, bits: IntArray, vals: IntArray) {
    val len = 3 + bits.size + vals.size
    out.write(0xFF)
    out.write(0xC4)
    out.write((len shr 8) and 0xFF)
    out.write(len and 0xFF)
    out.write(tableClassAndId and 0xFF)
    for (b in bits) out.write(b and 0xFF)
    for (v in vals) out.write(v and 0xFF)
  }

  companion object {
    private val STD_LUMA_Q =
      intArrayOf(
        16, 11, 10, 16, 24, 40, 51, 61,
        12, 12, 14, 19, 26, 58, 60, 55,
        14, 13, 16, 24, 40, 57, 69, 56,
        14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77,
        24, 35, 55, 64, 81, 104, 113, 92,
        49, 64, 78, 87, 103, 121, 120, 101,
        72, 92, 95, 98, 112, 100, 103, 99,
      )
    private val STD_CHROMA_Q =
      intArrayOf(
        17, 18, 24, 47, 99, 99, 99, 99,
        18, 21, 26, 66, 99, 99, 99, 99,
        24, 26, 56, 99, 99, 99, 99, 99,
        47, 66, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
      )
    private val LUM_DC_BITS = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
    private val LUM_DC_VALS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)
    private val LUM_AC_BITS = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125)
    private val LUM_AC_VALS =
      intArrayOf(
        0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
        0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08, 0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
        0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
        0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
        0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
        0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
        0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
        0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
        0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
        0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
        0xF9, 0xFA,
      )
    private val CHROM_DC_BITS = intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
    private val CHROM_DC_VALS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)
    private val CHROM_AC_BITS = intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 119)
    private val CHROM_AC_VALS =
      intArrayOf(
        0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
        0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
        0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34, 0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
        0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
        0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
        0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
        0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
        0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
        0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
        0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
        0xF9, 0xFA,
      )
  }
}
