package com.margacis2.kotatsu.android.core.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

/**
 * Foreground WorkManager worker executing incremental full-chapter AI translation
 * (Detection -> OCR -> English Translation -> Inpainting -> Typesetting -> Persistent Cache)
 * reliably even when switching apps or locking the screen.
 */
class ChapterTranslateWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mangaId = inputData.getLong(KEY_MANGA_ID, Long.MIN_VALUE)
        val chapterId = inputData.getLong(KEY_CHAPTER_ID, Long.MIN_VALUE)
        val chapterTitle = inputData.getString(KEY_CHAPTER_TITLE).orEmpty().ifBlank { "Chapter" }
        val langHint = inputData.getString(KEY_LANG_HINT).orEmpty().ifBlank { "ja" }
        val retryFailedOnly = inputData.getBoolean(KEY_RETRY_FAILED_ONLY, false)
        if (mangaId == Long.MIN_VALUE || chapterId == Long.MIN_VALUE) return Result.failure()

        ensureChannel()
        val notifId = NOTIF_BASE_ID + (chapterId.hashCode() and 0x0FFF)
        runCatching {
            setForeground(buildForegroundInfo(notifId, chapterTitle, "Starting chapter translation...", 0, 1, true))
        }

        val manager = MangaTranslationManager.getInstance(applicationContext)
        return try {
            val ok = manager.performBackgroundChapterTranslation(
                mangaId = mangaId,
                chapterId = chapterId,
                chapterTitle = chapterTitle,
                sourceLangHint = langHint,
                retryFailedOnly = retryFailedOnly,
                onProgress = { prog ->
                    val nm = applicationContext.getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        notifId,
                        buildNotification(
                            title = chapterTitle,
                            text = "Page ${prog.completedPages}/${prog.totalPages} • ${prog.currentStage.label}",
                            completed = prog.completedPages,
                            total = prog.totalPages,
                            indeterminate = prog.totalPages <= 0
                        )
                    )
                }
            )
            val finalProg = manager.chapterProgress.value[chapterId]
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            nm?.notify(
                notifId,
                NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(if (ok) "Translated $chapterTitle" else "Translation stopped")
                    .setContentText(
                        finalProg?.let {
                            "${it.completedPages}/${it.totalPages} pages ready" +
                                if (it.failedPages > 0) " (${it.failedPages} failed)" else ""
                        } ?: "Ready to view in Reader"
                    )
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .build()
            )
            Result.success()
        } catch (ce: CancellationException) {
            manager.markChapterPausedOrCancelled(chapterId, isPause = false)
            throw ce
        } catch (_: Throwable) {
            Result.failure()
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Manga Translation",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        completed: Int,
        total: Int,
        indeterminate: Boolean
    ) = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle("Translating $title")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(total.coerceAtLeast(1), completed.coerceIn(0, total.coerceAtLeast(1)), indeterminate)
        .addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Cancel",
            WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        )
        .build()

    private fun buildForegroundInfo(
        notifId: Int,
        title: String,
        text: String,
        completed: Int,
        total: Int,
        indeterminate: Boolean
    ): ForegroundInfo {
        val notif = buildNotification(title, text, completed, total, indeterminate)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    companion object {
        const val CHANNEL_ID = "kotatsu_ai_chapter_translate"
        const val KEY_MANGA_ID = "manga_id"
        const val KEY_CHAPTER_ID = "chapter_id"
        const val KEY_CHAPTER_TITLE = "chapter_title"
        const val KEY_LANG_HINT = "lang_hint"
        const val KEY_RETRY_FAILED_ONLY = "retry_failed_only"
        private const val NOTIF_BASE_ID = 6900
    }
}
