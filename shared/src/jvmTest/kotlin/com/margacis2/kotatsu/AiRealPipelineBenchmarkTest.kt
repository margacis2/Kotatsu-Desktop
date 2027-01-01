package com.margacis2.kotatsu

import com.margacis2.kotatsu.ai.colorization.*
import com.margacis2.kotatsu.ai.translation.*
import kotlinx.coroutines.runBlocking
import java.awt.*
import java.awt.geom.Ellipse2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reproducible real-model JVM benchmark for Desktop manga translation and colorization.
 * Uses a deterministic 1080x1520 B&W manga page with 11 speech bubbles + Japanese dialogue
 * and executes against locally installed models under `~/.kotatsu-desktop.fork` when present.
 */
class AiRealPipelineBenchmarkTest {

    companion object {
        private val SPEECH_BUBBLES = listOf(
            Quad(60, 70, 260, 340, listOf("な", "ん", "だ", "と", "！？")),
            Quad(410, 80, 250, 330, listOf("お", "前", "が", "犯", "人", "か")),
            Quad(760, 65, 250, 340, listOf("信", "じ", "ら", "れ", "な", "い")),
            Quad(85, 495, 250, 350, listOf("早", "く", "逃", "げ", "ろ", "！")),
            Quad(420, 505, 250, 340, listOf("待", "っ", "て", "く", "れ")),
            Quad(755, 495, 260, 345, listOf("行", "く", "ぞ", "皆", "！")),
            Quad(70, 930, 235, 320, listOf("ま", "さ", "か", "嘘", "だ")),
            Quad(335, 935, 220, 315, listOf("大", "丈", "夫", "か", "？")),
            Quad(585, 925, 220, 330, listOf("最", "後", "の", "戦", "い")),
            Quad(830, 925, 200, 320, listOf("負", "け", "ら", "れ", "ぬ")),
            Quad(340, 1285, 400, 195, listOf("俺たちの勝利だ！"))
        )

        private data class Quad(
            val x: Int,
            val y: Int,
            val w: Int,
            val h: Int,
            val lines: List<String>
        )

        fun generateOrLoadCanonicalPagePng(): Pair<File, ByteArray> {
            val outDir = File("build/benchmark").apply { mkdirs() }
            val outFile = File(outDir, "bench_manga_page_1080x1520.png")
            val w = 1080
            val h = 1520
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val g = img.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

                // White page gutter + 3 greyscale illustrated comic panels
                g.color = Color.WHITE
                g.fillRect(0, 0, w, h)

                val panels = listOf(
                    Rectangle(32, 32, 1016, 420),
                    Rectangle(32, 472, 1016, 420),
                    Rectangle(32, 912, 1016, 576)
                )
                panels.forEachIndexed { idx, r ->
                    val bgShade = 215 - idx * 14
                    g.color = Color(bgShade, bgShade, bgShade)
                    g.fillRect(r.x, r.y, r.width, r.height)

                    // Halftone dot shading + manga speedlines/artwork silhouettes
                    g.color = Color(150, 150, 150)
                    var dy = r.y + 12
                    while (dy < r.y + r.height - 12) {
                        var dx = r.x + 12
                        while (dx < r.x + r.width - 12) {
                            g.fillOval(dx, dy, 4, 4)
                            dx += 22
                        }
                        dy += 22
                    }
                    g.color = Color(65, 65, 65)
                    g.fillOval(r.x + 280, r.y + 110, 190, 230)
                    g.fillRect(r.x + 610, r.y + 140, 140, 220)
                    g.color = Color(25, 25, 25)
                    g.stroke = BasicStroke(6f)
                    g.drawRect(r.x, r.y, r.width, r.height)
                }

                // Choose Japanese font available on Windows/Linux
                val availableFonts = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
                val fontFamily = listOf("Yu Gothic", "MS Gothic", "Meiryo", "Noto Sans CJK JP", Font.SANS_SERIF)
                    .first { it in availableFonts || it == Font.SANS_SERIF }

                SPEECH_BUBBLES.forEachIndexed { idx, b ->
                    val shape = Ellipse2D.Float(b.x.toFloat(), b.y.toFloat(), b.w.toFloat(), b.h.toFloat())
                    g.color = Color.WHITE
                    g.fill(shape)
                    g.color = Color.BLACK
                    g.stroke = BasicStroke(5f)
                    g.draw(shape)

                    val isHorizontal = idx == SPEECH_BUBBLES.lastIndex
                    if (isHorizontal) {
                        g.font = Font(fontFamily, Font.BOLD, 34)
                        val fm = g.fontMetrics
                        val txt = b.lines.first()
                        val tx = b.x + (b.w - fm.stringWidth(txt)) / 2
                        val ty = b.y + (b.h + fm.ascent - fm.descent) / 2
                        g.drawString(txt, tx, ty)
                    } else {
                        g.font = Font(fontFamily, Font.BOLD, 34)
                        val fm = g.fontMetrics
                        val colH = b.lines.size * (fm.height - 4)
                        var ty = b.y + ((b.h - colH) / 2) + fm.ascent
                        for (ch in b.lines) {
                            val tx = b.x + (b.w - fm.stringWidth(ch)) / 2
                            g.drawString(ch, tx, ty)
                            ty += (fm.height - 4)
                        }
                    }
                }
            } finally {
                g.dispose()
            }
            val baos = ByteArrayOutputStream()
            ImageIO.write(img, "png", baos)
            val bytes = baos.toByteArray()
            outFile.writeBytes(bytes)
            return outFile to bytes
        }
    }

    @Test
    fun benchmarkDesktopTranslationAndColorizationIfInstalled() = runBlocking {
        val (pngFile, pngBytes) = generateOrLoadCanonicalPagePng()
        val sha = MessageDigest.getInstance("SHA-256").digest(pngBytes).joinToString("") { "%02x".format(it) }
        println("[BenchSetup] canonicalPage=${pngFile.absolutePath} bytes=${pngBytes.size} sha256=${sha.take(16)}")

        val forkRoot = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
        val runtimeReady = OnnxRuntimeLoader.isInstalled()
        if (!runtimeReady) {
            println("[DesktopBench] SKIPPED: ORT runtime JAR not installed in ${forkRoot.absolutePath}")
            return@runBlocking
        }

        val trMgr = DesktopTranslationModelManager(File(forkRoot, "models/translation"))
        if (!trMgr.isModelReady("rtdetr_bubble_v2_int8") ||
            !trMgr.isModelReady("manga_ocr_kv_int8") ||
            !trMgr.isModelReady("opus_mt_ja_en_int8")
        ) {
            println("[DesktopBench] SKIPPED: Required translation models not installed under ${trMgr.modelsRoot.absolutePath}")
            return@runBlocking
        }

        val tempRoot = Files.createTempDirectory("kotatsu_jvm_ai_bench").toFile()
        try {
            val trService = DesktopTranslationService(
                modelManager = trMgr,
                cacheRootDir = File(tempRoot, "tr_cache")
            )
            val inpaintId = if (trMgr.isModelReady("lama_manga_fp16")) "lama_manga_fp16" else "lama_manga_int8"
            val trSettings = DesktopTranslationSettings(
                mode = DesktopTranslationMode.OFFLINE_ONLY,
                sourceLanguageHint = "ja",
                targetLanguage = "en",
                detectorModelId = "rtdetr_bubble_v2_int8",
                jaOcrModelId = "manga_ocr_kv_int8",
                jaMtModelId = "opus_mt_ja_en_int8",
                inpaintModelId = inpaintId,
                cpuThreads = 4
            )

            // Cold run (releases any existing engine first so ONNX sessions initialize fresh)
            OnnxRuntimeLoader.releaseTranslationMemory()
            val tCold0 = System.nanoTime()
            val coldTr = trService.translatePageBytes("bench_tr_cold", pngBytes, trSettings, forceRetranslate = true).getOrThrow()
            val coldTrMs = (System.nanoTime() - tCold0) / 1_000_000.0
            println("[DesktopBench][TR_COLD] wallMs=${"%.2f".format(coldTrMs)} regions=${coldTr.meta.regions.size} ep=${coldTr.meta.executionProvider} profile=${trService.lastStageProfile.value?.formatStructuredLog()}")

            // Warm run
            val tWarm0 = System.nanoTime()
            val warmTr = trService.translatePageBytes("bench_tr_warm", pngBytes, trSettings, forceRetranslate = true).getOrThrow()
            val warmTrMs = (System.nanoTime() - tWarm0) / 1_000_000.0
            println("[DesktopBench][TR_WARM] wallMs=${"%.2f".format(warmTrMs)} regions=${warmTr.meta.regions.size} ep=${warmTr.meta.executionProvider} profile=${trService.lastStageProfile.value?.formatStructuredLog()}")
            assertTrue(coldTr.translatedFile.exists() && warmTr.translatedFile.exists())

            // Colorization benchmark (manga_light_colorizer_v6)
            val colMgr = ColorizationModelManager(forkRoot)
            if (colMgr.isModelReady("manga_light_colorizer_v6")) {
                val colSvc = ColorizationService(colMgr, tempRoot)
                for ((label, preferGpu) in listOf("GPU_DML_OR_CUDA" to true, "CPU_ONLY" to false)) {
                    OnnxRuntimeLoader.releaseColorizationMemory()
                    val colCfg = ColorizationSettings(
                        activeModelId = "manga_light_colorizer_v6",
                        cpuThreads = 4,
                        preferGpuDirectMl = preferGpu,
                        longSideResolution = 576
                    )
                    val tc0 = System.nanoTime()
                    val colCold = colSvc.colorizePage("bench_col_${label}_cold", pngBytes, colCfg, forceReprocess = true).getOrThrow()
                    val colColdMs = (System.nanoTime() - tc0) / 1_000_000.0
                    println("[DesktopBench][COL_COLD][$label] wallMs=${"%.2f".format(colColdMs)} ep=${colCold.diagnostics.executionProvider} infMs=${colCold.diagnostics.inferenceMs} profile=${colSvc.lastStageProfile.value?.formatStructuredLog()}")

                    val tw0 = System.nanoTime()
                    val colWarm = colSvc.colorizePage("bench_col_${label}_warm", pngBytes, colCfg, forceReprocess = true).getOrThrow()
                    val colWarmMs = (System.nanoTime() - tw0) / 1_000_000.0
                    println("[DesktopBench][COL_WARM][$label] wallMs=${"%.2f".format(colWarmMs)} ep=${colWarm.diagnostics.executionProvider} infMs=${colWarm.diagnostics.inferenceMs} profile=${colSvc.lastStageProfile.value?.formatStructuredLog()}")
                    assertTrue(colCold.outputFile.exists() && colWarm.outputFile.exists())
                }
            } else {
                println("[DesktopBench][COL] SKIPPED: manga_light_colorizer_v6 not installed")
            }
        } finally {
            OnnxRuntimeLoader.releaseIdleAiMemory(keepColorization = false, keepTranslation = false)
            tempRoot.deleteRecursively()
        }
    }
}
