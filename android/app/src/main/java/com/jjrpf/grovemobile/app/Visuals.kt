package com.jjrpf.grovemobile.app

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

// The visuals an agent makes (a chart as HTML, a screenshot) shown inline in the chat (GH-74).
// Plain Kotlin, tested on the JVM: what counts as a visual, how a file is asked of the bridge
// (the `GET /file` shape agreed in bareridge/grove#6), and the page an HTML visual is shown in.
// VisualsUi draws them.

enum class VisualKind { Image, Html }

/**
 * Something in a chat item worth drawing. Exactly one of [path] (a file on the bridge's machine, fetched
 * with [FileSource]) and [inline] (the HTML itself, or a `data:` image) is set.
 */
data class VisualRef(val kind: VisualKind, val path: String = "", val inline: String = "") {
    val key: String get() = if (path.isNotEmpty()) "f:$path" else "i:${inline.hashCode()}:${inline.length}"
    /** A short name for a header and a shared file. */
    val label: String get() = if (path.isNotEmpty()) path.substringAfterLast('/').substringAfterLast('\\') else if (kind == VisualKind.Html) "HTML" else "Image"
}

/** What loading one visual came to. */
sealed class Visual {
    class Image(val bytes: ByteArray, val mime: String) : Visual()
    data class Html(val html: String) : Visual()
    data class Failed(val message: String) : Visual()
}

/** The bridge's answer to `GET /file`. */
sealed class FileAnswer {
    class Ok(val bytes: ByteArray, val mime: String) : FileAnswer()
    /** [code] is the bridge's (`outside_roots`, `too_large`, ...), or `unsupported` for a bridge without the endpoint. */
    data class Refused(val code: String, val message: String) : FileAnswer()
}

/** Where files of the agent's machine come from; the bridge in the app, a fake in tests. */
fun interface FileSource {
    suspend fun fetch(pane: String, path: String): FileAnswer
}

object Visuals {
    /** The `bridge.extensions` entry a bridge lists when it serves `GET /file`: the `mobile` extension (docs/bridge-protocol.md). */
    const val EXTENSION = "mobile"

    /**
     * Whether a bridge serves `GET /file`, from its `bridge.extensions`: the endpoint is the `mobile` extension's.
     * Null (the bridge hasn't said: not connected yet, or a saved chat read offline) is no, so a path stays text
     * rather than a card that can't load. `files` is read too, a name this app once looked for.
     */
    fun servesFiles(extensions: Collection<String>?): Boolean = extensions != null && (EXTENSION in extensions || "files" in extensions)
    const val MAX_FILE = 10L * 1024 * 1024
    const val MAX_INLINE_HTML = 2 * 1024 * 1024
    const val MAX_PER_ITEM = 4

    private val imageExt = setOf("png", "jpg", "jpeg", "gif", "webp")
    private val htmlExt = setOf("html", "htm")
    val imageMimes = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
    private val dataImage = Regex("""^data:(image/(?:png|jpeg|gif|webp));base64,([A-Za-z0-9+/=\s]+)$""")
    // A data picture written as plain text (on a line of its own, say), not only as ![](data:...).
    private val bareDataImage = Regex("""(?<![\w(=/:.])data:image/(?:png|jpeg|gif|webp);base64,[A-Za-z0-9+/]+={0,2}""")
    // A path with at least one folder, ending in a picture or page: /tmp/x.png, ./out/chart.html, out\chart.html.
    private val pathRe = Regex("""(?<![\w./\\:@-])((?:[A-Za-z]:)?(?:(?:~?[/\\]|\.{1,2}[/\\])(?:[\w.\-]+[/\\])*|(?:[\w.\-]+[/\\])+)[\w.\-]+\.(?:png|jpe?g|gif|webp|html?))(?![\w])""", RegexOption.IGNORE_CASE)

    fun kindOfPath(path: String): VisualKind? = when (path.substringAfterLast('.', "").lowercase()) {
        in imageExt -> VisualKind.Image
        in htmlExt -> VisualKind.Html
        else -> null
    }

    /**
     * The visuals of one chat item, at most [MAX_PER_ITEM], in order, each once. HTML in a fenced block and
     * `data:` pictures never need the bridge. A file path (in an assistant's text, or what a tool wrote) is a
     * visual only with [canFetch], since a bridge that can't serve it would leave a broken box where the path read fine.
     * Web addresses are never fetched.
     */
    fun refs(item: ChatItem, canFetch: Boolean): List<VisualRef> {
        val out = LinkedHashMap<String, VisualRef>()
        fun add(r: VisualRef) { if (out.size < MAX_PER_ITEM) out.putIfAbsent(r.key, r) }
        fun path(p: String) {
            val clean = p.trim().removePrefix("file://")
            val kind = kindOfPath(clean) ?: return
            if (canFetch && !clean.startsWith("http", ignoreCase = true)) add(VisualRef(kind, path = clean))
        }
        when (item.kind) {
            "assistant" -> {
                val blocks = ChatMarkdown.blocks(item.text)
                for (b in blocks) when (b) {
                    is Block.Code -> if (b.lang.equals("html", true) && looksLikeHtml(b.text)) add(VisualRef(VisualKind.Html, inline = b.text))
                    is Block.Para -> for (s in b.spans) {
                        if (s.image && s.link != null) {
                            if (dataImage.matches(s.link)) add(VisualRef(VisualKind.Image, inline = s.link)) else if (!s.link.contains("://") || s.link.startsWith("file://")) path(s.link)
                        } else if (!s.image && s.link == null) {
                            bareDataImage.findAll(s.text).forEach { add(VisualRef(VisualKind.Image, inline = it.value)) }
                            pathRe.findAll(s.text).forEach { path(it.groupValues[1]) }
                        }
                    }
                    else -> {}
                }
            }
            "tool" -> {
                // A Write of a chart, or "saved to out/plot.png" in a command's output.
                if (item.tool in setOf("Write", "Bash", "NotebookEdit", "Edit")) {
                    (item.summary + "\n" + item.resultText).let { t -> pathRe.findAll(t).forEach { path(it.groupValues[1]) } }
                }
            }
        }
        return out.values.toList()
    }

    /** HTML a person would call a page or a chart, not a snippet of tags in a sentence. */
    fun looksLikeHtml(text: String): Boolean {
        if (text.length > MAX_INLINE_HTML) return false
        val t = text.trimStart()
        return t.startsWith("<!doctype html", true) || Regex("""<(html|body|svg|canvas|div|table|script|style)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)
    }

    /** The bytes and type of an inline `data:` picture, or null when it isn't one of the four types. */
    fun decodeDataImage(uri: String): Pair<ByteArray, String>? {
        val m = dataImage.matchEntire(uri.trim()) ?: return null
        return try {
            val bytes = java.util.Base64.getMimeDecoder().decode(m.groupValues[2])
            if (bytes.isEmpty() || bytes.size > MAX_FILE) null else bytes to m.groupValues[1]
        } catch (e: IllegalArgumentException) { null }
    }

    /**
     * The page an HTML visual is shown in. It is wrapped, never trusted: a policy that allows no network and
     * no navigation comes first in the document (a page's own policy can only narrow it), and light or dark is
     * the page's default colors, which anything the page sets itself overrides.
     */
    fun sandboxHtml(html: String, dark: Boolean): String {
        val bg = if (dark) "#14161a" else "#ffffff"
        val fg = if (dark) "#e8eaed" else "#1b1d21"
        return "<!doctype html><html><head><meta charset=\"utf-8\">" +
            "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data: blob:; media-src data:; font-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<meta name=\"color-scheme\" content=\"${if (dark) "dark" else "light"}\">" +
            "<style>:where(html){color-scheme:${if (dark) "dark" else "light"}}:where(body){margin:8px;background:$bg;color:$fg;font-family:system-ui,sans-serif}</style>" +
            "</head><body>" + html + "</body></html>"
    }

    /**
     * The size a picture card draws a picture at, in the same unit as [availWidth] and [maxHeight]: the card's full
     * width, scaled up or down with the aspect ratio kept, and shrunk to fit when that would pass [maxHeight].
     * A picture with no size gives the card's width and 0 height (nothing to draw).
     */
    fun pictureSize(width: Int, height: Int, availWidth: Float, maxHeight: Float): Pair<Float, Float> {
        if (width <= 0 || height <= 0 || availWidth <= 0f || maxHeight <= 0f) return availWidth.coerceAtLeast(0f) to 0f
        val scale = minOf(availWidth / width, maxHeight / height)
        return width * scale to height * scale
    }

    /** The name a visual is shared under: its own file name, else one from its kind. */
    fun shareName(ref: VisualRef, mime: String): String {
        val base = ref.label.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "visual" }
        if (kindOfPath(base) != null) return base
        val ext = when (mime) { "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/gif" -> "gif"; "image/webp" -> "webp"; else -> "html" }
        return "$base.$ext"
    }

    /** `GET /file?pane=...&path=...` on the bridge at [base]. */
    fun fileUrl(base: String, pane: String, path: String): String =
        base.trimEnd('/') + "/file?pane=" + enc(pane) + "&path=" + enc(path)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** What `GET /file` answered, in words for a person where it refused. */
    fun readFileAnswer(status: Int, contentType: String, body: ByteArray): FileAnswer {
        if (status == 200) {
            val mime = contentType.substringBefore(';').trim().lowercase()
            return when {
                body.size > MAX_FILE -> FileAnswer.Refused("too_large", "That file is too large to show (10 MB max).")
                mime in imageMimes || mime == "text/html" -> FileAnswer.Ok(body, mime)
                else -> FileAnswer.Refused("wrong_type", "That kind of file can't be shown here.")
            }
        }
        val j = try { JSONObject(String(body, Charsets.UTF_8)) } catch (e: Exception) { JSONObject() }
        val code = j.optString("code").ifEmpty { if (status == 404 && j.length() == 0) "unsupported" else "failed" }
        val message = j.optString("error").ifEmpty { if (code == "unsupported") "This bridge can't serve files yet." else "Couldn't load the file ($status)." }
        return FileAnswer.Refused(code, message)
    }
}

/** [FileSource] over the bridge's HTTP, with the same login the phone's other requests carry. */
class HttpFileSource(private val baseUrl: String, private val http: OkHttpClient) : FileSource {
    override suspend fun fetch(pane: String, path: String): FileAnswer = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(Visuals.fileUrl(baseUrl, pane, path)).build()).execute().use { r ->
                // Stop reading past the cap: a bridge that ignores it must not fill the phone's memory.
                val body = r.body?.source()?.let { s -> s.request(Visuals.MAX_FILE + 1); s.buffer.readByteArray(minOf(s.buffer.size, Visuals.MAX_FILE + 1)) } ?: ByteArray(0)
                Visuals.readFileAnswer(r.code, r.header("Content-Type").orEmpty(), body)
            }
        } catch (e: Exception) {
            FileAnswer.Refused("failed", "Couldn't reach the bridge: ${e.message ?: "failed"}")
        }
    }
}

/**
 * Loads visuals through a [FileSource] and keeps the last few, so scrolling a chat doesn't fetch again.
 * Failures aren't kept: asking again after a refusal is a tap, and the agent may have written the file since.
 */
class VisualLoader(private val source: FileSource, private val keep: Int = 16) {
    private val cache = LinkedHashMap<String, Visual>()
    private val lock = Mutex()

    suspend fun load(pane: String, ref: VisualRef): Visual {
        lock.withLock { cache[ref.key + "@" + pane]?.let { cache.remove(ref.key + "@" + pane); cache[ref.key + "@" + pane] = it; return it } }
        val v = fetch(pane, ref)
        if (v !is Visual.Failed) lock.withLock { cache[ref.key + "@" + pane] = v; while (cache.size > keep) cache.remove(cache.keys.first()) }
        return v
    }

    private suspend fun fetch(pane: String, ref: VisualRef): Visual {
        if (ref.path.isEmpty()) {
            return when (ref.kind) {
                VisualKind.Html -> Visual.Html(ref.inline)
                VisualKind.Image -> Visuals.decodeDataImage(ref.inline)?.let { Visual.Image(it.first, it.second) } ?: Visual.Failed("That picture can't be shown.")
            }
        }
        return when (val a = source.fetch(pane, ref.path)) {
            is FileAnswer.Refused -> Visual.Failed(a.message)
            is FileAnswer.Ok -> when {
                a.mime == "text/html" -> if (a.bytes.size > Visuals.MAX_INLINE_HTML) Visual.Failed("That page is too large to show here.") else Visual.Html(String(a.bytes, Charsets.UTF_8))
                a.mime in Visuals.imageMimes -> Visual.Image(a.bytes, a.mime)
                else -> Visual.Failed("That kind of file can't be shown here.")
            }
        }
    }
}
