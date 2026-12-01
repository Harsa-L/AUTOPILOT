package com.autopilot.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class JpegBoundaryExtractorTest {

  @Test
  fun `extracts complete JPEG frames across fragmented network chunks and drops leading garbage`() {
    val payload1 = ByteArray(72) { idx -> (idx and 0x7F).toByte() }
    val payload2 = ByteArray(80) { idx -> ((idx * 3) and 0x7F).toByte() }
    val frame1 =
      byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) +
        payload1 +
        byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    val frame2 =
      byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte()) +
        payload2 +
        byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    val combined = byteArrayOf(0x01, 0x02, 0x03) + frame1 + byteArrayOf(0x0D, 0x0A) + frame2

    val extracted = mutableListOf<ByteArray>()
    val extractor = JpegBoundaryExtractor()

    // Feed 3-byte fragmented chunks
    var offset = 0
    while (offset < combined.size) {
      val len = minOf(3, combined.size - offset)
      val chunk = combined.copyOfRange(offset, offset + len)
      extractor.feed(chunk, len) { jpg -> extracted.add(jpg) }
      offset += len
    }

    assertEquals(2, extracted.size)
    assertArrayEquals(frame1, extracted[0])
    assertArrayEquals(frame2, extracted[1])
  }
}
