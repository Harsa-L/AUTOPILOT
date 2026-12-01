package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.autopilot.vision.LetterboxTransform
import com.autopilot.vision.YoloOutputDecoder
import com.autopilot.vision.YoloPostprocessMode
import com.autopilot.visionbenchmark.BenchmarkMetricsCollector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VisionAndBenchmarkMetricsRobolectricTest {

  @Test
  fun `yolo26 nms-free unmaps 16to9 letterbox pad back to full frame normalized coords`() {
    // 1280x720 -> 640x640 letterbox: scale = 0.5, newH = 360, padY = (640 - 360)/2 = 140px
    val lb = LetterboxTransform.compute(srcW = 1280, srcH = 720, dstW = 640, dstH = 640)
    // Box covering middle 50% width and full height of the 1280x720 image inside 640x640 tensor:
    // x1 = 160px, y1 = 140px, x2 = 480px, y2 = 500px
    val output =
      floatArrayOf(
        160f,
        140f,
        480f,
        500f,
        0.92f,
        2f, // car
      )

    val dets =
      YoloOutputDecoder.decode(
        output = output,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.50f,
        mode = YoloPostprocessMode.YOLO26_NMS_FREE,
        outputDims = intArrayOf(1, 1, 6),
        letterbox = lb,
      )

    assertEquals(1, dets.size)
    assertEquals(2, dets[0].classId)
    assertEquals("car", dets[0].label)
    assertEquals(0.25f, dets[0].boxNormalized.left, 0.01f)
    assertEquals(0.0f, dets[0].boxNormalized.top, 0.01f)
    assertEquals(0.75f, dets[0].boxNormalized.right, 0.01f)
    assertEquals(1.0f, dets[0].boxNormalized.bottom, 0.01f)
  }

  @Test
  fun `yolo anchor-free nms supports transposed and channels-first variable-class tensors`() {
    // Transposed [1, 3, 6] -> 2 custom classes (4 box + 2 class), with 2 overlapping boxes + 1 separate box
    val transposed =
      floatArrayOf(
        // anchor 0: center (0.5, 0.5), size (0.4, 0.4), cls0=0.90, cls1=0.10
        0.5f, 0.5f, 0.4f, 0.4f, 0.90f, 0.10f,
        // anchor 1: heavily overlaps anchor 0 -> should be suppressed by NMS
        0.52f, 0.51f, 0.39f, 0.41f, 0.80f, 0.05f,
        // anchor 2: distinct box at (0.15, 0.2), cls1=0.75
        0.15f, 0.20f, 0.20f, 0.20f, 0.05f, 0.75f,
      )

    val dets =
      YoloOutputDecoder.decode(
        output = transposed,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.40f,
        mode = YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS,
        outputDims = intArrayOf(1, 3, 6),
        numClassesHint = 2,
      )

    assertEquals(2, dets.size)
    assertEquals(0, dets[0].classId)
    assertEquals(0.90f, dets[0].confidence, 0.001f)
    assertEquals(1, dets[1].classId)
    assertEquals(0.75f, dets[1].confidence, 0.001f)

    // Channels-first [1, 6, 2] -> 2 anchors, 2 classes
    val channelsFirst =
      floatArrayOf(
        0.3f, 0.8f, // cx
        0.4f, 0.7f, // cy
        0.2f, 0.2f, // w
        0.2f, 0.2f, // h
        0.85f, 0.10f, // cls 0
        0.05f, 0.88f, // cls 1
      )
    val cfDets =
      YoloOutputDecoder.decode(
        output = channelsFirst,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.40f,
        mode = YoloPostprocessMode.AUTO,
        outputDims = intArrayOf(1, 6, 2),
        numClassesHint = 2,
      )
    assertEquals(2, cfDets.size)
  }

  @Test
  fun `metrics collector reports zero ML inference FPS when no tflite model ran`() {
    val ctx = ApplicationProvider.getApplicationContext<Application>()
    val collector = BenchmarkMetricsCollector(ctx)
    collector.reset()

    // Simulate 3 flow-only frames (no .tflite loaded)
    listOf(1000L, 1050L, 1100L).forEach { ts ->
      collector.recordVisionResult(
        mlExecuted = false,
        modelLabel = "No .tflite loaded (Flow only)",
        preprocessMs = 0f,
        inferenceMs = 0f,
        postprocessMs = 0f,
        trackFlowMs = 4.2f,
        totalStageMs = 4.5f,
        detectionCount = 0,
        trackCount = 0,
        avgConfidence = 0f,
        queueDepth = 0,
        nowMs = ts,
      )
    }

    val flowOnlySnap = collector.snapshot(nowMs = 1120L)
    assertFalse(flowOnlySnap.mlModelLoaded)
    assertEquals(0f, flowOnlySnap.inferenceFps, 0.001f)
    assertEquals(0L, flowOnlySnap.inferenceFramesCount)
    assertEquals(3L, flowOnlySnap.flowFramesCount)
    assertTrue(flowOnlySnap.flowFps > 15f)
    assertEquals(0f, flowOnlySnap.inferenceMs, 0.001f)

    // Now simulate ML frames when a model is loaded
    listOf(1200L, 1250L, 1300L).forEach { ts ->
      collector.recordVisionResult(
        mlExecuted = true,
        modelLabel = "YOLO26n (640x640)",
        preprocessMs = 2.1f,
        inferenceMs = 18.4f,
        postprocessMs = 1.2f,
        trackFlowMs = 4.0f,
        totalStageMs = 25.7f,
        detectionCount = 2,
        trackCount = 2,
        avgConfidence = 0.84f,
        queueDepth = 0,
        nowMs = ts,
      )
    }

    val mlSnap = collector.snapshot(nowMs = 1320L)
    assertTrue(mlSnap.mlModelLoaded)
    assertEquals(3L, mlSnap.inferenceFramesCount)
    assertEquals(6L, mlSnap.flowFramesCount)
    assertTrue(mlSnap.inferenceFps > 15f)
    assertEquals(18.4f, mlSnap.inferenceMs, 0.01f)
    assertEquals(2, mlSnap.detectionCount)
  }
}
