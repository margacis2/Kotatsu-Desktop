package com.margacis2.kotatsu.android.core.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ColorizationIdentityUnitTest {

    @Test
    fun taskIdentity_distinguishesPagesHashesModelsAndConfigs() {
        val page0 = ColorizationTaskIdentity(
            mangaId = 100L,
            chapterId = 500L,
            archiveSha256 = "abc123",
            pageIndex = 0,
            pageContentSha256 = "hash_page_0",
            modelId = "mini_unet_16mb",
            modelVersion = "ONNX",
            presetName = "MANGA",
            styleName = "NATURAL_ANIME",
            qualityScale = 1.0f,
            preserveLineArt = true,
            descreen = false
        )
        val page1SameImage = page0.copy(pageIndex = 1)
        val page0DiffImage = page0.copy(pageContentSha256 = "hash_page_0_edited")
        val page0DiffStyle = page0.copy(styleName = "VIBRANT")
        val page0DiffModel = page0.copy(modelId = "manga_colorizer_v2_fp16")

        assertNotEquals(page0.pageBindingSeed(), page1SameImage.pageBindingSeed())
        assertNotEquals(page0.taskKey(), page1SameImage.taskKey())
        assertNotEquals(page0.taskKey(), page0DiffImage.taskKey())
        assertNotEquals(page0.configDirKey(), page0DiffStyle.configDirKey())
        assertNotEquals(page0.configDirKey(), page0DiffModel.configDirKey())
    }

    @Test
    fun panelModelUrls_pointToVerifiedHuggingFacePaths() {
        val rfDetr = AndroidPanelModelVariant.HIGH_PRECISION_121MB
        assertTrue(rfDetr.downloadUrl.contains("manga-panel-rfdetr-med-576.onnx"))
        assertEquals(576, rfDetr.inputSize)
        val yolo = AndroidPanelModelVariant.FAST_10MB
        assertTrue(yolo.downloadUrl.contains("manga_panel_detector_fp32_1024.onnx"))
        assertEquals(1024, yolo.inputSize)
    }
}
