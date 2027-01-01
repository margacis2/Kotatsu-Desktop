package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.size.Size
import com.margacis2.kotatsu.ai.colorization.*
import kotlinx.coroutines.launch
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

internal enum class ColorComparisonMode(val label: String) {
    SIDE_BY_SIDE("Side-by-Side"),
    SLIDER("Before/After Slider"),
    ORIGINAL("Original Only"),
    COLORIZED("Colorized Only"),
    MODEL_VS_MODEL("Model A vs Model B")
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ReaderColorizationDialog(
    colorizationService: ColorizationService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    detectedContentPreset: ColorizationContentPreset,
    cachedVariants: List<CachedPageVariant>,
    originalImageData: Any?,
    originalRefererUrl: String,
    colorizedImageFile: File?,
    isColorizingPage: Boolean,
    colorizedDisplayEnabled: Boolean,
    onSetColorizedDisplayEnabled: (Boolean) -> Unit,
    chapterProgress: ChapterColorizationProgress?,
    cbzExportProgress: ChapterCbzExportProgress?,
    colorizeStatusMsg: String?,
    onColorizeCurrentPage: () -> Unit,
    onColorizeChapter: () -> Unit,
    onCancelChapter: () -> Unit,
    onSaveColorizedPage: () -> Unit,
    onRemoveColorizedPage: () -> Unit,
    onExportColorizedCbz: (colorizeMissingPages: Boolean) -> Unit,
    onCancelCbzExport: () -> Unit,
    onUseMangaCover: (() -> Unit)? = null,
    selectedDisplayMode: String? = null,
    onSelectDisplayMode: ((String) -> Unit)? = null,
    hasTranslatedPage: Boolean = false,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val modelStates by colorizationService.modelManager.states.collectAsState()
    val lastDiag by colorizationService.lastDiagnostics.collectAsState()
    val currentStyle = remember(appSettings.colorizationStyle) {
        runCatching { ColorizationStyle.valueOf(appSettings.colorizationStyle) }.getOrDefault(ColorizationStyle.NATURAL_ANIME)
    }
    val currentPreset = remember(appSettings.colorizationContentPreset) {
        runCatching { ColorizationContentPreset.valueOf(appSettings.colorizationContentPreset) }
            .getOrDefault(ColorizationContentPreset.AUTO)
    }
    val effectivePreset = remember(currentPreset, detectedContentPreset) {
        if (currentPreset == ColorizationContentPreset.AUTO) detectedContentPreset else currentPreset
    }
    val activeModel = colorizationService.modelManager.getSpec(appSettings.colorizationModelId)
    val isActiveModelReady = colorizationService.modelManager.isModelReady(activeModel.id)
    val recommendedId = remember { colorizationService.modelManager.recommendedModelId() }
    val freeDiskGb = remember { colorizationService.modelManager.freeDiskSpaceBytes() / (1024.0 * 1024.0 * 1024.0) }

    var selectedPreviewVariant by remember(originalImageData, colorizedImageFile?.absolutePath, cachedVariants.size) {
        mutableStateOf<CachedPageVariant?>(null)
    }
    var compareRightVariant by remember(originalImageData, cachedVariants.size) {
        mutableStateOf(cachedVariants.getOrNull(1))
    }
    val displayColorFile = selectedPreviewVariant?.file?.takeIf { it.exists() } ?: colorizedImageFile

    var comparisonMode by remember(displayColorFile != null) {
        mutableStateOf(if (displayColorFile != null) ColorComparisonMode.SIDE_BY_SIDE else ColorComparisonMode.ORIGINAL)
    }
    var sliderFraction by remember { mutableStateOf(0.5f) }
    var previewZoom by remember { mutableStateOf(1f) }
    var previewPan by remember { mutableStateOf(Offset.Zero) }
    var previewViewport by remember { mutableStateOf(IntSize.Zero) }
    var isFullscreenComparison by remember { mutableStateOf(false) }
    var selectedTierFilter by remember(activeModel.tier) { mutableStateOf<ColorizationModelTier?>(activeModel.tier) }
    var cbzColorizeMissing by remember { mutableStateOf(true) }
    var modelActionNote by remember { mutableStateOf<String?>(null) }
    var detailModelSpec by remember { mutableStateOf<ColorizationModelSpec?>(null) }

    fun applyPreviewZoom(newScale: Float, anchor: Offset? = null) {
        val clamped = newScale.coerceIn(1f, 5f)
        if (clamped == 1f) {
            previewZoom = 1f
            previewPan = Offset.Zero
            return
        }
        if (anchor != null && previewViewport.width > 0 && previewViewport.height > 0) {
            val center = Offset(previewViewport.width / 2f, previewViewport.height / 2f)
            val delta = anchor - center
            val ratio = clamped / previewZoom
            previewPan = (previewPan - delta) * ratio + delta
        }
        previewZoom = clamped
    }

    val platformContext = LocalPlatformContext.current
    val origReq = remember(originalImageData, originalRefererUrl, platformContext) {
        originalImageData?.let { data ->
            ImageRequest.Builder(platformContext)
                .data(data)
                .size(Size.ORIGINAL)
                .apply {
                    if (originalRefererUrl.isNotBlank()) {
                        httpHeaders(NetworkHeaders.Builder().set("Referer", originalRefererUrl).build())
                    }
                }
                .build()
        }
    }
    val colorReq = remember(displayColorFile?.absolutePath, displayColorFile?.lastModified(), platformContext) {
        displayColorFile?.takeIf { it.exists() }?.let { f ->
            ImageRequest.Builder(platformContext)
                .data(f)
                .size(Size.ORIGINAL)
                .build()
        }
    }
    val compareRightFile = compareRightVariant?.file?.takeIf { it.exists() }
    val compareRightReq = remember(compareRightFile?.absolutePath, compareRightFile?.lastModified(), platformContext) {
        compareRightFile?.let { f ->
            ImageRequest.Builder(platformContext)
                .data(f)
                .size(Size.ORIGINAL)
                .build()
        }
    }

    val isTextInputFocused = LocalIsTextInputFocused.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = Color(0xFF14161A),
            contentColor = Color(0xFFF1F4F8),
            shape = RoundedCornerShape(if (isFullscreenComparison) 0.dp else 12.dp),
            border = if (isFullscreenComparison) null else BorderStroke(1.dp, Color(0xFF2D333E)),
            modifier = (if (isFullscreenComparison) Modifier.fillMaxSize() else Modifier.fillMaxWidth(0.93f).fillMaxHeight(0.91f))
                .onPreviewKeyEvent { ev ->
                    if (ev.type == KeyEventType.KeyDown && (
                        ev.key == Key.Escape ||
                            (!isTextInputFocused && (ev.key == Key.Backspace || (ev.key == Key.DirectionLeft && ev.isAltPressed)))
                    )) {
                        onDismiss()
                        true
                    } else false
                }
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Header Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1A1D24))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.Palette, null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text("AI Manga Colorization Studio", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "${activeModel.name} • ${effectivePreset.label} • ${currentStyle.label} • Free Disk: ${"%.1f".format(freeDiskGb)} GB",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFA8B3C5)
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // 4-Mode Reader Output Selector
                        if (onSelectDisplayMode != null && selectedDisplayMode != null) {
                            listOf(
                                "ORIGINAL" to "Original",
                                "ORIGINAL_COLOR" to "Orig + Color",
                                "TRANSLATED" to "Translated",
                                "TRANSLATED_COLOR" to "Trans + Color"
                            ).forEach { (id, label) ->
                                FilterChip(
                                    selected = selectedDisplayMode == id,
                                    onClick = { onSelectDisplayMode(id) },
                                    label = { Text(label, maxLines = 1) }
                                )
                            }
                        } else if (colorizedImageFile != null) {
                            FilterChip(
                                selected = !colorizedDisplayEnabled,
                                onClick = { onSetColorizedDisplayEnabled(false) },
                                label = { Text("Reader: Original") }
                            )
                            FilterChip(
                                selected = colorizedDisplayEnabled,
                                onClick = { onSetColorizedDisplayEnabled(true) },
                                label = { Text("Reader: AI Colorized") }
                            )
                        }
                        IconButton(onClick = { isFullscreenComparison = !isFullscreenComparison }) {
                            Icon(
                                if (isFullscreenComparison) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                "Fullscreen comparison",
                                tint = Color.White
                            )
                        }
                        Button(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = Color.White
                            )
                        ) {
                            Text("Done")
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, "Close (Esc)", tint = Color.White)
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF2B313B))

                // Main Split Body: Left Comparison Viewport + Right Controls
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // LEFT: Comparison Canvas
                    Column(
                        modifier = Modifier
                            .weight(if (isFullscreenComparison) 1f else 0.62f)
                            .fillMaxHeight()
                            .background(Color(0xFF0D0E11))
                    ) {
                        // Comparison Controls Toolbar
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF15181E))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ColorComparisonMode.entries.forEach { mode ->
                                val enabled = when (mode) {
                                    ColorComparisonMode.ORIGINAL -> true
                                    ColorComparisonMode.MODEL_VS_MODEL -> cachedVariants.size >= 2
                                    else -> colorReq != null
                                }
                                FilterChip(
                                    selected = comparisonMode == mode,
                                    enabled = enabled,
                                    onClick = { comparisonMode = mode },
                                    label = { Text(mode.label, maxLines = 1) }
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = { applyPreviewZoom(previewZoom - 0.3f) },
                                enabled = previewZoom > 1f,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("-") }
                            Text("${(previewZoom * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
                            OutlinedButton(
                                onClick = { applyPreviewZoom(previewZoom + 0.3f) },
                                enabled = previewZoom < 5f,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("+") }
                            OutlinedButton(
                                onClick = { applyPreviewZoom(1f) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("Fit / Reset") }
                        }

                        if (cachedVariants.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF111318))
                                    .padding(horizontal = 12.dp, vertical = 4.dp)
                                    .horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    if (comparisonMode == ColorComparisonMode.MODEL_VS_MODEL) "Compare Versions:" else "Cached Versions:",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA8B3C5)
                                )
                                cachedVariants.forEach { variant ->
                                    val isLeft = selectedPreviewVariant?.dirKey == variant.dirKey ||
                                        (selectedPreviewVariant == null && colorizedImageFile?.absolutePath == variant.file.absolutePath)
                                    val isRight = comparisonMode == ColorComparisonMode.MODEL_VS_MODEL &&
                                        compareRightVariant?.dirKey == variant.dirKey
                                    val tag = when {
                                        comparisonMode == ColorComparisonMode.MODEL_VS_MODEL && isLeft -> "[A] "
                                        comparisonMode == ColorComparisonMode.MODEL_VS_MODEL && isRight -> "[B] "
                                        else -> ""
                                    }
                                    FilterChip(
                                        selected = isLeft || isRight,
                                        onClick = {
                                            if (comparisonMode == ColorComparisonMode.MODEL_VS_MODEL && isLeft) {
                                                // keep A, pick B via another click
                                            } else if (comparisonMode == ColorComparisonMode.MODEL_VS_MODEL && !isLeft) {
                                                compareRightVariant = selectedPreviewVariant ?: cachedVariants.firstOrNull()
                                                selectedPreviewVariant = variant
                                            } else {
                                                selectedPreviewVariant = variant
                                                if (comparisonMode == ColorComparisonMode.ORIGINAL) {
                                                    comparisonMode = ColorComparisonMode.SIDE_BY_SIDE
                                                }
                                            }
                                        },
                                        label = {
                                            Text(
                                                "$tag${variant.modelName} • ${variant.presetName} • ${variant.styleName}",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1
                                            )
                                        }
                                    )
                                }
                            }
                        }

                        // Synchronized Image Viewport
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clipToBounds()
                                .onSizeChanged { previewViewport = it }
                                .onPointerEvent(PointerEventType.Scroll) { ev ->
                                    val ch = ev.changes.firstOrNull() ?: return@onPointerEvent
                                    if (ev.keyboardModifiers.isCtrlPressed || previewZoom > 1f) {
                                        val factor = if (ch.scrollDelta.y < 0f) 1.15f else 0.87f
                                        applyPreviewZoom(previewZoom * factor, anchor = ch.position)
                                    }
                                }
                                .pointerInput(comparisonMode, previewZoom) {
                                    if (previewZoom > 1f) {
                                        detectDragGestures { change, drag ->
                                            change.consume()
                                            previewPan += drag
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            when (comparisonMode) {
                                ColorComparisonMode.SIDE_BY_SIDE -> {
                                    Row(
                                        modifier = Modifier.fillMaxSize().padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        ComparisonPane(
                                            badge = "Original B&W",
                                            model = origReq,
                                            zoom = previewZoom,
                                            pan = previewPan,
                                            modifier = Modifier.weight(1f).fillMaxHeight()
                                        )
                                        ComparisonPane(
                                            badge = selectedPreviewVariant?.let {
                                                "${it.modelName} (${it.presetName} • ${it.styleName})"
                                            } ?: "${activeModel.name} (${effectivePreset.label} • ${currentStyle.label})",
                                            model = colorReq ?: origReq,
                                            zoom = previewZoom,
                                            pan = previewPan,
                                            modifier = Modifier.weight(1f).fillMaxHeight()
                                        )
                                    }
                                }

                                ColorComparisonMode.MODEL_VS_MODEL -> {
                                    Row(
                                        modifier = Modifier.fillMaxSize().padding(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        val leftLabel = selectedPreviewVariant?.let { "${it.modelName} • ${it.presetName}" }
                                            ?: "${activeModel.name} • ${effectivePreset.label}"
                                        val rightLabel = compareRightVariant?.let { "${it.modelName} • ${it.presetName}" }
                                            ?: "Select 2nd cached version"
                                        ComparisonPane(
                                            badge = "Model A: $leftLabel",
                                            model = colorReq ?: origReq,
                                            zoom = previewZoom,
                                            pan = previewPan,
                                            modifier = Modifier.weight(1f).fillMaxHeight()
                                        )
                                        ComparisonPane(
                                            badge = "Model B: $rightLabel",
                                            model = compareRightReq ?: origReq,
                                            zoom = previewZoom,
                                            pan = previewPan,
                                            modifier = Modifier.weight(1f).fillMaxHeight()
                                        )
                                    }
                                }

                                ColorComparisonMode.SLIDER -> {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(10.dp)
                                            .pointerInput(Unit) {
                                                detectHorizontalDragGestures { change, _ ->
                                                    change.consume()
                                                    if (size.width > 0) {
                                                        sliderFraction = (change.position.x / size.width.toFloat()).coerceIn(0.02f, 0.98f)
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        // Base: Colorized image
                                        AsyncImage(
                                            model = colorReq ?: origReq,
                                            contentDescription = "AI Colorized",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                                scaleX = previewZoom
                                                scaleY = previewZoom
                                                translationX = previewPan.x
                                                translationY = previewPan.y
                                            }
                                        )
                                        // Left clipped overlay: Original image
                                        AsyncImage(
                                            model = origReq,
                                            contentDescription = "Original",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer {
                                                    scaleX = previewZoom
                                                    scaleY = previewZoom
                                                    translationX = previewPan.x
                                                    translationY = previewPan.y
                                                }
                                                .drawWithContent {
                                                    clipRect(right = size.width * sliderFraction) {
                                                        this@drawWithContent.drawContent()
                                                    }
                                                }
                                        )
                                        // Divider line
                                        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                            Box(
                                                modifier = Modifier
                                                    .offset(x = maxWidth * sliderFraction - 1.dp)
                                                    .width(2.dp)
                                                    .fillMaxHeight()
                                                    .background(Color(0xFF00E5FF))
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Badge(containerColor = Color(0xCC181818)) {
                                                Text("Original (Left)", color = Color.White, modifier = Modifier.padding(4.dp))
                                            }
                                            Badge(containerColor = Color(0xCC181818)) {
                                                Text("AI Colorized (Right) • Drag Divider", color = Color(0xFF00E5FF), modifier = Modifier.padding(4.dp))
                                            }
                                        }
                                    }
                                }

                                ColorComparisonMode.ORIGINAL -> {
                                    ComparisonPane(
                                        badge = "Original B&W",
                                        model = origReq,
                                        zoom = previewZoom,
                                        pan = previewPan,
                                        modifier = Modifier.fillMaxSize().padding(10.dp)
                                    )
                                }

                                ColorComparisonMode.COLORIZED -> {
                                    ComparisonPane(
                                        badge = "AI Colorized (${currentStyle.label})",
                                        model = colorReq ?: origReq,
                                        zoom = previewZoom,
                                        pan = previewPan,
                                        modifier = Modifier.fillMaxSize().padding(10.dp)
                                    )
                                }
                            }

                            if (isColorizingPage) {
                                Surface(color = Color(0xDD14161A), shape = RoundedCornerShape(10.dp)) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
                                        Text("Running ${activeModel.name} (${currentStyle.label})...", fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }

                    // RIGHT: Controls & Models Drawer (hidden in fullscreen comparison)
                    if (!isFullscreenComparison) {
                        VerticalDivider(color = Color(0xFF2B313B))
                        Column(
                            modifier = Modifier
                                .weight(0.38f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Action buttons at top so immediately reachable
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = isActiveModelReady && !isColorizingPage,
                                    onClick = {
                                        selectedPreviewVariant = null
                                        onColorizeCurrentPage()
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = Color.White
                                    )
                                ) {
                                    Text(
                                        when {
                                            isColorizingPage -> "Colorizing..."
                                            (selectedDisplayMode == "TRANSLATED" || selectedDisplayMode == "TRANSLATED_COLOR") && hasTranslatedPage ->
                                                if (colorizedImageFile == null) "Colorize Trans." else "Re-Color Trans."
                                            colorizedImageFile == null -> "Colorize Page"
                                            else -> "Re-Colorize"
                                        },
                                        maxLines = 1
                                    )
                                }
                                OutlinedButton(
                                    enabled = isActiveModelReady && chapterProgress?.isRunning != true && cbzExportProgress?.isRunning != true,
                                    onClick = onColorizeChapter,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Colorize Chapter", maxLines = 1)
                                }
                            }

                            if (chapterProgress?.isRunning == true) {
                                val frac = if (chapterProgress.totalPages > 0) chapterProgress.completedPages.toFloat() / chapterProgress.totalPages else 0f
                                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Chapter: ${chapterProgress.completedPages}/${chapterProgress.totalPages} pages", style = MaterialTheme.typography.labelSmall)
                                    TextButton(onClick = onCancelChapter) { Text("Cancel") }
                                }
                            } else if (!chapterProgress?.errorMessage.isNullOrBlank()) {
                                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                                    Text(
                                        chapterProgress.errorMessage.orEmpty(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.fillMaxWidth().padding(8.dp)
                                    )
                                }
                            }

                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = displayColorFile != null,
                                    onClick = onSaveColorizedPage,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Download Page", maxLines = 1)
                                }
                                OutlinedButton(
                                    enabled = cbzExportProgress?.isRunning != true && (isActiveModelReady || colorizedImageFile != null),
                                    onClick = { onExportColorizedCbz(cbzColorizeMissing) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.FolderZip, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Export CBZ", maxLines = 1)
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Checkbox(
                                        checked = cbzColorizeMissing,
                                        onCheckedChange = { cbzColorizeMissing = it },
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Text("Colorize missing pages on CBZ export", style = MaterialTheme.typography.labelSmall, color = Color(0xFFA8B3C5))
                                }
                                if (colorizedImageFile != null) {
                                    TextButton(onClick = onRemoveColorizedPage) {
                                        Text("Delete Page Cache", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }

                            cbzExportProgress?.let { exp ->
                                Surface(color = Color(0xFF1C2029), shape = RoundedCornerShape(8.dp)) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (exp.isRunning) {
                                            val frac = if (exp.totalPages > 0) exp.completedPages.toFloat() / exp.totalPages else 0f
                                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                                Text(exp.phase, style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                                TextButton(onClick = onCancelCbzExport) { Text("Cancel") }
                                            }
                                        } else {
                                            val outFile = exp.outputFile
                                            val expErr = exp.errorMessage
                                            if (outFile != null) {
                                                Text("CBZ Exported: ${outFile.name}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    OutlinedButton(onClick = {
                                                        runCatching {
                                                            val desktop = if (Desktop.isDesktopSupported()) Desktop.getDesktop() else null
                                                            if (desktop != null) {
                                                                desktop.open(outFile.parentFile ?: outFile)
                                                            }
                                                        }
                                                    }) { Text("Open Folder", style = MaterialTheme.typography.labelSmall) }
                                                }
                                            } else if (expErr != null) {
                                                Text(expErr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                }
                            }

                            colorizeStatusMsg?.let { msg ->
                                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(8.dp)) {
                                    Text(msg, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                                }
                            }

                            modelActionNote?.let { note ->
                                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                                    Text(note, color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                                }
                            }

                            // Format / Content Presets (Manga / Manhwa / Manhua / Comics)
                            Text("Format Preset (Manga / Manhwa / Manhua)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            FlowRowCompat(horizontalGap = 6.dp, verticalGap = 6.dp) {
                                ColorizationContentPreset.entries.forEach { preset ->
                                    val labelTxt = if (preset == ColorizationContentPreset.AUTO) {
                                        "Auto (${detectedContentPreset.label})"
                                    } else {
                                        preset.label
                                    }
                                    FilterChip(
                                        selected = currentPreset == preset,
                                        onClick = { onSettingsChanged(appSettings.copy(colorizationContentPreset = preset.name)) },
                                        label = { Text(labelTxt, maxLines = 1) }
                                    )
                                }
                            }
                            Text(effectivePreset.description, style = MaterialTheme.typography.bodySmall, color = Color(0xFFA8B3C5))

                            // Color Styles
                            Text("Color Output Style", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            FlowRowCompat(horizontalGap = 6.dp, verticalGap = 6.dp) {
                                ColorizationStyle.entries.forEach { st ->
                                    FilterChip(
                                        selected = currentStyle == st,
                                        onClick = { onSettingsChanged(appSettings.copy(colorizationStyle = st.name)) },
                                        label = { Text(st.label, maxLines = 1) }
                                    )
                                }
                            }
                            Text(currentStyle.description, style = MaterialTheme.typography.bodySmall, color = Color(0xFFA8B3C5))

                            if (currentStyle == ColorizationStyle.CUSTOM_PALETTE) {
                                Surface(shape = RoundedCornerShape(8.dp), color = Color(0xFF1C2029)) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("Custom Palette & Tone", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                        Text("Saturation: ${"%.2f".format(appSettings.colorizationCustomSaturation)}", style = MaterialTheme.typography.labelSmall)
                                        Slider(
                                            value = appSettings.colorizationCustomSaturation,
                                            onValueChange = { onSettingsChanged(appSettings.copy(colorizationCustomSaturation = it)) },
                                            valueRange = 0.2f..2.0f
                                        )
                                        Text("Contrast: ${"%.2f".format(appSettings.colorizationCustomContrast)}", style = MaterialTheme.typography.labelSmall)
                                        Slider(
                                            value = appSettings.colorizationCustomContrast,
                                            onValueChange = { onSettingsChanged(appSettings.copy(colorizationCustomContrast = it)) },
                                            valueRange = 0.5f..1.8f
                                        )
                                        Text("Temperature (Cool / Warm): ${"%.2f".format(appSettings.colorizationCustomTemperature)}", style = MaterialTheme.typography.labelSmall)
                                        Slider(
                                            value = appSettings.colorizationCustomTemperature,
                                            onValueChange = { onSettingsChanged(appSettings.copy(colorizationCustomTemperature = it)) },
                                            valueRange = -1.0f..1.0f
                                        )
                                    }
                                }
                            }

                            // Reference Image
                            Text("Color Reference Image", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = if (appSettings.colorizationReferencePath.isBlank()) "None selected"
                                    else File(appSettings.colorizationReferencePath).name,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                OutlinedButton(onClick = {
                                    val dialog = FileDialog(null as Frame?, "Select Reference Image", FileDialog.LOAD)
                                    dialog.setFilenameFilter { _, n ->
                                        n.endsWith(".jpg", true) || n.endsWith(".jpeg", true) || n.endsWith(".png", true) || n.endsWith(".webp", true)
                                    }
                                    dialog.isVisible = true
                                    val d = dialog.directory; val f = dialog.file
                                    if (d != null && f != null) {
                                        onSettingsChanged(appSettings.copy(colorizationReferencePath = File(d, f).absolutePath))
                                    }
                                }) { Text("Import") }
                                if (onUseMangaCover != null) {
                                    OutlinedButton(onClick = onUseMangaCover) { Text("Use Cover") }
                                }
                                if (appSettings.colorizationReferencePath.isNotBlank()) {
                                    TextButton(onClick = { onSettingsChanged(appSettings.copy(colorizationReferencePath = "")) }) { Text("Clear") }
                                }
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        onSettingsChanged(
                                            appSettings.copy(enhancementDescreenEnabled = !appSettings.enhancementDescreenEnabled)
                                        )
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Pre-descreen Halftones", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                    Text("Smooth screentone dots before colorizing", style = MaterialTheme.typography.labelSmall, color = Color(0xFFA8B3C5))
                                }
                                Switch(
                                    checked = appSettings.enhancementDescreenEnabled,
                                    onCheckedChange = { onSettingsChanged(appSettings.copy(enhancementDescreenEnabled = it)) }
                                )
                            }

                            // Model Selector by Tier
                            Text("AI Models (${colorizationService.modelManager.availableModels.size} Verified Models)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                FilterChip(
                                    selected = selectedTierFilter == null,
                                    onClick = { selectedTierFilter = null },
                                    label = { Text("All (${colorizationService.modelManager.availableModels.size})", maxLines = 1) }
                                )
                                ColorizationModelTier.entries.forEach { tier ->
                                    val cnt = colorizationService.modelManager.availableModels.count { it.tier == tier }
                                    FilterChip(
                                        selected = selectedTierFilter == tier,
                                        onClick = { selectedTierFilter = tier },
                                        label = { Text("${tier.label} ($cnt)", maxLines = 1) }
                                    )
                                }
                            }

                            colorizationService.modelManager.availableModels
                                .filter { selectedTierFilter == null || it.tier == selectedTierFilter }
                                .forEach { spec ->
                                    val st = modelStates[spec.id] ?: ModelDownloadState.NotDownloaded
                                    val selected = spec.id == appSettings.colorizationModelId
                                    val sizeMb = spec.expectedSizeBytes / (1024.0 * 1024.0)
                                    val sizeLabel = if (sizeMb >= 1024.0) "${"%.2f".format(sizeMb / 1024.0)} GB" else "${"%.1f".format(sizeMb)} MB"
                                    val compactSizeLabel = if (sizeMb >= 1024.0) "${"%.2f".format(sizeMb / 1024.0)} GB" else "${"%.0f".format(sizeMb)} MB"
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else Color(0xFF1C2029),
                                        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else Color(0xFF2D333E))
                                    ) {
                                        Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                RadioButton(
                                                    selected = selected,
                                                    onClick = { onSettingsChanged(appSettings.copy(colorizationModelId = spec.id)) }
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                        Text(spec.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                                        if (spec.id == recommendedId) {
                                                            Badge { Text("Recommended") }
                                                        }
                                                    }
                                                    Text(
                                                        "$sizeLabel • ${spec.architecture} • Min ${spec.minRamGb}GB RAM",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = Color(0xFFA8B3C5)
                                                    )
                                                    Text(
                                                        "Best for: ${spec.bestFor}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                                IconButton(onClick = { detailModelSpec = spec }) {
                                                    Icon(Icons.Rounded.Info, "Model details", modifier = Modifier.size(18.dp))
                                                }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                when (st) {
                                                    is ModelDownloadState.NotDownloaded -> Button(onClick = { colorizationService.modelManager.startOrResumeDownload(spec.id) }) { Text("Download ($compactSizeLabel)") }
                                                    is ModelDownloadState.Downloading -> {
                                                        OutlinedButton(onClick = { colorizationService.modelManager.pauseDownload(spec.id) }) { Text("Pause") }
                                                        TextButton(onClick = { colorizationService.modelManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                                    }
                                                    is ModelDownloadState.Paused -> {
                                                        Button(onClick = { colorizationService.modelManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                                        TextButton(onClick = { colorizationService.modelManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                                    }
                                                    is ModelDownloadState.Verifying -> Text("Verifying SHA-256...", style = MaterialTheme.typography.labelSmall)
                                                    is ModelDownloadState.Ready -> {
                                                        OutlinedButton(onClick = {
                                                            colorizationService.modelManager.verifyModelSha256(spec.id)
                                                                .onSuccess { modelActionNote = "${spec.name}: $it" }
                                                                .onFailure { modelActionNote = "${spec.name}: ${it.message?.takeIf { m -> m.isNotBlank() } ?: it.javaClass.simpleName}" }
                                                        }) { Text("Verify") }
                                                        OutlinedButton(onClick = {
                                                            scope.launch {
                                                                colorizationService.inspectActiveModel(spec.id)
                                                                    .onSuccess { modelActionNote = "${spec.name}: $it" }
                                                                    .onFailure { modelActionNote = "${spec.name}: ${it.message?.takeIf { m -> m.isNotBlank() } ?: it.javaClass.simpleName}" }
                                                            }
                                                        }) { Text("Test") }
                                                        TextButton(onClick = { colorizationService.modelManager.deleteModel(spec.id) }) {
                                                            Text("Delete", color = MaterialTheme.colorScheme.error)
                                                        }
                                                    }
                                                    is ModelDownloadState.Error -> {
                                                        Button(onClick = { colorizationService.modelManager.startOrResumeDownload(spec.id) }) { Text("Retry") }
                                                    }
                                                }
                                            }
                                            if (st is ModelDownloadState.Downloading) {
                                                val frac = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                                                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().height(4.dp))
                                            } else if (st is ModelDownloadState.Error) {
                                                Text(st.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }

                            lastDiag?.let { d ->
                                Surface(color = Color(0xFF1C2029), shape = RoundedCornerShape(8.dp)) {
                                    Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("Inference Diagnostics", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                        Text("${d.modelName} • ${d.presetName} • ${d.styleName} • ${d.executionProvider} • ${d.inferenceMs}ms", style = MaterialTheme.typography.labelSmall)
                                        Text("Orig: ${d.originalWidth}x${d.originalHeight} ${d.origAvgRgb} → Out: ${d.processedWidth}x${d.processedHeight} ${d.genAvgRgb}", style = MaterialTheme.typography.labelSmall)
                                        Text("Colored: ${"%.1f".format(d.coloredPixelPercent)}% • Changed: ${"%.1f".format(d.changedPixelPercent)}%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    detailModelSpec?.let { spec ->
        AlertDialog(
            onDismissRequest = { detailModelSpec = null },
            title = { Text(spec.name, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(spec.description, style = MaterialTheme.typography.bodySmall)
                    Text("Repository: ${spec.repoUrl}", style = MaterialTheme.typography.labelSmall)
                    Text("License: ${spec.license}", style = MaterialTheme.typography.labelSmall)
                    Text("Format: ${spec.formatLabel} (${spec.version})", style = MaterialTheme.typography.labelSmall)
                    val detailMb = spec.expectedSizeBytes / (1024.0 * 1024.0)
                    val detailSize = if (detailMb >= 1024.0) "${"%.2f".format(detailMb / 1024.0)} GB" else "${"%.2f".format(detailMb)} MB"
                    Text("Size: $detailSize${if (spec.auxiliaryFiles.isNotEmpty()) " (${spec.allFiles().size} files)" else ""}", style = MaterialTheme.typography.labelSmall)
                    Text("SHA-256: ${spec.sha256}", style = MaterialTheme.typography.labelSmall)
                    Text("Hints: ${spec.supportsHints} • Reference: ${spec.supportsReference} • ${spec.gpuOptionalNote}", style = MaterialTheme.typography.labelSmall)
                }
            },
            confirmButton = { TextButton(onClick = { detailModelSpec = null }) { Text("Close") } }
        )
    }
}

@Composable
private fun ComparisonPane(
    badge: String,
    model: ImageRequest?,
    zoom: Float,
    pan: Offset,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = Color(0xFF0A0B0E),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, Color(0xFF262B35))
    ) {
        Box(modifier = Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
            if (model != null) {
                AsyncImage(
                    model = model,
                    contentDescription = badge,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = pan.x
                        translationY = pan.y
                    }
                )
            }
            Surface(
                color = Color(0xCC16181D),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
            ) {
                Text(badge, color = Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowCompat(
    horizontalGap: androidx.compose.ui.unit.Dp,
    verticalGap: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(horizontalGap),
        verticalArrangement = Arrangement.spacedBy(verticalGap)
    ) {
        content()
    }
}
