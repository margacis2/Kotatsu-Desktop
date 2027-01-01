package com.margacis2.kotatsu.android.core.ai

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.OnnxTensor
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * Physical Android device AI pipeline benchmark (`TECNO KI8` / any connected ARM64 device).
 */
@RunWith(AndroidJUnit4::class)
class AndroidAiDeviceBenchmarkTest {

    private fun copyIfMissingOrDiffer(src: File, dst: File) {
        if (!src.exists()) return
        if (src.isDirectory) {
            dst.mkdirs()
            src.listFiles()?.forEach { child ->
                copyIfMissingOrDiffer(child, File(dst, child.name))
            }
        } else {
            if (dst.exists() && dst.length() == src.length()) return
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
        }
    }

    private fun appendBenchLog(ctx: android.content.Context, line: String) {
        Log.i("KotatsuBench", line)
        runCatching {
            val f = File(ctx.filesDir, "kotatsu_bench/last_bench_results.txt")
            f.parentFile?.mkdirs()
            f.appendText(line + "\n")
        }
    }

    private fun resolveStagedContext(): Triple<android.content.Context, File, KotatsuAndroidDatabase>? {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val extRoot = listOfNotNull(
            File(ctx.filesDir, "kotatsu_bench"),
            ctx.getExternalFilesDir(null)?.let { File(it, "kotatsu_bench") },
            File("/data/local/tmp/kotatsu_bench")
        ).firstOrNull { File(it, "bench_manga_page_1080x1520.png").exists() }
            ?: File(ctx.filesDir, "kotatsu_bench")
        val pngFile = File(extRoot, "bench_manga_page_1080x1520.png")
        if (!pngFile.exists()) {
            Log.i("KotatsuBench", "SKIPPED: missing staged image at ${pngFile.absolutePath}")
            return null
        }
        val db = KotatsuAndroidDatabase.getInstance(ctx)
        copyIfMissingOrDiffer(File(extRoot, "translation/models"), File(db.appFilesDir, "translation/models"))
        copyIfMissingOrDiffer(File(extRoot, "colorization/models"), File(db.appFilesDir, "colorization/models"))
        return Triple(ctx, pngFile, db)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun benchmarkTranslationColdAndWarm() = runBlocking {
        val (ctx, pngFile, db) = resolveStagedContext() ?: return@runBlocking
        val imageBytes = pngFile.readBytes()
        val sha = sha256(imageBytes)
        val hw = AndroidHardwareDetector.inspect(ctx)
        Log.i(
            "KotatsuBench",
            "Device=${android.os.Build.MODEL} ABI=${hw.cpuArchitecture} cores=${hw.cpuCores} totalRamMb=${hw.totalRamMb} availRamMb=${hw.availableRamMb} sha=${sha.take(16)}"
        )

        val origSettings = db.settings.value
        val trMgr = MangaTranslationManager.getInstance(ctx)

        try {
            val inpaintId = if (trMgr.modelManager.isModelReady("lama_manga_fp16")) "lama_manga_fp16" else "lama_manga_int8"
            db.updateSettings(
                origSettings.copy(
                    translationModeName = AndroidTranslationMode.OFFLINE.name,
                    translationProfileName = AndroidAiPerformanceProfile.BALANCED.name,
                    capabilityProfileOverride = "AUTO",
                    pcAiOffloadModeName = AndroidPcAiOffloadMode.PHONE_ONLY.name,
                    activeTextDetectorModelId = "rtdetr_bubble_v2_int8",
                    preferredJaOcrModelId = "manga_ocr_kv_int8",
                    activeInpaintModelId = inpaintId,
                    translationTargetLang = "en",
                    executionPref = AndroidExecutionPreference.AUTO.name
                )
            )
            trMgr.clearAllTranslationCache()

            val chapter = AndroidChapterEntity(
                chapterId = 999001L,
                mangaId = 999001L,
                syncKey = "bench_ch",
                title = "Bench Chapter",
                number = 1f,
                pageCount = 2
            )

            trMgr.releaseIdleMemory()
            System.gc()
            val trColdT0 = System.nanoTime()
            val coldTrRes = trMgr.translatePage(
                mangaId = 999001L,
                chapter = chapter,
                pageIndex = 0,
                pageKey = "bench_page_cold",
                imageBytes = imageBytes,
                contentSha256 = sha,
                sourceLangHint = "ja",
                readingDirection = AndroidReadingDirection.RTL,
                forceReprocess = true,
                forceOffloadOverride = AndroidPcAiOffloadMode.PHONE_ONLY
            ).getOrThrow()
            val trColdMs = (System.nanoTime() - trColdT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][TR_COLD] wallMs=${"%.2f".format(trColdMs)} regions=${coldTrRes.metadata?.regions?.size ?: 0} profile=${trMgr.lastTranslationProfile.value?.formatStructuredLog()}"
            )
            assertTrue((coldTrRes.metadata?.regions?.size ?: 0) >= 1)

            val trWarmT0 = System.nanoTime()
            val warmTrRes = trMgr.translatePage(
                mangaId = 999001L,
                chapter = chapter,
                pageIndex = 1,
                pageKey = "bench_page_warm",
                imageBytes = imageBytes,
                contentSha256 = sha,
                sourceLangHint = "ja",
                readingDirection = AndroidReadingDirection.RTL,
                forceReprocess = true,
                forceOffloadOverride = AndroidPcAiOffloadMode.PHONE_ONLY
            ).getOrThrow()
            val trWarmMs = (System.nanoTime() - trWarmT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][TR_WARM] wallMs=${"%.2f".format(trWarmMs)} regions=${warmTrRes.metadata?.regions?.size ?: 0} profile=${trMgr.lastTranslationProfile.value?.formatStructuredLog()}"
            )
            assertTrue((warmTrRes.metadata?.regions?.size ?: 0) >= 1)
        } finally {
            trMgr.releaseIdleMemory()
            db.updateSettings(origSettings)
        }
    }

    @Test
    fun benchmarkTranslationWithoutInpaint() = runBlocking {
        val (ctx, pngFile, db) = resolveStagedContext() ?: return@runBlocking
        val imageBytes = pngFile.readBytes()
        val sha = sha256(imageBytes)
        val origSettings = db.settings.value
        val trMgr = MangaTranslationManager.getInstance(ctx)

        try {
            db.updateSettings(
                origSettings.copy(
                    translationModeName = AndroidTranslationMode.OFFLINE.name,
                    translationProfileName = AndroidAiPerformanceProfile.BALANCED.name,
                    capabilityProfileOverride = "AUTO",
                    pcAiOffloadModeName = AndroidPcAiOffloadMode.PHONE_ONLY.name,
                    activeTextDetectorModelId = "rtdetr_bubble_v2_int8",
                    preferredJaOcrModelId = "manga_ocr_kv_int8",
                    activeInpaintModelId = "",
                    translationTargetLang = "en",
                    executionPref = AndroidExecutionPreference.AUTO.name
                )
            )
            trMgr.clearAllTranslationCache()
            val chapter = AndroidChapterEntity(999002L, 999002L, "bench_ch2", "Bench Ch2", 1f, pageCount = 2)

            trMgr.releaseIdleMemory()
            System.gc()
            val coldT0 = System.nanoTime()
            val coldRes = trMgr.translatePage(
                999002L, chapter, 0, "bench_noinp_cold", imageBytes, sha, "ja",
                AndroidReadingDirection.RTL, forceReprocess = true, forceOffloadOverride = AndroidPcAiOffloadMode.PHONE_ONLY
            ).getOrThrow()
            val coldMs = (System.nanoTime() - coldT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][TR_NOINP_COLD] wallMs=${"%.2f".format(coldMs)} regions=${coldRes.metadata?.regions?.size ?: 0} profile=${trMgr.lastTranslationProfile.value?.formatStructuredLog()}"
            )

            val warmT0 = System.nanoTime()
            val warmRes = trMgr.translatePage(
                999002L, chapter, 1, "bench_noinp_warm", imageBytes, sha, "ja",
                AndroidReadingDirection.RTL, forceReprocess = true, forceOffloadOverride = AndroidPcAiOffloadMode.PHONE_ONLY
            ).getOrThrow()
            val warmMs = (System.nanoTime() - warmT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][TR_NOINP_WARM] wallMs=${"%.2f".format(warmMs)} regions=${warmRes.metadata?.regions?.size ?: 0} profile=${trMgr.lastTranslationProfile.value?.formatStructuredLog()}"
            )
            assertTrue((warmRes.metadata?.regions?.size ?: 0) >= 1)
        } finally {
            trMgr.releaseIdleMemory()
            db.updateSettings(origSettings)
        }
    }

    @Test
    fun benchmarkColorizationColdAndWarm() = runBlocking {
        val (ctx, pngFile, db) = resolveStagedContext() ?: return@runBlocking
        val imageBytes = pngFile.readBytes()
        val sha = sha256(imageBytes)
        val hw = AndroidHardwareDetector.inspect(ctx)
        Log.i(
            "KotatsuBench",
            "ColorBench Device=${android.os.Build.MODEL} ABI=${hw.cpuArchitecture} cores=${hw.cpuCores} availRamMb=${hw.availableRamMb} sha=${sha.take(16)}"
        )

        val origSettings = db.settings.value
        val colMgr = AndroidColorizationManager.getInstance(ctx)
        try {
            db.updateSettings(
                origSettings.copy(
                    pcAiOffloadModeName = AndroidPcAiOffloadMode.PHONE_ONLY.name,
                    activeColorModelId = "manga_light_colorizer_v6",
                    colorLongSide = 576,
                    executionPref = AndroidExecutionPreference.AUTO.name
                )
            )
            colMgr.clearColorizedCache()
            if (!colMgr.isModelReady("manga_light_colorizer_v6")) {
                Log.i("KotatsuBench", "SKIPPED: manga_light_colorizer_v6 not staged")
                return@runBlocking
            }

            colMgr.unloadActiveModelSession()
            System.gc()
            val colColdT0 = System.nanoTime()
            val colColdFile = colMgr.colorizePage("bench_col_cold", imageBytes, forceReprocess = true).getOrThrow()
            val colColdMs = (System.nanoTime() - colColdT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][COL_COLD] wallMs=${"%.2f".format(colColdMs)} fileBytes=${colColdFile.length()} profile=${colMgr.lastColorizationProfile.value?.formatStructuredLog()}"
            )

            val colWarmT0 = System.nanoTime()
            val colWarmFile = colMgr.colorizePage("bench_col_warm", imageBytes, forceReprocess = true).getOrThrow()
            val colWarmMs = (System.nanoTime() - colWarmT0) / 1_000_000.0
            appendBenchLog(
                ctx,
                "[ANDROID][COL_WARM] wallMs=${"%.2f".format(colWarmMs)} fileBytes=${colWarmFile.length()} profile=${colMgr.lastColorizationProfile.value?.formatStructuredLog()}"
            )
            assertTrue(colColdFile.exists() && colWarmFile.exists())
        } finally {
            colMgr.unloadActiveModelSession()
            db.updateSettings(origSettings)
        }
    }

    @Test
    fun benchmarkBackendAblationOnDevice() = runBlocking {
        val (ctx, pngFile, db) = resolveStagedContext() ?: return@runBlocking
        val env = OrtEnvironment.getEnvironment()
        appendBenchLog(ctx, "[Ablation] Available ORT EPs=${OrtEnvironment.getAvailableProviders().map { it.name }}")

        fun createOpts(mode: String, arena: Boolean, allOpt: Boolean, threads: Int): OrtSession.SessionOptions =
            OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(
                    if (allOpt) OrtSession.SessionOptions.OptLevel.ALL_OPT
                    else OrtSession.SessionOptions.OptLevel.BASIC_OPT
                )
                runCatching { setCPUArenaAllocator(arena) }
                runCatching { setMemoryPatternOptimization(arena) }
                when (mode) {
                    "XNNPACK" -> runCatching { addXnnpack(mapOf("intra_op_num_threads" to threads.toString())) }
                    "NNAPI" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        runCatching { addNnapi() }
                    }
                }
            }

        // 1. RT-DETRv2 (640x640 input)
        val detFile = File(db.appFilesDir, "translation/models/det_rtdetr_v2/detector_int8.onnx")
        if (detFile.exists()) {
            val detBuf = ByteBuffer.allocateDirect(3 * 640 * 640 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val szBuf = ByteBuffer.allocateDirect(2 * 8).order(ByteOrder.nativeOrder()).asLongBuffer().apply {
                put(1000L); put(1000L); rewind()
            }
            for ((label, mode, arena, allOpt, th) in listOf(
                Config("DET_BEFORE_XNN_BASIC_NOARENA_4T", "XNNPACK", false, false, 4),
                Config("DET_XNN_ALLOPT_ARENA_4T", "XNNPACK", true, true, 4),
                Config("DET_XNN_ALLOPT_ARENA_2T", "XNNPACK", true, true, 2),
                Config("DET_CPU_ALLOPT_ARENA_4T", "CPU", true, true, 4),
                Config("DET_CPU_ALLOPT_ARENA_2T", "CPU", true, true, 2)
            )) {
                runCatching {
                    createOpts(mode, arena, allOpt, th).use { opts ->
                        val t0 = System.nanoTime()
                        env.createSession(detFile.absolutePath, opts).use { sess ->
                            val initMs = (System.nanoTime() - t0) / 1_000_000.0
                            val imgName = sess.inputNames.firstOrNull { it.contains("image") } ?: "images"
                            val szName = sess.inputNames.firstOrNull { it.contains("size") } ?: "orig_target_sizes"
                            detBuf.rewind(); szBuf.rewind()
                            OnnxTensor.createTensor(env, detBuf, longArrayOf(1L, 3L, 640L, 640L)).use { tImg ->
                                OnnxTensor.createTensor(env, szBuf, longArrayOf(1L, 2L)).use { tSz ->
                                    val r1 = System.nanoTime()
                                    sess.run(mapOf(imgName to tImg, szName to tSz)).close()
                                    val run1Ms = (System.nanoTime() - r1) / 1_000_000.0
                                    val r2 = System.nanoTime()
                                    sess.run(mapOf(imgName to tImg, szName to tSz)).close()
                                    val run2Ms = (System.nanoTime() - r2) / 1_000_000.0
                                    appendBenchLog(ctx, "[Ablation] $label init=${fmt(initMs)}ms run1=${fmt(run1Ms)}ms run2=${fmt(run2Ms)}ms")
                                }
                            }
                        }
                    }
                }.onFailure { err ->
                    appendBenchLog(ctx, "[Ablation] $label FAILED: ${err.message}")
                }
            }
        }

        // 2. Manga-OCR Encoder + Decoder (2T vs 4T, Arena ON vs OFF)
        val ocrEnc = File(db.appFilesDir, "translation/models/ocr_manga_ja/encoder_model_int8.onnx")
        val ocrKv = File(db.appFilesDir, "translation/models/ocr_manga_ja/cross_kv_int8.onnx")
        val ocrDec = File(db.appFilesDir, "translation/models/ocr_manga_ja/decoder_step_int8.onnx")
        if (ocrEnc.exists() && ocrKv.exists() && ocrDec.exists()) {
            val ocrBuf = ByteBuffer.allocateDirect(3 * 224 * 224 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for ((label, arena, allOpt, th) in listOf(
                TripleLabel("OCR_BEFORE_CPU_BASIC_NOARENA_4T", false, false, 4),
                TripleLabel("OCR_CPU_ALLOPT_ARENA_4T", true, true, 4),
                TripleLabel("OCR_CPU_ALLOPT_ARENA_2T", true, true, 2)
            )) {
                runCatching {
                    createOpts("CPU", arena, allOpt, th).use { opts ->
                        val t0 = System.nanoTime()
                        env.createSession(ocrEnc.absolutePath, opts).use { encSess ->
                            val initMs = (System.nanoTime() - t0) / 1_000_000.0
                            ocrBuf.rewind()
                            OnnxTensor.createTensor(env, ocrBuf, longArrayOf(1L, 3L, 224L, 224L)).use { tPix ->
                                val r1 = System.nanoTime()
                                encSess.run(mapOf(encSess.inputNames.first() to tPix)).close()
                                val run1Ms = (System.nanoTime() - r1) / 1_000_000.0
                                val r2 = System.nanoTime()
                                encSess.run(mapOf(encSess.inputNames.first() to tPix)).close()
                                val run2Ms = (System.nanoTime() - r2) / 1_000_000.0
                                appendBenchLog(ctx, "[Ablation] $label encInit=${fmt(initMs)}ms run1=${fmt(run1Ms)}ms run2=${fmt(run2Ms)}ms")
                            }
                        }
                    }
                }.onFailure { err ->
                    appendBenchLog(ctx, "[Ablation] $label FAILED: ${err.message}")
                }
            }
        }

        // 3. Manga Light v6 Colorizer (providing required auxiliary inputs)
        val colFile = File(db.appFilesDir, "colorization/models/manga-light-v6-generator.onnx")
        if (colFile.exists()) {
            val colBuf = ByteBuffer.allocateDirect(512 * 512 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val sam0 = ByteBuffer.allocateDirect(256 * 32 * 32 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val sam1 = ByteBuffer.allocateDirect(256 * 16 * 16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val wd14 = ByteBuffer.allocateDirect(1024 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for ((label, mode, arena, allOpt, th) in listOf(
                Config("COL_BEFORE_XNN_NOARENA_4T", "XNNPACK", false, true, 4),
                Config("COL_XNN_ARENA_4T", "XNNPACK", true, true, 4),
                Config("COL_XNN_ARENA_2T", "XNNPACK", true, true, 2),
                Config("COL_CPU_ARENA_4T", "CPU", true, true, 4),
                Config("COL_CPU_ARENA_2T", "CPU", true, true, 2)
            )) {
                runCatching {
                    createOpts(mode, arena, allOpt, th).use { opts ->
                        val t0 = System.nanoTime()
                        env.createSession(colFile.absolutePath, opts).use { sess ->
                            val initMs = (System.nanoTime() - t0) / 1_000_000.0
                            colBuf.rewind(); sam0.rewind(); sam1.rewind(); wd14.rewind()
                            val inName = sess.inputNames.firstOrNull { it == "bw" || it == "L" || it == "gray" } ?: sess.inputNames.first()
                            val tMain = OnnxTensor.createTensor(env, colBuf, longArrayOf(1L, 1L, 512L, 512L))
                            val feed = linkedMapOf(inName to tMain)
                            var tS0: OnnxTensor? = null
                            var tS1: OnnxTensor? = null
                            var tWd: OnnxTensor? = null
                            if (sess.inputNames.contains("sam_level0")) {
                                tS0 = OnnxTensor.createTensor(env, sam0, longArrayOf(1L, 256L, 32L, 32L))
                                feed["sam_level0"] = tS0
                            }
                            if (sess.inputNames.contains("sam_level1")) {
                                tS1 = OnnxTensor.createTensor(env, sam1, longArrayOf(1L, 256L, 16L, 16L))
                                feed["sam_level1"] = tS1
                            }
                            if (sess.inputNames.contains("wd14_embedding")) {
                                tWd = OnnxTensor.createTensor(env, wd14, longArrayOf(1L, 1024L))
                                feed["wd14_embedding"] = tWd
                            }
                            try {
                                val r1 = System.nanoTime()
                                sess.run(feed).close()
                                val run1Ms = (System.nanoTime() - r1) / 1_000_000.0
                                val r2 = System.nanoTime()
                                sess.run(feed).close()
                                val run2Ms = (System.nanoTime() - r2) / 1_000_000.0
                                appendBenchLog(ctx, "[Ablation] $label init=${fmt(initMs)}ms run1=${fmt(run1Ms)}ms run2=${fmt(run2Ms)}ms")
                            } finally {
                                runCatching { tMain.close() }
                                runCatching { tS0?.close() }
                                runCatching { tS1?.close() }
                                runCatching { tWd?.close() }
                            }
                        }
                    }
                }.onFailure { err ->
                    appendBenchLog(ctx, "[Ablation] $label FAILED: ${err.message}")
                }
            }
        }
    }

    private data class Config(val label: String, val mode: String, val arena: Boolean, val allOpt: Boolean, val th: Int)
    private data class TripleLabel(val label: String, val arena: Boolean, val allOpt: Boolean, val th: Int)
    private fun fmt(v: Double): String = "%.2f".format(v)
}
