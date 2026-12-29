package com.jjrpf.grovemobile.app

// What the Grove and Tickets pages decide to draw, in plain Kotlin so the JVM tests cover it
// (the Compose screens only draw it). It follows web/app.js, the reference design: the same
// groups in the same order, the same filters, the same PR chip words. Whether a worktree
// *needs you* is grove's word (`needsYou`, the agent's state); nothing here works out workflow.

/** The groups of worktrees, in the order the page lists them (the web app's GROVE_GROUPS). */
val BOARD_GROUPS = listOf(
    "needs" to "Needs you",
    "active" to "Active",
    "in review" to "In review",
    "parked" to "Parked",
    "stale" to "Stale",
    "done" to "Done",
    "reviewed" to "Reviewed",
    "removing" to "Removing",
)

/** The group a worktree is listed under. A state grove names that isn't a group is Active. */
fun groveGroup(r: Row): String = when {
    r.removing -> "removing"
    r.needsYou || r.agentTop == "blocked" || r.agentTop == "done" -> "needs"
    BOARD_GROUPS.any { it.first == r.state } -> r.state
    else -> "active"
}

/** The filter chips under the search box, `key to label`. */
val BOARD_FILTERS = listOf("all" to "All", "needs" to "Needs you", "review" to "In review", "done" to "Done")

fun matchesFilter(r: Row, filter: String): Boolean = when (filter) {
    "needs" -> groveGroup(r) == "needs"
    "review" -> r.state == "in review"
    "done" -> r.state == "done" || r.state == "reviewed"
    else -> true
}

/** Search over the words a person would type: repo, folder, ticket, summary, agent, branch, PR title. */
fun matchesQuery(r: Row, query: String): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return true
    return listOf(r.repo, r.folder, r.ticket, r.summary, r.agent, r.branch, r.pr?.title.orEmpty()).filter { it.isNotEmpty() }.joinToString(" ").lowercase().contains(q)
}

/** The rows in view, split into their groups in page order; a group with no rows is left out. */
fun groupRows(rows: List<Row>, filter: String, query: String, found: (Row) -> Boolean = { matchesQuery(it, query) }, groupOf: (Row) -> String = ::groveGroup): List<Pair<String, List<Row>>> {
    val shown = rows.filter { matchesFilter(it, filter) && found(it) }
    val (top, under) = nestEpicSteps(shown)
    return BOARD_GROUPS.mapNotNull { (key, _) ->
        val mine = top.filter { groupOf(it) == key }.flatMap { listOf(it) + under[it.id].orEmpty() }
        if (mine.isEmpty()) null else key to mine
    }
}

fun groupLabel(key: String) = BOARD_GROUPS.firstOrNull { it.first == key }?.second ?: key

/**
 * An epic's steps sit under its integration branch's row, whatever group they would be in: a row
 * cut from an integration branch that is in the list goes under that branch's row. The same repo
 * and branch in another grove is another branch. Returns the top-level rows and the steps by branch row id.
 */
fun nestEpicSteps(rows: List<Row>): Pair<List<Row>, Map<String, List<Row>>> {
    fun at(r: Row, branch: String) = "${r.grove}\u0000${r.repo}\u0000$branch"
    val branches = rows.filter { it.epicBranch }.associateBy { at(it, it.branch) }
    val under = LinkedHashMap<String, MutableList<Row>>()
    val top = ArrayList<Row>()
    for (r in rows) {
        val parent = if (!r.epicBranch && r.base.isNotEmpty()) branches[at(r, r.base)] else null
        if (parent != null) under.getOrPut(parent.id) { ArrayList() }.add(r) else top.add(r)
    }
    return top to under
}

/** How loud a chip is: grove's PR word with its colour. */
enum class Tone { Quiet, Ok, Warn, Bad }

data class ChipText(val text: String, val tone: Tone)

/** The PR chip's words (web's prChip): merged, closed, draft, changes, failing checks, approved, pending, passing. */
fun prChip(pr: PrInfo?): ChipText? {
    pr ?: return null
    val head = "#${pr.number}"
    return when {
        pr.state == "MERGED" -> ChipText("$head merged", Tone.Quiet)
        pr.state == "CLOSED" -> ChipText("$head closed", Tone.Quiet)
        pr.draft -> ChipText("$head draft", Tone.Quiet)
        pr.decision == "CHANGES_REQUESTED" -> ChipText("$head changes", Tone.Bad)
        pr.checksFailed > 0 -> ChipText("$head ✗${pr.checksFailed}", Tone.Bad)
        pr.decision == "APPROVED" -> ChipText("$head approved", Tone.Ok)
        pr.checksPending > 0 -> ChipText("$head ⋯", Tone.Warn)
        pr.checksPassed > 0 -> ChipText("$head ✓", Tone.Ok)
        else -> ChipText(head, Tone.Quiet)
    }
}

/** The colours of the repo avatars, argb, and the web app's hash that picks one by repo name. */
val AVATAR_COLORS = longArrayOf(0xFF5D7BE0, 0xFF2FA58F, 0xFFE0834F, 0xFFA06BE0, 0xFFD0587A, 0xFF4FA3C7, 0xFFB8963A, 0xFF6AA84F)

fun avatarColor(name: String): Long {
    var h = 0L
    name.codePoints().forEach { h = (h * 31 + it) and 0xFFFFFFFFL }
    return AVATAR_COLORS[(h % AVATAR_COLORS.size).toInt()]
}

fun avatarLetter(name: String): String = name.trim().take(1).uppercase().ifEmpty { "?" }

/**
 * The line under a worktree's name: its repo, what its agent does, and what it is about. Left out as noise: an idle
 * agent, and a ticket whose key the folder's name already starts with (its status is in the sheet).
 */
fun rowSubline(r: Row, agentKind: String = "", name: String? = null): String = buildList {
    // The name given to its agent comes first: it is what the person looks for.
    add(name.orEmpty())
    add(r.repo)
    if (r.ticket.isNotEmpty() && r.folder != r.ticket && !r.folder.startsWith("${r.ticket}-")) add(r.ticket)
    when {
        r.agentTop == "idle" || r.agentTop == "-" -> {}
        r.agentTop.isNotEmpty() -> add(r.agentText)
        r.agent != "-" -> add(r.agent)
    }
    modeOf(r, agentKind)?.let { add("${modeLabel(it.mode)} mode") }
    add(r.summary)
}.filter { it.isNotEmpty() }.joinToString(" · ")

/** The pane to open for a row: the most urgent one of its workspace (blocked, done, working, idle, then the rest). */
fun urgentPane(panes: List<Pane>): Pane? {
    val order = mapOf("blocked" to 0, "done" to 1, "working" to 2, "idle" to 3)
    return panes.minByOrNull { order[it.status] ?: 4 }
}

/** The panes of a row's own agents. A helper's pane, listed while it waits at a prompt, is reached from the row's helpers instead. */
fun panesOf(r: Row, panes: List<Pane>): List<Pane> = if (r.workspace == null) emptyList() else panes.filter { p -> p.workspaceId == r.workspace && r.helpers.none { it.pane == p.id } }

/** Rows and panes that need a person, for the Grove tab's badge. */
fun needsYouCount(rows: List<Row>, panes: List<Pane>): Int {
    val claimed = claimedPanes(rows, panes)
    return rows.count { groveGroup(it) == "needs" } + panes.count { it.agent.isNotEmpty() && it.status == "blocked" && it.id !in claimed }
}

/** The key/value lines of a worktree's sheet, in order; an empty value is left out. */
fun sheetFacts(r: Row, panes: List<Pane>): List<Pair<String, String>> {
    val git = listOfNotNull(r.ahead.takeIf { it > 0 }?.let { "$it ahead" }, r.behind.takeIf { it > 0 }?.let { "$it behind" }, r.dirty.takeIf { it > 0 }?.let { "$it uncommitted" }).joinToString(", ").ifEmpty { "clean" }
    return listOf(
        "State" to r.state.ifEmpty { "…" },
        "Agent" to if (r.agentTop.isNotEmpty() && r.agentTop != "-" && r.agentText.isNotEmpty()) r.agentText else if (panes.isEmpty()) "no workspace open" else r.agent,
        "Ticket" to if (r.ticket.isEmpty()) "" else r.ticket + if (r.ticketStatus.isNotEmpty()) " · ${r.ticketStatus}" else "",
        "PR" to prChip(r.pr)?.text.orEmpty(),
        "Git" to git,
        "Model" to r.model,
        "Mode" to modeOf(r, panes.let(::urgentPane)?.agent.orEmpty())?.let { modeLabel(it.mode) }.orEmpty(),
        "Base" to r.base.takeIf { it != "main" }.orEmpty(),
        "Path" to r.path,
    ).filter { it.second.isNotEmpty() }
}

// ---- Tickets ----

/** The source chips: only the trackers the tickets come from, and only when there is a choice. */
fun ticketSources(tickets: List<TicketRow>): List<Pair<String, String>> {
    val kinds = tickets.map { it.source }.toSet()
    val offered = listOf("github" to "GitHub", "jira" to "Jira").filter { it.first in kinds }
    return if (offered.size > 1) listOf("all" to "All") + offered else emptyList()
}

/** A ticket's key as the board knows it, for the green Started marker: grove, repo and key together. */
fun ticketAt(grove: String, repo: String, key: String) = "$grove\u0000$repo\u0000$key"

/** Tickets in view, grouped by (grove, repo) in the order they arrive. */
fun groupTickets(tickets: List<TicketRow>, source: String, query: String): List<Pair<Pair<String, String>, List<TicketRow>>> {
    val q = query.trim().lowercase()
    val shown = tickets.filter { (source == "all" || it.source == source) && (q.isEmpty() || "${it.repo} ${it.key} ${it.title} ${it.status} ${it.labels.joinToString(" ")}".lowercase().contains(q)) }
    return shown.groupBy { it.grove to it.repo }.toList()
}
