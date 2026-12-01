package com.autopilot.ptconverter

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin TFLite Schema v3 (`TFL3`) FlatBuffer compiler.
 * Emits aligned weight buffers, BuiltinOperator tables, Typed BuiltinOptions tables,
 * SubGraph tensors/operators, SignatureDef (`serving_default`), and optional Ultralytics
 * appended metadata ZIP (`names` / `labels.txt`) compatible with LiteRT 2.x.
 */
object TfliteFlatBufferWriter {

  enum class IrTensorDtype(val tfliteCode: Int) {
    FLOAT32(0),
    FLOAT16(1),
    INT32(2),
    UINT8(3),
    INT64(4),
    BOOL(6),
    INT8(9),
  }

  enum class IrActivation(val code: Byte) {
    NONE(0),
    RELU(1),
    RELU6(3),
    TANH(4),
  }

  enum class IrPadding(val code: Byte) {
    SAME(0),
    VALID(1),
  }

  sealed interface IrOp {
    val inputs: IntArray
    val outputs: IntArray
    val builtinOpCode: Int

    data class Conv2D(
      override val inputs: IntArray, // [input, filter(OHWI), bias]
      override val outputs: IntArray,
      val strideW: Int = 1,
      val strideH: Int = 1,
      val padding: IrPadding = IrPadding.SAME,
      val activation: IrActivation = IrActivation.NONE,
      val dilationW: Int = 1,
      val dilationH: Int = 1,
    ) : IrOp {
      override val builtinOpCode: Int = 3
    }

    data class DepthwiseConv2D(
      override val inputs: IntArray, // [input, filter(1,kH,kW,C), bias]
      override val outputs: IntArray,
      val strideW: Int = 1,
      val strideH: Int = 1,
      val depthMultiplier: Int = 1,
      val padding: IrPadding = IrPadding.SAME,
      val activation: IrActivation = IrActivation.NONE,
    ) : IrOp {
      override val builtinOpCode: Int = 4
    }

    data class MaxPool2D(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val filterW: Int,
      val filterH: Int,
      val strideW: Int,
      val strideH: Int,
      val padding: IrPadding = IrPadding.SAME,
      val activation: IrActivation = IrActivation.NONE,
    ) : IrOp {
      override val builtinOpCode: Int = 17
    }

    data class Add(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val activation: IrActivation = IrActivation.NONE,
    ) : IrOp {
      override val builtinOpCode: Int = 0
    }

    data class Mul(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val activation: IrActivation = IrActivation.NONE,
    ) : IrOp {
      override val builtinOpCode: Int = 18
    }

    data class Logistic(
      override val inputs: IntArray,
      override val outputs: IntArray,
    ) : IrOp {
      override val builtinOpCode: Int = 14
    }

    data class Relu(
      override val inputs: IntArray,
      override val outputs: IntArray,
    ) : IrOp {
      override val builtinOpCode: Int = 19
    }

    data class LeakyRelu(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val alpha: Float = 0.1f,
    ) : IrOp {
      override val builtinOpCode: Int = 98
    }

    data class Concatenation(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val axis: Int,
      val activation: IrActivation = IrActivation.NONE,
    ) : IrOp {
      override val builtinOpCode: Int = 2
    }

    data class ResizeNearestNeighbor(
      override val inputs: IntArray, // [input, sizeTensor(INT32[2])]
      override val outputs: IntArray,
      val alignCorners: Boolean = false,
      val halfPixelCenters: Boolean = false,
    ) : IrOp {
      override val builtinOpCode: Int = 97
    }

    data class Reshape(
      override val inputs: IntArray, // [input, shapeTensor(INT32)]
      override val outputs: IntArray,
      val newShape: IntArray,
    ) : IrOp {
      override val builtinOpCode: Int = 22
    }

    data class FullyConnected(
      override val inputs: IntArray, // [input, weights(out,in), bias]
      override val outputs: IntArray,
      val activation: IrActivation = IrActivation.NONE,
      val keepNumDims: Boolean = false,
    ) : IrOp {
      override val builtinOpCode: Int = 9
    }

    data class Softmax(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val beta: Float = 1.0f,
    ) : IrOp {
      override val builtinOpCode: Int = 25
    }

    data class Transpose(
      override val inputs: IntArray, // [input, perm(INT32)]
      override val outputs: IntArray,
    ) : IrOp {
      override val builtinOpCode: Int = 39
    }

    data class Split(
      override val inputs: IntArray, // [splitDim(INT32 scalar), value]
      override val outputs: IntArray,
      val numSplits: Int,
    ) : IrOp {
      override val builtinOpCode: Int = 49
    }

    data class Pack(
      override val inputs: IntArray,
      override val outputs: IntArray,
      val axis: Int,
    ) : IrOp {
      override val builtinOpCode: Int = 83
    }

    data class Dequantize(
      override val inputs: IntArray,
      override val outputs: IntArray,
    ) : IrOp {
      override val builtinOpCode: Int = 6
    }
  }

  data class IrTensor(
    val name: String,
    val shape: IntArray,
    val dtype: IrTensorDtype,
    val bufferIndex: Int,
  )

  data class IrGraph(
    val description: String,
    val tensors: List<IrTensor>,
    val buffers: List<ByteArray>, // index 0 must be empty sentinel
    val inputs: IntArray,
    val outputs: IntArray,
    val operators: List<IrOp>,
    val classNames: Map<Int, String> = emptyMap(),
  )

  fun serialize(graph: IrGraph): ByteArray {
    val estimatedPayload = graph.buffers.sumOf { it.size.toLong() }.coerceIn(256L * 1024L, 64L * 1024L * 1024L).toInt()
    val fb = MiniFlatBufferBuilder(estimatedPayload + 128 * 1024)

    // 1. Serialize buffers (index 0 = empty buffer)
    val bufferOffsets = IntArray(graph.buffers.size)
    for (i in graph.buffers.indices) {
      val raw = graph.buffers[i]
      val dataVec = if (raw.isEmpty()) 0 else fb.createByteVector(raw, align = 16)
      fb.startTable(1)
      if (dataVec != 0) fb.addOffset(0, dataVec)
      bufferOffsets[i] = fb.endTable()
    }
    val buffersVec = fb.createOffsetVector(bufferOffsets)

    // 2. Operator codes deduplication
    val uniqueOpCodes = graph.operators.map { it.builtinOpCode }.distinct()
    val opCodeToIndex = HashMap<Int, Int>(uniqueOpCodes.size)
    val opCodeOffsets = IntArray(uniqueOpCodes.size)
    uniqueOpCodes.forEachIndexed { idx, code ->
      opCodeToIndex[code] = idx
      fb.startTable(4)
      val depCode = if (code < 127) code.toByte() else 127.toByte()
      fb.addByte(0, depCode, 0)
      fb.addInt(2, 1, 1) // version default 1
      fb.addInt(3, code, 0)
      opCodeOffsets[idx] = fb.endTable()
    }
    val opCodesVec = fb.createOffsetVector(opCodeOffsets)

    // 3. Tensors
    val tensorOffsets = IntArray(graph.tensors.size)
    graph.tensors.forEachIndexed { i, t ->
      val nameOff = fb.createString(t.name)
      val shapeVec = fb.createIntVector(t.shape)
      val shapeSigVec = fb.createIntVector(t.shape)
      fb.startTable(8)
      fb.addOffset(0, shapeVec)
      fb.addByte(1, t.dtype.tfliteCode.toByte(), 0)
      fb.addInt(2, t.bufferIndex, 0)
      fb.addOffset(3, nameOff)
      fb.addOffset(7, shapeSigVec)
      tensorOffsets[i] = fb.endTable()
    }
    val tensorsVec = fb.createOffsetVector(tensorOffsets)

    // 4. Operators & BuiltinOptions
    val opOffsets = IntArray(graph.operators.size)
    graph.operators.forEachIndexed { idx, op ->
      val inVec = fb.createIntVector(op.inputs)
      val outVec = fb.createIntVector(op.outputs)
      val (optType, optOff) = buildBuiltinOptions(fb, op)
      fb.startTable(9)
      fb.addInt(0, opCodeToIndex.getValue(op.builtinOpCode), 0)
      fb.addOffset(1, inVec)
      fb.addOffset(2, outVec)
      if (optType != 0.toByte() && optOff != 0) {
        fb.addByte(3, optType, 0)
        fb.addOffset(4, optOff)
      }
      opOffsets[idx] = fb.endTable()
    }
    val operatorsVec = fb.createOffsetVector(opOffsets)

    // 5. SubGraph
    val sgInputsVec = fb.createIntVector(graph.inputs)
    val sgOutputsVec = fb.createIntVector(graph.outputs)
    val sgNameOff = fb.createString("main")
    fb.startTable(5)
    fb.addOffset(0, tensorsVec)
    fb.addOffset(1, sgInputsVec)
    fb.addOffset(2, sgOutputsVec)
    fb.addOffset(3, operatorsVec)
    fb.addOffset(4, sgNameOff)
    val subgraphOff = fb.endTable()
    val subgraphsVec = fb.createOffsetVector(intArrayOf(subgraphOff))

    // 6. SignatureDef ("serving_default")
    val sigInOffsets = IntArray(graph.inputs.size) { k ->
      val tIdx = graph.inputs[k]
      val tName = fb.createString(graph.tensors[tIdx].name)
      fb.startTable(2)
      fb.addOffset(0, tName)
      fb.addInt(1, tIdx, 0)
      fb.endTable()
    }
    val sigOutOffsets = IntArray(graph.outputs.size) { k ->
      val tIdx = graph.outputs[k]
      val tName = fb.createString(graph.tensors[tIdx].name)
      fb.startTable(2)
      fb.addOffset(0, tName)
      fb.addInt(1, tIdx, 0)
      fb.endTable()
    }
    val sigInputsVec = fb.createOffsetVector(sigInOffsets)
    val sigOutputsVec = fb.createOffsetVector(sigOutOffsets)
    val sigKeyOff = fb.createString("serving_default")
    fb.startTable(4)
    fb.addOffset(0, sigInputsVec)
    fb.addOffset(1, sigOutputsVec)
    fb.addOffset(2, sigKeyOff)
    fb.addInt(3, 0, 0)
    val sigDefOff = fb.endTable()
    val sigDefsVec = fb.createOffsetVector(intArrayOf(sigDefOff))

    // 7. Root Model table
    val descOff = fb.createString(graph.description)
    fb.startTable(8)
    fb.addInt(0, 3, 0) // TFLite schema version 3
    fb.addOffset(1, opCodesVec)
    fb.addOffset(2, subgraphsVec)
    fb.addOffset(3, descOff)
    fb.addOffset(4, buffersVec)
    fb.addOffset(7, sigDefsVec)
    val modelOff = fb.endTable()

    val flatBufferBytes = fb.finishWithIdentifier(modelOff, "TFL3")
    if (graph.classNames.isEmpty()) return flatBufferBytes

    // Append uncompressed (STORED) metadata ZIP matching Ultralytics / TfliteFlatBufferInspector
    val metaZip = buildStoredMetadataZip(graph.classNames)
    return flatBufferBytes + metaZip
  }

  private fun buildBuiltinOptions(fb: MiniFlatBufferBuilder, op: IrOp): Pair<Byte, Int> =
    when (op) {
      is IrOp.Conv2D -> {
        fb.startTable(6)
        fb.addByte(0, op.padding.code, 0)
        fb.addInt(1, op.strideW, 0)
        fb.addInt(2, op.strideH, 0)
        fb.addByte(3, op.activation.code, 0)
        fb.addInt(4, op.dilationW, 1)
        fb.addInt(5, op.dilationH, 1)
        1.toByte() to fb.endTable()
      }
      is IrOp.DepthwiseConv2D -> {
        fb.startTable(7)
        fb.addByte(0, op.padding.code, 0)
        fb.addInt(1, op.strideW, 0)
        fb.addInt(2, op.strideH, 0)
        fb.addInt(3, op.depthMultiplier, 0)
        fb.addByte(4, op.activation.code, 0)
        fb.addInt(5, 1, 1)
        fb.addInt(6, 1, 1)
        2.toByte() to fb.endTable()
      }
      is IrOp.MaxPool2D -> {
        fb.startTable(6)
        fb.addByte(0, op.padding.code, 0)
        fb.addInt(1, op.strideW, 0)
        fb.addInt(2, op.strideH, 0)
        fb.addInt(3, op.filterW, 0)
        fb.addInt(4, op.filterH, 0)
        fb.addByte(5, op.activation.code, 0)
        5.toByte() to fb.endTable()
      }
      is IrOp.FullyConnected -> {
        fb.startTable(3)
        fb.addByte(0, op.activation.code, 0)
        fb.addByte(1, 0, 0)
        fb.addByte(2, if (op.keepNumDims) 1 else 0, 0)
        8.toByte() to fb.endTable()
      }
      is IrOp.Softmax -> {
        fb.startTable(1)
        fb.addFloat(0, op.beta, 0f)
        9.toByte() to fb.endTable()
      }
      is IrOp.Concatenation -> {
        fb.startTable(2)
        fb.addInt(0, op.axis, 0)
        fb.addByte(1, op.activation.code, 0)
        10.toByte() to fb.endTable()
      }
      is IrOp.Add -> {
        fb.startTable(1)
        fb.addByte(0, op.activation.code, 0)
        11.toByte() to fb.endTable()
      }
      is IrOp.Reshape -> {
        val shapeVec = fb.createIntVector(op.newShape)
        fb.startTable(1)
        fb.addOffset(0, shapeVec)
        17.toByte() to fb.endTable()
      }
      is IrOp.Mul -> {
        fb.startTable(1)
        fb.addByte(0, op.activation.code, 0)
        21.toByte() to fb.endTable()
      }
      is IrOp.Transpose -> {
        fb.startTable(0)
        26.toByte() to fb.endTable()
      }
      is IrOp.Split -> {
        fb.startTable(1)
        fb.addInt(0, op.numSplits, 0)
        35.toByte() to fb.endTable()
      }
      is IrOp.Pack -> {
        fb.startTable(2)
        fb.addInt(0, op.inputs.size, 0)
        fb.addInt(1, op.axis, 0)
        59.toByte() to fb.endTable()
      }
      is IrOp.ResizeNearestNeighbor -> {
        fb.startTable(2)
        fb.addByte(0, if (op.alignCorners) 1 else 0, 0)
        fb.addByte(1, if (op.halfPixelCenters) 1 else 0, 0)
        74.toByte() to fb.endTable()
      }
      is IrOp.LeakyRelu -> {
        fb.startTable(1)
        fb.addFloat(0, op.alpha, 0f)
        75.toByte() to fb.endTable()
      }
      is IrOp.Logistic, is IrOp.Relu, is IrOp.Dequantize -> 0.toByte() to 0
    }

  private fun buildStoredMetadataZip(classNames: Map<Int, String>): ByteArray {
    val sorted = classNames.entries.sortedBy { it.key }
    val labelsTxt = sorted.joinToString("\n") { it.value }.toByteArray(Charsets.UTF_8)
    val baos = ByteArrayOutputStream()
    ZipOutputStream(baos).use { zos ->
      zos.setMethod(ZipOutputStream.STORED)
      val crc = CRC32().apply { update(labelsTxt) }.value
      val entry =
        ZipEntry("labels.txt").apply {
          size = labelsTxt.size.toLong()
          compressedSize = labelsTxt.size.toLong()
          this.crc = crc
        }
      zos.putNextEntry(entry)
      zos.write(labelsTxt)
      zos.closeEntry()
    }
    return baos.toByteArray()
  }

  fun floatsToBytesLe(values: FloatArray, fp16: Boolean): ByteArray {
    if (!fp16) {
      val bb = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
      for (v in values) bb.putFloat(v)
      return bb.array()
    }
    val bb = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (v in values) bb.putShort(floatToFloat16Bits(v).toShort())
    return bb.array()
  }

  fun intsToBytesLe(values: IntArray): ByteArray {
    val bb = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (v in values) bb.putInt(v)
    return bb.array()
  }

  fun floatToFloat16Bits(value: Float): Int {
    val fbits = java.lang.Float.floatToIntBits(value)
    val sign = (fbits ushr 16) and 0x8000
    var valExp = (fbits and 0x7fffffff) + 0x1000
    if (valExp >= 0x47800000) {
      return if ((fbits and 0x7fffffff) >= 0x47800000) {
        if (valExp < 0x7f800000) sign or 0x7c00 else sign or 0x7c00 or ((fbits and 0x007fffff) ushr 13)
      } else {
        sign or 0x7bff
      }
    }
    if (valExp >= 0x38800000) {
      return sign or ((valExp - 0x38000000) ushr 13)
    }
    if (valExp < 0x33000000) return sign
    valExp = (fbits and 0x7fffffff) ushr 23
    return sign or (((fbits and 0x7fffff or 0x800000) + (0x800000 ushr (valExp - 102))) ushr (126 - valExp))
  }

  private class MiniFlatBufferBuilder(initialSize: Int) {
    private var buf = ByteArray(initialSize)
    private var space = initialSize
    private var minAlign = 1
    private var vtable = IntArray(16)
    private var vtableSize = 0
    private var objectStart = 0

    private fun offset(): Int = buf.size - space

    private fun grow() {
      val oldLen = buf.size
      val newLen = oldLen shl 1
      val next = ByteArray(newLen)
      val used = oldLen - space
      buf.copyInto(next, newLen - used, space, oldLen)
      space = newLen - used
      buf = next
    }

    private fun prep(size: Int, additionalBytes: Int) {
      if (size > minAlign) minAlign = size
      val alignSize = (-(buf.size - space + additionalBytes)) and (size - 1)
      while (space < alignSize + size + additionalBytes) {
        grow()
      }
      for (i in 0 until alignSize) {
        buf[--space] = 0
      }
    }

    private fun putByteRaw(b: Byte) {
      buf[--space] = b
    }

    private fun putShortRaw(v: Short) {
      val iv = v.toInt()
      buf[--space] = ((iv ushr 8) and 0xFF).toByte()
      buf[--space] = (iv and 0xFF).toByte()
    }

    private fun putIntRaw(v: Int) {
      buf[--space] = ((v ushr 24) and 0xFF).toByte()
      buf[--space] = ((v ushr 16) and 0xFF).toByte()
      buf[--space] = ((v ushr 8) and 0xFF).toByte()
      buf[--space] = (v and 0xFF).toByte()
    }

    private fun writeIntAt(bufIdx: Int, v: Int) {
      buf[bufIdx] = (v and 0xFF).toByte()
      buf[bufIdx + 1] = ((v ushr 8) and 0xFF).toByte()
      buf[bufIdx + 2] = ((v ushr 16) and 0xFF).toByte()
      buf[bufIdx + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun createString(s: String): Int {
      val utf8 = s.toByteArray(Charsets.UTF_8)
      prep(4, utf8.size + 5)
      putByteRaw(0)
      space -= utf8.size
      utf8.copyInto(buf, space)
      putIntRaw(utf8.size)
      return offset()
    }

    fun createByteVector(data: ByteArray, align: Int = 1): Int {
      prep(align.coerceAtLeast(4), data.size)
      space -= data.size
      data.copyInto(buf, space)
      prep(4, 4)
      putIntRaw(data.size)
      return offset()
    }

    fun createIntVector(values: IntArray): Int {
      prep(4, 4 + values.size * 4)
      for (i in values.indices.reversed()) {
        putIntRaw(values[i])
      }
      putIntRaw(values.size)
      return offset()
    }

    fun createOffsetVector(offsets: IntArray): Int {
      prep(4, 4 + offsets.size * 4)
      for (i in offsets.indices.reversed()) {
        val target = offsets[i]
        if (target == 0) {
          putIntRaw(0)
        } else {
          val rel = offset() - target + 4
          putIntRaw(rel)
        }
      }
      putIntRaw(offsets.size)
      return offset()
    }

    fun startTable(numFields: Int) {
      if (vtable.size < numFields) vtable = IntArray(numFields)
      for (i in 0 until numFields) vtable[i] = 0
      vtableSize = numFields
      objectStart = offset()
    }

    fun addByte(fieldId: Int, value: Byte, default: Byte) {
      if (value != default) {
        prep(1, 1)
        putByteRaw(value)
        vtable[fieldId] = offset()
      }
    }

    fun addInt(fieldId: Int, value: Int, default: Int) {
      if (value != default) {
        prep(4, 4)
        putIntRaw(value)
        vtable[fieldId] = offset()
      }
    }

    fun addFloat(fieldId: Int, value: Float, default: Float) {
      if (value != default) {
        addInt(fieldId, java.lang.Float.floatToRawIntBits(value), java.lang.Float.floatToRawIntBits(default))
      }
    }

    fun addOffset(fieldId: Int, childOffset: Int) {
      if (childOffset != 0) {
        prep(4, 4)
        val rel = offset() - childOffset + 4
        putIntRaw(rel)
        vtable[fieldId] = offset()
      }
    }

    fun endTable(): Int {
      prep(4, 4)
      putIntRaw(0) // vtable soffset placeholder
      val tableOff = offset()
      var activeFields = vtableSize
      while (activeFields > 0 && vtable[activeFields - 1] == 0) activeFields--
      for (i in activeFields - 1 downTo 0) {
        val rel = if (vtable[i] != 0) tableOff - vtable[i] else 0
        putShortRaw(rel.toShort())
      }
      val tableByteSize = tableOff - objectStart
      putShortRaw(tableByteSize.toShort())
      val vtableByteLen = 4 + 2 * activeFields
      putShortRaw(vtableByteLen.toShort())
      val vtableOff = offset()
      writeIntAt(buf.size - tableOff, vtableOff - tableOff)
      return tableOff
    }

    fun finishWithIdentifier(rootTableOffset: Int, ident4: String): ByteArray {
      prep(minAlign.coerceAtLeast(4), 8)
      val idBytes = ident4.toByteArray(Charsets.US_ASCII)
      for (i in 3 downTo 0) putByteRaw(idBytes[i])
      val relRoot = offset() - rootTableOffset + 4
      putIntRaw(relRoot)
      return buf.copyOfRange(space, buf.size)
    }
  }
}
