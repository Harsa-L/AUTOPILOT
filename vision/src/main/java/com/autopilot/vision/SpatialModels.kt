package com.autopilot.vision

import kotlin.math.hypot
import kotlin.math.sqrt

data class Vec3F(
  val x: Float = 0f,
  val y: Float = 0f,
  val z: Float = 0f,
) {
  fun distanceTo(other: Vec3F): Float {
    val dx = x - other.x
    val dy = y - other.y
    val dz = z - other.z
    return sqrt(dx * dx + dy * dy + dz * dz)
  }

  fun horizontalDistanceTo(other: Vec3F): Float = hypot(x - other.x, y - other.y)
}

data class CameraPose3D(
  val position: Vec3F = Vec3F(0f, 0f, 1.45f),
  val yawDeg: Float = 0f,
  val pitchDeg: Float = -5f,
  val fovHorizontalDeg: Float = 68f,
)

enum class WifiLocalizationSource(val label: String) {
  WIFI_RTT_80211MC("Wi-Fi RTT 802.11mc + IMU EKF"),
  WIFI_RSSI_TRILATERATION("Wi-Fi RSSI Trilateration + EKF"),
  TELEMETRY_DEAD_RECKONING("Link Dead-Reckoning (No Wi-Fi Permission)"),
  UNAVAILABLE("Geolocation Inactive"),
}

data class WifiDronePoseEstimate(
  val position: Vec3F = Vec3F(0f, 3.0f, 1.2f),
  val headingDeg: Float = 0f,
  val horizontalConfidenceRadiusM: Float = 4.5f,
  val estimatedRangeFromPhoneM: Float? = null,
  val rssiDbm: Int? = null,
  val frequencyMhz: Int? = null,
  val rttDistanceMeters: Float? = null,
  val rttStdDevMeters: Float? = null,
  val rttHardwareSupported: Boolean = false,
  val rttResponderDetected: Boolean = false,
  val anchorCount: Int = 0,
  val phoneObserverPos: Vec3F = Vec3F(0f, 0f, 1.45f),
  val phoneHeadingDeg: Float = 0f,
  val calOffsetDb: Float = 0f,
  val pathLossExponent: Float = 2.65f,
  val visualTriangulationFixActive: Boolean = false,
  val source: WifiLocalizationSource = WifiLocalizationSource.UNAVAILABLE,
  val statusMessage: String = "Wi-Fi Geolocation Inactive",
  val timestampMs: Long = 0L,
)

data class VoxelPoint3D(
  val x: Float,
  val y: Float,
  val z: Float,
  val confidence: Float,
)

data class ProjectedObstacleMarker(
  val xNorm: Float,
  val yNorm: Float,
  val distanceMeters: Float,
  val sectorLabel: String,
)

data class ObstacleClearance3D(
  val frontM: Float = Float.POSITIVE_INFINITY,
  val leftM: Float = Float.POSITIVE_INFINITY,
  val rightM: Float = Float.POSITIVE_INFINITY,
  val belowM: Float = Float.POSITIVE_INFINITY,
  val aboveM: Float = Float.POSITIVE_INFINITY,
) {
  val minClearanceM: Float
    get() = minOf(frontM, leftM, rightM, belowM, aboveM)

  val hasWarning: Boolean
    get() = minClearanceM < 1.35f
}

data class TargetGeo3D(
  val trackId: Int,
  val label: String,
  val worldPosition: Vec3F,
  val distanceFromCameraM: Float,
  val distanceFromDroneM: Float,
  val bearingFromDroneDeg: Float,
  val sourceCameraName: String,
)

data class NamedAnchor3D(
  val id: String,
  val label: String,
  val position: Vec3F,
  val headingDeg: Float,
)

data class Reconstruction3DSnapshot(
  val activeVoxelCount: Int = 0,
  val voxels: List<VoxelPoint3D> = emptyList(),
  val clearance: ObstacleClearance3D = ObstacleClearance3D(),
  val groundElevationM: Float = 0f,
  val targetGeos: List<TargetGeo3D> = emptyList(),
  val cameraAnchors: List<NamedAnchor3D> = emptyList(),
  val projectedHazards: List<ProjectedObstacleMarker> = emptyList(),
  val lastUpdateDurationMs: Float = 0f,
)

data class RemoteTargetSignature(
  val sourceTrackId: Int,
  val label: String,
  val classId: Int,
  val appearanceHistogram24: FloatArray,
  val worldPosition3D: Vec3F,
  val sourceProfileId: String,
  val sourceProfileName: String,
  val boxAspectRatio: Float,
  val capturedAtMs: Long,
)

enum class RemoteTargetHandoffPhase(val label: String) {
  IDLE("Idle"),
  NAVIGATING_TO_ZONE("Navigating to 3D Zone"),
  SEARCH_SWEEP("Visual Sweep Scan"),
  HANDOFF_LOCKED("Drone Onboard Locked"),
  LOST_TIMEOUT("Handoff Timed Out"),
}

data class HandoffGuidanceCommand(
  val roll: Float = 0f,
  val pitch: Float = 0f,
  val throttle: Float = 0f,
  val yaw: Float = 0f,
  val obstacleAvoidanceActive: Boolean = false,
)

data class RemoteTargetHandoffState(
  val phase: RemoteTargetHandoffPhase = RemoteTargetHandoffPhase.IDLE,
  val signature: RemoteTargetSignature? = null,
  val matchedDroneTrackId: Int? = null,
  val matchConfidence: Float = 0f,
  val distanceToTargetZoneM: Float? = null,
  val targetBearingErrDeg: Float? = null,
  val guidanceCommand: HandoffGuidanceCommand = HandoffGuidanceCommand(),
  val statusMessage: String = "",
  val updatedAtMs: Long = 0L,
) {
  val isActive: Boolean
    get() =
      phase == RemoteTargetHandoffPhase.NAVIGATING_TO_ZONE ||
        phase == RemoteTargetHandoffPhase.SEARCH_SWEEP
}
