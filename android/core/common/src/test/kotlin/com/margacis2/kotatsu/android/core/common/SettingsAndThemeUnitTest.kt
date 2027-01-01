package com.margacis2.kotatsu.android.core.common

import com.margacis2.kotatsu.companion.core.CompanionThemeDto
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsAndThemeUnitTest {

    @Test
    fun androidSettingsJsonRoundtrip_preservesCustomThemeLanguagesAndAiProfile() {
        val original = AndroidSettings(
            themeModeName = AndroidThemeMode.CUSTOM.name,
            aiPerformanceProfileName = AndroidAiPerformanceProfile.BATTERY_SAVER.name,
            autoColorizeEnabled = true,
            autoColorizeQueueDepth = 2,
            selectedBrowseLanguages = setOf("en", "ta", "ja"),
            favoriteSourceNames = setOf("MANGADEX", "MANGATOWN"),
            followWindowsTheme = false,
            syncWindowsAccent = true,
            syncedWindowsTheme = CompanionThemeDto(
                themeMode = "MIDNIGHT_BLUE",
                visualStyle = "GLASS",
                isSystemDark = true,
                primaryColorHex = 0xFF82B1FF
            ),
            customPrimaryColorHex = 0xFF3E8EF7L,
            customSecondaryColorHex = 0xFF2AA876L,
            customBackgroundColorHex = 0xFF0B132BL,
            customSurfaceColorHex = 0xFF111A36L,
            customCardColorHex = 0xFF1C2541L,
            customNavBarColorHex = 0xFF090F22L,
            customReaderBgHex = 0xFF000000L,
            customReaderControlsHex = 0xDD0B132BL
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val encoded = json.encodeToString(original)
        val decoded = json.decodeFromString<AndroidSettings>(encoded)
        assertEquals(original, decoded)
        assertEquals(setOf("en", "ta", "ja"), decoded.selectedBrowseLanguages)
        assertEquals(0xFF3E8EF7L, decoded.customPrimaryColorHex)
        assertEquals(AndroidThemeMode.CUSTOM, decoded.themeMode)
    }
}
