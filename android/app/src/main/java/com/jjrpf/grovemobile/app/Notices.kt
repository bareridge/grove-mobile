package com.jjrpf.grovemobile.app

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred

// Notices, as docs/bridge-protocol.md ("Notifications") describes them. Plain Kotlin on org.json,
// so it is all tested on the JVM. What changed is the bridge's to say; this file only reads it,
// decides how a batch is shown, and keeps the bookkeeping of asking and answering.

data class Notice(
    val id: String,
    val kind: String,
    val what: String,
    val grove: String,
    val groveName: String,
    val title: String,
    val body: String,
    val tag: String,
    val pane: String?,
    val url: String?,
    val at: Long,
    /** Agent messages only (`kind` "agent"): how urgent the sender says it is, one of [PRIORITIES], or "" when the bridge sent none. */
    val priority: String = "",
    /** Agent messages only: the bridge name of the machine it was sent on, the sender's worktree (`<repo>/<folder>`, "" outside one) and its agent ("" for a script). */
    val machine: String = "",
    val worktree: String = "",
    val agent: String = "",
)

val NOTICE_KINDS = listOf("waiting", "finished", "pr", "review", "agent")

/** What a sender may call an agent message's urgency, quietest first (`grove notify --priority`). */
val PRIORITIES = listOf("low", "default", "high", "urgent")

/** A stretch of each day with no notices, on the phone's clock: minutes since midnight (`to` may be past midnight) and its time zone. */
data class QuietHours(val from: Int, val to: Int, val tz: String) {
    fun toJson(): JSONObject = JSONObject().put("from", from).put("to", to).put("tz", tz)

    companion object {
        fun from(o: JSONObject?): QuietHours? {
            if (o == null) return null
            val f = o.optInt("from", -1); val t = o.optInt("to", -1); val tz = o.s("tz")
            return if (f in 0 until 1440 && t in 0 until 1440 && f != t && tz.isNotEmpty()) QuietHours(f, t, tz) else null
        }

        /** "22:00", "07:30". */
        fun clock(minutes: Int): String = "%02d:%02d".format(minutes / 60, minutes % 60)

        /** Moves a time by [steps] half hours, round the clock. */
        fun step(minutes: Int, steps: Int): Int = Math.floorMod(minutes + steps * 30, 1440)
    }
}

/**
 * A subscription's switches (`Prefs` in the bridge protocol): the four kinds, the groves it hears
 * from (a grove set to false is muted, one not listed is on), quiet hours and Quiet. A kind the
 * bridge doesn't send is on, as the bridge's default says. The bridge applies them, not the phone.
 */
data class NoticePrefs(
    val kinds: Map<String, Boolean> = NOTICE_KINDS.associateWith { true },
    val quiet: Boolean = false,
    val groves: Map<String, Boolean> = emptyMap(),
    val quietHours: QuietHours? = null,
    /** Worktrees (`<repo>/<folder>`) whose agent messages this device doesn't get: only the muted ones are kept. */
    val worktrees: Map<String, Boolean> = emptyMap(),
    /** Routine notices sent together, at most every 5 minutes. Null when the bridge hasn't said (it can't, or it is off by default). */
    val group: Boolean? = null,
) {
    fun with(kind: String, on: Boolean) = copy(kinds = kinds + (kind to on))

    fun groveOn(grove: String) = groves[grove] != false

    /** Only muted groves are kept: a grove not listed is on. */
    fun withGrove(grove: String, on: Boolean) = copy(groves = if (on) groves - grove else groves + (grove to false))

    fun worktreeOn(worktree: String) = worktrees[worktree] != false

    /** Only muted worktrees are kept: a worktree not listed is on. */
    fun withWorktree(worktree: String, on: Boolean) = copy(worktrees = if (on) worktrees - worktree else worktrees + (worktree to false))

    fun toJson(): JSONObject = JSONObject()
        .put("kinds", JSONObject().also { o -> NOTICE_KINDS.forEach { o.put(it, kinds[it] != false) } })
        .put("quiet", quiet)
        .put("groves", JSONObject().also { o -> groves.forEach { (g, on) -> o.put(g, on) } })
        .put("quietHours", quietHours?.toJson() ?: JSONObject.NULL)
        .put("worktrees", JSONObject().also { o -> worktrees.forEach { (w, on) -> o.put(w, on) } })
        .also { o -> group?.let { o.put("group", it) } }

    companion object {
        fun from(o: JSONObject?): NoticePrefs {
            if (o == null) return NoticePrefs()
            val k = o.optJSONObject("kinds")
            val g = o.optJSONObject("groves")
            val groves = g?.keys()?.asSequence()?.filter { g.opt(it) is Boolean }?.associateWith { g.getBoolean(it) }.orEmpty()
            val w = o.optJSONObject("worktrees")
            val worktrees = w?.keys()?.asSequence()?.filter { w.opt(it) is Boolean }?.associateWith { w.getBoolean(it) }.orEmpty()
            return NoticePrefs(NOTICE_KINDS.associateWith { k == null || k.isNull(it) || k.optBoolean(it, true) }, !o.isNull("quiet") && o.optBoolean("quiet", false), groves, QuietHours.from(o.optJSONObject("quietHours")), worktrees, o.opt("group") as? Boolean)
        }
    }
}

/** This device's subscription on a bridge. The bridge never sends the target back. */
data class Subscription(val id: String, val delivery: String, val label: String, val prefs: NoticePrefs)

/**
 * What `notify.get` (and the other `notify.*` answers) tell a client. [fcmProject] is null when the bridge can't deliver by Firebase;
 * [unifiedPush] is true when it lists a `unifiedpush` delivery (a bridge from before that doesn't, and the app then doesn't offer it).
 */
data class NotifyInfo(val kinds: List<String>, val fcmProject: String?, val subscription: Subscription?, val unifiedPush: Boolean = false)

private fun JSONObject.s(k: String): String = if (isNull(k)) "" else optString(k, "")
private fun JSONObject.sOrNull(k: String): String? = if (isNull(k)) null else optString(k, "").ifEmpty { null }

fun parseNotice(o: JSONObject): Notice? {
    val id = o.s("id").ifEmpty { return null }
    return Notice(id, o.s("kind"), o.s("what"), o.s("grove"), o.s("groveName"), o.s("title"), o.s("body"), o.s("tag").ifEmpty { id }, o.sOrNull("pane"), o.sOrNull("url"), if (o.isNull("at")) 0L else o.optLong("at", 0L),
        o.s("priority").takeIf { it in PRIORITIES } ?: "", o.s("machine"), o.s("worktree"), o.s("agent"))
}

fun parseSubscription(o: JSONObject?): Subscription? {
    if (o == null) return null
    val id = o.s("id").ifEmpty { return null }
    return Subscription(id, o.s("delivery"), o.s("label"), NoticePrefs.from(o.optJSONObject("prefs")))
}

fun parseNotifyInfo(m: JSONObject): NotifyInfo? {
    if (!m.has("deliveries") && !m.has("subscription")) return null
    val kinds = m.optJSONArray("kinds")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: NOTICE_KINDS
    val fcm = m.optJSONObject("deliveries")?.optJSONObject("fcm")
    val unified = m.optJSONObject("deliveries")?.has("unifiedpush") == true
    return NotifyInfo(kinds, fcm?.let { it.s("project").ifEmpty { "firebase" } }, parseSubscription(m.optJSONObject("subscription")), unified)
}

// ---- what is shown ----------------------------------------------------------------------

/** One notification on the phone. */
data class Shown(val title: String, val body: String, val tag: String, val pane: String?, val url: String?, val count: Int)

object NoticeText {
    /** The newest notice of each tag, oldest first: a newer notice about the same thing replaces an older one. */
    fun latestPerTag(notices: List<Notice>): List<Notice> = notices.sortedBy { it.at }.associateBy { it.tag }.values.sortedBy { it.at }

    /** A notice as one notification. With several groves the title starts with its grove, as the bridge's own Web Push text does. */
    fun shown(n: Notice, withGrove: Boolean): Shown =
        Shown(if (withGrove && n.groveName.isNotEmpty()) "${n.groveName} · ${n.title}" else n.title, n.body, n.tag, n.pane, n.url, 1)

    /** The line over a group of notifications: how many, and up to four of their titles. */
    fun summary(notices: List<Notice>): Shown {
        val lines = notices.take(4).map { it.title } + if (notices.size > 4) listOf("and ${notices.size - 4} more") else emptyList()
        return Shown("${notices.size} updates", lines.joinToString("\n"), "grove-mobile", null, null, notices.size)
    }

    /** True when a batch comes from more than one grove, so each title should say which. */
    fun spansGroves(notices: List<Notice>) = notices.map { it.grove }.toSet().size > 1
}

// ---- the Agent messages list -------------------------------------------------------------

/** What the Agent messages list says under a message's title: its worktree and agent, and the machine when there is more than one. Empty parts are left out. */
fun agentSource(n: Notice, withMachine: Boolean): String =
    listOf(n.worktree, n.agent, if (withMachine) n.machine else "").filter { it.isNotEmpty() }.joinToString(" · ")

/** How long ago, in a few words: "just now", "5 min ago", "3 h ago", "2 d ago". */
fun agoText(at: Long, now: Long): String {
    val s = (now - at) / 1000
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> "${s / 86_400} d ago"
    }
}

/** The worktrees to offer a mute for: those that sent a message (newest first) and those already muted, each once. */
fun muteChoices(messages: List<Notice>, prefs: NoticePrefs): List<String> =
    (messages.sortedByDescending { it.at }.map { it.worktree } + prefs.worktrees.keys).filter { it.isNotEmpty() }.distinct()

// ---- notices to notifications ------------------------------------------------------------

/**
 * The phone's notification channels. Waiting on you is the urgent one (heads-up); the rest are updates.
 * Agent messages have a channel per priority (Android fixes a channel's importance, so how loudly
 * one shows is the channel it is posted on): low is silent, default is a normal notification,
 * high and urgent pop up, urgent also vibrating longer.
 */
object Channels {
    const val NEEDS_YOU = "needs-you"
    const val UPDATES = "updates"
    const val AGENT_LOW = "agent-low"
    const val AGENT_DEFAULT = "agent-default"
    const val AGENT_HIGH = "agent-high"
    const val AGENT_URGENT = "agent-urgent"
    val AGENT = listOf(AGENT_LOW, AGENT_DEFAULT, AGENT_HIGH, AGENT_URGENT)
    /** The single channel of earlier builds, removed when the two above are made. */
    const val OLD = "notices"

    fun of(kind: String) = if (kind == "waiting") NEEDS_YOU else UPDATES

    /** An agent message's channel: its priority's, and a sender that gave none or one this app doesn't know gets the default. */
    fun agent(priority: String) = when (priority) { "low" -> AGENT_LOW; "high" -> AGENT_HIGH; "urgent" -> AGENT_URGENT; else -> AGENT_DEFAULT }

    fun of(n: Notice) = if (n.kind == "agent") agent(n.priority) else of(n.kind)

    /** How loud a channel is: 0 quietest to 3 loudest, to pick the most urgent of a batch. */
    fun rank(channel: String) = when (channel) { NEEDS_YOU, AGENT_URGENT -> 3; AGENT_HIGH -> 2; AGENT_LOW -> 0; else -> 1 }

    /** A pop-up (heads-up) channel. */
    fun loud(channel: String) = rank(channel) >= 2
}

/** What a tap on a notification opens. */
sealed class Tap {
    data class Web(val url: String) : Tap()
    data class PaneOf(val bridge: String, val pane: String) : Tap()
    data class BridgeOf(val bridge: String) : Tap()
    data class InboxOf(val bridge: String, val file: String? = null) : Tap()
}

/** One notification to post: [key] makes its id (the same thing again replaces it), [channel], what it says and what a tap opens. */
data class Planned(val key: String, val channel: String, val shown: Shown, val tap: Tap, val summary: Boolean = false, val lines: List<String> = emptyList())

/**
 * The event-to-notification mapping: a bridge's batch of notices as the notifications to post.
 * One per thing (the newest notice of each tag), each on its kind's channel, a PR opening its page
 * and an agent its pane; with more than one, a summary over the group, on the most urgent channel.
 */
fun planNotifications(bridge: String, notices: List<Notice>): List<Planned> {
    val latest = NoticeText.latestPerTag(notices)
    if (latest.isEmpty()) return emptyList()
    val withGrove = NoticeText.spansGroves(latest)
    val out = latest.map { n ->
        val s = NoticeText.shown(n, withGrove)
        // An agent message opens its sender's chat (the pane), and only without one its link; a PR opens its page.
        val tap = when {
            Inbox.isInboxNotice(n) -> Tap.InboxOf(bridge, Inbox.noticeFile(n))
            n.kind == "agent" && s.pane != null -> Tap.PaneOf(bridge, s.pane)
            s.url?.startsWith("https://") == true -> Tap.Web(s.url)
            s.pane != null -> Tap.PaneOf(bridge, s.pane)
            else -> Tap.BridgeOf(bridge)
        }
        Planned("$bridge/${s.tag}", Channels.of(n), s, tap)
    }
    if (latest.size == 1) return out
    val sum = NoticeText.summary(latest)
    // The summary is as loud as the loudest of them: Waiting on you first, then a pop-up agent message; a batch of
    // only agent messages stays on the agent channels, and anything else is an update.
    val chans = latest.map { Channels.of(it) }
    val channel = when {
        Channels.NEEDS_YOU in chans -> Channels.NEEDS_YOU
        chans.any { Channels.loud(it) } || latest.all { it.kind == "agent" } -> chans.maxByOrNull { Channels.rank(it) }!!
        else -> Channels.UPDATES
    }
    val summaryTap = if (latest.all { Inbox.isInboxNotice(it) }) Tap.InboxOf(bridge, null) else Tap.BridgeOf(bridge)
    return out + Planned("$bridge/summary", channel, sum, summaryTap, summary = true, lines = latest.map { it.title })
}

/** What one bridge gave an app woken by a push: whether it could be reached, and what it hadn't seen. */
data class WakeFetch(val bridge: String, val reached: Boolean, val notices: List<Notice>)

/** What a wake-up ends in: the notices to show per bridge, and whether to say only that something happened. */
data class WakeOutcome(val show: Map<String, List<Notice>>, val bare: Boolean)

/**
 * After a push: show what the bridges gave. Never silent when it matters: if nothing could be
 * shown and a bridge couldn't be reached (no tailnet, machine off), say that something happened,
 * unless the app is on screen. A bridge that answered with nothing means it was already seen in
 * the app, or the device's switches kept it out: nothing to show.
 */
fun wakeOutcome(fetches: List<WakeFetch>, appVisible: Boolean): WakeOutcome {
    val show = fetches.filter { it.reached && it.notices.isNotEmpty() }.associate { it.bridge to it.notices }
    return WakeOutcome(show, show.isEmpty() && fetches.any { !it.reached } && !appVisible)
}

/**
 * How a push went, in a line for the notifications card: when it came, what was shown, how long after
 * the change (the bridge's clock against the phone's, so roughly), and how long the wake-up took.
 */
fun wakeReport(received: Long, fetches: List<WakeFetch>, outcome: WakeOutcome, done: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
    val at = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT).apply { timeZone = zone }.format(java.util.Date(received))
    val shown = outcome.show.values.sumOf { NoticeText.latestPerTag(it).size }
    val newest = outcome.show.values.flatten().maxOfOrNull { it.at }
    val missed = fetches.count { !it.reached }
    val what = when {
        shown > 0 -> "$shown shown" + (newest?.let { val s = (received - it) / 1000.0; if (s in 0.0..600.0) ", %.1f s after the change".format(java.util.Locale.ROOT, s) else null } ?: "")
        outcome.bare -> "no bridge could be reached, so only \"something needs a look\""
        fetches.isEmpty() -> "no bridge has notifications on"
        else -> "nothing new (already seen in the app, or held back by your switches)"
    }
    val unreached = if (missed > 0 && shown > 0) ", $missed bridge${if (missed > 1) "s" else ""} not reached" else ""
    return "Last push $at: $what$unreached. Took %.1f s.".format(java.util.Locale.ROOT, (done - received) / 1000.0)
}

/**
 * What an open app posts as phone notifications, beyond showing it on the Grove page: agent messages, and only
 * when the bridge applied this device's switches ([filtered]), so a muted worktree or quiet hours stay silent.
 * The open app marks what it got as seen, so a push arriving then finds nothing: without this a message that came
 * while the app was open, on any page but the Grove one, was never shown as a notification.
 */
fun postedWhileOpen(got: List<Notice>, filtered: Boolean): List<Notice> = if (filtered) got.filter { it.kind == "agent" } else emptyList()

/**
 * The on-screen connection's `notices.watch`: with this device's subscription when it has one, so the bridge applies its
 * switches to what it sends, and `live`, so it doesn't push to this phone what it is sending here. A push's short
 * connection asks its own way ([BridgeLink.missed]) and never says `live`.
 */
fun noticesWatch(sub: String?, since: Long = 0): String = JSONObject().put("t", "notices.watch")
    .also { if (sub != null) it.put("sub", sub).put("live", true) }
    .also { if (since > 0) it.put("since", since) }.toString()

/** Where `notices.watch` should start from: the last time this bridge's notices were seen, or a minute back the first time. */
fun watchSince(lastSeen: Long, now: Long): Long = if (lastSeen > 0) lastSeen else now - 60_000

fun newestAt(notices: List<Notice>, floor: Long): Long = maxOf(floor, notices.maxOfOrNull { it.at } ?: 0L)

// ---- the push itself --------------------------------------------------------------------

/** What Firebase carries (docs/bridge-protocol.md, `notify.subscribe`): how many, what kind, a pane to open. No words. */
data class PushData(val count: Int, val tag: String, val open: String?, val kind: String = "", val priority: String = "", val sub: String = "") {
    /** The channel for the bare notification, when the push is all there is to say: an agent message's priority, else the kind's. */
    val channel: String get() = if (kind == "agent" || tag == "msg") Channels.agent(priority) else Channels.of(tag)

    /** The pane key of an `open` path like `/?pane=w1:p1`, or null for a list of several. */
    val pane: String? get() = open?.substringAfter("pane=", "")?.substringBefore('&')?.ifEmpty { null }

    companion object {
        /** A UnifiedPush message is the same data as a JSON body (what the bridge POSTs to the endpoint). Anything unreadable is still a wake-up. */
        fun parseBody(body: ByteArray): PushData {
            val o = try { JSONObject(String(body, Charsets.UTF_8)) } catch (_: Exception) { return PushData(1, "", null) }
            return parse(listOf("count", "tag", "open", "kind", "priority", "sub").mapNotNull { k -> if (o.isNull(k)) null else k to o.opt(k).toString() }.toMap())
        }

        fun parse(data: Map<String, String>) = PushData(data["count"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1, data["tag"].orEmpty(), data["open"]?.takeIf { it.startsWith("/") }, data["kind"].orEmpty(), data["priority"].orEmpty(), data["sub"].orEmpty())
    }
}

// ---- asking the bridge ------------------------------------------------------------------

open class BridgeError(message: String) : Exception(message)

/** A request was handed to the connection and no answer came: it timed out, or the connection dropped after that point. What it carried may still have arrived. */
class BridgeTimeout(message: String = "The bridge didn't answer.") : BridgeError(message)

/**
 * How a secret's send ended, the one type that requests, the vault and `together` share, for files and typed values alike:
 * [NotSent] nothing left the phone (it failed, or was cancelled, before the message was handed to the connection): retry is offered;
 * [Unknown] it was handed over and no answer came (a timeout, or the connection dropped): it may have arrived, and is never later called sent;
 * [Sent] the bridge said ok; [Expired] and [Elsewhere] come from the bridge or the clock. [word] is what history records.
 */
enum class SendEnd(val word: String) {
    NotSent("not sent"), Unknown("may have arrived"), Sent("sent"), Expired("expired"), Elsewhere("answered elsewhere");

    companion object {
        /** How a request that left the bridge's list ended: a send of unknown fate stays unknown; otherwise the clock decides between expired and answered elsewhere. */
        fun gone(unknown: Boolean, lapsed: Boolean): SendEnd = if (unknown) Unknown else if (lapsed) Expired else Elsewhere
    }
}

/** What a send that was handed over and not answered raises: the fate of what it carried is [SendEnd.Unknown]. */
class SendUnknown(message: String) : BridgeError(message)

/** Numbers the requests sent on one connection and hands each answer (`ok` or `error`, by `id`) to whoever asked. */
class Calls {
    private val ids = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Msg>>()

    fun begin(): Pair<Int, CompletableDeferred<Msg>> {
        val id = ids.getAndIncrement()
        return id to CompletableDeferred<Msg>().also { pending[id] = it }
    }

    /** How many requests wait for an answer, and the id of the newest (for tests of what a connection does to them). */
    internal fun waiting(): Int = pending.size
    internal fun lastId(): Int = ids.get() - 1

    fun forget(id: Int) {
        pending.remove(id)
    }

    /** True when [m] answered a request. */
    fun offer(m: Msg): Boolean {
        val id = when (m) {
            is Msg.Ok -> m.id
            is Msg.Error -> m.id
            // The vault answers with its own messages, each carrying the id of the request it answers.
            is Msg.VaultStatus -> m.id
            is Msg.VaultRequested -> m.id
            is Msg.VaultResult -> m.id
            is Msg.SecretsPasskeys -> m.id
            is Msg.InboxAssigned -> m.id
            else -> null
        } ?: return false
        return pending.remove(id)?.complete(m) ?: false
    }

    fun failAll(why: String) {
        pending.keys.toList().forEach { id -> pending.remove(id)?.complete(Msg.Error(id, why, lost = true)) }
    }
}

/** What the notify screens ask through: one `{t, id, ...}` request, its `ok`, or a [BridgeError] with the bridge's own words. */
interface Link {
    suspend fun call(type: String, fields: JSONObject = JSONObject()): Msg.Ok

    /** Like [call], for a request the bridge answers with a message of its own (the vault's), which is handed back as it is. */
    suspend fun ask(type: String, fields: JSONObject = JSONObject(), timeoutMs: Long = 15_000): Msg = call(type, fields)

}
