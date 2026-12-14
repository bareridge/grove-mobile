package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentsTest {
    private fun pane(title: String = "", workspace: String = "", cwd: String = "/home/me", agent: String = "claude", id: String = "w1:p1", session: String = "") =
        Pane(id, "w1", workspace, agent, agent, "idle", cwd, title = title, sessionId = session)

    @Test fun `an agent is called by its session's title, else its workspace, else its folder`() {
        assertEquals("Fix the login page", agentLabel(pane("Fix the login page", "Desk")))
        assertEquals("Fix the login page", agentLabel(pane("OC | Fix the login page", agent = "opencode")))
        // A stock or shell-style title says nothing: the workspace says more.
        assertEquals("Desk", agentLabel(pane("Claude Code", "Desk")))
        assertEquals("notes", agentLabel(pane("me@box:~/dev/notes", "notes", "/home/me/dev/notes", agent = "agy")))
        // A workspace of "~" is no name: the folder is.
        assertEquals("api", agentLabel(pane("", "~", "/home/me/dev/api")))
        assertEquals("~", agentLabel(pane("", "~", "/home/me")))
        assertEquals("claude", agentLabel(pane("", "", "")))
    }

    @Test fun `the line under it says the agent, its state and where, unless the name already does`() {
        assertEquals("claude · idle · Desk", agentSubline(pane("Fix it", "Desk"), "Fix it"))
        assertEquals("claude · idle", agentSubline(pane("", "Desk"), "Desk"))
    }

    @Test fun `a name given here wins, and blank goes back to its own`() {
        val p = pane("Fix the login page", "Desk", session = "s1")
        val book = AgentBook().withName("b1", p, " Desk agent ")
        assertEquals("Desk agent", book.label("b1", p))
        assertEquals("Fix the login page", book.label("b2", p)) // another bridge's pane of the same id is another agent
        assertEquals("Fix the login page", book.withName("b1", p, "").label("b1", p))
        assertEquals(emptyMap<String, String>(), book.withName("b1", p, "").names)
    }

    @Test fun `a named or pinned agent is found by its session or its pane`() {
        val p = pane(id = "w1:p1", session = "s1")
        val book = AgentBook().withName("b1", p, "Desk agent").withPin("b1", p, true)
        // herdr restarted and resumed the session in a new pane.
        val moved = pane(id = "w7:p1", session = "s1")
        assertEquals("Desk agent", book.label("b1", moved))
        assertTrue(book.pinned("b1", moved))
        // A new session started in the same pane.
        val fresh = pane(id = "w1:p1", session = "s2")
        assertEquals("Desk agent", book.label("b1", fresh))
        assertTrue(book.pinned("b1", fresh))
        assertFalse(book.withPin("b1", p, false).pinned("b1", moved))
    }

    @Test fun `the book survives being saved and read, and a forgotten bridge's entries go`() {
        val p = pane(session = "s1")
        val book = AgentBook().withName("b1", p, "Desk agent").withPin("b1", p, true).withName("b2", p, "Other")
        assertEquals(book, AgentBook.decode(book.encode()))
        assertEquals(AgentBook(), AgentBook.decode("junk"))
        val left = book.withoutBridge("b1")
        assertEquals(setOf("b2|s:s1", "b2|p:w1:p1"), left.names.keys)
        assertTrue(left.pins.isEmpty())
    }

    @Test fun `a square's mark is one or two characters, an emoji counting as one`() {
        assertEquals("🖥️", cleanMark("🖥️"))
        assertEquals("DK", cleanMark(" DKX "))
        assertEquals("👨‍💻", cleanMark("👨‍💻"))
        assertEquals("", cleanMark("  "))
        assertEquals("🇺🇸A", cleanMark("🇺🇸AB"))
        assertEquals("1️⃣2", cleanMark("1️⃣23"))
    }

    @Test fun `search finds an agent by the name given it or its title`() {
        val p = pane("Fix the login page", "Desk")
        assertTrue(paneMatches(p, "Desk agent", "desk ag"))
        assertTrue(paneMatches(p, "x", "login"))
        assertFalse(paneMatches(p, "x", "nothing"))
    }

    @Test fun `a Material icon is kept as its name and codepoint, and found by searching`() {
        val home = iconMark("home", 0xe88a)
        assertEquals("mi:home:e88a", home)
        assertEquals(home, cleanMark(home)) // not cut to two characters
        assertEquals(0xe88a, MarkStyle(home, 0).icon)
        assertEquals(null, MarkStyle("🍓", 0).icon)
        val all = parseCodepoints(listOf("home e88a", "home_work ea09", "desktop_windows e30c", "junk", "rocket_launch eb9b"))
        assertEquals(listOf("home", "home_work"), searchIcons(all, "home").map { it.first })
        assertEquals(listOf("desktop_windows"), searchIcons(all, "desktop win").map { it.first })
        assertTrue(searchIcons(all, " ").isEmpty())
        assertEquals(10, TOP_ICONS.size)
    }

    @Test fun `emoji are found by their Unicode names`() {
        assertTrue("🐧" in searchEmoji("penguin"))
        assertTrue(searchEmoji("red apple").contains("🍎"))
        assertTrue(searchEmoji("zzqx").isEmpty())
    }
}
