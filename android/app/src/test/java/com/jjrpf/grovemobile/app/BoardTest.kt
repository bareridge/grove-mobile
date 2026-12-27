package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The Grove and Tickets pages' decisions, checked against web/app.js: the same groups, filters,
// PR words and avatar colours, so the two clients read as one design. Made-up data throughout.
class BoardTest {
    private fun row(id: String, state: String = "", needsYou: Boolean = false, agentTop: String = "", pr: PrInfo? = null, removing: Boolean = false, epicBranch: Boolean = false, branch: String = "", base: String = "", repo: String = "demo", grove: String = "g") =
        Row(id, grove, repo, "quick-$id", "quick", state, "", "", agentTop, needsYou, null, pr, agentTop = agentTop, branch = branch, base = base, epicBranch = epicBranch, removing = removing)

    @Test fun `a worktree is in the group grove's state and its agent say`() {
        assertEquals("needs", groveGroup(row("a", needsYou = true, state = "done")))
        assertEquals("needs", groveGroup(row("a", agentTop = "blocked")))
        assertEquals("needs", groveGroup(row("a", agentTop = "done")))
        assertEquals("in review", groveGroup(row("a", state = "in review")))
        assertEquals("parked", groveGroup(row("a", state = "parked")))
        assertEquals("done", groveGroup(row("a", state = "done")))
        assertEquals("active", groveGroup(row("a", state = "something new")))
        assertEquals("active", groveGroup(row("a")))
        assertEquals("removing", groveGroup(row("a", needsYou = true, removing = true)))
    }

    @Test fun `groups come in page order and an empty one is left out`() {
        val rows = listOf(row("d", state = "done"), row("a"), row("n", needsYou = true), row("r", state = "in review"))
        assertEquals(listOf("needs", "active", "in review", "done"), groupRows(rows, "all", "").map { it.first })
        assertEquals(listOf("Needs you", "Active", "In review", "Done"), groupRows(rows, "all", "").map { groupLabel(it.first) })
    }

    @Test fun `the filter chips narrow the page`() {
        val rows = listOf(row("d", state = "done"), row("v", state = "reviewed"), row("a"), row("n", needsYou = true), row("r", state = "in review"))
        assertEquals(listOf("n"), groupRows(rows, "needs", "").flatMap { it.second }.map { it.id })
        assertEquals(listOf("r"), groupRows(rows, "review", "").flatMap { it.second }.map { it.id })
        assertEquals(setOf("d", "v"), groupRows(rows, "done", "").flatMap { it.second }.map { it.id }.toSet())
        assertEquals(5, groupRows(rows, "all", "").flatMap { it.second }.size)
    }

    @Test fun `search looks at repo, folder, ticket, summary, agent, branch and PR title`() {
        val r = row("a", pr = PrInfo(4, "OPEN", "", 0, "Fix the Widget", "u")).copy(ticket = "GH-9", summary = "tidy", branch = "feat-x")
        assertTrue(matchesQuery(r, "widget"))
        assertTrue(matchesQuery(r, "GH-9"))
        assertTrue(matchesQuery(r, " FEAT-x "))
        assertTrue(matchesQuery(r, "quick-a"))
        assertTrue(matchesQuery(r, ""))
        assertEquals(false, matchesQuery(r, "nope"))
    }

    @Test fun `an epic's steps sit under its branch row, in its own grove only`() {
        val branch = row("b", epicBranch = true, branch = "GH-1-Epic", state = "in review")
        val step = row("s", base = "GH-1-Epic", state = "done")
        val other = row("o", base = "GH-1-Epic", grove = "elsewhere")
        val g = groupRows(listOf(branch, step, other), "all", "")
        assertEquals(listOf("active" to listOf("o"), "in review" to listOf("b", "s")), g.map { it.first to it.second.map { r -> r.id } })
        // A step whose branch row is filtered out stays where it was.
        assertEquals(listOf("done" to listOf("s")), groupRows(listOf(branch, step), "done", "").map { it.first to it.second.map { r -> r.id } })
    }

    @Test fun `the PR chip says what the web chip says`() {
        fun pr(state: String = "OPEN", draft: Boolean = false, decision: String = "", failed: Int = 0, pending: Int = 0, passed: Int = 0) = PrInfo(7, state, decision, failed, "T", "u", draft, passed, pending)
        assertNull(prChip(null))
        assertEquals(ChipText("#7 merged", Tone.Quiet), prChip(pr("MERGED")))
        assertEquals(ChipText("#7 closed", Tone.Quiet), prChip(pr("CLOSED")))
        assertEquals(ChipText("#7 draft", Tone.Quiet), prChip(pr(draft = true)))
        assertEquals(ChipText("#7 changes", Tone.Bad), prChip(pr(decision = "CHANGES_REQUESTED", failed = 2)))
        assertEquals(ChipText("#7 ✗2", Tone.Bad), prChip(pr(failed = 2)))
        assertEquals(ChipText("#7 approved", Tone.Ok), prChip(pr(decision = "APPROVED", passed = 3)))
        assertEquals(ChipText("#7 ⋯", Tone.Warn), prChip(pr(pending = 1, passed = 2)))
        assertEquals(ChipText("#7 ✓", Tone.Ok), prChip(pr(passed = 2)))
        assertEquals(ChipText("#7", Tone.Quiet), prChip(pr()))
    }

    @Test fun `avatar colours are the web app's hash of the repo name`() {
        // Values taken from web/app.js's hue() for the same names.
        assertEquals(0xFFD0587AL, avatarColor("grove-mobile"))
        assertEquals(0xFFA06BE0L, avatarColor("demo"))
        assertEquals(0xFF2FA58FL, avatarColor("a"))
        assertEquals(0xFFB8963AL, avatarColor("héllo"))
        assertEquals(0xFF5D7BE0L, avatarColor("zzzzzzzzzzzzzzzzzz"))
        assertEquals("G", avatarLetter("grove"))
        assertEquals("?", avatarLetter(""))
    }

    @Test fun `the line under the name is the repo, a ticket the name lacks, the agent and the summary`() {
        val r = row("a", agentTop = "working").copy(ticket = "GH-5", ticketStatus = "open", agentText = "working 3m")
        assertEquals("demo · GH-5 · working 3m", rowSubline(r))
        assertEquals("demo · working 3m · Make it short", rowSubline(r.copy(folder = "GH-5-ShortName", summary = "Make it short")))
        assertEquals("another ticket's key is not this one", "demo · GH-5 · working 3m", rowSubline(r.copy(folder = "GH-55-Other")))
        assertEquals("demo", rowSubline(row("a", agentTop = "idle").copy(agentText = "idle (2)")))
        assertEquals("demo", rowSubline(row("a")))
        assertEquals("demo", rowSubline(row("a", agentTop = "-")))
    }

    @Test fun `the most urgent pane of a worktree is the one that opens`() {
        fun p(id: String, status: String) = Pane(id, "w1", "ws", id, "claude", status, "")
        assertEquals("b", urgentPane(listOf(p("a", "idle"), p("b", "blocked"), p("c", "working")))?.id)
        assertEquals("c", urgentPane(listOf(p("a", "idle"), p("c", "working")))?.id)
        assertNull(urgentPane(emptyList()))
    }

    @Test fun `the badge counts worktrees and loose agents that need you`() {
        val panes = listOf(Pane("p1", "w1", "ws", "n", "claude", "blocked", ""), Pane("p2", "w9", "ws", "n", "claude", "blocked", ""), Pane("p3", "w9", "ws", "n", "", "blocked", ""))
        val rows = listOf(row("a", needsYou = true).copy(workspace = "w1"), row("b"))
        // The worktree (its pane p1 is claimed by it) and the loose blocked agent p2; a blocked terminal is not an agent.
        assertEquals(2, needsYouCount(rows, panes))
    }

    @Test fun `the sheet lists only the facts it has`() {
        val r = row("a", state = "in review", pr = PrInfo(3, "OPEN", "", 0, "T", "u", checksPassed = 1)).copy(ahead = 2, dirty = 1, model = "m1", base = "main", path = "/p/a", ticket = "GH-2")
        assertEquals(
            listOf("State" to "in review", "Agent" to "no workspace open", "Ticket" to "GH-2", "PR" to "#3 ✓", "Git" to "2 ahead, 1 uncommitted", "Model" to "m1", "Path" to "/p/a"),
            sheetFacts(r, emptyList()),
        )
        assertEquals("clean", sheetFacts(row("a"), emptyList()).first { it.first == "Git" }.second)
    }

    @Test fun `tickets group by grove and repo, filter by source and search`() {
        fun t(repo: String, key: String, source: String, grove: String = "g", title: String = "A ticket") = TicketRow(grove, source, repo, key, key, title, "open", listOf("bug"), "u")
        val l = listOf(t("r1", "GH-1", "github"), t("r2", "PROJ-2", "jira", title = "Widget"), t("r1", "GH-3", "github"), t("r1", "GH-4", "github", grove = "h"))
        assertEquals(listOf(("g" to "r1") to 2, ("g" to "r2") to 1, ("h" to "r1") to 1), groupTickets(l, "all", "").map { it.first to it.second.size })
        assertEquals(listOf("r2"), groupTickets(l, "jira", "").map { it.first.second })
        assertEquals(listOf("PROJ-2"), groupTickets(l, "all", "widget").flatMap { it.second }.map { it.key })
        assertEquals(listOf("all" to "All", "github" to "GitHub", "jira" to "Jira"), ticketSources(l))
        assertTrue(ticketSources(l.filter { it.source == "github" }).isEmpty()) // one tracker: nothing to choose
    }

}
