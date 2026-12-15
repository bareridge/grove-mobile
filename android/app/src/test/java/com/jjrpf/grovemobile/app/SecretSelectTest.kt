package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Which secret requests a chat and a linked group's page show (#40). Made-up requests throughout.
class SecretSelectTest {
    private fun req(id: String, worktree: String = "", agent: String = "") =
        PendingSecret(id, "ref-$id", "", "n", 0L, "Desk", worktree, agent, "")
    private fun pane(id: String, ws: String, agent: String = "claude") = Pane(id, ws, ws, id, agent, "idle", "/tmp")
    private fun row(folder: String, ws: String?) = Row("r-$folder", "local", "demo", folder, "quick", "", "", "", "", false, ws, null)

    @Test fun `a chat takes the requests of its own worktree`() {
        val rows = listOf(row("quick-a", "w1"), row("quick-b", "w2"))
        val p = pane("p1", "w1")
        val wt = SecretSelect.worktreeOf(p, rows, listOf(p))
        assertEquals("demo/quick-a", wt)
        val got = SecretSelect.forChat(listOf(req("1", "demo/quick-a"), req("2", "demo/quick-b"), req("3")), p, wt)
        assertEquals(listOf("1"), got.map { it.id })
    }

    @Test fun `a chat outside any worktree takes requests that name no worktree and its agent`() {
        val p = pane("p9", "w9", agent = "claude")
        assertNull(SecretSelect.worktreeOf(p, listOf(row("quick-a", "w1")), listOf(p)))
        val got = SecretSelect.forChat(listOf(req("1", agent = "claude"), req("2", agent = "other"), req("3", "demo/quick-a", "claude"), req("4")), p, null)
        assertEquals(listOf("1"), got.map { it.id })
    }

    @Test fun `a chat whose pane has no agent name matches nothing without a worktree`() {
        assertEquals(emptyList<PendingSecret>(), SecretSelect.forChat(listOf(req("1")), pane("p", "w", agent = ""), null))
    }

    @Test fun `the sheet opens once per request`() {
        val mine = listOf(req("1"), req("2"))
        assertEquals("1", SecretSelect.nextToOpen(mine, emptyList())?.id)
        assertEquals("2", SecretSelect.nextToOpen(mine, listOf("1"))?.id)
        assertNull(SecretSelect.nextToOpen(mine, listOf("1", "2")))
        assertNull(SecretSelect.nextToOpen(emptyList(), emptyList()))
    }

    @Test fun `a group shows the requests of the machines in view only`() {
        val desk = Bridge("b1", "Desk", "https://desk.example.ts.net")
        val box = Bridge("b2", "Box", "https://box.example.ts.net")
        val lab = Bridge("b3", "Lab", "https://lab.example.ts.net")
        val members = listOf(desk, box, lab).map { Member(it, Conn.Online, null, emptyList()) }
        val by = mapOf("b1" to listOf(req("1")), "b2" to emptyList(), "b3" to listOf(req("3")))
        val all = SecretSelect.forGroup(members, members) { by.getValue(it.id) }
        assertEquals(listOf("b1", "b3"), all.map { it.first.id })
        val one = SecretSelect.forGroup(members, members.filter { it.bridge.id == "b3" }) { by.getValue(it.id) }
        assertEquals(listOf("b3"), one.map { it.first.id })
        assertEquals(listOf("3"), one.single().second.map { it.id })
    }
}
