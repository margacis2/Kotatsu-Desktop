package com.margacis2.kotatsu.companion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.margacis2.kotatsu.companion.core.CompanionReleaseLinks
import com.margacis2.kotatsu.companion.core.ReleaseDownloadLinks
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

object AndroidAppUpdateChecker {
    private const val CHANNEL_ID = "kotatsu_app_updates"
    private const val NOTIF_ID = 4102
    private const val CHECK_INTERVAL_MS = 12L * 3600L * 1000L

    private val _availableUpdate = MutableStateFlow<ReleaseDownloadLinks?>(null)
    val availableUpdate: StateFlow<ReleaseDownloadLinks?> = _availableUpdate.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    fun dismissPrompt() {
        _availableUpdate.value = null
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    suspend fun checkForUpdate(
        context: Context,
        db: KotatsuAndroidDatabase,
        force: Boolean = false
    ) {
        if (_isChecking.value) return
        val now = System.currentTimeMillis()
        val settings = db.settings.value
        if (!force && settings.lastAppUpdateCheckAtMs > 0L && (now - settings.lastAppUpdateCheckAtMs) < CHECK_INTERVAL_MS) {
            return
        }
        _isChecking.value = true
        try {
            val result = withContext(Dispatchers.IO) {
                CompanionReleaseLinks.fetchLatestGithubReleaseLinksSync()
            }
            result.onSuccess { rel ->
                db.updateSettings(
                    db.settings.value.copy(
                        lastCheckedAppVersionTag = rel.versionTag,
                        lastAppUpdateCheckAtMs = now
                    )
                )
                val isNewer = CompanionReleaseLinks.isRemoteReleaseNewer(BuildConfig.VERSION_NAME, rel.versionTag)
                if (isNewer) {
                    _availableUpdate.value = rel
                    _statusMessage.value = "New release ${rel.versionTag} is available (Current: v${BuildConfig.VERSION_NAME})."
                    postUpdateNotification(context, rel)
                } else if (force) {
                    _availableUpdate.value = null
                    _statusMessage.value = "You are on the latest version (v${BuildConfig.VERSION_NAME} • GitHub: ${rel.versionTag})."
                }
            }.onFailure { err ->
                if (force) {
                    _statusMessage.value = "Update check failed: ${err.message ?: "Network error"}"
                }
            }
        } finally {
            _isChecking.value = false
        }
    }

    private fun postUpdateNotification(context: Context, release: ReleaseDownloadLinks) {
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val existing = mgr.getNotificationChannel(CHANNEL_ID)
                if (existing == null) {
                    mgr.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "App Updates",
                            NotificationManager.IMPORTANCE_DEFAULT
                        ).apply {
                            description = "Notifications when a new Kotatsu-Redo (Fork) Android release is published"
                        }
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val openUrl = release.apkUrl ?: release.releasePageUrl
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(openUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Kotatsu-Redo (Fork) ${release.versionTag} Available")
                .setContentText("Tap to download the updated Android APK (Current: v${BuildConfig.VERSION_NAME}).")
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            NotificationManagerCompat.from(context).notify(NOTIF_ID, notification)
        }
    }
}
