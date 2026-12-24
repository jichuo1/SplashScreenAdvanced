package com.SplashScreenAdvanced.xposedmodule.utils.update

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/** GitHub Release 更新检查器（STABLE / PREVIEW 双渠道 + 仓库白名单 + 镜像回退 + 512KB 上限）。 */
object GitHubReleaseChecker {

    const val REPOSITORY_URL = "https://github.com/jichuo1/SplashScreenAdvanced"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/jichuo1/SplashScreenAdvanced/releases/latest"
    private const val RELEASES_LIST_API = "https://api.github.com/repos/jichuo1/SplashScreenAdvanced/releases?per_page=20"
    private const val RELEASE_PATH_PREFIX = "/jichuo1/SplashScreenAdvanced/releases/"
    private const val USER_AGENT = "SplashScreenAdvanced-Android"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val RELEASE_DETAILS_CONNECT_TIMEOUT_MS = 4_000
    private const val RELEASE_DETAILS_READ_TIMEOUT_MS = 4_000
    private const val MAX_RESPONSE_LENGTH = 512 * 1024
    private const val RELEASE_DETAILS_MIRROR_BASE = "https://kkgithub.com"
    private const val PREVIEW_MAX_RELEASES = 20
    private const val MAX_REDIRECTS = 3
    private val ALLOWED_API_HOSTS = setOf("api.github.com", "github.com", "gh-proxy.com", "objects.githubusercontent.com")

    internal val RELEASE_ENDPOINTS = listOf(
        ReleaseEndpoint("GitHub", LATEST_RELEASE_API),
        ReleaseEndpoint("gh-proxy.com", "https://gh-proxy.com/$LATEST_RELEASE_API"),
    )

    internal val PREVIEW_RELEASE_ENDPOINTS = listOf(
        ReleaseEndpoint("GitHub", RELEASES_LIST_API),
        ReleaseEndpoint("gh-proxy.com", "https://gh-proxy.com/$RELEASES_LIST_API"),
    )

    internal data class ReleaseEndpoint(
        val name: String,
        val url: String,
        val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        val readTimeoutMs: Int = READ_TIMEOUT_MS,
    )

    enum class UpdateChannel(val storageValue: String) {
        STABLE("stable"),
        PREVIEW("preview");

        companion object {
            fun fromStorageValue(value: String?): UpdateChannel =
                entries.firstOrNull { it.storageValue == value } ?: STABLE
        }
    }

    data class ReleaseInfo(
        val tagName: String,
        val displayName: String,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkDownloadUrl: String?,
        val prerelease: Boolean,
        val releaseNotesTruncated: Boolean = false,
    )

    data class ReleaseDetailsDestination(val url: String, val usesMirror: Boolean)

    data class ReleaseVersion(val major: Long, val minor: Long, val patch: Long, val alphaNumber: Long?) : Comparable<ReleaseVersion> {
        val isStable: Boolean get() = alphaNumber == null

        override fun compareTo(other: ReleaseVersion): Int {
            major.compareTo(other.major).let { if (it != 0) return it }
            minor.compareTo(other.minor).let { if (it != 0) return it }
            patch.compareTo(other.patch).let { if (it != 0) return it }
            return (alphaNumber ?: Long.MAX_VALUE).compareTo(other.alphaNumber ?: Long.MAX_VALUE)
        }

        companion object {
            private val TAG_REGEX = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-alpha\\.(\\d+))?$")

            fun parse(value: String): ReleaseVersion? {
                val m = TAG_REGEX.matchEntire(value.trim().trim('"')) ?: return null
                val alpha = m.groupValues[4]
                return ReleaseVersion(
                    major = m.groupValues[1].toLongOrNull() ?: return null,
                    minor = m.groupValues[2].toLongOrNull() ?: return null,
                    patch = m.groupValues[3].toLongOrNull() ?: return null,
                    alphaNumber = if (alpha.isEmpty()) null else alpha.toLongOrNull() ?: return null,
                )
            }
        }
    }

    enum class VersionRelation { REMOTE_NEWER, EQUAL, LOCAL_NEWER }

    @Throws(IOException::class)
    fun fetchLatestRelease(channel: UpdateChannel): ReleaseInfo = when (channel) {
        UpdateChannel.STABLE -> fetchWithFallback(RELEASE_ENDPOINTS) { parseLatestStableRelease(fetchPayload(it)) }
        UpdateChannel.PREVIEW -> fetchWithFallback(PREVIEW_RELEASE_ENDPOINTS) { parsePreviewReleases(fetchPayload(it)) }
    }

    @Throws(IOException::class)
    fun resolveReleaseDetailsDestination(officialUrl: String): ReleaseDetailsDestination =
        resolveReleaseDetailsDestination(officialUrl, ::probeGitHubReleasePage)

    @Throws(IOException::class)
    internal fun resolveReleaseDetailsDestination(officialUrl: String, probeOfficial: (String) -> Unit): ReleaseDetailsDestination {
        val validatedOfficial = validateGitHubUrl(officialUrl, "release page")
        return try {
            probeOfficial(validatedOfficial)
            ReleaseDetailsDestination(validatedOfficial, usesMirror = false)
        } catch (_: IOException) {
            ReleaseDetailsDestination("$RELEASE_DETAILS_MIRROR_BASE${URL(validatedOfficial).file}", usesMirror = true)
        }
    }

    @Throws(IOException::class)
    internal fun <T> fetchWithFallback(endpoints: List<ReleaseEndpoint>, fetch: (ReleaseEndpoint) -> T): T {
        require(endpoints.isNotEmpty()) { "At least one release endpoint is required" }
        val failures = ArrayList<IOException>(endpoints.size)
        for (endpoint in endpoints) {
            try { return fetch(endpoint) } catch (error: IOException) { failures += IOException("${endpoint.name} update check failed", error) }
        }
        throw IOException("GitHub and all update-check mirrors are unavailable", failures.lastOrNull()).also { combined ->
            failures.dropLast(1).forEach(combined::addSuppressed)
        }
    }

    @Throws(IOException::class)
    private fun fetchPayload(endpoint: ReleaseEndpoint): String {
        var currentUrl = endpoint.url
        for (hop in 0..MAX_REDIRECTS) {
            validateApiFetchUrl(currentUrl)
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = endpoint.connectTimeoutMs; readTimeout = endpoint.readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                val status = conn.responseCode
                if (status in REDIRECT_CODES && hop < MAX_REDIRECTS) {
                    val loc = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("${endpoint.name} returned redirect $status without Location")
                    currentUrl = URI(currentUrl).resolve(loc).toString()
                    continue
                }
                if (status !in 200..299) throw IOException("${endpoint.name} returned HTTP $status")
                return conn.inputStream.bufferedReader(Charsets.UTF_8).use(::readLimited)
            } finally { conn.disconnect() }
        }
        throw IOException("${endpoint.name} exceeded redirect limit")
    }

    @Throws(IOException::class)
    private fun probeGitHubReleasePage(url: String) {
        var currentUrl = validateGitHubUrl(url, "release page")
        for (hop in 0..MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = RELEASE_DETAILS_CONNECT_TIMEOUT_MS; readTimeout = RELEASE_DETAILS_READ_TIMEOUT_MS
                instanceFollowRedirects = false; useCaches = false
                setRequestProperty("Accept", "text/html"); setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                val status = conn.responseCode
                if (status in REDIRECT_CODES && hop < MAX_REDIRECTS) {
                    val loc = conn.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: throw IOException("GitHub release page redirect $status without Location")
                    currentUrl = validateGitHubUrl(URI(currentUrl).resolve(loc).toString(), "release page redirect")
                    continue
                }
                if (status !in 200..299) throw IOException("GitHub release page returned HTTP $status")
                return
            } finally { conn.disconnect() }
        }
        throw IOException("GitHub release page exceeded redirect limit")
    }

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    @Throws(IOException::class)
    private fun validateApiFetchUrl(rawUrl: String) {
        if (hasUnsafePathTokens(rawUrl)) throw IOException("Unsafe update endpoint URL")
        val uri = runCatching { URI(rawUrl) }.getOrElse { throw IOException("Invalid update endpoint URL", it) }
        val host = uri.host?.lowercase(Locale.US)
        if (!uri.scheme.equals("https", true) || host == null || host !in ALLOWED_API_HOSTS ||
            uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443)
        ) throw IOException("Unexpected update endpoint host")
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    @Throws(IOException::class)
    internal fun parseLatestStableRelease(payload: String): ReleaseInfo {
        try {
            val json = JSONObject(payload)
            if (json.optBoolean("draft") || json.optBoolean("prerelease")) {
                throw IOException("GitHub returned a non-stable release from the latest endpoint")
            }
            val tagName = json.optNonNullString("tag_name").trim()
            if (tagName.isEmpty()) throw IOException("GitHub release has no tag_name")
            val version = ReleaseVersion.parse(tagName)
            if (version == null || !version.isStable) throw IOException("GitHub latest release has an unsupported tag: $tagName")
            return buildReleaseInfo(json, tagName, prerelease = false)
        } catch (error: IOException) { throw error }
        catch (error: Exception) { throw IOException("Invalid GitHub release response", error) }
    }

    @Throws(IOException::class)
    internal fun parsePreviewReleases(payload: String): ReleaseInfo {
        try {
            val array = JSONArray(payload)
            var best: ReleaseInfo? = null
            var bestVersion: ReleaseVersion? = null
            var inspected = 0
            for (i in 0 until array.length()) {
                if (inspected >= PREVIEW_MAX_RELEASES) break
                val json = array.optJSONObject(i) ?: continue
                inspected++
                if (json.optBoolean("draft")) continue
                val tagName = json.optNonNullString("tag_name").trim().ifEmpty { continue }
                val version = ReleaseVersion.parse(tagName) ?: continue
                val prerelease = json.optBoolean("prerelease")
                if (version.isStable == prerelease) continue
                val info = runCatching { buildReleaseInfo(json, tagName, prerelease) }.getOrNull() ?: continue
                if (bestVersion == null || version > bestVersion) { best = info; bestVersion = version }
            }
            return best ?: throw IOException("GitHub returned no valid releases for the preview channel")
        } catch (error: IOException) { throw error }
        catch (error: Exception) { throw IOException("Invalid GitHub releases response", error) }
    }

    @Throws(IOException::class)
    private fun buildReleaseInfo(json: JSONObject, tagName: String, prerelease: Boolean): ReleaseInfo {
        val htmlUrl = validateGitHubUrl(json.optNonNullString("html_url"), "release page")
        val assets = json.optJSONArray("assets")
        var apkUrl: String? = null
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optNonNullString("name")
                if (!name.lowercase(Locale.US).endsWith(".apk")) continue
                val candidate = runCatching { validateGitHubUrl(asset.optNonNullString("browser_download_url"), "APK asset") }.getOrNull() ?: continue
                apkUrl = candidate
                if (name.startsWith("SplashScreenAdvanced", ignoreCase = true)) break
            }
        }
        val notes = ReleaseNotesSourcePolicy.prepare(json.optNonNullString("body"))
        return ReleaseInfo(tagName, json.optNonNullString("name").trim().ifEmpty { tagName }, notes.markdown, htmlUrl, apkUrl, prerelease, notes.truncated)
    }

    @Throws(IOException::class)
    private fun readLimited(reader: Reader): String {
        val sb = StringBuilder()
        val buf = CharArray(8 * 1024)
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            if (sb.length + n > MAX_RESPONSE_LENGTH) throw IOException("GitHub release response is too large")
            sb.append(buf, 0, n)
        }
        return sb.toString()
    }

    fun compareVersions(remoteTag: String, localVersion: String): VersionRelation? {
        val remote = ReleaseVersion.parse(remoteTag) ?: return null
        val local = ReleaseVersion.parse(localVersion) ?: return null
        val cmp = remote.compareTo(local)
        return when { cmp > 0 -> VersionRelation.REMOTE_NEWER; cmp < 0 -> VersionRelation.LOCAL_NEWER; else -> VersionRelation.EQUAL }
    }

    fun isNewerVersion(remoteTag: String, localVersion: String): Boolean =
        compareVersions(remoteTag, localVersion) == VersionRelation.REMOTE_NEWER

    private fun hasUnsafePathTokens(rawUrl: String): Boolean {
        val lower = rawUrl.lowercase(Locale.US)
        return '\\' in rawUrl || "%2e" in lower || "%2f" in lower || "%5c" in lower || ".." in rawUrl
    }

    @Throws(IOException::class)
    internal fun validateGitHubUrl(rawUrl: String, label: String): String {
        if (hasUnsafePathTokens(rawUrl)) throw IOException("Unsafe GitHub $label URL")
        val uri = runCatching { URI(rawUrl) }.getOrElse { throw IOException("Invalid GitHub $label URL", it) }
        val url = runCatching { URL(rawUrl) }.getOrElse { throw IOException("Invalid GitHub $label URL", it) }
        val normalizedPath = uri.normalize().rawPath.orEmpty().lowercase(Locale.US)
        val prefix = RELEASE_PATH_PREFIX.lowercase(Locale.US)
        val inRepo = normalizedPath.startsWith(prefix) && url.path.lowercase(Locale.US).startsWith(prefix)
        if (url.protocol != "https" || !url.host.equals("github.com", true) ||
            url.userInfo != null || uri.rawUserInfo != null ||
            (url.port != -1 && url.port != 443) || !inRepo
        ) throw IOException("Unexpected GitHub $label URL")
        return rawUrl
    }
}
