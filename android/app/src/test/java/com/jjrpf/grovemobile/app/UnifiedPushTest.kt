package com.jjrpf.grovemobile.app

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// UnifiedPush as the Firebase-free way to wake the app (GH-72): choosing it, the distributor, the endpoint, and what a change of either does.

private class UpBridge(var unified: Boolean = true, var fcm: String? = "demo-project") : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var sub: Subscription? = null
    var target: String? = null

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        return when (type) {
            "notify.get" -> {
                val d = fields.optString("delivery")
                val mine = sub?.takeIf { it.delivery == d }
                Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, fcm, mine, unified))
            }
            "notify.subscribe" -> {
                target = fields.getJSONObject("target").let { it.optString("endpoint").ifEmpty { it.optString("token") } }
                sub = Subscription("s${sent.size}", fields.getString("delivery"), fields.getString("label"), NoticePrefs.from(fields.optJSONObject("prefs")))
                Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub, unified))
            }
            "notify.prefs" -> {
                sub = sub!!.copy(prefs = NoticePrefs.from(fields.getJSONObject("prefs")))
                Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub, unified))
            }
            "notify.unsubscribe" -> { sub = null; Msg.Ok(1, false) }
            else -> Msg.Ok(1, false)
        }
    }
}

private class FakeDistributors(var installed: List<Distributor>, var saved: String? = null, val hub: EndpointHub? = null, var endpoint: String? = "https://push.example/up/abc") : UnifiedPushPort {
    val registered = ArrayList<String>()
    val unregistered = ArrayList<String>()
    override fun distributors() = installed
    override fun saved() = saved
    override fun save(pkg: String) { saved = pkg }
    // The distributor answers a moment after it is asked, as the real one does.
    override fun register(instance: String) { registered += instance; endpoint?.let { hub?.arrived(instance, it) } }
    override fun unregister(instance: String) { unregistered += instance }
}

private class Mem : PushStore {
    val on = HashSet<String>()
    val subs = HashMap<String, String>()
    val methods = HashMap<String, String>()
    val endpoints = HashMap<String, String>()
    override fun enabled(): Set<String> = on
    override fun setEnabled(bridge: String, on: Boolean) { if (on) this.on += bridge else this.on -= bridge }
    override fun lastSeen(bridge: String) = 0L
    override fun setLastSeen(bridge: String, at: Long) {}
    override fun subId(bridge: String) = subs[bridge]
    override fun setSubId(bridge: String, id: String?) { if (id == null) subs.remove(bridge) else subs[bridge] = id }
    override fun method(bridge: String) = methods[bridge]
    override fun setMethod(bridge: String, method: String) { methods[bridge] = method }
    override fun endpoint(bridge: String) = endpoints[bridge]
    override fun setEndpoint(bridge: String, endpoint: String?) { if (endpoint == null) endpoints.remove(bridge) else endpoints[bridge] = endpoint }
}

private class FcmTokens(override val supported: Boolean = true) : Tokens { override suspend fun token(): String? = "token-aaaaaaaaaaaaaaaaaaaa" }

private val NTFY = Distributor("io.heckel.ntfy", "ntfy")
private val SUNUP = Distributor("org.example.sunup", "Sunup")

class UnifiedPushTest {
    @Test fun `in screenshot mode the distributor is left alone`() {
        val (c, _, mem) = setup(installed = listOf(NTFY, SUNUP))
        Shots.start()
        try {
            c.chooseDistributor(SUNUP.pkg)
            assertEquals(null, mem.second.saved)
        } finally {
            Shots.end()
        }
        c.chooseDistributor(SUNUP.pkg)
        assertEquals(SUNUP.pkg, mem.second.saved)
    }

    @Test fun `in screenshot mode the way notifications arrive is left alone`() = runBlocking {
        val (c, bridge, _) = setup()
        c.refresh()
        c.turnOn()
        val asked = bridge.sent.size
        assertEquals(PushMethod.FCM, c.method())
        Shots.start()
        try {
            c.chooseMethod(PushMethod.UNIFIED)
            assertEquals(asked, bridge.sent.size)
            assertEquals(PushMethod.FCM, c.method())
        } finally {
            Shots.end()
        }
        c.chooseMethod(PushMethod.UNIFIED)
        assertEquals(PushMethod.UNIFIED, c.method())
    }

    private fun setup(installed: List<Distributor> = listOf(NTFY), firebase: Boolean = true, bridge: UpBridge = UpBridge(), endpoint: String? = "https://push.example/up/abc"): Triple<NotifyController, UpBridge, Pair<Mem, FakeDistributors>> {
        val store = Mem()
        val hub = EndpointHub()
        val port = FakeDistributors(installed, hub = hub, endpoint = endpoint)
        val tokens = UnifiedPushTokens(port, store, "b1", hub, waitMs = 200)
        return Triple(NotifyController("b1", bridge, FcmTokens(firebase), store, "Android · Test", unified = tokens), bridge, store to port)
    }

    @Test fun `firebase stays the default where it is built in, and unifiedpush is the way where it is not`() {
        assertEquals(PushMethod.FCM, setup().first.method())
        val (c, _, _) = setup(firebase = false)
        assertEquals(PushMethod.UNIFIED, c.method())
        assertTrue(c.ui.value.supported) // nothing has to be compiled in for it
        assertFalse(c.ui.value.firebaseBuilt)
    }

    @Test fun `a phone that used firebase and moved to a build without it falls back to unifiedpush and can turn on`() = runBlocking {
        val (c, bridge, mem) = setup(firebase = false)
        mem.first.setMethod("b1", PushMethod.FCM)
        assertEquals(PushMethod.UNIFIED, c.method())
        c.refresh()
        assertTrue(c.ui.value.supported)
        c.turnOn()
        assertEquals("unifiedpush", bridge.sub!!.delivery)
        assertEquals(PushMethod.UNIFIED, mem.first.method("b1"))
    }

    @Test fun `turning on registers with the one installed distributor and subscribes with the endpoint`() = runBlocking {
        val (c, bridge, mem) = setup(firebase = false)
        val (store, port) = mem
        c.refresh()
        assertTrue(c.ui.value.bridgeCanPush)
        c.turnOn()
        val (type, f) = bridge.sent.last()
        assertEquals("notify.subscribe", type)
        assertEquals("unifiedpush", f.getString("delivery"))
        assertEquals("https://push.example/up/abc", f.getJSONObject("target").getString("endpoint"))
        assertFalse(f.getJSONObject("target").has("token"))
        assertEquals(NTFY.pkg, port.saved)
        assertEquals(listOf("b1"), port.registered) // one registration per bridge: the instance is the bridge's id
        assertTrue("b1" in store.enabled())
        assertEquals("unifiedpush", c.ui.value.subscription!!.delivery)
        assertEquals("unifiedpush", store.method("b1")) // remembered though nothing was chosen: a later endpoint is judged by it
    }

    @Test fun `a bridge that doesn't list unifiedpush is said to be unable, and Firebase's listing doesn't count`() = runBlocking {
        val (c, _, _) = setup(firebase = false, bridge = UpBridge(unified = false, fcm = "demo-project"))
        c.refresh()
        assertFalse(c.ui.value.bridgeCanPush)
        assertTrue(bridgeCannotPush(PushMethod.UNIFIED).contains("UnifiedPush"))
        assertEquals("This bridge doesn't offer UnifiedPush yet", notifyStatus(c.ui.value, true))
    }

    @Test fun `the choice is not offered on a bridge without unifiedpush, and a Firebase subscription is untouched`() = runBlocking {
        val (c, bridge, _) = setup(bridge = UpBridge(unified = false))
        assertFalse(showMethodChoice(c.ui.value)) // still loading
        c.refresh()
        assertFalse(showMethodChoice(c.ui.value))
        c.turnOn()
        assertFalse(showMethodChoice(c.ui.value))
        assertEquals("fcm", bridge.sub!!.delivery)
        assertEquals(PushMethod.FCM, c.method())
    }

    @Test fun `the choice is offered when the bridge lists unifiedpush, and a Firebase subscription is untouched`() = runBlocking {
        val (c, bridge, _) = setup()
        assertFalse(showMethodChoice(c.ui.value)) // not while loading
        c.refresh()
        assertTrue(showMethodChoice(c.ui.value))
        c.turnOn()
        assertTrue(showMethodChoice(c.ui.value))
        assertEquals("fcm", bridge.sub!!.delivery)
        assertEquals(PushMethod.FCM, c.method())
    }

    @Test fun `the choice is still offered when unifiedpush is already the method, so it can be switched back`() = runBlocking {
        val (c, bridge, mem) = setup(bridge = UpBridge(unified = false))
        mem.first.setMethod("b1", PushMethod.UNIFIED)
        c.refresh()
        assertTrue(showMethodChoice(c.ui.value))
        assertNull(bridge.sub)
        c.chooseMethod(PushMethod.FCM)
        assertEquals(PushMethod.FCM, c.method())
        assertFalse(showMethodChoice(c.ui.value))
    }

    @Test fun `a build without firebase draws no choice, and says plainly what a stable bridge lacks`() = runBlocking {
        val (c, _, _) = setup(firebase = false, bridge = UpBridge(unified = false))
        c.refresh()
        assertFalse(showMethodChoice(c.ui.value))
        assertTrue(bridgeCannotPush(PushMethod.UNIFIED).contains("GM_UNIFIEDPUSH=on"))
    }

    @Test fun `no distributor installed says so and subscribes nothing`() = runBlocking {
        val (c, bridge, mem) = setup(installed = emptyList(), firebase = false)
        c.refresh()
        c.turnOn()
        assertEquals(NO_DISTRIBUTOR, c.ui.value.message)
        assertNull(c.ui.value.subscription)
        assertTrue(bridge.sent.none { it.first == "notify.subscribe" })
        assertTrue(mem.second.registered.isEmpty())
        assertTrue(c.ui.value.distributors.isEmpty())
    }

    @Test fun `several distributors and none chosen asks which, and the choice is used`() = runBlocking {
        val (c, bridge, mem) = setup(installed = listOf(NTFY, SUNUP), firebase = false)
        c.refresh()
        assertNull(c.ui.value.distributor)
        c.turnOn()
        assertEquals(PICK_DISTRIBUTOR, c.ui.value.message)
        assertTrue(bridge.sent.none { it.first == "notify.subscribe" })
        c.chooseDistributor(SUNUP.pkg)
        assertEquals(SUNUP.pkg, c.ui.value.distributor)
        c.turnOn()
        assertEquals(SUNUP.pkg, mem.second.saved)
        assertEquals("s", c.ui.value.subscription!!.id.take(1))
    }

    @Test fun `a saved distributor that was uninstalled is not used`() {
        val port = FakeDistributors(listOf(NTFY, SUNUP), saved = "gone.app")
        val t = UnifiedPushTokens(port, Mem(), "b1", EndpointHub())
        assertNull(t.chosen())
    }

    @Test fun `a distributor that never answers gives no endpoint, in words`() = runBlocking {
        val (c, bridge, _) = setup(firebase = false, endpoint = null)
        c.turnOn()
        assertTrue(c.ui.value.message!!.contains("didn't give an endpoint"))
        assertTrue(bridge.sent.none { it.first == "notify.subscribe" })
    }

    @Test fun `a registration the distributor refuses says why`() = runBlocking {
        val store = Mem()
        val hub = EndpointHub()
        val port = object : UnifiedPushPort by FakeDistributors(listOf(NTFY)) {
            override fun register(instance: String) { hub.failed(instance, registrationFailure("ACTION_REQUIRED")) }
        }
        val t = UnifiedPushTokens(port, store, "b1", hub, waitMs = 200)
        try { t.token(); fail("should have been refused") } catch (e: BridgeError) { assertTrue(e.message!!.contains("finish something")) }
        assertTrue(registrationFailure("NETWORK").contains("couldn't reach"))
        assertTrue(registrationFailure("something new").isNotEmpty())
    }

    @Test fun `an endpoint that arrives late still completes the wait`() = runBlocking {
        val hub = EndpointHub()
        val t = UnifiedPushTokens(FakeDistributors(listOf(NTFY)), Mem(), "b1", hub, waitMs = 5_000)
        val got = async { t.token() }
        yield()
        hub.arrived("b1", "https://push.example/up/late")
        assertEquals("https://push.example/up/late", got.await())
    }

    @Test fun `a known endpoint is reused and reading the page registers nothing`() = runBlocking {
        val store = Mem().also { it.endpoints["b1"] = "https://push.example/up/known" }
        val port = FakeDistributors(listOf(NTFY))
        val t = UnifiedPushTokens(port, store, "b1", EndpointHub())
        assertEquals("https://push.example/up/known", t.known())
        assertEquals("https://push.example/up/known", t.token())
        assertTrue(port.registered.isEmpty())
        val fresh = UnifiedPushTokens(port, Mem(), "b2", EndpointHub())
        assertNull(fresh.known())
        assertTrue(port.registered.isEmpty()) // known() only looks
    }

    @Test fun `turning off unsubscribes, unregisters and forgets the endpoint`() = runBlocking {
        val (c, bridge, mem) = setup(firebase = false)
        c.turnOn()
        mem.first.endpoints["b1"] = "https://push.example/up/abc"
        c.turnOff()
        assertEquals("notify.unsubscribe", bridge.sent.last().first)
        assertEquals(listOf("b1"), mem.second.unregistered)
        assertNull(mem.first.endpoint("b1"))
        assertFalse("b1" in mem.first.enabled())
    }

    @Test fun `switching from firebase to unifiedpush moves the subscription and keeps its switches`() = runBlocking {
        val (c, bridge, mem) = setup()
        val (store, _) = mem
        c.refresh()
        c.turnOn()
        c.setKind("finished", false)
        assertEquals("fcm", bridge.sub!!.delivery)
        c.chooseMethod(PushMethod.UNIFIED)
        assertEquals(PushMethod.UNIFIED, store.method("b1"))
        assertEquals("unifiedpush", bridge.sub!!.delivery)
        assertEquals("https://push.example/up/abc", bridge.target)
        assertEquals(false, c.ui.value.subscription!!.prefs.kinds["finished"])
        assertEquals(PushMethod.UNIFIED, c.ui.value.method)
        // and back
        c.chooseMethod(PushMethod.FCM)
        assertEquals("fcm", bridge.sub!!.delivery)
        assertEquals(false, c.ui.value.subscription!!.prefs.kinds["finished"])
    }

    /** Subscribed by Firebase, then asked to switch to UnifiedPush where that can't work: nothing may be lost. */
    private fun refusedSwitch(says: String, installed: List<Distributor> = listOf(NTFY), bridge: UpBridge = UpBridge(), endpoint: String? = "https://push.example/up/abc") = runBlocking {
        val (c, _, mem) = setup(installed = installed, bridge = bridge, endpoint = endpoint)
        val store = mem.first
        c.refresh()
        c.turnOn()
        c.setKind("finished", false)
        val before = bridge.sub!!
        c.chooseMethod(PushMethod.UNIFIED)
        assertEquals(says, c.ui.value.message)
        assertEquals(before, bridge.sub) // the bridge still pushes by Firebase
        assertTrue(bridge.sent.none { it.first == "notify.unsubscribe" })
        assertEquals(before, c.ui.value.subscription)
        assertEquals(PushMethod.FCM, c.method())
        assertEquals(PushMethod.FCM, c.ui.value.method)
        assertEquals(PushMethod.FCM, store.method("b1"))
        assertEquals(before.id, store.subId("b1"))
        assertTrue("b1" in store.enabled())
        assertFalse(c.ui.value.busy)
    }

    @Test fun `a switch with no distributor installed keeps firebase`() = refusedSwitch(NO_DISTRIBUTOR, installed = emptyList())

    @Test fun `a switch with several distributors and none chosen keeps firebase`() = refusedSwitch(PICK_DISTRIBUTOR, installed = listOf(NTFY, SUNUP))

    @Test fun `a switch on a bridge without unifiedpush keeps firebase`() = refusedSwitch(bridgeCannotPush(PushMethod.UNIFIED), bridge = UpBridge(unified = false))

    @Test fun `a switch whose distributor gives no endpoint keeps firebase`() =
        refusedSwitch(UnifiedPushTokens(FakeDistributors(listOf(NTFY)), Mem(), "b1", EndpointHub()).missing, endpoint = null)

    @Test fun `switching back to firebase on a bridge without it keeps unifiedpush`() = runBlocking {
        val (c, bridge, mem) = setup(bridge = UpBridge(fcm = null))
        mem.first.setMethod("b1", PushMethod.UNIFIED)
        c.refresh()
        c.turnOn()
        val before = bridge.sub!!
        c.chooseMethod(PushMethod.FCM)
        assertEquals(bridgeCannotPush(PushMethod.FCM), c.ui.value.message)
        assertEquals(before, bridge.sub)
        assertEquals(PushMethod.UNIFIED, c.method())
        assertTrue(mem.second.unregistered.isEmpty())
    }

    @Test fun `switching while off only remembers the choice`() = runBlocking {
        val (c, bridge, mem) = setup()
        c.refresh()
        c.chooseMethod(PushMethod.UNIFIED)
        assertEquals(PushMethod.UNIFIED, mem.first.method("b1"))
        assertTrue(bridge.sent.none { it.first == "notify.subscribe" })
        assertNull(c.ui.value.subscription)
    }

    @Test fun `firebase can't be chosen in a build without it`() = runBlocking {
        val (c, _, mem) = setup(firebase = false)
        c.chooseMethod(PushMethod.FCM)
        assertEquals(PushMethod.UNIFIED, c.method())
        assertNull(mem.first.method("b1"))
    }

    @Test fun `a new endpoint replaces the old subscription and keeps the switches`() = runBlocking {
        val (c, bridge, mem) = setup(firebase = false)
        c.turnOn()
        c.setKind("pr", false)
        val old = bridge.sub!!.id
        val t = UnifiedPushTokens(FakeDistributors(listOf(NTFY)), mem.first, "b1", EndpointHub())
        mem.first.setSubId("b1", old)
        NotifyController.resubscribe("b1", bridge, t, "https://push.example/up/new", "https://push.example/up/abc", "Android · Test", mem.first)
        assertEquals("https://push.example/up/new", bridge.target)
        assertEquals("unifiedpush", bridge.sub!!.delivery)
        assertEquals(false, bridge.sub!!.prefs.kinds["pr"])
        assertEquals(bridge.sub!!.id, mem.first.subId("b1"))
        val asked = bridge.sent.first { it.first == "notify.get" && it.second.has("target") && it.second.getJSONObject("target").optString("endpoint") == "https://push.example/up/abc" }
        assertEquals("unifiedpush", asked.second.getString("delivery")) // the old subscription is found by its own endpoint
    }

    @Test fun `another distributor chosen while subscribed keeps the old endpoint until the new one replaces it at the bridge`() = runBlocking {
        val (c, bridge, mem) = setup(installed = listOf(NTFY, SUNUP), firebase = false)
        val (store, port) = mem
        port.saved = NTFY.pkg
        c.turnOn()
        store.setEndpoint("b1", "https://push.example/up/abc") // what the service keeps when the endpoint arrives
        c.setKind("pr", false)
        c.chooseDistributor(SUNUP.pkg)
        assertEquals(SUNUP.pkg, port.saved)
        assertEquals(listOf("b1", "b1"), port.registered)
        assertEquals("https://push.example/up/abc", store.endpoint("b1"))
        val new = "https://sunup.example/up/new"
        val old = endpointArrived(store, EndpointHub(), "b1", new)
        assertEquals("https://push.example/up/abc", old) // so the bridge is told
        assertEquals(new, store.endpoint("b1"))
        NotifyController.resubscribe("b1", bridge, UnifiedPushTokens(port, store, "b1", EndpointHub()), new, old, "Android · Test", store)
        assertEquals(new, bridge.target)
        assertEquals(false, bridge.sub!!.prefs.kinds["pr"])
    }

    @Test fun `an endpoint is told to the bridge only when it replaces one the bridge holds`() {
        val url = "https://push.example/up/abc"
        fun store(method: String?, on: Boolean, endpoint: String?) = Mem().also { m ->
            method?.let { m.methods["b1"] = it }
            if (on) m.on += "b1"
            endpoint?.let { m.endpoints["b1"] = it }
        }
        assertEquals(url, endpointArrived(store(PushMethod.UNIFIED, true, url), EndpointHub(), "b1", "$url-2"))
        assertNull(endpointArrived(store(PushMethod.UNIFIED, true, url), EndpointHub(), "b1", url)) // the same one again
        assertNull(endpointArrived(store(PushMethod.UNIFIED, true, null), EndpointHub(), "b1", url)) // the first: turning on subscribes it
        assertNull(endpointArrived(store(PushMethod.UNIFIED, false, url), EndpointHub(), "b1", "$url-2")) // turned off
        assertNull(endpointArrived(store(PushMethod.FCM, true, url), EndpointHub(), "b1", "$url-2")) // woken by Firebase
    }

    @Test fun `a removed distributor ends the subscription in a build without firebase too, and never a firebase one`() = runBlocking {
        val (c, bridge, mem) = setup(firebase = false)
        c.turnOn()
        assertEquals(bridge.sub!!.id, endpointGone(mem.first, "b1"))
        assertFalse("b1" in mem.first.enabled())
        assertNull(mem.first.subId("b1"))
        assertNull(mem.first.endpoint("b1"))
        assertNull(endpointGone(mem.first, "b1")) // told once
        val fcm = Mem().also { it.methods["b1"] = PushMethod.FCM; it.on += "b1"; it.subs["b1"] = "s1" }
        assertNull(endpointGone(fcm, "b1"))
        assertEquals("s1", fcm.subId("b1"))
    }

    @Test fun `a wake-up is only a wake-up whatever the body`() {
        val p = PushData.parseBody("""{"count":3,"tag":"waiting","open":"/?pane=w1:p1","kind":"waiting","priority":"high"}""".toByteArray())
        assertEquals(3, p.count)
        assertEquals("waiting", p.tag)
        assertEquals("w1:p1", p.pane)
        assertEquals(PushData(1, "", null), PushData.parseBody("not json".toByteArray()))
        assertEquals(PushData(1, "", null), PushData.parseBody(ByteArray(0)))
    }

    @Test fun `notify get lists unifiedpush only when the bridge does`() {
        val with = parseNotifyInfo(JSONObject("""{"kinds":["waiting"],"deliveries":{"unifiedpush":{}}}"""))!!
        assertTrue(with.unifiedPush)
        assertNull(with.fcmProject)
        val without = parseNotifyInfo(JSONObject("""{"kinds":["waiting"],"deliveries":{"fcm":{"project":"p"}}}"""))!!
        assertFalse(without.unifiedPush)
        assertEquals("p", without.fcmProject)
    }
}
