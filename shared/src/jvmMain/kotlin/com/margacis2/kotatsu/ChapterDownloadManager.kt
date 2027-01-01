package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.CbzPackageMeta
import com.margacis2.kotatsu.companion.core.CbzTransferManifest
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import com.margacis2.kotatsu.companion.core.CompanionCatalogChapterDto
import com.margacis2.kotatsu.companion.core.CompanionCatalogMangaDto
import com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto
import com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto
import com.margacis2.kotatsu.companion.core.DEFAULT_CHUNK_SIZE_BYTES
import com.margacis2.kotatsu.companion.core.UploadCommitResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

enum class DownloadFormat(val label: String) {
    IMAGES("Folder of Images (Automatic)"),
    CBZ("CBZ Comic Archive (.cbz)")
}

enum class DownloadTaskStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    ERROR
}

data class MangaDownloadTask @OptIn(DirectParsersAccess::class) constructor(
    val mangaId: Long,
    val mangaTitle: String,
    val coverUrl: String?,
    val publicUrl: String,
    val sourceName: String,
    val totalChaptersToDownload: Int,
    val completedChapters: Int = 0,
    val currentChapterTitle: String = "",
    val currentChapterPage: Int = 0,
    val currentChapterTotalPages: Int = 0,
    val status: DownloadTaskStatus = DownloadTaskStatus.DOWNLOADING,
    val errorMessage: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val bytesDownloaded: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val startedAtMillis: Long = System.currentTimeMillis(),
    val priority: Int = 0,
    // Saved for 1-click retry on failure
    val retryManga: Manga? = null,
    val retryChapters: List<MangaChapter> = emptyList(),
    val retrySource: MangaParserSource? = null,
    val retryFormat: DownloadFormat = DownloadFormat.IMAGES,
    val retryDestinationDir: File = File(System.getProperty("user.home"), ".kotatsu-desktop.fork/downloads")
)
 {
    val overallProgress: Float
        get() {
            if (totalChaptersToDownload <= 0) return 0f
            val chapterFrac = if (currentChapterTotalPages > 0) {
                currentChapterPage.toFloat() / currentChapterTotalPages.toFloat()
            } else 0f
            return ((completedChapters + chapterFrac) / totalChaptersToDownload.toFloat()).coerceIn(0f, 1f)
        }
}

data class DownloadedMangaSummary(
    val mangaId: Long,
    val mangaTitle: String,
    val coverUrl: String?,
    val publicUrl: String,
    val sourceName: String,
    val downloadedChapterCount: Int,
    val updatedAt: Long
)

class ChapterDownloadManager(
    private val service: MangaService,
    private val userStore: UserDataStore? = null
) {
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var customDownloadsDir: File? = null
        private set

    val defaultDownloadsDir: File
        get() = (customDownloadsDir ?: File(
            System.getProperty("user.home"),
            ".kotatsu-desktop.fork/downloads"
        )).apply { mkdirs() }

    @Volatile
    private var maxConcurrent: Int = 2

    @Volatile
    private var downloadSemaphore = Semaphore(2)

    fun configure(customDir: String, maxConcurrentDownloads: Int) {
        val trimmed = customDir.trim()
        customDownloadsDir = if (trimmed.isNotBlank()) File(trimmed).apply { mkdirs() } else null
        val clamped = maxConcurrentDownloads.coerceIn(1, 6)
        if (clamped != maxConcurrent) {
            maxConcurrent = clamped
            downloadSemaphore = Semaphore(clamped)
        }
    }

    private val _tasks = MutableStateFlow<Map<Long, MangaDownloadTask>>(emptyMap())
    val tasks: StateFlow<Map<Long, MangaDownloadTask>> = _tasks.asStateFlow()

    private val activeJobs = mutableMapOf<Long, Job>()
    private val pausedMangaIds = mutableSetOf<Long>()


    fun getChapterDir(mangaId: Long, chapterId: Long, baseDir: File = defaultDownloadsDir): File =
        File(File(baseDir, mangaId.toString()), chapterId.toString())

    fun getDownloadedPageFiles(mangaId: Long, chapterId: Long): List<File> {
        val dir = getChapterDir(mangaId, chapterId)
        val marker = File(dir, ".complete")
        if (!dir.exists() || !marker.exists()) return emptyList()

        return dir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".cbz") }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun isChapterDownloaded(mangaId: Long, chapterId: Long): Boolean {
        val dir = getChapterDir(mangaId, chapterId)
        return File(dir, ".complete").exists() ||
                (dir.parentFile?.listFiles()?.any { it.name.endsWith("_${chapterId}.cbz") } == true)
    }

    fun deleteDownloadedChapter(mangaId: Long, chapterId: Long) {
        val dir = getChapterDir(mangaId, chapterId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        dir.parentFile?.listFiles()
            ?.filter { it.name.endsWith("_${chapterId}.cbz") }
            ?.forEach { it.delete() }
    }

    fun getAllDownloadedManga(userStore: UserDataStore): List<DownloadedMangaSummary> {
        if (!defaultDownloadsDir.exists()) return emptyList()
        val summaries = mutableListOf<DownloadedMangaSummary>()

        val favMap = userStore.getFavorites().associateBy { it.id }
        val histMap = userStore.getHistory().associate { it.manga.id to it.manga }

        defaultDownloadsDir.listFiles()?.filter { it.isDirectory }?.forEach { mangaDir ->
            val mangaId = mangaDir.name.toLongOrNull() ?: return@forEach
            val completedDirs = mangaDir.listFiles()?.count {
                (it.isDirectory && File(it, ".complete").exists()) || it.name.endsWith(".cbz")
            } ?: 0

            if (completedDirs > 0) {
                val saved = favMap[mangaId] ?: histMap[mangaId]
                val existingTask = _tasks.value[mangaId]
                summaries.add(
                    DownloadedMangaSummary(
                        mangaId = mangaId,
                        mangaTitle = saved?.title ?: existingTask?.mangaTitle ?: "Manga #$mangaId",
                        coverUrl = saved?.coverUrl ?: existingTask?.coverUrl,
                        publicUrl = saved?.publicUrl ?: existingTask?.publicUrl ?: "",
                        sourceName = saved?.sourceName ?: existingTask?.sourceName ?: "",
                        downloadedChapterCount = completedDirs,
                        updatedAt = mangaDir.lastModified()
                    )
                )
            }
        }
        return summaries.sortedByDescending { it.updatedAt }
    }

    fun hasDownloadedChapters(mangaId: Long): Boolean {
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        if (!mangaDir.exists() || !mangaDir.isDirectory) return false
        return mangaDir.listFiles()?.any { file ->
            (file.isDirectory && (file.listFiles()?.isNotEmpty() == true)) ||
                    file.name.endsWith(".cbz", ignoreCase = true)
        } == true
    }

    fun getDownloadedChapterCount(mangaId: Long): Int {
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        if (!mangaDir.exists() || !mangaDir.isDirectory) return 0
        return mangaDir.listFiles()?.count { file ->
            (file.isDirectory && (file.listFiles()?.isNotEmpty() == true)) ||
                    file.name.endsWith(".cbz", ignoreCase = true)
        } ?: 0
    }


    @OptIn(org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
    fun getLocalChapterPages(
        mangaId: Long,
        chapterId: Long,
        source: org.koitharu.kotatsu.parsers.model.MangaParserSource
    ): List<org.koitharu.kotatsu.parsers.model.MangaPage>? {
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        if (!mangaDir.exists()) return null

        // 1. Check extracted chapter directory (e.g., <mangaId>/<chapterId>/001.jpg)
        val chapterDir = File(mangaDir, chapterId.toString())
        if (chapterDir.exists() && chapterDir.isDirectory && File(chapterDir, ".complete").exists()) {
            val imageFiles = chapterDir.listFiles()
                ?.filter { it.isFile && CompanionCbzArchive.isImageEntryName(it.name) }
                ?.sortedBy { it.name }
                .orEmpty()
            if (imageFiles.isNotEmpty()) {
                return imageFiles.mapIndexed { index, file ->
                    org.koitharu.kotatsu.parsers.model.MangaPage(
                        id = (chapterId * 10_000L) + index,
                        url = file.toURI().toString(),
                        preview = null,
                        source = source
                    )
                }
            }
        }
        // 2. Check .cbz archive (matches either <chapterId>.cbz or <title>_<chapterId>.cbz)
        val cbzFile = mangaDir.listFiles()?.firstOrNull {
            it.isFile && (it.name.equals("$chapterId.cbz", ignoreCase = true) ||
                    it.name.endsWith("_$chapterId.cbz", ignoreCase = true))
        }
        if (cbzFile != null) {

            val extractDir = File(System.getProperty("java.io.tmpdir"), "kotatsu_cbz_${mangaId}_$chapterId").apply { mkdirs() }
            val existing = extractDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
            val filesToUse = if (existing.isNotEmpty()) {
                existing
            } else {
                val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
                java.util.zip.ZipFile(cbzFile).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory && CompanionCbzArchive.isImageEntryName(it.name) }
                        .sortedBy { it.name }
                        .take(5000)
                        .forEachIndexed { idx, entry ->
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(java.util.Locale.US)
                                .takeIf { it.all(Char::isLetterOrDigit) } ?: "jpg"
                            val out = CompanionCbzArchive.resolveSafeDestFile(extractDir, String.format("%04d.%s", idx, ext))
                            zip.getInputStream(entry).use { input ->
                                java.io.BufferedOutputStream(out.outputStream(), 64 * 1024).use { output ->
                                    CompanionCbzArchive.copyBounded(input, output, cumulativeExtractedBytes = totalBytes)
                                }
                            }
                        }
                }
                extractDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
            }
            if (filesToUse.isNotEmpty()) {
                return filesToUse.mapIndexed { index, file ->
                    org.koitharu.kotatsu.parsers.model.MangaPage(
                        id = (chapterId * 10_000L) + index,
                        url = file.toURI().toString(),
                        preview = null,
                        source = source
                    )
                }
            }
        }

        return null
    }


    @OptIn(DirectParsersAccess::class)
    fun togglePause(mangaId: Long) {
        val current = _tasks.value[mangaId] ?: return
        if (current.status == DownloadTaskStatus.DOWNLOADING) {
            pausedMangaIds.add(mangaId)
            _tasks.value = _tasks.value + (mangaId to current.copy(status = DownloadTaskStatus.PAUSED))
        } else if (current.status == DownloadTaskStatus.PAUSED) {
            pausedMangaIds.remove(mangaId)
            _tasks.value = _tasks.value + (mangaId to current.copy(status = DownloadTaskStatus.DOWNLOADING))
        }
    }

    fun cancelDownload(mangaId: Long) {
        pausedMangaIds.remove(mangaId)
        activeJobs[mangaId]?.cancel()
        activeJobs.remove(mangaId)
        _tasks.value = _tasks.value - mangaId
    }


    @OptIn(DirectParsersAccess::class)
    fun enqueueChaptersDownload(
        manga: Manga,
        chaptersToDownload: List<MangaChapter>,
        source: MangaParserSource,
        format: DownloadFormat = DownloadFormat.IMAGES,
        destinationDir: File = defaultDownloadsDir,
        onChapterCompleted: () -> Unit = {}
    ) {
        if (chaptersToDownload.isEmpty()) return

        // Cancel any previous running job for this manga before starting the new batch
        activeJobs[manga.id]?.cancel()
        pausedMangaIds.remove(manga.id)

        val initialTask = MangaDownloadTask(
            mangaId = manga.id,
            mangaTitle = manga.title,
            coverUrl = manga.largeCoverUrl ?: manga.coverUrl,
            publicUrl = manga.publicUrl,
            sourceName = source.name,
            totalChaptersToDownload = chaptersToDownload.size,
            completedChapters = 0,
            currentChapterTitle = chaptersToDownload.first().title ?: "Chapter ${chaptersToDownload.first().number}",
            status = DownloadTaskStatus.DOWNLOADING,
            retryManga = manga,
            retryChapters = chaptersToDownload,
            retrySource = source,
            retryFormat = format,
            retryDestinationDir = destinationDir
        )

        _tasks.value = _tasks.value + (manga.id to initialTask)



        val job = managerScope.launch {
            updateTask(manga.id) { it.copy(status = DownloadTaskStatus.QUEUED) }
            downloadSemaphore.withPermit {
                try {
                    val baseReferer = runCatching { service.getSourceBaseUrl(source) }.getOrDefault(manga.publicUrl)

                    chaptersToDownload.forEachIndexed { chIndex, chapter ->
                        while (manga.id in pausedMangaIds) {
                            delay(300L)
                        }

                        val chTitle = chapter.title ?: "Chapter ${chapter.number}"
                        updateTask(manga.id) {
                            it.copy(
                                completedChapters = chIndex,
                                currentChapterTitle = chTitle,
                                currentChapterPage = 0,
                                currentChapterTotalPages = 0,
                                status = DownloadTaskStatus.DOWNLOADING,
                                errorMessage = null
                            )
                        }

                        if (chIndex > 0) delay(450L)
                        downloadSingleChapterInternal(
                            manga = manga,
                            chapter = chapter,
                            source = source,
                            baseReferer = baseReferer,
                            format = format,
                            destinationDir = destinationDir
                        ) { pageIdx, totalPages, deltaBytes ->
                            updateTask(manga.id) {
                                val newBytes = it.bytesDownloaded + deltaBytes
                                val elapsedSec = ((System.currentTimeMillis() - it.startedAtMillis).coerceAtLeast(500L)) / 1000.0
                                val speed = (newBytes / elapsedSec).toLong()
                                it.copy(
                                    currentChapterPage = pageIdx + 1,
                                    currentChapterTotalPages = totalPages,
                                    bytesDownloaded = newBytes,
                                    speedBytesPerSec = speed
                                )
                            }
                        }

                        withContext(Dispatchers.Main) {
                            onChapterCompleted()
                        }
                    }

                    val completedTask = _tasks.value[manga.id]
                    updateTask(manga.id) {
                        it.copy(
                            completedChapters = chaptersToDownload.size,
                            currentChapterPage = it.currentChapterTotalPages,
                            status = DownloadTaskStatus.COMPLETED,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                    userStore?.recordDownloadHistory(
                        DownloadHistoryEntry(
                            id = "${manga.id}_${System.currentTimeMillis()}",
                            mangaId = manga.id,
                            mangaTitle = manga.title,
                            sourceName = source.name,
                            chaptersCount = chaptersToDownload.size,
                            totalBytes = completedTask?.bytesDownloaded ?: 0L,
                            status = "COMPLETED"
                        )
                    )
                    persistActiveQueue()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val friendlyError = when {
                        e.message?.contains("429") == true -> "Too many requests (HTTP 429). Try again later."
                        else -> e.message ?: "Download error occurred"
                    }
                    updateTask(manga.id) {
                        it.copy(
                            status = DownloadTaskStatus.ERROR,
                            errorMessage = friendlyError,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                    userStore?.recordDownloadHistory(
                        DownloadHistoryEntry(
                            id = "${manga.id}_${System.currentTimeMillis()}",
                            mangaId = manga.id,
                            mangaTitle = manga.title,
                            sourceName = source.name,
                            chaptersCount = chaptersToDownload.size,
                            totalBytes = _tasks.value[manga.id]?.bytesDownloaded ?: 0L,
                            status = "FAILED",
                            errorMessage = friendlyError
                        )
                    )
                    persistActiveQueue()
                } finally {
                    activeJobs.remove(manga.id)
                }
            }
        }
        activeJobs[manga.id] = job
        persistActiveQueue()
    }
    private inline fun updateTask(mangaId: Long, transform: (MangaDownloadTask) -> MangaDownloadTask) {
        val existing = _tasks.value[mangaId] ?: return
        _tasks.value = _tasks.value + (mangaId to transform(existing))
    }
    @OptIn(DirectParsersAccess::class)
    private suspend fun downloadSingleChapterInternal(
        manga: Manga,
        chapter: MangaChapter,
        source: MangaParserSource,
        baseReferer: String,
        format: DownloadFormat,
        destinationDir: File,
        onPageProgress: suspend (Int, Int, Long) -> Unit
    ) {
        val chapterDir = getChapterDir(manga.id, chapter.id, destinationDir)
        if (chapterDir.exists()) {
            chapterDir.deleteRecursively()
        }
        chapterDir.mkdirs()
        val pages = service.getChapterPages(source, chapter)
        if (pages.isEmpty()) {
            throw IllegalStateException("Chapters list / pages must not be empty")
        }
        val downloadedFiles = mutableListOf<File>()
        pages.forEachIndexed { index, page ->
            while (manga.id in pausedMangaIds) {
                delay(300L)
            }
            val imageUrl = service.resolvePageImageUrl(source, page)
            val ext = imageUrl.substringAfterLast('.', "jpg")
                .substringBefore('?')
                .takeIf { it.length in 3..4 } ?: "jpg"
            val outFile = File(chapterDir, "%04d.%s".format(index + 1, ext))


            val parserHeaders = service.getParserRequestHeaders(source)
            val reqBuilder = okhttp3.Request.Builder()
                .url(imageUrl)
                .tag(MangaParserSource::class.java, source)
            var hasReferer = false
            var hasUa = false
            for (i in 0 until parserHeaders.size) {
                val name = parserHeaders.name(i)
                if (name.equals("Referer", ignoreCase = true)) hasReferer = true
                if (name.equals("User-Agent", ignoreCase = true)) hasUa = true
                reqBuilder.header(name, parserHeaders.value(i))
            }
            if (!hasReferer && baseReferer.startsWith("http", ignoreCase = true)) {
                reqBuilder.header("Referer", baseReferer)
            }
            if (!hasUa) {
                reqBuilder.header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                )
            }
            if (index > 0) delay(140L)
            val request = reqBuilder.build()

            var attempt = 0
            var savedBytes: ByteArray? = null
            var lastErrMsg = "Download failed"
            while (attempt < 4 && savedBytes == null) {
                while (manga.id in pausedMangaIds) {
                    delay(300L)
                }
                val resultPair = service.imageHttpClient.newCall(request).execute().use { response ->
                    val code = response.code
                    val retryAfterHdr = response.header("Retry-After")
                    val bodyBytes = if (response.isSuccessful) response.body.bytes() else ByteArray(0)
                    Triple(code, retryAfterHdr, bodyBytes)
                }
                val (code, retryAfterHdr, bodyBytes) = resultPair
                if (code in 200..299 && bodyBytes.isNotEmpty()) {
                    savedBytes = bodyBytes
                } else if (code == 429 || code in 502..504) {
                    attempt++
                    val headerSec = retryAfterHdr?.toLongOrNull()?.coerceIn(1L, 30L)
                    val waitMs = if (headerSec != null) headerSec * 1000L else (1800L * (1 shl attempt)).coerceAtMost(16_000L)
                    lastErrMsg = if (code == 429) "HTTP 429 rate limited (waiting ${waitMs / 1000}s)..." else "HTTP $code transient error"
                    if (attempt < 4) {
                        delay(waitMs)
                    }
                } else {
                    throw IllegalStateException(if (code in 200..299) "Empty image body" else "HTTP $code")
                }
            }
            val bytes = savedBytes ?: throw IllegalStateException(lastErrMsg)
            outFile.writeBytes(bytes)
            downloadedFiles.add(outFile)
            onPageProgress(index, pages.size, bytes.size.toLong())
        }
        if (format == DownloadFormat.CBZ) {
            val safeTitle = (chapter.title ?: "Chapter_${chapter.number}")
                .replace(Regex("[^a-zA-Z0-9.-]"), "")
            val cbzFile = File(chapterDir.parentFile, "${safeTitle}_${chapter.id}.cbz")
            ZipOutputStream(cbzFile.outputStream().buffered()).use { zos ->
                downloadedFiles.forEach { imgFile ->
                    zos.putNextEntry(ZipEntry(imgFile.name))
                    zos.write(imgFile.readBytes())
                    zos.closeEntry()
                }
            }
            chapterDir.deleteRecursively()
        } else {
            File(chapterDir, ".complete").writeText("ok")
        }
    }

    @OptIn(DirectParsersAccess::class)
    fun retryDownload(mangaId: Long) {
        val task = _tasks.value[mangaId] ?: return
        val manga = task.retryManga ?: return
        val source = task.retrySource ?: return
        if (task.retryChapters.isEmpty()) return

        enqueueChaptersDownload(
            manga = manga,
            chaptersToDownload = task.retryChapters,
            source = source,
            format = task.retryFormat,
            destinationDir = task.retryDestinationDir
        )
    }

    fun deleteAllDownloadsForManga(mangaId: Long) {
        cancelDownload(mangaId)
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        if (mangaDir.exists()) {
            mangaDir.deleteRecursively()
        }
    }

    @OptIn(DirectParsersAccess::class)
    fun moveToTopPriority(mangaId: Long) {
        val current = _tasks.value[mangaId] ?: return
        val maxPrio = (_tasks.value.values.maxOfOrNull { it.priority } ?: 0) + 1
        _tasks.value = _tasks.value + (mangaId to current.copy(priority = maxPrio))
    }

    fun calculateStorageUsageBytes(): Long {
        if (!defaultDownloadsDir.exists()) return 0L
        return defaultDownloadsDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    @OptIn(DirectParsersAccess::class)
    private fun persistActiveQueue() {
        val store = userStore ?: return
        val active = _tasks.value.values
            .filter { it.status == DownloadTaskStatus.DOWNLOADING || it.status == DownloadTaskStatus.PAUSED || it.status == DownloadTaskStatus.QUEUED }
            .mapNotNull { task ->
                val manga = task.retryManga ?: return@mapNotNull null
                val src = task.retrySource ?: return@mapNotNull null
                PersistedDownloadTask(
                    manga = SavedManga.fromKotatsuManga(manga, src),
                    chapterIds = task.retryChapters.map { it.id },
                    formatName = task.retryFormat.name,
                    destinationDir = task.retryDestinationDir.absolutePath,
                    statusName = task.status.name
                )
            }
        store.savePersistedDownloads(active)
    }

    @OptIn(DirectParsersAccess::class)
    fun restorePersistedQueue() {
        val store = userStore ?: return
        val persisted = store.getPersistedDownloads()
        if (persisted.isEmpty()) return
        managerScope.launch {
            persisted.forEach { item ->
                val manga = item.manga.toKotatsuManga() ?: return@forEach
                val src = runCatching { MangaParserSource.valueOf(item.manga.sourceName) }.getOrNull() ?: return@forEach
                val cachedChapters = store.getCachedDetails(manga.id)?.chapters
                    ?.mapNotNull { it.toKotatsuChapter() }
                    ?.filter { it.id in item.chapterIds }
                    .orEmpty()
                if (cachedChapters.isNotEmpty()) {
                    val fmt = runCatching { DownloadFormat.valueOf(item.formatName) }.getOrDefault(DownloadFormat.IMAGES)
                    val dest = item.destinationDir.takeIf { it.isNotBlank() }?.let { File(it) } ?: defaultDownloadsDir
                    enqueueChaptersDownload(manga, cachedChapters, src, fmt, dest)
                }
            }
        }
    }

    /**
     * Imports a local comic/manga archive (`.cbz`, `.zip`, `.cbr`, `.cb7`, `.cbt`, `.pdf`) into the offline library.
     */
    @OptIn(DirectParsersAccess::class)
    fun importLocalArchive(archiveFile: File, store: UserDataStore): Result<SavedManga> = runCatching {
        require(archiveFile.exists() && archiveFile.isFile) { "Archive file does not exist." }
        val ext = archiveFile.extension.lowercase()
        if (ext == "cbz" || ext == "zip") {
            return importCbzArchive(archiveFile, store)
        }
        val sha = CompanionCbzArchive.computeFileSha256(archiveFile)
        val fallbackTitle = archiveFile.nameWithoutExtension.ifBlank { "Imported Manga" }
        val existingBySha = store.findChapterByCbzSha(sha)
        val mangaId = existingBySha?.first
            ?: -(kotlin.math.abs((fallbackTitle.lowercase() + "|" + sha.take(12)).hashCode().toLong()) + 10_000L)
        val chapterId = existingBySha?.second ?: (mangaId * 10L - 1L)

        val mangaDir = File(defaultDownloadsDir, mangaId.toString()).apply { mkdirs() }
        val chapterDir = File(mangaDir, chapterId.toString())
        if (chapterDir.exists()) {
            chapterDir.deleteRecursively()
        }
        val extracted = LocalArchiveExtractor.extractToChapterDir(archiveFile, chapterDir)
        File(chapterDir, ".complete").writeText("ok")

        val coverFile = File(mangaDir, ".cover.jpg")
        val firstPage = extracted.firstOrNull()
        if (firstPage != null && !coverFile.exists()) {
            runCatching { firstPage.copyTo(coverFile, overwrite = true) }
        }
        val coverUri = (coverFile.takeIf { it.exists() } ?: firstPage)?.toURI()?.toString()

        val savedManga = SavedManga(
            id = mangaId,
            title = fallbackTitle,
            url = archiveFile.toURI().toString(),
            publicUrl = "local://$ext/$mangaId",
            coverUrl = coverUri,
            largeCoverUrl = coverUri,
            sourceName = MangaParserSource.MANGADEX.name
        )
        val cachedChapter = CachedChapter(
            id = chapterId,
            title = archiveFile.nameWithoutExtension,
            number = 1f,
            volume = 0,
            url = "local://$ext/$mangaId/$chapterId",
            uploadDate = System.currentTimeMillis(),
            sourceName = MangaParserSource.MANGADEX.name
        )
        store.recordCbzArchiveSha(mangaId, chapterId, sha)
        store.importCompanionMangaAndChapters(
            manga = savedManga,
            chapter = cachedChapter,
            description = "Imported local ${ext.uppercase()} archive (${extracted.size} pages)",
            addToFavorites = true
        )
        store.getFavorites().find { it.id == mangaId }
            ?: error("Imported manga record missing for ${archiveFile.name}")
    }

    /**
     * Imports a local CBZ/ZIP archive into the offline library under a stable synthetic local manga ID
     * (or uses embedded `.kotatsu-meta.json` metadata when transferred from Companion).
     */
    @OptIn(DirectParsersAccess::class)
    fun importCbzArchive(archiveFile: File, store: UserDataStore): Result<SavedManga> = runCatching {
        require(archiveFile.exists() && archiveFile.isFile) { "Archive file does not exist." }
        val sha = CompanionCbzArchive.computeFileSha256(archiveFile)
        val (embeddedMeta, pageCount) = CompanionCbzArchive.inspectCbzMetadata(archiveFile)
        val res = importCompanionCbz(
            cbzFile = archiveFile,
            store = store,
            explicitMeta = embeddedMeta,
            sha256 = sha,
            duplicatePolicy = "REPLACE",
            fallbackTitle = archiveFile.nameWithoutExtension.ifBlank { "Imported Manga" }
        )
        require(res.success) { res.message ?: "Failed to import ${archiveFile.name}" }
        store.getFavorites().find { it.id == res.mangaId }
            ?: error("Imported manga record missing for ${archiveFile.name} (pages=$pageCount)")
    }

    @OptIn(DirectParsersAccess::class)
    fun importCompanionCbz(
        cbzFile: File,
        store: UserDataStore,
        explicitMeta: CbzPackageMeta? = null,
        sha256: String = CompanionCbzArchive.computeFileSha256(cbzFile),
        duplicatePolicy: String = "ASK",
        fallbackTitle: String = cbzFile.nameWithoutExtension.ifBlank { "Imported Manga" }
    ): UploadCommitResponse {
        val (embeddedMeta, inspectedCount) = CompanionCbzArchive.inspectCbzMetadata(cbzFile)
        val meta = explicitMeta ?: embeddedMeta
        val existingBySha = store.findChapterByCbzSha(sha256)

        val mangaTitle = meta?.manga?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle
        val mangaId = meta?.manga?.mangaId?.takeIf { it != 0L }
            ?: existingBySha?.first
            ?: -(kotlin.math.abs((mangaTitle.lowercase() + "|" + sha256.take(12)).hashCode().toLong()) + 10_000L)
        val chapterId = meta?.chapter?.chapterId?.takeIf { it != 0L }
            ?: existingBySha?.second
            ?: (mangaId * 10L - 1L)

        val alreadyDownloaded = isChapterDownloaded(mangaId, chapterId)
        val isDuplicate = existingBySha != null || alreadyDownloaded
        if (isDuplicate && duplicatePolicy.equals("SKIP", ignoreCase = true)) {
            return UploadCommitResponse(
                success = true,
                mangaId = mangaId,
                chapterId = chapterId,
                sha256Verified = true,
                importedAsDuplicateReplaced = false,
                message = "Skipped duplicate chapter (already in library)."
            )
        }

        val mangaDir = File(defaultDownloadsDir, mangaId.toString()).apply { mkdirs() }
        val chapterDir = File(mangaDir, chapterId.toString())
        if (chapterDir.exists()) {
            chapterDir.deleteRecursively()
        }
        val extracted = CompanionCbzArchive.extractImagesSafely(cbzFile, chapterDir)
        File(chapterDir, ".complete").writeText("ok")

        val coverFile = File(mangaDir, ".cover.jpg")
        val resolvedCover = CompanionCbzArchive.extractCoverIfPresent(cbzFile, coverFile)
            ?: extracted.firstOrNull()
        val coverUri = resolvedCover?.toURI()?.toString()

        val rawSourceName = meta?.manga?.sourceName?.takeIf {
            runCatching { MangaParserSource.valueOf(it) }.isSuccess
        } ?: MangaParserSource.MANGADEX.name
        val chNumber = meta?.chapter?.number ?: 1f
        val chTitle = meta?.chapter?.title?.takeIf { it.isNotBlank() } ?: cbzFile.nameWithoutExtension

        val savedManga = SavedManga(
            id = mangaId,
            title = mangaTitle,
            altTitles = meta?.manga?.altTitles?.toSet() ?: emptySet(),
            url = meta?.manga?.url?.takeIf { it.isNotBlank() } ?: cbzFile.toURI().toString(),
            publicUrl = meta?.manga?.publicUrl?.takeIf { it.isNotBlank() } ?: "local://cbz/$mangaId",
            coverUrl = coverUri,
            largeCoverUrl = coverUri,
            authors = meta?.manga?.authors?.toSet() ?: emptySet(),
            stateName = meta?.manga?.stateName,
            sourceName = rawSourceName
        )
        val cachedChapter = CachedChapter(
            id = chapterId,
            title = chTitle,
            number = chNumber,
            volume = meta?.chapter?.volume ?: 0,
            url = "local://cbz/$mangaId/$chapterId",
            uploadDate = System.currentTimeMillis(),
            branch = meta?.chapter?.branch,
            sourceName = rawSourceName
        )

        store.recordCbzArchiveSha(mangaId, chapterId, sha256)
        store.importCompanionMangaAndChapters(
            manga = savedManga,
            chapter = cachedChapter,
            addToFavorites = true
        )

        return UploadCommitResponse(
            success = true,
            mangaId = mangaId,
            chapterId = chapterId,
            sha256Verified = true,
            importedAsDuplicateReplaced = isDuplicate,
            message = "Imported $mangaTitle — $chTitle (${maxOf(inspectedCount, extracted.size)} pages)"
        )
    }

    fun getCompanionCatalog(store: UserDataStore): List<CompanionCatalogMangaDto> {
        if (!defaultDownloadsDir.exists()) return emptyList()
        val favMap = store.getFavorites().associateBy { it.id }
        val histMap = store.getHistory().associate { it.manga.id to it.manga }

        return defaultDownloadsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { mangaDir ->
            val mangaId = mangaDir.name.toLongOrNull() ?: return@mapNotNull null
            val saved = favMap[mangaId] ?: histMap[mangaId]
            val cachedDetails = store.getCachedDetails(mangaId)
            val cachedChapterById = cachedDetails?.chapters?.associateBy { it.id }.orEmpty()

            val chapterDtos = mutableListOf<CompanionCatalogChapterDto>()
            val seenChIds = HashSet<Long>()

            mangaDir.listFiles()?.sortedBy { it.name }?.forEach { entry ->
                if (entry.isDirectory && File(entry, ".complete").exists()) {
                    val chId = entry.name.toLongOrNull() ?: return@forEach
                    if (!seenChIds.add(chId)) return@forEach
                    val imgs = entry.listFiles()?.filter { it.isFile && !it.name.startsWith(".") }?.sortedBy { it.name }.orEmpty()
                    if (imgs.isEmpty()) return@forEach
                    val chMeta = cachedChapterById[chId]
                    val size = imgs.sumOf { it.length() }
                    val colorBundle = com.margacis2.kotatsu.ai.colorization.ColorizationService.resolveCachedPagesForChapter(
                        appRootDir = store.getAppDir(),
                        chapterId = chId,
                        sourceName = saved?.sourceName.orEmpty(),
                        localPageFiles = imgs
                    )
                    chapterDtos.add(
                        CompanionCatalogChapterDto(
                            chapterId = chId,
                            title = chMeta?.title ?: "Chapter $chId",
                            number = chMeta?.number ?: 0f,
                            volume = chMeta?.volume ?: 0,
                            branch = chMeta?.branch,
                            archiveSha256 = store.getCbzArchiveSha(mangaId, chId),
                            sizeBytes = size,
                            pageCount = imgs.size,
                            isCbzFile = false,
                            hasColorizedPages = colorBundle.filesByPageIndex.isNotEmpty()
                        )
                    )
                } else if (entry.isFile && entry.name.endsWith(".cbz", ignoreCase = true)) {
                    val chId = entry.nameWithoutExtension.substringAfterLast('_').toLongOrNull()
                        ?: (-kotlin.math.abs(entry.name.hashCode().toLong()) - 1L)
                    if (!seenChIds.add(chId)) return@forEach
                    val chMeta = cachedChapterById[chId]
                    val existingSha = store.getCbzArchiveSha(mangaId, chId).ifBlank {
                        CompanionCbzArchive.computeFileSha256(entry).also {
                            store.recordCbzArchiveSha(mangaId, chId, it)
                        }
                    }
                    val (pkgMeta, imgCount) = runCatching { CompanionCbzArchive.inspectCbzMetadata(entry) }.getOrDefault(null to 0)
                    val colorBundle = com.margacis2.kotatsu.ai.colorization.ColorizationService.resolveCachedPagesForChapter(
                        appRootDir = store.getAppDir(),
                        chapterId = chId,
                        sourceName = saved?.sourceName.orEmpty()
                    )
                    chapterDtos.add(
                        CompanionCatalogChapterDto(
                            chapterId = chId,
                            title = chMeta?.title ?: pkgMeta?.chapter?.title ?: entry.nameWithoutExtension,
                            number = chMeta?.number ?: pkgMeta?.chapter?.number ?: 0f,
                            volume = chMeta?.volume ?: pkgMeta?.chapter?.volume ?: 0,
                            branch = chMeta?.branch ?: pkgMeta?.chapter?.branch,
                            archiveSha256 = existingSha,
                            sizeBytes = entry.length(),
                            pageCount = imgCount,
                            isCbzFile = true,
                            hasColorizedPages = colorBundle.filesByPageIndex.isNotEmpty() || (pkgMeta?.hasColorizedPages == true)
                        )
                    )
                }
            }

            if (chapterDtos.isEmpty()) return@mapNotNull null
            val coverFile = resolveLocalCoverFile(mangaId, saved)
            CompanionCatalogMangaDto(
                mangaId = mangaId,
                title = saved?.title ?: "Manga #$mangaId",
                altTitles = saved?.altTitles?.toList().orEmpty(),
                authors = saved?.authors?.toList().orEmpty(),
                sourceName = saved?.sourceName ?: "LOCAL_CBZ",
                url = saved?.url.orEmpty(),
                publicUrl = saved?.publicUrl.orEmpty(),
                stateName = saved?.stateName,
                coverAvailable = coverFile != null || !saved?.coverUrl.isNullOrBlank(),
                totalChaptersDownloaded = chapterDtos.size,
                totalSizeBytes = chapterDtos.sumOf { it.sizeBytes },
                chapters = chapterDtos.sortedWith(compareBy({ it.number }, { it.chapterId }))
            )
        }?.sortedBy { it.title }.orEmpty()
    }

    private val allowedCoverExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "jxl")

    fun resolveLocalCoverFile(mangaId: Long, saved: SavedManga? = null): File? {
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        val explicitCover = listOf(File(mangaDir, ".cover.jpg"), File(mangaDir, ".cover.png"))
            .firstOrNull { it.exists() && it.length() > 0L }
        if (explicitCover != null) return explicitCover
        val basePath = runCatching { defaultDownloadsDir.canonicalFile.toPath().normalize() }.getOrNull()
        if (basePath != null) {
            val uriCover = listOfNotNull(saved?.largeCoverUrl, saved?.coverUrl)
                .mapNotNull { raw ->
                    if (!raw.startsWith("file:", ignoreCase = true)) return@mapNotNull null
                    val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return@mapNotNull null
                    if (!uri.host.isNullOrBlank() || !uri.rawAuthority.isNullOrBlank()) return@mapNotNull null
                    val candidate = runCatching { File(uri).canonicalFile }.getOrNull() ?: return@mapNotNull null
                    val candPath = candidate.toPath().normalize()
                    if (!candPath.startsWith(basePath) || candPath == basePath) return@mapNotNull null
                    if (java.nio.file.Files.isSymbolicLink(candPath)) return@mapNotNull null
                    val ext = candidate.extension.lowercase(java.util.Locale.US)
                    if (ext !in allowedCoverExtensions) return@mapNotNull null
                    candidate.takeIf { it.isFile && it.length() > 0L }
                }
                .firstOrNull()
            if (uriCover != null) return uriCover
        }
        return mangaDir.listFiles()
            ?.firstOrNull { it.isDirectory && File(it, ".complete").exists() }
            ?.listFiles()
            ?.filter { it.isFile && CompanionCbzArchive.isImageEntryName(it.name) }
            ?.minByOrNull { it.name }
    }

    /**
     * Prepares a shareable normalized CBZ on disk (in `shareCacheDir`) via streaming I/O
     * for either an extracted chapter directory, an existing downloaded CBZ, or an external `.cbz` file.
     */
    fun prepareChapterCbzForShare(
        mangaId: Long,
        chapterId: Long,
        store: UserDataStore,
        shareCacheDir: File,
        transferId: String = "tr_${mangaId}_${chapterId}_${System.currentTimeMillis()}",
        explicitSourceCbz: File? = null
    ): Pair<File, CbzTransferManifest> {
        shareCacheDir.mkdirs()
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        val saved = store.getFavorites().find { it.id == mangaId }
            ?: store.getHistory().find { it.manga.id == mangaId }?.manga
        val chCached = store.getCachedDetails(mangaId)?.chapters?.find { it.id == chapterId }
        val prefs = store.getPerMangaReaderSettings(mangaId)
        val hist = store.getHistoryForManga(mangaId)

        val sourceItem: File = when {
            explicitSourceCbz != null && explicitSourceCbz.exists() -> explicitSourceCbz
            else -> {
                val dir = File(mangaDir, chapterId.toString())
                if (dir.exists() && File(dir, ".complete").exists()) {
                    dir
                } else {
                    mangaDir.listFiles()?.firstOrNull {
                        it.isFile && (it.name.equals("$chapterId.cbz", ignoreCase = true) ||
                            it.name.endsWith("_$chapterId.cbz", ignoreCase = true))
                    } ?: error("Downloaded chapter files not found for manga=$mangaId chapter=$chapterId")
                }
            }
        }

        val embeddedMeta = if (explicitSourceCbz != null && explicitSourceCbz.isFile) {
            runCatching { CompanionCbzArchive.inspectCbzMetadata(explicitSourceCbz).first }.getOrNull()
        } else null
        val mangaTitle = saved?.title
            ?: embeddedMeta?.manga?.title?.takeIf { it.isNotBlank() }
            ?: explicitSourceCbz?.nameWithoutExtension
            ?: "Manga $mangaId"
        val chTitle = chCached?.title?.takeIf { it.isNotBlank() }
            ?: embeddedMeta?.chapter?.title?.takeIf { it.isNotBlank() }
            ?: if (explicitSourceCbz != null) "Chapter 1"
            else if (chCached != null && chCached.number > 0f) "Chapter ${chCached.number}"
            else "Chapter $chapterId"
        val chNumber = chCached?.number ?: embeddedMeta?.chapter?.number ?: 1f
        val safeManga = mangaTitle.replace(Regex("[^a-zA-Z0-9._ -]"), "_").trim().take(60).ifBlank { "manga" }
        val safeCh = chTitle.replace(Regex("[^a-zA-Z0-9._ -]"), "_").trim().take(50).ifBlank { "ch_$chapterId" }
        val targetCbz = File(shareCacheDir, "${safeManga}_${safeCh}_${chapterId}.cbz")

        val localImgs = if (sourceItem.isDirectory) {
            sourceItem.listFiles()
                ?.filter { it.isFile && CompanionCbzArchive.isImageEntryName(it.name) }
                ?.sortedWith(compareBy({ CompanionCbzArchive.naturalSortKey(it.name) }, { it.name }))
                .orEmpty()
        } else emptyList()
        val colorBundle = if (explicitSourceCbz == null) {
            com.margacis2.kotatsu.ai.colorization.ColorizationService.resolveCachedPagesForChapter(
                appRootDir = store.getAppDir(),
                chapterId = chapterId,
                sourceName = saved?.sourceName.orEmpty(),
                localPageFiles = localImgs
            )
        } else com.margacis2.kotatsu.ai.colorization.ColorizationService.ChapterColorizedBundle(emptyMap())

        val packageMeta = CbzPackageMeta(
            manga = CompanionMangaMetaDto(
                mangaId = mangaId,
                title = mangaTitle,
                altTitles = saved?.altTitles?.toList().orEmpty(),
                authors = saved?.authors?.toList().orEmpty(),
                sourceName = saved?.sourceName ?: "LOCAL_CBZ",
                url = saved?.url.orEmpty(),
                publicUrl = saved?.publicUrl.orEmpty(),
                stateName = saved?.stateName,
                isNsfw = saved?.isNsfw ?: false
            ),
            chapter = CompanionChapterMetaDto(
                chapterId = chapterId,
                title = chTitle,
                number = chNumber,
                volume = chCached?.volume ?: 0,
                branch = chCached?.branch,
                sourceName = saved?.sourceName ?: "LOCAL_CBZ"
            ),
            readingDirection = when {
                prefs?.readerModeName == "WEBTOON" -> "WEBTOON"
                prefs?.isRightToLeft == true -> "RTL"
                else -> "LTR"
            },
            lastPageIndex = if (hist?.lastChapterId == chapterId) hist.lastPageIndex else 0,
            hasColorizedPages = colorBundle.filesByPageIndex.isNotEmpty() || (embeddedMeta?.hasColorizedPages == true),
            defaultShowColorized = colorBundle.filesByPageIndex.isNotEmpty() || (embeddedMeta?.defaultShowColorized == true),
            colorizedModelName = colorBundle.modelName.ifBlank { embeddedMeta?.colorizedModelName.orEmpty() },
            colorizedPresetName = colorBundle.presetName.ifBlank { embeddedMeta?.colorizedPresetName.orEmpty() },
            colorizedStyleName = colorBundle.styleName.ifBlank { embeddedMeta?.colorizedStyleName.orEmpty() }
        )

        val coverFile = resolveLocalCoverFile(mangaId, saved)
        val sizeBytes = CompanionCbzArchive.buildNormalizedCbz(
            sourceDirOrCbz = sourceItem,
            targetCbz = targetCbz,
            packageMeta = packageMeta,
            extraCoverFile = coverFile,
            colorizedPagesByIndex = colorBundle.filesByPageIndex
        )
        val sha256 = CompanionCbzArchive.computeFileSha256(targetCbz)
        store.recordCbzArchiveSha(mangaId, chapterId, sha256)

        val (_, finalPages) = CompanionCbzArchive.inspectCbzMetadata(targetCbz)
        val chunkSize = DEFAULT_CHUNK_SIZE_BYTES
        val totalChunks = ((sizeBytes + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)

        val manifest = CbzTransferManifest(
            transferId = transferId,
            fileName = targetCbz.name,
            fileSizeBytes = sizeBytes,
            sha256 = sha256,
            chunkSizeBytes = chunkSize,
            totalChunks = totalChunks,
            mangaMeta = packageMeta.manga,
            chapterMeta = packageMeta.chapter.copy(pageCount = finalPages)
        )
        return targetCbz to manifest
    }

    /**
     * Exports all downloaded chapters of a manga into a single CBZ archive in targetDir.
     */
    fun exportMangaToCbz(mangaId: Long, mangaTitle: String, targetDir: File): Result<File> = runCatching {
        val mangaDir = File(defaultDownloadsDir, mangaId.toString())
        require(mangaDir.exists()) { "No downloaded chapters found for $mangaTitle" }
        val safeName = mangaTitle.replace(Regex("[^a-zA-Z0-9._ -]"), "_").trim().ifBlank { "manga_$mangaId" }
        val outFile = File(targetDir, "$safeName.cbz")
        var entriesAdded = 0
        ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
            mangaDir.listFiles()?.sortedBy { it.name }?.forEach { item ->
                if (item.isDirectory && File(item, ".complete").exists()) {
                    item.listFiles()
                        ?.filter { it.isFile && !it.name.startsWith(".") }
                        ?.sortedBy { it.name }
                        ?.forEach { img ->
                            zos.putNextEntry(ZipEntry("${item.name}/${img.name}"))
                            zos.write(img.readBytes())
                            zos.closeEntry()
                            entriesAdded++
                        }
                } else if (item.isFile && item.name.endsWith(".cbz", ignoreCase = true)) {
                    ZipFile(item).use { inner ->
                        inner.entries().asSequence()
                            .filter { !it.isDirectory && CompanionCbzArchive.isSafeArchiveEntryName(it.name) }
                            .sortedBy { it.name }
                            .forEach { e ->
                            zos.putNextEntry(ZipEntry("${item.nameWithoutExtension}/${e.name}"))
                            inner.getInputStream(e).use { zos.write(it.readBytes()) }
                            zos.closeEntry()
                            entriesAdded++
                        }
                    }
                }
            }
        }
        require(entriesAdded > 0) { "No valid chapter pages found to export." }
        outFile
    }

    /**
     * Scans download folders for incomplete/corrupted chapters and returns count of cleaned-up broken folders.
     */
    fun verifyAndCleanCorruptedDownloads(): Int {
        if (!defaultDownloadsDir.exists()) return 0
        var cleaned = 0
        defaultDownloadsDir.listFiles()?.filter { it.isDirectory }?.forEach { mangaDir ->
            mangaDir.listFiles()?.forEach { item ->
                if (item.isDirectory) {
                    val hasMarker = File(item, ".complete").exists()
                    val hasImages = item.listFiles()?.any { !it.name.startsWith(".") && it.length() > 0 } == true
                    if (!hasMarker || !hasImages) {
                        item.deleteRecursively()
                        cleaned++
                    }
                } else if (item.isFile && item.name.endsWith(".cbz", ignoreCase = true)) {
                    val valid = runCatching {
                        ZipFile(item).use { it.size() > 0 }
                    }.getOrDefault(false)
                    if (!valid) {
                        item.delete()
                        cleaned++
                    }
                }
            }
        }
        return cleaned
    }
}