package com.margacis2.kotatsu.companion.core

import java.util.Locale
import kotlin.math.abs

/**
 * Shared identity builder and timestamp-aware conflict resolver for cross-device reading progress.
 */
object CompanionSyncMerger {

    fun normalizeTitleKey(title: String): String =
        title.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "untitled" }

    fun normalizeChapterKey(chapterNumber: Float, chapterTitle: String): String {
        val numPart = if (chapterNumber > 0f) {
            if (chapterNumber % 1f == 0f) "ch-${chapterNumber.toInt()}" else "ch-$chapterNumber"
        } else ""
        val titlePart = normalizeTitleKey(chapterTitle)
        return listOf(numPart, titlePart).filter { it.isNotBlank() }.joinToString(":")
    }

    fun buildSeriesKey(
        mangaId: Long,
        mangaTitle: String,
        sourceName: String,
        archiveSha256: String = ""
    ): String {
        val cleanSource = sourceName.trim().uppercase(Locale.US)
        return if (cleanSource == "LOCAL_CBZ" || mangaId < 0L) {
            if (archiveSha256.isNotBlank()) "cbz-series:${normalizeTitleKey(mangaTitle)}:${archiveSha256.take(12).lowercase(Locale.US)}"
            else "cbz-series:${normalizeTitleKey(mangaTitle)}"
        } else {
            "online-series:$cleanSource:$mangaId"
        }
    }

    fun buildChapterSyncKey(
        mangaId: Long,
        sourceName: String,
        chapterId: Long,
        chapterNumber: Float,
        chapterTitle: String,
        archiveSha256: String = ""
    ): String {
        val cleanSource = sourceName.trim().uppercase(Locale.US)
        return if (archiveSha256.isNotBlank()) {
            "cbz:${archiveSha256.lowercase(Locale.US)}:${normalizeChapterKey(chapterNumber, chapterTitle)}"
        } else {
            "online:$cleanSource:$mangaId:$chapterId"
        }
    }

    data class MergeResult(
        val merged: List<CompanionProgressRecord>,
        val conflicts: List<SyncConflictRecord>
    )

    /**
     * Merges local and remote progress records by [CompanionProgressRecord.seriesKey] and [CompanionProgressRecord.archiveSha256].
     * Never overwrites newer reading progress with older data; emits a [SyncConflictRecord] whenever two devices
     * modified the same manga at different positions so the user can also restore the non-winning device's spot.
     */
    fun mergeProgress(
        localRecords: List<CompanionProgressRecord>,
        remoteRecords: List<CompanionProgressRecord>,
        existingConflicts: List<SyncConflictRecord> = emptyList()
    ): MergeResult {
        val localByKey = LinkedHashMap<String, CompanionProgressRecord>()
        localRecords.forEach { rec ->
            val key = matchingBucketKey(rec)
            val prev = localByKey[key]
            if (prev == null || isNewerThan(rec, prev)) {
                localByKey[key] = rec
            }
        }

        val remoteByKey = LinkedHashMap<String, CompanionProgressRecord>()
        remoteRecords.forEach { rec ->
            val key = matchingBucketKey(rec)
            val prev = remoteByKey[key]
            if (prev == null || isNewerThan(rec, prev)) {
                remoteByKey[key] = rec
            }
        }

        val allKeys = (localByKey.keys + remoteByKey.keys).distinct()
        val merged = ArrayList<CompanionProgressRecord>(allKeys.size)
        val conflicts = existingConflicts.filter { !it.resolved }.toMutableList()
        val conflictIds = conflicts.map { it.seriesKey }.toMutableSet()

        for (key in allKeys) {
            val local = localByKey[key]
            val remote = remoteByKey[key]
            when {
                local == null && remote != null -> merged.add(remote)
                local != null && remote == null -> merged.add(local)
                local != null && remote != null -> {
                    val combinedRead = local.readChapterKeys + remote.readChapterKeys
                    val samePosition = local.chapterId == remote.chapterId &&
                        abs(local.chapterNumber - remote.chapterNumber) < 0.001f &&
                        local.pageIndex == remote.pageIndex

                    val remoteWins = isNewerThan(remote, local)
                    val winner = if (remoteWins) remote else local
                    val loser = if (remoteWins) local else remote

                    merged.add(
                        winner.copy(
                            readChapterKeys = combinedRead,
                            totalPages = maxOf(winner.totalPages, loser.totalPages),
                            coverUrl = winner.coverUrl ?: loser.coverUrl
                        )
                    )

                    val differentDevices = local.deviceId.isNotBlank() &&
                        remote.deviceId.isNotBlank() &&
                        local.deviceId != remote.deviceId
                    val meaningfulDivergence = !samePosition &&
                        !local.isDeleted && !remote.isDeleted &&
                        differentDevices &&
                        abs(local.updatedAt - remote.updatedAt) <= 12L * 3_600_000L

                    if (meaningfulDivergence && conflictIds.add(winner.seriesKey)) {
                        conflicts.add(
                            SyncConflictRecord(
                                conflictId = "conflict_${winner.seriesKey}_${maxOf(local.updatedAt, remote.updatedAt)}",
                                seriesKey = winner.seriesKey,
                                mangaTitle = winner.mangaTitle,
                                localRecord = local,
                                remoteRecord = remote,
                                winnerSide = if (remoteWins) "REMOTE" else "LOCAL"
                            )
                        )
                    }
                }
            }
        }

        return MergeResult(
            merged = merged.sortedByDescending { it.updatedAt },
            conflicts = conflicts
        )
    }

    fun matchingBucketKey(rec: CompanionProgressRecord): String {
        if (rec.seriesKey.isNotBlank()) return rec.seriesKey
        if (rec.archiveSha256.isNotBlank()) return "cbz:${rec.archiveSha256.lowercase(Locale.US)}"
        return "online:${rec.sourceName.uppercase(Locale.US)}:${rec.mangaId}"
    }

    fun isNewerThan(candidate: CompanionProgressRecord, baseline: CompanionProgressRecord): Boolean {
        if (candidate.updatedAt != baseline.updatedAt) return candidate.updatedAt > baseline.updatedAt
        if (candidate.chapterNumber != baseline.chapterNumber) return candidate.chapterNumber > baseline.chapterNumber
        if (candidate.pageIndex != baseline.pageIndex) return candidate.pageIndex > baseline.pageIndex
        return candidate.deviceId > baseline.deviceId
    }
}
