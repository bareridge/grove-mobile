package com.jjrpf.grovemobile.app

// A task's helpers (grove's `grove helper`), in plain Kotlin so the JVM tests cover it. They are kept almost
// hidden: no card, list entry or draft target of their own, only a count on their task and the list behind it.
// What a helper is doing, and whether its task needs you, is grove's word.

/** The ids of every pane that is a helper's. */
fun helperIds(rows: List<Row>): Set<String> = rows.flatMapTo(HashSet()) { r -> r.helpers.mapNotNull { it.pane.ifEmpty { null } } }

/** The panes that are nobody's helper: the ones a list may show or a draft may go to. */
fun withoutHelpers(rows: List<Row>, panes: List<Pane>): List<Pane> = helperIds(rows).let { ids -> if (ids.isEmpty()) panes else panes.filter { it.id !in ids } }

/** The panes a row already speaks for, its helpers' too: none of them is listed as an agent in no worktree. */
fun claimedPanes(rows: List<Row>, panes: List<Pane>): Set<String> = rows.flatMap { panesOf(it, panes) }.mapTo(HashSet()) { it.id } + helperIds(rows)

/** A helper's stage in plain words; one this app doesn't know is shown as it is. */
fun helperStage(stage: String): String = when (stage) {
    "queued" -> "Waiting to start"
    "working" -> "Working"
    "waiting_leader" -> "Waiting for the task's agent"
    "waiting_user" -> "Waiting for you"
    "done" -> "Done"
    "stopped" -> "Stopped"
    else -> stage
}

/** Whether a tap on it opens anything: a queued or stopped helper, or one whose pane can't be reached, opens nothing. */
fun helperOpens(h: Helper): Boolean = h.pane.isNotEmpty() && h.stage != "queued" && h.stage != "stopped"

fun helperCount(n: Int): String = if (n == 1) "1 helper" else "$n helpers"

/** One helper and the task it belongs to. */
data class HelperAt(val row: Row, val helper: Helper)

/** The helper whose pane is [pane], if it is one's. */
fun helperAt(rows: List<Row>, pane: String): HelperAt? {
    if (pane.isEmpty()) return null
    for (r in rows) r.helpers.firstOrNull { it.pane == pane }?.let { return HelperAt(r, it) }
    return null
}

/** A helper's pane as its chat or screen wants it: the session's while it lists it (at a prompt), else from the row. */
fun helperPane(at: HelperAt, panes: List<Pane>): Pane {
    val (row, h) = at
    val listed = panes.firstOrNull { it.id == h.pane }
    val status = listed?.status ?: when (h.stage) { "waiting_user" -> "blocked"; "working" -> "working"; else -> "idle" }
    return Pane(h.pane, listed?.workspaceId.orEmpty(), row.folder, h.name, h.agent, status, "", grove = row.grove, chat = h.chat, helper = h.name)
}
