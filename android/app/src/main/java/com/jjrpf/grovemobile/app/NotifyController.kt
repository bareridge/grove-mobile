package com.jjrpf.grovemobile.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** Where Firebase's token comes from. [supported] is false in a build with no `google-services.json`: push is then off. */
interface Tokens {
    val supported: Boolean
    suspend fun token(): String?
}

/** What the phone remembers about push, per bridge. */
interface PushStore {
    /** Bridges this phone asked to push to; a wake-up connects to each. */
    fun enabled(): Set<String>
    fun setEnabled(bridge: String, on: Boolean)
    fun lastSeen(bridge: String): Long
    fun setLastSeen(bridge: String, at: Long)
    /** The subscription id the bridge gave for the last token, so a new token can replace it. */
    fun subId(bridge: String): String?
    fun setSubId(bridge: String, id: String?)
}

/** What a bridge's page draws. */
data class NotifyUi(
    val loading: Boolean = true,
    /** This build has Firebase configured. */
    val supported: Boolean = true,
    /** This bridge can deliver by Firebase (`notify.get` lists `fcm`). */
    val bridgeCanPush: Boolean = false,
    val subscription: Subscription? = null,
    val busy: Boolean = false,
    /** The agent messages the bridge keeps (`notices.history`), newest first. Empty until [NotifyController.loadMessages] answers. */
    val messages: List<Notice> = emptyList(),
    val messagesLoaded: Boolean = false,
    /** The last thing that went wrong, or a short confirmation, in words for a person. */
    val message: String? = null,
)

/**
 * Notifications on one bridge: turn them on (`notify.get`, then `notify.subscribe` with the Firebase
 * token), the four kinds and Quiet (`notify.prefs`), a test (`notify.test`). The bridge decides what
 * is a notice and what a switch lets through; this only asks and shows what it says.
 */
class NotifyController(private val bridgeId: String, private val link: Link, private val tokens: Tokens, private val store: PushStore, private val label: String, private val defaults: () -> NoticePrefs = { NoticePrefs() }) {
    private val state = MutableStateFlow(NotifyUi(supported = tokens.supported))
    val ui: StateFlow<NotifyUi> = state

    private fun target(token: String) = JSONObject().put("token", token)

    /** Reads whether this bridge can push and whether this phone is subscribed. */
    suspend fun refresh() {
        if (!tokens.supported) return update { copy(loading = false, supported = false) }
        try {
            val token = tokens.token()
            val fields = JSONObject().put("delivery", "fcm").also { if (token != null) it.put("target", target(token)) }
            val info = link.call("notify.get", fields).notify
            val sub = info?.subscription?.takeIf { it.delivery == "fcm" }
            // A phone that was told it was subscribed but whose bridge forgot it (or the reverse) follows the bridge.
            store.setEnabled(bridgeId, sub != null)
            store.setSubId(bridgeId, sub?.id)
            update { copy(loading = false, bridgeCanPush = info?.fcmProject != null, subscription = sub, message = null) }
        } catch (e: BridgeError) {
            update { copy(loading = false, message = e.message) }
        }
    }

    suspend fun turnOn() = guarded {
        val token = tokens.token() ?: throw BridgeError("Firebase didn't give this phone a token. Is it online?")
        val reply = link.call("notify.subscribe", JSONObject().put("delivery", "fcm").put("target", target(token)).put("label", label).put("prefs", (state.value.subscription?.prefs ?: defaults()).toJson()))
        val sub = reply.notify?.subscription ?: throw BridgeError("The bridge didn't confirm the subscription.")
        store.setEnabled(bridgeId, true)
        store.setSubId(bridgeId, sub.id)
        update { copy(subscription = sub, message = null) }
    }

    suspend fun turnOff() = guarded {
        val sub = state.value.subscription ?: return@guarded
        link.call("notify.unsubscribe", JSONObject().put("sub", sub.id))
        store.setEnabled(bridgeId, false)
        store.setSubId(bridgeId, null)
        update { copy(subscription = null, message = null) }
    }

    suspend fun setKind(kind: String, on: Boolean) = setPrefs { it.with(kind, on) }

    suspend fun setQuiet(quiet: Boolean) = setPrefs { it.copy(quiet = quiet) }

    /** A grove of this bridge muted or heard again. */
    suspend fun setGrove(grove: String, on: Boolean) = setPrefs { it.withGrove(grove, on) }

    /** Quiet hours on (in the phone's own time zone) or off (null). */
    suspend fun setQuietHours(hours: QuietHours?) = setPrefs { it.copy(quietHours = hours) }

    private suspend fun setPrefs(change: (NoticePrefs) -> NoticePrefs) = guarded {
        val sub = state.value.subscription ?: return@guarded
        val reply = link.call("notify.prefs", JSONObject().put("sub", sub.id).put("prefs", change(sub.prefs).toJson()))
        update { copy(subscription = reply.notify?.subscription ?: sub.copy(prefs = change(sub.prefs)), message = null) }
    }

    /** An agent's worktree (`<repo>/<folder>`) muted or heard again: its messages stop or start arriving on this device. */
    suspend fun setWorktree(worktree: String, on: Boolean) = setPrefs { it.withWorktree(worktree, on) }

    /** The agent messages the bridge kept (7 days, up to 200), for the Agent messages list. Needs no subscription: it reads the bridge's history. */
    suspend fun loadMessages() {
        try {
            val got = link.call("notices.history", JSONObject().put("kind", "agent").put("limit", 50)).notices
            update { copy(messages = got.filter { it.kind == "agent" }.sortedByDescending { it.at }, messagesLoaded = true) }
        } catch (e: BridgeError) {
            // A bridge from before agent messages doesn't know the request: no list, and nothing else is affected.
            update { copy(messages = emptyList(), messagesLoaded = true) }
        }
    }

    suspend fun test() = guarded {
        val sub = state.value.subscription ?: return@guarded
        link.call("notify.test", JSONObject().put("sub", sub.id))
        update { copy(message = "Sent. It should arrive in a moment.") }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        update { copy(busy = true) }
        try {
            block()
        } catch (e: BridgeError) {
            update { copy(message = e.message) }
        } finally {
            update { copy(busy = false) }
        }
    }

    private fun update(f: NotifyUi.() -> NotifyUi) {
        state.value = state.value.f()
    }

    companion object {
        /**
         * Firebase gave this phone a new token: replace what each bridge holds. The old subscription goes
         * first (it can no longer be reached), then the new token subscribes with the switches it had.
         */
        suspend fun resubscribe(bridgeId: String, link: Link, token: String, oldToken: String?, label: String, store: PushStore) {
            val old = store.subId(bridgeId)
            var prefs = NoticePrefs()
            if (old != null) {
                // Keep the person's switches across the new token: the bridge still has them under the old subscription, found by the old token.
                if (oldToken != null) try { prefs = link.call("notify.get", JSONObject().put("delivery", "fcm").put("target", JSONObject().put("token", oldToken))).notify?.subscription?.prefs ?: prefs } catch (_: BridgeError) {}
                try { link.call("notify.unsubscribe", JSONObject().put("sub", old)) } catch (_: BridgeError) {}
            }
            val sub = link.call("notify.subscribe", JSONObject().put("delivery", "fcm").put("target", JSONObject().put("token", token)).put("label", label).put("prefs", prefs.toJson())).notify?.subscription
            store.setSubId(bridgeId, sub?.id)
        }
    }
}
