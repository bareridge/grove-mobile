package com.jjrpf.grovemobile.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// A task's helpers (GH-119): read from its row, kept out of every list, opened from the task. Made-up data.
class HelpersTest {
    private fun board(row: String) =
        (parseMessage("""{"t":"grove","groves":[],"board":{"rows":[$row]}}""") as Msg.Grove).state.rows.single()

    private val task = """{"id":"r1","grove":"g","repo":"app","folder":"quick-Parser","workspace":"w1","needsYou":true,"helperCount":3,"helpers":[
        {"name":"tests","task":"Write the tests","stage":"waiting_user","merged":false,"agent":"claude","pane":"w1:p3","chat":true},
        {"name":"docs","task":"Document it","stage":"queued","merged":false,"agent":"claude","pane":"","chat":false},
        {"name":"bench","task":"Time it","stage":"working","merged":true,"agent":"agy","pane":"w2:p1","chat":true,"later":1}]}"""

    private fun pane(id: String, ws: String, status: String = "idle") = Pane(id, ws, "quick-Parser", "claude", "claude", status, "/tmp", chat = true)

    private val panes = listOf(pane("w1:p1", "w1", "working"), pane("w1:p3", "w1", "blocked"))

    @Test fun `a task with no helpers, and one from an older bridge, are as before`() {
        val r = board("""{"id":"r0","workspace":"w1","repo":"app","folder":"quick-Old"}""")
        assertEquals(emptyList<Helper>(), r.helpers)
        assertEquals(panes, panesOf(r, panes))
        assertEquals(panes, withoutHelpers(listOf(r), panes))
        assertNull(helperAt(listOf(r), "w1:p3"))
    }

    @Test fun `a task's helpers are read from its row`() {
        val r = board(task)
        assertEquals(listOf("tests", "docs", "bench"), r.helpers.map { it.name })
        assertEquals(Helper("bench", "Time it", "working", true, "agy", "w2:p1", true), r.helpers[2])
        assertEquals("3 helpers", helperCount(r.helpers.size))
        assertEquals("1 helper", helperCount(1))
    }

    @Test fun `every stage reads in plain words, and an unknown one as it is`() {
        assertEquals("Waiting to start", helperStage("queued"))
        assertEquals("Working", helperStage("working"))
        assertEquals("Waiting for the task's agent", helperStage("waiting_leader"))
        assertEquals("Waiting for you", helperStage("waiting_user"))
        assertEquals("Done", helperStage("done"))
        assertEquals("Stopped", helperStage("stopped"))
        assertEquals("hibernating", helperStage("hibernating"))
        assertEquals("", helperStage(""))
    }

    @Test fun `a queued or stopped helper, or one without a pane, opens nothing`() {
        val h = Helper("x", pane = "w1:p3")
        for (stage in listOf("working", "waiting_leader", "waiting_user", "done", "hibernating", "")) assertTrue(stage, helperOpens(h.copy(stage = stage)))
        assertFalse(helperOpens(h.copy(stage = "queued")))
        assertFalse(helperOpens(h.copy(stage = "stopped")))
        assertFalse(helperOpens(h.copy(stage = "done", pane = "")))
    }

    @Test fun `a helper's pane has no list entry of its own and isn't counted again`() {
        val r = board(task)
        assertEquals(listOf("w1:p1"), panesOf(r, panes).map { it.id })
        // A helper in a workspace of its own is no "other agent" either.
        val apart = panes + pane("w2:p1", "w2", "blocked")
        assertEquals(setOf("w1:p1", "w1:p3", "w2:p1"), claimedPanes(listOf(r), apart))
        assertEquals(listOf("w1:p1"), withoutHelpers(listOf(r), apart).map { it.id })
        // The task needs you once, on grove's word.
        assertEquals("needs", groveGroup(r))
        assertEquals(1, needsYouCount(listOf(r), apart))
    }

    @Test fun `a helper's pane is made from its row, the session's status first`() {
        val r = board(task)
        val at = helperAt(listOf(r), "w1:p3")!!
        val p = helperPane(at, panes)
        assertEquals("tests", p.name)
        assertEquals("tests", p.helper)
        assertEquals("blocked", p.status)
        assertEquals("quick-Parser", p.workspace)
        assertTrue(p.chat)
        // Working helpers are not in the session: the row is the way to them.
        assertEquals("working", helperPane(helperAt(listOf(r), "w2:p1")!!, panes).status)
        assertNull(helperAt(listOf(r), ""))
    }

    private class Wire {
        val sent = mutableListOf<JSONObject>()
        fun send(f: String): Boolean { sent += JSONObject(f); return true }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a helper's prompt is answered in its chat, which is neither saved nor queued`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val store = MemoryChatStore()
        val cache = ChatCache(store)
        val wire = Wire()
        val box = Outbox("b1", store, wire::send) { "k1" }
        val chat = ChatController(Bridge("b1", "test", "https://bridge.example"), OkHttpClient(), scope, cache, box, io = dispatcher, saveDelayMs = 10, send = wire::send)

        chat.open("w1:p3", helperPane(helperAt(listOf(board(task)), "w1:p3")!!, panes))
        chat.onMessage("""{"t":"chat","pane":"w1:p3","reset":true,"guessed":false,"items":[{"id":"a1","kind":"assistant","text":"May I run the tests?"}]}""")
        chat.onMessage("""{"t":"prompt","pane":"w1:p3","prompt":{"context":"Do you want to proceed?","options":[{"index":0,"label":"Yes"},{"index":1,"label":"No"}],"selected":0}}""")
        chat.choose(chat.state.value.prompt!!.options[0])
        val choose = wire.sent.last()
        assertEquals("choose", choose.getString("t"))
        assertEquals("w1:p3", choose.getString("pane"))
        assertEquals("Yes", choose.getString("label"))

        // What is written goes at once: the session doesn't list a working helper for the outbox to wait on.
        assertTrue(chat.submit("Carry on", "claude"))
        assertEquals("send", wire.sent.last().getString("t"))
        assertEquals(emptyList<OutboxEntry>(), box.entries.value)

        // The helper ends while its chat is open: the chat says why, and nothing was saved as a chat.
        chat.onMessage("""{"t":"chat.unavailable","pane":"w1:p3","reason":"The pane closed."}""")
        assertEquals("The pane closed.", chat.state.value.note)
        assertNull(chat.state.value.prompt)
        chat.close()
        scope.advanceUntilIdle()
        assertNull(cache.load("b1", "w1:p3"))
        assertNull(helperAt(listOf(board("""{"id":"r1","workspace":"w1"}""")), "w1:p3"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a chat opened before the board said it was a helper's is not kept`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val cache = ChatCache(MemoryChatStore())
        val wire = Wire()
        // Saved already, or still waiting to be: a notification opened the pane as any agent's.
        for (savedFirst in listOf(true, false)) {
            val chat = ChatController(Bridge("b1", "test", "https://bridge.example"), OkHttpClient(), scope, cache, io = dispatcher, saveDelayMs = 10, send = wire::send)
            chat.open("w1:p3", pane("w1:p3", "w1", "blocked"))
            chat.onMessage("""{"t":"chat","pane":"w1:p3","reset":true,"guessed":false,"items":[{"id":"a1","kind":"assistant","text":"May I run the tests?"}]}""")
            if (savedFirst) {
                scope.advanceUntilIdle()
                assertNotNull(cache.load("b1", "w1:p3"))
            }
            chat.helpers(setOf("w1:p3"))
            chat.close()
            scope.advanceUntilIdle()
            assertNull(cache.load("b1", "w1:p3"))
        }
    }

    @Test fun `offline, a helper's chat does not promise to send later`() {
        assertTrue(offlineWords(true, 0, 0, "test")!!.contains("what you send waits"))
        assertFalse(offlineWords(true, 0, 0, "test", helper = true)!!.contains("waits"))
    }
}
