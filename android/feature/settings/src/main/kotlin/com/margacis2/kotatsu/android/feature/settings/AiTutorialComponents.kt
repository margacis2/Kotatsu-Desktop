package com.margacis2.kotatsu.android.feature.settings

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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private data class TutorialTopic(
    val title: String,
    val badge: String,
    val summary: String,
    val steps: List<String>
)

private val androidTutorialTopics = listOf(
    TutorialTopic(
        title = "AI Colorizer & Styles",
        badge = "COLOR",
        summary = "Turn black & white manga into vivid full color with 8 presets & styles.",
        steps = listOf(
            "Open any chapter and tap Color at the top-right.",
            "Pick Original, Original + Color, Translated, or Translated + Color.",
            "Switch Styles (Natural Anime, Vibrant Anime, Soft Pastel, Manga/Webtoon presets).",
            "Tip: Enable Background Service to keep coloring an entire chapter while minimized."
        )
    ),
    TutorialTopic(
        title = "AI Manga Translator",
        badge = "TRANSLATE",
        summary = "Reads Japanese/Korean/Chinese bubbles locally & renders clean English.",
        steps = listOf(
            "Tap Translate in the reader bar or choose Trans + Color.",
            "Uses on-device OCR + OPUS-MT offline, OR turn on Free Online OCR Translator (Google/Lingva/MyMemory) for zero extra downloads.",
            "Tap Edit on any speech bubble in the sheet to tweak dialogue text manually."
        )
    ),
    TutorialTopic(
        title = "Panel-by-Panel Reader",
        badge = "PANELS",
        summary = "Auto-detects manga frames so small phone screens focus on one panel at a time.",
        steps = listOf(
            "Download a Panel Detector model in AI Studio (10 MB Fast model recommended).",
            "Tap Panels inside the Reader toolbar to zoom neatly into Panel 1, 2, 3...",
            "Volume keys or taps step across panels in your reading direction (RTL or LTR)."
        )
    ),
    TutorialTopic(
        title = "PC Hardware LAN Offload (Wi-Fi / Hotspot)",
        badge = "PC AI",
        summary = "Borrow your Windows PC's faster CPU/GPU automatically over Wi-Fi or Hotspot.",
        steps = listOf(
            "Pair your phone once with Windows PC via QR Code or Pairing Code.",
            "Leave PC Offload on Auto — colorization and translation run on PC automatically when connected!",
            "Works over home Wi-Fi or Windows Mobile Hotspot without manual token copy-pasting."
        )
    ),
    TutorialTopic(
        title = "Sync, Encrypted Share & Incognito",
        badge = "PRIVACY",
        summary = "Control whether progress syncs to your PC/Cloud or stays strictly private.",
        steps = listOf(
            "Choose Sync Target in Devices & Sync: Ask Each Time, Sync to PC, or Save on Phone Only.",
            "Cloud Sync & Encrypted (.ktsync) share lets you move encrypted accounts/library on pairing.",
            "Turn on Incognito anytime (or from the Browse top-bar eye icon) to pause reading history."
        )
    )
)

@Composable
fun AiTutorialDialog(onDismiss: () -> Unit) {
    var activeTopicIdx by remember { mutableIntStateOf(0) }
    val styles = remember {
        listOf(
            "B&W Original" to listOf(Color(0xFF2B2F36), Color(0xFF171A1F)),
            "Natural Anime" to listOf(Color(0xFF2E5C7E), Color(0xFF5D4037)),
            "Vibrant Anime" to listOf(Color(0xFFFF6B4A), Color(0xFF2680EB)),
            "Soft Pastel" to listOf(Color(0xFFF4B6C2), Color(0xFFA0D2EB)),
            "Dark Twilight" to listOf(Color(0xFF3E3566), Color(0xFF1F4B6E))
        )
    }
    var styleIdx by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1700L)
            styleIdx = (styleIdx + 1) % styles.size
        }
    }

    val targetTop by animateColorAsState(styles[styleIdx].second[0], animationSpec = tween(750), label = "topCol")
    val targetBottom by animateColorAsState(styles[styleIdx].second[1], animationSpec = tween(750), label = "botCol")
    val pulse = rememberInfiniteTransition(label = "panelPulse")
    val highlightAlpha by pulse.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "alpha"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("AI & Features Interactive Guide", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Tap a topic below to preview how it works", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Live animated style transition preview card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brush.linearGradient(listOf(targetTop, targetBottom)))
                        .border(1.5.dp, Color.White.copy(alpha = 0.25f * highlightAlpha), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            AnimatedContent(
                                targetState = styles[styleIdx].first,
                                transitionSpec = { fadeIn(tween(350)) togetherWith fadeOut(tween(350)) },
                                label = "styleLabel"
                            ) { label ->
                                Text(
                                    label,
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                "Live Style & Transition Preview • Tap to cycle",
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
                                "${styleIdx + 1}/${styles.size}",
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                androidTutorialTopics.forEachIndexed { idx, topic ->
                    val expanded = activeTopicIdx == idx
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (expanded) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { activeTopicIdx = if (expanded) -1 else idx }
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(topic.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Surface(color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(6.dp)) {
                                    Text(
                                        topic.badge,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(topic.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            AnimatedVisibility(
                                visible = expanded,
                                enter = expandVertically(tween(260)) + fadeIn(tween(260)),
                                exit = shrinkVertically(tween(220)) + fadeOut(tween(220))
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(top = 4.dp)) {
                                    topic.steps.forEachIndexed { sIdx, step ->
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
            Button(onClick = onDismiss) { Text("Got It") }
        }
    )
}
