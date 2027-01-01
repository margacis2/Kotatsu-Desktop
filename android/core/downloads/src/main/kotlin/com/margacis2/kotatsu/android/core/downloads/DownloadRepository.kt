package com.margacis2.kotatsu.android.core.downloads

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.DownloadTaskEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.companion.core.CbzPackageMeta
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto
import com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto
import com.margacis2.kotatsu.companion.core.CompanionSyncMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class StorageStats(
    val downloadedBytes: Long,
    val cacheBytes: Long,
    val colorizationBytes: Long,
    val freeDeviceBytes: Long,
    val aiModelsBytes: Long = 0L,
    val translationCacheBytes: Long = 0L,
    val panelCacheBytes: Long = 0L
)

class DownloadRepository(
    private val context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack,
    private val mangaRepo: AndroidMangaRepository
) {
    private val workManager by lazy { WorkManager.getInstance(context.applicationContext) }
    private val controlFlags = ConcurrentHashMap<String, String>() // PAUSE / CANCEL / DELETE
    private val activeCallByTaskId = ConcurrentHashMap<String, Call>()
    private val queueExecutionMutex = Mutex()
    private val hostCooldownUntilMs = ConcurrentHashMap<String, Long>()

    val libraryCbzRoot: File = File(db.appFilesDir, "library_cbz").apply { mkdirs() }

    fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Manga Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Offline chapter download queue and archive packaging"
                    }
                )
            }
        }
    }

    fun enqueueChapterDownload(manga: AndroidMangaEntity, chapter: AndroidChapterEntity): DownloadTaskEntity {
        enqueueBatchDownload(manga, listOf(chapter))
        val taskId = "dl_${manga.mangaId}_${chapter.chapterId}"
        return db.downloadTasks.value.firstOrNull { it.taskId == taskId }
            ?: DownloadTaskEntity(
                taskId = taskId,
                mangaId = manga.mangaId,
                mangaTitle = manga.title,
                sourceName = manga.sourceName,
                chapterId = chapter.chapterId,
                chapterTitle = chapter.title,
                chapterNumber = chapter.number,
                chapterUrl = chapter.url
            )
    }

    fun enqueueBatchDownload(manga: AndroidMangaEntity, chapters: List<AndroidChapterEntity>): Int {
        val existingMap = db.downloadTasks.value.associateBy { it.taskId }
        val now = System.currentTimeMillis()
        val toInsert = mutableListOf<DownloadTaskEntity>()
        chapters.filter { it.url.isNotBlank() }.forEach { chapter ->
            val taskId = "dl_${manga.mangaId}_${chapter.chapterId}"
            val existing = existingMap[taskId]
            if (existing != null && existing.state in setOf("QUEUED", "DOWNLOADING")) {
                return@forEach
            }
            controlFlags.remove(taskId)
            toInsert.add(
                DownloadTaskEntity(
                    taskId = taskId,
                    mangaId = manga.mangaId,
                    mangaTitle = manga.title,
                    sourceName = manga.sourceName,
                    chapterId = chapter.chapterId,
                    chapterTitle = chapter.title,
                    chapterNumber = chapter.number,
                    chapterUrl = chapter.url,
                    completedPages = existing?.completedPages ?: 0,
                    totalPages = existing?.totalPages ?: chapter.pageCount,
                    bytesDownloaded = existing?.bytesDownloaded ?: 0L,
                    state = "QUEUED",
                    errorMessage = null,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now
                )
            )
        }
        if (toInsert.isEmpty()) return 0
        db.upsertManga(manga)
        db.upsertDownloadTasksBatch(toInsert)
        enqueueQueueRunner()
        return toInsert.size
    }

    fun pauseDownload(taskId: String) {
        pauseDownloads(setOf(taskId))
    }

    fun pauseDownloads(taskIds: Set<String>) {
        if (taskIds.isEmpty()) return
        taskIds.forEach { id ->
            controlFlags[id] = "PAUSE"
            activeCallByTaskId.remove(id)?.let { runCatching { it.cancel() } }
        }
        db.batchUpdateDownloadTaskStates(taskIds, newState = "PAUSED", errorMessage = null)
    }

    fun resumeDownload(taskId: String) {
        resumeDownloads(setOf(taskId))
    }

    fun resumeDownloads(taskIds: Set<String>) {
        if (taskIds.isEmpty()) return
        taskIds.forEach { controlFlags.remove(it) }
        db.batchUpdateDownloadTaskStates(taskIds, newState = "QUEUED", errorMessage = null)
        enqueueQueueRunner()
    }

    fun retryDownload(taskId: String) = resumeDownload(taskId)

    fun retryAllFailed(): Int {
        val failedIds = db.downloadTasks.value
            .filter { it.state == "FAILED" || it.state == "CANCELLED" }
            .map { it.taskId }
            .toSet()
        if (failedIds.isEmpty()) return 0
        resumeDownloads(failedIds)
        return failedIds.size
    }

    fun cancelDownload(taskId: String) {
        controlFlags[taskId] = "CANCEL"
        activeCallByTaskId.remove(taskId)?.let { runCatching { it.cancel() } }
        db.batchUpdateDownloadTaskStates(setOf(taskId), newState = "CANCELLED", errorMessage = null)
        File(db.appFilesDir, "dl_staging/$taskId").deleteRecursively()
    }

    fun deleteTasks(taskIds: Set<String>) {
        if (taskIds.isEmpty()) return
        taskIds.forEach { id ->
            controlFlags[id] = "DELETE"
            activeCallByTaskId.remove(id)?.let { runCatching { it.cancel() } }
            runCatching { workManager.cancelUniqueWork("dl_$id") }
            runCatching { File(db.appFilesDir, "dl_staging/$id").deleteRecursively() }
        }
        db.removeDownloadTasks(taskIds)
        val remainingQueued = db.downloadTasks.value.any { it.state in setOf("QUEUED", "DOWNLOADING") }
        if (!remainingQueued) {
            runCatching { workManager.cancelUniqueWork(QUEUE_RUNNER_WORK) }
        }
    }

    fun clearCompletedAndCancelled() {
        val removable = db.downloadTasks.value
            .filter { it.state in setOf("COMPLETED", "CANCELLED") }
            .map { it.taskId }
            .toSet()
        deleteTasks(removable)
    }

    fun deleteAllTasks() {
        val allIds = db.downloadTasks.value.map { it.taskId }.toSet()
        deleteTasks(allIds)
    }

    fun pauseAll() {
        val activeIds = db.downloadTasks.value
            .filter { it.state in setOf("QUEUED", "DOWNLOADING") }
            .map { it.taskId }
            .toSet()
        pauseDownloads(activeIds)
    }

    fun resumeAll() {
        val pausedOrFailed = db.downloadTasks.value
            .filter { it.state in setOf("PAUSED", "FAILED") }
            .map { it.taskId }
            .toSet()
        resumeDownloads(pausedOrFailed)
    }

    fun computeStorageStats(): StorageStats {
        fun dirSize(f: File): Long =
            if (!f.exists()) 0L
            else if (f.isFile) f.length()
            else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

        val downloaded = dirSize(libraryCbzRoot)
        val colorCache = dirSize(File(db.appFilesDir, "colorization/cache"))
        val transCache = dirSize(File(db.appFilesDir, "translation/cache"))
        val panelCache = dirSize(File(db.appFilesDir, "panel_cache"))
        val aiPageCache = colorCache + transCache + panelCache
        val aiModels = dirSize(File(db.appFilesDir, "colorization/models")) +
            dirSize(File(db.appFilesDir, "translation/models")) +
            dirSize(File(db.appFilesDir, "panel_models"))
        val cache = dirSize(context.cacheDir)
        val free = StatFs(libraryCbzRoot.absolutePath).availableBytes
        return StorageStats(downloaded, cache, aiPageCache, free, aiModels, transCache, panelCache)
    }

    fun clearAllAppAndAiCaches() {
        db.clearColorizationCacheFiles()
        listOf("colorization/cache", "translation/cache", "panel_cache").forEach { rel ->
            val dir = File(db.appFilesDir, rel)
            if (dir.exists()) {
                dir.deleteRecursively()
                dir.mkdirs()
            }
        }
        context.cacheDir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    fun clearAiCachesOnly(): Long {
        fun dirSize(f: File): Long =
            if (!f.exists()) 0L
            else if (f.isFile) f.length()
            else f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val before = dirSize(File(db.appFilesDir, "colorization/cache")) +
            dirSize(File(db.appFilesDir, "translation/cache")) +
            dirSize(File(db.appFilesDir, "panel_cache"))
        db.clearColorizationCacheFiles()
        db.clearTranslatedPageRecords()
        listOf("colorization/cache", "translation/cache", "panel_cache").forEach { rel ->
            val dir = File(db.appFilesDir, rel)
            if (dir.exists()) {
                dir.deleteRecursively()
                dir.mkdirs()
            }
        }
        return before
    }

    fun enforceAiCacheSizeLimit(maxSizeMb: Int = db.settings.value.aiCacheMaxSizeMb): Long {
        if (maxSizeMb <= 0) return 0L
        val maxBytes = maxSizeMb.toLong() * 1024L * 1024L
        val cacheRoots = listOf(
            File(db.appFilesDir, "colorization/cache"),
            File(db.appFilesDir, "translation/cache"),
            File(db.appFilesDir, "panel_cache")
        )
        val allFiles = cacheRoots
            .filter { it.exists() }
            .flatMap { it.walkTopDown().filter { f -> f.isFile }.toList() }
        var total = allFiles.sumOf { it.length() }
        if (total <= maxBytes) return 0L
        val oldestFirst = allFiles.sortedBy { it.lastModified() }
        var freed = 0L
        for (file in oldestFirst) {
            if (total <= maxBytes) break
            val len = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= len
                freed += len
            }
        }
        return freed
    }

    private suspend fun sleepRespectingControl(taskId: String, ms: Long): Boolean {
        var remaining = ms
        while (remaining > 0L) {
            currentCoroutineContext().ensureActive()
            val flag = controlFlags[taskId]
            if (flag == "PAUSE" || flag == "CANCEL" || flag == "DELETE") return false
            val slice = minOf(250L, remaining)
            delay(slice)
            remaining -= slice
        }
        return controlFlags[taskId] == null
    }

    suspend fun runSequentialQueue(
        onProgress: suspend (DownloadTaskEntity) -> Unit
    ): kotlin.Result<Unit> = queueExecutionMutex.withLock {
        withContext(Dispatchers.IO) {
            while (true) {
                coroutineContext.ensureActive()
                val nextTask = db.downloadTasks.value
                    .filter { it.state == "QUEUED" }
                    .minWithOrNull(compareBy<DownloadTaskEntity> { it.createdAt }.thenBy { it.chapterNumber }.thenBy { it.taskId })
                    ?: break
                if (controlFlags[nextTask.taskId] in setOf("PAUSE", "CANCEL", "DELETE")) {
                    continue
                }
                executeDownloadTask(nextTask.taskId, onProgress)
                // Polite inter-chapter pause so remote hosts never trigger HTTP 429 or Captcha
                delay(550L)
            }
            kotlin.Result.success(Unit)
        }
    }

    @OptIn(org.koitharu.kotatsu.parsers.DirectParsersAccess::class)
    suspend fun executeDownloadTask(
        taskId: String,
        onProgress: suspend (DownloadTaskEntity) -> Unit
    ): kotlin.Result<Unit> = withContext(Dispatchers.IO) {
        val initial = db.downloadTasks.value.firstOrNull { it.taskId == taskId }
            ?: return@withContext kotlin.Result.failure(IllegalStateException("Download task not found"))
        val manga = db.mangaList.value.firstOrNull { it.mangaId == initial.mangaId }
            ?: AndroidMangaEntity(
                mangaId = initial.mangaId,
                seriesKey = CompanionSyncMerger.buildSeriesKey(initial.mangaId, initial.mangaTitle, initial.sourceName),
                title = initial.mangaTitle,
                sourceName = initial.sourceName
            )
        val chapter = db.chaptersByManga.value[initial.mangaId]?.firstOrNull { it.chapterId == initial.chapterId }
            ?: AndroidChapterEntity(
                chapterId = initial.chapterId,
                mangaId = initial.mangaId,
                syncKey = CompanionSyncMerger.buildChapterSyncKey(
                    initial.mangaId,
                    initial.sourceName,
                    initial.chapterId,
                    initial.chapterNumber,
                    initial.chapterTitle
                ),
                title = initial.chapterTitle,
                number = initial.chapterNumber,
                url = initial.chapterUrl,
                sourceName = initial.sourceName
            )

        if (db.settings.value.wifiOnlyDownloads && !isUnmeteredOrWifi()) {
            val paused = initial.copy(state = "PAUSED", errorMessage = "Waiting for Wi-Fi", updatedAt = System.currentTimeMillis())
            db.upsertDownloadTask(paused)
            return@withContext kotlin.Result.failure(IllegalStateException("Wi-Fi only download setting enabled"))
        }

        val freeBytes = StatFs(libraryCbzRoot.absolutePath).availableBytes
        if (freeBytes < 64L * 1024L * 1024L) {
            val failed = initial.copy(
                state = "FAILED",
                errorMessage = "Insufficient free storage (${freeBytes / (1024 * 1024)} MB left).",
                updatedAt = System.currentTimeMillis()
            )
            db.upsertDownloadTask(failed)
            return@withContext kotlin.Result.failure(IllegalStateException(failed.errorMessage))
        }

        val stagingDir = File(db.appFilesDir, "dl_staging/$taskId").apply { mkdirs() }
        var taskState = initial.copy(state = "DOWNLOADING", errorMessage = null, updatedAt = System.currentTimeMillis())
        if (!db.updateDownloadTaskIfPresent(taskState)) {
            return@withContext kotlin.Result.success(Unit)
        }
        onProgress(taskState)

        try {
            val pages = mangaRepo.getChapterPages(chapter).getOrThrow()
            if (pages.isEmpty()) error("No pages returned by ${chapter.sourceName}")

            val totalPages = pages.size
            val completedCount = AtomicInteger(0)
            var bytesDownloaded = 0L
            val startedAt = System.currentTimeMillis()
            var lastUiEmitMs = 0L

            for ((idx, page) in pages.withIndex()) {
                coroutineContext.ensureActive()
                val flag = controlFlags[taskId]
                if (flag == "DELETE") {
                    stagingDir.deleteRecursively()
                    return@withContext kotlin.Result.success(Unit)
                }
                if (flag == "CANCEL") {
                    db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                    stagingDir.deleteRecursively()
                    return@withContext kotlin.Result.success(Unit)
                }
                if (flag == "PAUSE") {
                    db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                    return@withContext kotlin.Result.success(Unit)
                }

                val existingPage = findExistingStagedPage(stagingDir, idx + 1)
                if (existingPage != null && existingPage.length() > 128L) {
                    bytesDownloaded += existingPage.length()
                    completedCount.incrementAndGet()
                    taskState = taskState.copy(
                        completedPages = completedCount.get(),
                        totalPages = totalPages,
                        bytesDownloaded = bytesDownloaded,
                        updatedAt = System.currentTimeMillis()
                    )
                    if (!db.updateDownloadTaskIfPresent(taskState)) return@withContext kotlin.Result.success(Unit)
                    onProgress(taskState)
                    continue
                }

                // Honor any active host cooldown before requesting next image
                val hostKey = runCatching { java.net.URI(page.url).host?.lowercase() }.getOrNull().orEmpty()
                val coolUntil = hostCooldownUntilMs[hostKey] ?: 0L
                val waitRemaining = coolUntil - System.currentTimeMillis()
                if (waitRemaining > 0L) {
                    if (!sleepRespectingControl(taskId, waitRemaining.coerceAtMost(30_000L))) {
                        when (controlFlags[taskId]) {
                            "DELETE" -> stagingDir.deleteRecursively()
                            "CANCEL" -> {
                                db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                                stagingDir.deleteRecursively()
                            }
                            "PAUSE" -> db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                        }
                        return@withContext kotlin.Result.success(Unit)
                    }
                }

                val resolvedUrl = mangaRepo.resolvePageUrl(page).getOrThrow()
                val parserSource = mangaRepo.resolveParserSource(page.source)

                var downloadedPage = false
                var attempt = 0
                while (!downloadedPage && attempt < 4) {
                    attempt++
                    coroutineContext.ensureActive()
                    val loopFlag = controlFlags[taskId]
                    if (loopFlag == "DELETE") {
                        stagingDir.deleteRecursively()
                        return@withContext kotlin.Result.success(Unit)
                    }
                    if (loopFlag == "CANCEL") {
                        db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                        stagingDir.deleteRecursively()
                        return@withContext kotlin.Result.success(Unit)
                    }
                    if (loopFlag == "PAUSE") {
                        db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                        return@withContext kotlin.Result.success(Unit)
                    }

                    val reqBuilder = Request.Builder().url(resolvedUrl).get()
                    if (parserSource != null) {
                        reqBuilder.tag(org.koitharu.kotatsu.parsers.model.MangaParserSource::class.java, parserSource)
                        val hdrs = mangaRepo.getParserRequestHeaders(parserSource)
                        for (i in 0 until hdrs.size) {
                            reqBuilder.header(hdrs.name(i), hdrs.value(i))
                        }
                    }
                    val call = networkStack.imageHttpClient.newCall(reqBuilder.build())
                    activeCallByTaskId[taskId] = call
                    try {
                        call.execute().use { resp ->
                            if (resp.code == 429) {
                                val retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                                val backoffMs = ((retryAfterSec ?: (3L * attempt * attempt)) * 1000L).coerceIn(2500L, 30_000L)
                                if (hostKey.isNotBlank()) hostCooldownUntilMs[hostKey] = System.currentTimeMillis() + backoffMs
                                if (attempt >= 4) error("Rate limited (HTTP 429) on page ${idx + 1}. Wait a moment and Resume.")
                                taskState = taskState.copy(
                                    errorMessage = "Rate limited (429) — cooling down ${backoffMs / 1000}s (attempt $attempt/4)...",
                                    updatedAt = System.currentTimeMillis()
                                )
                                db.updateDownloadTaskIfPresent(taskState)
                                onProgress(taskState)
                                if (!sleepRespectingControl(taskId, backoffMs)) {
                                    when (controlFlags[taskId]) {
                                        "DELETE" -> stagingDir.deleteRecursively()
                                        "CANCEL" -> {
                                            db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                                            stagingDir.deleteRecursively()
                                        }
                                        "PAUSE" -> db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                                    }
                                    return@withContext kotlin.Result.success(Unit)
                                }
                                return@use
                            }
                            if ((resp.code == 403 || resp.code == 503) && attempt == 1 && networkStack.isCloudflareChallenge(resp)) {
                                val solved = networkStack.tryResolveChallenge(resolvedUrl, allowInteractiveUi = true)
                                if (solved) return@use
                            }
                            if (!resp.isSuccessful) error("HTTP ${resp.code} on page ${idx + 1}")
                            val body = resp.body
                            val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                            val ext = guessImageExt(resolvedUrl, contentType)
                            val pageFile = File(stagingDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                            FileOutputStream(pageFile).use { out ->
                                body.byteStream().copyTo(out)
                            }
                            bytesDownloaded += pageFile.length()
                            downloadedPage = true
                        }
                    } finally {
                        activeCallByTaskId.remove(taskId, call)
                    }
                }
                if (!downloadedPage) error("Failed downloading page ${idx + 1} cleanly")

                val done = completedCount.incrementAndGet()
                val elapsedSec = ((System.currentTimeMillis() - startedAt).coerceAtLeast(350L)) / 1000.0
                val speed = (bytesDownloaded / elapsedSec).toLong()
                taskState = taskState.copy(
                    completedPages = done,
                    totalPages = totalPages,
                    bytesDownloaded = bytesDownloaded,
                    speedBytesPerSec = speed,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis()
                )
                if (!db.updateDownloadTaskIfPresent(taskState)) return@withContext kotlin.Result.success(Unit)
                val now = System.currentTimeMillis()
                if (now - lastUiEmitMs >= 350L || done == totalPages) {
                    lastUiEmitMs = now
                    onProgress(taskState)
                }
                // Polite one-by-one request pacing to avoid triggering host 429 / Captcha walls
                if (idx < pages.lastIndex && !sleepRespectingControl(taskId, 160L)) {
                    when (controlFlags[taskId]) {
                        "DELETE" -> stagingDir.deleteRecursively()
                        "CANCEL" -> {
                            db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                            stagingDir.deleteRecursively()
                        }
                        "PAUSE" -> db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                    }
                    return@withContext kotlin.Result.success(Unit)
                }
            }

            if (controlFlags[taskId] in setOf("DELETE", "CANCEL", "PAUSE")) {
                return@withContext kotlin.Result.success(Unit)
            }

            // Package into normalized CBZ with ComicInfo.xml & kotatsu_companion.json
            val mangaDir = File(libraryCbzRoot, "${manga.mangaId}").apply { mkdirs() }
            val destCbz = File(mangaDir, "${chapter.chapterId}.cbz")
            val coverFile = if (manga.coverPath != null) File(manga.coverPath).takeIf { it.exists() } else null
            val pkgMeta = CbzPackageMeta(
                manga = CompanionMangaMetaDto(
                    mangaId = manga.mangaId,
                    title = manga.title,
                    altTitles = manga.altTitles,
                    authors = manga.authors,
                    sourceName = manga.sourceName,
                    url = manga.url,
                    publicUrl = manga.publicUrl,
                    stateName = manga.stateName,
                    isNsfw = manga.isNsfw
                ),
                chapter = CompanionChapterMetaDto(
                    chapterId = chapter.chapterId,
                    title = chapter.title,
                    number = chapter.number,
                    volume = chapter.volume,
                    branch = chapter.branch,
                    pageCount = pages.size,
                    sourceName = chapter.sourceName
                )
            )
            CompanionCbzArchive.buildNormalizedCbz(stagingDir, destCbz, pkgMeta, coverFile)
            stagingDir.deleteRecursively()

            val coverOut = File(mangaDir, "cover.jpg")
            val coverResolved = if (!coverOut.exists()) CompanionCbzArchive.extractCoverIfPresent(destCbz, coverOut) else coverOut
            val sha = CompanionCbzArchive.computeFileSha256(destCbz)

            val updatedManga = manga.copy(
                coverPath = manga.coverPath ?: coverResolved?.absolutePath,
                updatedAt = System.currentTimeMillis()
            )
            val updatedChapter = chapter.copy(
                pageCount = pages.size,
                cbzPath = destCbz.absolutePath,
                archiveSha256 = sha,
                fileSizeBytes = destCbz.length(),
                addedAt = System.currentTimeMillis()
            )
            db.upsertMangaAndChapter(updatedManga, updatedChapter)

            val completedTask = taskState.copy(
                completedPages = pages.size,
                totalPages = pages.size,
                bytesDownloaded = destCbz.length(),
                speedBytesPerSec = 0L,
                state = "COMPLETED",
                outputPath = destCbz.absolutePath,
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
            db.updateDownloadTaskIfPresent(completedTask)
            onProgress(completedTask)
            kotlin.Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            when (controlFlags[taskId]) {
                "DELETE" -> stagingDir.deleteRecursively()
                "CANCEL" -> {
                    db.updateDownloadTaskIfPresent(taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                    stagingDir.deleteRecursively()
                }
                "PAUSE" -> db.updateDownloadTaskIfPresent(taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
                else -> {
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    val failed = taskState.copy(
                        state = "FAILED",
                        speedBytesPerSec = 0L,
                        errorMessage = msg,
                        updatedAt = System.currentTimeMillis()
                    )
                    db.updateDownloadTaskIfPresent(failed)
                }
            }
            kotlin.Result.failure(t)
        }
    }

    private fun findExistingStagedPage(dir: File, pageNum: Int): File? {
        val prefix = pageNum.toString().padStart(4, '0')
        return dir.listFiles()?.firstOrNull { it.name.startsWith("$prefix.") }
    }

    private fun guessImageExt(url: String, contentType: String): String {
        return when {
            contentType.contains("png") || url.contains(".png", ignoreCase = true) -> "png"
            contentType.contains("webp") || url.contains(".webp", ignoreCase = true) -> "webp"
            contentType.contains("gif") || url.contains(".gif", ignoreCase = true) -> "gif"
            else -> "jpg"
        }
    }

    private fun isUnmeteredOrWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun enqueueQueueRunner() {
        val networkReq = if (db.settings.value.wifiOnlyDownloads) NetworkType.UNMETERED else NetworkType.CONNECTED
        val req = OneTimeWorkRequestBuilder<ChapterDownloadWorker>()
            .setInputData(workDataOf(KEY_TASK_ID to QUEUE_RUNNER_WORK))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkReq).build())
            .build()
        workManager.enqueueUniqueWork(QUEUE_RUNNER_WORK, ExistingWorkPolicy.KEEP, req)
    }

    companion object {
        const val CHANNEL_ID = "kotatsu_chapter_downloads"
        const val KEY_TASK_ID = "download_task_id"
        const val QUEUE_RUNNER_WORK = "kotatsu_download_queue_runner"

        @Volatile
        private var instance: DownloadRepository? = null

        fun getInstance(context: Context): DownloadRepository {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: run {
                    val db = KotatsuAndroidDatabase.getInstance(appCtx)
                    val net = AndroidNetworkStack.getInstance(appCtx, db)
                    val repo = AndroidMangaRepository.getInstance(appCtx, db, net)
                    DownloadRepository(appCtx, db, net, repo).also { instance = it }
                }
            }
        }
    }
}

class ChapterDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    @Volatile
    private var lastForegroundUpdateMs = 0L

    override suspend fun getForegroundInfo(): ForegroundInfo {
        runCatching { DownloadRepository.getInstance(applicationContext).ensureNotificationChannel() }
        return createForegroundInfo("Downloading chapters...", 0)
    }

    override suspend fun doWork(): Result {
        val repo = DownloadRepository.getInstance(applicationContext)
        repo.ensureNotificationChannel()
        runCatching { setForegroundAsync(createForegroundInfo("Preparing download queue...", 0)) }
        repo.runSequentialQueue { task ->
            val now = System.currentTimeMillis()
            if (now - lastForegroundUpdateMs >= 450L || task.completedPages == task.totalPages) {
                lastForegroundUpdateMs = now
                val pct = (task.progress * 100).toInt().coerceIn(0, 100)
                val statusSuffix = if (!task.errorMessage.isNullOrBlank()) " (${task.errorMessage})"
                else " (${task.completedPages}/${task.totalPages})"
                runCatching {
                    setForegroundAsync(
                        createForegroundInfo(
                            "${task.mangaTitle} — ${task.chapterTitle}$statusSuffix",
                            pct
                        )
                    )
                }
            }
        }
        return Result.success()
    }

    private fun createForegroundInfo(text: String, progress: Int): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, DownloadRepository.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Kotatsu-Redo (Fork)")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(taskIdHash(inputData.getString(DownloadRepository.KEY_TASK_ID)), notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(taskIdHash(inputData.getString(DownloadRepository.KEY_TASK_ID)), notif)
        }
    }

    private fun taskIdHash(taskId: String?): Int = (taskId.hashCode() and 0x7FFFFFFF) + 2000
}
