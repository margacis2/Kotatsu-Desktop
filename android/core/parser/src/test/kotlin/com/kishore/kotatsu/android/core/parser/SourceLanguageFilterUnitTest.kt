package com.kishore.kotatsu.android.core.parser

import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.model.MangaParserSource
import kotlin.test.Test
import kotlin.test.assertTrue

class SourceLanguageFilterUnitTest {

    @OptIn(DirectParsersAccess::class)
    @Test
    fun registeredParsersExposeManySourcesAndMultiLanguages() {
        val active = MangaParserSource.entries.filter { !it.isBroken }
        assertTrue(active.size >= 150, "Expected >=150 registered non-broken parser sources, found ${active.size}")
        val locales = active.map { it.locale.trim().lowercase().substringBefore('-').ifBlank { "multi" } }.toSet()
        assertTrue("en" in locales)
        assertTrue("ja" in locales || "id" in locales || "es" in locales)
        assertTrue(locales.size >= 8, "Expected >=8 source languages registered, got $locales")
    }
}
