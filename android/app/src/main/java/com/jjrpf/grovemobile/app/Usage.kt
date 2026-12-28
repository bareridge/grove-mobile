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

/** One window of a plan's limits under the bridge's [id]: `fiveHour`, `sevenDay` and `spend` for Claude Code, agy's own bucket ids for Antigravity. */
data class NamedWindow(val id: String, val window: LimitWindow)

/**
 * One plan of an agent (a `byAccount` entry): [account] is the key, with [agent]; [name] is what to
 * show. Its own tokens over the window and [today], and its limit windows where known, as old as [at] (ms).
 */
data class PlanUsage(
    val agent: String, val account: String, val name: String,
    val usage: UsageBucket = UsageBucket(), val today: UsageBucket = UsageBucket(),
    val windows: List<NamedWindow> = emptyList(), val at: Long? = null, val machines: List<String> = emptyList(),
)

/** One machine's `usage` answer, or [error] instead of the numbers when its read failed. */
data class MachineUsage(
    val machine: String = "", val at: String = "", val days: Int = 0, val since: String = "",
    val today: UsageBucket = UsageBucket(), val total: UsageBucket = UsageBucket(),
    val byDay: List<UsageRow> = emptyList(), val byAgent: List<UsageRow> = emptyList(), val byModel: List<UsageRow> = emptyList(),
    val byRepo: List<UsageRow> = emptyList(), val byWorktree: List<UsageRow> = emptyList(),
    val unpriced: List<String> = emptyList(), val limits: PlanLimits? = null, val error: String = "",
    val byAccount: List<PlanUsage> = emptyList(),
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
    /** The plans of each agent some machine split, the same plan on several machines added up. */
    val byAccount: List<PlanUsage> = emptyList(),
    /** By agent id: what machines that didn't split a split agent used of it. */
    val unsplit: Map<String, UsageRow> = emptyMap(),
    /** Claude's limits as machines' status lines read them that no plan carries: what the Claude card draws by account. */
    val uncovered: List<Account> = emptyList(),
)

/** A machine's line in By machine: its own today and window, or why it isn't counted. */
data class MachineLine(val name: String, val today: UsageBucket?, val total: UsageBucket?, val why: String = "", val asking: Boolean = false)

/**
 * One provider's card: its agent's total, its models, and the plan limits when the agent reports them
 * (Claude Code does). Used on more than one plan, [split] holds each with its own numbers and limits and
 * [unsplit] what couldn't be put to a plan. [lone] is the only plan, when it has limits of its own: they
 * are drawn without a name. [accounts] are the limits no plan carries.
 */
data class Plan(
    val agent: String, val label: String, val usage: UsageBucket, val models: List<UsageRow>, val accounts: List<Account>,
    val split: List<PlanUsage> = emptyList(), val unsplit: UsageRow? = null, val lone: PlanUsage? = null,
)

object Usage {
    /** What an agent id is called on the page; one the app doesn't know is shown as the bridge named it. */
    fun agentLabel(agent: String): String = when (agent) { "claude" -> "Claude"; "opencode" -> "OpenCode"; "agy" -> "Antigravity"; else -> agent }

    /**
     * The usage split by provider: one card per agent in By agent, with that agent's models under it,
     * and each of its plans when there is more than one. Claude's limits come from its status line, so
     * they sit under `claude`.
     */
    fun plans(t: UsageTotals): List<Plan> {
        // An agent with plans but no row in By agent gets its card too, with the plans added up.
        val unlisted = t.byAccount.groupBy { it.agent }.filterKeys { agent -> t.byAgent.none { it.name == agent } }
            .map { (agent, plans) -> UsageRow(agent, "", plans.fold(UsageBucket()) { s, p -> s + p.usage }) }
        val rows = t.byAgent + unlisted
        // Limits can be known for Claude on a machine whose window had no Claude tokens: keep that card.
        val idle = if (t.accounts.isNotEmpty() && rows.none { it.name == "claude" }) listOf(UsageRow("claude")) else emptyList()
        return (idle + rows).map { a ->
            val mine = t.byAccount.filter { it.agent == a.name }
            // One plan is the agent's total again: no plan is named then, only its limits drawn.
            val split = mine.takeIf { it.size > 1 }.orEmpty()
            Plan(
                a.name, agentLabel(a.name), a.usage, t.byModel.filter { it.sub == a.name },
                if (a.name == "claude") t.uncovered else emptyList(),
                split, t.unsplit[a.name].takeIf { split.isNotEmpty() }, mine.singleOrNull()?.takeIf { it.windows.isNotEmpty() },
            )
        }
    }

    /** A plan limit window in words; one the app doesn't know (agy's buckets) is shown as the bridge named it. */
    fun windowLabel(id: String): String = when (id) { "fiveHour" -> "5-hour"; "sevenDay" -> "Weekly"; "spend" -> "Spend"; else -> id }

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
        byAccount = accountRows(m.optJSONArray("byAccount")),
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
    private fun accountRows(a: JSONArray?): List<PlanUsage> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
            val agent = text(o, "agent") ?: return@mapNotNull null
            val account = text(o, "account") ?: return@mapNotNull null
            val limits = o.optJSONObject("limits")
            val list = limits?.optJSONArray("windows")
            val windows = if (list == null) emptyList() else (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { w ->
                val id = text(w, "id") ?: return@mapNotNull null
                window(w)?.let { NamedWindow(id, it) }
            }
            PlanUsage(agent, account, text(o, "name") ?: account, bucket(o), bucket(o.optJSONObject("today")), windows, limits?.let(::at))
        }
    }
    private fun text(o: JSONObject, k: String): String? = o.optString(k).takeIf { it.isNotEmpty() && !o.isNull(k) }
    private fun at(o: JSONObject): Long? = o.optDouble("at").takeIf { it.isFinite() && it > 0 }?.toLong()

    private fun window(o: JSONObject?): LimitWindow? {
        val pct = o?.optDouble("pct")?.takeIf { it.isFinite() } ?: return null
        return LimitWindow(pct.coerceIn(0.0, 100.0), o.optDouble("resetsAt").takeIf { it.isFinite() && it > 0 }?.toLong())
    }
    private fun limits(o: JSONObject) = PlanLimits(window(o.optJSONObject("fiveHour")), window(o.optJSONObject("sevenDay")), window(o.optJSONObject("spend")), at(o))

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
        val plans = plansOf(answered).toMutableList()
        // A status line's reading that is also a plan's is drawn with the plan, once.
        val uncovered = ArrayList<Pair<String, PlanLimits>>()
        for ((name, u) in answered) {
            val read = u.limits ?: continue
            // The machine's own plans first: another machine may have read the same account later.
            val own = u.byAccount.firstOrNull { it.agent == "claude" && sameAccount(planLimits(it), read) }
            val i = plans.indexOfFirst { it.agent == "claude" && if (own != null) it.account == own.account else sameAccount(planLimits(it), read) }
            if (i < 0) uncovered.add(name to read) else plans[i] = filled(plans[i], read)
        }
        val split = plans.groupingBy { it.agent }.eachCount().filterValues { it > 1 }.keys
        val unsplit = split.mapNotNull { agent ->
            val rows = answered.filter { (_, u) -> u.byAccount.none { it.agent == agent } }
                .mapNotNull { (n, u) -> u.byAgent.firstOrNull { it.name == agent }?.let { n to it.usage } }
            if (rows.isEmpty()) null else agent to UsageRow(agent, "", rows.fold(UsageBucket()) { s, r -> s + r.second }, rows.map { it.first })
        }.toMap()
        return UsageTotals(
            machines = lines,
            today = answered.fold(UsageBucket()) { s, (_, u) -> s + u.today },
            total = answered.fold(UsageBucket()) { s, (_, u) -> s + u.total },
            byDay = combine({ it.byDay }, byDay = true), byAgent = combine({ it.byAgent }), byModel = combine({ it.byModel }),
            byRepo = combine({ it.byRepo }), byWorktree = combine({ it.byWorktree }),
            unpriced = answered.flatMap { it.second.unpriced }.distinct().sorted(),
            accounts = accounts(answered.mapNotNull { (n, u) -> u.limits?.let { n to it } }),
            counted = answered.size,
            byAccount = plans, unsplit = unsplit, uncovered = accounts(uncovered),
        )
    }

    /** Every machine's plans, one per agent and account: counts added up, the limits reported last kept. By agent, most tokens first. */
    private fun plansOf(answered: List<Pair<String, MachineUsage>>): List<PlanUsage> {
        val out = LinkedHashMap<Pair<String, String>, PlanUsage>()
        for ((name, u) in answered) for (p in u.byAccount) {
            val k = p.agent to p.account
            val was = out[k]
            out[k] = if (was == null) p.copy(machines = listOf(name)) else {
                val newer = if (p.windows.isNotEmpty() && (was.windows.isEmpty() || (p.at ?: 0) > (was.at ?: 0))) p else was
                was.copy(usage = was.usage + p.usage, today = was.today + p.today, windows = newer.windows, at = newer.at, machines = (was.machines + name).distinct())
            }
        }
        return out.values.sortedWith(compareBy<PlanUsage> { it.agent }.thenByDescending { it.usage.tokens })
    }

    private fun planLimits(p: PlanUsage): PlanLimits {
        fun of(id: String) = p.windows.firstOrNull { it.id == id }?.window
        return PlanLimits(of("fiveHour"), of("sevenDay"), of("spend"), p.at)
    }

    /**
     * Whether two readings are one account's: every window both have shows the same rounded percentage
     * and reset time. When one has windows the other lacks, a shared reset time is needed to say so.
     */
    private fun sameAccount(a: PlanLimits, b: PlanLimits): Boolean {
        val pairs = listOf(a.fiveHour to b.fiveHour, a.sevenDay to b.sevenDay, a.spend to b.spend)
        val shared = pairs.mapNotNull { (x, y) -> if (x != null && y != null) x to y else null }
        if (shared.isEmpty() || shared.any { (x, y) -> x.pct.roundToInt() != y.pct.roundToInt() || x.resetsAt != y.resetsAt }) return false
        return pairs.all { (x, y) -> (x == null) == (y == null) } || shared.any { (x, _) -> x.resetsAt != null }
    }

    /** [p] with the windows [l], a reading of the same account, has and it lacks. */
    private fun filled(p: PlanUsage, l: PlanLimits): PlanUsage {
        val order = listOf("fiveHour", "sevenDay", "spend")
        val more = order.zip(listOf(l.fiveHour, l.sevenDay, l.spend))
            .mapNotNull { (id, w) -> w?.takeIf { p.windows.none { it.id == id } }?.let { NamedWindow(id, it) } }
        return if (more.isEmpty()) p else p.copy(windows = (p.windows + more).sortedBy { order.indexOf(it.id) })
    }

    /**
     * The plan limits, one entry per account. A bridge reports the account its Claude Code last
     * ran as; machines signed in to the same account report the same windows (the same rounded
     * percentages and reset times), so those show once, naming every machine; the newest reading is
     * kept, with any window only the other one has.
     */
    fun accounts(limits: List<Pair<String, PlanLimits>>): List<Account> {
        val out = ArrayList<Account>()
        for ((name, l) in limits) {
            if (!l.any) continue
            val i = out.indexOfFirst { sameAccount(it.limits, l) }
            if (i < 0) { out.add(Account(listOf(name), l)); continue }
            val was = out[i]
            val (new, old) = if ((l.at ?: 0) > (was.limits.at ?: 0)) l to was.limits else was.limits to l
            out[i] = Account(was.machines + name, PlanLimits(new.fiveHour ?: old.fiveHour, new.sevenDay ?: old.sevenDay, new.spend ?: old.spend, new.at))
        }
        return out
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
