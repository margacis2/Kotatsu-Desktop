package com.margacis2.kotatsu.android.core.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.margacis2.kotatsu.android.core.common.AndroidChapterEntity
import com.margacis2.kotatsu.android.core.common.AndroidColorizedPageRecord
import com.margacis2.kotatsu.android.core.common.AndroidMangaEntity
import com.margacis2.kotatsu.android.core.common.AndroidTransferDirection
import com.margacis2.kotatsu.android.core.common.AndroidTransferEntity
import com.margacis2.kotatsu.android.core.common.PairedPcEntity
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.network.AndroidNetworkStack
import com.margacis2.kotatsu.companion.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

class TransferManager(
    private val context: Context,
    private val db: KotatsuAndroidDatabase,
    private val networkStack: AndroidNetworkStack,
    val api: CompanionApiClient
) {
    private val workManager by lazy { WorkManager.getInstance(context.applicationContext) }
    private val controlFlags = ConcurrentHashMap<String, String>() // PAUSE / CANCEL
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val octetMedia = "application/octet-stream".toMediaType()

    fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Companion CBZ Transfers",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Manga CBZ transfers and reading sync with Windows PC"
                    }
                )
            }
        }
    }

    fun startPullChapterFromPc(
        pc: PairedPcEntity,
        mangaId: Long,
        chapterId: Long,
        mangaTitle: String,
        chapterTitle: String,
        duplicatePolicy: String = db.settings.value.duplicatePolicy
    ): String {
        val transferId = "pull_${mangaId}_${chapterId}_${System.currentTimeMillis()}"
        val item = AndroidTransferEntity(
            transferId = transferId,
            pcId = pc.pcId,
            direction = AndroidTransferDirection.FROM_PC,
            mangaId = mangaId,
            chapterId = chapterId,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
            fileName = "${mangaTitle}_$chapterTitle.cbz",
            totalBytes = 0L,
            state = "QUEUED",
            duplicatePolicy = duplicatePolicy
        )
        controlFlags.remove(transferId)
        db.upsertTransfer(item)
        enqueueWorker(transferId, mode = "PULL_PREPARED")
        return transferId
    }

    fun enqueuePendingOutgoingFromPc(pc: PairedPcEntity, outgoing: OutgoingTransferItemDto) {
        val existing = db.transfers.value.firstOrNull { it.transferId == outgoing.transferId }
        if (existing != null && existing.state in setOf("QUEUED", "TRANSFERRING", "COMPLETED", "SKIPPED")) {
            return
        }
        val m = outgoing.manifest
        val item = AndroidTransferEntity(
            transferId = outgoing.transferId,
            pcId = pc.pcId,
            direction = AndroidTransferDirection.FROM_PC,
            mangaId = m.mangaMeta.mangaId,
            chapterId = m.chapterMeta.chapterId,
            mangaTitle = m.mangaMeta.title,
            chapterTitle = m.chapterMeta.title,
            fileName = m.fileName,
            totalBytes = m.fileSizeBytes,
            state = "QUEUED",
            duplicatePolicy = outgoing.duplicatePolicy,
            sha256 = m.sha256
        )
        controlFlags.remove(item.transferId)
        db.upsertTransfer(item)
        enqueueWorker(item.transferId, mode = "PULL_EXISTING")
    }

    fun sendChapterToPc(pc: PairedPcEntity, manga: AndroidMangaEntity, chapter: AndroidChapterEntity): String {
        val cbzFile = File(chapter.cbzPath)
        if (!cbzFile.exists()) return ""
        val transferId = "push_${manga.mangaId}_${chapter.chapterId}_${System.currentTimeMillis()}"
        val item = AndroidTransferEntity(
            transferId = transferId,
            pcId = pc.pcId,
            direction = AndroidTransferDirection.TO_PC,
            mangaId = manga.mangaId,
            chapterId = chapter.chapterId,
            mangaTitle = manga.title,
            chapterTitle = chapter.title,
            fileName = cbzFile.name,
            totalBytes = cbzFile.length(),
            state = "QUEUED",
            duplicatePolicy = db.settings.value.duplicatePolicy,
            localCbzPath = cbzFile.absolutePath,
            sha256 = chapter.archiveSha256
        )
        controlFlags.remove(transferId)
        db.upsertTransfer(item)
        enqueueWorker(transferId, mode = "UPLOAD")
        return transferId
    }

    fun pauseTransfer(transferId: String) {
        controlFlags[transferId] = "PAUSE"
        db.transfers.value.firstOrNull { it.transferId == transferId }?.let {
            db.upsertTransfer(it.copy(state = "PAUSED", updatedAt = System.currentTimeMillis()))
        }
        workManager.cancelUniqueWork("transfer_$transferId")
    }

    fun resumeTransfer(transferId: String, modeOverride: String? = null) {
        controlFlags.remove(transferId)
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        db.upsertTransfer(item.copy(state = "QUEUED", errorMessage = null, updatedAt = System.currentTimeMillis()))
        val mode = modeOverride ?: if (item.direction == AndroidTransferDirection.TO_PC) "UPLOAD"
        else if (item.sha256.isBlank()) "PULL_PREPARED" else "PULL_EXISTING"
        enqueueWorker(transferId, mode)
    }

    fun resolveDuplicateAndContinue(transferId: String, replace: Boolean) {
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        if (!replace) {
            db.upsertTransfer(
                item.copy(
                    state = "SKIPPED",
                    transferredBytes = item.totalBytes,
                    errorMessage = "Skipped existing duplicate file",
                    updatedAt = System.currentTimeMillis()
                )
            )
            return
        }
        val updated = item.copy(
            duplicatePolicy = "REPLACE",
            state = "QUEUED",
            errorMessage = null,
            updatedAt = System.currentTimeMillis()
        )
        db.upsertTransfer(updated)
        val mode = if (updated.direction == AndroidTransferDirection.TO_PC) "UPLOAD"
        else if (updated.sha256.isBlank()) "PULL_PREPARED" else "PULL_EXISTING"
        enqueueWorker(transferId, mode)
    }

    fun cancelTransfer(transferId: String) {
        controlFlags[transferId] = "CANCEL"
        workManager.cancelUniqueWork("transfer_$transferId")
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        db.upsertTransfer(item.copy(state = "CANCELLED", speedBytesPerSec = 0L, updatedAt = System.currentTimeMillis()))
        File(db.appFilesDir, "transfer_parts/${transferId}.part").delete()
    }

    suspend fun pollPendingFromPc(pc: PairedPcEntity) {
        api.fetchPendingTransfers(pc).onSuccess { list ->
            list.forEach { outgoing ->
                enqueuePendingOutgoingFromPc(pc, outgoing)
            }
        }
    }

    suspend fun executeTransferTask(
        transferId: String,
        mode: String,
        onProgress: suspend (AndroidTransferEntity) -> Unit
    ): kotlin.Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val initial = db.transfers.value.firstOrNull { it.transferId == transferId }
                ?: error("Transfer record missing: $transferId")
            val pc = db.pairedPcs.value.firstOrNull { it.pcId == initial.pcId && it.isActive }
                ?: db.pairedPcs.value.firstOrNull { it.isActive }
                ?: error("No paired Windows PC available.")

            when (mode) {
                "UPLOAD" -> performChunkedUploadToPc(pc, initial, onProgress)
                else -> performChunkedDownloadFromPc(pc, initial, mode, onProgress)
            }
        }.onFailure { err ->
            val current = db.transfers.value.firstOrNull { it.transferId == transferId }
            if (current != null && current.state !in setOf("PAUSED", "CANCELLED", "DUPLICATE_PROMPT", "SKIPPED")) {
                db.upsertTransfer(
                    current.copy(
                        state = "FAILED",
                        speedBytesPerSec = 0L,
                        errorMessage = err.message ?: "Transfer failed",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private suspend fun performChunkedDownloadFromPc(
        pc: PairedPcEntity,
        initial: AndroidTransferEntity,
        mode: String,
        onProgress: suspend (AndroidTransferEntity) -> Unit
    ) {
        val (base, client) = api.resolveBaseUrl(pc)
        val manifest = if (mode == "PULL_PREPARED" || initial.sha256.isBlank()) {
            api.prepareDownloadManifest(pc, initial.mangaId, initial.chapterId).getOrThrow()
        } else {
            val outItem = api.fetchPendingTransfers(pc).getOrThrow().firstOrNull { it.transferId == initial.transferId }
            outItem?.manifest ?: api.prepareDownloadManifest(pc, initial.mangaId, initial.chapterId).getOrThrow()
        }

        val current = initial.copy(
            fileName = manifest.fileName,
            totalBytes = manifest.fileSizeBytes,
            sha256 = manifest.sha256,
            state = "TRANSFERRING",
            errorMessage = null,
            updatedAt = System.currentTimeMillis()
        )
        db.upsertTransfer(current)
        onProgress(current)

        val freeBytes = StatFs(db.appFilesDir.absolutePath).availableBytes
        if (freeBytes < manifest.fileSizeBytes + 32L * 1024 * 1024) {
            val msg = "Insufficient phone storage (${freeBytes / (1024 * 1024)} MB free)."
            reportStatusToPc(base, client, pc.bearerToken, current.transferId, "FAILED", 0, manifest.fileSizeBytes, 0, msg)
            db.upsertTransfer(current.copy(state = "FAILED", errorMessage = msg))
            error(msg)
        }

        val dupChapter = db.findChapterBySha256(manifest.sha256)
        if (dupChapter != null && current.duplicatePolicy != "REPLACE") {
            when (current.duplicatePolicy) {
                "SKIP" -> {
                    val skipped = current.copy(state = "SKIPPED", transferredBytes = manifest.fileSizeBytes, updatedAt = System.currentTimeMillis())
                    db.upsertTransfer(skipped)
                    reportStatusToPc(base, client, pc.bearerToken, current.transferId, "SKIPPED_DUPLICATE", manifest.fileSizeBytes, manifest.fileSizeBytes, 0, "Skipped duplicate")
                    return
                }
                else -> {
                    val waiting = current.copy(state = "DUPLICATE_PROMPT", errorMessage = "Chapter already exists locally.", updatedAt = System.currentTimeMillis())
                    db.upsertTransfer(waiting)
                    return
                }
            }
        }

        val partDir = File(db.appFilesDir, "transfer_parts").apply { mkdirs() }
        val partFile = File(partDir, "${current.transferId}.part")
        var offset = if (partFile.exists()) partFile.length().coerceAtMost(manifest.fileSizeBytes) else 0L
        val chunkSize = (db.settings.value.chunkSizeKb.coerceIn(64, 1024)) * 1024L
        val startTime = System.currentTimeMillis()
        var sessionBytes = 0L

        while (offset < manifest.fileSizeBytes) {
            val flag = controlFlags[current.transferId]
            if (flag == "CANCEL") {
                reportStatusToPc(base, client, pc.bearerToken, current.transferId, "CANCELLED", offset, manifest.fileSizeBytes, 0, "Cancelled on Android")
                partFile.delete()
                return
            }
            if (flag == "PAUSE") {
                reportStatusToPc(base, client, pc.bearerToken, current.transferId, "PAUSED", offset, manifest.fileSizeBytes, 0, "Paused on Android")
                return
            }

            val endByte = minOf(manifest.fileSizeBytes - 1L, offset + chunkSize - 1L)
            val dlUrl = "$base/api/v1/cbz/download/${manifest.transferId}"
            val req = Request.Builder()
                .url(dlUrl)
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .header("Range", "bytes=$offset-$endByte")
                .get()
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    error("Download chunk failed: HTTP ${resp.code}")
                }
                if (resp.code == 200 && offset > 0L) {
                    partFile.delete()
                    offset = 0L
                }
                val stream = resp.body.byteStream()
                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(offset)
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        offset += n
                        sessionBytes += n
                    }
                }
            }

            val elapsedSec = ((System.currentTimeMillis() - startTime).coerceAtLeast(300L)) / 1000.0
            val speed = (sessionBytes / elapsedSec).toLong()
            val updated = current.copy(
                transferredBytes = offset,
                speedBytesPerSec = speed,
                state = "TRANSFERRING",
                updatedAt = System.currentTimeMillis()
            )
            db.upsertTransfer(updated)
            onProgress(updated)

            val pcControl = reportStatusToPc(base, client, pc.bearerToken, current.transferId, "TRANSFERRING", offset, manifest.fileSizeBytes, speed, null)
            if (pcControl.equals("PAUSED", true)) {
                controlFlags[current.transferId] = "PAUSE"
                db.upsertTransfer(updated.copy(state = "PAUSED"))
                return
            } else if (pcControl.equals("CANCELLED", true)) {
                controlFlags[current.transferId] = "CANCEL"
                partFile.delete()
                return
            }
        }

        val actualSha = CompanionCbzArchive.computeFileSha256(partFile)
        if (!actualSha.equals(manifest.sha256, ignoreCase = true)) {
            partFile.delete()
            val msg = "SHA-256 mismatch after transfer (archive corrupted on transit)."
            reportStatusToPc(base, client, pc.bearerToken, current.transferId, "FAILED", 0, manifest.fileSizeBytes, 0, msg)
            error(msg)
        }

        val (pkgMeta, inspectedPages) = CompanionCbzArchive.inspectCbzMetadata(partFile)
        val mMeta = pkgMeta?.manga ?: manifest.mangaMeta
        val cMeta = pkgMeta?.chapter ?: manifest.chapterMeta

        val mangaDir = File(db.appFilesDir, "library_cbz/${mMeta.mangaId}").apply { mkdirs() }
        val finalCbz = File(mangaDir, "${cMeta.chapterId}.cbz")
        if (finalCbz.exists()) finalCbz.delete()
        if (!partFile.renameTo(finalCbz)) {
            partFile.copyTo(finalCbz, overwrite = true)
            partFile.delete()
        }

        val coverOut = File(mangaDir, "cover.jpg")
        val extractedCover = CompanionCbzArchive.extractCoverIfPresent(finalCbz, coverOut)

        // Extract PC-colorized page overlays (if chapter was colorized on Windows) while keeping lossless B&W pages intact
        val pcColorDir = File(db.appFilesDir, "colorization/cache/pc_synced/${cMeta.chapterId}")
        val extractedColors = CompanionCbzArchive.extractColorizedPagesIfPresent(finalCbz, pcColorDir)
        val hasColorLayer = extractedColors.isNotEmpty() || (pkgMeta?.hasColorizedPages == true)
        if (extractedColors.isNotEmpty()) {
            val mName = pkgMeta?.colorizedModelName?.ifBlank { "pc_synced" } ?: "pc_synced"
            val pName = pkgMeta?.colorizedPresetName?.ifBlank { "PC_SYNCED" } ?: "PC_SYNCED"
            val sName = pkgMeta?.colorizedStyleName?.ifBlank { "PC_SYNCED" } ?: "PC_SYNCED"
            extractedColors.forEach { (idx, colorFile) ->
                db.saveColorizedPageRecord(
                    AndroidColorizedPageRecord(
                        id = "pc_sync_${mMeta.mangaId}_${cMeta.chapterId}_$idx",
                        pageKey = "pc_sync:${cMeta.chapterId}:$idx",
                        modelId = mName,
                        presetName = pName,
                        styleName = sName,
                        outputPath = colorFile.absolutePath,
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
        }

        val seriesKey = CompanionSyncMerger.buildSeriesKey(mMeta.mangaId, mMeta.title, mMeta.sourceName, actualSha)
        val syncKey = CompanionSyncMerger.buildChapterSyncKey(mMeta.mangaId, mMeta.sourceName, cMeta.chapterId, cMeta.number, cMeta.title, actualSha)

        val mangaEntity = AndroidMangaEntity(
            mangaId = mMeta.mangaId,
            seriesKey = seriesKey,
            title = mMeta.title,
            altTitles = mMeta.altTitles,
            authors = mMeta.authors,
            sourceName = mMeta.sourceName,
            url = mMeta.url,
            publicUrl = mMeta.publicUrl,
            coverPath = extractedCover?.absolutePath,
            stateName = mMeta.stateName,
            isNsfw = mMeta.isNsfw,
            isFavorite = true
        )
        val chapterEntity = AndroidChapterEntity(
            chapterId = cMeta.chapterId,
            mangaId = mMeta.mangaId,
            syncKey = syncKey,
            title = cMeta.title,
            number = cMeta.number,
            volume = cMeta.volume,
            branch = cMeta.branch,
            pageCount = inspectedPages.coerceAtLeast(cMeta.pageCount),
            cbzPath = finalCbz.absolutePath,
            archiveSha256 = actualSha,
            fileSizeBytes = finalCbz.length(),
            sourceName = cMeta.sourceName,
            hasColorizedLayer = hasColorLayer
        )
        db.upsertMangaAndChapter(mangaEntity, chapterEntity)
        if (hasColorLayer) {
            db.markChapterHasColorizedLayer(mMeta.mangaId, cMeta.chapterId, true)
        }

        val finished = current.copy(
            transferredBytes = manifest.fileSizeBytes,
            speedBytesPerSec = 0L,
            state = "COMPLETED",
            localCbzPath = finalCbz.absolutePath,
            sha256 = actualSha,
            updatedAt = System.currentTimeMillis()
        )
        db.upsertTransfer(finished)
        onProgress(finished)
        reportStatusToPc(base, client, pc.bearerToken, current.transferId, "COMPLETED", manifest.fileSizeBytes, manifest.fileSizeBytes, 0, "Imported on Android")
        postCompletionNotification("Received ${mMeta.title}", "${cMeta.title} added to library")
    }

    private suspend fun performChunkedUploadToPc(
        pc: PairedPcEntity,
        initial: AndroidTransferEntity,
        onProgress: suspend (AndroidTransferEntity) -> Unit
    ) {
        val cbzFile = File(initial.localCbzPath)
        if (!cbzFile.exists()) error("Local CBZ file missing: ${initial.fileName}")

        val (base, client) = api.resolveBaseUrl(pc)
        val sha256 = initial.sha256.ifBlank { CompanionCbzArchive.computeFileSha256(cbzFile) }
        val (pkgMeta, pageCount) = CompanionCbzArchive.inspectCbzMetadata(cbzFile)
        val manga = db.mangaList.value.firstOrNull { it.mangaId == initial.mangaId }
        val ch = db.chaptersByManga.value[initial.mangaId]?.firstOrNull { it.chapterId == initial.chapterId }

        val chunkSize = (db.settings.value.chunkSizeKb.coerceIn(64, 1024)) * 1024
        val fileLen = cbzFile.length()
        val totalChunks = ((fileLen + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)

        val initReq = UploadInitRequest(
            transferId = initial.transferId,
            fileName = initial.fileName,
            fileSizeBytes = fileLen,
            sha256 = sha256,
            chunkSizeBytes = chunkSize,
            totalChunks = totalChunks,
            duplicatePolicy = initial.duplicatePolicy,
            mangaMeta = pkgMeta?.manga ?: CompanionMangaMetaDto(
                mangaId = initial.mangaId,
                title = manga?.title ?: initial.mangaTitle,
                altTitles = manga?.altTitles ?: emptyList(),
                authors = manga?.authors ?: emptyList(),
                sourceName = manga?.sourceName ?: "LOCAL_CBZ",
                url = manga?.url ?: "",
                publicUrl = manga?.publicUrl ?: "",
                isNsfw = manga?.isNsfw ?: false
            ),
            chapterMeta = pkgMeta?.chapter ?: CompanionChapterMetaDto(
                chapterId = initial.chapterId,
                title = ch?.title ?: initial.chapterTitle,
                number = ch?.number ?: 1f,
                volume = ch?.volume ?: 0,
                branch = ch?.branch,
                pageCount = pageCount,
                sourceName = ch?.sourceName ?: "LOCAL_CBZ"
            )
        )

        val initResp = client.newCall(
            Request.Builder()
                .url("$base/api/v1/cbz/upload/init")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post(api.json.encodeToString(initReq).toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            val raw = resp.body.string()
            val parsed = runCatching { api.json.decodeFromString<UploadInitResponse>(raw) }.getOrNull()
            if (resp.code == 507 || parsed?.status == "INSUFFICIENT_STORAGE") {
                val msg = parsed?.message ?: "PC does not have enough free disk space."
                error(msg)
            }
            if (!resp.isSuccessful || parsed == null) error("PC upload init failed (HTTP ${resp.code})")
            parsed
        }

        if (initResp.status == "DUPLICATE_EXISTS") {
            db.upsertTransfer(initial.copy(state = "DUPLICATE_PROMPT", errorMessage = initResp.message ?: "Already exists on PC.", updatedAt = System.currentTimeMillis()))
            return
        }
        if (initResp.status == "SKIPPED") {
            db.upsertTransfer(initial.copy(state = "SKIPPED", transferredBytes = fileLen, errorMessage = "Already present on PC (skipped).", updatedAt = System.currentTimeMillis()))
            return
        }

        val alreadySent = initResp.receivedChunkIndices.toHashSet()
        var uploadedBytes = alreadySent.size.toLong() * chunkSize.toLong()
        val started = System.currentTimeMillis()
        var sessionUploaded = 0L

        for (idx in 0 until totalChunks) {
            if (idx in alreadySent) continue
            val flag = controlFlags[initial.transferId]
            if (flag == "CANCEL") return
            if (flag == "PAUSE") {
                db.upsertTransfer(initial.copy(state = "PAUSED", transferredBytes = uploadedBytes.coerceAtMost(fileLen)))
                return
            }

            val offset = idx.toLong() * chunkSize.toLong()
            val sliceLen = minOf(chunkSize.toLong(), fileLen - offset)
            val streamingChunkBody = object : RequestBody() {
                override fun contentType() = octetMedia
                override fun contentLength() = sliceLen
                override fun writeTo(sink: BufferedSink) {
                    val buf = ByteArray(64 * 1024)
                    FileInputStream(cbzFile).use { fis ->
                        var skipped = 0L
                        while (skipped < offset) {
                            val s = fis.skip(offset - skipped)
                            if (s <= 0) break
                            skipped += s
                        }
                        var remaining = sliceLen
                        while (remaining > 0L) {
                            val n = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n <= 0) break
                            sink.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
            }

            client.newCall(
                Request.Builder()
                    .url("$base/api/v1/cbz/upload/chunk/${initResp.uploadId}/$idx")
                    .header("Authorization", "Bearer ${pc.bearerToken}")
                    .put(streamingChunkBody)
                    .build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) error("Chunk $idx upload failed (HTTP ${resp.code})")
            }

            uploadedBytes = (uploadedBytes + sliceLen).coerceAtMost(fileLen)
            sessionUploaded += sliceLen
            val elapsedSec = ((System.currentTimeMillis() - started).coerceAtLeast(300L)) / 1000.0
            val speed = (sessionUploaded / elapsedSec).toLong()
            val progressItem = initial.copy(
                transferredBytes = uploadedBytes,
                speedBytesPerSec = speed,
                state = "TRANSFERRING",
                updatedAt = System.currentTimeMillis()
            )
            db.upsertTransfer(progressItem)
            onProgress(progressItem)
        }

        val commitResp = client.newCall(
            Request.Builder()
                .url("$base/api/v1/cbz/upload/commit/${initResp.uploadId}")
                .header("Authorization", "Bearer ${pc.bearerToken}")
                .post("{}".toRequestBody(jsonMedia))
                .build()
        ).execute().use { resp ->
            val raw = resp.body.string()
            val parsed = runCatching { api.json.decodeFromString<UploadCommitResponse>(raw) }.getOrNull()
            if (!resp.isSuccessful || parsed == null || !parsed.success) {
                error(parsed?.message ?: "PC commit verification failed (HTTP ${resp.code})")
            }
            parsed
        }

        db.upsertTransfer(
            initial.copy(
                transferredBytes = fileLen,
                speedBytesPerSec = 0L,
                state = "COMPLETED",
                sha256 = sha256,
                errorMessage = if (commitResp.importedAsDuplicateReplaced) "Replaced duplicate on PC" else null,
                updatedAt = System.currentTimeMillis()
            )
        )
        postCompletionNotification("Sent to ${pc.pcName}", "${initial.mangaTitle} — ${initial.chapterTitle}")
    }

    private fun reportStatusToPc(
        base: String,
        client: OkHttpClient,
        token: String,
        transferId: String,
        state: String,
        bytes: Long,
        totalBytes: Long,
        speed: Long,
        message: String?
    ): String? = runCatching {
        val dto = TransferStatusReportDto(transferId, state, bytes, totalBytes, speed, message)
        val req = Request.Builder()
            .url("$base/api/v1/transfers/status")
            .header("Authorization", "Bearer $token")
            .post(api.json.encodeToString(dto).toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
                val body = resp.body.string()
                val match = Regex("\"(?:control|controlState)\"\\s*:\\s*\"([A-Z_]+)\"").find(body)
                match?.groupValues?.getOrNull(1)
            } else null
        }
    }.getOrNull()

    private fun postCompletionNotification(title: String, body: String) {
        ensureNotificationChannel()
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 100_000L).toInt() + 100, notif)
    }

    private fun enqueueWorker(transferId: String, mode: String) {
        val data = workDataOf(
            KEY_TRANSFER_ID to transferId,
            KEY_TRANSFER_MODE to mode
        )
        val req = OneTimeWorkRequestBuilder<CompanionTransferWorker>()
            .setInputData(data)
            .build()
        workManager.enqueueUniqueWork("transfer_$transferId", ExistingWorkPolicy.REPLACE, req)
    }

    companion object {
        const val CHANNEL_ID = "kotatsu_companion_transfers"
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_TRANSFER_MODE = "transfer_mode"

        @Volatile
        private var instance: TransferManager? = null

        fun getInstance(context: Context): TransferManager {
            val appCtx = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: run {
                    val db = KotatsuAndroidDatabase.getInstance(appCtx)
                    val net = AndroidNetworkStack.getInstance(appCtx, db)
                    val api = CompanionApiClient.getInstance(appCtx, db, net)
                    TransferManager(appCtx, db, net, api).also { instance = it }
                }
            }
        }
    }
}

class CompanionTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo("Syncing manga CBZ...", 0)

    override suspend fun doWork(): Result {
        val transferId = inputData.getString(TransferManager.KEY_TRANSFER_ID) ?: return Result.failure()
        val mode = inputData.getString(TransferManager.KEY_TRANSFER_MODE) ?: "DOWNLOAD_EXISTING"
        val tm = TransferManager.getInstance(applicationContext)
        tm.ensureNotificationChannel()

        val outcome = tm.executeTransferTask(transferId, mode) { item ->
            val pct = (item.progress * 100).toInt().coerceIn(0, 100)
            val label = "${item.mangaTitle} — ${item.chapterTitle} ($pct%)"
            setForegroundAsync(createForegroundInfo(label, pct))
        }
        return if (outcome.isSuccess) Result.success() else Result.retry()
    }

    private fun createForegroundInfo(text: String, progress: Int): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, TransferManager.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Kotatsu-Redo (Fork)")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, progress == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(1001, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(1001, notif)
        }
    }
}

class CompanionBackgroundSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val db = KotatsuAndroidDatabase.getInstance(applicationContext)
        val pc = db.pairedPcs.value.firstOrNull { it.isActive } ?: return Result.success()
        val tm = TransferManager.getInstance(applicationContext)
        tm.api.syncProgressWithPc(pc)
        tm.pollPendingFromPc(pc)
        return Result.success()
    }
}
