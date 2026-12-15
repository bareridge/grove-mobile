package com.jjrpf.grovemobile.app

import org.json.JSONObject

// A worktree's dev servers and their preview (docs/bridge-protocol.md#previews, the bridge's
// `preview` extension). `preview.list` asks which TCP ports the worktree's processes listen on;
// `preview.open` turns one into a link on the bridge's preview listener, which proxies it (hot
// reload included) behind the same Tailscale login. The app decides nothing: the bridge says which
// ports there are and refuses in its own words. Plain Kotlin: tested on the JVM.

/** A port a process of the worktree listens on; [command] is its name and script (`node vite`), never its arguments. */
data class PreviewPort(val port: Int, val address: String, val pid: Int, val command: String)

/** An opened preview: where to browse it. */
data class PreviewLink(val port: Int, val path: String, val httpsPort: Int, val url: String?)

/** What the Servers page knows from the bridge. */
sealed class PreviewState {
    data object Asking : PreviewState()
    /** The worktree's ports; [opening] is the one being opened, [link] the last one opened. */
    data class Ports(val ports: List<PreviewPort>, val opening: Int? = null, val link: PreviewLink? = null, val note: String = "") : PreviewState()
    /** The bridge can't, or won't: its words. */
    data class Missing(val why: String) : PreviewState()
}

object Preview {
    fun list(id: String, grove: String, repo: String, folder: String): String = target("preview.list", id, grove, repo, folder).toString()

    fun open(id: String, grove: String, repo: String, folder: String, port: Int): String = target("preview.open", id, grove, repo, folder).put("port", port).toString()

    /** Forgets a link on the bridge (`preview.close`). */
    fun close(id: String, path: String): String = JSONObject().put("t", "preview.close").put("id", id).put("path", path).toString()

    private fun target(t: String, id: String, grove: String, repo: String, folder: String) =
        JSONObject().put("t", t).put("id", id).apply { if (grove.isNotEmpty()) put("grove", grove) }.put("repo", repo).put("folder", folder)

    /** What [text] says about the request [id], or null when it is about something else: `preview.ports`, `preview`, or the bridge's `error`. */
    fun answerOf(text: String, id: String): Answer? {
        if (id.isEmpty() || !text.contains(id)) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.opt("id")?.toString() != id) return null
        return when (m.optString("t")) {
            "preview.ports" -> Answer.Ports(m.optJSONArray("ports")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull(::port) }.orEmpty())
            "preview" -> {
                val path = m.optString("path")
                // A link with no path can't be browsed; `url` is optional (the client builds it from the bridge's address).
                if (path.isEmpty() || !path.startsWith("/") || m.optInt("port") <= 0) Answer.Failed("The bridge's preview answer wasn't usable.")
                else Answer.Opened(PreviewLink(m.optInt("port"), path, m.optInt("httpsPort", 8443), m.optString("url").takeIf { it.isNotEmpty() && !m.isNull("url") }))
            }
            "error" -> Answer.Failed(whyNot(m.optString("message")))
            else -> null
        }
    }

    sealed class Answer {
        data class Ports(val ports: List<PreviewPort>) : Answer()
        data class Opened(val link: PreviewLink) : Answer()
        data class Failed(val why: String) : Answer()
    }

    private fun port(o: JSONObject): PreviewPort? {
        val p = o.optInt("port")
        if (p !in 1..65535) return null
        return PreviewPort(p, o.optString("address"), o.optInt("pid"), o.optString("command"))
    }

    /** A bridge's refusal in words: without the extension it says "unknown message", which means previews are off or the bridge is old. */
    fun whyNot(message: String): String =
        if (message.startsWith("unknown message")) "Previews aren't on for this machine. Its bridge needs GM_PREVIEW=1 (and to be up to date)." else message.ifEmpty { "The bridge refused." }

    /** The address to browse: the bridge's own `url` when it sent one, else its host on the preview's https port. Null when [bridgeUrl] has no host. */
    /** The one port to open straight away: only when exactly one server listens and nothing is open or opening yet. */
    fun soleServer(state: PreviewState?): Int? {
        val s = state as? PreviewState.Ports ?: return null
        if (s.link != null || s.opening != null) return null
        return s.ports.singleOrNull()?.port
    }

    fun urlOf(link: PreviewLink, bridgeUrl: String): String? {
        link.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { return it }
        val host = hostOf(bridgeUrl) ?: return null
        return "https://" + (if (host.contains(':')) "[$host]" else host) + ":" + link.httpsPort + link.path
    }

    /** The host of a bridge's address (`https://box.example.ts.net:7341`), without its port; null when there is none. */
    fun hostOf(bridgeUrl: String): String? {
        val rest = bridgeUrl.trim().substringAfter("://").substringBefore('/')
        val host = if (rest.startsWith("[")) rest.substringAfter('[').substringBefore(']') else rest.substringBefore(':')
        return host.takeIf { it.isNotEmpty() }
    }

    /** One line for a port: what holds it, and who can reach it. */
    fun describe(p: PreviewPort): String = listOfNotNull(
        p.command.takeIf { it.isNotEmpty() },
        if (p.pid > 0) "pid ${p.pid}" else null,
    ).joinToString(" · ")

}
