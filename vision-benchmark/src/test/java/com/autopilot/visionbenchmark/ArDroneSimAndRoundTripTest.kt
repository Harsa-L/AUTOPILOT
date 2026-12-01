package com.autopilot.visionbenchmark

import com.autopilot.ptconverter.TfliteFlatBufferWriter
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrGraph
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrOp
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrTensor
import com.autopilot.ptconverter.TfliteFlatBufferWriter.IrTensorDtype
import com.autopilot.vision.TfliteFlatBufferInspector
import com.autopilot.vision.VisionTensorType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArDroneSimAndRoundTripTest {

  @Test
  fun `TfliteFlatBufferWriter output parses cleanly via TfliteFlatBufferInspector with labels and serving_default signature`() {
    val filterBytes = TfliteFlatBufferWriter.floatsToBytesLe(FloatArray(4 * 3 * 3 * 3) { 0.1f }, fp16 = false)
    val biasBytes = TfliteFlatBufferWriter.floatsToBytesLe(FloatArray(4) { 0f }, fp16 = false)
    val graph =
      IrGraph(
        description = "RoundTrip Test",
        tensors = listOf(
          IrTensor("images", intArrayOf(1, 32, 32, 3), IrTensorDtype.FLOAT32, 0),
          IrTensor("conv_w", intArrayOf(4, 3, 3, 3), IrTensorDtype.FLOAT32, 1),
          IrTensor("conv_b", intArrayOf(4), IrTensorDtype.FLOAT32, 2),
          IrTensor("output0", intArrayOf(1, 16, 16, 4), IrTensorDtype.FLOAT32, 0),
        ),
        buffers = listOf(ByteArray(0), filterBytes, biasBytes),
        inputs = intArrayOf(0),
        outputs = intArrayOf(3),
        operators = listOf(
          IrOp.Conv2D(
            inputs = intArrayOf(0, 1, 2),
            outputs = intArrayOf(3),
            strideW = 2,
            strideH = 2,
          )
        ),
        classNames = mapOf(0 to "helipad", 1 to "cone"),
      )

    val bytes = TfliteFlatBufferWriter.serialize(graph)
    val report = TfliteFlatBufferInspector.inspectBytes(bytes)

    assertTrue(report.diagnosticSummary, report.isValidTfliteHeader)
    assertEquals(3, report.schemaVersion)
    assertEquals("serving_default", report.signatureKey)
    assertEquals(1, report.inputs.size)
    assertEquals("images", report.inputs[0].name)
    assertEquals(VisionTensorType.FLOAT32, report.inputs[0].elementType)
    assertEquals(listOf(1, 32, 32, 3), report.inputs[0].shape.toList())
    assertEquals(1, report.outputs.size)
    assertEquals("output0", report.outputs[0].name)
    assertTrue(report.operatorNames.contains("CONV_2D"))
    assertTrue(report.unsupportedOps.isEmpty())
    assertTrue(report.hasAppendedMetadataZip)
    assertEquals(listOf("helipad", "cone"), report.embeddedLabels)
  }

  @Test
  fun `TfliteFlatBufferInspector recognizes DEQUANTIZE and scalar Split axis emitted by PtConverter`() {
    val fp16Filter = TfliteFlatBufferWriter.floatsToBytesLe(FloatArray(4 * 3 * 3 * 3) { 0.1f }, fp16 = true)
    val fp16Bias = TfliteFlatBufferWriter.floatsToBytesLe(FloatArray(4) { 0f }, fp16 = true)
    val axisBytes = TfliteFlatBufferWriter.intsToBytesLe(intArrayOf(3))
    val graph =
      IrGraph(
        description = "FP16 Dequantize + Split RoundTrip",
        tensors = listOf(
          IrTensor("images", intArrayOf(1, 16, 16, 4), IrTensorDtype.FLOAT32, 0),
          IrTensor("conv_w_fp16", intArrayOf(4, 3, 3, 4), IrTensorDtype.FLOAT16, 1),
          IrTensor("conv_w", intArrayOf(4, 3, 3, 4), IrTensorDtype.FLOAT32, 0),
          IrTensor("conv_b_fp16", intArrayOf(4), IrTensorDtype.FLOAT16, 2),
          IrTensor("conv_b", intArrayOf(4), IrTensorDtype.FLOAT32, 0),
          IrTensor("conv_out", intArrayOf(1, 16, 16, 4), IrTensorDtype.FLOAT32, 0),
          IrTensor("split_axis", IntArray(0), IrTensorDtype.INT32, 3),
          IrTensor("split_0", intArrayOf(1, 16, 16, 2), IrTensorDtype.FLOAT32, 0),
          IrTensor("split_1", intArrayOf(1, 16, 16, 2), IrTensorDtype.FLOAT32, 0),
        ),
        buffers = listOf(ByteArray(0), fp16Filter, fp16Bias, axisBytes),
        inputs = intArrayOf(0),
        outputs = intArrayOf(7),
        operators = listOf(
          IrOp.Dequantize(intArrayOf(1), intArrayOf(2)),
          IrOp.Dequantize(intArrayOf(3), intArrayOf(4)),
          IrOp.Conv2D(intArrayOf(0, 2, 4), intArrayOf(5)),
          IrOp.Split(intArrayOf(6, 5), intArrayOf(7, 8), numSplits = 2),
        ),
      )

    val report = TfliteFlatBufferInspector.inspectBytes(TfliteFlatBufferWriter.serialize(graph))
    assertTrue(report.diagnosticSummary, report.isValidTfliteHeader)
    assertTrue(report.operatorNames.contains("DEQUANTIZE"))
    assertTrue(report.operatorNames.contains("SPLIT"))
    assertTrue("Expected zero unsupported ops, got ${report.unsupportedOps}", report.unsupportedOps.isEmpty())
  }

  @Test
  fun `ArDroneSimEngine state machine transitions safety estop hud undo and trajectory cleanly in sandbox`() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val engine = ArDroneSimEngine(scope)
      assertEquals(ArSimFlightState.DISCONNECTED, engine.state.value.flightState)

      engine.connect()
      assertEquals(ArSimFlightState.READY, engine.state.value.flightState)

      engine.armOrReset()
      assertEquals(ArSimFlightState.ARMED, engine.state.value.flightState)

      engine.takeoff()
      assertEquals(ArSimFlightState.TAKING_OFF, engine.state.value.flightState)

      // Test emergency stop & reset recovery
      engine.emergencyStop()
      assertEquals(ArSimFlightState.EMERGENCY, engine.state.value.flightState)
      engine.armOrReset()
      assertEquals(ArSimFlightState.READY, engine.state.value.flightState)

      // Test HUD layout move + undo/redo + reset
      val initialLeft = engine.state.value.hudSlots.first { it.id == "left_stick" }.normX
      engine.moveHudSlot("left_stick", 0.12f, 0.05f)
      val movedLeft = engine.state.value.hudSlots.first { it.id == "left_stick" }.normX
      assertTrue(movedLeft > initialLeft)
      assertTrue(engine.canUndoHud)
      engine.undoHudLayout()
      assertEquals(initialLeft, engine.state.value.hudSlots.first { it.id == "left_stick" }.normX, 1e-4f)
      assertTrue(engine.canRedoHud)
      engine.redoHudLayout()
      assertEquals(movedLeft, engine.state.value.hudSlots.first { it.id == "left_stick" }.normX, 1e-4f)
      engine.resetHudLayout()
      assertEquals(initialLeft, engine.state.value.hudSlots.first { it.id == "left_stick" }.normX, 1e-4f)

      // Test trajectory add + deduplication + clear
      engine.addTrajectoryPoint(0.2f, 0.2f)
      engine.addTrajectoryPoint(0.205f, 0.205f) // below 0.025 threshold -> deduplicated
      engine.addTrajectoryPoint(0.7f, 0.7f)
      assertEquals(2, engine.state.value.trajectoryPoints.size)
      engine.clearTrajectory()
      assertFalse(engine.state.value.trajectoryExecuting)
      assertTrue(engine.state.value.trajectoryPoints.isEmpty())

      engine.stopSimulationLoop()
    } finally {
      scope.cancel()
    }
  }
}
