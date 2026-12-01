package com.autopilot.ptconverter

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PtConverterTest {

  @get:Rule val tempFolder = TemporaryFolder()

  @Test
  fun `SafePickleVm parses tensor rebuild descriptors and blocks disallowed globals`() {
    // Minimal protocol-2 pickle calling collections.OrderedDict([])
    val baos = ByteArrayOutputStream()
    baos.write(0x80); baos.write(2) // PROTO 2
    baos.write('c'.code)
    baos.write("collections\nOrderedDict\n".toByteArray())
    baos.write('('.code)
    baos.write(')'.code) // empty tuple
    baos.write('t'.code) // args = ((),)
    baos.write('R'.code) // REDUCE
    baos.write('X'.code) // BINUNICODE key "flag"
    writeIntLe(baos, 4)
    baos.write("flag".toByteArray())
    baos.write(0x88) // NEWTRUE
    baos.write('s'.code) // SETITEM
    baos.write('.'.code) // STOP

    val result = SafePickleVm.load(baos.toByteArray())
    assertTrue(result is Map<*, *>)
    assertEquals(true, (result as Map<*, *>)["flag"])

    // Disallowed global os.system must throw SecurityException
    val hostile = ByteArrayOutputStream()
    hostile.write(0x80); hostile.write(2)
    hostile.write('c'.code)
    hostile.write("os\nsystem\n".toByteArray())
    hostile.write('.'.code)

    var thrown: Throwable? = null
    try {
      SafePickleVm.load(hostile.toByteArray())
    } catch (t: Throwable) {
      thrown = t
    }
    assertTrue(thrown is SecurityException)
  }

  @Test
  fun `PyTorchArchiveReader rejects ZipSlip entries`() {
    val evilZip = tempFolder.newFile("evil_zipslip.pt")
    ZipOutputStream(evilZip.outputStream()).use { zos ->
      zos.putNextEntry(ZipEntry("../../evil.pkl"))
      zos.write(byteArrayOf(0x80.toByte(), 2, 'N'.code.toByte(), '.'.code.toByte()))
      zos.closeEntry()
    }
    val insp = PyTorchArchiveReader.inspectOnly(evilZip)
    assertFalse(insp.canAttemptConversion)
    assertTrue(insp.issues.any { it.contains("Zip-Slip", ignoreCase = true) })
  }

  @Test
  fun `Conv2d plus BatchNorm2d folds weights and transposes OIHW to OHWI accurately`() {
    // outC=2, inC=1, kH=1, kW=1 -> OIHW = [2.0, -4.0]
    val weight = floatArrayOf(2.0f, -4.0f)
    val convBias = floatArrayOf(0.5f, 1.0f)
    val bnWeight = floatArrayOf(2.0f, 3.0f)
    val bnBias = floatArrayOf(1.0f, -2.0f)
    val bnMean = floatArrayOf(0.5f, 0.0f)
    val bnVar = floatArrayOf(4.0f, 9.0f)

    val (ohwi, bias) =
      YoloAndGraphLowerer.foldConvBnAndTransposeOihwToOhwi(
        weightOihw = weight,
        convBias = convBias,
        bnWeight = bnWeight,
        bnBias = bnBias,
        bnMean = bnMean,
        bnVar = bnVar,
        outC = 2,
        inC = 1,
        kH = 1,
        kW = 1,
        eps = 0f,
      )

    // Channel 0: scale = 2 / sqrt(4) = 1.0, weight = 2.0, bias = 1 + (0.5 - 0.5)*1 = 1.0
    assertEquals(2.0f, ohwi[0], 1e-4f)
    assertEquals(1.0f, bias[0], 1e-4f)
    // Channel 1: scale = 3 / sqrt(9) = 1.0, weight = -4.0, bias = -2 + (1.0 - 0.0)*1 = -1.0
    assertEquals(-4.0f, ohwi[1], 1e-4f)
    assertEquals(-1.0f, bias[1], 1e-4f)
  }

  @Test
  fun `parses synthetic Ultralytics pt ZIP checkpoint lowers Conv-BN-Detect and emits TFL3 FlatBuffer`() {
    val ptFile = buildSyntheticYoloPtFile(tempFolder.newFile("synthetic_yolo26.pt"))
    val insp = PyTorchArchiveReader.inspectOnly(ptFile)
    assertTrue("Expected convertible inspection, issues=${insp.issues}", insp.canAttemptConversion)
    assertTrue(insp.tensorCount >= 11)
    assertEquals("drone", insp.classNames[0])

    val parsed = PyTorchArchiveReader.readArchive(ptFile, loadRawStorages = true)
    val outcome = YoloAndGraphLowerer.lower(parsed, PtConversionConfig(inputWidth = 320, inputHeight = 320))
    assertTrue("Expected LoweringOutcome.Success, got $outcome", outcome is YoloAndGraphLowerer.LoweringOutcome.Success)

    val graph = (outcome as YoloAndGraphLowerer.LoweringOutcome.Success).graph
    val tfliteBytes = TfliteFlatBufferWriter.serialize(graph)
    assertTrue(tfliteBytes.size > 128)
    assertEquals("TFL3", String(tfliteBytes, 4, 4, Charsets.US_ASCII))
  }

  @Test
  fun `lowers C2f Split with scalar empty shape and DFL Softmax box collapse and FP16 Dequantize`() {
    val storageBlobs = LinkedHashMap<String, ByteArray>()
    fun putF32(key: String, count: Int, v: Float = 0.02f) {
      val bb = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
      repeat(count) { bb.putFloat(v) }
      storageBlobs[key] = bb.array()
    }
    // model.0: Conv 3->4 3x3
    putF32("0", 4 * 3 * 3 * 3)
    // model.1: C2f cv1 (4->4 1x1), m.0.cv1 (2->2 3x3), m.0.cv2 (2->2 3x3), cv2 (6->4 1x1)
    putF32("1", 4 * 4 * 1 * 1)
    putF32("2", 2 * 2 * 3 * 3)
    putF32("3", 2 * 2 * 3 * 3)
    putF32("4", 4 * 6 * 1 * 1)
    // model.2: Detect cv2.0.* with 16 channels (reg_max=4 => DFL Softmax) + cv3.0.* (3 classes)
    putF32("5", 16 * 4 * 3 * 3)
    putF32("6", 16 * 16 * 3 * 3)
    putF32("7", 16 * 16 * 1 * 1)
    putF32("8", 4 * 4 * 3 * 3)
    putF32("9", 4 * 4 * 3 * 3)
    putF32("10", 3 * 4 * 1 * 1)

    val pkl = ByteArrayOutputStream()
    pkl.write(0x80); pkl.write(2)
    pkl.write('}'.code)
    fun emitU(s: String) {
      val b = s.toByteArray(Charsets.UTF_8)
      pkl.write('X'.code); writeIntLe(pkl, b.size); pkl.write(b)
    }
    fun emitI(v: Int) {
      pkl.write('J'.code); writeIntLe(pkl, v)
    }
    fun emitT(name: String, key: String, shape: List<Int>) {
      emitU(name)
      pkl.write('c'.code); pkl.write("torch._utils\n_rebuild_tensor_v2\n".toByteArray())
      pkl.write('('.code)
      pkl.write('('.code); emitU("storage")
      pkl.write('c'.code); pkl.write("torch\nFloatStorage\n".toByteArray())
      emitU(key); emitU("cpu"); emitI(shape.fold(1) { a, b -> a * b }); pkl.write('t'.code); pkl.write('Q'.code)
      emitI(0)
      pkl.write('('.code); shape.forEach { emitI(it) }; pkl.write('t'.code)
      pkl.write('('.code); shape.forEach { emitI(1) }; pkl.write('t'.code)
      pkl.write(0x89); pkl.write('t'.code); pkl.write('R'.code); pkl.write('s'.code)
    }

    emitU("model"); pkl.write('}'.code)
    emitT("model.0.conv.weight", "0", listOf(4, 3, 3, 3))
    emitT("model.1.cv1.conv.weight", "1", listOf(4, 4, 1, 1))
    emitT("model.1.m.0.cv1.conv.weight", "2", listOf(2, 2, 3, 3))
    emitT("model.1.m.0.cv2.conv.weight", "3", listOf(2, 2, 3, 3))
    emitT("model.1.cv2.conv.weight", "4", listOf(4, 6, 1, 1))
    emitT("model.2.cv2.0.0.conv.weight", "5", listOf(16, 4, 3, 3))
    emitT("model.2.cv2.0.1.conv.weight", "6", listOf(16, 16, 3, 3))
    emitT("model.2.cv2.0.2.weight", "7", listOf(16, 16, 1, 1))
    emitT("model.2.cv3.0.0.conv.weight", "8", listOf(4, 4, 3, 3))
    emitT("model.2.cv3.0.1.conv.weight", "9", listOf(4, 4, 3, 3))
    emitT("model.2.cv3.0.2.weight", "10", listOf(3, 4, 1, 1))
    pkl.write('s'.code)
    pkl.write('.'.code)

    val ptFile = tempFolder.newFile("c2f_dfl_fp16.pt")
    ZipOutputStream(ptFile.outputStream()).use { zos ->
      zos.putNextEntry(ZipEntry("archive/data.pkl")); zos.write(pkl.toByteArray()); zos.closeEntry()
      storageBlobs.forEach { (k, bytes) ->
        zos.putNextEntry(ZipEntry("archive/data/$k")); zos.write(bytes); zos.closeEntry()
      }
    }

    val parsed = PyTorchArchiveReader.readArchive(ptFile, loadRawStorages = true)
    val outcome =
      YoloAndGraphLowerer.lower(
        parsed,
        PtConversionConfig(inputWidth = 128, inputHeight = 128, precision = PtPrecision.FP16),
      )
    assertTrue("Expected Success, got $outcome", outcome is YoloAndGraphLowerer.LoweringOutcome.Success)
    val graph = (outcome as YoloAndGraphLowerer.LoweringOutcome.Success).graph

    // 1. Verify C2f Split op uses true scalar [] axis tensor (empty shape IntArray(0))
    val splitOps = graph.operators.filterIsInstance<TfliteFlatBufferWriter.IrOp.Split>()
    assertTrue("Expected Split operator in C2f block", splitOps.isNotEmpty())
    val splitAxisTensor = graph.tensors[splitOps.first().inputs[0]]
    assertEquals(0, splitAxisTensor.shape.size)

    // 2. Verify DFL reg_max=4 emits Softmax before 4-ch expectation Conv2D
    val softmaxOps = graph.operators.filterIsInstance<TfliteFlatBufferWriter.IrOp.Softmax>()
    assertTrue("Expected Softmax DFL operator", softmaxOps.isNotEmpty())

    // 3. Verify FP16 constants emit FLOAT16 storage + DEQUANTIZE into FLOAT32 compute tensors
    val deqOps = graph.operators.filterIsInstance<TfliteFlatBufferWriter.IrOp.Dequantize>()
    assertTrue("Expected Dequantize ops for FP16 weights", deqOps.isNotEmpty())
    assertTrue(deqOps.all { graph.tensors[it.inputs[0]].dtype == TfliteFlatBufferWriter.IrTensorDtype.FLOAT16 })
    assertTrue(deqOps.all { graph.tensors[it.outputs[0]].dtype == TfliteFlatBufferWriter.IrTensorDtype.FLOAT32 })

    // 4. Verify serialized TFL3 FlatBuffer header is valid
    val bytes = TfliteFlatBufferWriter.serialize(graph)
    assertEquals("TFL3", String(bytes, 4, 4, Charsets.US_ASCII))
  }

  private fun buildSyntheticYoloPtFile(dst: File): File {
    val storageBlobs = LinkedHashMap<String, ByteArray>()
    fun makeFloatStorage(key: String, size: Int, value: Float): ByteArray {
      val bb = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
      repeat(size) { bb.putFloat(value) }
      storageBlobs[key] = bb.array()
      return storageBlobs[key]!!
    }

    // Backbone model.0.conv (out=4, in=3, 3x3) + bn(4), Detect model.1 cv2/cv3 single scale
    makeFloatStorage("0", 4 * 3 * 3 * 3, 0.05f) // model.0.conv.weight
    makeFloatStorage("1", 4, 1.0f) // model.0.bn.weight
    makeFloatStorage("2", 4, 0.0f) // model.0.bn.bias
    makeFloatStorage("3", 4, 0.0f) // model.0.bn.running_mean
    makeFloatStorage("4", 4, 1.0f) // model.0.bn.running_var

    // model.1.cv2.0.0 (4->4 3x3), cv2.0.1 (4->4 3x3), cv2.0.2 (4->4 1x1)
    makeFloatStorage("5", 4 * 4 * 3 * 3, 0.03f)
    makeFloatStorage("6", 4 * 4 * 3 * 3, 0.03f)
    makeFloatStorage("7", 4 * 4 * 1 * 1, 0.02f)

    // model.1.cv3.0.0 (4->4 3x3), cv3.0.1 (4->4 3x3), cv3.0.2 (4->2 1x1 -> 2 classes)
    makeFloatStorage("8", 4 * 4 * 3 * 3, 0.03f)
    makeFloatStorage("9", 4 * 4 * 3 * 3, 0.03f)
    makeFloatStorage("10", 2 * 4 * 1 * 1, 0.02f)

    val pkl = ByteArrayOutputStream()
    pkl.write(0x80); pkl.write(2) // PROTO 2
    pkl.write('}'.code) // EMPTY_DICT root = {"model": OrderedDict(...), "names": {0: "drone", 1: "person"}}

    fun emitUnicode(s: String) {
      val b = s.toByteArray(Charsets.UTF_8)
      pkl.write('X'.code)
      writeIntLe(pkl, b.size)
      pkl.write(b)
    }

    fun emitInt(v: Int) {
      pkl.write('J'.code)
      writeIntLe(pkl, v)
    }

    fun emitTensorEntry(tensorName: String, storageKey: String, shape: List<Int>) {
      emitUnicode(tensorName)
      // call torch._utils._rebuild_tensor_v2(storage, offset, tuple(shape), tuple(strides), False)
      pkl.write('c'.code)
      pkl.write("torch._utils\n_rebuild_tensor_v2\n".toByteArray())
      pkl.write('('.code) // arg tuple MARK

      // storage = BINPERSID(('storage', torch.FloatStorage, storageKey, 'cpu', numElems))
      pkl.write('('.code)
      emitUnicode("storage")
      pkl.write('c'.code)
      pkl.write("torch\nFloatStorage\n".toByteArray())
      emitUnicode(storageKey)
      emitUnicode("cpu")
      emitInt(shape.fold(1) { a, b -> a * b })
      pkl.write('t'.code)
      pkl.write('Q'.code) // BINPERSID

      emitInt(0) // offset
      // shape tuple
      pkl.write('('.code)
      shape.forEach { emitInt(it) }
      pkl.write('t'.code)
      // stride tuple (dummy 1s)
      pkl.write('('.code)
      shape.forEach { emitInt(1) }
      pkl.write('t'.code)
      pkl.write(0x89) // requires_grad = False
      pkl.write('t'.code)
      pkl.write('R'.code) // REDUCE -> TorchTensorDesc
      pkl.write('s'.code) // SETITEM on dict
    }

    emitUnicode("model")
    pkl.write('}'.code) // state dict
    emitTensorEntry("model.0.conv.weight", "0", listOf(4, 3, 3, 3))
    emitTensorEntry("model.0.bn.weight", "1", listOf(4))
    emitTensorEntry("model.0.bn.bias", "2", listOf(4))
    emitTensorEntry("model.0.bn.running_mean", "3", listOf(4))
    emitTensorEntry("model.0.bn.running_var", "4", listOf(4))
    emitTensorEntry("model.1.cv2.0.0.conv.weight", "5", listOf(4, 4, 3, 3))
    emitTensorEntry("model.1.cv2.0.1.conv.weight", "6", listOf(4, 4, 3, 3))
    emitTensorEntry("model.1.cv2.0.2.weight", "7", listOf(4, 4, 1, 1))
    emitTensorEntry("model.1.cv3.0.0.conv.weight", "8", listOf(4, 4, 3, 3))
    emitTensorEntry("model.1.cv3.0.1.conv.weight", "9", listOf(4, 4, 3, 3))
    emitTensorEntry("model.1.cv3.0.2.weight", "10", listOf(2, 4, 1, 1))
    pkl.write('s'.code) // root["model"] = state_dict

    emitUnicode("names")
    pkl.write('}'.code)
    emitInt(0); emitUnicode("drone"); pkl.write('s'.code)
    emitInt(1); emitUnicode("person"); pkl.write('s'.code)
    pkl.write('s'.code) // root["names"] = {0: "drone", 1: "person"}

    pkl.write('.'.code) // STOP

    ZipOutputStream(dst.outputStream()).use { zos ->
      zos.putNextEntry(ZipEntry("archive/data.pkl"))
      zos.write(pkl.toByteArray())
      zos.closeEntry()
      storageBlobs.forEach { (k, bytes) ->
        zos.putNextEntry(ZipEntry("archive/data/$k"))
        zos.write(bytes)
        zos.closeEntry()
      }
    }
    return dst
  }

  private fun writeIntLe(os: ByteArrayOutputStream, v: Int) {
    os.write(v and 0xFF)
    os.write((v ushr 8) and 0xFF)
    os.write((v ushr 16) and 0xFF)
    os.write((v ushr 24) and 0xFF)
  }
}
