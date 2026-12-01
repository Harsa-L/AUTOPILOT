package com.autopilot.vision

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Coordinates Remote-Camera Target Acquisition & Cross-Camera Drone Handoff.
 *
 * Allows a user to lock any target on an external Scout Camera (Phone Rear/Front or Remote IP/Wi-Fi camera),
 * captures its 24-bin appearance histogram + 3D world coordinates, guides the drone toward the 3D zone
 * with 3D obstacle avoidance + gentle visual yaw sweep, and automatically hands off tracking once the
 * Drone Onboard Camera spots and re-identifies the target.
 */
class RemoteTargetHandoffController {

  private var activeSignature: RemoteTargetSignature? = null
  private var standoffMeters: Float = 2.5f
  private var maxAuthority: Float = 0.35f
  private var startedAtMs: Long = 0L
  private var matchStreak: Int = 0
  private var currentState = RemoteTargetHandoffState()

  val state: RemoteTargetHandoffState
    get() = currentState

  fun beginHandoff(
    scoutTarget: TrackedTarget,
    scoutBitmap: Bitmap?,
    scoutTargetWorldPos: Vec3F,
    scoutSourceId: String,
    scoutSourceName: String,
    standoffDistanceM: Float = 2.5f,
    maxStickAuthority: Float = 0.35f,
    nowMs: Long = System.currentTimeMillis(),
  ): RemoteTargetHandoffState {
    val hist = AppearanceHistogramUtils.sampleHistogram24(scoutBitmap, scoutTarget.boxNormalized)
    val boxRatio =
      (scoutTarget.boxNormalized.width() / scoutTarget.boxNormalized.height().coerceAtLeast(0.05f))
        .coerceIn(0.15f, 6.0f)
    val signature =
      RemoteTargetSignature(
        sourceTrackId = scoutTarget.trackId,
        label = scoutTarget.label,
        classId = scoutTarget.classId,
        appearanceHistogram24 = hist,
        worldPosition3D = scoutTargetWorldPos,
        sourceProfileId = scoutSourceId,
        sourceProfileName = scoutSourceName,
        boxAspectRatio = boxRatio,
        capturedAtMs = nowMs,
      )
    activeSignature = signature
    standoffMeters = standoffDistanceM.coerceIn(1.2f, 8.0f)
    maxAuthority = maxStickAuthority.coerceIn(0.15f, 0.50f)
    startedAtMs = nowMs
    matchStreak = 0
    currentState =
      RemoteTargetHandoffState(
        phase = RemoteTargetHandoffPhase.NAVIGATING_TO_ZONE,
        signature = signature,
        statusMessage = "Handoff active: guiding drone toward ${signature.label} from $scoutSourceName",
        updatedAtMs = nowMs,
      )
    return currentState
  }

  fun cancel(nowMs: Long = System.currentTimeMillis()): RemoteTargetHandoffState {
    activeSignature = null
    matchStreak = 0
    currentState = RemoteTargetHandoffState(phase = RemoteTargetHandoffPhase.IDLE, updatedAtMs = nowMs)
    return currentState
  }

  /**
   * Refreshes the target's 3D world position while the Scout camera still sees it continuously.
   */
  fun refreshScoutTargetWorldPosition(newWorldPos: Vec3F) {
    val sig = activeSignature ?: return
    val smoothed =
      Vec3F(
        x = sig.worldPosition3D.x * 0.65f + newWorldPos.x * 0.35f,
        y = sig.worldPosition3D.y * 0.65f + newWorldPos.y * 0.35f,
        z = sig.worldPosition3D.z * 0.65f + newWorldPos.z * 0.35f,
      )
    activeSignature = sig.copy(worldPosition3D = smoothed)
  }

  fun update(
    dronePose: WifiDronePoseEstimate,
    clearance: ObstacleClearance3D,
    droneVisionResult: VisionFrameResult?,
    droneBitmap: Bitmap?,
    timeoutMs: Long = DEFAULT_HANDOFF_TIMEOUT_MS,
    nowMs: Long = System.currentTimeMillis(),
  ): RemoteTargetHandoffState {
    val sig = activeSignature ?: return currentState
    if (currentState.phase == RemoteTargetHandoffPhase.HANDOFF_LOCKED ||
      currentState.phase == RemoteTargetHandoffPhase.IDLE
    ) {
      return currentState
    }

    if (nowMs - startedAtMs > timeoutMs) {
      currentState =
        currentState.copy(
          phase = RemoteTargetHandoffPhase.LOST_TIMEOUT,
          guidanceCommand = HandoffGuidanceCommand(),
          statusMessage = "Drone did not re-acquire ${sig.label} before timeout",
          updatedAtMs = nowMs,
        )
      return currentState
    }

    // 1. Check Drone Onboard CV candidates for cross-camera re-identification
    val bestCandidate = findBestDroneCandidate(sig, droneVisionResult, droneBitmap)
    if (bestCandidate != null) {
      val (matchedTarget, matchScore) = bestCandidate
      matchStreak++
      if (matchStreak >= 2 || matchScore >= 0.78f) {
        currentState =
          RemoteTargetHandoffState(
            phase = RemoteTargetHandoffPhase.HANDOFF_LOCKED,
            signature = sig,
            matchedDroneTrackId = matchedTarget.trackId,
            matchConfidence = matchScore,
            distanceToTargetZoneM = dronePose.position.horizontalDistanceTo(sig.worldPosition3D),
            targetBearingErrDeg = 0f,
            guidanceCommand = HandoffGuidanceCommand(),
            statusMessage = "Handoff locked: Drone tracking #${matchedTarget.trackId} ${matchedTarget.label} (${(matchScore * 100).toInt()}%)",
            updatedAtMs = nowMs,
          )
        return currentState
      }
    } else {
      matchStreak = (matchStreak - 1).coerceAtLeast(0)
    }

    // 2. Compute closed-loop 3D guidance toward observation standoff around sig.worldPosition3D
    val horizDistM = dronePose.position.horizontalDistanceTo(sig.worldPosition3D)
    val bearingAbs = WifiRangingMath.bearingDeg(dronePose.position, sig.worldPosition3D)
    val bearingErrDeg = WifiRangingMath.normalizeAngleDeg(bearingAbs - dronePose.headingDeg)
    val distErrorM = horizDistM - standoffMeters
    val altErrorM = sig.worldPosition3D.z - dronePose.position.z

    val inObservationZone = distErrorM <= 0.75f
    val phase =
      if (inObservationZone) RemoteTargetHandoffPhase.SEARCH_SWEEP
      else RemoteTargetHandoffPhase.NAVIGATING_TO_ZONE

    val yawNorm =
      if (inObservationZone) {
        // Gentle sweep scan to sweep Drone FOV over the target location
        val sweepPeriod = ((nowMs - startedAtMs) / 2200L) % 2L
        val sweepDir = if (sweepPeriod == 0L) 1f else -1f
        val errBias = (bearingErrDeg / 65f).coerceIn(-0.4f, 0.4f)
        (errBias + sweepDir * 0.28f) * maxAuthority
      } else {
        (bearingErrDeg / 50f).coerceIn(-1f, 1f) * maxAuthority
      }

    var pitchNorm =
      if (abs(bearingErrDeg) < 60f && distErrorM > 0.35f) {
        (distErrorM * 0.24f).coerceIn(0f, 1f) * maxAuthority
      } else if (distErrorM < -0.6f) {
        ((distErrorM + 0.6f) * 0.22f).coerceIn(-0.6f, 0f) * maxAuthority
      } else {
        0f
      }

    var rollNorm = 0f
    var throttleNorm = (altErrorM * 0.22f).coerceIn(-0.45f, 0.45f) * maxAuthority
    var avoidActive = false

    // 3. Apply 3D reconstructed obstacle avoidance overrides
    if (clearance.frontM < 1.35f && pitchNorm > 0f) {
      pitchNorm = 0f
      avoidActive = true
      rollNorm =
        if (clearance.rightM > clearance.leftM) maxAuthority * 0.45f
        else -maxAuthority * 0.45f
    }
    if (clearance.belowM < 0.75f && throttleNorm < 0f) {
      throttleNorm = maxAuthority * 0.25f
      avoidActive = true
    }

    val cmd =
      HandoffGuidanceCommand(
        roll = rollNorm.coerceIn(-maxAuthority, maxAuthority),
        pitch = pitchNorm.coerceIn(-maxAuthority, maxAuthority),
        throttle = throttleNorm.coerceIn(-maxAuthority, maxAuthority),
        yaw = yawNorm.coerceIn(-maxAuthority, maxAuthority),
        obstacleAvoidanceActive = avoidActive,
      )

    val status =
      when {
        avoidActive -> "Obstacle avoidance active · ${"%.1f".format(horizDistM)}m to ${sig.label}"
        phase == RemoteTargetHandoffPhase.SEARCH_SWEEP ->
          "In 3D zone (${"%.1f".format(horizDistM)}m) · sweeping drone camera for ${sig.label}"
        else ->
          "Navigating to ${sig.label} · ${"%.1f".format(horizDistM)}m (${bearingErrDeg.toInt()}°)"
      }

    currentState =
      RemoteTargetHandoffState(
        phase = phase,
        signature = sig,
        matchConfidence = bestCandidate?.second ?: 0f,
        distanceToTargetZoneM = horizDistM,
        targetBearingErrDeg = bearingErrDeg,
        guidanceCommand = cmd,
        statusMessage = status,
        updatedAtMs = nowMs,
      )
    return currentState
  }

  private fun findBestDroneCandidate(
    sig: RemoteTargetSignature,
    droneVisionResult: VisionFrameResult?,
    droneBitmap: Bitmap?,
  ): Pair<TrackedTarget, Float>? {
    val candidates = droneVisionResult?.trackedTargets.orEmpty()
    if (candidates.isEmpty()) return null

    var best: TrackedTarget? = null
    var bestScore = 0.52f

    for (cand in candidates) {
      if (cand.isOccludedPredicted) continue
      val labelMatch =
        cand.label.equals(sig.label, ignoreCase = true) ||
          cand.classId == sig.classId
      if (!labelMatch) continue

      val candRatio =
        (cand.boxNormalized.width() / cand.boxNormalized.height().coerceAtLeast(0.05f))
          .coerceIn(0.15f, 6.0f)
      val ratioScore = min(candRatio, sig.boxAspectRatio) / max(candRatio, sig.boxAspectRatio)

      val histScore =
        if (droneBitmap != null && !droneBitmap.isRecycled && sig.appearanceHistogram24.any { it > 0f }) {
          val candHist = AppearanceHistogramUtils.sampleHistogram24(droneBitmap, cand.boxNormalized)
          AppearanceHistogramUtils.cosineSimilarity(sig.appearanceHistogram24, candHist)
        } else {
          0.65f
        }

      // Give bonus if target is near center of drone's forward view
      val centerAlignScore = (1f - abs(cand.boxNormalized.centerX() - 0.5f) * 2f).coerceIn(0f, 1f)
      val total = histScore * 0.55f + cand.confidence * 0.25f + ratioScore * 0.12f + centerAlignScore * 0.08f
      if (total > bestScore) {
        bestScore = total
        best = cand
      }
    }
    return best?.let { it to bestScore }
  }

  companion object {
    const val DEFAULT_HANDOFF_TIMEOUT_MS = 35_000L
  }
}
