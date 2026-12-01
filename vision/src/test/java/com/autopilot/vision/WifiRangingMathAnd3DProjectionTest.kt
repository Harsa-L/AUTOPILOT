package com.autopilot.vision

import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRangingMathAnd3DProjectionTest {

  @Test
  fun `rssiToDistanceMeters scales reasonably across 2_4 GHz and 5 GHz bands`() {
    val dNear = WifiRangingMath.rssiToDistanceMeters(rssiDbm = -42, frequencyMhz = 2437)
    val dFar = WifiRangingMath.rssiToDistanceMeters(rssiDbm = -72, frequencyMhz = 2437)
    val d5G = WifiRangingMath.rssiToDistanceMeters(rssiDbm = -58, frequencyMhz = 5180)
    val d24G = WifiRangingMath.rssiToDistanceMeters(rssiDbm = -58, frequencyMhz = 2437)

    assertTrue(dNear in 0.8f..2.0f)
    assertTrue(dFar > dNear * 4f)
    assertTrue(d5G < d24G)
  }

  @Test
  fun `trilaterate2D converges near true drone position from multi-anchor ranges`() {
    val trueX = 3.5f
    val trueY = 6.0f
    val anchors =
      listOf(
        Vec3F(0f, 0f, 0f),
        Vec3F(5f, 0f, 0f),
        Vec3F(0f, 5f, 0f),
      ).map { a ->
        WifiRangingMath.RangeAnchorObservation(
          anchorX = a.x,
          anchorY = a.y,
          rangeMeters = hypot(trueX - a.x, trueY - a.y),
          sigmaMeters = 0.6f,
        )
      }

    val solved = WifiRangingMath.trilaterate2D(anchors, priorX = 2.0f, priorY = 3.0f)
    assertNotNull(solved)
    val (pos, rms) = solved!!
    assertTrue("Expected x ~3.5, got ${pos.x}", abs(pos.x - trueX) < 0.25f)
    assertTrue("Expected y ~6.0, got ${pos.y}", abs(pos.y - trueY) < 0.25f)
    assertTrue("Expected low residual RMS, got $rms", rms < 0.6f)
  }

  @Test
  fun `bearingDeg follows +Y forward clockwise convention and unprojection aligns`() {
    assertEquals(0f, WifiRangingMath.bearingDeg(Vec3F(0f, 0f, 0f), Vec3F(0f, 5f, 0f)), 0.1f)
    assertEquals(90f, WifiRangingMath.bearingDeg(Vec3F(0f, 0f, 0f), Vec3F(5f, 0f, 0f)), 0.1f)
    assertEquals(-90f, WifiRangingMath.bearingDeg(Vec3F(0f, 0f, 0f), Vec3F(-5f, 0f, 0f)), 0.1f)

    val engine = Spatial3DReconstructionEngine()
    val pt =
      engine.unprojectNormalizedPoint(
        cameraPose = CameraPose3D(position = Vec3F(0f, 0f, 1.5f), yawDeg = 90f, pitchDeg = 0f, fovHorizontalDeg = 68f),
        normX = 0.5f,
        normY = 0.5f,
        rangeMeters = 4.0f,
      )
    assertEquals(4.0f, pt.x, 0.05f)
    assertEquals(0.0f, pt.y, 0.05f)
    assertEquals(1.5f, pt.z, 0.05f)
  }

  @Test
  fun `intersectCameraRays2D and intersectRayWithRangeCircle2D locate target accurately`() {
    // Camera A at (0,0) looking +30 deg; Camera B at (4,0) looking -30 deg -> rays intersect at (2, 2*sqrt(3)) ~ (2.0, 3.464)
    val originA = Vec3F(0f, 0f, 1.5f)
    val originB = Vec3F(4f, 0f, 1.5f)
    val rayHit = WifiRangingMath.intersectCameraRays2D(originA, yawDegA = 30f, originB, yawDegB = -30f)
    assertNotNull(rayHit)
    assertEquals(2.0f, rayHit!!.x, 0.05f)
    assertEquals(3.464f, rayHit.y, 0.05f)

    // Ray from (0,0) at 0 deg (+Y) intersecting circle centered at (0,0) with radius 5.0m near (0,4) -> (0,5)
    val circleHit =
      WifiRangingMath.intersectRayWithRangeCircle2D(
        rayOrigin = Vec3F(0f, 0f, 1.5f),
        rayYawDeg = 0f,
        anchorOrigin = Vec3F(0f, 0f, 1.5f),
        rangeMeters = 5.0f,
        priorX = 0f,
        priorY = 4f,
      )
    assertNotNull(circleHit)
    assertEquals(0.0f, circleHit!!.x, 0.05f)
    assertEquals(5.0f, circleHit.y, 0.05f)
  }

  @Test
  fun `projectWorldPointToNormalizedFrame inverts unprojectNormalizedPoint and stereo triangulates`() {
    val engine = Spatial3DReconstructionEngine()
    val camA = CameraPose3D(position = Vec3F(0f, 0f, 1.5f), yawDeg = 30f, pitchDeg = -5f, fovHorizontalDeg = 68f)
    val camB = CameraPose3D(position = Vec3F(4f, 0f, 1.5f), yawDeg = -30f, pitchDeg = -5f, fovHorizontalDeg = 68f)

    // Round-trip unprojection -> projection check
    val worldPt = engine.unprojectNormalizedPoint(camA, normX = 0.35f, normY = 0.42f, rangeMeters = 6.0f)
    val reproj = engine.projectWorldPointToNormalizedFrame(worldPt, camA)
    assertNotNull(reproj)
    assertEquals(0.35f, reproj!!.first, 0.02f)
    assertEquals(0.42f, reproj.second, 0.02f)

    // Cross-camera stereo triangulation check from known world point
    val targetWorld = Vec3F(2.0f, 3.464f, 1.8f)
    val uvA = engine.projectWorldPointToNormalizedFrame(targetWorld, camA)!!
    val uvB = engine.projectWorldPointToNormalizedFrame(targetWorld, camB)!!
    val triangulated =
      engine.triangulateCrossCameraTarget(
        camAPose = camA,
        normXA = uvA.first,
        normYA = uvA.second,
        camBPose = camB,
        normXB = uvB.first,
        normYB = uvB.second,
      )
    assertNotNull(triangulated)
    assertEquals(targetWorld.x, triangulated!!.x, 0.18f)
    assertEquals(targetWorld.y, triangulated.y, 0.18f)
    assertEquals(targetWorld.z, triangulated.z, 0.25f)
  }
}
