package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

// The pane half of docs/bridge-protocol.md: the live view (watch, frame, closed), keys and text
// (send, keys), and a blocked agent's dialog (chat's prompt, choose). Kept apart from Protocol.kt
// so the parallel steps of the native app don't meet in one file.

data class PromptOption(val index: Int, val label: String)

/** The dialog on a blocked pane's screen. [options] is empty when the bridge couldn't read the choices. */
data class ScreenPrompt(val context: String, val options: List<PromptOption>, val selected: Int)

sealed class PaneMsg {
    data class Frame(val pane: String, val full: Boolean, val width: Int, val height: Int, val bytes: ByteArray) : PaneMsg()
    data class Closed(val pane: String, val reason: String) : PaneMsg()
    data class Prompt(val pane: String, val prompt: ScreenPrompt?) : PaneMsg()
    /** The answer to a request of ours: `ok`, or `error` with its words. */
    data class Reply(val id: String?, val ok: Boolean, val message: String) : PaneMsg()
}

private fun JSONObject.text(k: String): String = if (isNull(k)) "" else optString(k, "")

private fun options(a: JSONArray?): List<PromptOption> =
    if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { PromptOption(if (it.isNull("index")) 0 else it.optInt("index", 0), it.text("label")) }

/** One text frame from the bridge, or null when it isn't about a pane (or isn't one we understand). */
fun parsePaneMessage(text: String): PaneMsg? {
    val m = try { JSONObject(text) } catch (e: Exception) { return null }
    return when (m.text("t")) {
        "frame" -> {
            val bytes = try { Base64.getDecoder().decode(m.text("bytes")) } catch (e: IllegalArgumentException) { return null }
            PaneMsg.Frame(m.text("pane"), !m.isNull("full") && m.optBoolean("full", false), m.optInt("width", 0), m.optInt("height", 0), bytes)
        }
        "closed" -> PaneMsg.Closed(m.text("pane"), m.text("reason"))
        "prompt" -> {
            val p = if (m.isNull("prompt")) null else m.optJSONObject("prompt")
            PaneMsg.Prompt(m.text("pane"), p?.let { ScreenPrompt(it.text("context"), options(it.optJSONArray("options")), if (it.isNull("selected")) 0 else it.optInt("selected", 0)) })
        }
        "ok" -> PaneMsg.Reply(if (m.isNull("id")) null else m.opt("id")?.toString(), true, "")
        "error" -> PaneMsg.Reply(if (m.isNull("id")) null else m.opt("id")?.toString(), false, m.text("message").ifEmpty { "The bridge refused that." })
        else -> null
    }
}

/** The requests a pane screen sends. Each is one JSON text frame. */
object PaneRequests {
    /** How wide and tall to ask the bridge to render, inside what it accepts (2 to 400, 2 to 200). */
    fun watch(pane: String, cols: Int, rows: Int): String =
        JSONObject().put("t", "watch").put("pane", pane).put("cols", cols.coerceIn(2, 400)).put("rows", rows.coerceIn(2, 200)).toString()

    fun unwatch(): String = """{"t":"unwatch"}"""
    fun chat(pane: String): String = JSONObject().put("t", "chat").put("pane", pane).toString()
    fun unchat(): String = """{"t":"unchat"}"""

    fun send(id: String, pane: String, text: String, submit: Boolean = true): String =
        JSONObject().put("t", "send").put("id", id).put("pane", pane).put("text", text).put("submit", submit).toString()

    fun keys(id: String, pane: String, keys: List<String>): String =
        JSONObject().put("t", "keys").put("id", id).put("pane", pane).put("keys", JSONArray(keys)).toString()

    /** The bridge reads the screen again and presses what reaches this option; [label] guards against a dialog that changed. */
    fun choose(id: String, pane: String, option: PromptOption): String =
        JSONObject().put("t", "choose").put("id", id).put("pane", pane).put("index", option.index).put("label", option.label).toString()
}

/** The panes of one place on the board: a herdr workspace, in one grove. */
data class PaneGroup(val key: String, val workspace: String, val grove: String, val panes: List<Pane>)

/**
 * Every pane, grouped by workspace in the order the bridge sent them (agents first, blocked first),
 * a group at the place of its first pane. A pane id is already unique per herdr, so is its workspace id.
 */
fun groupPanes(panes: List<Pane>): List<PaneGroup> {
    val order = LinkedHashMap<String, MutableList<Pane>>()
    for (p in panes) order.getOrPut(p.workspaceId) { mutableListOf() }.add(p)
    return order.map { (key, list) -> PaneGroup(key, list.first().workspace.ifEmpty { key }, list.first().grove, list) }
}

/** The words for a pane's state, and for a pane with no agent. */
fun paneWords(p: Pane): String = if (p.agent.isEmpty()) "terminal" else "${p.agent} · ${p.status}"

/** Why a pane screen can't draw, in words, or null when it can. */
fun paneNotice(closedReason: String?, online: Boolean): String? = when {
    closedReason != null -> when (closedReason) {
        "no such pane" -> "This pane is gone."
        "closed" -> "This pane closed."
        else -> "The view ended: $closedReason"
    }
    !online -> "Reconnecting to the bridge…"
    else -> null
}
