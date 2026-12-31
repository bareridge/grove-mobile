package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// What keeps the radio and the CPU quiet (GH-122): which bridge a push wakes, when a bridge that is
// away is tried again, how long a connection outlives the screen, and when the ongoing notification
// is worth drawing again. Plain Kotlin and tested on the JVM.

/**
 * The bridges a push wakes. It names its subscription (`sub`), so only the bridge that holds it is
 * asked; with none, or one no bridge here has, every one is. [only] is UnifiedPush's own answer: each
 * bridge has its own registration.
 */
fun wakeTargets(bridges: List<Bridge>, enabled: Set<String>, subOf: (String) -> String?, sub: String, only: String?): List<Bridge> {
    val on = bridges.filter { it.id in enabled && (only == null || it.id == only) }
    if (only != null || sub.isEmpty()) return on
    return on.filter { subOf(it.id) == sub }.ifEmpty { on }
}

/** How long to wait before the next try of a bridge that didn't answer: short at first, for a restart, then ever longer. */
class Backoff(private val first: Long = 1_000, private val max: Long = 120_000) {
    private var wait = first
    fun next(): Long = wait.also { wait = (wait * 2).coerceAtMost(max) }
    fun reset() { wait = first }
}

/** Whether the phone has a network, and how many times one has (re)appeared. */
class NetworkState(up: Boolean = true) {
    data class Now(val up: Boolean, val arrivals: Int)

    private var carriedBy: String? = null
    private val flow = MutableStateFlow(Now(up, 0))
    val now: StateFlow<Now> = flow
    fun arrived() = flow.update { Now(true, it.arrivals + 1) }
    fun lost() = flow.update { it.copy(up = false) }
    /**
     * What carries the network now (Wi-Fi, mobile data). Behind a VPN that stays up, this is what says the phone
     * got its network back: a change counts as an arrival.
     */
    @Synchronized fun carried(by: String) {
        if (carriedBy != null && carriedBy != by) arrived()
        carriedBy = by
    }
}

/** A bridge on the phone itself (a test's, through `adb reverse`) is reached with no network at all. */
fun needsNetwork(url: String): Boolean {
    val host = url.substringAfter("://").substringBefore('/').let { if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':') }
    return host != "localhost" && host != "[::1]" && !host.startsWith("127.")
}

/**
 * Waits before the next try. A network that appears, or a [kick] (a pull to refresh), ends the wait at once;
 * with no network there is nothing to try, so it waits for one or the other. [since] is what both stood at
 * when the last try began, so what happened during it counts. True when the wait was cut short.
 */
suspend fun awaitRetry(wait: Long, needsNetwork: Boolean, network: NetworkState, kick: StateFlow<Int>, since: Pair<Int, Int>): Boolean {
    val woken = combine(network.now, kick) { n, k -> n.arrivals != since.first || k != since.second }
    if (needsNetwork && !network.now.value.up) {
        woken.first { it }
        return true
    }
    return withTimeoutOrNull(wait) { woken.first { it } } != null
}

/**
 * Leaving the screen for a moment (the file picker, a share sheet) keeps the connections for [ms], so coming
 * back doesn't read everything again. After that, [end] closes them.
 */
class Grace(private val scope: CoroutineScope, private val ms: Long = GRACE_MS, private val end: () -> Unit) {
    private var job: Job? = null

    fun leave() {
        job?.cancel()
        job = scope.launch { delay(ms); end() }
    }

    fun back() {
        job?.cancel()
        job = null
    }

    companion object { const val GRACE_MS = 5_000L }
}

/** How stale the "as of" time may get before an otherwise unchanged snapshot is drawn again. */
const val ONGOING_STALE_MS = 60_000L

/** Whether the ongoing notification and the widget need drawing: something in them changed, or their time is old. */
fun ongoingChanged(old: OngoingSnapshot, next: OngoingSnapshot): Boolean = next.copy(at = old.at) != old || next.at - old.at >= ONGOING_STALE_MS
