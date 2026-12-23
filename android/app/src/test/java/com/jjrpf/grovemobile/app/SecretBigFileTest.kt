package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Files as secrets (docs/bridge-protocol.md "Files as secrets"): up to the limit the bridge tells, 64 KiB when it
// says only `files: true`, and today's 4096-byte typed text when it says neither. The shared vector is grove's own
// (protocol/v1/vectors/secret-file.json): the same ciphertext and the same signed text, byte for byte.

private const val ASKER_PUB = "D6poTtKIZ7l/Smot7l34zpdOdrcBjj8iocTPJnhXDyA="
private const val ASKER_ID = "7d1e0a52-3c8b-4f0e-8a3d-5b2c9e1f6a44"
private const val ASKER_NONCE = "9a41c0de-2b5f-4f3a-8d0e-1c7b6a5e4d32"
private const val ASKER_PRINT = "65CF-5C9B-1DE5-D41F"
private val ASKER_KEY = ByteArray(32) { 0x22 }

private fun vector() = JSONObject(SecretBigFileTest::class.java.getResource("/vectors/secret-file.json")!!.readText())

private fun fileRequest(expires: Long = 2_000_000L) =
    PendingSecret(ASKER_ID, "", "a key", ASKER_NONCE, expires, "box", "acme/GH-1-Thing", "claude", "grove secret run --env APP_KEY -- tool",
        kind = "input", name = "APP_KEY", label = "App key", pubkey = ASKER_PUB, fingerprint = ASKER_PRINT)

/** The asking process: opens what the phone sealed, to the file's exact bytes. */
private fun openFile(sealed: ByteArray): ByteArray {
    val epk = sealed.copyOfRange(0, 32)
    val iv = sealed.copyOfRange(32, 44)
    val key = inputKey(x25519(ASKER_KEY, epk), epk, Base64.getDecoder().decode(ASKER_PUB), ASKER_ID)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD("$ASKER_ID\n$ASKER_NONCE".toByteArray(Charsets.UTF_8))
    return cipher.doFinal(sealed, 44, sealed.size - 44)
}

/** Holds the work it is given until [open]: a seal that has been asked for and has not begun, so a test can act "in the middle of sealing". */
internal class GateDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    private val gate = java.util.concurrent.CountDownLatch(1)
    val asked = CompletableDeferred<Unit>()
    fun open() = gate.countDown()
    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        asked.complete(Unit)
        Thread { gate.await(); block.run() }.start()
    }
}

private class FileBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var lastTimeout = 0L
    /** What to do when asked (play a bridge that never answers in time). */
    var onAsk: suspend () -> Unit = {}
    override suspend fun call(type: String, fields: JSONObject): Msg.Ok { sent += type to fields; return Msg.Ok(1, false) }
    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg { lastTimeout = timeoutMs; onAsk(); return call(type, fields) }
}

private class FileSigner : SecretSigner {
    override val supported = true
    override val why = ""
    val signed = ArrayList<String>()
    /** Runs while the person is asked for a fingerprint (the screen can be read then), and may wait. */
    var asking: suspend () -> Unit = {}
    override fun publicKey(): ByteArray? = ByteArray(32) { it.toByte() }
    override suspend fun sign(text: String): ByteArray { asking(); signed += text; return "sig".toByteArray() }
    override fun delete() {}
}

private class FileStore : SecretStore {
    override fun deviceId(bridge: String) = "phone-test"
    override fun setDeviceId(bridge: String, id: String?) {}
    override fun history(bridge: String) = emptyList<SecretEntry>()
    override fun setHistory(bridge: String, list: List<SecretEntry>) {}
}

private fun bytesOf(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

class SecretBigFileTest {
    private val bridge = FileBridge()
    private val signer = FileSigner()
    private fun controller(files: Boolean, max: Long?) =
        SecretsController("b1", bridge, signer, FileStore(), now = { 1_000_000L }).also { it.setFileLimit(FileLimits.of(files, max)) }

    // ---- what the bridge says ----

    @Test fun `no files in the bridge's words means none, whatever limit is named`() {
        assertEquals(0, FileLimits.of(false, null))
        assertEquals(0, FileLimits.of(false, 5_242_880))
    }

    @Test fun `files alone means 64 KiB`() {
        assertEquals(65_536, FileLimits.of(true, null))
        assertEquals(65_536, FileLimits.of(true, 0))
        assertEquals(65_536, FileLimits.of(true, -5))
    }

    @Test fun `a limit the bridge tells is used, up to what this phone can hold`() {
        assertEquals(5_242_880, FileLimits.of(true, 5_242_880))
        assertEquals(100_000, FileLimits.of(true, 100_000))
        assertEquals(FileLimits.CEILING, FileLimits.of(true, 4_000_000_000L))
    }

    @Test fun `secrets pending is read in all three cases`() {
        val none = parseMessage("""{"t":"secrets.pending","requests":[]}""") as Msg.SecretsPending
        assertEquals(0, FileLimits.of(none.files, none.fileMax))
        val only = parseMessage("""{"t":"secrets.pending","requests":[],"files":true}""") as Msg.SecretsPending
        assertTrue(only.files)
        assertNull(only.fileMax)
        assertEquals(65_536, FileLimits.of(only.files, only.fileMax))
        val told = parseMessage("""{"t":"secrets.pending","requests":[],"files":true,"fileMax":5242880}""") as Msg.SecretsPending
        assertEquals(5_242_880, FileLimits.of(told.files, told.fileMax))
        // A limit that isn't a number is not a limit.
        val odd = parseMessage("""{"t":"secrets.pending","requests":[],"files":true,"fileMax":"big"}""") as Msg.SecretsPending
        assertEquals(65_536, FileLimits.of(odd.files, odd.fileMax))
    }

    @Test fun `vault status is read in all three cases`() {
        val none = parseMessage("""{"t":"vault.status","id":1,"installed":true,"setup":true}""") as Msg.VaultStatus
        assertEquals(0, FileLimits.of(none.files, none.vaultFileMax))
        val only = parseMessage("""{"t":"vault.status","id":1,"installed":true,"setup":true,"files":true}""") as Msg.VaultStatus
        assertEquals(65_536, FileLimits.of(only.files, only.vaultFileMax))
        val told = parseMessage("""{"t":"vault.status","id":1,"installed":true,"setup":true,"files":true,"vaultFileMax":5242880}""") as Msg.VaultStatus
        assertEquals(5_242_880, FileLimits.of(told.files, told.vaultFileMax))
    }

    // ---- reading a file ----

    @Test fun `with a file limit a file is kept as its bytes, not decoded`() {
        val raw = byteArrayOf(0x30, 0x82.toByte(), 0, 5, 0xFF.toByte())
        val f = (classifyPickedFile("k.p12", raw.copyOf(), limit = 65_536) as FileRead.Ok).file
        assertTrue(f.isFile)
        assertArrayEquals(raw, f.bytes)
        assertEquals("", f.text)
        f.wipe()
        assertFalse(f.isFile)
        assertNull(f.bytes)
    }

    @Test fun `the limit is inclusive, one more byte is refused, and so is an empty file`() {
        assertTrue(classifyPickedFile("a", ByteArray(1000), limit = 1000) is FileRead.Ok)
        val over = classifyPickedFile("a", ByteArray(1001), limit = 1000) as FileRead.Refused
        assertTrue(over.why.contains("too big"))
        assertTrue(classifyPickedFile("a", ByteArray(5), truncated = true, limit = 1000) is FileRead.Refused)
        assertTrue((classifyPickedFile("a", ByteArray(0), limit = 1000) as FileRead.Refused).why.contains("empty"))
    }

    @Test fun `with no file limit a text file still goes as text, as before`() {
        val f = (classifyPickedFile("a.txt", "hello".toByteArray(), limit = 0) as FileRead.Ok).file
        assertFalse(f.isFile)
        assertEquals("hello", f.text)
        assertTrue(classifyPickedFile("a.bin", byteArrayOf(1, 0, 2), limit = 0) is FileRead.Refused)
    }

    @Test fun `reading never keeps more than the cap, whatever the picker said`() {
        val data = bytesOf(10_000)
        // Exactly the cap: all of it, not truncated.
        val exact = readCapped(ByteArrayInputStream(data), 10_000, 10_000)
        assertArrayEquals(data, exact.bytes)
        assertFalse(exact.more)
        // One over: the cap's worth is kept and it says there was more.
        val over = readCapped(ByteArrayInputStream(data), 9_999, 10_000)
        assertEquals(9_999, over.bytes.size)
        assertTrue(over.more)
        // A picker that said nothing, or lied small: still bounded.
        assertEquals(data.size, readCapped(ByteArrayInputStream(data), 20_000, -1).bytes.size)
        val lied = readCapped(ByteArrayInputStream(data), 5_000, 10)
        assertEquals(5_000, lied.bytes.size)
        assertTrue(lied.more)
        assertEquals(0, readCapped(ByteArrayInputStream(ByteArray(0)), 100, 0).bytes.size)
    }

    @Test fun `a file's name is made one the bridge takes`() {
        assertEquals("app-key.pem", safeFilename("app-key.pem"))
        assertEquals("a_b_c", safeFilename("a/b\\c"))
        assertEquals("a_b", safeFilename("a\nb"))
        assertEquals("file", safeFilename(""))
        assertEquals("file", safeFilename(".."))
        assertEquals("file", safeFilename("."))
        val long = safeFilename("é".repeat(200))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(long.all { it == 'é' })
    }

    @Test fun `sizes are said in words`() {
        assertEquals("64.0 KB", fileSizeWords(65_536))
        assertEquals("5.0 MB", fileSizeWords(5_242_880))
    }

    @Test fun `the bytes never reach toString`() {
        val f = (classifyPickedFile("key.pem", "-----BEGIN PRIVATE KEY-----".toByteArray(), limit = 100) as FileRead.Ok).file
        assertFalse(f.toString().contains("PRIVATE"))
    }

    // ---- sealing, byte for byte ----

    @Test fun `grove's shared vector gives the same ciphertext, the same signed text, a signature that verifies`() {
        val v = vector()
        val dec = Base64.getDecoder()
        val file = dec.decode(v.getString("fileBase64"))
        val sealed = sealInput(file, dec.decode(v.getString("askerPublicKey")), v.getString("request"), v.getString("nonce"),
            dec.decode(v.getString("phoneEphemeralPrivateKey")), dec.decode(v.getString("iv")), maxBytes = FileLimits.LEGACY)
        assertEquals(v.getString("ciphertext"), Base64.getEncoder().encodeToString(sealed))
        assertEquals(v.getString("ciphertextSha256"), hex(sha256(sealed)))
        val r = PendingSecret(v.getString("request"), "", "", v.getString("nonce"), v.getLong("expires"), "", "", "", "",
            kind = "input", name = v.getString("name"), fingerprint = v.getString("fingerprint"))
        val text = inputText(r, sealed, filename = v.getString("filename"))
        assertEquals(v.getString("signedText"), text)
        assertEquals("file", v.getString("kind"))
        // The signature is grove's own device key's over that text.
        val spki = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + dec.decode(v.getString("devicePublicKey"))
        val check = Signature.getInstance("Ed25519")
        check.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki)))
        check.update(text.toByteArray(Charsets.UTF_8))
        assertTrue(check.verify(dec.decode(v.getString("signature"))))
    }

    @Test fun `a text value's signed text is unchanged, and a file adds its kind and name`() {
        val r = fileRequest(expires = 5L)
        val ct = ByteArray(8) { 1 }
        val plain = inputText(r, ct)
        assertEquals(7, plain.split("\n").size)
        assertEquals(plain + "\nfile\napp-key.pem", inputText(r, ct, filename = "app-key.pem"))
    }

    @Test fun `a stored file adds its kind and name to the vault text, before a second recipient key`() {
        val r = fileRequest().copy(kind = "vault", op = "store")
        val ct = ByteArray(8) { 2 }
        val plain = vaultText(r, null, ct, "").split("\n")
        val file = vaultText(r, null, ct, "", filename = "k.pem").split("\n")
        assertEquals(plain + listOf("file", "k.pem"), file)
        val both = vaultText(r, null, ct, "", VAULT_VERSION_V2, "R2", "k.pem").split("\n")
        assertEquals(listOf("file", "k.pem", "recipient2", "R2"), both.takeLast(4))
    }

    @Test fun `sealing in pieces makes exactly what sealing at once makes, and reports each piece`() {
        val pub = Base64.getDecoder().decode(ASKER_PUB)
        val data = bytesOf(3 * SEAL_CHUNK + 123)
        val eph = ByteArray(32) { 0x11 }
        val iv = ByteArray(12) { 0x33 }
        val seen = ArrayList<Int>()
        val sealed = sealInput(data, pub, ASKER_ID, ASKER_NONCE, eph, iv, maxBytes = data.size, progress = SealProgress { done, total -> assertEquals(data.size, total); seen += done })
        assertEquals(32 + 12 + data.size + 16, sealed.size)
        assertArrayEquals(data, openFile(sealed))
        assertEquals(listOf(0, SEAL_CHUNK, 2 * SEAL_CHUNK, 3 * SEAL_CHUNK, data.size), seen)
        // The same bytes as sealing with no progress at all.
        assertArrayEquals(sealed, sealInput(data, pub, ASKER_ID, ASKER_NONCE, eph, iv, maxBytes = data.size))
    }

    @Test fun `sealing past the limit is refused, and the hybrid seal takes a file too`() {
        val pub = Base64.getDecoder().decode(ASKER_PUB)
        assertTrue(runCatching { sealInput(ByteArray(MAX_INPUT_BYTES + 1), pub, ASKER_ID, ASKER_NONCE) }.isFailure)
        val kem = newKem768()
        val data = bytesOf(2 * SEAL_CHUNK + 5)
        val sealed = sealInputV2(data, pub, kem.publicRaw, ASKER_ID, ASKER_NONCE, maxBytes = data.size)
        assertArrayEquals(data, openHybrid(INPUT_VERSION_V2, sealed, ASKER_KEY, pub, kem.privateKey, kem.publicRaw, ASKER_ID, ASKER_NONCE))
        assertTrue(runCatching { sealInputV2(ByteArray(data.size + 1), pub, kem.publicRaw, ASKER_ID, ASKER_NONCE, maxBytes = data.size) }.isFailure)
    }

    @Test fun `a cancel from the progress callback stops the sealing`() {
        val pub = Base64.getDecoder().decode(ASKER_PUB)
        val data = bytesOf(5 * SEAL_CHUNK)
        var calls = 0
        val r = runCatching {
            sealInput(data, pub, ASKER_ID, ASKER_NONCE, maxBytes = data.size, progress = SealProgress { _, _ -> if (++calls == 3) throw CancellationException("cancelled") })
        }
        assertTrue(r.exceptionOrNull() is CancellationException)
        assertEquals(3, calls)
    }

    // ---- sending, in the three cases ----

    private fun pickedFile(n: Int, name: String = "app-key.pem") = PickedSecretFile(name, n, "", bytesOf(n))

    @Test fun `a bridge that says nothing about files gets today's text value, with no file fields`() = runBlocking {
        val c = controller(false, null)
        val r = fileRequest()
        c.onPending(listOf(r))
        val text = "-----BEGIN KEY-----\nabc\n-----END KEY-----\n"
        val f = (classifyPickedFile("k.pem", text.toByteArray(), limit = c.ui.value.fileLimit) as FileRead.Ok).file
        assertFalse(f.isFile)
        assertTrue(c.provide(r, f.text, false, f))
        val (_, sent) = bridge.sent.single()
        assertFalse(sent.has("kind"))
        assertFalse(sent.has("filename"))
        assertEquals(text, String(openFile(Base64.getDecoder().decode(sent.getString("ciphertext"))), Charsets.UTF_8))
        assertEquals(inputText(r, Base64.getDecoder().decode(sent.getString("ciphertext"))), signer.signed.single())
        // And a raw file is refused: this bridge takes none.
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        assertEquals("This bridge doesn't take files.", c.ui.value.message)
        assertEquals(1, bridge.sent.size)
    }

    @Test fun `files alone, a file up to 64 KiB goes as a file, one byte more is refused`() = runBlocking {
        val c = controller(true, null)
        val r = fileRequest()
        c.onPending(listOf(r))
        val f = pickedFile(65_536)
        val original = f.bytes!!.copyOf()
        assertTrue(c.provide(r, "", false, f))
        val (type, sent) = bridge.sent.single()
        assertEquals("secrets.provide", type)
        assertEquals("file", sent.getString("kind"))
        assertEquals("app-key.pem", sent.getString("filename"))
        val sealed = Base64.getDecoder().decode(sent.getString("ciphertext"))
        assertArrayEquals(original, openFile(sealed))
        assertEquals(inputText(r, sealed, filename = "app-key.pem"), signer.signed.single())
        // Sent: the phone's copy of the bytes is gone.
        assertFalse(f.isFile)
        assertFalse(c.provide(r, "", false, pickedFile(65_537)))
        assertTrue(c.ui.value.message!!.contains("too big"))
        assertEquals(1, bridge.sent.size)
    }

    @Test fun `a bridge that tells fileMax takes a file of that size`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        val f = pickedFile(5_242_880)
        val original = f.bytes!!.copyOf()
        assertTrue(c.provide(r, "", false, f))
        val sent = bridge.sent.single().second
        val sealed = Base64.getDecoder().decode(sent.getString("ciphertext"))
        assertEquals(32 + 12 + 5_242_880 + 16, sealed.size)
        assertArrayEquals(original, openFile(sealed))
        assertFalse(c.provide(r, "", false, pickedFile(5_242_881)))
        assertEquals(1, bridge.sent.size)
    }

    @Test fun `a file is sealed off the main thread, with the state saying so, and nothing is left showing after`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        val seen = ArrayList<SendProgress?>()
        signer.asking = { seen += c.ui.value.progress }
        assertTrue(c.provide(r, "", false, pickedFile(200_000)))
        assertEquals("Waiting for your fingerprint", seen.single()?.what)
        assertFalse(seen.single()!!.cancellable)
        assertNull(c.ui.value.progress)
        assertFalse(c.ui.value.busy)
    }

    @Test fun `cancelling a send stops it, sends nothing and leaves the request and the file`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        val waiting = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        signer.asking = { waiting.complete(Unit); never.await() }
        val f = pickedFile(100_000)
        val job = async(Dispatchers.Default) { c.provide(r, "", false, f) }
        waiting.await()
        job.cancelAndJoin()
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
        assertEquals("Cancelled: nothing was sent.", c.ui.value.message)
        assertFalse(c.ui.value.busy)
        assertNull(c.ui.value.progress)
        assertEquals(1, c.ui.value.pending.size)
        // Still there to send again.
        assertTrue(f.isFile)
    }

    @Test fun `a bridge that took the file earlier but now says nothing is not sent one`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        c.setFileLimit(FileLimits.of(false, null))
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        assertTrue(bridge.sent.isEmpty())
        assertNotNull(c.ui.value.message)
    }

    // ---- Remove, leaving, and the bytes being sealed ----

    @Test fun `a remove in the middle of sealing sends nothing, and the bytes are wiped only once the send has stopped`() = runBlocking {
        val gate = GateDispatcher()
        val c = SecretsController("b1", bridge, signer, FileStore(), now = { 1_000_000L }, work = gate).also { it.setFileLimit(FileLimits.of(true, 5_242_880)) }
        val r = fileRequest()
        c.onPending(listOf(r))
        val f = pickedFile(100_000)
        val before = f.bytes!!.copyOf()
        val job = async(Dispatchers.Default) { c.provide(r, "", false, f) }
        gate.asked.await()
        // Remove: cancel the send, wait for it, then wipe. The wipe asked for here must not touch what is being sealed.
        f.wipe()
        assertArrayEquals(before, f.bytes)
        job.cancel()
        gate.open()
        job.join()
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
        assertFalse(f.isFile)
    }

    @Test fun `a wipe waits for a send that holds the bytes, and happens when it lets go`() {
        val f = pickedFile(10)
        val held = f.claim()!!
        f.wipe()
        assertTrue(held.any { it != 0.toByte() })
        assertTrue(f.isFile)
        f.release()
        assertFalse(f.isFile)
        assertTrue(held.all { it == 0.toByte() })
        // Nothing holds it: a wipe is at once.
        val g = pickedFile(10)
        g.wipe()
        assertFalse(g.isFile)
        assertNull(g.claim())
    }

    @Test fun `bytes that changed after they were read are not sent`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        val f = pickedFile(1_000)
        f.bytes!![5] = (f.bytes!![5] + 1).toByte()
        assertFalse(f.intact())
        assertFalse(c.provide(r, "", false, f))
        assertEquals(FILE_CHANGED, c.ui.value.message)
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
    }

    @Test fun `a request that lapsed is not sent a file`() = runBlocking {
        val c = SecretsController("b1", bridge, signer, FileStore(), now = { 3_000_000L }).also { it.setFileLimit(FileLimits.of(true, null)) }
        val r = fileRequest()
        assertFalse(c.provide(r, "", false, pickedFile(10)))
        assertTrue(bridge.sent.isEmpty())
    }

    // ---- time to upload, and an answer that does not come ----

    @Test fun `a big file gets time to upload, a small value the usual wait`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "", false, pickedFile(5_242_880)))
        assertTrue(bridge.lastTimeout > 60_000)
        assertTrue(bridge.lastTimeout <= 600_000)
        assertEquals(15_000L, FileLimits.answerTimeoutMs(0))
        assertTrue(FileLimits.answerTimeoutMs(14_000_000, 45_000) > 200_000)
        assertEquals(600_000L, FileLimits.answerTimeoutMs(Long.MAX_VALUE / 100_000))
    }

    @Test fun `no answer in time says the file may have arrived, and the card settles as sent when the bridge drops the request`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        bridge.onAsk = { throw BridgeTimeout() }
        val f = pickedFile(1_000)
        assertFalse(c.provide(r, "", false, f))
        assertEquals(MAYBE_ARRIVED, c.ui.value.message)
        assertTrue(r.id in c.ui.value.unsure)
        assertTrue(c.ui.value.message!!.contains("may have arrived"))
        // Not offered again while it may be there.
        bridge.onAsk = {}
        assertFalse(c.provide(r, "", false, pickedFile(10)))
        assertTrue(bridge.sent.isEmpty())
        // The request leaves the list: it stays "may have arrived", never "sent" (the bridge also drops what expired or was answered elsewhere).
        c.onPending(emptyList())
        assertEquals("may have arrived", c.ui.value.history.first().outcome)
    }

    @Test fun `a reconnect that empties the list and lists the request again still offers no second send`() = runBlocking {
        val c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        bridge.onAsk = { throw BridgeTimeout() }
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        c.onPending(emptyList())
        c.onPending(listOf(r))
        assertTrue(r.id in c.ui.value.unsure)
        bridge.onAsk = {}
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        assertTrue(c.ui.value.message!!.contains("already sent"))
        assertTrue(bridge.sent.isEmpty())
        // Only once the request is gone for good (it lapsed) is it forgotten.
        val later = SecretsController("b1", bridge, signer, FileStore(), now = { 3_000_000L })
        assertTrue(later.ui.value.unsure.isEmpty())
    }

    @Test fun `a list update that comes before the lost answer is still may have arrived, and one before the answer is sent`() = runBlocking {
        var c = controller(true, 5_242_880)
        val r = fileRequest()
        c.onPending(listOf(r))
        // The bridge shortened its list, then the answer was lost.
        bridge.onAsk = { c.onPending(emptyList()); throw BridgeTimeout() }
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        assertEquals("may have arrived", c.ui.value.history.first().outcome)
        // The list shortened first and the ok then came: sent.
        c = controller(true, 5_242_880)
        c.onPending(listOf(r))
        bridge.onAsk = { c.onPending(emptyList()) }
        assertTrue(c.provide(r, "", false, pickedFile(100)))
        assertEquals("sent", c.ui.value.history.first().outcome)
        assertEquals(1, c.ui.value.history.count { it.id == r.id })
        assertTrue(c.ui.value.unsure.isEmpty())
    }

    @Test fun `a send refused after it was marked in flight is not unknown, and retry is open`() = runBlocking {
        val refusing = object : Link {
            var refuse = true
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok { if (refuse) throw BridgeError("Not connected to the bridge."); return Msg.Ok(1, false) }
        }
        val c = SecretsController("b1", refusing, signer, FileStore(), now = { 1_000_000L })
        val r = fileRequest()
        c.onPending(listOf(r))
        assertFalse(c.provide(r, "v"))
        assertTrue(c.ui.value.unsure.isEmpty())
        refusing.refuse = false
        assertTrue(c.provide(r, "v"))
    }

    @Test fun `an unknown send that then expires is still may have arrived, not sent and not expired`() = runBlocking {
        var clock = 1_000_000L
        val c = SecretsController("b1", bridge, signer, FileStore(), now = { clock }).also { it.setFileLimit(FileLimits.of(true, null)) }
        val r = fileRequest()
        c.onPending(listOf(r))
        bridge.onAsk = { throw BridgeTimeout() }
        assertFalse(c.provide(r, "", false, pickedFile(100)))
        clock = 3_000_000L
        c.onPending(emptyList())
        assertEquals("may have arrived", c.ui.value.history.first().outcome)
    }

    @Test fun `a typed value handed over with no answer is unknown too, and is not offered again`() = runBlocking {
        val c = controller(false, null)
        val r = fileRequest()
        c.onPending(listOf(r))
        val flaky = object : Link {
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok = throw BridgeTimeout()
        }
        val c2 = SecretsController("b1", flaky, signer, FileStore(), now = { 1_000_000L })
        c2.onPending(listOf(r))
        assertFalse(c2.provide(r, "a-made-up-value"))
        assertEquals(MAYBE_ARRIVED_VALUE, c2.ui.value.message)
        assertTrue(r.id in c2.ui.value.unsure)
        assertFalse(c2.provide(r, "a-made-up-value"))
        assertTrue(c2.ui.value.message!!.contains("already sent"))
        c2.onPending(emptyList())
        assertEquals("may have arrived", c2.ui.value.history.first().outcome)
    }

    @Test fun `the other ends are kept apart, and a send that failed before it left is not unknown`() = runBlocking {
        assertEquals(SendEnd.Unknown, SendEnd.gone(true, true))
        assertEquals(SendEnd.Unknown, SendEnd.gone(true, false))
        assertEquals(SendEnd.Expired, SendEnd.gone(false, true))
        assertEquals(SendEnd.Elsewhere, SendEnd.gone(false, false))
        assertEquals("sent", SendEnd.Sent.word)
        // A bridge that answers with an error got the message and refused it: not sent, and retry is open.
        val refusing = object : Link {
            override suspend fun call(type: String, fields: JSONObject): Msg.Ok = throw BridgeError("The bridge said no.")
        }
        val c = SecretsController("b1", refusing, signer, FileStore(), now = { 1_000_000L })
        val r = fileRequest()
        c.onPending(listOf(r))
        assertFalse(c.provide(r, "v"))
        assertTrue(c.ui.value.unsure.isEmpty())
        assertEquals("The bridge said no.", c.ui.value.message)
        // An answer the request's list drops without a send: expired or answered elsewhere, from the clock.
        c.onPending(emptyList())
        assertEquals("answered elsewhere", c.ui.value.history.first().outcome)
    }

    // ---- what a connection says about a message already handed over ----

    private class FakeSocket(val accept: Boolean = true) : okhttp3.WebSocket {
        override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
        override fun queueSize() = 0L
        override fun send(text: String) = accept
        override fun send(bytes: okio.ByteString) = accept
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {}
    }

    @Test fun `a connection that drops after the message was handed over is unknown, a refusal is an error, and a send that never left is neither`() = runBlocking {
        val calls = Calls()
        // Dropped after the send: the fate is unknown.
        val dropped = async(Dispatchers.Default) { try { askOver(calls, { FakeSocket() }, "secrets.provide", JSONObject()); "answered" } catch (e: BridgeTimeout) { "unknown" } catch (e: BridgeError) { "error" } }
        while (calls.waiting() == 0) kotlinx.coroutines.delay(5)
        calls.failAll("The connection to the bridge closed.")
        assertEquals("unknown", dropped.await())
        // The bridge answered with an error: it got the message and said no.
        val refused = async(Dispatchers.Default) { try { askOver(calls, { FakeSocket() }, "secrets.provide", JSONObject()); "answered" } catch (e: BridgeTimeout) { "unknown" } catch (e: BridgeError) { "error" } }
        while (calls.waiting() == 0) kotlinx.coroutines.delay(5)
        calls.offer(Msg.Error(calls.lastId(), "That request isn't waiting."))
        assertEquals("error", refused.await())
        // Never handed to the connection: plainly not sent.
        val notSent = try { askOver(calls, { FakeSocket(accept = false) }, "secrets.provide", JSONObject()); "answered" } catch (e: BridgeTimeout) { "unknown" } catch (e: BridgeError) { "error" }
        assertEquals("error", notSent)
        // And a timeout after the send is unknown.
        val late = try { askOver(calls, { FakeSocket() }, "secrets.provide", JSONObject(), timeoutMs = 50); "answered" } catch (e: BridgeTimeout) { "unknown" } catch (e: BridgeError) { "error" }
        assertEquals("unknown", late)
    }

    @Test fun `dropping a file cancels the send and wipes it at once, with no card left to wait on`() = runBlocking {
        val f = pickedFile(100)
        val held = f.claim()!!
        val job = kotlinx.coroutines.Job()
        dropFile(job, f)
        assertTrue(job.isCancelled)
        // The send still holds it: nothing is zeroed under it, and it goes the moment the send lets go.
        assertTrue(held.any { it != 0.toByte() })
        f.release()
        assertFalse(f.isFile)
        // Nothing sending: gone at once.
        val g = pickedFile(100)
        dropFile(null, g)
        assertFalse(g.isFile)
    }

    // ---- what the asker wants ----

    @Test fun `an asker that wants a file is read as one, and it stays a hint`() = runBlocking {
        val m = JSONObject("""{"t":"secrets.pending","requests":[
            {"id":"$ASKER_ID","kind":"input","want":"file","name":"APP_KEY","pubkey":"$ASKER_PUB","fingerprint":"$ASKER_PRINT","nonce":"$ASKER_NONCE","expires":2000000},
            {"id":"b","kind":"input","name":"TOKEN","nonce":"n","expires":5},
            {"id":"c","kind":"read","want":"file","ref":"op://x/y","nonce":"n","expires":5}]}""")
        val (wants, plain, read) = parsePendingSecrets(m)
        assertTrue(wants.wantsFile)
        assertFalse(plain.wantsFile)
        // `want` means something only for a typed-input request.
        assertFalse(read.wantsFile)
        // A hint, never a requirement: text still goes through, as a text value.
        val c = controller(true, 5_242_880)
        assertTrue(c.provide(wants, "typed instead"))
        val sent = bridge.sent.single().second
        assertFalse(sent.has("kind"))
        assertEquals("typed instead", String(openFile(Base64.getDecoder().decode(sent.getString("ciphertext"))), Charsets.UTF_8))
    }
}
