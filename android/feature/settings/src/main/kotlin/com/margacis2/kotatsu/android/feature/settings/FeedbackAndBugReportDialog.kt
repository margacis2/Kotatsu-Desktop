package com.margacis2.kotatsu.android.feature.settings

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.margacis2.kotatsu.android.core.database.KotatsuAndroidDatabase
import com.margacis2.kotatsu.android.core.design.AppIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import android.graphics.Bitmap
import android.util.Base64

enum class FeedbackMode(val label: String) {
    APP_REVIEW("App Review"),
    BUG_REPORT("Report a Bug")
}

private val reviewCategoryOptions = listOf(
    "Overall", "UI / Design", "Speed", "Sources", "Reader", "AI Features", "PC Sync"
)

private val bugSeverityOptions = listOf("Low", "Medium", "High", "Crash")

private val bugAreaOptions = listOf(
    "Home / Discover", "Browse / Search", "Reader", "Downloads", "AI Studio", "PC Sync", "Settings", "Other"
)

private fun starRatingLabel(rating: Int): String = when (rating) {
    1 -> "Poor"
    2 -> "Fair"
    3 -> "Good"
    4 -> "Great"
    5 -> "Excellent"
    else -> "Tap a star to rate"
}

private fun isSafeHttpsUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isBlank()) return false
    return runCatching {
        val uri = Uri.parse(trimmed)
        uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
    }.getOrDefault(false)
}

@Composable
fun FeedbackReopenPromptDialog(
    onDismissLater: () -> Unit,
    onTurnOffForever: () -> Unit,
    onStartReview: (Int) -> Unit,
    onReportBug: () -> Unit
) {
    var rating by remember { mutableIntStateOf(5) }
    AlertDialog(
        onDismissRequest = onDismissLater,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Enjoying Kotatsu-Redo (Fork)?", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "Your feedback helps us improve v1.0.5.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (i in 1..5) {
                        Text(
                            text = if (i <= rating) "★" else "☆",
                            style = MaterialTheme.typography.headlineMedium,
                            color = if (i <= rating) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clickable { rating = i }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = starRatingLabel(rating),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
                Text(
                    "You can write a quick review or report a bug (with optional screenshot). You can also turn this prompt off anytime in Settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onReportBug,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text("Report Bug", maxLines = 1)
                    }
                    Button(
                        onClick = { onStartReview(rating) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text("Write Review", maxLines = 1)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onTurnOffForever) {
                Text("Don't ask again")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissLater) {
                Text("Later")
            }
        }
    )
}

private fun isAppsScriptEndpoint(url: String): Boolean =
    url.trim().lowercase().startsWith("https://script.google.com/macros/")

private fun encodeOptionalScreenshotBase64(context: android.content.Context, uri: Uri?): String {
    if (uri == null) return ""
    return runCatching {
        val raw = context.contentResolver.openInputStream(uri)?.use { input ->
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeStream(input, null, opts)
        } ?: return ""
        val maxDim = 1280
        val scale = if (raw.width > maxDim || raw.height > maxDim) {
            minOf(maxDim.toFloat() / raw.width, maxDim.toFloat() / raw.height)
        } else 1f
        val resized = if (scale < 1f) {
            Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
        } else raw
        val out = ByteArrayOutputStream()
        resized.compress(Bitmap.CompressFormat.JPEG, 78, out)
        if (resized !== raw) resized.recycle()
        raw.recycle()
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrDefault("")
}

private fun postFeedbackJsonSync(endpointUrl: String, payloadJson: String): Result<String> = runCatching {
    val conn = (URL(endpointUrl.trim()).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 15_000
        readTimeout = 25_000
        doOutput = true
        instanceFollowRedirects = true
        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
    }
    try {
        conn.outputStream.use { it.write(payloadJson.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code in 200..399) {
            respText
        } else {
            throw IllegalStateException("HTTP $code: ${respText.take(120)}")
        }
    } finally {
        conn.disconnect()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedbackAndBugReportDialog(
    db: KotatsuAndroidDatabase,
    initialMode: FeedbackMode = FeedbackMode.APP_REVIEW,
    initialRating: Int = 5,
    defaultEndpoint: String = "",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val settings by db.settings.collectAsState()
    var isSubmitting by remember { mutableStateOf(false) }

    var mode by remember { mutableStateOf(initialMode) }
    var rating by remember { mutableIntStateOf(initialRating.coerceIn(1, 5)) }
    var selectedReviewCat by remember { mutableStateOf("Overall") }
    var reviewText by remember { mutableStateOf("") }

    var bugSeverity by remember { mutableStateOf("Medium") }
    var bugArea by remember { mutableStateOf("Home / Discover") }
    var bugTitle by remember { mutableStateOf("") }
    var bugSteps by remember { mutableStateOf("") }
    var includeDeviceInfo by remember { mutableStateOf(true) }
    var screenshotUri by remember { mutableStateOf<Uri?>(null) }
    var screenshotPreview by remember { mutableStateOf<ImageBitmap?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(screenshotUri) {
        val uri = screenshotUri
        if (uri == null) {
            screenshotPreview = null
            return@LaunchedEffect
        }
        screenshotPreview = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeStream(input, null, opts)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    val screenshotPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            screenshotUri = uri
            statusBanner = "Screenshot attached (optional)."
        }
    }

    fun buildFormattedReport(): Pair<String, String> {
        val deviceLine = if (includeDeviceInfo) {
            buildString {
                appendLine()
                appendLine("--- Device Info ---")
                appendLine("App: Kotatsu-Redo (Fork) v1.0.5 (Android)")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("OS: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("ABI: ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}")
                appendLine("Package: ${context.packageName}")
            }
        } else ""

        return if (mode == FeedbackMode.APP_REVIEW) {
            val subject = "[Review] ${rating}/5 - $selectedReviewCat (v1.0.5)"
            val body = buildString {
                appendLine("Type: App Review")
                appendLine("Rating: $rating / 5 (${starRatingLabel(rating)})")
                appendLine("Category: $selectedReviewCat")
                appendLine()
                appendLine("Feedback:")
                appendLine(reviewText.trim().ifBlank { "(No extra comment provided)" })
                append(deviceLine)
            }.trim()
            subject to body
        } else {
            val cleanTitle = bugTitle.trim().ifBlank { "Issue in $bugArea" }
            val subject = "[Bug][$bugSeverity] $cleanTitle (v1.0.5)"
            val body = buildString {
                appendLine("Type: Bug Report")
                appendLine("Severity: $bugSeverity")
                appendLine("Area: $bugArea")
                appendLine("Title: $cleanTitle")
                appendLine("Screenshot Attached: ${if (screenshotUri != null) "Yes" else "No"}")
                appendLine()
                appendLine("Steps to Reproduce / Details:")
                appendLine(bugSteps.trim().ifBlank { "(Please describe what happened)" })
                append(deviceLine)
            }.trim()
            subject to body
        }
    }

    fun markSubmitted() {
        db.updateSettings(
            db.settings.value.copy(
                feedbackSubmitted = true,
                feedbackPromptShown = true
            )
        )
    }

    fun openExternalUrl(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure { err ->
            statusBanner = "Could not open link: ${err.message}"
        }
    }

    fun shareReport() {
        val (subject, body) = buildFormattedReport()
        val intent = Intent(Intent.ACTION_SEND).apply {
            if (screenshotUri != null && mode == FeedbackMode.BUG_REPORT) {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, screenshotUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                type = "text/plain"
            }
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Send Feedback Report"))
            markSubmitted()
            statusBanner = "Report opened in share sheet."
        }.onFailure { err ->
            statusBanner = "Unable to open share sheet: ${err.message}"
        }
    }

    fun submitDirectOrShare() {
        val formUrl = settings.feedbackGoogleFormUrl.trim().ifBlank { defaultEndpoint.trim() }
        if (isAppsScriptEndpoint(formUrl)) {
            if (isSubmitting) return
            isSubmitting = true
            statusBanner = if (screenshotUri != null && mode == FeedbackMode.BUG_REPORT) {
                "Uploading report & screenshot directly to Google Sheet..."
            } else {
                "Sending report directly to Google Sheet..."
            }
            scope.launch {
                val deviceStr = if (includeDeviceInfo) {
                    "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) | ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}"
                } else ""
                val res = withContext(Dispatchers.IO) {
                    val shotB64 = if (mode == FeedbackMode.BUG_REPORT) {
                        encodeOptionalScreenshotBase64(context, screenshotUri)
                    } else ""
                    val json = JSONObject().apply {
                        put("type", if (mode == FeedbackMode.APP_REVIEW) "App Review" else "Bug Report")
                        if (mode == FeedbackMode.APP_REVIEW) {
                            put("rating", rating)
                            put("categoryOrArea", selectedReviewCat)
                            put("severity", "")
                            put("title", "App Review ($rating/5)")
                            put("message", reviewText.trim())
                        } else {
                            put("rating", "")
                            put("categoryOrArea", bugArea)
                            put("severity", bugSeverity)
                            put("title", bugTitle.trim().ifBlank { "Issue in $bugArea" })
                            put("message", bugSteps.trim())
                        }
                        put("appVersion", "1.0.5 (Android)")
                        put("deviceInfo", deviceStr)
                        if (shotB64.isNotEmpty()) {
                            put("screenshotBase64", shotB64)
                        }
                    }.toString()
                    postFeedbackJsonSync(formUrl, json)
                }
                isSubmitting = false
                res.onSuccess {
                    markSubmitted()
                    Toast.makeText(context, "Thank you! Report saved automatically.", Toast.LENGTH_LONG).show()
                    onDismiss()
                }.onFailure { err ->
                    statusBanner = "Auto-submit failed (${err.message}). You can use Share / Copy below."
                }
            }
        } else {
            shareReport()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Feedback & Bug Report",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Kotatsu-Redo (Fork) v1.0.5",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(AppIcons.Close, contentDescription = "Close")
                    }
                }

                SecondaryTabRow(selectedTabIndex = if (mode == FeedbackMode.APP_REVIEW) 0 else 1) {
                    FeedbackMode.entries.forEach { tab ->
                        Tab(
                            selected = mode == tab,
                            onClick = { mode = tab; statusBanner = null },
                            text = { Text(tab.label, maxLines = 1, softWrap = false) }
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {

                if (mode == FeedbackMode.APP_REVIEW) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("How would you rate the app?", style = MaterialTheme.typography.labelLarge)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            for (i in 1..5) {
                                Text(
                                    text = if (i <= rating) "★" else "☆",
                                    style = MaterialTheme.typography.headlineLarge,
                                    color = if (i <= rating) Color(0xFFFFB300) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .clickable { rating = i }
                                        .padding(horizontal = 8.dp)
                                )
                            }
                        }
                        Text(
                            starRatingLabel(rating),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                        Text("Category", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(reviewCategoryOptions) { cat ->
                                FilterChip(
                                    selected = selectedReviewCat == cat,
                                    onClick = { selectedReviewCat = cat },
                                    label = { Text(cat, maxLines = 1) }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = reviewText,
                            onValueChange = { reviewText = it },
                            label = { Text("Your Review / Suggestions") },
                            placeholder = { Text("What do you love or want improved?") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Severity", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(bugSeverityOptions) { sev ->
                                FilterChip(
                                    selected = bugSeverity == sev,
                                    onClick = { bugSeverity = sev },
                                    label = { Text(sev, maxLines = 1) }
                                )
                            }
                        }
                        Text("Affected Screen / Feature", style = MaterialTheme.typography.labelLarge)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(bugAreaOptions) { area ->
                                FilterChip(
                                    selected = bugArea == area,
                                    onClick = { bugArea = area },
                                    label = { Text(area, maxLines = 1) }
                                )
                            }
                        }
                        OutlinedTextField(
                            value = bugTitle,
                            onValueChange = { bugTitle = it },
                            label = { Text("Bug Summary") },
                            placeholder = { Text("e.g., Crash when opening chapter list") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = bugSteps,
                            onValueChange = { bugSteps = it },
                            label = { Text("Steps to Reproduce & Details") },
                            placeholder = { Text("Tell us what you did and what went wrong...") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Optional screenshot attachment
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Screenshot (Optional)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            if (screenshotUri != null) "Attached — ready to share with your report."
                                            else "Attach a screenshot to help reproduce the bug faster.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { screenshotPicker.launch("image/*") },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text(if (screenshotUri != null) "Change" else "Attach", maxLines = 1)
                                    }
                                }
                                if (screenshotPreview != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Image(
                                            bitmap = screenshotPreview!!,
                                            contentDescription = "Attached Bug Screenshot",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(width = 64.dp, height = 88.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                        )
                                        Text(
                                            screenshotUri?.lastPathSegment.orEmpty().ifBlank { "Selected image" },
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(onClick = { screenshotUri = null }) {
                                            Icon(AppIcons.Delete, contentDescription = "Remove Screenshot")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Include device info", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                        Text(
                            "Adds app version, phone model, Android API (no personal data).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = includeDeviceInfo, onCheckedChange = { includeDeviceInfo = it })
                }

                }

                statusBanner?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }

                // Primary submission row
                val formUrl = settings.feedbackGoogleFormUrl.trim().ifBlank { defaultEndpoint.trim() }
                val hasDirectEndpoint = isAppsScriptEndpoint(formUrl)
                val hasValidForm = isSafeHttpsUrl(formUrl)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        enabled = !isSubmitting,
                        onClick = { submitDirectOrShare() },
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isSubmitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Sending...", maxLines = 1)
                        } else {
                            Text(
                                when {
                                    hasDirectEndpoint -> "Send Report"
                                    screenshotUri != null && mode == FeedbackMode.BUG_REPORT -> "Share + Screenshot"
                                    else -> "Send Report"
                                },
                                maxLines = 1
                            )
                        }
                    }
                    if (hasValidForm && !hasDirectEndpoint) {
                        FilledTonalButton(
                            onClick = {
                                val (_, body) = buildFormattedReport()
                                clipboard.setText(AnnotatedString(body))
                                markSubmitted()
                                Toast.makeText(context, "Report copied — paste into Google Form!", Toast.LENGTH_LONG).show()
                                openExternalUrl(formUrl)
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Google Form", maxLines = 1)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val (_, body) = buildFormattedReport()
                            clipboard.setText(AnnotatedString(body))
                            statusBanner = "Report copied to clipboard."
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Copy Summary", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            val (_, body) = buildFormattedReport()
                            clipboard.setText(AnnotatedString(body))
                            markSubmitted()
                            Toast.makeText(context, "Report copied — paste into GitHub Issue!", Toast.LENGTH_LONG).show()
                            openExternalUrl("https://github.com/margacis2/Kotatsu-Desktop/issues/new")
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("GitHub Issue", maxLines = 1) }
                }
            }
        }
        }
    }
}
