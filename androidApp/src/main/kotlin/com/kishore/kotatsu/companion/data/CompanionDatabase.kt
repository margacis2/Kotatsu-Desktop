package com.kishore.kotatsu.companion.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import com.kishore.kotatsu.companion.core.CompanionBookmarkDto
import com.kishore.kotatsu.companion.core.CompanionCrypto
import com.kishore.kotatsu.companion.core.CompanionProgressRecord
import com.kishore.kotatsu.companion.core.SyncConflictRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class CompanionDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val appFilesDir: File = context.applicationContext.filesDir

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

    private val _bookmarks = MutableStateFlow<List<CompanionBookmarkDto>>(emptyList())
    val bookmarks: StateFlow<List<CompanionBookmarkDto>> = _bookmarks.asStateFlow()

    private val _transfers = MutableStateFlow<List<AndroidTransferEntity>>(emptyList())
    val transfers: StateFlow<List<AndroidTransferEntity>> = _transfers.asStateFlow()

    private val _conflicts = MutableStateFlow<List<SyncConflictRecord>>(emptyList())
    val conflicts: StateFlow<List<SyncConflictRecord>> = _conflicts.asStateFlow()

    private val _colorizedPages = MutableStateFlow<Map<String, List<AndroidColorizedPageRecord>>>(emptyMap())
    val colorizedPages: StateFlow<Map<String, List<AndroidColorizedPageRecord>>> = _colorizedPages.asStateFlow()

    init {
        ensureDeviceIdentityAndLoad()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE kv_settings (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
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
                updated_at INTEGER NOT NULL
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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Versioned forward migrations belong here; DB_VERSION=1 initial schema.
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
        reloadAllFlowsLocked()
    }

    @Synchronized
    fun updateSettings(newSettings: AndroidSettings) {
        writeSettingsLocked(newSettings)
        _settings.value = newSettings
    }

    @Synchronized
    fun upsertPairedPc(pc: PairedPcEntity) {
        val db = writableDatabase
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
        db.insertWithOnConflict("paired_pcs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _pairedPcs.value = readPairedPcsLocked()
    }

    @Synchronized
    fun removePairedPc(pcId: String) {
        writableDatabase.delete("paired_pcs", "pc_id = ?", arrayOf(pcId))
        _pairedPcs.value = readPairedPcsLocked()
    }

    @Synchronized
    fun upsertMangaAndChapter(manga: AndroidMangaEntity, chapter: AndroidChapterEntity?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val mCv = ContentValues().apply {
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
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("manga", null, mCv, SQLiteDatabase.CONFLICT_REPLACE)

            if (chapter != null) {
                val cCv = ContentValues().apply {
                    put("chapter_id", chapter.chapterId)
                    put("manga_id", manga.mangaId)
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
                }
                db.insertWithOnConflict("chapters", null, cCv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun deleteManga(mangaId: Long) {
        val chs = _chaptersByManga.value[mangaId].orEmpty()
        chs.forEach { ch ->
            if (ch.cbzPath.isNotBlank()) runCatching { File(ch.cbzPath).delete() }
        }
        writableDatabase.delete("manga", "manga_id = ?", arrayOf(mangaId.toString()))
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
    }

    @Synchronized
    fun findChapterBySha256(sha256: String): AndroidChapterEntity? {
        if (sha256.isBlank()) return null
        return _chaptersByManga.value.values.flatten().firstOrNull {
            it.archiveSha256.equals(sha256, ignoreCase = true)
        }
    }

    @Synchronized
    fun saveReadingProgress(record: CompanionProgressRecord, pendingSync: Boolean = true) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("series_key", record.seriesKey)
            put("manga_id", record.mangaId)
            put("record_json", json.encodeToString(record))
            put("updated_at", record.updatedAt)
            put("pending_sync", if (pendingSync) 1 else 0)
        }
        db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        _progressBySeriesKey.value = readProgressMapLocked()
    }

    @Synchronized
    fun applyMergedSyncResults(
        mergedRecords: List<CompanionProgressRecord>,
        remoteBookmarks: List<CompanionBookmarkDto>,
        remoteConflicts: List<SyncConflictRecord>
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            mergedRecords.forEach { rec ->
                val localMatch = findLocalMangaMatchLocked(rec)
                val resolvedMangaId = localMatch?.mangaId ?: rec.mangaId
                val resolvedChapterId = resolveLocalChapterIdLocked(resolvedMangaId, rec)
                val adjusted = rec.copy(
                    mangaId = resolvedMangaId,
                    chapterId = resolvedChapterId
                )
                val cv = ContentValues().apply {
                    put("series_key", adjusted.seriesKey)
                    put("manga_id", adjusted.mangaId)
                    put("record_json", json.encodeToString(adjusted))
                    put("updated_at", adjusted.updatedAt)
                    put("pending_sync", 0)
                }
                db.insertWithOnConflict("reading_progress", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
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
        _progressBySeriesKey.value = readProgressMapLocked()
        _bookmarks.value = readBookmarksLocked()
        _conflicts.value = readConflictsLocked()
    }

    @Synchronized
    fun resolveConflict(conflictId: String, useRemote: Boolean) {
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
    fun upsertTransfer(item: AndroidTransferEntity) {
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
    fun saveColorizedPageRecord(record: AndroidColorizedPageRecord) {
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

    fun getProgressForManga(manga: AndroidMangaEntity): CompanionProgressRecord? {
        val map = _progressBySeriesKey.value
        return map[manga.seriesKey]
            ?: map.values.firstOrNull { it.mangaId == manga.mangaId }
            ?: map.values.firstOrNull { it.mangaTitle.equals(manga.title, ignoreCase = true) }
    }

    private fun reloadAllFlowsLocked() {
        _pairedPcs.value = readPairedPcsLocked()
        _mangaList.value = readMangaListLocked()
        _chaptersByManga.value = readChaptersMapLocked()
        _progressBySeriesKey.value = readProgressMapLocked()
        _bookmarks.value = readBookmarksLocked()
        _transfers.value = readTransfersLocked()
        _conflicts.value = readConflictsLocked()
        _colorizedPages.value = readColorizedPagesLocked()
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
        readableDatabase.rawQuery("SELECT * FROM manga ORDER BY updated_at DESC", null).use { c ->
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
                        updatedAt = c.getLong(11)
                    )
                )
            }
        }
        return out
    }

    private fun readChaptersMapLocked(): Map<Long, List<AndroidChapterEntity>> {
        val map = LinkedHashMap<Long, MutableList<AndroidChapterEntity>>()
        readableDatabase.rawQuery("SELECT * FROM chapters ORDER BY number ASC, chapter_id ASC", null).use { c ->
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
                    addedAt = c.getLong(11)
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

    companion object {
        private const val DB_NAME = "kotatsu_companion.db"
        private const val DB_VERSION = 1
    }
}
