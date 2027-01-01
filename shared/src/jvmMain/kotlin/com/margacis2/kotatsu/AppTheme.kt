package com.margacis2.kotatsu


import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import java.time.LocalDate
import kotlin.math.sin
import kotlin.random.Random
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.luminance


enum class AppThemeMode(val label: String, val isSeasonal: Boolean = false) {
    SYSTEM("System (Windows)"),
    DARK("Dark"),
    LIGHT("Light"),
    AMOLED("AMOLED Black"),
    MIDNIGHT_BLUE("Midnight Blue"),
    SAKURA("Sakura Pink"),
    CHRISTMAS("🎄 Christmas Special", isSeasonal = true),
    CUSTOM("🎨 Custom")
}

fun isWindowsSystemDarkMode(): Boolean {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    if (!os.contains("win")) return true
    return runCatching {
        val proc = ProcessBuilder(
            "reg", "query",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
            "/v", "AppsUseLightTheme"
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        // 0x0 = Dark mode, 0x1 = Light mode
        !out.contains("0x1")
    }.getOrDefault(true)
}

fun isChristmasSeason(today: LocalDate = LocalDate.now()): Boolean {
    return (today.monthValue == 12 && today.dayOfMonth >= 1) ||
            (today.monthValue == 1 && today.dayOfMonth <= 5)
}

fun resolveColorScheme(mode: AppThemeMode, settings: AppSettings = AppSettings()): ColorScheme {
    val accent = Color(settings.accentColorHex.toInt())
    val effectiveMode = if (mode == AppThemeMode.SYSTEM) {
        if (isWindowsSystemDarkMode()) AppThemeMode.DARK else AppThemeMode.LIGHT
    } else mode
    return when (effectiveMode) {
    AppThemeMode.SYSTEM,
    AppThemeMode.DARK -> darkColorScheme(
        primary = accent,
        secondary = accent.copy(alpha = 0.85f),
        background = Color(0xFF14161A),
        surface = Color(0xFF14161A),
        surfaceContainerLowest = Color(0xFF0F1115),
        surfaceContainerLow = Color(0xFF191C22),
        surfaceContainer = Color(0xFF1F232B),
        surfaceContainerHigh = Color(0xFF262B35),
        surfaceContainerHighest = Color(0xFF2E3440)
    )
    AppThemeMode.LIGHT -> lightColorScheme(
        primary = accent,
        secondary = accent.copy(alpha = 0.85f),
        background = Color(0xFFF6F7F9),
        surface = Color(0xFFF6F7F9),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF0F2F5),
        surfaceContainer = Color(0xFFE9ECF0),
        surfaceContainerHigh = Color(0xFFE1E5EB),
        surfaceContainerHighest = Color(0xFFD8DDE6)
    )
    AppThemeMode.AMOLED -> darkColorScheme(
        primary = accent,
        secondary = accent.copy(alpha = 0.85f),
        background = Color(0xFF000000),
        surface = Color(0xFF000000),
        surfaceContainer = Color(0xFF0A0A0A),
        surfaceContainerLow = Color(0xFF050505),
        surfaceContainerHigh = Color(0xFF121212)
    )
    AppThemeMode.MIDNIGHT_BLUE -> darkColorScheme(
        primary = Color(0xFF82B1FF),
        onPrimary = Color(0xFF002A66),
        primaryContainer = Color(0xFF13386E),
        onPrimaryContainer = Color(0xFFD6E4FF),
        secondary = Color(0xFF90CAF9),
        background = Color(0xFF0B132B),
        surface = Color(0xFF0B132B),
        surfaceContainer = Color(0xFF1C2541),
        surfaceContainerLow = Color(0xFF111A36),
        surfaceContainerHigh = Color(0xFF253256)
    )
    AppThemeMode.SAKURA -> darkColorScheme(
        primary = Color(0xFFFF80AB),
        onPrimary = Color(0xFF4A001F),
        primaryContainer = Color(0xFF6B1438),
        onPrimaryContainer = Color(0xFFFFD9E3),
        secondary = Color(0xFFF48FB1),
        background = Color(0xFF1A1016),
        surface = Color(0xFF1A1016),
        surfaceContainer = Color(0xFF281922),
        surfaceContainerLow = Color(0xFF20131B),
        surfaceContainerHigh = Color(0xFF34212C)
    )
    AppThemeMode.CHRISTMAS -> darkColorScheme(
        // Festive Crimson Red for active tabs, badges & primary buttons
        primary = Color(0xFFFF5A5F),
        onPrimary = Color(0xFF2B0004),
        primaryContainer = Color(0xFF6B141A),
        onPrimaryContainer = Color(0xFFFFDADA),

        // Frosted Pine / Evergreen accent for subtle chips & secondary elements
        secondary = Color(0xFF6BCB9A),
        onSecondary = Color(0xFF002112),
        secondaryContainer = Color(0xFF193829),
        onSecondaryContainer = Color(0xFFBCEFD3),

        // Warm Champagne Gold for offline badges & special highlights
        tertiary = Color(0xFFF6C85F),
        onTertiary = Color(0xFF261900),
        tertiaryContainer = Color(0xFF473307),
        onTertiaryContainer = Color(0xFFFFE5A8),

        // Deep Winter Slate-Navy background (makes white snowflakes & manga covers stand out!)
        background = Color(0xFF10141B),
        onBackground = Color(0xFFF1F4F9),
        surface = Color(0xFF10141B),
        onSurface = Color(0xFFF1F4F9),

        // Distinct layered cards & navigation rail so UI sections separate cleanly
        surfaceContainerLowest = Color(0xFF0B0E14),
        surfaceContainerLow = Color(0xFF151A23),
        surfaceContainer = Color(0xFF1A202B),
        surfaceContainerHigh = Color(0xFF222A38),
        surfaceContainerHighest = Color(0xFF2B3445),

        onSurfaceVariant = Color(0xFFB8C2D1),
        outline = Color(0xFF5D687A),
        outlineVariant = Color(0xFF2D3646)
    )
    AppThemeMode.CUSTOM -> {
        val bg = Color(settings.customBackgroundColor.toInt())
        val primary = Color(settings.customPrimaryColor.toInt())
        val secondary = Color(settings.customSecondaryColor.toInt())
        val card = Color(settings.customCardColor.toInt())
        val isLight = bg.luminance() > 0.5f

        if (isLight) {
            lightColorScheme(
                primary = primary,
                secondary = secondary,
                background = bg,
                surface = bg,
                surfaceContainer = card,
                surfaceContainerLow = card,
                surfaceContainerHigh = card
            )
        } else {
            darkColorScheme(
                primary = primary,
                secondary = secondary,
                background = bg,
                surface = bg,
                surfaceContainer = card,
                surfaceContainerLow = bg,
                surfaceContainerHigh = card
            )
        }
    }
    }
}

private class Snowflake(
    val xRatio: Float,
    var yNorm: Float,
    val scale: Float,
    val speedPerSec: Float,
    val driftPhase: Float,
    val driftAmp: Float,
    val alpha: Float,
    val spinDegPerSec: Float,
    var angle: Float,
    val hasBranches: Boolean
)

private fun createSnowflakeSprite(color: Color, hasBranches: Boolean, sizePx: Int = 32): androidx.compose.ui.graphics.ImageBitmap {
    val bitmap = androidx.compose.ui.graphics.ImageBitmap(sizePx, sizePx)
    val canvas = androidx.compose.ui.graphics.Canvas(bitmap)
    val drawScope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
    val density = androidx.compose.ui.unit.Density(1f)
    val dim = androidx.compose.ui.geometry.Size(sizePx.toFloat(), sizePx.toFloat())

    drawScope.draw(
        density = density,
        layoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
        canvas = canvas,
        size = dim
    ) {
        val cx = sizePx / 2f
        val cy = sizePx / 2f
        val center = Offset(cx, cy)
        val r = sizePx * 0.42f
        val strokeW = if (hasBranches) 1.7f else 1.5f

        for (arm in 0 until 6) {
            val rad = Math.toRadians(arm * 60.0)
            val dx = kotlin.math.cos(rad).toFloat()
            val dy = sin(rad).toFloat()
            val tip = Offset(cx + dx * r, cy + dy * r)

            drawLine(
                color = color,
                start = center,
                end = tip,
                strokeWidth = strokeW,
                cap = StrokeCap.Round
            )

            if (hasBranches) {
                val branchStart = Offset(cx + dx * (r * 0.56f), cy + dy * (r * 0.56f))
                val branchLen = r * 0.34f
                for (side in listOf(-42.0, 42.0)) {
                    val bRad = Math.toRadians(arm * 60.0 + side)
                    val bEnd = Offset(
                        branchStart.x + kotlin.math.cos(bRad).toFloat() * branchLen,
                        branchStart.y + sin(bRad).toFloat() * branchLen
                    )
                    drawLine(
                        color = color,
                        start = branchStart,
                        end = bEnd,
                        strokeWidth = strokeW * 0.85f,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
    return bitmap
}

@Composable
fun ChristmasSnowOverlay(modifier: Modifier = Modifier) {
    val flakes = remember {
        val rng = Random(2026)
        List(36) { idx ->
            val hasBranches = idx % 2 == 0
            Snowflake(
                xRatio = rng.nextFloat(),
                yNorm = rng.nextFloat(),
                scale = if (hasBranches) 0.36f + rng.nextFloat() * 0.14f else 0.24f + rng.nextFloat() * 0.12f,
                speedPerSec = 0.045f + rng.nextFloat() * 0.045f,
                driftPhase = rng.nextFloat() * 6.283f,
                driftAmp = 10f + rng.nextFloat() * 10f,
                alpha = if (hasBranches) 0.34f + rng.nextFloat() * 0.16f else 0.22f + rng.nextFloat() * 0.14f,
                spinDegPerSec = (if (rng.nextBoolean()) 1f else -1f) * (14f + rng.nextFloat() * 22f),
                angle = rng.nextFloat() * 360f,
                hasBranches = hasBranches
            )
        }
    }

    val isLightBg = MaterialTheme.colorScheme.background.luminance() > 0.5f
    val baseSnowColor = if (isLightBg) Color(0xFF6A9ED4) else Color.White

    // Pre-render sprites ONCE per theme background color
    val branchedSprite = remember(baseSnowColor) { createSnowflakeSprite(baseSnowColor, hasBranches = true) }
    val simpleSprite = remember(baseSnowColor) { createSnowflakeSprite(baseSnowColor, hasBranches = false) }

    val frameTickState = remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        var lastNanos = withFrameNanos { it }
        while (true) {
            kotlinx.coroutines.delay(16L) // Cap at ~60 FPS so high-refresh displays don't starve input events
            val nowNanos = withFrameNanos { it }
            val dt = ((nowNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastNanos = nowNanos

            for (flake in flakes) {
                flake.yNorm += flake.speedPerSec * dt
                if (flake.yNorm > 1.03f) {
                    flake.yNorm -= 1.06f
                }
                flake.angle = (flake.angle + flake.spinDegPerSec * dt) % 360f
            }
            frameTickState.value = nowNanos
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        // Read state ONLY inside DrawScope so the composable itself never recomposes
        if (frameTickState.value == 0L || size.width <= 0f || size.height <= 0f) return@Canvas

        for (flake in flakes) {
            val sprite = if (flake.hasBranches) branchedSprite else simpleSprite
            val xDrift = sin((flake.yNorm * 6.283f) + flake.driftPhase) * flake.driftAmp
            val cx = (flake.xRatio * size.width + xDrift).coerceIn(0f, size.width)
            val cy = flake.yNorm * size.height
            val center = Offset(cx, cy)
            val alpha = if (isLightBg) (flake.alpha * 1.35f).coerceAtMost(0.75f) else flake.alpha

            val drawW = (sprite.width * flake.scale).toInt().coerceAtLeast(1)
            val drawH = (sprite.height * flake.scale).toInt().coerceAtLeast(1)

            rotate(degrees = flake.angle, pivot = center) {
                drawImage(
                    image = sprite,
                    dstOffset = androidx.compose.ui.unit.IntOffset(
                        (cx - drawW / 2f).toInt(),
                        (cy - drawH / 2f).toInt()
                    ),
                    dstSize = androidx.compose.ui.unit.IntSize(drawW, drawH),
                    alpha = alpha
                )
            }

        }
    }
}


@Composable
fun SantaHatBadge(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val hatPath = Path().apply {
            moveTo(w * 0.1f, h * 0.75f)
            lineTo(w * 0.55f, h * 0.1f)
            lineTo(w * 0.9f, h * 0.75f)
            close()
        }
        drawPath(hatPath, color = Color(0xFFD32F2F))
        // White brim
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(w * 0.05f, h * 0.68f),
            size = androidx.compose.ui.geometry.Size(w * 0.9f, h * 0.24f)
        )
        // Pom-pom
        drawCircle(
            color = Color.White,
            radius = w * 0.14f,
            center = Offset(w * 0.55f, h * 0.12f)
        )
    }
}

private data class SnowShard(
    val startXRatio: Float,
    val startYRatio: Float,
    val vx: Float,
    val vy: Float,
    val radius: Float,
    val spin: Float,
    val isCrystal: Boolean
)

@Composable
fun CoverSnowCapOverlay(
    enabled: Boolean,
    seed: Int,
    modifier: Modifier = Modifier
) {
    if (!enabled) return

    var isShattered by remember(seed) { mutableStateOf(false) }
    var shatterProgress by remember(seed) { mutableStateOf(0f) }

    val shards = remember(seed) {
        val rng = Random(seed)
        List(24) { idx ->
            SnowShard(
                startXRatio = 0.06f + rng.nextFloat() * 0.88f,
                startYRatio = 0.03f + rng.nextFloat() * 0.12f,
                vx = (rng.nextFloat() - 0.5f) * 180f,
                vy = -55f - rng.nextFloat() * 85f,
                radius = 4.0f + rng.nextFloat() * 4.5f,
                spin = (rng.nextFloat() - 0.5f) * 720f,
                isCrystal = idx % 3 == 0
            )
        }
    }

    LaunchedEffect(isShattered) {
        if (isShattered && shatterProgress < 1f) {
            val startNanos = withFrameNanos { it }
            val durationNanos = 750_000_000L // 750ms visible shatter & tumble
            while (shatterProgress < 1f) {
                val now = withFrameNanos { it }
                shatterProgress = ((now - startNanos).toFloat() / durationNanos).coerceIn(0f, 1f)
            }
        }
    }

    if (!isShattered || shatterProgress < 1f) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(if (!isShattered) 24.dp else 130.dp)
                .then(
                    if (!isShattered) {
                        Modifier.pointerInput(seed) {
                            detectTapGestures(onTap = { isShattered = true })
                        }
                    } else Modifier
                )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                if (w <= 0f) return@Canvas

                if (!isShattered) {
                    val capH = 15.dp.toPx()
                    val snowPath = Path().apply {
                        moveTo(0f, 0f)
                        lineTo(w, 0f)
                        lineTo(w, capH * 0.65f)
                        cubicTo(w * 0.85f, capH * 1.15f, w * 0.72f, capH * 0.45f, w * 0.58f, capH * 0.95f)
                        cubicTo(w * 0.44f, capH * 1.30f, w * 0.28f, capH * 0.50f, w * 0.14f, capH * 1.00f)
                        quadraticTo(w * 0.06f, capH * 1.15f, 0f, capH * 0.70f)
                        close()
                    }
                    // Dark slate-blue drop shadow so snow cap stands out even on white covers
                    translate(top = 2.dp.toPx()) {
                        drawPath(
                            path = snowPath,
                            color = Color(0xFF162A42).copy(alpha = 0.55f)
                        )
                    }
                    // Crisp snow cap
                    drawPath(
                        path = snowPath,
                        color = Color(0xFFF8FBFF).copy(alpha = 0.96f)
                    )
                } else {
                    val t = shatterProgress
                    // Keep shards bright for the first 60% of the animation, then fade out
                    val alpha = ((1f - t) * 1.6f).coerceIn(0f, 1f)
                    val gravity = 340f

                    for (shard in shards) {
                        val sx = shard.startXRatio * w + shard.vx * t
                        val sy = shard.startYRatio * 24.dp.toPx() + shard.vy * t + 0.5f * gravity * t * t
                        val center = Offset(sx, sy)

                        rotate(degrees = shard.spin * t, pivot = center) {
                            // 1. Dark icy-blue outline/shadow behind shard for high contrast on white covers
                            drawRoundRect(
                                color = Color(0xFF1A3554).copy(alpha = alpha * 0.75f),
                                topLeft = Offset(sx - shard.radius - 1.2f, sy - shard.radius * 0.75f - 1.2f),
                                size = androidx.compose.ui.geometry.Size(
                                    (shard.radius + 1.2f) * 2f,
                                    (shard.radius * 0.75f + 1.2f) * 2f
                                )
                            )
                            // 2. Bright snow/ice chunk fill
                            drawRoundRect(
                                color = (if (shard.isCrystal) Color(0xFFBBE1FF) else Color(0xFFFFFFFF))
                                    .copy(alpha = alpha),
                                topLeft = Offset(sx - shard.radius, sy - shard.radius * 0.75f),
                                size = androidx.compose.ui.geometry.Size(shard.radius * 2f, shard.radius * 1.5f)
                            )
                        }
                    }
                }
            }
        }
    }
}
