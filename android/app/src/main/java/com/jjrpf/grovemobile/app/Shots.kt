package com.jjrpf.grovemobile.app

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/**
 * Screenshot mode (GH-108), for as long as the app is open: whether it is on, the pictures taken so
 * far, and whether the report page is showing. Nothing here is saved; a report's draft is
 * [FeedbackDrafts]'.
 *
 * In the mode the app only looks. Everything that would send, start, remove or save something asks
 * [refuse] first, and what goes to a bridge is checked once, at the socket ([allows]).
 */
object Shots {
    // The state below must exist before any screen is composed: one made during a composition isn't
    // watched by it, and that screen would not redraw when the mode starts. The activity sees to it.
    var on by mutableStateOf(false)
        private set
    /** The report page is open. */
    var report by mutableStateOf(false)
    /** Pictures taken and not yet moved into the draft, oldest first. */
    val pictures = mutableStateListOf<Bitmap>()
    /** Shows a short word to the person; the activity sets it. */
    var say: (String) -> Unit = {}

    const val WHY = "Off while taking pictures for feedback."

    /** The messages that only read, or stop reading: all a bridge is sent in the mode. A new message is refused until it is listed. */
    private val reads = setOf(
        "grove.watch", "notices.watch", "notices.unwatch", "wake.done", "notices.history", "secrets.watch", "inbox.watch", "inbox.unwatch", "share.watch", "share.unwatch",
        "watch", "unwatch", "chat", "unchat", "commands", "tickets.list", "repos.list", "usage.summary", "epic.get", "switch.get",
        "preview.list", "preview.close", "notify.get", "vault.status", "secrets.passkeys", "share.list", "grove.refresh", "pins.get",
    )

    fun start() {
        report = false
        on = true
    }

    /** Ends the mode; [toReport] opens the report with what was taken. */
    fun end(toReport: Boolean = false) {
        on = false
        if (toReport) report = true
    }

    /** To the report page, from anywhere: it ends the mode first. */
    fun openReport() = end(toReport = true)

    /** True, with a word to the person, when the mode is on and the thing about to happen must not. */
    fun refuse(): Boolean {
        if (!on) return false
        say(WHY)
        return true
    }

    /** Whether a bridge may be sent a message of type [type] now. */
    fun allowsType(type: String): Boolean = !on || type in reads || !refuse()

    /** The same for a whole frame. */
    fun allows(frame: String): Boolean = !on || allowsType(try { JSONObject(frame).optString("t") } catch (e: Exception) { "" })
}
