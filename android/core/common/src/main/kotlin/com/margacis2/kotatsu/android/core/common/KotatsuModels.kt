package com.margacis2.kotatsu.android.core.common

import com.margacis2.kotatsu.companion.core.CompanionProgressRecord
import com.margacis2.kotatsu.companion.core.CompanionThemeDto
import com.margacis2.kotatsu.companion.core.SyncConflictRecord
import kotlinx.serialization.Serializable

enum class AndroidThemeMode(val label: String) {
    SYSTEM("System"),
    DARK("Ink Obsidian"),
    AMOLED("AMOLED Black"),
    LIGHT("Paper Light"),
    MIDNIGHT_BLUE("Midnight Blue"),
    SAKURA("Sakura Pink"),
    WINDOWS_SYNCED("Windows Synced"),
    CUSTOM("Custom Theme")
}

enum class AndroidAiPerformanceProfile(
    val label: String,
    val description: String,
    val maxLongSide: Int,
    val preferredThreads: Int,
    val queueDepth: Int
) {
    BATTERY_SAVER("Battery Saver", "384px • 2 threads • 1-page prefetch", 384, 2, 1),
    BALANCED("Balanced", "512px • 3 threads • 2-page prefetch", 512, 3, 2),
    PERFORMANCE("Performance", "640px • 4 threads • 4-page prefetch", 640, 4, 4)
}

enum class AndroidVisualStyle(val label: String) {
    MATERIAL("Modern Material 3"),
    MINIMAL("Clean Minimal"),
    GLASS("Translucent Surface")
}

enum class AndroidReaderMode(val label: String) {
    WEBTOON("Webtoon"),
    SINGLE_PAGE("Single Page"),
    TWO_PAGE("Two-Page Spread"),
    HORIZONTAL_STRIP("Horizontal Strip")
}

enum class AndroidReadingDirection(val label: String) {
    LTR("Left to Right"),
    RTL("Right to Left"),
    VERTICAL("Vertical")
}

enum class AndroidReaderBackground(val label: String, val argb: Long) {
    BLACK("Pure Black", 0xFF000000),
    DARK_GRAY("Dark Ink", 0xFF121418),
    SEPIA("Warm Sepia", 0xFFEDE2CC),
    WHITE("Paper White", 0xFFF7F7F7),
    SMART("Smart Edge Match", 0xFF121418)
}

enum class AndroidPageScaleMode(val label: String) {
    FIT_SCREEN("Fit Screen"),
    FIT_WIDTH("Fit Width"),
    FIT_HEIGHT("Fit Height"),
    ORIGINAL("Original")
}

enum class AndroidExecutionPreference(val label: String) {
    AUTO("Auto (NNAPI/XNNPACK -> CPU)"),
    XNNPACK("CPU + XNNPACK"),
    NNAPI("Hardware NNAPI (Fallback CPU)"),
    CPU_ONLY("CPU Only (Safe)")
}

enum class LibraryStatusFilter(val label: String) {
    ALL("All"),
    READING("Reading"),
    COMPLETED("Completed"),
    UNREAD("Has Unread"),
    DOWNLOADED("Offline"),
    COLORIZED("AI Colorized")
}

enum class AndroidTranslationMode(val label: String, val subtitle: String) {
    HYBRID("Hybrid (Default)", "Local OCR & offline models first; falls back to consented Online or PC Server"),
    OFFLINE("Offline Only", "100% on-device ONNX detection, OCR, OPUS-MT translation & LaMa inpainting"),
    ONLINE("Online API", "Local OCR + user-configured cloud LLM/translation endpoint (requires API key)"),
    PC_SERVER("PC / Local Server", "Delegates translation/inpainting to your local PC backend endpoint")
}

enum class AndroidTranslationStage(val label: String) {
    NOT_TRANSLATED("Not translated"),
    DETECTING_TEXT("Detecting text..."),
    RECOGNIZING_TEXT("Recognizing text..."),
    TRANSLATING("Translating..."),
    REMOVING_TEXT("Removing original text..."),
    RENDERING("Rendering..."),
    COMPLETED("Completed"),
    FAILED("Failed")
}

enum class AndroidPcAiOffloadMode(val label: String, val subtitle: String) {
    AUTO("Auto (PC on Wi-Fi / Hotspot)", "Uses your paired PC's hardware when reachable, falls back to phone"),
    PC_ONLY("Paired PC Hardware Only", "Runs Colorization & Translation on your paired Windows PC"),
    PHONE_ONLY("On-Device Phone Only", "Always runs AI models locally on this Android device")
}

enum class AndroidSyncTargetMode(val label: String) {
    ASK("Ask Each Time"),
    PEER_DEVICE("Sync With Paired Device"),
    LOCAL_ONLY("Save on This Device Only")
}

enum class AndroidFreeOnlineTranslator(val label: String) {
    GOOGLE_FREE("Google Translate (Free Web)"),
    LINGVA("Lingva / Libre Mirror (Free)"),
    MYMEMORY("MyMemory Public API (Free)")
}

enum class AndroidTranslationTargetLanguage(val code: String, val label: String) {
    ENGLISH("en", "English"),
    INDONESIAN("id", "Indonesian"),
    SPANISH("es", "Spanish"),
    PORTUGUESE("pt", "Portuguese"),
    FRENCH("fr", "French"),
    VIETNAMESE("vi", "Vietnamese"),
    ARABIC("ar", "Arabic"),
    TURKISH("tr", "Turkish"),
    RUSSIAN("ru", "Russian"),
    THAI("th", "Thai");

    companion object {
        fun fromCode(code: String): AndroidTranslationTargetLanguage =
            entries.firstOrNull { it.code.equals(code.trim(), ignoreCase = true) } ?: ENGLISH
    }
}

@Serializable
data class AndroidSettings(
    // Preserved v1 Companion fields (do not rename for clean JSON migration)
    val themeModeName: String = AndroidThemeMode.DARK.name,
    val reducedMotion: Boolean = false,
    val libraryListView: Boolean = false,
    val librarySort: String = "RECENT",
    val defaultReaderMode: String = AndroidReaderMode.WEBTOON.name,
    val defaultDirection: String = AndroidReadingDirection.LTR.name,
    val volumeKeyNavigation: Boolean = true,
    val lockedZoomEnabled: Boolean = false,
    val lockedZoomScale: Float = 1.0f,
    val readerBrightness: Float = -1f, // -1f = follow system
    val tapNavigationEnabled: Boolean = true,
    val orientationLock: String = "AUTO", // AUTO, PORTRAIT, LANDSCAPE
    val autoSyncOnWifi: Boolean = true,
    val duplicatePolicy: String = "ASK", // ASK, REPLACE, SKIP
    val chunkSizeKb: Int = 256,
    val activeColorModelId: String = "mini_unet_mobilenet_v3",
    val colorStyleName: String = "NATURAL_ANIME",
    val colorPresetName: String = "AUTO",
    val colorLongSide: Int = 512,
    val colorPreserveLineArt: Boolean = true,
    val executionPref: String = AndroidExecutionPreference.AUTO.name,
    val cpuThreads: Int = 4,
    val showColorizedInReader: Boolean = true,
    val deviceId: String = "",
    val deviceName: String = "",

    // v2 Native Android Reader, Discovery, Network, Appearance & AI settings
    val visualStyleName: String = AndroidVisualStyle.MATERIAL.name,
    val useDynamicColor: Boolean = false,
    val accentColorHex: Long = 0xFF0060F0L,
    val readerBackgroundName: String = AndroidReaderBackground.BLACK.name,
    val pageScaleModeName: String = AndroidPageScaleMode.FIT_SCREEN.name,
    val doubleSwipeNextChapter: Boolean = true,
    val webtoonPageGapDp: Int = 2,
    val webtoonWidthPercent: Float = 1.0f,
    val autoWebtoonForManhwaManhua: Boolean = true,
    val spreadStandaloneCover: Boolean = true,
    val autoCropBorders: Boolean = false,
    val keepScreenOn: Boolean = true,
    val showReaderPageCounter: Boolean = true,
    val preloadPagesCount: Int = 3,
    val descreenBeforeColorize: Boolean = false,
    val panelModeDefault: Boolean = false,
    val selectedPanelModelId: String = "FAST_10MB",
    val panelDirection: String = "AUTO",

    // Discovery & Sources
    val defaultLanguage: String = "en",
    val hideNsfw: Boolean = true,
    val enableAllSources: Boolean = true,
    val disabledSourceNames: Set<String> = emptySet(),
    val maxSearchSources: Int = 30,

    // Downloads & Storage
    val safDownloadTreeUri: String = "",
    val maxConcurrentDownloads: Int = 2,
    val wifiOnlyDownloads: Boolean = false,
    val autoCheckUpdatesEnabled: Boolean = true,
    val updateIntervalHours: Int = 12,
    val syncIntervalMinutes: Int = 15,

    // Networking & Privacy
    val incognitoMode: Boolean = false,
    val dohProvider: String = "CLOUDFLARE", // DISABLED, CLOUDFLARE, GOOGLE, ADGUARD
    val proxyEnabled: Boolean = false,
    val proxyType: String = "HTTP",
    val proxyHost: String = "",
    val proxyPort: Int = 8080,
    val customUserAgent: String = "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
    val cfClearanceCookie: String = "",
    val flareSolverrEnabled: Boolean = false,
    val flareSolverrUrl: String = "http://localhost:8191/v1",
    val imageProxyMode: String = "DISABLED", // DISABLED, WSRV_NL, CUSTOM
    val customImageProxyUrl: String = "",
    val dataSaverEnabled: Boolean = false,

    // Seamless Auto-Colorization & Mobile Performance Profiles
    val autoColorizeEnabled: Boolean = false,
    val autoColorizeQueueDepth: Int = 2,
    val aiPerformanceProfileName: String = AndroidAiPerformanceProfile.BALANCED.name,
    val colorizeQualityScale: Float = 1.0f,
    val backgroundAiEnabled: Boolean = true,
    val colorizeInBackgroundService: Boolean = true,

    // Browse & Language Filtering
    val selectedBrowseLanguages: Set<String> = emptySet(), // empty = all languages
    val favoriteSourceNames: Set<String> = emptySet(),
    val recentSourceNames: List<String> = emptyList(),

    // Windows Theme Sync & Custom Theme Customization
    val followWindowsTheme: Boolean = false,
    val syncWindowsAccent: Boolean = true,
    val autoSyncWindowsTheme: Boolean = true,
    val syncWindowsThemeOnConnect: Boolean = true,
    val syncedWindowsTheme: CompanionThemeDto? = null,
    val customPrimaryColorHex: Long = 0xFFFF6B4AL,
    val customSecondaryColorHex: Long = 0xFF56CCF2L,
    val customBackgroundColorHex: Long = 0xFF0B0E14L,
    val customSurfaceColorHex: Long = 0xFF101520L,
    val customCardColorHex: Long = 0xFF192030L,
    val customNavBarColorHex: Long = 0xFF101520L,
    val customReaderBgHex: Long = 0xFF000000L,
    val customReaderControlsHex: Long = 0xD4000000L,

    // Hybrid AI Manga Translator (English) settings
    val translationEnabled: Boolean = true,
    val translationTargetLang: String = "en",
    val translationModeName: String = AndroidTranslationMode.HYBRID.name,
    val translationProfileName: String = AndroidAiPerformanceProfile.BALANCED.name,
    val activeTextDetectorModelId: String = "rtdetr_bubble_v4_small_int8",
    val preferredJaOcrModelId: String = "manga_ocr_kv_int8",
    val preferredKoOcrModelId: String = "ppocr_v5_korean_mobile",
    val preferredZhOcrModelId: String = "ppocr_v5_cjk_server",
    val preferredEnOcrModelId: String = "ppocr_v5_english_mobile",
    val activeInpaintModelId: String = "lama_manga_int8",
    val disabledTranslationModelIds: Set<String> = emptySet(),
    val onlineTranslateEnabled: Boolean = false,
    val onlineTranslateConsentGranted: Boolean = false,
    val onlineTranslateEndpoint: String = "https://api.openai.com/v1/chat/completions",
    val onlineTranslateModel: String = "gpt-4o-mini",
    val onlineTranslateAllowOfflineFallback: Boolean = false,
    val pcTranslateEnabled: Boolean = false,
    val pcTranslateEndpoint: String = "",
    val pcTranslateAllowOfflineFallback: Boolean = false,
    val translationMaxParallelPages: Int = 1,
    val translationFontScale: Float = 1.0f,
    val translationTextMarginDp: Float = 6f,
    val autoTranslateNewPages: Boolean = false,
    val autoTranslateChapter: Boolean = false,
    val showTranslatedInReader: Boolean = true,

    // v1.0.0: Seamless PC Hardware AI Offloading, Free Online OCR Translator, Sync & Tutorial prefs
    val pcAiOffloadModeName: String = AndroidPcAiOffloadMode.AUTO.name,
    val freeOnlineTranslateEnabled: Boolean = false,
    val freeOnlineTranslateProvider: String = AndroidFreeOnlineTranslator.GOOGLE_FREE.name,
    val syncTargetModeName: String = AndroidSyncTargetMode.ASK.name,
    val autoSyncEnabled: Boolean = true,
    val cloudSyncEnabled: Boolean = false,
    val cloudSyncServerUrl: String = "https://kotatsuredo.app",
    val cloudSyncEmail: String = "",
    val cloudSyncDeviceEncryptedShare: Boolean = true,
    val showBrowseIncognitoButton: Boolean = true,
    val hiddenStudioChapterIds: Set<Long> = emptySet(),
    val hiddenStudioMangaIds: Set<Long> = emptySet(),
    // AI Output Cache Size Limit (MB; 0 = Unlimited) & Onboarding / Feature Tooltips
    val aiCacheMaxSizeMb: Int = 512,
    val seenTooltipFeatureKeys: Set<String> = emptySet(),
    val onboardingTooltipsSkipped: Boolean = false,
    val lastCheckedAppVersionTag: String = "",
    val lastAppUpdateCheckAtMs: Long = 0L,
    // Reader Automation (Auto-Scroll / Auto-Swipe)
    val autoScrollSpeed: Float = 3.5f,
    val autoSwipeIntervalSec: Float = 6.0f,
    val autoBoundaryDelaySec: Float = 3.0f,
    val autoAdvanceNextChapter: Boolean = false,
    val autoResumeAfterBackground: Boolean = false,
    val trackReadingActivity: Boolean = true,
    val autoSyncTrackers: Boolean = false,
    // Universal Hardware Profile Override & Artifact Sync
    val capabilityProfileOverride: String = "AUTO",
    val preferQuantizedAiModels: Boolean = true,
    val syncProcessedArtifacts: Boolean = true,
    // First-time 18+ verification & NSFW session lock
    val age18Verified: Boolean = false,
    val appLockConfigured: Boolean = false,
    val appLockType: String = "PIN4", // PIN4, PIN6, ALPHANUMERIC
    val appLockHashEncrypted: String = "",
    val appLockFingerprintEnabled: Boolean = false,
    val recoveryQ1: String = "",
    val recoveryQ2: String = "",
    val recoveryQ3: String = "",
    val recoveryA1HashEncrypted: String = "",
    val recoveryA2HashEncrypted: String = "",
    val recoveryA3HashEncrypted: String = "",
    // NSFW thumbnail blur & default catalog sort preference
    val blurNsfwThumbnails: Boolean = true,
    val defaultCatalogSortName: String = "NEWEST",
    // App Review & Bug Report feedback prompt
    val feedbackPromptEnabled: Boolean = true,
    val appLaunchCount: Int = 0,
    val feedbackPromptShown: Boolean = false,
    val feedbackSubmitted: Boolean = false,
    val feedbackGoogleFormUrl: String = ""
) {
    val pcAiOffloadMode: AndroidPcAiOffloadMode
        get() = runCatching { AndroidPcAiOffloadMode.valueOf(pcAiOffloadModeName) }
            .getOrDefault(AndroidPcAiOffloadMode.AUTO)

    val syncTargetMode: AndroidSyncTargetMode
        get() = runCatching { AndroidSyncTargetMode.valueOf(syncTargetModeName) }
            .getOrDefault(AndroidSyncTargetMode.ASK)

    val freeOnlineTranslator: AndroidFreeOnlineTranslator
        get() = runCatching { AndroidFreeOnlineTranslator.valueOf(freeOnlineTranslateProvider) }
            .getOrDefault(AndroidFreeOnlineTranslator.GOOGLE_FREE)

    val translationMode: AndroidTranslationMode
        get() = runCatching { AndroidTranslationMode.valueOf(translationModeName) }
            .getOrDefault(AndroidTranslationMode.HYBRID)

    val translationProfile: AndroidAiPerformanceProfile
        get() = runCatching { AndroidAiPerformanceProfile.valueOf(translationProfileName) }
            .getOrDefault(AndroidAiPerformanceProfile.BALANCED)

    val themeMode: AndroidThemeMode
        get() = runCatching { AndroidThemeMode.valueOf(themeModeName) }.getOrDefault(AndroidThemeMode.DARK)

    val aiPerformanceProfile: AndroidAiPerformanceProfile
        get() = runCatching { AndroidAiPerformanceProfile.valueOf(aiPerformanceProfileName) }
            .getOrDefault(AndroidAiPerformanceProfile.BALANCED)

    val visualStyle: AndroidVisualStyle
        get() = runCatching { AndroidVisualStyle.valueOf(visualStyleName) }.getOrDefault(AndroidVisualStyle.MATERIAL)

    val readerBackground: AndroidReaderBackground
        get() = runCatching { AndroidReaderBackground.valueOf(readerBackgroundName) }.getOrDefault(AndroidReaderBackground.BLACK)

    val pageScaleMode: AndroidPageScaleMode
        get() = runCatching { AndroidPageScaleMode.valueOf(pageScaleModeName) }.getOrDefault(AndroidPageScaleMode.FIT_SCREEN)
}

@Serializable
data class PairedPcEntity(
    val pcId: String,
    val pcName: String,
    val primaryHost: String,
    val hosts: List<String> = emptyList(),
    val port: Int,
    val certFingerprint: String,
    val clientDeviceId: String,
    val bearerToken: String,
    val pairedAt: Long = System.currentTimeMillis(),
    val lastSeenAt: Long = System.currentTimeMillis(),
    val isActive: Boolean = true
)

@Serializable
data class AndroidMangaEntity(
    val mangaId: Long,
    val seriesKey: String,
    val title: String,
    val altTitles: List<String> = emptyList(),
    val authors: List<String> = emptyList(),
    val sourceName: String = "LOCAL_CBZ",
    val url: String = "",
    val publicUrl: String = "",
    val coverPath: String? = null,
    val categories: List<String> = emptyList(),
    val addedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    // Extended native Android metadata
    val remoteCoverUrl: String? = null,
    val description: String? = null,
    val tags: List<String> = emptyList(),
    val stateName: String? = null,
    val rating: Float = -1f,
    val isNsfw: Boolean = false,
    val isFavorite: Boolean = false,
    val newChaptersCount: Int = 0,
    val lastCheckedChapterCount: Int = 0
)

@Serializable
data class AndroidChapterEntity(
    val chapterId: Long,
    val mangaId: Long,
    val syncKey: String,
    val title: String,
    val number: Float = 0f,
    val volume: Int = 0,
    val branch: String? = null,
    val pageCount: Int = 0,
    val cbzPath: String = "",
    val archiveSha256: String = "",
    val fileSizeBytes: Long = 0L,
    val addedAt: Long = System.currentTimeMillis(),
    // Extended online & downloaded chapter fields
    val url: String = "",
    val scanlator: String? = null,
    val uploadDate: Long = 0L,
    val sourceName: String = "LOCAL_CBZ",
    val hasColorizedLayer: Boolean = false
) {
    val isLocallyAvailable: Boolean
        get() = cbzPath.isNotBlank()
}

@Serializable
data class FavoriteCategoryEntity(
    val id: String,
    val name: String,
    val sortOrder: Int = 0
)

@Serializable
data class UpdateFeedItemEntity(
    val id: String,
    val mangaId: Long,
    val mangaTitle: String,
    val coverUrl: String? = null,
    val sourceName: String,
    val newChaptersCount: Int,
    val latestChapterTitle: String = "",
    val foundAt: Long = System.currentTimeMillis()
)

@Serializable
data class PerMangaReaderPrefs(
    val mangaId: Long,
    val readerModeName: String = AndroidReaderMode.SINGLE_PAGE.name,
    val directionName: String = AndroidReadingDirection.LTR.name,
    val webtoonWidthPercent: Float = 1.0f,
    val pageScaleModeName: String = AndroidPageScaleMode.FIT_SCREEN.name,
    val autoCropBorders: Boolean = false,
    val selectedBranch: String? = null,
    val isExplicitModeSet: Boolean = false,
    val lockedZoomEnabled: Boolean = false,
    val lockedZoomScale: Float = 1.0f,
    val chapterSortDescending: Boolean = true,
    val chapterGridMode: Boolean = false
)

@Serializable
data class DownloadTaskEntity(
    val taskId: String,
    val mangaId: Long,
    val mangaTitle: String,
    val sourceName: String,
    val chapterId: Long,
    val chapterTitle: String,
    val chapterNumber: Float,
    val chapterUrl: String,
    val completedPages: Int = 0,
    val totalPages: Int = 0,
    val bytesDownloaded: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val state: String = "QUEUED", // QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED, CANCELLED
    val outputPath: String = "",
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val progress: Float
        get() = if (totalPages <= 0) 0f else (completedPages.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
}

enum class AndroidTransferDirection {
    FROM_PC,
    TO_PC
}

@Serializable
data class AndroidTransferEntity(
    val transferId: String,
    val pcId: String,
    val direction: AndroidTransferDirection,
    val mangaId: Long,
    val chapterId: Long,
    val mangaTitle: String,
    val chapterTitle: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val state: String = "QUEUED",
    val duplicatePolicy: String = "ASK",
    val localCbzPath: String = "",
    val sha256: String = "",
    val errorMessage: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f else (transferredBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    val etaSeconds: Long
        get() = if (speedBytesPerSec <= 0L || totalBytes <= transferredBytes) -1L
        else (totalBytes - transferredBytes) / speedBytesPerSec
}

data class AndroidColorizedPageRecord(
    val id: String,
    val pageKey: String,
    val modelId: String,
    val presetName: String,
    val styleName: String,
    val outputPath: String,
    val createdAt: Long
)

data class AndroidTranslatedPageRecord(
    val id: String,
    val pageKey: String,
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val contentSha256: String,
    val detectedLanguage: String,
    val targetLanguage: String,
    val ocrModelId: String,
    val translationProviderId: String,
    val inpaintModelId: String,
    val inpaintingApplied: Boolean,
    val translatedPath: String,
    val inpaintedPath: String,
    val metadataJsonPath: String,
    val blockCount: Int,
    val processingMs: Long,
    val createdAt: Long
)

@Serializable
data class AndroidBackupArchive(
    val formatVersion: Int = 2,
    val exportedAt: Long = System.currentTimeMillis(),
    val settings: AndroidSettings = AndroidSettings(),
    val manga: List<AndroidMangaEntity> = emptyList(),
    val categories: List<FavoriteCategoryEntity> = emptyList(),
    val progress: List<CompanionProgressRecord> = emptyList(),
    val perMangaPrefs: List<PerMangaReaderPrefs> = emptyList(),
    val updatesFeed: List<UpdateFeedItemEntity> = emptyList()
)
