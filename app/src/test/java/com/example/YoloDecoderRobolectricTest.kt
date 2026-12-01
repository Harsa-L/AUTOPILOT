package com.example

import com.autopilot.vision.LetterboxTransform
import com.autopilot.vision.TfliteFlatBufferInspector
import com.autopilot.vision.YoloOutputDecoder
import com.autopilot.vision.YoloPostprocessMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class YoloDecoderRobolectricTest {

  @Test
  fun `decodes YOLO26 NMS-free 1x300x6 output with letterbox inverse mapping`() {
    // Source 1280x720 -> 640x640 (scale=0.5, padY=140)
    val lb = LetterboxTransform.compute(1280, 720, 640, 640)
    val raw = FloatArray(10 * 6)
    // Put detection at [160, 230, 480, 410] in tensor px => in source pixels [320..960]x[180..540] => [0.25..0.75]x[0.25..0.75]
    raw[0] = 160f
    raw[1] = 230f
    raw[2] = 480f
    raw[3] = 410f
    raw[4] = 0.91f
    raw[5] = 0f // person

    val dets =
      YoloOutputDecoder.decode(
        output = raw,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.35f,
        mode = YoloPostprocessMode.YOLO26_NMS_FREE,
        outputDims = intArrayOf(1, 10, 6),
        letterbox = lb,
      )
    assertEquals(1, dets.size)
    val d = dets[0]
    assertEquals(0, d.classId)
    assertEquals("person", d.label)
    assertEquals(0.25f, d.boxNormalized.left, 0.02f)
    assertEquals(0.25f, d.boxNormalized.top, 0.02f)
    assertEquals(0.75f, d.boxNormalized.right, 0.02f)
    assertEquals(0.75f, d.boxNormalized.bottom, 0.02f)
  }

  @Test
  fun `decodes YOLO-WORLD open-vocab raw logit scores and YOLOE-Seg instance masks`() {
    // Construct [1, 4 + 2 + 32, 4] = [1, 38, 4] (channels-first) + proto [1, 32, 16, 16]
    val numAnchors = 4
    val numClasses = 2
    val maskDim = 32
    val channels = 4 + numClasses + maskDim
    val out = FloatArray(channels * numAnchors)

    // Anchor 1: center=(0.5, 0.5), size=(0.4, 0.4), raw class 1 logit = +4.0 (sigmoid ~ 0.98)
    out[0 * numAnchors + 1] = 0.5f
    out[1 * numAnchors + 1] = 0.5f
    out[2 * numAnchors + 1] = 0.4f
    out[3 * numAnchors + 1] = 0.4f
    out[4 * numAnchors + 1] = -3.0f // class 0 logit low
    out[5 * numAnchors + 1] = 4.0f // class 1 logit high ("helipad")
    out[(4 + numClasses) * numAnchors + 1] = 6.0f // mask coeff 0 positive -> active prototype mask

    // Proto [1, 32, 16, 16]: prototype channel 0 = +1.0 everywhere so dot(coeffs, proto) = +6.0 -> active mask
    val proto = FloatArray(maskDim * 16 * 16)
    for (p in 0 until 16 * 16) proto[p] = 1.0f

    val customLabels = listOf("landing cone", "helipad")
    val dets =
      YoloOutputDecoder.decode(
        output = out,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.4f,
        mode = YoloPostprocessMode.YOLOE_SEG_NMS,
        outputDims = intArrayOf(1, channels, numAnchors),
        numClassesHint = numClasses,
        labelLookup = { cid -> customLabels.getOrElse(cid) { "cls_$cid" } },
        secondaryOutputs = listOf(proto to intArrayOf(1, 32, 16, 16)),
      )

    assertEquals(1, dets.size)
    assertEquals("helipad", dets[0].label)
    assertNotNull(dets[0].segmentationMask)
    assertTrue(dets[0].segmentationMask!!.alphaAt(0.5f, 0.5f) > 200)
  }

  @Test
  fun `decodes split-head multi-output boxes and scores safely`() {
    // boxes [1, 2, 4], scores [1, 2, 2]
    val boxes = floatArrayOf(
      0.1f, 0.1f, 0.5f, 0.5f,
      0.6f, 0.6f, 0.9f, 0.9f,
    )
    val scores = floatArrayOf(
      0.10f, 0.88f, // box 0 -> class 1 ("cone")
      0.92f, 0.05f, // box 1 -> class 0 ("drone")
    )
    val labels = listOf("drone", "cone")
    val dets =
      YoloOutputDecoder.decode(
        output = boxes,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.5f,
        mode = YoloPostprocessMode.YOLO_SPLIT_HEADS,
        outputDims = intArrayOf(1, 2, 4),
        labelLookup = { cid -> labels.getOrElse(cid) { "unknown" } },
        secondaryOutputs = listOf(scores to intArrayOf(1, 2, 2)),
      )
    assertEquals(2, dets.size)
    assertEquals("drone", dets[0].label)
    assertEquals("cone", dets[1].label)
  }

  @Test
  fun `TfliteFlatBufferInspector rejects malformed header gracefully`() {
    val bad = "NOT_TFLITE_BYTES_123456".toByteArray()
    val rep = TfliteFlatBufferInspector.inspectBytes(bad)
    assertFalse(rep.isValidTfliteHeader)
    assertTrue(rep.diagnosticSummary.contains("TFL3"))
  }
}
