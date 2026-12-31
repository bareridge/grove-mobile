package com.jjrpf.grovemobile.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** What the Usage page shows: every machine's usage, or one worktree's ([worktree] is its `<repo>/<folder>`). */
data class UsageFocus(val worktree: String? = null, val title: String? = null)

/** Opens the Usage page from anywhere under AppRoot (a worktree's sheet), or null where it can't be opened. */
internal val LocalOpenUsage = compositionLocalOf<((UsageFocus) -> Unit)?> { null }

/** How many worktrees By worktree lists before "Show all". */
private const val WORKTREES_SHOWN = 12

/**
 * The Usage page: tokens, cache hits, estimated cost and plan limits from every bridge in the
 * list, today and over a window, by machine, agent, model, repo and worktree. Each bridge answers
 * for its own machine (`usage.summary`); the page adds them up ([Usage.merge]).
 */
@Composable
fun UsageScreen(model: AppModel, focus: UsageFocus, embedded: Boolean = false, onBack: () -> Unit) {
    // A worktree tapped on the page opens over it; Back goes back to the page, then out.
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val worktree = picked ?: focus.worktree
    val title = if (picked != null) picked!!.substringAfter('/') else focus.title
    val back: () -> Unit = { if (picked != null) { picked = null } else onBack() }
    BackHandler(onBack = back)
    val bridges by model.bridges.collectAsState()
    val clients = bridges.map { model.client(it) }
    var days by rememberSaveable { mutableIntStateOf(Usage.DEFAULT_DAYS) }
    var allWorktrees by rememberSaveable { mutableStateOf(false) }
    var now by androidx.compose.runtime.remember { mutableStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { now = System.currentTimeMillis(); delay(30_000) } } }

    val conns = clients.map { it.conn.collectAsState() }
    val states = clients.map { it.usage.collectAsState() }
    // Ask every machine that is online when the page opens, the window changes, or a machine comes (back).
    val online = conns.map { it.value == Conn.Online }
    LaunchedEffect(days, online) { clients.forEachIndexed { i, c -> if (online[i]) c.askUsage(days) } }
    val machines = clients.mapIndexed { i, c -> MachineState(c.bridge.name, stateOf(conns[i], states[i])) }
    val totals = Usage.merge(machines)

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        // In the bottom bar the page has no Back of its own, except out of a worktree opened on it.
        LargeHeader(title ?: own("Usage"), note = if (worktree != null) "Usage" else null) { if (!embedded || picked != null) ToolButton("Back", back) { Icon(IconKind.Back, OnBg) } }
        FilterRow(Usage.WINDOWS.map { (d, label) -> d.toString() to label }, days.toString()) { days = it.toInt() }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (embedded) 110.dp else 32.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (bridges.isEmpty()) {
                item { EmptyNote("Add a bridge first: each machine reports its own usage.") }
                return@LazyColumn
            }
            if (worktree != null) worktreePage(worktree, machines, days)
            else everything(totals, days, now, allWorktrees, onAll = { allWorktrees = true }, onWorktree = { r -> picked = r.name })
            item {
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.Center) {
                    LinkButton("Refresh") { clients.forEachIndexed { i, c -> if (online[i]) c.askUsage(days, force = true) } }
                }
            }
            item {
                Text(
                    "Costs are estimates at the API's list prices: a subscription isn't billed per token. Days are UTC days on every machine.",
                    color = Quiet, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** A machine's state as the page shows it: offline beats an old answer, and a machine still connecting is being asked. */
private fun stateOf(conn: State<Conn>, usage: State<UsageState?>): UsageState = when (val c = conn.value) {
    is Conn.Offline -> UsageState.Missing("Offline: ${c.why}")
    Conn.Connecting -> UsageState.Asking
    Conn.Online -> usage.value ?: UsageState.Asking
}

private fun windowWord(days: Int) = if (days == 1) "today" else "the last $days days"

private fun LazyListScope.everything(t: UsageTotals, days: Int, now: Long, allWorktrees: Boolean, onAll: () -> Unit, onWorktree: (UsageRow) -> Unit) {
    item { SummaryCard(t, days) }
    if (t.unpriced.isNotEmpty()) item { Note("No known price for ${t.unpriced.joinToString(", ")}: their tokens are counted, their cost is left out.") }

    item { GroupHeader("By machine") }
    item {
        GroupCard {
            t.machines.forEachIndexed { i, m ->
                if (i > 0) RowDivider(16.dp)
                val b = m.total
                UsageLine(m.name, if (b != null) Usage.cost(b.costUsd) else "", when {
                    m.asking -> "Asking…"
                    b == null -> m.why
                    days == 1 -> Usage.detail(b)
                    else -> "${Usage.detail(b)}\nToday ${Usage.cost(m.today?.costUsd ?: 0.0)} · ${Usage.tokens(m.today?.tokens ?: 0)} tokens"
                }, bad = b == null && !m.asking)
            }
        }
    }
    if (t.counted == 0) return

    if (days > 1 && t.byDay.isNotEmpty()) {
        item { GroupHeader("By day") }
        item {
            val top = t.byDay.maxOf { it.usage.costUsd }.takeIf { it > 0 }
            GroupCard { t.byDay.asReversed().forEachIndexed { i, r -> if (i > 0) RowDivider(16.dp); DayLine(r, top) } }
        }
    }
    plans(t, days, now)
    breakdown("By repo", t.byRepo)
    if (t.byWorktree.isNotEmpty()) {
        val shown = if (allWorktrees) t.byWorktree else t.byWorktree.take(WORKTREES_SHOWN)
        item { GroupHeader("By worktree") }
        item {
            GroupCard {
                shown.forEachIndexed { i, r ->
                    if (i > 0) RowDivider(16.dp)
                    UsageLine(r.name, Usage.cost(r.usage.costUsd), Usage.detail(r.usage) + machinesNote(r.machines, t), onClick = { onWorktree(r) })
                }
            }
        }
        if (shown.size < t.byWorktree.size) item { LinkButton("Show all ${t.byWorktree.size}", onAll) }
    }
}

/** One card per provider (Claude, OpenCode, …): its own total, its plans when it has several, plan limits where it reports them, and its models. */
private fun LazyListScope.plans(t: UsageTotals, days: Int, now: Long) {
    val plans = Usage.plans(t)
    plans.forEach { p ->
        item { GroupHeader(p.label) }
        item {
            GroupCard {
                UsageLine(p.label, Usage.cost(p.usage.costUsd), Usage.detail(p.usage))
                p.split.forEach { s -> RowDivider(16.dp); PlanLines(s, t, days, now) }
                p.unsplit?.let { r -> RowDivider(16.dp); UsageLine("Not split by plan", Usage.cost(r.usage.costUsd), Usage.detail(r.usage) + machinesNote(r.machines, t)) }
                p.lone?.let { RowDivider(16.dp); LoneLimits(it, t, now) }
                p.accounts.forEach { a -> RowDivider(16.dp); AccountLimits(a, now) }
                // Under the plans a model's row would read as one more plan.
                if (p.split.isNotEmpty() && p.models.isNotEmpty()) { RowDivider(16.dp); Text("Models, all plans", color = Quiet, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, top = 12.dp)) }
                p.models.forEachIndexed { i, r -> if (i > 0 || p.split.isEmpty()) RowDivider(16.dp); UsageLine(r.name, Usage.cost(r.usage.costUsd), Usage.detail(r.usage)) }
            }
        }
    }
    if (plans.none { p -> p.accounts.isNotEmpty() || (p.agent == "claude" && (p.lone != null || p.split.any { it.windows.isNotEmpty() })) }) item { Note("Plan limits show once Claude Code's status line runs on a machine (bun scripts/install-statusline.ts there).") }
}

/** "· on Desk" when more than one machine is counted. */
private fun machinesNote(machines: List<String>, t: UsageTotals) = if (t.counted > 1) " · on ${machines.joinToString(" + ")}" else ""

private fun LazyListScope.breakdown(title: String, rows: List<UsageRow>) {
    if (rows.isEmpty()) return
    item { GroupHeader(title) }
    item {
        GroupCard {
            rows.forEachIndexed { i, r ->
                if (i > 0) RowDivider(16.dp)
                UsageLine(r.name, Usage.cost(r.usage.costUsd), listOfNotNull(r.sub.takeIf { it.isNotEmpty() }, Usage.detail(r.usage)).joinToString(" · "))
            }
        }
    }
}

private fun LazyListScope.worktreePage(worktree: String, machines: List<MachineState>, days: Int) {
    val (per, sum) = Usage.worktree(machines, worktree)
    val asking = machines.any { it.state == UsageState.Asking }
    item { Text(worktree, color = Quiet, fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp)) }
    if (per.isEmpty()) {
        item {
            Note(
                if (asking) "Asking the machines…"
                else "No usage recorded for it ${windowWord(days)}. Each machine lists its 50 busiest worktrees, and only agents that record tokens (Claude Code, OpenCode, Antigravity) are counted.",
            )
        }
    } else {
        item {
            GroupCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(Usage.cost(sum.costUsd), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = OnBg)
                    Text("estimated, ${windowWord(days)}", color = Quiet, fontSize = 13.sp)
                    Stats(sum)
                }
            }
        }
        item { GroupHeader("By machine") }
        item { GroupCard { per.forEachIndexed { i, r -> if (i > 0) RowDivider(16.dp); UsageLine(r.name, Usage.cost(r.usage.costUsd), Usage.detail(r.usage)) } } }
    }
    machines.filter { it.state is UsageState.Missing }.forEach { m -> item { Note("${m.name} isn't counted: ${(m.state as UsageState.Missing).why}", bad = true) } }
}

@Composable
private fun SummaryCard(t: UsageTotals, days: Int) {
    GroupCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(Usage.cost(t.total.costUsd), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = OnBg)
            Text(
                "estimated, ${windowWord(days)}" + if (t.machines.size > 1) " · ${t.counted} of ${t.machines.size} machines" else "",
                color = Quiet, fontSize = 13.sp,
            )
            Stats(t.total)
            if (days > 1) Text("Today ${Usage.cost(t.today.costUsd)} · ${Usage.tokens(t.today.tokens)} tokens · ${Usage.rate(t.today.hitRate)} cached", color = Quiet, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
private fun Stats(b: UsageBucket) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Stat(Usage.tokens(b.tokens), "tokens")
        Stat(Usage.rate(b.hitRate), "cache hits")
        Stat(b.responses.toString(), "responses")
    }
    Text("In ${Usage.tokens(b.input)} · out ${Usage.tokens(b.output)} · cache read ${Usage.tokens(b.cacheRead)} · written ${Usage.tokens(b.cacheCreate)}", color = Quiet, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun Stat(value: String, label: String) = Column {
    Text(value, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OnBg)
    Text(label, color = Quiet, fontSize = 12.sp)
}

@Composable
private fun AccountLimits(a: Account, now: Long) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(listOfNotNull(a.machines.joinToString(" + "), Usage.asOf(a.limits.at, now).takeIf { it.isNotEmpty() }).joinToString(" · "), color = Quiet, fontSize = 13.sp)
        a.limits.fiveHour?.let { LimitBar(Usage.windowLabel("fiveHour"), it, now) }
        a.limits.sevenDay?.let { LimitBar(Usage.windowLabel("sevenDay"), it, now) }
        a.limits.spend?.let { LimitBar(Usage.windowLabel("spend"), it, now) }
    }
}

/** One plan of an agent used on several: its name and cost, its tokens, and its own limit bars. */
@Composable
private fun PlanLines(p: PlanUsage, t: UsageTotals, days: Int, now: Long) {
    UsageLine(p.name, Usage.cost(p.usage.costUsd), Usage.detail(p.usage) + machinesNote(p.machines, t) +
        if (days > 1) "\nToday ${Usage.cost(p.today.costUsd)} · ${Usage.tokens(p.today.tokens)} tokens" else "")
    if (p.windows.isEmpty()) return
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Usage.asOf(p.at, now).takeIf { it.isNotEmpty() }?.let { Text("Limits $it", color = Quiet, fontSize = 13.sp) }
        p.windows.forEach { w -> LimitBar(Usage.windowLabel(w.id), w.window, now, plan = p.name) }
    }
}

/** The limits of an agent's only plan: its bars, under no name. */
@Composable
private fun LoneLimits(p: PlanUsage, t: UsageTotals, now: Long) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val head = listOfNotNull(p.machines.joinToString(" + ").takeIf { t.counted > 1 }, Usage.asOf(p.at, now).takeIf { it.isNotEmpty() })
        if (head.isNotEmpty()) Text("Limits " + head.joinToString(" · "), color = Quiet, fontSize = 13.sp)
        p.windows.forEach { w -> LimitBar(Usage.windowLabel(w.id), w.window, now) }
    }
}

@Composable
private fun LimitBar(label: String, w: LimitWindow, now: Long, plan: String? = null) {
    val pct = w.pct.toInt()
    val tone: Color = when { pct >= 90 -> Bad; pct >= 70 -> Warn; else -> Accent }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = OnBg, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(listOf("$pct%", Usage.resets(w.resetsAt, now)).filter { it.isNotEmpty() }.joinToString(" · "), color = Quiet, fontSize = 13.sp)
    }
    LinearProgressIndicator(progress = { (w.pct / 100).toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = listOfNotNull(plan, "$label limit").joinToString(" "); stateDescription = "$pct%" }, color = tone, trackColor = Panel2)
}

@Composable
private fun DayLine(r: UsageRow, top: Double?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(r.name, color = OnBg, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text(Usage.cost(r.usage.costUsd), color = OnBg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        if (top != null) LinearProgressIndicator(progress = { (r.usage.costUsd / top).toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).semantics { contentDescription = "${r.name} usage"; stateDescription = Usage.cost(r.usage.costUsd) }, color = Accent, trackColor = Panel2)
        Text(Usage.detail(r.usage), color = Quiet, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun UsageLine(name: String, value: String, sub: String, bad: Boolean = false, onClick: (() -> Unit)? = null) {
    val buzz = rememberBuzz()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .let { m -> if (onClick != null) m.clickable(role = Role.Button) { buzz(); onClick() } else m }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, color = OnBg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, color = if (bad) Bad else Quiet, fontSize = 13.sp)
        }
        if (value.isNotEmpty()) Text(value, color = OnBg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp))
        if (onClick != null) Text("›", color = Quiet, fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp))
    }
}
