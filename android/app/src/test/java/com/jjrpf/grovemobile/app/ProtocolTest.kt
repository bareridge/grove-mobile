package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Messages in the shape docs/bridge-protocol.md describes, with made-up values.
class ProtocolTest {
    private val session = """{"t":"session","version":"abc123","view":{"connected":true,"version":"0.9","panes":[
        {"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","workspace":"api","tab":"main","name":"claude","agent":"Claude","agent_id":"claude","status":"blocked","cwd":"/home/me/api","cols":100,"rows":40,"chat":true,"title":"Fix the login page","session":{"source":"herdr:claude","agent":"claude","kind":"id","value":"s-123"},"someday":{"new":"field"}},
        {"pane_id":"w1:p2","workspace_id":"w1","workspace":"api","name":"shell","status":"unknown"}]}}"""

    @Test fun `a session lists its panes, and fields it doesn't know are ignored`() {
        val m = parseMessage(session) as Msg.Session
        assertEquals("abc123", m.version)
        assertTrue(m.view.connected)
        assertEquals(Pane("w1:p1", "w1", "api", "claude", "Claude", "blocked", "/home/me/api", tab = "main", chat = true, cols = 100, rows = 40, title = "Fix the login page", sessionId = "s-123"), m.view.panes[0])
        assertEquals("", m.view.panes[1].agent) // a missing field is "not known", not an error
    }

    private val grove = """{"t":"grove","groves":[{"id":"desk","name":"Desk","color":"#aabbcc","herdr":true,"error":"","read":true},{"id":"wsl","name":"","color":"","herdr":false,"error":"grove not found","read":false}],
        "board":{"groveName":"","at":1,"remote":true,"herdr":true,"notes":["a note"],
          "rows":[{"id":"desk\u0000r","grove":"desk","repo":"demo","folder":"quick-Thing","kind":"quick","state":"in review","agent":"blocked","agentTop":"blocked","workspace":"w1","ticket":"","summary":"A made-up change","needsYou":true,
                  "pr":{"number":7,"state":"OPEN","draft":false,"decision":"","url":"https://example.test/pr/7","title":"T","checks":{"passed":0,"failed":1,"pending":0}}},
                 {"id":"wsl\u0000r","grove":"wsl","repo":"demo","folder":"quick-Other","kind":"quick","state":"","agent":"idle","workspace":null,"needsYou":false,"pr":null}],
          "reviews":[{"grove":"desk","repo":"demo","number":3,"title":"Shared review","url":"https://example.test/pr/3","author":"sam","draft":false}],"mine":[]}}"""

    @Test fun `the board's rows carry their grove, pr and whether they need you`() {
        val g = (parseMessage(grove) as Msg.Grove).state
        assertEquals(listOf("desk", "wsl"), g.groves.map { it.id })
        assertEquals("wsl", g.groves[1].name.ifEmpty { g.groves[1].id }) // an unnamed grove falls back to its id
        val r = g.rows[0]
        assertTrue(r.needsYou)
        assertEquals("w1", r.workspace)
        assertEquals(PrInfo(7, "OPEN", "", 1, "T", "https://example.test/pr/7", false, 0, 0), r.pr)
        assertEquals("checks failing", prWords(r.pr!!))
        assertNull(g.rows[1].workspace)
        assertNull(g.rows[1].pr)
        assertEquals("idle", g.rows[1].agent) // agentTop missing: falls back to agent
        assertEquals(listOf(Review("desk", "demo", 3, "Shared review", "sam", "https://example.test/pr/3")), g.reviews)
        assertEquals(listOf("a note"), g.notes)
    }

    @Test fun `no board yet, or none readable, is an empty state with the reason`() {
        val g = (parseMessage("""{"t":"grove","groves":[],"board":null,"error":"The grove command isn't installed on this machine."}""") as Msg.Grove).state
        assertTrue(g.rows.isEmpty())
        assertEquals("The grove command isn't installed on this machine.", g.error)
    }

    @Test fun `events, answers and errors`() {
        val e = (parseMessage("""{"t":"event","event":{"kind":"pr.approved","grove":"desk","repo":"demo","number":7,"title":"T","at":1}}""") as Msg.Event).event
        assertEquals(AppEvent("pr.approved", "desk", "", "demo", 7, "T"), e)
        assertEquals(Msg.Ok(2, true), parseMessage("""{"t":"ok","id":2,"push":true}"""))
        assertEquals(Msg.Error(9, "That isn't a push token."), parseMessage("""{"t":"error","id":9,"message":"That isn't a push token."}"""))
        assertEquals(Msg.Error(null, "bad json"), parseMessage("""{"t":"error","message":"bad json"}"""))
    }

    @Test fun `a message this version doesn't use, or isn't json, is skipped`() {
        assertNull(parseMessage("""{"t":"tickets","tickets":[]}"""))
        assertNull(parseMessage("""{"t":"somethingNew"}"""))
        assertNull(parseMessage("not json"))
        assertNull(parseMessage("""{"t":"session"}"""))
        assertFalse(parseMessage("""{"t":"session","view":{}}""") == null)
    }

    @Test fun `a refusal is said in words`() {
        assertTrue(connectionProblem(401, null).contains("Tailscale"))
        assertTrue(connectionProblem(403, null).contains("isn't allowed"))
        assertTrue(connectionProblem(null, "timeout").contains("timeout"))
        assertEquals("The bridge answered 502.", connectionProblem(502, null))
        // Another web server on that port (the machine's https port serving something else).
        for (code in listOf(200, 301)) assertTrue(connectionProblem(code, null).contains("not a bridge"))
    }
}
