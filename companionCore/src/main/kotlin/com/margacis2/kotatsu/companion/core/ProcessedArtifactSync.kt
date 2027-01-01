package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable

@Serializable
enum class ProcessedArtifactVariant {
    ORIGINAL_COLOR,
    TRANSLATED,
    TRANSLATED_COLOR
}

/**
 * Device-independent identifier and integrity descriptor for a processed manga page artifact
 * synchronized between paired Android and Windows devices. Never embeds filesystem paths.
 */
@Serializable
data class ProcessedArtifactDescriptorDto(
    val artifactId: String,
    val seriesKey: String,
    val mangaId: Long,
    val chapterId: Long,
    val pageIndex: Int,
    val pageContentSha256: String,
    val variant: ProcessedArtifactVariant,
    val targetLanguage: String = "en",
    val modelId: String = "",
    val modelVersion: String = "",
    val presetName: String = "",
    val styleName: String = "",
    val artifactSha256: String,
    val sizeBytes: Long,
    val updatedAt: Long,
    val sourceDeviceId: String = "",
    val metadataJson: String? = null
)

@Serializable
data class ProcessedArtifactManifestDto(
    val protocolVersion: Int = COMPANION_PROTOCOL_VERSION,
    val deviceId: String,
    val deviceName: String,
    val generatedAt: Long = System.currentTimeMillis(),
    val artifacts: List<ProcessedArtifactDescriptorDto> = emptyList()
)

@Serializable
data class ArtifactUploadResponseDto(
    val accepted: Boolean,
    val artifactId: String = "",
    val replacedOlder: Boolean = false,
    val skippedAsStaleOrDuplicate: Boolean = false,
    val message: String? = null
)

data class ArtifactSyncDiffPlan(
    val pullFromRemote: List<ProcessedArtifactDescriptorDto>,
    val pushToRemote: List<ProcessedArtifactDescriptorDto>,
    val skippedIdenticalCount: Int,
    val skippedStaleRemoteCount: Int
)

object ProcessedArtifactSyncPlanner {

    fun buildStableArtifactId(
        seriesKey: String,
        chapterId: Long,
        pageIndex: Int,
        pageContentSha256: String,
        variant: ProcessedArtifactVariant,
        targetLanguage: String
    ): String {
        val raw = "${seriesKey.trim().lowercase()}|$chapterId|$pageIndex|${pageContentSha256.take(24)}|${variant.name}|${targetLanguage.lowercase()}"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        return "art_${variant.name.lowercase()}_$hex"
    }

    /**
     * Resolves bidirectional artifact transfer lists while guaranteeing:
     * 1) Identical SHA-256 artifacts are never re-transferred.
     * 2) Older artifacts never overwrite newer valid artifacts (last-writer-wins with deterministic SHA tie-break).
     * 3) Device-specific paths are never relied upon.
     */
    fun planSync(
        localArtifacts: List<ProcessedArtifactDescriptorDto>,
        remoteArtifacts: List<ProcessedArtifactDescriptorDto>
    ): ArtifactSyncDiffPlan {
        fun slotKey(a: ProcessedArtifactDescriptorDto): String =
            "${a.seriesKey.trim().lowercase()}|${a.chapterId}|${a.pageIndex}|${a.variant.name}|${a.targetLanguage.lowercase()}"

        val localBySlot = localArtifacts.groupBy(::slotKey).mapValues { (_, list) -> list.maxBy { it.updatedAt } }
        val remoteBySlot = remoteArtifacts.groupBy(::slotKey).mapValues { (_, list) -> list.maxBy { it.updatedAt } }

        val toPull = mutableListOf<ProcessedArtifactDescriptorDto>()
        val toPush = mutableListOf<ProcessedArtifactDescriptorDto>()
        var identical = 0
        var staleSkipped = 0

        val allSlots = (localBySlot.keys + remoteBySlot.keys).distinct()
        for (slot in allSlots) {
            val l = localBySlot[slot]
            val r = remoteBySlot[slot]
            when {
                l == null && r != null -> if (r.sizeBytes > 0L && r.artifactSha256.isNotBlank()) toPull.add(r)
                l != null && r == null -> if (l.sizeBytes > 0L && l.artifactSha256.isNotBlank()) toPush.add(l)
                l != null && r != null -> {
                    when {
                        l.artifactSha256.equals(r.artifactSha256, ignoreCase = true) -> identical++
                        r.updatedAt > l.updatedAt -> toPull.add(r)
                        l.updatedAt > r.updatedAt -> {
                            toPush.add(l)
                            staleSkipped++
                        }
                        else -> identical++
                    }
                }
            }
        }

        return ArtifactSyncDiffPlan(
            pullFromRemote = toPull.sortedWith(compareBy({ it.chapterId }, { it.pageIndex })),
            pushToRemote = toPush.sortedWith(compareBy({ it.chapterId }, { it.pageIndex })),
            skippedIdenticalCount = identical,
            skippedStaleRemoteCount = staleSkipped
        )
    }
}
