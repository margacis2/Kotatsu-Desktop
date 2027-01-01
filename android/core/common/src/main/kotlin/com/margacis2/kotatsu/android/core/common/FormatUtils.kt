package com.margacis2.kotatsu.android.core.common

import com.margacis2.kotatsu.companion.core.colorization.SharedContentPreset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DetectedFormatCategory(val label: String) {
    MANGA("Manga"),
    MANHWA("Manhwa"),
    MANHUA("Manhua"),
    WEBTOON("Webtoon"),
    COMICS("Comics")
}

data class FormatClassification(
    val category: DetectedFormatCategory,
    val isWebtoonDefault: Boolean,
    val colorPreset: SharedContentPreset
)

object FormatUtils {

    private val manhwaHints = listOf(
        "manhwa", "korean", "naver", "kakao", "kakaopage", "lezhin",
        "tappytoon", "toomics", "toptoon", "toonily", "asura", "reaper"
    )
    private val manhuaHints = listOf(
        "manhua", "chinese", "bilibilicomics", "ac.qq", "kuaikan", "manhuaplus", "manhuaus"
    )
    private val webtoonStripHints = listOf(
        "webtoon", "long strip", "long-strip", "vertical scrolling", "vertical strip", "scroll"
    )

    fun formatSizeBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return if (mb < 1024.0) String.format(Locale.US, "%.1f MB", mb)
        else String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun formatTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "Never"
        return SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date(epochMs))
    }

    fun normalizeTitle(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun classifyMangaFormat(
        title: String,
        altTitles: Collection<String> = emptyList(),
        tags: Collection<String> = emptyList(),
        sourceName: String = "",
        sourceTitle: String = "",
        sourceLocale: String = "",
        sourceContentTypeName: String = "MANGA"
    ): FormatClassification {
        val normLocale = sourceLocale.trim().lowercase(Locale.US)
        val normContent = sourceContentTypeName.trim().uppercase(Locale.US)
        val srcText = "$sourceName $sourceTitle".lowercase(Locale.US)
        val tagSet = tags.map { it.trim().lowercase(Locale.US) }
        val titleText = (listOf(title) + altTitles).joinToString(" ").lowercase(Locale.US)

        val hasStripTag = tagSet.any { tag -> webtoonStripHints.any { hint -> tag.contains(hint) } }
        val isManhwa = normContent == "MANHWA" ||
            normLocale == "ko" ||
            tagSet.any { it.contains("manhwa") } ||
            titleText.contains("manhwa") ||
            manhwaHints.any { srcText.contains(it) }
        val isManhua = normContent == "MANHUA" ||
            normLocale == "zh" || normLocale.startsWith("zh-") || normLocale.startsWith("zh_") ||
            tagSet.any { it.contains("manhua") } ||
            titleText.contains("manhua") ||
            manhuaHints.any { srcText.contains(it) }
        val isWebtoon = normContent == "WEBTOON" || hasStripTag || srcText.contains("webtoon") || titleText.contains("webtoon")

        return when {
            isManhwa -> FormatClassification(DetectedFormatCategory.MANHWA, true, SharedContentPreset.MANHWA)
            isManhua -> FormatClassification(DetectedFormatCategory.MANHUA, true, SharedContentPreset.MANHUA)
            isWebtoon -> FormatClassification(
                DetectedFormatCategory.WEBTOON,
                true,
                if (normContent == "COMICS") SharedContentPreset.COMICS else SharedContentPreset.MANHWA
            )
            normContent == "COMICS" -> FormatClassification(DetectedFormatCategory.COMICS, false, SharedContentPreset.COMICS)
            else -> FormatClassification(DetectedFormatCategory.MANGA, false, SharedContentPreset.MANGA)
        }
    }

    val openSourceNotices = listOf(
        "Kotatsu-Redo (Upstream Android)" to "GNU GPL v3.0 — github.com/Kotatsu-Redo/Kotatsu-Redo (Koitharu, ztimms73, clquwu, Atraphone, infyProductions, oersen, gekka200, dragonx943, Anonymouss76 & contributors)",
        "kotatsu-parsers-redo" to "GNU GPL v3.0 — Upstream parser ecosystem",
        "Kotatsu-Redo (Fork)" to "GNU GPL v3.0 — Fork maintained by margacis2 (github.com/margacis2/Kotatsu-Desktop)",
        "Kotlin, Coroutines & Serialization" to "Apache License 2.0 — JetBrains",
        "Jetpack Compose, Material 3, CameraX & WorkManager" to "Apache License 2.0 — Google AndroidX",
        "Compose Multiplatform & Skiko" to "Apache License 2.0 — JetBrains",
        "OkHttp & OkHttp DoH" to "Apache License 2.0 — Square, Inc.",
        "Coil 3 Image Loading" to "Apache License 2.0 — Coil Contributors",
        "ZXing Core & Jsoup" to "Apache-2.0 / MIT — ZXing Contributors & Jonathan Hedley",
        "Microsoft ONNX Runtime Android" to "MIT License — Microsoft Corporation",
        "SQLite, junrar, Apache Commons Compress & XZ" to "Public Domain / Apache-2.0 / Junrar License",
        "Open-Source ONNX AI Models" to "Mini-UNet (Unlicense), Manga-Colorization-v2 (MIT — qweasdd), ColorUNet-Manga (MIT), DDColor (Apache-2.0), Manga Light Colorizer v6 (CC-BY-NC-SA-4.0 — sharky172), Sana Manga Coloring (Apache-2.0), Fast YOLO Panel Detector",
        "AI Manga Translation ONNX Models" to "Comic Text & Bubble Detector (Apache-2.0 — ogkalu), PaddleOCR PP-OCRv3/v5 (Apache-2.0 — PaddlePaddle/monkt), Manga-OCR KV-Cache (Apache-2.0 — kha-white/salasebas), OPUS-MT JA/KO/ZH->EN (Apache-2.0 / CC-BY-4.0 — Helsinki-NLP/Xenova), LaMa Manga Inpainting (Apache-2.0 — Liiesl/g-ronimo)"
    )
}
