package com.margacis2.kotatsu.ai.colorization

import com.margacis2.kotatsu.companion.core.colorization.ColorizationPixelCore
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

object ColorizationImageProcessor {

    fun alignDim(value: Int, alignment: Int = 32): Int {
        if (alignment <= 1) return value
        return ceil(value.toDouble() / alignment).toInt() * alignment
    }

    data class PreparedInputs(
        val mainTensor: FloatArray,
        val mainShape: LongArray,
        val smallTensor: FloatArray?,
        val contentH: Int,
        val contentW: Int,
        val paddedH: Int,
        val paddedW: Int
    )

    fun prepareFullPageInputs(
        source: BufferedImage,
        spec: ColorizationModelSpec,
        longSide: Int,
        style: ColorizationStyle,
        customPalette: CustomPaletteConfig,
        referenceColors: List<Int> = emptyList(),
        preset: ColorizationContentPreset = ColorizationContentPreset.MANGA
    ): PreparedInputs {
        val origW = source.width
        val origH = source.height
        if (spec.adapterType == ColorizationAdapterType.SANA_DIFFUSION_INT8) {
            // Sana (run_onnx.py): shorter side 512 px, both sides multiple of 32, [-1, 1] 3-channel grayscale
            val scale = min(512.0 / min(origW, origH).toDouble(), 1280.0 / max(origW, origH).toDouble())
            val w = max(32, ((origW * scale / 32.0).roundToInt()) * 32)
            val h = max(32, ((origH * scale / 32.0).roundToInt()) * 32)
            val grayImg = resizeGrayscale(source, w, h)
            val plane = w * h
            val bw = FloatArray(3 * plane)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val v = ((grayImg.getRGB(x, y) and 0xFF) / 255.0f - 0.5f) / 0.5f
                    val idx = y * w + x
                    bw[idx] = v
                    bw[plane + idx] = v
                    bw[2 * plane + idx] = v
                }
            }
            return PreparedInputs(
                mainTensor = bw,
                mainShape = longArrayOf(1L, 3L, h.toLong(), w.toLong()),
                smallTensor = null,
                contentH = h,
                contentW = w,
                paddedH = h,
                paddedW = w
            )
        }
        val (contentW, contentH, paddedW, paddedH) = if (spec.fixedSquareSize) {
            val s = spec.defaultLongSide.coerceIn(256, 768)
            intArrayOf(s, s, s, s)
        } else {
            val scale = longSide.toDouble() / max(origW, origH).toDouble()
            val cw = max(1, (origW * scale).roundToInt())
            val ch = max(1, (origH * scale).roundToInt())
            intArrayOf(cw, ch, alignDim(cw, spec.alignmentMultiple), alignDim(ch, spec.alignmentMultiple))
        }

        val planeSize = paddedW * paddedH

        if (spec.adapterType == ColorizationAdapterType.LAB_L_MINUS1_1_TO_AB) {
            val scaled = resizeColorRgb(source, contentW, contentH)
            val lTensor = FloatArray(planeSize)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val rgb = scaled.getRGB(x, y)
                    val l = srgbToLab((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF)[0]
                    lTensor[y * paddedW + x] = (l / 50.0f) - 1.0f
                }
            }
            return PreparedInputs(
                mainTensor = lTensor,
                mainShape = longArrayOf(1L, 1L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        if (spec.adapterType == ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB) {
            val scaled = resizeColorRgb(source, contentW, contentH)
            val rgbTensor = FloatArray(3 * planeSize)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val rgb = scaled.getRGB(x, y)
                    val l = srgbToLab((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF)[0]
                    val grey = labToSrgb(l, 0f, 0f)
                    val idx = y * paddedW + x
                    rgbTensor[idx] = grey[0]
                    rgbTensor[planeSize + idx] = grey[1]
                    rgbTensor[2 * planeSize + idx] = grey[2]
                }
            }
            return PreparedInputs(
                mainTensor = rgbTensor,
                mainShape = longArrayOf(1L, 3L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        val resized = resizeGrayscale(source, contentW, contentH)

        if (spec.adapterType == ColorizationAdapterType.MANGA_LIGHT_V6_GAN ||
            spec.adapterType == ColorizationAdapterType.MANGA_LIGHT_V6_SAM
        ) {
            val lBw = FloatArray(planeSize)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val gVal = (resized.getRGB(x, y) and 0xFF) / 127.5f - 1.0f
                    lBw[y * paddedW + x] = gVal
                }
            }
            return PreparedInputs(
                mainTensor = lBw,
                mainShape = longArrayOf(1L, 1L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        if (spec.adapterType == ColorizationAdapterType.COLORUNET_GRAY_SMALL ||
            spec.adapterType == ColorizationAdapterType.COLORUNET_REF_GUIDED
        ) {
            val main = FloatArray(planeSize) { 1.0f }
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val rgb = resized.getRGB(x, y)
                    main[y * paddedW + x] = (rgb and 0xFF) / 255f
                }
            }
            val smallImg = resizeGrayscale(source, 256, 256)
            val small = FloatArray(256 * 256)
            for (y in 0 until 256) {
                for (x in 0 until 256) {
                    small[y * 256 + x] = (smallImg.getRGB(x, y) and 0xFF) / 255f
                }
            }
            return PreparedInputs(
                mainTensor = main,
                mainShape = longArrayOf(1L, 1L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = small,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        val tensor = FloatArray(5 * planeSize)
        for (i in 0 until planeSize) tensor[i] = 1.0f
        for (y in 0 until contentH) {
            for (x in 0 until contentW) {
                val rgb = resized.getRGB(x, y)
                tensor[y * paddedW + x] = (rgb and 0xFF) / 255f
            }
        }

        val hintPalette = buildHintPalette(style, preset, customPalette, referenceColors)
        if (hintPalette.isNotEmpty()) {
            val isScaledHints = spec.adapterType == ColorizationAdapterType.SKETCH_AND_HINTS_0_1
            val anchors = listOf(
                (contentW * 0.15).toInt() to (contentH * 0.12).toInt(),
                (contentW * 0.85).toInt() to (contentH * 0.15).toInt(),
                (contentW * 0.50).toInt() to (contentH * 0.35).toInt(),
                (contentW * 0.50).toInt() to (contentH * 0.65).toInt()
            )
            anchors.forEachIndexed { idx, (ax, ay) ->
                val color = hintPalette[idx % hintPalette.size]
                val r = ((color ushr 16) and 0xFF) / 255f
                val g = ((color ushr 8) and 0xFF) / 255f
                val b = (color and 0xFF) / 255f
                val hr = if (isScaledHints) (r - 0.5f) / 0.5f else r
                val hg = if (isScaledHints) (g - 0.5f) / 0.5f else g
                val hb = if (isScaledHints) (b - 0.5f) / 0.5f else b

                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val hx = (ax + dx).coerceIn(0, contentW - 1)
                        val hy = (ay + dy).coerceIn(0, contentH - 1)
                        val pIdx = hy * paddedW + hx
                        if (tensor[pIdx] > 0.25f) {
                            tensor[planeSize + pIdx] = hr
                            tensor[2 * planeSize + pIdx] = hg
                            tensor[3 * planeSize + pIdx] = hb
                            tensor[4 * planeSize + pIdx] = 1.0f
                        }
                    }
                }
            }
        }

        return PreparedInputs(
            mainTensor = tensor,
            mainShape = longArrayOf(1L, 5L, paddedH.toLong(), paddedW.toLong()),
            smallTensor = null,
            contentH = contentH,
            contentW = contentW,
            paddedH = paddedH,
            paddedW = paddedW
        )
    }

    fun decodeAndRestoreInk(
        output: FloatArray,
        prepared: PreparedInputs,
        spec: ColorizationModelSpec,
        original: BufferedImage,
        preserveLineArt: Boolean,
        style: ColorizationStyle,
        customPalette: CustomPaletteConfig,
        preset: ColorizationContentPreset = ColorizationContentPreset.MANGA
    ): BufferedImage {
        val cw = prepared.contentW
        val ch = prepared.contentH
        val pw = prepared.paddedW
        val ph = prepared.paddedH
        val planeSize = pw * ph

        if (spec.adapterType == ColorizationAdapterType.LAB_L_MINUS1_1_TO_AB ||
            spec.adapterType == ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB
        ) {
            val ow = original.width
            val oh = original.height
            val out = BufferedImage(ow, oh, BufferedImage.TYPE_INT_RGB)
            val aPlane = FloatArray(cw * ch)
            val bPlane = FloatArray(cw * ch)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    val idx = y * pw + x
                    var a = output[idx] * spec.abScale
                    var b = output[planeSize + idx] * spec.abScale
                    if (spec.adapterType == ColorizationAdapterType.DDCOLOR_LAB_RGB_TO_AB) {
                        val chroma = hypot(a, b)
                        if (chroma > spec.abMaxChroma && chroma > 0.001f) {
                            val s = spec.abMaxChroma / chroma
                            a *= s
                            b *= s
                        }
                    }
                    aPlane[y * cw + x] = a
                    bPlane[y * cw + x] = b
                }
            }

            val inkThresholdL = preset.inkFloor * 100f
            for (y in 0 until oh) {
                val fy = (y.toFloat() / max(1, oh - 1)) * (ch - 1)
                val y0 = fy.toInt().coerceIn(0, ch - 1)
                val y1 = (y0 + 1).coerceAtMost(ch - 1)
                val wy = fy - y0
                for (x in 0 until ow) {
                    val fx = (x.toFloat() / max(1, ow - 1)) * (cw - 1)
                    val x0 = fx.toInt().coerceIn(0, cw - 1)
                    val x1 = (x0 + 1).coerceAtMost(cw - 1)
                    val wx = fx - x0

                    val a00 = aPlane[y0 * cw + x0]; val a10 = aPlane[y0 * cw + x1]
                    val a01 = aPlane[y1 * cw + x0]; val a11 = aPlane[y1 * cw + x1]
                    val b00 = bPlane[y0 * cw + x0]; val b10 = bPlane[y0 * cw + x1]
                    val b01 = bPlane[y1 * cw + x0]; val b11 = bPlane[y1 * cw + x1]

                    var aVal = (a00 * (1 - wx) + a10 * wx) * (1 - wy) + (a01 * (1 - wx) + a11 * wx) * wy
                    var bVal = (b00 * (1 - wx) + b10 * wx) * (1 - wy) + (b01 * (1 - wx) + b11 * wx) * wy

                    val origRgb = original.getRGB(x, y)
                    val lOrig = srgbToLab((origRgb ushr 16) and 0xFF, (origRgb ushr 8) and 0xFF, origRgb and 0xFF)[0]

                    if (preserveLineArt && lOrig < inkThresholdL) {
                        aVal = 0f
                        bVal = 0f
                    } else if (lOrig > 94f) {
                        val fade = ((99f - lOrig) / 5f).coerceIn(0f, 1f)
                        aVal *= fade
                        bVal *= fade
                    } else if (spec.abFaintThreshold > 0f && lOrig > 80f) {
                        val c = hypot(aVal, bVal)
                        if (c < spec.abFaintThreshold) {
                            val weight = (c / spec.abFaintThreshold).coerceIn(0f, 1f)
                            aVal *= weight
                            bVal *= weight
                        }
                    }

                    val srgb = labToSrgb(lOrig, aVal, bVal)
                    val ir = (srgb[0] * 255f).roundToInt().coerceIn(0, 255)
                    val ig = (srgb[1] * 255f).roundToInt().coerceIn(0, 255)
                    val ib = (srgb[2] * 255f).roundToInt().coerceIn(0, 255)
                    out.setRGB(x, y, (ir shl 16) or (ig shl 8) or ib)
                }
            }
            return applyStyleGrading(out, style, customPalette, preset)
        }

        val isMinus1To1 = spec.adapterType == ColorizationAdapterType.SKETCH_AND_HINTS_MINUS1_1 ||
            spec.adapterType == ColorizationAdapterType.MANGA_LIGHT_V6_GAN ||
            spec.adapterType == ColorizationAdapterType.MANGA_LIGHT_V6_SAM
        val isZeroToOne = !isMinus1To1

        val lowRes = BufferedImage(cw, ch, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                val idx = y * pw + x
                val rawR = output[idx]
                val rawG = output[planeSize + idx]
                val rawB = output[2 * planeSize + idx]
                val r = (if (isZeroToOne) rawR * 255f else (rawR * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val g = (if (isZeroToOne) rawG * 255f else (rawG * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val b = (if (isZeroToOne) rawB * 255f else (rawB * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                lowRes.setRGB(x, y, (r shl 16) or (g shl 8) or b)
            }
        }

        val upscaled = BufferedImage(original.width, original.height, BufferedImage.TYPE_INT_RGB)
        val g2 = upscaled.createGraphics()
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g2.drawImage(lowRes, 0, 0, original.width, original.height, null)
        g2.dispose()

        val result = if (preserveLineArt) {
            retainInk(original, upscaled, cw, ch, preset.inkFloor)
        } else {
            upscaled
        }

        return applyStyleGrading(result, style, customPalette, preset)
    }

    private fun retainInk(
        original: BufferedImage,
        upscaledPred: BufferedImage,
        lowW: Int,
        lowH: Int,
        inkFloor: Float = 0.07f
    ): BufferedImage {
        val w = original.width
        val h = original.height
        val lowGrayImg = resizeGrayscale(original, lowW, lowH)
        val lowGrayUp = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val g = lowGrayUp.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(lowGrayImg, 0, 0, w, h, null)
        g.dispose()

        val count = w * h
        val origArr = IntArray(count)
        val predArr = IntArray(count)
        val lowArr = IntArray(count)
        original.getRGB(0, 0, w, h, origArr, 0, w)
        upscaledPred.getRGB(0, 0, w, h, predArr, 0, w)
        lowGrayUp.getRGB(0, 0, w, h, lowArr, 0, w)

        val inv255 = 1f / 255f
        for (i in 0 until count) {
            val origRgb = origArr[i]
            val gray = (0.299f * ((origRgb ushr 16) and 0xFF) +
                0.587f * ((origRgb ushr 8) and 0xFF) +
                0.114f * (origRgb and 0xFF)) * inv255

            if (gray < inkFloor) {
                val gv = (gray * 255f).roundToInt().coerceIn(0, 255)
                predArr[i] = (gv shl 16) or (gv shl 8) or gv
                continue
            }

            val lowVal = (lowArr[i] and 0xFF) * inv255
            val ratio = ((gray + 0.02f) / (lowVal + 0.02f)).coerceIn(0f, 2f)

            val pRgb = predArr[i]
            val pr = ((pRgb ushr 16) and 0xFF) * ratio
            val pg = ((pRgb ushr 8) and 0xFF) * ratio
            val pb = (pRgb and 0xFF) * ratio

            val fr = (pr + 0.5f).toInt().coerceIn(0, 255)
            val fg = (pg + 0.5f).toInt().coerceIn(0, 255)
            val fb = (pb + 0.5f).toInt().coerceIn(0, 255)
            predArr[i] = (fr shl 16) or (fg shl 8) or fb
        }
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, w, h, predArr, 0, w)
        return out
    }

    private fun applyStyleGrading(
        img: BufferedImage,
        style: ColorizationStyle,
        custom: CustomPaletteConfig,
        preset: ColorizationContentPreset = ColorizationContentPreset.MANGA
    ): BufferedImage {
        val (satMulBase, contrastMulBase, brightAdd, tempShift) = when (style) {
            ColorizationStyle.NATURAL_ANIME -> floatArrayOf(1.12f, 1.02f, 0.0f, 0.03f)
            ColorizationStyle.VIBRANT_ANIME -> floatArrayOf(1.48f, 1.12f, 0.02f, 0.04f)
            ColorizationStyle.SOFT_PASTEL -> floatArrayOf(0.75f, 0.92f, 0.05f, 0.02f)
            ColorizationStyle.CINEMATIC -> floatArrayOf(1.22f, 1.20f, -0.04f, -0.05f)
            ColorizationStyle.WATERCOLOR -> floatArrayOf(0.95f, 0.94f, 0.03f, 0.02f)
            ColorizationStyle.MANGA_PRINT -> floatArrayOf(1.25f, 1.08f, 0.0f, 0.0f)
            ColorizationStyle.DARK_FANTASY -> floatArrayOf(0.90f, 1.26f, -0.07f, -0.08f)
            ColorizationStyle.CUSTOM_PALETTE -> floatArrayOf(
                custom.saturation.coerceIn(0.2f, 2.0f),
                custom.contrast.coerceIn(0.5f, 1.8f),
                custom.brightness.coerceIn(-0.3f, 0.3f),
                custom.temperature.coerceIn(-0.4f, 0.4f) * 0.25f
            )
        }
        val satMul = (satMulBase * preset.saturationBias).coerceIn(0.35f, 2.1f)
        val contrastMul = (contrastMulBase * preset.contrastBias).coerceIn(0.6f, 1.7f)

        val w = img.width
        val h = img.height
        val count = w * h
        val px = IntArray(count)
        img.getRGB(0, 0, w, h, px, 0, w)

        val inv255 = 1f / 255f
        val posterize = style == ColorizationStyle.MANGA_PRINT
        val baseShift255 = (-0.5f * contrastMul + 0.5f + brightAdd) * 255f
        val rShift255 = baseShift255 + tempShift * 255f
        val gShift255 = baseShift255
        val bShift255 = baseShift255 - tempShift * 255f
        val neutralSat = kotlin.math.abs(satMul - 1f) < 1e-3f

        for (i in 0 until count) {
            val rgb = px[i]
            val r = (rgb ushr 16) and 0xFF
            val g = (rgb ushr 8) and 0xFF
            val b = rgb and 0xFF

            var sr: Float
            var sg: Float
            var sb: Float
            if (neutralSat || (r == g && g == b)) {
                sr = r.toFloat()
                sg = g.toFloat()
                sb = b.toFloat()
            } else {
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val delta = maxC - minC
                if (delta == 0 || maxC == 0) {
                    sr = r.toFloat()
                    sg = g.toFloat()
                    sb = b.toFloat()
                } else {
                    val effMul = if (delta * satMul > maxC) maxC.toFloat() / delta.toFloat() else satMul
                    val fMax = maxC.toFloat()
                    sr = fMax - (maxC - r) * effMul
                    sg = fMax - (maxC - g) * effMul
                    sb = fMax - (maxC - b) * effMul
                }
            }

            if (posterize) {
                var fr = (sr * inv255 - 0.5f) * contrastMul + 0.5f + brightAdd + tempShift
                var fg = (sg * inv255 - 0.5f) * contrastMul + 0.5f + brightAdd
                var fb = (sb * inv255 - 0.5f) * contrastMul + 0.5f + brightAdd - tempShift
                fr = (fr * 16f).roundToInt() / 16f
                fg = (fg * 16f).roundToInt() / 16f
                fb = (fb * 16f).roundToInt() / 16f
                val ir = (fr.coerceIn(0f, 1f) * 255f).roundToInt()
                val ig = (fg.coerceIn(0f, 1f) * 255f).roundToInt()
                val ib = (fb.coerceIn(0f, 1f) * 255f).roundToInt()
                px[i] = (ir shl 16) or (ig shl 8) or ib
            } else {
                val ir = (sr * contrastMul + rShift255 + 0.5f).toInt().coerceIn(0, 255)
                val ig = (sg * contrastMul + gShift255 + 0.5f).toInt().coerceIn(0, 255)
                val ib = (sb * contrastMul + bShift255 + 0.5f).toInt().coerceIn(0, 255)
                px[i] = (ir shl 16) or (ig shl 8) or ib
            }
        }
        img.setRGB(0, 0, w, h, px, 0, w)
        return img
    }

    private fun buildHintPalette(
        style: ColorizationStyle,
        preset: ColorizationContentPreset,
        custom: CustomPaletteConfig,
        referenceColors: List<Int>
    ): List<Int> {
        if (referenceColors.isNotEmpty()) return referenceColors
        return when (style) {
            ColorizationStyle.NATURAL_ANIME -> when (preset) {
                ColorizationContentPreset.MANHWA -> listOf(0xFF8FD3F4.toInt(), 0xFFFFD8C2.toInt(), 0xFF9BE7C4.toInt())
                ColorizationContentPreset.MANHUA -> listOf(0xFFE8B86D.toInt(), 0xFF7EC8A6.toInt(), 0xFFD97B6C.toInt())
                ColorizationContentPreset.COMICS -> listOf(0xFF42A5F5.toInt(), 0xFFFFCA28.toInt(), 0xFFEF5350.toInt())
                ColorizationContentPreset.INK_WASH -> listOf(0xFF546E7A.toInt(), 0xFF8D6E63.toInt(), 0xFF455A64.toInt())
                ColorizationContentPreset.ILLUSTRATION -> listOf(0xFFA7D8F0.toInt(), 0xFFFAD2CC.toInt(), 0xFFC8E6C9.toInt())
                else -> emptyList()
            }
            ColorizationStyle.VIBRANT_ANIME -> listOf(0xFF7EC8FF.toInt(), 0xFFFFB58A.toInt(), 0xFF66BB6A.toInt())
            ColorizationStyle.SOFT_PASTEL -> listOf(0xFFFFD6E0.toInt(), 0xFFCDE7FF.toInt(), 0xFFFFE5B4.toInt())
            ColorizationStyle.CINEMATIC -> listOf(0xFF2B4C7E.toInt(), 0xFFD9824C.toInt(), 0xFF3A5A6E.toInt())
            ColorizationStyle.WATERCOLOR -> listOf(0xFF9AD0EC.toInt(), 0xFFF2C6B4.toInt(), 0xFFA8D5BA.toInt())
            ColorizationStyle.MANGA_PRINT -> listOf(0xFF64B5F6.toInt(), 0xFFFFCC80.toInt(), 0xFFEF9A9A.toInt())
            ColorizationStyle.DARK_FANTASY -> listOf(0xFF2C2A4A.toInt(), 0xFF6E3B4B.toInt(), 0xFF1F3A4D.toInt())
            ColorizationStyle.CUSTOM_PALETTE -> listOf(
                custom.backgroundColorHex.toInt(),
                custom.hairColorHex.toInt(),
                custom.skinColorHex.toInt()
            )
        }
    }

    /**
     * sharky172/manga-light-colorizer v6_sam_encoder.onnx expects rgb_input [1, 3, 1024, 1024] RGB in [0, 1].
     */
    fun prepareMangaLightSamInput(source: BufferedImage): FloatArray {
        val scaled = resizeGrayscale(source, 1024, 1024)
        val plane = 1024 * 1024
        val tensor = FloatArray(3 * plane)
        for (y in 0 until 1024) {
            for (x in 0 until 1024) {
                val v = (scaled.getRGB(x, y) and 0xFF) / 255f
                val idx = y * 1024 + x
                tensor[idx] = v
                tensor[plane + idx] = v
                tensor[2 * plane + idx] = v
            }
        }
        return tensor
    }

    fun prepareColorUNetReferenceTensor(refFile: File): FloatArray? {
        if (!refFile.exists()) return null
        val img = runCatching { ImageIO.read(refFile) }.getOrNull() ?: return null
        val scaled = BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB)
        val g = scaled.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, 256, 256, null)
        g.dispose()
        val plane = 256 * 256
        val tensor = FloatArray(3 * plane)
        for (y in 0 until 256) {
            for (x in 0 until 256) {
                val rgb = scaled.getRGB(x, y)
                val idx = y * 256 + x
                tensor[idx] = ((rgb ushr 16) and 0xFF) / 255f
                tensor[plane + idx] = ((rgb ushr 8) and 0xFF) / 255f
                tensor[2 * plane + idx] = (rgb and 0xFF) / 255f
            }
        }
        return tensor
    }

    /**
     * Exact closed tag vocabulary indices (1-based; 0 = <null>) from masterofaudio2077/sana-manga-coloring-onnx-int8/run_onnx.py.
     * Order: [mood, time_of_day, lighting, saturation, palette]
     */
    fun sanaTagIdsFor(
        style: ColorizationStyle,
        preset: ColorizationContentPreset,
        custom: CustomPaletteConfig
    ): LongArray {
        val moodCalm = 1L
        val moodAction = 5L
        val moodNostalgic = 8L
        val moodMysterious = 9L
        val moodDramatic = 12L

        val todMorning = 1L
        val todDay = 3L
        val todEvening = 4L
        val todNight = 5L

        val lightSoftDiffuse = 1L
        val lightNeutral = 3L
        val lightStrongContrast = 4L
        val lightFlatGrayBlue = 5L
        val lightCoolBlue = 8L

        val satMuted = 1L
        val satModerate = 2L
        val satVivid = 3L

        val palSoftPastel = 3L
        val palDeepTealOrange = 5L
        val palPurpleMidnight = 8L
        val palBrightPrimary = 10L
        val palBrightRby = 11L
        val palFreshGreensSky = 16L

        return when (style) {
            ColorizationStyle.NATURAL_ANIME -> when (preset) {
                ColorizationContentPreset.MANHWA -> longArrayOf(0L, todDay, lightSoftDiffuse, satModerate, 0L)
                ColorizationContentPreset.MANHUA -> longArrayOf(0L, todDay, lightSoftDiffuse, satVivid, 0L)
                ColorizationContentPreset.COMICS -> longArrayOf(moodAction, todDay, lightStrongContrast, satVivid, 0L)
                ColorizationContentPreset.INK_WASH -> longArrayOf(moodCalm, 0L, lightFlatGrayBlue, satMuted, 0L)
                else -> longArrayOf(0L, 0L, 0L, satModerate, 0L)
            }
            ColorizationStyle.VIBRANT_ANIME -> longArrayOf(moodAction, todDay, lightStrongContrast, satVivid, palBrightPrimary)
            ColorizationStyle.SOFT_PASTEL -> longArrayOf(moodCalm, todMorning, lightSoftDiffuse, satMuted, palSoftPastel)
            ColorizationStyle.CINEMATIC -> longArrayOf(moodDramatic, todEvening, lightStrongContrast, satModerate, palDeepTealOrange)
            ColorizationStyle.WATERCOLOR -> longArrayOf(moodNostalgic, todMorning, lightSoftDiffuse, satMuted, palFreshGreensSky)
            ColorizationStyle.MANGA_PRINT -> longArrayOf(0L, todDay, lightNeutral, satVivid, palBrightRby)
            ColorizationStyle.DARK_FANTASY -> longArrayOf(moodMysterious, todNight, lightCoolBlue, satModerate, palPurpleMidnight)
            ColorizationStyle.CUSTOM_PALETTE -> longArrayOf(
                0L,
                0L,
                0L,
                when {
                    custom.saturation > 1.15f -> satVivid
                    custom.saturation < 0.85f -> satMuted
                    else -> satModerate
                },
                0L
            )
        }
    }

    fun extractReferenceColors(refFile: File): List<Int> {
        if (!refFile.exists()) return emptyList()
        val img = runCatching { ImageIO.read(refFile) }.getOrNull() ?: return emptyList()
        val scaled = BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB)
        val g = scaled.createGraphics()
        g.drawImage(img, 0, 0, 16, 16, null)
        g.dispose()
        val hsb = FloatArray(3)
        val colorful = mutableListOf<Int>()
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                val rgb = scaled.getRGB(x, y)
                Color.RGBtoHSB((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF, hsb)
                if (hsb[1] > 0.18f && hsb[2] > 0.15f && hsb[2] < 0.95f) {
                    colorful.add(rgb)
                }
            }
        }
        return if (colorful.isEmpty()) emptyList() else colorful.take(4)
    }

    fun analyzeSourcePage(original: BufferedImage): ColorizationPixelCore.SourcePageAnalysis {
        val w = original.width
        val h = original.height
        val argb = IntArray(w * h)
        original.getRGB(0, 0, w, h, argb, 0, w)
        return ColorizationPixelCore.analyzeSourcePage(argb, w, h)
    }

    fun computeDiagnostics(
        original: BufferedImage,
        generated: BufferedImage,
        modelName: String,
        styleName: String,
        presetName: String = "Manga",
        executionProvider: String,
        processedW: Int,
        processedH: Int,
        inputShape: LongArray,
        outputShape: LongArray,
        inferenceMs: Long
    ): ColorizationDiagnostics {
        val w = min(original.width, generated.width)
        val h = min(original.height, generated.height)
        val step = max(1, min(w, h) / 256)
        var samples = 0L
        var changed = 0L
        var colored = 0L
        var oR = 0L; var oG = 0L; var oB = 0L
        var gR = 0L; var gG = 0L; var gB = 0L

        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val o = original.getRGB(x, y)
                val g = generated.getRGB(x, y)
                val or = (o ushr 16) and 0xFF; val og = (o ushr 8) and 0xFF; val ob = o and 0xFF
                val gr = (g ushr 16) and 0xFF; val gg = (g ushr 8) and 0xFF; val gb = g and 0xFF
                oR += or; oG += og; oB += ob
                gR += gr; gG += gg; gB += gb
                if (abs(gr - gg) > 8 || abs(gg - gb) > 8 || abs(gr - gb) > 8) colored++
                if (abs(gr - or) + abs(gg - og) + abs(gb - ob) > 15) changed++
                samples++
                x += step
            }
            y += step
        }
        val denom = samples.coerceAtLeast(1L).toFloat()
        return ColorizationDiagnostics(
            modelName = modelName,
            styleName = styleName,
            presetName = presetName,
            executionProvider = executionProvider,
            originalWidth = original.width,
            originalHeight = original.height,
            processedWidth = processedW,
            processedHeight = processedH,
            inputShape = inputShape.toList().toString(),
            outputShape = outputShape.toList().toString(),
            origAvgRgb = "(${oR / samples}, ${oG / samples}, ${oB / samples})",
            genAvgRgb = "(${gR / samples}, ${gG / samples}, ${gB / samples})",
            changedPixelPercent = (changed * 100f) / denom,
            coloredPixelPercent = (colored * 100f) / denom,
            inferenceMs = inferenceMs
        )
    }

    private fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    private fun linearToSrgb(c: Float): Float {
        val v = c.coerceAtLeast(0f)
        val out = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f
        return out.coerceIn(0f, 1f)
    }

    fun srgbToLab(r255: Int, g255: Int, b255: Int): FloatArray {
        val rl = srgbToLinear(r255 / 255f)
        val gl = srgbToLinear(g255 / 255f)
        val bl = srgbToLinear(b255 / 255f)
        val x = (0.4124564f * rl + 0.3575761f * gl + 0.1804375f * bl) / 0.95047f
        val y = (0.2126729f * rl + 0.7151522f * gl + 0.0721750f * bl)
        val z = (0.0193339f * rl + 0.1191920f * gl + 0.9503041f * bl) / 1.08883f
        val fx = if (x > 0.008856f) cbrt(x.toDouble()).toFloat() else (7.787f * x + 16f / 116f)
        val fy = if (y > 0.008856f) cbrt(y.toDouble()).toFloat() else (7.787f * y + 16f / 116f)
        val fz = if (z > 0.008856f) cbrt(z.toDouble()).toFloat() else (7.787f * z + 16f / 116f)
        return floatArrayOf(116f * fy - 16f, 500f * (fx - fy), 200f * (fy - fz))
    }

    fun labToSrgb(l: Float, a: Float, b: Float): FloatArray {
        val fy = (l + 16f) / 116f
        val fx = fy + a / 500f
        val fz = fy - b / 200f
        val xr = if (fx > 0.206893f) fx * fx * fx else (fx - 16f / 116f) / 7.787f
        val yr = if (fy > 0.206893f) fy * fy * fy else (fy - 16f / 116f) / 7.787f
        val zr = if (fz > 0.206893f) fz * fz * fz else (fz - 16f / 116f) / 7.787f
        val x = 0.95047f * xr
        val y = yr
        val z = 1.08883f * zr
        val rl = 3.2404542f * x - 1.5371385f * y - 0.4985314f * z
        val gl = -0.9692660f * x + 1.8760108f * y + 0.0415560f * z
        val bl = 0.0556434f * x - 0.2040259f * y + 1.0572252f * z
        return floatArrayOf(linearToSrgb(rl), linearToSrgb(gl), linearToSrgb(bl))
    }

    private fun resizeColorRgb(src: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    private fun resizeGrayscale(src: BufferedImage, w: Int, h: Int): BufferedImage {
        val out = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }
}
