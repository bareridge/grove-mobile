package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// How a phone types into a terminal: the key bar under it, the Ctrl and Alt that stick to the next
// key, and the two ways of typing (direct: every key goes as it is typed; composed: a normal text
// box, with the keyboard's autocorrect, suggestions and swipe typing, sent on Send). Plain Kotlin, so
// the JVM tests cover it; PaneScreen only draws it.

/** How the keyboard types into a pane. */
enum class InputMode(val key: String) {
    /** Every key goes to the terminal as it is typed. */
    Direct("direct"),
    /** A text box with the keyboard's own features, sent on Send. */
    Composed("composed");

    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

/** A sticky modifier: armed by a tap on the bar, applied to the next key, then released. */
enum class StickyKey(val prefix: String) { Ctrl("ctrl+"), Alt("alt+") }

/** What to send for one thing typed or tapped: text as it is, or keys by the bridge's names. */
sealed class Typed {
    data class Text(val text: String) : Typed()
    data class Keys(val keys: List<String>) : Typed()
}

/** One key of the bar. [key] is the bridge's name; [text] is typed as text instead (a symbol the bridge has no key for). */
data class BarKey(val label: String, val key: String? = null, val text: String? = null, val modifier: StickyKey? = null, val more: Boolean = false, val description: String = label)

/**
 * The bar: two rows that fit a phone without scrolling, with the arrows as an inverted T at the
 * right, and a third row behind "more" for the keys reached for less often.
 */
object KeyBar {
    val main: List<List<BarKey>> = listOf(
        listOf(
            BarKey("Esc", "esc", description = "Escape"),
            BarKey("Tab", "tab"),
            BarKey("Ctrl", modifier = StickyKey.Ctrl, description = "Control, for the next key"),
            BarKey("Alt", modifier = StickyKey.Alt, description = "Alt, for the next key"),
            BarKey("^C", "ctrl+c", description = "Control C"),
            BarKey("^D", "ctrl+d", description = "Control D"),
            BarKey("↑", "up", description = "Up"),
            BarKey("⏎", "enter", description = "Enter"),
        ),
        listOf(
            BarKey("⇧Tab", "shift+tab", description = "Shift Tab"),
            BarKey("|", text = "|", description = "Pipe"),
            BarKey("~", text = "~", description = "Tilde"),
            BarKey("/", text = "/", description = "Slash"),
            BarKey("⋯", more = true, description = "More keys"),
            BarKey("←", "left", description = "Left"),
            BarKey("↓", "down", description = "Down"),
            BarKey("→", "right", description = "Right"),
        ),
    )

    val more: List<BarKey> = listOf(
        BarKey("Home", "home"),
        BarKey("End", "end"),
        BarKey("PgUp", "pageup", description = "Page up"),
        BarKey("PgDn", "pagedown", description = "Page down"),
        BarKey("Del", "delete", description = "Delete"),
        BarKey("⌫", "backspace", description = "Backspace"),
        BarKey("^Z", "ctrl+z", description = "Control Z"),
        BarKey("^L", "ctrl+l", description = "Control L"),
    )
}

/** The bridge's named keys (`keys` in docs/bridge-protocol.md), the ones a modifier can go on. */
private val NAMED = setOf("enter", "esc", "tab", "up", "down", "left", "right", "backspace", "delete", "pageup", "pagedown", "home", "end", "space")

/**
 * What a bar key sends with the armed modifier, if any. A key that already has a modifier
 * (`ctrl+c`, `shift+tab`) goes as it is, and so does a symbol typed as text: the bridge has no
 * name for Ctrl on a symbol, so it is sent plain rather than refused.
 */
fun barKey(k: BarKey, armed: StickyKey?): List<Typed> = when {
    k.modifier != null || k.more -> emptyList()
    k.text != null -> if (armed != null) withModifier(k.text, armed) else listOf(Typed.Text(k.text))
    k.key == null -> emptyList()
    armed != null && k.key in NAMED -> listOf(Typed.Keys(listOf(armed.prefix + k.key)))
    else -> listOf(Typed.Keys(listOf(k.key)))
}

/**
 * Text typed with a modifier armed. Its first character takes the modifier when the bridge has a
 * key for it (a letter, a digit, a space; a capital is that letter with shift; Ctrl+[ is Esc), and
 * the rest follows as text. A first character with no such key leaves it all plain text.
 */
fun withModifier(text: String, m: StickyKey): List<Typed> {
    if (text.isEmpty()) return emptyList()
    val first = text.codePointAt(0)
    val rest = text.substring(Character.charCount(first))
    val key: String = when {
        first in 'a'.code..'z'.code || first in '0'.code..'9'.code -> m.prefix + first.toChar()
        first in 'A'.code..'Z'.code -> m.prefix + "shift+" + first.toChar().lowercaseChar()
        first == ' '.code -> m.prefix + "space"
        first == '['.code && m == StickyKey.Ctrl -> "esc"
        else -> return listOf(Typed.Text(text))
    }
    return if (rest.isEmpty()) listOf(Typed.Keys(listOf(key))) else listOf(Typed.Keys(listOf(key)), Typed.Text(rest))
}

/**
 * Direct typing. The keyboard writes into a hidden text box; each change to it is turned into what
 * a terminal would have been sent: the characters it gained, a backspace for each it lost, Enter
 * for a newline. Comparing the box before and after (rather than listening for keys, which a soft
 * keyboard mostly doesn't send) means a word swiped in, a suggestion picked or an autocorrection
 * still reaches the terminal exactly as the box shows it.
 *
 * The box always starts with [SENTINEL], so a backspace on an "empty" box still deletes something
 * the keyboard can see, and comes through as a change.
 */
class DirectInput {
    /** What the box holds now, after the sentinel. */
    var typed = ""
        private set

    /** The text to put in the box: the sentinel and what has been typed since the last reset. */
    val boxText: String get() = SENTINEL + typed

    /**
     * The box changed to [now]. Returns what to send, in order, and keeps the box's new state.
     * [armed] is a modifier to put on the first character typed (and is then spent: see [usedModifier]).
     */
    fun change(now: String, armed: StickyKey? = null): List<Typed> {
        val out = ArrayList<Typed>()
        usedModifier = false
        // The sentinel itself was deleted: one backspace past what the box held.
        val body: String
        var extraBackspace = 0
        if (now.startsWith(SENTINEL)) body = now.substring(SENTINEL.length)
        else { body = now; extraBackspace = 1 }
        val common = commonPrefix(typed, body)
        val back = typed.length - common + extraBackspace
        if (back > 0) out += Typed.Keys(List(back) { "backspace" })
        val added = body.substring(common)
        if (added.isNotEmpty()) {
            // A newline is Enter; the box is emptied after it, as a line is done.
            val lines = added.split('\n')
            lines.forEachIndexed { i, part ->
                if (part.isNotEmpty()) {
                    if (armed != null && !usedModifier) { out += withModifier(part, armed); usedModifier = true }
                    else out += Typed.Text(part)
                }
                if (i < lines.size - 1) out += Typed.Keys(listOf("enter"))
            }
        }
        typed = if (added.contains('\n')) "" else body
        // Keep the box short: a long run of typing is forgotten, the terminal has it.
        if (typed.length > MAX_KEPT) typed = ""
        if (usedModifier) typed = "" // the modified key isn't text in the terminal, so the box mustn't think it is
        return merge(out)
    }

    /** Whether the last [change] put the armed modifier on a character (so it is now released). */
    var usedModifier = false
        private set

    /** Forgets what was typed (after Enter, or when the box is shown again). */
    fun reset() { typed = "" }

    private fun commonPrefix(a: String, b: String): Int {
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        // Don't split a surrogate pair.
        if (i > 0 && i < a.length && Character.isLowSurrogate(a[i])) i--
        return i
    }

    companion object {
        /** A character the keyboard sees but the terminal never gets. A plain space, so every keyboard handles it. */
        const val SENTINEL = " "
        const val MAX_KEPT = 64
    }
}

/** Joins neighbouring sends of one kind, so one change is as few messages as it can be (`keys` takes at most 32). */
fun merge(list: List<Typed>): List<Typed> {
    val out = ArrayList<Typed>()
    for (t in list) {
        val last = out.lastOrNull()
        when {
            t is Typed.Text && last is Typed.Text -> out[out.size - 1] = Typed.Text(last.text + t.text)
            t is Typed.Keys && last is Typed.Keys && last.keys.size + t.keys.size <= 32 -> out[out.size - 1] = Typed.Keys(last.keys + t.keys)
            else -> out += t
        }
    }
    return out.flatMap { if (it is Typed.Keys && it.keys.size > 32) it.keys.chunked(32).map { c -> Typed.Keys(c) } else listOf(it) }
}

/**
 * How each pane is typed into, remembered on the phone: the mode chosen for it, and whether
 * composed text is followed by Enter. A pane never chosen for gets [defaultMode]: composed for an
 * agent (it reads a message, like the chat), direct for a shell (it reads keys).
 */
data class InputPrefs(val modes: Map<String, InputMode> = emptyMap(), val enterAfter: Map<String, Boolean> = emptyMap()) {
    fun mode(paneKey: String, agent: Boolean): InputMode = modes[paneKey] ?: defaultMode(agent)
    fun enterAfter(paneKey: String): Boolean = enterAfter[paneKey] ?: true

    fun withMode(paneKey: String, m: InputMode) = copy(modes = (modes - paneKey + (paneKey to m)).trimmed())
    fun withEnterAfter(paneKey: String, on: Boolean) = copy(enterAfter = (enterAfter - paneKey + (paneKey to on)).trimmed())

    /** Oldest first, as pairs in arrays: a JSON object's keys have no order everywhere. */
    fun encode(): String = JSONObject()
        .put("modes", JSONArray(modes.map { JSONArray(listOf(it.key, it.value.key)) }))
        .put("enter", JSONArray(enterAfter.map { JSONArray(listOf(it.key, it.value)) }))
        .toString()

    companion object {
        /** The most panes remembered; the oldest choices go first. */
        const val KEEP = 200

        fun defaultMode(agent: Boolean) = if (agent) InputMode.Composed else InputMode.Direct

        /** The key a pane's choice is kept under: unique per bridge, as pane ids are only unique within one. */
        fun paneKey(bridgeId: String, paneId: String) = "$bridgeId/$paneId"

        private fun <V> Map<String, V>.trimmed(): Map<String, V> = if (size <= KEEP) this else entries.drop(size - KEEP).associate { it.key to it.value }

        /** Reads what [encode] wrote; anything missing or odd is left out. */
        fun decode(json: String?): InputPrefs {
            val o = try { JSONObject(json ?: return InputPrefs()) } catch (e: Exception) { return InputPrefs() }
            fun pairs(name: String) = o.optJSONArray(name)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONArray(it) }.filter { it.length() == 2 && it.optString(0).isNotEmpty() } }.orEmpty()
            val modes = LinkedHashMap<String, InputMode>()
            pairs("modes").forEach { p -> InputMode.of(p.optString(1))?.let { modes[p.getString(0)] = it } }
            val enter = LinkedHashMap<String, Boolean>()
            pairs("enter").forEach { p -> (p.opt(1) as? Boolean)?.let { enter[p.getString(0)] = it } }
            return InputPrefs(modes, enter)
        }
    }
}
