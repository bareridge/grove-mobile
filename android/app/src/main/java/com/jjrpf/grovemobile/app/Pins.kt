package com.jjrpf.grovemobile.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

// grove's shared pins, names and use (the bridge's `pins` extension, docs/bridge-protocol.md):
// what is said of an agent is kept by grove on its machine, so the phone and the computer show
// the same. A bridge without it, and a grove older than `grove pins`, leave the phone keeping its
// own (AgentBook), as before. Plain Kotlin, so the JVM tests cover it.

/** What grove keeps of an agent or a worktree: its given [name] ("" for none), whether it is [pinned], and its order by [use]. */
data class Kept(val name: String = "", val pinned: Boolean = false, val use: Double = 0.0)

/** One agent of a `pins` or `pins.result` message. [repo] and [folder] are "" for a pane in no worktree. */
data class PinnedAgent(val grove: String, val pane: String, val repo: String, val folder: String, val kept: Kept) {
    fun sameWorktree(other: PinnedAgent) = repo.isNotEmpty() && grove == other.grove && repo == other.repo && folder == other.folder
    fun isWorktreeOf(r: Row) = repo.isNotEmpty() && grove == r.grove && repo == r.repo && folder == r.folder
}

/** What a pin or a name is said of: an agent's pane, or a worktree with none open. */
sealed class PinTarget {
    data class OfPane(val pane: String) : PinTarget()
    data class OfWorktree(val grove: String, val repo: String, val folder: String) : PinTarget()

    /** The key of what moves on a page when this is pinned or unpinned. */
    val moves: String get() = when (this) {
        is OfPane -> "p:$pane"
        is OfWorktree -> worktreeMoves(grove, repo, folder)
    }

    companion object {
        fun of(r: Row) = OfWorktree(r.grove, r.repo, r.folder)
        fun worktreeMoves(grove: String, repo: String, folder: String) = "w:$grove/$repo/$folder"
    }
}

/** An answer to a `pins.*` request. */
sealed class PinsAnswer {
    data class Agents(val id: String, val agents: List<PinnedAgent>, val errors: List<String>) : PinsAnswer()
    data class Result(val id: String, val ok: Boolean, val error: String, val agent: PinnedAgent?) : PinsAnswer()
}

object Pins {
    const val EXTENSION = "pins"
    /** The most items one `pins.import` takes. */
    const val IMPORT_MAX = 500

    private fun request(type: String, id: String) = JSONObject().put("t", type).put("id", id)

    private fun JSONObject.of(target: PinTarget): JSONObject = when (target) {
        is PinTarget.OfPane -> put("pane", target.pane)
        is PinTarget.OfWorktree -> put("repo", target.repo).put("folder", target.folder).also { if (target.grove.isNotEmpty()) it.put("grove", target.grove) }
    }

    fun get(id: String): String = request("pins.get", id).toString()
    fun pin(id: String, target: PinTarget, pinned: Boolean): String = request("pins.pin", id).of(target).put("pinned", pinned).toString()
    fun name(id: String, target: PinTarget, name: String): String = request("pins.name", id).of(target).put("name", name).toString()
    fun open(id: String, pane: String): String = request("pins.open", id).put("pane", pane).toString()
    fun import(id: String, items: List<JSONObject>): String = request("pins.import", id).put("items", JSONArray(items)).toString()

    /**
     * The pins and names the phone has for [bridgeId], as `pins.import` items: what it shows of each agent in
     * [panes], then what it keeps of conversations that aren't running (by session alone).
     */
    fun importItems(book: AgentBook, bridgeId: String, panes: List<Pane>): List<JSONObject> {
        fun item(pane: String, session: String, name: String?, pinned: Boolean): JSONObject? {
            if (name == null && !pinned) return null
            return JSONObject().also { o ->
                if (pane.isNotEmpty()) o.put("pane", pane)
                if (session.isNotEmpty()) o.put("session", session)
                if (name != null) o.put("name", name)
                if (pinned) o.put("pinned", true)
            }
        }
        val running = panes.filter { it.agent.isNotEmpty() }
        val shown = running.mapNotNull { item(it.id, it.sessionId, book.nameOf(bridgeId, it), book.pinned(bridgeId, it)) }
        val used = running.flatMap { book.keys(bridgeId, it) }.toSet()
        val prefix = "$bridgeId|s:"
        val rest = (book.names.keys + book.pins).filter { it.startsWith(prefix) && it !in used }.distinct().sorted()
            .mapNotNull { k -> item("", k.removePrefix(prefix), book.names[k], k in book.pins) }
        return shown + rest
    }

    private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")

    /** The `pinned`, `name` and `use` of a board row or an agent; null when it has none (a grove older than `grove pins`). */
    fun keptOf(o: JSONObject): Kept? =
        if (!o.has("pinned") && !o.has("use")) null else Kept(o.str("name"), o.optBoolean("pinned", false), o.optDouble("use", 0.0).takeIf { !it.isNaN() } ?: 0.0)

    private fun agent(o: JSONObject) = PinnedAgent(o.str("grove"), o.str("pane"), o.str("repo"), o.str("folder"), keptOf(o) ?: Kept())

    fun answerOf(text: String): PinsAnswer? {
        if (!text.contains("\"pins")) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        return when (m.str("t")) {
            "pins" -> PinsAnswer.Agents(
                m.str("id"),
                m.optJSONArray("agents")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map(::agent) }.orEmpty(),
                m.optJSONArray("errors")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }.orEmpty(),
            )
            "pins.result" -> PinsAnswer.Result(m.str("id"), m.optBoolean("ok", false), m.str("error"), m.optJSONObject("agent")?.let(::agent))
            else -> null
        }
    }
}

/**
 * One bridge's side of the extension: what grove keeps of its agents, the requests that change it, and the
 * one-time import of what the phone already had. [patch] changes the board's rows as grove answers, [fail]
 * shows a refusal as the bridge worded it.
 */
class PinsController(
    private val bridgeId: String,
    private val send: (String) -> Boolean,
    private val newId: () -> String,
    private val patch: ((Row) -> Row) -> Unit = {},
    private val fail: (String) -> Unit = {},
) {
    /** The phone's own names and pins, sent once to the bridge; [imported] says it was, [onImported] remembers it. */
    var local: () -> AgentBook = { AgentBook() }
    var imported: () -> Boolean = { true }
    var onImported: () -> Unit = {}
    /** The app is only looking (screenshot mode): nothing counts as a use, and nothing of the phone's is sent. */
    var onlyLooking: () -> Boolean = { false }

    private val offeredFlow = MutableStateFlow(false)
    /** The bridge lists the extension. */
    val offered: StateFlow<Boolean> = offeredFlow
    /** Whether the bridge has said which extensions it runs on this connection. */
    private var said = false
    private val agentsFlow = MutableStateFlow<Map<String, PinnedAgent>>(emptyMap())
    /** What grove keeps of each agent pane, by pane id (`pins.get`). */
    val agents: StateFlow<Map<String, PinnedAgent>> = agentsFlow
    private val errorsFlow = MutableStateFlow<List<String>>(emptyList())
    /** Why a grove's pins couldn't be read, as the bridge says it. */
    val errors: StateFlow<List<String>> = errorsFlow
    private val movedFlow = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** How often this phone pinned or unpinned each thing ([PinTarget.moves]): its own change moves a row at once. */
    val moved: StateFlow<Map<String, Int>> = movedFlow
    private val answersFlow = MutableStateFlow(0)
    /** Counts the `pins` answers, so a pull to refresh knows when its own has come. */
    val answers: StateFlow<Int> = answersFlow

    private var getId = ""
    private var asked: Set<String>? = null
    private val importing = HashSet<String>()
    private var importRefused = false
    /** Writes waiting for their `pins.result`: what each moves ("" for nothing), and whether a refusal is shown. */
    private val writes = HashMap<String, Pair<String, Boolean>>()
    private val opens = LinkedHashSet<String>()

    @Synchronized fun connected() {
        said = false
        asked = null
        getId = ""
        importing.clear()
        importRefused = false
        writes.clear()
    }

    @Synchronized fun extensions(list: Set<String>) {
        said = true
        offeredFlow.value = Pins.EXTENSION in list
        if (!offeredFlow.value) {
            agentsFlow.value = emptyMap()
            errorsFlow.value = emptyList()
        }
        flushOpens()
    }

    /** The bridge's session, with herdr connected: the import goes once, and a new or changed agent is asked about. */
    @Synchronized fun session(panes: List<Pane>) {
        if (!offeredFlow.value) return
        if (!onlyLooking() && !imported() && !importRefused && importing.isEmpty()) sendImport(panes)
        val now = panes.filter { it.agent.isNotEmpty() }.map { "${it.id} ${it.sessionId}" }.toSet()
        if (now != asked && refresh()) asked = now
        flushOpens()
    }

    private fun sendImport(panes: List<Pane>) {
        val batches = Pins.importItems(local(), bridgeId, panes).chunked(Pins.IMPORT_MAX)
        if (batches.isEmpty()) { onImported(); return }
        for (batch in batches) {
            val id = "pins-" + newId()
            if (send(Pins.import(id, batch))) importing.add(id) else importRefused = true
        }
    }

    /** Asks for every agent's pins, names and use again (a page opened or pulled to refresh). */
    @Synchronized fun refresh(): Boolean {
        if (!offeredFlow.value) return false
        val id = "pins-" + newId()
        if (!send(Pins.get(id))) return false
        getId = id
        return true
    }

    /** The person opened [pane]'s chat or terminal: one use. Kept until the bridge can be told. */
    @Synchronized fun opened(pane: String) {
        if (onlyLooking()) return
        opens.add(pane)
        flushOpens()
    }

    private fun flushOpens() {
        if (!said || onlyLooking()) return
        if (!offeredFlow.value) { opens.clear(); return }
        val it = opens.iterator()
        while (it.hasNext()) {
            val id = "pins-" + newId()
            if (!send(Pins.open(id, it.next()))) return
            writes[id] = "" to false
            it.remove()
        }
    }

    /** False when it couldn't be sent. */
    @Synchronized fun pin(target: PinTarget, pinned: Boolean, moves: String = target.moves): Boolean = write(moves) { Pins.pin(it, target, pinned) }

    @Synchronized fun name(target: PinTarget, name: String): Boolean = write("") { Pins.name(it, target, name) }

    private fun write(moves: String, frame: (String) -> String): Boolean {
        val id = "pins-" + newId()
        if (!send(frame(id))) return false
        writes[id] = moves to true
        return true
    }

    /** True when [text] was one of this extension's answers. */
    @Synchronized fun onMessage(text: String): Boolean {
        when (val a = Pins.answerOf(text) ?: return false) {
            is PinsAnswer.Agents -> if (a.id == getId) {
                getId = ""
                agentsFlow.value = a.agents.filter { it.pane.isNotEmpty() }.associateBy { it.pane }
                errorsFlow.value = a.errors
                patch { r -> a.agents.firstOrNull { it.isWorktreeOf(r) }?.takeIf { r.kept != null }?.let { r.copy(kept = it.kept) } ?: r }
                answersFlow.value++
            }
            is PinsAnswer.Result -> if (importing.remove(a.id)) imported(a) else written(a)
        }
        return true
    }

    private fun imported(a: PinsAnswer.Result) {
        if (!a.ok) importRefused = true
        if (importing.isNotEmpty()) return
        // A grove that didn't take its items is sent them again on the next connection; what the others took shows now.
        if (!importRefused) onImported()
        refresh()
    }

    private fun written(a: PinsAnswer.Result) {
        val (moves, shown) = writes.remove(a.id) ?: return
        if (!a.ok) {
            if (shown) fail(a.error.ifEmpty { "grove didn't keep that." })
            return
        }
        a.agent?.let(::took)
        if (moves.isNotEmpty()) movedFlow.value = movedFlow.value + (moves to (movedFlow.value[moves] ?: 0) + 1)
    }

    private fun took(agent: PinnedAgent) {
        var next = agentsFlow.value.mapValues { (_, x) -> if (x.sameWorktree(agent)) x.copy(kept = agent.kept) else x }
        if (agent.pane.isNotEmpty()) next = next + (agent.pane to agent)
        agentsFlow.value = next
        patch { r -> if (r.kept != null && agent.isWorktreeOf(r)) r.copy(kept = agent.kept) else r }
    }
}

/**
 * What grove keeps of [bridgeId]'s agents, keyed as [AgentBook.shared] is: the answer of `pins.get` ([agents]),
 * and over it the board's rows for the agents in a worktree.
 */
fun sharedKept(bridgeId: String, rows: List<Row>, panes: List<Pane>, agents: Map<String, PinnedAgent>): Map<String, Kept> {
    val out = HashMap<String, Kept>()
    agents.forEach { (pane, a) -> out["$bridgeId|$pane"] = a.kept }
    rows.forEach { r ->
        val kept = r.kept ?: return@forEach
        panesOf(r, panes).filter { it.agent.isNotEmpty() }.forEach { out["$bridgeId|${it.id}"] = kept }
    }
    return out
}

/**
 * The names and pins the pages read, and how to change them: where grove keeps them the change goes to the
 * bridge ([pins]) and grove's answer redraws the page; elsewhere it is the phone's own. A change sent to grove
 * is made on the phone's own too, so a bridge that loses the extension shows what was last chosen here.
 */
class AgentNaming(val book: AgentBook, val update: ((AgentBook) -> AgentBook) -> Unit, private val pins: (String) -> PinsController? = { null }) {
    private fun sharedTarget(bridgeId: String, row: Row?, pane: Pane?): PinTarget? = when {
        row?.kept != null -> PinTarget.of(row)
        pane != null && book.isShared(bridgeId, pane) -> PinTarget.OfPane(pane.id)
        else -> null
    }

    /** Names [pane]'s agent, or [row]'s worktree when it has none; blank goes back to its own name. */
    fun rename(bridgeId: String, row: Row?, pane: Pane?, name: String) {
        val target = sharedTarget(bridgeId, row, pane)
        if (target != null) {
            val clean = name.trim().take(60)
            if (pins(bridgeId)?.name(target, if (pane != null && clean == agentLabel(pane)) "" else clean) != true) return
        }
        if (pane != null) update { it.withName(bridgeId, pane, name) }
    }

    /**
     * Pins or unpins from a sheet: of [row]'s worktree with [panes], or of the one agent [focus] the sheet was
     * opened for (an agent's own page), or of an agent in no worktree.
     */
    fun togglePin(bridgeId: String, row: Row?, panes: List<Pane>, focus: Pane? = null) {
        val on = !isPinned(bridgeId, row, panes, book, focus)
        val pane = focus ?: sheetAgent(bridgeId, panes, book)
        val target = sharedTarget(bridgeId, row, pane)
        if (target != null) {
            val moves = if (row != null) PinTarget.of(row).moves else target.moves
            if (pins(bridgeId)?.pin(target, on, moves) != true) return
        }
        when {
            // grove's pin is the worktree's, whichever of its agents the sheet was for.
            target is PinTarget.OfWorktree || (focus == null) -> update { b ->
                if (on) pane?.let { b.withPin(bridgeId, it, true) } ?: b else pinnedAgents(bridgeId, panes, book).fold(b) { x, p -> x.withPin(bridgeId, p, false) }
            }
            else -> update { it.withPin(bridgeId, focus!!, on) }
        }
    }
}

/** Whether a sheet says Unpin: the agent it was opened for is pinned, or anything of its worktree is. */
fun isPinned(bridgeId: String, row: Row?, panes: List<Pane>, book: AgentBook, focus: Pane? = null): Boolean =
    if (focus != null) book.pinned(bridgeId, focus) else row?.kept?.pinned == true || pinnedAgents(bridgeId, panes, book).isNotEmpty()

/** A count of the answers of one kind, and what it was as one more was asked for. Make it before asking. */
class Awaited(private val count: StateFlow<Int>) {
    private val before = count.value
    suspend fun arrived() { count.first { it > before } }
}

/** Waits until every one of [awaited] has its answer, at most [limitMs] for all of them together. */
suspend fun awaitAll(awaited: List<Awaited>, limitMs: Long) {
    withTimeoutOrNull(limitMs) { awaited.forEach { it.arrived() } }
}

/** Where a row or a pane was put on a page: its section, its use then, and its place in the order of that day. */
data class Place(val section: String, val use: Double, val seq: Long, val move: Int)

/**
 * The order of a page, taken as it is opened or pulled to refresh, so rows never move by themselves: a use, a
 * pin or a state that changes in between redraws the row where it is. A new one is placed at once, so is one that
 * starts to need you, and the person's own pin moves its row. One of these is kept per opening of a page.
 */
class PageOrder {
    private val held = HashMap<String, Place>()
    private val last = HashMap<String, Place>()
    private var next = 0L

    /**
     * [section] and [use] are what the row has now; [move] counts the person's own pins of it. With [hold]
     * false (nothing final read yet) it is placed as it is and not remembered. Call in the order the page had before.
     */
    fun place(key: String, section: String, use: Double, move: Int = 0, hold: Boolean = true): Place {
        val old = held[key]
        val starts = section == "needs" && old != null && old.section != "needs" && old.section != "pinned"
        val place = if (hold && old != null && old.move == move && !starts) old else Place(section, use, next++, move)
        if (hold) held[key] = place
        last[key] = place
        return place
    }

    /** The use [key] was last ordered by. */
    fun useOf(key: String): Double = last[key]?.use ?: 0.0
}
