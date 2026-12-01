package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.autopilot.vision.ArPlaneKind
import com.autopilot.vision.ArSpatialAnalyzer
import com.autopilot.vision.ArSpatialSourceMode
import com.autopilot.vision.DepthMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArSpatialAnalyzerRobolectricTest {

  private fun createSyntheticRoomBitmap(): Bitmap {
    val bmp = Bitmap.createBitmap(96, 72, Bitmap.Config.ARGB_8888)
    for (y in 0 until 72) {
      for (x in 0 until 96) {
        val color =
          if (y >= 36) {
            // Smooth uniform floor plane in lower half
            Color.rgb(90, 95, 100)
          } else if (x in 28..68 && y in 12..35) {
            // High-contrast vertical obstacle/wall grid in upper-middle corridor
            if (((x / 3) + (y / 3)) % 2 == 0) Color.WHITE else Color.BLACK
          } else {
            Color.rgb(40, 50, 65)
          }
        bmp.setPixel(x, y, color)
      }
    }
    return bmp
  }

  @Test
  fun `analyzes bitmap frame for floor and vertical surface planes via monocular fallback`() {
    val analyzer = ArSpatialAnalyzer(context = null)
    val bmp = createSyntheticRoomBitmap()
    val res = analyzer.analyzeBitmapFrame(bmp, mlDepthMap = null)

    assertTrue(res.enabled)
    assertEquals(ArSpatialSourceMode.OPENCV_MONOCULAR_PLANE, res.sourceMode)
    assertNotNull(res.depthMap)
    assertTrue(res.planes.any { it.kind == ArPlaneKind.FLOOR_HORIZONTAL })
    assertTrue(res.planes.any { it.kind == ArPlaneKind.WALL_VERTICAL })
    assertNotNull(res.groundFloorYNorm)
    assertTrue(res.groundFloorYNorm!! in 0.5f..0.95f)
    analyzer.close()
    bmp.recycle()
  }

  @Test
  fun `fuses ML depth map with surface detection when depth model is active`() {
    val analyzer = ArSpatialAnalyzer(context = null)
    val bmp = createSyntheticRoomBitmap()
    val mlDepth = DepthMap(16, 12, FloatArray(16 * 12) { 0.72f }, minMeters = 0.5f, maxMeters = 8.0f, isMetric = true)
    val res = analyzer.analyzeBitmapFrame(bmp, mlDepthMap = mlDepth)

    assertEquals(ArSpatialSourceMode.ML_DEPTH_OPENCV_SURFACE, res.sourceMode)
    assertNotNull(res.nearestObstacleMeters)
    assertEquals(2.6f, res.nearestObstacleMeters!!, 0.35f)
    analyzer.close()
    bmp.recycle()
  }
}
