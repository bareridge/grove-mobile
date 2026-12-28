package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Parsed app version: `X.Y.Z` (stable), `X.Y.Z-edge.N` (edge), or `X.Y.Z-dev(.N)` (local dev). */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val edgeRun: Int? = null,
    val dev: Boolean = false,
) {
    companion object {
        private val STABLE_RE = Regex("""^(\d+)\.(\d+)\.(\d+)$""")
        private val EDGE_RE = Regex("""^(\d+)\.(\d+)\.(\d+)-edge\.(\d+)$""")
        private val DEV_RE = Regex("""^(\d+)\.(\d+)\.(\d+)-dev(?:\.(\d+))?$""")

        fun parse(raw: String): AppVersion? {
            val s = raw.trim().removePrefix("v").removePrefix("V")
            STABLE_RE.matchEntire(s)?.let { m ->
                return AppVersion(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            }
            EDGE_RE.matchEntire(s)?.let { m ->
                return AppVersion(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), edgeRun = m.groupValues[4].toInt())
            }
            DEV_RE.matchEntire(s)?.let { m ->
                val run = m.groupValues[4].takeIf { it.isNotEmpty() }?.toInt()
                return AppVersion(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), edgeRun = run, dev = true)
            }
            return null
        }
    }
}

/** True when [candidate] is a newer release on [channel] ("stable" or "edge") than [current]. */
fun isNewerVersion(candidate: String, current: String, channel: String): Boolean {
    val cand = AppVersion.parse(candidate) ?: return false
    if (cand.dev) return false
    if (channel == "edge" && cand.edgeRun == null) return false
    if (channel != "edge" && cand.edgeRun != null) return false
    val cur = AppVersion.parse(current)
    if (cur == null || cur.dev) return true
    if (cand.major != cur.major) return cand.major > cur.major
    if (cand.minor != cur.minor) return cand.minor > cur.minor
    if (cand.patch != cur.patch) return cand.patch > cur.patch
    return if (channel == "edge") (cand.edgeRun ?: 0) > (cur.edgeRun ?: 0) else false
}

/** One release candidate discovered from GitHub Releases or a connected bridge. */
data class ReleaseInfo(
    val tag: String,
    val version: String,
    val channel: String,
    val prerelease: Boolean,
    val publishedAt: String,
    val htmlUrl: String,
    val assetName: String,
    val assetUrl: String,
    val assetApiUrl: String,
    val size: Long,
    val sha256: String = "",
    val sha256AssetApiUrl: String = "",
    val sha256DownloadUrl: String = "",
    /** `"github"` or `"bridge"`. */
    val source: String = "github",
)

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data class UpToDate(val currentVersion: String, val checkedAtMs: Long) : UpdateState()
    data class Available(val release: ReleaseInfo, val dismissed: Boolean = false) : UpdateState()
    data class Downloading(val release: ReleaseInfo, val bytesRead: Long, val totalBytes: Long) : UpdateState()
    data class ReadyToInstall(val release: ReleaseInfo, val filePath: String) : UpdateState()
    data class Error(val message: String, val release: ReleaseInfo? = null, val userInitiated: Boolean = true) : UpdateState()
}

private val SHA256_HEX = Regex("""\b([0-9a-fA-F]{64})\b""")

/** Reads a `sha256sum` file (`<64 hex>  name.apk`) or bare 64-hex string, lowercased. */
fun parseSha256Text(text: String): String = SHA256_HEX.find(text.trim())?.groupValues?.get(1)?.lowercase() ?: ""

/** Computes the lowercase hex SHA-256 digest of [file]. */
fun computeSha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(16 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** True when [file]'s SHA-256 matches [expectedHex] (case-insensitive). */
fun verifySha256(file: File, expectedHex: String): Boolean {
    val want = parseSha256Text(expectedHex)
    if (want.isEmpty()) return false
    return computeSha256(file) == want
}

/** Human-readable byte size for download progress and release info. */
fun formatBytes(bytes: Long): String = when {
    bytes < 0 -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

/**
 * Picks the newest release matching [channel] from GitHub's `GET /repos/<owner>/<repo>/releases` JSON array:
 * - stable: non-draft, non-prerelease `vX.Y.Z` with a stable `.apk` asset
 * - edge: non-draft, prerelease `vX.Y.Z-edge.N` with an edge `.apk` asset
 */
fun parseGitHubReleases(json: String, channel: String): ReleaseInfo? {
    val arr = try { JSONArray(json) } catch (_: Exception) { return null }
    var best: Pair<AppVersion, ReleaseInfo>? = null
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        if (o.optBoolean("draft", false)) continue
        val pre = o.optBoolean("prerelease", false)
        if (channel == "stable" && pre) continue
        if (channel == "edge" && !pre) continue
        val tag = o.optString("tag_name", "").trim()
        if (!tag.startsWith("v")) continue
        val parsed = AppVersion.parse(tag) ?: continue
        if (parsed.dev) continue
        if (channel == "edge" && parsed.edgeRun == null) continue
        if (channel != "edge" && parsed.edgeRun != null) continue
        val assets = o.optJSONArray("assets") ?: continue
        val apkList = ArrayList<JSONObject>()
        for (j in 0 until assets.length()) {
            val a = assets.optJSONObject(j) ?: continue
            if (a.optString("name", "").endsWith(".apk")) apkList.add(a)
        }
        val apk = if (channel == "edge") {
            apkList.firstOrNull { it.optString("name").contains("-edge-") } ?: apkList.firstOrNull()
        } else {
            apkList.firstOrNull { !it.optString("name").contains("-edge-") } ?: apkList.firstOrNull()
        } ?: continue
        val apkName = apk.optString("name")
        var shaApiUrl = ""
        var shaDlUrl = ""
        for (j in 0 until assets.length()) {
            val a = assets.optJSONObject(j) ?: continue
            if (a.optString("name") == "$apkName.sha256") {
                shaApiUrl = a.optString("url", "")
                shaDlUrl = a.optString("browser_download_url", "")
                break
            }
        }
        val info = ReleaseInfo(
            tag = tag,
            version = tag.removePrefix("v"),
            channel = channel,
            prerelease = pre,
            publishedAt = o.optString("published_at", ""),
            htmlUrl = o.optString("html_url", ""),
            assetName = apkName,
            assetUrl = apk.optString("browser_download_url", ""),
            assetApiUrl = apk.optString("url", ""),
            size = apk.optLong("size", 0L).coerceAtLeast(0L),
            sha256 = "",
            sha256AssetApiUrl = shaApiUrl,
            sha256DownloadUrl = shaDlUrl,
            source = "github",
        )
        val prev = best?.first
        if (prev == null || compareVersions(parsed, prev) > 0) best = parsed to info
    }
    return best?.second
}

private fun compareVersions(a: AppVersion, b: AppVersion): Int {
    if (a.major != b.major) return a.major.compareTo(b.major)
    if (a.minor != b.minor) return a.minor.compareTo(b.minor)
    if (a.patch != b.patch) return a.patch.compareTo(b.patch)
    return (a.edgeRun ?: 0).compareTo(b.edgeRun ?: 0)
}

/** Reads the JSON returned by a bridge's `GET /app-release`. */
fun parseBridgeRelease(json: String, bridgeBaseUrl: String): ReleaseInfo? {
    val o = try { JSONObject(json) } catch (_: Exception) { return null }
    val tag = o.optString("tag", "").trim()
    val version = o.optString("version", "").trim().ifEmpty { tag.removePrefix("v") }
    val assetName = o.optString("assetName", "").trim()
    val apkPath = o.optString("apkPath", "").trim()
    if (tag.isEmpty() || version.isEmpty() || assetName.isEmpty() || apkPath.isEmpty()) return null
    val base = bridgeBaseUrl.trimEnd('/')
    val fullUrl = if (apkPath.startsWith("http://") || apkPath.startsWith("https://")) apkPath else "$base$apkPath"
    return ReleaseInfo(
        tag = tag,
        version = version,
        channel = o.optString("channel", "stable"),
        prerelease = o.optBoolean("prerelease", false),
        publishedAt = o.optString("publishedAt", ""),
        htmlUrl = o.optString("htmlUrl", ""),
        assetName = assetName,
        assetUrl = fullUrl,
        assetApiUrl = "",
        size = o.optLong("size", 0L).coerceAtLeast(0L),
        sha256 = parseSha256Text(o.optString("sha256", "")),
        source = "bridge",
    )
}

data class HttpTextResult(val status: Int, val body: String, val error: String = "")
data class HttpDownloadResult(val ok: Boolean, val status: Int, val bytesWritten: Long = 0L, val error: String = "")

/** Minimal HTTP transport for [AppUpdateController], swapped for a fake in JVM tests. */
interface UpdateTransport {
    fun getText(url: String, headers: Map<String, String> = emptyMap()): HttpTextResult
    fun downloadFile(url: String, headers: Map<String, String>, target: File, onProgress: (Long, Long) -> Unit): HttpDownloadResult
}

/** OkHttp-backed [UpdateTransport]. Handles GitHub API's authenticated 302 redirect to S3 without leaking Authorization. */
class OkHttpUpdateTransport(baseClient: OkHttpClient) : UpdateTransport {
    private val client = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** Resolves GitHub's authenticated asset API 302 redirect without forwarding Authorization to S3. */
    private fun resolveRequest(url: String, headers: Map<String, String>): Pair<String, Map<String, String>>? {
        val hasAuth = headers.keys.any { it.equals("Authorization", ignoreCase = true) }
        val isAsset = url.startsWith("https://api.github.com/") && url.contains("/releases/assets/")
        if (!hasAuth || !isAsset) return url to headers
        val preReq = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        return noRedirectClient.newCall(preReq).execute().use { resp ->
            when {
                resp.code in 300..399 -> {
                    val loc = resp.header("Location") ?: return null
                    loc to headers.filterKeys { !it.equals("Authorization", ignoreCase = true) && !it.equals("Accept", ignoreCase = true) }
                }
                resp.isSuccessful -> url to headers
                else -> null
            }
        }
    }

    override fun getText(url: String, headers: Map<String, String>): HttpTextResult {
        return try {
            val (finalUrl, finalHeaders) = resolveRequest(url, headers) ?: return HttpTextResult(400, "", "Redirect failed")
            val req = Request.Builder().url(finalUrl).apply {
                finalHeaders.forEach { (k, v) -> header(k, v) }
            }.build()
            client.newCall(req).execute().use { resp ->
                HttpTextResult(resp.code, resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            HttpTextResult(0, "", e.message ?: e.javaClass.simpleName)
        }
    }

    override fun downloadFile(url: String, headers: Map<String, String>, target: File, onProgress: (Long, Long) -> Unit): HttpDownloadResult {
        return try {
            val (finalUrl, finalHeaders) = resolveRequest(url, headers) ?: return HttpDownloadResult(false, 400, error = "Download redirect failed")

            val req = Request.Builder().url(finalUrl).apply {
                finalHeaders.forEach { (k, v) -> header(k, v) }
            }.build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return HttpDownloadResult(false, resp.code, error = "Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: return HttpDownloadResult(false, resp.code, error = "Empty response body")
                val total = body.contentLength()
                target.parentFile?.mkdirs()
                var written = 0L
                val buf = ByteArray(16 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(target).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            written += n
                            onProgress(written, total)
                        }
                    }
                }
                HttpDownloadResult(true, resp.code, bytesWritten = written)
            }
        } catch (e: Exception) {
            HttpDownloadResult(false, 0, error = e.message ?: e.javaClass.simpleName)
        }
    }
}

/**
 * Checks for Android app updates from GitHub Releases and falls back to a connected
 * bridge's `/app-release` proxy when GitHub is unreachable or returns 401/403/404.
 * Downloads and verifies the APK before handing it to [AppInstaller].
 */
class AppUpdateController(
    val currentVersion: String,
    val channel: String,
    val repo: String,
    private val updatesDir: File,
    private val scope: CoroutineScope,
    private val transport: UpdateTransport,
    private val bridgeUrlsProvider: () -> List<String>,
    private val lastCheckRead: () -> Long = { 0L },
    private val lastCheckWrite: (Long) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
    private val io: CoroutineContext = Dispatchers.IO,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
) {
    private val stateFlow = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = stateFlow

    private var activeJob: Job? = null

    /** Periodic background check; no-ops if checked recently or if an update is already in flight. */
    fun checkIfDue() {
        val cur = stateFlow.value
        if (cur is UpdateState.Checking || cur is UpdateState.Downloading || cur is UpdateState.ReadyToInstall) return
        if (cur is UpdateState.Available) return
        val last = lastCheckRead()
        if (last > 0L && now() - last < checkIntervalMs) return
        launchCheck(userInitiated = false)
    }

    /** On-demand check from Settings → Updates. */
    fun checkNow() {
        val cur = stateFlow.value
        if (cur is UpdateState.Checking || cur is UpdateState.Downloading) return
        launchCheck(userInitiated = true)
    }

    /** Hides the in-app banner for the current session without clearing the available update in Settings. */
    fun dismissBanner() {
        val cur = stateFlow.value
        if (cur is UpdateState.Available) stateFlow.value = cur.copy(dismissed = true)
    }

    /** Best direct APK download URL for a browser/menu link. */
    fun directDownloadUrl(): String {
        val known = when (val s = stateFlow.value) {
            is UpdateState.Available -> s.release
            is UpdateState.Downloading -> s.release
            is UpdateState.ReadyToInstall -> s.release
            is UpdateState.Error -> s.release
            else -> null
        }
        val bridge = bridgeUrlsProvider().firstOrNull()?.trimEnd('/')
        if (known != null && known.assetUrl.isNotEmpty()) return known.assetUrl
        if (bridge != null) return "$bridge/app-release/apk?channel=$channel"
        return "https://github.com/$repo/releases"
    }

    private fun launchCheck(userInitiated: Boolean) {
        activeJob?.cancel()
        if (userInitiated) stateFlow.value = UpdateState.Checking
        activeJob = scope.launch {
            val result = withContext(io) { fetchLatest(refresh = userInitiated) }
            val checkedAt = now()
            when (result) {
                is FetchResult.Found -> {
                    lastCheckWrite(checkedAt)
                    if (isNewerVersion(result.release.version, currentVersion, channel)) {
                        stateFlow.value = UpdateState.Available(result.release, dismissed = false)
                    } else if (userInitiated) {
                        stateFlow.value = UpdateState.UpToDate(currentVersion, checkedAt)
                    }
                }
                is FetchResult.None -> {
                    lastCheckWrite(checkedAt)
                    if (userInitiated) stateFlow.value = UpdateState.UpToDate(currentVersion, checkedAt)
                }
                is FetchResult.Failed -> {
                    if (userInitiated) stateFlow.value = UpdateState.Error(result.reason, userInitiated = true)
                }
            }
        }
    }

    /** Downloads [release] into [updatesDir], verifies size and SHA-256 (when published), and marks it ready to install. */
    fun download(release: ReleaseInfo) {
        if (Shots.refuse()) return
        if (stateFlow.value is UpdateState.Downloading) return
        activeJob?.cancel()
        stateFlow.value = UpdateState.Downloading(release, 0L, release.size)
        activeJob = scope.launch {
            val outcome = withContext(io) { performDownload(release) }
            stateFlow.value = outcome
        }
    }

    private sealed class FetchResult {
        data class Found(val release: ReleaseInfo) : FetchResult()
        data object None : FetchResult()
        data class Failed(val reason: String) : FetchResult()
    }

    private fun githubHeaders(accept: String): Map<String, String> = mapOf(
        "Accept" to accept,
        "User-Agent" to "grove-mobile-android/$currentVersion",
    )

    private fun fetchLatest(refresh: Boolean): FetchResult {
        val ghUrl = "https://api.github.com/repos/$repo/releases?per_page=30"
        val ghResp = transport.getText(ghUrl, githubHeaders("application/vnd.github+json"))
        if (ghResp.status in 200..299) {
            val picked = parseGitHubReleases(ghResp.body, channel) ?: return FetchResult.None
            return FetchResult.Found(picked)
        }

        // Fall back to a connected bridge (which uses its own authenticated `gh` CLI).
        val bridges = bridgeUrlsProvider()
        var bridgeError = ""
        for (base in bridges) {
            val url = "${base.trimEnd('/')}/app-release?channel=$channel" + if (refresh) "&refresh=1" else ""
            val bResp = transport.getText(url)
            if (bResp.status in 200..299) {
                val picked = parseBridgeRelease(bResp.body, base)
                if (picked != null) return FetchResult.Found(picked)
            } else if (bResp.status == 404) {
                // Bridge responded cleanly that no release exists for this channel.
                return FetchResult.None
            } else {
                bridgeError = bResp.error.ifEmpty { "bridge HTTP ${bResp.status}" }
            }
        }

        val reason = when {
            ghResp.status in setOf(401, 403, 404) && bridges.isEmpty() ->
                "GitHub Releases returned ${ghResp.status}. Connect a bridge or try again later."
            ghResp.status in setOf(401, 403, 404) ->
                "GitHub Releases returned ${ghResp.status} and no bridge answered ($bridgeError)."
            ghResp.error.isNotEmpty() -> "Could not check for updates: ${ghResp.error}"
            else -> "Could not check for updates (HTTP ${ghResp.status})."
        }
        return FetchResult.Failed(reason)
    }

    private fun performDownload(release: ReleaseInfo): UpdateState {
        val safeName = release.assetName.replace(Regex("""[^A-Za-z0-9._-]"""), "_").ifEmpty { "grove-mobile-update.apk" }
        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)
        if (partFile.exists()) partFile.delete()

        val dlUrl = release.assetUrl
        if (dlUrl.isEmpty()) return UpdateState.Error("Release has no downloadable APK URL.", release)
        val headers = if (release.source == "github") githubHeaders("*/*") else emptyMap()

        val dl = transport.downloadFile(dlUrl, headers, partFile) { read, total ->
            val knownTotal = if (total > 0L) total else release.size
            stateFlow.value = UpdateState.Downloading(release, read, knownTotal)
        }
        if (!dl.ok || !partFile.isFile || partFile.length() == 0L) {
            partFile.delete()
            return UpdateState.Error(dl.error.ifEmpty { "Download failed." }, release)
        }
        if (release.size > 0L && partFile.length() != release.size) {
            partFile.delete()
            return UpdateState.Error("Download incomplete (${formatBytes(partFile.length())} of ${formatBytes(release.size)}).", release)
        }

        // Verify SHA-256 when published (either already included by bridge, or fetched from the .sha256 asset).
        val expectedSha = release.sha256.ifEmpty { fetchSha256(release) }
        if (expectedSha.isNotEmpty() && !verifySha256(partFile, expectedSha)) {
            partFile.delete()
            return UpdateState.Error("Downloaded APK failed SHA-256 verification.", release)
        }

        // Clean up older cached APKs before moving the new one into place.
        updatesDir.listFiles()?.forEach { f ->
            if (f.name != partFile.name && (f.name.endsWith(".apk") || f.name.endsWith(".part"))) f.delete()
        }
        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.delete()
            return UpdateState.Error("Could not save downloaded APK.", release)
        }
        return UpdateState.ReadyToInstall(release.copy(sha256 = expectedSha), finalFile.absolutePath)
    }

    private fun fetchSha256(release: ReleaseInfo): String {
        if (release.source != "github") return ""
        val url = release.sha256DownloadUrl
        if (url.isEmpty()) return ""
        val resp = transport.getText(url, githubHeaders("text/plain"))
        return if (resp.status in 200..299) parseSha256Text(resp.body) else ""
    }

    companion object {
        const val DEFAULT_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    }
}
