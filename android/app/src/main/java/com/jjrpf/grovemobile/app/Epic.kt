package com.jjrpf.grovemobile.app

import org.json.JSONObject

// The epic screen's data and rules, the same as the web app's (web/epic.js and the epic page):
// what `epic` carries, the step to start next, a PR as a short chip, and the grove.do actions.
// Plain Kotlin on org.json, so it is tested on the JVM. grove decides; this only reads and says.

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.int(k: String): Int = if (isNull(k)) 0 else optInt(k, 0)
private fun JSONObject.bool(k: String): Boolean = !isNull(k) && optBoolean(k, false)
private fun JSONObject.obj(k: String): JSONObject? = if (isNull(k)) null else optJSONObject(k)
private inline fun <T> org.json.JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }.map(f)

data class EpicPr(
    val number: Int, val state: String, val ghState: String, val draft: Boolean, val review: String, val mergeable: String,
    val checks: String, val base: String, val url: String, val title: String, val elsewhere: Boolean,
)

data class EpicWorktree(val repo: String, val folder: String, val branch: String, val elsewhere: Boolean, val agent: String)

data class EpicWait(val key: String, val status: String)

data class EpicRow(
    val key: String?, val isBranchTicket: Boolean, val status: String, val summary: String,
    val worktrees: List<EpicWorktree>, val pr: EpicPr?, val waitsOn: List<EpicWait>, val stray: Boolean,
)

data class EpicPlan(
    val epic: String, val summary: String, val status: String, val jiraWhy: String, val branch: String,
    val ahead: Int?, val behind: Int?, val pr: EpicPr?, val prWhy: String, val rows: List<EpicRow>,
    val steps: Int, val done: Int, val open: List<String>, val warnings: List<String>, val herdrWhy: String,
)

/** A grove has epics unless it says otherwise: one with no `features` has everything, one that leaves `epics` out doesn't. */
internal fun epicsFeature(grove: JSONObject): FeatureState {
    val f = grove.obj("features") ?: return FeatureState(true, "")
    val e = f.obj("epics") ?: return FeatureState(false, "")
    return FeatureState(e.bool("available"), e.str("why"))
}

private fun strings(o: JSONObject, k: String): List<String> = (0 until (o.optJSONArray(k)?.length() ?: 0)).map { o.optJSONArray(k)!!.optString(it) }

private fun epicPr(o: JSONObject?): EpicPr? = o?.let {
    EpicPr(it.int("number"), it.str("state"), it.str("ghState"), it.bool("draft"), it.str("review"), it.str("mergeable"), it.str("checks"), it.str("base"), it.str("url"), it.str("title"), it.bool("elsewhere"))
}

private fun epicRow(o: JSONObject) = EpicRow(
    key = if (o.isNull("key")) null else o.str("key").ifEmpty { null },
    isBranchTicket = o.bool("isBranchTicket"), status = o.str("status"), summary = o.str("summary"),
    worktrees = o.optJSONArray("worktrees").mapObjects { EpicWorktree(it.str("repo"), it.str("folder"), it.str("branch"), it.bool("elsewhere"), it.str("agent")) },
    pr = epicPr(o.obj("pr")), waitsOn = o.optJSONArray("waitsOn").mapObjects { EpicWait(it.str("key"), it.str("status")) }, stray = o.bool("stray"),
)

internal fun epicPlan(o: JSONObject): EpicPlan {
    val rows = o.optJSONArray("rows").mapObjects(::epicRow)
    return EpicPlan(
        epic = o.str("epic"), summary = o.str("summary"), status = o.str("status"), jiraWhy = o.str("jiraWhy"), branch = o.str("branch"),
        ahead = if (o.isNull("ahead")) null else o.optInt("ahead"), behind = if (o.isNull("behind")) null else o.optInt("behind"),
        pr = epicPr(o.obj("pr")), prWhy = o.str("prWhy"), rows = rows,
        steps = if (o.has("steps")) o.int("steps") else rows.count { !it.stray },
        done = o.int("done"), open = strings(o, "open"), warnings = strings(o, "warnings"), herdrWhy = o.str("herdrWhy"),
    )
}

object Epics {
    /** A step that waits on nothing more: Done, or Declined (grove counts both as finished). */
    fun finished(status: String) = status.equals("done", true) || status.equals("declined", true)

    /** The steps a row waits on that aren't finished yet. */
    fun openWaits(r: EpicRow) = r.waitsOn.filterNot { finished(it.status) }

    /** The step to start next: still open, no worktree yet, nothing it waits on left. */
    fun nextStep(p: EpicPlan): EpicRow? = p.rows.firstOrNull { r ->
        r.key != null && r.key in p.open && !r.isBranchTicket && !r.stray && r.worktrees.isEmpty() && openWaits(r).isEmpty()
    }

    enum class Tone { Plain, Good, Warn, Bad }

    data class Chip(val text: String, val tone: Tone)

    /** A PR as a short chip: what stops a merge first, else how close it is. */
    fun prChip(pr: EpicPr?): Chip? {
        if (pr == null) return null
        fun t(s: String) = "#${pr.number} $s".trim()
        return when {
            pr.ghState == "MERGED" -> Chip(t("merged"), Tone.Good)
            pr.ghState == "CLOSED" -> Chip(t("closed"), Tone.Plain)
            pr.draft -> Chip(t("draft"), Tone.Plain)
            pr.mergeable == "conflicting" -> Chip(t("conflicts"), Tone.Bad)
            pr.checks == "failing" -> Chip(t("✗ checks"), Tone.Bad)
            pr.review == "changes requested" -> Chip(t("changes"), Tone.Bad)
            pr.checks == "pending" -> Chip(t("⋯"), Tone.Warn)
            pr.review == "approved" -> Chip(t("approved"), Tone.Good)
            else -> Chip(t(pr.review.ifEmpty { "open" }), Tone.Plain)
        }
    }

    /** The key a plan is held under: an epic's key means one thing in one grove. */
    fun keyOf(grove: String, epic: String) = "$grove\u0000$epic"

    val verbs = mapOf("epic-start" to "Start", "epic-merge" to "Merge", "epic-done" to "Mark done", "epic-add" to "Add")

    /** The `grove.do` for an epic action. [grove] is left out when empty; [key] is for a step, [summary] for `epic-add`. */
    fun action(id: String, action: String, grove: String, epic: String, key: String? = null, summary: String? = null, anyway: Boolean = false): JSONObject =
        JSONObject().put("t", "grove.do").put("id", id).put("action", action).apply {
            if (grove.isNotEmpty()) put("grove", grove)
            put("epic", epic)
            if (key != null) put("key", key)
            if (summary != null) put("summary", summary)
            if (anyway) put("anyway", true)
        }

    /** `epic.get`: [force] reads now instead of answering from a read of the last 10 s. */
    fun get(grove: String, epic: String, force: Boolean = false): JSONObject =
        JSONObject().put("t", "epic.get").put("epic", epic).apply {
            if (grove.isNotEmpty()) put("grove", grove)
            if (force) put("force", true)
        }

    /** A refusal grove would lift with `--anyway` offers that, once; adding a step has no such flag. */
    fun offersAnyway(action: String, ok: Boolean, out: String, alreadyAnyway: Boolean) =
        !ok && !alreadyAnyway && action != "epic-add" && out.contains("--anyway")

    /** "epics aren't available in WSL (no Jira login)". */
    fun why(groveName: String?, why: String) = "epics aren't available${groveName?.let { " in $it" } ?: " here"}${if (why.isNotEmpty()) " ($why)" else ""}"

    fun stepNote(r: EpicRow) = listOf(r.status, when { r.isBranchTicket -> "the integration branch's own ticket"; r.stray -> "cut from the branch, no step of the epic"; else -> "" }).filter { it.isNotEmpty() }.joinToString(" · ")

    fun waitsText(r: EpicRow) = r.waitsOn.joinToString(", ") { "${it.key} (${it.status})" }

    // What each action does, said before it runs (the same words as the web app's).
    fun startText(p: EpicPlan, r: EpicRow): String {
        val waits = openWaits(r)
        val heads = if (waits.isNotEmpty()) " It waits on ${waits.joinToString(", ") { "${it.key} (${it.status})" }}, not Done yet: grove will say so first." else ""
        return "Cuts its worktree from ${p.branch.ifEmpty { "the integration branch" }}, moves ${r.key} to In Progress, and opens a workspace whose agent gets the step's brief.$heads"
    }

    fun mergeText(p: EpicPlan, r: EpicRow) =
        "Merges #${r.pr?.number} into ${p.branch} on GitHub (a merge commit, the step's branch kept), pulls the branch in its worktree, moves ${r.key} to Done and updates the integration PR's plan. grove refuses a draft, conflicts, failing checks or changes requested."

    fun doneText(r: EpicRow) = "For a step done on the integration branch itself, with no PR of its own: grove moves ${r.key} to Done in Jira, nothing else."
}
