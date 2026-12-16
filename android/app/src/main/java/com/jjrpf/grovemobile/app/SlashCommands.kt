package com.jjrpf.grovemobile.app

// The slash-command menu over the chat's box (#25): the bridge says which commands the agent in a pane
// would find (docs/bridge-protocol.md, "commands"); this file reads that answer and decides which to
// show for what is typed. Plain Kotlin, tested on the JVM; ChatUi only draws.

/** One command the agent offers: [kind] is "builtin", "command" or "skill" (anything else is kept as sent). */
data class SlashCommand(val name: String, val description: String, val kind: String)

object SlashMenu {
    /** The most suggestions shown at once: a phone has room for a few rows over the keyboard. */
    const val MAX = 6

    /** What follows the `/` while the box holds just a command being typed (no space yet), else null: the menu is closed. */
    fun query(text: String): String? {
        if (!text.startsWith("/")) return null
        val rest = text.substring(1)
        return if (rest.any { it.isWhitespace() }) null else rest
    }

    /** The commands to suggest for [query], best first: names that start with it, then names that contain it, then descriptions that do; each group in the bridge's order. */
    fun suggest(commands: List<SlashCommand>, query: String?): List<SlashCommand> {
        if (query == null) return emptyList()
        val q = query.lowercase().removePrefix("/")
        val seen = HashSet<String>()
        val all = commands.filter { it.name.isNotBlank() && seen.add(it.name.lowercase().removePrefix("/")) }
        if (q.isEmpty()) return all.take(MAX)
        fun n(c: SlashCommand) = c.name.lowercase().removePrefix("/")
        val starts = all.filter { n(it).startsWith(q) }
        val inName = all.filter { !n(it).startsWith(q) && n(it).contains(q) }
        val inText = all.filter { !n(it).contains(q) && it.description.lowercase().contains(q) }
        return (starts + inName + inText).take(MAX)
    }

    /** The box's text once [c] is picked: the command and a space, ready for arguments or to send. */
    fun insert(c: SlashCommand) = "/" + c.name.removePrefix("/") + " "
}
