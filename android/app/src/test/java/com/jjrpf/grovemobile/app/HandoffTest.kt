package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Continuing on another machine (#48): made-up answers in the bridge protocol's real shape. */
class HandoffTest {
    private val ok = """{"t":"grove.result","id":"7","action":"handoff","grove":"desk","ok":true,"out":"GH-12-Widget is on origin and its worktree is clean: it can be continued on another machine.",
        "handoff":{"repo":"demo","folder":"GH-12-Widget","branch":"GH-12-Widget","base":"main","head":"0123456789abcdef","subject":"Draw the widget","behind":0,"note":"Tests are left.",
        "command":["grove","new-ticket","demo","GH-12","Widget","--from-branch","--note","Tests are left."]}}"""
    private val refused = """{"t":"grove.result","id":"8","action":"handoff","grove":"desk","ok":false,"out":"GH-12-Widget has 2 commit(s) not on origin, which the other machine would not get. Push them first: git push"}"""

    private fun result(text: String) = (parseActionMessage(text) as ActionMsg.Result).result

    @Test fun `an allowed handoff carries grove's command, unchanged`() {
        val r = result(ok)
        assertTrue(r.ok)
        val d = r.handoff!!
        assertEquals("GH-12-Widget", d.branch)
        assertEquals("Tests are left.", d.note)
        assertEquals(listOf("grove", "new-ticket", "demo", "GH-12", "Widget", "--from-branch", "--note", "Tests are left."), d.command)
    }

    @Test fun `a refusal has no document, and its words are grove's`() {
        val r = result(refused)
        assertFalse(r.ok)
        assertNull(r.handoff)
        assertTrue(r.out.startsWith("GH-12-Widget has 2 commit(s) not on origin"))
        // Another action's result has none either, and a command that isn't strings isn't one.
        assertNull(result("""{"t":"grove.result","id":"1","action":"remove","ok":true,"out":"done"}""").handoff)
        assertNull(handoffDoc(JSONObject("""{"command":["grove",3]}""")))
    }

    @Test fun `the messages, handoff with its note and continue with the command as it came`() {
        val h = JSONObject(GroveDo.handoff("1", "desk", "demo", "GH-12-Widget", "  Tests are left. "))
        assertEquals("handoff", h.getString("action"))
        assertEquals("desk", h.getString("grove"))
        assertEquals("Tests are left.", h.getString("note"))
        assertFalse(JSONObject(GroveDo.handoff("1", "desk", "demo", "GH-12-Widget", " ")).has("note"))
        val cmd = result(ok).handoff!!.command
        val c = JSONObject(GroveDo.continueOn("2", "home", cmd))
        assertEquals("continue", c.getString("action"))
        assertEquals("home", c.getString("grove"))
        assertEquals(cmd, (0 until c.getJSONArray("command").length()).map { c.getJSONArray("command").getString(it) })
    }

    @Test fun `the feature is off when a grove doesn't list it`() {
        val msg = """{"t":"grove","groves":[
            {"id":"a","name":"A","read":true,"features":{"handoff":{"available":true,"why":""}}},
            {"id":"b","name":"B","read":true,"features":{"epics":{"available":true,"why":""}}},
            {"id":"c","name":"C","read":true},
            {"id":"d","name":"D","read":true,"features":{"handoff":{"available":false,"why":"grove's handoff JSON is version 2"}}}],"board":{"rows":[]}}"""
        val groves = (parseMessage(msg) as Msg.Grove).state.groves
        assertEquals(listOf(true, false, false, false), groves.map { it.handoff.available })
        assertEquals("grove's handoff JSON is version 2", groves[3].handoff.why)
    }

    private fun grove(id: String, handoff: Boolean) = GroveInfo(id, id, "", "", true, handoff = FeatureState(handoff, ""))
    private fun row(kind: String) = Row("g\u0000r", "a", "demo", "GH-12-Widget", kind, "", "", "GH-12", "idle", false, null, null)

    @Test fun `offered only for a change of one's own in a grove with handoff`() {
        assertTrue(Handoffs.offered(row("ticket"), grove("a", true)))
        assertTrue(Handoffs.offered(row("quick"), grove("a", true)))
        assertFalse(Handoffs.offered(row("ticket"), grove("a", false)))
        assertFalse(Handoffs.offered(row("review"), grove("a", true)))
        assertFalse(Handoffs.offered(row("main"), grove("a", true)))
        assertFalse(Handoffs.offered(row("ticket"), null))
    }

    @Test fun `it can go on in any grove with handoff on any bridge, never the one it is in`() {
        val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
        val pi = Bridge("b2", "Pi", "https://pi.example.ts.net")
        val all = StartTargets.of("b1", listOf(
            BridgeGroves(desk, true, listOf(grove("a", true), grove("wsl", false), grove("other", true))),
            BridgeGroves(pi, true, listOf(grove("a", true))),
        ))
        assertEquals(listOf("b1" to "other", "b2" to "a"), Handoffs.targets(all, "b1", "a").map { it.bridgeId to it.grove.id })
    }

    @Test fun `the answer is the run's result once grove has answered`() {
        val runs = listOf(ActionRun("7", "handoff", "x", null), ActionRun("8", "handoff", "y", result(refused)))
        assertNull(Handoffs.answer(runs, "7"))
        assertNull(Handoffs.answer(runs, null))
        assertFalse(Handoffs.answer(runs, "8")!!.ok)
    }
}
