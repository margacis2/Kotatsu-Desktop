package com.margacis2.kotatsu

import com.margacis2.kotatsu.ai.colorization.ColorizationContentPreset
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaParserSource

enum class DetectedComicCategory(val label: String) {
    MANGA("Manga"),
    MANHWA("Manhwa"),
    MANHUA("Manhua"),
    WEBTOON("Webtoon"),
    COMICS("Comics")
}

data class ComicFormatClassification(
    val category: DetectedComicCategory,
    val isWebtoonDefault: Boolean,
    val contentPreset: ColorizationContentPreset
)

object ComicFormatDetector {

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

    @OptIn(DirectParsersAccess::class)
    fun detect(manga: Manga, source: MangaParserSource): ComicFormatClassification {
        return detectFromMetadata(
            title = manga.title,
            altTitles = manga.altTitles,
            tags = manga.tags.map { it.title },
            sourceName = source.name,
            sourceTitle = source.title,
            sourceLocale = source.locale,
            sourceContentTypeName = source.contentType.name
        )
    }

    fun detectFromMetadata(
        title: String,
        altTitles: Collection<String> = emptyList(),
        tags: Collection<String> = emptyList(),
        sourceName: String = "",
        sourceTitle: String = "",
        sourceLocale: String = "",
        sourceContentTypeName: String = "MANGA"
    ): ComicFormatClassification {
        val normLocale = sourceLocale.trim().lowercase()
        val normContent = sourceContentTypeName.trim().uppercase()
        val srcText = "$sourceName $sourceTitle".lowercase()
        val tagSet = tags.map { it.trim().lowercase() }
        val titleText = (listOf(title) + altTitles).joinToString(" ").lowercase()

        val hasWebtoonStripTag = tagSet.any { tag ->
            webtoonStripHints.any { hint -> tag.contains(hint) }
        }
        val hasManhwaTagOrTitle = tagSet.any { it.contains("manhwa") } || titleText.contains("manhwa")
        val hasManhuaTagOrTitle = tagSet.any { it.contains("manhua") } || titleText.contains("manhua")
        val hasWebtoonTagOrSource = hasWebtoonStripTag ||
            srcText.contains("webtoon") ||
            titleText.contains("webtoon")

        val isManhwa = normContent == "MANHWA" ||
            normLocale == "ko" ||
            hasManhwaTagOrTitle ||
            manhwaHints.any { srcText.contains(it) }

        val isManhua = normContent == "MANHUA" ||
            normLocale == "zh" || normLocale.startsWith("zh-") || normLocale.startsWith("zh_") ||
            hasManhuaTagOrTitle ||
            manhuaHints.any { srcText.contains(it) }

        val isExplicitWebtoon = normContent == "WEBTOON" || hasWebtoonTagOrSource

        return when {
            isManhwa -> ComicFormatClassification(
                category = DetectedComicCategory.MANHWA,
                isWebtoonDefault = true,
                contentPreset = ColorizationContentPreset.MANHWA
            )
            isManhua -> ComicFormatClassification(
                category = DetectedComicCategory.MANHUA,
                isWebtoonDefault = true,
                contentPreset = ColorizationContentPreset.MANHUA
            )
            isExplicitWebtoon -> ComicFormatClassification(
                category = DetectedComicCategory.WEBTOON,
                isWebtoonDefault = true,
                contentPreset = if (normContent == "COMICS") ColorizationContentPreset.COMICS else ColorizationContentPreset.MANHWA
            )
            normContent == "COMICS" -> ComicFormatClassification(
                category = DetectedComicCategory.COMICS,
                isWebtoonDefault = false,
                contentPreset = ColorizationContentPreset.COMICS
            )
            else -> ComicFormatClassification(
                category = DetectedComicCategory.MANGA,
                isWebtoonDefault = false,
                contentPreset = ColorizationContentPreset.MANGA
            )
        }
    }
}
