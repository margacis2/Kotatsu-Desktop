package com.margacis2.kotatsu

import com.margacis2.kotatsu.companion.core.CompanionProgressRecord
import com.margacis2.kotatsu.companion.core.PairedDeviceInfo
import com.margacis2.kotatsu.companion.core.SyncConflictRecord
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Relational SQLite persistence backend (`kotatsu.db`) using WAL mode and per-entity diff writes
 * so reading progress updates, bookmarks, and library edits never rewrite the entire multi-MB store.
 */
internal class SqliteUserDataBackend(
    private val appDir: File,
    private val json: Json
) {
    val dbFile: File = File(appDir, "kotatsu.db")
    private val jdbcUrl: String = "jdbc:sqlite:${dbFile.absolutePath}"

    init {
        Class.forName("org.sqlite.JDBC")
        withConnection { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA synchronous=NORMAL")
                st.execute("PRAGMA busy_timeout=5000")
                st.execute("PRAGMA foreign_keys=ON")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS app_settings (
                        id INTEGER PRIMARY KEY CHECK (id = 1),
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS favorites (
                        manga_id INTEGER PRIMARY KEY,
                        added_at INTEGER NOT NULL,
                        source_name TEXT NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_favorites_added ON favorites(added_at DESC)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS history (
                        manga_id INTEGER PRIMARY KEY,
                        updated_at INTEGER NOT NULL,
                        source_name TEXT NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_history_updated ON history(updated_at DESC)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS cached_details (
                        manga_id INTEGER PRIMARY KEY,
                        last_checked_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS per_manga_reader_settings (
                        manga_id INTEGER PRIMARY KEY,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS tracked_manga (
                        manga_id INTEGER PRIMARY KEY,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS categories (
                        id TEXT PRIMARY KEY,
                        sort_order INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_categories_order ON categories(sort_order ASC)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS update_feed (
                        manga_id INTEGER PRIMARY KEY,
                        found_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS bookmarks (
                        id TEXT PRIMARY KEY,
                        created_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_bookmarks_created ON bookmarks(created_at DESC)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS download_history (
                        id TEXT PRIMARY KEY,
                        completed_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS persisted_downloads (
                        id TEXT PRIMARY KEY,
                        created_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS companion_devices (
                        device_id TEXT PRIMARY KEY,
                        token TEXT NOT NULL DEFAULT '',
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS companion_progress (
                        series_key TEXT PRIMARY KEY,
                        updated_at INTEGER NOT NULL,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS companion_conflicts (
                        conflict_id TEXT PRIMARY KEY,
                        json TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS cbz_sha_index (
                        chapter_key TEXT PRIMARY KEY,
                        sha256 TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                st.execute("CREATE INDEX IF NOT EXISTS idx_cbz_sha_value ON cbz_sha_index(sha256)")
                st.execute(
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
                st.execute("CREATE INDEX IF NOT EXISTS idx_reading_activity_day ON reading_activity(day_key)")
            }
        }
    }

    private inline fun <T> withConnection(block: (Connection) -> T): T {
        return DriverManager.getConnection(jdbcUrl).use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout=5000")
            }
            block(conn)
        }
    }

    fun isInitialized(): Boolean = withConnection { conn ->
        conn.prepareStatement("SELECT value FROM meta WHERE key = 'initialized'").use { ps ->
            ps.executeQuery().use { rs ->
                rs.next() && rs.getString(1) == "1"
            }
        }
    }

    fun loadAll(): KotatsuBackupData = withConnection { conn ->
        var settings = AppSettings()
        conn.prepareStatement("SELECT json FROM app_settings WHERE id = 1").use { ps ->
            ps.executeQuery().use { rs ->
                if (rs.next()) {
                    val decoded = runCatching { json.decodeFromString<AppSettings>(rs.getString(1)) }
                        .getOrDefault(AppSettings())
                    settings = DesktopSecretVault.decryptSettingsSecrets(appDir, decoded)
                }
            }
        }

        val favorites = mutableListOf<SavedManga>()
        conn.prepareStatement("SELECT json FROM favorites ORDER BY added_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<SavedManga>(rs.getString(1)) }.getOrNull()?.let(favorites::add)
                }
            }
        }

        val history = mutableListOf<ReadingHistoryEntry>()
        conn.prepareStatement("SELECT json FROM history ORDER BY updated_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<ReadingHistoryEntry>(rs.getString(1)) }.getOrNull()?.let(history::add)
                }
            }
        }

        val cachedDetails = LinkedHashMap<Long, CachedMangaDetails>()
        conn.prepareStatement("SELECT manga_id, json FROM cached_details").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    runCatching { json.decodeFromString<CachedMangaDetails>(rs.getString(2)) }.getOrNull()?.let {
                        cachedDetails[id] = it
                    }
                }
            }
        }

        val perMangaReader = LinkedHashMap<Long, PerMangaReaderSettings>()
        conn.prepareStatement("SELECT manga_id, json FROM per_manga_reader_settings").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    runCatching { json.decodeFromString<PerMangaReaderSettings>(rs.getString(2)) }.getOrNull()?.let {
                        perMangaReader[id] = it
                    }
                }
            }
        }

        val trackedManga = LinkedHashMap<Long, List<TrackedMangaBinding>>()
        conn.prepareStatement("SELECT manga_id, json FROM tracked_manga").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    runCatching { json.decodeFromString<List<TrackedMangaBinding>>(rs.getString(2)) }.getOrNull()?.let {
                        trackedManga[id] = it
                    }
                }
            }
        }

        val categories = mutableListOf<FavoriteCategory>()
        conn.prepareStatement("SELECT json FROM categories ORDER BY sort_order ASC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<FavoriteCategory>(rs.getString(1)) }.getOrNull()?.let(categories::add)
                }
            }
        }

        val updateFeed = mutableListOf<UpdateFeedItem>()
        conn.prepareStatement("SELECT json FROM update_feed ORDER BY found_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<UpdateFeedItem>(rs.getString(1)) }.getOrNull()?.let(updateFeed::add)
                }
            }
        }

        val bookmarks = mutableListOf<PageBookmark>()
        conn.prepareStatement("SELECT json FROM bookmarks ORDER BY created_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<PageBookmark>(rs.getString(1)) }.getOrNull()?.let(bookmarks::add)
                }
            }
        }

        val downloadHistory = mutableListOf<DownloadHistoryEntry>()
        conn.prepareStatement("SELECT json FROM download_history ORDER BY completed_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<DownloadHistoryEntry>(rs.getString(1)) }.getOrNull()?.let(downloadHistory::add)
                }
            }
        }

        val persistedDownloads = mutableListOf<PersistedDownloadTask>()
        conn.prepareStatement("SELECT json FROM persisted_downloads ORDER BY created_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<PersistedDownloadTask>(rs.getString(1)) }.getOrNull()?.let(persistedDownloads::add)
                }
            }
        }

        val pairedDevices = mutableListOf<PairedDeviceInfo>()
        val deviceTokens = LinkedHashMap<String, String>()
        conn.prepareStatement("SELECT device_id, token, json FROM companion_devices").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val devId = rs.getString(1)
                    val tok = DesktopSecretVault.decrypt(appDir, rs.getString(2).orEmpty())
                    runCatching { json.decodeFromString<PairedDeviceInfo>(rs.getString(3)) }.getOrNull()?.let {
                        pairedDevices.add(it)
                        if (tok.isNotBlank()) deviceTokens[devId] = tok
                    }
                }
            }
        }

        val companionProgress = LinkedHashMap<String, CompanionProgressRecord>()
        conn.prepareStatement("SELECT series_key, json FROM companion_progress ORDER BY updated_at DESC").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = rs.getString(1)
                    runCatching { json.decodeFromString<CompanionProgressRecord>(rs.getString(2)) }.getOrNull()?.let {
                        companionProgress[key] = it
                    }
                }
            }
        }

        val companionConflicts = mutableListOf<SyncConflictRecord>()
        conn.prepareStatement("SELECT json FROM companion_conflicts").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString<SyncConflictRecord>(rs.getString(1)) }.getOrNull()?.let(companionConflicts::add)
                }
            }
        }

        val cbzShaMap = LinkedHashMap<String, String>()
        conn.prepareStatement("SELECT chapter_key, sha256 FROM cbz_sha_index").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    cbzShaMap[rs.getString(1)] = rs.getString(2)
                }
            }
        }

        KotatsuBackupData(
            version = 1,
            exportedAt = System.currentTimeMillis(),
            settings = settings,
            favorites = favorites,
            history = history,
            cachedDetails = cachedDetails,
            perMangaReaderSettings = perMangaReader,
            trackedManga = trackedManga,
            categories = categories,
            updateFeed = updateFeed,
            bookmarks = bookmarks,
            downloadHistory = downloadHistory,
            persistedDownloads = persistedDownloads,
            companionPairedDevices = pairedDevices,
            companionDeviceTokens = deviceTokens,
            companionProgressByKey = companionProgress,
            companionConflicts = companionConflicts,
            cbzArchiveShaByChapter = cbzShaMap
        )
    }

    fun writeAll(data: KotatsuBackupData) = withConnection { conn ->
        conn.autoCommit = false
        try {
            persistSettings(conn, data.settings)
            replaceFavorites(conn, data.favorites)
            replaceHistory(conn, data.history)
            replaceCachedDetails(conn, data.cachedDetails)
            replacePerMangaReader(conn, data.perMangaReaderSettings)
            replaceTrackedManga(conn, data.trackedManga)
            replaceCategories(conn, data.categories)
            replaceUpdateFeed(conn, data.updateFeed)
            replaceBookmarks(conn, data.bookmarks)
            replaceDownloadHistory(conn, data.downloadHistory)
            replacePersistedDownloads(conn, data.persistedDownloads)
            replaceCompanionDevices(conn, data.companionPairedDevices, data.companionDeviceTokens)
            replaceCompanionProgress(conn, data.companionProgressByKey)
            replaceCompanionConflicts(conn, data.companionConflicts)
            replaceCbzSha(conn, data.cbzArchiveShaByChapter)
            markInitialized(conn)
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    fun persistDelta(previous: KotatsuBackupData, next: KotatsuBackupData) = withConnection { conn ->
        conn.autoCommit = false
        try {
            if (previous.settings != next.settings) {
                persistSettings(conn, next.settings)
            }
            if (previous.favorites !== next.favorites && previous.favorites != next.favorites) {
                syncLongKeyed(
                    conn = conn,
                    table = "favorites",
                    idCol = "manga_id",
                    prev = previous.favorites.associateBy { it.id },
                    curr = next.favorites.associateBy { it.id }
                ) { _, fav ->
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO favorites(manga_id, added_at, source_name, json) VALUES (?, ?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, fav.id)
                        ps.setLong(2, fav.addedAt)
                        ps.setString(3, fav.sourceName)
                        ps.setString(4, json.encodeToString(fav))
                        ps.executeUpdate()
                    }
                }
            }
            if (previous.history !== next.history && previous.history != next.history) {
                syncLongKeyed(
                    conn = conn,
                    table = "history",
                    idCol = "manga_id",
                    prev = previous.history.associateBy { it.manga.id },
                    curr = next.history.associateBy { it.manga.id }
                ) { _, entry ->
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO history(manga_id, updated_at, source_name, json) VALUES (?, ?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, entry.manga.id)
                        ps.setLong(2, entry.updatedAt)
                        ps.setString(3, entry.manga.sourceName)
                        ps.setString(4, json.encodeToString(entry))
                        ps.executeUpdate()
                    }
                }
            }
            if (previous.cachedDetails !== next.cachedDetails && previous.cachedDetails != next.cachedDetails) {
                syncLongKeyed(
                    conn = conn,
                    table = "cached_details",
                    idCol = "manga_id",
                    prev = previous.cachedDetails,
                    curr = next.cachedDetails
                ) { _, detail ->
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO cached_details(manga_id, last_checked_at, json) VALUES (?, ?, ?)"
                    ).use { ps ->
                        ps.setLong(1, detail.mangaId)
                        ps.setLong(2, detail.lastCheckedAt)
                        ps.setString(3, json.encodeToString(detail))
                        ps.executeUpdate()
                    }
                }
            }
            if (previous.perMangaReaderSettings !== next.perMangaReaderSettings && previous.perMangaReaderSettings != next.perMangaReaderSettings) {
                syncLongKeyed(
                    conn = conn,
                    table = "per_manga_reader_settings",
                    idCol = "manga_id",
                    prev = previous.perMangaReaderSettings,
                    curr = next.perMangaReaderSettings
                ) { entryId, prefs ->
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO per_manga_reader_settings(manga_id, json) VALUES (?, ?)"
                    ).use { ps ->
                        ps.setLong(1, entryId)
                        ps.setString(2, json.encodeToString(prefs))
                        ps.executeUpdate()
                    }
                }
            }
            if (previous.trackedManga !== next.trackedManga && previous.trackedManga != next.trackedManga) {
                syncLongKeyed(
                    conn = conn,
                    table = "tracked_manga",
                    idCol = "manga_id",
                    prev = previous.trackedManga,
                    curr = next.trackedManga
                ) { entryId, list ->
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO tracked_manga(manga_id, json) VALUES (?, ?)"
                    ).use { ps ->
                        ps.setLong(1, entryId)
                        ps.setString(2, json.encodeToString(list))
                        ps.executeUpdate()
                    }
                }
            }
            if (previous.categories !== next.categories && previous.categories != next.categories) {
                replaceCategories(conn, next.categories)
            }
            if (previous.updateFeed !== next.updateFeed && previous.updateFeed != next.updateFeed) {
                replaceUpdateFeed(conn, next.updateFeed)
            }
            if (previous.bookmarks !== next.bookmarks && previous.bookmarks != next.bookmarks) {
                replaceBookmarks(conn, next.bookmarks)
            }
            if (previous.downloadHistory !== next.downloadHistory && previous.downloadHistory != next.downloadHistory) {
                replaceDownloadHistory(conn, next.downloadHistory)
            }
            if (previous.persistedDownloads !== next.persistedDownloads && previous.persistedDownloads != next.persistedDownloads) {
                replacePersistedDownloads(conn, next.persistedDownloads)
            }
            if ((previous.companionPairedDevices !== next.companionPairedDevices && previous.companionPairedDevices != next.companionPairedDevices) ||
                (previous.companionDeviceTokens !== next.companionDeviceTokens && previous.companionDeviceTokens != next.companionDeviceTokens)
            ) {
                replaceCompanionDevices(conn, next.companionPairedDevices, next.companionDeviceTokens)
            }
            if (previous.companionProgressByKey !== next.companionProgressByKey && previous.companionProgressByKey != next.companionProgressByKey) {
                replaceCompanionProgress(conn, next.companionProgressByKey)
            }
            if (previous.companionConflicts !== next.companionConflicts && previous.companionConflicts != next.companionConflicts) {
                replaceCompanionConflicts(conn, next.companionConflicts)
            }
            if (previous.cbzArchiveShaByChapter !== next.cbzArchiveShaByChapter && previous.cbzArchiveShaByChapter != next.cbzArchiveShaByChapter) {
                replaceCbzSha(conn, next.cbzArchiveShaByChapter)
            }
            markInitialized(conn)
            conn.commit()
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    private inline fun <V> syncLongKeyed(
        conn: Connection,
        table: String,
        idCol: String,
        prev: Map<Long, V>,
        curr: Map<Long, V>,
        crossinline upsert: (Long, V) -> Unit
    ) {
        val removed = prev.keys - curr.keys
        if (removed.isNotEmpty()) {
            conn.prepareStatement("DELETE FROM $table WHERE $idCol = ?").use { ps ->
                removed.forEach { id ->
                    ps.setLong(1, id)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
        curr.forEach { (id, v) ->
            if (prev[id] != v) {
                upsert(id, v)
            }
        }
    }

    private fun markInitialized(conn: Connection) {
        conn.prepareStatement("INSERT OR REPLACE INTO meta(key, value) VALUES ('initialized', '1')").use { ps ->
            ps.executeUpdate()
        }
    }

    /**
     * O(1) single-row UPSERT used for high-frequency page-turn reading progress updates so we
     * never hash or diff the full history list on every swipe.
     */
    fun upsertHistoryEntryFast(entry: ReadingHistoryEntry) = withConnection { conn ->
        conn.prepareStatement(
            "INSERT OR REPLACE INTO history(manga_id, updated_at, source_name, json) VALUES (?, ?, ?, ?)"
        ).use { ps ->
            ps.setLong(1, entry.manga.id)
            ps.setLong(2, entry.updatedAt)
            ps.setString(3, entry.manga.sourceName)
            ps.setString(4, json.encodeToString(entry))
            ps.executeUpdate()
        }
    }

    private fun persistSettings(conn: Connection, settings: AppSettings) {
        val protected = DesktopSecretVault.encryptSettingsSecrets(appDir, settings)
        conn.prepareStatement("INSERT OR REPLACE INTO app_settings(id, json) VALUES (1, ?)").use { ps ->
            ps.setString(1, json.encodeToString(protected))
            ps.executeUpdate()
        }
    }

    private fun replaceFavorites(conn: Connection, items: List<SavedManga>) {
        conn.createStatement().use { it.execute("DELETE FROM favorites") }
        conn.prepareStatement("INSERT OR REPLACE INTO favorites(manga_id, added_at, source_name, json) VALUES (?, ?, ?, ?)").use { ps ->
            items.forEach { fav ->
                ps.setLong(1, fav.id)
                ps.setLong(2, fav.addedAt)
                ps.setString(3, fav.sourceName)
                ps.setString(4, json.encodeToString(fav))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceHistory(conn: Connection, items: List<ReadingHistoryEntry>) {
        conn.createStatement().use { it.execute("DELETE FROM history") }
        conn.prepareStatement("INSERT OR REPLACE INTO history(manga_id, updated_at, source_name, json) VALUES (?, ?, ?, ?)").use { ps ->
            items.forEach { entry ->
                ps.setLong(1, entry.manga.id)
                ps.setLong(2, entry.updatedAt)
                ps.setString(3, entry.manga.sourceName)
                ps.setString(4, json.encodeToString(entry))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCachedDetails(conn: Connection, map: Map<Long, CachedMangaDetails>) {
        conn.createStatement().use { it.execute("DELETE FROM cached_details") }
        conn.prepareStatement("INSERT OR REPLACE INTO cached_details(manga_id, last_checked_at, json) VALUES (?, ?, ?)").use { ps ->
            map.forEach { (id, d) ->
                ps.setLong(1, id)
                ps.setLong(2, d.lastCheckedAt)
                ps.setString(3, json.encodeToString(d))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replacePerMangaReader(conn: Connection, map: Map<Long, PerMangaReaderSettings>) {
        conn.createStatement().use { it.execute("DELETE FROM per_manga_reader_settings") }
        conn.prepareStatement("INSERT OR REPLACE INTO per_manga_reader_settings(manga_id, json) VALUES (?, ?)").use { ps ->
            map.forEach { (id, prefs) ->
                ps.setLong(1, id)
                ps.setString(2, json.encodeToString(prefs))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceTrackedManga(conn: Connection, map: Map<Long, List<TrackedMangaBinding>>) {
        conn.createStatement().use { it.execute("DELETE FROM tracked_manga") }
        conn.prepareStatement("INSERT OR REPLACE INTO tracked_manga(manga_id, json) VALUES (?, ?)").use { ps ->
            map.forEach { (id, list) ->
                ps.setLong(1, id)
                ps.setString(2, json.encodeToString(list))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCategories(conn: Connection, items: List<FavoriteCategory>) {
        conn.createStatement().use { it.execute("DELETE FROM categories") }
        conn.prepareStatement("INSERT OR REPLACE INTO categories(id, sort_order, json) VALUES (?, ?, ?)").use { ps ->
            items.forEach { cat ->
                ps.setString(1, cat.id)
                ps.setInt(2, cat.order)
                ps.setString(3, json.encodeToString(cat))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceUpdateFeed(conn: Connection, items: List<UpdateFeedItem>) {
        conn.createStatement().use { it.execute("DELETE FROM update_feed") }
        conn.prepareStatement("INSERT OR REPLACE INTO update_feed(manga_id, found_at, json) VALUES (?, ?, ?)").use { ps ->
            items.forEach { item ->
                ps.setLong(1, item.mangaId)
                ps.setLong(2, item.foundAt)
                ps.setString(3, json.encodeToString(item))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceBookmarks(conn: Connection, items: List<PageBookmark>) {
        conn.createStatement().use { it.execute("DELETE FROM bookmarks") }
        conn.prepareStatement("INSERT OR REPLACE INTO bookmarks(id, created_at, json) VALUES (?, ?, ?)").use { ps ->
            items.forEach { bm ->
                ps.setString(1, bm.id)
                ps.setLong(2, bm.createdAt)
                ps.setString(3, json.encodeToString(bm))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceDownloadHistory(conn: Connection, items: List<DownloadHistoryEntry>) {
        conn.createStatement().use { it.execute("DELETE FROM download_history") }
        conn.prepareStatement("INSERT OR REPLACE INTO download_history(id, completed_at, json) VALUES (?, ?, ?)").use { ps ->
            items.forEach { d ->
                ps.setString(1, d.id)
                ps.setLong(2, d.completedAt)
                ps.setString(3, json.encodeToString(d))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replacePersistedDownloads(conn: Connection, items: List<PersistedDownloadTask>) {
        conn.createStatement().use { it.execute("DELETE FROM persisted_downloads") }
        conn.prepareStatement("INSERT OR REPLACE INTO persisted_downloads(id, created_at, json) VALUES (?, ?, ?)").use { ps ->
            items.forEachIndexed { idx, d ->
                val taskId = "${d.manga.id}_${d.createdAt}_$idx"
                ps.setString(1, taskId)
                ps.setLong(2, d.createdAt)
                ps.setString(3, json.encodeToString(d))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCompanionDevices(
        conn: Connection,
        devices: List<PairedDeviceInfo>,
        tokens: Map<String, String>
    ) {
        conn.createStatement().use { it.execute("DELETE FROM companion_devices") }
        conn.prepareStatement("INSERT OR REPLACE INTO companion_devices(device_id, token, json) VALUES (?, ?, ?)").use { ps ->
            devices.forEach { dev ->
                ps.setString(1, dev.deviceId)
                ps.setString(2, DesktopSecretVault.encrypt(appDir, tokens[dev.deviceId].orEmpty()))
                ps.setString(3, json.encodeToString(dev))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCompanionProgress(conn: Connection, map: Map<String, CompanionProgressRecord>) {
        conn.createStatement().use { it.execute("DELETE FROM companion_progress") }
        conn.prepareStatement("INSERT OR REPLACE INTO companion_progress(series_key, updated_at, json) VALUES (?, ?, ?)").use { ps ->
            map.forEach { (key, rec) ->
                ps.setString(1, key)
                ps.setLong(2, rec.updatedAt)
                ps.setString(3, json.encodeToString(rec))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCompanionConflicts(conn: Connection, items: List<SyncConflictRecord>) {
        conn.createStatement().use { it.execute("DELETE FROM companion_conflicts") }
        conn.prepareStatement("INSERT OR REPLACE INTO companion_conflicts(conflict_id, json) VALUES (?, ?)").use { ps ->
            items.forEach { c ->
                ps.setString(1, c.conflictId)
                ps.setString(2, json.encodeToString(c))
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    private fun replaceCbzSha(conn: Connection, map: Map<String, String>) {
        conn.createStatement().use { it.execute("DELETE FROM cbz_sha_index") }
        conn.prepareStatement("INSERT OR REPLACE INTO cbz_sha_index(chapter_key, sha256) VALUES (?, ?)").use { ps ->
            map.forEach { (k, v) ->
                ps.setString(1, k)
                ps.setString(2, v)
                ps.addBatch()
            }
            ps.executeBatch()
        }
    }

    fun upsertReadingActivity(record: com.margacis2.kotatsu.companion.core.ReadingActivityRecord) {
        withConnection { conn ->
            conn.prepareStatement(
                """
                INSERT OR REPLACE INTO reading_activity(
                    session_id, manga_id, manga_title, day_key, started_at_ms,
                    duration_ms, pages_read, chapters_completed, manga_completed
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).use { ps ->
                ps.setString(1, record.sessionId)
                ps.setLong(2, record.mangaId)
                ps.setString(3, record.mangaTitle)
                ps.setInt(4, record.dayKey)
                ps.setLong(5, record.startedAtMs)
                ps.setLong(6, record.durationMs)
                ps.setInt(7, record.pagesRead)
                ps.setInt(8, record.chaptersCompleted)
                ps.setInt(9, record.mangaCompleted)
                ps.executeUpdate()
            }
        }
    }

    fun loadAllReadingActivity(): List<com.margacis2.kotatsu.companion.core.ReadingActivityRecord> {
        return withConnection { conn ->
            val out = ArrayList<com.margacis2.kotatsu.companion.core.ReadingActivityRecord>()
            conn.createStatement().use { st ->
                st.executeQuery(
                    """
                    SELECT session_id, manga_id, manga_title, day_key, started_at_ms,
                           duration_ms, pages_read, chapters_completed, manga_completed
                    FROM reading_activity ORDER BY started_at_ms DESC
                    """.trimIndent()
                ).use { rs ->
                    while (rs.next()) {
                        out.add(
                            com.margacis2.kotatsu.companion.core.ReadingActivityRecord(
                                sessionId = rs.getString(1),
                                mangaId = rs.getLong(2),
                                mangaTitle = rs.getString(3),
                                dayKey = rs.getInt(4),
                                startedAtMs = rs.getLong(5),
                                durationMs = rs.getLong(6),
                                pagesRead = rs.getInt(7),
                                chaptersCompleted = rs.getInt(8),
                                mangaCompleted = rs.getInt(9)
                            )
                        )
                    }
                }
            }
            out
        }
    }

    fun clearReadingActivity() {
        withConnection { conn ->
            conn.createStatement().use { st ->
                st.execute("DELETE FROM reading_activity")
            }
        }
    }
}
