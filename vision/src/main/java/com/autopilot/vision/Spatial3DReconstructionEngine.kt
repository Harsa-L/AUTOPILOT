package com.autopilot.vision

import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * Real-time ultra-fast offline 3D spatial voxel reconstruction & 3D target geopositioning engine.
 *
 * Maintains a sparse 0.25 m voxel occupancy map capped at [MAX_VOXELS] (O(N) updates < 1.5 ms/frame),
 * unprojects active camera detections + depth/AR surfaces into world coordinates, and computes
 * 5-sector 3D obstacle clearances around the drone's estimated pose.
 */
class Spatial3DReconstructionEngine {

  private data class VoxelCell(
    val key: Long,
    val ix: Int,
    val iy: Int,
    val iz: Int,
    var confidence: Float,
    var lastSeenFrame: Long,
  )

  private val voxelMap = LinkedHashMap<Long, VoxelCell>(512)
  private var frameCounter = 0L
  private var groundElevationM = 0f

  fun reset() {
    voxelMap.clear()
    frameCounter = 0L
    groundElevationM = 0f
  }

  /**
   * Integrates depth samples + AR planes from [cameraPose] into the sparse 3D voxel grid,
   * unprojects [targets] to 3D world geoposition, and returns a [Reconstruction3DSnapshot].
   */
  fun updateFrame(
    cameraPose: CameraPose3D,
    dronePose: WifiDronePoseEstimate,
    depthMap: DepthMap?,
    arSpatialResult: ArSpatialResult?,
    targets: List<TrackedTarget>,
    sourceCameraName: String,
    cameraAnchors: List<NamedAnchor3D> = emptyList(),
    aspectRatio: Float = 16f / 9f,
  ): Reconstruction3DSnapshot {
    val startNs = System.nanoTime()
    frameCounter++

    val effectiveDepth = depthMap ?: arSpatialResult?.depthMap
    if (effectiveDepth != null) {
      ingestDepthSamples(cameraPose, effectiveDepth, aspectRatio)
    }

    arSpatialResult?.planes?.forEach { plane ->
      if (plane.kind == ArPlaneKind.FLOOR_HORIZONTAL && plane.distanceMeters != null) {
        val estFloorZ = (cameraPose.position.z - 1.35f).coerceIn(-2f, 2f)
        groundElevationM = groundElevationM * 0.8f + estFloorZ * 0.2f
      } else if (plane.kind == ArPlaneKind.WALL_VERTICAL && plane.distanceMeters != null) {
        val worldPt = unprojectNormalizedPoint(cameraPose, plane.centerXNorm, plane.centerYNorm, plane.distanceMeters, aspectRatio)
        insertVoxel(worldPt, confidenceBoost = 0.5f)
      }
    }

    pruneAndDecayVoxels()

    val targetGeos =
      targets.mapNotNull { target ->
        unprojectTarget3D(
          target = target,
          cameraPose = cameraPose,
          dronePosition = dronePose.position,
          droneHeadingDeg = dronePose.headingDeg,
          depthMap = effectiveDepth,
          sourceCameraName = sourceCameraName,
          aspectRatio = aspectRatio,
        )
      }

    val clearance = computeObstacleClearance(dronePose.position, dronePose.headingDeg)
    val exportedVoxels =
      voxelMap.values
        .filter { it.confidence >= 0.45f }
        .take(260)
        .map { cell ->
          VoxelPoint3D(
            x = cell.ix * VOXEL_SIZE_M,
            y = cell.iy * VOXEL_SIZE_M,
            z = cell.iz * VOXEL_SIZE_M,
            confidence = cell.confidence,
          )
        }

    val projectedHazards =
      computeProjectedHazards(
        voxels = exportedVoxels,
        cameraPose = cameraPose,
        dronePos = dronePose.position,
        aspectRatio = aspectRatio,
      )

    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000f
    return Reconstruction3DSnapshot(
      activeVoxelCount = voxelMap.size,
      voxels = exportedVoxels,
      clearance = clearance,
      groundElevationM = groundElevationM,
      targetGeos = targetGeos,
      cameraAnchors = cameraAnchors,
      projectedHazards = projectedHazards,
      lastUpdateDurationMs = elapsedMs,
    )
  }

  fun unprojectTarget3D(
    target: TrackedTarget,
    cameraPose: CameraPose3D,
    dronePosition: Vec3F,
    droneHeadingDeg: Float,
    depthMap: DepthMap? = null,
    sourceCameraName: String = "Active Cam",
    aspectRatio: Float = 16f / 9f,
  ): TargetGeo3D {
    val cx = target.boxNormalized.centerX().coerceIn(0f, 1f)
    val cy = target.boxNormalized.centerY().coerceIn(0f, 1f)
    val rangeM =
      target.estimatedDistanceMeters
        ?: depthMap?.sampleMetersAtBox(target.boxNormalized)
        ?: estimateRangeFromBoxHeight(target.boxNormalized)

    val worldPos = unprojectNormalizedPoint(cameraPose, cx, cy, rangeM, aspectRatio)
    val distDrone = dronePosition.distanceTo(worldPos)
    val targetAbsBearing = WifiRangingMath.bearingDeg(dronePosition, worldPos)
    val relBearing = WifiRangingMath.normalizeAngleDeg(targetAbsBearing - droneHeadingDeg)

    return TargetGeo3D(
      trackId = target.trackId,
      label = target.label,
      worldPosition = worldPos,
      distanceFromCameraM = rangeM,
      distanceFromDroneM = distDrone,
      bearingFromDroneDeg = relBearing,
      sourceCameraName = sourceCameraName,
    )
  }

  /**
   * Unprojects normalized image coordinate (u, v) in [0..1] and metric depth [rangeMeters] into world [Vec3F].
   * Convention: Camera yaw = 0 looks along +Y; positive yaw rotates clockwise toward +X.
   */
  fun unprojectNormalizedPoint(
    cameraPose: CameraPose3D,
    normX: Float,
    normY: Float,
    rangeMeters: Float,
    aspectRatio: Float = 16f / 9f,
  ): Vec3F {
    val safeRange = rangeMeters.coerceIn(0.35f, 45f)
    val hfovRad = cameraPose.fovHorizontalDeg.coerceIn(30f, 140f) * PI.toFloat() / 180f
    val tanHalfH = tan(hfovRad * 0.5f)
    val tanHalfV = tanHalfH / aspectRatio.coerceIn(0.5f, 2.5f)

    // Camera-local ray: right (+xCam), forward (+yCam), up (+zCam)
    val xCam = (normX - 0.5f) * 2f * tanHalfH
    val zCam = -(normY - 0.5f) * 2f * tanHalfV
    val yCam = 1.0f

    val norm = kotlin.math.sqrt(xCam * xCam + yCam * yCam + zCam * zCam).coerceAtLeast(1e-4f)
    val rx = (xCam / norm) * safeRange
    val ry = (yCam / norm) * safeRange
    val rz = (zCam / norm) * safeRange

    // Apply pitch around camera X-axis (+pitch tilts upward, negative tilts down)
    val pitchRad = cameraPose.pitchDeg * PI.toFloat() / 180f
    val ryPitch = ry * cos(pitchRad) - rz * sin(pitchRad)
    val rzPitch = ry * sin(pitchRad) + rz * cos(pitchRad)

    // Apply clockwise heading yaw around world Z-axis (yaw=0 -> +Y, yaw=90 -> +X)
    val yawRad = cameraPose.yawDeg * PI.toFloat() / 180f
    val worldDx = ryPitch * sin(yawRad) + rx * cos(yawRad)
    val worldDy = ryPitch * cos(yawRad) - rx * sin(yawRad)

    return Vec3F(
      x = cameraPose.position.x + worldDx,
      y = cameraPose.position.y + worldDy,
      z = (cameraPose.position.z + rzPitch).coerceIn(-3f, 35f),
    )
  }

  /**
   * Projects a 3D world point back into normalized viewport space [0..1] for [cameraPose].
   * Returns null if behind camera or outside view frustum.
   */
  fun projectWorldPointToNormalizedFrame(
    worldPos: Vec3F,
    cameraPose: CameraPose3D,
    aspectRatio: Float = 16f / 9f,
  ): Pair<Float, Float>? {
    val worldDx = worldPos.x - cameraPose.position.x
    val worldDy = worldPos.y - cameraPose.position.y
    val worldDz = worldPos.z - cameraPose.position.z

    val yawRad = cameraPose.yawDeg * PI.toFloat() / 180f
    val rx = worldDx * cos(yawRad) - worldDy * sin(yawRad)
    val ryPitch = worldDx * sin(yawRad) + worldDy * cos(yawRad)

    val pitchRad = cameraPose.pitchDeg * PI.toFloat() / 180f
    val yCam = ryPitch * cos(pitchRad) + worldDz * sin(pitchRad)
    val zCam = -ryPitch * sin(pitchRad) + worldDz * cos(pitchRad)
    if (yCam <= 0.35f) return null

    val hfovRad = cameraPose.fovHorizontalDeg.coerceIn(30f, 140f) * PI.toFloat() / 180f
    val tanHalfH = tan(hfovRad * 0.5f)
    val tanHalfV = tanHalfH / aspectRatio.coerceIn(0.5f, 2.5f)

    val normX = 0.5f + (rx / (yCam * 2f * tanHalfH))
    val normY = 0.5f - (zCam / (yCam * 2f * tanHalfV))
    if (normX !in 0.02f..0.98f || normY !in 0.02f..0.98f) return null
    return normX to normY
  }

  /**
   * Triangulates the closest 3D point between two simultaneous camera rays observing the same target.
   */
  fun triangulateCrossCameraTarget(
    camAPose: CameraPose3D,
    normXA: Float,
    normYA: Float,
    camBPose: CameraPose3D,
    normXB: Float,
    normYB: Float,
    aspectRatioA: Float = 16f / 9f,
    aspectRatioB: Float = 16f / 9f,
  ): Vec3F? {
    if (camAPose.position.horizontalDistanceTo(camBPose.position) < 0.35f) return null
    val rayTargetA = unprojectNormalizedPoint(camAPose, normXA, normYA, 10f, aspectRatioA)
    val rayTargetB = unprojectNormalizedPoint(camBPose, normXB, normYB, 10f, aspectRatioB)

    val yawA = WifiRangingMath.bearingDeg(camAPose.position, rayTargetA)
    val yawB = WifiRangingMath.bearingDeg(camBPose.position, rayTargetB)
    val xy = WifiRangingMath.intersectCameraRays2D(camAPose.position, yawA, camBPose.position, yawB)
      ?: return null

    val dA = hypot(xy.x - camAPose.position.x, xy.y - camAPose.position.y).coerceIn(0.5f, 35f)
    val dB = hypot(xy.x - camBPose.position.x, xy.y - camBPose.position.y).coerceIn(0.5f, 35f)
    val ptA = unprojectNormalizedPoint(camAPose, normXA, normYA, dA, aspectRatioA)
    val ptB = unprojectNormalizedPoint(camBPose, normXB, normYB, dB, aspectRatioB)
    return Vec3F(
      x = (ptA.x + ptB.x) * 0.5f,
      y = (ptA.y + ptB.y) * 0.5f,
      z = ((ptA.z + ptB.z) * 0.5f).coerceIn(-1f, 30f),
    )
  }

  private fun computeProjectedHazards(
    voxels: List<VoxelPoint3D>,
    cameraPose: CameraPose3D,
    dronePos: Vec3F,
    aspectRatio: Float,
  ): List<ProjectedObstacleMarker> {
    if (voxels.isEmpty()) return emptyList()
    val pickedCells = HashSet<Int>(8)
    val markers = ArrayList<ProjectedObstacleMarker>(6)
    val candidates =
      voxels
        .filter { it.confidence >= 0.60f }
        .mapNotNull { v ->
          val pos = Vec3F(v.x, v.y, v.z)
          val dCam = cameraPose.position.distanceTo(pos)
          val dDrone = dronePos.distanceTo(pos)
          if (dDrone > 3.6f || dCam < 0.45f) null
          else Triple(pos, dDrone, abs(pos.z - dronePos.z))
        }
        .sortedBy { it.second }

    for ((pos, dDrone, _) in candidates) {
      val proj = projectWorldPointToNormalizedFrame(pos, cameraPose, aspectRatio) ?: continue
      val cellKey = ((proj.first * 4f).toInt().coerceIn(0, 3) shl 4) or (proj.second * 3f).toInt().coerceIn(0, 2)
      if (!pickedCells.add(cellKey)) continue
      val sector =
        when {
          proj.first < 0.35f -> "L-OBS"
          proj.first > 0.65f -> "R-OBS"
          else -> "FWD-OBS"
        }
      markers.add(
        ProjectedObstacleMarker(
          xNorm = proj.first,
          yNorm = proj.second,
          distanceMeters = dDrone,
          sectorLabel = sector,
        )
      )
      if (markers.size >= 5) break
    }
    return markers
  }

  fun computeObstacleClearance(dronePos: Vec3F, droneHeadingDeg: Float): ObstacleClearance3D {
    if (voxelMap.isEmpty()) return ObstacleClearance3D()
    val hRad = droneHeadingDeg * PI.toFloat() / 180f
    val fwdX = sin(hRad)
    val fwdY = cos(hRad)
    val rightX = cos(hRad)
    val rightY = -sin(hRad)

    var frontMin = Float.POSITIVE_INFINITY
    var leftMin = Float.POSITIVE_INFINITY
    var rightMin = Float.POSITIVE_INFINITY
    var belowMin = Float.POSITIVE_INFINITY
    var aboveMin = Float.POSITIVE_INFINITY

    for (cell in voxelMap.values) {
      if (cell.confidence < 0.55f) continue
      val wx = cell.ix * VOXEL_SIZE_M
      val wy = cell.iy * VOXEL_SIZE_M
      val wz = cell.iz * VOXEL_SIZE_M
      val dx = wx - dronePos.x
      val dy = wy - dronePos.y
      val dz = wz - dronePos.z
      val d3 = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
      if (d3 > 8.5f || d3 < 0.25f) continue

      val forwardProj = dx * fwdX + dy * fwdY
      val rightProj = dx * rightX + dy * rightY
      if (abs(dz) < 1.0f) {
        if (forwardProj > 0.3f && abs(rightProj) < forwardProj * 0.7f) {
          frontMin = minOf(frontMin, d3)
        } else if (rightProj < -0.3f && forwardProj > -1.0f) {
          leftMin = minOf(leftMin, d3)
        } else if (rightProj > 0.3f && forwardProj > -1.0f) {
          rightMin = minOf(rightMin, d3)
        }
      } else if (hypot(dx, dy) < 1.2f) {
        if (dz < -0.25f) belowMin = minOf(belowMin, abs(dz))
        else if (dz > 0.25f) aboveMin = minOf(aboveMin, dz)
      }
    }

    return ObstacleClearance3D(
      frontM = frontMin,
      leftM = leftMin,
      rightM = rightMin,
      belowM = belowMin,
      aboveM = aboveMin,
    )
  }

  private fun ingestDepthSamples(
    cameraPose: CameraPose3D,
    depthMap: DepthMap,
    aspectRatio: Float,
  ) {
    val cols = 10
    val rows = 7
    for (r in 1 until rows - 1) {
      val v = (r + 0.5f) / rows
      for (c in 1 until cols - 1) {
        val u = (c + 0.5f) / cols
        val inv = depthMap.normalizedDepthAt(u, v)
        if (inv < 0.28f) continue // skip far background sky/inf
        val distM = depthMap.inverseDepthToMeters(inv)
        if (distM > 10.5f) continue
        val worldPt = unprojectNormalizedPoint(cameraPose, u, v, distM, aspectRatio)
        insertVoxel(worldPt, confidenceBoost = 0.42f)
      }
    }
  }

  private fun insertVoxel(pos: Vec3F, confidenceBoost: Float) {
    val ix = (pos.x / VOXEL_SIZE_M).roundToInt()
    val iy = (pos.y / VOXEL_SIZE_M).roundToInt()
    val iz = (pos.z / VOXEL_SIZE_M).roundToInt()
    val key = packKey(ix, iy, iz)
    val existing = voxelMap[key]
    if (existing != null) {
      existing.confidence = (existing.confidence + confidenceBoost).coerceAtMost(1.0f)
      existing.lastSeenFrame = frameCounter
    } else {
      voxelMap[key] = VoxelCell(key, ix, iy, iz, confidenceBoost.coerceIn(0.25f, 1.0f), frameCounter)
    }
  }

  private fun pruneAndDecayVoxels() {
    val it = voxelMap.entries.iterator()
    while (it.hasNext()) {
      val cell = it.next().value
      if (frameCounter - cell.lastSeenFrame > 0L) {
        cell.confidence -= 0.03f
      }
      if (cell.confidence <= 0.08f || (frameCounter - cell.lastSeenFrame) > 90L) {
        it.remove()
      }
    }
    while (voxelMap.size > MAX_VOXELS) {
      val firstKey = voxelMap.keys.firstOrNull() ?: break
      voxelMap.remove(firstKey)
    }
  }

  private fun estimateRangeFromBoxHeight(box: RectF): Float {
    val h = box.height().coerceIn(0.06f, 0.95f)
    return (1.65f / h).coerceIn(1.1f, 18.0f)
  }

  private fun packKey(ix: Int, iy: Int, iz: Int): Long {
    val px = (ix + 512L) and 0x3FFL
    val py = (iy + 512L) and 0x3FFL
    val pz = (iz + 512L) and 0x3FFL
    return (px shl 20) or (py shl 10) or pz
  }

  companion object {
    const val VOXEL_SIZE_M = 0.25f
    private const val MAX_VOXELS = 1200
  }
}
