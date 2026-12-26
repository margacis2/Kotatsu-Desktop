package com.kishore.kotatsu.companion.data

import com.kishore.kotatsu.companion.core.CompanionBookmarkDto
import com.kishore.kotatsu.companion.core.CompanionProgressRecord
import com.kishore.kotatsu.companion.core.SyncConflictRecord
import kotlinx.serialization.Serializable

enum class AndroidThemeMode(val label: String) {
    DARK("Ink Obsidian"),
    AMOLED("AMOLED Black"),
    LIGHT("Paper Light"),
    SYSTEM("System")
}

enum class AndroidReaderMode(val label: String) {
    WEBTOON("Webtoon Scroll"),
    SINGLE_PAGE("Single Page"),
    TWO_PAGE("Two-Page Spread")
}

enum class AndroidReadingDirection(val label: String) {
    LTR("Left to Right"),
    RTL("Right to Left"),
    VERTICAL("Vertical")
}

enum class AndroidExecutionPreference(val label: String) {
    AUTO("Auto (NNAPI/XNNPACK -> CPU)"),
    XNNPACK("CPU + XNNPACK"),
    NNAPI("Hardware NNAPI (Fallback CPU)"),
    CPU_ONLY("CPU Only (Safe)")
}

@Serializable
data class AndroidSettings(
    val themeModeName: String = AndroidThemeMode.DARK.name,
    val reducedMotion: Boolean = false,
    val libraryListView: Boolean = false,
    val librarySort: String = "RECENT",
    val defaultReaderMode: String = AndroidReaderMode.WEBTOON.name,
    val defaultDirection: String = AndroidReadingDirection.LTR.name,
    val volumeKeyNavigation: Boolean = false,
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
    val deviceName: String = ""
) {
    val themeMode: AndroidThemeMode
        get() = runCatching { AndroidThemeMode.valueOf(themeModeName) }.getOrDefault(AndroidThemeMode.DARK)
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
    val updatedAt: Long = System.currentTimeMillis()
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
    val addedAt: Long = System.currentTimeMillis()
)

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
    val state: String = "QUEUED", // QUEUED, TRANSFERRING, PAUSED, DUPLICATE_PROMPT, COMPLETED, FAILED, CANCELLED, SKIPPED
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

data class AndroidLibraryAggregate(
    val manga: AndroidMangaEntity,
    val chapters: List<AndroidChapterEntity>,
    val progress: CompanionProgressRecord?,
    val hasColorizedPages: Boolean
)
