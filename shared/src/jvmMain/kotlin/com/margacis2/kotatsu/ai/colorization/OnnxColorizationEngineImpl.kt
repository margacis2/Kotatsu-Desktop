package com.margacis2.kotatsu.ai.colorization

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.ShortBuffer
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.max

/**
 * Loaded inside IsolatedOrtClassLoader so ai.onnxruntime.* resolves against the on-demand ONNX Runtime JAR.
 * Automatically handles both FLOAT (FP32) and FLOAT16 (IEEE 754 half-precision) input/output tensors.
 */
class OnnxColorizationEngineImpl : ColorizationEngine {

    private var cachedModelPath: String? = null
    private var cachedThreads: Int = -1
    private var cachedDirectMl: Boolean = false
    private var session: OrtSession? = null
    private var providerUsed: String = "CPUExecutionProvider"
    @Volatile private var lastInitNs: Long = 0L
    @Volatile private var lastInferNs: Long = 0L

    private var cachedRefDir: String? = null
    private var cachedRefThreads: Int = -1
    private var cachedRefDirectMl: Boolean = false
    private var refEncoderSession: OrtSession? = null
    private var refColorizerSession: OrtSession? = null
    private var cachedRefKey: String? = null
    private var cachedRefTokens: FloatArray? = null
    private var cachedRefTokensShape: LongArray? = null
    private var cachedRefBrake: FloatArray? = null
    private var cachedRefBrakeShape: LongArray? = null

    private var cachedSamEncoderPath: String? = null
    private var cachedSamGeneratorPath: String? = null
    private var cachedSamThreads: Int = -1
    private var cachedSamDirectMl: Boolean = false
    private var samEncoderSession: OrtSession? = null
    private var samGeneratorSession: OrtSession? = null

    private data class SanaSessionBundle(
        val dirPath: String,
        val threads: Int,
        val encode: OrtSession,
        val head: OrtSession,
        val blocks: OrtSession,
        val out: OrtSession,
        val decode: OrtSession
    ) {
        fun close() {
            runCatching { encode.close() }
            runCatching { head.close() }
            runCatching { blocks.close() }
            runCatching { out.close() }
            runCatching { decode.close() }
        }
    }

    private var sanaBundle: SanaSessionBundle? = null

    private enum class DesktopBackendChoice { CUDA, DIRECTML, CPU }

    private fun buildSessionOptionsFor(
        cpuThreads: Int,
        backend: DesktopBackendChoice,
        disableMemArena: Boolean = false
    ): Pair<OrtSession.SessionOptions, String> {
        val cappedThreads = cpuThreads.coerceIn(1, 8)
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(cappedThreads)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Disable unbounded native arena pre-allocation to prevent multi-GB RAM spikes when
            // translation + colorization sessions coexist.
            runCatching { setCPUArenaAllocator(false) }
            if (disableMemArena) {
                runCatching { setMemoryPatternOptimization(false) }
            }
        }
        var usedProvider = "CPUExecutionProvider"
        when (backend) {
            DesktopBackendChoice.CUDA -> {
                if (tryEnableCuda(opts)) {
                    runCatching { opts.setMemoryPatternOptimization(false) }
                    usedProvider = "CUDAExecutionProvider"
                }
            }
            DesktopBackendChoice.DIRECTML -> {
                if (tryEnableDirectMl(opts)) {
                    runCatching { opts.setMemoryPatternOptimization(false) }
                    usedProvider = "DirectMLExecutionProvider"
                }
            }
            DesktopBackendChoice.CPU -> Unit
        }
        return opts to usedProvider
    }

    private fun tryEnableCuda(opts: OrtSession.SessionOptions): Boolean {
        val available = runCatching { OrtEnvironment.getAvailableProviders().map { it.name } }.getOrDefault(emptyList())
        if (available.none { it.contains("CUDA", ignoreCase = true) }) return false
        val viaEp = runCatching {
            val m = OrtSession.SessionOptions::class.java.getDeclaredMethod(
                "addExecutionProvider",
                String::class.java,
                Map::class.java
            )
            m.isAccessible = true
            m.invoke(opts, "CUDA", mapOf("device_id" to "0"))
        }
        if (viaEp.isSuccess) return true
        return runCatching {
            val method = opts.javaClass.getMethod("addCUDA", Int::class.javaPrimitiveType)
            method.invoke(opts, 0)
        }.isSuccess
    }

    private fun tryEnableDirectMl(opts: OrtSession.SessionOptions): Boolean {
        val available = runCatching { OrtEnvironment.getAvailableProviders().map { it.name } }.getOrDefault(emptyList())
        if (available.none { it.contains("DML", true) || it.contains("DIRECT_ML", true) || it.contains("DIRECTML", true) }) {
            // Also allow direct reflection attempt on DML-bundled JARs when OS is Windows
            if (!System.getProperty("os.name").orEmpty().contains("win", true)) return false
        }
        val viaEp = runCatching {
            val m = OrtSession.SessionOptions::class.java.getDeclaredMethod(
                "addExecutionProvider",
                String::class.java,
                Map::class.java
            )
            m.isAccessible = true
            m.invoke(opts, "DML", mapOf("device_id" to "0"))
        }
        if (viaEp.isSuccess) return true
        return runCatching {
            val method = opts.javaClass.getMethod("addDirectML", Int::class.javaPrimitiveType)
            method.invoke(opts, 0)
        }.isSuccess
    }

    private fun createSessionWithCpuFallback(
        path: String,
        cpuThreads: Int,
        preferDirectMl: Boolean,
        disableMemArena: Boolean = false
    ): Pair<OrtSession, String> {
        val chain = buildList {
            if (preferDirectMl) {
                val available = runCatching { OrtEnvironment.getAvailableProviders().map { it.name } }.getOrDefault(emptyList())
                if (available.any { it.contains("CUDA", true) } &&
                    !com.margacis2.kotatsu.companion.core.BackendFailureTracker.isMarkedUnsafe(
                        path,
                        com.margacis2.kotatsu.companion.core.AiBackendType.CUDA
                    )
                ) {
                    add(DesktopBackendChoice.CUDA)
                }
                if (!com.margacis2.kotatsu.companion.core.BackendFailureTracker.isMarkedUnsafe(
                        path,
                        com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
                    )
                ) {
                    add(DesktopBackendChoice.DIRECTML)
                }
            }
            add(DesktopBackendChoice.CPU)
        }
        var lastErr: Throwable? = null
        for (choice in chain) {
            val (opts, usedProvider) = buildSessionOptionsFor(cpuThreads, choice, disableMemArena)
            try {
                val sess = envCreateSession(path, opts)
                return sess to usedProvider
            } catch (e: Throwable) {
                lastErr = e
                when (choice) {
                    DesktopBackendChoice.CUDA -> com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                        path,
                        com.margacis2.kotatsu.companion.core.AiBackendType.CUDA
                    )
                    DesktopBackendChoice.DIRECTML -> com.margacis2.kotatsu.companion.core.BackendFailureTracker.recordFailure(
                        path,
                        com.margacis2.kotatsu.companion.core.AiBackendType.DIRECTML
                    )
                    DesktopBackendChoice.CPU -> Unit
                }
            } finally {
                runCatching { opts.close() }
            }
        }
        throw (lastErr ?: IllegalStateException("Failed to create ONNX colorization session"))
    }

    private fun envCreateSession(path: String, opts: OrtSession.SessionOptions): OrtSession =
        OrtEnvironment.getEnvironment().createSession(path, opts)

    @Synchronized
    private fun getOrCreateSession(modelFile: File, cpuThreads: Int, preferDirectMl: Boolean): OrtSession {
        val path = modelFile.absolutePath
        val existing = session
        if (existing != null && cachedModelPath == path && cachedThreads == cpuThreads && cachedDirectMl == preferDirectMl) {
            return existing
        }
        runCatching { existing?.close() }
        session = null
        runCatching { sanaBundle?.close() }
        sanaBundle = null

        val t0 = System.nanoTime()
        val (created, usedProv) = createSessionWithCpuFallback(path, cpuThreads, preferDirectMl)
        lastInitNs += (System.nanoTime() - t0)
        providerUsed = usedProv
        session = created
        cachedModelPath = path
        cachedThreads = cpuThreads
        cachedDirectMl = preferDirectMl
        return created
    }

    @Synchronized
    private fun getOrCreateRefSessions(
        modelDir: File,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<OrtSession, OrtSession> {
        val dirPath = modelDir.absolutePath
        val enc = refEncoderSession
        val col = refColorizerSession
        if (enc != null && col != null && cachedRefDir == dirPath && cachedRefThreads == cpuThreads && cachedRefDirectMl == preferDirectMl) {
            return enc to col
        }
        runCatching { enc?.close() }
        runCatching { col?.close() }
        refEncoderSession = null
        refColorizerSession = null
        cachedRefKey = null

        val encFile = File(modelDir, "ref-encoder-fp16.onnx")
        val colFile = File(modelDir, "colorizer-ref-fp16.onnx")
        require(encFile.exists() && colFile.exists()) { "Missing ColorUNet reference ONNX files in $dirPath" }

        val (createdEnc, _) = createSessionWithCpuFallback(encFile.absolutePath, cpuThreads, preferDirectMl)
        val (createdCol, colProv) = createSessionWithCpuFallback(colFile.absolutePath, cpuThreads, preferDirectMl)
        providerUsed = colProv
        refEncoderSession = createdEnc
        refColorizerSession = createdCol
        cachedRefDir = dirPath
        cachedRefThreads = cpuThreads
        cachedRefDirectMl = preferDirectMl
        return createdEnc to createdCol
    }

    @Synchronized
    private fun getOrCreateSanaSessions(modelDir: File, cpuThreads: Int): SanaSessionBundle {
        val dirPath = modelDir.absolutePath
        val existing = sanaBundle
        if (existing != null && existing.dirPath == dirPath && existing.threads == cpuThreads) {
            return existing
        }
        runCatching { existing?.close() }
        sanaBundle = null
        runCatching { session?.close() }
        session = null
        cachedModelPath = null

        fun loadPart(name: String): OrtSession {
            val f = File(modelDir, name)
            require(f.exists()) { "Missing Sana ONNX component: ${f.name}" }
            val (s, _) = createSessionWithCpuFallback(
                path = f.absolutePath,
                cpuThreads = cpuThreads,
                preferDirectMl = false,
                disableMemArena = true
            )
            return s
        }

        val bundle = SanaSessionBundle(
            dirPath = dirPath,
            threads = cpuThreads,
            encode = loadPart("encode.onnx"),
            head = loadPart("head.onnx"),
            blocks = loadPart("blocks.onnx"),
            out = loadPart("out.onnx"),
            decode = loadPart("decode.onnx")
        )
        providerUsed = "CPUExecutionProvider (TeaCache INT8)"
        sanaBundle = bundle
        return bundle
    }

    override fun inspectModelSummary(modelFile: File): String {
        val env = OrtEnvironment.getEnvironment()
        val s = getOrCreateSession(modelFile, 2, false)
        val inputs = s.inputInfo.entries.joinToString(", ") { (k, v) ->
            val ti = v.info as? TensorInfo
            "$k:${ti?.shape?.toList()}:${ti?.type}"
        }
        val outputs = s.outputInfo.entries.joinToString(", ") { (k, v) ->
            val ti = v.info as? TensorInfo
            "$k:${ti?.shape?.toList()}:${ti?.type}"
        }
        return "ORT=${env.version} | Inputs=[$inputs] | Outputs=[$outputs]"
    }

    override fun runInference(
        modelFile: File,
        inputName: String,
        outputName: String,
        inputBuffer: FloatArray,
        inputShape: LongArray,
        smallBuffer: FloatArray?,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray> {
        lastInitNs = 0L
        lastInferNs = 0L
        val env = OrtEnvironment.getEnvironment()
        val ortSession = getOrCreateSession(modelFile, cpuThreads, preferDirectMl)
        val resolvedInputName = if (ortSession.inputNames.contains(inputName)) {
            inputName
        } else {
            ortSession.inputNames.first()
        }

        val createdTensors = mutableListOf<OnnxTensor>()
        try {
            val inputsMap = linkedMapOf<String, OnnxTensor>()
            inputsMap[resolvedInputName] = createTypedFloatTensor(
                env, ortSession, resolvedInputName, inputBuffer, inputShape, createdTensors
            )

            if (smallBuffer != null && ortSession.inputNames.contains("small")) {
                inputsMap["small"] = createTypedFloatTensor(
                    env, ortSession, "small", smallBuffer, longArrayOf(1L, 1L, 256L, 256L), createdTensors
                )
            }

            if (ortSession.inputNames.contains("sam_level0") && inputShape.size >= 4) {
                val h = inputShape[2].toInt().coerceAtLeast(32)
                val w = inputShape[3].toInt().coerceAtLeast(32)
                val sam0Shape = longArrayOf(1L, 256L, (h / 16).toLong().coerceAtLeast(1L), (w / 16).toLong().coerceAtLeast(1L))
                val sam0Size = (256 * sam0Shape[2] * sam0Shape[3]).toInt()
                inputsMap["sam_level0"] = createTypedFloatTensor(
                    env, ortSession, "sam_level0", FloatArray(sam0Size), sam0Shape, createdTensors
                )
            }

            if (ortSession.inputNames.contains("sam_level1") && inputShape.size >= 4) {
                val h = inputShape[2].toInt().coerceAtLeast(32)
                val w = inputShape[3].toInt().coerceAtLeast(32)
                val sam1Shape = longArrayOf(1L, 256L, (h / 32).toLong().coerceAtLeast(1L), (w / 32).toLong().coerceAtLeast(1L))
                val sam1Size = (256 * sam1Shape[2] * sam1Shape[3]).toInt()
                inputsMap["sam_level1"] = createTypedFloatTensor(
                    env, ortSession, "sam_level1", FloatArray(sam1Size), sam1Shape, createdTensors
                )
            }

            if (ortSession.inputNames.contains("wd14_embedding")) {
                inputsMap["wd14_embedding"] = createTypedFloatTensor(
                    env, ortSession, "wd14_embedding", FloatArray(1024), longArrayOf(1L, 1024L), createdTensors
                )
            }

            val infT0 = System.nanoTime()
            ortSession.run(inputsMap).use { result ->
                lastInferNs += (System.nanoTime() - infT0)
                val outValue = if (ortSession.outputNames.contains(outputName)) {
                    result.get(outputName).get()
                } else {
                    result.get(0)
                }
                val outTensor = outValue as OnnxTensor
                val outShape = outTensor.info.shape
                val outFloats = extractFloatArray(outTensor)
                return outFloats to outShape
            }
        } finally {
            createdTensors.forEach { runCatching { it.close() } }
        }
    }

    private fun createTypedFloatTensor(
        env: OrtEnvironment,
        session: OrtSession,
        name: String,
        data: FloatArray,
        shape: LongArray,
        tracker: MutableList<OnnxTensor>
    ): OnnxTensor {
        val info = session.inputInfo[name]?.info as? TensorInfo
        val tensor = if (info?.type == OnnxJavaType.FLOAT16) {
            val bb = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sb = bb.asShortBuffer()
            for (v in data) sb.put(floatToFloat16(v))
            sb.rewind()
            OnnxTensor.createTensor(env, sb, shape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        }
        tracker.add(tensor)
        return tensor
    }

    private fun extractFloatArray(tensor: OnnxTensor): FloatArray {
        return if (tensor.info.type == OnnxJavaType.FLOAT16) {
            val sb: ShortBuffer = tensor.shortBuffer
            val out = FloatArray(sb.remaining())
            var idx = 0
            while (sb.hasRemaining()) {
                out[idx++] = float16ToFloat(sb.get())
            }
            out
        } else {
            val fb = tensor.floatBuffer
            val out = FloatArray(fb.remaining())
            fb.get(out)
            out
        }
    }

    private fun floatToFloat16(value: Float): Short {
        val bits = java.lang.Float.floatToIntBits(value)
        val sign = (bits ushr 16) and 0x8000
        var valBits = (bits and 0x7FFFFFFF) + 0x1000
        if (valBits >= 0x47800000) {
            if ((bits and 0x7FFFFFFF) >= 0x47800000) {
                return if (valBits < 0x7F800000) (sign or 0x7C00).toShort()
                else (sign or 0x7C00 or ((bits and 0x007FFFFF) ushr 13)).toShort()
            }
            return (sign or 0x7BFF).toShort()
        }
        if (valBits >= 0x38800000) {
            return (sign or ((valBits - 0x38000000) ushr 13)).toShort()
        }
        if (valBits < 0x33000000) return sign.toShort()
        valBits = (bits and 0x7FFFFFFF) ushr 23
        return (sign or (((bits and 0x7FFFFF) or 0x800000) + (0x800000 ushr (valBits - 102)) ushr (126 - valBits))).toShort()
    }

    private fun float16ToFloat(h: Short): Float {
        val hBits = h.toInt() and 0xFFFF
        val sign = (hBits and 0x8000) shl 16
        val exp = (hBits ushr 10) and 0x1F
        val mant = hBits and 0x03FF
        val fBits = when (exp) {
            0 -> if (mant == 0) sign else {
                var m = mant
                var e = -1
                do {
                    e++
                    m = m shl 1
                } while ((m and 0x0400) == 0)
                sign or ((127 - 15 - e) shl 23) or ((m and 0x03FF) shl 13)
            }
            31 -> sign or 0x7F800000 or (mant shl 13)
            else -> sign or ((exp + 112) shl 23) or (mant shl 13)
        }
        return java.lang.Float.intBitsToFloat(fBits)
    }

    override fun runColorUNetReferenceInference(
        modelDir: File,
        grayBuffer: FloatArray,
        grayShape: LongArray,
        smallBuffer: FloatArray,
        refRgbTensor: FloatArray?,
        refKey: String,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray> {
        val env = OrtEnvironment.getEnvironment()
        val (encSession, colSession) = getOrCreateRefSessions(modelDir, cpuThreads, preferDirectMl)

        val (tokensData, tokensShape, brakeData, brakeShape) = if (refRgbTensor != null) {
            if (cachedRefKey == refKey && cachedRefTokens != null && cachedRefTokensShape != null && cachedRefBrake != null && cachedRefBrakeShape != null) {
                QuadTensor(cachedRefTokens!!, cachedRefTokensShape!!, cachedRefBrake!!, cachedRefBrakeShape!!)
            } else {
                val encTensors = mutableListOf<OnnxTensor>()
                try {
                    val refInputName = if (encSession.inputNames.contains("ref")) "ref" else encSession.inputNames.first()
                    val encInputs = mapOf(
                        refInputName to createTypedFloatTensor(
                            env, encSession, refInputName, refRgbTensor, longArrayOf(1L, 3L, 256L, 256L), encTensors
                        )
                    )
                    encSession.run(encInputs).use { res ->
                        val tokTensor = extractNamedOrIndexTensor(res, encSession, "tokens", 0)
                        val brkTensor = extractNamedOrIndexTensor(res, encSession, "brake", 1)
                        val tokArr = extractFloatArray(tokTensor)
                        val tokShape = tokTensor.info.shape
                        val brkArr = extractFloatArray(brkTensor)
                        val brkShape = brkTensor.info.shape
                        cachedRefKey = refKey
                        cachedRefTokens = tokArr
                        cachedRefTokensShape = tokShape
                        cachedRefBrake = brkArr
                        cachedRefBrakeShape = brkShape
                        QuadTensor(tokArr, tokShape, brkArr, brkShape)
                    }
                } finally {
                    encTensors.forEach { runCatching { it.close() } }
                }
            }
        } else {
            val nullFile = File(modelDir, "null-tokens.bin")
            val tokArr = if (nullFile.exists() && nullFile.length() >= 16384L * 4L) {
                val bytes = nullFile.readBytes()
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(16384) { bb.float }
            } else {
                FloatArray(64 * 256)
            }
            QuadTensor(tokArr, longArrayOf(1L, 64L, 256L), floatArrayOf(1.0f), longArrayOf(1L))
        }

        val colTensors = mutableListOf<OnnxTensor>()
        try {
            val inputs = linkedMapOf<String, OnnxTensor>()
            inputs["gray"] = createTypedFloatTensor(env, colSession, "gray", grayBuffer, grayShape, colTensors)
            inputs["small"] = createTypedFloatTensor(
                env, colSession, "small", smallBuffer, longArrayOf(1L, 1L, 256L, 256L), colTensors
            )
            inputs["tokens"] = createTypedFloatTensor(env, colSession, "tokens", tokensData, tokensShape, colTensors)
            inputs["brake"] = createTypedFloatTensor(env, colSession, "brake", brakeData, brakeShape, colTensors)

            colSession.run(inputs).use { res ->
                val outTensor = extractNamedOrIndexTensor(res, colSession, "rgb", 0)
                return extractFloatArray(outTensor) to outTensor.info.shape
            }
        } finally {
            colTensors.forEach { runCatching { it.close() } }
        }
    }

    override fun runSanaDiffusionInference(
        modelDir: File,
        bwTensor: FloatArray,
        bwShape: LongArray,
        condTagIds: LongArray,
        seed: Long,
        steps: Int,
        cfgScale: Float,
        stepCacheThreshold: Float,
        cpuThreads: Int,
        preferDirectMl: Boolean,
        isCancelled: () -> Boolean
    ): Pair<FloatArray, LongArray> {
        val env = OrtEnvironment.getEnvironment()
        val bundle = getOrCreateSanaSessions(modelDir, cpuThreads)

        // 1. Encode BW page once
        var zBw: FloatArray
        var zBwShape: LongArray
        var feat: FloatArray
        var featShape: LongArray
        val encTrack = mutableListOf<OnnxTensor>()
        try {
            val encIn = mapOf(
                "bw" to createTypedFloatTensor(env, bundle.encode, "bw", bwTensor, bwShape, encTrack)
            )
            bundle.encode.run(encIn).use { res ->
                val t0 = extractNamedOrIndexTensor(res, bundle.encode, "z_bw", 0)
                val t1 = extractNamedOrIndexTensor(res, bundle.encode, "feat", 1)
                zBw = extractFloatArray(t0)
                zBwShape = t0.info.shape
                feat = extractFloatArray(t1)
                featShape = t1.info.shape
            }
        } finally {
            encTrack.forEach { runCatching { it.close() } }
        }

        val zBw2 = concatBatch2(zBw)
        val zBw2Shape = zBwShape.clone().also { it[0] = it[0] * 2L }
        val feat2 = concatBatch2(feat)
        val feat2Shape = featShape.clone().also { it[0] = it[0] * 2L }
        val tagIds2 = LongArray(10) { idx -> if (idx < 5) condTagIds.getOrElse(idx) { 0L } else 0L }

        val hLat = (bwShape[2] / 32L).toInt().coerceAtLeast(1)
        val wLat = (bwShape[3] / 32L).toInt().coerceAtLeast(1)
        val zShape = longArrayOf(1L, 32L, hLat.toLong(), wLat.toLong())
        val rng = java.util.Random(seed)
        val z = FloatArray(32 * hLat * wLat) { rng.nextGaussian().toFloat() }
        val s = computeSanaSigmas(steps.coerceIn(4, 30), 3.0f)

        var lastR0: FloatArray? = null
        var tail: FloatArray? = null
        var inARow = 0

        for (i in 0 until steps.coerceIn(4, 30)) {
            if (isCancelled()) throw CancellationException("Sana inference cancelled")
            val stepT = floatArrayOf(s[i] * 1000f, s[i] * 1000f)
            val z2 = concatBatch2(z)
            val z2Shape = zShape.clone().also { it[0] = 2L }

            var h0: FloatArray; var h0Shape: LongArray
            var r0: FloatArray
            var encOut: FloatArray; var encShape: LongArray
            var temb: FloatArray; var tembShape: LongArray
            var embT: FloatArray; var embTShape: LongArray

            val headTrack = mutableListOf<OnnxTensor>()
            try {
                val tagTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(tagIds2), longArrayOf(2L, 5L)).also { headTrack.add(it) }
                val headIn = linkedMapOf(
                    "z_t" to createTypedFloatTensor(env, bundle.head, "z_t", z2, z2Shape, headTrack),
                    "z_bw" to createTypedFloatTensor(env, bundle.head, "z_bw", zBw2, zBw2Shape, headTrack),
                    "feat" to createTypedFloatTensor(env, bundle.head, "feat", feat2, feat2Shape, headTrack),
                    "t" to createTypedFloatTensor(env, bundle.head, "t", stepT, longArrayOf(2L), headTrack),
                    "tag_ids" to tagTensor
                )
                bundle.head.run(headIn).use { res ->
                    val th0 = extractNamedOrIndexTensor(res, bundle.head, "h0", 0)
                    val tr0 = extractNamedOrIndexTensor(res, bundle.head, "r0", 1)
                    val tenc = extractNamedOrIndexTensor(res, bundle.head, "enc", 2)
                    val ttemb = extractNamedOrIndexTensor(res, bundle.head, "temb", 3)
                    val tembT = extractNamedOrIndexTensor(res, bundle.head, "emb_t", 4)
                    h0 = extractFloatArray(th0); h0Shape = th0.info.shape
                    r0 = extractFloatArray(tr0)
                    encOut = extractFloatArray(tenc); encShape = tenc.info.shape
                    temb = extractFloatArray(ttemb); tembShape = ttemb.info.shape
                    embT = extractFloatArray(tembT); embTShape = tembT.info.shape
                }
            } finally {
                headTrack.forEach { runCatching { it.close() } }
            }

            val prevR0 = lastR0
            val prevTail = tail
            val canSkipBlocks = stepCacheThreshold > 0f && prevTail != null && prevR0 != null && inARow < 2 &&
                (meanAbsDiff(r0, prevR0) / max(meanAbs(prevR0), 1e-8f)) < stepCacheThreshold

            val hn: FloatArray
            val hnShape: LongArray
            if (canSkipBlocks && prevTail != null) {
                hn = FloatArray(h0.size) { k -> h0[k] + prevTail[k] }
                hnShape = h0Shape
                inARow++
            } else {
                val blkTrack = mutableListOf<OnnxTensor>()
                try {
                    val blkIn = linkedMapOf(
                        "h0" to createTypedFloatTensor(env, bundle.blocks, "h0", h0, h0Shape, blkTrack),
                        "feat" to createTypedFloatTensor(env, bundle.blocks, "feat", feat2, feat2Shape, blkTrack),
                        "enc" to createTypedFloatTensor(env, bundle.blocks, "enc", encOut, encShape, blkTrack),
                        "temb" to createTypedFloatTensor(env, bundle.blocks, "temb", temb, tembShape, blkTrack)
                    )
                    bundle.blocks.run(blkIn).use { res ->
                        val thn = extractNamedOrIndexTensor(res, bundle.blocks, "hn", 0)
                        hn = extractFloatArray(thn)
                        hnShape = thn.info.shape
                    }
                } finally {
                    blkTrack.forEach { runCatching { it.close() } }
                }
                lastR0 = r0
                tail = FloatArray(hn.size) { k -> hn[k] - h0[k] }
                inARow = 0
            }

            val v: FloatArray
            val outTrack = mutableListOf<OnnxTensor>()
            try {
                val outIn = linkedMapOf(
                    "hn" to createTypedFloatTensor(env, bundle.out, "hn", hn, hnShape, outTrack),
                    "emb_t" to createTypedFloatTensor(env, bundle.out, "emb_t", embT, embTShape, outTrack),
                    "feat" to createTypedFloatTensor(env, bundle.out, "feat", feat2, feat2Shape, outTrack)
                )
                bundle.out.run(outIn).use { res ->
                    v = extractFloatArray(extractNamedOrIndexTensor(res, bundle.out, "v", 0))
                }
            } finally {
                outTrack.forEach { runCatching { it.close() } }
            }

            val dt = s[i + 1] - s[i]
            val half = z.size
            for (k in 0 until half) {
                val vc = v[k]
                val vu = v[half + k]
                z[k] += dt * (vu + cfgScale * (vc - vu))
            }
        }

        if (isCancelled()) throw CancellationException("Sana inference cancelled")

        val decTrack = mutableListOf<OnnxTensor>()
        try {
            val decIn = linkedMapOf(
                "z" to createTypedFloatTensor(env, bundle.decode, "z", z, zShape, decTrack),
                "bw" to createTypedFloatTensor(env, bundle.decode, "bw", bwTensor, bwShape, decTrack),
                "ink" to createTypedFloatTensor(env, bundle.decode, "ink", floatArrayOf(1.0f), longArrayOf(1L), decTrack)
            )
            bundle.decode.run(decIn).use { res ->
                val rgbTensor = extractNamedOrIndexTensor(res, bundle.decode, "rgb", 0)
                return extractFloatArray(rgbTensor) to rgbTensor.info.shape
            }
        } finally {
            decTrack.forEach { runCatching { it.close() } }
        }
    }

    private data class QuadTensor(
        val tokens: FloatArray,
        val tokensShape: LongArray,
        val brake: FloatArray,
        val brakeShape: LongArray
    )

    private fun extractNamedOrIndexTensor(
        res: OrtSession.Result,
        session: OrtSession,
        preferredName: String,
        fallbackIndex: Int
    ): OnnxTensor {
        val valObj = if (session.outputNames.contains(preferredName)) {
            res.get(preferredName).get()
        } else {
            res.get(fallbackIndex)
        }
        return valObj as OnnxTensor
    }

    private fun concatBatch2(src: FloatArray): FloatArray {
        val out = FloatArray(src.size * 2)
        System.arraycopy(src, 0, out, 0, src.size)
        System.arraycopy(src, 0, out, src.size, src.size)
        return out
    }

    private fun computeSanaSigmas(steps: Int, shift: Float): FloatArray {
        fun shifted(s: Float): Float = shift * s / (1f + (shift - 1f) * s)
        val end = shifted(1f / 1000f)
        val out = FloatArray(steps + 1)
        for (i in 0 until steps) {
            val lin = if (steps <= 1) 1f else 1f - (i.toFloat() / (steps - 1).toFloat()) * (1f - end)
            out[i] = shifted(lin)
        }
        out[steps] = 0f
        return out
    }

    private fun meanAbs(a: FloatArray): Float {
        if (a.isEmpty()) return 0f
        var sum = 0.0
        for (v in a) sum += abs(v)
        return (sum / a.size.toDouble()).toFloat()
    }

    private fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        if (n == 0) return 0f
        var sum = 0.0
        for (i in 0 until n) sum += abs(a[i] - b[i])
        return (sum / n.toDouble()).toFloat()
    }

    @Synchronized
    private fun getOrCreateMangaLightSamSessions(
        samEncoderFile: File,
        generatorFile: File,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<OrtSession, OrtSession> {
        val encPath = samEncoderFile.absolutePath
        val genPath = generatorFile.absolutePath
        val enc = samEncoderSession
        val gen = samGeneratorSession
        if (enc != null && gen != null && cachedSamEncoderPath == encPath && cachedSamGeneratorPath == genPath && cachedSamThreads == cpuThreads && cachedSamDirectMl == preferDirectMl) {
            return enc to gen
        }
        runCatching { enc?.close() }
        runCatching { gen?.close() }
        samEncoderSession = null
        samGeneratorSession = null

        require(samEncoderFile.exists() && generatorFile.exists()) {
            "Missing Manga Light v6 SAM files (${samEncoderFile.name}, ${generatorFile.name})"
        }
        val (createdSam, _) = createSessionWithCpuFallback(encPath, cpuThreads, preferDirectMl)
        val (createdGen, genProv) = createSessionWithCpuFallback(genPath, cpuThreads, preferDirectMl)
        providerUsed = "$genProv + SAM2.1"
        samEncoderSession = createdSam
        samGeneratorSession = createdGen
        cachedSamEncoderPath = encPath
        cachedSamGeneratorPath = genPath
        cachedSamThreads = cpuThreads
        cachedSamDirectMl = preferDirectMl
        return createdSam to createdGen
    }

    override fun runMangaLightV6WithSamInference(
        samEncoderFile: File,
        generatorFile: File,
        lBwBuffer: FloatArray,
        lBwShape: LongArray,
        samRgbTensor: FloatArray,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): Pair<FloatArray, LongArray> {
        val env = OrtEnvironment.getEnvironment()
        val (samSess, genSess) = getOrCreateMangaLightSamSessions(samEncoderFile, generatorFile, cpuThreads, preferDirectMl)

        var samLevel0: FloatArray
        var samLevel0Shape: LongArray
        var samLevel1: FloatArray
        var samLevel1Shape: LongArray
        val samTensors = mutableListOf<OnnxTensor>()
        try {
            val rgbInName = if (samSess.inputNames.contains("rgb_input")) "rgb_input" else samSess.inputNames.first()
            val samInputs = mapOf(
                rgbInName to createTypedFloatTensor(env, samSess, rgbInName, samRgbTensor, longArrayOf(1L, 3L, 1024L, 1024L), samTensors)
            )
            samSess.run(samInputs).use { res ->
                val t0 = extractNamedOrIndexTensor(res, samSess, "sam_level0", 0)
                val t1 = extractNamedOrIndexTensor(res, samSess, "sam_level1", 1)
                samLevel0 = extractFloatArray(t0)
                samLevel0Shape = t0.info.shape
                samLevel1 = extractFloatArray(t1)
                samLevel1Shape = t1.info.shape
            }
        } finally {
            samTensors.forEach { runCatching { it.close() } }
        }

        val genTensors = mutableListOf<OnnxTensor>()
        try {
            val inputs = linkedMapOf<String, OnnxTensor>()
            inputs["L_bw"] = createTypedFloatTensor(env, genSess, "L_bw", lBwBuffer, lBwShape, genTensors)
            inputs["sam_level0"] = createTypedFloatTensor(env, genSess, "sam_level0", samLevel0, samLevel0Shape, genTensors)
            inputs["sam_level1"] = createTypedFloatTensor(env, genSess, "sam_level1", samLevel1, samLevel1Shape, genTensors)
            inputs["wd14_embedding"] = createTypedFloatTensor(
                env, genSess, "wd14_embedding", FloatArray(1024), longArrayOf(1L, 1024L), genTensors
            )
            genSess.run(inputs).use { res ->
                val rgbTensor = extractNamedOrIndexTensor(res, genSess, "rgb_pred", 0)
                return extractFloatArray(rgbTensor) to rgbTensor.info.shape
            }
        } finally {
            genTensors.forEach { runCatching { it.close() } }
        }
    }

    override fun activeExecutionProvider(): String = providerUsed

    override fun lastStageTimings(): Pair<Double, Double> =
        (lastInitNs / 1_000_000.0) to (lastInferNs / 1_000_000.0)

    @Synchronized
    override fun closeSession() {
        runCatching { session?.close() }
        runCatching { refEncoderSession?.close() }
        runCatching { refColorizerSession?.close() }
        runCatching { samEncoderSession?.close() }
        runCatching { samGeneratorSession?.close() }
        runCatching { sanaBundle?.close() }
        session = null
        refEncoderSession = null
        refColorizerSession = null
        samEncoderSession = null
        samGeneratorSession = null
        sanaBundle = null
        cachedModelPath = null
        cachedRefDir = null
        cachedRefKey = null
        cachedSamEncoderPath = null
        cachedSamGeneratorPath = null
    }
}
