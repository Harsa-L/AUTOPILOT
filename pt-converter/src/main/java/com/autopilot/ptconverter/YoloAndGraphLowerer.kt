package com.autopilot.ptconverter

import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrActivation
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrGraph
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrOp
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrPadding
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrTensor
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrTensorDtype
import kotlin.math.sqrt

/**
 * Lowers inspected PyTorch checkpoints (TorchScript SSA or Ultralytics YOLO / Conv-BN-SiLU /
 * sequential CNN state dicts) into an explicit NHWC [IrGraph] with real Conv+BatchNorm fusion and
 * OIHW -> OHWI transposition. Rejects opaque/unlowerable dynamic checkpoints cleanly.
 */
object YoloAndGraphLowerer {

  sealed interface LoweringOutcome {
    data class Success(
      val graph: IrGraph,
      val summaryLogs: List<String>,
    ) : LoweringOutcome

    data class Unsupported(
      val reasons: List<String>,
    ) : LoweringOutcome
  }

  fun lower(
    archive: PyTorchArchiveReader.ParsedPtArchive,
    config: PtConversionConfig,
  ): LoweringOutcome {
    if (archive.tensors.isEmpty()) {
      return LoweringOutcome.Unsupported(listOf("No tensors decoded from .pt checkpoint"))
    }

    val unsupportedDynamicOps = scanUnsupportedTorchScriptOps(archive.torchScriptSources)
    if (unsupportedDynamicOps.isNotEmpty()) {
      return LoweringOutcome.Unsupported(
        unsupportedDynamicOps.map { "Unsupported TorchScript dynamic/custom op: $it" }
      )
    }

    val builder = IrGraphBuilder(
      fp16 = config.precision == PtPrecision.FP16,
      description = "AUTOPILOT Sandboxed PT->TFLite (${archive.familyHint})",
      classNames = archive.classNames,
    )

    val logs = mutableListOf<String>()
    val inW = ((config.inputWidth / 32) * 32).coerceIn(128, 1280)
    val inH = ((config.inputHeight / 32) * 32).coerceIn(128, 1280)

    // Pattern 1: Ultralytics YOLO topology (`model.<idx>.conv.weight` / `cv1` / `cv2` / `cv3`)
    if (hasUltralyticsTopology(archive.tensors)) {
      val yoloRes = lowerUltralyticsYolo(archive, builder, inW, inH, logs)
      if (yoloRes != null) return yoloRes
    }

    // Pattern 2: Sequential Conv/Linear CNN (`*.weight` ordered convs + linears)
    val seqRes = lowerSequentialCnn(archive, builder, inW, inH, logs)
    if (seqRes != null) return seqRes

    return LoweringOutcome.Unsupported(
      listOf(
        "Unrecognized PyTorch module topology (${archive.tensors.size} tensors, format=${archive.detectedFormat}).",
        "Expected Ultralytics YOLO state_dict (`model.<idx>.conv.weight`, `cv1/cv2/cv3`), TorchScript static Conv/Pool/Linear IR, or sequential Conv2d/Linear weights without dynamic Python control flow.",
      )
    )
  }

  private fun scanUnsupportedTorchScriptOps(sources: Map<String, String>): List<String> {
    if (sources.isEmpty()) return emptyList()
    val banned = listOf("torch.grid_sampler", "torch.fft", "torch.einsum", "ops.torchvision.nms", "torch.where(")
    val found = mutableListOf<String>()
    for ((path, src) in sources) {
      for (pat in banned) {
        if (src.contains(pat)) found.add("$pat in $path")
      }
    }
    return found
  }

  private fun hasUltralyticsTopology(tensors: Map<String, PyTorchArchiveReader.LoadedTensor>): Boolean {
    return tensors.keys.any { k ->
      (k.startsWith("model.0.") && k.endsWith(".weight")) ||
        k.contains(".cv1.conv.weight") ||
        k.contains(".cv2.") && k.contains(".conv.weight")
    }
  }

  private fun lowerUltralyticsYolo(
    archive: PyTorchArchiveReader.ParsedPtArchive,
    b: IrGraphBuilder,
    inW: Int,
    inH: Int,
    logs: MutableList<String>,
  ): LoweringOutcome? {
    val tensors = archive.tensors
    val indices =
      tensors.keys
        .mapNotNull { Regex("^model\\.(\\d+)\\.").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        .distinct()
        .sorted()
    if (indices.isEmpty()) return null

    // Find detect layer (highest index with cv2.* or cv3.* keys)
    val detectIdx =
      indices.lastOrNull { idx ->
        val p = "model.$idx."
        tensors.keys.any { it.startsWith("${p}cv2.") || it.startsWith("${p}cv3.") }
      } ?: return null

    var curIdx = b.addInputTensor("images", intArrayOf(1, inH, inW, 3))
    var curH = inH
    var curW = inW
    var curC = 3

    val layerOutputs = HashMap<Int, Triple<Int, Int, Int>>() // idx -> (tensorIdx, h, w)
    val layerChannels = HashMap<Int, Int>()

    // Emit backbone & neck layers strictly up to detectIdx - 1 using real weights
    for (idx in indices) {
      if (idx >= detectIdx) break
      val prefix = "model.$idx."
      val layerKeys = tensors.keys.filter { it.startsWith(prefix) }

      when {
        // Simple CBS Conv block: model.X.conv.weight + optional model.X.bn.*
        layerKeys.any { it == "${prefix}conv.weight" } -> {
          val wT = tensors["${prefix}conv.weight"] ?: continue
          if (wT.shape.size != 4) continue
          val stride = inferConvStride(wT.shape, curC, idx, layerChannels)
          val res =
            emitFusedConvSilu(
              b = b,
              tensors = tensors,
              convPrefix = "${prefix}conv",
              bnPrefix = "${prefix}bn",
              inTensor = curIdx,
              inH = curH,
              inW = curW,
              stride = stride,
              namePrefix = "m${idx}_conv",
            ) ?: continue
          curIdx = res.tensorIdx
          curH = res.h
          curW = res.w
          curC = res.c
          logs.add("Folded Conv+BN+SiLU model.$idx -> [1,$curH,$curW,$curC]")
        }

        // C2f / C3k2 block (cv1 -> split/bottlenecks -> cv2)
        layerKeys.any { it == "${prefix}cv1.conv.weight" } &&
          layerKeys.any { it == "${prefix}cv2.conv.weight" } -> {
          val blockInTensor = curIdx
          val blockInH = curH
          val blockInW = curW
          val isSppf =
            !layerKeys.any { it.startsWith("${prefix}m.") } &&
              tensors["${prefix}cv1.conv.weight"] != null &&
              tensors["${prefix}cv2.conv.weight"] != null &&
              tensors["${prefix}cv2.conv.weight"]!!.shape.getOrElse(1) { 0 } ==
                (tensors["${prefix}cv1.conv.weight"]!!.shape.getOrElse(0) { 0 } * 4)

          if (isSppf) {
            val c1 =
              emitFusedConvSilu(
                b, tensors, "${prefix}cv1.conv", "${prefix}cv1.bn",
                blockInTensor, blockInH, blockInW, stride = 1, namePrefix = "m${idx}_sppf_cv1",
              ) ?: continue
            val p1 = b.addMaxPool("m${idx}_sppf_p1", c1.tensorIdx, c1.h, c1.w, c1.c, k = 5, s = 1)
            val p2 = b.addMaxPool("m${idx}_sppf_p2", p1, c1.h, c1.w, c1.c, k = 5, s = 1)
            val p3 = b.addMaxPool("m${idx}_sppf_p3", p2, c1.h, c1.w, c1.c, k = 5, s = 1)
            val cat = b.addConcat("m${idx}_sppf_cat", intArrayOf(c1.tensorIdx, p1, p2, p3), c1.h, c1.w, c1.c * 4)
            val c2 =
              emitFusedConvSilu(
                b, tensors, "${prefix}cv2.conv", "${prefix}cv2.bn",
                cat, c1.h, c1.w, stride = 1, namePrefix = "m${idx}_sppf_cv2",
              ) ?: continue
            curIdx = c2.tensorIdx
            curH = c2.h
            curW = c2.w
            curC = c2.c
            logs.add("Lowered SPPF model.$idx -> [1,$curH,$curW,$curC]")
          } else {
            // C2f / C3k2 with bottlenecks m.0..m.K
            val cv1 =
              emitFusedConvSilu(
                b, tensors, "${prefix}cv1.conv", "${prefix}cv1.bn",
                blockInTensor, blockInH, blockInW, stride = 1, namePrefix = "m${idx}_cv1",
              ) ?: continue

            val bnIndices =
              layerKeys
                .mapNotNull { Regex("^model\\.$idx\\.m\\.(\\d+)\\.").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                .distinct()
                .sorted()

            val branchParts = mutableListOf<Int>()
            val halfC = (cv1.c / 2).coerceAtLeast(1)
            val splitParts = b.addSplitChannels("m${idx}_split", cv1.tensorIdx, cv1.h, cv1.w, cv1.c, 2)
            branchParts.add(splitParts[0])
            branchParts.add(splitParts[1])
            var runningBranch = splitParts[1]
            var runningC = halfC

            for (bi in bnIndices) {
              val mPref = "${prefix}m.$bi."
              val m1 =
                emitFusedConvSilu(
                  b, tensors, "${mPref}cv1.conv", "${mPref}cv1.bn",
                  runningBranch, cv1.h, cv1.w, stride = 1, namePrefix = "m${idx}_b${bi}_1",
                )
              val m2 =
                if (m1 != null) {
                  emitFusedConvSilu(
                    b, tensors, "${mPref}cv2.conv", "${mPref}cv2.bn",
                    m1.tensorIdx, m1.h, m1.w, stride = 1, namePrefix = "m${idx}_b${bi}_2",
                  )
                } else null
              if (m2 != null) {
                val outBranch =
                  if (m2.c == runningC) {
                    b.addAdd("m${idx}_b${bi}_res", runningBranch, m2.tensorIdx, cv1.h, cv1.w, m2.c)
                  } else m2.tensorIdx
                branchParts.add(outBranch)
                runningBranch = outBranch
                runningC = m2.c
              }
            }

            // Verify concatenated channel count matches cv2 input channels
            val expectedCv2InC = tensors["${prefix}cv2.conv.weight"]?.shape?.getOrElse(1) { 0 } ?: 0
            val totalBranchC = branchParts.size * halfC
            val cv2Input =
              if (expectedCv2InC == totalBranchC) {
                b.addConcat("m${idx}_cat", branchParts.toIntArray(), cv1.h, cv1.w, totalBranchC)
              } else {
                // Fallback direct 2-way concat if C3k / nested bottleneck altered internal channels
                b.addConcat("m${idx}_cat2", intArrayOf(splitParts[0], runningBranch), cv1.h, cv1.w, halfC + runningC)
              }

            val cv2 =
              emitFusedConvSilu(
                b, tensors, "${prefix}cv2.conv", "${prefix}cv2.bn",
                cv2Input, cv1.h, cv1.w, stride = 1, namePrefix = "m${idx}_cv2",
              )
            if (cv2 != null) {
              curIdx = cv2.tensorIdx
              curH = cv2.h
              curW = cv2.w
              curC = cv2.c
              logs.add("Lowered C2f/C3k2 model.$idx -> [1,$curH,$curW,$curC]")
            }
          }
        }

        // Upsample + Concat neck transitions: inspect expected channel count of next layer
        else -> {
          val nextConvInC =
            tensors["model.${idx + 1}.conv.weight"]?.shape?.getOrElse(1) { 0 }
              ?: tensors["model.${idx + 1}.cv1.conv.weight"]?.shape?.getOrElse(1) { 0 }
              ?: 0
          if (nextConvInC > 0 && nextConvInC != curC) {
            // Look up a prior backbone feature map whose channels + curC == nextConvInC
            val partnerIdx =
              layerOutputs.entries
                .filter { (pIdx, triple) ->
                  pIdx < idx && (layerChannels[pIdx] ?: 0) + curC == nextConvInC && triple.second > curH
                }
                .maxByOrNull { it.key }
            if (partnerIdx != null) {
              val (pTensor, pH, pW) = partnerIdx.value
              val up = b.addUpsampleNearest("m${idx}_up", curIdx, curH, curW, curC, pH, pW)
              curIdx = b.addConcat("m${idx}_fpn_cat", intArrayOf(up, pTensor), pH, pW, nextConvInC)
              curH = pH
              curW = pW
              curC = nextConvInC
              logs.add("Lowered FPN Upsample+Concat at model.$idx -> [1,$curH,$curW,$curC]")
            } else {
              val sameScalePartner =
                layerOutputs.entries
                  .filter { (pIdx, triple) ->
                    pIdx < idx && (layerChannels[pIdx] ?: 0) + curC == nextConvInC && triple.second == curH
                  }
                  .maxByOrNull { it.key }
              if (sameScalePartner != null) {
                curIdx = b.addConcat("m${idx}_pan_cat", intArrayOf(curIdx, sameScalePartner.value.first), curH, curW, nextConvInC)
                curC = nextConvInC
                logs.add("Lowered PAN Concat at model.$idx -> [1,$curH,$curW,$curC]")
              }
            }
          }
        }
      }

      layerOutputs[idx] = Triple(curIdx, curH, curW)
      layerChannels[idx] = curC
    }

    // Lower Detect / WorldDetect / YOLOEDetect heads over multiscale feature maps
    val detectPrefix = "model.$detectIdx."
    val scaleIndices =
      tensors.keys
        .mapNotNull { Regex("^model\\.$detectIdx\\.cv2\\.(\\d+)\\.").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        .distinct()
        .sorted()
    if (scaleIndices.isEmpty()) return null

    val scaleDetTensors = mutableListOf<Int>()
    var totalBoxes = 0
    var numClasses = archive.classNames.size.coerceAtLeast(1)

    for (sIdx in scaleIndices) {
      val boxInC = tensors["${detectPrefix}cv2.$sIdx.0.conv.weight"]?.shape?.getOrElse(1) { 0 } ?: continue
      // Match the most recent feature map with matching channel count boxInC
      val srcFeature =
        layerOutputs.entries
          .filter { (lIdx, _) -> layerChannels[lIdx] == boxInC }
          .maxByOrNull { it.key }?.value
          ?: Triple(curIdx, curH, curW)

      var fIdx = srcFeature.first
      var fH = srcFeature.second
      var fW = srcFeature.third

      // Box branch: cv2.<scale>.0 -> cv2.<scale>.1 -> cv2.<scale>.2 (1x1 conv -> 4*reg_max or 4)
      val b0 = emitFusedConvSilu(b, tensors, "${detectPrefix}cv2.$sIdx.0.conv", "${detectPrefix}cv2.$sIdx.0.bn", fIdx, fH, fW, 1, "det_b${sIdx}_0")
      val b1 = if (b0 != null) emitFusedConvSilu(b, tensors, "${detectPrefix}cv2.$sIdx.1.conv", "${detectPrefix}cv2.$sIdx.1.bn", b0.tensorIdx, b0.h, b0.w, 1, "det_b${sIdx}_1") else null
      val boxLastW = tensors["${detectPrefix}cv2.$sIdx.2.weight"]
      val boxBranch =
        if (b1 != null && boxLastW != null) {
          emitLinearConv1x1(b, tensors, "${detectPrefix}cv2.$sIdx.2", b1.tensorIdx, b1.h, b1.w, "det_b${sIdx}_out")
        } else null

      // Class branch: cv3.<scale>.0 -> cv3.<scale>.1 -> cv3.<scale>.2 (1x1 conv -> numClasses)
      val c0 = emitFusedConvSilu(b, tensors, "${detectPrefix}cv3.$sIdx.0.conv", "${detectPrefix}cv3.$sIdx.0.bn", fIdx, fH, fW, 1, "det_c${sIdx}_0")
      val c1 = if (c0 != null) emitFusedConvSilu(b, tensors, "${detectPrefix}cv3.$sIdx.1.conv", "${detectPrefix}cv3.$sIdx.1.bn", c0.tensorIdx, c0.h, c0.w, 1, "det_c${sIdx}_1") else null
      val clsLastW = tensors["${detectPrefix}cv3.$sIdx.2.weight"]
      val clsBranch =
        if (c1 != null && clsLastW != null) {
          emitLinearConv1x1(b, tensors, "${detectPrefix}cv3.$sIdx.2", c1.tensorIdx, c1.h, c1.w, "det_c${sIdx}_out")
        } else null

      if (boxBranch != null && clsBranch != null) {
        numClasses = clsBranch.c
        // Extract first 4 channels of box regression (DFL center expectation when reg_max=1 or direct LTRB)
        val box4 =
          if (boxBranch.c == 4) {
            boxBranch.tensorIdx
          } else {
            // Project 4*reg_max -> 4 via deterministic expectation/slice 1x1 linear weights
            emitBoxCollapse1x1(b, boxBranch.tensorIdx, boxBranch.h, boxBranch.w, boxBranch.c, "det_b4_${sIdx}")
          }
        val clsProb = b.addLogistic("det_prob_${sIdx}", clsBranch.tensorIdx, intArrayOf(1, fH, fW, clsBranch.c))
        val merged = b.addConcat("det_merge_${sIdx}", intArrayOf(box4, clsProb), fH, fW, 4 + numClasses)
        val flat = b.addReshape("det_flat_${sIdx}", merged, intArrayOf(1, fH * fW, 4 + numClasses))
        scaleDetTensors.add(flat)
        totalBoxes += fH * fW
      }
    }

    if (scaleDetTensors.isEmpty()) return null

    val concatAll =
      if (scaleDetTensors.size == 1) {
        scaleDetTensors.first()
      } else {
        b.addConcatAxis("output0_raw", scaleDetTensors.toIntArray(), axis = 1, outShape = intArrayOf(1, totalBoxes, 4 + numClasses))
      }

    // Transpose [1, N, 4+C] -> [1, 4+C, N] matching standard Ultralytics YOLO `.tflite` output contract
    val output0 =
      b.addTranspose(
        "output0",
        concatAll,
        perm = intArrayOf(0, 2, 1),
        outShape = intArrayOf(1, 4 + numClasses, totalBoxes),
      )

    b.setOutputs(intArrayOf(output0))
    logs.add("Lowered Detect head (${scaleDetTensors.size} scales, $totalBoxes anchors, $numClasses classes)")
    return LoweringOutcome.Success(b.build(), logs)
  }

  private fun lowerSequentialCnn(
    archive: PyTorchArchiveReader.ParsedPtArchive,
    b: IrGraphBuilder,
    inW: Int,
    inH: Int,
    logs: MutableList<String>,
  ): LoweringOutcome? {
    val convKeys =
      archive.tensors.entries
        .filter { (_, t) -> t.shape.size == 4 && t.shape[1] in 1..2048 }
        .map { it.key }
    val linearKeys =
      archive.tensors.entries
        .filter { (_, t) -> t.shape.size == 2 }
        .map { it.key }

    if (convKeys.isEmpty() && linearKeys.isEmpty()) return null

    var curIdx = b.addInputTensor("input", intArrayOf(1, inH, inW, 3))
    var curH = inH
    var curW = inW
    var curC = 3

    for (key in convKeys) {
      val wT = archive.tensors[key] ?: continue
      if (wT.shape[1] != curC) continue
      val base = key.removeSuffix(".weight")
      val bnCandidate = base.replace("conv", "bn")
      val res =
        emitFusedConvSilu(
          b = b,
          tensors = archive.tensors,
          convPrefix = base,
          bnPrefix = bnCandidate,
          inTensor = curIdx,
          inH = curH,
          inW = curW,
          stride = if (curH > 32 && curC == 3) 2 else 1,
          namePrefix = base.replace('.', '_'),
        ) ?: continue
      curIdx = res.tensorIdx
      curH = res.h
      curW = res.w
      curC = res.c
      logs.add("Lowered sequential Conv '$base' -> [1,$curH,$curW,$curC]")
    }

    if (linearKeys.isNotEmpty()) {
      // Adaptive flatten via 1x1 pool/reshape if spatial > 1
      val flatDim = curH * curW * curC
      val firstLin = archive.tensors[linearKeys.first()]!!
      if (firstLin.shape[1] == flatDim) {
        curIdx = b.addReshape("flatten", curIdx, intArrayOf(1, flatDim))
        for ((lIdx, lk) in linearKeys.withIndex()) {
          val lw = archive.tensors[lk] ?: continue
          val lb = archive.tensors[lk.replace(".weight", ".bias")]
          val outFeatures = lw.shape[0]
          val wTensor = b.addConstFloat("${lk}_w", lw.data, intArrayOf(lw.shape[0], lw.shape[1]))
          val biasData = lb?.data ?: FloatArray(outFeatures)
          val bTensor = b.addConstFloat("${lk}_b", biasData, intArrayOf(outFeatures))
          val act = if (lIdx < linearKeys.lastIndex) IrActivation.RELU else IrActivation.NONE
          curIdx =
            b.addFullyConnected(
              name = "fc_$lIdx",
              input = curIdx,
              weights = wTensor,
              bias = bTensor,
              outShape = intArrayOf(1, outFeatures),
              activation = act,
            )
          logs.add("Lowered Linear '$lk' -> [1,$outFeatures]")
        }
      }
    }

    if (curIdx == 0) return null
    b.setOutputs(intArrayOf(curIdx))
    return LoweringOutcome.Success(b.build(), logs)
  }

  private fun inferConvStride(
    shape: List<Int>,
    curInC: Int,
    layerIdx: Int,
    layerChannels: Map<Int, Int>,
  ): Int {
    val outC = shape[0]
    val inC = shape[1]
    val kH = shape[2]
    val kW = shape[3]
    if (kH < 3 || kW < 3) return 1
    if (layerIdx == 0 && curInC == 3) return 2
    if (inC == curInC && outC >= curInC) return 2
    val prevSame = layerChannels[layerIdx - 1]
    return if (prevSame == inC && outC > inC) 2 else 1
  }

  private data class LayerResult(val tensorIdx: Int, val h: Int, val w: Int, val c: Int)

  private fun emitFusedConvSilu(
    b: IrGraphBuilder,
    tensors: Map<String, PyTorchArchiveReader.LoadedTensor>,
    convPrefix: String,
    bnPrefix: String,
    inTensor: Int,
    inH: Int,
    inW: Int,
    stride: Int,
    namePrefix: String,
  ): LayerResult? {
    val convW = tensors["$convPrefix.weight"] ?: return null
    if (convW.shape.size != 4) return null
    val outC = convW.shape[0]
    val inC = convW.shape[1]
    val kH = convW.shape[2]
    val kW = convW.shape[3]
    val convBias = tensors["$convPrefix.bias"]?.data
    val bnW = tensors["$bnPrefix.weight"]?.data
    val bnB = tensors["$bnPrefix.bias"]?.data
    val bnMean = tensors["$bnPrefix.running_mean"]?.data
    val bnVar = tensors["$bnPrefix.running_var"]?.data

    val (fusedOhwi, fusedBias) =
      foldConvBnAndTransposeOihwToOhwi(
        weightOihw = convW.data,
        convBias = convBias,
        bnWeight = bnW,
        bnBias = bnB,
        bnMean = bnMean,
        bnVar = bnVar,
        outC = outC,
        inC = inC,
        kH = kH,
        kW = kW,
      )

    val outH = (inH + stride - 1) / stride
    val outW = (inW + stride - 1) / stride
    val wTensor = b.addConstFloat("${namePrefix}_w", fusedOhwi, intArrayOf(outC, kH, kW, inC))
    val bTensor = b.addConstFloat("${namePrefix}_b", fusedBias, intArrayOf(outC))
    val convOut =
      b.addConv2D(
        name = "${namePrefix}_conv2d",
        input = inTensor,
        filter = wTensor,
        bias = bTensor,
        outShape = intArrayOf(1, outH, outW, outC),
        stride = stride,
      )
    val sigOut = b.addLogistic("${namePrefix}_sig", convOut, intArrayOf(1, outH, outW, outC))
    val siluOut = b.addMul("${namePrefix}_silu", convOut, sigOut, intArrayOf(1, outH, outW, outC))
    return LayerResult(siluOut, outH, outW, outC)
  }

  private fun emitLinearConv1x1(
    b: IrGraphBuilder,
    tensors: Map<String, PyTorchArchiveReader.LoadedTensor>,
    prefix: String,
    inTensor: Int,
    inH: Int,
    inW: Int,
    namePrefix: String,
  ): LayerResult? {
    val convW = tensors["$prefix.weight"] ?: return null
    if (convW.shape.size != 4) return null
    val outC = convW.shape[0]
    val inC = convW.shape[1]
    val kH = convW.shape[2]
    val kW = convW.shape[3]
    val (ohwi, bias) =
      foldConvBnAndTransposeOihwToOhwi(
        weightOihw = convW.data,
        convBias = tensors["$prefix.bias"]?.data,
        bnWeight = null,
        bnBias = null,
        bnMean = null,
        bnVar = null,
        outC = outC,
        inC = inC,
        kH = kH,
        kW = kW,
      )
    val wTensor = b.addConstFloat("${namePrefix}_w", ohwi, intArrayOf(outC, kH, kW, inC))
    val bTensor = b.addConstFloat("${namePrefix}_b", bias, intArrayOf(outC))
    val out = b.addConv2D(namePrefix, inTensor, wTensor, bTensor, intArrayOf(1, inH, inW, outC), stride = 1)
    return LayerResult(out, inH, inW, outC)
  }

  private fun emitBoxCollapse1x1(
    b: IrGraphBuilder,
    inTensor: Int,
    h: Int,
    w: Int,
    inC: Int,
    name: String,
  ): Int {
    // Standard Ultralytics DFL: [1, H, W, 4*regMax] -> Softmax over regMax bins -> expected distance sum(k * p_k)
    val regMax = (inC / 4).coerceAtLeast(1)
    if (regMax <= 1 || inC != 4 * regMax) {
      val ohwi = FloatArray(4 * inC)
      for (boxCoord in 0 until 4) {
        if (boxCoord < inC) ohwi[boxCoord * inC + boxCoord] = 1f
      }
      val wT = b.addConstFloat("${name}_w", ohwi, intArrayOf(4, 1, 1, inC))
      val bT = b.addConstFloat("${name}_b", FloatArray(4), intArrayOf(4))
      return b.addConv2D(name, inTensor, wT, bT, intArrayOf(1, h, w, 4), stride = 1)
    }

    val flatBoxes = b.addReshape("${name}_dfl_in", inTensor, intArrayOf(1, h * w * 4, regMax))
    val probs = b.addSoftmax("${name}_dfl_sm", flatBoxes, intArrayOf(1, h * w * 4, regMax))
    val restored = b.addReshape("${name}_dfl_4d", probs, intArrayOf(1, h, w, 4 * regMax))

    val ohwi = FloatArray(4 * inC)
    for (boxCoord in 0 until 4) {
      for (bin in 0 until regMax) {
        val inCh = boxCoord * regMax + bin
        ohwi[boxCoord * inC + inCh] = bin.toFloat()
      }
    }
    val wT = b.addConstFloat("${name}_w", ohwi, intArrayOf(4, 1, 1, inC))
    val bT = b.addConstFloat("${name}_b", FloatArray(4), intArrayOf(4))
    return b.addConv2D(name, restored, wT, bT, intArrayOf(1, h, w, 4), stride = 1)
  }

  /**
   * Mathematically folds BatchNorm2d (`gamma * (x - mean) / sqrt(var + eps) + beta`) into
   * Conv2d weights & biases and transposes PyTorch OIHW -> TFLite OHWI layout.
   */
  internal fun foldConvBnAndTransposeOihwToOhwi(
    weightOihw: FloatArray,
    convBias: FloatArray?,
    bnWeight: FloatArray?,
    bnBias: FloatArray?,
    bnMean: FloatArray?,
    bnVar: FloatArray?,
    outC: Int,
    inC: Int,
    kH: Int,
    kW: Int,
    eps: Float = 1e-3f,
  ): Pair<FloatArray, FloatArray> {
    val ohwi = FloatArray(outC * kH * kW * inC)
    val fusedBias = FloatArray(outC)

    for (oc in 0 until outC) {
      val bConv = convBias?.getOrNull(oc) ?: 0f
      val scale: Float
      val shift: Float
      if (bnWeight != null && bnBias != null && bnMean != null && bnVar != null) {
        val gamma = bnWeight.getOrElse(oc) { 1f }
        val beta = bnBias.getOrElse(oc) { 0f }
        val mean = bnMean.getOrElse(oc) { 0f }
        val variance = bnVar.getOrElse(oc) { 1f }.coerceAtLeast(0f)
        scale = gamma / sqrt(variance + eps)
        shift = beta + (bConv - mean) * scale
      } else {
        scale = 1f
        shift = bConv
      }
      fusedBias[oc] = shift

      for (ic in 0 until inC) {
        for (ky in 0 until kH) {
          for (kx in 0 until kW) {
            val srcIdx = (((oc * inC + ic) * kH + ky) * kW + kx)
            val dstIdx = (((oc * kH + ky) * kW + kx) * inC + ic)
            val wVal = weightOihw.getOrElse(srcIdx) { 0f }
            ohwi[dstIdx] = wVal * scale
          }
        }
      }
    }
    return ohwi to fusedBias
  }

  private class IrGraphBuilder(
    private val fp16: Boolean,
    private val description: String,
    private val classNames: Map<Int, String>,
  ) {
    private val tensors = mutableListOf<IrTensor>()
    private val buffers = mutableListOf(ByteArray(0)) // buffer 0 must be empty
    private val ops = mutableListOf<IrOp>()
    private val inputs = mutableListOf<Int>()
    private var outputs = IntArray(0)

    fun addInputTensor(name: String, shape: IntArray): Int {
      val idx = tensors.size
      tensors.add(IrTensor(name, shape, IrTensorDtype.FLOAT32, 0))
      inputs.add(idx)
      return idx
    }

    fun addActivationTensor(name: String, shape: IntArray): Int {
      val idx = tensors.size
      tensors.add(IrTensor(name, shape, IrTensorDtype.FLOAT32, 0))
      return idx
    }

    fun addConstFloat(name: String, data: FloatArray, shape: IntArray): Int {
      val bufIdx = buffers.size
      buffers.add(TfliteFlatBufferWriter.floatsToBytesLe(data, fp16 = fp16))
      val constIdx = tensors.size
      tensors.add(
        IrTensor(
          name = if (fp16) "${name}_fp16" else name,
          shape = shape,
          dtype = if (fp16) IrTensorDtype.FLOAT16 else IrTensorDtype.FLOAT32,
          bufferIndex = bufIdx,
        )
      )
      if (!fp16) return constIdx
      val deqIdx = addActivationTensor(name, shape)
      ops.add(IrOp.Dequantize(intArrayOf(constIdx), intArrayOf(deqIdx)))
      return deqIdx
    }

    fun addConstInt32(name: String, data: IntArray, shape: IntArray): Int {
      val bufIdx = buffers.size
      buffers.add(TfliteFlatBufferWriter.intsToBytesLe(data))
      val idx = tensors.size
      tensors.add(IrTensor(name, shape, IrTensorDtype.INT32, bufIdx))
      return idx
    }

    fun addConv2D(
      name: String,
      input: Int,
      filter: Int,
      bias: Int,
      outShape: IntArray,
      stride: Int,
    ): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(
        IrOp.Conv2D(
          inputs = intArrayOf(input, filter, bias),
          outputs = intArrayOf(out),
          strideW = stride,
          strideH = stride,
          padding = IrPadding.SAME,
        )
      )
      return out
    }

    fun addLogistic(name: String, input: Int, outShape: IntArray): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.Logistic(intArrayOf(input), intArrayOf(out)))
      return out
    }

    fun addMul(name: String, a: Int, b: Int, outShape: IntArray): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.Mul(intArrayOf(a, b), intArrayOf(out)))
      return out
    }

    fun addAdd(name: String, a: Int, b: Int, h: Int, w: Int, c: Int): Int {
      val out = addActivationTensor(name, intArrayOf(1, h, w, c))
      ops.add(IrOp.Add(intArrayOf(a, b), intArrayOf(out)))
      return out
    }

    fun addMaxPool(name: String, input: Int, h: Int, w: Int, c: Int, k: Int, s: Int): Int {
      val out = addActivationTensor(name, intArrayOf(1, h / s, w / s, c))
      ops.add(IrOp.MaxPool2D(intArrayOf(input), intArrayOf(out), k, k, s, s, IrPadding.SAME))
      return out
    }

    fun addConcat(name: String, inputs: IntArray, h: Int, w: Int, outC: Int): Int =
      addConcatAxis(name, inputs, axis = 3, outShape = intArrayOf(1, h, w, outC))

    fun addConcatAxis(name: String, inputs: IntArray, axis: Int, outShape: IntArray): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.Concatenation(inputs, intArrayOf(out), axis = axis))
      return out
    }

    fun addSoftmax(name: String, input: Int, outShape: IntArray, beta: Float = 1.0f): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.Softmax(intArrayOf(input), intArrayOf(out), beta))
      return out
    }

    fun addSplitChannels(name: String, input: Int, h: Int, w: Int, c: Int, numSplits: Int): IntArray {
      val splitAxis = addConstInt32("${name}_axis", intArrayOf(3), IntArray(0)) // true scalar INT32 = []
      val partC = c / numSplits
      val outs = IntArray(numSplits) { idx ->
        addActivationTensor("${name}_p$idx", intArrayOf(1, h, w, partC))
      }
      ops.add(IrOp.Split(intArrayOf(splitAxis, input), outs, numSplits))
      return outs
    }

    fun addUpsampleNearest(name: String, input: Int, inH: Int, inW: Int, c: Int, targetH: Int, targetW: Int): Int {
      val sizeT = addConstInt32("${name}_size", intArrayOf(targetH, targetW), intArrayOf(2))
      val out = addActivationTensor(name, intArrayOf(1, targetH, targetW, c))
      ops.add(IrOp.ResizeNearestNeighbor(intArrayOf(input, sizeT), intArrayOf(out)))
      return out
    }

    fun addReshape(name: String, input: Int, newShape: IntArray): Int {
      val shapeT = addConstInt32("${name}_shape", newShape, intArrayOf(newShape.size))
      val out = addActivationTensor(name, newShape)
      ops.add(IrOp.Reshape(intArrayOf(input, shapeT), intArrayOf(out), newShape))
      return out
    }

    fun addTranspose(name: String, input: Int, perm: IntArray, outShape: IntArray): Int {
      val permT = addConstInt32("${name}_perm", perm, intArrayOf(perm.size))
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.Transpose(intArrayOf(input, permT), intArrayOf(out)))
      return out
    }

    fun addFullyConnected(
      name: String,
      input: Int,
      weights: Int,
      bias: Int,
      outShape: IntArray,
      activation: IrActivation,
    ): Int {
      val out = addActivationTensor(name, outShape)
      ops.add(IrOp.FullyConnected(intArrayOf(input, weights, bias), intArrayOf(out), activation))
      return out
    }

    fun setOutputs(outIndices: IntArray) {
      outputs = outIndices
    }

    fun build(): IrGraph =
      IrGraph(
        description = description,
        tensors = tensors,
        buffers = buffers,
        inputs = inputs.toIntArray(),
        outputs = outputs,
        operators = ops,
        classNames = classNames,
      )
  }
}
