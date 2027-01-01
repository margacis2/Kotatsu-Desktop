package com.margacis2.kotatsu

import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

enum class FeedbackCategory(
    val label: String,
    val githubLabel: String,
    val titlePrefix: String
) {
    BUG("Bug Report", "bug", "[Bug] "),
    BROKEN_SOURCE("Broken Manga Source", "bug", "[Source] "),
    FEATURE("Feature Request", "enhancement", "[Feature] ")
}

object FeedbackHelper {
    private const val REPO_ISSUES_URL = "https://github.com/margacis2/Kotatsu-Desktop/issues/new"
    const val APP_VERSION = "1.0.5"

    private val recentLogs = ArrayDeque<String>(25)

    @Synchronized
    fun logError(tag: String, message: String, throwable: Throwable? = null) {
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        val errorDetail = if (throwable != null) {
            "(${throwable::class.simpleName}: ${throwable.message})"
        } else {
            ""
        }
        val entry = "[$timestamp] [$tag] $message $errorDetail".trim()
        if (recentLogs.size >= 25) {
            recentLogs.removeFirst()
        }
        recentLogs.addLast(entry)
    }

    @Synchronized
    fun getRecentLogsText(): String =
        if (recentLogs.isEmpty()) "No errors recorded in this session." else recentLogs.joinToString("\n")

    fun buildDiagnosticBlock(
        appSettings: AppSettings? = null,
        sourceName: String? = null,
        mangaTitle: String? = null,
        errorDetails: String? = null
    ): String {
        val osName = System.getProperty("os.name") ?: "Unknown OS"
        val osVer = System.getProperty("os.version") ?: ""
        val osArch = System.getProperty("os.arch") ?: ""
        val javaVer = System.getProperty("java.version") ?: "Unknown Java"
        val javaVendor = System.getProperty("java.vendor") ?: ""

        return buildString {
            appendLine("### Environment & Diagnostics")
            appendLine("- **App Version:** Kotatsu-Redo (Fork) v$APP_VERSION")
            appendLine("- **OS:** $osName $osVer ($osArch)")
            appendLine("- **Java Runtime:** $javaVer ($javaVendor)")
            if (appSettings != null) {
                appendLine("- **Settings:** Lang=${appSettings.defaultLanguage}, Reader=${appSettings.defaultReaderModeName}, Preload=${appSettings.preloadPagesCount}, HideNSFW=${appSettings.hideNsfw}")
            }
            if (!sourceName.isNullOrBlank()) {
                appendLine("- **Source:** $sourceName")
            }
            if (!mangaTitle.isNullOrBlank()) {
                appendLine("- **Manga:** $mangaTitle")
            }
            if (!errorDetails.isNullOrBlank()) {
                appendLine()
                appendLine("### Error Details")
                appendLine("```text")
                appendLine(errorDetails.trim())
                appendLine("```")
            }
            val logs = getRecentLogsText()
            if (logs != "No errors recorded in this session.") {
                appendLine()
                appendLine("### Recent Session Logs")
                appendLine("```text")
                appendLine(logs)
                appendLine("```")
            }
        }
    }

    fun formatFullReport(
        category: FeedbackCategory,
        summary: String,
        description: String,
        appSettings: AppSettings? = null,
        sourceName: String? = null,
        mangaTitle: String? = null,
        errorDetails: String? = null
    ): Pair<String, String> {
        val fullTitle = "${category.titlePrefix}${summary.ifBlank { "Feedback / Issue" }}"
        val body = buildString {
            appendLine("### Description")
            appendLine(description.ifBlank { "_Please describe what happened or what you'd like to see._" })
            appendLine()
            append(
                buildDiagnosticBlock(
                    appSettings = appSettings,
                    sourceName = sourceName,
                    mangaTitle = mangaTitle,
                    errorDetails = errorDetails
                )
            )
        }
        return fullTitle to body
    }

    fun copyToClipboard(text: String) {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
    }

    fun openGitHubIssue(
        category: FeedbackCategory,
        summary: String,
        description: String,
        appSettings: AppSettings? = null,
        sourceName: String? = null,
        mangaTitle: String? = null,
        errorDetails: String? = null
    ): Result<Unit> = runCatching {
        val (title, body) = formatFullReport(
            category = category,
            summary = summary,
            description = description,
            appSettings = appSettings,
            sourceName = sourceName,
            mangaTitle = mangaTitle,
            errorDetails = errorDetails
        )
        val encodedTitle = URLEncoder.encode(title, StandardCharsets.UTF_8)
        val encodedBody = URLEncoder.encode(body.take(4000), StandardCharsets.UTF_8)
        val encodedLabel = URLEncoder.encode(category.githubLabel, StandardCharsets.UTF_8)
        val url = "$REPO_ISSUES_URL?title=$encodedTitle&labels=$encodedLabel&body=$encodedBody"

        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
        } else {
            throw IllegalStateException("System browser cannot be opened automatically.")
        }
    }
}
