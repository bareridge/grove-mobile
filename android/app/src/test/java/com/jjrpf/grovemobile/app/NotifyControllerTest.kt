package com.jjrpf.grovemobile.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var sub: Subscription? = null
    var fcm: String? = "demo-project"
    var failWith: String? = null

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        failWith?.let { throw BridgeError(it) }
        return when (type) {
            "notify.get" -> Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, fcm, sub))
            "notify.subscribe" -> {
                sub = Subscription("s1", "fcm", fields.getString("label"), NoticePrefs.from(fields.optJSONObject("prefs")))
                Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub))
            }
            "notify.prefs" -> {
                sub = sub!!.copy(prefs = NoticePrefs.from(fields.getJSONObject("prefs")))
                Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, null, sub))
            }
            "notify.unsubscribe" -> { sub = null; Msg.Ok(1, false) }
            else -> Msg.Ok(1, false)
        }
    }
}

private class FakeTokens(override val supported: Boolean = true, var token: String? = "token-aaaaaaaaaaaaaaaaaaaa") : Tokens {
    override suspend fun token() = token
}

private class MemStore : PushStore {
    val on = HashSet<String>()
    val seen = HashMap<String, Long>()
    val subs = HashMap<String, String>()
    override fun enabled(): Set<String> = on
    override fun setEnabled(bridge: String, on: Boolean) { if (on) this.on += bridge else this.on -= bridge }
    override fun lastSeen(bridge: String) = seen[bridge] ?: 0L
    override fun setLastSeen(bridge: String, at: Long) { seen[bridge] = at }
    override fun subId(bridge: String) = subs[bridge]
    override fun setSubId(bridge: String, id: String?) { if (id == null) subs.remove(bridge) else subs[bridge] = id }
}

class NotifyControllerTest {
    private fun controller(b: FakeBridge, t: Tokens = FakeTokens(), s: MemStore = MemStore()) = NotifyController("b1", b, t, s, "Android · Test")

    @Test fun `in screenshot mode the way notifications arrive is left alone`() = runBlocking {
        val bridge = FakeBridge()
        val store = MemStore()
        val c = controller(bridge, s = store)
        c.turnOn()
        val asked = bridge.sent.size
        val before = c.method()
        Shots.start()
        try {
            c.chooseMethod(PushMethod.UNIFIED)
            assertEquals(asked, bridge.sent.size)
            assertEquals(before, c.method())
        } finally {
            Shots.end()
        }
    }

    @Test fun `turning on asks the bridge what it can do, then subscribes with the firebase token`() = runBlocking {
        val bridge = FakeBridge()
        val store = MemStore()
        val c = controller(bridge, s = store)
        c.refresh()
        assertTrue(c.ui.value.bridgeCanPush)
        assertNull(c.ui.value.subscription)
        c.turnOn()
        val (type, f) = bridge.sent.last()
        assertEquals("notify.subscribe", type)
        assertEquals("fcm", f.getString("delivery"))
        assertEquals("token-aaaaaaaaaaaaaaaaaaaa", f.getJSONObject("target").getString("token"))
        assertEquals("Android · Test", f.getString("label"))
        assertEquals("s1", c.ui.value.subscription!!.id)
        assertTrue("b1" in store.enabled()) // a wake-up now connects to this bridge
        assertEquals("s1", store.subId("b1"))
    }

    @Test fun `a switch changes only that kind, and quiet is its own switch`() = runBlocking {
        val bridge = FakeBridge()
        val c = controller(bridge)
        c.turnOn()
        c.setKind("finished", false)
        assertEquals(false, c.ui.value.subscription!!.prefs.kinds["finished"])
        assertEquals(true, c.ui.value.subscription!!.prefs.kinds["waiting"])
        c.setQuiet(true)
        assertTrue(c.ui.value.subscription!!.prefs.quiet)
        assertEquals(false, c.ui.value.subscription!!.prefs.kinds["finished"]) // the earlier switch stays
        val sent = bridge.sent.last().second
        assertEquals("s1", sent.getString("sub"))
    }

    @Test fun `a bridge that refuses says why, in its own words`() = runBlocking {
        val bridge = FakeBridge().also { it.failWith = "This bridge can't deliver by fcm." }
        val c = controller(bridge)
        c.turnOn()
        assertEquals("This bridge can't deliver by fcm.", c.ui.value.message)
        assertNull(c.ui.value.subscription)
        assertFalse(c.ui.value.busy)
    }

    @Test fun `a build without firebase stays off and never asks the bridge`() = runBlocking {
        val bridge = FakeBridge()
        val c = controller(bridge, FakeTokens(supported = false))
        c.refresh()
        assertFalse(c.ui.value.supported)
        assertFalse(c.ui.value.loading)
        assertTrue(bridge.sent.isEmpty())
    }

    @Test fun `no token means no subscription`() = runBlocking {
        val bridge = FakeBridge()
        val c = controller(bridge, FakeTokens(token = null))
        c.turnOn()
        assertTrue(c.ui.value.message!!.contains("token"))
        assertTrue(bridge.sent.none { it.first == "notify.subscribe" })
    }

    @Test fun `turning off unsubscribes and forgets the bridge`() = runBlocking {
        val bridge = FakeBridge()
        val store = MemStore()
        val c = controller(bridge, s = store)
        c.turnOn()
        c.turnOff()
        assertEquals("notify.unsubscribe", bridge.sent.last().first)
        assertNull(c.ui.value.subscription)
        assertTrue(store.enabled().isEmpty())
        assertNull(store.subId("b1"))
    }

    @Test fun `a refresh follows the bridge when it forgot this phone`() = runBlocking {
        val bridge = FakeBridge()
        val store = MemStore().also { it.on += "b1"; it.subs["b1"] = "old" }
        val c = controller(bridge, s = store)
        c.refresh() // the bridge has no subscription for this token
        assertTrue(store.enabled().isEmpty())
        assertNull(store.subId("b1"))
    }

    @Test fun `a new token replaces the old subscription and keeps the switches`() = runBlocking {
        val bridge = FakeBridge().also { it.sub = Subscription("s0", "fcm", "Android · Test", NoticePrefs().with("review", false)) }
        val store = MemStore().also { it.subs["b1"] = "s0" }
        NotifyController.resubscribe("b1", bridge, FakeTokens(), "token-bbbbbbbbbbbbbbbbbbbb", "token-aaaaaaaaaaaaaaaaaaaa", "Android · Test", store)
        assertEquals(listOf("notify.get", "notify.unsubscribe", "notify.subscribe"), bridge.sent.map { it.first })
        assertEquals("token-aaaaaaaaaaaaaaaaaaaa", bridge.sent[0].second.getJSONObject("target").getString("token")) // found by the old token
        assertEquals(false, bridge.sent[2].second.getJSONObject("prefs").getJSONObject("kinds").getBoolean("review"))
        assertEquals("token-bbbbbbbbbbbbbbbbbbbb", bridge.sent[2].second.getJSONObject("target").getString("token"))
        assertEquals("s1", store.subId("b1"))
    }

    @Test fun `a new subscription starts from the phone's defaults in Settings`() = runBlocking {
        val bridge = FakeBridge()
        val c = NotifyController("b1", bridge, FakeTokens(), MemStore(), "Android · Test", defaults = { NoticePrefs().with("review", false) })
        c.turnOn()
        val prefs = bridge.sent.last().second.getJSONObject("prefs")
        assertFalse(prefs.getJSONObject("kinds").getBoolean("review"))
        assertTrue(prefs.getJSONObject("kinds").getBoolean("waiting"))
    }

    @Test fun `a grove is muted and heard again, and quiet hours go to the bridge with the phone's zone`() = runBlocking {
        val bridge = FakeBridge()
        val c = controller(bridge)
        c.turnOn()
        c.setGrove("wsl", false)
        assertEquals(false, bridge.sent.last().second.getJSONObject("prefs").getJSONObject("groves").getBoolean("wsl"))
        assertFalse(c.ui.value.subscription!!.prefs.groveOn("wsl"))
        assertTrue(c.ui.value.subscription!!.prefs.groveOn("desk"))
        c.setGrove("wsl", true)
        assertEquals(0, bridge.sent.last().second.getJSONObject("prefs").getJSONObject("groves").length()) // only muted groves are listed
        c.setQuietHours(QuietHours(22 * 60, 7 * 60, "Europe/Amsterdam"))
        val q = bridge.sent.last().second.getJSONObject("prefs").getJSONObject("quietHours")
        assertEquals(listOf(1320, 420, "Europe/Amsterdam"), listOf(q.getInt("from"), q.getInt("to"), q.getString("tz")))
        assertEquals(QuietHours(1320, 420, "Europe/Amsterdam"), c.ui.value.subscription!!.prefs.quietHours)
        c.setQuietHours(null)
        assertTrue(bridge.sent.last().second.getJSONObject("prefs").isNull("quietHours"))
        assertNull(c.ui.value.subscription!!.prefs.quietHours)
    }
}
