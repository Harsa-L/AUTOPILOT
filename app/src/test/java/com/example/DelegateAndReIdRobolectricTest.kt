package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.test.core.app.ApplicationProvider
import com.autopilot.vision.DelegateBenchmarkRecord
import com.autopilot.vision.DelegateBenchmarkStore
import com.autopilot.vision.OpticalFlowTargetReIdTracker
import com.autopilot.vision.TrackedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DelegateAndReIdRobolectricTest {

  @Test
  fun selectOptimalDelegateHonorsBudgetAndTierPreference() {
    // NPU is within 12% of fastest GPU inside 33.3ms budget -> prefers NPU to preserve CPU/GPU headroom
    assertEquals(
      "NPU",
      DelegateBenchmarkStore.selectOptimalDelegate(
        npuMs = 11.0f,
        gpuMs = 10.2f,
        cpuMs = 24.0f,
        frameBudgetMs = 33.3f,
      ),
    )

    // NPU is way over budget; GPU is much faster than CPU -> selects GPU
    assertEquals(
      "GPU",
      DelegateBenchmarkStore.selectOptimalDelegate(
        npuMs = 45.0f,
        gpuMs = 14.0f,
        cpuMs = 28.0f,
        frameBudgetMs = 33.3f,
      ),
    )

    // Both NPU and GPU exceed 33.3ms budget; CPU meets budget -> selects CPU
    assertEquals(
      "CPU",
      DelegateBenchmarkStore.selectOptimalDelegate(
        npuMs = 52.0f,
        gpuMs = 40.0f,
        cpuMs = 21.5f,
        frameBudgetMs = 33.3f,
      ),
    )
  }

  @Test
  fun delegateBenchmarkStorePersistsAndValidatesSize() {
    val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    val rec =
      DelegateBenchmarkRecord(
        modelId = "yolo26n_test",
        fileSizeBytes = 1_234_567L,
        selectedDelegate = "GPU",
        npuMs = 29.5f,
        gpuMs = 9.4f,
        cpuMs = 22.1f,
        frameBudgetMs = 33.3f,
        benchmarkedAtMs = 1700000000L,
        notes = "Unit test benchmark",
      )
    DelegateBenchmarkStore.save(context, rec)

    val loadedMatch = DelegateBenchmarkStore.load(context, "yolo26n_test", 1_234_567L)
    assertNotNull(loadedMatch)
    assertEquals("GPU", loadedMatch!!.selectedDelegate)
    assertEquals(9.4f, loadedMatch.gpuMs ?: 0f, 0.01f)

    // Size mismatch invalidates stale cache entry
    assertNull(DelegateBenchmarkStore.load(context, "yolo26n_test", 999L))
  }

  @Test
  fun opticalFlowReIdCoastsAcrossOcclusionAndRecoversLockedTrackId() {
    val tracker = OpticalFlowTargetReIdTracker()
    val bmp1 = createSyntheticPatchBitmap(leftPx = 38, topPx = 38, sizePx = 26, color = Color.rgb(220, 48, 36))
    val box1 = RectF(0.30f, 0.30f, 0.50f, 0.50f)

    val track1 =
      TrackedTarget(
        trackId = 7,
        classId = 2,
        label = "car",
        confidence = 0.88f,
        boxNormalized = box1,
        velocityXNorm = 0.02f,
        velocityYNorm = 0.0f,
        estimatedDistanceMeters = 4.2f,
        uncertaintyMeters = 0.3f,
        isDistanceCalibrated = true,
      )

    val (r1, count1) = tracker.reconcile(bmp1, listOf(track1), globalFlowDx = 0f, globalFlowDy = 0f, lockedTrackId = 7, nowMs = 1000L)
    assertEquals(1, r1.size)
    assertEquals(0, count1)
    assertEquals(7, r1.first().trackId)
    assertFalse(r1.first().isOccludedPredicted)

    // Lock framing scale ratio
    tracker.setScaleLock(7, 1.35f)

    // Frame 2: brief occlusion (detector yields nothing) while camera pans right (+0.04)
    val (r2, count2) = tracker.reconcile(bmp1, emptyList(), globalFlowDx = 0.04f, globalFlowDy = 0f, lockedTrackId = 7, nowMs = 1050L)
    assertEquals(0, count2)
    assertEquals(1, r2.size)
    val coasted = r2.first()
    assertEquals(7, coasted.trackId)
    assertTrue(coasted.isOccludedPredicted)
    assertFalse(coasted.isReidentified)
    assertEquals(1.35f, coasted.scaleLockRatio ?: 0f, 0.01f)
    assertTrue(coasted.boxNormalized.centerX() > box1.centerX())

    // Frame 3: target reappears slightly shifted with same appearance, but native ID reset to 42
    val bmp3 = createSyntheticPatchBitmap(leftPx = 45, topPx = 38, sizePx = 26, color = Color.rgb(220, 48, 36))
    val trackReappeared =
      TrackedTarget(
        trackId = 42,
        classId = 2,
        label = "car",
        confidence = 0.86f,
        boxNormalized = RectF(0.35f, 0.30f, 0.55f, 0.50f),
        velocityXNorm = 0.02f,
        velocityYNorm = 0f,
        estimatedDistanceMeters = 4.1f,
        uncertaintyMeters = 0.3f,
        isDistanceCalibrated = true,
      )
    val (r3, count3) = tracker.reconcile(bmp3, listOf(trackReappeared), globalFlowDx = 0.01f, globalFlowDy = 0f, lockedTrackId = 7, nowMs = 1100L)
    assertEquals(1, count3)
    assertEquals(1, r3.size)
    val reid = r3.first()
    assertEquals(7, reid.trackId)
    assertTrue(reid.isReidentified)
    assertFalse(reid.isOccludedPredicted)
    assertEquals(1.35f, reid.scaleLockRatio ?: 0f, 0.01f)

    bmp1.recycle()
    bmp3.recycle()
  }

  private fun createSyntheticPatchBitmap(leftPx: Int, topPx: Int, sizePx: Int, color: Int): Bitmap {
    val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.rgb(24, 34, 48))
    val paint = Paint().apply { this.color = color }
    canvas.drawRect(leftPx.toFloat(), topPx.toFloat(), (leftPx + sizePx).toFloat(), (topPx + sizePx).toFloat(), paint)
    return bmp
  }
}
