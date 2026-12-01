package com.autopilot.vision

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class DelegateBenchmarkCachePayload(
  val records: List<DelegateBenchmarkRecord> = emptyList(),
)

/**
 * Persistent per-model hardware delegate latency cache & frame-budget auto-selector
 * for LiteRT (NPU / GPU / XNNPACK CPU).
 */
object DelegateBenchmarkStore {
  private val json = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
  }

  private fun cacheFile(context: Context): File =
    File(context.noBackupFilesDir, "vision_delegate_cache.json")

  fun loadAll(context: Context): Map<String, DelegateBenchmarkRecord> {
    val file = cacheFile(context)
    if (!file.isFile) return emptyMap()
    return runCatching {
      val payload = json.decodeFromString<DelegateBenchmarkCachePayload>(file.readText())
      payload.records.associateBy { it.modelId }
    }.getOrDefault(emptyMap())
  }

  fun load(context: Context, modelId: String, fileSizeBytes: Long): DelegateBenchmarkRecord? {
    val rec = loadAll(context)[modelId] ?: return null
    return rec.takeIf { it.fileSizeBytes == fileSizeBytes || fileSizeBytes <= 0L }
  }

  fun save(context: Context, record: DelegateBenchmarkRecord) {
    val current = loadAll(context).toMutableMap()
    current[record.modelId] = record
    runCatching {
      val file = cacheFile(context)
      file.parentFile?.mkdirs()
      file.writeText(json.encodeToString(DelegateBenchmarkCachePayload.serializer(), DelegateBenchmarkCachePayload(current.values.toList())))
    }
  }

  /**
   * Selects the best delegate honoring the target [frameBudgetMs].
   * Among delegates meeting the frame budget, prefers NPU/GPU when within 12% of the fastest
   * latency to preserve CPU headroom for optical flow, OpenCV, and UI rendering.
   */
  fun selectOptimalDelegate(
    npuMs: Float?,
    gpuMs: Float?,
    cpuMs: Float?,
    frameBudgetMs: Float = 33.3f,
  ): String {
    val valid =
      listOfNotNull(
        npuMs?.takeIf { it > 0f && it.isFinite() }?.let { Triple("NPU", it, 0) },
        gpuMs?.takeIf { it > 0f && it.isFinite() }?.let { Triple("GPU", it, 1) },
        cpuMs?.takeIf { it > 0f && it.isFinite() }?.let { Triple("CPU", it, 2) },
      )
    if (valid.isEmpty()) return "CPU"

    val withinBudget = valid.filter { it.second <= frameBudgetMs }
    val pool = if (withinBudget.isNotEmpty()) withinBudget else valid
    val minLatency = pool.minOf { it.second }
    // Prefer lower tier rank (NPU=0 < GPU=1 < CPU=2) if within 12% of fastest measured ms
    val nearFastest = pool.filter { it.second <= minLatency * 1.12f }
    return nearFastest.minByOrNull { it.third }?.first ?: pool.minBy { it.second }.first
  }

  fun orderedAccelerators(
    policy: HardwareDelegatePolicy,
    cachedRecord: DelegateBenchmarkRecord? = null,
    preferGpuFallback: Boolean = true,
  ): List<Accelerator> {
    return when (policy) {
      HardwareDelegatePolicy.NPU -> listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)
      HardwareDelegatePolicy.GPU -> listOf(Accelerator.GPU, Accelerator.CPU)
      HardwareDelegatePolicy.CPU_XNNPACK -> listOf(Accelerator.CPU)
      HardwareDelegatePolicy.AUTO_BUDGET -> {
        val base =
          if (preferGpuFallback) listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)
          else listOf(Accelerator.CPU, Accelerator.GPU)
        val cachedAcc =
          when (cachedRecord?.selectedDelegate?.uppercase()) {
            "NPU" -> Accelerator.NPU
            "GPU" -> Accelerator.GPU
            "CPU" -> Accelerator.CPU
            else -> null
          }
        if (cachedAcc != null) {
          (listOf(cachedAcc) + base).distinct()
        } else {
          base
        }
      }
    }
  }
}
