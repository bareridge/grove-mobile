package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A bridge's end of a WebSocket: keeps what the phone sends, and answers as [onSend] says. */
private class FakeSockets(private val onSend: FakeSockets.(JSONObject) -> Unit = {}) : WebSocket.Factory {
    val sent = ArrayList<JSONObject>()
    val opened = ArrayList<Request>()
    lateinit var listener: WebSocketListener
    var socket: WebSocket? = null

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        opened += request
        this.listener = listener
        return object : WebSocket {
            override fun request() = request
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { val o = JSONObject(text); sent += o; onSend(o); return true }
            override fun send(bytes: ByteString) = true
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }.also { socket = it }
    }

    fun open() = listener.onOpen(socket!!, Response.Builder().request(opened.last()).protocol(Protocol.HTTP_1_1).code(101).message("ok").build())
    fun say(text: String) = listener.onMessage(socket!!, text)
    fun types() = sent.map { it.getString("t") }
}

private const val NOTICE = """{"t":"notices","notices":[{"id":"n1","kind":"waiting","title":"Waiting on you","tag":"w","at":9000}]}"""

@OptIn(ExperimentalCoroutinesApi::class)
class BatteryTest {
    private val desk = Bridge("b1", "Desk", "https://desk.example")
    private val box = Bridge("b2", "Box", "https://box.example")
    private val subs = mapOf("b1" to "sub-desk-1", "b2" to "sub-box-2")
    private fun woken(sub: String, only: String? = null, enabled: Set<String> = setOf("b1", "b2")) =
        wakeTargets(listOf(desk, box), enabled, subs::get, sub, only).map { it.id }

    @Test fun `a push that names its subscription wakes only that bridge`() {
        assertEquals(listOf("b2"), woken("sub-box-2"))
    }

    @Test fun `a push with no sub, or one no bridge here has, asks every bridge as before`() {
        assertEquals(listOf("b1", "b2"), woken(""))
        assertEquals(listOf("b1", "b2"), woken("sub-of-another-phone"))
        assertEquals(listOf("b1"), woken("sub-box-2", enabled = setOf("b1")))
        assertEquals(listOf("b1"), woken("", only = "b1"))
    }

    @Test fun `the sub is read from either kind of push`() {
        assertEquals("s-12345678", PushData.parse(mapOf("count" to "1", "tag" to "agent", "sub" to "s-12345678")).sub)
        assertEquals("s-12345678", PushData.parseBody("""{"count":1,"tag":"agent","sub":"s-12345678"}""".toByteArray()).sub)
        assertEquals("", PushData.parse(mapOf("count" to "1")).sub)
    }

    @Test fun `a machine that stays away is tried less and less often`() {
        val b = Backoff()
        assertEquals(listOf(1L, 2, 4, 8, 16, 32, 64, 120, 120).map { it * 1000 }, List(9) { b.next() })
        b.reset()
        assertEquals(1000L, b.next())
    }

    @Test fun `with no network nothing is tried until one appears`() = runTest {
        val net = NetworkState(up = false)
        val wait = async { awaitRetry(1000, true, net, MutableStateFlow(0), 0 to 0) }
        advanceTimeBy(3_600_000)
        assertFalse(wait.isCompleted)
        net.arrived()
        runCurrent()
        assertTrue(wait.await())
    }

    @Test fun `a pull to refresh or a network that returns ends the wait at once`() = runTest {
        val net = NetworkState()
        val kick = MutableStateFlow(0)
        val pulled = async { awaitRetry(120_000, true, net, kick, 0 to 0) }
        runCurrent()
        kick.value = 1
        runCurrent()
        assertTrue(pulled.await())
        val moved = async { awaitRetry(120_000, true, net, kick, 0 to 1) }
        runCurrent()
        net.arrived()
        runCurrent()
        assertTrue(moved.await())
        assertFalse(awaitRetry(1_000, true, net, kick, 1 to 1))
    }

    @Test fun `a change of what carries the network counts as one appearing, a repeated report doesn't`() {
        val net = NetworkState()
        net.carried("1")
        net.carried("1")
        assertEquals(0, net.now.value.arrivals)
        net.carried("")
        net.carried("0")
        assertEquals(2, net.now.value.arrivals)
    }

    @Test fun `a bridge on the phone itself needs no network`() {
        assertFalse(needsNetwork("https://localhost:7341"))
        assertFalse(needsNetwork("https://127.0.0.1"))
        assertTrue(needsNetwork("https://desk.example:8443"))
    }

    @Test fun `a short absence keeps the connections, a long one closes them`() = runTest {
        var ended = 0
        val grace = Grace(this, 5_000) { ended++ }
        grace.leave()
        advanceTimeBy(3_000)
        grace.back()
        advanceUntilIdle()
        assertEquals(0, ended)
        grace.leave()
        advanceUntilIdle()
        assertEquals(1, ended)
    }

    @Test fun `the ongoing notification is drawn again only for a change or a stale time`() {
        val old = OngoingSnapshot(listOf(MachineCount("b1", "Desk", 0, 1, 0)), at = 1_000)
        assertFalse(ongoingChanged(old, old.copy(at = 2_000)))
        assertTrue(ongoingChanged(old, old.copy(at = 1_000 + ONGOING_STALE_MS)))
        assertTrue(ongoingChanged(old, old.copy(machines = listOf(MachineCount("b1", "Desk", 1, 0, 0)), at = 2_000)))
    }

    @Test fun `a wake hangs up once the bridge has answered, without waiting out the clock`() = runBlocking {
        for (answer in listOf(true, false)) {
            val sockets = FakeSockets { o ->
                if (o.getString("t") == "notices.watch" && answer) say(NOTICE)
                if (o.getString("t") == "wake.done") say("""{"t":"error","id":${o.getInt("id")},"message":"unknown message wake.done"}""")
            }
            val link = BridgeLink(desk, sockets)
            val opening = async(Dispatchers.Unconfined) { link.open() }
            sockets.open()
            assertTrue(opening.await())
            val start = System.currentTimeMillis()
            val got = link.missed(1, "sub-desk-1", waitMs = 30_000)
            assertTrue(System.currentTimeMillis() - start < 5_000)
            assertEquals(if (answer) listOf("n1") else emptyList<String>(), got.map { it.id })
            // A push's connection never says it is on screen.
            assertFalse(sockets.sent.first().has("live"))
        }
    }

    @Test fun `only the connection on screen says live, and it stops listening before it goes`() {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val sockets = FakeSockets()
        val client = BridgeClient(desk, OkHttpClient(), scope, sockets = sockets)
        var seen = 0L
        client.subscription = { "sub-desk-1" }
        client.seen = { seen }
        client.start()
        sockets.open()
        val watch = sockets.sent.single { it.getString("t") == "notices.watch" }
        assertTrue(watch.getBoolean("live"))

        sockets.sent.clear()
        client.hide()
        assertEquals(listOf("notices.unwatch"), sockets.types())
        sockets.say(NOTICE) // still on its way: not taken as seen, so the bridge's push can show it
        assertTrue(client.notices.value.isEmpty())

        // Back within the grace: the same connection, listening again from what was last seen; nothing else is asked twice.
        sockets.sent.clear()
        seen = 4_000
        client.start()
        assertEquals(1, sockets.opened.size)
        assertEquals(listOf("notices.watch"), sockets.types())
        assertEquals(4_000L, sockets.sent.single().getLong("since"))
        client.stop()
        scope.cancel()
    }

    @Test fun `a subscription from before grouping gets it once connected, and an older bridge is left as it was`() = runBlocking {
        class Store : PushStore {
            var want = true
            var confirmed: String? = null
            override fun enabled() = setOf("b1")
            override fun setEnabled(bridge: String, on: Boolean) {}
            override fun lastSeen(bridge: String) = 0L
            override fun setLastSeen(bridge: String, at: Long) {}
            override fun subId(bridge: String) = "s1"
            override fun setSubId(bridge: String, id: String?) {}
            override fun group(bridge: String) = want
            override fun setGroup(bridge: String, on: Boolean) { want = on }
            override fun groupConfirmed(bridge: String) = confirmed
            override fun setGroupConfirmed(bridge: String, confirmed: String) { this.confirmed = confirmed }
        }
        class Server(val groups: Boolean) : Link {
            val asked = ArrayList<JSONObject>()
            var prefs = NoticePrefs()
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
                asked += fields
                if (groups && type == "notify.prefs") prefs = prefs.copy(group = fields.getJSONObject("prefs").getBoolean("group"))
                return Msg.Ok(1, false, NotifyInfo(NOTICE_KINDS, "demo", Subscription("s1", "fcm", "phone", prefs)))
            }
        }
        val tokens = object : Tokens { override val supported = true; override suspend fun token(): String? = null }

        val store = Store()
        val bridge = Server(groups = true)
        val c = NotifyController("b1", bridge, tokens, store, "phone")
        c.syncGroup()
        c.syncGroup() // confirmed: not asked again
        assertEquals(1, bridge.asked.size)
        assertEquals("""{"group":true}""", bridge.asked.single().getJSONObject("prefs").toString())
        assertTrue(c.ui.value.canGroup)

        // The page read the bridge before it was told: a later switch still sends the person's choice.
        val stale = Store()
        val server = Server(groups = true).also { it.prefs = NoticePrefs(group = false) }
        val e = NotifyController("b1", server, tokens, stale, "phone")
        e.refresh()
        e.setQuiet(true)
        assertTrue(server.asked.last().getJSONObject("prefs").getBoolean("group"))

        val old = Store()
        val older = Server(groups = false)
        val d = NotifyController("b1", older, tokens, old, "phone")
        d.syncGroup()
        assertFalse(d.ui.value.canGroup)
        assertEquals(null, old.confirmed)
    }

    @Test fun `the group switch is read and written only where the bridge says it`() {
        assertEquals(null, NoticePrefs.from(JSONObject("""{"quiet":false}""")).group)
        assertFalse(NoticePrefs().toJson().has("group"))
        assertEquals(false, NoticePrefs.from(JSONObject("""{"group":false}""")).group)
        assertEquals(true, NoticePrefs(group = true).toJson().getBoolean("group"))
    }
}
