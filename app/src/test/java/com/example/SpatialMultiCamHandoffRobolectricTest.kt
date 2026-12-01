package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.autopilot.video.CameraAnchorPose3D
import com.autopilot.video.CameraFeedKind
import com.autopilot.video.CameraSourceProfile
import com.autopilot.video.CameraSourceProfilesCodec
import com.autopilot.video.RemoteCameraProtocolHint
import com.autopilot.vision.CameraPose3D
import com.autopilot.vision.DepthMap
import com.autopilot.vision.DetectorAvailability
import com.autopilot.vision.ObstacleClearance3D
import com.autopilot.vision.RemoteTargetHandoffController
import com.autopilot.vision.RemoteTargetHandoffPhase
import com.autopilot.vision.Spatial3DReconstructionEngine
import com.autopilot.vision.TrackedTarget
import com.autopilot.vision.Vec3F
import com.autopilot.vision.VisionFrameResult
import com.autopilot.vision.WifiDronePoseEstimate
import com.autopilot.vision.WifiLocalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SpatialMultiCamHandoffRobolectricTest {

  @Test
  fun remoteCameraProfileCodecRoundTripsUrlsAnd3dAnchors() {
    val profiles =
      listOf(
        CameraSourceProfile(
          id = "cam_roof",
          displayName = "Roof RTSP",
          kind = CameraFeedKind.REMOTE_IP_WIFI,
          remoteUrl = "rtsp://192.168.1.50:554/ch01",
          protocolHint = RemoteCameraProtocolHint.RTSP,
          fovHorizontalDeg = 84f,
          bssidOrSsidHint = "AA:BB:CC:DD:EE:FF",
          anchorPose = CameraAnchorPose3D(offsetRightM = 2.5f, offsetForwardM = 4.0f, offsetUpM = 3.2f, yawOffsetDeg = -35f, pitchDeg = -12f),
        ),
      )

    val json = CameraSourceProfilesCodec.encodeRemoteProfiles(profiles)
    val decoded = CameraSourceProfilesCodec.decodeRemoteProfiles(json)

    assertEquals(1, decoded.size)
    assertEquals("cam_roof", decoded[0].id)
    assertEquals("rtsp://192.168.1.50:554/ch01", decoded[0].remoteUrl)
    assertEquals(RemoteCameraProtocolHint.RTSP, decoded[0].protocolHint)
    assertEquals(2.5f, decoded[0].anchorPose.offsetRightM, 0.01f)
    assertEquals(-35f, decoded[0].anchorPose.yawOffsetDeg, 0.01f)
  }

  @Test
  fun reconstructionEnginePopulatesVoxelsUnprojectsTargetAndWarnsCloseObstacle() {
    val engine = Spatial3DReconstructionEngine()
    val w = 16
    val h = 12
    // High inverse depth (~0.92) -> ~1.1m obstacle right in front of drone
    val invDepth = FloatArray(w * h) { 0.92f }
    val depthMap = DepthMap(width = w, height = h, normalizedInverseDepth = invDepth, minMeters = 0.5f, maxMeters = 8.0f, isMetric = true)

    val target =
      TrackedTarget(
        trackId = 7,
        classId = 0,
        label = "person",
        confidence = 0.88f,
        boxNormalized = RectF(0.42f, 0.25f, 0.58f, 0.75f),
        velocityXNorm = 0f,
        velocityYNorm = 0f,
        estimatedDistanceMeters = 4.5f,
        uncertaintyMeters = 0.4f,
        isDistanceCalibrated = true,
      )

    val dronePose =
      WifiDronePoseEstimate(
        position = Vec3F(0f, 1.0f, 1.5f),
        headingDeg = 0f,
        source = WifiLocalizationSource.WIFI_RSSI_TRILATERATION,
      )
    val snapshot =
      engine.updateFrame(
        cameraPose = CameraPose3D(position = Vec3F(0f, 1.0f, 1.5f), yawDeg = 0f, pitchDeg = 0f, fovHorizontalDeg = 70f),
        dronePose = dronePose,
        depthMap = depthMap,
        arSpatialResult = null,
        targets = listOf(target),
        sourceCameraName = "Drone Onboard Camera",
      )

    assertTrue(snapshot.activeVoxelCount > 0)
    assertEquals(1, snapshot.targetGeos.size)
    assertEquals(4.5f, snapshot.targetGeos[0].distanceFromCameraM, 0.2f)
    assertTrue("Expected forward Y ~ 5.5m, got ${snapshot.targetGeos[0].worldPosition.y}", snapshot.targetGeos[0].worldPosition.y > 4.8f)

    // After two frames confirming obstacle voxels, clearance warning engages
    val snapshot2 =
      engine.updateFrame(
        cameraPose = CameraPose3D(position = Vec3F(0f, 1.0f, 1.5f), yawDeg = 0f, pitchDeg = 0f, fovHorizontalDeg = 70f),
        dronePose = dronePose,
        depthMap = depthMap,
        arSpatialResult = null,
        targets = listOf(target),
        sourceCameraName = "Drone Onboard Camera",
      )
    assertTrue(snapshot2.clearance.hasWarning)
    assertTrue(snapshot2.clearance.frontM < 1.35f)
  }

  @Test
  fun remoteTargetHandoffGuidesAroundObstacleAndLocksOnVisualMatch() {
    val scoutBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
    Canvas(scoutBmp).apply {
      drawColor(Color.DKGRAY)
      drawRect(36f, 24f, 84f, 96f, Paint().apply { color = Color.rgb(220, 50, 40) })
    }
    val scoutTarget =
      TrackedTarget(
        trackId = 3,
        classId = 2,
        label = "car",
        confidence = 0.90f,
        boxNormalized = RectF(0.30f, 0.20f, 0.70f, 0.80f),
        velocityXNorm = 0f,
        velocityYNorm = 0f,
        estimatedDistanceMeters = 8.0f,
        uncertaintyMeters = 0.5f,
        isDistanceCalibrated = true,
      )

    val handoff = RemoteTargetHandoffController()
    val initState =
      handoff.beginHandoff(
        scoutTarget = scoutTarget,
        scoutBitmap = scoutBmp,
        scoutTargetWorldPos = Vec3F(0f, 8.0f, 1.2f),
        scoutSourceId = "phone_rear",
        scoutSourceName = "Phone Rear Camera",
        standoffDistanceM = 2.5f,
        maxStickAuthority = 0.35f,
        nowMs = 1000L,
      )
    assertEquals(RemoteTargetHandoffPhase.NAVIGATING_TO_ZONE, initState.phase)

    // Step 1: Drone far away with front obstacle -> side-steps instead of pitching forward into obstacle
    val droneFar = WifiDronePoseEstimate(position = Vec3F(0f, 1.0f, 1.2f), headingDeg = 0f)
    val avoidState =
      handoff.update(
        dronePose = droneFar,
        clearance = ObstacleClearance3D(frontM = 0.9f, leftM = 4.0f, rightM = 1.2f),
        droneVisionResult = null,
        droneBitmap = null,
        nowMs = 1200L,
      )
    assertTrue(avoidState.guidanceCommand.obstacleAvoidanceActive)
    assertEquals(0f, avoidState.guidanceCommand.pitch, 0.001f)
    assertTrue(avoidState.guidanceCommand.roll < 0f) // dodges toward wider left clearance

    // Step 2: Drone reaches zone, onboard camera spots matching red car -> transitions to HANDOFF_LOCKED
    val droneBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
    Canvas(droneBmp).apply {
      drawColor(Color.GRAY)
      drawRect(40f, 28f, 80f, 92f, Paint().apply { color = Color.rgb(225, 55, 45) })
    }
    val droneVision =
      VisionFrameResult(
        timestampMs = 2000L,
        detectorAvailability = DetectorAvailability.Ready("CPU", "YOLOv8"),
        inferenceTimeMs = 12f,
        globalFlowDxNorm = 0f,
        globalFlowDyNorm = 0f,
        flowVectors = emptyList(),
        trackedTargets =
          listOf(
            scoutTarget.copy(
              trackId = 19,
              boxNormalized = RectF(0.33f, 0.23f, 0.67f, 0.77f),
            ),
          ),
        isSyntheticInput = false,
      )
    val locked =
      handoff.update(
        dronePose = WifiDronePoseEstimate(position = Vec3F(0f, 5.4f, 1.2f), headingDeg = 0f),
        clearance = ObstacleClearance3D(),
        droneVisionResult = droneVision,
        droneBitmap = droneBmp,
        nowMs = 2000L,
      )
    assertEquals(RemoteTargetHandoffPhase.HANDOFF_LOCKED, locked.phase)
    assertEquals(19, locked.matchedDroneTrackId)
    assertFalse(locked.isActive)
  }
}
