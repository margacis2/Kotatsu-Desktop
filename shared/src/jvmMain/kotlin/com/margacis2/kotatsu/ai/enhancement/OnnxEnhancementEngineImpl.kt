package com.margacis2.kotatsu.ai.enhancement

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Loaded inside IsolatedOrtClassLoader so `ai.onnxruntime.*` binds directly to the
 * on-demand ONNX Runtime JAR. Supports FLOAT and FLOAT16 super-resolution/denoise ONNX graphs.
 */
class OnnxEnhancementEngineImpl : EnhancementEngine {

    private var cachedPath: String? = null
    private var cachedThreads: Int = -1
    private var cachedDirectMl: Boolean = false
    private var session: OrtSession? = null
    private var providerUsed: String = "CPUExecutionProvider"

    private fun buildOptions(cpuThreads: Int, gpuBackend: String?): Pair<OrtSession.SessionOptions, String> {
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(cpuThreads.coerceIn(1, 8))
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            runCatching { setCPUArenaAllocator(false) }
        }
        var prov = "CPUExecutionProvider"
        if (gpuBackend == "CUDA") {
            val ok = runCatching {
                val m = OrtSession.SessionOptions::class.java.getDeclaredMethod("addExecutionProvider", String::class.java, Map::class.java)
                m.isAccessible = true
                m.invoke(opts, "CUDA", mapOf("device_id" to "0"))
            }.isSuccess || runCatching { opts.javaClass.getMethod("addCUDA", Int::class.javaPrimitiveType).invoke(opts, 0) }.isSuccess
            if (ok) {
                runCatching { opts.setMemoryPatternOptimization(false) }
                prov = "CUDAExecutionProvider"
            }
        } else if (gpuBackend == "DML") {
            val viaEp = runCatching {
                val m = OrtSession.SessionOptions::class.java.getDeclaredMethod(
                    "addExecutionProvider",
                    String::class.java,
                    Map::class.java
                )
                m.isAccessible = true
                m.invoke(opts, "DML", mapOf("device_id" to "0"))
            }
            val ok = if (viaEp.isSuccess) true else runCatching {
                val m = opts.javaClass.getMethod("addDirectML", Int::class.javaPrimitiveType)
                m.invoke(opts, 0)
            }.isSuccess
            if (ok) {
                runCatching { opts.setMemoryPatternOptimization(false) }
                prov = "DirectMLExecutionProvider"
            }
        }
        return opts to prov
    }

    @Synchronized
    private fun getOrCreateSession(modelFile: File, cpuThreads: Int, preferDirectMl: Boolean): OrtSession {
        val path = modelFile.absolutePath
        val existing = session
        if (existing != null && cachedPath == path && cachedThreads == cpuThreads && cachedDirectMl == preferDirectMl) {
            return existing
        }
        runCatching { existing?.close() }
        session = null

        val env = OrtEnvironment.getEnvironment()
        val avail = runCatching { OrtEnvironment.getAvailableProviders().map { it.name } }.getOrDefault(emptyList())
        val chain = buildList<String?> {
            if (preferDirectMl) {
                if (avail.any { it.contains("CUDA", true) }) add("CUDA")
                add("DML")
            }
            add(null)
        }
        var created: OrtSession? = null
        var finalProv = "CPUExecutionProvider"
        var lastErr: Throwable? = null
        for (backend in chain) {
            val (opts, prov) = buildOptions(cpuThreads, backend)
            try {
                created = env.createSession(path, opts)
                finalProv = prov
                break
            } catch (t: Throwable) {
                lastErr = t
            } finally {
                runCatching { opts.close() }
            }
        }
        val ready = created ?: throw (lastErr ?: IllegalStateException("Failed to initialize enhancement model"))

        providerUsed = finalProv
        session = ready
        cachedPath = path
        cachedThreads = cpuThreads
        cachedDirectMl = preferDirectMl
        return ready
    }

    override fun inspectModelSummary(modelFile: File): String {
        val env = OrtEnvironment.getEnvironment()
        val s = getOrCreateSession(modelFile, 2, false)
        val ins = s.inputInfo.entries.joinToString(", ") { (k, v) ->
            val ti = v.info as? TensorInfo
            "$k:${ti?.shape?.toList()}:${ti?.type}"
        }
        val outs = s.outputInfo.entries.joinToString(", ") { (k, v) ->
            val ti = v.info as? TensorInfo
            "$k:${ti?.shape?.toList()}:${ti?.type}"
        }
        return "ORT=${env.version} | Inputs=[$ins] | Outputs=[$outs]"
    }

    override fun runTileInference(
        modelFile: File,
        inputRgbNchw: FloatArray,
        tileWidth: Int,
        tileHeight: Int,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray> {
        val env = OrtEnvironment.getEnvironment()
        val ortSession = getOrCreateSession(modelFile, cpuThreads, preferDirectMl)
        val inputName = ortSession.inputNames.first()
        val shape = longArrayOf(1L, 3L, tileHeight.toLong(), tileWidth.toLong())
        val info = ortSession.inputInfo[inputName]?.info as? TensorInfo

        val inputTensor = if (info?.type == OnnxJavaType.FLOAT16) {
            val bb = ByteBuffer.allocateDirect(inputRgbNchw.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sb = bb.asShortBuffer()
            for (v in inputRgbNchw) sb.put(floatToFloat16(v))
            sb.rewind()
            OnnxTensor.createTensor(env, sb, shape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputRgbNchw), shape)
        }

        try {
            ortSession.run(mapOf(inputName to inputTensor)).use { res ->
                val outTensor = res.get(0) as OnnxTensor
                val outShape = outTensor.info.shape
                val outData = extractFloatArray(outTensor)
                return outData to outShape
            }
        } finally {
            runCatching { inputTensor.close() }
        }
    }

    override fun activeExecutionProvider(): String = providerUsed

    @Synchronized
    override fun closeSession() {
        runCatching { session?.close() }
        session = null
        cachedPath = null
    }

    private fun extractFloatArray(tensor: OnnxTensor): FloatArray {
        val num = tensor.info.numElements.toInt().coerceAtLeast(1)
        return when (tensor.info.type) {
            OnnxJavaType.FLOAT16 -> {
                val sb: ShortBuffer = tensor.shortBuffer
                val arr = FloatArray(sb.remaining())
                var i = 0
                while (sb.hasRemaining()) {
                    arr[i++] = float16ToFloat(sb.get())
                }
                arr
            }
            else -> {
                val fb = tensor.floatBuffer
                val arr = FloatArray(fb.remaining().coerceAtLeast(num))
                fb.get(arr, 0, arr.size)
                arr
            }
        }
    }

    private fun floatToFloat16(value: Float): Short {
        val bits = java.lang.Float.floatToIntBits(value)
        val sign = (bits ushr 16) and 0x8000
        var valBits = (bits and 0x7FFFFFFF) + 0x1000
        if (valBits >= 0x47800000) {
            return if ((bits and 0x7FFFFFFF) >= 0x47800000) {
                (sign or 0x7C00 or if ((bits and 0x007FFFFF) != 0) 0x0200 else 0).toShort()
            } else {
                (sign or 0x7BFF).toShort()
            }
        }
        if (valBits >= 0x38800000) {
            return (sign or ((valBits - 0x38000000) ushr 13)).toShort()
        }
        if (valBits < 0x33000000) return sign.toShort()
        val exp = (bits and 0x7F800000) ushr 23
        val mant = (bits and 0x007FFFFF) or 0x00800000
        val shift = 113 - exp
        val rounded = (mant ushr shift) + ((mant ushr (shift - 1)) and 1)
        return (sign or rounded).toShort()
    }

    private fun float16ToFloat(h: Short): Float {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits and 0x8000) shl 16
        val exp = (bits and 0x7C00) ushr 10
        val mant = bits and 0x03FF
        return when (exp) {
            0 -> {
                if (mant == 0) java.lang.Float.intBitsToFloat(sign)
                else {
                    var e = -14
                    var m = mant
                    while ((m and 0x0400) == 0) {
                        m = m shl 1
                        e--
                    }
                    m = m and 0x03FF
                    java.lang.Float.intBitsToFloat(sign or ((e + 127) shl 23) or (m shl 13))
                }
            }
            31 -> java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
            else -> java.lang.Float.intBitsToFloat(sign or ((exp + 112) shl 23) or (mant shl 13))
        }
    }
}
