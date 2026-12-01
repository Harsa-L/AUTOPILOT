package com.autopilot.vision

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.sqrt

/**
 * Shared 24-bin RGB-luma histogram extraction and cosine similarity matching
 * used by both optical-flow Track Re-ID and Cross-Camera Remote Target Handoff.
 */
object AppearanceHistogramUtils {

  fun sampleHistogram24(bitmap: Bitmap?, boxNormalized: RectF): FloatArray {
    val bins = FloatArray(24)
    if (bitmap == null || bitmap.isRecycled) return bins
    val bw = bitmap.width
    val bh = bitmap.height
    if (bw <= 2 || bh <= 2) return bins

    val x0 = (boxNormalized.left * bw).toInt().coerceIn(0, bw - 1)
    val x1 = (boxNormalized.right * bw).toInt().coerceIn(x0 + 1, bw)
    val y0 = (boxNormalized.top * bh).toInt().coerceIn(0, bh - 1)
    val y1 = (boxNormalized.bottom * bh).toInt().coerceIn(y0 + 1, bh)

    val stepX = ((x1 - x0) / 8).coerceAtLeast(1)
    val stepY = ((y1 - y0) / 8).coerceAtLeast(1)
    var count = 0f
    var y = y0
    while (y < y1) {
      var x = x0
      while (x < x1) {
        val px = bitmap.getPixel(x, y)
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        val luma = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        val rBin = ((r * 8) / 256).coerceIn(0, 7)
        val gBin = 8 + ((g * 8) / 256).coerceIn(0, 7)
        val lBin = 16 + ((luma * 8f).toInt()).coerceIn(0, 7)
        bins[rBin] += 1f
        bins[gBin] += 1f
        bins[lBin] += 1f
        count += 1f
        x += stepX
      }
      y += stepY
    }
    if (count > 0f) {
      var normSq = 0f
      for (i in bins.indices) {
        bins[i] /= count
        normSq += bins[i] * bins[i]
      }
      val norm = sqrt(normSq).coerceAtLeast(1e-5f)
      for (i in bins.indices) bins[i] /= norm
    }
    return bins
  }

  fun blend(old: FloatArray?, fresh: FloatArray?): FloatArray? {
    if (fresh == null) return old
    if (old == null || old.size != fresh.size) return fresh
    val out = FloatArray(fresh.size)
    var normSq = 0f
    for (i in out.indices) {
      out[i] = old[i] * 0.65f + fresh[i] * 0.35f
      normSq += out[i] * out[i]
    }
    val norm = sqrt(normSq).coerceAtLeast(1e-5f)
    for (i in out.indices) out[i] /= norm
    return out
  }

  fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
    val len = minOf(a.size, b.size)
    if (len == 0) return 0f
    var dot = 0f
    for (i in 0 until len) dot += a[i] * b[i]
    return dot.coerceIn(0f, 1f)
  }
}
