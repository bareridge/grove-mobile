package com.jjrpf.grovemobile.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

// grove's shared pins and order on the screen (#107); what they are and how they are drawn is Pins.kt and Listing.kt.

/** The names and pins the pages read: the phone's own, and over them what each bridge's grove keeps. */
@Composable
fun ProvideAgents(model: AppModel, bridges: List<Bridge>, content: @Composable () -> Unit) {
    val local by model.agents.collectAsState()
    val shared = HashMap<String, Kept>()
    bridges.forEach { b ->
        key(b.id) {
            val client = model.client(b)
            val grove by client.grove.collectAsState()
            val session by client.session.collectAsState()
            val agents by client.pins.agents.collectAsState()
            shared.putAll(sharedKept(b.id, grove?.rows.orEmpty(), session?.panes.orEmpty(), agents))
        }
    }
    val book = local.copy(shared = shared)
    val naming = remember(book, bridges) { AgentNaming(book, model::updateAgents) { id -> bridges.firstOrNull { it.id == id }?.let { model.client(it).pins } } }
    CompositionLocalProvider(LocalAgents provides naming, content = content)
}

/** The most a page being opened is held back for grove's answer. */
private const val OPEN_WAIT_MS = 1_000L
/** The most a pull waits. The bridge sends a board only when it changed, so an unchanged one takes all of it. */
private const val PULL_WAIT_MS = 5_000L

/**
 * A page's order by use: the one taken as it opened or was last pulled, and how to take it again. While
 * [waiting], the page was just opened and grove hasn't answered: nothing is drawn or remembered yet.
 */
class PageSorting(val order: PageOrder, val moved: Map<String, Int>, val waiting: Boolean, val refreshing: Boolean, val pull: () -> Unit) {
    /** [boardList]'s way of ordering a page that has grove's order ([shared]); null leaves it as it was. */
    fun of(shared: Boolean, settled: Boolean = true): Sorting? = if (shared) Sorting(order, true, moved, settled && !waiting) else null
}

@Composable
fun rememberPageSorting(clients: List<BridgeClient>): PageSorting {
    var taken by remember { mutableStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    val order = remember(taken) { PageOrder() }
    val moved = HashMap<String, Int>()
    clients.forEach { c ->
        key(c.bridge.id) {
            val mine by c.pins.moved.collectAsState()
            mine.forEach { (k, n) -> moved[movedKey(c.bridge.id, k)] = n }
        }
    }
    // Said from the first frame on, so the old order is never drawn and then changed.
    var waiting by remember { mutableStateOf(clients.any { it.pins.offered.value && it.conn.value == Conn.Online }) }
    LaunchedEffect(Unit) {
        val asked = clients.mapNotNull { c ->
            val answer = Awaited(c.pins.answers)
            if (c.pins.refresh() && c.conn.value == Conn.Online) answer else null
        }
        awaitAll(asked, OPEN_WAIT_MS)
        waiting = false
    }
    LaunchedEffect(refreshing) {
        if (!refreshing) return@LaunchedEffect
        val asked = clients.filter { it.pins.offered.value && it.conn.value == Conn.Online }.flatMap { c ->
            buildList {
                val board = Awaited(c.boards)
                if (c.send("""{"t":"grove.refresh"}""")) add(board)
                val pins = Awaited(c.pins.answers)
                if (c.pins.refresh()) add(pins)
            }
        }
        awaitAll(asked, PULL_WAIT_MS)
        taken++
        refreshing = false
    }
    return PageSorting(order, moved, waiting, refreshing) {
        refreshing = true
        clients.forEach { it.retryNow() } // a pull also tries the machines that are away, now
    }
}

/** The page's list, which can be pulled down to take its order again, where it has one to take ([on]). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PullToReorder(on: Boolean, sorting: PageSorting, content: @Composable BoxScope.() -> Unit) {
    val state = rememberPullToRefreshState()
    Box(Modifier.fillMaxSize().pullToRefresh(isRefreshing = sorting.refreshing, state = state, enabled = on, onRefresh = sorting.pull)) {
        // Held back, not reordered in sight: the page's header stays, its rows come once, in their order.
        if (!(on && sorting.waiting)) content()
        // Drawn only while pulled or refreshing: at rest it is out of sight, but a screen reader would still find a nameless progress bar.
        if (on && (sorting.refreshing || state.distanceFraction > 0f)) {
            PullToRefreshDefaults.Indicator(
                state = state, isRefreshing = sorting.refreshing,
                modifier = Modifier.align(Alignment.TopCenter).semantics(mergeDescendants = true) { contentDescription = own("Refresh"); stateDescription = own(if (sorting.refreshing) "In progress" else "Pull to refresh") },
            )
        }
    }
}
