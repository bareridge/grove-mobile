package com.jjrpf.grovemobile.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Switching agent and permission mode (#72), against the messages grove-bridge#30 (E4) proposes,
// with made-up values. No bridge runs here: these are the fakes.
class AgentSwitchTest {
    private val modes = listOf(AgentMode("claude", "auto", "auto", "transcript"))
    private fun row(modes: List<AgentMode> = this.modes, kind: String = "quick") =
        Row("g\u0000r", "desk", "demo", "quick-Thing", kind, "active", "", "", "", false, "w1", null, modes = modes)

    @Test fun `the board's modes are read, and a missing field is none`() {
        val board = """{"t":"grove","groves":[],"board":{"rows":[
            {"id":"a","repo":"demo","folder":"quick-A","modes":[{"agent":"claude","mode":"edits","native":"acceptEdits","from":"footer","later":1},{"agent":"opencode","mode":""}]},
            {"id":"b","repo":"demo","folder":"quick-B"}]}}"""
        val rows = (parseMessage(board) as Msg.Grove).state.rows
        assertEquals(listOf(AgentMode("claude", "edits", "acceptEdits", "footer")), rows[0].modes) // an entry with no mode says nothing
        assertTrue(rows[1].modes.isEmpty())
    }

    @Test fun `switch-agent and mode carry what the proposal names`() {
        val s = JSONObject(GroveDo.switchAgent("1", "desk", "demo", "quick-Thing", "opencode", " gpt-x "))
        assertEquals("grove.do", s.getString("t")); assertEquals("switch-agent", s.getString("action")); assertEquals("desk", s.getString("grove"))
        assertEquals("demo", s.getString("repo")); assertEquals("quick-Thing", s.getString("folder")); assertEquals("opencode", s.getString("agent")); assertEquals("gpt-x", s.getString("model"))
        assertFalse(s.has("force")); assertFalse(s.has("noteOnly"))
        assertFalse(JSONObject(GroveDo.switchAgent("2", "desk", "demo", "quick-Thing", "codex", "  ")).has("model")) // no model: omitted
        val m = JSONObject(GroveDo.mode("3", "desk", "demo", "quick-Thing", "edits"))
        assertEquals("mode", m.getString("action")); assertEquals("edits", m.getString("mode")); assertEquals("quick-Thing", m.getString("folder"))
    }

    @Test fun `the menu offers both only where grove sent modes, and only for work with an agent`() {
        val kinds = { r: Row, pane: Boolean -> rowActions(r, pane).map { it.kind } }
        assertEquals(listOf(RowActionKind.Finish, RowActionKind.SwitchAgent, RowActionKind.Mode, RowActionKind.Remove), kinds(row(), true))
        assertEquals(listOf(RowActionKind.Finish, RowActionKind.Remove), kinds(row(modes = emptyList()), true)) // an older grove looks as before
        assertFalse(kinds(row(), false).any { it == RowActionKind.SwitchAgent || it == RowActionKind.Mode }) // no workspace open
        assertFalse(kinds(row(kind = "review"), true).any { it == RowActionKind.SwitchAgent || it == RowActionKind.Mode }) // a review is only looked at
    }

    @Test fun `the row shows the mode of the agent running in it`() {
        val two = listOf(AgentMode("opencode", "ask"), AgentMode("claude", "full"))
        assertEquals("full", modeOf(row(two), "claude")?.mode)
        assertEquals("ask", modeOf(row(two), "")?.mode) // kind unknown: the first
        assertEquals("ask", modeOf(row(two), "codex")?.mode)
        assertNull(modeOf(row(emptyList()), "claude"))
        assertEquals("demo · auto mode", rowSubline(row(), "claude"))
        assertEquals("demo", rowSubline(row(emptyList()), "claude"))
        assertEquals("plan", modeLabel("plan")) // a mode this app doesn't know is shown as grove said it
        assertTrue(sheetFacts(row(), emptyList()).contains("Mode" to "auto"))
        assertTrue(sheetFacts(row(emptyList()), emptyList()).none { it.first == "Mode" })
    }

    @Test fun `the four modes are in grove's order and only full is a warning`() {
        assertEquals(listOf("ask", "edits", "auto", "full"), PERMISSION_MODES.map { it.id })
        assertEquals(listOf("full"), PERMISSION_MODES.filter { it.danger }.map { it.id })
    }

    @Test fun `the agent switch targets leave out the running one`() {
        assertEquals(listOf("opencode", "codex"), switchTargets("claude").map { it.id })
        assertEquals(AGENT_CHOICES.size, switchTargets("").size)
        assertTrue(switchAgentBody("quick-Thing", "opencode", "gpt-x").contains("OpenCode on gpt-x"))
        assertTrue(switchAgentBody("quick-Thing", "opencode", " ").contains("starts OpenCode in the same workspace"))
    }

    @Test fun `the banner names each action`() {
        assertEquals("Switching agent of demo/quick-Thing", actionLabel("switch-agent", "demo/quick-Thing"))
        assertEquals("Changing mode of demo/quick-Thing", actionLabel("mode", "demo/quick-Thing"))
    }
}
