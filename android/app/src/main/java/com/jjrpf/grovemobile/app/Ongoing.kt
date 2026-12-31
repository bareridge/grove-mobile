package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// What is in flight (#76): the counts behind the optional ongoing notification and the home-screen
// widget. Plain Kotlin and tested on the JVM; the Android parts (OngoingUi.kt) only draw it.
// The panes' `status` is herdr's word, read as the Sessions list reads it: blocked needs you,
// working is working, done finished and waits to be looked at. Nothing about the workflow is worked out here.

/** One machine's agents by what they need. */
data class MachineCount(val bridgeId: String, val name: String, val needs: Int, val working: Int, val done: Int) {
    val total: Int get() = needs + working + done
}

/** The agent whose status changed most recently, so a tap can open it. */
data class LatestAgent(val bridgeId: String, val paneId: String, val label: String, val status: String, val machine: String)

/** What a bridge's last `session` said, as far as the counts need it. */
data class BridgePanes(val bridge: Bridge, val panes: List<Pane>)

/** The counts, who changed last, and when this was read. [seen] remembers each agent's status so a change can be spotted. */
data class OngoingSnapshot(
    val machines: List<MachineCount> = emptyList(),
    val latest: LatestAgent? = null,
    val at: Long = 0L,
    val seen: Map<String, String> = emptyMap(),
) {
    val needs: Int get() = machines.sumOf { it.needs }
    val working: Int get() = machines.sumOf { it.working }
    val done: Int get() = machines.sumOf { it.done }

    fun encode(): String = JSONObject()
        .put("at", at)
        .put("machines", JSONArray(machines.map { JSONObject().put("id", it.bridgeId).put("name", it.name).put("needs", it.needs).put("working", it.working).put("done", it.done) }))
        .put("seen", JSONObject(seen as Map<*, *>))
        .also { o -> latest?.let { o.put("latest", JSONObject().put("bridge", it.bridgeId).put("pane", it.paneId).put("label", it.label).put("status", it.status).put("machine", it.machine)) } }
        .toString()

    companion object {
        fun decode(json: String?): OngoingSnapshot {
            val o = try { JSONObject(json ?: return OngoingSnapshot()) } catch (e: Exception) { return OngoingSnapshot() }
            val ms = o.optJSONArray("machines")
            val seen = o.optJSONObject("seen")
            val l = o.optJSONObject("latest")
            return OngoingSnapshot(
                machines = (0 until (ms?.length() ?: 0)).mapNotNull { ms!!.optJSONObject(it) }.mapNotNull { m ->
                    val id = m.optString("id")
                    if (id.isEmpty()) null else MachineCount(id, m.optString("name"), m.optInt("needs"), m.optInt("working"), m.optInt("done"))
                },
                latest = l?.takeIf { it.optString("bridge").isNotEmpty() }?.let { LatestAgent(it.optString("bridge"), it.optString("pane"), it.optString("label"), it.optString("status"), it.optString("machine")) },
                at = o.optLong("at"),
                seen = seen?.keys()?.asSequence()?.associateWith { seen.optString(it) }.orEmpty(),
            )
        }
    }
}

object Ongoing {
    /** Statuses that count: an agent is a pane with an agent in it. */
    private val COUNTED = setOf("blocked", "working", "done")

    /**
     * The counts for [machines] (every bridge the phone has, in the list's order; one with no read yet, or offline, is kept
     * from [previous] so it doesn't vanish while its connection comes back), taking out the groves [hidden] per bridge.
     * The latest agent is the one whose status differs from [previous]'s read; with no change, the last one stays.
     */
    fun compute(read: List<BridgePanes>, hidden: (String) -> Set<String>, previous: OngoingSnapshot, now: Long, order: List<String> = emptyList()): OngoingSnapshot {
        val seen = LinkedHashMap<String, String>()
        var latest: LatestAgent? = null
        val machines = read.map { (b, panes) ->
            val shown = panes.filter { it.agent.isNotEmpty() && it.grove !in hidden(b.id) }
            for (p in shown) {
                val key = b.id + "|" + p.id
                seen[key] = p.status
                // The first read of an agent is not a change: it would make every agent "just changed" on a fresh start.
                val was = previous.seen[key]
                if (was != null && was != p.status && p.status in COUNTED) latest = LatestAgent(b.id, p.id, agentLabel(p), p.status, b.name)
            }
            MachineCount(b.id, b.name, shown.count { it.status == "blocked" }, shown.count { it.status == "working" }, shown.count { it.status == "done" })
        }
        // A bridge that wasn't read keeps what it had, so its agents don't read as gone and then as new.
        val unread = previous.machines.filter { m -> read.none { it.bridge.id == m.bridgeId } }
        // In the list's order, also when only some were read (a push wakes just the bridge that sent it).
        val keptMachines = (machines + unread).sortedBy { m -> order.indexOf(m.bridgeId).let { if (it < 0) order.size else it } }
        previous.seen.forEach { (k, v) -> if (unread.any { k.startsWith(it.bridgeId + "|") }) seen[k] = v }
        val keep = previous.latest?.takeIf { l -> latest == null && seen.containsKey(l.bridgeId + "|" + l.paneId) }
        return OngoingSnapshot(keptMachines, latest ?: keep, now, seen)
    }

    /** Whether the notification should be up: asked for, and something is working or waiting on you. */
    fun shows(enabled: Boolean, s: OngoingSnapshot) = enabled && (s.working > 0 || s.needs > 0)

    /** "3 agents working" or "2 need you · 1 working"; what the notification's title says. */
    fun title(s: OngoingSnapshot): String = parts(s.needs, s.working, s.done).ifEmpty { "No agents running" }

    /** The line under it: the agent that changed last, else the machines. */
    fun body(s: OngoingSnapshot): String {
        val l = s.latest
        if (l != null) return "${l.label} ${statusWords(l.status)}" + if (s.machines.size > 1 && l.machine.isNotEmpty()) " · ${l.machine}" else ""
        return s.machines.filter { it.total > 0 }.joinToString(" · ") { it.name }
    }

    /** One line per machine for the expanded notification and the widget. */
    fun line(m: MachineCount): String = parts(m.needs, m.working, m.done).ifEmpty { "idle" }

    fun parts(needs: Int, working: Int, done: Int): String = listOfNotNull(
        needs.takeIf { it > 0 }?.let { if (it == 1) "1 needs you" else "$it need you" },
        working.takeIf { it > 0 }?.let { "$it working" },
        done.takeIf { it > 0 }?.let { "$it done" },
    ).joinToString(" · ")

    private fun statusWords(status: String) = when (status) { "blocked" -> "needs you"; "done" -> "finished"; else -> "is working" }
}
