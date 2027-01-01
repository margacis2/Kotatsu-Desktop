package com.margacis2.kotatsu.android.feature.ai

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.margacis2.kotatsu.android.core.ai.*
import com.margacis2.kotatsu.android.core.common.*
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.*
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationModelSpec
import com.margacis2.kotatsu.companion.core.translation.SharedTranslationPurpose
import kotlinx.coroutines.launch

internal enum class ModelUsageFilter(val label: String) {
    ALL("All"),
    COLORIZATION("Colorization"),
    PANEL("Panel Detection"),
    TRANSLATION("Translation")
}

@Composable
internal fun UnifiedAiModelsTab(
    db: KotatsuAndroidDatabase,
    colorManager: AndroidColorizationManager,
    panelDetector: AndroidPanelDetector,
    translationManager: MangaTranslationManager,
    initialUsageFilter: ModelUsageFilter = ModelUsageFilter.ALL
) {
    val scope = rememberCoroutineScope()
    val settings by db.settings.collectAsState()
    val colorModelStates by colorManager.modelStates.collectAsState()
    val panelStatuses by panelDetector.modelManager.statuses.collectAsState()
    val trModelStates by translationManager.modelManager.modelStates.collectAsState()
    val hw = remember { colorManager.inspectDeviceHardware() }
    var freeStorageBytes by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        freeStorageBytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            colorManager.freeStorageBytes()
        }
    }

    var usageFilter by remember(initialUsageFilter) { mutableStateOf(initialUsageFilter) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var verifyStates by remember { mutableStateOf<Map<String, Pair<Boolean?, String>>>(emptyMap()) }

    val installedColorCount = remember(colorModelStates) {
        colorManager.availableModels.count { colorModelStates[it.id] is AndroidModelDownloadState.Installed }
    }
    val installedPanelCount = remember(panelStatuses) {
        AndroidPanelModelVariant.entries.count { panelStatuses[it] is AndroidPanelModelStatus.Installed }
    }
    val installedTrCount = remember(trModelStates) {
        translationManager.modelManager.availableModels.count { trModelStates[it.id] is AndroidModelDownloadState.Installed }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (statusBanner != null) {
            item {
                EditorialCard {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { statusBanner = null }) { Text("OK") }
                    }
                }
            }
        }

        // Usage Category Selector (Cleanly separates models by usage)
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(ModelUsageFilter.entries) { grp ->
                    val countSuffix = when (grp) {
                        ModelUsageFilter.ALL -> " (${installedColorCount + installedPanelCount + installedTrCount})"
                        ModelUsageFilter.COLORIZATION -> " ($installedColorCount)"
                        ModelUsageFilter.PANEL -> " ($installedPanelCount)"
                        ModelUsageFilter.TRANSLATION -> " ($installedTrCount)"
                    }
                    FilterChip(
                        selected = usageFilter == grp,
                        onClick = { usageFilter = grp },
                        label = { Text("${grp.label}$countSuffix", maxLines = 1) }
                    )
                }
            }
        }

        // Device Acceleration & Storage Overview
        item {
            EditorialCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Device AI Engine & Storage", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    val freeText = if (freeStorageBytes > 0L) FormatUtils.formatSizeBytes(freeStorageBytes) else "..."
                    Text(
                        "RAM: ${hw.availRamMb} MB free / ${hw.totalRamMb} MB • NNAPI: ${if (hw.supportsNnapi) "Ready" else "CPU"} • Thermal: ${hw.thermalStatusLabel} • Free: $freeText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LazyRow(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidAiPerformanceProfile.entries) { prof ->
                                FilterChip(
                                    selected = settings.aiPerformanceProfileName == prof.name,
                                    onClick = { db.updateSettings(settings.copy(aiPerformanceProfileName = prof.name, translationProfileName = prof.name)) },
                                    label = { Text(prof.label, maxLines = 1) }
                                )
                            }
                        }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(AndroidExecutionPreference.entries) { pref ->
                            FilterChip(
                                selected = settings.executionPref == pref.name,
                                onClick = { db.updateSettings(settings.copy(executionPref = pref.name)) },
                                label = { Text(pref.label, maxLines = 1) }
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Background Service & Auto-Colorize", style = MaterialTheme.typography.bodySmall)
                            Text("Run batch jobs reliably when switching apps", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(
                            checked = settings.colorizeInBackgroundService,
                            onCheckedChange = { db.updateSettings(settings.copy(colorizeInBackgroundService = it)) }
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Auto-Colorize Ahead in Reader", style = MaterialTheme.typography.bodySmall)
                        Switch(
                            checked = settings.autoColorizeEnabled,
                            onCheckedChange = { db.updateSettings(settings.copy(autoColorizeEnabled = it)) }
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                colorManager.clearColorizedCache()
                                translationManager.clearAllTranslationCache()
                                statusBanner = "Cleared generated AI image & translation caches (models preserved)."
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Clear AI Output Caches") }
                }
            }
        }

        // GROUP 1: AI COLORIZATION MODELS
        if (usageFilter == ModelUsageFilter.ALL || usageFilter == ModelUsageFilter.COLORIZATION) {
            item {
                SectionHeader(
                    title = "1. AI Colorization Models",
                    subtitle = "Manga-to-color GAN & U-Net inference models • $installedColorCount installed"
                )
            }
            items(colorManager.availableModels, key = { "col_${it.id}" }) { spec ->
                val st = colorModelStates[spec.id] ?: AndroidModelDownloadState.NotInstalled
                val isActive = settings.activeColorModelId == spec.id
                val ramWarn = hw.totalRamMb in 1..6000 && spec.expectedSizeBytes >= 140L * 1024 * 1024
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(spec.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text(
                                    "${spec.tier.label} • ${spec.formatLabel} • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)} • ≥${spec.minRamGb}GB RAM",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (isActive && st is AndroidModelDownloadState.Installed) {
                                StatusPill("Active", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                        Text(spec.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (ramWarn && st !is AndroidModelDownloadState.Installed) {
                            Text(
                                "Large model for ${hw.totalRamMb / 1024}GB RAM — Balanced lightweight models run faster.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                        when (st) {
                            is AndroidModelDownloadState.Downloading -> {
                                val pct = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else 0f
                                LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                    Text("${FormatUtils.formatSizeBytes(st.downloadedBytes)} / ${FormatUtils.formatSizeBytes(st.totalBytes)}", style = MaterialTheme.typography.labelSmall)
                                    Row {
                                        TextButton(onClick = { colorManager.pauseDownload(spec.id) }) { Text("Pause") }
                                        TextButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                    }
                                }
                            }
                            is AndroidModelDownloadState.Paused -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                    OutlinedButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                }
                            }
                            is AndroidModelDownloadState.Installed -> {
                                val vRes = verifyStates["col_${spec.id}"]
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ModelActivationToggleButton(
                                        isActive = isActive,
                                        onActivate = {
                                            db.updateSettings(settings.copy(activeColorModelId = spec.id))
                                            statusBanner = "${spec.name} activated."
                                        },
                                        onDeactivate = {
                                            db.updateSettings(settings.copy(activeColorModelId = ""))
                                            colorManager.unloadActiveModelSession()
                                            statusBanner = "${spec.name} deactivated."
                                        }
                                    )
                                    OutlinedButton(onClick = {
                                        verifyStates = verifyStates + ("col_${spec.id}" to (null to "Verifying SHA-256 & ONNX files..."))
                                        scope.launch {
                                            colorManager.verifyModelIntegrity(spec.id)
                                                .onSuccess { msg ->
                                                    verifyStates = verifyStates + ("col_${spec.id}" to (true to msg))
                                                    statusBanner = msg
                                                }
                                                .onFailure { err ->
                                                    val m = err.message ?: "Verification failed"
                                                    verifyStates = verifyStates + ("col_${spec.id}" to (false to m))
                                                    statusBanner = m
                                                }
                                        }
                                    }) { Text("Verify") }
                                    OutlinedButton(onClick = {
                                        verifyStates = verifyStates - "col_${spec.id}"
                                        colorManager.deleteModel(spec.id)
                                    }) { Text("Delete") }
                                }
                                vRes?.let { (ok, msg) ->
                                    Text(
                                        text = if (ok == true) "✓ $msg" else if (ok == false) "✗ $msg" else msg,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when (ok) {
                                            true -> MaterialTheme.colorScheme.primary
                                            false -> MaterialTheme.colorScheme.error
                                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                            is AndroidModelDownloadState.Error -> {
                                Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) { Text("Retry") }
                                    OutlinedButton(onClick = { colorManager.cancelDownload(spec.id) }) { Text("Clear") }
                                }
                            }
                            AndroidModelDownloadState.NotInstalled -> {
                                Button(onClick = { colorManager.startOrResumeDownload(spec.id) }) {
                                    Icon(AppIcons.Download, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Download (${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)})")
                                }
                            }
                        }
                    }
                }
            }
        }

        // GROUP 2: AI PANEL DETECTION MODELS
        if (usageFilter == ModelUsageFilter.ALL || usageFilter == ModelUsageFilter.PANEL) {
            item {
                SectionHeader(
                    title = "2. AI Panel Detection Models",
                    subtitle = "Smart guided panel zoom & manga frame cropping • $installedPanelCount installed"
                )
            }
            items(AndroidPanelModelVariant.entries, key = { "pan_${it.id}" }) { variant ->
                val st = panelStatuses[variant] ?: AndroidPanelModelStatus.NotInstalled
                val isActive = settings.selectedPanelModelId == variant.id
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(variant.displayName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                Text("${variant.sizeLabel} • ${variant.description}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (isActive && st is AndroidPanelModelStatus.Installed) {
                                StatusPill("Active", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                        when (st) {
                            is AndroidPanelModelStatus.Downloading -> {
                                LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("${FormatUtils.formatSizeBytes(st.downloadedBytes)} / ${FormatUtils.formatSizeBytes(st.totalBytes)}", style = MaterialTheme.typography.labelSmall)
                                    TextButton(onClick = { panelDetector.modelManager.cancelDownload(variant) }) { Text("Cancel") }
                                }
                            }
                            is AndroidPanelModelStatus.Installed -> {
                                val vRes = verifyStates["pan_${variant.id}"]
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ModelActivationToggleButton(
                                        isActive = isActive,
                                        onActivate = {
                                            db.updateSettings(settings.copy(selectedPanelModelId = variant.id))
                                            statusBanner = "${variant.displayName} activated."
                                        },
                                        onDeactivate = {
                                            db.updateSettings(settings.copy(selectedPanelModelId = ""))
                                            statusBanner = "${variant.displayName} deactivated."
                                        }
                                    )
                                    OutlinedButton(onClick = {
                                        verifyStates = verifyStates + ("pan_${variant.id}" to (null to "Verifying model file..."))
                                        scope.launch {
                                            panelDetector.modelManager.verifyModelIntegrity(variant)
                                                .onSuccess { msg ->
                                                    verifyStates = verifyStates + ("pan_${variant.id}" to (true to msg))
                                                    statusBanner = msg
                                                }
                                                .onFailure { err ->
                                                    val m = err.message ?: "Verification failed"
                                                    verifyStates = verifyStates + ("pan_${variant.id}" to (false to m))
                                                    statusBanner = m
                                                }
                                        }
                                    }) { Text("Verify") }
                                    OutlinedButton(onClick = {
                                        verifyStates = verifyStates - "pan_${variant.id}"
                                        scope.launch { panelDetector.modelManager.deleteModel(variant) }
                                    }) {
                                        Text("Delete")
                                    }
                                }
                                vRes?.let { (ok, msg) ->
                                    Text(
                                        text = if (ok == true) "✓ $msg" else if (ok == false) "✗ $msg" else msg,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when (ok) {
                                            true -> MaterialTheme.colorScheme.primary
                                            false -> MaterialTheme.colorScheme.error
                                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                            is AndroidPanelModelStatus.Error -> {
                                Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                Button(onClick = { scope.launch { panelDetector.modelManager.downloadModel(variant) } }) { Text("Retry") }
                            }
                            AndroidPanelModelStatus.NotInstalled -> {
                                Button(onClick = { scope.launch { panelDetector.modelManager.downloadModel(variant) } }) {
                                    Icon(AppIcons.Download, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Download (${variant.sizeLabel})")
                                }
                            }
                        }
                    }
                }
            }
        }

        // GROUP 3: AI TRANSLATION PIPELINE MODELS
        if (usageFilter == ModelUsageFilter.ALL || usageFilter == ModelUsageFilter.TRANSLATION) {
            item {
                SectionHeader(
                    title = "3. AI Translation Pipeline Models",
                    subtitle = "Organized by stage: Text Detection -> OCR -> Translation -> Inpainting ($installedTrCount installed)"
                )
            }
            item {
                EditorialCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Translation Engine Mode", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(AndroidTranslationMode.entries) { m ->
                                FilterChip(
                                    selected = settings.translationMode == m,
                                    onClick = { db.updateSettings(settings.copy(translationModeName = m.name)) },
                                    label = { Text(m.label, maxLines = 1) }
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("Free Online OCR Translator (No API Key)", style = MaterialTheme.typography.bodySmall)
                                Text("Translates extracted local OCR text online when enabled", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = settings.freeOnlineTranslateEnabled,
                                onCheckedChange = { db.updateSettings(settings.copy(freeOnlineTranslateEnabled = it)) }
                            )
                        }
                        if (settings.freeOnlineTranslateEnabled) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(AndroidFreeOnlineTranslator.entries) { p ->
                                    FilterChip(
                                        selected = settings.freeOnlineTranslator == p,
                                        onClick = { db.updateSettings(settings.copy(freeOnlineTranslateProvider = p.name)) },
                                        label = { Text(p.label, maxLines = 1) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            SharedTranslationPurpose.entries.forEach { purpose ->
                val list = translationManager.modelManager.modelsForPurpose(purpose)
                item(key = "tr_hdr_${purpose.name}") {
                    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Stage: ${purpose.label}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Text(purpose.subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                items(list, key = { "tr_${it.id}" }) { spec: SharedTranslationModelSpec ->
                    val st = trModelStates[spec.id] ?: AndroidModelDownloadState.NotInstalled
                    val isSelected = isTranslationModelActive(spec, settings)
                    EditorialCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(spec.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${spec.tier.label} • ${spec.formatLabel} • ${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)} • ${spec.license}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                if (isSelected && st is AndroidModelDownloadState.Installed) {
                                    StatusPill("Active", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                                }
                            }
                            Text("Languages: ${spec.supportedLanguages}", style = MaterialTheme.typography.labelSmall)
                            when (st) {
                                is AndroidModelDownloadState.Downloading -> {
                                    val pct = if (st.totalBytes > 0L) (st.downloadedBytes.toFloat() / st.totalBytes).coerceIn(0f, 1f) else 0f
                                    LinearProgressIndicator(progress = { pct }, modifier = Modifier.fillMaxWidth())
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("${FormatUtils.formatSizeBytes(st.downloadedBytes)} / ${FormatUtils.formatSizeBytes(st.totalBytes)}", style = MaterialTheme.typography.labelSmall)
                                        Row {
                                            TextButton(onClick = { translationManager.modelManager.pauseDownload(spec.id) }) { Text("Pause") }
                                            TextButton(onClick = { translationManager.modelManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                        }
                                    }
                                }
                                is AndroidModelDownloadState.Paused -> {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { translationManager.modelManager.startOrResumeDownload(spec.id) }) { Text("Resume") }
                                        OutlinedButton(onClick = { translationManager.modelManager.cancelDownload(spec.id) }) { Text("Cancel") }
                                    }
                                }
                                is AndroidModelDownloadState.Installed -> {
                                    val vRes = verifyStates["tr_${spec.id}"]
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ModelActivationToggleButton(
                                            isActive = isSelected,
                                            onActivate = { activateTranslationModel(db, settings, spec) },
                                            onDeactivate = {
                                                deactivateTranslationModel(db, settings, spec)
                                                translationManager.releaseIdleMemory()
                                                statusBanner = "${spec.name} deactivated."
                                            }
                                        )
                                        OutlinedButton(onClick = {
                                            verifyStates = verifyStates + ("tr_${spec.id}" to (null to "Verifying model files..."))
                                            scope.launch {
                                                translationManager.modelManager.verifyModelIntegrity(spec.id)
                                                    .onSuccess { msg ->
                                                        verifyStates = verifyStates + ("tr_${spec.id}" to (true to msg))
                                                        statusBanner = msg
                                                    }
                                                    .onFailure { err ->
                                                        val m = err.message ?: "Verification failed"
                                                        verifyStates = verifyStates + ("tr_${spec.id}" to (false to m))
                                                        statusBanner = m
                                                    }
                                            }
                                        }) { Text("Verify") }
                                        OutlinedButton(onClick = {
                                            verifyStates = verifyStates - "tr_${spec.id}"
                                            translationManager.modelManager.deleteModel(spec.id)
                                        }) { Text("Delete") }
                                    }
                                    vRes?.let { (ok, msg) ->
                                        Text(
                                            text = if (ok == true) "✓ $msg" else if (ok == false) "✗ $msg" else msg,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = when (ok) {
                                                true -> MaterialTheme.colorScheme.primary
                                                false -> MaterialTheme.colorScheme.error
                                                null -> MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                                is AndroidModelDownloadState.Error -> {
                                    Text(st.message, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = { translationManager.modelManager.startOrResumeDownload(spec.id) }) { Text("Retry") }
                                        OutlinedButton(onClick = { translationManager.modelManager.cancelDownload(spec.id) }) { Text("Clear") }
                                    }
                                }
                                AndroidModelDownloadState.NotInstalled -> {
                                    Button(onClick = { translationManager.modelManager.startOrResumeDownload(spec.id) }) {
                                        Icon(AppIcons.Download, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Download (${FormatUtils.formatSizeBytes(spec.expectedSizeBytes)})")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
