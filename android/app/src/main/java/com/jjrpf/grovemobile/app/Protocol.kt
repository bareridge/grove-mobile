package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// What the bridge says (docs/bridge-protocol.md), read the way the contract asks: take the
// fields we know, give a missing one a plain default, ignore the rest and any message we
// don't know. Plain Kotlin on org.json, so it is tested on the JVM.

data class Pane(val id: String, val workspaceId: String, val workspace: String, val name: String, val agent: String, val status: String, val cwd: String,
    val grove: String = "", val tab: String = "", val chat: Boolean = false, val cols: Int = 0, val rows: Int = 0,
    /** The terminal title the agent set (Claude Code's is its conversation's name). */
    val title: String = "",
    /** The agent's own session id, when herdr knows it (`session.kind` "id"). */
    val sessionId: String = "",
    /** The helper's name, when this is a helper's pane as its task's row names it (Helpers.kt); "" for any other. */
    val helper: String = "")

data class SessionView(val connected: Boolean, val error: String, val panes: List<Pane>)

data class GroveInfo(val id: String, val name: String, val color: String, val error: String, val read: Boolean, val epics: FeatureState = FeatureState(true, ""),
    val handoff: FeatureState = FeatureState(false, ""))

/** One of a grove's `features`: whether it is there, and grove's reason when it isn't. */
data class FeatureState(val available: Boolean, val why: String)

data class PrInfo(val number: Int, val state: String, val decision: String, val checksFailed: Int, val title: String, val url: String,
    val draft: Boolean = false, val checksPassed: Int = 0, val checksPending: Int = 0)

data class Row(
    val id: String,
    val grove: String,
    val repo: String,
    val folder: String,
    val kind: String,
    val state: String,
    val summary: String,
    val ticket: String,
    val agent: String,
    val needsYou: Boolean,
    val workspace: String?,
    val pr: PrInfo?,
    val running: Boolean = false,
    val nudge: Nudge? = null,
    val model: String = "",
    val epic: String = "",
    val epicBranch: Boolean = false,
    /** What the Grove page shows beneath the name and in the worktree sheet; all optional in the contract. */
    val branch: String = "",
    val path: String = "",
    val agentTop: String = "",
    val agentText: String = "",
    val ticketStatus: String = "",
    val ticketUrl: String = "",
    val ahead: Int = 0,
    val behind: Int = 0,
    val dirty: Int = 0,
    val base: String = "",
    val removing: Boolean = false,
    /** grove's per-agent permission modes for this worktree (`modes`); empty when this grove doesn't send them. */
    val modes: List<AgentMode> = emptyList(),
    /** Its pin, name and use as grove keeps them (`grove pins`); null from a grove without it. */
    val kept: Kept? = null,
    /** The task's helpers; empty for a task with none, and from an older grove. */
    val helpers: List<Helper> = emptyList(),
)

/** One of a task's helpers (`helpers[]`): its part, where it stands as grove says it, and the pane to open ("" for none). */
data class Helper(val name: String, val task: String = "", val stage: String = "", val merged: Boolean = false, val agent: String = "", val pane: String = "", val chat: Boolean = false)

/** One entry of a row's `modes`: [agent] kind, its [mode] now, and what [native] setting it maps to and [from] where it was read. */
data class AgentMode(val agent: String, val mode: String, val native: String = "", val from: String = "")

/** My open PR waiting on reviewers (the row's `nudge`). */
data class Nudge(val number: Int, val reviewers: List<String>, val review: String, val waitingDays: Int)

data class Review(val grove: String, val repo: String, val number: Int, val title: String, val author: String, val url: String, val draft: Boolean = false)

data class GroveState(val groves: List<GroveInfo>, val rows: List<Row>, val reviews: List<Review>, val notes: List<String>, val error: String,
    /** The board has its network-sourced fields (PRs, tickets): what its rows say of their state is settled. */
    val remote: Boolean = true)

data class AppEvent(val kind: String, val grove: String, val pane: String, val repo: String, val number: Int, val title: String)

sealed class Msg {
    data class Session(val view: SessionView, val version: String) : Msg()
    data class Grove(val state: GroveState) : Msg()
    data class Event(val event: AppEvent) : Msg()
    /** [lost]: not the bridge's answer but the connection's end, so a request already handed over has an unknown fate. */
    data class Error(val id: Int?, val message: String, val lost: Boolean = false) : Msg()
    data class Ok(val id: Int?, val push: Boolean, val notify: NotifyInfo? = null, val notices: List<Notice> = emptyList()) : Msg()
    data class Notices(val notices: List<Notice>) : Msg()
    data class Epic(val epic: String, val grove: String, val plan: EpicPlan?, val error: String) : Msg()
    data class Update(val result: UpdateResult) : Msg()
    data class Version(val version: String) : Msg()
    /** [files]/[fileMax]: the bridge takes files as secrets, and the most bytes a one-off file may be (null: it didn't say, which for `files` means 64 KiB). */
    data class SecretsPending(val requests: List<PendingSecret>, val files: Boolean = false, val fileMax: Long? = null) : Msg()
    /** `secrets.passkeys`: the passkeys registered from a desktop browser. Answers a request, by `id`. */
    data class SecretsPasskeys(val id: Int?, val passkeys: List<Passkey>) : Msg()
    /** `vault.status`: whether the vault's binary is there and whether the vault was set up here. Answers a request, by `id`. */
    /** [together]: the bridge takes a `store` that carries the waiting typed-input request, under one signature. [reveal]: it takes the `reveal` op, so a phone can read a value back to itself. */
    data class VaultStatus(val id: Int?, val installed: Boolean, val setup: Boolean, val together: Boolean = false, val reveal: Boolean = false,
        /** [files]: the vault remembers files; [vaultFileMax]: the most bytes of one (null: it didn't say, which for `files` means 64 KiB). */
        val files: Boolean = false, val vaultFileMax: Long? = null) : Msg()
    /** `vault.requested`: the request a phone opened (null when the bridge's one didn't hold what is needed to answer it). */
    data class VaultRequested(val id: Int?, val request: PendingSecret?) : Msg()
    /** `vault.result`: how an unseal ended. A plain value never comes here; a `setup` brings the new key and a `reveal` the [value], each sealed to the phone's one-time key. */
    data class VaultResult(val id: Int?, val request: String, val op: String, val ok: Boolean, val name: String, val names: List<String>, val key: String, val error: String, val provided: Boolean = false, val value: String = "", val seal: String = "",
        /** `file` (with its [filename]) when a `reveal` value is a stored file: its sealed bytes are the file, not text. */
        val kind: String = "", val filename: String = "") : Msg()
    /** `bridge`: which extensions it runs; null from a bridge that doesn't say. */
    data class BridgeInfo(val extensions: List<String>?) : Msg()
    data class Inbox(val id: Int?, val snapshot: InboxSnapshot) : Msg()
    data class InboxAssigned(val id: Int?, val assigned: InboxAssignedFile) : Msg()
}

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.int(k: String): Int = if (isNull(k)) 0 else optInt(k, 0)
private fun JSONObject.bool(k: String): Boolean = !isNull(k) && optBoolean(k, false)

/** A byte limit the bridge told: a whole number above zero, else null (then the limit for a bridge that said only `files: true` applies). */
private fun JSONObject.told(k: String): Long? = (opt(k) as? Number)?.toLong()?.takeIf { it > 0 }
private fun JSONObject.obj(k: String): JSONObject? = if (isNull(k)) null else optJSONObject(k)
private inline fun <T> JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }.map(f)
}

private fun pane(o: JSONObject) = Pane(o.str("pane_id"), o.str("workspace_id"), o.str("workspace"), o.str("name"), o.str("agent"), o.str("status").ifEmpty { "unknown" }, o.str("cwd"),
    o.str("grove"), o.str("tab"), o.bool("chat"), o.int("cols"), o.int("rows"), o.str("title"),
    o.obj("session")?.takeIf { it.str("kind") == "id" }?.str("value").orEmpty())

private fun pr(o: JSONObject?): PrInfo? = o?.takeIf { it.int("number") != 0 }?.let { PrInfo(it.int("number"), it.str("state"), it.str("decision"), it.obj("checks")?.int("failed") ?: 0, it.str("title"), it.str("url"),
    it.bool("draft"), it.obj("checks")?.int("passed") ?: 0, it.obj("checks")?.int("pending") ?: 0) }

private fun nudge(o: JSONObject?): Nudge? = o?.takeIf { it.int("number") != 0 }?.let { n ->
    Nudge(n.int("number"), (0 until (n.optJSONArray("reviewers")?.length() ?: 0)).map { n.optJSONArray("reviewers")!!.optString(it) }, n.str("review"), n.int("waitingDays"))
}

private fun row(o: JSONObject) = Row(
    id = o.str("id"), grove = o.str("grove"), repo = o.str("repo"), folder = o.str("folder"), kind = o.str("kind"), state = o.str("state"),
    summary = o.str("summary"), ticket = o.str("ticket"), agent = o.str("agentTop").ifEmpty { o.str("agent") }, needsYou = o.bool("needsYou"),
    workspace = if (o.isNull("workspace")) null else o.str("workspace"), pr = pr(o.obj("pr")),
    running = o.bool("running"), nudge = nudge(o.obj("nudge")), model = o.str("model"),
    epic = o.str("epic"), epicBranch = o.bool("epicBranch"),
    branch = o.str("branch"), path = o.str("path"), agentTop = o.str("agentTop"), agentText = o.str("agent"), ticketStatus = o.str("ticketStatus"),
    ticketUrl = o.str("ticketUrl"), ahead = o.int("ahead"), behind = o.int("behind"), dirty = o.int("dirty"), base = o.str("base"), removing = o.bool("removing"),
    modes = o.optJSONArray("modes").mapObjects { AgentMode(it.str("agent"), it.str("mode"), it.str("native"), it.str("from")) }.filter { it.mode.isNotEmpty() },
    kept = Pins.keptOf(o),
    helpers = o.optJSONArray("helpers").mapObjects { Helper(it.str("name"), it.str("task"), it.str("stage"), it.bool("merged"), it.str("agent"), it.str("pane"), it.bool("chat")) }.filter { it.name.isNotEmpty() },
)

private fun callId(m: JSONObject): Int? = if (m.isNull("id")) null else m.optInt("id")

/** One text frame from the bridge, or null for anything this version doesn't use. */
fun parseMessage(text: String): Msg? {
    val m = try { JSONObject(text) } catch (e: Exception) { return null }
    return when (m.str("t")) {
        "session" -> {
            val v = m.obj("view") ?: return null
            Msg.Session(SessionView(v.bool("connected"), v.str("error"), v.optJSONArray("panes").mapObjects(::pane)), m.str("version"))
        }
        "grove" -> {
            val board = m.obj("board")
            Msg.Grove(
                GroveState(
                    groves = m.optJSONArray("groves").mapObjects { GroveInfo(it.str("id"), it.str("name").ifEmpty { it.str("id") }, it.str("color"), it.str("error"), it.bool("read"), epicsFeature(it), handoffFeature(it)) },
                    rows = board?.optJSONArray("rows").mapObjects(::row),
                    reviews = board?.optJSONArray("reviews").mapObjects { Review(it.str("grove"), it.str("repo"), it.int("number"), it.str("title"), it.str("author"), it.str("url"), it.bool("draft")) },
                    notes = (0 until (board?.optJSONArray("notes")?.length() ?: 0)).map { board!!.optJSONArray("notes")!!.optString(it) },
                    error = m.str("error"),
                    remote = board?.optBoolean("remote", true) ?: true,
                ),
            )
        }
        "event" -> m.obj("event")?.let { Msg.Event(AppEvent(it.str("kind"), it.str("grove"), it.str("pane"), it.str("repo"), it.int("number"), it.str("title"))) }
        "error" -> Msg.Error(if (m.isNull("id")) null else m.optInt("id"), m.str("message"))
        "epic" -> Msg.Epic(m.str("epic"), m.str("grove"), m.obj("plan")?.let(::epicPlan), m.str("error"))
        "ok" -> Msg.Ok(if (m.isNull("id")) null else m.optInt("id"), m.bool("push"), parseNotifyInfo(m), m.optJSONArray("notices").mapObjects { it }.mapNotNull(::parseNotice))
        "notices" -> Msg.Notices(m.optJSONArray("notices").mapObjects { it }.mapNotNull(::parseNotice))
        "update" -> Msg.Update(describeUpdate(m.bool("updated"), m.str("reason"), m.str("version"), m.str("from"), m.str("to"), m.bool("restart"), m.str("channel")))
        "secrets.pending" -> Msg.SecretsPending(parsePendingSecrets(m), m.bool("files"), m.told("fileMax"))
        "secrets.passkeys" -> Msg.SecretsPasskeys(callId(m), parsePasskeys(m))
        "vault.status" -> Msg.VaultStatus(callId(m), m.bool("installed"), m.bool("setup"), m.bool("together"), m.bool("reveal"), m.bool("files"), m.told("vaultFileMax"))
        "vault.requested" -> Msg.VaultRequested(callId(m), m.obj("request")?.let(::parsePendingSecret))
        "vault.result" -> Msg.VaultResult(callId(m), m.str("request"), m.str("op"), m.bool("ok"), m.str("name"),
            m.optJSONArray("names")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } } ?: emptyList(), m.str("key"), m.str("error"), m.bool("provided"), m.str("value"), m.str("seal"), m.str("kind"), m.str("filename"))
        "bridge" -> Msg.BridgeInfo(m.obj("bridge")?.optJSONArray("extensions")?.let { a -> (0 until a.length()).map { a.optString(it) } })
        "inbox" -> Inbox.parseSnapshot(m)?.let { Msg.Inbox(callId(m), it) }
        "inbox.assigned" -> Inbox.parseAssigned(m)?.let { Msg.InboxAssigned(callId(m), it) }
        "version" -> m.str("version").takeIf { it.isNotEmpty() }?.let { Msg.Version(it) }
        else -> null
    }
}

/** Why a bridge couldn't be reached, in words for a person; an HTTP status is what the bridge or tailscale serve answered. */
fun connectionProblem(httpStatus: Int?, error: String?): String = when (httpStatus) {
    401 -> "The bridge didn't see a Tailscale sign-in. Open the Tailscale app and make sure it is connected."
    403 -> "This Tailscale login isn't allowed on that bridge."
    404 -> "That address isn't a Grove Mobile bridge."
    // A web server that isn't the bridge answers a WebSocket upgrade with a page (or a redirect to one).
    // Often the machine's https port serves something else and the bridge is on its own port.
    in 200..399 -> "Something answered at that address, but not a bridge. If the bridge is on its own port, add the address with it: machine.tailnet.ts.net:7341, as bun run pair prints it."
    null -> error?.takeIf { it.isNotBlank() }?.let { "Can't reach it: $it" } ?: "Can't reach it. Is the Tailscale app connected, and the bridge running?"
    else -> "The bridge answered $httpStatus."
}
