package com.example

import android.graphics.RectF
import com.autopilot.vision.AuxiliaryModelConfig
import com.autopilot.vision.ClassificationPrediction
import com.autopilot.vision.DepthMap
import com.autopilot.vision.FullDecodedOutputs
import com.autopilot.vision.MultiModelBlendConfig
import com.autopilot.vision.MultiModelBlendMode
import com.autopilot.vision.MultiModelFusionEngine
import com.autopilot.vision.PoseKeypointNorm
import com.autopilot.vision.SegmentationMask
import com.autopilot.vision.VisionDetection
import com.autopilot.vision.VisionModelFamily
import com.autopilot.vision.VisionModelSource
import com.autopilot.vision.VisionModelSpec
import com.autopilot.vision.VisionTaskType
import com.autopilot.vision.YoloOutputDecoder
import com.autopilot.vision.YoloPostprocessMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiTaskAndFusionRobolectricTest {

  private fun dummySpec(id: String, name: String): VisionModelSpec =
    VisionModelSpec(
      id = id,
      displayName = name,
      source = VisionModelSource.IMPORTED_FILE,
      location = "/tmp/$id.tflite",
      fileSizeBytes = 1024L,
      family = VisionModelFamily.YOLO11_V8_V10,
      inputWidth = 640,
      inputHeight = 640,
      postprocessMode = YoloPostprocessMode.AUTO,
      supportedTasks = setOf(VisionTaskType.DETECTION),
    )

  @Test
  fun `decodes YOLO OBB oriented angle correctly`() {
    // NMS-free OBB [1, 1, 7]: cx=0.5, cy=0.5, w=0.3, h=0.2, conf=0.88, cls=2, angleRad=0.7854 (~45 deg)
    val raw = floatArrayOf(0.5f, 0.5f, 0.3f, 0.2f, 0.88f, 2f, 0.7854f)
    val labels = listOf("plane", "ship", "vehicle")
    val out =
      YoloOutputDecoder.decodeAllTasks(
        output = raw,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.4f,
        mode = YoloPostprocessMode.YOLO_OBB_NMS,
        outputDims = intArrayOf(1, 1, 7),
        labelLookup = { labels.getOrElse(it) { "obj_$it" } },
      )
    assertTrue(VisionTaskType.OBB in out.detectedTasks)
    assertEquals(1, out.detections.size)
    assertEquals("vehicle", out.detections[0].label)
    val angle = out.detections[0].obbAngleDeg
    assertNotNull(angle)
    assertEquals(45f, angle!!, 1.0f)
  }

  @Test
  fun `decodes YOLO Pose 17 keypoints correctly`() {
    // [1, 56, 2]: anchor 0 has conf=0.90 and 17 keypoints
    val channels = 56
    val anchors = 2
    val out = FloatArray(channels * anchors)
    out[0 * anchors + 0] = 0.5f
    out[1 * anchors + 0] = 0.5f
    out[2 * anchors + 0] = 0.3f
    out[3 * anchors + 0] = 0.6f
    out[4 * anchors + 0] = 0.90f
    for (k in 0 until 17) {
      val base = 5 + k * 3
      out[base * anchors + 0] = 0.45f + k * 0.005f
      out[(base + 1) * anchors + 0] = 0.25f + k * 0.02f
      out[(base + 2) * anchors + 0] = 0.85f
    }

    val decoded =
      YoloOutputDecoder.decodeAllTasks(
        output = out,
        inputWidth = 640,
        inputHeight = 640,
        threshold = 0.4f,
        mode = YoloPostprocessMode.YOLO_POSE_NMS,
        outputDims = intArrayOf(1, 56, 2),
      )
    assertTrue(VisionTaskType.POSE in decoded.detectedTasks)
    assertEquals(1, decoded.detections.size)
    assertEquals(17, decoded.detections[0].poseKeypoints.size)
    assertTrue(decoded.detections[0].poseKeypoints[0].confidence >= 0.8f)
  }

  @Test
  fun `decodes classification, semantic segmentation, and depth estimation maps`() {
    val clsOut = floatArrayOf(0.5f, 4.2f, 0.1f, -1.0f)
    val clsDecoded =
      YoloOutputDecoder.decodeAllTasks(
        output = clsOut,
        inputWidth = 224,
        inputHeight = 224,
        threshold = 0.2f,
        mode = YoloPostprocessMode.YOLO_CLASSIFY,
        outputDims = intArrayOf(1, 4),
        labelLookup = { listOf("tree", "helipad", "car", "road")[it] },
      )
    assertTrue(VisionTaskType.CLASSIFICATION in clsDecoded.detectedTasks)
    assertEquals("helipad", clsDecoded.classifications.first().label)

    // Semantic Seg [1, 16, 16, 3] where class 2 dominates
    val sem = FloatArray(16 * 16 * 3)
    for (i in 0 until 16 * 16) {
      sem[i * 3 + 0] = 0.1f
      sem[i * 3 + 1] = 0.2f
      sem[i * 3 + 2] = 0.9f
    }
    val semDecoded =
      YoloOutputDecoder.decodeAllTasks(
        output = sem,
        inputWidth = 256,
        inputHeight = 256,
        threshold = 0.3f,
        mode = YoloPostprocessMode.SEMANTIC_SEG,
        outputDims = intArrayOf(1, 16, 16, 3),
        labelLookup = { listOf("bg", "sky", "landing_pad")[it] },
      )
    assertTrue(VisionTaskType.SEMANTIC_SEG in semDecoded.detectedTasks)
    assertNotNull(semDecoded.semanticSegGrid)
    assertEquals(2, semDecoded.semanticSegGrid!!.classAt(0.5f, 0.5f))

    // Depth [1, 32, 32, 1] metric range 1.5m .. 8.0m (smaller value = closer -> higher inv depth)
    val depth = FloatArray(32 * 32) { idx -> if (idx < 32 * 16) 8.0f else 1.5f }
    val depthDecoded =
      YoloOutputDecoder.decodeAllTasks(
        output = depth,
        inputWidth = 256,
        inputHeight = 256,
        threshold = 0.3f,
        mode = YoloPostprocessMode.DEPTH_ESTIMATION,
        outputDims = intArrayOf(1, 32, 32, 1),
      )
    assertTrue(VisionTaskType.DEPTH in depthDecoded.detectedTasks)
    assertNotNull(depthDecoded.depthMap)
    val nearDist = depthDecoded.depthMap!!.sampleMetersAtBox(RectF(0.2f, 0.7f, 0.8f, 0.95f))
    val farDist = depthDecoded.depthMap!!.sampleMetersAtBox(RectF(0.2f, 0.05f, 0.8f, 0.3f))
    assertNotNull(nearDist)
    assertNotNull(farDist)
    assertTrue(nearDist!! < farDist!!)
  }

  @Test
  fun `multi-model fusion composes complementary tasks and blends overlapping boxes`() {
    val primarySpec = dummySpec("yoloe_v8", "YOLOE")
    val auxPoseSpec = dummySpec("yolo11_pose", "YOLO11 Pose")
    val auxDepthSpec = dummySpec("depth_anything", "DepthAny")

    val primaryOut =
      FullDecodedOutputs(
        detections =
          listOf(
            VisionDetection(
              classId = 0,
              label = "person",
              confidence = 0.86f,
              boxNormalized = RectF(0.30f, 0.20f, 0.60f, 0.80f),
              segmentationMask = SegmentationMask(4, 4, ByteArray(16) { 200.toByte() }),
            )
          ),
        detectedTasks = setOf(VisionTaskType.DETECTION, VisionTaskType.INSTANCE_SEG),
      )

    val auxPoseOut =
      FullDecodedOutputs(
        detections =
          listOf(
            VisionDetection(
              classId = 0,
              label = "person",
              confidence = 0.82f,
              boxNormalized = RectF(0.32f, 0.22f, 0.62f, 0.82f),
              poseKeypoints = List(17) { PoseKeypointNorm(0.45f, 0.45f, 0.9f) },
            )
          ),
        detectedTasks = setOf(VisionTaskType.POSE),
      )

    val auxDepthOut =
      FullDecodedOutputs(
        depthMap = DepthMap(8, 8, FloatArray(64) { 0.6f }, minMeters = 0.5f, maxMeters = 10f),
        classifications = listOf(ClassificationPrediction(0, "outdoor_person", 0.91f)),
        detectedTasks = setOf(VisionTaskType.DEPTH, VisionTaskType.CLASSIFICATION),
      )

    val composite =
      MultiModelFusionEngine.fuse(
        primarySpec = primarySpec,
        primaryOutputs = primaryOut,
        auxiliaryOutputs =
          listOf(
            Triple(auxPoseSpec, AuxiliaryModelConfig("yolo11_pose", enabled = true, weight = 0.8f), auxPoseOut),
            Triple(auxDepthSpec, AuxiliaryModelConfig("depth_anything", enabled = true, weight = 0.7f), auxDepthOut),
          ),
        blendConfig =
          MultiModelBlendConfig(
            enabled = true,
            blendMode = MultiModelBlendMode.COMPOSITE_TASKS,
          ),
      )
    assertEquals(2, composite.detections.size)
    assertNotNull(composite.depthMap)
    assertTrue(composite.detections.any { it.sourceModelId == "yolo11_pose" && it.poseKeypoints.size == 17 })

    val wbf =
      MultiModelFusionEngine.fuse(
        primarySpec = primarySpec,
        primaryOutputs = primaryOut,
        auxiliaryOutputs =
          listOf(Triple(auxPoseSpec, AuxiliaryModelConfig("yolo11_pose", enabled = true, weight = 0.9f), auxPoseOut)),
        blendConfig =
          MultiModelBlendConfig(
            enabled = true,
            blendMode = MultiModelBlendMode.WEIGHTED_BOX_FUSION,
          ),
      )
    assertEquals(1, wbf.detections.size)
    assertNotNull(wbf.detections[0].segmentationMask)
    assertEquals(17, wbf.detections[0].poseKeypoints.size)
    assertTrue(wbf.detections[0].sourceModelName.contains("+"))

    val filtered =
      MultiModelFusionEngine.fuse(
        primarySpec = primarySpec,
        primaryOutputs = primaryOut,
        auxiliaryOutputs =
          listOf(Triple(auxDepthSpec, AuxiliaryModelConfig("depth_anything", enabled = true), auxDepthOut)),
        blendConfig =
          MultiModelBlendConfig(
            enabled = true,
            blendMode = MultiModelBlendMode.COMPOSITE_TASKS,
            enabledTasks = setOf(VisionTaskType.DETECTION),
          ),
      )
    assertNull(filtered.depthMap)
    assertTrue(filtered.classifications.isEmpty())
    assertNull(filtered.detections.first().segmentationMask)
  }
}
