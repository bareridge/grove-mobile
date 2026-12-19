package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The desktop-passkey list and removal against a fake bridge and a fake key. Every passkey is made up.
// What no test covers: a real fingerprint prompt.

private class PasskeyBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var held = mutableListOf(Passkey("passkey-aaaa1111", "Desk browser", 1_764_322_000_000), Passkey("passkey-bbbb2222", "Laptop", 1_764_400_000_000))
    /** A bridge from before the messages answers "unknown message". */
    var old = false
    var refuse: String? = null

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        refuse?.let { throw BridgeError(it) }
        if (type == "secrets.passkey.remove") {
            if (!held.removeAll { it.id == fields.getString("device") }) throw BridgeError("No passkey has that id.")
        }
        return Msg.Ok(1, false)
    }

    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
        sent += type to fields
        if (old) throw BridgeError("unknown message $type")
        return Msg.SecretsPasskeys(1, held.toList())
    }
}

private class PasskeyKey(var cancel: Boolean = false) : SecretSigner {
    override val supported = true
    override val why = ""
    val signed = ArrayList<String>()
    /** When set, sign waits here, as a fingerprint prompt does; [waiting] completes once it does. */
    var gate: CompletableDeferred<Unit>? = null
    val waiting = CompletableDeferred<Unit>()
    override fun publicKey(): ByteArray? = ByteArray(32)
    override suspend fun sign(text: String): ByteArray {
        gate?.let { waiting.complete(Unit); it.await() }
        if (cancel) throw SignerError("Cancelled: nothing was approved.")
        signed += text
        return "sig".toByteArray()
    }
    override fun delete() {}
}

class PasskeysTest {
    private val bridge = PasskeyBridge()
    private val key = PasskeyKey()
    private var paired = true
    private fun controller() = PasskeysController(bridge, key) { paired }

    @Test fun `a list is read, leaving out what has no id and ignoring what it doesn't know`() {
        val m = JSONObject("""{"t":"secrets.passkeys","id":9,"passkeys":[
            {"id":"passkey-a","name":"Desk browser","created":1764322000000,"later":1},
            {"name":"no id"},{"id":"passkey-b","name":null}]}""")
        val list = parsePasskeys(m)
        assertEquals(listOf("passkey-a", "passkey-b"), list.map { it.id })
        assertEquals("Desk browser", list[0].title)
        assertEquals(1_764_322_000_000, list[0].created)
        assertEquals("passkey-b", list[1].title)
        assertEquals(0L, list[1].created)
        assertTrue(parsePasskeys(JSONObject("""{"t":"secrets.passkeys"}""")).isEmpty())
    }

    @Test fun `the answer is parsed as a message`() {
        val m = parseMessage("""{"t":"secrets.passkeys","id":4,"passkeys":[{"id":"passkey-a","name":"Desk","created":5}]}""")
        val p = m as Msg.SecretsPasskeys
        assertEquals(4, p.id)
        assertEquals("Desk", p.passkeys.single().name)
    }

    @Test fun `refresh shows what the bridge holds`() = runBlocking {
        val c = controller()
        c.refresh()
        assertTrue(c.ui.value.available)
        assertEquals(listOf("Desk browser", "Laptop"), c.ui.value.passkeys.map { it.name })
    }

    @Test fun `a bridge without the messages shows nothing`() = runBlocking {
        bridge.old = true
        val c = controller()
        c.refresh()
        assertFalse(c.ui.value.available)
        assertTrue(c.ui.value.passkeys.isEmpty())
    }

    @Test fun `removing asks for the fingerprint, sends only the passkey's id, and lists again`() = runBlocking {
        val c = controller()
        c.refresh()
        c.remove(c.ui.value.passkeys[0])
        assertEquals(listOf(passkeyRemoveText(Passkey("passkey-aaaa1111", "", 0))), key.signed)
        val (type, f) = bridge.sent.first { it.first == "secrets.passkey.remove" }
        assertEquals("secrets.passkey.remove", type)
        assertEquals(setOf("device"), f.keys().asSequence().toSet())
        assertEquals("passkey-aaaa1111", f.getString("device"))
        assertEquals(listOf("Laptop"), c.ui.value.passkeys.map { it.name })
        assertEquals("Removed Desk browser.", c.ui.value.message)
        assertTrue(c.ui.value.ok)
        assertFalse(c.ui.value.busy)
    }

    @Test fun `cancelling the fingerprint removes nothing`() = runBlocking {
        key.cancel = true
        val c = controller()
        c.refresh()
        c.remove(c.ui.value.passkeys[0])
        assertTrue(bridge.sent.none { it.first == "secrets.passkey.remove" })
        assertEquals(2, c.ui.value.passkeys.size)
        assertEquals("Cancelled: nothing was approved.", c.ui.value.message)
        assertFalse(c.ui.value.ok)
    }

    @Test fun `a phone that isn't paired removes nothing`() = runBlocking {
        paired = false
        val c = controller()
        c.refresh()
        c.remove(c.ui.value.passkeys[0])
        assertTrue(bridge.sent.none { it.first == "secrets.passkey.remove" })
        assertTrue(key.signed.isEmpty())
        assertEquals("Pair this phone first: Settings → Secrets.", c.ui.value.message)
    }

    @Test fun `the bridge's refusal is shown as it said it`() = runBlocking {
        val c = controller()
        c.refresh()
        bridge.held.clear() // removed from the desktop meanwhile
        c.remove(c.ui.value.passkeys[0])
        assertEquals("No passkey has that id.", c.ui.value.message)
        assertFalse(c.ui.value.ok)
        assertTrue(c.ui.value.passkeys.isEmpty())
    }

    @Test fun `a passkeys reply completes the request waiting for it`() {
        val calls = Calls()
        val (id, waiting) = calls.begin()
        val m = parseMessage("""{"t":"secrets.passkeys","id":$id,"passkeys":[{"id":"passkey-a","name":"Desk","created":5}]}""")!!
        assertTrue(calls.offer(m))
        assertEquals("passkey-a", ((waiting.getCompleted()) as Msg.SecretsPasskeys).passkeys.single().id)
    }

    @Test fun `a second removal while one is running does nothing`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val slow = object : Link {
            val removes = ArrayList<String>()
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
                removes += fields.optString("device")
                gate.await()
                return Msg.Ok(1, false)
            }
            override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg = Msg.SecretsPasskeys(1, listOf(Passkey("passkey-aaaa1111", "Desk browser", 1)))
        }
        val c = PasskeysController(slow, key) { true }
        val p = Passkey("passkey-aaaa1111", "Desk browser", 1)
        val first = launch { c.remove(p) }
        while (key.signed.isEmpty()) yield()
        // A second tap while the first waits for the bridge; without the guard it would sign and send again.
        val second = launch { c.remove(p) }
        repeat(5) { yield() }
        gate.complete(Unit)
        first.join()
        second.join()
        assertEquals(1, key.signed.size)
        assertEquals(listOf("passkey-aaaa1111"), slow.removes)
        assertFalse(c.ui.value.busy)
    }
    @Test fun `leaving Settings while a removal waits for the fingerprint leaves Remove working`() = runBlocking {
        val c = controller()
        c.refresh()
        key.gate = CompletableDeferred()
        val job = launch { c.remove(bridge.held[0]) }
        key.waiting.await()
        assertTrue(c.ui.value.busy)
        job.cancel()
        job.join()
        assertFalse(c.ui.value.busy)
        // The next visit's tap is not ignored.
        key.gate = null
        c.remove(bridge.held[0])
        assertEquals(listOf("passkey-bbbb2222"), bridge.held.map { it.id })
        assertFalse(c.ui.value.busy)
    }
}
