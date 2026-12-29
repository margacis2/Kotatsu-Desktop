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
import com.kishore.kotatsu.companion.core.CbzPackageMeta
import com.kishore.kotatsu.companion.core.CompanionCbzArchive
import com.kishore.kotatsu.companion.core.CompanionChapterMetaDto
import com.kishore.kotatsu.companion.core.CompanionMangaMetaDto
import com.kishore.kotatsu.companion.core.CompanionSyncMerger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
    val aiModelsBytes: Long = 0L
)

class DownloadRepository(
    private val context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack,
    private val mangaRepo: AndroidMangaRepository
) {
    private val workManager by lazy { WorkManager.getInstance(context.applicationContext) }
    private val controlFlags = ConcurrentHashMap<String, String>() // PAUSE / CANCEL
    private val activeWorkerSemaphoreLock = Any()

    @Volatile
    private var maxConcurrentObserved = 2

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
        val taskId = "dl_${manga.mangaId}_${chapter.chapterId}"
        val existing = db.downloadTasks.value.firstOrNull { it.taskId == taskId }
        if (existing != null && existing.state in setOf("QUEUED", "DOWNLOADING")) {
            return existing
        }
        val task = DownloadTaskEntity(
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
            updatedAt = System.currentTimeMillis()
        )
        controlFlags.remove(taskId)
        db.upsertManga(manga)
        db.upsertDownloadTask(task)
        enqueueWorker(taskId)
        return task
    }

    fun enqueueBatchDownload(manga: AndroidMangaEntity, chapters: List<AndroidChapterEntity>): Int {
        var count = 0
        chapters.filter { it.url.isNotBlank() }.forEach { ch ->
            enqueueChapterDownload(manga, ch)
            count++
        }
        return count
    }

    fun pauseDownload(taskId: String) {
        controlFlags[taskId] = "PAUSE"
        db.downloadTasks.value.firstOrNull { it.taskId == taskId }?.let {
            db.upsertDownloadTask(it.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
        }
        workManager.cancelUniqueWork("dl_$taskId")
    }

    fun resumeDownload(taskId: String) {
        controlFlags.remove(taskId)
        val item = db.downloadTasks.value.firstOrNull { it.taskId == taskId } ?: return
        db.upsertDownloadTask(item.copy(state = "QUEUED", errorMessage = null, updatedAt = System.currentTimeMillis()))
        enqueueWorker(taskId)
    }

    fun retryDownload(taskId: String) = resumeDownload(taskId)

    fun cancelDownload(taskId: String) {
        controlFlags[taskId] = "CANCEL"
        workManager.cancelUniqueWork("dl_$taskId")
        db.downloadTasks.value.firstOrNull { it.taskId == taskId }?.let {
            db.upsertDownloadTask(it.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
        }
        File(db.appFilesDir, "dl_staging/$taskId").deleteRecursively()
    }

    fun deleteTasks(taskIds: Set<String>) {
        taskIds.forEach { id ->
            workManager.cancelUniqueWork("dl_$id")
            controlFlags[id] = "CANCEL"
            File(db.appFilesDir, "dl_staging/$id").deleteRecursively()
        }
        db.removeDownloadTasks(taskIds)
    }

    fun clearCompletedAndCancelled() {
        val removable = db.downloadTasks.value
            .filter { it.state in setOf("COMPLETED", "CANCELLED") }
            .map { it.taskId }
            .toSet()
        deleteTasks(removable)
    }

    fun pauseAll() {
        db.downloadTasks.value.filter { it.state in setOf("QUEUED", "DOWNLOADING") }.forEach {
            pauseDownload(it.taskId)
        }
    }

    fun resumeAll() {
        db.downloadTasks.value.filter { it.state in setOf("PAUSED", "FAILED") }.forEach {
            resumeDownload(it.taskId)
        }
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
        return StorageStats(downloaded, cache, aiPageCache, free, aiModels)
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
        db.upsertDownloadTask(taskState)
        onProgress(taskState)

        try {
            val pages = mangaRepo.getChapterPages(chapter).getOrThrow()
            if (pages.isEmpty()) error("No pages returned by ${chapter.sourceName}")

            val totalPages = pages.size
            val completedCount = AtomicInteger(0)
            var bytesDownloaded = 0L
            val startedAt = System.currentTimeMillis()

            for ((idx, page) in pages.withIndex()) {
                coroutineContext.ensureActive()
                val flag = controlFlags[taskId]
                if (flag == "CANCEL") {
                    val canceled = taskState.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis())
                    db.upsertDownloadTask(canceled)
                    stagingDir.deleteRecursively()
                    return@withContext kotlin.Result.success(Unit)
                }
                if (flag == "PAUSE") {
                    val paused = taskState.copy(state = "PAUSED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis())
                    db.upsertDownloadTask(paused)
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
                    db.upsertDownloadTask(taskState)
                    onProgress(taskState)
                    continue
                }

                val resolvedUrl = mangaRepo.resolvePageUrl(page).getOrThrow()
                val parserSource = mangaRepo.resolveParserSource(page.source)
                val reqBuilder = Request.Builder().url(resolvedUrl).get()
                if (parserSource != null) {
                    reqBuilder.tag(org.koitharu.kotatsu.parsers.model.MangaParserSource::class.java, parserSource)
                    val hdrs = mangaRepo.getParserRequestHeaders(parserSource)
                    for (i in 0 until hdrs.size) {
                        reqBuilder.header(hdrs.name(i), hdrs.value(i))
                    }
                }
                networkStack.imageHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code} on page ${idx + 1}")
                    val body = resp.body
                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                    val ext = guessImageExt(resolvedUrl, contentType)
                    val pageFile = File(stagingDir, "${(idx + 1).toString().padStart(4, '0')}.$ext")
                    FileOutputStream(pageFile).use { out ->
                        body.byteStream().copyTo(out)
                    }
                    bytesDownloaded += pageFile.length()
                }
                val done = completedCount.incrementAndGet()
                val elapsedSec = ((System.currentTimeMillis() - startedAt).coerceAtLeast(350L)) / 1000.0
                val speed = (bytesDownloaded / elapsedSec).toLong()
                taskState = taskState.copy(
                    completedPages = done,
                    totalPages = totalPages,
                    bytesDownloaded = bytesDownloaded,
                    speedBytesPerSec = speed,
                    updatedAt = System.currentTimeMillis()
                )
                db.upsertDownloadTask(taskState)
                onProgress(taskState)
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
            db.upsertDownloadTask(completedTask)
            onProgress(completedTask)
            kotlin.Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            val failed = taskState.copy(
                state = "FAILED",
                speedBytesPerSec = 0L,
                errorMessage = msg,
                updatedAt = System.currentTimeMillis()
            )
            db.upsertDownloadTask(failed)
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

    private fun enqueueWorker(taskId: String) {
        val networkReq = if (db.settings.value.wifiOnlyDownloads) NetworkType.UNMETERED else NetworkType.CONNECTED
        val req = OneTimeWorkRequestBuilder<ChapterDownloadWorker>()
            .setInputData(workDataOf(KEY_TASK_ID to taskId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkReq).build())
            .build()
        workManager.enqueueUniqueWork("dl_$taskId", ExistingWorkPolicy.REPLACE, req)
    }

    companion object {
        const val CHANNEL_ID = "kotatsu_chapter_downloads"
        const val KEY_TASK_ID = "download_task_id"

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

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo("Downloading chapter...", 0)

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(DownloadRepository.KEY_TASK_ID) ?: return Result.failure()
        val repo = DownloadRepository.getInstance(applicationContext)
        repo.ensureNotificationChannel()
        val res = repo.executeDownloadTask(taskId) { task ->
            val pct = (task.progress * 100).toInt().coerceIn(0, 100)
            setForegroundAsync(
                createForegroundInfo(
                    "${task.mangaTitle} — ${task.chapterTitle} (${task.completedPages}/${task.totalPages})",
                    pct
                )
            )
        }
        return if (res.isSuccess) Result.success() else Result.retry()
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
