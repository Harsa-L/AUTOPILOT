package com.autopilot.video

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtspDigestAndRtpJpegTest {

  @Test
  fun `parseDigestChallenge parses realm nonce qop opaque and algorithm`() {
    val header =
      """Digest realm="IPCamera", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", qop="auth,auth-int", opaque="5ccc069c403ebaf9f0171e9517f40e41", algorithm=MD5"""
    val parsed = RtspDigestAuth.parseDigestChallenge(header)
    assertNotNull(parsed)
    assertEquals("IPCamera", parsed!!.realm)
    assertEquals("dcd98b7102dd2f0e8b11d0f600bfb0c093", parsed.nonce)
    assertEquals("auth,auth-int", parsed.qop)
    assertEquals("5ccc069c403ebaf9f0171e9517f40e41", parsed.opaque)
    assertEquals("MD5", parsed.algorithm)
  }

  @Test
  fun `buildDigestHeader computes RFC 2617 MD5 response correctly`() {
    val challenge =
      RtspDigestAuth.DigestChallenge(
        realm = "testrealm@host.com",
        nonce = "dcd98b7102dd2f0e8b11d0f600bfb0c093",
        qop = "auth",
        opaque = "5ccc069c",
        algorithm = "MD5",
      )
    val cnonce = "0a4f113b"
    val nc = "00000001"
    val uri = "rtsp://192.168.1.50:554/stream1"

    val header =
      RtspDigestAuth.buildDigestHeader(
        challenge = challenge,
        username = "pilot",
        password = "secret",
        method = "DESCRIBE",
        digestUri = uri,
        cnonceOverride = cnonce,
        ncOverride = nc,
      )

    fun md5(s: String): String =
      MessageDigest.getInstance("MD5")
        .digest(s.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    val ha1 = md5("pilot:testrealm@host.com:secret")
    val ha2 = md5("DESCRIBE:$uri")
    val expectedResponse = md5("$ha1:${challenge.nonce}:$nc:$cnonce:auth:$ha2")

    assertTrue(header.startsWith("Digest "))
    assertTrue(header.contains("""username="pilot""""))
    assertTrue(header.contains("""qop=auth"""))
    assertTrue(header.contains("""nc=$nc"""))
    assertTrue(header.contains("""cnonce="$cnonce""""))
    assertTrue(header.contains("""opaque="5ccc069c""""))
    assertTrue(header.contains("""response="$expectedResponse""""))
  }

  @Test
  fun `RtpJpegDepacketizer reconstructs multi-fragment RFC 2435 payload into JFIF JPEG`() {
    val depacketizer = RtpJpegDepacketizer()
    // RFC 2435 8-byte header: typeSpecific=0, fragOff=0, type=1 (4:2:0), Q=75, width=640/8=80, height=480/8=60
    val pkt1 =
      byteArrayOf(0, 0, 0, 0, 1, 75, 80, 60) +
        ByteArray(24) { (it + 1).toByte() }
    val pkt2 =
      byteArrayOf(0, 0, 0, 24, 1, 75, 80, 60) +
        ByteArray(20) { (it + 30).toByte() }

    assertNull(depacketizer.pushRtpPayload(pkt1, marker = false))
    val jpeg = depacketizer.pushRtpPayload(pkt2, marker = true)
    assertNotNull(jpeg)
    val bytes = jpeg!!

    // Verify SOI (FF D8) and EOI (FF D9)
    assertEquals(0xFF, bytes[0].toInt() and 0xFF)
    assertEquals(0xD8, bytes[1].toInt() and 0xFF)
    assertEquals(0xFF, bytes[bytes.size - 2].toInt() and 0xFF)
    assertEquals(0xD9, bytes[bytes.size - 1].toInt() and 0xFF)
    assertTrue(bytes.size > 400)
  }

  @Test
  fun `RtpJpegDepacketizer passes through raw complete JPEG packet`() {
    val depacketizer = RtpJpegDepacketizer()
    val rawJpeg =
      byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
        ByteArray(24) { 0x11 } +
        byteArrayOf(0xFF.toByte(), 0xD9.toByte())

    val out = depacketizer.pushRtpPayload(rawJpeg, marker = true)
    assertNotNull(out)
    assertEquals(rawJpeg.size, out!!.size)
  }
}
