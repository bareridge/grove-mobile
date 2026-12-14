package com.jjrpf.grovemobile.app

/**
 * What "copy message" puts on the clipboard for a transcript item: the text as the agent or the
 * person wrote it (markdown stays markdown, so it pastes back into a chat or an editor as it was),
 * and for a tool call or a card, what its row shows, one part per paragraph.
 */
internal fun copyText(it: ChatItem): String = when (it.kind) {
    "tool" -> listOf(
        listOf(it.tool.ifEmpty { "tool" }, it.summary).filter { s -> s.isNotEmpty() }.joinToString(" "),
        it.detail,
        it.resultText,
    ).filter { s -> s.isNotEmpty() }.joinToString("\n\n")
    "card" -> it.card?.let { c ->
        listOf(
            c.title,
            c.sub,
            c.rows.joinToString("\n") { (k, v) -> "$k: $v" },
            c.text,
        ).filter { s -> s.isNotEmpty() }.joinToString("\n\n")
    }.orEmpty()
    else -> it.text.ifEmpty { it.summary }
}
