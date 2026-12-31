package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicLong

sealed class Conn {
    data object Connecting : Conn()
    data object Online : Conn()
    data class Offline(val why: String) : Conn()
}

/**
 * One bridge: a WebSocket kept open while the app is on screen, reconnecting with a growing wait (see [awaitRetry]).
 * Who you are is Tailscale's business (the phone must be on the tailnet); the bridge answers
 * 401 or 403 when it can't tell or won't allow, and that is what [Conn.Offline] says.
 */
class BridgeClient(
    val bridge: Bridge, private val http: OkHttpClient, private val scope: CoroutineScope, private val cache: ChatCache? = null, private val uploads: UploadManager? = null,
    private val network: NetworkState = NetworkState(),
    private val sockets: WebSocket.Factory = http,
) : Link, FeedbackBridge {
    private val connFlow = MutableStateFlow<Conn>(Conn.Connecting)
    private val sessionFlow = MutableStateFlow<SessionView?>(null)
    private val groveFlow = MutableStateFlow<GroveState?>(null)
    private val ticketsFlow = MutableStateFlow<TicketList?>(null)
    private val reposFlow = MutableStateFlow<RepoList?>(null)
    private val runsFlow = MutableStateFlow<List<ActionRun>>(emptyList())
    private val log = ActionLog()
    private val nextId = AtomicLong(System.currentTimeMillis())
    private val versionFlow = MutableStateFlow("")
    private val updateFlow = MutableStateFlow<UpdateResult?>(null)
    val conn: StateFlow<Conn> = connFlow
    /** The bridge's build (a short commit), or empty until it has said. */
    val version: StateFlow<String> = versionFlow
    /** The answer to the last Check for updates, or null. */
    val update: StateFlow<UpdateResult?> = updateFlow
    val session: StateFlow<SessionView?> = sessionFlow
    val grove: StateFlow<GroveState?> = groveFlow
    private val boardsFlow = MutableStateFlow(0)
    /** Counts the boards the bridge sends, so a pull to refresh knows when one has come. */
    val boards: StateFlow<Int> = boardsFlow
    /** Prompts written in a chat, typed into their panes in order once the bridge has the session. */
    val outbox: Outbox? = cache?.let { c -> Outbox(bridge.id, c.store, { send(it) }) }
    /** The open chat of this bridge (one pane at a time). */
    /** Files of the agent's machine, for the visuals in a chat (needs the `files` extension). */
    val visuals = VisualLoader(HttpFileSource(bridge.url, http))
    val chat = ChatController(bridge, http, scope, cache, outbox) { send(it) }

    private val savedFlow = MutableStateFlow<List<ThreadInfo>>(emptyList())
    /** The chats this phone saved from this bridge, newest first: what can be read while it is away. */
    val saved: StateFlow<List<ThreadInfo>> = savedFlow

    /** Reads the saved chats again, off the main thread. */
    private fun refreshSaved() {
        val c = cache ?: return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { savedFlow.value = c.recent(bridge.id) }
    }

    init {
        chat.onSaved = ::refreshSaved
        // Big uploads (GH-82) outlive the chat; the ones a kill interrupted come back once this bridge is known (read off the main thread).
        uploads?.let { u ->
            chat.uploads = u
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { u.register(bridge.id, BigUploadApi(bridge.url, http)) }
        }
    }

    private val calls = Calls()
    /** grove's shared pins, names and use, where the bridge has the `pins` extension. */
    val pins = PinsController(
        bridge.id, { send(it) }, { newId() },
        patch = { change -> groveFlow.value = groveFlow.value?.let { g -> g.copy(rows = g.rows.map(change)) } },
        fail = { why -> publish { log.answered(GroveResult(newId(), "", "", false, why)) } },
    ).also { it.onlyLooking = { Shots.on } }
    private val secretsFlow = MutableStateFlow<List<PendingSecret>>(emptyList())
    private val secretFileLimitFlow = MutableStateFlow(0)
    /** The most bytes of a file this bridge takes as a one-off secret (0: it takes none: a small text file goes as a typed value). See [FileLimits]. */
    val secretFileLimit: StateFlow<Int> = secretFileLimitFlow
    /** Secret requests waiting for this phone's answer (`secrets.watch`); empty when the bridge has no secrets extension. */
    val secrets: StateFlow<List<PendingSecret>> = secretsFlow
    private val noticesFlow = MutableStateFlow<List<Notice>>(emptyList())
    /** The notices that came while the app was open (`notices.watch`), newest first, one per thing. */
    val notices: StateFlow<List<Notice>> = noticesFlow
    /** Called with each batch as it comes, so the app can remember what it has shown. */
    var onNotices: ((List<Notice>) -> Unit)? = null
    /** This device's subscription on the bridge, when it has one: the open app's `notices.watch` then carries it, and the bridge applies the device's switches to what it sends. */
    var subscription: () -> String? = { null }
    /** True when the current connection's watch carries a subscription, so what came over it already passed this device's switches. */
    @Volatile var filtered = false
        private set

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok = callOver(calls, { socket }, type, fields)
    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg = askOver(calls, { socket }, type, fields, timeoutMs)

    private val incomingFlow = MutableSharedFlow<String>(extraBufferCapacity = 1024)
    /** Every text frame the bridge sends, as it came, for screens that read their own messages (see PaneLink). */
    val incoming: SharedFlow<String> = incomingFlow
    val tickets: StateFlow<TicketList?> = ticketsFlow
    val repos: StateFlow<RepoList?> = reposFlow
    /** Actions sent from this phone and what grove answered, newest first. */
    val runs: StateFlow<List<ActionRun>> = runsFlow

    private val epicsFlow = MutableStateFlow<Map<String, Msg.Epic>>(emptyMap())
    /** The epic plans read so far, by [Epics.keyOf]. */
    val epics: StateFlow<Map<String, Msg.Epic>> = epicsFlow

    private val switchFlow = MutableStateFlow<Map<String, SwitchRead>>(emptyMap())
    /** The switch timelines read so far (`switch.get`), by the grove asked ("" for none); empty from a bridge that doesn't know them. */
    val switches: StateFlow<Map<String, SwitchRead>> = switchFlow

    private val usageFlow = MutableStateFlow<UsageState?>(null)
    /** This machine's answer to the Usage page's last `usage.summary`, or null before it asked. */
    val usage: StateFlow<UsageState?> = usageFlow
    @Volatile private var usageId = ""

    private val previewFlow = MutableStateFlow<PreviewState?>(null)
    /** The Servers page's state for the worktree it last asked about (`preview.list`, `preview.open`), or null before it asked. */
    val preview: StateFlow<PreviewState?> = previewFlow
    @Volatile private var previewId = ""
    /** What the pending `preview.open` was for: its port. */
    @Volatile private var previewOpening: Int? = null
    private val extensionsFlow = MutableStateFlow<Set<String>?>(null)
    /** The extensions the bridge says it runs (`bridge.extensions`), or null before it has said. A feature of an extension shows only where it is listed. */
    val extensions: StateFlow<Set<String>?> = extensionsFlow
    private val shareFlow = MutableStateFlow<ShareLinks?>(null)
    /** Watch links and the messages waiting on them, while some screen watches them (`share.watch`). */
    val shareLinks: StateFlow<ShareLinks?> = shareFlow
    private val inboxFlow = MutableStateFlow<InboxSnapshot?>(null)
    /** Taildrop inbox files and receiver state (`inbox.watch`), or null when the bridge has no inbox extension. */
    val inbox: StateFlow<InboxSnapshot?> = inboxFlow
    @Volatile private var inboxWatched = false

    private var job: Job? = null
    @Volatile private var socket: WebSocket? = null
    private val kicks = MutableStateFlow(0)
    /** The app has left the screen and the connection is only held in case it comes right back ([hide]). */
    @Volatile private var hidden = false
    /** When what this bridge sent was last seen here, for coming back from [hide]. */
    var seen: () -> Long = { 0L }
    /** Called each time the connection comes up. */
    var onOnline: (() -> Unit)? = null

    fun start() {
        show()
        if (job?.isActive == true) return
        refreshSaved()
        job = scope.launch {
            val backoff = Backoff()
            val needsNetwork = needsNetwork(bridge.url)
            while (true) {
                if (needsNetwork && !network.now.value.up) {
                    connFlow.value = Conn.Offline("This phone has no network.")
                    awaitRetry(0, true, network, kicks, network.now.value.arrivals to kicks.value)
                    backoff.reset()
                }
                val since = network.now.value.arrivals to kicks.value
                connFlow.value = Conn.Connecting
                val ended = CompletableDeferred<String>()
                val ws = sockets.newWebSocket(Request.Builder().url(BridgeAddress.wsUrl(bridge.url)).build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        backoff.reset()
                        connFlow.value = Conn.Online
                        inboxWatched = false
                        pins.connected()
                        webSocket.send("""{"t":"grove.watch"}""")
                        // Notices while the app is open need no Firebase. With a subscription the bridge applies this device's switches (muted worktrees, quiet hours) as it does to the push.
                        if (!hidden) watchNotices(webSocket)
                        webSocket.send("""{"t":"secrets.watch"}""") // a bridge without the secrets extension answers "unknown message", which is ignored
                        chat.connected()
                        uploads?.bridgeBack(bridge.id) // a cancel the bridge never confirmed is asked again
                        onOnline?.invoke()
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        incomingFlow.tryEmit(text)
                        Share.extensionsOf(text)?.let { exts ->
                            extensionsFlow.value = exts
                            pins.extensions(exts)
                            if (Inbox.supported(exts)) {
                                if (!inboxWatched) {
                                    inboxWatched = true
                                    webSocket.send(Inbox.WATCH)
                                }
                            } else {
                                inboxWatched = false
                                inboxFlow.value = null
                            }
                        }
                        if (pins.onMessage(text)) return
                        BigUploads.limitsOf(text)?.let { chat.bigLimits = it.limits }
                        Share.linksOf(text)?.let { shareFlow.value = it; return }
                        Switches.parse(text)?.let { switchFlow.value = switchFlow.value + (it.grove to it); return }
                        Usage.answerOf(text, usageId)?.let { usageId = ""; usageFlow.value = it; return }
                        Preview.answerOf(text, previewId)?.let { onPreview(it); return }
                        chat.onMessage(text)
                        if (outbox?.onMessage(text) == true) return
                        val m = parseMessage(text)
                        if (m != null && calls.offer(m)) return
                        when (m) {
                            is Msg.Session -> {
                                sessionFlow.value = m.view
                                if (m.version.isNotEmpty()) versionFlow.value = m.version
                                if (m.view.connected) { outbox?.session(m.view.panes); pins.session(m.view.panes) }
                            }
                            is Msg.Version -> versionFlow.value = m.version
                            is Msg.SecretsPending -> { secretFileLimitFlow.value = FileLimits.of(m.files, m.fileMax); secretsFlow.value = m.requests }
                            is Msg.Update -> updateFlow.value = m.result
                            is Msg.Grove -> { chat.helpers(helperIds(m.state.rows)); groveFlow.value = m.state; if (m.state.remote) boardsFlow.value++ }
                            // Off screen nothing is taken as seen: the bridge pushes what this connection may have swallowed.
                            is Msg.Notices -> if (!hidden) {
                                noticesFlow.value = NoticeText.latestPerTag(noticesFlow.value + m.notices).asReversed().take(20)
                                onNotices?.invoke(m.notices)
                            }
                            is Msg.Epic -> epicsFlow.value = epicsFlow.value + (Epics.keyOf(m.grove, m.epic) to m)
                            is Msg.Inbox -> inboxFlow.value = m.snapshot
                            else -> when (val a = parseActionMessage(text)) {
                                is ActionMsg.Result -> publish { log.answered(a.result) }
                                is ActionMsg.Tickets -> ticketsFlow.value = a.list
                                is ActionMsg.Repos -> reposFlow.value = a.list
                                null -> {} // events and answers the app doesn't use yet
                            }
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        calls.failAll("The connection to the bridge closed.")
                        ended.complete(connectionProblem(null, "the bridge closed the connection"))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val why = connectionProblem(response?.code, t.message) + (if (response == null) " (${bridge.url})" else "")
                        calls.failAll(why)
                        ended.complete(why)
                    }
                })
                socket = ws
                val why = try { ended.await() } finally { ws.cancel() }
                connFlow.value = Conn.Offline(why)
                secretsFlow.value = emptyList() // what was waiting can no longer be answered from here
                secretFileLimitFlow.value = 0
                inboxWatched = false
                inboxFlow.value = null
                switchFlow.value = emptyMap()
                outbox?.disconnected()
                unanswered(why)
                if (awaitRetry(backoff.next(), needsNetwork, network, kicks, since)) backoff.reset()
            }
        }
    }

    /** What was asked on a connection that is gone won't be answered on the next: the bridge answers only the socket that asked. */
    private fun unanswered(why: String) {
        if (previewFlow.value is PreviewState.Asking || previewId.isNotEmpty()) { previewId = ""; previewFlow.value = PreviewState.Missing("Offline: $why") }
        if (usageFlow.value == UsageState.Asking) usageFlow.value = UsageState.Missing("Offline: $why")
        publish { log.connectionLost() }
    }

    /** Sends one message; false when there is no open connection (the caller shows that). */
    /** Everything this app says to a bridge after connecting goes through here or [askOver], so screenshot mode is checked in both. */
    fun send(json: String): Boolean = Shots.allows(json) && socket?.send(json) ?: false

    private fun publish(change: () -> Unit) = synchronized(log) { change(); runsFlow.value = log.runs }

    fun newId(): String = nextId.incrementAndGet().toString()

    /** Sends a `grove.do` built by [GroveDo] and keeps it on screen until grove answers. */
    fun act(id: String, action: String, subject: String, frame: String): Boolean {
        if (!send(frame)) return false
        publish { log.started(id, action, actionLabel(action, subject)) }
        return true
    }

    /** A tap that couldn't be sent: say so where the result would have shown. */
    fun notOnline() = publish { log.answered(GroveResult(newId(), "", "", false, if (Shots.on) Shots.WHY else "Not connected to the bridge. Try again once it is online.")) }

    fun dismissRun(id: String) = publish { log.dismiss(id) }

    /** Settings → Check for updates: asks the bridge to update itself; the answer arrives as [update]. */
    fun checkForUpdate() {
        updateFlow.value = null
        send("""{"t":"update.check"}""")
    }

    /** Asks this machine for its usage over [days] days; the answer (or why there is none) arrives as [usage]. */
    fun askUsage(days: Int, force: Boolean = false) {
        val id = "usage-" + newId()
        usageId = id
        usageFlow.value = UsageState.Asking
        if (!send(Usage.summary(id, days, force))) {
            usageId = ""
            usageFlow.value = UsageState.Missing((connFlow.value as? Conn.Offline)?.why?.let { "Offline: $it" } ?: "Not connected yet.")
        }
    }

    /** Asks which ports [r]'s worktree listens on; the answer (or why there is none) arrives as [preview]. */
    fun askPreview(grove: String, repo: String, folder: String) {
        val id = "preview-" + newId()
        previewId = id
        previewOpening = null
        previewFlow.value = PreviewState.Asking
        if (!send(Preview.list(id, grove, repo, folder))) failPreview()
    }

    /** Asks the bridge for a link to [port] of that worktree; it arrives in [preview]'s `link`. */
    fun openPreview(grove: String, repo: String, folder: String, port: Int) {
        val ports = (previewFlow.value as? PreviewState.Ports) ?: return
        val id = "preview-" + newId()
        previewId = id
        previewOpening = port
        previewFlow.value = ports.copy(opening = port, link = null, note = "")
        if (!send(Preview.open(id, grove, repo, folder, port))) failPreview()
    }

    /** Takes a link off the bridge once the page is done with it (`preview.close`); it answers ok, which nothing waits for. */
    fun closePreview(path: String) { send(Preview.close("preview-" + newId(), path)) }

    private fun failPreview() {
        previewId = ""
        previewOpening = null
        previewFlow.value = PreviewState.Missing((connFlow.value as? Conn.Offline)?.why?.let { "Offline: $it" } ?: "Not connected yet.")
    }

    private fun onPreview(a: Preview.Answer) {
        val opening = previewOpening
        previewId = ""
        previewOpening = null
        val was = previewFlow.value as? PreviewState.Ports
        previewFlow.value = when (a) {
            is Preview.Answer.Ports -> PreviewState.Ports(a.ports)
            is Preview.Answer.Opened -> (was ?: PreviewState.Ports(emptyList())).copy(opening = null, link = a.link, note = "")
            // A refusal to open keeps the list: the port may have gone, and the bridge says so.
            is Preview.Answer.Failed -> if (opening != null && was != null) was.copy(opening = null, note = a.why) else PreviewState.Missing(a.why)
        }
    }

    /** Sends one share request (`share.*`) and waits for the bridge's answer to it, or its own words for why not. */
    suspend fun share(type: String, fields: JSONObject): ShareReply {
        val id = "share-" + newId()
        val frame = JSONObject(fields.toString()).put("t", type).put("id", id).toString()
        // Online first: right after the app opens (a link was tapped) the connection may still be coming up.
        val online = withTimeoutOrNull(10_000) { connFlow.first { it == Conn.Online } }
        if (online == null) return ShareReply.Failed((connFlow.value as? Conn.Offline)?.why?.let { "Can't reach ${bridge.name}: $it" } ?: "Can't reach ${bridge.name} yet.")
        return try {
            withTimeoutOrNull(15_000) {
                // Listen before sending, so a quick answer isn't missed.
                incoming.onSubscription { if (!send(frame)) throw BridgeError("Not connected to the bridge.") }.mapNotNull { Share.answerOf(it, id) }.first()
            } ?: ShareReply.Failed("The bridge didn't answer.")
        } catch (e: BridgeError) {
            ShareReply.Failed(e.message ?: "Not connected to the bridge.")
        }
    }

    override suspend fun feedback(type: String, fields: JSONObject, timeoutMs: Long): JSONObject? {
        val id = "feedback-" + newId()
        val frame = JSONObject(fields.toString()).put("t", type).put("id", id).toString()
        return withTimeoutOrNull(timeoutMs) {
            incoming.onSubscription { if (!send(frame)) throw BridgeError("Not connected to the bridge.") }
                .mapNotNull { text -> if (!text.contains(id)) null else try { JSONObject(text).takeIf { it.optString("id") == id } } catch (e: Exception) { null } }
                .first()
        }
    }

    override suspend fun uploadPicture(name: String, bytes: ByteArray): Pair<String?, String?> = withContext(Dispatchers.IO) {
        if (Shots.refuse()) return@withContext null to Shots.WHY
        val req = Request.Builder().url(bridge.url + "/upload").header("X-Filename", name).post(bytes.toRequestBody("application/octet-stream".toMediaTypeOrNull())).build()
        try {
            http.newCall(req).execute().use { readUploadAnswer(it.code, it.body?.string().orEmpty()) }
        } catch (e: IOException) {
            null to (e.message ?: "failed")
        }
    }

    /** Starts (or stops) the live list of watch links; a bridge without share links answers an error, which [shareLinks] ignores. */
    fun watchShare(on: Boolean) {
        if (!on) { send("""{"t":"share.unwatch","id":"share-unwatch"}"""); return }
        send("""{"t":"share.watch","id":"share-watch"}""")
    }

    private fun watchNotices(ws: WebSocket, since: Long = 0) {
        val sub = subscription()
        filtered = sub != null
        ws.send(noticesWatch(sub, since))
    }

    /** The app has left the screen: the bridge is told to push again, before the connection goes. */
    fun hide() {
        hidden = true
        send("""{"t":"notices.unwatch"}""")
    }

    /** Back on screen with the connection still up: listens again, from what was last seen. */
    fun show() {
        if (!hidden) return
        hidden = false
        if (connFlow.value == Conn.Online) socket?.let { watchNotices(it, seen()) }
    }

    /** Tries a bridge that isn't connected again now (a pull to refresh). */
    fun retryNow() { kicks.value++ }

    fun stop() {
        hidden = false
        outbox?.disconnected()
        job?.cancel()
        job = null
        socket?.cancel()
        socket = null
        // The cancelled job never reaches its own clean-up (leaving the app lands here): without this a run stays "…" for good.
        unanswered("the app was in the background")
    }
}
