package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Who is listed where on a Grove page and what an agent's sheet offers (#106). Made-up data throughout.
class ListingTest {
    private fun row(id: String, workspace: String? = id, state: String = "", grove: String = "g", branch: String = "", base: String = "", epicBranch: Boolean = false, needsYou: Boolean = false, kind: String = "quick", epic: String = "") =
        Row(id, grove, "demo", "quick-$id", kind, state, "", "", "", needsYou, workspace, null, branch = branch, base = base, epicBranch = epicBranch, epic = epic)
    private fun pane(id: String, ws: String, agent: String = "claude", status: String = "idle", title: String = "") =
        Pane(id, ws, ws, id, agent, status, "/work/demo", title = title)
    private fun pins(vararg panes: Pane) = panes.fold(AgentBook()) { b, p -> b.withPin("b1", p, true) }
    private fun list(rows: List<Row>, panes: List<Pane>, book: AgentBook, filter: String = "all", query: String = "") = boardList("b1", rows, panes, book, filter, query)
    private fun BoardList<Row, Pane>.rowIds() = pinned.map { it.id } to groups.flatMap { it.second }.map { it.id }

    @Test fun `a pinned agent's worktree is listed once, under Pinned`() {
        val rows = listOf(row("a"), row("b"))
        val panes = listOf(pane("p1", "a"), pane("p2", "b"), pane("p3", "elsewhere"), pane("p4", "other"))
        val l = list(rows, panes, pins(panes[0], panes[2]))
        assertEquals(listOf("a") to listOf("b"), l.rowIds())
        assertEquals(listOf("p3"), l.pinnedPanes.map { it.id })
        assertEquals(listOf("p4"), l.agents.map { it.id })
    }

    @Test fun `with several groves each row is its own, and two pinned agents make one row`() {
        val rows = listOf(row("a", grove = "local"), row("w", grove = "wsl"))
        val panes = listOf(pane("p1", "a"), pane("p2", "a", "codex"), pane("p3", "w"))
        val l = list(rows, panes, pins(panes[0], panes[1], panes[2]))
        assertEquals(listOf("a", "w") to emptyList<String>(), l.rowIds())
        assertTrue(l.pinnedPanes.isEmpty())
    }

    @Test fun `filter chips keep what is pinned, and search narrows it`() {
        val rows = listOf(row("a"), row("d", state = "done"))
        val panes = listOf(pane("p1", "a", title = "Tidy the parser"), pane("p2", "d"))
        val book = pins(panes[0])
        assertEquals(listOf("a") to listOf("d"), list(rows, panes, book, filter = "done").rowIds())
        assertEquals(listOf("a") to emptyList<String>(), list(rows, panes, book, query = "parser").rowIds())
        assertEquals(listOf("a") to emptyList<String>(), list(rows, panes, book, query = "quick-a").rowIds())
        assertEquals(emptyList<String>() to listOf("d"), list(rows, panes, book, query = "quick-d").rowIds())
    }

    @Test fun `a worktree is found by the name given to its agent`() {
        val rows = listOf(row("a"), row("b"))
        val panes = listOf(pane("p1", "a"), pane("p2", "b"))
        val book = AgentBook().withName("b1", panes[1], "Reviewer")
        assertEquals(emptyList<String>() to listOf("b"), list(rows, panes, book, query = "review").rowIds())
        assertEquals("Reviewer", worktreeName("b1", listOf(panes[1]), book))
        assertEquals("Reviewer · demo", rowSubline(rows[1], name = "Reviewer"))
    }

    @Test fun `an epic's steps follow their branch into Pinned`() {
        val branch = row("e", epicBranch = true, branch = "epic/x", epic = "GH-10")
        val rows = listOf(branch, row("s1", base = "epic/x"), row("s2", base = "epic/x", state = "done"), row("o", base = "epic/x", grove = "other"))
        val panes = rows.map { pane("p-${it.id}", it.id) }
        val l = list(rows, panes, pins(panes[0]))
        assertEquals(listOf("e", "s1", "s2") to listOf("o"), l.rowIds())
        assertTrue(nestedUnder(l.pinned[1], l.pinned))
        // The done filter shows the pinned branch with only its done step.
        assertEquals(listOf("e", "s2"), list(rows, panes, pins(panes[0]), filter = "done").pinned.map { it.id })
        // A pinned step of an unpinned branch leaves it for Pinned, listed once.
        val step = list(rows, panes, pins(panes[1]))
        assertEquals(listOf("s1") to listOf("e", "s2", "o"), step.rowIds())
        assertEquals(listOf("e", "s1"), list(rows, panes, pins(panes[0], panes[1])).pinned.map { it.id }.take(2))
    }

    @Test fun `terminals are listed as before, and only for a search`() {
        val panes = listOf(pane("p1", "x", agent = ""))
        val book = pins(panes[0])
        assertTrue(list(emptyList(), panes, book).isEmpty)
        assertEquals(listOf("p1"), list(emptyList(), panes, book, query = "p1").terminals.map { it.id })
    }

    @Test fun `Prune stays on the page when every finished worktree is pinned`() {
        val done = row("d", state = "done")
        assertEquals("done", pruneHeader(listOf("active", "done", "reviewed"), emptyList()))
        assertEquals("reviewed", pruneHeader(listOf("reviewed"), emptyList()))
        assertEquals("pinned", pruneHeader(listOf("active"), listOf(done)))
        assertNull(pruneHeader(listOf("active"), listOf(row("a"))))
    }

    @Test fun `a worktree's sheet offers its whole menu with rename and pin, pinned or not`() {
        val r = row("a", epic = "GH-10")
        val panes = listOf(pane("p1", "a"))
        val on = SheetFeatures(epics = true, handOver = true, share = true, usage = true, preview = true, handoff = true)
        fun kinds(book: AgentBook) = sheetItems("b1", r, panes, book, on).map { it.kind }
        val whole = listOf(SheetItemKind.HandOver, SheetItemKind.Epic, SheetItemKind.Share, SheetItemKind.Usage, SheetItemKind.Serve, SheetItemKind.Continue, SheetItemKind.Rename)
        assertEquals(whole + SheetItemKind.Pin, kinds(AgentBook()).filter { it != SheetItemKind.Action })
        assertEquals(whole + SheetItemKind.Unpin, kinds(pins(panes[0])).filter { it != SheetItemKind.Action })
        assertEquals(rowActions(r, true), sheetItems("b1", r, panes, AgentBook()).mapNotNull { it.action })
    }

    @Test fun `with no agent there is nothing to name or pin, and with no worktree nothing that needs one`() {
        val r = row("a")
        assertTrue(sheetItems("b1", r, listOf(pane("p1", "a", agent = "")), AgentBook()).none { it.kind == SheetItemKind.Rename || it.kind == SheetItemKind.Pin })
        val p = pane("p2", "x")
        val every = SheetFeatures(epics = true, handOver = true, share = true, usage = true, preview = true, handoff = true)
        assertEquals(listOf(SheetItemKind.Rename, SheetItemKind.Pin), sheetItems("b1", null, listOf(p), AgentBook(), every).map { it.kind })
        assertEquals(listOf("Name" to "Helper", "Agent" to "claude · idle", "Workspace" to "x", "Path" to "/work/demo"), agentFacts(p, "Helper"))
    }

    /** What a sheet's Pin or Unpin leaves in the phone's own book. */
    private fun toggled(panes: List<Pane>, book: AgentBook, focus: Pane? = null): AgentBook {
        var now = book
        AgentNaming(book, { now = it(now) }).togglePin("b1", row("a"), panes, focus)
        return now
    }

    @Test fun `the sheet names the pinned agent, and unpin clears every pin of the worktree`() {
        val panes = listOf(pane("p1", "a", status = "blocked"), pane("p2", "a", "codex"), pane("p3", "a", "opencode"))
        assertEquals("p1", sheetAgent("b1", panes, AgentBook())?.id)
        assertEquals("p2", sheetAgent("b1", panes, pins(panes[1]))?.id)
        assertTrue(pinnedAgents("b1", panes, toggled(panes, pins(panes[1], panes[2]))).isEmpty())
        assertEquals(listOf("p1"), pinnedAgents("b1", panes, toggled(panes, AgentBook())).map { it.id })
    }

    @Test fun `a row and its Open agent open the pinned agent, not the one that needs you most`() {
        val panes = listOf(pane("p1", "a", status = "blocked"), pane("p2", "a", "codex"))
        assertEquals("p1", openTarget("b1", panes, AgentBook())?.id)
        assertEquals("p2", openTarget("b1", panes, pins(panes[1]))?.id)
    }

    @Test fun `an agent's own page pins and unpins that agent alone`() {
        val panes = listOf(pane("p1", "a", status = "blocked"), pane("p2", "a", "codex"))
        assertEquals(listOf("p2"), pinnedAgents("b1", panes, toggled(panes, AgentBook(), focus = panes[1])).map { it.id })
        assertEquals(listOf("p1"), pinnedAgents("b1", panes, toggled(panes, pins(panes[0], panes[1]), focus = panes[1])).map { it.id })
        // Another agent is pinned: this one's page still offers to pin it.
        assertEquals(SheetItemKind.Pin, sheetItems("b1", row("a"), panes, pins(panes[0]), focus = panes[1]).last().kind)
    }

    @Test fun `a given name stays on the row when another agent becomes more urgent`() {
        val named = AgentBook().withName("b1", pane("p2", "a", "codex"), "Reviewer")
        val panes = listOf(pane("p1", "a", status = "blocked"), pane("p2", "a", "codex"))
        assertEquals("Reviewer", worktreeName("b1", panes, named))
        // Rename acts on the one that has the name; the row still opens the one that needs you.
        assertEquals("p2", sheetAgent("b1", panes, named)?.id)
        assertEquals("p1", openTarget("b1", panes, named)?.id)
    }
}
