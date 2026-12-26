package com.jjrpf.grovemobile.app

import org.json.JSONObject

// The switch timeline (docs/bridge-protocol.md: "Switching agents"): one thread per Desk or worktree
// across agents and accounts, as `grove timeline --json` has it. grove decides and says why; this
// reads the threads and puts each event in a line. Plain Kotlin on org.json, tested on the JVM.

/** One thing that happened to a thread. [why] is grove's own reason, shown as it is; an [event] this app doesn't know shows by its name. */
data class SwitchEvent(val at: Double, val event: String, val from: String, val to: String, val account: String, val via: String, val why: String)

/** A Desk's or worktree's timeline. [target] is `<repo>/<folder>` or `desk`; [owner] the agent that has it now (`""` if unknown). */
data class SwitchThread(val target: String, val owner: String, val phase: String, val events: List<SwitchEvent>)

/** One machine's part of the "Agent switches" row and sheet. [name] heads its section ("" on a bridge's own page); [send] puts a grove action on that machine. */
class SwitchesOn(
    val bridge: String,
    val name: String,
    val groves: List<GroveInfo>,
    val reads: Map<String, SwitchRead>,
    val send: (action: String, subject: String, frame: (id: String) -> String) -> Unit,
)

/** `switch`: a grove's threads, or [error] (an older grove has no `grove timeline`). */
data class SwitchRead(val grove: String, val threads: List<SwitchThread>, val error: String)

object Switches {
    const val DESK = "desk"

    fun get(grove: String): String = JSONObject().put("t", "switch.get").apply { if (grove.isNotEmpty()) put("grove", grove) }.toString()

    private fun JSONObject.text(k: String): String = opt(k) as? String ?: ""

    /** One `switch` frame, or null when it is not one. A thread with no target and an event with no numeric `at` are dropped. */
    fun parse(text: String): SwitchRead? {
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.optString("t") != "switch") return null
        val threads = m.optJSONArray("threads")
        val read = (0 until (threads?.length() ?: 0)).mapNotNull { threads!!.optJSONObject(it) }.mapNotNull { t ->
            val target = t.text("target")
            if (target.isEmpty()) return@mapNotNull null
            val events = t.optJSONArray("events")
            val list = (0 until (events?.length() ?: 0)).mapNotNull { events!!.optJSONObject(it) }.mapNotNull { e ->
                val at = (e.opt("at") as? Number)?.toDouble() ?: return@mapNotNull null
                SwitchEvent(at, e.text("event"), e.text("from"), e.text("to"), e.text("account"), e.text("via"), e.text("why"))
            }
            SwitchThread(target, t.text("owner"), t.text("phase"), list)
        }
        return SwitchRead(m.text("grove"), read, m.text("error"))
    }

    fun threadOf(read: SwitchRead?, repo: String, folder: String): SwitchThread? = read?.threads?.firstOrNull { it.target == "$repo/$folder" }

    fun desk(read: SwitchRead?): SwitchThread? = read?.threads?.firstOrNull { it.target == DESK }

    /** "switch: claude -> opencode (default)", or "refused · <why>": the event's name, its route and account, then grove's reason. */
    fun line(e: SwitchEvent): String {
        val route = if (e.from.isNotEmpty() && e.to.isNotEmpty()) "${e.from} -> ${e.to}" + if (e.account.isNotEmpty()) " (${e.account})" else "" else ""
        return e.event + (if (route.isNotEmpty()) ": $route" else "") + (if (e.why.isNotEmpty()) " · ${e.why}" else "")
    }

    /** The agents a switch can go to: the ones the app lists, then any other kind it has seen (in a pane, a thread or an event), all but [current]. grove refuses one it doesn't offer. */
    fun targets(current: String, seen: Collection<String>): List<AgentChoice> =
        (AGENT_CHOICES + seen.filter { s -> s.isNotEmpty() && AGENT_CHOICES.none { it.id == s } }.distinct().map { AgentChoice(it, it) }).filter { it.id != current }

    /** Every agent kind a read mentions, for [targets]. */
    fun seenIn(reads: Collection<SwitchRead>): List<String> = reads.flatMap { r -> r.threads.flatMap { t -> listOf(t.owner) + t.events.flatMap { listOf(it.from, it.to) } } }

    /** How many threads the reads hold, one per grove asked. */
    fun count(reads: Collection<SwitchRead>): Int = reads.sumOf { it.threads.size }

    fun note(t: SwitchThread): String = if (t.phase == "exhausted") "Out of usage on both: switch by hand when one has quota." else ""

    fun stamp(at: Double): String = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date((at * 1000).toLong()))
}
