package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

// Messages in the shape docs/bridge-protocol.md describes, with made-up values.
class PaneProtocolTest {
    @Test fun `a frame carries its base64 bytes, size and whether it is a whole screen`() {
        val b64 = Base64.getEncoder().encodeToString("hi\u001b[0m".toByteArray())
        val m = parsePaneMessage("""{"t":"frame","pane":"w1:p1","full":true,"width":100,"height":30,"bytes":"$b64","later":1}""") as PaneMsg.Frame
        assertEquals("w1:p1", m.pane); assertTrue(m.full); assertEquals(100, m.width); assertEquals(30, m.height)
        assertArrayEquals("hi\u001b[0m".toByteArray(), m.bytes)
        assertFalse((parsePaneMessage("""{"t":"frame","pane":"p","width":1,"height":1,"bytes":""}""") as PaneMsg.Frame).full)
    }

    @Test fun `bytes that are not base64, and other messages, are not panes' business`() {
        assertNull(parsePaneMessage("""{"t":"frame","pane":"p","bytes":"%%%"}"""))
        assertNull(parsePaneMessage("""{"t":"grove","groves":[]}"""))
        assertNull(parsePaneMessage("not json"))
    }

    @Test fun `a prompt has its choices, or is null when there is none now`() {
        val m = parsePaneMessage("""{"t":"prompt","pane":"w1:p1","prompt":{"context":"Run it?","options":[{"index":0,"label":"Yes"},{"index":1,"label":"No"}],"selected":1}}""") as PaneMsg.Prompt
        assertEquals(ScreenPrompt("Run it?", listOf(PromptOption(0, "Yes"), PromptOption(1, "No")), 1), m.prompt)
        assertNull((parsePaneMessage("""{"t":"prompt","pane":"w1:p1","prompt":null}""") as PaneMsg.Prompt).prompt)
        assertEquals(emptyList<PromptOption>(), (parsePaneMessage("""{"t":"prompt","pane":"p","prompt":{"context":"x","options":[],"selected":0}}""") as PaneMsg.Prompt).prompt!!.options)
    }

    @Test fun `closed and replies say what happened`() {
        assertEquals(PaneMsg.Closed("w1:p1", "no such pane"), parsePaneMessage("""{"t":"closed","pane":"w1:p1","reason":"no such pane"}"""))
        assertEquals(PaneMsg.Reply("pane-3", true, ""), parsePaneMessage("""{"t":"ok","id":"pane-3"}"""))
        assertEquals(PaneMsg.Reply("pane-4", false, "unsupported key"), parsePaneMessage("""{"t":"error","id":"pane-4","message":"unsupported key"}"""))
        assertEquals(PaneMsg.Reply(null, false, "bad json"), parsePaneMessage("""{"t":"error","message":"bad json"}"""))
    }

    @Test fun `the requests are the ones the protocol names, with its limits`() {
        val w = JSONObject(PaneRequests.watch("wsl/w1:p2", 5000, 1))
        assertEquals("watch", w.getString("t")); assertEquals("wsl/w1:p2", w.getString("pane")); assertEquals(400, w.getInt("cols")); assertEquals(2, w.getInt("rows"))
        val k = JSONObject(PaneRequests.keys("pane-1", "w1:p1", listOf("shift+tab")))
        assertEquals("keys", k.getString("t")); assertEquals("shift+tab", k.getJSONArray("keys").getString(0)); assertEquals("pane-1", k.getString("id"))
        val s = JSONObject(PaneRequests.send("pane-2", "w1:p1", "go \"now\"\n"))
        assertEquals("go \"now\"\n", s.getString("text")); assertTrue(s.getBoolean("submit"))
        val c = JSONObject(PaneRequests.choose("pane-3", "w1:p1", PromptOption(1, "No")))
        assertEquals(1, c.getInt("index")); assertEquals("No", c.getString("label"))
        assertEquals("unwatch", JSONObject(PaneRequests.unwatch()).getString("t"))
        assertEquals("unchat", JSONObject(PaneRequests.unchat()).getString("t"))
    }

    private fun pane(id: String, ws: String, wsId: String, agent: String = "", status: String = "idle", grove: String = "") =
        Pane(id, wsId, ws, "name-$id", agent, status, "", grove)

    @Test fun `panes group by workspace in the order sent, and say what each is`() {
        val panes = listOf(pane("w2:p1", "api", "w2", "Claude", "blocked"), pane("w1:p1", "web", "w1", "Claude", "working"), pane("w2:p2", "api", "w2"), pane("wsl/w2:p1", "api", "wsl/w2", grove = "wsl"))
        val groups = groupPanes(panes)
        assertEquals(listOf("w2", "w1", "wsl/w2"), groups.map { it.key })
        assertEquals(listOf("w2:p1", "w2:p2"), groups[0].panes.map { it.id })
        assertEquals("wsl", groups[2].grove)
        assertEquals("Claude · blocked", paneWords(panes[0]))
        assertEquals("terminal", paneWords(panes[2]))
    }

    @Test fun `a pane that closed says so, an offline bridge says it is reconnecting`() {
        assertNull(paneNotice(null, true))
        assertEquals("This pane is gone.", paneNotice("no such pane", true))
        assertEquals("Reconnecting to the bridge…", paneNotice(null, false))
    }
}
