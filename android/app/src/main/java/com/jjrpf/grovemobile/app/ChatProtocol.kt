package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// The chat messages of docs/bridge-protocol.md ("Chat"), read the way the contract asks and kept
// apart from Protocol.kt so the other native features can change that file without meeting this.
// Plain Kotlin on org.json, tested on the JVM.

/** A command's output drawn as its own element: a title, optional meter and rows, or just text. */
data class ChatCard(val title: String, val sub: String = "", val pct: Int? = null, val rows: List<Pair<String, String>> = emptyList(), val text: String = "")

data class ChatItem(
    val id: String,
    val kind: String,
    val text: String = "",
    val tool: String = "",
    val summary: String = "",
    val detail: String = "",
    /** null: the tool call has no result yet. */
    val resultOk: Boolean? = null,
    val resultText: String = "",
    val queued: Boolean = false,
    val card: ChatCard? = null,
)

data class ChatTotals(val input: Long, val output: Long, val cacheRead: Long, val cacheCreate: Long, val responses: Long)

data class ChatMeta(val model: String, val context: Long, val totals: ChatTotals? = null)

sealed class ChatMsg {
    data class Items(val pane: String, val reset: Boolean, val guessed: Boolean, val items: List<ChatItem>, val removed: List<String>, val meta: ChatMeta?) : ChatMsg()
    data class Unavailable(val pane: String, val reason: String, val waiting: Boolean) : ChatMsg()
    data class Prompt(val pane: String, val prompt: ScreenPrompt?) : ChatMsg()
    /** The bridge refused something this chat sent. */
    data class Failed(val message: String) : ChatMsg()
    /** The slash commands to offer for a pane. */
    data class Commands(val pane: String, val commands: List<SlashCommand>) : ChatMsg()
}

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.num(k: String): Double = if (isNull(k)) 0.0 else optDouble(k, 0.0)
private fun JSONObject.obj(k: String): JSONObject? = if (isNull(k)) null else optJSONObject(k)
private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun fmtPct(d: Double) = d.toInt().coerceIn(0, 100)

internal fun parseCard(c: JSONObject): ChatCard = when (c.str("type")) {
    "context" -> ChatCard(
        title = "Context", sub = "${c.str("used")} of ${c.str("total")} tokens (${fmtPct(c.num("pct"))}%)${c.str("model").let { if (it.isEmpty()) "" else " · $it" }}", pct = fmtPct(c.num("pct")),
        rows = c.optJSONArray("categories").objects().map { it.str("name") to "${it.str("tokens")} · ${fmtPct(it.num("pct"))}%" },
    )
    "usage" -> {
        val rows = c.optJSONArray("limits").objects().map { it.str("label").replace(Regex("\\s*\\(all models\\)", RegexOption.IGNORE_CASE), "") to "${Math.round(it.num("pct"))}%" + (it.str("resets").let { r -> if (r.isEmpty()) "" else " · resets $r" }) }.toMutableList()
        val s = c.obj("session")
        val bits = mutableListOf<String>()
        if (s != null) {
            if (!s.isNull("costUsd")) bits += "$" + String.format(java.util.Locale.US, "%.2f", s.num("costUsd"))
            if (s.num("durationMs") > 0) bits += "${Math.round(s.num("durationMs") / 60000)} min"
            if (s.num("linesAdded") > 0 || s.num("linesRemoved") > 0) bits += "+${s.num("linesAdded").toInt()} −${s.num("linesRemoved").toInt()} lines"
        }
        ChatCard(title = "Plan usage", sub = listOfNotNull(c.str("plan").ifEmpty { null }, if (bits.isEmpty()) null else "This session: " + bits.joinToString(" · ")).joinToString(" · "), rows = rows)
    }
    "output" -> ChatCard(title = c.str("command").ifEmpty { "Command output" }, text = c.str("text"))
    else -> ChatCard(title = "", text = c.str("text")) // a card we don't know is shown as its text
}

private fun item(o: JSONObject): ChatItem {
    val r = o.obj("result")
    return ChatItem(
        id = o.str("id"), kind = o.str("kind"), text = o.str("text"), tool = o.str("tool"), summary = o.str("summary"), detail = o.str("detail"),
        resultOk = r?.let { !it.isNull("ok") && it.optBoolean("ok", false) }, resultText = r?.str("text") ?: "",
        queued = !o.isNull("queued") && o.optBoolean("queued", false), card = o.obj("card")?.let(::parseCard),
    )
}

/** One text frame from the bridge, or null when it isn't a chat message (or is one of a kind this version doesn't use). */
fun parseChatMessage(text: String): ChatMsg? {
    val m = try { JSONObject(text) } catch (e: Exception) { return null }
    return when (m.str("t")) {
        "chat" -> ChatMsg.Items(
            pane = m.str("pane"), reset = !m.isNull("reset") && m.optBoolean("reset", false), guessed = !m.isNull("guessed") && m.optBoolean("guessed", false),
            items = m.optJSONArray("items").objects().map(::item),
            removed = m.optJSONArray("removed")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList(),
            meta = m.obj("meta")?.let { mm -> ChatMeta(mm.str("model"), mm.num("context").toLong(), mm.obj("totals")?.takeIf { it.length() > 0 }?.let { t -> ChatTotals(t.num("input").toLong(), t.num("output").toLong(), t.num("cacheRead").toLong(), t.num("cacheCreate").toLong(), t.num("responses").toLong()) }) },
        )
        "chat.unavailable" -> ChatMsg.Unavailable(m.str("pane"), m.str("reason"), !m.isNull("waiting") && m.optBoolean("waiting", false))
        "prompt" -> ChatMsg.Prompt(
            m.str("pane"),
            m.obj("prompt")?.let { p -> ScreenPrompt(p.str("context"), p.optJSONArray("options").objects().map { PromptOption(it.optInt("index", 0), it.str("label")) }, p.optInt("selected", 0)) },
        )
        "commands" -> ChatMsg.Commands(m.str("pane"), m.optJSONArray("commands").objects().map { SlashCommand(it.str("name"), it.str("description"), it.str("kind")) }.filter { it.name.isNotEmpty() })
        "error" -> if (m.str("id").startsWith(ChatSend.ID_PREFIX)) ChatMsg.Failed(m.str("message")) else null
        else -> null
    }
}
