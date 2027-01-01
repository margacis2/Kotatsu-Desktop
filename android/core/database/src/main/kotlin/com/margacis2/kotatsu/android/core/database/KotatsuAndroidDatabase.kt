package com.margacis2.kotatsu.android.core.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.companion.core.CompanionBookmarkDto
import com.margacis2.kotatsu.companion.core.CompanionCrypto
import com.margacis2.kotatsu.companion.core.CompanionEncryptedBundleDto
import com.margacis2.kotatsu.companion.core.CompanionProgressRecord
import com.margacis2.kotatsu.companion.core.CompanionSyncMerger
import com.margacis2.kotatsu.companion.core.CompanionSyncRequest
import com.margacis2.kotatsu.companion.core.ReadingActivityRecord
import com.margacis2.kotatsu.companion.core.SyncConflictRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class HistoryEntryEntity(
    val mangaId: Long,
    val lastChapterId: Long,
    val lastChapterTitle: String,
    val lastChapterNumber: Float,
    val lastPageIndex: Int = 0,
    val totalPages: Int = 0,
    val readChapterIds: Set<Long> = emptySet(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class StoredCookieRecord(
    val name: String,
    val value: String,
    val domain: String = "",
    val path: String = "/",
    val expiresAt: Long = Long.MAX_VALUE
)

@Serializable
data class AndroidTrackerLinkEntity(
    val id: String,
    val mangaId: Long,
    val trackerId: String, // ANILIST, MAL, KITSU, SHIKIMORI
    val remoteSeriesId: String,
    val remoteTitle: String,
    val lastSyncedChapter: Int = 0,
    val statusName: String = "READING", // READING, COMPLETED, PAUSED, DROPPED, PLANNING
    val score: Float = 0f,
    val pendingSync: Boolean = false,
    val lastError: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

class KotatsuAndroidDatabase(
    context: Context,
    private val deferInitialFlows: Boolean = false
) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val appFilesDir: File = context.applicationContext.filesDir
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var initialFlowsLoaded: Boolean = false

    private val _settings = MutableStateFlow(AndroidSettings())
    val settings: StateFlow<AndroidSettings> = _settings.asStateFlow()

    private val _pairedPcs = MutableStateFlow<List<PairedPcEntity>>(emptyList())
    val pairedPcs: StateFlow<List<PairedPcEntity>> = _pairedPcs.asStateFlow()

    private val _mangaList = MutableStateFlow<List<AndroidMangaEntity>>(emptyList())
    val mangaList: StateFlow<List<AndroidMangaEntity>> = _mangaList.asStateFlow()

    private val _chaptersByManga = MutableStateFlow<Map<Long, List<AndroidChapterEntity>>>(emptyMap())
    val chaptersByManga: StateFlow<Map<Long, List<AndroidChapterEntity>>> = _chaptersByManga.asStateFlow()

    private val _progressBySeriesKey = MutableStateFlow<Map<String, CompanionProgressRecord>>(emptyMap())
    val progressBySeriesKey: StateFlow<Map<String, CompanionProgressRecord>> = _progressBySeriesKey.asStateFlow()

    private val _historyEntries = MutableStateFlow<List<HistoryEntryEntity>>(emptyList())
    val historyEntries: StateFlow<List<HistoryEntryEntity>> = _historyEntries.asStateFlow()

    private val _categories = MutableStateFlow<List<FavoriteCategoryEntity>>(emptyList())
    val categories: StateFlow<List<FavoriteCategoryEntity>> = _categories.asStateFlow()

    private val _updatesFeed = MutableStateFlow<List<UpdateFeedItemEntity>>(emptyList())
    val updatesFeed: StateFlow<List<UpdateFeedItemEntity>> = _updatesFeed.asStateFlow()

    private val _downloadTasks = MutableStateFlow<List<DownloadTaskEntity>>(emptyList())
    val downloadTasks: StateFlow<List<DownloadTaskEntity>> = _downloadTasks.asStateFlow()

    private val _perMangaPrefs = MutableStateFlow<Map<Long, PerMangaReaderPrefs>>(emptyMap())
    val perMangaPrefs: StateFlow<Map<Long, PerMangaReaderPrefs>> = _perMangaPrefs.asStateFlow()

    private val _bookmarks = MutableStateFlow<List<CompanionBookmarkDto>>(emptyList())
    val bookmarks: StateFlow<List<CompanionBookmarkDto>> = _bookmarks.asStateFlow()

    private val _transfers = MutableStateFlow<List<AndroidTransferEntity>>(emptyList())
    val transfers: StateFlow<List<AndroidTransferEntity>> = _transfers.asStateFlow()

    private val _conflicts = MutableStateFlow<List<SyncConflictRecord>>(emptyList())
    val conflicts: StateFlow<List<SyncConflictRecord>> = _conflicts.asStateFlow()

    private val _colorizedPages = MutableStateFlow<Map<String, List<AndroidColorizedPageRecord>>>(emptyMap())
    val colorizedPages: StateFlow<Map<String, List<AndroidColorizedPageRecord>>> = _colorizedPages.asStateFlow()

    private val _translatedPages = MutableStateFlow<Map<String, AndroidTranslatedPageRecord>>(emptyMap())
    val translatedPages: StateFlow<Map<String, AndroidTranslatedPageRecord>> = _translatedPages.asStateFlow()

    private val _readingActivity = MutableStateFlow<List<ReadingActivityRecord>>(emptyList())
    val readingActivity: StateFlow<List<ReadingActivityRecord>> = _readingActivity.asStateFlow()

    private val _trackerLinks = MutableStateFlow<List<AndroidTrackerLinkEntity>>(emptyList())
    val trackerLinks: StateFlow<List<AndroidTrackerLinkEntity>> = _trackerLinks.asStateFlow()

    init {
        ensureDeviceIdentityAndLoad()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kv_settings (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        db.execSQL(
            """
            CREATE TABLE paired_pcs (
                pc_id TEXT PRIMARY KEY,
                pc_name TEXT NOT NULL,
                primary_host TEXT NOT NULL,
                hosts_json TEXT NOT NULL,
                port INTEGER NOT NULL,
                cert_fingerprint TEXT NOT NULL,
                client_device_id TEXT NOT NULL,
                bearer_token_enc TEXT NOT NULL,
                paired_at INTEGER NOT NULL,
                last_seen_at INTEGER NOT NULL,
                is_active INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE manga (
                manga_id INTEGER PRIMARY KEY,
                series_key TEXT NOT NULL,
                title TEXT NOT NULL,
                alt_titles_json TEXT NOT NULL,
                authors_json TEXT NOT NULL,
                source_name TEXT NOT NULL,
                url TEXT NOT NULL,
                public_url TEXT NOT NULL,
                cover_path TEXT,
                categories_json TEXT NOT NULL,
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                remote_cover_url TEXT,
                description TEXT,
                tags_json TEXT NOT NULL DEFAULT '[]',
                state_name TEXT,
                rating REAL NOT NULL DEFAULT -1.0,
                is_nsfw INTEGER NOT NULL DEFAULT 0,
                is_favorite INTEGER NOT NULL DEFAULT 0,
                new_chapters_count INTEGER NOT NULL DEFAULT 0,
                last_checked_chapter_count INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_manga_series ON manga(series_key)")

        db.execSQL(
            """
            CREATE TABLE chapters (
                chapter_id INTEGER PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                sync_key TEXT NOT NULL,
                title TEXT NOT NULL,
                number REAL NOT NULL,
                volume INTEGER NOT NULL,
                branch TEXT,
                page_count INTEGER NOT NULL,
                cbz_path TEXT NOT NULL,
                archive_sha256 TEXT NOT NULL,
                file_size_bytes INTEGER NOT NULL,
                added_at INTEGER NOT NULL,
                url TEXT NOT NULL DEFAULT '',
                scanlator TEXT,
                upload_date INTEGER NOT NULL DEFAULT 0,
                source_name TEXT NOT NULL DEFAULT 'LOCAL_CBZ',
                has_colorized_layer INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(manga_id) REFERENCES manga(manga_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_ch_manga ON chapters(manga_id)")
        db.execSQL("CREATE INDEX idx_ch_sha ON chapters(archive_sha256)")

        db.execSQL(
            """
            CREATE TABLE reading_progress (
                series_key TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                record_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                pending_sync INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bookmarks (
                id TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE transfers (
                transfer_id TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE sync_conflicts (
                conflict_id TEXT PRIMARY KEY,
                series_key TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                detected_at INTEGER NOT NULL,
                resolved INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE colorized_pages (
                id TEXT PRIMARY KEY,
                page_key TEXT NOT NULL,
                model_id TEXT NOT NULL,
                preset_name TEXT NOT NULL,
                style_name TEXT NOT NULL,
                output_path TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_color_page ON colorized_pages(page_key)")

        createV2Tables(db)
        createV4Tables(db)
        createV5Tables(db)
        createV6Indexes(db)
    }

    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS categories (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS history_entries (
                manga_id INTEGER PRIMARY KEY,
                last_chapter_id INTEGER NOT NULL,
                last_chapter_title TEXT NOT NULL,
                last_chapter_number REAL NOT NULL,
                last_page_index INTEGER NOT NULL DEFAULT 0,
                total_pages INTEGER NOT NULL DEFAULT 0,
                read_chapter_ids_json TEXT NOT NULL DEFAULT '[]',
                updated_at INTEGER NOT NULL,
                is_deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS update_feed (
                id TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                manga_title TEXT NOT NULL,
                cover_url TEXT,
                source_name TEXT NOT NULL,
                new_chapters_count INTEGER NOT NULL,
                latest_chapter_title TEXT NOT NULL DEFAULT '',
                found_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS download_tasks (
                task_id TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                chapter_id INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS per_manga_reader_prefs (
                manga_id INTEGER PRIMARY KEY,
                payload_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS source_cookies (
                host TEXT PRIMARY KEY,
                cookies_json TEXT NOT NULL DEFAULT '[]',
                user_agent TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS translated_pages (
                id TEXT PRIMARY KEY,
                page_key TEXT NOT NULL,
                manga_id INTEGER NOT NULL,
                chapter_id INTEGER NOT NULL,
                page_index INTEGER NOT NULL,
                content_sha256 TEXT NOT NULL,
                detected_language TEXT NOT NULL,
                target_language TEXT NOT NULL,
                ocr_model_id TEXT NOT NULL,
                translation_provider_id TEXT NOT NULL,
                inpaint_model_id TEXT NOT NULL,
                inpainting_applied INTEGER NOT NULL DEFAULT 0,
                translated_path TEXT NOT NULL,
                inpainted_path TEXT NOT NULL DEFAULT '',
                metadata_json_path TEXT NOT NULL DEFAULT '',
                block_count INTEGER NOT NULL DEFAULT 0,
                processing_ms INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trans_page_key ON translated_pages(page_key)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trans_chapter ON translated_pages(chapter_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS translation_secrets (
                secret_key TEXT PRIMARY KEY,
                encrypted_val TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createV5Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS reading_activity (
                session_id TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                manga_title TEXT NOT NULL,
                day_key INTEGER NOT NULL,
                started_at_ms INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                pages_read INTEGER NOT NULL,
                chapters_completed INTEGER NOT NULL DEFAULT 0,
                manga_completed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_android_reading_activity_day ON reading_activity(day_key)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tracker_links (
                id TEXT PRIMARY KEY,
                manga_id INTEGER NOT NULL,
                tracker_id TEXT NOT NULL,
                remote_series_id TEXT NOT NULL,
                remote_title TEXT NOT NULL,
                last_synced_chapter INTEGER NOT NULL DEFAULT 0,
                status_name TEXT NOT NULL DEFAULT 'READING',
                score REAL NOT NULL DEFAULT 0.0,
                pending_sync INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tracker_links_manga ON tracker_links(manga_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Preserve all existing v1 companion data while upgrading schema seamlessly
            val alterMangaCols = listOf(
                "ALTER TABLE manga ADD COLUMN remote_cover_url TEXT",
                "ALTER TABLE manga ADD COLUMN description TEXT",
                "ALTER TABLE manga ADD COLUMN tags_json TEXT NOT NULL DEFAULT '[]'",
                "ALTER TABLE manga ADD COLUMN state_name TEXT",
                "ALTER TABLE manga ADD COLUMN rating REAL NOT NULL DEFAULT -1.0",
                "ALTER TABLE manga ADD COLUMN is_nsfw INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE manga ADD COLUMN is_favorite INTEGER NOT NULL DEFAULT 1",
                "ALTER TABLE manga ADD COLUMN new_chapters_count INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE manga ADD COLUMN last_checked_chapter_count INTEGER NOT NULL DEFAULT 0"
            )
            alterMangaCols.forEach { sql -> runCatching { db.execSQL(sql) } }

            val alterChapterCols = listOf(
                "ALTER TABLE chapters ADD COLUMN url TEXT NOT NULL DEFAULT ''",
                "ALTER TABLE chapters ADD COLUMN scanlator TEXT",
                "ALTER TABLE chapters ADD COLUMN upload_date INTEGER NOT NULL DEFAULT 0",
                "ALTER TABLE chapters ADD COLUMN source_name TEXT NOT NULL DEFAULT 'LOCAL_CBZ'"
            )
            alterChapterCols.forEach { sql -> runCatching { db.execSQL(sql) } }

            createV2Tables(db)

            // Backfill history_entries from any existing v1 companion progress rows
            db.rawQuery("SELECT manga_id, record_json, updated_at FROM reading_progress", null).use { c ->
                while (c.moveToNext()) {
                    val mId = c.getLong(0)
                    val rec = runCatching { json.decodeFromString<CompanionProgressRecord>(c.getString(1)) }.getOrNull()
                        ?: continue
                    if (!rec.isDeleted) {
                        val cv = ContentValues().apply {
                            put("manga_id", mId)
                            put("last_chapter_id", rec.chapterId)
                            put("last_chapter_title", rec.chapterTitle)
                            put("last_chapter_number", rec.chapterNumber)
                            put("last_page_index", rec.pageIndex)
                            put("total_pages", rec.totalPages)
                            put("read_chapter_ids_json", "[${rec.chapterId}]")
                            put("updated_at", c.getLong(2))
                            put("is_deleted", 0)
                        }
                        db.insertWithOnConflict("history_entries", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                    }
                }
            }
        }
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE chapters ADD COLUMN has_colorized_layer INTEGER NOT NULL DEFAULT 0") }
        }
        if (oldVersion < 4) {
            createV4Tables(db)
        }
        if (oldVersion < 5) {
            createV5Tables(db)
        }
        if (oldVersion < 6) {
            createV6Indexes(db)
        }
    }

    private fun createV6Indexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_progress_manga ON reading_progress(manga_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_progress_pending ON reading_progress(pending_sync, updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bookmarks_manga ON bookmarks(manga_id, created_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_updated ON history_entries(is_deleted, updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_dl_manga_state ON download_tasks(manga_id, chapter_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_transfers_updated ON transfers(updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conflicts_resolved ON sync_conflicts(resolved, detected_at)")
    }

    @Synchronized
    private fun ensureFlowsLoadedLocked() {
        if (initialFlowsLoaded) return
        reloadAllFlowsLocked()
        initialFlowsLoaded = true
    }

    fun awaitInitialLoad() {
        if (initialFlowsLoaded) return
        synchronized(this) {
            ensureFlowsLoadedLocked()
        }
    }

    @Synchronized
    private fun ensureDeviceIdentityAndLoad() {
        val loadedSettings = readSettingsLocked()
        val withIdentity = if (loadedSettings.deviceId.isBlank() || loadedSettings.deviceName.isBlank()) {
            val id = loadedSettings.deviceId.ifBlank { "android-" + CompanionCrypto.generateSecureTokenHex(8) }
            val modelName = listOf(Build.MANUFACTURER, Build.MODEL)
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { "Android Device" }
            val updated = loadedSettings.copy(
                deviceId = id,
                deviceName = loadedSettings.deviceName.ifBlank { modelName }
            )
            writeSettingsLocked(updated)
            updated
        } else {
            loadedSettings
        }
        _settings.value = withIdentity
        if (deferInitialFlows) {
            initScope.launch {
                runCatching { awaitInitialLoad() }
            }
        } else {
            ensureFlowsLoadedLocked()
        }
    }

    @Synchronized
    fun updateSettings(newSettings: AndroidSettings) {
        writeSettingsLocked(newSettings)
        _settings.value = newSettings
    }

    @Synchronized
    fun upsertPairedPc(pc: PairedPcEntity) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("pc_id", pc.pcId)
            put("pc_name", pc.pcName)
            put("primary_host", pc.primaryHost)
            put("hosts_json", json.encodeToString(pc.hosts))
            put("port", pc.port)
            put("cert_fingerprint", pc.certFingerprint)
            put("client_device_id", pc.clientDeviceId)
            put("bearer_token_enc", SecureTokenVault.encrypt(pc.bearerToken))
            put("paired_at", pc.pairedAt)
            put("last_seen_at", pc.lastSeenAt)
            put("is_active", if (pc.isActive) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("paired_pcs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _pairedPcs.value = readPairedPcsLocked()
    }

    @Synchronized
    fun removePairedPc(pcId: String) {
        ensureFlowsLoadedLocked()
        writableDatabase.delete("paired_pcs", "pc_id = ?", arrayOf(pcId))
        _pairedPcs.value = readPairedPcsLocked()
    }

    @Synchronized
    fun setPairedPcActive(pcId: String, active: Boolean) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("is_active", if (active) 1 else 0)
            if (active) put("last_seen_at", System.currentTimeMillis())
        }
        writableDatabase.update("paired_pcs", cv, "pc_id = ?", arrayOf(pcId))
        _pairedPcs.value = readPairedPcsLocked()
    }

    @Synchronized
    fun upsertManga(manga: AndroidMangaEntity) {
        ensureFlowsLoadedLocked()
        val existing = _mangaList.value.firstOrNull { it.mangaId == manga.mangaId }
        val merged = if (existing != null) {
            manga.copy(
                coverPath = manga.coverPath ?: existing.coverPath,
                categories = manga.categories.ifEmpty { existing.categories },
                isFavorite = manga.isFavorite || existing.isFavorite,
                description = manga.description ?: existing.description,
                authors = manga.authors.ifEmpty { existing.authors },
                tags = manga.tags.ifEmpty { existing.tags },
                addedAt = minOf(manga.addedAt, existing.addedAt)
            )
        } else manga
        writeMangaRowLocked(merged)
        _mangaList.value = readMangaListLocked()
    }

    @Synchronized
    fun upsertMangaAndChapter(manga: AndroidMangaEntity, chapter: AndroidChapterEntity?) {
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = _mangaList.value.firstOrNull { it.mangaId == manga.mangaId }
            val merged = if (existing != null) {
                manga.copy(
                    coverPath = manga.coverPath ?: existing.coverPath,
                    categories = manga.categories.ifEmpty { existing.categories },
                    isFavorite = manga.isFavorite || existing.isFavorite || manga.sourceName == "LOCAL_CBZ",
                    addedAt = minOf(manga.addedAt, existing.addedAt)
                )
            } else {
                manga.copy(isFavorite = manga.isFavorite || manga.sourceName == "LOCAL_CBZ")
            }
            writeMangaRowLocked(merged)
            if (chapter != null) {
                writeChapterRowLocked(chapter)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun saveOnlineChapters(manga: AndroidMangaEntity, chapters: List<AndroidChapterEntity>) {
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingManga = _mangaList.value.firstOrNull { it.mangaId == manga.mangaId }
            val mergedManga = if (existingManga != null) {
                manga.copy(
                    coverPath = existingManga.coverPath ?: manga.coverPath,
                    categories = existingManga.categories,
                    isFavorite = existingManga.isFavorite,
                    addedAt = existingManga.addedAt,
                    newChaptersCount = existingManga.newChaptersCount,
                    lastCheckedChapterCount = chapters.size.coerceAtLeast(existingManga.lastCheckedChapterCount)
                )
            } else manga
            writeMangaRowLocked(mergedManga)

            val existingById = _chaptersByManga.value[manga.mangaId].orEmpty().associateBy { it.chapterId }
            chapters.forEach { ch ->
                val prev = existingById[ch.chapterId]
                val preserved = if (prev != null && prev.cbzPath.isNotBlank()) {
                    ch.copy(
                        cbzPath = prev.cbzPath,
                        archiveSha256 = prev.archiveSha256,
                        fileSizeBytes = prev.fileSizeBytes,
                        pageCount = maxOf(ch.pageCount, prev.pageCount)
                    )
                } else ch
                writeChapterRowLocked(preserved)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun updateMangaMetadata(
        mangaId: Long,
        title: String,
        authors: List<String>,
        stateName: String?,
        tags: List<String>
    ): Boolean {
        ensureFlowsLoadedLocked()
        val existing = _mangaList.value.firstOrNull { it.mangaId == mangaId } ?: return false
        val cleanTitle = title.trim().ifBlank { existing.title }
        val updated = existing.copy(
            title = cleanTitle,
            authors = authors.map { it.trim() }.filter { it.isNotBlank() },
            stateName = stateName?.trim()?.takeIf { it.isNotBlank() },
            tags = tags.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
            updatedAt = System.currentTimeMillis()
        )
        writeMangaRowLocked(updated)
        _mangaList.value = readMangaListLocked()
        return true
    }

    @Synchronized
    fun toggleFavorite(manga: AndroidMangaEntity): Boolean {
        ensureFlowsLoadedLocked()
        val existing = _mangaList.value.firstOrNull { it.mangaId == manga.mangaId }
        val nextFav = !(existing?.isFavorite ?: manga.isFavorite)
        val target = (existing ?: manga).copy(isFavorite = nextFav, updatedAt = System.currentTimeMillis())
        writeMangaRowLocked(target)
        _mangaList.value = readMangaListLocked()
        return nextFav
    }

    @Synchronized
    fun setMangaCategories(mangaId: Long, categoryIds: List<String>) {
        ensureFlowsLoadedLocked()
        val existing = _mangaList.value.firstOrNull { it.mangaId == mangaId } ?: return
        writeMangaRowLocked(existing.copy(categories = categoryIds.distinct(), updatedAt = System.currentTimeMillis()))
        _mangaList.value = readMangaListLocked()
    }

    @Synchronized
    fun createCategory(name: String): FavoriteCategoryEntity? {
        ensureFlowsLoadedLocked()
        val clean = name.trim()
        if (clean.isBlank()) return null
        val cat = FavoriteCategoryEntity(
            id = "cat_${System.currentTimeMillis()}_${CompanionCrypto.generateSecureTokenHex(3)}",
            name = clean,
            sortOrder = (_categories.value.maxOfOrNull { it.sortOrder } ?: -1) + 1
        )
        val cv = ContentValues().apply {
            put("id", cat.id)
            put("name", cat.name)
            put("sort_order", cat.sortOrder)
        }
        writableDatabase.insertWithOnConflict("categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _categories.value = readCategoriesLocked()
        return cat
    }

    @Synchronized
    fun upsertCategory(cat: FavoriteCategoryEntity) {
        val cv = ContentValues().apply {
            put("id", cat.id)
            put("name", cat.name)
            put("sort_order", cat.sortOrder)
        }
        writableDatabase.insertWithOnConflict("categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _categories.value = readCategoriesLocked()
    }

    @Synchronized
    fun renameCategory(categoryId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isBlank()) return
        val cv = ContentValues().apply { put("name", clean) }
        writableDatabase.update("categories", cv, "id = ?", arrayOf(categoryId))
        _categories.value = readCategoriesLocked()
    }

    @Synchronized
    fun reorderCategories(orderedIds: List<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            orderedIds.forEachIndexed { idx, id ->
                val cv = ContentValues().apply { put("sort_order", idx) }
                db.update("categories", cv, "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _categories.value = readCategoriesLocked()
    }

    @Synchronized
    fun deleteCategory(categoryId: String) {
        ensureFlowsLoadedLocked()
        writableDatabase.delete("categories", "id = ?", arrayOf(categoryId))
        _mangaList.value.filter { categoryId in it.categories }.forEach { m ->
            writeMangaRowLocked(m.copy(categories = m.categories - categoryId))
        }
        _categories.value = readCategoriesLocked()
        _mangaList.value = readMangaListLocked()
    }

    @Synchronized
    fun deleteDownloadedChapter(mangaId: Long, chapterId: Long) {
        ensureFlowsLoadedLocked()
        val ch = _chaptersByManga.value[mangaId]?.firstOrNull { it.chapterId == chapterId } ?: return
        if (ch.cbzPath.isNotBlank()) {
            runCatching {
                val f = File(ch.cbzPath)
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            }
        }
        writeChapterRowLocked(ch.copy(cbzPath = "", archiveSha256 = "", fileSizeBytes = 0L))
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun deleteManga(mangaId: Long) {
        ensureFlowsLoadedLocked()
        val chs = _chaptersByManga.value[mangaId].orEmpty()
        chs.forEach { ch ->
            if (ch.cbzPath.isNotBlank()) {
                runCatching {
                    val f = File(ch.cbzPath)
                    if (f.isDirectory) f.deleteRecursively() else f.delete()
                }
            }
        }
        writableDatabase.delete("manga", "manga_id = ?", arrayOf(mangaId.toString()))
        writableDatabase.delete("history_entries", "manga_id = ?", arrayOf(mangaId.toString()))
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
        _historyEntries.value = readHistoryLocked()
    }

    @Synchronized
    fun findChapterBySha256(sha256: String): AndroidChapterEntity? {
        if (sha256.isBlank()) return null
        ensureFlowsLoadedLocked()
        return _chaptersByManga.value.values.flatten().firstOrNull {
            it.archiveSha256.equals(sha256, ignoreCase = true)
        }
    }

    @Synchronized
    fun recordReadingProgress(
        manga: AndroidMangaEntity,
        chapter: AndroidChapterEntity,
        pageIndex: Int,
        totalPages: Int,
        direction: AndroidReadingDirection,
        markChapterRead: Boolean = pageIndex >= (totalPages - 1).coerceAtLeast(0)
    ) {
        if (_settings.value.incognitoMode) return
        ensureFlowsLoadedLocked()
        val now = System.currentTimeMillis()
        val s = _settings.value
        val existingManga = _mangaList.value.firstOrNull { it.mangaId == manga.mangaId }
        if (existingManga == null) {
            writeMangaRowLocked(manga)
            _mangaList.value = readMangaListLocked()
        }

        val prevHist = _historyEntries.value.firstOrNull { it.mangaId == manga.mangaId }
        val readIds = (prevHist?.readChapterIds ?: emptySet()) +
            if (markChapterRead) setOf(chapter.chapterId) else emptySet()
        val clampedPage = pageIndex.coerceIn(0, (totalPages - 1).coerceAtLeast(0))

        val histCv = ContentValues().apply {
            put("manga_id", manga.mangaId)
            put("last_chapter_id", chapter.chapterId)
            put("last_chapter_title", chapter.title)
            put("last_chapter_number", chapter.number)
            put("last_page_index", clampedPage)
            put("total_pages", totalPages)
            put("read_chapter_ids_json", json.encodeToString(readIds.toList()))
            put("updated_at", now)
            put("is_deleted", 0)
        }
        writableDatabase.insertWithOnConflict("history_entries", null, histCv, SQLiteDatabase.CONFLICT_REPLACE)

        val existingProg = getProgressForManga(manga)
        val syncKeys = (existingProg?.readChapterKeys ?: emptySet()) +
            if (markChapterRead) setOf(chapter.syncKey) else emptySet()
        val progRecord = CompanionProgressRecord(
            syncKey = chapter.syncKey,
            seriesKey = manga.seriesKey,
            archiveSha256 = chapter.archiveSha256,
            mangaId = manga.mangaId,
            mangaTitle = manga.title,
            sourceName = manga.sourceName,
            mangaUrl = manga.url,
            publicUrl = manga.publicUrl,
            coverUrl = manga.remoteCoverUrl,
            authors = manga.authors,
            chapterId = chapter.chapterId,
            chapterNumber = chapter.number,
            chapterTitle = chapter.title,
            pageIndex = clampedPage,
            totalPages = totalPages,
            readingDirection = direction.name,
            isCompleted = markChapterRead && totalPages > 0,
            updatedAt = now,
            deviceId = s.deviceId,
            deviceName = s.deviceName,
            readChapterKeys = syncKeys,
            isDeleted = false
        )
        saveReadingProgress(progRecord, pendingSync = true)
        _historyEntries.value = readHistoryLocked()
    }

    @Synchronized
    fun markChaptersReadStatus(mangaId: Long, chapterIds: Set<Long>, read: Boolean) {
        if (chapterIds.isEmpty()) return
        ensureFlowsLoadedLocked()
        val manga = _mangaList.value.firstOrNull { it.mangaId == mangaId } ?: return
        val allChapters = _chaptersByManga.value[mangaId].orEmpty()
        val prevHist = _historyEntries.value.firstOrNull { it.mangaId == mangaId }
        val updatedIds = if (read) {
            (prevHist?.readChapterIds ?: emptySet()) + chapterIds
        } else {
            (prevHist?.readChapterIds ?: emptySet()) - chapterIds
        }
        val latestTarget = allChapters.firstOrNull { it.chapterId in chapterIds } ?: allChapters.firstOrNull()
        val cv = ContentValues().apply {
            put("manga_id", mangaId)
            put("last_chapter_id", prevHist?.lastChapterId ?: latestTarget?.chapterId ?: 0L)
            put("last_chapter_title", prevHist?.lastChapterTitle ?: latestTarget?.title.orEmpty())
            put("last_chapter_number", prevHist?.lastChapterNumber ?: latestTarget?.number ?: 0f)
            put("last_page_index", prevHist?.lastPageIndex ?: 0)
            put("total_pages", prevHist?.totalPages ?: 0)
            put("read_chapter_ids_json", json.encodeToString(updatedIds.toList()))
            put("updated_at", prevHist?.updatedAt ?: System.currentTimeMillis())
            put("is_deleted", 0)
        }
        writableDatabase.insertWithOnConflict("history_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

        getProgressForManga(manga)?.let { prog ->
            val targetKeys = allChapters.filter { it.chapterId in chapterIds }.map { it.syncKey }.toSet()
            val updatedKeys = if (read) prog.readChapterKeys + targetKeys else prog.readChapterKeys - targetKeys
            saveReadingProgress(prog.copy(readChapterKeys = updatedKeys, updatedAt = System.currentTimeMillis()))
        }
        _historyEntries.value = readHistoryLocked()
    }

    /**
     * Deletes selected history entries ONLY — strictly preserving favorites, downloaded chapters,
     * bookmarks, and manga metadata. Supports returning deleted rows for Undo.
     */
    @Synchronized
    fun deleteHistoryEntries(mangaIds: Set<Long>): List<HistoryEntryEntity> {
        if (mangaIds.isEmpty()) return emptyList()
        ensureFlowsLoadedLocked()
        val removed = _historyEntries.value.filter { it.mangaId in mangaIds }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            mangaIds.forEach { mId ->
                val cursor = db.rawQuery("SELECT 1 FROM history_entries WHERE manga_id = ?", arrayOf(mId.toString()))
                val exists = cursor.use { it.moveToFirst() }
                if (exists) {
                    db.execSQL(
                        "UPDATE history_entries SET is_deleted = 1, updated_at = ? WHERE manga_id = ?",
                        arrayOf(now.toString(), mId.toString())
                    )
                } else {
                    val tombCv = ContentValues().apply {
                        put("manga_id", mId)
                        put("last_chapter_id", 0L)
                        put("last_chapter_title", "")
                        put("last_chapter_number", 0f)
                        put("last_page_index", 0)
                        put("total_pages", 0)
                        put("read_chapter_ids_json", "[]")
                        put("updated_at", now)
                        put("is_deleted", 1)
                    }
                    db.insertWithOnConflict("history_entries", null, tombCv, SQLiteDatabase.CONFLICT_REPLACE)
                }

                val matchingKeys = mutableListOf<Pair<String, CompanionProgressRecord>>()
                db.rawQuery(
                    "SELECT series_key, record_json FROM reading_progress WHERE manga_id = ?",
                    arrayOf(mId.toString())
                ).use { pc ->
                    while (pc.moveToNext()) {
                        val sKey = pc.getString(0)
                        val rec = runCatching { json.decodeFromString<CompanionProgressRecord>(pc.getString(1)) }.getOrNull()
                        if (rec != null) matchingKeys.add(sKey to rec)
                    }
                }
                _mangaList.value.firstOrNull { it.mangaId == mId }?.seriesKey?.takeIf { it.isNotBlank() }?.let { sKey ->
                    val existing = _progressBySeriesKey.value[sKey]
                    if (existing != null && matchingKeys.none { it.first == sKey }) {
                        matchingKeys.add(sKey to existing)
                    }
                }
                var wroteProgressTomb = false
                matchingKeys.forEach { (sKey, existing) ->
                    val tomb = existing.copy(isDeleted = true, updatedAt = now)
                    val cv = ContentValues().apply {
                        put("series_key", sKey)
                        put("manga_id", mId)
                        put("record_json", json.encodeToString(tomb))
                        put("updated_at", now)
                        put("pending_sync", 1)
                    }
                    db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    wroteProgressTomb = true
                }
                if (!wroteProgressTomb) {
                    val mEntity = _mangaList.value.firstOrNull { it.mangaId == mId }
                    val sKey = mEntity?.seriesKey?.takeIf { it.isNotBlank() } ?: "online-series:${mEntity?.sourceName ?: "UNKNOWN"}:$mId"
                    val s = _settings.value
                    val tomb = CompanionProgressRecord(
                        syncKey = "deleted:$mId",
                        seriesKey = sKey,
                        mangaId = mId,
                        mangaTitle = mEntity?.title.orEmpty(),
                        sourceName = mEntity?.sourceName.orEmpty(),
                        chapterId = 0L,
                        updatedAt = now,
                        deviceId = s.deviceId,
                        deviceName = s.deviceName,
                        isDeleted = true
                    )
                    val cv = ContentValues().apply {
                        put("series_key", sKey)
                        put("manga_id", mId)
                        put("record_json", json.encodeToString(tomb))
                        put("updated_at", now)
                        put("pending_sync", 1)
                    }
                    db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _historyEntries.value = readHistoryLocked()
        _progressBySeriesKey.value = readProgressMapLocked()
        return removed
    }

    @Synchronized
    fun clearAllHistory(): List<HistoryEntryEntity> =
        deleteHistoryEntries(_historyEntries.value.map { it.mangaId }.toSet())

    @Synchronized
    fun restoreHistoryEntries(entries: List<HistoryEntryEntity>) {
        if (entries.isEmpty()) return
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            entries.forEach { e ->
                val cv = ContentValues().apply {
                    put("manga_id", e.mangaId)
                    put("last_chapter_id", e.lastChapterId)
                    put("last_chapter_title", e.lastChapterTitle)
                    put("last_chapter_number", e.lastChapterNumber)
                    put("last_page_index", e.lastPageIndex)
                    put("total_pages", e.totalPages)
                    put("read_chapter_ids_json", json.encodeToString(e.readChapterIds.toList()))
                    put("updated_at", e.updatedAt)
                    put("is_deleted", 0)
                }
                db.insertWithOnConflict("history_entries", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                // Restore any deleted tombstone in reading_progress so sync doesn't re-delete it
                db.rawQuery(
                    "SELECT series_key, record_json FROM reading_progress WHERE manga_id = ?",
                    arrayOf(e.mangaId.toString())
                ).use { pc ->
                    while (pc.moveToNext()) {
                        val sKey = pc.getString(0)
                        val rec = runCatching { json.decodeFromString<CompanionProgressRecord>(pc.getString(1)) }.getOrNull()
                        if (rec != null && rec.isDeleted) {
                            val restored = rec.copy(isDeleted = false, updatedAt = now)
                            val pCv = ContentValues().apply {
                                put("series_key", sKey)
                                put("manga_id", e.mangaId)
                                put("record_json", json.encodeToString(restored))
                                put("updated_at", now)
                                put("pending_sync", 1)
                            }
                            db.insertWithOnConflict("reading_progress", null, pCv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _historyEntries.value = readHistoryLocked()
        _progressBySeriesKey.value = readProgressMapLocked()
    }

    @Synchronized
    fun saveReadingProgress(record: CompanionProgressRecord, pendingSync: Boolean = true) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("series_key", record.seriesKey)
            put("manga_id", record.mangaId)
            put("record_json", json.encodeToString(record))
            put("updated_at", record.updatedAt)
            put("pending_sync", if (pendingSync) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _progressBySeriesKey.value = readProgressMapLocked()
    }

    @Synchronized
    fun applyMergedSyncResults(
        mergedRecords: List<CompanionProgressRecord>,
        remoteBookmarks: List<CompanionBookmarkDto>,
        remoteConflicts: List<SyncConflictRecord>
    ) {
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        db.beginTransaction()
        try {
            mergedRecords.forEach { rec ->
                val localMatch = findLocalMangaMatchLocked(rec)
                val resolvedMangaId = localMatch?.mangaId ?: rec.mangaId
                val resolvedChapterId = resolveLocalChapterIdLocked(resolvedMangaId, rec)

                // Check raw SQLite history row (including is_deleted=1 tombstones!) so sync NEVER resurrects deleted entries
                var localHistDeleted = false
                var localHistUpdatedAt = 0L
                var existingReadIdsJson = "[]"
                var hasHistRow = false
                db.rawQuery(
                    "SELECT is_deleted, updated_at, read_chapter_ids_json FROM history_entries WHERE manga_id = ?",
                    arrayOf(resolvedMangaId.toString())
                ).use { hc ->
                    if (hc.moveToFirst()) {
                        hasHistRow = true
                        localHistDeleted = hc.getInt(0) == 1
                        localHistUpdatedAt = hc.getLong(1)
                        existingReadIdsJson = hc.getString(2)
                    }
                }

                val localTombstoneNewer = localHistDeleted && localHistUpdatedAt >= rec.updatedAt
                val adjusted = if (localTombstoneNewer && !rec.isDeleted) {
                    rec.copy(mangaId = resolvedMangaId, chapterId = resolvedChapterId, isDeleted = true, updatedAt = localHistUpdatedAt)
                } else {
                    rec.copy(mangaId = resolvedMangaId, chapterId = resolvedChapterId)
                }

                val cv = ContentValues().apply {
                    put("series_key", adjusted.seriesKey)
                    put("manga_id", adjusted.mangaId)
                    put("record_json", json.encodeToString(adjusted))
                    put("updated_at", adjusted.updatedAt)
                    put("pending_sync", if (localTombstoneNewer) 1 else 0)
                }
                db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

                if (adjusted.isDeleted) {
                    if (hasHistRow) {
                        db.execSQL(
                            "UPDATE history_entries SET is_deleted = 1, updated_at = ? WHERE manga_id = ?",
                            arrayOf(adjusted.updatedAt.toString(), resolvedMangaId.toString())
                        )
                    }
                } else {
                    val mId = resolvedMangaId
                    val prevHist = _historyEntries.value.firstOrNull { it.mangaId == mId }
                    if ((!hasHistRow || (!localHistDeleted && adjusted.updatedAt >= localHistUpdatedAt) || (localHistDeleted && adjusted.updatedAt > localHistUpdatedAt))) {
                        val hCv = ContentValues().apply {
                            put("manga_id", mId)
                            put("last_chapter_id", adjusted.chapterId)
                            put("last_chapter_title", adjusted.chapterTitle)
                            put("last_chapter_number", adjusted.chapterNumber)
                            put("last_page_index", adjusted.pageIndex)
                            put("total_pages", adjusted.totalPages)
                            put("read_chapter_ids_json", existingReadIdsJson)
                            put("updated_at", adjusted.updatedAt)
                            put("is_deleted", 0)
                        }
                        db.insertWithOnConflict("history_entries", null, hCv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    if (localMatch == null) {
                        writeMangaRowLocked(
                            AndroidMangaEntity(
                                mangaId = resolvedMangaId,
                                seriesKey = adjusted.seriesKey,
                                title = adjusted.mangaTitle,
                                authors = adjusted.authors,
                                sourceName = adjusted.sourceName,
                                url = adjusted.mangaUrl,
                                publicUrl = adjusted.publicUrl,
                                remoteCoverUrl = adjusted.coverUrl
                            )
                        )
                    }
                }
            }

            remoteBookmarks.forEach { bm ->
                val cv = ContentValues().apply {
                    put("id", bm.id)
                    put("manga_id", bm.mangaId)
                    put("payload_json", json.encodeToString(bm))
                    put("created_at", bm.createdAt)
                }
                db.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            remoteConflicts.filter { !it.resolved }.forEach { conflict ->
                val cv = ContentValues().apply {
                    put("conflict_id", conflict.conflictId)
                    put("series_key", conflict.seriesKey)
                    put("payload_json", json.encodeToString(conflict))
                    put("detected_at", conflict.detectedAt)
                    put("resolved", 0)
                }
                db.insertWithOnConflict("sync_conflicts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        reloadAllFlowsLocked()
    }

    @Synchronized
    fun resolveConflict(conflictId: String, useRemote: Boolean) {
        ensureFlowsLoadedLocked()
        val conflict = _conflicts.value.find { it.conflictId == conflictId } ?: return
        val chosen = (if (useRemote) conflict.remoteRecord else conflict.localRecord).copy(
            updatedAt = System.currentTimeMillis()
        )
        val db = writableDatabase
        db.beginTransaction()
        try {
            val resolvedCv = ContentValues().apply { put("resolved", 1) }
            db.update("sync_conflicts", resolvedCv, "conflict_id = ?", arrayOf(conflictId))
            val progCv = ContentValues().apply {
                put("series_key", chosen.seriesKey)
                put("manga_id", chosen.mangaId)
                put("record_json", json.encodeToString(chosen))
                put("updated_at", chosen.updatedAt)
                put("pending_sync", 1)
            }
            db.insertWithOnConflict("reading_progress", null, progCv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _progressBySeriesKey.value = readProgressMapLocked()
        _conflicts.value = readConflictsLocked()
    }

    @Synchronized
    fun toggleBookmark(bm: CompanionBookmarkDto): Boolean {
        ensureFlowsLoadedLocked()
        val exists = _bookmarks.value.any { it.id == bm.id }
        if (exists) {
            writableDatabase.delete("bookmarks", "id = ?", arrayOf(bm.id))
        } else {
            val cv = ContentValues().apply {
                put("id", bm.id)
                put("manga_id", bm.mangaId)
                put("payload_json", json.encodeToString(bm))
                put("created_at", bm.createdAt)
            }
            writableDatabase.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        _bookmarks.value = readBookmarksLocked()
        return !exists
    }

    @Synchronized
    fun recordUpdateFeedItem(item: UpdateFeedItemEntity, mangaNewCount: Int, totalCount: Int) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("id", item.id)
            put("manga_id", item.mangaId)
            put("manga_title", item.mangaTitle)
            put("cover_url", item.coverUrl)
            put("source_name", item.sourceName)
            put("new_chapters_count", item.newChaptersCount)
            put("latest_chapter_title", item.latestChapterTitle)
            put("found_at", item.foundAt)
        }
        writableDatabase.insertWithOnConflict("update_feed", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _mangaList.value.firstOrNull { it.mangaId == item.mangaId }?.let { m ->
            writeMangaRowLocked(m.copy(newChaptersCount = mangaNewCount, lastCheckedChapterCount = totalCount))
        }
        _updatesFeed.value = readUpdatesFeedLocked()
        _mangaList.value = readMangaListLocked()
    }

    @Synchronized
    fun clearUpdatesFeed() {
        ensureFlowsLoadedLocked()
        writableDatabase.delete("update_feed", null, null)
        writableDatabase.execSQL("UPDATE manga SET new_chapters_count = 0")
        _updatesFeed.value = emptyList()
        _mangaList.value = readMangaListLocked()
    }

    @Synchronized
    fun upsertDownloadTask(task: DownloadTaskEntity) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("task_id", task.taskId)
            put("manga_id", task.mangaId)
            put("chapter_id", task.chapterId)
            put("payload_json", json.encodeToString(task))
            put("updated_at", task.updatedAt)
        }
        writableDatabase.insertWithOnConflict("download_tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _downloadTasks.value = readDownloadTasksLocked()
    }

    @Synchronized
    fun upsertDownloadTasksBatch(tasks: List<DownloadTaskEntity>) {
        if (tasks.isEmpty()) return
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        db.beginTransaction()
        try {
            tasks.forEach { task ->
                val cv = ContentValues().apply {
                    put("task_id", task.taskId)
                    put("manga_id", task.mangaId)
                    put("chapter_id", task.chapterId)
                    put("payload_json", json.encodeToString(task))
                    put("updated_at", task.updatedAt)
                }
                db.insertWithOnConflict("download_tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _downloadTasks.value = readDownloadTasksLocked()
    }

    @Synchronized
    fun updateDownloadTaskIfPresent(task: DownloadTaskEntity): Boolean {
        val exists = readableDatabase.rawQuery(
            "SELECT 1 FROM download_tasks WHERE task_id = ?",
            arrayOf(task.taskId)
        ).use { it.moveToFirst() }
        if (!exists) return false
        upsertDownloadTask(task)
        return true
    }

    @Synchronized
    fun batchUpdateDownloadTaskStates(
        taskIds: Set<String>,
        newState: String,
        errorMessage: String? = null
    ) {
        if (taskIds.isEmpty()) return
        ensureFlowsLoadedLocked()
        val now = System.currentTimeMillis()
        val currentMap = _downloadTasks.value.associateBy { it.taskId }
        val db = writableDatabase
        db.beginTransaction()
        try {
            taskIds.forEach { id ->
                val prev = currentMap[id] ?: return@forEach
                val updated = prev.copy(
                    state = newState,
                    speedBytesPerSec = 0L,
                    errorMessage = errorMessage,
                    updatedAt = now
                )
                val cv = ContentValues().apply {
                    put("task_id", updated.taskId)
                    put("manga_id", updated.mangaId)
                    put("chapter_id", updated.chapterId)
                    put("payload_json", json.encodeToString(updated))
                    put("updated_at", updated.updatedAt)
                }
                db.insertWithOnConflict("download_tasks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _downloadTasks.value = readDownloadTasksLocked()
    }

    @Synchronized
    fun removeDownloadTasks(taskIds: Set<String>) {
        if (taskIds.isEmpty()) return
        ensureFlowsLoadedLocked()
        val db = writableDatabase
        db.beginTransaction()
        try {
            taskIds.forEach { db.delete("download_tasks", "task_id = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _downloadTasks.value = readDownloadTasksLocked()
    }

    @Synchronized
    fun savePerMangaReaderPrefs(prefs: PerMangaReaderPrefs) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("manga_id", prefs.mangaId)
            put("payload_json", json.encodeToString(prefs))
        }
        writableDatabase.insertWithOnConflict("per_manga_reader_prefs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _perMangaPrefs.value = readPerMangaPrefsLocked()
    }

    @Synchronized
    fun upsertTransfer(item: AndroidTransferEntity) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("transfer_id", item.transferId)
            put("payload_json", json.encodeToString(item))
            put("updated_at", item.updatedAt)
        }
        writableDatabase.insertWithOnConflict("transfers", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _transfers.value = readTransfersLocked()
    }

    @Synchronized
    fun clearFinishedTransfers() {
        ensureFlowsLoadedLocked()
        val active = _transfers.value.filter {
            it.state !in setOf("COMPLETED", "FAILED", "CANCELLED", "SKIPPED")
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("transfers", null, null)
            active.forEach { item ->
                val cv = ContentValues().apply {
                    put("transfer_id", item.transferId)
                    put("payload_json", json.encodeToString(item))
                    put("updated_at", item.updatedAt)
                }
                db.insert("transfers", null, cv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _transfers.value = readTransfersLocked()
    }

    @Synchronized
    fun markChapterHasColorizedLayer(mangaId: Long, chapterId: Long, hasLayer: Boolean = true) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("has_colorized_layer", if (hasLayer) 1 else 0)
        }
        writableDatabase.update("chapters", cv, "manga_id = ? AND chapter_id = ?", arrayOf(mangaId.toString(), chapterId.toString()))
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun saveColorizedPageRecord(record: AndroidColorizedPageRecord) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("id", record.id)
            put("page_key", record.pageKey)
            put("model_id", record.modelId)
            put("preset_name", record.presetName)
            put("style_name", record.styleName)
            put("output_path", record.outputPath)
            put("created_at", record.createdAt)
        }
        writableDatabase.insertWithOnConflict("colorized_pages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _colorizedPages.value = readColorizedPagesLocked()
    }

    @Synchronized
    fun clearColorizationCacheFiles() {
        _colorizedPages.value.values.flatten().forEach { rec ->
            runCatching { File(rec.outputPath).delete() }
        }
        writableDatabase.delete("colorized_pages", null, null)
        _colorizedPages.value = emptyMap()
    }

    @Synchronized
    fun saveTranslatedPageRecord(record: AndroidTranslatedPageRecord) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("id", record.id)
            put("page_key", record.pageKey)
            put("manga_id", record.mangaId)
            put("chapter_id", record.chapterId)
            put("page_index", record.pageIndex)
            put("content_sha256", record.contentSha256)
            put("detected_language", record.detectedLanguage)
            put("target_language", record.targetLanguage)
            put("ocr_model_id", record.ocrModelId)
            put("translation_provider_id", record.translationProviderId)
            put("inpaint_model_id", record.inpaintModelId)
            put("inpainting_applied", if (record.inpaintingApplied) 1 else 0)
            put("translated_path", record.translatedPath)
            put("inpainted_path", record.inpaintedPath)
            put("metadata_json_path", record.metadataJsonPath)
            put("block_count", record.blockCount)
            put("processing_ms", record.processingMs)
            put("created_at", record.createdAt)
        }
        writableDatabase.insertWithOnConflict("translated_pages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _translatedPages.value = readTranslatedPagesLocked()
    }

    @Synchronized
    fun deleteTranslatedChapterRecords(chapterId: Long) {
        ensureFlowsLoadedLocked()
        val matches = _translatedPages.value.values.filter { it.chapterId == chapterId }
        matches.forEach { rec ->
            if (rec.translatedPath.isNotBlank()) runCatching { File(rec.translatedPath).delete() }
            if (rec.inpaintedPath.isNotBlank()) runCatching { File(rec.inpaintedPath).delete() }
            if (rec.metadataJsonPath.isNotBlank()) runCatching { File(rec.metadataJsonPath).delete() }
        }
        writableDatabase.delete("translated_pages", "chapter_id = ?", arrayOf(chapterId.toString()))
        _translatedPages.value = readTranslatedPagesLocked()
    }

    @Synchronized
    fun clearTranslatedPageRecords() {
        _translatedPages.value.values.forEach { rec ->
            if (rec.translatedPath.isNotBlank()) runCatching { File(rec.translatedPath).delete() }
            if (rec.inpaintedPath.isNotBlank()) runCatching { File(rec.inpaintedPath).delete() }
            if (rec.metadataJsonPath.isNotBlank()) runCatching { File(rec.metadataJsonPath).delete() }
        }
        writableDatabase.delete("translated_pages", null, null)
        _translatedPages.value = emptyMap()
    }

    @Synchronized
    fun saveTranslationSecret(secretKey: String, plainValue: String) {
        if (plainValue.isBlank()) {
            writableDatabase.delete("translation_secrets", "secret_key = ?", arrayOf(secretKey))
            return
        }
        val cv = ContentValues().apply {
            put("secret_key", secretKey)
            put("encrypted_val", SecureTokenVault.encrypt(plainValue))
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("translation_secrets", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun loadTranslationSecret(secretKey: String): String {
        readableDatabase.rawQuery(
            "SELECT encrypted_val FROM translation_secrets WHERE secret_key = ?",
            arrayOf(secretKey)
        ).use { c ->
            if (c.moveToFirst()) return SecureTokenVault.decrypt(c.getString(0))
        }
        return ""
    }

    @Synchronized
    fun saveHostCookies(host: String, cookies: List<StoredCookieRecord>, userAgent: String = "") {
        val cv = ContentValues().apply {
            put("host", host.lowercase())
            put("cookies_json", json.encodeToString(cookies))
            put("user_agent", userAgent)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("source_cookies", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun loadHostCookies(host: String): Pair<List<StoredCookieRecord>, String> {
        readableDatabase.rawQuery(
            "SELECT cookies_json, user_agent FROM source_cookies WHERE host = ?",
            arrayOf(host.lowercase())
        ).use { c ->
            if (c.moveToFirst()) {
                val list = runCatching { json.decodeFromString<List<StoredCookieRecord>>(c.getString(0)) }
                    .getOrDefault(emptyList())
                return list to c.getString(1)
            }
        }
        return emptyList<StoredCookieRecord>() to ""
    }

    @Synchronized
    fun clearSourceCookies() {
        writableDatabase.delete("source_cookies", null, null)
    }

    fun getProgressForManga(manga: AndroidMangaEntity): CompanionProgressRecord? {
        awaitInitialLoad()
        val map = _progressBySeriesKey.value
        return map[manga.seriesKey]
            ?: map.values.firstOrNull { it.mangaId == manga.mangaId }
            ?: map.values.firstOrNull { it.mangaTitle.equals(manga.title, ignoreCase = true) }
    }

    @Synchronized
    fun exportBackupJson(): String {
        ensureFlowsLoadedLocked()
        val archive = AndroidBackupArchive(
            settings = _settings.value,
            manga = _mangaList.value,
            categories = _categories.value,
            progress = _progressBySeriesKey.value.values.toList(),
            perMangaPrefs = _perMangaPrefs.value.values.toList(),
            updatesFeed = _updatesFeed.value
        )
        return json.encodeToString(archive)
    }

    @Synchronized
    fun exportBackupBkZip(outFile: File) {
        ZipOutputStream(outFile.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("kotatsu_android_backup.json"))
            zos.write(exportBackupJson().toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    @Synchronized
    fun importBackupRaw(bytes: ByteArray): Result<Int> = runCatching {
        ensureFlowsLoadedLocked()
        val rawJson = if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
            var extracted: String? = null
            ZipInputStream(bytes.inputStream()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && !entry.name.contains("..") && entry.name.endsWith(".json", ignoreCase = true)) {
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            total += n
                            require(total <= 64L * 1024L * 1024L) { "Backup JSON exceeds 64 MB limit" }
                            out.write(buf, 0, n)
                        }
                        extracted = out.toString(Charsets.UTF_8.name())
                        break
                    }
                    entry = zis.nextEntry
                }
            }
            extracted ?: error("No JSON backup payload inside .zip archive")
        } else {
            bytes.toString(Charsets.UTF_8)
        }

        val parsed = json.decodeFromString<AndroidBackupArchive>(rawJson)
        val db = writableDatabase
        db.beginTransaction()
        try {
            parsed.categories.forEach { cat ->
                val cv = ContentValues().apply {
                    put("id", cat.id)
                    put("name", cat.name)
                    put("sort_order", cat.sortOrder)
                }
                db.insertWithOnConflict("categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            parsed.manga.forEach { writeMangaRowLocked(it) }
            parsed.perMangaPrefs.forEach { prefs ->
                val cv = ContentValues().apply {
                    put("manga_id", prefs.mangaId)
                    put("payload_json", json.encodeToString(prefs))
                }
                db.insertWithOnConflict("per_manga_reader_prefs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val merged = CompanionSyncMerger.mergeProgress(
                _progressBySeriesKey.value.values.toList(),
                parsed.progress
            )
            merged.merged.forEach { rec ->
                val cv = ContentValues().apply {
                    put("series_key", rec.seriesKey)
                    put("manga_id", rec.mangaId)
                    put("record_json", json.encodeToString(rec))
                    put("updated_at", rec.updatedAt)
                    put("pending_sync", 1)
                }
                db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        reloadAllFlowsLocked()
        parsed.manga.size
    }

    @Synchronized
    fun exportEncryptedSyncBundle(secret: String, includeCloudAuth: Boolean = true): CompanionEncryptedBundleDto {
        ensureFlowsLoadedLocked()
        val s = _settings.value
        val syncReq = CompanionSyncRequest(
            deviceId = s.deviceId,
            deviceName = s.deviceName,
            records = _progressBySeriesKey.value.values.toList(),
            bookmarks = _bookmarks.value
        )
        val cloudToken = if (includeCloudAuth) loadTranslationSecret(SECRET_CLOUD_SYNC_TOKEN) else ""
        val payloadObj = buildJsonObject {
            put("sync", json.parseToJsonElement(json.encodeToString(syncReq)))
            put("backupJson", exportBackupJson())
            if (cloudToken.isNotBlank()) {
                put("cloudServerUrl", s.cloudSyncServerUrl)
                put("cloudEmail", s.cloudSyncEmail)
                put("cloudToken", cloudToken)
            }
        }.toString()
        val encrypted = CompanionCrypto.encryptAesGcm(payloadObj.toByteArray(Charsets.UTF_8), secret)
        return CompanionEncryptedBundleDto(
            senderDeviceId = s.deviceId,
            senderDeviceName = s.deviceName,
            accountEmail = if (includeCloudAuth) s.cloudSyncEmail else "",
            syncServerUrl = if (includeCloudAuth) s.cloudSyncServerUrl else "",
            encryptedPayloadBase64 = android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP)
        )
    }

    @Synchronized
    fun importEncryptedSyncBundle(bundle: CompanionEncryptedBundleDto, secret: String): Result<Int> = runCatching {
        val raw = android.util.Base64.decode(bundle.encryptedPayloadBase64, android.util.Base64.DEFAULT)
        val plain = CompanionCrypto.decryptAesGcm(raw, secret).toString(Charsets.UTF_8)
        val root = json.parseToJsonElement(plain).jsonObject
        var count = 0
        root["backupJson"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { bkJson ->
            importBackupRaw(bkJson.toByteArray(Charsets.UTF_8)).getOrNull()?.let { count += it }
        }
        root["sync"]?.let { syncEl ->
            val syncReq = json.decodeFromString<CompanionSyncRequest>(syncEl.toString())
            applyMergedSyncResults(
                mergedRecords = syncReq.records,
                remoteBookmarks = syncReq.bookmarks,
                remoteConflicts = emptyList()
            )
            count = maxOf(count, syncReq.records.size)
        }
        val cloudToken = root["cloudToken"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val cloudUrl = root["cloudServerUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val cloudEmail = root["cloudEmail"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (cloudToken.isNotBlank() && loadTranslationSecret(SECRET_CLOUD_SYNC_TOKEN).isBlank()) {
            saveTranslationSecret(SECRET_CLOUD_SYNC_TOKEN, cloudToken)
            updateSettings(
                _settings.value.copy(
                    cloudSyncEnabled = true,
                    cloudSyncServerUrl = cloudUrl.ifBlank { _settings.value.cloudSyncServerUrl },
                    cloudSyncEmail = cloudEmail.ifBlank { _settings.value.cloudSyncEmail }
                )
            )
        }
        count
    }

    private fun reloadAllFlowsLocked() {
        _pairedPcs.value = readPairedPcsLocked()
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
        _progressBySeriesKey.value = readProgressMapLocked()
        _historyEntries.value = readHistoryLocked()
        _categories.value = readCategoriesLocked()
        _updatesFeed.value = readUpdatesFeedLocked()
        _downloadTasks.value = readDownloadTasksLocked()
        _perMangaPrefs.value = readPerMangaPrefsLocked()
        _bookmarks.value = readBookmarksLocked()
        _transfers.value = readTransfersLocked()
        _conflicts.value = readConflictsLocked()
        _colorizedPages.value = readColorizedPagesLocked()
        _translatedPages.value = readTranslatedPagesLocked()
        _readingActivity.value = readReadingActivityLocked()
        _trackerLinks.value = readTrackerLinksLocked()
    }

    private fun writeMangaRowLocked(manga: AndroidMangaEntity) {
        val cv = ContentValues().apply {
            put("manga_id", manga.mangaId)
            put("series_key", manga.seriesKey)
            put("title", manga.title)
            put("alt_titles_json", json.encodeToString(manga.altTitles))
            put("authors_json", json.encodeToString(manga.authors))
            put("source_name", manga.sourceName)
            put("url", manga.url)
            put("public_url", manga.publicUrl)
            put("cover_path", manga.coverPath)
            put("categories_json", json.encodeToString(manga.categories))
            put("added_at", manga.addedAt)
            put("updated_at", manga.updatedAt)
            put("remote_cover_url", manga.remoteCoverUrl)
            put("description", manga.description)
            put("tags_json", json.encodeToString(manga.tags))
            put("state_name", manga.stateName)
            put("rating", manga.rating)
            put("is_nsfw", if (manga.isNsfw) 1 else 0)
            put("is_favorite", if (manga.isFavorite) 1 else 0)
            put("new_chapters_count", manga.newChaptersCount)
            put("last_checked_chapter_count", manga.lastCheckedChapterCount)
        }
        val updated = writableDatabase.update("manga", cv, "manga_id = ?", arrayOf(manga.mangaId.toString()))
        if (updated == 0) {
            writableDatabase.insertOrThrow("manga", null, cv)
        }
    }

    private fun writeChapterRowLocked(chapter: AndroidChapterEntity) {
        val cv = ContentValues().apply {
            put("chapter_id", chapter.chapterId)
            put("manga_id", chapter.mangaId)
            put("sync_key", chapter.syncKey)
            put("title", chapter.title)
            put("number", chapter.number)
            put("volume", chapter.volume)
            put("branch", chapter.branch)
            put("page_count", chapter.pageCount)
            put("cbz_path", chapter.cbzPath)
            put("archive_sha256", chapter.archiveSha256)
            put("file_size_bytes", chapter.fileSizeBytes)
            put("added_at", chapter.addedAt)
            put("url", chapter.url)
            put("scanlator", chapter.scanlator)
            put("upload_date", chapter.uploadDate)
            put("source_name", chapter.sourceName)
            put("has_colorized_layer", if (chapter.hasColorizedLayer) 1 else 0)
        }
        val updated = writableDatabase.update("chapters", cv, "chapter_id = ?", arrayOf(chapter.chapterId.toString()))
        if (updated == 0) {
            writableDatabase.insertOrThrow("chapters", null, cv)
        }
    }

    private fun readSettingsLocked(): AndroidSettings {
        readableDatabase.rawQuery("SELECT v FROM kv_settings WHERE k = 'app_settings'", null).use { c ->
            if (c.moveToFirst()) {
                val raw = c.getString(0)
                return runCatching { json.decodeFromString<AndroidSettings>(raw) }.getOrDefault(AndroidSettings())
            }
        }
        return AndroidSettings()
    }

    private fun writeSettingsLocked(s: AndroidSettings) {
        val cv = ContentValues().apply {
            put("k", "app_settings")
            put("v", json.encodeToString(s))
        }
        writableDatabase.insertWithOnConflict("kv_settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun readPairedPcsLocked(): List<PairedPcEntity> {
        val out = mutableListOf<PairedPcEntity>()
        readableDatabase.rawQuery("SELECT * FROM paired_pcs ORDER BY last_seen_at DESC", null).use { c ->
            while (c.moveToNext()) {
                val hosts = runCatching { json.decodeFromString<List<String>>(c.getString(3)) }.getOrDefault(emptyList())
                out.add(
                    PairedPcEntity(
                        pcId = c.getString(0),
                        pcName = c.getString(1),
                        primaryHost = c.getString(2),
                        hosts = hosts,
                        port = c.getInt(4),
                        certFingerprint = c.getString(5),
                        clientDeviceId = c.getString(6),
                        bearerToken = SecureTokenVault.decrypt(c.getString(7)),
                        pairedAt = c.getLong(8),
                        lastSeenAt = c.getLong(9),
                        isActive = c.getInt(10) == 1
                    )
                )
            }
        }
        return out
    }

    private fun readMangaListLocked(): List<AndroidMangaEntity> {
        val out = mutableListOf<AndroidMangaEntity>()
        readableDatabase.rawQuery(
            """
            SELECT manga_id, series_key, title, alt_titles_json, authors_json, source_name, url, public_url,
                   cover_path, categories_json, added_at, updated_at, remote_cover_url, description,
                   tags_json, state_name, rating, is_nsfw, is_favorite, new_chapters_count, last_checked_chapter_count
            FROM manga ORDER BY updated_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AndroidMangaEntity(
                        mangaId = c.getLong(0),
                        seriesKey = c.getString(1),
                        title = c.getString(2),
                        altTitles = runCatching { json.decodeFromString<List<String>>(c.getString(3)) }.getOrDefault(emptyList()),
                        authors = runCatching { json.decodeFromString<List<String>>(c.getString(4)) }.getOrDefault(emptyList()),
                        sourceName = c.getString(5),
                        url = c.getString(6),
                        publicUrl = c.getString(7),
                        coverPath = c.getString(8),
                        categories = runCatching { json.decodeFromString<List<String>>(c.getString(9)) }.getOrDefault(emptyList()),
                        addedAt = c.getLong(10),
                        updatedAt = c.getLong(11),
                        remoteCoverUrl = c.getString(12),
                        description = c.getString(13),
                        tags = runCatching { json.decodeFromString<List<String>>(c.getString(14)) }.getOrDefault(emptyList()),
                        stateName = c.getString(15),
                        rating = c.getFloat(16),
                        isNsfw = c.getInt(17) == 1,
                        isFavorite = c.getInt(18) == 1,
                        newChaptersCount = c.getInt(19),
                        lastCheckedChapterCount = c.getInt(20)
                    )
                )
            }
        }
        return out
    }

    private fun readChaptersMapLocked(): Map<Long, List<AndroidChapterEntity>> {
        val map = LinkedHashMap<Long, MutableList<AndroidChapterEntity>>()
        readableDatabase.rawQuery(
            """
            SELECT chapter_id, manga_id, sync_key, title, number, volume, branch, page_count,
                   cbz_path, archive_sha256, file_size_bytes, added_at, url, scanlator, upload_date, source_name,
                   has_colorized_layer
            FROM chapters ORDER BY number ASC, chapter_id ASC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val ch = AndroidChapterEntity(
                    chapterId = c.getLong(0),
                    mangaId = c.getLong(1),
                    syncKey = c.getString(2),
                    title = c.getString(3),
                    number = c.getFloat(4),
                    volume = c.getInt(5),
                    branch = c.getString(6),
                    pageCount = c.getInt(7),
                    cbzPath = c.getString(8),
                    archiveSha256 = c.getString(9),
                    fileSizeBytes = c.getLong(10),
                    addedAt = c.getLong(11),
                    url = c.getString(12),
                    scanlator = c.getString(13),
                    uploadDate = c.getLong(14),
                    sourceName = c.getString(15),
                    hasColorizedLayer = c.getInt(16) == 1
                )
                map.getOrPut(ch.mangaId) { mutableListOf() }.add(ch)
            }
        }
        return map
    }

    private fun readProgressMapLocked(): Map<String, CompanionProgressRecord> {
        val map = LinkedHashMap<String, CompanionProgressRecord>()
        readableDatabase.rawQuery("SELECT series_key, record_json FROM reading_progress ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                val rec = runCatching { json.decodeFromString<CompanionProgressRecord>(c.getString(1)) }.getOrNull()
                if (rec != null) map[c.getString(0)] = rec
            }
        }
        return map
    }

    private fun readHistoryLocked(): List<HistoryEntryEntity> {
        val out = mutableListOf<HistoryEntryEntity>()
        readableDatabase.rawQuery(
            """
            SELECT manga_id, last_chapter_id, last_chapter_title, last_chapter_number, last_page_index,
                   total_pages, read_chapter_ids_json, updated_at
            FROM history_entries WHERE is_deleted = 0 ORDER BY updated_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val ids = runCatching { json.decodeFromString<Set<Long>>(c.getString(6)) }.getOrDefault(emptySet())
                out.add(
                    HistoryEntryEntity(
                        mangaId = c.getLong(0),
                        lastChapterId = c.getLong(1),
                        lastChapterTitle = c.getString(2),
                        lastChapterNumber = c.getFloat(3),
                        lastPageIndex = c.getInt(4),
                        totalPages = c.getInt(5),
                        readChapterIds = ids,
                        updatedAt = c.getLong(7)
                    )
                )
            }
        }
        return out
    }

    private fun readCategoriesLocked(): List<FavoriteCategoryEntity> {
        val out = mutableListOf<FavoriteCategoryEntity>()
        readableDatabase.rawQuery("SELECT id, name, sort_order FROM categories ORDER BY sort_order ASC", null).use { c ->
            while (c.moveToNext()) {
                out.add(FavoriteCategoryEntity(c.getString(0), c.getString(1), c.getInt(2)))
            }
        }
        return out
    }

    private fun readUpdatesFeedLocked(): List<UpdateFeedItemEntity> {
        val out = mutableListOf<UpdateFeedItemEntity>()
        readableDatabase.rawQuery(
            "SELECT id, manga_id, manga_title, cover_url, source_name, new_chapters_count, latest_chapter_title, found_at FROM update_feed ORDER BY found_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    UpdateFeedItemEntity(
                        id = c.getString(0),
                        mangaId = c.getLong(1),
                        mangaTitle = c.getString(2),
                        coverUrl = c.getString(3),
                        sourceName = c.getString(4),
                        newChaptersCount = c.getInt(5),
                        latestChapterTitle = c.getString(6),
                        foundAt = c.getLong(7)
                    )
                )
            }
        }
        return out
    }

    private fun readDownloadTasksLocked(): List<DownloadTaskEntity> {
        val out = mutableListOf<DownloadTaskEntity>()
        readableDatabase.rawQuery("SELECT payload_json FROM download_tasks ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<DownloadTaskEntity>(c.getString(0)) }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    private fun readPerMangaPrefsLocked(): Map<Long, PerMangaReaderPrefs> {
        val out = LinkedHashMap<Long, PerMangaReaderPrefs>()
        readableDatabase.rawQuery("SELECT manga_id, payload_json FROM per_manga_reader_prefs", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<PerMangaReaderPrefs>(c.getString(1)) }.getOrNull()?.let {
                    out[c.getLong(0)] = it
                }
            }
        }
        return out
    }

    private fun readBookmarksLocked(): List<CompanionBookmarkDto> {
        val out = mutableListOf<CompanionBookmarkDto>()
        readableDatabase.rawQuery("SELECT payload_json FROM bookmarks ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<CompanionBookmarkDto>(c.getString(0)) }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    private fun readTransfersLocked(): List<AndroidTransferEntity> {
        val out = mutableListOf<AndroidTransferEntity>()
        readableDatabase.rawQuery("SELECT payload_json FROM transfers ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<AndroidTransferEntity>(c.getString(0)) }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    private fun readConflictsLocked(): List<SyncConflictRecord> {
        val out = mutableListOf<SyncConflictRecord>()
        readableDatabase.rawQuery("SELECT payload_json FROM sync_conflicts WHERE resolved = 0 ORDER BY detected_at DESC", null).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString<SyncConflictRecord>(c.getString(0)) }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    private fun readColorizedPagesLocked(): Map<String, List<AndroidColorizedPageRecord>> {
        val map = LinkedHashMap<String, MutableList<AndroidColorizedPageRecord>>()
        readableDatabase.rawQuery("SELECT * FROM colorized_pages ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                val rec = AndroidColorizedPageRecord(
                    id = c.getString(0),
                    pageKey = c.getString(1),
                    modelId = c.getString(2),
                    presetName = c.getString(3),
                    styleName = c.getString(4),
                    outputPath = c.getString(5),
                    createdAt = c.getLong(6)
                )
                map.getOrPut(rec.pageKey) { mutableListOf() }.add(rec)
            }
        }
        return map
    }

    private fun readTranslatedPagesLocked(): Map<String, AndroidTranslatedPageRecord> {
        val map = LinkedHashMap<String, AndroidTranslatedPageRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, page_key, manga_id, chapter_id, page_index, content_sha256,
                   detected_language, target_language, ocr_model_id, translation_provider_id,
                   inpaint_model_id, inpainting_applied, translated_path, inpainted_path,
                   metadata_json_path, block_count, processing_ms, created_at
            FROM translated_pages ORDER BY created_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val rec = AndroidTranslatedPageRecord(
                    id = c.getString(0),
                    pageKey = c.getString(1),
                    mangaId = c.getLong(2),
                    chapterId = c.getLong(3),
                    pageIndex = c.getInt(4),
                    contentSha256 = c.getString(5),
                    detectedLanguage = c.getString(6),
                    targetLanguage = c.getString(7),
                    ocrModelId = c.getString(8),
                    translationProviderId = c.getString(9),
                    inpaintModelId = c.getString(10),
                    inpaintingApplied = c.getInt(11) == 1,
                    translatedPath = c.getString(12),
                    inpaintedPath = c.getString(13),
                    metadataJsonPath = c.getString(14),
                    blockCount = c.getInt(15),
                    processingMs = c.getLong(16),
                    createdAt = c.getLong(17)
                )
                map[rec.pageKey] = rec
            }
        }
        return map
    }

    private fun findLocalMangaMatchLocked(rec: CompanionProgressRecord): AndroidMangaEntity? {
        val allManga = readMangaListLocked()
        if (rec.archiveSha256.isNotBlank()) {
            val allChapters = readChaptersMapLocked().values.flatten()
            val hit = allChapters.firstOrNull { it.archiveSha256.equals(rec.archiveSha256, ignoreCase = true) }
            if (hit != null) {
                allManga.firstOrNull { it.mangaId == hit.mangaId }?.let { return it }
            }
        }
        return allManga.firstOrNull {
            it.seriesKey == rec.seriesKey || it.mangaId == rec.mangaId ||
                it.title.equals(rec.mangaTitle, ignoreCase = true)
        }
    }

    private fun resolveLocalChapterIdLocked(mangaId: Long, rec: CompanionProgressRecord): Long {
        val chs = readChaptersMapLocked()[mangaId].orEmpty()
        chs.firstOrNull { rec.archiveSha256.isNotBlank() && it.archiveSha256.equals(rec.archiveSha256, ignoreCase = true) }
            ?.let { return it.chapterId }
        chs.firstOrNull { it.chapterId == rec.chapterId }?.let { return it.chapterId }
        chs.firstOrNull { rec.chapterNumber > 0f && kotlin.math.abs(it.number - rec.chapterNumber) < 0.001f }
            ?.let { return it.chapterId }
        return rec.chapterId
    }

    @Synchronized
    fun upsertReadingActivity(record: ReadingActivityRecord) {
        val s = _settings.value
        if (!s.trackReadingActivity || s.incognitoMode) return
        val cv = ContentValues().apply {
            put("session_id", record.sessionId)
            put("manga_id", record.mangaId)
            put("manga_title", record.mangaTitle)
            put("day_key", record.dayKey)
            put("started_at_ms", record.startedAtMs)
            put("duration_ms", record.durationMs)
            put("pages_read", record.pagesRead)
            put("chapters_completed", record.chaptersCompleted)
            put("manga_completed", record.mangaCompleted)
        }
        writableDatabase.insertWithOnConflict("reading_activity", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _readingActivity.value = readReadingActivityLocked()
    }

    @Synchronized
    fun clearReadingActivity() {
        writableDatabase.delete("reading_activity", null, null)
        _readingActivity.value = emptyList()
    }

    private fun readReadingActivityLocked(): List<ReadingActivityRecord> {
        val out = ArrayList<ReadingActivityRecord>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT session_id, manga_id, manga_title, day_key, started_at_ms,
                       duration_ms, pages_read, chapters_completed, manga_completed
                FROM reading_activity ORDER BY started_at_ms DESC
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        ReadingActivityRecord(
                            sessionId = c.getString(0),
                            mangaId = c.getLong(1),
                            mangaTitle = c.getString(2),
                            dayKey = c.getInt(3),
                            startedAtMs = c.getLong(4),
                            durationMs = c.getLong(5),
                            pagesRead = c.getInt(6),
                            chaptersCompleted = c.getInt(7),
                            mangaCompleted = c.getInt(8)
                        )
                    )
                }
            }
        }
        return out
    }

    @Synchronized
    fun upsertTrackerLink(link: AndroidTrackerLinkEntity) {
        ensureFlowsLoadedLocked()
        val cv = ContentValues().apply {
            put("id", link.id)
            put("manga_id", link.mangaId)
            put("tracker_id", link.trackerId)
            put("remote_series_id", link.remoteSeriesId)
            put("remote_title", link.remoteTitle)
            put("last_synced_chapter", link.lastSyncedChapter)
            put("status_name", link.statusName)
            put("score", link.score)
            put("pending_sync", if (link.pendingSync) 1 else 0)
            put("last_error", link.lastError)
            put("updated_at", link.updatedAt)
        }
        writableDatabase.insertWithOnConflict("tracker_links", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _trackerLinks.value = readTrackerLinksLocked()
    }

    @Synchronized
    fun removeTrackerLink(mangaId: Long, trackerId: String) {
        ensureFlowsLoadedLocked()
        writableDatabase.delete("tracker_links", "manga_id = ? AND tracker_id = ?", arrayOf(mangaId.toString(), trackerId))
        _trackerLinks.value = readTrackerLinksLocked()
    }

    private fun readTrackerLinksLocked(): List<AndroidTrackerLinkEntity> {
        val out = ArrayList<AndroidTrackerLinkEntity>()
        runCatching {
            readableDatabase.rawQuery(
                """
                SELECT id, manga_id, tracker_id, remote_series_id, remote_title,
                       last_synced_chapter, status_name, score, pending_sync, last_error, updated_at
                FROM tracker_links ORDER BY updated_at DESC
                """.trimIndent(),
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        AndroidTrackerLinkEntity(
                            id = c.getString(0),
                            mangaId = c.getLong(1),
                            trackerId = c.getString(2),
                            remoteSeriesId = c.getString(3),
                            remoteTitle = c.getString(4),
                            lastSyncedChapter = c.getInt(5),
                            statusName = c.getString(6),
                            score = c.getFloat(7),
                            pendingSync = c.getInt(8) == 1,
                            lastError = c.getString(9),
                            updatedAt = c.getLong(10)
                        )
                    )
                }
            }
        }
        return out
    }

    companion object {
        const val DB_NAME = "kotatsu_companion.db"
        const val DB_VERSION = 6

        const val SECRET_ONLINE_API_KEY = "online_translate_api_key"
        const val SECRET_PC_SERVER_TOKEN = "pc_translate_auth_token"
        const val SECRET_CLOUD_SYNC_TOKEN = "kotatsu_cloud_sync_token"
        const val SECRET_TRACKER_ANILIST = "tracker_anilist_token"
        const val SECRET_TRACKER_MAL = "tracker_mal_bundle"
        const val SECRET_TRACKER_KITSU = "tracker_kitsu_bundle"
        const val SECRET_TRACKER_SHIKIMORI = "tracker_shikimori_bundle"

        @Volatile
        private var instance: KotatsuAndroidDatabase? = null

        fun getInstance(context: Context): KotatsuAndroidDatabase =
            instance ?: synchronized(this) {
                instance ?: KotatsuAndroidDatabase(
                    context = context.applicationContext,
                    deferInitialFlows = true
                ).also { instance = it }
            }
    }
}
