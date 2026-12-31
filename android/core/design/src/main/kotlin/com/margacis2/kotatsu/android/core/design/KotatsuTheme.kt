package com.margacis2.kotatsu.android.core.design

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import com.margacis2.kotatsu.android.core.common.AndroidSettings
import com.margacis2.kotatsu.android.core.common.AndroidThemeMode
import com.margacis2.kotatsu.android.core.common.AndroidVisualStyle
import java.io.File

private val InkDarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFF2B7BFF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF0B2E66),
    onPrimaryContainer = Color(0xFFD6E6FF),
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
    surface = Color(0xFF040508),
    surfaceContainerLow = Color(0xFF0A0D12),
    surfaceContainer = Color(0xFF10141C),
    surfaceContainerHigh = Color(0xFF161C28)
)

private val MidnightBlueColors: ColorScheme = InkDarkColors.copy(
    primary = Color(0xFF82B1FF),
    onPrimary = Color(0xFF002A66),
    primaryContainer = Color(0xFF13386E),
    onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = Color(0xFF90CAF9),
    background = Color(0xFF0B132B),
    surface = Color(0xFF0B132B),
    surfaceContainerLow = Color(0xFF111A36),
    surfaceContainer = Color(0xFF1C2541),
    surfaceContainerHigh = Color(0xFF253256)
)

private val SakuraColors: ColorScheme = InkDarkColors.copy(
    primary = Color(0xFFFF80AB),
    onPrimary = Color(0xFF4A001F),
    primaryContainer = Color(0xFF6B1438),
    onPrimaryContainer = Color(0xFFFFD9E3),
    secondary = Color(0xFFF48FB1),
    background = Color(0xFF1A1016),
    surface = Color(0xFF1A1016),
    surfaceContainerLow = Color(0xFF20131B),
    surfaceContainer = Color(0xFF281922),
    surfaceContainerHigh = Color(0xFF34212C)
)

private val PaperLightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFF0060F0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E6FF),
    onPrimaryContainer = Color(0xFF001C4D),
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

data class ResolvedThemeExtras(
    val cardBgColor: Color,
    val navBarColor: Color,
    val readerBgColor: Color,
    val readerControlsColor: Color
)

val LocalKotatsuImageLoader = staticCompositionLocalOf<ImageLoader?> { null }
val LocalVisualStyle = staticCompositionLocalOf { AndroidVisualStyle.MATERIAL }
val LocalThemeExtras = staticCompositionLocalOf {
    ResolvedThemeExtras(
        cardBgColor = Color(0xFF192030),
        navBarColor = Color(0xFF101520),
        readerBgColor = Color(0xFF000000),
        readerControlsColor = Color(0xD6000000)
    )
}

fun parseHexColorToArgbLong(hex: String): Long? {
    val cleaned = hex.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
    if (cleaned.length !in setOf(6, 8)) return null
    val parsed = cleaned.toLongOrNull(16) ?: return null
    return if (cleaned.length == 6) (0xFF000000L or parsed) else parsed
}

fun parseHexColorOrNull(hex: String): Color? =
    parseHexColorToArgbLong(hex)?.let { Color(it.toInt()) }

fun argbLongToHexString(argb: Long, includeAlpha: Boolean = false): String =
    if (includeAlpha) String.format("#%08X", argb.toInt())
    else String.format("#%06X", 0xFFFFFF and argb.toInt())

fun Color.toHexRgb(): String = String.format("#%06X", 0xFFFFFF and toArgb())

private fun contrastOnColor(bg: Color): Color =
    if (bg.luminance() > 0.48f) Color(0xFF121620) else Color(0xFFF6F8FC)

private fun buildCustomSchemeFromColors(
    primary: Color,
    secondary: Color,
    background: Color,
    surface: Color,
    cardBg: Color
): ColorScheme {
    val isDark = background.luminance() < 0.45f
    val onPrimary = contrastOnColor(primary)
    val onSecondary = contrastOnColor(secondary)
    val onBg = contrastOnColor(background)
    val onSurf = contrastOnColor(surface)
    val outline = onBg.copy(alpha = 0.22f)
    val containerHigh = if (isDark) {
        Color(
            red = (cardBg.red + 0.06f).coerceIn(0f, 1f),
            green = (cardBg.green + 0.06f).coerceIn(0f, 1f),
            blue = (cardBg.blue + 0.06f).coerceIn(0f, 1f),
            alpha = 1f
        )
    } else {
        Color(
            red = (cardBg.red - 0.05f).coerceIn(0f, 1f),
            green = (cardBg.green - 0.05f).coerceIn(0f, 1f),
            blue = (cardBg.blue - 0.05f).coerceIn(0f, 1f),
            alpha = 1f
        )
    }
    return if (isDark) {
        darkColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primary.copy(alpha = 0.24f),
            onPrimaryContainer = onBg,
            secondary = secondary,
            onSecondary = onSecondary,
            secondaryContainer = secondary.copy(alpha = 0.22f),
            onSecondaryContainer = onBg,
            background = background,
            onBackground = onBg,
            surface = surface,
            onSurface = onSurf,
            surfaceVariant = cardBg,
            onSurfaceVariant = onSurf.copy(alpha = 0.72f),
            surfaceContainerLow = surface,
            surfaceContainer = cardBg,
            surfaceContainerHigh = containerHigh,
            outlineVariant = outline
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = onPrimary,
            primaryContainer = primary.copy(alpha = 0.16f),
            onPrimaryContainer = onBg,
            secondary = secondary,
            onSecondary = onSecondary,
            secondaryContainer = secondary.copy(alpha = 0.16f),
            onSecondaryContainer = onBg,
            background = background,
            onBackground = onBg,
            surface = surface,
            onSurface = onSurf,
            surfaceVariant = cardBg,
            onSurfaceVariant = onSurf.copy(alpha = 0.7f),
            surfaceContainerLow = surface,
            surfaceContainer = cardBg,
            surfaceContainerHigh = containerHigh,
            outlineVariant = outline
        )
    }
}

fun isSystemReducedMotion(context: Context): Boolean {
    return runCatching {
        val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        scale == 0f
    }.getOrDefault(false)
}

fun effectiveAnimDuration(settings: AndroidSettings, context: Context, defaultMs: Int = 210): Int =
    if (settings.reducedMotion || isSystemReducedMotion(context)) 0 else defaultMs

@Composable
fun KotatsuAndroidTheme(
    settings: AndroidSettings,
    imageLoader: ImageLoader? = null,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val winTheme = settings.syncedWindowsTheme

    val useWindowsPalette = (settings.themeMode == AndroidThemeMode.WINDOWS_SYNCED || settings.followWindowsTheme) && winTheme != null
    val winThemeIsDark = if (winTheme != null) {
        when {
            winTheme.themeMode.equals("LIGHT", ignoreCase = true) -> false
            winTheme.themeMode.equals("SYSTEM", ignoreCase = true) -> winTheme.isSystemDark
            else -> true
        }
    } else true

    val effectiveDark = when {
        useWindowsPalette -> winThemeIsDark
        settings.themeMode == AndroidThemeMode.CUSTOM -> Color(settings.customBackgroundColorHex.toInt()).luminance() < 0.45f
        settings.themeMode == AndroidThemeMode.LIGHT -> false
        settings.themeMode == AndroidThemeMode.SYSTEM -> systemDark
        else -> true
    }

    val baseScheme = when {
        useWindowsPalette -> {
            val baseWin = buildCustomSchemeFromColors(
                primary = Color(winTheme.primaryColorHex.toInt()),
                secondary = Color(winTheme.secondaryColorHex.toInt()),
                background = Color(winTheme.backgroundColorHex.toInt()),
                surface = Color(winTheme.surfaceColorHex.toInt()),
                cardBg = Color(winTheme.cardColorHex.toInt())
            )
            if (winTheme.themeMode.equals("AMOLED", ignoreCase = true)) {
                baseWin.copy(background = Color.Black, surface = Color(0xFF040508))
            } else baseWin
        }
        settings.themeMode == AndroidThemeMode.CUSTOM -> {
            val p = Color(settings.customPrimaryColorHex.toInt())
            val s = Color(settings.customSecondaryColorHex.toInt())
            val b = Color(settings.customBackgroundColorHex.toInt())
            val sf = Color(settings.customSurfaceColorHex.toInt())
            val c = Color(settings.customCardColorHex.toInt())
            buildCustomSchemeFromColors(p, s, b, sf, c)
        }
        settings.useDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val dyn = if (effectiveDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            if (settings.themeMode == AndroidThemeMode.AMOLED) {
                dyn.copy(background = Color.Black, surface = Color(0xFF040508))
            } else dyn
        }
        settings.themeMode == AndroidThemeMode.AMOLED -> AmoledColors
        settings.themeMode == AndroidThemeMode.MIDNIGHT_BLUE -> MidnightBlueColors
        settings.themeMode == AndroidThemeMode.SAKURA -> SakuraColors
        settings.themeMode == AndroidThemeMode.LIGHT -> PaperLightColors
        settings.themeMode == AndroidThemeMode.SYSTEM && !systemDark -> PaperLightColors
        else -> InkDarkColors
    }

    val scheme = when {
        settings.syncWindowsAccent && winTheme != null && !useWindowsPalette -> {
            val wp = Color(winTheme.primaryColorHex.toInt())
            val ws = Color(winTheme.secondaryColorHex.toInt())
            baseScheme.copy(
                primary = wp,
                onPrimary = contrastOnColor(wp),
                primaryContainer = wp.copy(alpha = if (effectiveDark) 0.24f else 0.16f),
                secondary = ws,
                onSecondary = contrastOnColor(ws)
            )
        }
        !settings.useDynamicColor && settings.accentColorHex != 0L &&
            settings.themeMode != AndroidThemeMode.CUSTOM &&
            !useWindowsPalette &&
            settings.themeMode != AndroidThemeMode.MIDNIGHT_BLUE &&
            settings.themeMode != AndroidThemeMode.SAKURA -> {
            val customAccent = Color(settings.accentColorHex.toInt())
            baseScheme.copy(
                primary = customAccent,
                primaryContainer = customAccent.copy(alpha = if (effectiveDark) 0.22f else 0.14f)
            )
        }
        else -> baseScheme
    }

    val extras = ResolvedThemeExtras(
        cardBgColor = if (settings.themeMode == AndroidThemeMode.CUSTOM) {
            Color(settings.customCardColorHex.toInt())
        } else scheme.surfaceContainer,
        navBarColor = if (settings.themeMode == AndroidThemeMode.CUSTOM) {
            Color(settings.customNavBarColorHex.toInt())
        } else scheme.surfaceContainerLow,
        readerBgColor = if (settings.themeMode == AndroidThemeMode.CUSTOM) {
            Color(settings.customReaderBgHex.toInt())
        } else Color(settings.readerBackground.argb.toInt()),
        readerControlsColor = if (settings.themeMode == AndroidThemeMode.CUSTOM) {
            Color(settings.customReaderControlsHex.toInt())
        } else Color.Black.copy(alpha = 0.84f)
    )

    CompositionLocalProvider(
        LocalKotatsuImageLoader provides imageLoader,
        LocalVisualStyle provides settings.visualStyle,
        LocalThemeExtras provides extras
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = EditorialTypography,
            shapes = EditorialShapes,
            content = content
        )
    }
}

@Composable
fun EditorialCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    cornerRadius: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val style = LocalVisualStyle.current
    val bg = when (style) {
        AndroidVisualStyle.GLASS -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.82f)
        AndroidVisualStyle.MINIMAL -> MaterialTheme.colorScheme.surface
        AndroidVisualStyle.MATERIAL -> MaterialTheme.colorScheme.surfaceContainer
    }
    val border = when (style) {
        AndroidVisualStyle.GLASS -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
        AndroidVisualStyle.MINIMAL -> BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        AndroidVisualStyle.MATERIAL -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
    }
    if (onClick != null) {
        val interactionSource = remember { MutableInteractionSource() }
        val pressed by interactionSource.collectIsPressedAsState()
        val scale by animateFloatAsState(
            targetValue = if (pressed) 0.982f else 1f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioNoBouncy),
            label = "card_press_scale"
        )
        Surface(
            onClick = onClick,
            interactionSource = interactionSource,
            shape = RoundedCornerShape(cornerRadius),
            color = bg,
            border = border,
            modifier = modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
        ) { Column(content = content) }
    } else {
        Surface(
            shape = RoundedCornerShape(cornerRadius),
            color = bg,
            border = border,
            modifier = modifier
        ) { Column(content = content) }
    }
}

@Composable
fun ShimmerBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp)
) {
    val baseColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val highlightColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.92f)
    val transition = rememberInfiniteTransition(label = "shimmer")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1050, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_x"
    )
    val brush = Brush.linearGradient(
        colors = listOf(baseColor, highlightColor, baseColor),
        start = Offset(x = -300f + progress * 900f, y = 0f),
        end = Offset(x = progress * 900f, y = 260f)
    )
    Box(
        modifier = modifier
            .clip(shape)
            .background(brush)
    )
}

@Composable
fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    dotColor: Color? = null
) {
    val animBg by animateColorAsState(
        targetValue = containerColor,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "pill_bg"
    )
    val animFg by animateColorAsState(
        targetValue = contentColor,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "pill_fg"
    )
    Surface(
        modifier = modifier,
        color = animBg,
        contentColor = animFg,
        shape = RoundedCornerShape(50)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (dotColor != null) {
                Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    subtitle: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel, maxLines = 1, softWrap = false)
            }
        }
    }
}

/**
 * Unified single-slot toggle button for AI models:
 * shows "Activate" when inactive and "Deactivate" in the exact same position when active.
 */
@Composable
fun ModelActivationToggleButton(
    isActive: Boolean,
    onActivate: () -> Unit,
    onDeactivate: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    AnimatedContent(
        targetState = isActive,
        transitionSpec = {
            fadeIn(tween(160)) togetherWith fadeOut(tween(120))
        },
        modifier = modifier,
        label = "model_activate_toggle"
    ) { active ->
        if (active) {
            OutlinedButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onDeactivate()
                },
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f))
            ) {
                Text("Deactivate", maxLines = 1, softWrap = false)
            }
        } else {
            Button(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onActivate()
                }
            ) {
                Text("Activate", maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
fun MangaCoverArtwork(
    localCoverPath: String?,
    remoteCoverUrl: String?,
    title: String,
    modifier: Modifier = Modifier,
    refererUrl: String = "",
    pcImageLoader: Pair<ImageLoader, String>? = null,
    blurNsfw: Boolean = false
) {
    val ctx = LocalContext.current
    val sharedLoader = LocalKotatsuImageLoader.current
    val file = localCoverPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
    val imgMod = if (blurNsfw) Modifier.fillMaxSize().blur(18.dp) else Modifier.fillMaxSize()

    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(12.dp)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
        when {
            file != null -> {
                AsyncImage(
                    model = file,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = imgMod
                )
            }
            !remoteCoverUrl.isNullOrBlank() -> {
                val req = ImageRequest.Builder(ctx)
                    .data(remoteCoverUrl)
                    .apply {
                        if (refererUrl.startsWith("http", ignoreCase = true)) {
                            httpHeaders(NetworkHeaders.Builder().set("Referer", refererUrl).build())
                        }
                    }
                    .build()
                if (sharedLoader != null) {
                    AsyncImage(
                        model = req,
                        imageLoader = sharedLoader,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = imgMod
                    )
                } else {
                    AsyncImage(
                        model = req,
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier = imgMod
                    )
                }
            }
            pcImageLoader != null -> {
                val (loader, url) = pcImageLoader
                AsyncImage(
                    model = ImageRequest.Builder(ctx).data(url).build(),
                    imageLoader = loader,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = imgMod
                )
            }
            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    MaterialTheme.colorScheme.secondaryContainer
                                )
                            )
                        )
                        .padding(8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title.take(20),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (blurNsfw) {
            Surface(
                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.58f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    "18+",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
        }
    }
}

@Composable
fun StatePlaceholderCard(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    EditorialCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (actionLabel != null && onAction != null) {
                Button(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}
