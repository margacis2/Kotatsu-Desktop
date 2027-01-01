package com.margacis2.kotatsu.android.core.downloads

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.github.junrar.Archive
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.companion.core.CbzPackageMeta
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto
import com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto
import com.margacis2.kotatsu.companion.core.CompanionSyncMerger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs

object AndroidArchiveExtractor {

    val supportedExtensions = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z", "cbt", "tar", "pdf")

    fun isSupportedArchiveName(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase(Locale.US) in supportedExtensions

    fun extractArchiveToDir(
        archiveFile: File,
        destDir: File,
        pdfMaxWidthPx: Int = 1600
    ): List<File> {
        require(archiveFile.exists() && archiveFile.isFile) { "Archive file not found: ${archiveFile.name}" }
        destDir.mkdirs()

        val ext = archiveFile.extension.lowercase(Locale.US)
        val extracted = when (ext) {
            "cbz", "zip" -> CompanionCbzArchive.extractImagesSafely(archiveFile, destDir)
            "cbr", "rar" -> extractCbr(archiveFile, destDir)
            "cb7", "7z" -> extractCb7(archiveFile, destDir)
            "cbt", "tar" -> extractTar(archiveFile, destDir)
            "pdf" -> extractPdf(archiveFile, destDir, pdfMaxWidthPx)
            else -> error("Unsupported archive format '.$ext'. Supported: CBZ, ZIP, CBR, CB7, CBT, PDF.")
        }
        require(extracted.isNotEmpty()) { "No readable manga pages found in ${archiveFile.name}" }
        return extracted.sortedBy { CompanionCbzArchive.naturalSortKey(it.name) }
    }

    suspend fun importLocalArchiveFromUri(
        context: Context,
        libraryRootDir: File,
        uri: Uri
    ): Result<Pair<AndroidMangaEntity, AndroidChapterEntity>> = withContext(Dispatchers.IO) {
        runCatching {
            val cr = context.contentResolver
            val displayName = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: "imported.cbz")

            val ext = displayName.substringAfterLast('.', "cbz").lowercase(Locale.US)
            if (ext !in supportedExtensions) {
                error("Unsupported format '.$ext'. Select CBZ, ZIP, CBR, CB7, CBT, or PDF.")
            }

            val tmpDir = File(libraryRootDir, ".tmp_import_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val rawFile = File(tmpDir, "source.$ext")
                cr.openInputStream(uri)?.use { input ->
                    BufferedOutputStream(FileOutputStream(rawFile), 64 * 1024).use { out ->
                        input.copyTo(out)
                    }
                } ?: error("Cannot open selected archive URI")

                val cleanStem = displayName.substringBeforeLast('.')
                val rawHash = CompanionCbzArchive.computeFileSha256(rawFile)

                val cbzStagingFile = File(tmpDir, "normalized.cbz")
                val pkgMeta: CbzPackageMeta?
                val pageCount: Int

                if (ext == "cbz" || ext == "zip") {
                    val (inspectedMeta, pages) = CompanionCbzArchive.inspectCbzMetadata(rawFile)
                    pkgMeta = inspectedMeta
                    pageCount = pages
                    rawFile.copyTo(cbzStagingFile, overwrite = true)
                } else {
                    val extractedDir = File(tmpDir, "pages").apply { mkdirs() }
                    val extractedPages = extractArchiveToDir(rawFile, extractedDir)
                    pageCount = extractedPages.size
                    val fallbackMangaId = abs(cleanStem.lowercase(Locale.US).hashCode().toLong()).coerceAtLeast(1000L)
                    val fallbackChId = abs(rawHash.hashCode().toLong()).coerceAtLeast(1L)
                    val synthesized = CbzPackageMeta(
                        manga = CompanionMangaMetaDto(
                            mangaId = fallbackMangaId,
                            title = cleanStem,
                            sourceName = "LOCAL_ARCHIVE"
                        ),
                        chapter = CompanionChapterMetaDto(
                            chapterId = fallbackChId,
                            title = cleanStem,
                            number = 1f,
                            pageCount = pageCount,
                            sourceName = "LOCAL_ARCHIVE"
                        )
                    )
                    CompanionCbzArchive.buildNormalizedCbz(extractedDir, cbzStagingFile, synthesized)
                    pkgMeta = synthesized
                }

                val sha = CompanionCbzArchive.computeFileSha256(cbzStagingFile)
                val title = pkgMeta?.manga?.title?.takeIf { it.isNotBlank() } ?: cleanStem
                val mangaId = pkgMeta?.manga?.mangaId?.takeIf { it != 0L }
                    ?: abs(title.lowercase(Locale.US).hashCode().toLong()).coerceAtLeast(1000L)
                val chId = pkgMeta?.chapter?.chapterId?.takeIf { it != 0L }
                    ?: abs(sha.hashCode().toLong()).coerceAtLeast(1L)
                val chNumber = pkgMeta?.chapter?.number ?: 1f
                val chTitle = pkgMeta?.chapter?.title?.takeIf { it.isNotBlank() } ?: cleanStem
                val sourceName = pkgMeta?.manga?.sourceName ?: if (ext == "cbz" || ext == "zip") "LOCAL_CBZ" else "LOCAL_ARCHIVE"

                val mangaDir = File(libraryRootDir, mangaId.toString()).apply { mkdirs() }
                val destCbz = File(mangaDir, "$chId.cbz")
                cbzStagingFile.copyTo(destCbz, overwrite = true)

                val coverOut = File(mangaDir, "cover.jpg")
                val coverResolved = CompanionCbzArchive.extractCoverIfPresent(destCbz, coverOut)
                val pcColorDir = File(context.filesDir, "colorization/cache/pc_synced/$chId")
                val extractedColors = CompanionCbzArchive.extractColorizedPagesIfPresent(destCbz, pcColorDir)
                val hasColorLayer = extractedColors.isNotEmpty() || (pkgMeta?.hasColorizedPages == true)
                val seriesKey = CompanionSyncMerger.buildSeriesKey(mangaId, title, sourceName, sha)
                val syncKey = CompanionSyncMerger.buildChapterSyncKey(mangaId, sourceName, chId, chNumber, chTitle, sha)

                val manga = AndroidMangaEntity(
                    mangaId = mangaId,
                    seriesKey = seriesKey,
                    title = title,
                    altTitles = pkgMeta?.manga?.altTitles ?: emptyList(),
                    authors = pkgMeta?.manga?.authors ?: emptyList(),
                    sourceName = sourceName,
                    url = pkgMeta?.manga?.url.orEmpty(),
                    publicUrl = pkgMeta?.manga?.publicUrl.orEmpty(),
                    coverPath = coverResolved?.absolutePath,
                    stateName = pkgMeta?.manga?.stateName,
                    isNsfw = pkgMeta?.manga?.isNsfw ?: false,
                    isFavorite = true
                )
                val chapter = AndroidChapterEntity(
                    chapterId = chId,
                    mangaId = mangaId,
                    syncKey = syncKey,
                    title = chTitle,
                    number = chNumber,
                    volume = pkgMeta?.chapter?.volume ?: 0,
                    branch = pkgMeta?.chapter?.branch,
                    pageCount = pageCount,
                    cbzPath = destCbz.absolutePath,
                    archiveSha256 = sha,
                    fileSizeBytes = destCbz.length(),
                    sourceName = sourceName,
                    hasColorizedLayer = hasColorLayer
                )
                manga to chapter
            } finally {
                tmpDir.deleteRecursively()
            }
        }
    }

    suspend fun exportCbzToUri(
        context: Context,
        sourceCbzFile: File,
        targetUri: Uri
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            require(sourceCbzFile.exists()) { "Source CBZ does not exist." }
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                FileInputStream(sourceCbzFile).use { input ->
                    input.copyTo(out)
                }
            } ?: error("Unable to open destination file.")
            sourceCbzFile.length()
        }
    }

    suspend fun exportImageDirAsCbzToUri(
        context: Context,
        pagesDir: File,
        meta: CbzPackageMeta,
        targetUri: Uri
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val tmp = File(context.cacheDir, "export_${System.currentTimeMillis()}.cbz")
            try {
                CompanionCbzArchive.buildNormalizedCbz(pagesDir, tmp, meta)
                context.contentResolver.openOutputStream(targetUri)?.use { out ->
                    FileInputStream(tmp).use { input -> input.copyTo(out) }
                } ?: error("Unable to open export destination URI.")
                tmp.length()
            } finally {
                tmp.delete()
            }
        }
    }

    private const val MAX_IMAGES = 5000
    private const val MAX_PDF_PAGES = 2000

    private fun extractCbr(file: File, destDir: File): List<File> {
        val staging = File(destDir, ".staging_cbr").apply { mkdirs() }
        val entries = mutableListOf<Pair<String, File>>()
        val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
        try {
            Archive(file).use { rar ->
                if (rar.isEncrypted) error("Password-protected RAR/CBR archives are not supported.")
                var idx = 0
                while (entries.size < MAX_IMAGES) {
                    val hdr = rar.nextFileHeader() ?: break
                    if (hdr.isDirectory) continue
                    val rawName = (hdr.fileName ?: "").replace('\\', '/')
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(rawName) || !CompanionCbzArchive.isImageEntryName(rawName)) {
                        continue
                    }
                    if (hdr.fullUnpackSize > CompanionCbzArchive.MAX_ARCHIVE_ENTRY_BYTES) {
                        throw SecurityException("RAR entry exceeds size safety limit.")
                    }
                    val ext = rawName.substringAfterLast('.', "jpg").lowercase(Locale.US)
                    val tmpOut = CompanionCbzArchive.resolveSafeDestFile(staging, "entry_${idx++}.$ext")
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
            return entries.sortedBy { CompanionCbzArchive.naturalSortKey(it.first) }.mapIndexed { idx, (name, tmpFile) ->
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
                error("Could not extract CBR/RAR archive (RAR5 proprietary archives should be converted to CBZ/7z): $msg")
            }
            return entries.sortedBy { CompanionCbzArchive.naturalSortKey(it.first) }.mapIndexed { idx, (name, tmpFile) ->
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
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(name) || !CompanionCbzArchive.isImageEntryName(name)) {
                        continue
                    }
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
            return entries.sortedBy { CompanionCbzArchive.naturalSortKey(it.first) }.mapIndexed { idx, (name, tmpFile) ->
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
                    if (!CompanionCbzArchive.isSafeArchiveEntryName(name) || !CompanionCbzArchive.isImageEntryName(name)) {
                        continue
                    }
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
            return entries.sortedBy { CompanionCbzArchive.naturalSortKey(it.first) }.mapIndexed { idx, (name, tmpFile) ->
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

    private fun extractPdf(file: File, destDir: File, maxWidthPx: Int): List<File> {
        val outFiles = mutableListOf<File>()
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                val count = minOf(renderer.pageCount, MAX_PDF_PAGES)
                for (i in 0 until count) {
                    renderer.openPage(i).use { page ->
                        val scale = (maxWidthPx.toFloat() / page.width.coerceAtLeast(1)).coerceIn(1f, 3f)
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).apply { drawColor(Color.WHITE) }
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val target = CompanionCbzArchive.resolveSafeDestFile(destDir, "${(i + 1).toString().padStart(4, '0')}.jpg")
                        FileOutputStream(target).use { fos ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos)
                        }
                        bmp.recycle()
                        outFiles.add(target)
                    }
                }
            }
        }
        return outFiles
    }
}
