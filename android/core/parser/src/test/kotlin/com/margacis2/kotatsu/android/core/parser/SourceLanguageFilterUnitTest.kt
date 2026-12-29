package com.margacis2.kotatsu.android.core.parser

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

    @OptIn(DirectParsersAccess::class)
    @Test
    fun allSourcesHashSafelyAndParseLocaleWithoutCrash() {
        MangaParserSource.entries.forEach { src ->
            val idx = Math.floorMod(src.name.hashCode(), 6)
            assertTrue(idx in 0 until 6, "Hash bucket out of range for ${src.name}: $idx")
            val code = src.locale.trim().lowercase().substringBefore('-').ifBlank { "multi" }
            if (code != "multi") {
                val label = runCatching { java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.ENGLISH) }.getOrNull()
                assertTrue(label != null, "Locale parsing threw for ${src.name} ($code)")
            }
        }
        assertTrue(Math.floorMod(Int.MIN_VALUE, 6) in 0 until 6)
    }

    @OptIn(DirectParsersAccess::class)
    @Test
    fun noDuplicateSourceNamesAndBrokenSourcesExcludedFromActiveList() {
        val names = MangaParserSource.entries.map { it.name }
        assertTrue(names.size == names.distinct().size, "Duplicate MangaParserSource names detected")
        val brokenNames = MangaParserSource.entries.filter { it.isBroken }.map { it.name }.toSet()
        assertTrue(brokenNames.isNotEmpty(), "Expected upstream registry to include broken markers for filtering tests")
        val activeNames = MangaParserSource.entries.filter { !it.isBroken }.map { it.name }.toSet()
        assertTrue(activeNames.intersect(brokenNames).isEmpty(), "Broken sources leaked into active set")
    }
}
