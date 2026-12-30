package com.margacis2.kotatsu.companion

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.common.AndroidSettings

data class FeatureTooltipSpec(
    val featureKey: String,
    val title: String,
    val message: String,
    val pointerLabel: String,
    val pointerXFraction: Float,
    val pointUpToTopBar: Boolean
)

/**
 * Feature-versioned lightweight tooltip pointers.
 * Only unseen [featureKey] entries are shown (first install, or whenever a brand-new feature key is added).
 * Ordinary updates without new tooltip keys do not re-trigger completed/skipped tips.
 */
val KOTATSU_FEATURE_TOOLTIPS: List<FeatureTooltipSpec> = listOf(
    FeatureTooltipSpec(
        featureKey = "home_downloads_queue_v1",
        title = "Downloads Queue",
        message = "Open Download Queue anytime to pause, resume, multi-select delete, or monitor polite 1-by-1 chapter downloads.",
        pointerLabel = "Top Bar Downloads Icon",
        pointerXFraction = 0.61f,
        pointUpToTopBar = true
    ),
    FeatureTooltipSpec(
        featureKey = "browse_discover_multi_v1",
        title = "Explore & Discover Sources",
        message = "Tap Browse -> Discover for fast multi-site updates, catalog filters, and optional Incognito visibility.",
        pointerLabel = "Browse Tab",
        pointerXFraction = 0.30f,
        pointUpToTopBar = false
    ),
    FeatureTooltipSpec(
        featureKey = "ai_studio_models_benchmark_v1",
        title = "AI Models & Benchmark",
        message = "Download 1 model from each translation stage (Detection, OCR, Translator, Inpaint), tap Verify inside cards, or benchmark matched Phone vs PC models.",
        pointerLabel = "AI Models Tab",
        pointerXFraction = 0.70f,
        pointUpToTopBar = false
    ),
    FeatureTooltipSpec(
        featureKey = "settings_live_telemetry_faq_v1",
        title = "Live PC/Phone Telemetry, Cache Cap & FAQ",
        message = "Tap downloaded Mobile or Paired PC models right inside Settings to toggle them live, cap AI cache size, or open the searchable FAQ.",
        pointerLabel = "Settings Tab",
        pointerXFraction = 0.90f,
        pointUpToTopBar = false
    )
)

@Composable
fun FeatureTooltipsOverlay(
    settings: AndroidSettings,
    isHomeOrMainChromeVisible: Boolean,
    onMarkFeatureSeen: (String) -> Unit,
    onSkipAllTutorials: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!isHomeOrMainChromeVisible || settings.onboardingTooltipsSkipped) return
    val pending = remember(settings.seenTooltipFeatureKeys) {
        KOTATSU_FEATURE_TOOLTIPS.filter { it.featureKey !in settings.seenTooltipFeatureKeys }
    }
    val current = pending.firstOrNull() ?: return
    val containerColor = MaterialTheme.colorScheme.inverseSurface
    val contentColor = MaterialTheme.colorScheme.inverseOnSurface
    val accentColor = MaterialTheme.colorScheme.primary

    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        AnimatedVisibility(
            visible = true,
            enter = fadeIn() + slideInVertically { if (current.pointUpToTopBar) -it / 4 else it / 4 },
            exit = fadeOut() + slideOutVertically { if (current.pointUpToTopBar) -it / 4 else it / 4 },
            modifier = Modifier.align(
                if (current.pointUpToTopBar) Alignment.TopCenter else Alignment.BottomCenter
            ).padding(
                top = if (current.pointUpToTopBar) 84.dp else 0.dp,
                bottom = if (current.pointUpToTopBar) 0.dp else 74.dp
            )
        ) {
            Column(
                modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (current.pointUpToTopBar) {
                    TooltipPointerTriangle(
                        xFraction = current.pointerXFraction,
                        pointUp = true,
                        color = containerColor
                    )
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = containerColor,
                    contentColor = contentColor,
                    shadowElevation = 8.dp,
                    tonalElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                current.pointerLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "Tip (${KOTATSU_FEATURE_TOOLTIPS.size - pending.size + 1}/${KOTATSU_FEATURE_TOOLTIPS.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = 0.72f)
                            )
                        }
                        Text(
                            current.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            current.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.9f)
                        )
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onSkipAllTutorials,
                                colors = ButtonDefaults.textButtonColors(contentColor = contentColor.copy(alpha = 0.78f))
                            ) {
                                Text("Skip Tutorial")
                            }
                            Button(
                                onClick = { onMarkFeatureSeen(current.featureKey) },
                                colors = ButtonDefaults.buttonColors(containerColor = accentColor)
                            ) {
                                Text(if (pending.size > 1) "Next Tip" else "Got It")
                            }
                        }
                    }
                }

                if (!current.pointUpToTopBar) {
                    TooltipPointerTriangle(
                        xFraction = current.pointerXFraction,
                        pointUp = false,
                        color = containerColor
                    )
                }
            }
        }
    }
}

@Composable
private fun TooltipPointerTriangle(
    xFraction: Float,
    pointUp: Boolean,
    color: androidx.compose.ui.graphics.Color
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(10.dp)
    ) {
        val cx = (size.width * xFraction.coerceIn(0.12f, 0.88f))
        val halfW = 10.dp.toPx()
        val path = Path().apply {
            if (pointUp) {
                moveTo(cx, 0f)
                lineTo(cx - halfW, size.height)
                lineTo(cx + halfW, size.height)
            } else {
                moveTo(cx - halfW, 0f)
                lineTo(cx + halfW, 0f)
                lineTo(cx, size.height)
            }
            close()
        }
        drawPath(path, color = color)
    }
}
