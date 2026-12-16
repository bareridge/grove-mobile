package com.jjrpf.grovemobile.app

/** What a chat screen draws. Immutable: each message gives the next one, so Compose sees a change. */
data class ChatState(
    /** The transcript in order. An item whose id is known replaces it in place; a new one goes last. */
    val items: List<ChatItem> = emptyList(),
    /** Messages sent that the agent hasn't picked up yet, drawn under the transcript. */
    val queued: List<ChatItem> = emptyList(),
    /** Loading, "No messages yet.", why it can't be shown: a sentence, or empty. */
    val note: String = "Loading…",
    val meta: ChatMeta? = null,
    val prompt: ScreenPrompt? = null,
    /** Bumped when the whole conversation was replaced, so the screen scrolls to the end. */
    val resets: Int = 0,
    /** Not 0: this is the conversation as the phone saved it at that time (ms), not yet refreshed by the bridge. */
    val savedAt: Long = 0,
) {
    fun apply(m: ChatMsg.Items): ChatState {
        var list = if (m.reset) emptyList() else items
        var wait = if (m.reset) emptyList() else queued
        if (m.removed.isNotEmpty()) {
            list = list.filterNot { it.id in m.removed }
            wait = wait.filterNot { it.id in m.removed }
        }
        for (it in m.items) {
            // A queued message is picked up later and arrives again, not queued, with the same id.
            if (it.queued) {
                list = list.filterNot { o -> o.id == it.id }
                wait = if (wait.any { o -> o.id == it.id }) wait.map { o -> if (o.id == it.id) it else o } else wait + it
            } else {
                wait = wait.filterNot { o -> o.id == it.id }
                list = if (list.any { o -> o.id == it.id }) list.map { o -> if (o.id == it.id) it else o } else list + it
            }
        }
        val note = when {
            m.reset && m.items.isEmpty() -> "No messages yet."
            m.guessed -> "Showing this folder's newest conversation. Install herdr's integration for an exact match."
            else -> ""
        }
        return copy(items = list, queued = wait, note = note, meta = m.meta ?: meta, resets = if (m.reset) resets + 1 else resets, savedAt = if (m.reset) 0 else savedAt)
    }

    /** The bridge can't show the chat. A saved conversation stays readable under the reason. */
    fun unavailable(reason: String) = if (savedAt > 0) copy(note = reason, prompt = null) else ChatState(note = reason, resets = resets)

    /** What the phone saved, shown until the bridge sends the conversation. */
    fun fromCache(c: CachedChat) = ChatState(items = c.items, note = "", meta = c.meta, resets = resets + 1, savedAt = c.info.savedAt)
}

/** How the box's text and attachments become one `send`, as the web app does it. */
object ChatSend {
    /** `@<path>` for each attachment, then the text; null when there is nothing to send. */
    fun text(typed: String, paths: List<String>): String? {
        val t = typed.trim()
        val out = (paths.map { "@$it" } + t).filter { it.isNotEmpty() }
        return if (out.isEmpty()) null else out.joinToString(" ")
    }

    /** A slash command empties the agent's input box first, so it isn't appended to a half-written draft. */
    fun clears(text: String, agent: String) = text.startsWith("/") && agent.lowercase() in setOf("claude", "agy")

    fun message(id: String, pane: String, text: String, agent: String): String =
        org.json.JSONObject().put("t", "send").put("id", id).put("pane", pane).put("text", text).put("submit", true).put("clear", clears(text, agent)).toString()

    fun open(pane: String): String = org.json.JSONObject().put("t", "chat").put("pane", pane).toString()
    fun commands(pane: String): String = org.json.JSONObject().put("t", "commands").put("pane", pane).toString()
    /** Ids of what the chat sends start with this, so its answers aren't mistaken for any other call's. */
    const val ID_PREFIX = "chat-"
    const val CLOSE = """{"t":"unchat"}"""
    fun choose(id: String, pane: String, o: PromptOption): String =
        org.json.JSONObject().put("t", "choose").put("id", id).put("pane", pane).put("index", o.index).put("label", o.label).toString()
    fun keys(id: String, pane: String, keys: List<String>): String =
        org.json.JSONObject().put("t", "keys").put("id", id).put("pane", pane).put("keys", org.json.JSONArray(keys)).toString()
}
