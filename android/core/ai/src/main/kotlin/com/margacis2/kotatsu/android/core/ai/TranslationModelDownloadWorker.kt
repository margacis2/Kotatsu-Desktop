package com.margacis2.kotatsu.android.core.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationCatalog
import kotlinx.coroutines.CancellationException

/**
 * WorkManager worker that downloads and SHA-256 verifies Manga Translation ONNX models
 * (Detection, OCR, OPUS-MT Translation, LaMa Inpainting) reliably on-demand.
 */
class TranslationModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val modelId = inputData.getString(KEY_MODEL_ID)?.takeIf { it.isNotBlank() }
            ?: return Result.failure()

        ensureChannel()
        val specName = SharedTranslationCatalog.getSpec(modelId)?.name ?: modelId
        val notifId = NOTIF_BASE_ID + (modelId.hashCode() and 0x0FFF)
        runCatching { setForeground(buildForegroundInfo(notifId, specName, "Preparing download...", 0, true)) }

        val manager = TranslationModelManager.getInstance(applicationContext)
        return try {
            val ok = manager.performDownloadSync(modelId) { downloaded, total ->
                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                val mbDone = downloaded / (1024f * 1024f)
                val mbTot = total / (1024f * 1024f)
                val text = if (total > 0L) {
                    String.format(java.util.Locale.US, "%.1f / %.1f MB (%d%%)", mbDone, mbTot, pct)
                } else {
                    String.format(java.util.Locale.US, "%.1f MB downloaded", mbDone)
                }
                val nm = applicationContext.getSystemService(NotificationManager::class.java)
                nm?.notify(notifId, buildNotification(specName, text, pct, total <= 0L))
            }
            if (ok) Result.success() else Result.retry()
        } catch (ce: CancellationException) {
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
                        "Translation Model Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    private fun buildNotification(title: String, text: String, progressPct: Int, indeterminate: Boolean) =
        NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $title")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct, indeterminate)
            .build()

    private fun buildForegroundInfo(notifId: Int, title: String, text: String, progressPct: Int, indeterminate: Boolean): ForegroundInfo {
        val notif = buildNotification(title, text, progressPct, indeterminate)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    companion object {
        const val KEY_MODEL_ID = "translation_model_id"
        private const val CHANNEL_ID = "kotatsu_ai_translation_downloads"
        private const val NOTIF_BASE_ID = 5600
    }
}
