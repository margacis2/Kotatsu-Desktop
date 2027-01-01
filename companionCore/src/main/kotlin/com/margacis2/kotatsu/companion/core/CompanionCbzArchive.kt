package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Streaming SHA-256 and path-traversal-safe CBZ reader/writer shared by Desktop & Android.
 * Never loads entire large archives into memory.
 */
object CompanionCbzArchive {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "jxl")

    const val KOTATSU_META_ENTRY = ".kotatsu-meta.json"
    const val COMIC_INFO_ENTRY = "ComicInfo.xml"
    const val KOTATSU_COLOR_PREFIX = ".kotatsu_color/"
    const val MAX_ARCHIVE_ENTRY_BYTES = 64L * 1024L * 1024L
    const val MAX_ARCHIVE_TOTAL_BYTES = 512L * 1024L * 1024L
    const val MAX_COVER_ENTRY_BYTES = 16L * 1024L * 1024L
    const val MAX_META_ENTRY_BYTES = 1L * 1024L * 1024L

    fun copyBounded(
        input: InputStream,
        output: OutputStream,
        entryLimitBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
        cumulativeExtractedBytes: AtomicLong? = null,
        totalLimitBytes: Long = MAX_ARCHIVE_TOTAL_BYTES
    ): Long {
        val buf = ByteArray(64 * 1024)
        var entryRead = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            entryRead += n
            if (entryRead > entryLimitBytes) {
                throw SecurityException("Archive entry exceeds ${entryLimitBytes / (1024 * 1024)} MB safety limit.")
            }
            if (cumulativeExtractedBytes != null) {
                val total = cumulativeExtractedBytes.addAndGet(n.toLong())
                if (total > totalLimitBytes) {
                    throw SecurityException("Archive uncompressed total exceeds ${totalLimitBytes / (1024 * 1024)} MB safety limit.")
                }
            }
            output.write(buf, 0, n)
        }
        return entryRead
    }

    fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        copyBounded(input, baos, entryLimitBytes = maxBytes, cumulativeExtractedBytes = null, totalLimitBytes = maxBytes)
        return baos.toByteArray()
    }

    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun isSafeArchiveEntryName(entryName: String): Boolean {
        if (entryName.isBlank() || entryName.contains('\u0000')) return false
        val normalized = entryName.replace('\\', '/')
        if (normalized.startsWith("/")) return false
        // Reject Windows drive-letter paths (e.g. C:foo, C:/foo)
        if (normalized.length >= 2 && normalized[0].isLetter() && normalized[1] == ':') return false
        if (normalized.split('/').any { it == ".." }) return false
        return true
    }

    /**
     * Resolves [fileName] inside [destDir] after verifying normalized canonical containment
     * and rejecting symlink escapes.
     */
    fun resolveSafeDestFile(destDir: File, fileName: String): File {
        require(fileName.isNotBlank() && !fileName.contains('\u0000')) { "Invalid destination file name" }
        require(!fileName.contains('/') && !fileName.contains('\\') && !fileName.contains(':')) {
            "Unsafe path separator or drive prefix in destination file name: $fileName"
        }
        require(fileName != "." && fileName != "..") { "Unsafe destination file name: $fileName" }
        val basePath = destDir.canonicalFile.toPath().normalize()
        require(!Files.isSymbolicLink(basePath)) { "Destination directory must not be a symlink" }
        val candidate = File(destDir, fileName)
        val candPath = candidate.canonicalFile.toPath().normalize()
        require(candPath.startsWith(basePath) && candPath != basePath) {
            "Blocked archive extraction outside destination directory: $fileName"
        }
        require(!Files.isSymbolicLink(candPath)) { "Blocked symlink target: $fileName" }
        return candidate
    }

    fun isImageEntryName(entryName: String): Boolean {
        if (!isSafeArchiveEntryName(entryName)) return false
        val segments = entryName.replace('\\', '/').split('/')
        if (segments.any { it.startsWith(".") || it.startsWith("__MACOSX") }) return false
        val ext = segments.last().substringAfterLast('.', "").lowercase(Locale.US)
        return ext in imageExtensions
    }

    fun isColorizedLayerEntryName(entryName: String): Boolean {
        if (!isSafeArchiveEntryName(entryName)) return false
        val norm = entryName.replace('\\', '/')
        if (!norm.startsWith(KOTATSU_COLOR_PREFIX, ignoreCase = true)) return false
        val ext = norm.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in imageExtensions
    }

    fun inspectCbzMetadata(cbzFile: File): Pair<CbzPackageMeta?, Int> {
        var meta: CbzPackageMeta? = null
        var imageCount = 0
        ZipFile(cbzFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                require(isSafeArchiveEntryName(name)) { "Unsafe zip entry path blocked: $name" }
                if (name.equals(KOTATSU_META_ENTRY, ignoreCase = true)) {
                    val metaBytes = readBoundedBytes(zip.getInputStream(entry), MAX_META_ENTRY_BYTES)
                    meta = runCatching { json.decodeFromString<CbzPackageMeta>(metaBytes.toString(Charsets.UTF_8)) }.getOrNull()
                } else if (isImageEntryName(name)) {
                    imageCount++
                }
            }
        }
        return meta to imageCount
    }

    /**
     * Packages an image folder (or re-packages an existing CBZ injecting [.kotatsu-meta.json])
     * into [targetCbz] via streaming I/O.
     */
    fun buildNormalizedCbz(
        sourceDirOrCbz: File,
        targetCbz: File,
        packageMeta: CbzPackageMeta,
        extraCoverFile: File? = null,
        colorizedPagesByIndex: Map<Int, File> = emptyMap()
    ): Long {
        targetCbz.parentFile?.mkdirs()
        val tmpFile = File(targetCbz.parentFile, "${targetCbz.name}.tmp")
        val buf = ByteArray(64 * 1024)
        var pageCount = 0

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), 64 * 1024)).use { zos ->
                if (sourceDirOrCbz.isDirectory) {
                    val imageFiles = sourceDirOrCbz.listFiles()
                        ?.filter { it.isFile && isImageEntryName(it.name) }
                        ?.sortedWith(compareBy({ naturalSortKey(it.name) }, { it.name }))
                        .orEmpty()
                    require(imageFiles.isNotEmpty()) { "No image pages found in ${sourceDirOrCbz.name}" }
                    pageCount = imageFiles.size
                    imageFiles.forEachIndexed { idx, img ->
                        val ext = img.extension.lowercase(Locale.US).ifBlank { "jpg" }
                        val entryName = String.format(Locale.US, "%04d.%s", idx + 1, ext)
                        zos.putNextEntry(ZipEntry(entryName))
                        BufferedInputStream(FileInputStream(img), 64 * 1024).use { input ->
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                zos.write(buf, 0, r)
                            }
                        }
                        zos.closeEntry()
                    }
                } else {
                    require(sourceDirOrCbz.exists() && sourceDirOrCbz.isFile) { "Source CBZ does not exist" }
                    ZipFile(sourceDirOrCbz).use { inner ->
                        val imgEntries = inner.entries().asSequence()
                            .filter { !it.isDirectory && isImageEntryName(it.name) }
                            .sortedWith(compareBy({ naturalSortKey(it.name) }, { it.name }))
                            .toList()
                        require(imgEntries.isNotEmpty()) { "No valid manga images in ${sourceDirOrCbz.name}" }
                        pageCount = imgEntries.size
                        imgEntries.forEachIndexed { idx, entry ->
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                            val entryName = String.format(Locale.US, "%04d.%s", idx + 1, ext)
                            zos.putNextEntry(ZipEntry(entryName))
                            inner.getInputStream(entry).use { input ->
                                while (true) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    zos.write(buf, 0, r)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                }

                if (extraCoverFile != null && extraCoverFile.exists() && extraCoverFile.isFile) {
                    val coverExt = extraCoverFile.extension.lowercase(Locale.US).ifBlank { "jpg" }
                    if (coverExt in imageExtensions) {
                        zos.putNextEntry(ZipEntry(".kotatsu_cover.$coverExt"))
                        BufferedInputStream(FileInputStream(extraCoverFile), 64 * 1024).use { input ->
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                zos.write(buf, 0, r)
                            }
                        }
                        zos.closeEntry()
                    }
                }

                val validColorEntries = colorizedPagesByIndex.entries
                    .filter { (idx, f) -> idx >= 0 && f.exists() && f.isFile && f.length() > 128L }
                    .sortedBy { it.key }
                validColorEntries.forEach { (idx, colorFile) ->
                    val ext = colorFile.extension.lowercase(Locale.US).ifBlank { "png" }
                    if (ext in imageExtensions) {
                        val colorEntry = String.format(Locale.US, "%s%04d.%s", KOTATSU_COLOR_PREFIX, idx + 1, ext)
                        zos.putNextEntry(ZipEntry(colorEntry))
                        BufferedInputStream(FileInputStream(colorFile), 64 * 1024).use { input ->
                            while (true) {
                                val r = input.read(buf)
                                if (r <= 0) break
                                zos.write(buf, 0, r)
                            }
                        }
                        zos.closeEntry()
                    }
                }

                val hasColor = validColorEntries.isNotEmpty() || packageMeta.hasColorizedPages
                val updatedMeta = packageMeta.copy(
                    chapter = packageMeta.chapter.copy(pageCount = pageCount),
                    hasColorizedPages = hasColor,
                    defaultShowColorized = hasColor || packageMeta.defaultShowColorized
                )
                zos.putNextEntry(ZipEntry(KOTATSU_META_ENTRY))
                zos.write(json.encodeToString(updatedMeta).toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry(COMIC_INFO_ENTRY))
                zos.write(buildComicInfoXml(updatedMeta).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            if (targetCbz.exists()) targetCbz.delete()
            if (!tmpFile.renameTo(targetCbz)) {
                tmpFile.copyTo(targetCbz, overwrite = true)
                tmpFile.delete()
            }
            return targetCbz.length()
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    /**
     * Extracts optional PC-colorized page overlays embedded under [.kotatsu_color/] into [destDir],
     * returning a 0-based pageIndex -> File map. Original lossless pages inside the CBZ stay untouched.
     */
    fun extractColorizedPagesIfPresent(
        cbzFile: File,
        destDir: File
    ): Map<Int, File> {
        if (!cbzFile.exists() || !cbzFile.isFile) return emptyMap()
        val extracted = LinkedHashMap<Int, File>()
        val totalBytes = AtomicLong(0L)
        ZipFile(cbzFile).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory && isColorizedLayerEntryName(it.name) }
                .sortedBy { naturalSortKey(it.name) }
                .take(5000)
                .toList()
            if (entries.isEmpty()) return emptyMap()
            destDir.mkdirs()
            entries.forEach { entry ->
                val fileName = entry.name.replace('\\', '/').substringAfterLast('/')
                val rawNum = fileName.substringBeforeLast('.').takeWhile { it.isDigit() }.toIntOrNull()
                val pageIdx = if (rawNum != null && rawNum >= 1) rawNum - 1 else extracted.size
                val ext = fileName.substringAfterLast('.', "png").lowercase(Locale.US)
                val safeExt = if (ext in imageExtensions) ext else "png"
                val outFile = resolveSafeDestFile(destDir, String.format(Locale.US, "p_%04d.%s", pageIdx, safeExt))
                zip.getInputStream(entry).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { out ->
                        copyBounded(input, out, cumulativeExtractedBytes = totalBytes)
                    }
                }
                if (outFile.length() > 128L) {
                    extracted[pageIdx] = outFile
                }
            }
        }
        return extracted
    }

    /**
     * Safely validates and extracts a CBZ into [destDir] without path traversal or holding whole archives in RAM.
     */
    fun extractImagesSafely(
        cbzFile: File,
        destDir: File,
        maxImages: Int = 5000
    ): List<File> {
        destDir.mkdirs()
        val totalBytes = AtomicLong(0L)
        val outFiles = mutableListOf<File>()
        ZipFile(cbzFile).use { zip ->
            val imgEntries = zip.entries().asSequence()
                .filter { !it.isDirectory }
                .onEach { entry ->
                    require(isSafeArchiveEntryName(entry.name)) { "Blocked unsafe zip entry: ${entry.name}" }
                }
                .filter { isImageEntryName(it.name) }
                .sortedWith(compareBy({ naturalSortKey(it.name) }, { it.name }))
                .take(maxImages)
                .toList()

            require(imgEntries.isNotEmpty()) { "Archive contains no valid image pages." }
            imgEntries.forEachIndexed { idx, entry ->
                val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                val safeExt = if (ext in imageExtensions) ext else "jpg"
                val outFile = resolveSafeDestFile(destDir, String.format(Locale.US, "%04d.%s", idx + 1, safeExt))
                zip.getInputStream(entry).use { input ->
                    BufferedOutputStream(FileOutputStream(outFile), 64 * 1024).use { output ->
                        copyBounded(input, output, cumulativeExtractedBytes = totalBytes)
                    }
                }
                outFiles.add(outFile)
            }
        }
        return outFiles
    }

    fun extractCoverIfPresent(cbzFile: File, targetCoverFile: File): File? {
        val parent = targetCoverFile.parentFile ?: error("Cover target must have a parent directory")
        parent.mkdirs()
        val safeTarget = resolveSafeDestFile(parent, targetCoverFile.name)
        ZipInputStream(BufferedInputStream(FileInputStream(cbzFile), 32 * 1024)).use { zis ->
            var fallbackEntryName: String? = null
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && isSafeArchiveEntryName(entry.name)) {
                    if (entry.name.startsWith(".kotatsu_cover.")) {
                        BufferedOutputStream(FileOutputStream(safeTarget), 32 * 1024).use { out ->
                            copyBounded(zis, out, entryLimitBytes = MAX_COVER_ENTRY_BYTES, totalLimitBytes = MAX_COVER_ENTRY_BYTES)
                        }
                        return safeTarget
                    }
                    if (fallbackEntryName == null && isImageEntryName(entry.name)) {
                        fallbackEntryName = entry.name
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
            if (fallbackEntryName != null) {
                ZipFile(cbzFile).use { zip ->
                    val firstImg = zip.entries().asSequence()
                        .filter { !it.isDirectory && isSafeArchiveEntryName(it.name) && isImageEntryName(it.name) }
                        .minWithOrNull(compareBy({ naturalSortKey(it.name) }, { it.name }))
                        ?: return null
                    zip.getInputStream(firstImg).use { input ->
                        BufferedOutputStream(FileOutputStream(safeTarget), 32 * 1024).use { out ->
                            copyBounded(input, out, entryLimitBytes = MAX_COVER_ENTRY_BYTES, totalLimitBytes = MAX_COVER_ENTRY_BYTES)
                        }
                    }
                    return safeTarget
                }
            }
        }
        return null
    }

    fun buildComicInfoXml(meta: CbzPackageMeta): String {
        fun esc(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<ComicInfo>")
            appendLine("  <Series>${esc(meta.manga.title)}</Series>")
            appendLine("  <Title>${esc(meta.chapter.title)}</Title>")
            if (meta.chapter.number > 0f) appendLine("  <Number>${meta.chapter.number}</Number>")
            if (meta.chapter.volume > 0) appendLine("  <Volume>${meta.chapter.volume}</Volume>")
            if (meta.manga.authors.isNotEmpty()) appendLine("  <Writer>${esc(meta.manga.authors.joinToString())}</Writer>")
            appendLine("  <PageCount>${meta.chapter.pageCount}</PageCount>")
            appendLine("  <Manga>${if (meta.readingDirection == "RTL") "YesAndRightToLeft" else "Yes"}</Manga>")
            appendLine("  <Web>${esc(meta.manga.publicUrl)}</Web>")
            appendLine("  <Notes>Kotatsu-Redo (Fork) Companion v${meta.version}</Notes>")
            appendLine("</ComicInfo>")
        }
    }

    fun naturalSortKey(name: String): String {
        val clean = name.lowercase(Locale.US)
        val sb = StringBuilder(clean.length + 8)
        var i = 0
        while (i < clean.length) {
            val ch = clean[i]
            if (ch.isDigit()) {
                val start = i
                while (i < clean.length && clean[i].isDigit()) i++
                val digits = clean.substring(start, i)
                sb.append(digits.padStart(8, '0'))
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }
}
