package com.margacis2.kotatsu

import com.github.junrar.Archive
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import javax.imageio.ImageIO

/**
 * Extracts `.cbz`, `.zip`, `.cbr`, `.cb7`, `.cbt`/`.tar`, and `.pdf` comic/manga files
 * safely into normalized chapter page images via streaming / bounded rendering.
 */
object LocalArchiveExtractor {

    val supportedExtensions = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z", "cbt", "tar", "pdf")

    fun isSupportedArchive(file: File): Boolean =
        file.extension.lowercase(Locale.US) in supportedExtensions

    fun extractToChapterDir(
        archiveFile: File,
        destDir: File,
        pdfRenderDpi: Float = 160f
    ): List<File> {
        require(archiveFile.exists() && archiveFile.isFile) { "Archive file not found: ${archiveFile.name}" }
        destDir.mkdirs()

        val ext = archiveFile.extension.lowercase(Locale.US)
        val extracted: List<File> = when (ext) {
            "cbz", "zip" -> CompanionCbzArchive.extractImagesSafely(archiveFile, destDir)
            "cbr", "rar" -> extractCbr(archiveFile, destDir)
            "cb7", "7z" -> extractCb7(archiveFile, destDir)
            "cbt", "tar" -> extractTar(archiveFile, destDir)
            "pdf" -> extractPdf(archiveFile, destDir, pdfRenderDpi)
            else -> error("Unsupported archive format '.$ext'. Supported: CBZ, ZIP, CBR, CB7, CBT, PDF.")
        }
        require(extracted.isNotEmpty()) { "No readable comic/manga pages found inside ${archiveFile.name}" }
        return extracted.sortedBy { naturalSortKey(it.name) }
    }

    private const val MAX_IMAGES = 5000
    private const val MAX_PDF_PAGES = 2000

    private fun extractCbr(file: File, destDir: File): List<File> {
        val staging = File(destDir, ".staging_cbr").apply { mkdirs() }
        val entries = mutableListOf<Pair<String, File>>()
        val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
        try {
            Archive(file).use { rar ->
                if (rar.isEncrypted) {
                    error("Password-protected RAR/CBR archives are not supported.")
                }
                var idx = 0
                while (entries.size < MAX_IMAGES) {
                    val hdr = rar.nextFileHeader() ?: break
                    if (hdr.isDirectory) continue
                    val rawName = (hdr.fileName ?: "").replace('\\', '/')
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(rawName) || !CompanionCbzArchive.isImageEntryName(rawName)) continue
                    if (hdr.fullUnpackSize > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES) {
                        throw SecurityException("RAR entry exceeds size safety limit.")
                    }
                    val cleanExt = rawName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                    val tmpOut = CompanionCbzArchive.resolveSafeDestFile(staging, "entry_${idx++}.$cleanExt")
                    BufferedOutputStream(FileOutputStream(tmpOut), 64 * 1024).use { bos ->
                        val bounded = object : java.io.OutputStream() {
                            var entryCount = 0L
                            override fun write(b: Int) {
                                entryCount++
                                if (entryCount > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES ||
                                    totalBytes.incrementAndGet() > CompanionCbzArchive.MAX_ARCHIVE_TOTAL_BYTES
                                ) {
                                    throw SecurityException("RAR decompression exceeds safety limit.")
                                }
                                bos.write(b)
                            }

                            override fun write(b: ByteArray, off: Int, len: Int) {
                                if (len <= 0) return
                                entryCount += len
                                val tot = totalBytes.addAndGet(len.toLong())
                                if (entryCount > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES ||
                                    tot > CompanionCbzArchive.MAX_ARCHIVE_TOTAL_BYTES
                                ) {
                                    throw SecurityException("RAR decompression exceeds safety limit.")
                                }
                                bos.write(b, off, len)
                            }
                        }
                        rar.extractFile(hdr, bounded)
                    }
                    entries.add(rawName to tmpOut)
                }
            }
            val ordered = entries.sortedBy { naturalSortKey(it.first) }
            return ordered.mapIndexed { idx, (name, tmpFile) ->
                val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                if (target.exists()) target.delete()
                if (!tmpFile.renameTo(target)) tmpFile.copyTo(target, overwrite = true)
                target
            }
        } catch (sec: SecurityException) {
            throw sec
        } catch (t: Throwable) {
            if (entries.isEmpty()) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                error("Could not extract CBR/RAR archive (note: proprietary RAR5 format requires converting to CBZ/7z): $msg")
            }
            val ordered = entries.sortedBy { naturalSortKey(it.first) }
            return ordered.mapIndexed { idx, (name, tmpFile) ->
                val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                if (target.exists()) target.delete()
                if (!tmpFile.renameTo(target)) tmpFile.copyTo(target, overwrite = true)
                target
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractCb7(file: File, destDir: File): List<File> {
        val entries = mutableListOf<Pair<String, File>>()
        val staging = File(destDir, ".staging_7z").apply { mkdirs() }
        val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
        try {
            SevenZFile.builder().setFile(file).get().use { sz ->
                var idx = 0
                while (entries.size < MAX_IMAGES) {
                    val entry = sz.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/')
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(name) || !CompanionCbzArchive.isImageEntryName(name)) continue
                    if (entry.size > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES) {
                        throw SecurityException("7z entry exceeds size safety limit.")
                    }
                    val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                    val tmpOut = CompanionCbzArchive.resolveSafeDestFile(staging, "entry_${idx++}.$ext")
                    BufferedOutputStream(FileOutputStream(tmpOut), 64 * 1024).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var entryRead = 0L
                        while (true) {
                            val n = sz.read(buf)
                            if (n <= 0) break
                            entryRead += n
                            val tot = totalBytes.addAndGet(n.toLong())
                            if (entryRead > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES ||
                                tot > CompanionCbzArchive.MAX_ARCHIVE_TOTAL_BYTES
                            ) {
                                throw SecurityException("7z decompression exceeds safety limit.")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    entries.add(name to tmpOut)
                }
            }
            val ordered = entries.sortedBy { naturalSortKey(it.first) }
            return ordered.mapIndexed { idx, (name, tmpFile) ->
                val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                if (target.exists()) target.delete()
                if (!tmpFile.renameTo(target)) tmpFile.copyTo(target, overwrite = true)
                target
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractTar(file: File, destDir: File): List<File> {
        val entries = mutableListOf<Pair<String, File>>()
        val staging = File(destDir, ".staging_tar").apply { mkdirs() }
        val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
        try {
            TarArchiveInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { tis ->
                var idx = 0
                while (entries.size < MAX_IMAGES) {
                    val entry = tis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.replace('\\', '/')
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(name) || !CompanionCbzArchive.isImageEntryName(name)) continue
                    if (entry.size > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES) {
                        throw SecurityException("TAR entry exceeds size safety limit.")
                    }
                    val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                    val tmpOut = CompanionCbzArchive.resolveSafeDestFile(staging, "entry_${idx++}.$ext")
                    BufferedOutputStream(FileOutputStream(tmpOut), 64 * 1024).use { out ->
                        CompanionCbzArchive.copyBounded(tis, out, cumulativeExtractedBytes = totalBytes)
                    }
                    entries.add(name to tmpOut)
                }
            }
            val ordered = entries.sortedBy { naturalSortKey(it.first) }
            return ordered.mapIndexed { idx, (name, tmpFile) ->
                val ext = name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                if (target.exists()) target.delete()
                if (!tmpFile.renameTo(target)) tmpFile.copyTo(target, overwrite = true)
                target
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extractPdf(file: File, destDir: File, dpi: Float): List<File> {
        val outFiles = mutableListOf<File>()
        Loader.loadPDF(file).use { doc ->
            val renderer = PDFRenderer(doc)
            val count = minOf(doc.numberOfPages, MAX_PDF_PAGES)
            for (pageIndex in 0 until count) {
                val rendered = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB)
                val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(pageIndex + 1).toString().padStart(4, '0')}.png")
                ImageIO.write(rendered, "png", target)
                outFiles.add(target)
            }
        }
        return outFiles
    }

    private fun naturalSortKey(path: String): String {
        val sb = StringBuilder()
        var i = 0
        val lower = path.lowercase(Locale.US)
        while (i < lower.length) {
            if (lower[i].isDigit()) {
                val start = i
                while (i < lower.length && lower[i].isDigit()) i++
                val num = lower.substring(start, i).trimStart('0').ifEmpty { "0" }
                sb.append(num.padStart(10, '0'))
            } else {
                sb.append(lower[i])
                i++
            }
        }
        return sb.toString()
    }
}
