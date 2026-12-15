package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavTest {
    @Test fun `the bridge's bar is Grove, Tickets, Usage and Settings, each labelled`() {
        assertEquals(listOf("grove", "tickets", "usage", "settings"), Nav.bridgeBar)
        assertEquals(listOf("Grove", "Tickets", "Usage", "Settings"), Nav.bridgeBar.map { PAGE_TABS.getValue(it).label })
        // Four tabs, so each has an icon of its own.
        assertEquals(4, Nav.bridgeBar.map { PAGE_TABS.getValue(it).icon }.toSet().size)
    }

    @Test fun `a linked group has no Tickets tab, as its page never had Tickets`() {
        assertEquals(listOf("grove", "usage", "settings"), Nav.groupBar)
        assertTrue(Nav.groupBar.all { it in PAGE_TABS })
    }

    @Test fun `every destination that had a route still has one from a bridge's Grove page`() {
        // Before: Tickets, Repos, Usage, Settings from the header or the bar; epics from a chip; notifications from the card.
        Destination.entries.forEach { d -> assertNotNull("$d has no route", Nav.route(d)) }
        assertEquals(listOf("Settings tab", "Repos"), Nav.route(Destination.Repos))
        // Nothing is more than two taps away.
        Destination.entries.forEach { d -> assertTrue("$d is too deep", Nav.route(d)!!.size <= 2) }
        // The four pages are one tap: their tab.
        listOf(Destination.Tickets, Destination.Usage, Destination.Settings).forEach { assertEquals(1, Nav.route(it)!!.size) }
    }

    @Test fun `a group keeps the routes it had and gains Usage and Settings in the bar`() {
        assertEquals(listOf("Usage tab"), Nav.groupRoute(Destination.Usage))
        assertEquals(listOf("Settings tab"), Nav.groupRoute(Destination.Settings))
        assertEquals(listOf("Epic chip"), Nav.groupRoute(Destination.Epics))
        // Tickets and Repos stay on each bridge's own page, as before.
        assertNull(Nav.groupRoute(Destination.Tickets))
        assertNull(Nav.groupRoute(Destination.Repos))
        // Notifications: the defaults page is in the group's Settings (the bridge's own controls are on its page).
        assertEquals(listOf("Settings tab", "Notifications"), Nav.groupRoute(Destination.Notifications))
    }
}
