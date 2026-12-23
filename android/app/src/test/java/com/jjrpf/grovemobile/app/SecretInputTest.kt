package com.jjrpf.grovemobile.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// A value typed on the phone: sealed to the asker's key, signed, handed to a fake bridge as ciphertext.
// The vectors were made by grove-bridge's own code (its test's `provide` and `asker`), so the scheme
// is pinned byte for byte. What no test covers: the real Keystore key, the fingerprint, and the
// Android keyboard flags, which need a phone.

private const val ID = "7d1e0a52-3c8b-4f0e-8a3d-5b2c9e1f6a44"
private const val NONCE = "9a41c0de-2b5f-4f3a-8d0e-1c7b6a5e4d32"
private val ASKER_SK = ByteArray(32) { 0x22 }
private const val ASKER_PUB = "D6poTtKIZ7l/Smot7l34zpdOdrcBjj8iocTPJnhXDyA="
private const val FINGERPRINT = "65CF-5C9B-1DE5-D41F"

// "hunter2 ✓" sealed by the bridge's test code with esk = 0x11 * 32 and iv = 0x33 * 12.
private const val VECTOR = "e06Qm75//kTEZaIgA31gjuNYl9Me+XLwf3SJLLD3PxMzMzMzMzMzMzMzMzOdW/lDl7+OyOhKdk+7ZbKfnG2Kz2JKZRknJpM="
private const val VECTOR_HASH = "6292c9ee92d436988cf8ec6b1d7fc39ddd83462c2c4b4189d3614e51fe0158ba"

private fun inputRequest(pubkey: String = ASKER_PUB, fingerprint: String = FINGERPRINT, expires: Long = 2_000_000L) =
    PendingSecret(ID, "", "call the preview API", NONCE, expires, "build-box", "acme-web/GH-12-Preview", "claude", "grove secret run --env EXAMPLE_TOKEN -- example-cli",
        kind = "input", name = "EXAMPLE_TOKEN", label = "Example API token", pubkey = pubkey, fingerprint = fingerprint)

/** The asking process: opens what the phone sealed, as grove-bridge's test `asker().open` does. */
private fun openAsAsker(sealed: ByteArray, id: String = ID, nonce: String = NONCE, sk: ByteArray = ASKER_SK): String {
    val epk = sealed.copyOfRange(0, 32)
    val iv = sealed.copyOfRange(32, 44)
    val body = sealed.copyOfRange(44, sealed.size)
    val pub = Base64.getDecoder().decode(ASKER_PUB)
    val key = inputKey(x25519(sk, epk), epk, pub, id)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD("$id\n$nonce".toByteArray(Charsets.UTF_8))
    return String(cipher.doFinal(body), Charsets.UTF_8)
}

private class InputBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var failWith: String? = null

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        failWith?.let { throw BridgeError(it) }
        return Msg.Ok(1, false)
    }
}

private class InputKey(var cancel: Boolean = false) : SecretSigner {
    override val supported = true
    override val why = ""
    val signed = ArrayList<String>()
    override fun publicKey(): ByteArray? = ByteArray(32) { it.toByte() }
    override suspend fun sign(text: String): ByteArray {
        if (cancel) throw SignerError("Cancelled: nothing was approved.")
        signed += text
        return "sig".toByteArray()
    }
    override fun delete() {}
}

private class InputStore : SecretStore {
    var device: String? = "phone-test"
    var history: List<SecretEntry> = emptyList()
    override fun deviceId(bridge: String) = device
    override fun setDeviceId(bridge: String, id: String?) { device = id }
    override fun history(bridge: String) = history
    override fun setHistory(bridge: String, list: List<SecretEntry>) { history = list }
}

class SecretInputTest {
    private val bridge = InputBridge()
    private val signer = InputKey()
    private val store = InputStore()
    private fun controller() = SecretsController("b1", bridge, signer, store, now = { 1_000_000L })

    @Test fun `sealing reproduces what the bridge's own code makes, byte for byte`() {
        val sealed = sealInput("hunter2 ✓".toByteArray(Charsets.UTF_8), Base64.getDecoder().decode(ASKER_PUB), ID, NONCE, ephemeral = ByteArray(32) { 0x11 }, iv = ByteArray(12) { 0x33 })
        assertEquals(VECTOR, Base64.getEncoder().encodeToString(sealed))
        assertEquals(VECTOR_HASH, hex(sha256(sealed)))
    }

    @Test fun `what the bridge sealed opens, and what the phone seals opens the same way`() {
        assertEquals("hunter2 ✓", openAsAsker(Base64.getDecoder().decode(VECTOR)))
        val mine = sealInput("p@ss w0rd".toByteArray(), Base64.getDecoder().decode(ASKER_PUB), ID, NONCE)
        assertEquals("p@ss w0rd", openAsAsker(mine))
        assertEquals(32 + 12 + 9 + 16, mine.size)
    }

    @Test fun `every seal is fresh, and a seal is bound to its request`() {
        val pub = Base64.getDecoder().decode(ASKER_PUB)
        val a = sealInput("v".toByteArray(), pub, ID, NONCE)
        val b = sealInput("v".toByteArray(), pub, ID, NONCE)
        assertFalse(a.contentEquals(b))
        // Another request's id or nonce, or another key, opens nothing.
        assertNull(runCatching { openAsAsker(a, id = "other") }.getOrNull())
        assertNull(runCatching { openAsAsker(a, nonce = "other") }.getOrNull())
        assertNull(runCatching { openAsAsker(a, sk = ByteArray(32) { 0x44 }) }.getOrNull())
    }

    @Test fun `the fingerprint is four groups of four hex from the key`() {
        assertEquals(FINGERPRINT, inputFingerprint(Base64.getDecoder().decode(ASKER_PUB)))
        assertNull(rawRequesterKey("AAAA"))
        assertNull(rawRequesterKey("not base64!"))
        assertNull(rawRequesterKey(Base64.getEncoder().encodeToString(ByteArray(32))))
        assertNotNull(rawRequesterKey(ASKER_PUB))
    }

    @Test fun `what is signed is what the bridge checks`() {
        // The bridge's inputText for the same fields, with the hash of the ciphertext's decoded bytes.
        val r = inputRequest(expires = 1764322500000L)
        assertEquals("grove-input-v1\n$ID\nEXAMPLE_TOKEN\n$NONCE\n1764322500000\n$FINGERPRINT\n$VECTOR_HASH", inputText(r, Base64.getDecoder().decode(VECTOR)))
    }

    @Test fun `an input request is read with its key and fingerprint, and a read one stays a read`() {
        val m = JSONObject("""{"t":"secrets.pending","requests":[
            {"id":"$ID","kind":"input","ref":"","name":"EXAMPLE_TOKEN","label":"Example API token","pubkey":"$ASKER_PUB","fingerprint":"$FINGERPRINT","reason":"r","nonce":"$NONCE","expires":5,"machine":"m","worktree":"r/f","agent":"claude","command":"c"},
            {"id":"old","ref":"op://Grove/x/y","nonce":"n","expires":5}]}""")
        val (input, read) = parsePendingSecrets(m)
        assertTrue(input.isInput)
        assertEquals("EXAMPLE_TOKEN", input.title)
        assertEquals(ASKER_PUB, input.pubkey)
        assertEquals(FINGERPRINT, input.fingerprint)
        assertFalse(read.isInput)
        assertEquals("read", read.kind)
        assertEquals("op://Grove/x/y", read.title)
    }

    @Test fun `providing seals, signs after a fingerprint and sends only ciphertext`() = runBlocking {
        val c = controller()
        val r = inputRequest()
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "hunter2 ✓"))
        assertEquals(1, signer.signed.size)
        val (type, f) = bridge.sent.single()
        assertEquals("secrets.provide", type)
        assertEquals(ID, f.getString("request"))
        assertEquals("phone-test", f.getString("device"))
        val sealed = Base64.getDecoder().decode(f.getString("ciphertext"))
        assertEquals("hunter2 ✓", openAsAsker(sealed))
        // What was signed names this ciphertext, so it can't be swapped.
        assertEquals(inputText(r, sealed), signer.signed.single())
        assertEquals(Base64.getEncoder().encodeToString("sig".toByteArray()), f.getString("signature"))
        // The plain value is nowhere in what went out, in the history or in the state.
        assertFalse(f.toString().contains("hunter2"))
        assertFalse(c.ui.value.history.toString().contains("hunter2"))
        assertTrue(c.ui.value.pending.isEmpty())
        val e = c.ui.value.history.single()
        assertEquals("sent", e.outcome)
        assertEquals("EXAMPLE_TOKEN", e.ref)
    }

    @Test fun `cancelling the fingerprint sends nothing and keeps the request`() = runBlocking {
        signer.cancel = true
        val c = controller()
        val r = inputRequest()
        c.onPending(listOf(r))
        assertFalse(c.provide(r, "v"))
        assertTrue(bridge.sent.isEmpty())
        assertEquals("Cancelled: nothing was approved.", c.ui.value.message)
        assertEquals(1, c.ui.value.pending.size)
    }

    @Test fun `a fingerprint that isn't the key's own is refused`() = runBlocking {
        val c = controller()
        assertFalse(c.provide(inputRequest(fingerprint = "0000-0000-0000-0000"), "v"))
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
        assertTrue(c.ui.value.message!!.contains("fingerprint"))
    }

    @Test fun `an empty value, a long one, a lapsed request, a read request and an unpaired phone send nothing`() = runBlocking {
        val c = controller()
        assertFalse(c.provide(inputRequest(), ""))
        assertFalse(c.provide(inputRequest(), "x".repeat(MAX_INPUT_BYTES + 1)))
        assertFalse(c.provide(inputRequest(expires = 1_000_000L), "v"))
        assertFalse(c.provide(inputRequest().copy(kind = "read"), "v"))
        assertFalse(c.provide(inputRequest().copy(pubkey = "AAAA"), "v"))
        store.device = null
        assertFalse(c.provide(inputRequest(), "v"))
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
    }

    @Test fun `the largest value is accepted, and a refusal from the bridge is shown, not hidden`() = runBlocking {
        val c = controller()
        assertTrue(c.provide(inputRequest(), "x".repeat(MAX_INPUT_BYTES)))
        bridge.failWith = "The signature doesn't match this request."
        assertFalse(c.provide(inputRequest(), "v"))
        assertEquals("The signature doesn't match this request.", c.ui.value.message)
    }

    @Test fun `denying an input request is the same signed-or-not denial as ever`() = runBlocking {
        val c = controller()
        val r = inputRequest()
        c.onPending(listOf(r))
        c.deny(r)
        val (type, f) = bridge.sent.single()
        assertEquals("secrets.decide", type)
        assertEquals("deny", f.getString("decision"))
        assertFalse(f.has("ciphertext"))
        assertEquals("denied", c.ui.value.history.single().outcome)
    }

    @Test fun `an asker that offers an ML-KEM key gets the hybrid seal, signed under grove-input-v2`() = runBlocking {
        val kem = newKem768()
        val r = inputRequest().copy(pubkey2 = Base64.getEncoder().encodeToString(kem.publicRaw))
        val c = controller()
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "hunter2 ✓"))
        val (_, f) = bridge.sent.single()
        assertEquals("grove-input-v2", f.getString("seal"))
        val sealed = Base64.getDecoder().decode(f.getString("ciphertext"))
        val plain = openHybrid(INPUT_VERSION_V2, sealed, ASKER_SK, Base64.getDecoder().decode(ASKER_PUB), kem.privateKey, kem.publicRaw, ID, NONCE)
        assertEquals("hunter2 ✓", String(plain!!, Charsets.UTF_8))
        assertTrue(signer.signed.single().startsWith("grove-input-v2\n"))
        assertEquals(inputText(r, sealed), signer.signed.single())
    }

    @Test fun `a malformed ML-KEM key is refused, never quietly sent as v1`() = runBlocking {
        val r = inputRequest().copy(pubkey2 = "AAAA")
        val c = controller()
        assertFalse(c.provide(r, "v"))
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
    }

    @Test fun `a request without a second key is sent exactly as before`() = runBlocking {
        val r = inputRequest()
        val c = controller()
        assertTrue(c.provide(r, "v"))
        val (_, f) = bridge.sent.single()
        assertFalse(f.has("seal"))
        assertTrue(signer.signed.single().startsWith("grove-input-v1\n"))
    }
}
