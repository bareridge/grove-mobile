package com.jjrpf.grovemobile.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Where a delivery's address comes from: Firebase's token (the default), or a UnifiedPush endpoint ([UnifiedPushTokens]).
 * [supported] is false in a build with no `google-services.json`: Firebase push is then off.
 */
interface Tokens {
    val supported: Boolean
    /** The address, asking for one if there is none yet (this is what turning notifications on uses). Null if none came. */
    suspend fun token(): String?
    /** The `delivery` name the bridge knows this by (`notify.subscribe`). */
    val delivery: String get() = "fcm"
    /** The field of the subscribe `target` that carries the address: `{ token }` or `{ endpoint }`. */
    val targetKey: String get() = "token"
    /** The address this phone already has, without asking for one: reading the page must not register anything. */
    suspend fun known(): String? = token()
    /** Turning off: give the address back. */
    suspend fun release() {}
    /** What to tell the person when [token] gave nothing. */
    val missing: String get() = "Firebase didn't give this phone a token. Is it online?"
}

fun Tokens.target(address: String): JSONObject = JSONObject().put(targetKey, address)

/** The two ways a phone can be woken. The bridge's `delivery` names are these. */
object PushMethod {
    const val FCM = "fcm"
    const val UNIFIED = "unifiedpush"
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
    /** How this bridge wakes this phone ([PushMethod]), or null while it was never chosen. */
    fun method(bridge: String): String? = null
    fun setMethod(bridge: String, method: String) {}
    /** The UnifiedPush endpoint the distributor gave for this bridge's registration. */
    fun endpoint(bridge: String): String? = null
    fun setEndpoint(bridge: String, endpoint: String?) {}
    /** Whether this bridge should group routine updates: the person's choice, on until they say otherwise. */
    fun group(bridge: String): Boolean = true
    fun setGroup(bridge: String, on: Boolean) {}
    /** What the bridge last confirmed of it, as `<subscription>:<on>`, or null if it never has (it can't group). */
    fun groupConfirmed(bridge: String): String? = null
    fun setGroupConfirmed(bridge: String, confirmed: String) {}
}

/** What a bridge's page draws. */
data class NotifyUi(
    val loading: Boolean = true,
    /** The way chosen can work in this build: Firebase needs `google-services.json`; UnifiedPush needs nothing built in. */
    val supported: Boolean = true,
    /** This bridge can deliver the way chosen (`notify.get` lists `fcm` or `unifiedpush`). */
    val bridgeCanPush: Boolean = false,
    /** How this bridge wakes this phone: [PushMethod.FCM] or [PushMethod.UNIFIED]. */
    val method: String = PushMethod.FCM,
    /** Firebase is built into this app, so it can be chosen. */
    val firebaseBuilt: Boolean = true,
    /** The bridge lists a `unifiedpush` delivery in `notify.get`. Stable bridges leave it off unless asked, so the choice is drawn only where it is true (see [showMethodChoice]). */
    val bridgeOffersUnified: Boolean = false,
    /** The UnifiedPush distributors installed on this phone (ntfy, Sunup, ...), and the one in use. */
    val distributors: List<Distributor> = emptyList(),
    val distributor: String? = null,
    val subscription: Subscription? = null,
    val busy: Boolean = false,
    /** The agent messages the bridge keeps (`notices.history`), newest first. Empty until [NotifyController.loadMessages] answers. */
    val messages: List<Notice> = emptyList(),
    val messagesLoaded: Boolean = false,
    /** This bridge can group routine updates: it has said so for this phone's subscription. */
    val canGroup: Boolean = false,
    val group: Boolean = true,
    /** The last thing that went wrong, or a short confirmation, in words for a person. */
    val message: String? = null,
)

/**
 * Whether the Firebase / UnifiedPush choice is drawn: Firebase is built in, and the bridge has said it offers UnifiedPush
 * (not while loading or offline), or UnifiedPush is already this bridge's way, so it can always be switched back to Firebase.
 */
fun showMethodChoice(ui: NotifyUi): Boolean = ui.firebaseBuilt && (ui.method == PushMethod.UNIFIED || (!ui.loading && ui.bridgeOffersUnified))

/**
 * Notifications on one bridge: turn them on (`notify.get`, then `notify.subscribe` with the Firebase
 * token), the four kinds and Quiet (`notify.prefs`), a test (`notify.test`). The bridge decides what
 * is a notice and what a switch lets through; this only asks and shows what it says.
 */
class NotifyController(
    private val bridgeId: String, private val link: Link, private val tokens: Tokens, private val store: PushStore, private val label: String,
    private val defaults: () -> NoticePrefs = { NoticePrefs() },
    /** UnifiedPush, the Firebase-free way; null where the app doesn't offer it (tests of the Firebase path). */
    private val unified: UnifiedPushTokens? = null,
) {
    private val state = MutableStateFlow(NotifyUi(supported = source().supported, firebaseBuilt = tokens.supported, method = method()))
    val ui: StateFlow<NotifyUi> = state

    /**
     * The way this bridge wakes this phone: what was used or chosen, else Firebase where it is built in, else UnifiedPush.
     * A remembered Firebase doesn't count in a build without it (the app was updated to one) while UnifiedPush can be used.
     */
    fun method(): String = store.method(bridgeId)?.takeIf { (it == PushMethod.FCM && (tokens.supported || unified == null)) || (it == PushMethod.UNIFIED && unified != null) }
        ?: if (!tokens.supported && unified != null) PushMethod.UNIFIED else PushMethod.FCM

    private fun source(): Tokens = if (method() == PushMethod.UNIFIED && unified != null) unified else tokens

    /** Reads whether this bridge can push and whether this phone is subscribed. */
    suspend fun refresh() {
        val src = source()
        val shown = distributorsNow()
        if (!src.supported) return update { copy(loading = false, supported = false, method = method(), firebaseBuilt = tokens.supported, distributors = shown.first, distributor = shown.second) }
        try {
            val known = src.known()
            val fields = JSONObject().put("delivery", src.delivery).also { if (known != null) it.put("target", src.target(known)) }
            val info = link.call("notify.get", fields).notify
            val sub = info?.subscription?.takeIf { it.delivery == src.delivery }
            // A phone that was told it was subscribed but whose bridge forgot it (or the reverse) follows the bridge.
            store.setEnabled(bridgeId, sub != null)
            store.setSubId(bridgeId, sub?.id)
            val can = canPush(src, info)
            sub?.let { confirmGroup(it) }
            syncGroup()
            update { copy(loading = false, supported = true, method = method(), firebaseBuilt = tokens.supported, bridgeCanPush = can, bridgeOffersUnified = info?.unifiedPush == true, subscription = sub, distributors = shown.first, distributor = shown.second, message = null) }
        } catch (e: BridgeError) {
            update { copy(loading = false, message = e.message, method = method(), firebaseBuilt = tokens.supported, distributors = shown.first, distributor = shown.second) }
        }
    }

    private fun distributorsNow(): Pair<List<Distributor>, String?> = unified?.let { it.distributors() to it.chosen() } ?: (emptyList<Distributor>() to null)

    suspend fun turnOn() = if (Shots.refuse()) Unit else guarded { subscribe(state.value.subscription?.prefs ?: defaults()) }

    private suspend fun subscribe(prefs: NoticePrefs) {
        val src = source()
        unified?.takeIf { src === it }?.ensureDistributor()
        val address = src.token() ?: throw BridgeError(src.missing)
        val reply = link.call("notify.subscribe", JSONObject().put("delivery", src.delivery).put("target", src.target(address)).put("label", label).put("prefs", prefs.copy(group = store.group(bridgeId)).toJson()))
        val sub = reply.notify?.subscription ?: throw BridgeError("The bridge didn't confirm the subscription.")
        // Remembered even where there was no choice to make (a build without Firebase): the distributor's events are judged by it.
        store.setMethod(bridgeId, src.delivery)
        store.setEnabled(bridgeId, true)
        store.setSubId(bridgeId, sub.id)
        confirmGroup(sub)
        update { copy(subscription = sub, message = null) }
    }

    suspend fun turnOff() = if (Shots.refuse()) Unit else guarded { unsubscribe() }

    private suspend fun unsubscribe() {
        val sub = state.value.subscription ?: return
        link.call("notify.unsubscribe", JSONObject().put("sub", sub.id))
        store.setEnabled(bridgeId, false)
        store.setSubId(bridgeId, null)
        source().release()
        update { copy(subscription = null, message = null) }
    }

    /**
     * Changes how this bridge wakes the phone. A subscription made the old way is withdrawn and, with its switches kept,
     * made the new way, so the bridge never pushes twice and never to an address that is no longer listened to.
     * Everything the new way needs (the bridge offers it, a distributor, an address) is had first: a switch that can't
     * be made leaves the old subscription and the old choice as they were.
     */
    suspend fun chooseMethod(method: String) = if (Shots.refuse()) Unit else guarded {
        if (method == method() || (method == PushMethod.UNIFIED && unified == null) || (method == PushMethod.FCM && !tokens.supported)) return@guarded
        val had = state.value.subscription
        if (had != null) {
            prepare(if (method == PushMethod.UNIFIED && unified != null) unified else tokens)
            unsubscribe()
        }
        store.setMethod(bridgeId, method)
        update { copy(method = method, subscription = null, bridgeCanPush = false, supported = true, message = null) }
        refresh()
        if (had != null) subscribe(had.prefs)
    }

    /** Checks that [src] can deliver for this bridge and gets its address, or says why not. Changes nothing the current subscription uses. */
    private suspend fun prepare(src: Tokens) {
        val info = link.call("notify.get", JSONObject().put("delivery", src.delivery)).notify
        if (!canPush(src, info)) throw BridgeError(bridgeCannotPush(src.delivery))
        unified?.takeIf { src === it }?.ensureDistributor()
        src.token() ?: throw BridgeError(src.missing)
    }

    private fun canPush(src: Tokens, info: NotifyInfo?): Boolean = if (src.delivery == PushMethod.UNIFIED) info?.unifiedPush == true else info?.fcmProject != null

    /** Which installed UnifiedPush distributor delivers. A change gives a new endpoint, which the service then hands to the bridge. */
    fun chooseDistributor(pkg: String) {
        if (Shots.refuse()) return
        val u = unified ?: return
        u.choose(pkg)
        if (state.value.subscription != null && method() == PushMethod.UNIFIED) u.reregister()
        val shown = distributorsNow()
        update { copy(distributors = shown.first, distributor = shown.second) }
    }

    suspend fun setKind(kind: String, on: Boolean) = setPrefs { it.with(kind, on) }

    suspend fun setQuiet(quiet: Boolean) = setPrefs { it.copy(quiet = quiet) }

    /** A grove of this bridge muted or heard again. */
    suspend fun setGrove(grove: String, on: Boolean) = setPrefs { it.withGrove(grove, on) }

    /** Quiet hours on (in the phone's own time zone) or off (null). */
    suspend fun setQuietHours(hours: QuietHours?) = setPrefs { it.copy(quietHours = hours) }

    private suspend fun setPrefs(change: (NoticePrefs) -> NoticePrefs) = guarded {
        val sub = state.value.subscription ?: return@guarded
        // The grouping sent is the person's choice, not what this page last read: [syncGroup] may have changed it since.
        val prefs = change(sub.prefs).let { if (it.group != null) it.copy(group = store.group(bridgeId)) else it }
        val reply = link.call("notify.prefs", JSONObject().put("sub", sub.id).put("prefs", prefs.toJson()))
        reply.notify?.subscription?.let { confirmGroup(it) }
        update { copy(subscription = reply.notify?.subscription ?: sub.copy(prefs = prefs), message = null) }
    }

    /** Group routine updates on this bridge, or send each as it happens. */
    suspend fun setGroup(on: Boolean) {
        if (Shots.refuse()) return
        store.setGroup(bridgeId, on)
        update { copy(group = on) }
        setPrefs { it.copy(group = on) }
    }

    /**
     * Tells the bridge the grouping this phone wants, where it hasn't confirmed it: a subscription made before there was
     * grouping gets it on once connected. A bridge that can't group ignores it, and never confirms.
     */
    suspend fun syncGroup() {
        if (Shots.on) return
        val sub = store.subId(bridgeId) ?: return
        val want = store.group(bridgeId)
        if (store.groupConfirmed(bridgeId) == "$sub:$want") return
        try {
            link.call("notify.prefs", JSONObject().put("sub", sub).put("prefs", JSONObject().put("group", want))).notify?.subscription?.let { confirmGroup(it) }
        } catch (_: BridgeError) {
            // The next connection asks again.
        }
    }

    private fun confirmGroup(sub: Subscription) {
        sub.prefs.group?.let { store.setGroupConfirmed(bridgeId, "${sub.id}:$it") }
        update { copy(canGroup = store.groupConfirmed(bridgeId) != null, group = store.group(bridgeId)) }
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
         * The address this phone is reached at changed (Firebase gave a new token, or the distributor a new endpoint): replace what
         * the bridge holds. The old subscription goes first (it can no longer be reached), then the new address subscribes with
         * the switches it had.
         */
        suspend fun resubscribe(bridgeId: String, link: Link, tokens: Tokens, address: String, oldAddress: String?, label: String, store: PushStore) {
            val old = store.subId(bridgeId)
            var prefs = NoticePrefs()
            if (old != null) {
                // Keep the person's switches across the new address: the bridge still has them under the old subscription, found by the old address.
                if (oldAddress != null) try { prefs = link.call("notify.get", JSONObject().put("delivery", tokens.delivery).put("target", tokens.target(oldAddress))).notify?.subscription?.prefs ?: prefs } catch (_: BridgeError) {}
                try { link.call("notify.unsubscribe", JSONObject().put("sub", old)) } catch (_: BridgeError) {}
            }
            val sub = link.call("notify.subscribe", JSONObject().put("delivery", tokens.delivery).put("target", tokens.target(address)).put("label", label).put("prefs", prefs.copy(group = store.group(bridgeId)).toJson())).notify?.subscription
            store.setSubId(bridgeId, sub?.id)
        }
    }
}
