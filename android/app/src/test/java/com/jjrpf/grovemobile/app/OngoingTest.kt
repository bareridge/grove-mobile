package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OngoingTest {
    private val desk = Bridge("b1", "Desk", "http://desk")
    private val box = Bridge("b2", "Box", "http://box")
    private fun pane(id: String, status: String, agent: String = "claude", grove: String = "g", title: String = "task $id") =
        Pane(id, "w1", "ws", "n", agent, status, "/home/x/proj", grove = grove, title = title)
    private fun read(vararg r: Pair<Bridge, List<Pane>>) = r.map { BridgePanes(it.first, it.second) }
    private val none: (String) -> Set<String> = { emptySet() }

    @Test fun `three agents on two machines are counted per machine`() {
        val s = Ongoing.compute(read(desk to listOf(pane("p1", "working"), pane("p2", "blocked")), box to listOf(pane("p1", "working"))), none, OngoingSnapshot(), 10)
        assertEquals(listOf(MachineCount("b1", "Desk", 1, 1, 0), MachineCount("b2", "Box", 0, 1, 0)), s.machines)
        assertEquals(2, s.working); assertEquals(1, s.needs)
        assertEquals("1 needs you · 2 working", Ongoing.title(s))
    }

    @Test fun `one finishing updates the counts and becomes the latest agent`() {
        val first = Ongoing.compute(read(desk to listOf(pane("p1", "working"), pane("p2", "working")), box to listOf(pane("p1", "working"))), none, OngoingSnapshot(), 10)
        assertNull(first.latest)
        val next = Ongoing.compute(read(desk to listOf(pane("p1", "working"), pane("p2", "done")), box to listOf(pane("p1", "working"))), none, first, 20)
        assertEquals(2, next.working); assertEquals(1, next.done)
        assertEquals(LatestAgent("b1", "p2", "task p2", "done", "Desk"), next.latest)
        assertEquals("task p2 finished · Desk", Ongoing.body(next))
        // Nothing changed since: the same agent stays the latest.
        assertEquals(next.latest, Ongoing.compute(read(desk to listOf(pane("p1", "working"), pane("p2", "done")), box to listOf(pane("p1", "working"))), none, next, 30).latest)
    }

    @Test fun `plain terminals, idle agents and hidden groves are not counted`() {
        val s = Ongoing.compute(read(desk to listOf(pane("p1", "working", agent = ""), pane("p2", "idle"), pane("p3", "working", grove = "hid"), pane("p4", "working"))), { setOf("hid") }, OngoingSnapshot(), 1)
        assertEquals(1, s.working); assertEquals(0, s.done)
    }

    @Test fun `a bridge that wasn't read keeps its counts and doesn't make its agents new`() {
        val first = Ongoing.compute(read(desk to listOf(pane("p1", "working")), box to listOf(pane("p1", "working"))), none, OngoingSnapshot(), 1)
        val offline = Ongoing.compute(read(desk to listOf(pane("p1", "working"))), none, first, 2)
        assertEquals(2, offline.working)
        val back = Ongoing.compute(read(desk to listOf(pane("p1", "working")), box to listOf(pane("p1", "working"))), none, offline, 3)
        assertNull(back.latest)
    }

    @Test fun `waking one bridge keeps the others' panes, in the list's order`() {
        val order = listOf("b1", "b2")
        val first = Ongoing.compute(read(desk to listOf(pane("p1", "working")), box to listOf(pane("p1", "blocked"))), none, OngoingSnapshot(), 1, order)
        val woken = Ongoing.compute(read(box to listOf(pane("p1", "done"))), none, first, 2, order)
        assertEquals(listOf("b1", "b2"), woken.machines.map { it.bridgeId })
        assertEquals(MachineCount("b1", "Desk", 0, 1, 0), woken.machines[0])
        assertEquals("p1", woken.latest?.paneId)
    }

    @Test fun `a latest agent that is gone is dropped`() {
        val a = Ongoing.compute(read(desk to listOf(pane("p1", "working"))), none, OngoingSnapshot(), 1)
        val b = Ongoing.compute(read(desk to listOf(pane("p1", "done"))), none, a, 2)
        assertEquals("p1", b.latest?.paneId)
        assertNull(Ongoing.compute(read(desk to emptyList()), none, b, 3).latest)
    }

    @Test fun `it shows only when asked for and something is going on`() {
        val busy = Ongoing.compute(read(desk to listOf(pane("p1", "working"))), none, OngoingSnapshot(), 1)
        val finished = Ongoing.compute(read(desk to listOf(pane("p1", "done"))), none, OngoingSnapshot(), 1)
        assertTrue(Ongoing.shows(true, busy)); assertFalse(Ongoing.shows(false, busy)); assertFalse(Ongoing.shows(true, finished))
    }

    @Test fun `a snapshot survives being saved and junk is empty`() {
        val s = Ongoing.compute(read(desk to listOf(pane("p1", "working")), box to listOf(pane("p1", "blocked"))), none, OngoingSnapshot(), 5)
        val s2 = Ongoing.compute(read(desk to listOf(pane("p1", "done")), box to listOf(pane("p1", "blocked"))), none, s, 6)
        assertEquals(s2, OngoingSnapshot.decode(s2.encode()))
        assertEquals(OngoingSnapshot(), OngoingSnapshot.decode("nope"))
        assertEquals(OngoingSnapshot(), OngoingSnapshot.decode(null))
        assertEquals("idle", Ongoing.line(MachineCount("b", "B", 0, 0, 0)))
    }

    @Test fun `the setting is off by default and survives being saved`() {
        assertFalse(Settings().ongoing)
        assertEquals(Settings(ongoing = true), Settings.decode(Settings(ongoing = true).encode()))
        assertEquals(Settings(), Settings.decode("""{"ongoing":"yes"}"""))
    }
}
