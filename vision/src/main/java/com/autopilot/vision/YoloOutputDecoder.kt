package com.autopilot.vision

import android.graphics.RectF
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Aspect-preserving YOLO letterbox transform from source frame [srcWidth x srcHeight]
 * into model tensor [dstWidth x dstHeight], plus inverse normalized coordinate mapping.
 */
data class LetterboxTransform(
  val scale: Float = 1f,
  val padX: Float = 0f,
  val padY: Float = 0f,
  val srcWidth: Int = 1,
  val srcHeight: Int = 1,
  val dstWidth: Int = 1,
  val dstHeight: Int = 1,
) {
  fun unmapNormalizedBox(
    x1NormInTensor: Float,
    y1NormInTensor: Float,
    x2NormInTensor: Float,
    y2NormInTensor: Float,
  ): RectF {
    val unscaledW = (srcWidth * scale).coerceAtLeast(1f)
    val unscaledH = (srcHeight * scale).coerceAtLeast(1f)
    val x1Px = x1NormInTensor * dstWidth - padX
    val y1Px = y1NormInTensor * dstHeight - padY
    val x2Px = x2NormInTensor * dstWidth - padX
    val y2Px = y2NormInTensor * dstHeight - padY

    val l = (min(x1Px, x2Px) / unscaledW).coerceIn(0f, 1f)
    val t = (min(y1Px, y2Px) / unscaledH).coerceIn(0f, 1f)
    val r = (max(x1Px, x2Px) / unscaledW).coerceIn(0f, 1f)
    val b = (max(y1Px, y2Px) / unscaledH).coerceIn(0f, 1f)
    return RectF(l, t, r, b)
  }

  fun srcNormToTensorNormX(srcNormX: Float): Float {
    val unscaledW = (srcWidth * scale).coerceAtLeast(1f)
    return ((srcNormX * unscaledW + padX) / dstWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
  }

  fun srcNormToTensorNormY(srcNormY: Float): Float {
    val unscaledH = (srcHeight * scale).coerceAtLeast(1f)
    return ((srcNormY * unscaledH + padY) / dstHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
  }

  companion object {
    fun compute(srcW: Int, srcH: Int, dstW: Int, dstH: Int): LetterboxTransform {
      val sw = srcW.coerceAtLeast(1)
      val sh = srcH.coerceAtLeast(1)
      val dw = dstW.coerceAtLeast(1)
      val dh = dstH.coerceAtLeast(1)
      val scale = min(dw.toFloat() / sw.toFloat(), dh.toFloat() / sh.toFloat())
      val newW = sw * scale
      val newH = sh * scale
      val padX = (dw - newW) * 0.5f
      val padY = (dh - newH) * 0.5f
      return LetterboxTransform(scale, padX, padY, sw, sh, dw, dh)
    }
  }
}

/**
 * Pure Kotlin postprocessor supporting:
 * - YOLO26 NMS-free [1, N, 6]
 * - YOLO11 / YOLOv10 / YOLOv8 anchor-free [1, 4+C, N] and [1, N, 4+C]
 * - YOLO-WORLD & YOLOE open-vocabulary heads (probability OR raw logit scores, single or split heads)
 * - YOLOE / YOLO-Seg instance segmentation ([1, 4+C+32, N] + mask prototypes [1, 32, mh, mw] or [1, mh, mw, 32])
 * - Accurate inverse-letterbox projection back to original camera/video frame coordinates.
 */
object YoloOutputDecoder {

  private const val MASK_GRID_SIZE = 32
  private const val DENSE_GRID_W = 48
  private const val DENSE_GRID_H = 36

  fun decode(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    mode: YoloPostprocessMode,
    outputDims: IntArray? = null,
    numClassesHint: Int = 80,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    secondaryOutputs: List<Pair<FloatArray, IntArray?>> = emptyList(),
  ): List<VisionDetection> =
    decodeAllTasks(
      output = output,
      inputWidth = inputWidth,
      inputHeight = inputHeight,
      threshold = threshold,
      mode = mode,
      outputDims = outputDims,
      numClassesHint = numClassesHint,
      letterbox = letterbox,
      labelLookup = labelLookup,
      secondaryOutputs = secondaryOutputs,
    ).detections

  fun decodeAllTasks(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    mode: YoloPostprocessMode,
    outputDims: IntArray? = null,
    numClassesHint: Int = 80,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    secondaryOutputs: List<Pair<FloatArray, IntArray?>> = emptyList(),
  ): FullDecodedOutputs {
    if (output.isEmpty()) return FullDecodedOutputs()

    // Check split-head multi-output format (e.g., ai-edge-torch / YOLOE split outputs: boxes + scores [+ classes])
    if (mode == YoloPostprocessMode.YOLO_SPLIT_HEADS ||
      (mode == YoloPostprocessMode.AUTO && secondaryOutputs.isNotEmpty() && isSplitBoxTensor(outputDims))
    ) {
      val split =
        decodeSplitHeads(
          boxesOutput = output,
          boxesDims = outputDims,
          secondaryOutputs = secondaryOutputs,
          inputWidth = inputWidth,
          inputHeight = inputHeight,
          threshold = threshold,
          letterbox = letterbox,
          labelLookup = labelLookup,
        )
      if (split.isNotEmpty() || mode == YoloPostprocessMode.YOLO_SPLIT_HEADS) {
        return FullDecodedOutputs(
          detections = split,
          detectedTasks = if (split.isNotEmpty()) setOf(VisionTaskType.DETECTION) else emptySet(),
        )
      }
    }

    val protoPair =
      secondaryOutputs.firstOrNull { (arr, dims) ->
        arr.isNotEmpty() && dims != null && dims.size == 4 && (dims[1] in 16..64 || dims[3] in 16..64)
      }

    // Check dense single-tensor tasks (Classification [1, C], Depth [1, H, W, 1], SemSeg [1, H, W, C])
    val resolvedMode =
      if (mode == YoloPostprocessMode.AUTO) {
        inferAutoDenseOrHeadMode(output, outputDims, numClassesHint, protoPair != null)
      } else {
        mode
      }

    return when (resolvedMode) {
      YoloPostprocessMode.YOLO_CLASSIFY -> {
        val topK = decodeClassification(output, labelLookup)
        val dets =
          topK.firstOrNull()?.let { top ->
            listOf(
              VisionDetection(
                classId = top.classId,
                label = top.label,
                confidence = top.confidence,
                boxNormalized = RectF(0.08f, 0.08f, 0.92f, 0.92f),
                classifications = topK,
              )
            )
          }.orEmpty()
        FullDecodedOutputs(
          detections = dets,
          classifications = topK,
          detectedTasks = if (topK.isNotEmpty()) setOf(VisionTaskType.CLASSIFICATION) else emptySet(),
        )
      }

      YoloPostprocessMode.DEPTH_ESTIMATION -> {
        val depthMap = decodeDepthMap(output, outputDims)
        FullDecodedOutputs(
          depthMap = depthMap,
          detectedTasks = if (depthMap != null) setOf(VisionTaskType.DEPTH) else emptySet(),
        )
      }

      YoloPostprocessMode.SEMANTIC_SEG -> {
        val grid = decodeSemanticSeg(output, outputDims, labelLookup)
        FullDecodedOutputs(
          semanticSegGrid = grid,
          detectedTasks = if (grid != null) setOf(VisionTaskType.SEMANTIC_SEG) else emptySet(),
        )
      }

      YoloPostprocessMode.YOLO_OBB_NMS -> {
        val obbDets =
          decodeObb(output, inputWidth, inputHeight, threshold, outputDims, numClassesHint, letterbox, labelLookup)
        FullDecodedOutputs(
          detections = obbDets,
          detectedTasks = if (obbDets.isNotEmpty()) setOf(VisionTaskType.OBB, VisionTaskType.DETECTION) else setOf(VisionTaskType.OBB),
        )
      }

      YoloPostprocessMode.YOLO_POSE_NMS -> {
        val poseDets =
          decodePose(output, inputWidth, inputHeight, threshold, outputDims, letterbox, labelLookup)
        FullDecodedOutputs(
          detections = poseDets,
          detectedTasks = if (poseDets.isNotEmpty()) setOf(VisionTaskType.POSE, VisionTaskType.DETECTION) else setOf(VisionTaskType.POSE),
        )
      }

      YoloPostprocessMode.YOLO26_NMS_FREE -> {
        val dets = decodeYolo26NmsFree(output, inputWidth, inputHeight, threshold, letterbox, labelLookup)
        FullDecodedOutputs(detections = dets, detectedTasks = setOf(VisionTaskType.DETECTION))
      }

      YoloPostprocessMode.YOLOE_SEG_NMS -> {
        val dets =
          decodeAnchorFreeWithNms(
            output = output,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            threshold = threshold,
            outputDims = outputDims,
            numClassesHint = numClassesHint,
            letterbox = letterbox,
            labelLookup = labelLookup,
            protoOutput = protoPair?.first,
            protoDims = protoPair?.second,
          )
        val tasks = LinkedHashSet<VisionTaskType>().apply {
          add(VisionTaskType.DETECTION)
          if (dets.any { it.segmentationMask != null } || protoPair != null) {
            add(VisionTaskType.INSTANCE_SEG)
          }
        }
        FullDecodedOutputs(detections = dets, detectedTasks = tasks)
      }

      YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS,
      YoloPostprocessMode.YOLO_WORLD_NMS,
      YoloPostprocessMode.YOLOE_DET_NMS,
      YoloPostprocessMode.YOLO_SPLIT_HEADS,
      YoloPostprocessMode.AUTO -> {
        val dets =
          decodeAnchorFreeWithNms(
            output = output,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            threshold = threshold,
            outputDims = outputDims,
            numClassesHint = numClassesHint,
            letterbox = letterbox,
            labelLookup = labelLookup,
            protoOutput = protoPair?.first,
            protoDims = protoPair?.second,
          )
        val tasks = LinkedHashSet<VisionTaskType>().apply {
          add(VisionTaskType.DETECTION)
          if (dets.any { it.segmentationMask != null }) add(VisionTaskType.INSTANCE_SEG)
        }
        FullDecodedOutputs(detections = dets, detectedTasks = tasks)
      }
    }
  }

  private fun inferAutoDenseOrHeadMode(
    output: FloatArray,
    outputDims: IntArray?,
    numClassesHint: Int,
    hasProto: Boolean,
  ): YoloPostprocessMode {
    if (hasProto) return YoloPostprocessMode.YOLOE_SEG_NMS
    if (outputDims != null && outputDims.size == 2 && outputDims[0] == 1 && outputDims[1] in 2..2000) {
      return YoloPostprocessMode.YOLO_CLASSIFY
    }
    if (outputDims != null && outputDims.size == 4) {
      val d1 = outputDims[1]
      val d2 = outputDims[2]
      val d3 = outputDims[3]
      if ((d3 == 1 && d1 >= 32 && d2 >= 32) || (d1 == 1 && d2 >= 32 && d3 >= 32)) {
        return YoloPostprocessMode.DEPTH_ESTIMATION
      }
      if ((d3 in 2..200 && d1 >= 16 && d2 >= 16) || (d1 in 2..200 && d2 >= 16 && d3 >= 16)) {
        return YoloPostprocessMode.SEMANTIC_SEG
      }
    }
    if (outputDims != null && outputDims.size == 3 && (outputDims[1] == outputDims[2] || outputDims[2] >= 32 && outputDims[1] >= 32 && outputDims[0] == 1 && outputDims[1] in 32..640)) {
      if (outputDims[1] >= 64 && outputDims[2] >= 64 && outputDims[1] * outputDims[2] == output.size) {
        return YoloPostprocessMode.DEPTH_ESTIMATION
      }
    }

    val lastDim = outputDims?.lastOrNull() ?: -1
    val midDim = if (outputDims != null && outputDims.size >= 2) outputDims[outputDims.size - 2] else -1
    if ((midDim in 55..57 && lastDim > 64) || (lastDim in 55..57 && midDim > 64)) {
      return YoloPostprocessMode.YOLO_POSE_NMS
    }
    if (lastDim == 7 && midDim > 0 && midDim != 7) {
      return YoloPostprocessMode.YOLO_OBB_NMS
    }
    val expectedChannels = (numClassesHint + 4).coerceAtLeast(5)
    return when {
      midDim == expectedChannels && lastDim > 0 && lastDim != 6 -> YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
      lastDim == 6 && expectedChannels != 6 -> YoloPostprocessMode.YOLO26_NMS_FREE
      lastDim == 6 && midDim > 0 && midDim != 6 -> YoloPostprocessMode.YOLO26_NMS_FREE
      midDim in 5..1024 && lastDim > 64 -> YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
      lastDim in 5..1024 && midDim > 64 -> YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
      lastDim <= 0 && output.size <= 6000 && output.size % 6 == 0 -> YoloPostprocessMode.YOLO26_NMS_FREE
      output.size % expectedChannels == 0 && output.size >= expectedChannels * 64 -> YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
      output.size % 6 == 0 -> YoloPostprocessMode.YOLO26_NMS_FREE
      else -> YoloPostprocessMode.YOLO_ANCHOR_FREE_NMS
    }
  }

  private fun isSplitBoxTensor(dims: IntArray?): Boolean {
    if (dims == null || dims.size < 2) return false
    return dims.last() == 4 || (dims.size >= 2 && dims[dims.size - 2] == 4 && dims.last() > 8)
  }

  fun decodeSplitHeads(
    boxesOutput: FloatArray,
    boxesDims: IntArray?,
    secondaryOutputs: List<Pair<FloatArray, IntArray?>>,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    iouThreshold: Float = 0.45f,
  ): List<VisionDetection> {
    if (boxesOutput.size < 4 || secondaryOutputs.isEmpty()) return emptyList()
    val numBoxes =
      when {
        boxesDims != null && boxesDims.last() == 4 -> boxesOutput.size / 4
        boxesDims != null && boxesDims.size >= 2 && boxesDims[boxesDims.size - 2] == 4 -> boxesDims.last()
        boxesOutput.size % 4 == 0 -> boxesOutput.size / 4
        else -> return emptyList()
      }
    if (numBoxes <= 0) return emptyList()
    val boxesChannelsFirst =
      boxesDims != null && boxesDims.size >= 2 && boxesDims[boxesDims.size - 2] == 4 && boxesDims.last() == numBoxes

    val scoresPair = secondaryOutputs.firstOrNull { (arr, _) -> arr.size >= numBoxes } ?: return emptyList()
    val scoresArr = scoresPair.first
    val classesPair = secondaryOutputs.getOrNull(1)?.takeIf { it.first.size == numBoxes }

    val numClasses =
      if (classesPair == null && scoresArr.size >= numBoxes && scoresArr.size % numBoxes == 0) {
        (scoresArr.size / numBoxes).coerceAtLeast(1)
      } else {
        1
      }

    val candidates = ArrayList<VisionDetection>(32)
    for (i in 0 until numBoxes) {
      val bestCls: Int
      val bestConf: Float
      if (classesPair != null) {
        bestConf = normalizeScore(scoresArr[i])
        bestCls = classesPair.first[i].toInt().coerceAtLeast(0)
      } else {
        var bCls = -1
        var bScore = threshold
        for (c in 0 until numClasses) {
          val s = normalizeScore(scoresArr[i * numClasses + c])
          if (s >= bScore) {
            bScore = s
            bCls = c
          }
        }
        bestCls = bCls
        bestConf = bScore
      }
      if (bestCls < 0 || bestConf < threshold) continue

      val v0 = if (boxesChannelsFirst) boxesOutput[i] else boxesOutput[i * 4]
      val v1 = if (boxesChannelsFirst) boxesOutput[numBoxes + i] else boxesOutput[i * 4 + 1]
      val v2 = if (boxesChannelsFirst) boxesOutput[2 * numBoxes + i] else boxesOutput[i * 4 + 2]
      val v3 = if (boxesChannelsFirst) boxesOutput[3 * numBoxes + i] else boxesOutput[i * 4 + 3]

      val isPixelCoords = max(max(v0, v2), max(v1, v3)) > 2.0f
      val sx = if (isPixelCoords) 1.0f / inputWidth.coerceAtLeast(1) else 1.0f
      val sy = if (isPixelCoords) 1.0f / inputHeight.coerceAtLeast(1) else 1.0f
      // Handle [x1,y1,x2,y2] when v2>v0 && v3>v1 and [cx,cy,w,h] otherwise
      val (tx1, ty1, tx2, ty2) =
        if (v2 > v0 && v3 > v1) {
          floatArrayOf(v0 * sx, v1 * sy, v2 * sx, v3 * sy)
        } else {
          val hw = v2 * sx * 0.5f
          val hh = v3 * sy * 0.5f
          floatArrayOf(v0 * sx - hw, v1 * sy - hh, v0 * sx + hw, v1 * sy + hh)
        }
      val box =
        letterbox?.unmapNormalizedBox(tx1, ty1, tx2, ty2)
          ?: RectF(tx1.coerceIn(0f, 1f), ty1.coerceIn(0f, 1f), tx2.coerceIn(0f, 1f), ty2.coerceIn(0f, 1f))
      if (box.width() > 0.008f && box.height() > 0.008f) {
        candidates.add(VisionDetection(bestCls, labelLookup(bestCls), bestConf, box))
      }
    }
    return applyClassAwareNms(candidates, iouThreshold).map { it.first }
  }

  fun decodeYolo26NmsFree(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
  ): List<VisionDetection> {
    if (output.size % 6 != 0) return emptyList()
    val results = ArrayList<VisionDetection>(16)
    var i = 0
    while (i + 5 < output.size) {
      val rawConf = output[i + 4]
      val conf = if (rawConf in 0f..1f) rawConf else normalizeScore(rawConf)
      if (conf >= threshold && conf <= 1.0f) {
        val rawX1 = output[i]
        val rawY1 = output[i + 1]
        val rawX2 = output[i + 2]
        val rawY2 = output[i + 3]
        val isPixelCoords = max(max(rawX1, rawX2), max(rawY1, rawY2)) > 2.0f
        val scaleX = if (isPixelCoords) 1.0f / inputWidth.coerceAtLeast(1) else 1.0f
        val scaleY = if (isPixelCoords) 1.0f / inputHeight.coerceAtLeast(1) else 1.0f
        val tx1 = min(rawX1, rawX2) * scaleX
        val ty1 = min(rawY1, rawY2) * scaleY
        val tx2 = max(rawX1, rawX2) * scaleX
        val ty2 = max(rawY1, rawY2) * scaleY
        val box =
          letterbox?.unmapNormalizedBox(tx1, ty1, tx2, ty2)
            ?: RectF(tx1.coerceIn(0f, 1f), ty1.coerceIn(0f, 1f), tx2.coerceIn(0f, 1f), ty2.coerceIn(0f, 1f))
        if (box.width() > 0.008f && box.height() > 0.008f) {
          val classId = output[i + 5].toInt().coerceAtLeast(0)
          results.add(
            VisionDetection(
              classId = classId,
              label = labelLookup(classId),
              confidence = conf,
              boxNormalized = box,
            )
          )
        }
      }
      i += 6
    }
    return results
  }

  fun decodeAnchorFreeWithNms(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    outputDims: IntArray? = null,
    numClassesHint: Int = 80,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    iouThreshold: Float = 0.45f,
    protoOutput: FloatArray? = null,
    protoDims: IntArray? = null,
  ): List<VisionDetection> {
    val protoLayout = parseProtoLayout(protoOutput, protoDims)
    val maskDim = protoLayout?.maskDim ?: 0

    val d1 = if (outputDims != null && outputDims.size >= 2) outputDims[outputDims.size - 2] else -1
    val d2 = outputDims?.lastOrNull() ?: -1

    val channelsFirst: Boolean
    val channels: Int
    val numAnchors: Int

    val expectedC = (numClassesHint + 4 + maskDim).coerceAtLeast(5)
    if (d1 == expectedC && d2 != expectedC && d1 * d2 == output.size) {
      channelsFirst = true
      channels = d1
      numAnchors = d2
    } else if (d2 == expectedC && d1 != expectedC && d1 * d2 == output.size) {
      channelsFirst = false
      numAnchors = d1
      channels = d2
    } else if (d1 in 5..1024 && d2 > d1 && d1 * d2 == output.size) {
      channelsFirst = true
      channels = d1
      numAnchors = d2
    } else if (d2 in 5..1024 && d1 > d2 && d1 * d2 == output.size) {
      channelsFirst = false
      numAnchors = d1
      channels = d2
    } else {
      channels = if (output.size % expectedC == 0) expectedC else (84 + maskDim)
      if (output.size % channels != 0) return emptyList()
      numAnchors = output.size / channels
      channelsFirst = true
    }

    val effectiveMaskDim = if (protoLayout != null && channels > 4 + maskDim) maskDim else 0
    val numClasses = (channels - 4 - effectiveMaskDim).coerceAtLeast(1)

    // Probe quickly whether scores look like raw logits (outside [0, 1]) so open-vocab exports work smoothly
    var needsSigmoid = false
    val probeStep = (numAnchors / 16).coerceAtLeast(1)
    var probeIdx = 0
    while (probeIdx < numAnchors && !needsSigmoid) {
      val s =
        if (channelsFirst) output[4 * numAnchors + probeIdx]
        else output[probeIdx * channels + 4]
      if (s < -0.001f || s > 1.001f) {
        needsSigmoid = true
      }
      probeIdx += probeStep
    }

    val candidates = ArrayList<Pair<VisionDetection, Int>>(32)
    for (a in 0 until numAnchors) {
      var bestCls = -1
      var bestScore = threshold
      for (c in 0 until numClasses) {
        val raw =
          if (channelsFirst) output[(4 + c) * numAnchors + a]
          else output[a * channels + (4 + c)]
        val score = if (needsSigmoid) sigmoid(raw) else raw
        if (score >= bestScore && score <= 1.0f) {
          bestScore = score
          bestCls = c
        }
      }
      if (bestCls < 0) continue

      val cx = if (channelsFirst) output[a] else output[a * channels]
      val cy = if (channelsFirst) output[numAnchors + a] else output[a * channels + 1]
      val bw = if (channelsFirst) output[2 * numAnchors + a] else output[a * channels + 2]
      val bh = if (channelsFirst) output[3 * numAnchors + a] else output[a * channels + 3]

      val isPixelCoords = max(max(cx, bw), max(cy, bh)) > 2.0f
      val normScaleX = if (isPixelCoords) 1.0f / inputWidth.coerceAtLeast(1) else 1.0f
      val normScaleY = if (isPixelCoords) 1.0f / inputHeight.coerceAtLeast(1) else 1.0f

      val halfW = (bw * normScaleX) * 0.5f
      val halfH = (bh * normScaleY) * 0.5f
      val cxN = cx * normScaleX
      val cyN = cy * normScaleY
      val tx1 = cxN - halfW
      val ty1 = cyN - halfH
      val tx2 = cxN + halfW
      val ty2 = cyN + halfH

      val box =
        letterbox?.unmapNormalizedBox(tx1, ty1, tx2, ty2)
          ?: RectF(tx1.coerceIn(0f, 1f), ty1.coerceIn(0f, 1f), tx2.coerceIn(0f, 1f), ty2.coerceIn(0f, 1f))
      if (box.width() > 0.008f && box.height() > 0.008f) {
        candidates.add(
          VisionDetection(
            classId = bestCls,
            label = labelLookup(bestCls),
            confidence = bestScore,
            boxNormalized = box,
          ) to a
        )
      }
    }

    if (candidates.isEmpty()) return emptyList()
    val kept = applyClassAwareNms(candidates, iouThreshold)
    if (protoLayout == null || effectiveMaskDim <= 0) {
      return kept.map { it.first }
    }

    val coeffs = FloatArray(effectiveMaskDim)
    return kept.map { (det, anchorIdx) ->
      val coeffOffset = 4 + numClasses
      for (m in 0 until effectiveMaskDim) {
        coeffs[m] =
          if (channelsFirst) output[(coeffOffset + m) * numAnchors + anchorIdx]
          else output[anchorIdx * channels + coeffOffset + m]
      }
      val mask = buildCroppedSegmentationMask(det.boxNormalized, coeffs, protoLayout, letterbox)
      det.copy(segmentationMask = mask)
    }
  }

  @JvmName("applyClassAwareNmsIndexed")
  private fun applyClassAwareNms(
    candidates: MutableList<Pair<VisionDetection, Int>>,
    iouThreshold: Float,
  ): List<Pair<VisionDetection, Int>> {
    if (candidates.isEmpty()) return emptyList()
    candidates.sortByDescending { it.first.confidence }
    val kept = ArrayList<Pair<VisionDetection, Int>>(candidates.size.coerceAtMost(100))
    val suppressed = BooleanArray(candidates.size)
    for (i in candidates.indices) {
      if (suppressed[i]) continue
      val a = candidates[i]
      kept.add(a)
      if (kept.size >= 100) break
      for (j in i + 1 until candidates.size) {
        if (suppressed[j] || candidates[j].first.classId != a.first.classId) continue
        if (rectIoU(a.first.boxNormalized, candidates[j].first.boxNormalized) > iouThreshold) {
          suppressed[j] = true
        }
      }
    }
    return kept
  }

  private data class ProtoLayout(
    val data: FloatArray,
    val maskDim: Int,
    val mh: Int,
    val mw: Int,
    val channelsFirst: Boolean,
  )

  private fun parseProtoLayout(proto: FloatArray?, dims: IntArray?): ProtoLayout? {
    if (proto == null || proto.isEmpty() || dims == null || dims.size != 4) return null
    val d1 = dims[1]
    val d2 = dims[2]
    val d3 = dims[3]
    return when {
      d1 in 16..64 && d2 >= 16 && d3 >= 16 && d1 * d2 * d3 <= proto.size ->
        ProtoLayout(proto, maskDim = d1, mh = d2, mw = d3, channelsFirst = true)
      d3 in 16..64 && d1 >= 16 && d2 >= 16 && d1 * d2 * d3 <= proto.size ->
        ProtoLayout(proto, maskDim = d3, mh = d1, mw = d2, channelsFirst = false)
      else -> null
    }
  }

  private fun buildCroppedSegmentationMask(
    srcBox: RectF,
    coeffs: FloatArray,
    proto: ProtoLayout,
    letterbox: LetterboxTransform?,
  ): SegmentationMask {
    val gw = MASK_GRID_SIZE
    val gh = MASK_GRID_SIZE
    val bytes = ByteArray(gw * gh)
    val planeSize = proto.mh * proto.mw
    for (gy in 0 until gh) {
      val srcY = srcBox.top + ((gy + 0.5f) / gh) * srcBox.height()
      val tenY = letterbox?.srcNormToTensorNormY(srcY) ?: srcY
      val py = (tenY * proto.mh).toInt().coerceIn(0, proto.mh - 1)
      for (gx in 0 until gw) {
        val srcX = srcBox.left + ((gx + 0.5f) / gw) * srcBox.width()
        val tenX = letterbox?.srcNormToTensorNormX(srcX) ?: srcX
        val px = (tenX * proto.mw).toInt().coerceIn(0, proto.mw - 1)
        var acc = 0f
        if (proto.channelsFirst) {
          val spatialIdx = py * proto.mw + px
          for (m in 0 until proto.maskDim) {
            acc += coeffs[m] * proto.data[m * planeSize + spatialIdx]
          }
        } else {
          val base = (py * proto.mw + px) * proto.maskDim
          for (m in 0 until proto.maskDim) {
            acc += coeffs[m] * proto.data[base + m]
          }
        }
        val prob = sigmoid(acc)
        bytes[gy * gw + gx] =
          if (prob >= 0.45f) ((prob * 255f).toInt().coerceIn(0, 255)).toByte() else 0
      }
    }
    return SegmentationMask(gw, gh, bytes)
  }

  fun decodeObb(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    outputDims: IntArray? = null,
    numClassesHint: Int = 15,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    iouThreshold: Float = 0.45f,
  ): List<VisionDetection> {
    if (output.isEmpty()) return emptyList()
    val d1 = if (outputDims != null && outputDims.size >= 2) outputDims[outputDims.size - 2] else -1
    val d2 = outputDims?.lastOrNull() ?: -1

    // Format A: NMS-free [1, N, 7] => cx, cy, w, h, conf, cls, angleRadOrDeg
    if (d2 == 7 && d1 > 0 && d1 * 7 <= output.size) {
      val list = ArrayList<VisionDetection>(16)
      for (i in 0 until d1) {
        val base = i * 7
        val conf = normalizeScore(output[base + 4])
        if (conf < threshold) continue
        val cx = output[base]
        val cy = output[base + 1]
        val bw = output[base + 2]
        val bh = output[base + 3]
        val isPx = max(max(cx, bw), max(cy, bh)) > 2.0f
        val sx = if (isPx) 1f / inputWidth.coerceAtLeast(1) else 1f
        val sy = if (isPx) 1f / inputHeight.coerceAtLeast(1) else 1f
        val hw = bw * sx * 0.5f
        val hh = bh * sy * 0.5f
        val box =
          letterbox?.unmapNormalizedBox(cx * sx - hw, cy * sy - hh, cx * sx + hw, cy * sy + hh)
            ?: RectF((cx * sx - hw).coerceIn(0f, 1f), (cy * sy - hh).coerceIn(0f, 1f), (cx * sx + hw).coerceIn(0f, 1f), (cy * sy + hh).coerceIn(0f, 1f))
        if (box.width() > 0.008f && box.height() > 0.008f) {
          val cls = output[base + 5].toInt().coerceAtLeast(0)
          val rawAngle = output[base + 6]
          val angleDeg = if (kotlin.math.abs(rawAngle) <= 3.2f) Math.toDegrees(rawAngle.toDouble()).toFloat() else rawAngle
          list.add(VisionDetection(cls, labelLookup(cls), conf, box, obbAngleDeg = angleDeg))
        }
      }
      return list
    }

    // Format B: Ultralytics anchor-free OBB [1, 5 + C, N] or [1, N, 5 + C] (last channel is angle)
    val expectedC = (numClassesHint + 5).coerceAtLeast(6)
    val channelsFirst: Boolean
    val channels: Int
    val numAnchors: Int
    when {
      d1 == expectedC && d2 != expectedC && d1 * d2 == output.size -> {
        channelsFirst = true; channels = d1; numAnchors = d2
      }
      d2 == expectedC && d1 != expectedC && d1 * d2 == output.size -> {
        channelsFirst = false; numAnchors = d1; channels = d2
      }
      d1 in 6..1024 && d2 > d1 && d1 * d2 == output.size -> {
        channelsFirst = true; channels = d1; numAnchors = d2
      }
      d2 in 6..1024 && d1 > d2 && d1 * d2 == output.size -> {
        channelsFirst = false; numAnchors = d1; channels = d2
      }
      else -> return emptyList()
    }
    val numClasses = (channels - 5).coerceAtLeast(1)
    val candidates = ArrayList<Pair<VisionDetection, Int>>(24)
    for (a in 0 until numAnchors) {
      var bestCls = -1
      var bestScore = threshold
      for (c in 0 until numClasses) {
        val raw = if (channelsFirst) output[(4 + c) * numAnchors + a] else output[a * channels + (4 + c)]
        val score = normalizeScore(raw)
        if (score >= bestScore && score <= 1.0f) {
          bestScore = score
          bestCls = c
        }
      }
      if (bestCls < 0) continue
      val cx = if (channelsFirst) output[a] else output[a * channels]
      val cy = if (channelsFirst) output[numAnchors + a] else output[a * channels + 1]
      val bw = if (channelsFirst) output[2 * numAnchors + a] else output[a * channels + 2]
      val bh = if (channelsFirst) output[3 * numAnchors + a] else output[a * channels + 3]
      val rawAngle =
        if (channelsFirst) output[(4 + numClasses) * numAnchors + a]
        else output[a * channels + 4 + numClasses]
      val angleDeg =
        if (kotlin.math.abs(rawAngle) <= 3.2f) Math.toDegrees(rawAngle.toDouble()).toFloat() else rawAngle
      val isPx = max(max(cx, bw), max(cy, bh)) > 2.0f
      val sx = if (isPx) 1f / inputWidth.coerceAtLeast(1) else 1f
      val sy = if (isPx) 1f / inputHeight.coerceAtLeast(1) else 1f
      val hw = bw * sx * 0.5f
      val hh = bh * sy * 0.5f
      val box =
        letterbox?.unmapNormalizedBox(cx * sx - hw, cy * sy - hh, cx * sx + hw, cy * sy + hh)
          ?: RectF((cx * sx - hw).coerceIn(0f, 1f), (cy * sy - hh).coerceIn(0f, 1f), (cx * sx + hw).coerceIn(0f, 1f), (cy * sy + hh).coerceIn(0f, 1f))
      if (box.width() > 0.008f && box.height() > 0.008f) {
        candidates.add(
          VisionDetection(bestCls, labelLookup(bestCls), bestScore, box, obbAngleDeg = angleDeg) to a
        )
      }
    }
    return applyClassAwareNms(candidates, iouThreshold).map { it.first }
  }

  fun decodePose(
    output: FloatArray,
    inputWidth: Int,
    inputHeight: Int,
    threshold: Float,
    outputDims: IntArray? = null,
    letterbox: LetterboxTransform? = null,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    iouThreshold: Float = 0.45f,
  ): List<VisionDetection> {
    if (output.isEmpty()) return emptyList()
    val d1 = if (outputDims != null && outputDims.size >= 2) outputDims[outputDims.size - 2] else -1
    val d2 = outputDims?.lastOrNull() ?: -1

    val channelsFirst: Boolean
    val channels: Int
    val numAnchors: Int
    when {
      d1 in 55..58 && d2 > d1 && d1 * d2 == output.size -> {
        channelsFirst = true; channels = d1; numAnchors = d2
      }
      d2 in 55..58 && d1 > d2 && d1 * d2 == output.size -> {
        channelsFirst = false; numAnchors = d1; channels = d2
      }
      output.size % 56 == 0 -> {
        channelsFirst = true; channels = 56; numAnchors = output.size / 56
      }
      else -> return emptyList()
    }

    val candidates = ArrayList<Pair<VisionDetection, Int>>(24)
    val kptOffset = channels - 51
    val unscaledW = (letterbox?.let { it.srcWidth * it.scale } ?: inputWidth.toFloat()).coerceAtLeast(1f)
    val unscaledH = (letterbox?.let { it.srcHeight * it.scale } ?: inputHeight.toFloat()).coerceAtLeast(1f)
    val padX = letterbox?.padX ?: 0f
    val padY = letterbox?.padY ?: 0f

    for (a in 0 until numAnchors) {
      val rawScore = if (channelsFirst) output[4 * numAnchors + a] else output[a * channels + 4]
      val conf = normalizeScore(rawScore)
      if (conf < threshold || conf > 1.0f) continue

      val cx = if (channelsFirst) output[a] else output[a * channels]
      val cy = if (channelsFirst) output[numAnchors + a] else output[a * channels + 1]
      val bw = if (channelsFirst) output[2 * numAnchors + a] else output[a * channels + 2]
      val bh = if (channelsFirst) output[3 * numAnchors + a] else output[a * channels + 3]
      val isPx = max(max(cx, bw), max(cy, bh)) > 2.0f
      val sx = if (isPx) 1f / inputWidth.coerceAtLeast(1) else 1f
      val sy = if (isPx) 1f / inputHeight.coerceAtLeast(1) else 1f
      val hw = bw * sx * 0.5f
      val hh = bh * sy * 0.5f
      val box =
        letterbox?.unmapNormalizedBox(cx * sx - hw, cy * sy - hh, cx * sx + hw, cy * sy + hh)
          ?: RectF((cx * sx - hw).coerceIn(0f, 1f), (cy * sy - hh).coerceIn(0f, 1f), (cx * sx + hw).coerceIn(0f, 1f), (cy * sy + hh).coerceIn(0f, 1f))
      if (box.width() <= 0.008f || box.height() <= 0.008f) continue

      val kpts = ArrayList<PoseKeypointNorm>(17)
      for (k in 0 until 17) {
        val baseK = kptOffset + k * 3
        val kxRaw = if (channelsFirst) output[baseK * numAnchors + a] else output[a * channels + baseK]
        val kyRaw = if (channelsFirst) output[(baseK + 1) * numAnchors + a] else output[a * channels + baseK + 1]
        val kcRaw = if (channelsFirst) output[(baseK + 2) * numAnchors + a] else output[a * channels + baseK + 2]
        val kpx = if (isPx) kxRaw else kxRaw * inputWidth
        val kpy = if (isPx) kyRaw else kyRaw * inputHeight
        val nx = ((kpx - padX) / unscaledW).coerceIn(0f, 1f)
        val ny = ((kpy - padY) / unscaledH).coerceIn(0f, 1f)
        kpts.add(PoseKeypointNorm(nx, ny, normalizeScore(kcRaw)))
      }

      candidates.add(
        VisionDetection(
          classId = 0,
          label = labelLookup(0).ifBlank { "person" },
          confidence = conf,
          boxNormalized = box,
          poseKeypoints = kpts,
        ) to a
      )
    }
    return applyClassAwareNms(candidates, iouThreshold).map { it.first }
  }

  fun decodeClassification(
    output: FloatArray,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
    topK: Int = 5,
  ): List<ClassificationPrediction> {
    if (output.isEmpty()) return emptyList()
    var sum = 0f
    var anyNegative = false
    var anyAboveOne = false
    for (v in output) {
      sum += v
      if (v < -0.001f) anyNegative = true
      if (v > 1.001f) anyAboveOne = true
    }
    val probs =
      if (anyNegative || anyAboveOne || sum < 0.85f || sum > 1.15f) {
        val maxVal = output.maxOrNull() ?: 0f
        val exps = FloatArray(output.size) { exp((output[it] - maxVal).coerceIn(-30f, 30f)) }
        val denom = exps.sum().coerceAtLeast(1e-6f)
        FloatArray(output.size) { exps[it] / denom }
      } else {
        output
      }
    return probs.indices
      .sortedByDescending { probs[it] }
      .take(topK)
      .map { cls ->
        ClassificationPrediction(
          classId = cls,
          label = labelLookup(cls),
          confidence = probs[cls].coerceIn(0f, 1f),
        )
      }
  }

  fun decodeSemanticSeg(
    output: FloatArray,
    outputDims: IntArray?,
    labelLookup: (Int) -> String = LiteRtYolo26Detector::labelFor,
  ): SemanticSegGrid? {
    if (output.isEmpty() || outputDims == null || outputDims.size != 4) return null
    val d1 = outputDims[1]
    val d2 = outputDims[2]
    val d3 = outputDims[3]
    val channelsFirst: Boolean
    val numClasses: Int
    val srcH: Int
    val srcW: Int
    when {
      d3 in 2..200 && d1 >= 16 && d2 >= 16 -> {
        channelsFirst = false; srcH = d1; srcW = d2; numClasses = d3
      }
      d1 in 2..200 && d2 >= 16 && d3 >= 16 -> {
        channelsFirst = true; numClasses = d1; srcH = d2; srcW = d3
      }
      else -> return null
    }
    val gw = min(DENSE_GRID_W, srcW)
    val gh = min(DENSE_GRID_H, srcH)
    val grid = IntArray(gw * gh)
    val counts = HashMap<Int, Int>()
    val plane = srcH * srcW
    for (gy in 0 until gh) {
      val sy = (gy * srcH) / gh
      for (gx in 0 until gw) {
        val sx = (gx * srcW) / gw
        var bestC = 0
        var bestV = Float.NEGATIVE_INFINITY
        for (c in 0 until numClasses) {
          val v =
            if (channelsFirst) output[c * plane + sy * srcW + sx]
            else output[(sy * srcW + sx) * numClasses + c]
          if (v > bestV) {
            bestV = v
            bestC = c
          }
        }
        grid[gy * gw + gx] = bestC
        if (bestC > 0) {
          counts[bestC] = (counts[bestC] ?: 0) + 1
        }
      }
    }
    val topLabels =
      counts.entries
        .sortedByDescending { it.value }
        .take(5)
        .associate { (cls, _) -> cls to labelLookup(cls) }
    return SemanticSegGrid(gw, gh, grid, topLabels)
  }

  fun decodeDepthMap(
    output: FloatArray,
    outputDims: IntArray?,
  ): DepthMap? {
    if (output.isEmpty()) return null
    val srcH: Int
    val srcW: Int
    when {
      outputDims != null && outputDims.size == 4 -> {
        if (outputDims[1] == 1 && outputDims[2] >= 16 && outputDims[3] >= 16) {
          srcH = outputDims[2]; srcW = outputDims[3]
        } else {
          srcH = outputDims[1].coerceAtLeast(1)
          srcW = outputDims[2].coerceAtLeast(1)
        }
      }
      outputDims != null && outputDims.size == 3 -> {
        srcH = outputDims[1].coerceAtLeast(1)
        srcW = outputDims[2].coerceAtLeast(1)
      }
      else -> return null
    }
    if (srcW <= 1 || srcH <= 1 || output.size < srcW * srcH) return null

    val gw = min(DENSE_GRID_W, srcW)
    val gh = min(DENSE_GRID_H, srcH)
    var minV = Float.POSITIVE_INFINITY
    var maxV = Float.NEGATIVE_INFINITY
    val sampled = FloatArray(gw * gh)
    for (gy in 0 until gh) {
      val sy = (gy * srcH) / gh
      for (gx in 0 until gw) {
        val sx = (gx * srcW) / gw
        val v = output[sy * srcW + sx]
        sampled[gy * gw + gx] = v
        if (v.isFinite()) {
          if (v < minV) minV = v
          if (v > maxV) maxV = v
        }
      }
    }
    val span = (maxV - minV).takeIf { it.isFinite() && it > 1e-5f } ?: 1f
    val isMetricLikely = minV >= 0.05f && maxV in 1.2f..80f
    val normalized = FloatArray(gw * gh) { idx ->
      val v = sampled[idx]
      if (!v.isFinite()) 0f
      else if (isMetricLikely) (1f - ((v - minV) / span)).coerceIn(0f, 1f)
      else ((v - minV) / span).coerceIn(0f, 1f)
    }
    return DepthMap(
      width = gw,
      height = gh,
      normalizedInverseDepth = normalized,
      minMeters = if (isMetricLikely) minV.coerceIn(0.2f, 5f) else 0.5f,
      maxMeters = if (isMetricLikely) maxV.coerceIn(2f, 40f) else 12.0f,
      isMetric = isMetricLikely,
    )
  }

  private fun normalizeScore(raw: Float): Float =
    if (raw in 0f..1f) raw else sigmoid(raw)

  private fun sigmoid(x: Float): Float =
    (1.0f / (1.0f + exp(-x.coerceIn(-20f, 20f))))

  private fun applyClassAwareNms(
    candidates: MutableList<VisionDetection>,
    iouThreshold: Float,
  ): List<Pair<VisionDetection, Int>> =
    applyClassAwareNms(candidates.mapIndexed { idx, d -> d to idx }.toMutableList(), iouThreshold)

  private fun rectIoU(a: RectF, b: RectF): Float {
    val il = max(a.left, b.left)
    val it = max(a.top, b.top)
    val ir = min(a.right, b.right)
    val ib = min(a.bottom, b.bottom)
    val iw = max(0f, ir - il)
    val ih = max(0f, ib - it)
    val inter = iw * ih
    if (inter <= 0f) return 0f
    val areaA = max(0f, a.right - a.left) * max(0f, a.bottom - a.top)
    val areaB = max(0f, b.right - b.left) * max(0f, b.bottom - b.top)
    val denom = areaA + areaB - inter
    return if (denom > 1e-6f) inter / denom else 0f
  }
}
