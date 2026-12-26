package com.kishore.kotatsu.companion.network

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.kishore.kotatsu.companion.core.*
import com.kishore.kotatsu.companion.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class TransferManager(
    private val context: Context,
    private val db: CompanionDatabase,
    private val api: CompanionApiClient
) {
    private val workManager = WorkManager.getInstance(context)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val pausedFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelledFlags = ConcurrentHashMap<String, Boolean>()

    fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Manga Transfers",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Shows CBZ transfer progress between Windows PC and Android."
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
        expectedBytes: Long
    ) {
        val transferId = "pull_${mangaId}_${chapterId}_${System.currentTimeMillis()}"
        val item = AndroidTransferEntity(
            transferId = transferId,
            pcId = pc.pcId,
            direction = AndroidTransferDirection.FROM_PC,
            mangaId = mangaId,
            chapterId = chapterId,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
            fileName = "${mangaTitle}_$chapterId.cbz",
            totalBytes = expectedBytes,
            state = "QUEUED",
            duplicatePolicy = db.settings.value.duplicatePolicy
        )
        db.upsertTransfer(item)
        enqueueWorker(transferId, "PULL_PREPARED")
    }

    fun enqueuePendingOutgoingFromPc(pc: PairedPcEntity, outgoing: OutgoingTransferItemDto) {
        val existing = db.transfers.value.firstOrNull { it.transferId == outgoing.transferId }
        if (existing != null && existing.state in setOf("TRANSFERRING", "COMPLETED", "PAUSED", "DUPLICATE_PROMPT")) {
            return
        }
        val item = AndroidTransferEntity(
            transferId = outgoing.transferId,
            pcId = pc.pcId,
            direction = AndroidTransferDirection.FROM_PC,
            mangaId = outgoing.manifest.mangaMeta.mangaId,
            chapterId = outgoing.manifest.chapterMeta.chapterId,
            mangaTitle = outgoing.manifest.mangaMeta.title,
            chapterTitle = outgoing.manifest.chapterMeta.title,
            fileName = outgoing.manifest.fileName,
            totalBytes = outgoing.manifest.fileSizeBytes,
            state = "QUEUED",
            duplicatePolicy = outgoing.duplicatePolicy,
            sha256 = outgoing.manifest.sha256
        )
        db.upsertTransfer(item)
        enqueueWorker(outgoing.transferId, "DOWNLOAD_EXISTING")
    }

    fun sendChapterToPc(pc: PairedPcEntity, manga: AndroidMangaEntity, chapter: AndroidChapterEntity) {
        val cbzFile = File(chapter.cbzPath)
        if (!cbzFile.exists()) return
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
        db.upsertTransfer(item)
        enqueueWorker(transferId, "UPLOAD")
    }

    fun pauseTransfer(transferId: String) {
        pausedFlags[transferId] = true
        db.transfers.value.firstOrNull { it.transferId == transferId }?.let { item ->
            db.upsertTransfer(item.copy(state = "PAUSED", updatedAt = System.currentTimeMillis()))
        }
    }

    fun resumeTransfer(transferId: String, modeOverride: String? = null) {
        pausedFlags.remove(transferId)
        cancelledFlags.remove(transferId)
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        db.upsertTransfer(item.copy(state = "QUEUED", errorMessage = null, updatedAt = System.currentTimeMillis()))
        val mode = modeOverride ?: if (item.direction == AndroidTransferDirection.TO_PC) "UPLOAD"
        else if (transferId.startsWith("pull_")) "PULL_PREPARED" else "DOWNLOAD_EXISTING"
        enqueueWorker(transferId, mode)
    }

    fun resolveDuplicateAndContinue(transferId: String, replace: Boolean) {
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        if (!replace) {
            db.upsertTransfer(
                item.copy(
                    state = "SKIPPED",
                    errorMessage = "Skipped duplicate archive.",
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
        else if (transferId.startsWith("pull_")) "PULL_PREPARED" else "DOWNLOAD_EXISTING"
        enqueueWorker(transferId, mode)
    }

    fun cancelTransfer(transferId: String) {
        cancelledFlags[transferId] = true
        workManager.cancelUniqueWork("kotatsu_tr_$transferId")
        val item = db.transfers.value.firstOrNull { it.transferId == transferId } ?: return
        File(db.appFilesDir, "transfer_parts/$transferId.part").delete()
        db.upsertTransfer(item.copy(state = "CANCELLED", updatedAt = System.currentTimeMillis()))
    }

    suspend fun pollPendingFromPc(pc: PairedPcEntity) {
        api.fetchPendingTransfers(pc).onSuccess { list ->
            list.forEach { outgoing -> enqueuePendingOutgoingFromPc(pc, outgoing) }
        }
    }

    internal suspend fun executeTransferTask(
        transferId: String,
        mode: String,
        onProgressNotification: suspend (AndroidTransferEntity) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            pausedFlags.remove(transferId)
            cancelledFlags.remove(transferId)
            val initial = db.transfers.value.firstOrNull { it.transferId == transferId }
                ?: error("Transfer record missing")
            val pc = db.pairedPcs.value.firstOrNull { it.pcId == initial.pcId && it.isActive }
                ?: db.pairedPcs.value.firstOrNull { it.isActive }
                ?: error("PC is disconnected or unpaired.")

            if (initial.direction == AndroidTransferDirection.FROM_PC) {
                runDownloadFromPc(pc, initial, mode, onProgressNotification)
            } else {
                runUploadToPc(pc, initial, onProgressNotification)
            }
        }
    }

    private suspend fun runDownloadFromPc(
        pc: PairedPcEntity,
        initial: AndroidTransferEntity,
        mode: String,
        onProgress: suspend (AndroidTransferEntity) -> Unit
    ) {
        var current = initial.copy(state = "TRANSFERRING", updatedAt = System.currentTimeMillis())
        db.upsertTransfer(current)

        val (base, client) = api.resolveBaseUrl(pc)
        val manifest = if (mode == "PULL_PREPARED" || current.sha256.isBlank()) {
            api.prepareDownloadManifest(pc, current.mangaId, current.chapterId).getOrThrow()
        } else {
            val outItem = api.fetchPendingTransfers(pc).getOrThrow().firstOrNull { it.transferId == current.transferId }
                ?: api.prepareDownloadManifest(pc, current.mangaId, current.chapterId).getOrThrow().let { m ->
                    OutgoingTransferItemDto(current.transferId, pc.clientDeviceId, m, current.duplicatePolicy)
                }
            outItem.manifest
        }

        current = current.copy(
            fileName = manifest.fileName,
            totalBytes = manifest.fileSizeBytes,
            sha256 = manifest.sha256,
            updatedAt = System.currentTimeMillis()
        )
        db.upsertTransfer(current)

        // Check free internal storage
        val freeBytes = StatFs(db.appFilesDir.absolutePath).availableBytes
        if (freeBytes < manifest.fileSizeBytes + 20L * 1024L * 1024L) {
            val msg = "Insufficient phone storage (${freeBytes / (1024 * 1024)} MB free)."
            db.upsertTransfer(current.copy(state = "FAILED", errorMessage = msg, updatedAt = System.currentTimeMillis()))
            reportStatusToPc(base, client, pc.bearerToken, current.transferId, "FAILED", 0L, manifest.fileSizeBytes, 0L, msg)
            error(msg)
        }

        // Duplicate check
        val dupChapter = db.findChapterBySha256(manifest.sha256)
            ?: db.chaptersByManga.value[manifest.mangaMeta.mangaId]?.firstOrNull { it.chapterId == manifest.chapterMeta.chapterId }
        if (dupChapter != null) {
            when (current.duplicatePolicy.uppercase()) {
                "SKIP" -> {
                    val skipped = current.copy(state = "SKIPPED", transferredBytes = manifest.fileSizeBytes, updatedAt = System.currentTimeMillis())
                    db.upsertTransfer(skipped)
                    reportStatusToPc(base, client, pc.bearerToken, current.transferId, "SKIPPED_DUPLICATE", manifest.fileSizeBytes, manifest.fileSizeBytes, 0L, "Skipped duplicate")
                    return
                }
                "ASK" -> {
                    db.upsertTransfer(current.copy(state = "DUPLICATE_PROMPT", updatedAt = System.currentTimeMillis()))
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
            if (cancelledFlags[current.transferId] == true) {
                partFile.delete()
                reportStatusToPc(base, client, pc.bearerToken, current.transferId, "CANCELLED", offset, manifest.fileSizeBytes, 0L, "Cancelled")
                return
            }
            if (pausedFlags[current.transferId] == true) {
                db.upsertTransfer(current.copy(state = "PAUSED", transferredBytes = offset, updatedAt = System.currentTimeMillis()))
                reportStatusToPc(base, client, pc.bearerToken, current.transferId, "PAUSED", offset, manifest.fileSizeBytes, 0L, "Paused")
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
                if (resp.code == 409) {
                    db.upsertTransfer(current.copy(state = "PAUSED", transferredBytes = offset, updatedAt = System.currentTimeMillis()))
                    return
                }
                if (resp.code == 410) {
                    partFile.delete()
                    db.upsertTransfer(current.copy(state = "CANCELLED", transferredBytes = offset, updatedAt = System.currentTimeMillis()))
                    return
                }
                if (!resp.isSuccessful) error("Download interrupted (HTTP ${resp.code})")

                RandomAccessFile(partFile, "rw").use { raf ->
                    raf.seek(offset)
                    val buf = ByteArray(64 * 1024)
                    resp.body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            offset += n
                            sessionBytes += n
                        }
                    }
                }
            }

            val elapsedSec = ((System.currentTimeMillis() - startTime).coerceAtLeast(300L)) / 1000.0
            val speed = (sessionBytes / elapsedSec).toLong()
            current = current.copy(
                transferredBytes = offset,
                speedBytesPerSec = speed,
                state = "TRANSFERRING",
                updatedAt = System.currentTimeMillis()
            )
            db.upsertTransfer(current)
            onProgress(current)

            val pcControl = reportStatusToPc(base, client, pc.bearerToken, current.transferId, "TRANSFERRING", offset, manifest.fileSizeBytes, speed, null)
            if (pcControl == "PAUSED") {
                pausedFlags[current.transferId] = true
                db.upsertTransfer(current.copy(state = "PAUSED", updatedAt = System.currentTimeMillis()))
                return
            } else if (pcControl == "CANCELLED") {
                partFile.delete()
                db.upsertTransfer(current.copy(state = "CANCELLED", updatedAt = System.currentTimeMillis()))
                return
            }
        }

        // Verify SHA-256 and safe CBZ archive integrity before moving into library
        val actualSha = CompanionCbzArchive.computeFileSha256(partFile)
        if (!CompanionCrypto.constantTimeEquals(actualSha.lowercase(), manifest.sha256.lowercase())) {
            partFile.delete()
            val msg = "SHA-256 mismatch after transfer (archive corrupted on transit)."
            db.upsertTransfer(current.copy(state = "FAILED", errorMessage = msg, updatedAt = System.currentTimeMillis()))
            reportStatusToPc(base, client, pc.bearerToken, current.transferId, "FAILED", offset, manifest.fileSizeBytes, 0L, msg)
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
            coverPath = extractedCover?.absolutePath
        )
        val chapterEntity = AndroidChapterEntity(
            chapterId = cMeta.chapterId,
            mangaId = mMeta.mangaId,
            syncKey = syncKey,
            title = cMeta.title,
            number = cMeta.number,
            volume = cMeta.volume,
            branch = cMeta.branch,
            pageCount = maxOf(inspectedPages, cMeta.pageCount),
            cbzPath = finalCbz.absolutePath,
            archiveSha256 = actualSha,
            fileSizeBytes = finalCbz.length()
        )
        db.upsertMangaAndChapter(mangaEntity, chapterEntity)

        db.upsertTransfer(
            current.copy(
                transferredBytes = manifest.fileSizeBytes,
                state = "COMPLETED",
                localCbzPath = finalCbz.absolutePath,
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
        )
        reportStatusToPc(base, client, pc.bearerToken, current.transferId, "COMPLETED", manifest.fileSizeBytes, manifest.fileSizeBytes, current.speedBytesPerSec, "Imported on Android")
        postCompletionNotification("Received ${mMeta.title}", "${cMeta.title} imported to Android library")
    }

    private suspend fun runUploadToPc(
        pc: PairedPcEntity,
        initial: AndroidTransferEntity,
        onProgress: suspend (AndroidTransferEntity) -> Unit
    ) {
        var current = initial.copy(state = "TRANSFERRING", updatedAt = System.currentTimeMillis())
        db.upsertTransfer(current)

        val cbzFile = File(current.localCbzPath)
        require(cbzFile.exists() && cbzFile.isFile) { "Local CBZ file no longer exists." }

        val (base, client) = api.resolveBaseUrl(pc)
        val sha256 = current.sha256.ifBlank { CompanionCbzArchive.computeFileSha256(cbzFile) }
        val (pkgMeta, pageCount) = CompanionCbzArchive.inspectCbzMetadata(cbzFile)
        val manga = db.mangaList.value.firstOrNull { it.mangaId == current.mangaId }
        val ch = db.chaptersByManga.value[current.mangaId]?.firstOrNull { it.chapterId == current.chapterId }

        val chunkSize = (db.settings.value.chunkSizeKb.coerceIn(64, 1024)) * 1024
        val fileLen = cbzFile.length()
        val totalChunks = ((fileLen + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)

        val initReq = UploadInitRequest(
            transferId = current.transferId,
            fileName = cbzFile.name,
            fileSizeBytes = fileLen,
            sha256 = sha256,
            chunkSizeBytes = chunkSize,
            totalChunks = totalChunks,
            duplicatePolicy = current.duplicatePolicy,
            mangaMeta = pkgMeta?.manga ?: CompanionMangaMetaDto(
                mangaId = manga?.mangaId ?: current.mangaId,
                title = manga?.title ?: current.mangaTitle,
                altTitles = manga?.altTitles.orEmpty(),
                authors = manga?.authors.orEmpty(),
                sourceName = manga?.sourceName ?: "LOCAL_CBZ",
                url = manga?.url.orEmpty(),
                publicUrl = manga?.publicUrl.orEmpty()
            ),
            chapterMeta = pkgMeta?.chapter ?: CompanionChapterMetaDto(
                chapterId = ch?.chapterId ?: current.chapterId,
                title = ch?.title ?: current.chapterTitle,
                number = ch?.number ?: 1f,
                volume = ch?.volume ?: 0,
                branch = ch?.branch,
                pageCount = pageCount,
                sourceName = manga?.sourceName ?: "LOCAL_CBZ"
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
                db.upsertTransfer(current.copy(state = "FAILED", errorMessage = msg, updatedAt = System.currentTimeMillis()))
                error(msg)
            }
            if (!resp.isSuccessful || parsed == null) error("PC upload init failed (HTTP ${resp.code})")
            parsed
        }

        when (initResp.status) {
            "SKIPPED" -> {
                db.upsertTransfer(current.copy(state = "SKIPPED", transferredBytes = fileLen, updatedAt = System.currentTimeMillis()))
                return
            }
            "DUPLICATE_EXISTS" -> {
                db.upsertTransfer(current.copy(state = "DUPLICATE_PROMPT", updatedAt = System.currentTimeMillis()))
                return
            }
        }

        val alreadySent = initResp.receivedChunkIndices.toHashSet()
        var uploadedBytes = minOf(fileLen, alreadySent.size.toLong() * chunkSize.toLong())
        val started = System.currentTimeMillis()
        var sessionUploaded = 0L

        for (idx in 0 until totalChunks) {
            if (cancelledFlags[current.transferId] == true) {
                db.upsertTransfer(current.copy(state = "CANCELLED", transferredBytes = uploadedBytes, updatedAt = System.currentTimeMillis()))
                return
            }
            if (pausedFlags[current.transferId] == true) {
                db.upsertTransfer(current.copy(state = "PAUSED", transferredBytes = uploadedBytes, updatedAt = System.currentTimeMillis()))
                return
            }
            if (idx in alreadySent) continue

            val offset = idx.toLong() * chunkSize.toLong()
            val sliceLen = minOf(chunkSize.toLong(), fileLen - offset)
            val streamingChunkBody = object : RequestBody() {
                override fun contentType() = "application/octet-stream".toMediaType()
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

            uploadedBytes = minOf(fileLen, uploadedBytes + sliceLen)
            sessionUploaded += sliceLen
            val elapsedSec = ((System.currentTimeMillis() - started).coerceAtLeast(300L)) / 1000.0
            val speed = (sessionUploaded / elapsedSec).toLong()
            current = current.copy(
                transferredBytes = uploadedBytes,
                speedBytesPerSec = speed,
                state = "TRANSFERRING",
                updatedAt = System.currentTimeMillis()
            )
            db.upsertTransfer(current)
            onProgress(current)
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
            if (!resp.isSuccessful || parsed?.success != true) {
                error(parsed?.message ?: "Commit verification failed on PC (HTTP ${resp.code})")
            }
            parsed
        }

        db.upsertTransfer(
            current.copy(
                transferredBytes = fileLen,
                state = "COMPLETED",
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
        )
        postCompletionNotification("Sent to PC", "${current.mangaTitle} (${commitResp.message ?: "verified"})")
    }

    private fun reportStatusToPc(
        base: String,
        client: okhttp3.OkHttpClient,
        token: String,
        transferId: String,
        state: String,
        bytes: Long,
        totalBytes: Long,
        speed: Long,
        message: String?
    ): String {
        return runCatching {
            val dto = TransferStatusReportDto(transferId, state, bytes, totalBytes, speed, message)
            val req = Request.Builder()
                .url("$base/api/v1/transfers/status")
                .header("Authorization", "Bearer $token")
                .post(api.json.encodeToString(dto).toRequestBody(jsonMedia))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body.string()
                    if (body.contains("PAUSED")) "PAUSED"
                    else if (body.contains("CANCELLED")) "CANCELLED"
                    else "ACTIVE"
                } else "ACTIVE"
            }
        }.getOrDefault("ACTIVE")
    }

    private fun postCompletionNotification(title: String, message: String) {
        ensureNotificationChannel()
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((System.currentTimeMillis() % 100_000).toInt() + 100, notif) }
    }

    private fun enqueueWorker(transferId: String, mode: String) {
        ensureNotificationChannel()
        val data = workDataOf(
            KEY_TRANSFER_ID to transferId,
            KEY_TRANSFER_MODE to mode
        )
        val req = OneTimeWorkRequestBuilder<CompanionTransferWorker>()
            .setInputData(data)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniqueWork("kotatsu_tr_$transferId", ExistingWorkPolicy.REPLACE, req)
    }

    companion object {
        const val CHANNEL_ID = "kotatsu_companion_transfers"
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_TRANSFER_MODE = "transfer_mode"
    }
}

class CompanionTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val transferId = inputData.getString(TransferManager.KEY_TRANSFER_ID) ?: return Result.failure()
        val mode = inputData.getString(TransferManager.KEY_TRANSFER_MODE) ?: "DOWNLOAD_EXISTING"
        val app = applicationContext as? com.kishore.kotatsu.companion.KotatsuCompanionApp ?: return Result.failure()

        app.transferManager.ensureNotificationChannel()
        runCatching { setForeground(buildForegroundInfo("Preparing CBZ transfer...", 0)) }

        val outcome = app.transferManager.executeTransferTask(transferId, mode) { item ->
            val pct = (item.progress * 100).toInt().coerceIn(0, 100)
            val label = "${item.mangaTitle} — ${item.chapterTitle} ($pct%)"
            runCatching { setForeground(buildForegroundInfo(label, pct)) }
        }
        return if (outcome.isSuccess) {
            Result.success()
        } else {
            val err = outcome.exceptionOrNull()
            if (err is CancellationException) throw err
            app.database.transfers.value.firstOrNull { it.transferId == transferId }?.let { item ->
                if (item.state != "FAILED" && item.state != "PAUSED" && item.state != "CANCELLED" && item.state != "SKIPPED") {
                    app.database.upsertTransfer(
                        item.copy(
                            state = "FAILED",
                            errorMessage = err?.message ?: "Transfer failed",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            Result.failure()
        }
    }

    private fun buildForegroundInfo(text: String, progressPct: Int): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, TransferManager.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Kotatsu Companion Transfer")
            .setContentText(text)
            .setOngoing(true)
            .setProgress(100, progressPct, progressPct <= 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(7701, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(7701, notif)
        }
    }
}

class CompanionBackgroundSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? com.kishore.kotatsu.companion.KotatsuCompanionApp ?: return Result.success()
        if (!app.database.settings.value.autoSyncOnWifi) return Result.success()
        val pc = app.database.pairedPcs.value.firstOrNull { it.isActive } ?: return Result.success()
        app.apiClient.syncProgressWithPc(pc)
        app.transferManager.pollPendingFromPc(pc)
        return Result.success()
    }
}
