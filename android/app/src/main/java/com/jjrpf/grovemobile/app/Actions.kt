package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// Row actions, tickets and repos (docs/bridge-protocol.md: "Grove actions", "Tickets and repos").
// grove decides: this file builds the messages and reads the answers, it never works out whether
// an action is allowed. The bridge checks the fields and runs grove, and grove's own refusal
// (`out`) is what the phone shows. Plain Kotlin on org.json, tested on the JVM.

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.bool(k: String): Boolean = !isNull(k) && optBoolean(k, false)
private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
private inline fun <T> JSONArray?.objects(f: (JSONObject) -> T): List<T> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }.map(f)

// ---- What the bridge answers ----

/** `grove.result`: grove did it (or not), and what it printed. */
data class GroveResult(val id: String, val action: String, val grove: String, val ok: Boolean, val out: String, val handoff: HandoffDoc? = null)

data class RepoRef(val grove: String, val name: String)

data class TicketRow(
    val grove: String, val source: String, val repo: String, val key: String, val start: String,
    val title: String, val status: String, val labels: List<String>, val url: String,
)

data class TicketList(val repos: List<RepoRef>, val tickets: List<TicketRow>, val errors: List<String>)

data class RepoPolicy(
    val grove: String, val name: String, val from: String, val scope: String, val tracker: String,
    val defaultChange: String, val directPush: Boolean, val autoReview: Boolean, val ticketsFolder: String,
)

data class RepoList(val repos: List<RepoPolicy>, val error: String)

sealed class ActionMsg {
    data class Result(val result: GroveResult) : ActionMsg()
    data class Tickets(val list: TicketList) : ActionMsg()
    data class Repos(val list: RepoList) : ActionMsg()
}

/** One text frame, or null when it isn't one of these three (the other parser has the rest). */
fun parseActionMessage(text: String): ActionMsg? {
    val m = try { JSONObject(text) } catch (e: Exception) { return null }
    return when (m.str("t")) {
        // `id` can be any JSON value; we send strings, so read it as text whatever came back.
        "grove.result" -> ActionMsg.Result(GroveResult(if (m.isNull("id")) "" else m.get("id").toString(), m.str("action"), m.str("grove"), m.bool("ok"), m.str("out"), handoffDoc(m.optJSONObject("handoff"))))
        "tickets" -> ActionMsg.Tickets(
            TicketList(
                repos = m.optJSONArray("repos").objects { RepoRef(it.str("grove"), it.str("name")) },
                tickets = m.optJSONArray("tickets").objects {
                    TicketRow(it.str("grove"), it.str("source"), it.str("repo"), it.str("key"), it.str("start"), it.str("title"), it.str("status"), it.optJSONArray("labels").strings(), it.str("url"))
                },
                errors = m.optJSONArray("errors").strings(),
            ),
        )
        "repos" -> ActionMsg.Repos(
            RepoList(
                m.optJSONArray("repos").objects {
                    RepoPolicy(it.str("grove"), it.str("name"), it.str("from"), it.str("scope"), it.str("tracker"), it.str("defaultChange"), it.bool("directPush"), it.bool("autoReview"), it.str("ticketsFolder"))
                },
                m.str("error"),
            ),
        )
        else -> null
    }
}

// ---- What we send ----

/** The `grove.do` messages. The bridge checks every field again; these only put them in the right place. */
object GroveDo {
    private fun msg(id: String, action: String, grove: String, vararg f: Pair<String, Any?>): String {
        val o = JSONObject().put("t", "grove.do").put("id", id).put("action", action)
        if (grove.isNotEmpty()) o.put("grove", grove)
        f.forEach { (k, v) -> if (v != null) o.put(k, v) }
        return o.toString()
    }

    fun newQuick(id: String, grove: String, repo: String, name: String) = msg(id, "new-quick", grove, "repo" to repo, "name" to name)

    /** `key` is what a ticket row's `start` says (`#12`, `PROJ-123`), or what was typed. */
    fun newTicket(id: String, grove: String, repo: String, key: String, name: String = "") =
        msg(id, "new-ticket", grove, "repo" to repo, "key" to key, "name" to name.ifBlank { null })

    fun newReview(id: String, grove: String, repo: String, number: Int) = msg(id, "new-review", grove, "repo" to repo, "number" to number.toString())

    fun worktree(id: String, action: String, grove: String, repo: String, folder: String, vararg extra: Pair<String, Any?>) =
        msg(id, action, grove, "repo" to repo, "folder" to folder, *extra)

    /** grove switch-agent: another kind of agent in the worktree's workspace, on [model] when one is given. Never forced. */
    fun switchAgent(id: String, grove: String, repo: String, folder: String, agent: String, model: String = "") =
        worktree(id, "switch-agent", grove, repo, folder, "agent" to agent, "model" to model.trim().ifEmpty { null })

    /** grove switch: carry the worktree's (or, with [desk], the Desk's) session to agent [to], optionally on an [account] and [model], with a handoff note. grove decides and may refuse. */
    fun switch(id: String, grove: String, repo: String, folder: String, to: String, account: String = "", model: String = "", desk: Boolean = false) =
        if (desk) msg(id, "switch", grove, "desk" to true, "to" to to, "account" to account.trim().ifEmpty { null }, "model" to model.trim().ifEmpty { null })
        else worktree(id, "switch", grove, repo, folder, "to" to to, "account" to account.trim().ifEmpty { null }, "model" to model.trim().ifEmpty { null })

    /** grove switch --from --to: every session on [from] that shows a real usage limit ([limited] false: all of them). */
    fun switchBulk(id: String, grove: String, from: String, to: String, limited: Boolean = true, account: String = "") =
        msg(id, "switch-bulk", grove, "from" to from, "to" to to, "limited" to if (limited) null else false, "account" to account.trim().ifEmpty { null })

    /** grove mode: the permission mode (`ask`, `edits`, `auto` or `full`) of the worktree's agent. */
    fun mode(id: String, grove: String, repo: String, folder: String, mode: String) = worktree(id, "mode", grove, repo, folder, "mode" to mode)

    fun nudge(id: String, grove: String, repo: String, number: Int, message: String) = msg(id, "nudge", grove, "repo" to repo, "number" to number.toString(), "message" to message)

    fun prune(id: String, grove: String) = msg(id, "prune", grove)

    /** grove handoff in the worktree's grove: is it committed and pushed, and what continues it elsewhere. */
    fun handoff(id: String, grove: String, repo: String, folder: String, note: String) =
        msg(id, "handoff", grove, "repo" to repo, "folder" to folder, "note" to note.trim().ifEmpty { null })

    /** The command a handoff printed, unchanged, for the grove picked to go on in. */
    fun continueOn(id: String, grove: String, command: List<String>) = msg(id, "continue", grove, "command" to JSONArray(command))

    fun policySet(id: String, grove: String, repo: String, key: String, value: String) = msg(id, "policy-set", grove, "repo" to repo, "key" to key, "value" to value)

    fun addRepo(id: String, grove: String, repo: String, url: String) = msg(id, "add-repo", grove, "repo" to repo, "url" to url.ifBlank { null })

    /** Finishing isn't a grove action: the agent in its worktree does it, from a slash command typed into its pane. */
    fun finish(id: String, pane: String) = JSONObject().put("t", "send").put("id", id).put("pane", pane).put("text", "/finish-ticket").put("submit", true).put("clear", true).toString()

    fun listTickets(grove: String?, force: Boolean) = JSONObject().put("t", "tickets.list").also { o -> if (force) o.put("force", true); if (!grove.isNullOrEmpty()) o.put("grove", grove) }.toString()

    fun listRepos(grove: String?, force: Boolean) = JSONObject().put("t", "repos.list").also { o -> if (force) o.put("force", true); if (!grove.isNullOrEmpty()) o.put("grove", grove) }.toString()
}

// ---- Which actions a worktree's sheet offers ----

enum class RowActionKind { Finish, SwitchAgent, Mode, Park, Open, Stop, Remove, Nudge }

data class RowAction(val kind: RowActionKind, val label: String, val danger: Boolean = false)

/**
 * What the sheet for one worktree offers, the same set the web app offers. This is only which
 * buttons to draw: whether grove allows one is grove's answer after the tap, shown as it is.
 * [hasPane]: the row's agent has a pane this bridge shows (finishing types into it).
 */
fun rowActions(r: Row, hasPane: Boolean): List<RowAction> = buildList {
    val working = hasPane && r.kind != "review" && r.kind != "main"
    if (working) add(RowAction(RowActionKind.Finish, "Finish: rebase, push and open the PR"))
    // Only where this grove sends `modes`: an older grove has neither command, so its sheet stays as it was.
    if (working && r.modes.isNotEmpty()) {
        add(RowAction(RowActionKind.SwitchAgent, "Switch agent…"))
        add(RowAction(RowActionKind.Mode, "Permission mode…"))
    }
    val n = r.nudge
    if (n != null && n.reviewers.isNotEmpty() && !Regex("approved|changes", RegexOption.IGNORE_CASE).containsMatchIn(n.review)) add(RowAction(RowActionKind.Nudge, "Nudge the reviewers…"))
    if (hasPane && r.state == "in review") add(RowAction(RowActionKind.Park, "Park\nClose its workspace while its PR waits on review"))
    if (!hasPane && r.kind != "review") add(RowAction(RowActionKind.Open, "Open"))
    if (r.running) add(RowAction(RowActionKind.Stop, "Stop serving"))
    if (r.kind != "main") add(RowAction(RowActionKind.Remove, "Remove the worktree…", danger = true))
}

/** What the nudge dialog says grove will do, before anything is posted. */
fun nudgeNotice(n: Nudge): String {
    val who = n.reviewers.joinToString(", ") { "@$it" }
    return "grove nudge posts this as a comment on PR #${n.number}, which notifies $who. Nothing else changes: no review is requested or dismissed."
}

/** The gentle default text of a nudge, for the person to edit before it is posted. */
fun nudgeDraft(n: Nudge): String {
    val who = n.reviewers.joinToString(" ") { "@$it" }
    val wait = if (n.waitingDays > 0) " for ${n.waitingDays} working day${if (n.waitingDays == 1) "" else "s"}" else " a little while"
    return "$who a gentle nudge: this PR has been waiting on review$wait. Could you take a look when you get a chance? Thanks!"
}

// ---- Slow actions: what is running, and how each one ended ----

/** One action sent and not yet answered, or answered. [result] null: grove is still working. */
data class ActionRun(val id: String, val action: String, val label: String, val result: GroveResult?, val lost: Boolean = false) {
    val running get() = result == null && !lost
}

/**
 * Actions take seconds to minutes (a ticket installs its dependencies), so a tap starts a
 * run that stays on screen until grove answers. Pure state: the client feeds it.
 */
class ActionLog(private val keep: Int = 20) {
    var runs: List<ActionRun> = emptyList()
        private set

    fun started(id: String, action: String, label: String) {
        runs = (listOf(ActionRun(id, action, label, null)) + runs).take(keep)
    }

    /** An answer. One that matches no run (another screen sent it) is still shown, as its own entry. */
    fun answered(r: GroveResult) {
        runs = if (runs.any { it.id == r.id }) runs.map { if (it.id == r.id) it.copy(result = r) else it }
        else (listOf(ActionRun(r.id, r.action, r.action, r)) + runs).take(keep)
    }

    /** The connection dropped: grove may still be doing it, so say that and don't claim it failed. */
    fun connectionLost() {
        runs = runs.map { if (it.running) it.copy(lost = true) else it }
    }

    fun dismiss(id: String) {
        runs = runs.filterNot { it.id == id }
    }

    /** What the banner shows: the newest run. */
    val latest get() = runs.firstOrNull()
}

/** The banner's words for a run: a small heading, only over grove's answer (the other lines name the action themselves), and the text. */
fun runBanner(r: ActionRun): Pair<String?, String> {
    val res = r.result
    return when {
        res != null -> r.label to res.out.ifBlank { if (res.ok) "Done." else "grove refused it." }
        r.lost -> null to "${r.label}: the connection dropped. grove may still be working: check the board."
        else -> null to "${r.label}…"
    }
}

/** What each action is called while it runs and when it is done. */
fun actionLabel(action: String, subject: String): String {
    val verb = when (action) {
        "new-quick", "new-ticket" -> "Starting"
        "new-review" -> "Checking out"
        "handoff" -> "Checking it can move:"
        "continue" -> "Continuing"
        "remove" -> "Removing"
        "open" -> "Opening"
        "close" -> "Parking"
        "stop" -> "Stopping"
        "nudge" -> "Nudging"
        "prune" -> "Pruning finished worktrees"
        "model" -> "Switching model of"
        "switch-agent" -> "Switching agent of"
        "switch" -> "Handing over"
        "switch-bulk" -> "Handing over sessions"
        "mode" -> "Changing mode of"
        "policy-set" -> "Updating policy of"
        "add-repo" -> "Adding"
        "issue-new" -> "Creating"
        "finish" -> "Finishing"
        else -> action
    }
    return if (subject.isEmpty()) verb else "$verb $subject"
}
