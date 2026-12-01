package com.autopilot.ptconverter

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Pure-Kotlin safe Pickle protocol 0–5 stack VM.
 * Allows only container types and PyTorch tensor/storage descriptors so malformed
 * or hostile `.pt` checkpoints cannot trigger arbitrary object instantiation or RCE.
 */
object SafePickleVm {

  private const val MAX_STEPS = 750_000
  private const val MAX_STACK = 65_536
  private const val MAX_MEMO = 262_144

  private val ALLOWED_GLOBALS: Set<String> = setOf(
    "collections.OrderedDict",
    "torch._utils._rebuild_tensor_v2",
    "torch._utils._rebuild_tensor",
    "torch._utils._rebuild_parameter",
    "torch.nn.parameter.Parameter",
    "torch.FloatStorage",
    "torch.HalfStorage",
    "torch.BFloat16Storage",
    "torch.DoubleStorage",
    "torch.IntStorage",
    "torch.LongStorage",
    "torch.ShortStorage",
    "torch.CharStorage",
    "torch.ByteStorage",
    "torch.BoolStorage",
    "torch.storage._load_from_bytes",
    "torch.Size",
    "builtins.slice",
    "builtins.set",
    "builtins.frozenset",
    "builtins.bytearray",
    "builtins.bytes",
    "__builtin__.slice",
    "__builtin__.set",
    "__builtin__.frozenset",
    "_codecs.encode",
    "copyreg._reconstructor",
    "functools.partial",
    "torch.nn.modules.conv.Conv2d",
    "torch.nn.modules.batchnorm.BatchNorm2d",
    "torch.nn.modules.activation.SiLU",
    "torch.nn.modules.activation.ReLU",
    "torch.nn.modules.activation.LeakyReLU",
    "torch.nn.modules.pooling.MaxPool2d",
    "torch.nn.modules.upsampling.Upsample",
    "torch.nn.modules.linear.Linear",
    "torch.nn.modules.container.Sequential",
    "torch.nn.modules.container.ModuleList",
    "torch.nn.modules.container.ModuleDict",
    "torch.jit._script.RecursiveScriptModule",
    "torch.jit._script.ScriptModule",
  )

  private val MARK = Any()

  data class GlobalSymbol(val module: String, val name: String) {
    val fullName: String get() = "$module.$name"
  }

  data class TorchStorageRef(
    val key: String,
    val dtype: String,
    val location: String,
    val numElements: Long,
  )

  data class TorchTensorDesc(
    val storage: TorchStorageRef,
    val storageOffset: Int,
    val shape: List<Int>,
    val strides: List<Int>,
    val requiresGrad: Boolean,
  )

  data class GenericObject(
    val className: String,
    val state: MutableMap<String, Any?> = LinkedHashMap(),
    val args: List<Any?> = emptyList(),
  )

  fun load(bytes: ByteArray): Any? {
    var pos = 0
    val len = bytes.size
    val stack = ArrayList<Any?>(256)
    val memo = HashMap<Int, Any?>(1024)
    var nextMemoId = 0
    var steps = 0

    fun readByte(): Int {
      if (pos >= len) error("Unexpected EOF in pickle at $pos")
      return bytes[pos++].toInt() and 0xFF
    }

    fun readShortLe(): Int {
      if (pos + 2 > len) error("Truncated int16 in pickle")
      val v = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
      pos += 2
      return v
    }

    fun readIntLe(): Int {
      if (pos + 4 > len) error("Truncated int32 in pickle")
      val v =
        (bytes[pos].toInt() and 0xFF) or
          ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
          ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
          ((bytes[pos + 3].toInt() and 0xFF) shl 24)
      pos += 4
      return v
    }

    fun readLongLe(): Long {
      if (pos + 8 > len) error("Truncated int64 in pickle")
      var v = 0L
      for (i in 0 until 8) {
        v = v or ((bytes[pos + i].toLong() and 0xFFL) shl (8 * i))
      }
      pos += 8
      return v
    }

    fun readBytes(n: Int): ByteArray {
      if (n < 0 || pos + n > len) error("Invalid byte length $n in pickle at $pos")
      val out = bytes.copyOfRange(pos, pos + n)
      pos += n
      return out
    }

    fun readLine(): String {
      val start = pos
      while (pos < len && bytes[pos] != '\n'.code.toByte()) pos++
      val s = String(bytes, start, pos - start, Charsets.UTF_8).trimEnd('\r')
      if (pos < len) pos++
      return s
    }

    fun push(v: Any?) {
      if (stack.size >= MAX_STACK) error("Pickle stack overflow (> $MAX_STACK)")
      stack.add(v)
    }

    fun pop(): Any? {
      if (stack.isEmpty()) error("Pickle stack underflow at $pos")
      return stack.removeAt(stack.size - 1)
    }

    fun popMark(): List<Any?> {
      for (i in stack.size - 1 downTo 0) {
        if (stack[i] === MARK) {
          val items = ArrayList<Any?>(stack.size - 1 - i)
          for (j in i + 1 until stack.size) items.add(stack[j])
          while (stack.size > i) stack.removeAt(stack.size - 1)
          return items
        }
      }
      error("Pickle MARK not found")
    }

    fun putMemo(idx: Int, value: Any?) {
      if (memo.size >= MAX_MEMO && !memo.containsKey(idx)) error("Pickle memo limit exceeded")
      memo[idx] = value
    }

    while (pos < len) {
      if (++steps > MAX_STEPS) error("Pickle step limit exceeded (> $MAX_STEPS)")
      val op = readByte()
      when (op) {
        0x80 -> readByte() // PROTO
        0x95 -> readLongLe() // FRAME
        0x2E -> return if (stack.isEmpty()) null else stack.last() // STOP (.)
        0x28 -> push(MARK) // MARK (()
        0x30 -> pop() // POP (0)
        0x31 -> popMark() // POP_MARK (1)
        0x32 -> push(stack.last()) // DUP (2)
        0x4E -> push(null) // NONE (N)
        0x88 -> push(true) // NEWTRUE
        0x89 -> push(false) // NEWFALSE
        0x7D -> push(LinkedHashMap<Any?, Any?>()) // EMPTY_DICT (})
        0x5D -> push(ArrayList<Any?>()) // EMPTY_LIST (])
        0x29 -> push(emptyList<Any?>()) // EMPTY_TUPLE ())
        0x85 -> push(listOf(pop())) // TUPLE1
        0x86 -> {
          val b = pop(); val a = pop(); push(listOf(a, b))
        } // TUPLE2
        0x87 -> {
          val c = pop(); val b = pop(); val a = pop(); push(listOf(a, b, c))
        } // TUPLE3
        0x74 -> push(popMark()) // TUPLE (t)
        0x6C -> push(ArrayList(popMark())) // LIST (l)
        0x64 -> { // DICT (d)
          val items = popMark()
          val map = LinkedHashMap<Any?, Any?>(items.size / 2)
          var i = 0
          while (i + 1 < items.size) {
            map[items[i]] = items[i + 1]
            i += 2
          }
          push(map)
        }
        0x61 -> { // APPEND (a)
          val v = pop()
          @Suppress("UNCHECKED_CAST")
          (stack.last() as? MutableList<Any?>)?.add(v)
        }
        0x65 -> { // APPENDS (e)
          val items = popMark()
          @Suppress("UNCHECKED_CAST")
          (stack.last() as? MutableList<Any?>)?.addAll(items)
        }
        0x73 -> { // SETITEM (s)
          val v = pop()
          val k = pop()
          @Suppress("UNCHECKED_CAST")
          (stack.last() as? MutableMap<Any?, Any?>)?.put(k, v)
        }
        0x75 -> { // SETITEMS (u)
          val items = popMark()
          @Suppress("UNCHECKED_CAST")
          val target = stack.last() as? MutableMap<Any?, Any?>
          var i = 0
          while (i + 1 < items.size) {
            target?.put(items[i], items[i + 1])
            i += 2
          }
        }
        0x49 -> { // INT (I)
          val line = readLine()
          when (line) {
            "00" -> push(false)
            "01" -> push(true)
            else -> push(line.toLongOrNull() ?: 0L)
          }
        }
        0x4B -> push(readByte().toLong()) // BININT1 (K)
        0x4D -> push(readShortLe().toLong()) // BININT2 (M)
        0x4A -> push(readIntLe().toLong()) // BININT (J)
        0x4C -> push(readLine().trimEnd('L').toLongOrNull() ?: 0L) // LONG (L)
        0x8A -> { // LONG1
          val n = readByte()
          push(decodeSignedLittleEndianLong(readBytes(n)))
        }
        0x8B -> { // LONG4
          val n = readIntLe().coerceIn(0, 64)
          push(decodeSignedLittleEndianLong(readBytes(n)))
        }
        0x46 -> push(readLine().toDoubleOrNull() ?: 0.0) // FLOAT (F)
        0x47 -> { // BINFLOAT (G)
          val b = readBytes(8)
          push(ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN).double)
        }
        0x53 -> push(readLine().trim('\'', '"')) // STRING (S)
        0x54 -> push(String(readBytes(readIntLe()), Charsets.ISO_8859_1)) // BINSTRING (T)
        0x55 -> push(String(readBytes(readByte()), Charsets.ISO_8859_1)) // SHORT_BINSTRING (U)
        0x56 -> push(readLine()) // UNICODE (V)
        0x58 -> push(String(readBytes(readIntLe()), Charsets.UTF_8)) // BINUNICODE (X)
        0x8C -> push(String(readBytes(readByte()), Charsets.UTF_8)) // SHORT_BINUNICODE
        0x8D -> push(String(readBytes(readLongLe().toInt()), Charsets.UTF_8)) // BINUNICODE8
        0x42 -> push(readBytes(readIntLe())) // BINBYTES (B)
        0x43 -> push(readBytes(readByte())) // SHORT_BINBYTES (C)
        0x8E -> push(readBytes(min(readLongLe(), 16L * 1024 * 1024).toInt())) // BINBYTES8
        0x68 -> push(memo[readByte()]) // BINGET (h)
        0x6A -> push(memo[readIntLe()]) // LONG_BINGET (j)
        0x67 -> push(memo[readLine().toIntOrNull() ?: -1]) // GET (g)
        0x71 -> putMemo(readByte(), stack.lastOrNull()) // BINPUT (q)
        0x72 -> putMemo(readIntLe(), stack.lastOrNull()) // LONG_BINPUT (r)
        0x70 -> putMemo(readLine().toIntOrNull() ?: nextMemoId, stack.lastOrNull()) // PUT (p)
        0x94 -> { // MEMOIZE
          putMemo(nextMemoId++, stack.lastOrNull())
        }
        0x63 -> { // GLOBAL (c)
          val mod = readLine()
          val name = readLine()
          push(resolveAllowedGlobal(mod, name))
        }
        0x93 -> { // STACK_GLOBAL
          val name = pop() as? String ?: error("STACK_GLOBAL invalid name")
          val mod = pop() as? String ?: error("STACK_GLOBAL invalid module")
          push(resolveAllowedGlobal(mod, name))
        }
        0x51 -> { // BINPERSID (Q)
          val pid = pop()
          push(resolvePersistentStorage(pid))
        }
        0x50 -> { // PERSID (P)
          val pid = readLine()
          push(resolvePersistentStorage(pid))
        }
        0x52 -> { // REDUCE (R)
          val args = (pop() as? List<*>) ?: emptyList<Any?>()
          val callable = pop()
          push(applyCallable(callable, args))
        }
        0x81 -> { // NEWOBJ
          val args = (pop() as? List<*>) ?: emptyList<Any?>()
          val cls = pop()
          push(applyCallable(cls, args))
        }
        0x92 -> { // NEWOBJ_EX
          val kwargs = pop()
          val args = (pop() as? List<*>) ?: emptyList<Any?>()
          val cls = pop()
          push(applyCallable(cls, args, kwargs))
        }
        0x62 -> { // BUILD (b)
          val state = pop()
          val obj = stack.lastOrNull()
          applyBuildState(obj, state)
        }
        else -> {
          // Reject unknown opcodes cleanly rather than corrupting stack alignment
          error("Unsupported pickle opcode 0x${op.toString(16)} at offset ${pos - 1}")
        }
      }
    }
    return stack.lastOrNull()
  }

  private fun resolveAllowedGlobal(module: String, name: String): GlobalSymbol {
    val sym = GlobalSymbol(module, name)
    if (sym.fullName in ALLOWED_GLOBALS) return sym
    // Allow benign Ultralytics / torch.nn metadata classes as passive GenericObject descriptors
    if (
      module.startsWith("ultralytics.") ||
        module.startsWith("torch.nn.") ||
        module.startsWith("torch.jit.") ||
        module.startsWith("models.")
    ) {
      return sym
    }
    throw SecurityException(
      "Blocked disallowed Pickle global '${sym.fullName}' in sandboxed .pt reader"
    )
  }

  private fun resolvePersistentStorage(pid: Any?): Any? {
    val tuple = pid as? List<*> ?: return pid
    if (tuple.isEmpty()) return pid
    val tag = tuple.getOrNull(0)?.toString()
    if (tag == "storage") {
      val storageCls = tuple.getOrNull(1)
      val dtype = when (storageCls) {
        is GlobalSymbol -> storageCls.name
        else -> storageCls?.toString() ?: "FloatStorage"
      }
      val key = tuple.getOrNull(2)?.toString() ?: ""
      val location = tuple.getOrNull(3)?.toString() ?: "cpu"
      val numElems = (tuple.getOrNull(4) as? Number)?.toLong() ?: 0L
      return TorchStorageRef(key = key, dtype = dtype, location = location, numElements = numElems)
    }
    return pid
  }

  private fun applyCallable(callable: Any?, args: List<Any?>, kwargs: Any? = null): Any? {
    val sym = callable as? GlobalSymbol ?: return GenericObject(callable.toString(), args = args)
    return when (sym.fullName) {
      "collections.OrderedDict" -> {
        val map = LinkedHashMap<Any?, Any?>()
        val first = args.firstOrNull() as? List<*>
        if (first != null) {
          for (entry in first) {
            val kv = entry as? List<*> ?: continue
            if (kv.size >= 2) map[kv[0]] = kv[1]
          }
        }
        map
      }
      "torch._utils._rebuild_tensor_v2" -> {
        val storage = args.getOrNull(0) as? TorchStorageRef
        val offset = (args.getOrNull(1) as? Number)?.toInt() ?: 0
        val shape = (args.getOrNull(2) as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
        val strides = (args.getOrNull(3) as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
        val requiresGrad = args.getOrNull(4) as? Boolean ?: false
        if (storage != null) {
          TorchTensorDesc(storage, offset, shape, strides, requiresGrad)
        } else {
          GenericObject(sym.fullName, args = args)
        }
      }
      "torch._utils._rebuild_tensor" -> {
        val storage = args.getOrNull(0) as? TorchStorageRef
        val offset = (args.getOrNull(1) as? Number)?.toInt() ?: 0
        val shape = (args.getOrNull(2) as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
        val strides = (args.getOrNull(3) as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
        if (storage != null) {
          TorchTensorDesc(storage, offset, shape, strides, false)
        } else {
          GenericObject(sym.fullName, args = args)
        }
      }
      "torch._utils._rebuild_parameter",
      "torch.nn.parameter.Parameter" -> args.firstOrNull()
      "torch.Size" -> (args.firstOrNull() as? List<*>) ?: args
      "builtins.set", "__builtin__.set" -> LinkedHashSet(args.firstOrNull() as? List<*> ?: args)
      "builtins.frozenset", "__builtin__.frozenset" -> (args.firstOrNull() as? List<*> ?: args).toSet()
      "builtins.slice", "__builtin__.slice" -> args
      else -> GenericObject(sym.fullName, args = args)
    }
  }

  private fun applyBuildState(target: Any?, state: Any?) {
    if (target is MutableMap<*, *> && state is Map<*, *>) {
      @Suppress("UNCHECKED_CAST")
      val dst = target as MutableMap<Any?, Any?>
      for ((k, v) in state) dst[k] = v
      return
    }
    if (target is GenericObject) {
      val merged = LinkedHashMap(target.state)
      when (state) {
        is Map<*, *> -> for ((k, v) in state) merged[k?.toString() ?: ""] = v
        is List<*> -> {
          val dict = state.firstOrNull() as? Map<*, *>
          if (dict != null) for ((k, v) in dict) merged[k?.toString() ?: ""] = v
          val slotDict = state.getOrNull(1) as? Map<*, *>
          if (slotDict != null) for ((k, v) in slotDict) merged[k?.toString() ?: ""] = v
        }
      }
      // Mutating copy not needed if callers walk GenericObject? Wait — replace state in place via reflection?
      // Better: make GenericObject.state mutable map! Let's copy entries into target.state if it's MutableMap.
      if (target.state is MutableMap<String, Any?>) {
        target.state.putAll(merged)
      }
    }
  }

  private fun decodeSignedLittleEndianLong(b: ByteArray): Long {
    if (b.isEmpty()) return 0L
    var res = 0L
    val n = min(b.size, 8)
    for (i in 0 until n) {
      res = res or ((b[i].toLong() and 0xFFL) shl (8 * i))
    }
    if (n < 8 && (b[b.size - 1].toInt() and 0x80) != 0) {
      for (i in n until 8) res = res or (0xFFL shl (8 * i))
    }
    return res
  }
}
