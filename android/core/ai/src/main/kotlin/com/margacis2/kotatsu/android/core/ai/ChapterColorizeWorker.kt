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
 * Foreground WorkManager worker that runs AI batch chapter colorization reliably even
 * if the user leaves the Reader, switches apps, or turns off the screen.
 */
class ChapterColorizeWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mangaId = inputData.getLong(KEY_MANGA_ID, Long.MIN_VALUE)
        val chapterId = inputData.getLong(KEY_CHAPTER_ID, Long.MIN_VALUE)
        val chapterTitle = inputData.getString(KEY_CHAPTER_TITLE).orEmpty().ifBlank { "Chapter" }
        if (mangaId == Long.MIN_VALUE || chapterId == Long.MIN_VALUE) return Result.failure()

        ensureChannel()
        val notifId = NOTIF_BASE_ID + ((chapterId.hashCode()) and 0x0FFF)
        runCatching {
            setForeground(buildForegroundInfo(notifId, chapterTitle, "Starting AI chapter colorization...", 0, 1, true))
        }

        val manager = AndroidColorizationManager.getInstance(applicationContext)
        return try {
            val ok = manager.performBackgroundChapterColorization(
                mangaId = mangaId,
                chapterId = chapterId,
                onProgress = { completed, total, statusText ->
                    val nm = applicationContext.getSystemService(NotificationManager::class.java)
                    nm?.notify(
                        notifId,
                        buildNotification(
                            title = chapterTitle,
                            text = statusText,
                            completed = completed,
                            total = total,
                            indeterminate = total <= 0
                        )
                    )
                }
            )
            val nm = applicationContext.getSystemService(NotificationManager::class.java)
            nm?.notify(
                notifId,
                NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(if (ok) "Colorized $chapterTitle" else "Colorization finished with notes")
                    .setContentText(
                        manager.chapterProgress.value[chapterId]?.errorMessage
                            ?: "Chapter ready to read in AI Colorized mode"
                    )
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .build()
            )
            if (ok) Result.success() else Result.success()
        } catch (ce: CancellationException) {
            manager.markBackgroundChapterCancelled(chapterId)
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
                        "AI Chapter Colorization",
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
        .setContentTitle("Colorizing $title")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(total.coerceAtLeast(1), completed.coerceIn(0, total.coerceAtLeast(1)), indeterminate)
        .addAction(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Stop",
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
        const val CHANNEL_ID = "kotatsu_ai_chapter_colorize"
        const val KEY_MANGA_ID = "manga_id"
        const val KEY_CHAPTER_ID = "chapter_id"
        const val KEY_CHAPTER_TITLE = "chapter_title"
        private const val NOTIF_BASE_ID = 6400
    }
}
