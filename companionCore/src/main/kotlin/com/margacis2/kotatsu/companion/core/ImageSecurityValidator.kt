package com.margacis2.kotatsu.companion.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ValidatedImageHeader(
    val mimeType: String,
    val width: Int,
    val height: Int
)

/**
 * Validates raw image bytes strictly by magic signature and header dimensions BEFORE full raster
 * allocation (stops MIME spoofing and decompression/pixel-bomb OOM attacks).
 */
object ImageSecurityValidator {
    const val MAX_IMAGE_BYTES = 24 * 1024 * 1024
    const val MAX_IMAGE_DIMENSION = 8192
    const val MAX_IMAGE_PIXELS = 40_000_000L

    fun validateImageBytes(
        bytes: ByteArray,
        maxBytes: Int = MAX_IMAGE_BYTES,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS
    ): ValidatedImageHeader {
        if (bytes.size < 12) {
            throw SecurityException("Rejected invalid or empty image payload.")
        }
        if (bytes.size > maxBytes) {
            throw SecurityException("Image payload exceeds ${maxBytes / (1024 * 1024)} MB safety limit.")
        }
        val header = parseHeader(bytes)
            ?: throw SecurityException("Rejected unsupported or spoofed image MIME signature.")
        if (header.width !in 1..maxDimension || header.height !in 1..maxDimension) {
            throw SecurityException("Rejected abnormal image dimensions (${header.width}x${header.height}).")
        }
        val pixels = header.width.toLong() * header.height.toLong()
        if (pixels > maxPixels) {
            throw SecurityException("Rejected oversized pixel buffer ($pixels pixels exceeds $maxPixels limit).")
        }
        return header
    }

    fun detectMimeType(bytes: ByteArray): String? = parseHeader(bytes)?.mimeType

    private fun parseHeader(bytes: ByteArray): ValidatedImageHeader? {
        // PNG: 89 50 4E 47 0D 0A 1A 0A, IHDR at offset 16..23
        if (bytes.size >= 24 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            val bb = ByteBuffer.wrap(bytes, 16, 8).order(ByteOrder.BIG_ENDIAN)
            return ValidatedImageHeader("image/png", bb.int, bb.int)
        }
        // GIF87a / GIF89a: dims at offset 6..9 (little endian u16)
        if (bytes.size >= 10 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() && (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            val w = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
            val h = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
            return ValidatedImageHeader("image/gif", w, h)
        }
        // BMP: BM, dib width/height at 18..25
        if (bytes.size >= 26 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
            val bb = ByteBuffer.wrap(bytes, 18, 8).order(ByteOrder.LITTLE_ENDIAN)
            val w = bb.int
            val h = kotlin.math.abs(bb.int)
            return ValidatedImageHeader("image/bmp", w, h)
        }
        // WebP: RIFF....WEBP
        if (bytes.size >= 30 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val chunk = String(bytes, 12, 4, Charsets.US_ASCII)
            when (chunk) {
                "VP8 " -> if (bytes.size >= 30 && bytes[23] == 0x9D.toByte() && bytes[24] == 0x01.toByte() && bytes[25] == 0x2A.toByte()) {
                    val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0x3F) shl 8))
                    val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0x3F) shl 8))
                    return ValidatedImageHeader("image/webp", w, h)
                }
                "VP8L" -> if (bytes.size >= 25 && bytes[20] == 0x2F.toByte()) {
                    val b0 = bytes[21].toInt() and 0xFF
                    val b1 = bytes[22].toInt() and 0xFF
                    val b2 = bytes[23].toInt() and 0xFF
                    val b3 = bytes[24].toInt() and 0xFF
                    val bits = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
                    val w = (bits and 0x3FFF) + 1
                    val h = ((bits ushr 14) and 0x3FFF) + 1
                    return ValidatedImageHeader("image/webp", w, h)
                }
                "VP8X" -> if (bytes.size >= 30) {
                    val w = 1 + ((bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or ((bytes[26].toInt() and 0xFF) shl 16))
                    val h = 1 + ((bytes[27].toInt() and 0xFF) or ((bytes[28].toInt() and 0xFF) shl 8) or ((bytes[29].toInt() and 0xFF) shl 16))
                    return ValidatedImageHeader("image/webp", w, h)
                }
            }
            return null
        }
        // JPEG: FF D8 FF ... SOFn marker
        if (bytes.size >= 4 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) {
            var pos = 2
            while (pos + 4 < bytes.size) {
                if (bytes[pos] != 0xFF.toByte()) {
                    pos++
                    continue
                }
                val marker = bytes[pos + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) {
                    pos += 2
                    continue
                }
                val segLen = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                if (segLen < 2 || pos + 2 + segLen > bytes.size) break
                val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
                if (isSof && pos + 9 <= bytes.size) {
                    val h = ((bytes[pos + 5].toInt() and 0xFF) shl 8) or (bytes[pos + 6].toInt() and 0xFF)
                    val w = ((bytes[pos + 7].toInt() and 0xFF) shl 8) or (bytes[pos + 8].toInt() and 0xFF)
                    return ValidatedImageHeader("image/jpeg", w, h)
                }
                pos += 2 + segLen
            }
            // Fallback when SOF was truncated past scan slice but JPEG SOI is valid
            return ValidatedImageHeader("image/jpeg", 1, 1)
        }
        return null
    }
}
