package com.kishore.kotatsu

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private data class DesktopTutorialItem(
    val title: String,
    val badge: String,
    val icon: ImageVector,
    val summary: String,
    val steps: List<String>
)

private val desktopTutorialItems = listOf(
    DesktopTutorialItem(
        title = "AI Manga Colorization Studio & 4-Mode Viewer",
        badge = "COLOR",
        icon = Icons.Rounded.Palette,
        summary = "Colorize single pages or full chapters on PC DirectML GPU / CPU and compare side-by-side.",
        steps = listOf(
            "Open any manga chapter and click AI Colorizer in the reader HUD.",
            "Choose Styles (Natural Anime, Vibrant Anime, Soft Pastel, Manga / Webtoon) & compare Before/After.",
            "Switch output modes anytime: Original, Orig + Color, Translated, or Trans + Color.",
            "Export colored chapters directly to CBZ or share them straight to your paired Android device."
        )
    ),
    DesktopTutorialItem(
        title = "AI Manga Translator & Free Online OCR",
        badge = "TRANSLATE",
        icon = Icons.Rounded.Translate,
        summary = "Detects Japanese, Korean & Chinese bubbles locally, translates via OPUS-MT, Free Online API, or Ollama, and paints clean English.",
        steps = listOf(
            "Click AI Translate inside the reader or switch the HUD chip to Translated / Trans + Color.",
            "No API key? Enable Free Online OCR Translator (Google GTX, Lingva, or MyMemory) to translate OCR dialogue instantly.",
            "Install RT-DETR + Manga-OCR + LaMa once under Models for crisp artwork restoration."
        )
    ),
    DesktopTutorialItem(
        title = "AI Panel View (Guided Panel Navigation)",
        badge = "PANELS",
        icon = Icons.Rounded.ViewModule,
        summary = "Zooms seamlessly frame-by-frame so dense spreads read effortlessly on any screen size.",
        steps = listOf(
            "Download a Panel Detector model in Settings -> Reader & AI.",
            "Toggle Panel View inside the reader and use Left/Right keys (RTL/LTR) to step panel by panel."
        )
    ),
    DesktopTutorialItem(
        title = "Wi-Fi / Hotspot PC Hardware AI Bridge",
        badge = "LAN AI",
        icon = Icons.Rounded.Wifi,
        summary = "Lets your paired Android phone run heavy AI Colorization & Translation on your Windows PC hardware.",
        steps = listOf(
            "Open Devices and scan the QR code from Kotatsu Android on Wi-Fi or Windows Mobile Hotspot.",
            "Paired phones automatically discover your PC's GPU/CPU AI endpoints over encrypted HTTPS port 8443."
        )
    ),
    DesktopTutorialItem(
        title = "Trackers, Cloud Sync, Encrypted Share & Incognito",
        badge = "SYNC & PRIVACY",
        icon = Icons.Rounded.Sync,
        summary = "Pick exact sync destinations, auto-sync over LAN/Cloud, and toggle Incognito directly from Browse.",
        steps = listOf(
            "Set Sync Target (Ask / Sync to Mobile & Cloud / PC Only) in Trackers & Sync or Devices.",
            "Enable Encrypt & Share on Pairing so Kotatsu Cloud state syncs securely in AES-256.",
            "Show the Incognito icon right in your top bar to pause history anytime you enable NSFW or browse privately."
        )
    )
)

@Composable
internal fun DesktopAiTutorialDialog(onDismiss: () -> Unit) {
    var activeIdx by remember { mutableStateOf(0) }
    val styles = remember {
        listOf(
            "Original Line-Art" to listOf(Color(0xFF282C34), Color(0xFF15181E)),
            "Natural Anime Style" to listOf(Color(0xFF2E5C7E), Color(0xFF5D4037)),
            "Vibrant Anime Style" to listOf(Color(0xFFFF6B4A), Color(0xFF1E78D6)),
            "Soft Pastel Style" to listOf(Color(0xFFEFA5B5), Color(0xFF7BB8DF)),
            "Manhwa / Webtoon Rich" to listOf(Color(0xFF5B3B8C), Color(0xFF1A5A6E))
        )
    }
    var styleIdx by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1800L)
            styleIdx = (styleIdx + 1) % styles.size
        }
    }

    val topCol by animateColorAsState(styles[styleIdx].second[0], tween(750), label = "deskTutTop")
    val botCol by animateColorAsState(styles[styleIdx].second[1], tween(750), label = "deskTutBot")
    val pulse = rememberInfiniteTransition(label = "deskTutPulse")
    val glowAlpha by pulse.animateFloat(0.35f, 1.0f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "glow")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Kotatsu-Redo AI & Features Interactive Guide", fontWeight = FontWeight.Bold)
                    Text("Animated walkthrough of AI tools, styles, LAN offloading & sync", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.widthIn(min = 540.dp, max = 680.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(96.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(topCol, botCol)))
                        .border(1.5.dp, Color.White.copy(alpha = 0.28f * glowAlpha), RoundedCornerShape(12.dp))
                        .padding(14.dp)
                ) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            AnimatedContent(
                                targetState = styles[styleIdx].first,
                                transitionSpec = { fadeIn(tween(350)) togetherWith fadeOut(tween(350)) },
                                label = "deskStylePreview"
                            ) { label ->
                                Text(label, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                "Animated Style & Transition Demo • Click badge to preview next style",
                                color = Color.White.copy(alpha = 0.85f),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Surface(
                            color = Color.Black.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.clickable { styleIdx = (styleIdx + 1) % styles.size }
                        ) {
                            Text(
                                "Style ${styleIdx + 1}/${styles.size}",
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                desktopTutorialItems.forEachIndexed { idx, item ->
                    val expanded = activeIdx == idx
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (expanded) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(
                            1.dp,
                            if (expanded) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                        ),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { activeIdx = if (expanded) -1 else idx }
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Icon(item.icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                Text(item.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Surface(color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(6.dp)) {
                                    Text(item.badge, color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                }
                            }
                            Text(item.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            AnimatedVisibility(
                                visible = expanded,
                                enter = expandVertically(tween(240)) + fadeIn(tween(240)),
                                exit = shrinkVertically(tween(200)) + fadeOut(tween(200))
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                                    item.steps.forEachIndexed { sIdx, step ->
                                        Text("${sIdx + 1}. $step", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close Guide") }
        }
    )
}
