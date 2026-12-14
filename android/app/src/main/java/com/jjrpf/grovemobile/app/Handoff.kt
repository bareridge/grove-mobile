package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// Continuing a worktree's change on another machine (#48; docs/bridge-protocol.md, "Continuing
// on another machine"). Two grove.do's, one on each bridge: `handoff` where the work was done
// (grove checks it is committed and pushed, and prints the command that continues it), then
// `continue` with that command in the grove picked to go on in. The app decides nothing: it
// shows grove's refusal as printed, and passes grove's command on unchanged. Plain Kotlin.

/** grove handoff's answer when the work can go on elsewhere (`grove.result`'s `handoff`). */
data class HandoffDoc(
    val repo: String, val folder: String, val branch: String, val base: String, val head: String,
    val subject: String, val behind: Int, val note: String, val command: List<String>,
)

private fun JSONObject.text(k: String): String = if (isNull(k)) "" else optString(k, "")

/** The `handoff` of a `grove.result`, or null when there is none (a refusal, another action). */
internal fun handoffDoc(o: JSONObject?): HandoffDoc? {
    if (o == null) return null
    val cmd: JSONArray = o.optJSONArray("command") ?: return null
    val command = (0 until cmd.length()).map { cmd.opt(it) }
    if (command.isEmpty() || command.any { it !is String }) return null
    return HandoffDoc(
        o.text("repo"), o.text("folder"), o.text("branch"), o.text("base").ifEmpty { "main" }, o.text("head"),
        o.text("subject"), o.optInt("behind", 0).coerceAtLeast(0), o.text("note"), command.map { it as String },
    )
}

/** A grove's `features.handoff`. Absent means off: no grove older than handoff can do it, and an older bridge doesn't send it. */
internal fun handoffFeature(grove: JSONObject): FeatureState {
    val f = grove.optJSONObject("features") ?: return FeatureState(false, "")
    val h = f.optJSONObject("handoff") ?: return FeatureState(false, "")
    return FeatureState(!h.isNull("available") && h.optBoolean("available", false), h.text("why"))
}

object Handoffs {
    /** Whether a worktree's sheet offers to continue it elsewhere: a change of one's own, in a grove that has handoff. */
    fun offered(r: Row, grove: GroveInfo?): Boolean = grove?.handoff?.available == true && r.kind != "review" && r.kind != "main"

    /** Where it can go on: every grove of every bridge that has handoff, except the one it is in. */
    fun targets(all: List<StartTarget>, fromBridge: String, fromGrove: String): List<StartTarget> =
        all.filter { it.grove.handoff.available && !(it.bridgeId == fromBridge && it.grove.id == fromGrove) }

    /** The run of [id] in a bridge's action log, once grove has answered it. */
    fun answer(runs: List<ActionRun>, id: String?): GroveResult? = id?.let { i -> runs.firstOrNull { it.id == i }?.result }
}
