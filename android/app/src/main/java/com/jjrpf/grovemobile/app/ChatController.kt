package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/** A photo or file on its way to the bridge's machine, where the agent can read it. */
data class Attachment(val id: Int, val name: String, val state: State, val path: String = "", val error: String = "", val preview: String = "", val upload: UploadView? = null) {
    /** [Held]: a big upload that is waiting for the person (paused, asking about mobile data, to be picked again) or for the bridge: it doesn't stop a message from being sent. */
    enum class State { Uploading, Done, Failed, Held }

    /** This attachment as a big upload's [v] has it now: the upload's own phase says how it is going. */
    fun viewed(v: UploadView) = copy(
        upload = v, path = v.path, error = v.error,
        state = when { v.phase == UploadPhase.Done -> State.Done; v.phase == UploadPhase.Failed -> State.Failed; v.phase.blocksSend -> State.Uploading; else -> State.Held },
    )
}

/** What `POST /upload` answered, in words: the path to put in a message as `@<path>`, or why not. */
fun readUploadAnswer(status: Int, body: String): Pair<String?, String?> {
    val j = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
    if (status in 200..299) return j.optString("path").ifEmpty { null }?.let { it to null } ?: (null to "The bridge didn't say where it saved the file.")
    return null to j.optString("error").ifEmpty { "Upload failed ($status)" }
}

const val MAX_UPLOAD = 26_214_400L

/**
 * One bridge's open chat: at most one pane at a time, as the protocol has it. It opens the chat,
 * folds the bridge's messages into [state], and sends text, dialog answers and attachments.
 * [send] writes one text frame to the bridge's WebSocket, false when it isn't open.
 *
 * With a [cache], the conversation is saved as it changes and shown from the phone when the
 * bridge can't be reached; what you write goes through the bridge's [outbox], so it waits there,
 * visibly, until the bridge is back, and is typed once (docs/how-we-work.md, "Offline chats").
 */
class ChatController(
    private val bridge: Bridge,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val cache: ChatCache? = null,
    private val outbox: Outbox? = null,
    private val io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    private val saveDelayMs: Long = 1_500,
    private val send: (String) -> Boolean,
) {
    private val stateFlow = MutableStateFlow(ChatState())
    private val paneFlow = MutableStateFlow<String?>(null)
    private val attachFlow = MutableStateFlow<List<Attachment>>(emptyList())
    private val noticeFlow = MutableStateFlow("")
    private val commandsFlow = MutableStateFlow<List<SlashCommand>>(emptyList())
    private var nextId = 1
    private var watchingUploads: Job? = null
    /** What the bridge takes for big files (`bridge.bigUploads`), or null: then `POST /upload` and its 25 MB are all there is. */
    @Volatile var bigLimits: BigLimits? = null
    /** The app's uploads, which go on when this chat is closed; null where there is no foreground service (tests, the legacy shell). */
    var uploads: UploadManager? = null
        set(m) {
            field = m
            watchingUploads?.cancel()
            watchingUploads = m?.let { mm -> scope.launch { mm.views.collect { syncUploads(it) } } }
        }
    private var info: ThreadInfo? = null
    /** A helper's chat is only passing through: it isn't saved on the phone (it is no chat-list entry), and what
     *  you write is sent at once, since the outbox waits for panes the session lists and it mostly doesn't list a helper's. */
    private var passing = false
    @Volatile private var helperPanes: Set<String> = emptySet()
    private var saving: Job? = null
    /** Called after the chat was written to the phone. */
    var onSaved: (() -> Unit)? = null
    val state: StateFlow<ChatState> = stateFlow
    val pane: StateFlow<String?> = paneFlow
    val attachments: StateFlow<List<Attachment>> = attachFlow
    /** The last thing the bridge refused or couldn't do, for a line under the transcript; empty when fine. */
    val notice: StateFlow<String> = noticeFlow
    /** The slash commands the open pane's agent offers, for the menu over the box; empty until the bridge answers (or when it has none). */
    val commands: StateFlow<List<SlashCommand>> = commandsFlow

    /** Opens [pane]'s chat; [about] is the pane as the session has it, kept with the saved chat. */
    fun open(pane: String, about: Pane? = null) {
        if (paneFlow.value == pane && passing == !about?.helper.isNullOrEmpty()) return
        paneFlow.value = pane
        passing = !about?.helper.isNullOrEmpty()
        info = if (passing) null else about?.let { ThreadInfo.of(bridge.id, it) } ?: ThreadInfo(bridge.id, pane)
        stateFlow.value = ChatState()
        // Uploads that went on while the chat was closed (or that a kill interrupted) are still this chat's.
        attachFlow.value = emptyList()
        uploads?.let { syncUploads(it.views.value) }
        noticeFlow.value = ""
        commandsFlow.value = emptyList()
        val sent = send(ChatSend.open(pane))
        if (sent) send(ChatSend.commands(pane))
        if (!sent) stateFlow.value = ChatState(note = "Not connected. It will open when the bridge is back.")
        val c = cache?.takeUnless { passing } ?: return
        scope.launch {
            val saved = withContext(io) { c.load(bridge.id, pane) } ?: return@launch
            // Only if the bridge hasn't sent the conversation meanwhile.
            val now = stateFlow.value
            if (paneFlow.value == pane && now.items.isEmpty() && now.resets == 0) {
                stateFlow.value = now.fromCache(saved)
                if (info?.agent.isNullOrEmpty()) info = saved.info.copy(savedAt = 0, bytes = 0)
            }
        }
    }

    /** The board's helpers' panes. One opened before the board named it (from a notification) was an ordinary chat:
     *  what that saved, or was about to, is dropped. */
    fun helpers(panes: Set<String>) {
        helperPanes = panes
        if (info?.pane in panes) {
            saving?.cancel()
            info = null
            passing = true
        }
        val c = cache ?: return
        if (panes.isEmpty()) return
        scope.launch {
            // Every one is tried, so no short circuit.
            if (withContext(io) { panes.count { c.delete(bridge.id, it) } } > 0) onSaved?.invoke()
        }
    }

    fun close() {
        if (paneFlow.value == null) return
        send(ChatSend.CLOSE)
        saveNow()
        paneFlow.value = null
    }

    /** The connection came (back): the bridge forgets what a connection watched, so ask again. */
    fun connected() {
        paneFlow.value?.let { send(ChatSend.open(it)); send(ChatSend.commands(it)) }
    }

    /** A frame from the bridge. Anything about another pane is dropped. */
    fun onMessage(text: String) {
        val open = paneFlow.value ?: return
        when (val m = parseChatMessage(text) ?: return) {
            is ChatMsg.Items -> if (m.pane == open) { stateFlow.value = stateFlow.value.apply(m); saveSoon() }
            is ChatMsg.Unavailable -> if (m.pane == open) stateFlow.value = stateFlow.value.unavailable(m.reason)
            is ChatMsg.Commands -> if (m.pane == open) commandsFlow.value = m.commands
            is ChatMsg.Failed -> noticeFlow.value = m.message
            is ChatMsg.Prompt -> if (m.pane == open) stateFlow.value = stateFlow.value.copy(prompt = m.prompt)
        }
    }

    /** What the bridge sent, saved a moment later: a streamed answer is written once, not per word. */
    private fun saveSoon() {
        if (cache == null) return
        saving?.cancel()
        saving = scope.launch {
            delay(saveDelayMs)
            val i = info
            if (i != null && paneFlow.value == i.pane) write(i, stateFlow.value)
        }
    }

    /** Leaving the chat: a save still waiting is written now. */
    private fun saveNow() {
        if (saving?.isActive != true) return
        saving?.cancel()
        val i = info ?: return
        val st = stateFlow.value
        scope.launch { write(i, st) }
    }

    private suspend fun write(i: ThreadInfo, st: ChatState) {
        val c = cache ?: return
        // What came from the phone itself needn't be written back; an empty chat isn't worth keeping.
        if (st.savedAt > 0 || st.items.isEmpty()) return
        // Asked again on the way out: the board may have named it a helper's while this save waited.
        withContext(io) { if (i.pane !in helperPanes) c.save(i, st.items, st.meta) }
        onSaved?.invoke()
    }

    /** The open pane's prompts waiting in the outbox, oldest first. */
    val pending: kotlinx.coroutines.flow.Flow<List<OutboxEntry>> =
        (outbox?.entries ?: MutableStateFlow(emptyList())).let { e -> kotlinx.coroutines.flow.combine(e, paneFlow) { list, p -> list.filter { it.pane == p } } }

    private fun deliver(frame: String): Boolean {
        noticeFlow.value = ""
        if (send(frame)) return true
        noticeFlow.value = if (Shots.on) Shots.WHY else "Not connected."
        return false
    }

    /** Sends the typed text with the finished attachments. False when nothing was sent (nothing to send, or one is still uploading). */
    fun submit(typed: String, agent: String): Boolean {
        val pane = paneFlow.value ?: return false
        if (Shots.refuse()) return false
        if (attachFlow.value.any { it.state == Attachment.State.Uploading }) { noticeFlow.value = "Still uploading…"; return false }
        val text = ChatSend.text(typed, attachFlow.value.filter { it.state == Attachment.State.Done }.map { it.path }) ?: return false
        if (outbox != null && !passing) {
            // Saved first, then typed when the bridge can: written offline, it waits and shows as pending.
            noticeFlow.value = ""
            outbox.add(pane, text, ChatSend.clears(text, agent), info?.workspace.orEmpty())
        } else if (!deliver(ChatSend.message(ChatSend.ID_PREFIX + nextId++, pane, text, agent))) return false
        // What was sent is forgotten. A big upload that isn't done stays in the list for the next message: it is not cancelled by sending.
        val sentOut = attachFlow.value
        attachFlow.value = sentOut.filter { it.upload != null && it.state != Attachment.State.Done }
        sentOut.forEach { a -> a.upload?.let { if (a.state == Attachment.State.Done) uploads?.forget(it.key) } }
        return true
    }

    /** Shows [words] under the transcript in red until the next send. */
    fun say(words: String) { noticeFlow.value = words }

    fun retry(key: String) { if (!Shots.refuse()) outbox?.retry(key) }
    fun discard(key: String) { if (!Shots.refuse()) outbox?.discard(key) }

    fun choose(o: PromptOption) { paneFlow.value?.let { deliver(ChatSend.choose(ChatSend.ID_PREFIX + nextId++, it, o)) } }
    fun keys(keys: List<String>) { paneFlow.value?.let { deliver(ChatSend.keys(ChatSend.ID_PREFIX + nextId++, it, keys)) } }
    fun removeAttachment(id: Int) {
        if (Shots.refuse()) return
        val a = attachFlow.value.firstOrNull { it.id == id } ?: return
        val u = a.upload
        if (u == null) { attachFlow.update { l -> l.filterNot { it.id == id } }; return }
        // A big upload goes from the list when it is done, or when the bridge has confirmed the cancel.
        if (a.state == Attachment.State.Done) uploads?.forget(u.key) else uploads?.cancel(u.key)
    }

    private fun upload(id: Int): UploadView? = attachFlow.value.firstOrNull { it.id == id }?.upload
    fun pauseAttachment(id: Int) { if (Shots.refuse()) return; upload(id)?.let { uploads?.pause(it.key) } }
    fun resumeAttachment(id: Int) { if (Shots.refuse()) return; upload(id)?.let { uploads?.resume(it.key) } }
    /** The person allows this upload on mobile data. */
    fun allowMobile(id: Int) { if (Shots.refuse()) return; upload(id)?.let { uploads?.allowMobile(it.key) } }
    /** After the app was killed the picked file may not be readable any more: it is picked again, and must be the same one. */
    fun repickAttachment(id: Int, source: UploadSource) { if (Shots.refuse()) return; upload(id)?.let { uploads?.repick(it.key, source) } }

    /** The big uploads of the open chat are what the manager says they are: this keeps the attachment list to that. */
    private fun syncUploads(views: Map<String, UploadView>) {
        val pane = paneFlow.value
        val gone = views.values.filter { it.phase == UploadPhase.Cancelled }.map { it.key }
        attachFlow.update { list ->
            val small = list.filter { it.upload == null }
            val before = list.filter { it.upload != null }.associateBy { it.upload!!.key }
            val mine = if (pane == null) emptyList() else views.values.filter { it.bridge == bridge.id && it.pane == pane && it.phase != UploadPhase.Cancelled }
            small + mine.map { v -> before[v.key]?.viewed(v) ?: Attachment(nextId++, v.name, Attachment.State.Uploading, preview = v.preview).viewed(v) }
        }
        gone.forEach { uploads?.forget(it) }
    }

    private fun refuse(name: String, preview: String, why: String) {
        val a = Attachment(nextId++, name, Attachment.State.Failed, error = why, preview = preview)
        attachFlow.update { it + a }
    }

    /**
     * Attaches a picked file of any size. Up to 25 MB it goes in one piece through `POST /upload`, as it always has; a bigger one,
     * when the bridge takes big uploads, goes in chunks that can pause, resume and cancel (docs/bridge-protocol.md, "Big uploads").
     * [uri] says where the file is, to read it again after a kill.
     */
    fun attachPicked(name: String, preview: String, uri: String, source: UploadSource) {
        if (Shots.refuse()) return
        val size = try { source.size } catch (e: Exception) { -1L }
        val limits = bigLimits
        val m = uploads
        val pane = paneFlow.value
        val big = size > BigUploads.SMALL_MAX || (size < 0 && limits != null && m != null)
        if (!big) { attach(name, preview) { source.open(0).use { it.readBytes() } }; return }
        if (limits == null || m == null || pane == null) { refuse(name, preview, "That file is too large (25 MB max)."); return }
        if (size > limits.max) { refuse(name, preview, "That file is over ${UploadText.size(limits.max)}."); return }
        val key = java.util.UUID.randomUUID().toString()
        val job = UploadJob(key, bridge.id, pane, uri, name, preview, maxOf(size, 0))
        m.add(job, source) // it shows up in the list when the manager says so
    }

    /** Uploads one picked file. [read] gives its bytes (null: it couldn't be read); it runs off the main thread. [preview] is a content Uri to draw a thumbnail from, for a picture. */
    fun attach(name: String, preview: String = "", read: () -> ByteArray?) {
        if (Shots.refuse()) return
        val id = nextId++
        attachFlow.value = attachFlow.value + Attachment(id, name, Attachment.State.Uploading, preview = preview)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val bytes = read() ?: return@withContext null to "Couldn't read that file."
                    if (bytes.size > MAX_UPLOAD) return@withContext null to "That file is too large (25 MB max)."
                    val req = Request.Builder().url(bridge.url + "/upload").header("X-Filename", URLEncoder.encode(name, "UTF-8").replace("+", "%20"))
                        .post(bytes.toRequestBody("application/octet-stream".toMediaTypeOrNull())).build()
                    http.newCall(req).execute().use { readUploadAnswer(it.code, it.body?.string().orEmpty()) }
                } catch (e: Exception) {
                    null to (e.message ?: "failed")
                }
            }
            attachFlow.value = attachFlow.value.map {
                if (it.id != id) it else if (result.first != null) it.copy(state = Attachment.State.Done, path = result.first!!) else it.copy(state = Attachment.State.Failed, error = result.second ?: "failed")
            }
        }
    }
}
