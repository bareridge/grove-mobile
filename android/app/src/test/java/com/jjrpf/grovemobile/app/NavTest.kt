package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavTest {
    @Test fun `the bridge's bar is Grove, Tickets, Usage and New, each labelled`() {
        assertEquals(listOf("grove", "tickets", "usage", "new"), Nav.bridgeBar)
        assertEquals(listOf("Grove", "Tickets", "Usage", "New"), Nav.bridgeBar.map { PAGE_TABS.getValue(it).label.toString() })
        // Four tabs, so each has an icon of its own.
        assertEquals(4, Nav.bridgeBar.map { PAGE_TABS.getValue(it).icon }.toSet().size)
    }

    @Test fun `a linked group has no Tickets tab, as its page never had Tickets`() {
        assertEquals(listOf("grove", "usage", "new"), Nav.groupBar)
        assertTrue(Nav.groupBar.all { it in PAGE_TABS })
    }

    @Test fun `every destination that had a route still has one from a bridge's Grove page`() {
        // Before: Tickets, Repos, Usage, Settings from the header or the bar; epics from a chip; notifications from the card.
        Destination.entries.forEach { d -> assertNotNull("$d has no route", Nav.route(d)) }
        assertEquals(listOf("Settings button", "Repos"), Nav.route(Destination.Repos))
        // Nothing is more than two taps away.
        Destination.entries.forEach { d -> assertTrue("$d is too deep", Nav.route(d)!!.size <= 2) }
        // Tickets and Usage are one tap, their tab; Settings is one tap too, the cog in the header.
        listOf(Destination.Tickets, Destination.Usage, Destination.Settings).forEach { assertEquals(1, Nav.route(it)!!.size) }
    }

    @Test fun `a group keeps the routes it had, with Usage in the bar and Settings in the header`() {
        assertEquals(listOf("Usage tab"), Nav.groupRoute(Destination.Usage))
        assertEquals(listOf("Settings button"), Nav.groupRoute(Destination.Settings))
        assertEquals(listOf("Epic chip"), Nav.groupRoute(Destination.Epics))
        // Tickets and Repos stay on each bridge's own page, as before.
        assertNull(Nav.groupRoute(Destination.Tickets))
        assertNull(Nav.groupRoute(Destination.Repos))
        // Notifications: the defaults page is in the group's Settings (the bridge's own controls are on its page).
        assertEquals(listOf("Settings button", "Notifications"), Nav.groupRoute(Destination.Notifications))
    }

    @Test fun `New is in both bars and is not a page`() {
        assertEquals(Nav.NEW, Nav.bridgeBar.last())
        assertEquals(Nav.NEW, Nav.groupBar.last())
        assertTrue(Nav.SETTINGS !in Nav.bridgeBar && Nav.SETTINGS !in Nav.groupBar)
        assertEquals("New", PAGE_TABS.getValue(Nav.NEW).label.toString())
    }
}
