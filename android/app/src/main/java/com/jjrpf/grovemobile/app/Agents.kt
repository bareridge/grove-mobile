package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a pane's row is called. The agent's own session title when it has a real one (Claude Code
 * and OpenCode name the conversation), else the herdr workspace, else the folder it runs in, else
 * the agent's name. A shell-style title (`me@host:~/path`, what a plain terminal sets) or an
 * agent's stock title says nothing, so it is skipped.
 */
fun agentLabel(p: Pane): String {
    val title = p.title.trim().removePrefix("OC | ").trim()
    val stock = title.isEmpty() || title.equals(p.agent, ignoreCase = true) || title.lowercase() in STOCK_TITLES || SHELL_TITLE.containsMatchIn(title)
    if (!stock) return title
    val ws = p.workspace.trim()
    if (ws.isNotEmpty() && ws != "~" && !ws.equals(p.agent, ignoreCase = true)) return ws
    return folderOf(p.cwd).ifEmpty { p.agent.ifEmpty { p.name } }
}

private val STOCK_TITLES = setOf("claude code", "claude", "opencode", "codex", "gemini", "agy")
private val SHELL_TITLE = Regex("""^[\w.-]+@[\w.-]+:""")

/** The last folder of a path ("" for none, "~" for a home folder). */
fun folderOf(path: String): String {
    val parts = path.trimEnd('/').split('/')
    if (parts.size == 3 && parts[1] == "home") return "~"
    return parts.lastOrNull().orEmpty()
}

/** The line under an agent's name: the agent, its state, and where it runs when the name doesn't say. */
fun agentSubline(p: Pane, label: String): String {
    if (p.agent.isEmpty()) return p.workspace
    val where = p.workspace.trim().takeIf { it.isNotEmpty() && it != "~" } ?: folderOf(p.cwd)
    return listOfNotNull(p.agent, p.status, where.takeIf { it.isNotEmpty() && it != label && it != p.agent }).joinToString(" · ")
}

/**
 * The names a person gave agents and the agents they pinned, on this phone. An agent is known by
 * two keys on its bridge: its session id (it survives a herdr restart that resumes the session) and
 * its pane (it survives a new session in the same pane). Either one finds it.
 */
data class AgentBook(val names: Map<String, String> = emptyMap(), val pins: Set<String> = emptySet(),
    /** What grove keeps, by `<bridge>|<pane id>` ([sharedKept]): for those it is the only word. Never saved on the phone. */
    val shared: Map<String, Kept> = emptyMap()) {
    fun keys(bridgeId: String, p: Pane): List<String> = listOfNotNull(p.sessionId.takeIf { it.isNotEmpty() }?.let { "$bridgeId|s:$it" }, "$bridgeId|p:${p.id}")

    /** What grove keeps of this agent, or null when the phone keeps it. */
    fun sharedOf(bridgeId: String, p: Pane): Kept? = shared["$bridgeId|${p.id}"]

    fun isShared(bridgeId: String, p: Pane): Boolean = sharedOf(bridgeId, p) != null

    /** The given name, or null when it has none. */
    fun nameOf(bridgeId: String, p: Pane): String? {
        sharedOf(bridgeId, p)?.let { return it.name.ifEmpty { null } }
        return keys(bridgeId, p).firstNotNullOfOrNull { names[it] }
    }

    fun label(bridgeId: String, p: Pane): String = nameOf(bridgeId, p) ?: agentLabel(p)

    fun pinned(bridgeId: String, p: Pane): Boolean = sharedOf(bridgeId, p)?.pinned ?: keys(bridgeId, p).any { it in pins }

    /** Gives the agent [name]; blank goes back to the name it gets on its own. */
    fun withName(bridgeId: String, p: Pane, name: String): AgentBook {
        val ks = keys(bridgeId, p)
        val clean = name.trim().take(60)
        return copy(names = if (clean.isEmpty() || clean == agentLabel(p)) names - ks.toSet() else names - ks.toSet() + ks.associateWith { clean })
    }

    fun withPin(bridgeId: String, p: Pane, on: Boolean): AgentBook {
        val ks = keys(bridgeId, p).toSet()
        return copy(pins = if (on) pins + ks else pins - ks)
    }

    /** Drops what was kept for a bridge the phone forgot. */
    fun withoutBridge(bridgeId: String): AgentBook = copy(names = names.filterKeys { !it.startsWith("$bridgeId|") }, pins = pins.filterNot { it.startsWith("$bridgeId|") }.toSet())

    fun encode(): String = JSONObject().put("names", JSONObject(names as Map<*, *>)).put("pins", JSONArray(pins.toList())).toString()

    companion object {
        fun decode(json: String?): AgentBook {
            val o = try { JSONObject(json ?: return AgentBook()) } catch (e: Exception) { return AgentBook() }
            val n = o.optJSONObject("names")
            val p = o.optJSONArray("pins")
            return AgentBook(
                names = n?.keys()?.asSequence()?.mapNotNull { k -> n.optString(k).takeIf { it.isNotBlank() }?.let { k to it } }?.toMap().orEmpty(),
                pins = (0 until (p?.length() ?: 0)).mapNotNull { p!!.optString(it).takeIf { s -> s.isNotEmpty() } }.toSet(),
            )
        }
    }
}

/**
 * A machine's square: what is in it and its fill (ARGB). [text] is an emoji or one or two letters,
 * or a Material icon as `mi:<name>:<hex codepoint>` (drawn from the bundled Material Icons font).
 */
data class MarkStyle(val text: String, val color: Long) {
    /** The Material icon's codepoint, or null when the mark is text. */
    val icon: Int? get() = materialIcon(text)?.second
}

/** A Material icon as a mark: `mi:home:e88a`. */
fun iconMark(name: String, codepoint: Int): String = "mi:$name:${codepoint.toString(16)}"

/** The name and codepoint of a Material icon mark, or null when [mark] isn't one. */
fun materialIcon(mark: String): Pair<String, Int>? =
    ICON_MARK.matchEntire(mark)?.let { m -> m.groupValues[1] to m.groupValues[2].toInt(16) }

private val ICON_MARK = Regex("""mi:([a-z0-9_]+):([0-9a-f]{4,5})""")

/** The ten icons offered first; the search finds the rest of Material Icons, and emoji. */
val TOP_ICONS = listOf("home" to 0xe88a, "computer" to 0xe30a, "laptop" to 0xe31e, "dns" to 0xe875, "memory" to 0xe322,
    "cloud" to 0xe2bd, "terminal" to 0xeb8e, "rocket_launch" to 0xeb9b, "bolt" to 0xea0b, "star" to 0xe838)

/** Reads the font's `name codepoint` list (`material_icons.codepoints`). */
fun parseCodepoints(lines: List<String>): List<Pair<String, Int>> = lines.mapNotNull { l ->
    val parts = l.trim().split(' ')
    if (parts.size != 2) null else parts[1].toIntOrNull(16)?.let { parts[0] to it }
}.distinctBy { it.first }

/** Material icons whose name has every word of [query] ("rocket", "desktop win"), the shortest names first. */
fun searchIcons(all: List<Pair<String, Int>>, query: String, limit: Int = 40): List<Pair<String, Int>> {
    val words = query.lowercase().split(' ', '_').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    return all.filter { (n, _) -> words.all { n.contains(it) } }.sortedBy { it.first.length }.take(limit)
}

private val EMOJI_RANGES = listOf(0x1F300..0x1F5FF, 0x1F600..0x1F64F, 0x1F680..0x1F6FF, 0x1F900..0x1F9FF, 0x1FA70..0x1FAFF, 0x2600..0x26FF, 0x2700..0x27BF)

/** Emoji whose Unicode name has every word of [query] ("red apple", "penguin"). */
fun searchEmoji(query: String, limit: Int = 40): List<String> {
    val words = query.lowercase().split(' ').filter { it.isNotBlank() }
    if (words.isEmpty()) return emptyList()
    return EMOJI_RANGES.asSequence().flatMap { it.asSequence() }
        .filter { cp -> Character.isDefined(cp) && Character.getName(cp)?.lowercase()?.let { n -> words.all { n.contains(it) } } == true }
        .map { cp -> String(Character.toChars(cp)) + if (cp < 0x1F000) "\uFE0F" else "" }
        .take(limit).toList()
}

/** Fills offered for a machine's square. */
val MARK_COLORS = listOf(0xFF5FB3F9, 0xFFF0A35A, 0xFF7FD18A, 0xFFC88CF2, 0xFFF0707F, 0xFF4FD1C5, 0xFFE8C547, 0xFF8A93A6)

/** A bridge's square: what the person picked, else its name's first letter in the colour of its place in the list. */
fun machineMark(b: Bridge, index: Int): MarkStyle =
    MarkStyle(b.icon.ifBlank { avatarLetter(b.name) }, b.color ?: MARK_COLORS[(index.coerceAtLeast(0)) % MARK_COLORS.size])

/** Keeps what was typed for a square to a short mark: a Material icon mark as it is, else up to two characters, an emoji (however many code points) counting as one. */
fun cleanMark(text: String): String {
    val t = text.trim()
    if (materialIcon(t) != null) return t
    var i = 0
    var clusters = 0
    while (i < t.length && clusters < 2) {
        i = clusterEnd(t, i)
        clusters++
    }
    return t.substring(0, i).trim()
}

/** Where the character starting at [from] ends: a code point plus what joins to it (ZWJ sequences, variation selectors, skin tones, keycaps, flags, tags, combining marks). */
private fun clusterEnd(t: String, from: Int): Int {
    val first = t.codePointAt(from)
    var i = from + Character.charCount(first)
    // A flag is two regional indicators.
    if (first in 0x1F1E6..0x1F1FF && i < t.length && t.codePointAt(i) in 0x1F1E6..0x1F1FF) return i + Character.charCount(t.codePointAt(i))
    while (i < t.length) {
        val c = t.codePointAt(i)
        val joins = c == 0xFE0F || c == 0xFE0E || c == 0x20E3 || c in 0x1F3FB..0x1F3FF || c in 0xE0020..0xE007F ||
            Character.getType(c).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() }
        if (joins) { i += Character.charCount(c); continue }
        if (c == 0x200D) {
            i += 1
            if (i < t.length) i += Character.charCount(t.codePointAt(i))
            continue
        }
        break
    }
    return i
}


/** Whether a pane matches what was typed in the search box: its name here, its title, workspace or agent. */
fun paneMatches(p: Pane, label: String, query: String): Boolean =
    query.isBlank() || "$label ${p.name} ${p.title} ${p.workspace} ${p.agent}".contains(query.trim(), ignoreCase = true)
