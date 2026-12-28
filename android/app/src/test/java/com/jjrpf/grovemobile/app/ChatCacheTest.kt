package com.jjrpf.grovemobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Chats saved on the phone and prompts written offline (docs/how-we-work.md, "Offline chats"). Made-up values.
class ChatCacheTest {
    private var now = 1_000_000L
    private fun item(n: Int, text: String = "message $n") = ChatItem("i$n", "assistant", text = text)
    private fun info(pane: String, bridge: String = "b1") = ThreadInfo(bridge, pane, "w1", "api", "claude", "claude", "main")
    private fun pane(id: String, workspace: String = "api") = Pane(id, "w1", workspace, "claude", "claude", "idle", "/tmp", chat = true)

    @Test fun `a saved chat comes back with every field, a card and the model line included`() {
        val c = ChatCache(MemoryChatStore()) { now }
        val items = listOf(
            ChatItem("u1", "user", text = "Run the tests"),
            ChatItem("t1", "tool", tool = "Bash", summary = "bun test", detail = "bun test", resultOk = false, resultText = "1 fail"),
            ChatItem("t2", "tool", tool = "Read", summary = "a file"),
            ChatItem("c1", "card", card = ChatCard("Context", "1k of 200k", 1, listOf("System" to "1k · 1%"), "")),
        )
        val meta = ChatMeta("m-1", 1234, ChatTotals(1, 2, 3, 4, 5))
        c.save(info("w1:p1"), items, meta)
        val back = c.load("b1", "w1:p1")!!
        assertEquals(items, back.items)
        assertEquals(meta, back.meta)
        assertEquals(now, back.info.savedAt)
        assertEquals("api", back.info.toPane().workspace)
        assertNull(c.load("b2", "w1:p1")) // (bridge, pane) is the key
    }

    @Test fun `a chat keeps its newest items within its own limits, oldest dropped first`() {
        val c = ChatCache(MemoryChatStore(), CacheLimits(maxItems = 5)) { now }
        c.save(info("w1:p1"), (1..8).map { item(it) }, null)
        assertEquals((4..8).map { "i$it" }, c.load("b1", "w1:p1")!!.items.map { it.id })

        val big = ChatCache(MemoryChatStore(), CacheLimits(maxThreadBytes = 2_000)) { now }
        big.save(info("w1:p1"), (1..10).map { item(it, "x".repeat(300)) }, null)
        val kept = big.load("b1", "w1:p1")!!
        assertTrue(kept.items.size in 2..5)
        assertEquals("i10", kept.items.last().id)
        assertTrue(kept.info.bytes <= 2_000)
        // One item bigger than the limit is still kept: the newest is never dropped.
        big.save(info("w1:p2"), listOf(item(1, "y".repeat(5_000))), null)
        assertEquals(1, big.load("b1", "w1:p2")!!.items.size)
    }

    @Test fun `past the total limits the least recently saved chats go first`() {
        val store = MemoryChatStore()
        val c = ChatCache(store, CacheLimits(maxThreads = 3)) { now }
        for (p in 1..4) { now += 1_000; c.save(info("w1:p$p"), listOf(item(p)), null) }
        assertEquals(listOf("w1:p4", "w1:p3", "w1:p2"), c.recent("b1").map { it.pane })
        // Saving an old chat again makes it the newest.
        now += 1_000; c.save(info("w1:p2"), listOf(item(9)), null)
        now += 1_000; c.save(info("w1:p5"), listOf(item(5)), null)
        assertEquals(listOf("w1:p5", "w1:p2", "w1:p4"), c.recent("b1").map { it.pane })

        val bytes = ChatCache(MemoryChatStore(), CacheLimits(maxBytes = 1_000)) { now }
        for (p in 1..5) { now += 1_000; bytes.save(info("w1:p$p"), listOf(item(p, "z".repeat(300))), null) }
        val left = bytes.recent("b1")
        assertTrue(left.sumOf { it.bytes } <= 1_000)
        assertEquals("w1:p5", left.first().pane)
        assertTrue(left.size < 5)
    }

    @Test fun `a chat older than the age limit is gone, and a removed bridge takes its chats and prompts`() {
        val store = MemoryChatStore()
        val c = ChatCache(store, CacheLimits(maxAgeMs = 10_000)) { now }
        c.save(info("w1:p1"), listOf(item(1)), null)
        c.save(info("w1:p1", bridge = "b2"), listOf(item(1)), null)
        now += 10_001
        assertNull(c.load("b1", "w1:p1"))
        assertEquals(emptyList<ThreadInfo>(), c.recent("b1"))
        c.save(info("w1:p2"), listOf(item(2)), null) // eviction runs on the next save
        assertEquals(listOf("w1:p2"), store.threads().map { it.pane })

        store.putOutbox(OutboxEntry("k1", "b1", "w1:p1", "hi", false, 1))
        store.putOutbox(OutboxEntry("k2", "b3", "w1:p1", "hi", false, 2))
        c.forget("b1")
        assertEquals(emptyList<ThreadInfo>(), store.threads())
        assertEquals(listOf("k2"), store.outbox().map { it.key })
    }

    @Test fun `a blob the cache can't read is no saved chat`() {
        assertNull(ChatCache.decode(info("w1:p1"), "not json"))
    }

    // The outbox.

    private class Wire(var up: Boolean = true) {
        val sent = mutableListOf<JSONObject>()
        fun send(f: String): Boolean { if (up) sent += JSONObject(f); return up }
    }

    private fun outbox(store: ChatStore, wire: Wire): Outbox {
        var n = 0
        return Outbox("b1", store, wire::send) { "k${++n}" }
    }

    private fun ok(key: String) = """{"t":"ok","id":"outbox-$key"}"""

    @Test fun `a prompt waits out screenshot mode, and goes once after it`() {
        val wire = Wire()
        val box = outbox(MemoryChatStore(), wire)
        Shots.start()
        try {
            box.add("w1:p1", "waits", false, "api")
            box.session(listOf(pane("w1:p1")))
            box.disconnected()
            box.session(listOf(pane("w1:p1")))
            assertEquals(0, wire.sent.size)
            assertEquals("", box.entries.value.single().error)
        } finally {
            Shots.end()
        }
        box.resume()
        box.resume()
        assertEquals(listOf("waits"), wire.sent.map { it.getString("text") })
    }

    @Test fun `prompts written offline wait, then go in order, one at a time, each once`() {
        val store = MemoryChatStore()
        val wire = Wire(up = false)
        val box = outbox(store, wire)
        box.add("w1:p1", "first", false, "api")
        box.add("w1:p1", "second", false, "api")
        assertEquals(2, box.entries.value.size)
        assertEquals(0, wire.sent.size)

        // Back online, but no session yet: still nothing.
        wire.up = true
        assertEquals(0, wire.sent.size)
        box.session(listOf(pane("w1:p1")))
        assertEquals(listOf("first"), wire.sent.map { it.getString("text") })
        assertEquals("k1", wire.sent[0].getString("once"))
        assertEquals("k1", box.sending.value)
        box.session(listOf(pane("w1:p1"))) // another session message while in flight sends nothing more
        assertEquals(1, wire.sent.size)

        assertTrue(box.onMessage(ok("k1")))
        assertEquals(listOf("first", "second"), wire.sent.map { it.getString("text") })
        box.onMessage(ok("k2"))
        assertEquals(emptyList<OutboxEntry>(), box.entries.value)
        assertEquals(emptyList<OutboxEntry>(), store.outbox())
        assertEquals(2, wire.sent.size)
    }

    @Test fun `a connection lost before the answer resends the same prompt with the same key`() {
        val wire = Wire()
        val box = outbox(MemoryChatStore(), wire)
        box.session(listOf(pane("w1:p1")))
        box.add("w1:p1", "only once", false, "api")
        box.disconnected()
        assertTrue(box.onMessage(ok("k1"))) // a late answer from the old connection changes nothing
        assertEquals(1, box.entries.value.size)
        box.session(listOf(pane("w1:p1")))
        assertEquals(listOf("k1", "k1"), wire.sent.map { it.getString("once") })
        box.onMessage("""{"t":"ok","id":"outbox-k1","duplicate":true}""")
        assertEquals(emptyList<OutboxEntry>(), box.entries.value)
    }

    @Test fun `prompts survive the app closing`() {
        val store = MemoryChatStore()
        outbox(store, Wire(up = false)).add("w1:p1", "written on the train", true, "api")
        val wire = Wire()
        val later = outbox(store, wire)
        assertEquals(listOf("written on the train"), later.entries.value.map { it.text })
        later.session(listOf(pane("w1:p1")))
        assertTrue(wire.sent.single().getBoolean("clear"))
    }

    @Test fun `a refused prompt holds back its pane's later ones, not other panes'`() {
        val wire = Wire()
        val box = outbox(MemoryChatStore(), wire)
        box.add("w1:p1", "a", false, "api")
        box.add("w1:p1", "b", false, "api")
        box.add("w1:p2", "c", false, "api")
        box.session(listOf(pane("w1:p1"), pane("w1:p2")))
        box.onMessage("""{"t":"error","id":"outbox-k1","message":"text too long"}""")
        assertEquals("text too long", box.entries.value.first().error)
        assertEquals(listOf("a", "c"), wire.sent.map { it.getString("text") })
        box.onMessage(ok("k3"))
        box.discard("k1")
        assertEquals(listOf("a", "c", "b"), wire.sent.map { it.getString("text") })
    }

    @Test fun `a pane that isn't there waits, and one that moved workspace asks before sending`() {
        val wire = Wire()
        val box = outbox(MemoryChatStore(), wire)
        box.add("w1:p1", "hello", false, "api")
        box.session(listOf(pane("w2:p1")))
        assertEquals(0, wire.sent.size)
        assertEquals("", box.entries.value.single().error)
        box.session(listOf(pane("w1:p1", workspace = "something else")))
        assertEquals(0, wire.sent.size)
        assertTrue(box.entries.value.single().error.isNotEmpty())
        box.retry("k1")
        assertEquals(listOf("hello"), wire.sent.map { it.getString("text") })
    }

    @Test fun `answers to anything else are not the outbox's`() {
        val box = outbox(MemoryChatStore(), Wire())
        assertEquals(false, box.onMessage("""{"t":"ok","id":7}"""))
        assertEquals(false, box.onMessage("""{"t":"error","id":"chat-1","message":"no such pane"}"""))
    }

    // Offline mode, end to end in the chat.

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `with the bridge away a saved chat opens with its history, and a prompt waits until it is back`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val store = MemoryChatStore()
        val cache = ChatCache(store) { now }
        val wire = Wire(up = false)
        val box = Outbox("b1", store, wire::send) { "k1" }
        fun chat() = ChatController(Bridge("b1", "test", "https://bridge.example"), OkHttpClient(), scope, cache, box, io = dispatcher, saveDelayMs = 10, send = wire::send)

        // Online once: the bridge sends the conversation, and the chat saves it.
        wire.up = true
        val online = chat()
        online.open("w1:p1", pane("w1:p1"))
        online.onMessage("""{"t":"chat","pane":"w1:p1","reset":true,"guessed":false,"items":[{"id":"u1","kind":"user","text":"Run the tests"},{"id":"a1","kind":"assistant","text":"All pass."}],"meta":{"model":"m-1","context":10}}""")
        scope.advanceUntilIdle()
        assertNotNull(cache.load("b1", "w1:p1"))

        // Later, the bridge is away and the app starts again: the chat opens from the phone.
        wire.up = false
        now += 60_000
        val offline = chat()
        offline.open("w1:p1", pane("w1:p1"))
        scope.advanceUntilIdle()
        val st = offline.state.value
        assertEquals(listOf("u1", "a1"), st.items.map { it.id })
        assertTrue(st.savedAt > 0)
        assertEquals("m-1", st.meta?.model)
        assertNotNull(offlineWords(true, st.savedAt, now, "test"))

        // A prompt written now is pending, visibly, and nothing is sent.
        assertTrue(offline.submit("Then deploy", "claude"))
        assertEquals(listOf("Then deploy"), box.entries.value.map { it.text })
        assertEquals("Pending · sends when the bridge is back", pendingWords(box.entries.value.single(), sending = false, online = false))
        val before = wire.sent.size

        // The bridge is back: the prompt is typed once, and the chat is refreshed from the bridge.
        wire.up = true
        offline.connected()
        box.session(listOf(pane("w1:p1")))
        val typed = wire.sent.drop(before).filter { it.getString("t") == "send" }
        assertEquals(listOf("Then deploy"), typed.map { it.getString("text") })
        box.onMessage(ok("k1"))
        assertEquals(emptyList<OutboxEntry>(), box.entries.value)
        offline.onMessage("""{"t":"chat","pane":"w1:p1","reset":true,"guessed":false,"items":[{"id":"u1","kind":"user","text":"Run the tests"},{"id":"a1","kind":"assistant","text":"All pass."},{"id":"u2","kind":"user","text":"Then deploy"}]}""")
        assertEquals(0L, offline.state.value.savedAt)
        assertEquals(3, offline.state.value.items.size)
        scope.advanceUntilIdle()
        assertEquals(3, cache.load("b1", "w1:p1")!!.items.size)
    }

    @Test fun `a chat the bridge can't show keeps the saved history under the reason`() {
        val saved = CachedChat(info("w1:p1"), listOf(item(1)), null)
        val st = ChatState().fromCache(saved.copy(info = saved.info.copy(savedAt = 5))).unavailable("The pane closed.")
        assertEquals(1, st.items.size)
        assertEquals("The pane closed.", st.note)
        assertEquals(0, ChatState(items = listOf(item(1))).unavailable("gone").items.size)
    }
}
