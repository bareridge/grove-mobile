package com.jjrpf.grovemobile.app

import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Messages in the shape docs/bridge-protocol.md describes, with made-up values.
class ActionsTest {
    private fun row(kind: String = "quick", state: String = "active", workspace: String? = "w1", running: Boolean = false, nudge: Nudge? = null) =
        Row("g\u0000r", "desk", "demo", "quick-Thing", kind, state, "", "", "idle", false, workspace, null, running, nudge)

    @Test fun `a result is read with its id as text, whatever the id was`() {
        val m = parseActionMessage("""{"t":"grove.result","id":1764322200000,"action":"remove","grove":"desk","ok":false,"out":"quick-Thing isn't merged: refusing to remove it.","later":1}""") as ActionMsg.Result
        assertEquals(GroveResult("1764322200000", "remove", "desk", false, "quick-Thing isn't merged: refusing to remove it."), m.result)
    }

    @Test fun `tickets and repos are read, a missing field is empty`() {
        val t = (parseActionMessage("""{"t":"tickets","repos":[{"grove":"desk","name":"demo"}],"tickets":[{"grove":"desk","source":"github","repo":"demo","key":"GH-12","start":"#12","title":"Do a thing","status":"open","labels":["bug"],"url":"https://example.test/12","updatedAt":"2026-01-01"},{"repo":"demo","key":"GH-3"}],"errors":["other: failed"]}""") as ActionMsg.Tickets).list
        assertEquals("#12", t.tickets[0].start)
        assertEquals(listOf("bug"), t.tickets[0].labels)
        assertEquals("", t.tickets[1].title)
        assertEquals(listOf("other: failed"), t.errors)
        val r = (parseActionMessage("""{"t":"repos","repos":[{"grove":"desk","name":"demo","from":"local","scope":"personal","tracker":"github:me/demo","defaultChange":"quick","directPush":true,"autoReview":false,"ticketsFolder":""}],"error":""}""") as ActionMsg.Repos).list
        assertEquals(RepoPolicy("desk", "demo", "local", "personal", "github:me/demo", "quick", true, false, ""), r.repos[0])
    }

    @Test fun `other messages and bad text are not ours`() {
        assertNull(parseActionMessage("""{"t":"session"}"""))
        assertNull(parseActionMessage("not json"))
    }

    @Test fun `grove-do messages carry what the protocol names`() {
        val q = JSONObject(GroveDo.newQuick("1", "desk", "demo", "Thing"))
        assertEquals("grove.do", q.getString("t")); assertEquals("new-quick", q.getString("action")); assertEquals("desk", q.getString("grove")); assertEquals("Thing", q.getString("name"))
        val tk = JSONObject(GroveDo.newTicket("2", "desk", "demo", "#12"))
        assertFalse(tk.has("name")) // no name: grove makes one
        assertEquals("#12", tk.getString("key"))
        assertEquals("57", JSONObject(GroveDo.newReview("3", "desk", "demo", 57)).getString("number"))
        val rm = JSONObject(GroveDo.worktree("4", "remove", "desk", "demo", "quick-Thing"))
        assertEquals("quick-Thing", rm.getString("folder")); assertFalse(rm.has("closeHolders")) // never forced
        assertFalse(JSONObject(GroveDo.prune("5", "")).has("grove"))
        assertFalse(JSONObject(GroveDo.addRepo("6", "desk", "demo", " ")).has("url"))
        assertEquals("policy-set", JSONObject(GroveDo.policySet("7", "desk", "demo", "scope", "work")).getString("action"))
    }

    @Test fun `finishing types the slash command into the agent's pane`() {
        val f = JSONObject(GroveDo.finish("1", "w1:p1"))
        assertEquals("send", f.getString("t")); assertEquals("w1:p1", f.getString("pane")); assertEquals("/finish-ticket", f.getString("text"))
        assertTrue(f.getBoolean("submit")); assertTrue(f.getBoolean("clear"))
    }

    @Test fun `list requests ask for a forced read and one grove only when told`() {
        assertEquals("{\"t\":\"tickets.list\"}", GroveDo.listTickets(null, false))
        val r = JSONObject(GroveDo.listRepos("desk", true))
        assertTrue(r.getBoolean("force")); assertEquals("desk", r.getString("grove"))
    }

    @Test fun `a working worktree offers finish and remove, a main clone offers neither`() {
        assertEquals(listOf(RowActionKind.Finish, RowActionKind.Remove), rowActions(row(), hasPane = true).map { it.kind })
        assertEquals(listOf(RowActionKind.Open, RowActionKind.Remove), rowActions(row(workspace = null), hasPane = false).map { it.kind })
        assertTrue(rowActions(row(kind = "main"), hasPane = true).isEmpty())
        assertEquals(listOf(RowActionKind.Remove), rowActions(row(kind = "review", workspace = null), hasPane = false).map { it.kind }) // a review checkout is only looked at, then removed
        val parsed = (parseMessage("""{"t":"grove","groves":[],"board":{"rows":[{"id":"a","grove":"desk","repo":"demo","folder":"quick-Thing","running":true,"model":"m","nudge":{"number":9,"reviewers":["sam"],"review":"","waitingDays":2}}]}}""") as Msg.Grove).state.rows[0]
        assertTrue(parsed.running); assertEquals("m", parsed.model); assertEquals(Nudge(9, listOf("sam"), "", 2), parsed.nudge)
    }

    @Test fun `in review adds park, running adds stop, a waiting PR adds a nudge`() {
        val n = Nudge(9, listOf("sam"), "REVIEW_REQUIRED", 2)
        val kinds = rowActions(row(state = "in review", running = true, nudge = n), hasPane = true).map { it.kind }
        assertEquals(listOf(RowActionKind.Finish, RowActionKind.Nudge, RowActionKind.Park, RowActionKind.Stop, RowActionKind.Remove), kinds)
        assertFalse(rowActions(row(nudge = n.copy(review = "approved")), hasPane = true).any { it.kind == RowActionKind.Nudge })
        assertTrue(rowActions(row(), true).single { it.kind == RowActionKind.Remove }.danger)
    }

    @Test fun `the nudge draft names the reviewers and the wait`() {
        assertEquals("@sam @lee a gentle nudge: this PR has been waiting on review for 1 working day. Could you take a look when you get a chance? Thanks!", nudgeDraft(Nudge(9, listOf("sam", "lee"), "", 1)))
        assertTrue(nudgeDraft(Nudge(9, listOf("sam"), "", 0)).contains("a little while"))
    }

    @Test fun `a run stays on screen until grove answers, and the answer is shown as it is`() {
        val log = ActionLog()
        log.started("1", "remove", "Removing demo/quick-Thing")
        assertTrue(log.latest!!.running)
        log.answered(GroveResult("1", "remove", "desk", false, "refusing to remove it"))
        assertFalse(log.latest!!.running)
        assertEquals("refusing to remove it", log.latest!!.result!!.out)
    }

    @Test fun `a dropped connection doesn't claim the action failed`() {
        val log = ActionLog()
        log.started("1", "new-ticket", "Starting")
        log.connectionLost()
        assertTrue(log.latest!!.lost); assertNull(log.latest!!.result); assertFalse(log.latest!!.running)
        log.answered(GroveResult("1", "new-ticket", "", true, "started")) // grove finished after all
        assertEquals("started", log.latest!!.result!!.out)
    }

    @Test fun `the banner names a running action once`() {
        val log = ActionLog()
        log.started("1", "prune", actionLabel("prune", ""))
        assertEquals(null to "Pruning finished worktrees…", runBanner(log.latest!!))
        log.connectionLost()
        assertEquals(null to "Pruning finished worktrees: the connection dropped. grove may still be working: check the board.", runBanner(log.latest!!))
        log.answered(GroveResult("1", "prune", "", true, "Removed 2 of 2."))
        assertEquals("Pruning finished worktrees" to "Removed 2 of 2.", runBanner(log.latest!!))
    }

    @Test fun `leaving the app doesn't leave an action running for good`() {
        // A bridge that takes the connection and never answers: the app is left while grove works.
        java.net.ServerSocket(0).use { server ->
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val client = BridgeClient(Bridge("b1", "Lab-PC", "https://127.0.0.1:${server.localPort}"), OkHttpClient(), scope)
            client.start()
            val id = client.newId()
            assertTrue(client.act(id, "prune", "", GroveDo.prune(id, "")))
            assertTrue(client.runs.value.single().running)
            client.stop()
            assertTrue(client.runs.value.single().lost)
            client.start()
            assertFalse(client.runs.value.single().running)
            client.stop()
            scope.cancel()
        }
    }

    @Test fun `an answer nobody asked for here is still shown, and the log is bounded`() {
        val log = ActionLog(keep = 2)
        log.answered(GroveResult("x", "open", "", true, "ok"))
        assertEquals("x", log.latest!!.id)
        log.started("1", "stop", "a"); log.started("2", "stop", "b")
        assertEquals(listOf("2", "1"), log.runs.map { it.id })
        log.dismiss("2")
        assertEquals("1", log.latest!!.id)
    }
}
