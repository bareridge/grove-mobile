package com.jjrpf.grovemobile.app

/**
 * Where a person can go in the app, and how they get there. Plain Kotlin so the JVM tests can
 * check that nothing has become unreachable when the navigation changes; the screens only draw it.
 */
enum class Destination { Grove, Tickets, Repos, Usage, Settings, Epics, Notifications }

object Nav {
    /** The keys of the pages the bottom bar holds, in order. The bar is the app's only navigation. */
    const val GROVE = "grove"
    const val TICKETS = "tickets"
    const val USAGE = "usage"
    const val SETTINGS = "settings"
    /** Not a page: the bar's New tab opens Start work over the page you are on. */
    const val NEW = "new"

    /** A bridge's bottom bar: three pages and New, the same for everyone, no setting to change it. Settings is the cog in the header. */
    val bridgeBar = listOf(GROVE, TICKETS, USAGE, NEW)

    /** A linked group's bar: Tickets stay on each bridge's own page, so the group has no such tab. */
    val groupBar = listOf(GROVE, USAGE, NEW)

    /** The taps that reach [d] from a bridge's Grove page, or null where there is no route. */
    fun route(d: Destination): List<String>? = when (d) {
        Destination.Grove -> emptyList()
        Destination.Tickets -> listOf("Tickets tab")
        Destination.Usage -> listOf("Usage tab")
        Destination.Settings -> listOf("Settings button")
        // Repos lives in Settings now, one entry down.
        Destination.Repos -> listOf("Settings button", "Repos")
        // A worktree's epic chip, on the Grove page.
        Destination.Epics -> listOf("Epic chip")
        // The Grove page's Notifications row, or Settings' Notifications entry: one page either way.
        Destination.Notifications -> listOf("Settings button", "Notifications")
    }

    /** The same, from a linked group's Grove page; null for what that page doesn't have (as before). */
    fun groupRoute(d: Destination): List<String>? = when (d) {
        Destination.Tickets, Destination.Repos -> null
        else -> route(d)
    }
}
