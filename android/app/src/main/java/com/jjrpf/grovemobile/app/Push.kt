package com.jjrpf.grovemobile.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

// Push on the phone: Firebase's token, what is remembered, and what happens when a data message
// arrives with the app closed. The decisions (what a notice says, which one wins, where to start
// asking from) are in Notices.kt and tested on the JVM; this file is the part that needs Android.

/** Firebase, when the build has the person's own `google-services.json` (BuildConfig.PUSH); otherwise push is simply off. */
class FirebaseTokens(private val context: Context) : Tokens {
    override val supported: Boolean by lazy {
        com.jjrpf.grovemobile.BuildConfig.PUSH &&
            try { FirebaseApp.getApps(context).isNotEmpty() || FirebaseApp.initializeApp(context) != null } catch (_: Exception) { false }
    }

    override suspend fun token(): String? {
        if (!supported) return null
        val store = PrefsPushStore(context)
        return suspendCancellableCoroutine { cont ->
            FirebaseMessaging.getInstance().token.addOnCompleteListener {
                // Remembered so a later rotation (onNewToken) can find the subscription made with this one.
                val t = if (it.isSuccessful) it.result else null
                if (t != null) store.token = t
                cont.resume(t)
            }
        }
    }
}

class PrefsPushStore(context: Context) : PushStore {
    private val p = context.getSharedPreferences("grove-push", Context.MODE_PRIVATE)

    var token: String?
        get() = p.getString("token", null)
        set(v) = p.edit().putString("token", v).apply()

    override fun enabled(): Set<String> = p.getStringSet("enabled", emptySet())!!.toSet()
    override fun setEnabled(bridge: String, on: Boolean) = p.edit().putStringSet("enabled", if (on) enabled() + bridge else enabled() - bridge).apply()
    override fun lastSeen(bridge: String): Long = p.getLong("seen.$bridge", 0L)
    override fun setLastSeen(bridge: String, at: Long) = p.edit().putLong("seen.$bridge", at).apply()
    override fun subId(bridge: String): String? = p.getString("sub.$bridge", null)
    override fun setSubId(bridge: String, id: String?) = p.edit().also { if (id == null) it.remove("sub.$bridge") else it.putString("sub.$bridge", id) }.apply()
    override fun method(bridge: String): String? = p.getString("method.$bridge", null)
    override fun setMethod(bridge: String, method: String) = p.edit().putString("method.$bridge", method).apply()
    override fun endpoint(bridge: String): String? = p.getString("endpoint.$bridge", null)
    override fun setEndpoint(bridge: String, endpoint: String?) = p.edit().also { if (endpoint == null) it.remove("endpoint.$bridge") else it.putString("endpoint.$bridge", endpoint) }.apply()
    override fun group(bridge: String): Boolean = p.getBoolean("group.$bridge", true)
    override fun setGroup(bridge: String, on: Boolean) = p.edit().putBoolean("group.$bridge", on).apply()
    override fun groupConfirmed(bridge: String): String? = p.getString("groupConfirmed.$bridge", null)
    override fun setGroupConfirmed(bridge: String, confirmed: String) = p.edit().putString("groupConfirmed.$bridge", confirmed).apply()

    /** How the last push went, in words (see [wakeReport]), so a real phone's delivery can be checked from the app. */
    var lastWake: String
        get() = p.getString("lastWake", "").orEmpty()
        set(v) = p.edit().putString("lastWake", v).apply()
}

/** One short connection to a bridge, for when the app is closed: ask, listen a moment, hang up. */
class BridgeLink(private val bridge: Bridge, private val http: WebSocket.Factory) : Link {
    private val calls = Calls()
    private var socket: WebSocket? = null
    private val opened = CompletableDeferred<Unit>()
    val notices = ArrayList<Notice>()
    /** The panes the bridge reported on connecting, for the ongoing notification and the widget (#76). */
    @Volatile var session: SessionView? = null

    suspend fun open(timeoutMs: Long = 8_000): Boolean {
        socket = http.newWebSocket(Request.Builder().url(BridgeAddress.wsUrl(bridge.url)).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = parseMessage(text) ?: return
                if (calls.offer(m)) return
                if (m is Msg.Notices) synchronized(notices) { notices += m.notices }
                if (m is Msg.Session) session = m.view
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { calls.failAll("The connection to the bridge closed.") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                calls.failAll(connectionProblem(response?.code, t.message))
                opened.completeExceptionally(t)
            }
        })
        return withTimeoutOrNull(timeoutMs) { try { opened.await(); true } catch (_: Exception) { false } } ?: false
    }

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok = callOver(calls, { socket }, type, fields)
    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg = askOver(calls, { socket }, type, fields, timeoutMs)

    /**
     * Asks for what the bridge sent after [since]. With [sub], only what this device's switches let through (the bridge
     * applies them, as for the push). The bridge answers in the order it was asked, so a request it doesn't know, sent
     * right after, comes back once the answer is in: the connection can be hung up then, not after a fixed [waitMs].
     */
    suspend fun missed(since: Long, sub: String?, waitMs: Long = 2_500): List<Notice> {
        socket?.send(JSONObject().put("t", "notices.watch").put("since", since).also { if (sub != null) it.put("sub", sub) }.toString())
        try { ask("wake.done", JSONObject(), waitMs) } catch (_: BridgeError) {}
        return synchronized(notices) { notices.toList() }
    }

    /** Waits up to [waitMs] for the bridge's panes; null if they didn't come (or herdr isn't reachable). */
    suspend fun panes(waitMs: Long = 400): List<Pane>? {
        val end = System.currentTimeMillis() + waitMs
        while (session == null && System.currentTimeMillis() < end) kotlinx.coroutines.delay(100)
        return session?.takeIf { it.connected }?.panes
    }

    fun close() { socket?.close(1000, null); socket?.cancel() }
}

object Net {
    val client: OkHttpClient by lazy { OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).connectTimeout(8, TimeUnit.SECONDS).build() }
    /** The on-screen app's: its connections, uploads and downloads share one pool, emptied once the app is left ([AppModel.stop]). */
    val app: OkHttpClient by lazy { OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build() }
}

/** The phone's own notifications, as [planNotifications] lays them out: one per thing, grouped, on two channels. */
object NoticeShower {
    private const val GROUP = "grove-notices"
    const val EXTRA_BRIDGE = "bridge"
    const val EXTRA_PANE = "pane"
    const val EXTRA_INBOX = "inbox"
    const val EXTRA_INBOX_FILE = "inbox_file"

    fun allowed(context: Context) = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /** "Waiting on you" pops up (high importance); the rest arrive quietly in the shade. The phone's settings can change either. */
    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(Channels.NEEDS_YOU) == null) nm.createNotificationChannel(NotificationChannel(Channels.NEEDS_YOU, "Waiting on you", NotificationManager.IMPORTANCE_HIGH).apply { description = "An agent is blocked until you answer it" })
        if (nm.getNotificationChannel(Channels.UPDATES) == null) nm.createNotificationChannel(NotificationChannel(Channels.UPDATES, "Grove updates", NotificationManager.IMPORTANCE_DEFAULT).apply { description = "An agent finished, your PRs changing, review requests" })
        // Agent messages: one channel per priority, so the phone's own settings can quiet low ones and keep urgent ones loud.
        val groupId = "agent-messages"
        if (nm.getNotificationChannelGroup(groupId) == null) nm.createNotificationChannelGroup(NotificationChannelGroup(groupId, "Agent messages"))
        fun agent(id: String, name: String, importance: Int, what: String) {
            if (nm.getNotificationChannel(id) != null) return
            nm.createNotificationChannel(NotificationChannel(id, name, importance).apply {
                description = what
                group = groupId
                if (id == Channels.AGENT_URGENT) enableVibration(true)
            })
        }
        agent(Channels.AGENT_LOW, "Agent messages: low", NotificationManager.IMPORTANCE_LOW, "What an agent or script sends with grove notify --priority low: silent, in the shade")
        agent(Channels.AGENT_DEFAULT, "Agent messages", NotificationManager.IMPORTANCE_DEFAULT, "What an agent or script sends with grove notify")
        agent(Channels.AGENT_HIGH, "Agent messages: high", NotificationManager.IMPORTANCE_HIGH, "grove notify --priority high: pops up")
        agent(Channels.AGENT_URGENT, "Agent messages: urgent", NotificationManager.IMPORTANCE_HIGH, "grove notify --priority urgent: pops up and vibrates")
        if (nm.getNotificationChannel(Channels.OLD) != null) nm.deleteNotificationChannel(Channels.OLD)
    }

    fun show(context: Context, bridge: Bridge, notices: List<Notice>) {
        if (notices.isEmpty() || !allowed(context)) return
        ensureChannels(context)
        val nm = NotificationManagerCompat.from(context)
        for (p in planNotifications(bridge.id, notices)) {
            val id = p.key.hashCode()
            val b = build(context, p, id).setGroup(GROUP)
            if (p.summary) b.setGroupSummary(true).setStyle(NotificationCompat.InboxStyle().also { st -> p.lines.forEach { st.addLine(it) } })
            nm.notify(id, b.build())
        }
    }

    /** The push alone, with no words: how many, and a tap that opens the app. */
    fun showBare(context: Context, push: PushData) {
        if (!allowed(context)) return
        ensureChannels(context)
        val pi = PendingIntent.getActivity(context, 0, Intent(context, AppActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = if (push.count == 1) "Something needs a look" else "${push.count} updates"
        NotificationManagerCompat.from(context).notify("bare".hashCode(), NotificationCompat.Builder(context, push.channel).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle("Grove").setContentText("$text. The bridge couldn't be reached to say what; open the app.").setAutoCancel(true).setContentIntent(pi).setGroup(GROUP).build())
    }

    /** A tap opens the PR's page in the browser, or the app on that bridge (and the pane, when there is one). */
    private fun build(context: Context, p: Planned, id: Int): NotificationCompat.Builder {
        val intent = when (val t = p.tap) {
            is Tap.Web -> Intent(Intent.ACTION_VIEW, Uri.parse(t.url))
            is Tap.PaneOf -> Intent(context, AppActivity::class.java).putExtra(EXTRA_BRIDGE, t.bridge).putExtra(EXTRA_PANE, t.pane)
            is Tap.BridgeOf -> Intent(context, AppActivity::class.java).putExtra(EXTRA_BRIDGE, t.bridge)
            is Tap.InboxOf -> Intent(context, AppActivity::class.java).putExtra(EXTRA_BRIDGE, t.bridge).putExtra(EXTRA_INBOX, true).also {
                if (t.file != null) it.putExtra(EXTRA_INBOX_FILE, t.file)
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val urgent = Channels.loud(p.channel)
        return NotificationCompat.Builder(context, p.channel).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(p.shown.title).setContentText(p.shown.body).setStyle(NotificationCompat.BigTextStyle().bigText(p.shown.body))
            .setAutoCancel(true).setContentIntent(pi)
            .setCategory(if (urgent) Notification.CATEGORY_REMINDER else Notification.CATEGORY_STATUS)
            .setPriority(when { urgent -> NotificationCompat.PRIORITY_HIGH; p.channel == Channels.AGENT_LOW -> NotificationCompat.PRIORITY_LOW; else -> NotificationCompat.PRIORITY_DEFAULT }) // Android 7, before channels
    }
}

/**
 * A wake-up, however it came (a Firebase data message, a UnifiedPush message). The push has no words, so for the bridge that
 * sent it (see [wakeTargets]; every bridge this phone asked to push to, when it can't be told), connect over the tailnet, ask
 * what it hasn't seen (`notices.watch` with `since`), show it, and hang up.
 */
internal suspend fun handleWake(context: Context, push: PushData, only: String? = null, received: Long = System.currentTimeMillis()) {
    val store = PrefsPushStore(context)
    val prefs = context.getSharedPreferences("grove-native", 0)
    val bridges = wakeTargets(BridgeList.decode(prefs.getString("bridges", null)), store.enabled(), store::subId, push.sub, only)
    if (only != null && bridges.isEmpty()) return
    // Firebase allows a data message about 10 seconds of work, and a high-priority one lifts Doze only that
    // long. So the bridges to ask are asked at once (a push from a bridge that doesn't name itself asks all), each within 6 s to
    // connect and 2.5 s to answer, and whatever hasn't answered by then counts as not reached.
    val read = java.util.concurrent.ConcurrentHashMap<String, List<Pane>>()
    val fetches = kotlinx.coroutines.coroutineScope {
        bridges.map { b -> async(Dispatchers.IO) { withTimeoutOrNull(9_000) { fetchMissed(b, store, read) } ?: WakeFetch(b.id, false, emptyList()) } }.awaitAll()
    }
    // The ongoing notification and the widget move with each push too, from the panes the same connection saw.
    val settings = Settings.decode(prefs.getString("settings", null))
    val all = BridgeList.decode(prefs.getString("bridges", null))
    if (settings.ongoing || OngoingUi.hasWidgets(context)) {
        OngoingUi.refresh(context, all.mapNotNull { b -> read[b.id]?.let { BridgePanes(b, it) } }, { settings.hidden(it) }, all, settings.ongoing)
    }
    val outcome = wakeOutcome(fetches, AppVisible.now)
    for ((id, got) in outcome.show) {
        val b = bridges.first { it.id == id }
        NoticeShower.show(context, b, got)
        store.setLastSeen(id, newestAt(got, store.lastSeen(id)))
    }
    if (outcome.bare) NoticeShower.showBare(context, push)
    store.lastWake = wakeReport(received, fetches, outcome, System.currentTimeMillis())
    Net.client.connectionPool.evictAll() // nothing of the wake is left to ping once it has its answer
}

private suspend fun fetchMissed(b: Bridge, store: PrefsPushStore, read: MutableMap<String, List<Pane>>): WakeFetch {
    val link = BridgeLink(b, Net.client)
    return try {
        if (!link.open(6_000)) WakeFetch(b.id, false, emptyList())
        else WakeFetch(b.id, true, link.missed(watchSince(store.lastSeen(b.id), System.currentTimeMillis()), store.subId(b.id))).also {
            link.panes()?.let { panes -> read[b.id] = panes }
        }
    } finally {
        link.close()
    }
}

/** This phone's address changed: every one of [bridgeIds] is told, or its notices stop arriving. */
internal suspend fun resubscribeBridges(context: Context, bridgeIds: List<String>, tokens: Tokens, address: String, old: String?, store: PrefsPushStore) {
    val label = deviceLabel()
    val bridges = BridgeList.decode(context.getSharedPreferences("grove-native", 0).getString("bridges", null)).filter { it.id in bridgeIds }
    for (b in bridges) {
        val link = BridgeLink(b, Net.client)
        try {
            if (link.open()) NotifyController.resubscribe(b.id, link, tokens, address, old, label, store)
        } catch (_: BridgeError) {
        } finally {
            link.close()
        }
    }
}

/** A Firebase data message wakes this with the app closed, and no service of ours is running. */
class GroveMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val received = System.currentTimeMillis()
        runBlocking(Dispatchers.IO) { handleWake(this@GroveMessagingService, PushData.parse(message.data), received = received) }
    }

    /** Firebase rotated the token: every bridge that pushes to this phone by Firebase has to be told, or its notices stop arriving. */
    override fun onNewToken(token: String) {
        val store = PrefsPushStore(this)
        val old = store.token
        store.token = token
        // A bridge that wakes this phone by UnifiedPush has nothing to do with Firebase's token.
        val ids = store.enabled().filter { store.method(it) != PushMethod.UNIFIED }
        runBlocking(Dispatchers.IO) { resubscribeBridges(this@GroveMessagingService, ids, FirebaseTokensPlain, token, old, store) }
    }
}

/** Names Firebase's delivery for [NotifyController.resubscribe] when no Android context is at hand to build a [FirebaseTokens]. */
private object FirebaseTokensPlain : Tokens {
    override val supported = true
    override suspend fun token(): String? = null
}

fun deviceLabel(): String = "Android · ${Build.MODEL}".take(60)
