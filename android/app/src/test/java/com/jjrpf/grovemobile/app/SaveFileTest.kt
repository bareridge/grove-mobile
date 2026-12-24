package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64

// Saving a stored file from the vault to the phone (GH-85): textPreview, incompleteName, saveWords,
// saveBytes cleanup on failure/cancel, and end-to-end VaultController.revealItem + saveFile.

private val b64e = Base64.getEncoder()
private val b64d = Base64.getDecoder()

private const val TEST_VAULT_KEY = "fakeFakeFakeFakeFakeFakeFakeFakeFakeFake00=="

private class FakeSaveSink : SaveSink {
    val out = ByteArrayOutputStream()
    val chunks = ArrayList<Int>()
    @Volatile var committed = false
    @Volatile var aborted = false
    @Volatile var deleted = false
    @Volatile var renamedTo: String? = null
    var commitSize: Long? = null
    var useRecordedSizeOnCommit = true
    var failWriteAtChunk: Int? = null
    var failCommit = false
    var allowDelete = true
    var allowRename = true
    var throwOnDelete = false
    var throwOnRename = false
    var onWrite: (() -> Unit)? = null
    var onCommit: (() -> Unit)? = null

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        val index = chunks.size
        if (failWriteAtChunk == index) throw IOException("Disk full")
        chunks += len
        out.write(bytes, off, len)
        onWrite?.invoke()
    }

    override fun commit(): Long? {
        onCommit?.invoke()
        if (failCommit) throw IOException("Sync failed")
        committed = true
        return if (useRecordedSizeOnCommit) out.size().toLong() else commitSize
    }

    override fun abort() { aborted = true }

    override fun delete(): Boolean {
        if (throwOnDelete) throw IOException("Delete failed")
        if (!allowDelete) return false
        deleted = true
        return true
    }

    override fun rename(to: String): Boolean {
        if (throwOnRename) throw IOException("Rename failed")
        if (!allowRename) return false
        renamedTo = to
        return true
    }
}

private class SaveFileFakeBridge : Link {
    var files = true
    var fileMax: Long? = 5_242_880
    var hybrid = false
    var lastTimeout = 0L
    var onAskUnseal: suspend () -> Unit = {}
    val values = mutableMapOf<String, ByteArray>()
    val fileNames = mutableMapOf<String, String>()
    private var counter = 0
    private val requests = HashMap<String, Triple<PendingSecret, ByteArray, ByteArray>>()
    private val kems = HashMap<String, KemPair>()

    private fun newRequest(op: String, name: String): PendingSecret {
        val (sk, pk) = newX25519()
        val id = "req-${++counter}"
        var r = PendingSecret(id, "", "", "nonce-$id", 2_000_000L, "build-box", "", "", "", "vault", name, "", "", inputFingerprint(pk), op, b64e.encodeToString(pk))
        if (hybrid) {
            val kem = newKem768()
            kems[id] = kem
            r = r.copy(vaultKey2 = b64e.encodeToString(kem.publicRaw))
        }
        requests[id] = Triple(r, sk, pk)
        return r
    }

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok = Msg.Ok(1, false)

    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
        if (type == "vault.unseal") {
            lastTimeout = timeoutMs
            onAskUnseal()
        }
        return when (type) {
            "vault.status" -> Msg.VaultStatus(1, installed = true, setup = true, together = true, reveal = true, files = files, vaultFileMax = fileMax)
            "vault.request" -> Msg.VaultRequested(2, newRequest(fields.getString("op"), fields.optString("name", "")))
            "vault.unseal" -> {
                val (r, sk, pk) = requests[fields.getString("request")] ?: throw BridgeError("That request isn't waiting.")
                val key = b64d.decode(fields.getString("key"))
                val v2 = fields.optString("seal") == VAULT_VERSION_V2
                val kem = kems[r.id]
                val openedKey = if (v2) openHybrid(VAULT_VERSION_V2, key, sk, pk, kem!!.privateKey, kem.publicRaw, r.id, r.nonce) else openVault(key, sk, pk, r.id, r.nonce)
                if (openedKey == null) throw BridgeError("The key couldn't be opened.")
                val raw = values[r.name] ?: return Msg.VaultResult(3, r.id, r.op, false, "", emptyList(), "", "The vault has no secret called ${r.name}.")
                val rec = b64d.decode(fields.getString("recipient"))
                val rec2 = fields.optString("recipient2", "")
                val (box, seal) = if (rec2.isNotEmpty()) b64e.encodeToString(sealVaultV2(raw, rec, b64d.decode(rec2), r.id, r.nonce, maxBytes = FileLimits.CEILING + 1024)) to VAULT_VERSION_V2
                else b64e.encodeToString(sealVault(raw, rec, r.id, r.nonce, maxBytes = FileLimits.CEILING + 1024)) to ""
                val fn = fileNames[r.name]
                Msg.VaultResult(3, r.id, r.op, true, r.name, emptyList(), "", "", value = box, seal = seal, kind = if (fn != null) "file" else "", filename = fn.orEmpty())
            }
            else -> throw BridgeError("unknown message $type")
        }
    }
}

private class SaveFileSigner : SecretSigner {
    override val supported = true
    override val why = ""
    var approvals = 0
    override fun publicKey(): ByteArray? = ByteArray(32) { it.toByte() }
    override suspend fun approveVault(): OneSignature {
        approvals++
        return OneSignature { "sig".toByteArray() }
    }
    override suspend fun sign(text: String): ByteArray = "sig".toByteArray()
    override fun delete() {}
}

private class SaveFileHolder : VaultKeyHolder {
    override val supported = true
    override val why = ""
    var opens = 0
    override fun has() = true
    override suspend fun save(key: ByteArray) {}
    override suspend fun open(): ByteArray {
        opens++
        return TEST_VAULT_KEY.toByteArray()
    }
    override fun forget() {}
}

private class SaveFileStore : SecretStore {
    override fun deviceId(bridge: String) = "phone-test"
    override fun setDeviceId(bridge: String, id: String?) {}
    override fun history(bridge: String) = emptyList<SecretEntry>()
    override fun setHistory(bridge: String, list: List<SecretEntry>) {}
}

class SaveFileTest {
    private val bridge = SaveFileFakeBridge()
    private val signer = SaveFileSigner()
    private val holder = SaveFileHolder()
    private val store = SaveFileStore()

    private fun vault(work: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Default) =
        VaultController("b1", bridge, signer, holder, store, now = { 1_000_000L }, work = work).also { runBlocking { it.refresh() } }

    // ---- textPreview ----

    @Test fun `textPreview accepts valid ASCII and UTF-8 with newlines and tabs`() {
        val sample = "hello\nline2\r\n\tindented ✓ café"
        assertEquals(sample, textPreview(sample.toByteArray(Charsets.UTF_8)))
    }

    @Test fun `textPreview rejects empty, NUL, ISO control bytes, invalid UTF-8 and oversized text`() {
        assertNull(textPreview(ByteArray(0)))
        assertNull(textPreview(byteArrayOf(0x41, 0x00, 0x42)))
        assertNull(textPreview(byteArrayOf(0x41, 0x07, 0x42)))
        assertNull(textPreview(byteArrayOf(0x41, 0x1B, 0x42)))
        assertNull(textPreview(byteArrayOf(0x41, 0x7F, 0x42)))
        // U+0085 (NEL) is an ISO control character in UTF-8 (0xC2 0x85).
        assertNull(textPreview("\u0085".toByteArray(Charsets.UTF_8)))
        // Truncated UTF-8 sequence.
        assertNull(textPreview(byteArrayOf(0x41, 0xC3.toByte())))
        // Boundary: TEXT_PREVIEW_MAX (64 KiB) is shown, one byte over is not.
        val atLimit = ByteArray(TEXT_PREVIEW_MAX) { 'a'.code.toByte() }
        assertNotNull(textPreview(atLimit))
        val overLimit = ByteArray(TEXT_PREVIEW_MAX + 1) { 'a'.code.toByte() }
        assertNull(textPreview(overLimit))
    }

    // ---- Revealed.toString ----

    @Test fun `Revealed toString never leaks secret text or file bytes`() {
        val t = Revealed.Text("super-secret-token")
        assertFalse(t.toString().contains("super-secret-token"))
        val f = PickedSecretFile("cert.pem", 12, "", "PRIVATE-BYTE".toByteArray())
        val rf = Revealed.File(f, "PRIVATE-BYTE")
        assertFalse(rf.toString().contains("PRIVATE-BYTE"))
        assertTrue(rf.toString().contains("cert.pem"))
    }

    // ---- incompleteName and saveWords ----

    @Test fun `incompleteName sanitizes and fits 255 UTF-8 bytes ending in incomplete`() {
        assertEquals("app.p12.incomplete", incompleteName("app.p12"))
        assertEquals("a_b_c.incomplete", incompleteName("a/b\\c"))
        val long = incompleteName("é".repeat(200))
        assertTrue(long.endsWith(INCOMPLETE))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test fun `saveWords formats Saved, Cancelled and Failed with leftover states`() {
        assertEquals("Saved k.p12 (1.0 KB) to the place you chose.", saveWords(SaveEnd.Saved(1024), "k.p12"))
        assertEquals("Cancelled: nothing was saved.", saveWords(SaveEnd.Cancelled(Leftover.Deleted), "k.p12"))
        assertTrue(saveWords(SaveEnd.Cancelled(Leftover.MarkedIncomplete), "k.p12").contains(INCOMPLETE))
        assertTrue(saveWords(SaveEnd.Cancelled(Leftover.Remains), "k.p12").contains("delete it"))
        assertTrue(saveWords(SaveEnd.Failed("Disk full.", Leftover.Deleted), "k.p12").startsWith("Couldn't save k.p12: Disk full."))
        assertTrue(saveWords(SaveEnd.Failed("Disk full.", Leftover.MarkedIncomplete), "k.p12").contains(INCOMPLETE))
        assertTrue(saveWords(SaveEnd.Failed("Disk full.", Leftover.Remains), "k.p12").contains("delete it"))
    }

    // ---- saveBytes ----

    @Test fun `saveBytes writes in 64 KiB chunks, reports progress, commits and releases claim`() = runBlocking {
        val raw = ByteArray(3 * 64 * 1024 + 123) { (it * 13 + 5).toByte() }
        val file = PickedSecretFile("bundle.p12", raw.size, "", raw.copyOf())
        val sink = FakeSaveSink()
        val seen = ArrayList<Float>()
        val end = saveBytes(file, sink) { seen += it }
        assertEquals(SaveEnd.Saved(raw.size.toLong()), end)
        assertTrue(sink.committed)
        assertFalse(sink.aborted)
        assertFalse(sink.deleted)
        assertEquals(listOf(65536, 65536, 65536, 123), sink.chunks)
        assertArrayEquals(raw, sink.out.toByteArray())
        assertEquals(1f, seen.last())
        assertTrue(seen.zipWithNext().all { (a, b) -> a <= b })
        // Claim was released: wipe zeroes immediately.
        file.wipe()
        assertFalse(file.isFile)
    }

    @Test fun `saveBytes accepts null commit size and fails on mismatched commit size`() = runBlocking {
        val file = PickedSecretFile("a.bin", 10, "", ByteArray(10) { 1 })
        val unknownSizeSink = FakeSaveSink().apply { useRecordedSizeOnCommit = false; commitSize = null }
        assertEquals(SaveEnd.Saved(10), saveBytes(file, unknownSizeSink))

        val mismatchSink = FakeSaveSink().apply { useRecordedSizeOnCommit = false; commitSize = 4 }
        val failed = saveBytes(file, mismatchSink) as SaveEnd.Failed
        assertEquals(Leftover.Deleted, failed.left)
        assertTrue(failed.why.contains("were stored"))
        assertTrue(mismatchSink.aborted)
        assertTrue(mismatchSink.deleted)
    }

    @Test fun `saveBytes refuses wiped or tampered file before writing any bytes`() = runBlocking {
        val wiped = PickedSecretFile("a.bin", 8, "", ByteArray(8) { 1 })
        wiped.wipe()
        val sink1 = FakeSaveSink()
        val res1 = saveBytes(wiped, sink1) as SaveEnd.Failed
        assertEquals(Leftover.Deleted, res1.left)
        assertTrue(sink1.chunks.isEmpty())
        assertTrue(sink1.deleted)

        val tampered = PickedSecretFile("a.bin", 8, "", ByteArray(8) { 1 })
        tampered.bytes!![0] = 9
        val sink2 = FakeSaveSink()
        val res2 = saveBytes(tampered, sink2) as SaveEnd.Failed
        assertEquals(Leftover.Deleted, res2.left)
        assertTrue(sink2.chunks.isEmpty())
        assertTrue(sink2.deleted)
    }

    @Test fun `saveBytes cleanup falls back from delete to incomplete rename to remains`() = runBlocking {
        val file = PickedSecretFile("app.p12", 100, "", ByteArray(100) { 3 })

        val deletedSink = FakeSaveSink().apply { failWriteAtChunk = 0 }
        assertEquals(Leftover.Deleted, (saveBytes(file, deletedSink) as SaveEnd.Failed).left)
        assertTrue(deletedSink.aborted && deletedSink.deleted)

        val renamedSink = FakeSaveSink().apply { failCommit = true; allowDelete = false }
        assertEquals(Leftover.MarkedIncomplete, (saveBytes(file, renamedSink) as SaveEnd.Failed).left)
        assertEquals("app.p12.incomplete", renamedSink.renamedTo)

        val remainsSink = FakeSaveSink().apply { failCommit = true; throwOnDelete = true; throwOnRename = true }
        assertEquals(Leftover.Remains, (saveBytes(file, remainsSink) as SaveEnd.Failed).left)
    }

    @Test fun `saveBytes cancellation between chunks or before commit cleans up without committing`() = runBlocking {
        val raw = ByteArray(3 * 64 * 1024) { 7 }
        val file = PickedSecretFile("big.bin", raw.size, "", raw)
        val cancelBetween = kotlinx.coroutines.Job(coroutineContext[kotlinx.coroutines.Job])
        val sink = FakeSaveSink().apply { onWrite = { cancelBetween.cancel() } }
        var end: SaveEnd? = null
        val job = launch(cancelBetween) { end = saveBytes(file, sink) }
        job.join()
        assertEquals(1, sink.chunks.size)
        assertEquals(SaveEnd.Cancelled(Leftover.Deleted), end)
        assertFalse(sink.committed)
        assertTrue(sink.aborted)
        assertTrue(sink.deleted)

        // Cancel right before commit (after last chunk): still does not commit.
        val small = PickedSecretFile("small.bin", 10, "", ByteArray(10) { 2 })
        val cancelBeforeCommit = kotlinx.coroutines.Job(coroutineContext[kotlinx.coroutines.Job])
        val sink2 = FakeSaveSink().apply { onWrite = { cancelBeforeCommit.cancel() } }
        var end2: SaveEnd? = null
        val job2 = launch(cancelBeforeCommit) { end2 = saveBytes(small, sink2) }
        job2.join()
        assertEquals(1, sink2.chunks.size)
        assertEquals(SaveEnd.Cancelled(Leftover.Deleted), end2)
        assertFalse(sink2.committed)
        assertTrue(sink2.deleted)
    }

    @Test fun `wipe during active saveBytes waits until write finishes then zeroes bytes`() = runBlocking {
        val raw = ByteArray(16) { 5 }
        val file = PickedSecretFile("k.bin", raw.size, "", raw)
        val writing = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val sink = FakeSaveSink().apply {
            onWrite = {
                writing.complete(Unit)
                runBlocking { proceed.await() }
            }
        }
        val job = async(Dispatchers.Default) { saveBytes(file, sink) }
        writing.await()
        file.wipe()
        assertTrue(file.isFile)
        assertTrue(raw.any { it == 5.toByte() })
        proceed.complete(Unit)
        assertEquals(SaveEnd.Saved(16), job.await())
        assertFalse(file.isFile)
        assertTrue(raw.all { it == 0.toByte() })
    }

    // ---- Protocol parsing ----

    @Test fun `vault result parses kind and filename and defaults them when absent`() {
        val fileMsg = parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"reveal","ok":true,"name":"CERT","value":"c2VhbGVk","kind":"file","filename":"cert.pem"}""") as Msg.VaultResult
        assertEquals("file", fileMsg.kind)
        assertEquals("cert.pem", fileMsg.filename)

        val textMsg = parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"reveal","ok":true,"name":"TOKEN","value":"c2VhbGVk"}""") as Msg.VaultResult
        assertEquals("", textMsg.kind)
        assertEquals("", textMsg.filename)
    }

    // ---- End-to-end VaultController.revealItem & saveFile ----

    @Test fun `revealItem opens a binary file under one fingerprint for both v1 and v2 without preview`() = runBlocking {
        val raw = byteArrayOf(0x30, 0x82.toByte(), 0x00, 0x05, 0xFF.toByte(), 0x01)
        bridge.values["CERT"] = raw
        bridge.fileNames["CERT"] = "../dir/app\n.p12"

        for (isHybrid in listOf(false, true)) {
            bridge.hybrid = isHybrid
            val beforeApprovals = signer.approvals
            val beforeOpens = holder.opens
            val v = vault()
            val revealed = v.revealItem("CERT") as Revealed.File
            assertEquals(beforeApprovals + 1, signer.approvals)
            assertEquals(beforeOpens + 1, holder.opens)
            assertEquals(".._dir_app_.p12", revealed.file.name)
            assertNull(revealed.shown)
            assertArrayEquals(raw, revealed.file.bytes)
            assertFalse(v.ui.value.toString().contains("app"))
            revealed.file.wipe()
        }
    }

    @Test fun `revealItem shows text preview for small UTF-8 file and hides it for large UTF-8 file`() = runBlocking {
        val smallText = "-----BEGIN KEY-----\nabc\n-----END KEY-----\n"
        bridge.values["SMALL_PEM"] = smallText.toByteArray()
        bridge.fileNames["SMALL_PEM"] = "small.pem"

        val bigText = "A".repeat(TEXT_PREVIEW_MAX + 1)
        bridge.values["BIG_TXT"] = bigText.toByteArray()
        bridge.fileNames["BIG_TXT"] = "big.txt"

        val v = vault()
        val small = v.revealItem("SMALL_PEM") as Revealed.File
        assertEquals(smallText, small.shown)
        assertArrayEquals(smallText.toByteArray(), small.file.bytes)
        small.file.wipe()

        val big = v.revealItem("BIG_TXT") as Revealed.File
        assertNull(big.shown)
        assertArrayEquals(bigText.toByteArray(), big.file.bytes)
        big.file.wipe()
    }

    @Test fun `revealItem returns Revealed Text when bridge omits kind file`() = runBlocking {
        bridge.values["API_TOKEN"] = "plain-secret-value".toByteArray()
        val v = vault()
        val revealed = v.revealItem("API_TOKEN") as Revealed.Text
        assertEquals("plain-secret-value", revealed.value)
    }

    @Test fun `revealItem refuses oversized file and tampered ciphertext`() = runBlocking {
        bridge.values["HUGE"] = ByteArray(FileLimits.CEILING + 1) { 1 }
        bridge.fileNames["HUGE"] = "huge.bin"
        val v = vault()
        assertNull(v.revealItem("HUGE"))
        assertTrue(v.ui.value.message!!.contains("too big"))

        val tamperedBridge = object : Link {
            override suspend fun call(type: String, fields: JSONObject) = bridge.call(type, fields)
            override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
                val m = bridge.ask(type, fields, timeoutMs)
                return if (m is Msg.VaultResult && m.op == "reveal") m.copy(value = b64e.encodeToString(ByteArray(80) { 9 })) else m
            }
        }
        val v2 = VaultController("b1", tamperedBridge, signer, holder, store, now = { 1_000_000L }).also { it.refresh() }
        assertNull(v2.revealItem("HUGE"))
        assertTrue(v2.ui.value.message!!.contains("couldn't be opened"))
    }

    @Test fun `revealItem uses upload-sized timeout and cancels cleanly during ask or work`() = runBlocking {
        val raw = ByteArray(1024) { 4 }
        bridge.values["CERT"] = raw
        bridge.fileNames["CERT"] = "cert.pem"

        val v = vault()
        assertNotNull(v.revealItem("CERT"))
        assertTrue(bridge.lastTimeout > 45_000L)

        // Cancel while waiting on link.ask.
        val asking = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        bridge.onAskUnseal = {
            asking.complete(Unit)
            hold.await()
        }
        val job1 = async(Dispatchers.Default) { v.revealItem("CERT") }
        asking.await()
        assertEquals("Reading CERT", v.ui.value.progress?.what)
        assertTrue(v.ui.value.progress!!.cancellable)
        job1.cancelAndJoin()
        assertFalse(v.ui.value.busy)
        assertNull(v.ui.value.progress)
        assertEquals("Cancelled: nothing was opened.", v.ui.value.message)

        // Cancel while work dispatcher is gated before opening.
        bridge.onAskUnseal = {}
        val gate = GateDispatcher()
        val gatedVault = vault(gate)
        val job2 = async(Dispatchers.Default) { gatedVault.revealItem("CERT") }
        gate.asked.await()
        job2.cancel()
        gate.open()
        job2.join()
        assertFalse(gatedVault.ui.value.busy)
        assertNull(gatedVault.ui.value.progress)
        assertEquals("Cancelled: nothing was opened.", gatedVault.ui.value.message)
    }

    @Test fun `VaultController saveFile saves off main thread, cleans up on pre-work cancel, and leaves file intact on failure`() = runBlocking {
        val raw = ByteArray(200) { 6 }
        val file = PickedSecretFile("cert.pem", raw.size, "", raw)
        val v = vault()

        // Failure leaves file intact for retry.
        val badSink = FakeSaveSink().apply { failWriteAtChunk = 0 }
        val failed = v.saveFile(file, badSink) as SaveEnd.Failed
        assertEquals(Leftover.Deleted, failed.left)
        assertTrue(file.isFile)
        assertFalse(v.ui.value.ok)
        assertFalse(v.ui.value.busy)

        // Retry succeeds.
        val goodSink = FakeSaveSink()
        val saved = v.saveFile(file, goodSink) as SaveEnd.Saved
        assertEquals(200L, saved.bytes)
        assertTrue(v.ui.value.ok)
        assertEquals("Saved cert.pem (200 bytes) to the place you chose.", v.ui.value.message)
        assertNull(v.ui.value.progress)
        assertFalse(v.ui.value.busy)

        // Cancellation before work starts still cleans up the empty document CreateDocument made.
        val gate = GateDispatcher()
        val gatedVault = vault(gate)
        val cancelSink = FakeSaveSink()
        val job = async(Dispatchers.Default) { gatedVault.saveFile(file, cancelSink) }
        gate.asked.await()
        job.cancel()
        gate.open()
        job.join()
        assertTrue(cancelSink.aborted)
        assertTrue(cancelSink.deleted)
        assertEquals("Cancelled: nothing was saved.", gatedVault.ui.value.message)
        assertFalse(gatedVault.ui.value.busy)
        assertNull(gatedVault.ui.value.progress)
    }
}
