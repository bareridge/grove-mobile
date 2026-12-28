package com.jjrpf.grovemobile.app

// Who is listed where on a Grove page, and what an agent's sheet offers (#106), in plain Kotlin
// so the JVM tests cover it. The order of the groups and what a worktree's group is stay in
// Board.kt; this adds Pinned, which holds a pinned agent's worktree (not a second row for the
// agent) and the pinned agents that have none.

// ---- A worktree's agents ----

/** The agent panes of a worktree's [panes] that are pinned. */
fun pinnedAgents(bridgeId: String, panes: List<Pane>, book: AgentBook): List<Pane> =
    panes.filter { it.agent.isNotEmpty() && book.pinned(bridgeId, it) }

/** The agent a worktree's sheet names and pins, of the worktree's [panes]: the pinned one, else the most urgent. Null with no agent. */
fun sheetAgent(bridgeId: String, panes: List<Pane>, book: AgentBook): Pane? =
    urgentPane(pinnedAgents(bridgeId, panes, book)) ?: urgentPane(panes.filter { it.agent.isNotEmpty() })

/** The name this phone gave the agent of a worktree's [panes], or null. */
fun worktreeName(bridgeId: String, panes: List<Pane>, book: AgentBook): String? =
    sheetAgent(bridgeId, panes, book)?.let { book.nameOf(bridgeId, it) }

/** Pins the sheet's agent, or unpins every pinned agent of the worktree (else one left pinned would keep the row in Pinned). */
fun togglePin(bridgeId: String, panes: List<Pane>, book: AgentBook): AgentBook {
    val pinned = pinnedAgents(bridgeId, panes, book)
    if (pinned.isNotEmpty()) return pinned.fold(book) { b, p -> b.withPin(bridgeId, p, false) }
    return sheetAgent(bridgeId, panes, book)?.let { book.withPin(bridgeId, it, true) } ?: book
}

/** The worktree a pane is in, or null. */
fun rowOf(rows: List<Row>, panes: List<Pane>, paneId: String): Row? = rows.firstOrNull { r -> panesOf(r, panes).any { it.id == paneId } }

// ---- Who is listed where ----

/**
 * A page's lists. [pinned] are worktrees with a pinned agent, each epic branch followed by its steps;
 * [pinnedPanes] pinned agents in no worktree; [groups] every other worktree; [agents] and [terminals] the
 * other panes in no worktree. A worktree or pane is in one of them at most.
 */
data class BoardList<R, P>(
    val pinned: List<R>,
    val pinnedPanes: List<P>,
    val groups: List<Pair<String, List<R>>>,
    val agents: List<P>,
    val terminals: List<P>,
) {
    val hasPinned: Boolean get() = pinned.isNotEmpty() || pinnedPanes.isNotEmpty()
    val isEmpty: Boolean get() = !hasPinned && groups.isEmpty() && agents.isEmpty() && terminals.isEmpty()
}

/**
 * One bridge's lists. The filter chips don't hide what is pinned; the search does. A pinned branch takes its
 * epic's steps with it (those the filter and search show), and a pinned step leaves its branch for Pinned.
 */
fun boardList(bridgeId: String, rows: List<Row>, panes: List<Pane>, book: AgentBook, filter: String, query: String): BoardList<Row, Pane> {
    // A worktree is also found by what its pinned agent is found by, and by the name given to its agent.
    val found = { r: Row ->
        matchesQuery(r, query) || panesOf(r, panes).any {
            it.agent.isNotEmpty() && (book.pinned(bridgeId, it) || book.nameOf(bridgeId, it) != null) && paneMatches(it, book.label(bridgeId, it), query)
        }
    }
    val pinnedRows = rows.filter { pinnedAgents(bridgeId, panesOf(it, panes), book).isNotEmpty() && found(it) }
    val pinnedIds = pinnedRows.map { it.id }.toSet()
    val steps = rows.filter { r -> r.id !in pinnedIds && matchesFilter(r, filter) && found(r) && nestedUnder(r, pinnedRows) }
    val sectionIds = pinnedIds + steps.map { it.id }
    val (top, under) = nestEpicSteps(rows.filter { it.id in sectionIds })
    val pinned = top.flatMap { listOf(it) + under[it.id].orEmpty() }

    val claimed = rows.flatMap { panesOf(it, panes) }.map { it.id }.toSet()
    val free = panes.filter { it.id !in claimed && paneMatches(it, book.label(bridgeId, it), query) }
    val (pinnedPanes, loose) = free.partition { it.agent.isNotEmpty() && book.pinned(bridgeId, it) }
    val all = filter == "all"
    return BoardList(
        pinned, pinnedPanes,
        groupRows(rows.filter { it.id !in sectionIds }, filter, query, found),
        if (all) loose.filter { it.agent.isNotEmpty() } else emptyList(),
        if (all && query.isNotBlank()) loose.filter { it.agent.isEmpty() } else emptyList(),
    )
}

/** Whether [r] is drawn as a step under an integration branch's row of [list]. */
fun nestedUnder(r: Row, list: List<Row>): Boolean =
    r.base.isNotEmpty() && !r.epicBranch && list.any { it.epicBranch && it.branch == r.base && it.repo == r.repo && it.grove == r.grove }

/**
 * Which header holds Prune: Done's, else Reviewed's, else Pinned's when every finished worktree is pinned (so
 * pinning one never takes Prune away). Null when nothing is finished.
 */
fun pruneHeader(groups: List<String>, pinned: List<Row>): String? = when {
    "done" in groups -> "done"
    "reviewed" in groups -> "reviewed"
    pinned.any { groveGroup(it) == "done" || groveGroup(it) == "reviewed" } -> "pinned"
    else -> null
}

// ---- What the sheet offers ----

enum class SheetItemKind { Action, HandOver, Epic, Share, Usage, Serve, Continue, Rename, Pin, Unpin }

/** One entry of a sheet's menu; [action] is the worktree action of a [SheetItemKind.Action]. */
data class SheetItem(val kind: SheetItemKind, val action: RowAction? = null)

/** What this phone, the bridge and the row's grove have, of what the menu can offer. */
data class SheetFeatures(
    val epics: Boolean = false,
    val handOver: Boolean = false,
    val share: Boolean = false,
    val usage: Boolean = false,
    val preview: Boolean = false,
    val handoff: Boolean = false,
)

/**
 * The menu of an agent's sheet, in order. With a worktree [row], that worktree's whole menu; with none, only
 * what needs no worktree. [panes] are the worktree's (or the agent's own pane); rename and pin need an agent.
 */
fun sheetItems(bridgeId: String, row: Row?, panes: List<Pane>, book: AgentBook, on: SheetFeatures = SheetFeatures()): List<SheetItem> = buildList {
    if (row != null) {
        val hasPane = panes.isNotEmpty()
        rowActions(row, hasPane).forEach { add(SheetItem(SheetItemKind.Action, it)) }
        if (on.handOver && hasPane && row.kind != "review" && row.kind != "main") add(SheetItem(SheetItemKind.HandOver))
        if (row.epic.isNotEmpty() && on.epics) add(SheetItem(SheetItemKind.Epic))
        if (on.share && row.kind != "review") add(SheetItem(SheetItemKind.Share))
        if (on.usage) add(SheetItem(SheetItemKind.Usage))
        if (on.preview && row.kind != "review") add(SheetItem(SheetItemKind.Serve))
        if (on.handoff) add(SheetItem(SheetItemKind.Continue))
    }
    if (sheetAgent(bridgeId, panes, book) != null) {
        add(SheetItem(SheetItemKind.Rename))
        add(SheetItem(if (pinnedAgents(bridgeId, panes, book).isEmpty()) SheetItemKind.Pin else SheetItemKind.Unpin))
    }
}

/** The facts of the sheet of an agent in no worktree; [name] is the one given on this phone. */
fun agentFacts(p: Pane, name: String?): List<Pair<String, String>> = listOf(
    "Name" to name.orEmpty(),
    "Agent" to listOf(p.agent, p.status).filter { it.isNotEmpty() }.joinToString(" · "),
    "Workspace" to p.workspace.takeIf { it != "~" }.orEmpty(),
    "Path" to p.cwd,
).filter { it.second.isNotEmpty() }
