package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The Usage page's data: each bridge's `usage` answer (`usage.summary`, docs/bridge-protocol.md#usage)
// and the merge across machines. One bridge answers for its own machine only; every count and
// `costUsd` is additive, so the merge sums them, keys rows by their name and works rates out from
// the sums, as the protocol says. Plain Kotlin: tested on the JVM.

/** Tokens and an estimated cost (`UsageBucket`). The cost is at the API's list prices: never a bill. */
data class UsageBucket(
    val input: Long = 0, val output: Long = 0, val cacheRead: Long = 0, val cacheCreate: Long = 0,
    val responses: Long = 0, val costUsd: Double = 0.0,
) {
    operator fun plus(o: UsageBucket) = UsageBucket(input + o.input, output + o.output, cacheRead + o.cacheRead, cacheCreate + o.cacheCreate, responses + o.responses, costUsd + o.costUsd)
    /** Every token the responses read or wrote. */
    val tokens get() = input + output + cacheRead + cacheCreate
    /** How much of the input came from the prompt cache, 0 to 1; null with no input at all. */
    val hitRate: Double? get() = (input + cacheRead + cacheCreate).takeIf { it > 0 }?.let { cacheRead.toDouble() / it }
}

/** One row of a breakdown: [name] is the day, agent, model, repo or worktree; [sub] the model's agent or the worktree's repo. */
data class UsageRow(val name: String, val sub: String = "", val usage: UsageBucket = UsageBucket(), val machines: List<String> = emptyList())

/** A plan limit window: [pct] 0 to 100, [resetsAt] in Unix seconds when known. */
data class LimitWindow(val pct: Double, val resetsAt: Long? = null)

/** Claude Code's plan limit windows as its status line last reported them on one machine; [at] in ms. */
data class PlanLimits(val fiveHour: LimitWindow? = null, val sevenDay: LimitWindow? = null, val spend: LimitWindow? = null, val at: Long? = null) {
    val any get() = fiveHour != null || sevenDay != null || spend != null
}

/** One machine's `usage` answer, or [error] instead of the numbers when its read failed. */
data class MachineUsage(
    val machine: String = "", val at: String = "", val days: Int = 0, val since: String = "",
    val today: UsageBucket = UsageBucket(), val total: UsageBucket = UsageBucket(),
    val byDay: List<UsageRow> = emptyList(), val byAgent: List<UsageRow> = emptyList(), val byModel: List<UsageRow> = emptyList(),
    val byRepo: List<UsageRow> = emptyList(), val byWorktree: List<UsageRow> = emptyList(),
    val unpriced: List<String> = emptyList(), val limits: PlanLimits? = null, val error: String = "",
)

/** Where one bridge is with its answer. */
sealed class UsageState {
    data object Asking : UsageState()
    data class Answered(val usage: MachineUsage) : UsageState()
    /** It couldn't answer: offline, too old for usage, or its read failed. */
    data class Missing(val why: String) : UsageState()
}

/** A bridge in the list with its state, as the page shows it. */
data class MachineState(val name: String, val state: UsageState)

/** The plan limits of one account, and the machines reporting it (two signed in to one account report the same windows). */
data class Account(val machines: List<String>, val limits: PlanLimits)

/** Every machine's answer merged: what the Usage page draws. */
data class UsageTotals(
    val machines: List<MachineLine>, val today: UsageBucket, val total: UsageBucket,
    val byDay: List<UsageRow>, val byAgent: List<UsageRow>, val byModel: List<UsageRow>, val byRepo: List<UsageRow>, val byWorktree: List<UsageRow>,
    val unpriced: List<String>, val accounts: List<Account>, val counted: Int,
)

/** A machine's line in By machine: its own today and window, or why it isn't counted. */
data class MachineLine(val name: String, val today: UsageBucket?, val total: UsageBucket?, val why: String = "", val asking: Boolean = false)

/** One provider's plan: its agent's total, its models, and the plan limits when the agent reports them (Claude Code does). */
data class Plan(val agent: String, val label: String, val usage: UsageBucket, val models: List<UsageRow>, val accounts: List<Account>)

object Usage {
    /** What an agent id is called on the page; one the app doesn't know is shown as the bridge named it. */
    fun agentLabel(agent: String): String = when (agent) { "claude" -> "Claude"; "opencode" -> "OpenCode"; "agy" -> "agy"; else -> agent }

    /**
     * The usage split by provider: one plan per agent in By agent, with that agent's models under it.
     * Plan limits come from Claude Code's status line only, so they sit under `claude`.
     */
    fun plans(t: UsageTotals): List<Plan> = t.byAgent.map { a ->
        Plan(a.name, agentLabel(a.name), a.usage, t.byModel.filter { it.sub == a.name }, if (a.name == "claude") t.accounts else emptyList())
    }.let { list ->
        // Limits can be known for Claude on a machine whose window had no Claude tokens: keep that plan's card.
        if (t.accounts.isNotEmpty() && list.none { it.agent == "claude" }) listOf(Plan("claude", agentLabel("claude"), UsageBucket(), emptyList(), t.accounts)) + list else list
    }

    /** The windows the page offers, in days: today, a week, a month. */
    val WINDOWS = listOf(1 to "Today", 7 to "7 days", 30 to "30 days")
    const val DEFAULT_DAYS = 7

    /** The request: this machine's usage over [days] days (1 to 90). [force] reads the transcripts now. */
    fun summary(id: String, days: Int, force: Boolean = false): String =
        JSONObject().put("t", "usage.summary").put("id", id).put("days", days.coerceIn(1, 90)).put("force", force).toString()

    /** What [text] says about the request [id]: its `usage` answer, the bridge's `error` for it, or null when it is about something else. */
    fun answerOf(text: String, id: String): UsageState? {
        if (id.isEmpty() || !text.contains(id)) return null
        val m = try { JSONObject(text) } catch (e: Exception) { return null }
        if (m.opt("id")?.toString() != id) return null
        return when (m.optString("t")) {
            "usage" -> parse(m).let { if (it.error.isNotEmpty()) UsageState.Missing("Its usage couldn't be read: ${it.error}") else UsageState.Answered(it) }
            "error" -> UsageState.Missing(whyNot(m.optString("message")))
            else -> null
        }
    }

    /** A bridge's refusal in words: one without usage (an older bridge) says to update it. */
    fun whyNot(message: String): String =
        if (message.startsWith("unknown message")) "Its bridge is too old to report usage: update it." else message.ifEmpty { "The bridge refused." }

    fun parse(m: JSONObject): MachineUsage = MachineUsage(
        machine = m.optString("machine"), at = m.optString("at"), days = m.optInt("days"), since = m.optString("since"),
        today = bucket(m.optJSONObject("today")), total = bucket(m.optJSONObject("total")),
        byDay = rows(m.optJSONArray("byDay"), "day"), byAgent = rows(m.optJSONArray("byAgent"), "agent"),
        byModel = rows(m.optJSONArray("byModel"), "model", "agent"), byRepo = rows(m.optJSONArray("byRepo"), "repo"),
        byWorktree = rows(m.optJSONArray("byWorktree"), "worktree", "repo"),
        unpriced = m.optJSONArray("unpriced")?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String } }.orEmpty(),
        limits = m.optJSONObject("limits")?.let(::limits)?.takeIf { it.any },
        error = if (m.isNull("error")) "" else m.optString("error"),
    )

    private fun count(o: JSONObject, k: String): Long = o.optDouble(k).takeIf { it.isFinite() && it > 0 }?.roundToLong() ?: 0
    private fun bucket(o: JSONObject?): UsageBucket = if (o == null) UsageBucket() else UsageBucket(
        count(o, "input"), count(o, "output"), count(o, "cacheRead"), count(o, "cacheCreate"), count(o, "responses"),
        o.optDouble("costUsd").takeIf { it.isFinite() && it > 0 } ?: 0.0,
    )
    private fun rows(a: JSONArray?, name: String, sub: String? = null): List<UsageRow> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
            val n = o.optString(name).takeIf { it.isNotEmpty() && !o.isNull(name) } ?: return@mapNotNull null
            UsageRow(n, sub?.let { o.optString(it) }.orEmpty(), bucket(o))
        }
    }
    private fun window(o: JSONObject?): LimitWindow? {
        val pct = o?.optDouble("pct")?.takeIf { it.isFinite() } ?: return null
        return LimitWindow(pct.coerceIn(0.0, 100.0), o.optDouble("resetsAt").takeIf { it.isFinite() && it > 0 }?.toLong())
    }
    private fun limits(o: JSONObject) = PlanLimits(window(o.optJSONObject("fiveHour")), window(o.optJSONObject("sevenDay")), window(o.optJSONObject("spend")),
        o.optDouble("at").takeIf { it.isFinite() && it > 0 }?.toLong())

    /** Every machine merged: rows keyed by name (a model by agent and model, a worktree by its `<repo>/<folder>`), biggest cost first; days oldest first. */
    fun merge(machines: List<MachineState>): UsageTotals {
        val answered = machines.mapNotNull { m -> (m.state as? UsageState.Answered)?.let { m.name to it.usage } }
        fun combine(pick: (MachineUsage) -> List<UsageRow>, byDay: Boolean = false): List<UsageRow> {
            val out = LinkedHashMap<Pair<String, String>, UsageRow>()
            for ((name, u) in answered) for (r in pick(u)) {
                val k = r.name to r.sub
                val was = out[k]
                out[k] = if (was == null) r.copy(machines = listOf(name)) else was.copy(usage = was.usage + r.usage, machines = (was.machines + name).distinct())
            }
            return if (byDay) out.values.sortedBy { it.name } else out.values.sortedWith(compareByDescending<UsageRow> { it.usage.costUsd }.thenByDescending { it.usage.tokens })
        }
        val lines = machines.map { m ->
            when (val s = m.state) {
                is UsageState.Answered -> MachineLine(m.name, s.usage.today, s.usage.total)
                is UsageState.Missing -> MachineLine(m.name, null, null, s.why)
                UsageState.Asking -> MachineLine(m.name, null, null, asking = true)
            }
        }
        return UsageTotals(
            machines = lines,
            today = answered.fold(UsageBucket()) { s, (_, u) -> s + u.today },
            total = answered.fold(UsageBucket()) { s, (_, u) -> s + u.total },
            byDay = combine({ it.byDay }, byDay = true), byAgent = combine({ it.byAgent }), byModel = combine({ it.byModel }),
            byRepo = combine({ it.byRepo }), byWorktree = combine({ it.byWorktree }),
            unpriced = answered.flatMap { it.second.unpriced }.distinct().sorted(),
            accounts = accounts(answered.mapNotNull { (n, u) -> u.limits?.let { n to it } }),
            counted = answered.size,
        )
    }

    /**
     * The plan limits, one entry per account. A bridge reports the account its Claude Code last
     * ran as; machines signed in to the same account report the same windows (the same rounded
     * percentages and reset times), so those show once, naming every machine; the newest [PlanLimits.at] is kept.
     */
    fun accounts(limits: List<Pair<String, PlanLimits>>): List<Account> {
        val out = LinkedHashMap<List<Any?>, Account>()
        for ((name, l) in limits) {
            if (!l.any) continue
            val sig = listOf(l.fiveHour, l.sevenDay, l.spend).map { w -> w?.let { it.pct.roundToInt() to it.resetsAt } }
            val was = out[sig]
            out[sig] = if (was == null) Account(listOf(name), l)
            else Account(was.machines + name, if ((l.at ?: 0) > (was.limits.at ?: 0)) l else was.limits)
        }
        return out.values.toList()
    }

    /** One worktree (`<repo>/<folder>`) on each machine that has it in its list, and their sum. */
    fun worktree(machines: List<MachineState>, worktree: String): Pair<List<UsageRow>, UsageBucket> {
        val per = machines.mapNotNull { m ->
            val u = (m.state as? UsageState.Answered)?.usage ?: return@mapNotNull null
            u.byWorktree.firstOrNull { it.name == worktree }?.let { UsageRow(m.name, "", it.usage, listOf(m.name)) }
        }
        return per to per.fold(UsageBucket()) { s, r -> s + r.usage }
    }

    /** 980 → "980", 12_300 → "12k", 3_400_000 → "3.4M". */
    fun tokens(n: Long): String = when {
        n >= 1_000_000_000 -> "%.1fB".format(java.util.Locale.ROOT, n / 1e9)
        n >= 1_000_000 -> "%.1fM".format(java.util.Locale.ROOT, n / 1e6)
        n >= 10_000 -> "${(n / 1e3).roundToLong()}k"
        n >= 1_000 -> "%.1fk".format(java.util.Locale.ROOT, n / 1e3)
        else -> n.toString()
    }

    /** "$2.10"; under a cent "<$0.01"; nothing "$0"; from $100 whole dollars. */
    fun cost(usd: Double): String = when {
        usd <= 0.0 -> "$0"
        usd < 0.01 -> "<$0.01"
        usd < 100 -> "$" + "%.2f".format(java.util.Locale.ROOT, usd)
        else -> "$" + "%,d".format(java.util.Locale.ROOT, usd.roundToLong())
    }

    /** 0.923 → "92%", null → "–". */
    fun rate(r: Double?): String = r?.let { "${(it * 100).roundToInt()}%" } ?: "–"

    /** One line under a row: its tokens, how much was cached, its responses. */
    fun detail(b: UsageBucket): String = listOfNotNull("${tokens(b.tokens)} tokens", b.hitRate?.let { "${rate(it)} cached" }, "${b.responses} responses").joinToString(" · ")

    /** "resets in 42 min", "resets in 3 h 5 min", "resets in 4 days"; "" when it isn't known. [now] in ms. */
    fun resets(resetsAt: Long?, now: Long): String {
        val s = (resetsAt ?: return "") - now / 1000
        return when {
            s <= 0 -> "resets now"
            s < 3600 -> "resets in ${(s + 59) / 60} min"
            s < 36 * 3600 -> "resets in ${s / 3600} h ${(s % 3600) / 60} min"
            else -> "resets in ${(s + 43_200) / 86_400} days"
        }
    }

    /** "as of 5 min ago" for when a status line last reported the limits; "" when it didn't say. */
    fun asOf(at: Long?, now: Long): String {
        val s = ((now - (at ?: return "")) / 1000).coerceAtLeast(0)
        return "as of " + when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 48 * 3600 -> "${s / 3600} h ago"
            else -> "${s / 86_400} days ago"
        }
    }

    /** A worktree's `<repo>/<folder>`, as the bridge names it. */
    fun worktreeOf(repo: String, folder: String) = "$repo/$folder"
}
