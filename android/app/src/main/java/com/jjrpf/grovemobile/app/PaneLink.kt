package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * One open pane: watches it on the bridge, keeps the screen its frames draw, and types into it.
 * Everything runs on the scope's thread (the main one), so the screen is never written while it is drawn.
 * After a reconnect it asks again, as the protocol says a client must.
 */
class PaneLink(private val client: BridgeClient, val pane: Pane, scope: CoroutineScope) {
    val screen = TerminalScreen()
    private val revFlow = MutableStateFlow(0)
    private val promptFlow = MutableStateFlow<ScreenPrompt?>(null)
    private val closedFlow = MutableStateFlow<String?>(null)
    private val problemFlow = MutableStateFlow<String?>(null)
    /** Counts every change to [screen]; draw again when it moves. */
    val rev: StateFlow<Int> = revFlow
    val prompt: StateFlow<ScreenPrompt?> = promptFlow
    /** Why the live view ended (`closed`'s reason), or null while it runs. */
    val closed: StateFlow<String?> = closedFlow
    /** What the bridge refused last (a key it doesn't know, a choice no longer on screen), or null. */
    val problem: StateFlow<String?> = problemFlow

    private var cols = 0
    private var rows = 0
    private var nextId = 1
    private val jobs = ArrayList<Job>()

    init {
        jobs += scope.launch {
            client.incoming.collect { text ->
                when (val m = parsePaneMessage(text)) {
                    is PaneMsg.Frame -> if (m.pane == pane.id) frame(m)
                    is PaneMsg.Closed -> if (m.pane == pane.id) { closedFlow.value = m.reason }
                    is PaneMsg.Prompt -> if (m.pane == pane.id) promptFlow.value = m.prompt
                    is PaneMsg.Reply -> if (m.id?.startsWith(ID_PREFIX) == true) problemFlow.value = if (m.ok) null else m.message
                    null -> {}
                }
            }
        }
        // Every time the connection comes (back), ask for the view again: the bridge forgot it.
        jobs += scope.launch {
            client.conn.collect { if (it == Conn.Online) subscribe() }
        }
    }

    private fun frame(m: PaneMsg.Frame) {
        closedFlow.value = null
        if (m.width > 0 && m.height > 0) screen.resize(m.width, m.height)
        if (m.full) screen.reset()
        screen.write(m.bytes)
        revFlow.value++
    }

    private fun subscribe() {
        if (cols == 0 || rows == 0) return // asked for when the screen knows how big it is
        closedFlow.value = null
        client.send(PaneRequests.watch(pane.id, cols, rows))
        // A blocked agent's dialog arrives with the chat's reading of the screen, so open it too (the items are not used here).
        if (pane.chat) client.send(PaneRequests.chat(pane.id))
    }

    /** The room the screen has, in cells. Asks the bridge to render at that size. */
    fun resize(newCols: Int, newRows: Int) {
        if (newCols < 2 || newRows < 2 || (newCols == cols && newRows == rows)) return
        cols = newCols; rows = newRows
        if (client.conn.value == Conn.Online) subscribe()
    }

    private fun id() = ID_PREFIX + nextId++

    /** Types [text] into the pane, and presses Enter after it when [submit]. */
    fun sendText(text: String, submit: Boolean = true) {
        if (text.isEmpty() && !submit) return
        problemFlow.value = null
        if (!client.send(PaneRequests.send(id(), pane.id, text, submit))) problemFlow.value = notSent()
    }

    /** Sends what was typed or tapped, in order: text as it is (no Enter), keys by name. */
    fun type(list: List<Typed>) {
        problemFlow.value = null
        for (t in list) {
            val ok = when (t) {
                is Typed.Text -> t.text.isEmpty() || client.send(PaneRequests.send(id(), pane.id, t.text, submit = false))
                is Typed.Keys -> t.keys.isEmpty() || client.send(PaneRequests.keys(id(), pane.id, t.keys))
            }
            if (!ok) { problemFlow.value = notSent(); return }
        }
    }

    fun key(key: String) {
        problemFlow.value = null
        if (!client.send(PaneRequests.keys(id(), pane.id, listOf(key)))) problemFlow.value = notSent()
    }

    fun choose(option: PromptOption) {
        problemFlow.value = null
        if (!client.send(PaneRequests.choose(id(), pane.id, option))) problemFlow.value = notSent()
    }

    /** Leaves the pane: stops the stream and the chat, and stops listening. */
    fun close() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        if (cols != 0) {
            client.send(PaneRequests.unwatch())
            if (pane.chat) client.send(PaneRequests.unchat())
        }
    }

    companion object {
        const val ID_PREFIX = "pane-"
        fun notSent() = if (Shots.on) Shots.WHY else NOT_CONNECTED
        const val NOT_CONNECTED = "Not connected to the bridge."
    }
}
