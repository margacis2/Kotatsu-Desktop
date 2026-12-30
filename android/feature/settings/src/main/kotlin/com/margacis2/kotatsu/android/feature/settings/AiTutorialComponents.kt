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
import com.margacis2.kotatsu.android.core.design.AppIcons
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

data class FaqItem(
    val category: String,
    val question: String,
    val answer: String
)

val kotatsuFaqItems: List<FaqItem> = listOf(
    FaqItem(
        category = "AI Translator",
        question = "Why doesn't AI Translation start even after downloading one model?",
        answer = "Manga translation is a 4-stage pipeline. You must download at least ONE model from EVERY stage in AI Studio -> Models:\n" +
            "1. Text Detection stage (e.g., Text Detector)\n" +
            "2. OCR stage (Optical Character Recognition for Japanese / Korean / Chinese)\n" +
            "3. Offline Translator stage (or configure Free Online / API Translator)\n" +
            "4. Text Removal & Inpainting stage (erases original text before rendering English).\n" +
            "Once 1 model from each of the 4 stages is downloaded and active, Translate Page & Translate Chapter work offline."
    ),
    FaqItem(
        category = "AI Translator",
        question = "Can I translate extracted OCR text using free online translators without an API key?",
        answer = "Yes. Go to AI Studio -> Models or Settings -> AI Translation, and choose Hybrid or Free Online mode. After local Text Detection & OCR extract the speech bubbles, the app translates text lines using the free online fallback or your own OpenAI-compatible key if configured."
    ),
    FaqItem(
        category = "AI Colorizer",
        question = "Can I combine Translated text and AI Colorization on the same page?",
        answer = "Yes. Inside the Reader toolbar tap AI -> choose Original, Original + Color, Translated, or Translated + Color. Original pages stay untouched on disk while translated text is composited onto separate cached variants so switching views never loses colors or text."
    ),
    FaqItem(
        category = "AI Colorizer",
        question = "How do I remove a manga or chapter from AI Colorization / Translation Studio?",
        answer = "Tap the three-dot menu on any chapter chip or card in Studio. You can choose Hide Manga (hides the series from Studio without deleting offline CBZ), Delete AI Output & Hide, or Delete Offline CBZ Completely. Hidden items will stay hidden even if adjacent chapters exist."
    ),
    FaqItem(
        category = "AI Models & PC",
        question = "How do I activate, deactivate, or verify downloaded models (Mobile & PC)?",
        answer = "Open AI Studio -> Models to download and tap Verify inside any downloaded card for an instant file/integrity check. You can also tap any model chip inside Settings -> Live Hardware Telemetry (under Mobile Downloaded Models or Paired PC Models) to activate or deactivate it in place."
    ),
    FaqItem(
        category = "AI Models & PC",
        question = "How do I run Mobile AI translation & coloring using my Windows PC GPU?",
        answer = "Pair Mobile and Kotatsu-Redo Windows Desktop over the same Wi-Fi/Hotspot (via QR or manual code in Paired Devices). Then set AI Processing Mode to Auto or PC Only in Settings -> AI Studio. Even with 0 AI models downloaded on your phone, pages securely offload over TLS to your PC."
    ),
    FaqItem(
        category = "Downloads",
        question = "Why did a chapter download pause or wait after many pages?",
        answer = "To prevent HTTP 429 rate-limits and server IP bans, Kotatsu downloads chapters sequentially one-by-one with polite pacing and automatic Retry-After backoff. If a site requires human verification, an in-app verification popup opens so cookies pass back automatically."
    ),
    FaqItem(
        category = "Storage",
        question = "My app storage grew large from AI colorized/translated pages. How do I cap or clear it?",
        answer = "Open Settings -> Storage & Maintenance or AI Studio Settings. Set 'AI Generated Cache Limit' (default 512 MB, adjustable from 128 MB to Unlimited) and tap 'Clear Image & AI Page Caches'. Clearing AI caches never deletes your offline CBZ chapters or downloaded AI models."
    ),
    FaqItem(
        category = "Reader & Library",
        question = "How do I keep chapter order Oldest-first or view chapters as thumbnails?",
        answer = "On any Manga Details page, tap the Sort button (Newest/Oldest) or the Grid/List icon above the chapter list. Your choice is saved automatically per manga even after reading chapters and returning."
    ),
    FaqItem(
        category = "Sync & Updates",
        question = "Do deleting reading history items and app update checks sync automatically?",
        answer = "Deleting a history item shows a 3-second Undo bar; once dismissed, the deletion syncs to your paired Windows PC on the next auto/manual sync. Both Windows Desktop and Android check GitHub Releases automatically on startup and alert you when a new version is posted."
    )
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FaqAndGuidesDialog(
    onDismiss: () -> Unit,
    onReplayTooltips: (() -> Unit)? = null
) {
    val categories = remember { listOf("All") + kotatsuFaqItems.map { it.category }.distinct() }
    var selectedCategory by remember { mutableStateOf("All") }
    var query by remember { mutableStateOf("") }
    var expandedIdx by remember { mutableIntStateOf(0) }

    val filtered = remember(selectedCategory, query) {
        val q = query.trim().lowercase()
        kotatsuFaqItems.filter { item ->
            (selectedCategory == "All" || item.category == selectedCategory) &&
                (q.isEmpty() || item.question.lowercase().contains(q) || item.answer.lowercase().contains(q) || item.category.lowercase().contains(q))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(AppIcons.BookOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("FAQ & Setup Guides", style = MaterialTheme.typography.titleLarge)
                    Text("AI 4-stage pipeline, downloads, cache limits & sync", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Search FAQ (e.g. translate, 429, cache, sync)") },
                    leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    categories.forEach { cat ->
                        FilterChip(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat; expandedIdx = 0 },
                            label = { Text(cat, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (filtered.isEmpty()) {
                        Text(
                            "No FAQ matched \"$query\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    }
                    filtered.forEachIndexed { idx, item ->
                        val isExpanded = expandedIdx == idx
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isExpanded) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { expandedIdx = if (isExpanded) -1 else idx }
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        item.question,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            item.category,
                                            color = MaterialTheme.colorScheme.primary,
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                AnimatedVisibility(
                                    visible = isExpanded,
                                    enter = expandVertically(tween(240)) + fadeIn(tween(240)),
                                    exit = shrinkVertically(tween(200)) + fadeOut(tween(200))
                                ) {
                                    Text(
                                        item.answer,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (onReplayTooltips != null) {
                TextButton(onClick = { onReplayTooltips(); onDismiss() }) {
                    Text("Replay Tips")
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close") }
        }
    )
}
