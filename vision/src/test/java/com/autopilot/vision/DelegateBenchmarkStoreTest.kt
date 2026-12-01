package com.autopilot.vision

import com.google.ai.edge.litert.Accelerator
import org.junit.Assert.assertEquals
import org.junit.Test

class DelegateBenchmarkStoreTest {

  @Test
  fun orderedAcceleratorsHonorsPolicyAndCachedWinner() {
    val cachedGpu =
      DelegateBenchmarkRecord(
        modelId = "m1",
        fileSizeBytes = 1024L,
        selectedDelegate = "GPU",
        gpuMs = 8.5f,
        cpuMs = 22.0f,
      )
    val autoOrder = DelegateBenchmarkStore.orderedAccelerators(HardwareDelegatePolicy.AUTO_BUDGET, cachedGpu)
    assertEquals(Accelerator.GPU, autoOrder.first())
    assertEquals(listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU), DelegateBenchmarkStore.orderedAccelerators(HardwareDelegatePolicy.NPU))
    assertEquals(listOf(Accelerator.GPU, Accelerator.CPU), DelegateBenchmarkStore.orderedAccelerators(HardwareDelegatePolicy.GPU))
    assertEquals(listOf(Accelerator.CPU), DelegateBenchmarkStore.orderedAccelerators(HardwareDelegatePolicy.CPU_XNNPACK))
  }
}
