package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject

// Chats kept on the phone, so a conversation stays readable when the bridge can't be reached
// (docs/how-we-work.md, "Offline chats"). The policy (what is kept, how much, what goes first)
// is plain Kotlin here and tested on the JVM against [MemoryChatStore]; [SqliteChatStore] is
// the phone's database behind the same [ChatStore] adapter.

/** Enough of a pane to list its saved chat and open it while the bridge is away. */
data class ThreadInfo(
    val bridge: String,
    val pane: String,
    val workspaceId: String = "",
    val workspace: String = "",
    val name: String = "",
    val agent: String = "",
    val tab: String = "",
    val grove: String = "",
    /** When it was saved (ms since the epoch). */
    val savedAt: Long = 0,
    /** The saved transcript's size in bytes (UTF-8), what the limits count. */
    val bytes: Long = 0,
) {
    /** The pane as the session would give it, for opening the chat with no session at hand. */
    fun toPane() = Pane(pane, workspaceId, workspace, name, agent, status = "", cwd = "", grove = grove, tab = tab, chat = true)

    companion object {
        fun of(bridge: String, p: Pane) = ThreadInfo(bridge, p.id, p.workspaceId, p.workspace, p.name, p.agent, p.tab, p.grove)
    }
}

/** A saved conversation: its items in order and the model line, as the chat last showed them. */
data class CachedChat(val info: ThreadInfo, val items: List<ChatItem>, val meta: ChatMeta?)

/** A prompt written on the phone and not yet typed into its pane. Ordered by [seq]. */
data class OutboxEntry(
    /** Unique; sent as `send`'s `once`, so a resend after a dropped connection is typed once. */
    val key: String,
    val bridge: String,
    val pane: String,
    val text: String,
    val clear: Boolean,
    val seq: Long,
    /** The pane's workspace when it was written: a pane id now naming another workspace is not sent to. */
    val workspace: String = "",
    /** Why the bridge refused it; empty while it waits. A failed one holds back its pane's later ones. */
    val error: String = "",
)

/** The storage adapter: rows in, rows out, no policy. */
interface ChatStore {
    fun threads(): List<ThreadInfo>
    fun load(bridge: String, pane: String): String?
    fun save(info: ThreadInfo, blob: String)
    fun delete(bridge: String, pane: String)
    fun outbox(): List<OutboxEntry>
    fun putOutbox(e: OutboxEntry)
    fun deleteOutbox(key: String)
}

/** A [ChatStore] in memory: for the tests, and a phone whose database can't be opened. */
class MemoryChatStore : ChatStore {
    private val threads = LinkedHashMap<Pair<String, String>, Pair<ThreadInfo, String>>()
    private val box = LinkedHashMap<String, OutboxEntry>()
    @Synchronized override fun threads() = threads.values.map { it.first }
    @Synchronized override fun load(bridge: String, pane: String) = threads[bridge to pane]?.second
    @Synchronized override fun save(info: ThreadInfo, blob: String) { threads[info.bridge to info.pane] = info to blob }
    @Synchronized override fun delete(bridge: String, pane: String) { threads.remove(bridge to pane) }
    @Synchronized override fun outbox() = box.values.sortedBy { it.seq }
    @Synchronized override fun putOutbox(e: OutboxEntry) { box[e.key] = e }
    @Synchronized override fun deleteOutbox(key: String) { box.remove(key) }
}

/**
 * How much is kept. Per chat: its newest [maxItems] items (what the bridge sends on opening) and
 * at most [maxThreadBytes], dropping the oldest items first. In all: [maxThreads] chats and
 * [maxBytes], and nothing older than [maxAgeMs]; the least recently saved chat goes first.
 * The outbox is never evicted: a prompt is only removed once the bridge has typed it, or you discard it.
 */
data class CacheLimits(
    val maxItems: Int = 400,
    val maxThreadBytes: Long = 1_000_000,
    val maxThreads: Int = 30,
    val maxBytes: Long = 8_000_000,
    val maxAgeMs: Long = 14L * 24 * 60 * 60 * 1000,
)

class ChatCache(val store: ChatStore, val limits: CacheLimits = CacheLimits(), private val now: () -> Long = System::currentTimeMillis) {

    /** Saves a chat as shown, trimmed to the per-chat limits, then evicts to the total ones. */
    @Synchronized fun save(info: ThreadInfo, items: List<ChatItem>, meta: ChatMeta?) {
        var keep = items.takeLast(limits.maxItems)
        val sizes = keep.map { utf8(encodeItem(it).toString()) + 1 }.toMutableList()
        var total = sizes.sum() + 256 // the envelope and meta, roughly
        var drop = 0
        while (total > limits.maxThreadBytes && keep.size - drop > 1) total -= sizes[drop++]
        keep = keep.drop(drop)
        val blob = encode(keep, meta)
        store.save(info.copy(savedAt = now(), bytes = utf8(blob)), blob)
        evict()
    }

    @Synchronized fun load(bridge: String, pane: String): CachedChat? {
        val info = store.threads().firstOrNull { it.bridge == bridge && it.pane == pane } ?: return null
        if (now() - info.savedAt > limits.maxAgeMs) return null
        val blob = store.load(bridge, pane) ?: return null
        return decode(info, blob)
    }

    /** Drops one saved chat; false when there was none. */
    @Synchronized fun delete(bridge: String, pane: String): Boolean {
        if (store.threads().none { it.bridge == bridge && it.pane == pane }) return false
        store.delete(bridge, pane)
        return true
    }

    /** A bridge's saved chats, the most recently saved first. */
    @Synchronized fun recent(bridge: String): List<ThreadInfo> =
        store.threads().filter { it.bridge == bridge && now() - it.savedAt <= limits.maxAgeMs }.sortedByDescending { it.savedAt }

    /** A bridge was removed from the phone: its chats and unsent prompts go with it. */
    @Synchronized fun forget(bridge: String) {
        store.threads().filter { it.bridge == bridge }.forEach { store.delete(it.bridge, it.pane) }
        store.outbox().filter { it.bridge == bridge }.forEach { store.deleteOutbox(it.key) }
    }

    @Synchronized fun evict() {
        var count = 0
        var bytes = 0L
        val t = now()
        for (info in store.threads().sortedByDescending { it.savedAt }) {
            val fits = count < limits.maxThreads && bytes + info.bytes <= limits.maxBytes && t - info.savedAt <= limits.maxAgeMs
            if (fits) { count++; bytes += info.bytes } else store.delete(info.bridge, info.pane)
        }
    }

    companion object {
        private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8).size.toLong()

        fun encode(items: List<ChatItem>, meta: ChatMeta?): String = JSONObject()
            .put("v", 1)
            .put("items", JSONArray().also { a -> items.forEach { a.put(encodeItem(it)) } })
            .apply { meta?.let { put("meta", encodeMeta(it)) } }
            .toString()

        /** Reads what [encode] wrote; a blob it can't read is no saved chat. */
        fun decode(info: ThreadInfo, blob: String): CachedChat? {
            val o = try { JSONObject(blob) } catch (e: Exception) { return null }
            val a = o.optJSONArray("items") ?: JSONArray()
            val items = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::decodeItem) }
            return CachedChat(info, items, o.optJSONObject("meta")?.let(::decodeMeta))
        }

        internal fun encodeItem(i: ChatItem): JSONObject = JSONObject().put("id", i.id).put("kind", i.kind).also { o ->
            if (i.text.isNotEmpty()) o.put("text", i.text)
            if (i.tool.isNotEmpty()) o.put("tool", i.tool)
            if (i.summary.isNotEmpty()) o.put("summary", i.summary)
            if (i.detail.isNotEmpty()) o.put("detail", i.detail)
            i.resultOk?.let { o.put("ok", it); o.put("result", i.resultText) }
            i.card?.let { c ->
                o.put("card", JSONObject().put("title", c.title).put("sub", c.sub).put("text", c.text).also { j ->
                    c.pct?.let { j.put("pct", it) }
                    j.put("rows", JSONArray().also { r -> c.rows.forEach { (k, v) -> r.put(JSONArray().put(k).put(v)) } })
                })
            }
        }

        internal fun decodeItem(o: JSONObject): ChatItem? {
            val id = o.optString("id").ifEmpty { return null }
            val c = o.optJSONObject("card")
            return ChatItem(
                id = id, kind = o.optString("kind"), text = o.optString("text"), tool = o.optString("tool"), summary = o.optString("summary"), detail = o.optString("detail"),
                resultOk = if (o.has("ok")) o.optBoolean("ok") else null, resultText = o.optString("result"),
                card = c?.let {
                    val rows = it.optJSONArray("rows") ?: JSONArray()
                    ChatCard(it.optString("title"), it.optString("sub"), if (it.has("pct")) it.optInt("pct") else null,
                        (0 until rows.length()).mapNotNull { n -> rows.optJSONArray(n)?.let { r -> r.optString(0) to r.optString(1) } }, it.optString("text"))
                },
            )
        }

        private fun encodeMeta(m: ChatMeta) = JSONObject().put("model", m.model).put("context", m.context).also { o ->
            m.totals?.let { t -> o.put("totals", JSONObject().put("input", t.input).put("output", t.output).put("cacheRead", t.cacheRead).put("cacheCreate", t.cacheCreate).put("responses", t.responses)) }
        }

        private fun decodeMeta(o: JSONObject) = ChatMeta(o.optString("model"), o.optLong("context"), o.optJSONObject("totals")?.let { t ->
            ChatTotals(t.optLong("input"), t.optLong("output"), t.optLong("cacheRead"), t.optLong("cacheCreate"), t.optLong("responses"))
        })
    }
}

/**
 * One bridge's prompts written on the phone, typed into their panes in the order they were
 * written, each exactly once. Every prompt goes through here, online or not: it is saved first,
 * then sent when the bridge is connected and its session is known. One is in flight at a time;
 * the next goes once the bridge answers `ok`. A connection that drops mid-flight resends the same
 * prompt with the same `once` key, and the bridge answers it without typing it again.
 * [send] writes one frame, false when there is no connection.
 */
class Outbox(
    private val bridge: String,
    private val store: ChatStore,
    private val send: (String) -> Boolean,
    private val newKey: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    private val flow = kotlinx.coroutines.flow.MutableStateFlow(load())
    /** This bridge's waiting and failed prompts, oldest first. */
    val entries: kotlinx.coroutines.flow.StateFlow<List<OutboxEntry>> = flow
    private val sendingFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    /** The key of the prompt sent and not yet answered, or null. */
    val sending: kotlinx.coroutines.flow.StateFlow<String?> = sendingFlow
    private var panes: List<Pane>? = null

    private fun load() = store.outbox().filter { it.bridge == bridge }.sortedBy { it.seq }

    @Synchronized fun add(pane: String, text: String, clear: Boolean, workspace: String): OutboxEntry {
        val seq = (flow.value.maxOfOrNull { it.seq } ?: 0) + 1
        val e = OutboxEntry(newKey(), bridge, pane, text, clear, seq.coerceAtLeast(System.currentTimeMillis()), workspace)
        store.putOutbox(e)
        flow.value = flow.value + e
        flush()
        return e
    }

    /** The bridge's session, as it comes: who is there to type into. Sends what can go. */
    @Synchronized fun session(now: List<Pane>) {
        panes = now
        flush()
    }

    /** The connection went: what was in flight is resent (with its key) once it is back. */
    @Synchronized fun disconnected() {
        panes = null
        sendingFlow.value = null
    }

    /** Try a failed prompt again, in its place. */
    @Synchronized fun retry(key: String) {
        // Tapping Retry says this pane is the right one, even if its workspace was renamed.
        update(key) { it.copy(error = "", workspace = "") }
        flush()
    }

    @Synchronized fun discard(key: String) {
        if (sendingFlow.value == key) return
        store.deleteOutbox(key)
        flow.value = flow.value.filterNot { it.key == key }
        flush()
    }

    /** A frame from the bridge: true when it answered a prompt of this outbox. */
    @Synchronized fun onMessage(text: String): Boolean {
        if (!text.contains(ID_PREFIX)) return false
        val m = try { JSONObject(text) } catch (e: Exception) { return false }
        val id = m.optString("id")
        if (!id.startsWith(ID_PREFIX)) return false
        val key = id.removePrefix(ID_PREFIX)
        if (key != sendingFlow.value) return true // an answer from before a reconnect
        sendingFlow.value = null
        when (m.optString("t")) {
            "ok" -> { store.deleteOutbox(key); flow.value = flow.value.filterNot { it.key == key } }
            else -> update(key) { it.copy(error = m.optString("message").ifEmpty { "The bridge refused it." }) }
        }
        flush()
        return true
    }

    private fun update(key: String, change: (OutboxEntry) -> OutboxEntry) {
        flow.value = flow.value.map { if (it.key == key) change(it).also(store::putOutbox) else it }
    }

    /** Sends what waited out screenshot mode. */
    @Synchronized fun resume() = flush()

    private fun flush() {
        // Nothing is typed in screenshot mode: prompts wait, and [resume] sends them.
        if (Shots.on) return
        val live = panes ?: return
        if (sendingFlow.value != null) return
        val held = mutableSetOf<String>()
        for (e in flow.value) {
            if (e.pane in held) continue
            if (e.error.isNotEmpty()) { held += e.pane; continue }
            // A pane not in the session may be on a herdr that's away for now: its prompts wait.
            val p = live.firstOrNull { it.id == e.pane }
            if (p == null) { held += e.pane; continue }
            if (e.workspace.isNotEmpty() && p.workspace != e.workspace) {
                update(e.key) { it.copy(error = "This pane is now in another workspace (${p.workspace}). Retry to send it there anyway.") }
                held += e.pane
                continue
            }
            val frame = JSONObject().put("t", "send").put("id", ID_PREFIX + e.key).put("pane", e.pane).put("text", e.text)
                .put("submit", true).put("clear", e.clear).put("once", e.key).toString()
            if (send(frame)) sendingFlow.value = e.key
            return
        }
    }

    companion object {
        const val ID_PREFIX = "outbox-"
    }
}
