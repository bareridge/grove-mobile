package com.jjrpf.grovemobile.app

import org.json.JSONObject
import java.util.Locale

// Taildrop Inbox (docs/bridge-protocol.md#inbox, the bridge's `inbox` extension): files received
// from Tailscale's Taildrop into the bridge's folder, listed per computer, and copied into a
// chosen worktree's attachments only when the person picks an agent or worktree. No file content
// is ever previewed or logged here; plain Kotlin on org.json so the JVM tests cover every state.

data class InboxFile(
    val file: String,
    val name: String,
    val bytes: Long,
    val type: String,
    val image: Boolean,
    val at: Long,
    val incomplete: Boolean = false,
    val from: String = "",
)

data class InboxSnapshot(
    val state: String,
    val reason: String,
    val files: List<InboxFile>,
    val bytes: Long,
    val limit: Long,
    val maxFile: Long,
)

data class InboxAssignedFile(
    val file: String,
    val grove: String,
    val repo: String,
    val folder: String,
    val path: String,
    val relative: String,
    val name: String,
    val bytes: Long,
    val type: String,
    val image: Boolean,
)

data class InboxStatus(
    val headline: String,
    val detail: String,
    val tone: Tone,
    val isOff: Boolean = false,
    val needsAttention: Boolean = false,
)

data class InboxTarget(
    val grove: String,
    val groveName: String,
    val repo: String,
    val folder: String,
    val state: String,
    val pane: Pane?,
    val label: String,
    val subline: String,
)

sealed class InboxAssignOutcome {
    data class OpenChat(val bridgeId: String, val pane: Pane, val draft: String, val assigned: InboxAssignedFile) : InboxAssignOutcome()
    data class SavedOnly(val assigned: InboxAssignedFile, val terminalPane: Pane?, val note: String) : InboxAssignOutcome()
    data class Failed(val message: String) : InboxAssignOutcome()
}

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.long(k: String): Long = if (isNull(k)) 0L else optLong(k, 0L)
private fun JSONObject.bool(k: String): Boolean = !isNull(k) && optBoolean(k, false)

object Inbox {
    const val EXTENSION = "inbox"
    const val WATCH = """{"t":"inbox.watch"}"""
    const val UNWATCH = """{"t":"inbox.unwatch"}"""

    fun supported(extensions: Set<String>?): Boolean = extensions != null && EXTENSION in extensions

    fun parseSnapshot(m: JSONObject): InboxSnapshot? {
        val state = m.str("state")
        val filesArr = m.optJSONArray("files")
        if (state.isEmpty() && filesArr == null) return null
        val files = if (filesArr == null) emptyList() else (0 until filesArr.length()).mapNotNull { i ->
            val o = filesArr.optJSONObject(i) ?: return@mapNotNull null
            val file = o.str("file").ifEmpty { return@mapNotNull null }
            val from = o.str("from").ifEmpty { o.str("device").ifEmpty { o.str("sender") } }
            InboxFile(
                file = file,
                name = o.str("name").ifEmpty { file },
                bytes = o.long("bytes"),
                type = o.str("type").ifEmpty { "application/octet-stream" },
                image = o.bool("image"),
                at = o.long("at"),
                incomplete = o.bool("incomplete"),
                from = from,
            )
        }
        return InboxSnapshot(
            state = state.ifEmpty { "waiting" },
            reason = m.str("reason"),
            files = files,
            bytes = m.long("bytes"),
            limit = m.long("limit"),
            maxFile = m.long("maxFile"),
        )
    }

    fun parseAssigned(m: JSONObject): InboxAssignedFile? {
        val path = m.str("path").ifEmpty { return null }
        return InboxAssignedFile(
            file = m.str("file"),
            grove = m.str("grove"),
            repo = m.str("repo"),
            folder = m.str("folder"),
            path = path,
            relative = m.str("relative"),
            name = m.str("name"),
            bytes = m.long("bytes"),
            type = m.str("type").ifEmpty { "application/octet-stream" },
            image = m.bool("image"),
        )
    }

    fun assignFields(file: String, grove: String, repo: String, folder: String): JSONObject = JSONObject()
        .put("file", file)
        .put("repo", repo)
        .put("folder", folder)
        .also { if (grove.isNotEmpty()) it.put("grove", grove) }

    fun removeFields(file: String): JSONObject = JSONObject().put("file", file)

    fun isInboxNotice(n: Notice): Boolean = n.tag.startsWith("inbox:") || n.what == "file received"

    fun noticeFile(n: Notice): String? {
        if (!isInboxNotice(n) || n.title.startsWith("File not kept:")) return null
        return n.tag.removePrefix("inbox:").ifEmpty { null }
    }

    fun mention(assigned: InboxAssignedFile): String = "@${assigned.path} "

    fun formatBytes(n: Long): String {
        if (n < 1024L) return "$n B"
        val kb = n / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.1f GB", gb)
    }

    fun fileSubline(f: InboxFile, now: Long): String = buildList {
        add(formatBytes(f.bytes))
        if (f.at > 0) add(agoText(f.at, now))
        if (f.from.isNotEmpty()) add("from ${f.from}")
    }.joinToString(" · ")

    fun needsIncompleteConfirm(f: InboxFile): Boolean = f.incomplete

    fun howToSend(computerName: String): String =
        "From any app on this phone, tap Share, choose Tailscale, then pick ${computerName.ifEmpty { "this computer" }}. " +
            "Files wait here until you give one to an agent — nothing is opened or sent on its own."

    fun describeStatus(supported: Boolean, connected: Boolean, offlineWhy: String, snapshot: InboxSnapshot?): InboxStatus {
        if (!connected) {
            return InboxStatus("Offline", offlineWhy.ifEmpty { "Connect to this computer to see its inbox." }, Tone.Bad)
        }
        if (!supported || snapshot?.state == "off") {
            val prefix = snapshot?.reason?.takeIf { it.isNotEmpty() }?.let { "$it " } ?: ""
            return InboxStatus(
                headline = "Inbox is off",
                detail = prefix + "Turn it on on this computer by setting \"bridge\": {\"inbox\": true} in grove's config.json (or GM_INBOX=1), running sudo tailscale set --operator=\$USER once, and restarting the bridge.",
                tone = Tone.Quiet,
                isOff = true,
            )
        }
        if (snapshot == null) {
            return InboxStatus("Waiting", "Checking inbox…", Tone.Quiet)
        }
        return when (snapshot.state) {
            "waiting" -> InboxStatus("Waiting", snapshot.reason.ifEmpty { "Waiting for files shared to this computer." }, Tone.Ok)
            "receiving" -> if (snapshot.files.isEmpty()) {
                InboxStatus("Receiving", "Waiting for files shared to this computer.", Tone.Ok)
            } else {
                val count = "${snapshot.files.size} ${if (snapshot.files.size == 1) "file" else "files"}"
                val cap = if (snapshot.limit > 0) " of ${formatBytes(snapshot.limit)}" else ""
                InboxStatus("Receiving", "$count · ${formatBytes(snapshot.bytes)}$cap", Tone.Ok, needsAttention = true)
            }
            "low-disk" -> InboxStatus(
                "Disk nearly full",
                snapshot.reason.ifEmpty { "Receiving is paused until there is more free space. Files wait in Tailscale's inbox." },
                Tone.Warn,
                needsAttention = true,
            )
            "other-bridge" -> InboxStatus(
                "Another bridge has the inbox",
                snapshot.reason.ifEmpty { "Only one bridge on this computer can receive Taildrop files at a time." },
                Tone.Warn,
                needsAttention = true,
            )
            "error" -> {
                val lower = snapshot.reason.lowercase(Locale.ROOT)
                val headline = when {
                    "operator" in lower -> "Tailscale operator needed"
                    "isn't here" in lower || "no `tailscale`" in lower || "not installed" in lower -> "Tailscale not available"
                    "not running" in lower || "logged out" in lower || "failed to connect" in lower || "stopped" in lower || "tailscale" in lower -> "Tailscale not running"
                    else -> "Inbox problem"
                }
                InboxStatus(
                    headline = headline,
                    detail = snapshot.reason.ifEmpty { "The bridge reported an inbox problem." },
                    tone = Tone.Bad,
                    needsAttention = true,
                )
            }
            else -> InboxStatus(
                headline = snapshot.state.replaceFirstChar { it.uppercase() },
                detail = snapshot.reason,
                tone = Tone.Quiet,
                needsAttention = snapshot.files.isNotEmpty(),
            )
        }
    }

    fun summaryLine(snapshot: InboxSnapshot?): String {
        if (snapshot == null) return "Waiting for files"
        if (snapshot.files.isNotEmpty()) {
            val parts = mutableListOf("${snapshot.files.size} ${if (snapshot.files.size == 1) "file" else "files"}")
            val inc = snapshot.files.count { it.incomplete }
            if (inc > 0) parts += "$inc may be incomplete"
            if (snapshot.state != "receiving" && snapshot.state != "waiting") {
                parts += describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = snapshot).headline
            }
            return parts.joinToString(" · ")
        }
        return when (snapshot.state) {
            "receiving", "waiting" -> "Waiting for files"
            else -> describeStatus(supported = true, connected = true, offlineWhy = "", snapshot = snapshot).headline
        }
    }

    fun needsAttention(snapshot: InboxSnapshot?): Boolean =
        snapshot != null && (snapshot.files.isNotEmpty() || snapshot.state in setOf("low-disk", "other-bridge", "error"))
}

object InboxTargets {
    private val urgencyOrder = mapOf("blocked" to 0, "done" to 1, "working" to 2, "idle" to 3)

    fun build(
        grove: GroveState?,
        panes: List<Pane>,
        book: AgentBook = AgentBook(),
        bridgeId: String = "",
    ): Pair<List<InboxTarget>, List<InboxTarget>> {
        val rows = grove?.rows.orEmpty()
        val several = (grove?.groves?.size ?: 0) > 1
        val groveNames = grove?.groves?.associate { it.id to it.name }.orEmpty()
        val runningAgents = ArrayList<InboxTarget>()
        val otherWorktrees = ArrayList<InboxTarget>()
        for (row in rows) {
            val groveLabel = groveNames[row.grove].orEmpty()
            val mine = panesOf(row, panes)
                .filter { it.agent.isNotEmpty() }
                .sortedBy { urgencyOrder[it.status] ?: 4 }
            if (mine.isNotEmpty()) {
                for (p in mine) {
                    runningAgents += InboxTarget(
                        grove = row.grove,
                        groveName = groveLabel,
                        repo = row.repo,
                        folder = row.folder,
                        state = p.status,
                        pane = p,
                        label = book.label(bridgeId, p),
                        subline = listOf(
                            if (several) groveLabel else "",
                            "${row.repo}/${row.folder}",
                            p.agent,
                            p.status,
                        ).filter { it.isNotEmpty() }.joinToString(" · "),
                    )
                }
            } else {
                otherWorktrees += InboxTarget(
                    grove = row.grove,
                    groveName = groveLabel,
                    repo = row.repo,
                    folder = row.folder,
                    state = row.state,
                    pane = null,
                    label = row.folder,
                    subline = listOf(
                        if (several) groveLabel else "",
                        row.repo,
                        row.state,
                    ).filter { it.isNotEmpty() }.joinToString(" · "),
                )
            }
        }
        return runningAgents.sortedBy { urgencyOrder[it.state] ?: 4 } to otherWorktrees
    }

    fun chatPaneFor(target: InboxTarget, panes: List<Pane>): Pane? {
        if (target.pane?.chat == true) return target.pane
        if (target.pane != null) return urgentPane(panes.filter { it.workspaceId == target.pane.workspaceId && it.chat })
        return null
    }
}

class InboxActions(private val bridgeId: String, private val link: Link) {
    suspend fun assign(
        file: InboxFile,
        target: InboxTarget,
        panes: List<Pane>,
        confirmedIncomplete: Boolean = false,
    ): InboxAssignOutcome {
        if (file.incomplete && !confirmedIncomplete) {
            return InboxAssignOutcome.Failed("Confirm before using a possibly incomplete file.")
        }
        val msg = try {
            link.ask("inbox.assign", Inbox.assignFields(file.file, target.grove, target.repo, target.folder), timeoutMs = 30_000)
        } catch (e: BridgeError) {
            return InboxAssignOutcome.Failed(e.message ?: "Couldn't give the file to that agent.")
        }
        val assigned = (msg as? Msg.InboxAssigned)?.assigned
            ?: return InboxAssignOutcome.Failed("The bridge answered something unexpected.")
        val chat = InboxTargets.chatPaneFor(target, panes)
        return if (chat != null) {
            InboxAssignOutcome.OpenChat(bridgeId, chat, Inbox.mention(assigned), assigned)
        } else {
            InboxAssignOutcome.SavedOnly(
                assigned = assigned,
                terminalPane = target.pane,
                note = "Saved to ${assigned.repo}/${assigned.folder} as ${assigned.relative}. No agent chat is open there yet.",
            )
        }
    }

    suspend fun remove(file: InboxFile): String? = try {
        link.call("inbox.remove", Inbox.removeFields(file.file))
        null
    } catch (e: BridgeError) {
        e.message ?: "Couldn't remove that file."
    }
}
