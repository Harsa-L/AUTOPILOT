package com.autopilot.vision

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisionModelRegistryTest {

  @Test
  fun `normalizes model ids display names and yolo postprocessing modes`() {
    assertEquals("yolo26n", VisionModelRegistry.normalizeModelId("v1-yolo26n.tflite"))
    assertEquals("yolo26s", VisionModelRegistry.normalizeModelId("YOLO26s.tflite"))
    assertEquals("yolo11n", VisionModelRegistry.normalizeModelId("yolo11n.tflite"))

    assertEquals("YOLO26n", VisionModelRegistry.formatDisplayName("v1-yolo26n.tflite"))
    assertEquals("YOLO11n", VisionModelRegistry.formatDisplayName("yolo11n.tflite"))

    assertEquals(
      YoloPostprocessMode.YOLO26_NMS_FREE,
      VisionModelRegistry.inferPostprocessMode("v1-yolo26n.tflite"),
    )
    assertEquals(
      YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS,
      VisionModelRegistry.inferPostprocessMode("yolo11n_int8.tflite"),
    )
    assertEquals(
      YoloPostprocessMode.AUTO,
      VisionModelRegistry.inferPostprocessMode("custom_detector.tflite"),
    )
  }

  @Test
  fun `CompanionTextEncoderRunner parses valid NPY float32 and rejects Fortran or big-endian layouts`() {
    fun buildNpy(headerText: String, floats: FloatArray): ByteArray {
      val headerPadded = headerText.toByteArray(Charsets.US_ASCII)
      val baos = ByteArrayOutputStream()
      baos.write(0x93)
      baos.write("NUMPY".toByteArray(Charsets.US_ASCII))
      baos.write(1)
      baos.write(0)
      baos.write(headerPadded.size and 0xFF)
      baos.write((headerPadded.size ushr 8) and 0xFF)
      baos.write(headerPadded)
      val bb = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
      floats.forEach { bb.putFloat(it) }
      baos.write(bb.array())
      return baos.toByteArray()
    }

    val runner = CompanionTextEncoderRunner()
    try {
      val valid = runner.parseNpyFloatArray(
        buildNpy("{'descr': '<f4', 'fortran_order': False, 'shape': (2,), }", floatArrayOf(1.5f, -2.25f))
      )
      assertEquals(2, valid?.size)
      assertEquals(1.5f, valid!![0], 1e-5f)
      assertEquals(-2.25f, valid[1], 1e-5f)

      val fortran = runner.parseNpyFloatArray(
        buildNpy("{'descr': '<f4', 'fortran_order': True, 'shape': (2,), }", floatArrayOf(1f, 2f))
      )
      assertNull(fortran)

      val bigEndian = runner.parseNpyFloatArray(
        buildNpy("{'descr': '>f4', 'fortran_order': False, 'shape': (2,), }", floatArrayOf(1f, 2f))
      )
      assertNull(bigEndian)
    } finally {
      runner.close()
    }
  }
}
