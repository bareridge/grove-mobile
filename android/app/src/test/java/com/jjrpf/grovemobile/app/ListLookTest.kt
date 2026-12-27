package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ListLookTest {
    private val picked = Settings(headerLook = HeaderLook.Two, rowLook = RowLook.Line)

    @Test fun `a stable release wears the known look whatever is saved`() {
        assertEquals(ListLook.STABLE, ListLook.of(picked, trying = false))
        assertEquals(ListLook(HeaderLook.Two, RowLook.Line), ListLook.of(picked, trying = true))
    }

    @Test fun `the picked looks are kept, and an unknown one is the default`() {
        assertEquals(picked, Settings.decode(picked.encode()))
        val odd = Settings.decode("""{"headerLook":"gone","rowLook":"gone"}""")
        assertEquals(Settings().headerLook to Settings().rowLook, odd.headerLook to odd.rowLook)
    }

    @Test fun `the filter button says what is picked, or All`() {
        val machines = listOf("" to "All machines", "b1" to "Desk")
        assertEquals("All", filterSummary(listOf(machines to "", BOARD_FILTERS to "all")))
        assertEquals("Needs you", filterSummary(listOf(machines to "", BOARD_FILTERS to "needs")))
        assertEquals("Desk · Done", filterSummary(listOf(machines to "b1", BOARD_FILTERS to "done")))
        assertEquals("All", filterSummary(listOf(emptyList<Pair<String, String>>() to "all")))
    }

    @Test fun `a thin row's line has the repo, the agent and the summary, and a ticket only when the name lacks it`() {
        val r = Row("1", "g", "demo", "GH-5-ShortName", "ticket", "", "Make it short", "GH-5", "", false, null, null, agentTop = "working", agentText = "working 3m", ticketStatus = "open")
        assertEquals("demo · working 3m · Make it short", slimSubline(r))
        assertEquals("demo · GH-5 · working 3m · Make it short", slimSubline(r.copy(folder = "quick-ShortName")))
        assertEquals("another ticket's key is not this one", "demo · GH-5 · working 3m · Make it short", slimSubline(r.copy(folder = "GH-55-Other")))
        assertEquals("demo · Make it short", slimSubline(r.copy(agentTop = "idle", agentText = "idle")))
        assertEquals("demo", slimSubline(r.copy(agentTop = "-", summary = "")))
    }
}
