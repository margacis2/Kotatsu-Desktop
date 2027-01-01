package com.margacis2.kotatsu.android.core.downloads

import com.margacis2.kotatsu.companion.core.CbzPackageMeta
import com.margacis2.kotatsu.companion.core.CompanionCbzArchive
import com.margacis2.kotatsu.companion.core.CompanionChapterMetaDto
import com.margacis2.kotatsu.companion.core.CompanionMangaMetaDto
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArchiveExtractorUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractArchiveExtractsCbzPagesInNaturalOrderAndInspectsMeta() {
        val srcDir = tempFolder.newFolder("src_pages")
        File(srcDir, "page_10.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(srcDir, "page_2.jpg").writeBytes(byteArrayOf(5, 6, 7, 8))
        File(srcDir, "page_1.jpg").writeBytes(byteArrayOf(9, 10, 11, 12))

        val cbzFile = File(tempFolder.root, "chapter1.cbz")
        val meta = CbzPackageMeta(
            manga = CompanionMangaMetaDto(mangaId = 42L, title = "Sample Series", sourceName = "MANGADEX"),
            chapter = CompanionChapterMetaDto(chapterId = 101L, title = "Ch. 1", number = 1f, pageCount = 3)
        )
        val builtSize = CompanionCbzArchive.buildNormalizedCbz(srcDir, cbzFile, meta)
        assertTrue(builtSize > 0L)

        val outDir = tempFolder.newFolder("extracted")
        val pages = AndroidArchiveExtractor.extractArchiveToDir(cbzFile, outDir)
        assertEquals(3, pages.size)
        assertEquals("0001.jpg", pages[0].name)
        assertEquals("0002.jpg", pages[1].name)
        assertEquals("0003.jpg", pages[2].name)

        val (inspected, count) = CompanionCbzArchive.inspectCbzMetadata(cbzFile)
        assertEquals(3, count)
        assertEquals("Sample Series", inspected?.manga?.title)
        assertEquals(42L, inspected?.manga?.mangaId)
    }

    @Test
    fun supportedExtensionCheckCoversAllFormats() {
        listOf("a.cbz", "b.zip", "c.cbr", "d.rar", "e.cb7", "f.7z", "g.cbt", "h.tar", "i.pdf").forEach { name ->
            assertTrue(AndroidArchiveExtractor.isSupportedArchiveName(name), "Expected $name supported")
        }
    }
}
