package com.kishore.kotatsu.companion.ui

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kishore.kotatsu.companion.data.AndroidSettings
import com.kishore.kotatsu.companion.data.AndroidThemeMode

private val InkDarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFFFF6B4A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF47201A),
    onPrimaryContainer = Color(0xFFFFDAD2),
    secondary = Color(0xFF56CCF2),
    onSecondary = Color(0xFF042636),
    secondaryContainer = Color(0xFF153447),
    onSecondaryContainer = Color(0xFFC7ECFF),
    tertiary = Color(0xFFFFCA80),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFEDF2FA),
    surface = Color(0xFF101520),
    onSurface = Color(0xFFEDF2FA),
    surfaceVariant = Color(0xFF1A2232),
    onSurfaceVariant = Color(0xFF9BA8BD),
    surfaceContainerLow = Color(0xFF131926),
    surfaceContainer = Color(0xFF192030),
    surfaceContainerHigh = Color(0xFF212B3E),
    outlineVariant = Color(0xFF2C374E),
    error = Color(0xFFFF6E6E)
)

private val AmoledColors: ColorScheme = InkDarkColors.copy(
    background = Color(0xFF000000),
    surface = Color(0xFF05070B),
    surfaceContainerLow = Color(0xFF0C0F16),
    surfaceContainer = Color(0xFF121620),
    surfaceContainerHigh = Color(0xFF181E2B)
)

private val PaperLightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFFD8432E),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDAD3),
    onPrimaryContainer = Color(0xFF410E06),
    secondary = Color(0xFF1967D2),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD6E6FF),
    onSecondaryContainer = Color(0xFF072B61),
    tertiary = Color(0xFF9A5B13),
    background = Color(0xFFF8F6F2),
    onBackground = Color(0xFF141821),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF141821),
    surfaceVariant = Color(0xFFECEAE4),
    onSurfaceVariant = Color(0xFF5A6475),
    surfaceContainerLow = Color(0xFFF2EFE9),
    surfaceContainer = Color(0xFFEBE7DF),
    surfaceContainerHigh = Color(0xFFE2DDD3),
    outlineVariant = Color(0xFFD1CCC2)
)

private val EditorialTypography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
        lineHeight = 25.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp
    )
)

private val EditorialShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp)
)

fun isSystemReducedMotion(context: Context): Boolean {
    return runCatching {
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        scale == 0f
    }.getOrDefault(false)
}

fun effectiveAnimDuration(settings: AndroidSettings, context: Context, defaultMs: Int = 220): Int =
    if (settings.reducedMotion || isSystemReducedMotion(context)) 0 else defaultMs

@Composable
fun KotatsuCompanionTheme(
    settings: AndroidSettings,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val scheme = when (settings.themeMode) {
        AndroidThemeMode.AMOLED -> AmoledColors
        AndroidThemeMode.LIGHT -> PaperLightColors
        AndroidThemeMode.DARK -> InkDarkColors
        AndroidThemeMode.SYSTEM -> if (systemDark) InkDarkColors else PaperLightColors
    }
    MaterialTheme(
        colorScheme = scheme,
        typography = EditorialTypography,
        shapes = EditorialShapes,
        content = content
    )
}
