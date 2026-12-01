package com.autopilot.vision

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Optical-flow & appearance-histogram target re-identification tracker.
 *
 * Prevents jarring target loss during fast camera panning, drone vibration, or brief occlusions:
 * 1. Maintains normalized RGB-luma appearance histograms + velocity + distance memory for active targets.
 * 2. Compensates occluded/dropped targets using global optical flow (dx, dy) + local box velocity.
 * 3. Remaps newly assigned track IDs back to the locked/prior target ID when position, label,
 *    and appearance similarity exceed threshold (`isReidentified = true`).
 * 4. Preserves user pinch-to-confirm scale lock ratios per locked trackId.
 */
class OpticalFlowTargetReIdTracker {

  private data class TargetMemory(
    var stableTrackId: Int,
    var classId: Int,
    var label: String,
    var box: RectF,
    var vx: Float,
    var vy: Float,
    var lastDistanceM: Float?,
    var lastUncM: Float?,
    var lastCalibrated: Boolean,
    var sourceModelId: String,
    var sourceModelName: String,
    var obbAngleDeg: Float?,
    var poseKeypoints: List<PoseKeypointNorm>,
    var segmentationMask: SegmentationMask?,
    var histogram: FloatArray?,
    var lastSeenAtMs: Long,
    var missedFrames: Int = 0,
    var reidentifiedFramesRemaining: Int = 0,
  )

  private val memories = LinkedHashMap<Int, TargetMemory>(16)
  private val nativeIdToStableId = HashMap<Int, Int>(32)
  private val scaleLocks = HashMap<Int, Float>(8)

  fun setScaleLock(trackId: Int?, ratio: Float?) {
    if (trackId == null) return
    if (ratio == null) {
      scaleLocks.remove(trackId)
    } else {
      scaleLocks[trackId] = ratio.coerceIn(0.55f, 2.0f)
    }
  }

  fun getScaleLock(trackId: Int?): Float? = trackId?.let { scaleLocks[it] }

  fun clearAll() {
    memories.clear()
    nativeIdToStableId.clear()
    scaleLocks.clear()
  }

  fun reconcile(
    frameBitmap: Bitmap?,
    rawTracks: List<TrackedTarget>,
    globalFlowDx: Float,
    globalFlowDy: Float,
    lockedTrackId: Int?,
    nowMs: Long = System.currentTimeMillis(),
  ): Pair<List<TrackedTarget>, Int> {
    // Purge stale expired memories (> 1.4s unseen)
    val expiredKeys =
      memories.entries
        .filter { (_, mem) -> nowMs - mem.lastSeenAtMs > MAX_MEMORY_AGE_MS || mem.missedFrames > MAX_COAST_FRAMES }
        .map { it.key }
    expiredKeys.forEach { key ->
      memories.remove(key)
      nativeIdToStableId.entries.removeAll { it.value == key }
    }

    val seenStableIds = HashSet<Int>(rawTracks.size * 2)
    var reidCount = 0
    val reconciled = ArrayList<TrackedTarget>(rawTracks.size + 2)

    for (raw in rawTracks) {
      val hist = if (frameBitmap != null && !frameBitmap.isRecycled) AppearanceHistogramUtils.sampleHistogram24(frameBitmap, raw.boxNormalized) else null
      val mappedId = nativeIdToStableId[raw.trackId]
      val directMem = mappedId?.let { memories[it] } ?: memories[raw.trackId]

      val chosenStableId: Int
      var isReidentified = false

      if (directMem != null && directMem.label.equals(raw.label, ignoreCase = true)) {
        chosenStableId = directMem.stableTrackId
      } else {
        // Search dropped / occluded memories (prioritizing lockedTrackId) for optical-flow re-ID
        val reIdMatch =
          findBestReIdMemory(
            raw = raw,
            rawHist = hist,
            seenStableIds = seenStableIds,
            globalFlowDx = globalFlowDx,
            globalFlowDy = globalFlowDy,
            lockedTrackId = lockedTrackId,
            nowMs = nowMs,
          )
        if (reIdMatch != null) {
          chosenStableId = reIdMatch.stableTrackId
          nativeIdToStableId[raw.trackId] = chosenStableId
          isReidentified = true
          reidCount++
        } else {
          chosenStableId = raw.trackId
          nativeIdToStableId[raw.trackId] = chosenStableId
        }
      }

      seenStableIds.add(chosenStableId)
      val existingMem = memories[chosenStableId]
      val showReIdBadge = isReidentified || (existingMem?.reidentifiedFramesRemaining ?: 0) > 0
      val nextReIdBadgeFrames =
        when {
          isReidentified -> 12
          existingMem != null && existingMem.reidentifiedFramesRemaining > 0 -> existingMem.reidentifiedFramesRemaining - 1
          else -> 0
        }

      memories[chosenStableId] =
        TargetMemory(
          stableTrackId = chosenStableId,
          classId = raw.classId,
          label = raw.label,
          box = RectF(raw.boxNormalized),
          vx = raw.velocityXNorm,
          vy = raw.velocityYNorm,
          lastDistanceM = raw.estimatedDistanceMeters ?: existingMem?.lastDistanceM,
          lastUncM = raw.uncertaintyMeters ?: existingMem?.lastUncM,
          lastCalibrated = raw.isDistanceCalibrated,
          sourceModelId = raw.sourceModelId,
          sourceModelName = raw.sourceModelName,
          obbAngleDeg = raw.obbAngleDeg,
          poseKeypoints = raw.poseKeypoints,
          segmentationMask = raw.segmentationMask,
          histogram = AppearanceHistogramUtils.blend(existingMem?.histogram, hist),
          lastSeenAtMs = nowMs,
          missedFrames = 0,
          reidentifiedFramesRemaining = nextReIdBadgeFrames,
        )

      reconciled.add(
        raw.copy(
          trackId = chosenStableId,
          estimatedDistanceMeters = raw.estimatedDistanceMeters ?: existingMem?.lastDistanceM,
          isOccludedPredicted = false,
          isReidentified = showReIdBadge,
          scaleLockRatio = scaleLocks[chosenStableId],
        )
      )
    }

    // Coast recently lost targets (always include locked target, or high-confidence active targets)
    // using optical-flow + velocity compensation for smooth occlusion bridging
    memories.values.forEach { mem ->
      if (mem.stableTrackId in seenStableIds) return@forEach
      val ageMs = nowMs - mem.lastSeenAtMs
      val isLocked = lockedTrackId == mem.stableTrackId
      val maxCoast = if (isLocked) MAX_LOCKED_COAST_FRAMES else MAX_COAST_FRAMES
      if (mem.missedFrames < maxCoast && ageMs <= MAX_MEMORY_AGE_MS) {
        mem.missedFrames++
        val dx = mem.vx * 0.55f + globalFlowDx
        val dy = mem.vy * 0.55f + globalFlowDy
        val shifted = shiftBoxNormalized(mem.box, dx, dy)
        mem.box = shifted
        if (isLocked || mem.missedFrames <= 4) {
          reconciled.add(
            TrackedTarget(
              trackId = mem.stableTrackId,
              classId = mem.classId,
              label = mem.label,
              confidence = (0.70f - mem.missedFrames * 0.04f).coerceIn(0.25f, 0.70f),
              boxNormalized = shifted,
              velocityXNorm = mem.vx,
              velocityYNorm = mem.vy,
              estimatedDistanceMeters = mem.lastDistanceM,
              uncertaintyMeters = mem.lastUncM?.let { it * (1f + mem.missedFrames * 0.08f) },
              isDistanceCalibrated = mem.lastCalibrated,
              segmentationMask = mem.segmentationMask,
              obbAngleDeg = mem.obbAngleDeg,
              poseKeypoints = mem.poseKeypoints,
              sourceModelId = mem.sourceModelId,
              sourceModelName = mem.sourceModelName,
              isOccludedPredicted = true,
              isReidentified = false,
              scaleLockRatio = scaleLocks[mem.stableTrackId],
            )
          )
        }
      }
    }

    return reconciled to reidCount
  }

  private fun findBestReIdMemory(
    raw: TrackedTarget,
    rawHist: FloatArray?,
    seenStableIds: Set<Int>,
    globalFlowDx: Float,
    globalFlowDy: Float,
    lockedTrackId: Int?,
    nowMs: Long,
  ): TargetMemory? {
    var bestMem: TargetMemory? = null
    var bestScore = 0.54f

    for (mem in memories.values) {
      if (mem.stableTrackId in seenStableIds) continue
      if (mem.missedFrames == 0 && mem.stableTrackId != lockedTrackId) continue
      if (nowMs - mem.lastSeenAtMs > MAX_MEMORY_AGE_MS) continue
      val sameLabel = mem.label.equals(raw.label, ignoreCase = true) || mem.classId == raw.classId
      if (!sameLabel) continue

      val predicted =
        shiftBoxNormalized(
          mem.box,
          (mem.vx * 0.45f + globalFlowDx) * mem.missedFrames.coerceAtLeast(1).coerceAtMost(4),
          (mem.vy * 0.45f + globalFlowDy) * mem.missedFrames.coerceAtLeast(1).coerceAtMost(4),
        )
      val iou = rectIoU(predicted, raw.boxNormalized)
      val centerDist = hypot(predicted.centerX() - raw.boxNormalized.centerX(), predicted.centerY() - raw.boxNormalized.centerY())
      if (centerDist > 0.34f && iou <= 0.05f) continue

      val spatialScore = max(iou, (1f - centerDist / 0.34f).coerceIn(0f, 1f) * 0.8f)
      val sizeRatioW = min(predicted.width(), raw.boxNormalized.width()) / max(predicted.width(), raw.boxNormalized.width()).coerceAtLeast(1e-4f)
      val sizeRatioH = min(predicted.height(), raw.boxNormalized.height()) / max(predicted.height(), raw.boxNormalized.height()).coerceAtLeast(1e-4f)
      val sizeScore = (sizeRatioW + sizeRatioH) * 0.5f

      val appScore =
        if (mem.histogram != null && rawHist != null) AppearanceHistogramUtils.cosineSimilarity(mem.histogram!!, rawHist)
        else 0.72f

      val lockBonus = if (mem.stableTrackId == lockedTrackId) 0.08f else 0f
      val combined = spatialScore * 0.45f + appScore * 0.35f + sizeScore * 0.20f + lockBonus
      if (combined > bestScore) {
        bestScore = combined
        bestMem = mem
      }
    }
    return bestMem
  }

  private fun shiftBoxNormalized(box: RectF, dx: Float, dy: Float): RectF {
    val w = box.width().coerceIn(0.02f, 0.96f)
    val h = box.height().coerceIn(0.02f, 0.96f)
    val nl = (box.left + dx).coerceIn(0f, 1f - w)
    val nt = (box.top + dy).coerceIn(0f, 1f - h)
    return RectF(nl, nt, (nl + w).coerceIn(0f, 1f), (nt + h).coerceIn(0f, 1f))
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

  companion object {
    private const val MAX_MEMORY_AGE_MS = 1400L
    private const val MAX_COAST_FRAMES = 8
    private const val MAX_LOCKED_COAST_FRAMES = 14
  }
}
