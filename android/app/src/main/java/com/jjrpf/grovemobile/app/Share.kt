package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

// Share links (docs/bridge-protocol.md#share-links, the bridge's `share` extension): prompt links the
// app opens as a draft, and watch links the worktree sheet makes and revokes. The bridge decides what
// a link is worth (it signs prompt links and checks them again when asked); the app only asks, shows
// and relays the owner's answer. Plain Kotlin on org.json, so it is tested on the JVM.

/** A prompt link the phone was opened with: the whole [link] as it came (the bridge reads it back) and the bridge it names, when it does. */
data class PromptRef(val link: String, val bridge: String?)

/** A prompt the bridge signed and read back (`share.draft`). [folder] is empty for a prompt about a repo. Nothing in it is sent until the person sends it. */
data class PromptDraft(val grove: String, val repo: String, val folder: String, val text: String, val expires: Long)

/** A watch link as the bridge lists it (`WatchLink`). The token is never in it: only `share.link` carries it, once. */
data class WatchLinkInfo(val id: String, val grove: String, val repo: String, val folder: String, val by: String, val viewer: String, val created: Long, val expires: Long, val watching: Int)

/** A message a watch link's viewer wrote, waiting for the owner (`SharedMessage`). */
data class SharedMessage(val id: String, val link: String, val grove: String, val repo: String, val folder: String, val from: String, val text: String, val at: Long)

/** What `share.links` says now: whether watch links are on, every link, and the messages waiting. */
data class ShareLinks(val watch: Boolean, val links: List<WatchLinkInfo>, val messages: List<SharedMessage>) {
    /** The links of one worktree, and the messages waiting in them. [grove] "" matches any grove, as a one-grove bridge has it. */
    fun of(grove: String, repo: String, folder: String): ShareLinks {
        fun same(g: String, r: String, f: String) = r == repo && f == folder && (grove.isEmpty() || g.isEmpty() || g == grove)
        return ShareLinks(watch, links.filter { same(it.grove, it.repo, it.folder) }, messages.filter { same(it.grove, it.repo, it.folder) })
    }
}

/** What the bridge answered one request with. */
sealed class ShareReply {
    data class Draft(val draft: PromptDraft) : ShareReply()
    /** A new watch link: [url] carries its token, and is shown once. */
    data class Link(val link: WatchLinkInfo, val url: String) : ShareReply()
    data object Done : ShareReply()
    /** The bridge's own words, to show as they are. */
    data class Failed(val message: String) : ShareReply()
}

/** Where a draft goes: the worktree's agent chat, or why it can't (shown beside the draft, which can still be copied). */
sealed class DraftTarget {
    data class Chat(val pane: Pane) : DraftTarget()
    data class Nowhere(val why: String) : DraftTarget()
}

object Share {
    /** The extension a bridge lists in `bridge.extensions` when it has these messages. */
    const val EXTENSION = "share"

    /** How long a new watch link lasts, in minutes (the bridge allows 5 to 1,440 and defaults to 60). */
    val DURATIONS = listOf(15 to "15 min", 60 to "1 hour", 240 to "4 hours", 1440 to "24 hours")
    const val DEFAULT_MINUTES = 60

    private fun JSONObject.str(k: String) = if (isNull(k)) "" else optString(k, "")
    private fun JSONObject.long(k: String) = if (isNull(k)) 0L else optLong(k, 0L)

    // ---- the link the phone was opened with ----

    /**
     * What [input] says if it is a prompt link in either form: `grove-mobile://prompt?bridge=<https address>&...` or
     * `https://<bridge>/share/prompt?...`. The bridge it names is its address ([bridge] param, or the page's own host);
     * null when it names none. Anything else (any other scheme, host or path) is not a prompt link: null.
     */
    fun promptRef(input: String?): PromptRef? {
        val s = input?.trim().orEmpty()
        if (s.isEmpty() || s.length > MAX_LINK) return null
        val u = try { URI(s) } catch (e: Exception) { return null }
        val scheme = u.scheme?.lowercase() ?: return null
        if (u.rawQuery.isNullOrEmpty()) return null
        return when (scheme) {
            "grove-mobile" -> {
                if (!"prompt".equals(u.host ?: u.rawAuthority, ignoreCase = true) && u.path?.trim('/') != "prompt") return null
                PromptRef(s, query(u.rawQuery)["bridge"]?.let(BridgeAddress::parse))
            }
            "https" -> {
                if (u.path != "/share/prompt") return null
                PromptRef(s, BridgeAddress.parse("https://" + (u.rawAuthority ?: return null)))
            }
            else -> null
        }
    }

    private const val MAX_LINK = 3 * 4000 + 2000 // as the bridge reads a link

    private fun query(raw: String): Map<String, String> = raw.split('&').mapNotNull { pair ->
        val i = pair.indexOf('=')
        if (i <= 0) null else try { URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8") } catch (e: Exception) { null }
    }.toMap()

    /** The bridge in [bridges] a link names. With none named, the only bridge there is; with several, none (the app can't guess whose key signed it). */
    fun bridgeFor(bridges: List<Bridge>, ref: PromptRef): Bridge? {
        val named = ref.bridge
        if (named == null) return bridges.singleOrNull()
        return bridges.firstOrNull { same(BridgeAddress.parse(it.url), named) }
    }

    private fun same(a: String?, b: String?) = a != null && b != null && a.removeSuffix(":443") == b.removeSuffix(":443")

    /** Where [d] opens: the chat of the agent in its worktree on this bridge's board. */
    fun target(state: GroveState?, panes: List<Pane>, d: PromptDraft): DraftTarget {
        if (d.folder.isEmpty()) return DraftTarget.Nowhere("It is for the repo ${d.repo}, not for one worktree. Copy it, then start work there and paste it.")
        val row = state?.rows?.firstOrNull { (d.grove.isEmpty() || it.grove == d.grove) && it.repo == d.repo && it.folder == d.folder }
            ?: return DraftTarget.Nowhere("${d.repo}/${d.folder} isn't on this bridge's board. It may be removed, or on another bridge.")
        val mine = panesOf(row, panes)
        val chats = mine.filter { it.chat }
        return when {
            chats.isNotEmpty() -> DraftTarget.Chat(urgentPane(chats)!!)
            mine.isNotEmpty() -> DraftTarget.Nowhere("Its agent has no chat view here. Copy the draft and paste it into its terminal.")
            else -> DraftTarget.Nowhere("No agent is open in ${d.folder}. Open its workspace from its sheet, then paste the draft.")
        }
    }

    // ---- requests ----

    /** Asks the bridge to read a prompt link back (`share.prompt.open`). */
    fun promptOpen(link: String) = JSONObject().put("link", link)

    fun linkCreate(grove: String, repo: String, folder: String, minutes: Int, viewer: String): JSONObject =
        JSONObject().apply {
            if (grove.isNotEmpty()) put("grove", grove)
            put("repo", repo).put("folder", folder).put("minutes", minutes.coerceIn(5, 1440))
            if (viewer.isNotBlank()) put("viewer", viewer.trim())
        }

    fun linkRevoke(id: String) = JSONObject().put("link", id)

    fun decide(message: String, approve: Boolean) = JSONObject().put("message", message).put("decision", if (approve) "approve" else "deny")

    // ---- what the bridge says ----

    /** The reply to the request [id], or null when [text] answers something else. */
    fun answerOf(text: String, id: String): ShareReply? {
        if (!text.contains(id)) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.opt("id")?.toString() != id) return null
        return when (m.str("t")) {
            "share.draft" -> ShareReply.Draft(PromptDraft(m.str("grove"), m.str("repo"), m.str("folder"), m.str("text"), m.long("expires")))
            "share.link" -> m.optJSONObject("link")?.let { ShareReply.Link(watchLink(it), m.str("url")) }
            "ok" -> ShareReply.Done
            "error" -> ShareReply.Failed(m.str("message").let { if (it.startsWith("unknown message share.")) "This bridge has no share links: update it." else it.ifEmpty { "The bridge refused it." } })
            else -> null
        }
    }

    /** The links and waiting messages (`share.links`), or null for any other message. */
    fun linksOf(text: String): ShareLinks? {
        if (!text.contains("share.links")) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.str("t") != "share.links") return null
        return ShareLinks(
            !m.isNull("watch") && m.optBoolean("watch", false),
            objects(m.optJSONArray("links")).map(::watchLink),
            objects(m.optJSONArray("messages")).map { SharedMessage(it.str("id"), it.str("link"), it.str("grove"), it.str("repo"), it.str("folder"), it.str("from"), it.str("text"), it.long("at")) },
        )
    }

    /** The extensions a `bridge` message lists; a bridge from before extensions doesn't send them, and has `mobile`. Null for any other message. */
    fun extensionsOf(text: String): Set<String>? {
        if (!text.contains("\"bridge\"")) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.str("t") != "bridge") return null
        val list = m.optJSONObject("bridge")?.optJSONArray("extensions") ?: return setOf("mobile")
        return (0 until list.length()).map { list.optString(it) }.filter { it.isNotEmpty() }.toSet()
    }

    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    private fun watchLink(o: JSONObject) = WatchLinkInfo(o.str("id"), o.str("grove"), o.str("repo"), o.str("folder"), o.str("by"), o.str("viewer"), o.long("created"), o.long("expires"), o.optInt("watching", 0))

    /** How long a link has left, for its row: "42 min left", "3 h left", "expired". */
    fun left(expires: Long, now: Long): String {
        val min = (expires - now + 59_999) / 60_000
        return when {
            expires <= now -> "expired"
            min < 60 -> "$min min left"
            min < 24 * 60 -> "${min / 60} h ${if (min % 60 == 0L) "" else "${min % 60} min "}left"
            else -> "${min / (24 * 60)} d left"
        }
    }
}
