package com.autopilot.vision

import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Combines decoded outputs across up to 3 active Vision models (primary + up to 2 auxiliary slots)
 * supporting per-task composite overlays, weighted box fusion (WBF), class-aware weighted NMS,
 * and depth/AR distance refinement so any target from any active model can be tracked & followed.
 */
object MultiModelFusionEngine {

  fun fuse(
    primarySpec: VisionModelSpec?,
    primaryOutputs: FullDecodedOutputs,
    auxiliaryOutputs: List<Triple<VisionModelSpec, AuxiliaryModelConfig, FullDecodedOutputs>>,
    blendConfig: MultiModelBlendConfig,
  ): FullDecodedOutputs {
    val enabledTasks = blendConfig.enabledTasks.ifEmpty { VisionTaskType.entries.toSet() }
    val primaryLabeled =
      primaryOutputs.copy(
        detections =
          primaryOutputs.detections.map { det ->
            det.copy(
              sourceModelId = primarySpec?.id ?: det.sourceModelId,
              sourceModelName = primarySpec?.displayName ?: det.sourceModelName.ifBlank { "Primary" },
            )
          }
      )

    if (!blendConfig.enabled ||
      blendConfig.blendMode == MultiModelBlendMode.PRIMARY_ONLY ||
      auxiliaryOutputs.isEmpty()
    ) {
      return filterByTasks(primaryLabeled, enabledTasks)
    }

    val weightedEntries = ArrayList<Pair<Float, VisionDetection>>(primaryLabeled.detections.size + 32)
    primaryLabeled.detections.forEach { weightedEntries.add(1.0f to it) }

    var fusedDepth: DepthMap? = primaryLabeled.depthMap
    var fusedSemSeg: SemanticSegGrid? = primaryLabeled.semanticSegGrid
    val mergedClassifications = ArrayList<ClassificationPrediction>(12)
    mergedClassifications.addAll(primaryLabeled.classifications.map { it.copy(confidence = it.confidence) })
    val allTasks = LinkedHashSet<VisionTaskType>(primaryLabeled.detectedTasks)

    for ((auxSpec, auxCfg, auxOut) in auxiliaryOutputs) {
      if (!auxCfg.enabled) continue
      val weight = auxCfg.weight.coerceIn(0.1f, 2.0f)
      allTasks.addAll(auxOut.detectedTasks)
      if (fusedDepth == null && auxOut.depthMap != null) {
        fusedDepth = auxOut.depthMap
      }
      if (fusedSemSeg == null && auxOut.semanticSegGrid != null) {
        fusedSemSeg = auxOut.semanticSegGrid
      }
      if (auxOut.classifications.isNotEmpty()) {
        mergedClassifications.addAll(
          auxOut.classifications.map {
            it.copy(confidence = (it.confidence * weight).coerceIn(0f, 1f))
          }
        )
      }
      for (det in auxOut.detections) {
        weightedEntries.add(
          weight to det.copy(
            sourceModelId = auxSpec.id,
            sourceModelName = auxSpec.displayName,
          )
        )
      }
    }

    val mergedDetections =
      when (blendConfig.blendMode) {
        MultiModelBlendMode.PRIMARY_ONLY -> primaryLabeled.detections
        MultiModelBlendMode.COMPOSITE_TASKS -> mergeCompositeDetections(weightedEntries)
        MultiModelBlendMode.WEIGHTED_BOX_FUSION -> applyWeightedBoxFusion(weightedEntries)
        MultiModelBlendMode.NMS_MERGE -> applyWeightedNmsMerge(weightedEntries)
      }

    val topClasses =
      mergedClassifications
        .groupBy { it.label.lowercase() }
        .values
        .map { group -> group.maxBy { it.confidence } }
        .sortedByDescending { it.confidence }
        .take(5)

    return filterByTasks(
      FullDecodedOutputs(
        detections = mergedDetections,
        semanticSegGrid = fusedSemSeg,
        depthMap = fusedDepth,
        classifications = topClasses,
        detectedTasks = allTasks,
      ),
      enabledTasks,
    )
  }

  private fun filterByTasks(
    outputs: FullDecodedOutputs,
    enabledTasks: Set<VisionTaskType>,
  ): FullDecodedOutputs {
    val dets =
      outputs.detections.mapNotNull { det ->
        val isPose = det.poseKeypoints.isNotEmpty()
        val isObb = det.obbAngleDeg != null
        val isSeg = det.segmentationMask != null
        val keepBox =
          VisionTaskType.DETECTION in enabledTasks ||
            (isPose && VisionTaskType.POSE in enabledTasks) ||
            (isObb && VisionTaskType.OBB in enabledTasks) ||
            (isSeg && VisionTaskType.INSTANCE_SEG in enabledTasks)
        if (!keepBox) return@mapNotNull null
        det.copy(
          obbAngleDeg = if (VisionTaskType.OBB in enabledTasks) det.obbAngleDeg else null,
          poseKeypoints = if (VisionTaskType.POSE in enabledTasks) det.poseKeypoints else emptyList(),
          segmentationMask = if (VisionTaskType.INSTANCE_SEG in enabledTasks) det.segmentationMask else null,
        )
      }
    return outputs.copy(
      detections = dets,
      semanticSegGrid = if (VisionTaskType.SEMANTIC_SEG in enabledTasks) outputs.semanticSegGrid else null,
      depthMap = if (VisionTaskType.DEPTH in enabledTasks) outputs.depthMap else null,
      classifications = if (VisionTaskType.CLASSIFICATION in enabledTasks) outputs.classifications else emptyList(),
    )
  }

  private fun mergeCompositeDetections(
    weightedEntries: List<Pair<Float, VisionDetection>>,
  ): List<VisionDetection> {
    // Keep detections from different source models intact when they contribute complementary tasks
    // (e.g. Pose + Open-Vocab Det + Instance Seg) while still preventing identical-model duplicates.
    val result = ArrayList<VisionDetection>(weightedEntries.size.coerceAtMost(80))
    val sorted = weightedEntries.sortedByDescending { (w, d) -> d.confidence * w }
    for ((_, det) in sorted) {
      val duplicateInSameSlot =
        result.any { existing ->
          existing.sourceModelId == det.sourceModelId &&
            existing.label.equals(det.label, ignoreCase = true) &&
            rectIoU(existing.boxNormalized, det.boxNormalized) > 0.65f
        }
      if (!duplicateInSameSlot) {
        result.add(det)
        if (result.size >= 80) break
      }
    }
    return result
  }

  private fun applyWeightedNmsMerge(
    weightedEntries: List<Pair<Float, VisionDetection>>,
    iouThreshold: Float = 0.50f,
  ): List<VisionDetection> {
    val sorted = weightedEntries.sortedByDescending { (w, d) -> d.confidence * w }
    val kept = ArrayList<VisionDetection>(48)
    for ((w, det) in sorted) {
      val existingIdx =
        kept.indexOfFirst { prev ->
          prev.label.equals(det.label, ignoreCase = true) &&
            rectIoU(prev.boxNormalized, det.boxNormalized) > iouThreshold
        }
      if (existingIdx < 0) {
        kept.add(det.copy(confidence = (det.confidence * w).coerceIn(0f, 1f)))
      } else {
        // Enrich kept detection with complementary task attributes from suppressed match
        val prev = kept[existingIdx]
        kept[existingIdx] =
          prev.copy(
            segmentationMask = prev.segmentationMask ?: det.segmentationMask,
            obbAngleDeg = prev.obbAngleDeg ?: det.obbAngleDeg,
            poseKeypoints = if (prev.poseKeypoints.isNotEmpty()) prev.poseKeypoints else det.poseKeypoints,
          )
      }
      if (kept.size >= 64) break
    }
    return kept
  }

  private fun applyWeightedBoxFusion(
    weightedEntries: List<Pair<Float, VisionDetection>>,
    iouThreshold: Float = 0.52f,
  ): List<VisionDetection> {
    if (weightedEntries.isEmpty()) return emptyList()
    data class Cluster(
      val members: MutableList<Pair<Float, VisionDetection>>,
      var avgBox: RectF,
    )

    val sorted = weightedEntries.sortedByDescending { (w, d) -> d.confidence * w }
    val clusters = ArrayList<Cluster>(32)
    val totalWeight = sorted.maxOf { it.first }.coerceAtLeast(1f)

    for (entry in sorted) {
      val det = entry.second
      val matchingCluster =
        clusters.firstOrNull { cluster ->
          cluster.members.first().second.label.equals(det.label, ignoreCase = true) &&
            rectIoU(cluster.avgBox, det.boxNormalized) >= iouThreshold
        }
      if (matchingCluster == null) {
        clusters.add(Cluster(mutableListOf(entry), RectF(det.boxNormalized)))
      } else {
        matchingCluster.members.add(entry)
        var wSum = 0f
        var l = 0f
        var t = 0f
        var r = 0f
        var b = 0f
        for ((w, m) in matchingCluster.members) {
          val scoreW = (m.confidence * w).coerceAtLeast(0.01f)
          wSum += scoreW
          l += m.boxNormalized.left * scoreW
          t += m.boxNormalized.top * scoreW
          r += m.boxNormalized.right * scoreW
          b += m.boxNormalized.bottom * scoreW
        }
        matchingCluster.avgBox =
          RectF(
            (l / wSum).coerceIn(0f, 1f),
            (t / wSum).coerceIn(0f, 1f),
            (r / wSum).coerceIn(0f, 1f),
            (b / wSum).coerceIn(0f, 1f),
          )
      }
    }

    val distinctModels = weightedEntries.map { it.second.sourceModelId }.distinct().size.coerceAtLeast(1)
    return clusters
      .map { cluster ->
        val leader = cluster.members.first().second
        val distinctSources = cluster.members.map { it.second.sourceModelId }.distinct().size
        val meanWeightedConf =
          (cluster.members.sumOf { (w, d) -> (d.confidence * w).toDouble() }.toFloat() /
            (distinctModels * totalWeight))
            .let { base -> (base * (0.75f + 0.25f * distinctSources)).coerceIn(0.05f, 0.99f) }
        val mask = cluster.members.firstNotNullOfOrNull { it.second.segmentationMask }
        val obb = cluster.members.firstNotNullOfOrNull { it.second.obbAngleDeg }
        val pose = cluster.members.firstOrNull { it.second.poseKeypoints.isNotEmpty() }?.second?.poseKeypoints.orEmpty()
        val combinedName =
          if (distinctSources > 1) {
            cluster.members.map { it.second.sourceModelName }.distinct().joinToString("+")
          } else {
            leader.sourceModelName
          }
        leader.copy(
          confidence = meanWeightedConf,
          boxNormalized = cluster.avgBox,
          segmentationMask = mask,
          obbAngleDeg = obb,
          poseKeypoints = pose,
          sourceModelName = combinedName,
        )
      }
      .sortedByDescending { it.confidence }
      .take(64)
  }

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
