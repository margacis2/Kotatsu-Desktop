package com.margacis2.kotatsu.companion.core.colorization

import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure Kotlin ARGB-pixel colorization pre/post-processor shared by Desktop (BufferedImage) and Android (Bitmap).
 * Contains zero `java.awt` or `android.graphics` imports so both platforms produce identical ONNX outputs.
 */
object ColorizationPixelCore {

    data class PreparedPixelInputs(
        val mainTensor: FloatArray,
        val mainShape: LongArray,
        val smallTensor: FloatArray?,
        val contentH: Int,
        val contentW: Int,
        val paddedH: Int,
        val paddedW: Int
    )

    fun alignDim(value: Int, alignment: Int = 32): Int {
        if (alignment <= 1) return value
        return ceil(value.toDouble() / alignment).toInt() * alignment
    }

    fun prepareInputs(
        argbPixels: IntArray,
        origW: Int,
        origH: Int,
        spec: SharedModelSpec,
        longSide: Int,
        style: SharedColorStyle,
        customPalette: SharedCustomPalette,
        referenceColors: List<Int> = emptyList(),
        preset: SharedContentPreset = SharedContentPreset.MANGA
    ): PreparedPixelInputs {
        if (spec.adapterType == SharedAdapterType.SANA_DIFFUSION_INT8) {
            val maxLong = min(longSide.toDouble(), 1280.0).coerceAtLeast(384.0)
            val scale = min(512.0 / min(origW, origH).toDouble(), maxLong / max(origW, origH).toDouble())
            val w = max(32, ((origW * scale / 32.0).roundToInt()) * 32)
            val h = max(32, ((origH * scale / 32.0).roundToInt()) * 32)
            val scaledSana = resizeBilinearArgb(argbPixels, origW, origH, w, h)
            val plane = w * h
            val bw = FloatArray(3 * plane)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val v = (luminance255(scaledSana[y * w + x]) / 255.0f - 0.5f) / 0.5f
                    val idx = y * w + x
                    bw[idx] = v
                    bw[plane + idx] = v
                    bw[2 * plane + idx] = v
                }
            }
            return PreparedPixelInputs(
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
        val scaledArgb = resizeBilinearArgb(argbPixels, origW, origH, contentW, contentH)

        if (spec.adapterType == SharedAdapterType.LAB_L_MINUS1_1_TO_AB) {
            val lTensor = FloatArray(planeSize)
            val labTmp = FloatArray(3)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val rgb = scaledArgb[y * contentW + x]
                    srgbToLabInto((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF, labTmp)
                    lTensor[y * paddedW + x] = (labTmp[0] / 50.0f) - 1.0f
                }
            }
            return PreparedPixelInputs(
                mainTensor = lTensor,
                mainShape = longArrayOf(1L, 1L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        if (spec.adapterType == SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB) {
            val rgbTensor = FloatArray(3 * planeSize)
            val labTmp = FloatArray(3)
            val srgbTmp = FloatArray(3)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val rgb = scaledArgb[y * contentW + x]
                    srgbToLabInto((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF, labTmp)
                    labToSrgbInto(labTmp[0], 0f, 0f, srgbTmp)
                    val idx = y * paddedW + x
                    rgbTensor[idx] = srgbTmp[0]
                    rgbTensor[planeSize + idx] = srgbTmp[1]
                    rgbTensor[2 * planeSize + idx] = srgbTmp[2]
                }
            }
            return PreparedPixelInputs(
                mainTensor = rgbTensor,
                mainShape = longArrayOf(1L, 3L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        if (spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_GAN ||
            spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_SAM
        ) {
            val lBw = FloatArray(planeSize)
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    val gVal = luminance255(scaledArgb[y * contentW + x]) / 127.5f - 1.0f
                    lBw[y * paddedW + x] = gVal
                }
            }
            return PreparedPixelInputs(
                mainTensor = lBw,
                mainShape = longArrayOf(1L, 1L, paddedH.toLong(), paddedW.toLong()),
                smallTensor = null,
                contentH = contentH,
                contentW = contentW,
                paddedH = paddedH,
                paddedW = paddedW
            )
        }

        if (spec.adapterType == SharedAdapterType.COLORUNET_GRAY_SMALL ||
            spec.adapterType == SharedAdapterType.COLORUNET_REF_GUIDED
        ) {
            val main = FloatArray(planeSize) { 1.0f }
            for (y in 0 until contentH) {
                for (x in 0 until contentW) {
                    main[y * paddedW + x] = luminance255(scaledArgb[y * contentW + x]) / 255f
                }
            }
            val smallImg = resizeBilinearArgb(argbPixels, origW, origH, 256, 256)
            val small = FloatArray(256 * 256) { i -> luminance255(smallImg[i]) / 255f }
            return PreparedPixelInputs(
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
                tensor[y * paddedW + x] = luminance255(scaledArgb[y * contentW + x]) / 255f
            }
        }

        val hintPalette = buildHintPalette(style, preset, customPalette, referenceColors)
        if (hintPalette.isNotEmpty()) {
            val isScaledHints = spec.adapterType == SharedAdapterType.SKETCH_AND_HINTS_0_1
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

        return PreparedPixelInputs(
            mainTensor = tensor,
            mainShape = longArrayOf(1L, 5L, paddedH.toLong(), paddedW.toLong()),
            smallTensor = null,
            contentH = contentH,
            contentW = contentW,
            paddedH = paddedH,
            paddedW = paddedW
        )
    }

    fun prepareMangaLightSamInput(argbPixels: IntArray, origW: Int, origH: Int): FloatArray {
        val scaled = resizeBilinearArgb(argbPixels, origW, origH, 1024, 1024)
        val plane = 1024 * 1024
        val tensor = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val v = luminance255(scaled[i]) / 255f
            tensor[i] = v
            tensor[plane + i] = v
            tensor[2 * plane + i] = v
        }
        return tensor
    }

    fun prepareColorUNetReferenceTensorFromArgb(argbPixels: IntArray, origW: Int, origH: Int): FloatArray? {
        if (origW <= 0 || origH <= 0 || argbPixels.isEmpty()) return null
        val scaled = resizeBilinearArgb(argbPixels, origW, origH, 256, 256)
        val plane = 256 * 256
        val tensor = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val rgb = scaled[i]
            tensor[i] = ((rgb ushr 16) and 0xFF) / 255f
            tensor[plane + i] = ((rgb ushr 8) and 0xFF) / 255f
            tensor[2 * plane + i] = (rgb and 0xFF) / 255f
        }
        return tensor
    }

    fun extractReferenceColorsFromArgb(argbPixels: IntArray, origW: Int, origH: Int): List<Int> {
        if (origW <= 0 || origH <= 0 || argbPixels.isEmpty()) return emptyList()
        val scaled = resizeBilinearArgb(argbPixels, origW, origH, 16, 16)
        val hsv = FloatArray(3)
        val colorful = mutableListOf<Int>()
        for (rgb in scaled) {
            rgbToHsv((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF, hsv)
            if (hsv[1] > 0.18f && hsv[2] > 0.15f && hsv[2] < 0.95f) {
                colorful.add(rgb)
            }
        }
        return if (colorful.isEmpty()) emptyList() else colorful.take(4)
    }

    fun sanaTagIdsFor(
        style: SharedColorStyle,
        preset: SharedContentPreset,
        custom: SharedCustomPalette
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
            SharedColorStyle.NATURAL_ANIME -> when (preset) {
                SharedContentPreset.MANHWA -> longArrayOf(0L, todDay, lightSoftDiffuse, satModerate, 0L)
                SharedContentPreset.MANHUA -> longArrayOf(0L, todDay, lightSoftDiffuse, satVivid, 0L)
                SharedContentPreset.COMICS -> longArrayOf(moodAction, todDay, lightStrongContrast, satVivid, 0L)
                SharedContentPreset.INK_WASH -> longArrayOf(moodCalm, 0L, lightFlatGrayBlue, satMuted, 0L)
                else -> longArrayOf(0L, 0L, 0L, satModerate, 0L)
            }
            SharedColorStyle.VIBRANT_ANIME -> longArrayOf(moodAction, todDay, lightStrongContrast, satVivid, palBrightPrimary)
            SharedColorStyle.SOFT_PASTEL -> longArrayOf(moodCalm, todMorning, lightSoftDiffuse, satMuted, palSoftPastel)
            SharedColorStyle.CINEMATIC -> longArrayOf(moodDramatic, todEvening, lightStrongContrast, satModerate, palDeepTealOrange)
            SharedColorStyle.WATERCOLOR -> longArrayOf(moodNostalgic, todMorning, lightSoftDiffuse, satMuted, palFreshGreensSky)
            SharedColorStyle.MANGA_PRINT -> longArrayOf(0L, todDay, lightNeutral, satVivid, palBrightRby)
            SharedColorStyle.DARK_FANTASY -> longArrayOf(moodMysterious, todNight, lightCoolBlue, satModerate, palPurpleMidnight)
            SharedColorStyle.CUSTOM_PALETTE -> longArrayOf(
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

    fun floatToFloat16(value: Float): Short {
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
            return (sign or ((valBits - 0x38800000) ushr 13)).toShort()
        }
        if (valBits < 0x33000000) return sign.toShort()
        valBits = (bits and 0x7FFFFFFF) ushr 23
        return (sign or (((bits and 0x7FFFFF) or 0x800000) + (0x800000 ushr (valBits - 102)) ushr (126 - valBits))).toShort()
    }

    fun float16ToFloat(h: Short): Float {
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

    fun decodeAndRestoreInk(
        output: FloatArray,
        prepared: PreparedPixelInputs,
        spec: SharedModelSpec,
        origArgb: IntArray,
        origW: Int,
        origH: Int,
        preserveLineArt: Boolean,
        style: SharedColorStyle,
        customPalette: SharedCustomPalette,
        preset: SharedContentPreset = SharedContentPreset.MANGA
    ): IntArray {
        val cw = prepared.contentW
        val ch = prepared.contentH
        val pw = prepared.paddedW
        val planeSize = pw * prepared.paddedH

        if (spec.adapterType == SharedAdapterType.LAB_L_MINUS1_1_TO_AB ||
            spec.adapterType == SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB
        ) {
            val out = IntArray(origW * origH)
            val aPlane = FloatArray(cw * ch)
            val bPlane = FloatArray(cw * ch)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    val idx = y * pw + x
                    var a = output[idx] * spec.abScale
                    var b = output[planeSize + idx] * spec.abScale
                    if (spec.adapterType == SharedAdapterType.DDCOLOR_LAB_RGB_TO_AB) {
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
            val labTmp = FloatArray(3)
            val srgbTmp = FloatArray(3)
            val x0Arr = IntArray(origW)
            val x1Arr = IntArray(origW)
            val wxArr = FloatArray(origW)
            val denomX = max(1, origW - 1).toFloat()
            val maxCx = cw - 1
            for (x in 0 until origW) {
                val fx = (x / denomX) * maxCx
                val x0 = fx.toInt().coerceIn(0, maxCx)
                x0Arr[x] = x0
                x1Arr[x] = (x0 + 1).coerceAtMost(maxCx)
                wxArr[x] = fx - x0
            }
            val denomY = max(1, origH - 1).toFloat()
            val maxCy = ch - 1
            for (y in 0 until origH) {
                val fy = (y / denomY) * maxCy
                val y0 = fy.toInt().coerceIn(0, maxCy)
                val y1 = (y0 + 1).coerceAtMost(maxCy)
                val wy = fy - y0
                val rowY0 = y0 * cw
                val rowY1 = y1 * cw
                val rowOut = y * origW
                val invWy = 1f - wy
                for (x in 0 until origW) {
                    val x0 = x0Arr[x]; val x1 = x1Arr[x]
                    val wx = wxArr[x]; val invWx = 1f - wx

                    var aVal = (aPlane[rowY0 + x0] * invWx + aPlane[rowY0 + x1] * wx) * invWy +
                        (aPlane[rowY1 + x0] * invWx + aPlane[rowY1 + x1] * wx) * wy
                    var bVal = (bPlane[rowY0 + x0] * invWx + bPlane[rowY0 + x1] * wx) * invWy +
                        (bPlane[rowY1 + x0] * invWx + bPlane[rowY1 + x1] * wx) * wy

                    val origRgb = origArgb[rowOut + x]
                    srgbToLabInto((origRgb ushr 16) and 0xFF, (origRgb ushr 8) and 0xFF, origRgb and 0xFF, labTmp)
                    val lOrig = labTmp[0]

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

                    labToSrgbInto(lOrig, aVal, bVal, srgbTmp)
                    val ir = (srgbTmp[0] * 255f).roundToInt().coerceIn(0, 255)
                    val ig = (srgbTmp[1] * 255f).roundToInt().coerceIn(0, 255)
                    val ib = (srgbTmp[2] * 255f).roundToInt().coerceIn(0, 255)
                    out[rowOut + x] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
                }
            }
            return applyStyleGrading(out, origW, origH, style, customPalette, preset)
        }

        val isMinus1To1 = spec.adapterType == SharedAdapterType.SKETCH_AND_HINTS_MINUS1_1 ||
            spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_GAN ||
            spec.adapterType == SharedAdapterType.MANGA_LIGHT_V6_SAM
        val isZeroToOne = !isMinus1To1

        val lowRes = IntArray(cw * ch)
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                val idx = y * pw + x
                val rawR = output[idx]
                val rawG = output[planeSize + idx]
                val rawB = output[2 * planeSize + idx]
                val r = (if (isZeroToOne) rawR * 255f else (rawR * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val g = (if (isZeroToOne) rawG * 255f else (rawG * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val b = (if (isZeroToOne) rawB * 255f else (rawB * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                lowRes[y * cw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val out = resizeBilinearArgb(lowRes, cw, ch, origW, origH)
        if (preserveLineArt) {
            retainInkInPlace(origArgb, out, origW, origH, cw, ch, preset.inkFloor)
        }
        return applyStyleGrading(out, origW, origH, style, customPalette, preset)
    }

    private fun retainInkInPlace(
        origArgb: IntArray,
        targetArgb: IntArray,
        w: Int,
        h: Int,
        lowW: Int,
        lowH: Int,
        inkFloor: Float
    ) {
        val lowLuma = FloatArray(lowW * lowH)
        val x0Down = IntArray(lowW)
        val x1Down = IntArray(lowW)
        val wxDown = FloatArray(lowW)
        val denomLowX = max(1, lowW - 1).toFloat()
        val maxSrcX = w - 1
        for (x in 0 until lowW) {
            val fx = (x / denomLowX) * maxSrcX
            val x0 = fx.toInt().coerceIn(0, maxSrcX)
            x0Down[x] = x0
            x1Down[x] = (x0 + 1).coerceAtMost(maxSrcX)
            wxDown[x] = fx - x0
        }
        val denomLowY = max(1, lowH - 1).toFloat()
        val maxSrcY = h - 1
        for (y in 0 until lowH) {
            val fy = (y / denomLowY) * maxSrcY
            val y0 = fy.toInt().coerceIn(0, maxSrcY)
            val y1 = (y0 + 1).coerceAtMost(maxSrcY)
            val wy = fy - y0
            val invWy = 1f - wy
            val row0 = y0 * w
            val row1 = y1 * w
            val dstRow = y * lowW
            for (x in 0 until lowW) {
                val x0 = x0Down[x]; val x1 = x1Down[x]
                val wx = wxDown[x]; val invWx = 1f - wx
                val l00 = luma01(origArgb[row0 + x0])
                val l10 = luma01(origArgb[row0 + x1])
                val l01 = luma01(origArgb[row1 + x0])
                val l11 = luma01(origArgb[row1 + x1])
                lowLuma[dstRow + x] = (l00 * invWx + l10 * wx) * invWy + (l01 * invWx + l11 * wx) * wy
            }
        }

        val x0Up = IntArray(w)
        val x1Up = IntArray(w)
        val wxUp = FloatArray(w)
        val denomUpX = max(1, w - 1).toFloat()
        val maxLowX = lowW - 1
        for (x in 0 until w) {
            val fx = (x / denomUpX) * maxLowX
            val x0 = fx.toInt().coerceIn(0, maxLowX)
            x0Up[x] = x0
            x1Up[x] = (x0 + 1).coerceAtMost(maxLowX)
            wxUp[x] = fx - x0
        }
        val denomUpY = max(1, h - 1).toFloat()
        val maxLowY = lowH - 1
        for (y in 0 until h) {
            val fy = (y / denomUpY) * maxLowY
            val y0 = fy.toInt().coerceIn(0, maxLowY)
            val y1 = (y0 + 1).coerceAtMost(maxLowY)
            val wy = fy - y0
            val invWy = 1f - wy
            val row0 = y0 * lowW
            val row1 = y1 * lowW
            val rowPix = y * w
            for (x in 0 until w) {
                val idx = rowPix + x
                val origRgb = origArgb[idx]
                val or = ((origRgb ushr 16) and 0xFF) / 255f
                val og = ((origRgb ushr 8) and 0xFF) / 255f
                val ob = (origRgb and 0xFF) / 255f
                val gray = 0.299f * or + 0.587f * og + 0.114f * ob

                if (gray < inkFloor) {
                    val gv = (gray * 255f).roundToInt().coerceIn(0, 255)
                    targetArgb[idx] = (0xFF shl 24) or (gv shl 16) or (gv shl 8) or gv
                    continue
                }

                val x0 = x0Up[x]; val x1 = x1Up[x]
                val wx = wxUp[x]; val invWx = 1f - wx
                val lowVal = (lowLuma[row0 + x0] * invWx + lowLuma[row0 + x1] * wx) * invWy +
                    (lowLuma[row1 + x0] * invWx + lowLuma[row1 + x1] * wx) * wy
                val ratio = ((gray + 0.02f) / (lowVal + 0.02f)).coerceIn(0f, 2f)

                val pRgb = targetArgb[idx]
                val pr = ((pRgb ushr 16) and 0xFF) / 255f
                val pg = ((pRgb ushr 8) and 0xFF) / 255f
                val pb = (pRgb and 0xFF) / 255f

                val ir = ((pr * ratio).coerceIn(0f, 1f) * 255f).roundToInt()
                val ig = ((pg * ratio).coerceIn(0f, 1f) * 255f).roundToInt()
                val ib = ((pb * ratio).coerceIn(0f, 1f) * 255f).roundToInt()
                targetArgb[idx] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
        }
    }

    private fun luma01(rgb: Int): Float =
        (0.299f * ((rgb ushr 16) and 0xFF) + 0.587f * ((rgb ushr 8) and 0xFF) + 0.114f * (rgb and 0xFF)) / 255f

    fun applyStyleGrading(
        pixels: IntArray,
        w: Int,
        h: Int,
        style: SharedColorStyle,
        custom: SharedCustomPalette,
        preset: SharedContentPreset
    ): IntArray {
        val (satMulBase, contrastMulBase, brightAdd, tempShift) = when (style) {
            SharedColorStyle.NATURAL_ANIME -> floatArrayOf(1.12f, 1.02f, 0.0f, 0.03f)
            SharedColorStyle.VIBRANT_ANIME -> floatArrayOf(1.48f, 1.12f, 0.02f, 0.04f)
            SharedColorStyle.SOFT_PASTEL -> floatArrayOf(0.75f, 0.92f, 0.05f, 0.02f)
            SharedColorStyle.CINEMATIC -> floatArrayOf(1.22f, 1.20f, -0.04f, -0.05f)
            SharedColorStyle.WATERCOLOR -> floatArrayOf(0.95f, 0.94f, 0.03f, 0.02f)
            SharedColorStyle.MANGA_PRINT -> floatArrayOf(1.25f, 1.08f, 0.0f, 0.0f)
            SharedColorStyle.DARK_FANTASY -> floatArrayOf(0.90f, 1.26f, -0.07f, -0.08f)
            SharedColorStyle.CUSTOM_PALETTE -> floatArrayOf(
                custom.saturation.coerceIn(0.2f, 2.0f),
                custom.contrast.coerceIn(0.5f, 1.8f),
                custom.brightness.coerceIn(-0.3f, 0.3f),
                custom.temperature.coerceIn(-0.4f, 0.4f) * 0.25f
            )
        }
        val satMul = (satMulBase * preset.saturationBias).coerceIn(0.35f, 2.1f)
        val contrastMul = (contrastMulBase * preset.contrastBias).coerceIn(0.6f, 1.7f)

        val inv255 = 1f / 255f
        val posterize = style == SharedColorStyle.MANGA_PRINT
        val baseShift255 = (-0.5f * contrastMul + 0.5f + brightAdd) * 255f
        val rShift255 = baseShift255 + tempShift * 255f
        val gShift255 = baseShift255
        val bShift255 = baseShift255 - tempShift * 255f
        val neutralSat = kotlin.math.abs(satMul - 1f) < 1e-3f

        val count = min(pixels.size, w * h)
        for (i in 0 until count) {
            val rgb = pixels[i]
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
                // Exact algebraic equivalent of HSV saturation scaling S' = min(1, S * satMul):
                // keeps H & V identical without per-pixel rgbToHsv/hsvToRgb branching.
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
                pixels[i] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            } else {
                val ir = (sr * contrastMul + rShift255 + 0.5f).toInt().coerceIn(0, 255)
                val ig = (sg * contrastMul + gShift255 + 0.5f).toInt().coerceIn(0, 255)
                val ib = (sb * contrastMul + bShift255 + 0.5f).toInt().coerceIn(0, 255)
                pixels[i] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
        }
        return pixels
    }

    data class SourcePageAnalysis(
        val isBlankOrUniform: Boolean,
        val isAlreadyColored: Boolean,
        val nearWhiteFraction: Float,
        val nearBlackFraction: Float
    )

    fun analyzeSourcePage(argbPixels: IntArray, w: Int, h: Int): SourcePageAnalysis {
        if (w <= 0 || h <= 0 || argbPixels.isEmpty()) {
            return SourcePageAnalysis(isBlankOrUniform = true, isAlreadyColored = false, nearWhiteFraction = 1f, nearBlackFraction = 0f)
        }
        val step = max(1, min(w, h) / 256)
        var samples = 0L
        var nearWhite = 0L
        var nearBlack = 0L
        var colored = 0L
        var midOrEdge = 0L

        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = argbPixels[y * w + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = (r * 30 + g * 59 + b * 11) / 100
                if (r >= 242 && g >= 242 && b >= 242) nearWhite++
                else if (r <= 18 && g <= 18 && b <= 18) nearBlack++
                else midOrEdge++

                if (abs(r - g) > 8 || abs(g - b) > 8 || abs(r - b) > 8) colored++

                if (x + step < w) {
                    val nx = argbPixels[y * w + x + step]
                    val nr = (nx ushr 16) and 0xFF
                    val ng = (nx ushr 8) and 0xFF
                    val nb = nx and 0xFF
                    val nLuma = (nr * 30 + ng * 59 + nb * 11) / 100
                    if (abs(luma - nLuma) > 16) midOrEdge++
                }
                samples++
                x += step
            }
            y += step
        }
        val denom = samples.coerceAtLeast(1L).toFloat()
        val whiteFrac = nearWhite / denom
        val blackFrac = nearBlack / denom
        val coloredFrac = colored / denom
        val midEdgeFrac = midOrEdge / denom
        val blank = whiteFrac >= 0.97f || blackFrac >= 0.97f || (midEdgeFrac < 0.015f && coloredFrac < 0.015f)
        return SourcePageAnalysis(
            isBlankOrUniform = blank,
            isAlreadyColored = coloredFrac >= 0.05f,
            nearWhiteFraction = whiteFrac,
            nearBlackFraction = blackFrac
        )
    }

    fun computeDiagnostics(
        origArgb: IntArray,
        genArgb: IntArray,
        w: Int,
        h: Int,
        modelName: String,
        styleName: String,
        presetName: String,
        executionProvider: String,
        processedW: Int,
        processedH: Int,
        inputShape: LongArray,
        outputShape: LongArray,
        inferenceMs: Long
    ): SharedColorizationDiagnostics {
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
                val idx = y * w + x
                val o = origArgb[idx]
                val g = genArgb[idx]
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
        return SharedColorizationDiagnostics(
            modelName = modelName,
            styleName = styleName,
            presetName = presetName,
            executionProvider = executionProvider,
            originalWidth = w,
            originalHeight = h,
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

    fun buildHintPalette(
        style: SharedColorStyle,
        preset: SharedContentPreset,
        custom: SharedCustomPalette,
        referenceColors: List<Int>
    ): List<Int> {
        if (referenceColors.isNotEmpty()) return referenceColors
        return when (style) {
            SharedColorStyle.NATURAL_ANIME -> when (preset) {
                SharedContentPreset.MANHWA -> listOf(0xFF8FD3F4.toInt(), 0xFFFFD8C2.toInt(), 0xFF9BE7C4.toInt())
                SharedContentPreset.MANHUA -> listOf(0xFFE8B86D.toInt(), 0xFF7EC8A6.toInt(), 0xFFD97B6C.toInt())
                SharedContentPreset.COMICS -> listOf(0xFF42A5F5.toInt(), 0xFFFFCA28.toInt(), 0xFFEF5350.toInt())
                SharedContentPreset.INK_WASH -> listOf(0xFF546E7A.toInt(), 0xFF8D6E63.toInt(), 0xFF455A64.toInt())
                SharedContentPreset.ILLUSTRATION -> listOf(0xFFA7D8F0.toInt(), 0xFFFAD2CC.toInt(), 0xFFC8E6C9.toInt())
                else -> emptyList()
            }
            SharedColorStyle.VIBRANT_ANIME -> listOf(0xFF7EC8FF.toInt(), 0xFFFFB58A.toInt(), 0xFF66BB6A.toInt())
            SharedColorStyle.SOFT_PASTEL -> listOf(0xFFFFD6E0.toInt(), 0xFFCDE7FF.toInt(), 0xFFFFE5B4.toInt())
            SharedColorStyle.CINEMATIC -> listOf(0xFF2B4C7E.toInt(), 0xFFD9824C.toInt(), 0xFF3A5A6E.toInt())
            SharedColorStyle.WATERCOLOR -> listOf(0xFF9AD0EC.toInt(), 0xFFF2C6B4.toInt(), 0xFFA8D5BA.toInt())
            SharedColorStyle.MANGA_PRINT -> listOf(0xFF64B5F6.toInt(), 0xFFFFCC80.toInt(), 0xFFEF9A9A.toInt())
            SharedColorStyle.DARK_FANTASY -> listOf(0xFF2C2A4A.toInt(), 0xFF6E3B4B.toInt(), 0xFF1F3A4D.toInt())
            SharedColorStyle.CUSTOM_PALETTE -> listOf(
                custom.backgroundColorHex.toInt(),
                custom.hairColorHex.toInt(),
                custom.skinColorHex.toInt()
            )
        }
    }

    fun resizeBilinearArgb(src: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        val out = IntArray(dstW * dstH)
        if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0) return out
        val x0Arr = IntArray(dstW)
        val x1Arr = IntArray(dstW)
        val wxArr = FloatArray(dstW)
        val denomX = if (dstW <= 1) 1f else (dstW - 1).toFloat()
        val maxSrcX = srcW - 1
        for (x in 0 until dstW) {
            val fx = if (dstW <= 1) 0f else (x / denomX) * maxSrcX
            val x0 = fx.toInt().coerceIn(0, maxSrcX)
            x0Arr[x] = x0
            x1Arr[x] = (x0 + 1).coerceAtMost(maxSrcX)
            wxArr[x] = fx - x0
        }
        val denomY = if (dstH <= 1) 1f else (dstH - 1).toFloat()
        val maxSrcY = srcH - 1
        for (y in 0 until dstH) {
            val fy = if (dstH <= 1) 0f else (y / denomY) * maxSrcY
            val y0 = fy.toInt().coerceIn(0, maxSrcY)
            val y1 = (y0 + 1).coerceAtMost(maxSrcY)
            val wy = fy - y0
            val invWy = 1f - wy
            val row0 = y0 * srcW
            val row1 = y1 * srcW
            val dstRow = y * dstW
            for (x in 0 until dstW) {
                val x0 = x0Arr[x]; val x1 = x1Arr[x]
                val wx = wxArr[x]; val invWx = 1f - wx

                val c00 = src[row0 + x0]
                val c10 = src[row0 + x1]
                val c01 = src[row1 + x0]
                val c11 = src[row1 + x1]

                val r = (((((c00 ushr 16) and 0xFF) * invWx + ((c10 ushr 16) and 0xFF) * wx) * invWy +
                    (((c01 ushr 16) and 0xFF) * invWx + ((c11 ushr 16) and 0xFF) * wx) * wy)).roundToInt().coerceIn(0, 255)
                val g = (((((c00 ushr 8) and 0xFF) * invWx + ((c10 ushr 8) and 0xFF) * wx) * invWy +
                    (((c01 ushr 8) and 0xFF) * invWx + ((c11 ushr 8) and 0xFF) * wx) * wy)).roundToInt().coerceIn(0, 255)
                val b = (((((c00 and 0xFF) * invWx + (c10 and 0xFF) * wx) * invWy +
                    ((c01 and 0xFF) * invWx + (c11 and 0xFF) * wx) * wy))).roundToInt().coerceIn(0, 255)
                out[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private fun bilerp(c00: Int, c10: Int, c01: Int, c11: Int, wx: Float, wy: Float): Int {
        val top = c00 * (1f - wx) + c10 * wx
        val bot = c01 * (1f - wx) + c11 * wx
        return (top * (1f - wy) + bot * wy).roundToInt().coerceIn(0, 255)
    }

    fun luminance255(rgb: Int): Int {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255)
    }

    fun rgbToHsv(r255: Int, g255: Int, b255: Int, outHsb: FloatArray) {
        val r = r255 / 255f
        val g = g255 / 255f
        val b = b255 / 255f
        val cMax = max(r, max(g, b))
        val cMin = min(r, min(g, b))
        val delta = cMax - cMin

        val s = if (cMax == 0f) 0f else delta / cMax
        val h = when {
            delta == 0f -> 0f
            cMax == r -> ((g - b) / delta).let { if (it < 0f) it + 6f else it } / 6f
            cMax == g -> ((b - r) / delta + 2f) / 6f
            else -> ((r - g) / delta + 4f) / 6f
        }
        outHsb[0] = h
        outHsb[1] = s
        outHsb[2] = cMax
    }

    fun hsvToRgb(hNorm: Float, sat: Float, value: Float): Int {
        if (sat == 0f) {
            val v = (value * 255f).roundToInt().coerceIn(0, 255)
            return (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val h = ((hNorm % 1f) + 1f) % 1f * 6f
        val i = h.toInt()
        val f = h - i
        val p = value * (1f - sat)
        val q = value * (1f - sat * f)
        val t = value * (1f - sat * (1f - f))
        val r: Float
        val g: Float
        val b: Float
        when (i % 6) {
            0 -> { r = value; g = t; b = p }
            1 -> { r = q; g = value; b = p }
            2 -> { r = p; g = value; b = t }
            3 -> { r = p; g = q; b = value }
            4 -> { r = t; g = p; b = value }
            else -> { r = value; g = p; b = q }
        }
        return (0xFF shl 24) or
            ((r * 255f).roundToInt().coerceIn(0, 255) shl 16) or
            ((g * 255f).roundToInt().coerceIn(0, 255) shl 8) or
            (b * 255f).roundToInt().coerceIn(0, 255)
    }

    private fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    private fun linearToSrgb(c: Float): Float {
        val v = c.coerceAtLeast(0f)
        val out = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f
        return out.coerceIn(0f, 1f)
    }

    fun srgbToLabInto(r255: Int, g255: Int, b255: Int, outLab: FloatArray) {
        val rl = srgbToLinear(r255 / 255f)
        val gl = srgbToLinear(g255 / 255f)
        val bl = srgbToLinear(b255 / 255f)
        val x = (0.4124564f * rl + 0.3575761f * gl + 0.1804375f * bl) / 0.95047f
        val y = (0.2126729f * rl + 0.7151522f * gl + 0.0721750f * bl)
        val z = (0.0193339f * rl + 0.1191920f * gl + 0.9503041f * bl) / 1.08883f
        val fx = if (x > 0.008856f) cbrt(x.toDouble()).toFloat() else (7.787f * x + 16f / 116f)
        val fy = if (y > 0.008856f) cbrt(y.toDouble()).toFloat() else (7.787f * y + 16f / 116f)
        val fz = if (z > 0.008856f) cbrt(z.toDouble()).toFloat() else (7.787f * z + 16f / 116f)
        outLab[0] = 116f * fy - 16f
        outLab[1] = 500f * (fx - fy)
        outLab[2] = 200f * (fy - fz)
    }

    fun labToSrgbInto(l: Float, a: Float, b: Float, outSrgb: FloatArray) {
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
        outSrgb[0] = linearToSrgb(rl)
        outSrgb[1] = linearToSrgb(gl)
        outSrgb[2] = linearToSrgb(bl)
    }

    fun srgbToLab(r255: Int, g255: Int, b255: Int): FloatArray =
        FloatArray(3).also { srgbToLabInto(r255, g255, b255, it) }

    fun labToSrgb(l: Float, a: Float, b: Float): FloatArray =
        FloatArray(3).also { labToSrgbInto(l, a, b, it) }
}
