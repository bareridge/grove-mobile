package com.jjrpf.grovemobile.app

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.concurrent.ConcurrentHashMap

// UnifiedPush: the Firebase-free way to wake the app (GH-72). A distributor app on the phone (ntfy, Sunup, ...) holds
// the one connection; this app registers with it, gets an endpoint (a URL), and gives that to the bridge, which POSTs a
// wake-up to it. As with Firebase the push carries no words: a woken app asks the bridge what it missed. Everything
// that decides is plain Kotlin and tested on the JVM; the classes at the end are the part that needs Android.

/** An installed UnifiedPush distributor: its package, and the name the phone shows for it. */
data class Distributor(val pkg: String, val label: String)

/** What this needs of the UnifiedPush connector library, so the rest is tested without it. */
interface UnifiedPushPort {
    fun distributors(): List<Distributor>
    /** The distributor in use, if it is still installed. */
    fun saved(): String?
    fun save(pkg: String)
    /** Asks the saved distributor for an endpoint; the answer comes later, to [GroveUnifiedPushService]. [instance] is one per bridge. */
    fun register(instance: String)
    fun unregister(instance: String)
}

const val NO_DISTRIBUTOR = "No UnifiedPush distributor is installed on this phone. Install one (for example ntfy or Sunup), set it up, and come back here."
const val PICK_DISTRIBUTOR = "Choose which UnifiedPush distributor delivers to this phone."

/** What a failed registration means to a person. [reason] is the connector's `FailedReason` name. */
fun registrationFailure(reason: String): String = when (reason) {
    "NETWORK" -> "The UnifiedPush distributor couldn't reach its server. Check that it is online, then try again."
    "ACTION_REQUIRED" -> "The UnifiedPush distributor needs you to finish something first. Open it, then try again."
    "VAPID_REQUIRED" -> "The UnifiedPush distributor needs a key this app doesn't send. Try another distributor."
    else -> "The UnifiedPush distributor couldn't register this phone. Open it to see why, then try again."
}

/** Registrations in flight, by instance: what asked for an endpoint waits here for the service to receive it. */
class EndpointHub {
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<String>>()

    fun expect(instance: String): CompletableDeferred<String> = CompletableDeferred<String>().also { waiting[instance] = it }
    fun forget(instance: String) { waiting.remove(instance) }
    fun arrived(instance: String, endpoint: String) { waiting.remove(instance)?.complete(endpoint) }
    fun failed(instance: String, why: String) { waiting.remove(instance)?.completeExceptionally(BridgeError(why)) }

    companion object { val shared = EndpointHub() }
}

/**
 * One bridge's UnifiedPush address: the endpoint the distributor made for it. Each bridge has its own registration
 * (instance = the bridge's id), so each can be turned on and off on its own, and a changed endpoint is told to just that bridge.
 */
class UnifiedPushTokens(
    private val port: UnifiedPushPort,
    private val store: PushStore,
    private val instance: String,
    private val hub: EndpointHub = EndpointHub.shared,
    private val waitMs: Long = 15_000,
) : Tokens {
    override val supported = true
    override val delivery = PushMethod.UNIFIED
    override val targetKey = "endpoint"
    override val missing = "The UnifiedPush distributor didn't give an endpoint in time. Is it running and online?"

    override suspend fun known(): String? = store.endpoint(instance)

    override suspend fun token(): String? {
        known()?.let { return it }
        val answer = hub.expect(instance)
        port.register(instance)
        return try {
            withTimeoutOrNull(waitMs) { answer.await() }
        } finally {
            hub.forget(instance)
        }
    }

    override suspend fun release() {
        port.unregister(instance)
        store.setEndpoint(instance, null)
    }

    fun distributors(): List<Distributor> = port.distributors()

    /** The distributor in use, or null while there is none to use (none installed, or several and none chosen). */
    fun chosen(): String? {
        val all = port.distributors()
        return port.saved()?.takeIf { s -> all.any { it.pkg == s } } ?: all.singleOrNull()?.pkg
    }

    /** A distributor to register with, or the reason there isn't one. One installed is simply used. */
    fun ensureDistributor() {
        val all = port.distributors()
        if (all.isEmpty()) throw BridgeError(NO_DISTRIBUTOR)
        val use = chosen() ?: throw BridgeError(PICK_DISTRIBUTOR)
        if (port.saved() != use) port.save(use)
    }

    fun choose(pkg: String) {
        if (port.distributors().any { it.pkg == pkg }) port.save(pkg)
    }

    /**
     * After a new distributor was chosen: register again with it. Its endpoint reaches the service, which tells the bridge.
     * The old endpoint stays until then: it is how [endpointArrived] knows there is one to replace.
     */
    fun reregister() = port.register(instance)
}

/**
 * The distributor gave [endpoint] for [instance]'s registration: it is kept, and handed to whoever waits for it. Returns the
 * endpoint the bridge still holds when that has to be replaced (it is subscribed by UnifiedPush with a different one), else null.
 */
fun endpointArrived(store: PushStore, hub: EndpointHub, instance: String, endpoint: String): String? {
    val old = store.endpoint(instance)
    store.setEndpoint(instance, endpoint)
    hub.arrived(instance, endpoint)
    return old?.takeIf { it != endpoint && instance in store.enabled() && store.method(instance) == PushMethod.UNIFIED }
}

/**
 * The distributor was removed, or this app was unregistered from it: the endpoint is dead and forgotten. Returns the id of the
 * subscription to end at the bridge, or null when this bridge isn't subscribed by UnifiedPush.
 */
fun endpointGone(store: PushStore, instance: String): String? {
    store.setEndpoint(instance, null)
    if (store.method(instance) != PushMethod.UNIFIED) return null
    val sub = store.subId(instance) ?: return null
    store.setEnabled(instance, false)
    store.setSubId(instance, null)
    return sub
}

/** The real connector, for the phone. */
class AndroidUnifiedPush(private val context: Context) : UnifiedPushPort {
    override fun distributors(): List<Distributor> {
        val pm = context.packageManager
        return UnifiedPush.getDistributors(context).map { pkg ->
            val label = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: PackageManager.NameNotFoundException) { pkg }
            Distributor(pkg, label)
        }
    }

    override fun saved(): String? = UnifiedPush.getSavedDistributor(context)
    override fun save(pkg: String) = UnifiedPush.saveDistributor(context, pkg)
    override fun register(instance: String) = UnifiedPush.register(context, instance, "Grove")
    override fun unregister(instance: String) = UnifiedPush.unregister(context, instance)
}

/** Work that must outlive the callback it started in: a push is handed over for a moment, and the app may stop right after. */
private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * The distributor's events, with the app closed. A message is only a wake-up (as with Firebase): connect to the bridge it is
 * for and ask what was missed. The instance is the bridge's id, so only that bridge is asked.
 */
class GroveUnifiedPushService : PushService() {
    override fun onMessage(message: PushMessage, instance: String) {
        val received = System.currentTimeMillis()
        val push = PushData.parseBody(message.content)
        val app = applicationContext
        background.launch { handleWake(app, push, only = instance, received = received) }
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        val store = PrefsPushStore(this)
        // A different endpoint for a bridge already subscribed: it holds one nothing listens to any more, so replace it.
        val old = endpointArrived(store, EndpointHub.shared, instance, endpoint.url) ?: return
        val app = applicationContext
        background.launch {
            resubscribeBridges(app, listOf(instance), UnifiedPushTokens(AndroidUnifiedPush(app), store, instance), endpoint.url, old, store)
        }
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        EndpointHub.shared.failed(instance, registrationFailure(reason.name))
    }

    /** The distributor was removed, or this app was unregistered from it: that bridge's subscription can no longer be reached, so end it. */
    override fun onUnregistered(instance: String) {
        val app = applicationContext
        val sub = endpointGone(PrefsPushStore(app), instance) ?: return
        background.launch {
            val bridge = BridgeList.decode(app.getSharedPreferences("grove-native", 0).getString("bridges", null)).firstOrNull { it.id == instance } ?: return@launch
            val link = BridgeLink(bridge, Net.client)
            try {
                if (link.open()) link.call("notify.unsubscribe", JSONObject().put("sub", sub))
            } catch (_: BridgeError) {
            } finally {
                link.close()
            }
        }
    }
}
