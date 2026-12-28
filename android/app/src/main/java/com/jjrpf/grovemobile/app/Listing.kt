package com.jjrpf.grovemobile.app

// Who is listed where on a Grove page, and what an agent's sheet offers (#106), in plain Kotlin
// so the JVM tests cover it. The order of the groups and what a worktree's group is stay in
// Board.kt; this adds Pinned, which holds a pinned agent's worktree (not a second row for the
// agent) and the pinned agents that have none.

// ---- A worktree's agents ----

/** The agent panes of a worktree's [panes] that are pinned. */
fun pinnedAgents(bridgeId: String, panes: List<Pane>, book: AgentBook): List<Pane> =
    panes.filter { it.agent.isNotEmpty() && book.pinned(bridgeId, it) }

/**
 * The agent a worktree's sheet names and pins, of the worktree's [panes]: the pinned one, else the one given a
 * name (so the name stays on the row whichever agent is most urgent), else the most urgent. Null with no agent.
 */
fun sheetAgent(bridgeId: String, panes: List<Pane>, book: AgentBook): Pane? {
    val pool = pinnedAgents(bridgeId, panes, book).ifEmpty { panes.filter { it.agent.isNotEmpty() } }
    return urgentPane(pool.filter { book.nameOf(bridgeId, it) != null }) ?: urgentPane(pool)
}

/** The pane a worktree's row and its sheet's Open agent open: the pinned agent, else the most urgent pane. */
fun openTarget(bridgeId: String, panes: List<Pane>, book: AgentBook): Pane? = urgentPane(pinnedAgents(bridgeId, panes, book)) ?: urgentPane(panes)

/** The name given to a worktree ([row], where grove keeps it) or to the agent of its [panes], or null. */
fun worktreeName(bridgeId: String, panes: List<Pane>, book: AgentBook, row: Row? = null): String? {
    row?.kept?.let { return it.name.ifEmpty { null } }
    return sheetAgent(bridgeId, panes, book)?.let { book.nameOf(bridgeId, it) }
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

/** Whether grove keeps the pins, names and use of anything on a bridge's page: it then has grove's order. */
fun usesSharedOrder(bridgeId: String, rows: List<Row>, panes: List<Pane>, book: AgentBook): Boolean =
    rows.any { it.kept != null } || panes.any { book.isShared(bridgeId, it) }

/** The keys of a row and a pane in a page's [PageOrder]. */
fun rowKey(bridgeId: String, r: Row) = "$bridgeId|r:${r.id}"
fun paneKey(bridgeId: String, p: Pane) = "$bridgeId|p:${p.id}"
/** The key of a bridge's own pin ([PinTarget.moves]) in a page's counts: two machines can have the same one. */
fun movedKey(bridgeId: String, moves: String) = "$bridgeId|$moves"

/**
 * How a page orders by use: [order] remembers where things were put as it was opened, [moved] counts this
 * phone's own pins, and [settled] says the board is read in full. [merged] lists Active and In review as one.
 */
class Sorting(val order: PageOrder, val merged: Boolean, val moved: Map<String, Int> = emptyMap(), val settled: Boolean = true)

/**
 * One bridge's lists. The filter chips don't hide what is pinned; the search does. A pinned branch takes its
 * epic's steps with it (those the filter and search show), and a pinned step leaves its branch for Pinned.
 * With [sorting] merged, the order is grove's: Pinned, Needs you, the rest by use, then the finished states.
 */
fun boardList(bridgeId: String, rows: List<Row>, panes: List<Pane>, book: AgentBook, filter: String, query: String, sorting: Sorting? = null): BoardList<Row, Pane> {
    val sort = sorting?.takeIf { it.merged }
    // A worktree is also found by what its pinned agent is found by, and by the name given to it or its agent.
    val found = { r: Row ->
        matchesQuery(r, query) || r.kept?.name?.let { it.isNotEmpty() && it.contains(query.trim(), ignoreCase = true) } == true || panesOf(r, panes).any {
            it.agent.isNotEmpty() && (book.pinned(bridgeId, it) || book.nameOf(bridgeId, it) != null) && paneMatches(it, book.label(bridgeId, it), query)
        }
    }
    val rowPinned = { r: Row -> r.kept?.pinned == true || pinnedAgents(bridgeId, panesOf(r, panes), book).isNotEmpty() }
    // Where each row goes: taken in the order the page has without use, which is what keeps ties.
    val places = sort?.let { s ->
        rows.sortedBy { r -> BOARD_GROUPS.indexOfFirst { it.first == groveGroup(r) } }.associate { r ->
            val group = groveGroup(r).let { if (it == "in review") "active" else it }
            r.id to s.order.place(
                rowKey(bridgeId, r), if (rowPinned(r)) "pinned" else group, r.kept?.use ?: 0.0,
                s.moved[movedKey(bridgeId, PinTarget.of(r).moves)] ?: 0, hold = s.settled && r.kept != null,
            )
        }
    }
    val ordered = if (places == null) rows else rows.sortedWith(compareByDescending<Row> { places.getValue(it.id).use }.thenBy { places.getValue(it.id).seq })
    val groupOf = { r: Row -> places?.get(r.id)?.section ?: groveGroup(r) }

    val pinnedRows = ordered.filter { (if (places == null) rowPinned(it) else groupOf(it) == "pinned") && found(it) }
    val pinnedIds = pinnedRows.map { it.id }.toSet()
    val steps = ordered.filter { r -> r.id !in pinnedIds && matchesFilter(r, filter) && found(r) && nestedUnder(r, pinnedRows) }
    val sectionIds = pinnedIds + steps.map { it.id }
    val (top, under) = nestEpicSteps(ordered.filter { it.id in sectionIds })
    val pinned = top.flatMap { listOf(it) + under[it.id].orEmpty() }
    // A row placed in Pinned that the search hides is listed nowhere.
    val others = ordered.filter { it.id !in sectionIds && (places == null || groupOf(it) != "pinned") }

    val claimed = rows.flatMap { panesOf(it, panes) }.map { it.id }.toSet()
    val free = panes.filter { it.id !in claimed && paneMatches(it, book.label(bridgeId, it), query) }
    val panePlaces = sort?.let { s ->
        free.filter { it.agent.isNotEmpty() }.associate { p ->
            val kept = book.sharedOf(bridgeId, p)
            val section = when {
                book.pinned(bridgeId, p) -> "pinned"
                p.status == "blocked" || p.status == "done" -> "needs"
                else -> "agents"
            }
            p.id to s.order.place(paneKey(bridgeId, p), section, kept?.use ?: 0.0, s.moved[movedKey(bridgeId, PinTarget.OfPane(p.id).moves)] ?: 0, hold = s.settled && kept != null)
        }
    }
    val byUse = if (panePlaces == null) free else free.sortedWith(
        compareBy<Pane> { panePlaces[it.id]?.section != "needs" }.thenByDescending { panePlaces[it.id]?.use ?: 0.0 }.thenBy { panePlaces[it.id]?.seq ?: 0L },
    )
    val (pinnedPanes, loose) = byUse.partition { it.agent.isNotEmpty() && (panePlaces?.get(it.id)?.let { x -> x.section == "pinned" } ?: book.pinned(bridgeId, it)) }
    val all = filter == "all"
    return BoardList(
        pinned, pinnedPanes,
        groupRows(others, filter, query, found, groupOf),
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
 * what needs no worktree. [panes] are the worktree's (or the agent's own pane); rename and pin need an agent, or
 * a worktree whose pins grove keeps. [focus] is the agent whose own page the sheet was opened from.
 */
fun sheetItems(bridgeId: String, row: Row?, panes: List<Pane>, book: AgentBook, on: SheetFeatures = SheetFeatures(), focus: Pane? = null): List<SheetItem> = buildList {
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
    // Where grove keeps a worktree's pin and name, it has them with no agent open too.
    if (row?.kept != null || sheetAgent(bridgeId, panes, book) != null) {
        add(SheetItem(SheetItemKind.Rename))
        add(SheetItem(if (isPinned(bridgeId, row, panes, book, focus)) SheetItemKind.Unpin else SheetItemKind.Pin))
    }
}

/** The facts of the sheet of an agent in no worktree; [name] is the one given it. */
fun agentFacts(p: Pane, name: String?): List<Pair<String, String>> = listOf(
    "Name" to name.orEmpty(),
    "Agent" to listOf(p.agent, p.status).filter { it.isNotEmpty() }.joinToString(" · "),
    "Workspace" to p.workspace.takeIf { it != "~" }.orEmpty(),
    "Path" to p.cwd,
).filter { it.second.isNotEmpty() }
