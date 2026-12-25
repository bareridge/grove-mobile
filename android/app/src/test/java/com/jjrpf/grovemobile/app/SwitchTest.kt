package com.jjrpf.grovemobile.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The switch timeline (docs/bridge-protocol.md: "Switching agents") against grove's shared vector,
// and the grove.do messages for `switch` and `switch-bulk`. Values are made up.
class SwitchTest {
    private val vector = JSONObject(SwitchTest::class.java.getResource("/vectors/switch-timeline.json")!!.readText())

    private fun message(threads: JSONArray, grove: String = "local") = JSONObject().put("t", "switch").put("grove", grove).put("threads", threads).toString()

    @Test fun `reads the threads the bridge made from grove's timeline`() {
        val read = Switches.parse(message(vector.getJSONArray("threads")))!!
        assertEquals("local", read.grove)
        assertEquals("", read.error)
        assertEquals(listOf("app/PROJ-5-Thing", "desk"), read.threads.map { it.target })
        val t = read.threads[0]
        assertEquals("agy", t.owner)
        assertEquals("failed-over", t.phase)
        assertEquals(listOf("switch", "failover"), t.events.map { it.event })
        assertEquals(SwitchEvent(1766534400.5, "switch", "claude", "opencode", "default", "manual", ""), t.events[0])
        assertEquals("Could not confirm the claude in desk stopped: not switching.", read.threads[1].events[0].why)
    }

    @Test fun `drops what the vector says to drop and ignores fields it does not know`() {
        val raw = vector.getJSONObject("grove").getJSONArray("timeline")
        val read = Switches.parse(message(raw))!!
        // the thread with no target and the entry that is no thread go; the events with no numeric `at` and the one that is no event go
        assertEquals(listOf("app/PROJ-5-Thing", "desk"), read.threads.map { it.target })
        assertEquals(listOf("switch", "failover"), read.threads[0].events.map { it.event })
        assertEquals("", read.threads[0].events[1].account) // null from grove reads as none
    }

    @Test fun `a read that failed carries grove's error and no threads`() {
        val read = Switches.parse("""{"t":"switch","grove":"","error":"grove: unknown command timeline"}""")!!
        assertEquals("grove: unknown command timeline", read.error)
        assertTrue(read.threads.isEmpty())
    }

    @Test fun `other messages are not a switch read`() {
        assertNull(Switches.parse("""{"t":"epic","epic":"EX-1"}"""))
        assertNull(Switches.parse("not json"))
    }

    @Test fun `a row's thread is found by repo and folder, the Desk's by its name`() {
        val read = Switches.parse(message(vector.getJSONArray("threads")))!!
        assertEquals("agy", Switches.threadOf(read, "app", "PROJ-5-Thing")?.owner)
        assertNull(Switches.threadOf(read, "app", "PROJ-6-Other"))
        assertEquals("desk", Switches.desk(read)?.target)
    }

    @Test fun `an event is a line with its route, account and grove's own reason`() {
        val t = Switches.parse(message(vector.getJSONArray("threads")))!!.threads
        assertEquals("switch: claude -> opencode (default)", Switches.line(t[0].events[0]))
        assertEquals("failover: opencode -> agy", Switches.line(t[0].events[1]))
        assertEquals("refused · Could not confirm the claude in desk stopped: not switching.", Switches.line(t[1].events[0]))
        // an event this app doesn't know shows by its name
        assertEquals("brand-new", Switches.line(SwitchEvent(1.0, "brand-new", "", "", "", "", "")))
    }

    @Test fun `exhausted says what to do, other phases say nothing extra`() {
        assertEquals("Out of usage on both: switch by hand when one has quota.", Switches.note(SwitchThread("desk", "", "exhausted", emptyList())))
        assertEquals("", Switches.note(SwitchThread("desk", "agy", "failed-over", emptyList())))
    }

    @Test fun `targets are the listed agents then any seen, without the current one`() {
        val read = Switches.parse(message(vector.getJSONArray("threads")))!!
        val seen = Switches.seenIn(listOf(read))
        assertEquals(listOf("claude", "opencode", "codex", "agy"), Switches.targets("", seen).map { it.id })
        assertEquals(listOf("opencode", "codex", "agy"), Switches.targets("claude", seen).map { it.id })
        assertEquals(listOf("claude", "opencode", "codex"), Switches.targets("", emptyList()).map { it.id })
    }

    @Test fun `threads are counted once per grove read`() {
        val read = Switches.parse(message(vector.getJSONArray("threads"), "local"))!!
        assertEquals(2, Switches.count(listOf(read)))
        assertEquals(0, Switches.count(emptyList()))
    }

    @Test fun `switch get names the grove only when there is one`() {
        val none = JSONObject(Switches.get(""))
        assertEquals("switch.get", none.getString("t"))
        assertTrue(!none.has("grove"))
        assertEquals("local", JSONObject(Switches.get("local")).getString("grove"))
    }

    @Test fun `switching a worktree sends its repo and folder, the Desk sends desk true`() {
        val one = JSONObject(GroveDo.switch("7", "local", "app", "PROJ-5-Thing", "agy", account = "work", model = " "))
        assertEquals("switch", one.getString("action"))
        assertEquals("app", one.getString("repo"))
        assertEquals("PROJ-5-Thing", one.getString("folder"))
        assertEquals("agy", one.getString("to"))
        assertEquals("work", one.getString("account"))
        assertTrue(!one.has("model") && !one.has("desk"))
        val desk = JSONObject(GroveDo.switch("8", "", "", "", "agy", desk = true))
        assertTrue(desk.getBoolean("desk"))
        assertTrue(!desk.has("repo") && !desk.has("folder") && !desk.has("grove"))
    }

    @Test fun `switching every limited session defaults to limited only`() {
        val m = JSONObject(GroveDo.switchBulk("9", "local", "claude", "agy"))
        assertEquals("switch-bulk", m.getString("action"))
        assertEquals("claude", m.getString("from"))
        assertEquals("agy", m.getString("to"))
        assertTrue(!m.has("limited")) // grove's default is limited
        assertEquals(false, JSONObject(GroveDo.switchBulk("9", "local", "claude", "agy", limited = false)).getBoolean("limited"))
    }
}
