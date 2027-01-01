package com.margacis2.kotatsu.ai.enhancement

import com.margacis2.kotatsu.OnnxPanelDetector
import com.margacis2.kotatsu.OnnxRuntimeLoader
import kotlinx.coroutines.*
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.exp

/**
 * Deterministic ink-preserving halftone descreening filter and ONNX Super-Resolution /
 * Denoise pipeline (`Real-ESRGAN`, `SPAN 2x`, `BW-Denoise`, `Kim2091-DeJPEG`) with
 * overlapping tile feather-blending.
 */
object HalftoneDescreener {

    /**
     * Suppresses repetitive printed halftone screentone dots while preserving crisp dark ink
     * outlines and bright paper whites.
     */
    fun descreenBufferedImage(src: BufferedImage): BufferedImage {
        val w = src.width
        val h = src.height
        if (w < 8 || h < 8) return src
        val pixels = src.getRGB(0, 0, w, h, null, 0, w)
        val out = IntArray(w * h)

        val luma = FloatArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            luma[i] = r * 0.299f + g * 0.587f + b * 0.114f
        }

        // Gaussian spatial weights over 5x5 radius=2 kernel + strong range sensitivity around ink strokes
        val spatialWeights = floatArrayOf(0.55f, 0.85f, 1.0f, 0.85f, 0.55f)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val centerIdx = rowOff + x
                val px = pixels[centerIdx]
                val cLuma = luma[centerIdx]

                // Protect solid ink lines and pure paper white strictly
                if (cLuma <= 42f || cLuma >= 246f) {
                    out[centerIdx] = px
                    continue
                }

                // Estimate local contrast vs horizontal/vertical neighbor step to spare sharp ink edges
                val leftL = luma[rowOff + (x - 1).coerceAtLeast(0)]
                val rightL = luma[rowOff + (x + 1).coerceAtMost(w - 1)]
                val upL = luma[(y - 1).coerceAtLeast(0) * w + x]
                val downL = luma[(y + 1).coerceAtMost(h - 1) * w + x]
                val isAlternatingDot = ((cLuma - leftL) * (cLuma - rightL) > 400f) ||
                    ((cLuma - upL) * (cLuma - downL) > 400f)
                val rangeSigma = if (isAlternatingDot) 240f else 56f
                val invTwoSigma2 = 1f / (2f * rangeSigma * rangeSigma)

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f
                for (ky in -2..2) {
                    val ny = (y + ky).coerceIn(0, h - 1)
                    val wy = spatialWeights[ky + 2]
                    val nRow = ny * w
                    for (kx in -2..2) {
                        val nx = (x + kx).coerceIn(0, w - 1)
                        val nIdx = nRow + nx
                        val nLuma = luma[nIdx]
                        if (isAlternatingDot && nLuma <= 42f) continue
                        val dl = nLuma - cLuma
                        val wRange = exp(-(dl * dl) * invTwoSigma2)
                        val weight = wy * spatialWeights[kx + 2] * wRange
                        val np = pixels[nIdx]
                        sumR += ((np ushr 16) and 0xFF) * weight
                        sumG += ((np ushr 8) and 0xFF) * weight
                        sumB += (np and 0xFF) * weight
                        sumW += weight
                    }
                }
                val inv = if (sumW > 0f) 1f / sumW else 1f
                val nr = (sumR * inv).toInt().coerceIn(0, 255)
                val ng = (sumG * inv).toInt().coerceIn(0, 255)
                val nb = (sumB * inv).toInt().coerceIn(0, 255)
                out[centerIdx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, w, h, out, 0, w)
        }
    }
}

class EnhancementService(
    val modelManager: EnhancementModelManager,
    appRootDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork")
) {
    private val cacheRoot = File(appRootDir, "enhancement_cache").apply { mkdirs() }

    private fun hashKey(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)

    fun clearCache() {
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
    }

    fun getCachedEnhancedFile(
        pageKey: String,
        modelId: String?,
        descreen: Boolean
    ): File? {
        val dirKey = "${modelId ?: "descreen_only"}_${if (descreen) "descreen" else "raw"}"
        val file = File(File(cacheRoot, dirKey), "${hashKey(pageKey)}.png")
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    suspend fun enhancePage(
        pageKey: String,
        imageBytes: ByteArray,
        modelId: String?,
        descreen: Boolean,
        cpuThreads: Int = 4,
        preferDirectMl: Boolean = true,
        maxOutputLongSide: Int = 4096
    ): Result<EnhancementResult> = withContext(Dispatchers.IO) {
        runCatching {
            val t0 = System.currentTimeMillis()
            val dirKey = "${modelId ?: "descreen_only"}_${if (descreen) "descreen" else "raw"}"
            val outFile = File(File(cacheRoot, dirKey), "${hashKey(pageKey)}.png")
            val decoded = OnnxPanelDetector.decodeImage(imageBytes)
                ?: error("Unable to decode image for enhancement")
            val origW = decoded.width
            val origH = decoded.height

            if (outFile.exists() && outFile.length() > 0L) {
                val cached = ImageIO.read(outFile)
                if (cached != null) {
                    return@runCatching EnhancementResult(
                        outputFile = outFile,
                        modelName = modelId?.let { modelManager.getSpec(it).name } ?: "Halftone Descreen",
                        executionProvider = "Cached",
                        originalWidth = origW,
                        originalHeight = origH,
                        enhancedWidth = cached.width,
                        enhancedHeight = cached.height,
                        descreenedApplied = descreen,
                        inferenceMs = 0L
                    )
                }
            }

            var working: BufferedImage = if (descreen) {
                HalftoneDescreener.descreenBufferedImage(decoded)
            } else {
                decoded
            }

            var usedProvider = "CPU Filter"
            var modelLabel = "Halftone Descreen"

            if (modelId != null) {
                val spec = modelManager.getSpec(modelId)
                modelLabel = spec.name
                require(modelManager.isModelReady(spec.id)) {
                    "Enhancement model '${spec.name}' is not downloaded."
                }
                val engine = OnnxRuntimeLoader.getOrInstallEnhancementEngine().getOrThrow()
                val modelFile = modelManager.modelFile(spec)

                // Bound source resolution if an ultra-high-res scan * scaleFactor would exceed maxOutputLongSide
                val projectedMax = maxOf(working.width, working.height) * spec.scaleFactor
                if (projectedMax > maxOutputLongSide && spec.scaleFactor > 1) {
                    val targetLong = (maxOutputLongSide.toFloat() / spec.scaleFactor).toInt().coerceAtLeast(512)
                    val curLong = maxOf(working.width, working.height)
                    val ratio = targetLong.toFloat() / curLong.toFloat()
                    val rw = (working.width * ratio).toInt().coerceAtLeast(32)
                    val rh = (working.height * ratio).toInt().coerceAtLeast(32)
                    working = BufferedImage(rw, rh, BufferedImage.TYPE_INT_RGB).apply {
                        val g = createGraphics()
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                        g.drawImage(working, 0, 0, rw, rh, null)
                        g.dispose()
                    }
                }

                working = runTiledOnnxEnhancement(
                    engine = engine,
                    modelFile = modelFile,
                    src = working,
                    scale = spec.scaleFactor,
                    tileSize = spec.tileSize,
                    overlap = spec.tileOverlap,
                    cpuThreads = cpuThreads,
                    preferDirectMl = preferDirectMl
                )
                usedProvider = engine.activeExecutionProvider()
            }

            outFile.parentFile?.mkdirs()
            val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
            ImageIO.write(working, "png", tmp)
            if (outFile.exists()) outFile.delete()
            tmp.renameTo(outFile)

            EnhancementResult(
                outputFile = outFile,
                modelName = modelLabel,
                executionProvider = usedProvider,
                originalWidth = origW,
                originalHeight = origH,
                enhancedWidth = working.width,
                enhancedHeight = working.height,
                descreenedApplied = descreen,
                inferenceMs = System.currentTimeMillis() - t0
            )
        }
    }

    suspend fun preprocessBytesIfNeeded(
        imageBytes: ByteArray,
        descreen: Boolean,
        denoiseModelId: String?,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): ByteArray {
        if (!descreen && denoiseModelId == null) return imageBytes
        val res = enhancePage(
            pageKey = "prep_${hashKey(imageBytes.size.toString() + "_" + imageBytes.take(64).joinToString(","))}",
            imageBytes = imageBytes,
            modelId = denoiseModelId,
            descreen = descreen,
            cpuThreads = cpuThreads,
            preferDirectMl = preferDirectMl,
            maxOutputLongSide = 2048
        ).getOrNull() ?: return imageBytes
        return runCatching { res.outputFile.readBytes() }.getOrDefault(imageBytes)
    }

    private fun runTiledOnnxEnhancement(
        engine: EnhancementEngine,
        modelFile: File,
        src: BufferedImage,
        scale: Int,
        tileSize: Int,
        overlap: Int,
        cpuThreads: Int,
        preferDirectMl: Boolean
    ): BufferedImage {
        val inW = src.width
        val inH = src.height
        val outW = inW * scale
        val outH = inH * scale
        val inPixels = src.getRGB(0, 0, inW, inH, null, 0, inW)

        val accumR = FloatArray(outW * outH)
        val accumG = FloatArray(outW * outH)
        val accumB = FloatArray(outW * outH)
        val accumWeight = FloatArray(outW * outH)

        val step = (tileSize - overlap * 2).coerceAtLeast(64)
        var y0 = 0
        while (y0 < inH) {
            val th = minOf(tileSize, inH - y0)
            // Align tile dimensions to multiples of 8 for strict architecture compatibility
            val alignedH = (((th + 7) / 8) * 8).coerceAtLeast(16)
            var x0 = 0
            while (x0 < inW) {
                val tw = minOf(tileSize, inW - x0)
                val alignedW = (((tw + 7) / 8) * 8).coerceAtLeast(16)
                val plane = alignedW * alignedH
                val tensor = FloatArray(3 * plane)

                for (ty in 0 until alignedH) {
                    val sy = (y0 + minOf(ty, th - 1)).coerceIn(0, inH - 1)
                    val sRow = sy * inW
                    val dRow = ty * alignedW
                    for (tx in 0 until alignedW) {
                        val sx = (x0 + minOf(tx, tw - 1)).coerceIn(0, inW - 1)
                        val px = inPixels[sRow + sx]
                        val idx = dRow + tx
                        tensor[idx] = ((px ushr 16) and 0xFF) / 255f
                        tensor[plane + idx] = ((px ushr 8) and 0xFF) / 255f
                        tensor[2 * plane + idx] = (px and 0xFF) / 255f
                    }
                }

                val (outData, outShape) = engine.runTileInference(
                    modelFile = modelFile,
                    inputRgbNchw = tensor,
                    tileWidth = alignedW,
                    tileHeight = alignedH,
                    cpuThreads = cpuThreads,
                    preferDirectMl = preferDirectMl
                )
                val modelOutH = if (outShape.size >= 4) outShape[2].toInt() else alignedH * scale
                val modelOutW = if (outShape.size >= 4) outShape[3].toInt() else alignedW * scale
                val modelPlane = modelOutW * modelOutH
                val effScaleX = modelOutW.toFloat() / alignedW.toFloat()
                val effScaleY = modelOutH.toFloat() / alignedH.toFloat()

                val validOutW = (tw * effScaleX).toInt().coerceAtMost(outW - x0 * scale)
                val validOutH = (th * effScaleY).toInt().coerceAtMost(outH - y0 * scale)
                val fadeX = (overlap * effScaleX).coerceAtLeast(1f)
                val fadeY = (overlap * effScaleY).coerceAtLeast(1f)

                for (oy in 0 until validOutH) {
                    val gy = y0 * scale + oy
                    if (gy >= outH) break
                    val wy = when {
                        y0 > 0 && oy < fadeY -> (oy + 0.5f) / fadeY
                        y0 + th < inH && (validOutH - 1 - oy) < fadeY -> (validOutH - 0.5f - oy) / fadeY
                        else -> 1f
                    }.coerceIn(0.02f, 1f)
                    val sRow = oy * modelOutW
                    val dRow = gy * outW + x0 * scale
                    for (ox in 0 until validOutW) {
                        val wx = when {
                            x0 > 0 && ox < fadeX -> (ox + 0.5f) / fadeX
                            x0 + tw < inW && (validOutW - 1 - ox) < fadeX -> (validOutW - 0.5f - ox) / fadeX
                            else -> 1f
                        }.coerceIn(0.02f, 1f)
                        val w = wx * wy
                        val sIdx = sRow + ox
                        val dIdx = dRow + ox
                        accumR[dIdx] += outData[sIdx].coerceIn(0f, 1f) * w
                        accumG[dIdx] += outData[modelPlane + sIdx].coerceIn(0f, 1f) * w
                        accumB[dIdx] += outData[2 * modelPlane + sIdx].coerceIn(0f, 1f) * w
                        accumWeight[dIdx] += w
                    }
                }

                if (x0 + tw >= inW) break
                x0 += step
            }
            if (y0 + th >= inH) break
            y0 += step
        }

        val outPixels = IntArray(outW * outH)
        for (i in outPixels.indices) {
            val inv = if (accumWeight[i] > 0f) 1f / accumWeight[i] else 1f
            val r = (accumR[i] * inv * 255f).toInt().coerceIn(0, 255)
            val g = (accumG[i] * inv * 255f).toInt().coerceIn(0, 255)
            val b = (accumB[i] * inv * 255f).toInt().coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB).apply {
            setRGB(0, 0, outW, outH, outPixels, 0, outW)
        }
    }
}
