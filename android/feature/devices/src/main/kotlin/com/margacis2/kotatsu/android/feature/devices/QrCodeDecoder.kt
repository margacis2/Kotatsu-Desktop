package com.margacis2.kotatsu.android.feature.devices

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

sealed interface QrImageScanOutcome {
    data class Single(val rawText: String) : QrImageScanOutcome
    data class Multiple(val candidates: List<String>) : QrImageScanOutcome
    data class Failed(val message: String) : QrImageScanOutcome
}

object QrCodeDecoder {

    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.ALSO_INVERTED to true
    )

    private val multiReader = QRCodeMultiReader()

    fun decodeCameraFrame(image: ImageProxy): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val buf: ByteBuffer = plane.buffer
        val raw = ByteArray(buf.remaining())
        buf.get(raw)

        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val src = PlanarYUVLuminanceSource(raw, rowStride, h, 0, 0, w, h, false)
        decodeLuminanceSource(src)?.let { return it }

        // Retry with 90-degree rotated Y plane if phone orientation wasn't normalized
        if (w * h <= 2_500_000) {
            val tight = extractTightYPlane(raw, w, h, rowStride)
            val rot90 = rotateY90(tight, w, h)
            val rotSrc = PlanarYUVLuminanceSource(rot90, h, w, 0, 0, h, w, false)
            decodeLuminanceSource(rotSrc)?.let { return it }
        }
        return null
    }

    suspend fun decodeFromImageUri(context: Context, uri: Uri): QrImageScanOutcome = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsOk = runCatching {
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            bounds.outWidth > 0 && bounds.outHeight > 0
        }.getOrDefault(false)
        if (!boundsOk) {
            return@withContext QrImageScanOutcome.Failed("Selected file is not a supported readable image (PNG, JPG, JPEG, WebP).")
        }

        val maxDim = 1600
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxDim) {
            sample *= 2
        }

        val exifDeg = readExifRotation(context, uri)
        val decoded = runCatching {
            cr.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                )
            }
        }.getOrNull() ?: return@withContext QrImageScanOutcome.Failed("Could not decode the selected image.")

        val oriented = rotateIfNeeded(decoded, exifDeg)
        if (oriented !== decoded && !decoded.isRecycled) decoded.recycle()

        try {
            val found = linkedSetOf<String>()

            // 1. Full image pass (handles multiple QRs in one screenshot)
            collectQrsFromBitmap(oriented, found)

            // 2. If none yet, try center + quadrant sub-crops (catches off-center desktop screenshots)
            if (found.isEmpty() && oriented.width >= 200 && oriented.height >= 200) {
                val w = oriented.width
                val h = oriented.height
                val regions = listOf(
                    intArrayOf(w / 6, h / 6, (w * 2) / 3, (h * 2) / 3),
                    intArrayOf(0, 0, (w * 3) / 5, (h * 3) / 5),
                    intArrayOf((w * 2) / 5, 0, (w * 3) / 5, (h * 3) / 5),
                    intArrayOf(0, (h * 2) / 5, (w * 3) / 5, (h * 3) / 5),
                    intArrayOf((w * 2) / 5, (h * 2) / 5, (w * 3) / 5, (h * 3) / 5)
                )
                for (r in regions) {
                    val rw = r[2].coerceIn(32, w - r[0])
                    val rh = r[3].coerceIn(32, h - r[1])
                    val crop = Bitmap.createBitmap(oriented, r[0], r[1], rw, rh)
                    try {
                        collectQrsFromBitmap(crop, found)
                    } finally {
                        if (!crop.isRecycled) crop.recycle()
                    }
                    if (found.isNotEmpty()) break
                }
            }

            // 3. Try explicit 90-degree rotations if still empty
            if (found.isEmpty()) {
                for (deg in listOf(90f, 180f, 270f)) {
                    val rot = rotateIfNeeded(oriented, deg)
                    try {
                        collectQrsFromBitmap(rot, found)
                    } finally {
                        if (rot !== oriented && !rot.isRecycled) rot.recycle()
                    }
                    if (found.isNotEmpty()) break
                }
            }

            when (found.size) {
                0 -> QrImageScanOutcome.Failed("No QR code found in this image. Ensure the Kotatsu pairing QR is visible and clear.")
                1 -> QrImageScanOutcome.Single(found.first())
                else -> QrImageScanOutcome.Multiple(found.toList())
            }
        } finally {
            if (!oriented.isRecycled) oriented.recycle()
        }
    }

    fun decodeFromBitmap(bitmap: Bitmap): List<String> {
        val out = linkedSetOf<String>()
        collectQrsFromBitmap(bitmap, out)
        return out.toList()
    }

    private fun collectQrsFromBitmap(bmp: Bitmap, out: MutableSet<String>) {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)

        runCatching {
            multiReader.decodeMultiple(BinaryBitmap(HybridBinarizer(source)), decodeHints)
                .forEach { res -> res.text?.takeIf { it.isNotBlank() }?.let(out::add) }
        }
        if (out.isEmpty()) {
            decodeLuminanceSource(source)?.let(out::add)
        }
        if (out.isEmpty()) {
            decodeLuminanceSource(source.invert())?.let(out::add)
        }
    }

    private fun decodeLuminanceSource(source: LuminanceSource): String? {
        val reader = MultiFormatReader().apply { setHints(decodeHints) }
        runCatching {
            return reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        }
        reader.reset()
        return runCatching {
            reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
        }.getOrNull()
    }

    private fun extractTightYPlane(src: ByteArray, w: Int, h: Int, rowStride: Int): ByteArray {
        if (rowStride == w && src.size >= w * h) return src
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            val srcPos = y * rowStride
            val copyLen = minOf(w, src.size - srcPos)
            if (copyLen > 0) System.arraycopy(src, srcPos, out, y * w, copyLen)
        }
        return out
    }

    private fun rotateY90(src: ByteArray, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dstX = h - 1 - y
                val dstY = x
                out[dstY * h + dstX] = src[y * w + x]
            }
        }
        return out
    }

    private fun readExifRotation(context: Context, uri: Uri): Float {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        }.getOrDefault(0f)
    }

    private fun rotateIfNeeded(src: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return src
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }
}
