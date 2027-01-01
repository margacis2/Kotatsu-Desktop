package com.margacis2.kotatsu.companion

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import coil3.ImageLoader
import com.margacis2.kotatsu.android.core.ai.AndroidColorizationManager
import com.margacis2.kotatsu.android.core.ai.AndroidPanelDetector
import com.margacis2.kotatsu.android.core.ai.MangaTranslationManager
import com.margacis2.kotatsu.android.core.common.AndroidHardwareDetector
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.downloads.DownloadRepository
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.android.core.parser.AndroidMangaRepository
import com.margacis2.kotatsu.android.core.reader.ReaderPageSource
import com.margacis2.kotatsu.android.core.sync.CompanionBackgroundSyncWorker
import com.margacis2.kotatsu.android.core.sync.TransferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Date
import java.util.concurrent.TimeUnit

class KotatsuAndroidApp : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? {
                    // Preserve upgrades cleanly when persisted WorkManager specs reference pre-migration class names
                    val migratedName = if (workerClassName.startsWith("com.margacis2.kotatsu.")) {
                        "com.margacis2." + workerClassName.removePrefix("com.")
                    } else {
                        return null
                    }
                    return runCatching {
                        val cls = Class.forName(migratedName).asSubclass(ListenableWorker::class.java)
                        cls.getConstructor(Context::class.java, WorkerParameters::class.java)
                            .newInstance(appContext, workerParameters)
                    }.getOrNull()
                }
            })
            .build()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sharedAccessorFactory: suspend (com.margacis2.kotatsu.android.core.common.AndroidChapterEntity) -> Result<AndroidColorizationManager.ChapterPageAccessor> =
        { ch ->
            ReaderPageSource.open(this@KotatsuAndroidApp, ch, networkStack, mangaRepo).map { src ->
                object : AndroidColorizationManager.ChapterPageAccessor {
                    override val pageCount: Int get() = src.pageCount
                    override fun pageStableKey(pageIndex: Int): String = src.pageStableKey(pageIndex)
                    override suspend fun loadPageBytesWithHash(pageIndex: Int): Pair<ByteArray, String> =
                        src.loadPageBytesWithHash(pageIndex)
                    override fun close() = src.close()
                }
            }
        }

    private val databaseLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        KotatsuAndroidDatabase.getInstance(this)
    }
    private val networkStackLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidNetworkStack.getInstance(this, database)
    }
    private val mangaRepoLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidMangaRepository.getInstance(this, database, networkStack)
    }
    private val downloadRepoLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DownloadRepository.getInstance(this).apply { ensureNotificationChannel() }
    }
    private val transferManagerLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TransferManager.getInstance(this).apply { ensureNotificationChannel() }
    }
    private val colorManagerLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidColorizationManager.getInstance(this).apply {
            setChapterAccessorFactory(sharedAccessorFactory)
        }
    }
    private val panelDetectorLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidPanelDetector(database)
    }
    private val translationManagerLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MangaTranslationManager.getInstance(this).apply {
            setChapterAccessorFactory(sharedAccessorFactory)
        }
    }
    private val imageLoaderLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        networkStack.buildCoilImageLoader()
    }

    val database: KotatsuAndroidDatabase by databaseLazy
    val networkStack: AndroidNetworkStack by networkStackLazy
    val mangaRepo: AndroidMangaRepository by mangaRepoLazy
    val downloadRepo: DownloadRepository by downloadRepoLazy
    val transferManager: TransferManager by transferManagerLazy
    val colorManager: AndroidColorizationManager by colorManagerLazy
    val panelDetector: AndroidPanelDetector by panelDetectorLazy
    val translationManager: MangaTranslationManager by translationManagerLazy
    val imageLoader: ImageLoader by imageLoaderLazy

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        coil3.SingletonImageLoader.setSafe { imageLoader }
        val db = database

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedCount = 0
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) = Unit
            override fun onActivityStarted(a: android.app.Activity) {
                startedCount++
                AndroidHardwareDetector.setAppInBackground(false)
            }
            override fun onActivityResumed(a: android.app.Activity) = Unit
            override fun onActivityPaused(a: android.app.Activity) = Unit
            override fun onActivityStopped(a: android.app.Activity) {
                startedCount = (startedCount - 1).coerceAtLeast(0)
                if (startedCount == 0) AndroidHardwareDetector.setAppInBackground(true)
            }
            override fun onActivitySaveInstanceState(a: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(a: android.app.Activity) = Unit
        })

        // Defer secondary DB hydration, repository/notification channels, and WorkManager scheduling off the main startup frame
        appScope.launch {
            db.awaitInitialLoad()
            runCatching { mangaRepo }
            runCatching { downloadRepo }
            runCatching { transferManager }
            runCatching { scheduleBackgroundSync() }
            runCatching { scheduleFavoriteUpdatesCheck() }
        }
    }

    private fun crashLogFile(): File = File(filesDir, "last_crash.txt")

    private fun installCrashRecorder() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val frames = throwable.stackTrace.take(24).joinToString("\n") { "  at $it" }
                val cause = throwable.cause?.let { "\nCaused by: ${it.javaClass.name}: ${it.message.orEmpty()}" }.orEmpty()
                val text = buildString {
                    appendLine("Time: ${Date()}")
                    appendLine("Thread: ${thread.name}")
                    appendLine("Error: ${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
                    append(frames)
                    if (cause.isNotBlank()) appendLine(cause)
                }
                crashLogFile().writeText(text)
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrashReport(): String? = runCatching {
        val f = crashLogFile()
        if (f.exists() && f.length() > 0L) f.readText().take(4000) else null
    }.getOrNull()

    fun clearLastCrashReport() {
        runCatching { crashLogFile().delete() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AndroidHardwareDetector.recordTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            AndroidHardwareDetector.setAppInBackground(true)
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            if (colorManagerLazy.isInitialized()) runCatching { colorManager.releaseIdleMemory() }
            if (translationManagerLazy.isInitialized()) runCatching { translationManager.releaseIdleMemory() }
            if (panelDetectorLazy.isInitialized()) runCatching { panelDetector.closeSession() }
        }
    }

    private fun scheduleBackgroundSync() {
        val interval = database.settings.value.syncIntervalMinutes.coerceIn(15, 360).toLong()
        val req = PeriodicWorkRequestBuilder<CompanionBackgroundSyncWorker>(interval, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "kotatsu_companion_periodic_sync",
            ExistingPeriodicWorkPolicy.UPDATE,
            req
        )
    }

    private fun scheduleFavoriteUpdatesCheck() {
        if (!database.settings.value.autoCheckUpdatesEnabled) return
        val hours = database.settings.value.updateIntervalHours.coerceIn(6, 72).toLong()
        val req = PeriodicWorkRequestBuilder<FavoriteUpdatesWorker>(hours, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "kotatsu_favorite_updates_check",
            ExistingPeriodicWorkPolicy.UPDATE,
            req
        )
    }
}

class FavoriteUpdatesWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val db = KotatsuAndroidDatabase.getInstance(applicationContext)
        if (!db.settings.value.autoCheckUpdatesEnabled) return Result.success()
        val net = AndroidNetworkStack.getInstance(applicationContext, db)
        val repo = AndroidMangaRepository.getInstance(applicationContext, db, net)
        val found = runCatching { repo.checkFavoritesForUpdates() }.getOrDefault(0)
        if (found > 0) {
            postUpdateNotification(found)
        }
        return Result.success()
    }

    private fun postUpdateNotification(seriesUpdated: Int) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("kotatsu_updates", "Chapter Updates", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(applicationContext, "kotatsu_updates")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("New Manga Chapters")
            .setContentText("$seriesUpdated favorite series have new chapters available.")
            .setAutoCancel(true)
            .build()
        nm.notify(4021, notif)
    }
}
