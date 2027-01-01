package com.margacis2.kotatsu.companion.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class ReleaseDownloadLinks(
    val versionTag: String = "",
    val releasePageUrl: String = CompanionReleaseLinks.RELEASES_LATEST_URL,
    val msiUrl: String? = null,
    val portableZipUrl: String? = null,
    val apkUrl: String? = null
)

object CompanionReleaseLinks {
    const val REPO_OWNER = "margacis2"
    const val REPO_NAME = "Kotatsu-Desktop"
    const val UPSTREAM_URL = "https://github.com/Kotatsu-Redo/Kotatsu-Redo"
    const val PROFILE_URL = "https://github.com/margacis2"
    const val REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val RELEASES_URL = "$REPO_URL/releases"
    const val RELEASES_LATEST_URL = "$REPO_URL/releases/latest"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val GPL_V3_URL = "https://www.gnu.org/licenses/gpl-3.0.html"

    private val json = Json { ignoreUnknownKeys = true }

    fun parseGithubLatestReleaseJson(rawJson: String): ReleaseDownloadLinks {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val tagName = root["tag_name"]?.jsonPrimitive?.content.orEmpty()
        val htmlUrl = root["html_url"]?.jsonPrimitive?.content ?: RELEASES_LATEST_URL
        val assets = root["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()

        fun findAsset(predicate: (String) -> Boolean): String? =
            assets.firstOrNull {
                val name = it["name"]?.jsonPrimitive?.content.orEmpty()
                predicate(name)
            }?.get("browser_download_url")?.jsonPrimitive?.content

        val msi = findAsset { it.endsWith(".msi", ignoreCase = true) }
        val zip = findAsset { it.endsWith(".zip", ignoreCase = true) && !it.endsWith(".bk.zip", ignoreCase = true) }
        val apk = findAsset {
            it.endsWith(".apk", ignoreCase = true) && it.contains("arm64", ignoreCase = true)
        } ?: findAsset { it.endsWith(".apk", ignoreCase = true) }

        return ReleaseDownloadLinks(
            versionTag = tagName,
            releasePageUrl = htmlUrl,
            msiUrl = msi,
            portableZipUrl = zip,
            apkUrl = apk
        )
    }

    fun isRemoteReleaseNewer(currentVersion: String, remoteTag: String): Boolean {
        val remoteParts = remoteTag.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val currentParts = currentVersion.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .split(".")
            .map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }

    fun fetchLatestGithubReleaseLinksSync(timeoutMs: Int = 8000): Result<ReleaseDownloadLinks> = runCatching {
        val url = java.net.URI.create(LATEST_RELEASE_API_URL).toURL()
        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "Kotatsu-Redo-Fork")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("GitHub API HTTP $code")
            parseGithubLatestReleaseJson(body)
        } finally {
            conn.disconnect()
        }
    }
}
