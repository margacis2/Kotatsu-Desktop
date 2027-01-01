package com.margacis2.kotatsu

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.size.Size
import com.margacis2.kotatsu.ai.colorization.ModelDownloadState
import com.margacis2.kotatsu.ai.enhancement.EnhancementCategory
import com.margacis2.kotatsu.ai.enhancement.EnhancementModelSpec
import com.margacis2.kotatsu.ai.enhancement.EnhancementResult
import com.margacis2.kotatsu.ai.enhancement.EnhancementService
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun ReaderEnhancementDialog(
    enhancementService: EnhancementService,
    appSettings: AppSettings,
    onSettingsChanged: (AppSettings) -> Unit,
    originalImageData: Any?,
    originalRefererUrl: String,
    enhancedImageFile: File?,
    lastResult: EnhancementResult?,
    isEnhancing: Boolean,
    enhancedDisplayEnabled: Boolean,
    enhanceStatusMsg: String?,
    onToggleEnhancedDisplay: (Boolean) -> Unit,
    onEnhanceCurrentPage: () -> Unit,
    onSaveEnhancedPage: () -> Unit,
    onClearEnhancedPage: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val modelStates by enhancementService.modelManager.states.collectAsState()
    val activeSpec = enhancementService.modelManager.getSpec(appSettings.enhancementModelId)
    val isModelReady = enhancementService.modelManager.isModelReady(activeSpec.id)
    var selectedCategory by remember(activeSpec.category) { mutableStateOf<EnhancementCategory?>(null) }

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
    val enhReq = remember(enhancedImageFile?.absolutePath, enhancedImageFile?.lastModified(), platformContext) {
        enhancedImageFile?.takeIf { it.exists() }?.let { f ->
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
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Color(0xFF2D333E)),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.89f)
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1A1D24))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.AutoFixHigh, null, tint = MaterialTheme.colorScheme.primary)
                        Column {
                            Text("AI Super-Resolution & Halftone Descreening", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "${activeSpec.name} • ${if (appSettings.enhancementDescreenEnabled) "Halftone Descreen ON" else "Descreen OFF"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFA8B3C5)
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (enhancedImageFile != null) {
                            FilterChip(
                                selected = enhancedDisplayEnabled,
                                onClick = { onToggleEnhancedDisplay(!enhancedDisplayEnabled) },
                                label = { Text(if (enhancedDisplayEnabled) "Showing Enhanced" else "Showing Original") }
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color(0xFFF1F4F8))
                        }
                    }
                }

                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // Left Side-by-Side Original vs Upscaled/Descreened Preview
                    Box(
                        modifier = Modifier
                            .weight(1.45f)
                            .fillMaxHeight()
                            .background(Color(0xFF0A0C10))
                            .padding(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Original Page", style = MaterialTheme.typography.labelMedium, color = Color(0xFFA8B3C5))
                                Spacer(Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF11141B)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (origReq != null) {
                                        AsyncImage(
                                            model = origReq,
                                            contentDescription = "Original Page",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    } else {
                                        Text("No page image", color = Color(0xFF8C97A8))
                                    }
                                }
                            }
                            Column(modifier = Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = if (lastResult != null) "Enhanced (${lastResult.enhancedWidth}×${lastResult.enhancedHeight} • ${lastResult.inferenceMs}ms)"
                                    else "Enhanced Output",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFF11141B)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    when {
                                        isEnhancing -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            CircularProgressIndicator()
                                            Spacer(Modifier.height(8.dp))
                                            Text("Enhancing tiles locally...", style = MaterialTheme.typography.bodySmall, color = Color(0xFFD0D8E8))
                                        }
                                        enhReq != null -> AsyncImage(
                                            model = enhReq,
                                            contentDescription = "Enhanced Page",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        else -> Text(
                                            "Click 'Enhance Page' on the right to preview.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color(0xFF8C97A8)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    VerticalDivider(color = Color(0xFF282E3A))

                    // Right Controls & Model Manager
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF1E222B))
                                .clickable {
                                    onSettingsChanged(appSettings.copy(enhancementDescreenEnabled = !appSettings.enhancementDescreenEnabled))
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Halftone Descreening", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "Smooths printed screentone dot moiré while protecting black ink lines (works with or without AI upscaler & improves colorization)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA8B3C5)
                                )
                            }
                            Switch(
                                checked = appSettings.enhancementDescreenEnabled,
                                onCheckedChange = { onSettingsChanged(appSettings.copy(enhancementDescreenEnabled = it)) }
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                enabled = !isEnhancing && (isModelReady || appSettings.enhancementDescreenEnabled),
                                onClick = onEnhanceCurrentPage,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (isEnhancing) "Processing..." else "Enhance Current Page")
                            }
                            if (enhancedImageFile != null) {
                                OutlinedButton(onClick = onSaveEnhancedPage) { Text("Save") }
                                TextButton(onClick = onClearEnhancedPage) {
                                    Text("Clear", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }

                        if (!isModelReady && !appSettings.enhancementDescreenEnabled) {
                            Text(
                                "Download any ONNX model below or enable Halftone Descreening to run.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }

                        enhanceStatusMsg?.let { msg ->
                            Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }

                        HorizontalDivider(color = Color(0xFF282E3A))

                        Text("ONNX Models (Tiles + SHA-256 Verified)", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = selectedCategory == null,
                                onClick = { selectedCategory = null },
                                label = { Text("All") }
                            )
                            EnhancementCategory.entries.forEach { cat ->
                                FilterChip(
                                    selected = selectedCategory == cat,
                                    onClick = { selectedCategory = cat },
                                    label = {
                                        Text(
                                            when (cat) {
                                                EnhancementCategory.DENOISE_1X -> "1× Denoise"
                                                EnhancementCategory.UPSCALE_2X -> "2× SPAN"
                                                EnhancementCategory.UPSCALE_4X -> "4× SR"
                                            }
                                        )
                                    }
                                )
                            }
                        }

                        val shownModels = enhancementService.modelManager.availableModels.filter {
                            selectedCategory == null || it.category == selectedCategory
                        }
                        shownModels.forEach { spec ->
                            EnhancementModelRow(
                                spec = spec,
                                state = modelStates[spec.id] ?: ModelDownloadState.NotDownloaded,
                                isSelected = appSettings.enhancementModelId == spec.id,
                                onSelect = {
                                    onSettingsChanged(appSettings.copy(enhancementModelId = spec.id))
                                },
                                onDownload = { enhancementService.modelManager.startDownload(spec.id) },
                                onPause = { enhancementService.modelManager.pauseDownload(spec.id) },
                                onDelete = { enhancementService.modelManager.deleteModel(spec.id) },
                                onVerify = {
                                    scope.launch {
                                        enhancementService.modelManager.verifyModelIntegrity(spec.id)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EnhancementModelRow(
    spec: EnhancementModelSpec,
    state: ModelDownloadState,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onDelete: () -> Unit,
    onVerify: () -> Unit
) {
    val mb = spec.expectedSizeBytes / (1024.0 * 1024.0)
    Surface(
        color = if (isSelected) Color(0xFF1F2B3D) else Color(0xFF1A1D24),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isSelected) MaterialTheme.colorScheme.primary else Color(0xFF2D333E)),
        modifier = Modifier.fillMaxWidth().clickable { onSelect() }
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(spec.name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${String.format("%.1f", mb)} MB • ${spec.license}", style = MaterialTheme.typography.labelSmall, color = Color(0xFFA8B3C5))
                }
                RadioButton(selected = isSelected, onClick = onSelect)
            }
            Text(spec.description, style = MaterialTheme.typography.bodySmall, color = Color(0xFFC8D0DE))
            when (state) {
                is ModelDownloadState.Downloading -> {
                    val frac = if (state.totalBytes > 0) (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) else 0f
                    LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("${(frac * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = onPause) { Text("Pause") }
                    }
                }
                is ModelDownloadState.Verifying -> {
                    Text("Verifying SHA-256...", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                is ModelDownloadState.Ready -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Installed ✓", style = MaterialTheme.typography.labelSmall, color = Color(0xFF7CE8A6), modifier = Modifier.align(Alignment.CenterVertically))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = onVerify) { Text("Verify") }
                        TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    }
                }
                is ModelDownloadState.Paused -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Paused", style = MaterialTheme.typography.labelSmall, color = Color(0xFFA8B3C5), modifier = Modifier.align(Alignment.CenterVertically))
                        Spacer(Modifier.weight(1f))
                        Button(onClick = onDownload) { Text("Resume") }
                        TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    }
                }
                is ModelDownloadState.Error -> {
                    Text(state.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    Button(onClick = onDownload) { Text("Retry Download") }
                }
                ModelDownloadState.NotDownloaded -> {
                    Button(onClick = onDownload) { Text("Download (${String.format("%.1f", mb)} MB)") }
                }
            }
        }
    }
}
