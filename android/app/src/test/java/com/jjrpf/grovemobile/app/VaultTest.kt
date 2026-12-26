package com.jjrpf.grovemobile.app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import kotlinx.coroutines.async
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

// The vault conversation with a fake bridge that plays the vault's side (it holds each request's one-time
// key and opens what the phone sealed), a fake Keystore key and a fake device key. Every value is made up.
// The seal is also checked byte for byte against vectors made by grove-bridge's own seal code.
// What no test covers: a real Keystore wrap and a real fingerprint.

private val b64e = Base64.getEncoder()
private val b64d = Base64.getDecoder()

private const val FAKE_UNSEAL_KEY = "fakeFakeFakeFakeFakeFakeFakeFakeFakeFake00=="

private class FakeVaultBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    var installed = true
    var setup = true
    var noVault = false
    var together = false
    var reveal = false
    /** A bridge that remembers files: `files`, and its own limit when it tells one. */
    var files = false
    var fileMax: Long? = null
    /** What the last `vault.unseal` was given to wait for it, and what to do when asked (play a bridge that does not answer in time). */
    var lastTimeout = 0L
    var onUnseal: suspend () -> Unit = {}
    /** The same for the vault's first, small request: a timeout there means nothing was handed over. */
    var onRequest: suspend () -> Unit = {}
    /** A stored name that holds a file, for a reveal. */
    var fileNames = mutableMapOf<String, String>()
    /** What each stored name holds, for a reveal (made-up values). */
    val values = mutableMapOf("API_TOKEN" to "made-up-value-1")
    var noProvided = false
    /** What the bridge handed its asker in the last together-unseal. */
    var provided: JSONObject? = null
    var denyUnseal: String? = null
    var names = mutableListOf("API_TOKEN")
    /** What the bridge opened in the last unseal: what the phone sealed to it. */
    var openedKey: String? = null
    var openedValue: String? = null
    var signatureOk = true
    var wrongKey = false
    var clock = 1_000_000L
    var tamperFingerprint = false
    /** Offer the hybrid seal: each request gets a second (ML-KEM) key, as a bridge with grove-vault-v2 does. */
    var hybrid = false
    /** What the second key is made of, to play a bridge that offers one that is the wrong length or not a key. */
    var kemOffer: ((KemPair) -> String)? = null
    val kems = HashMap<String, KemPair>()
    var counter = 0
    val requests = HashMap<String, Triple<PendingSecret, ByteArray, ByteArray>>()

    fun newRequest(op: String, name: String): PendingSecret {
        val (sk, pk) = newX25519()
        val id = "req-${++counter}"
        val fp = if (tamperFingerprint) "0000-0000-0000-0000" else inputFingerprint(pk)
        var r = PendingSecret(id, "", "", "nonce-$id", clock + 300_000, "build-box", "", "", "", "vault", name, "", "", fp, op, b64e.encodeToString(pk))
        if (hybrid) {
            val kem = newKem768()
            kems[id] = kem
            r = r.copy(vaultKey2 = kemOffer?.invoke(kem) ?: b64e.encodeToString(kem.publicRaw))
        }
        requests[id] = Triple(r, sk, pk)
        return r
    }

    /** A desktop browser's enroll request: its one-time key R is `recipient`, and the request is registered under R's pair so the fake can open what is sealed to it. */
    fun newEnroll(detail: String = "Browser: Firefox on Linux\nPasskey name: desk"): Pair<PendingSecret, ByteArray> {
        val (sk, pk) = newX25519()
        val id = "req-${++counter}"
        val (_, bridgeKey) = newX25519()
        var r = PendingSecret(id, "", "", "nonce-$id", clock + 300_000, "build-box", "", "", "", "vault", "", "", "", inputFingerprint(bridgeKey), "enroll", b64e.encodeToString(bridgeKey), detail = detail, recipient = b64e.encodeToString(pk))
        if (hybrid) {
            val kem = newKem768()
            kems[id] = kem
            r = r.copy(recipient2 = kemOffer?.invoke(kem) ?: b64e.encodeToString(kem.publicRaw))
        }
        requests[id] = Triple(r, sk, pk)
        return r to pk
    }

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        return Msg.Ok(1, false)
    }

    override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
        sent += type to fields
        if (type == "vault.unseal") { lastTimeout = timeoutMs; onUnseal() }
        if (noVault) throw BridgeError("unknown message vault.status")
        return when (type) {
            "vault.status" -> Msg.VaultStatus(1, installed, setup, together, reveal, files, fileMax)
            "vault.request" -> { onRequest(); Msg.VaultRequested(2, newRequest(fields.getString("op"), fields.optString("name", ""))) }
            "vault.unseal" -> unseal(fields)
            else -> throw BridgeError("unknown message $type")
        }
    }

    private fun unseal(f: JSONObject): Msg {
        denyUnseal?.let { return Msg.VaultResult(3, f.getString("request"), "", false, "", emptyList(), "", it) }
        val (r, sk, pk) = requests[f.getString("request")] ?: throw BridgeError("That request isn't waiting.")
        val key = if (f.has("key")) b64d.decode(f.getString("key")) else null
        val value = if (f.has("value")) b64d.decode(f.getString("value")) else null
        val recipient = f.optString("recipient", "")
        val recipient2 = f.optString("recipient2", "")
        // As the bridge: `seal` picks the v2 text and boxes, and only a request that offered a second key may name it.
        val v2 = f.has("seal")
        if (v2 && (f.getString("seal") != VAULT_VERSION_V2 || (if (r.op == "enroll") r.recipient2 else r.vaultKey2).isEmpty())) throw BridgeError("That request didn't offer that seal.")
        if (recipient2.isNotEmpty() && recipient.isEmpty()) throw BridgeError("recipient2 is given with a recipient.")
        if (r.op == "enroll" && (recipient != r.recipient || recipient2 != r.recipient2)) throw BridgeError("The recipient isn't the key this request was made for.")
        // The signature text is what the bridge would rebuild from the request itself.
        val expected = vaultText(r, key, value, recipient, if (v2) VAULT_VERSION_V2 else VAULT_VERSION, recipient2, f.optString("filename", "").ifEmpty { null })
        lastSigned = expected
        lastFields = f
        if (!signatureOk) throw BridgeError("The signature doesn't match this request.")
        val kem = kems[r.id]
        fun open(box: ByteArray) = (if (v2) openHybrid(VAULT_VERSION_V2, box, sk, pk, kem!!.privateKey, kem.publicRaw, r.id, r.nonce) else openVault(box, sk, pk, r.id, r.nonce))?.toString(Charsets.UTF_8)
        openedKey = key?.let { open(it) }
        openedValue = value?.let { open(it) }
        if (key != null && openedKey == null) throw BridgeError("The key couldn't be opened.")
        if (r.op == "reveal" && (key == null || recipient.isEmpty())) throw BridgeError("A reveal takes key, recipient.")
        val input = f.optJSONObject("input")
        if (input != null && !together) throw BridgeError("unknown field input")
        if (input != null) provided = input
        // What goes back to the phone's one-time keys is hybrid only when the phone gave `recipient2` (and says `seal` so).
        fun toPhone(plain: ByteArray): Pair<String, String> =
            if (recipient2.isNotEmpty()) b64e.encodeToString(sealVaultV2(plain, b64d.decode(recipient), b64d.decode(recipient2), r.id, r.nonce)) to VAULT_VERSION_V2
            else b64e.encodeToString(sealVault(plain, b64d.decode(recipient), r.id, r.nonce)) to ""
        if (wrongKey) return Msg.VaultResult(3, r.id, r.op, false, "", emptyList(), "", "The vault wouldn't unseal with that key.")
        return when (r.op) {
            "setup" -> toPhone(FAKE_UNSEAL_KEY.toByteArray()).let { (box, seal) -> Msg.VaultResult(3, r.id, r.op, true, "", emptyList(), box, "", seal = seal) }
            "list" -> Msg.VaultResult(3, r.id, r.op, true, "", names.toList(), "", "")
            "reveal" -> {
                val v = values[r.name] ?: return Msg.VaultResult(3, r.id, r.op, false, "", emptyList(), "", "The vault has no secret called ${r.name}.")
                toPhone(v.toByteArray()).let { (box, seal) -> Msg.VaultResult(3, r.id, r.op, true, r.name, emptyList(), "", "", value = box, seal = seal, kind = if (r.name in fileNames) "file" else "", filename = fileNames[r.name].orEmpty()) }
            }
            "store" -> { names.add(r.name); values[r.name] = openedValue.orEmpty(); Msg.VaultResult(3, r.id, r.op, true, r.name, emptyList(), "", "", provided = input != null && !noProvided) }
            "forget" -> { names.remove(r.name); Msg.VaultResult(3, r.id, r.op, true, r.name, emptyList(), "", "") }
            else -> Msg.VaultResult(3, r.id, r.op, true, r.name, emptyList(), "", "")
        }
    }

    var lastSigned: String = ""
    var lastFields: JSONObject? = null
}

private class VaultFakeSigner : SecretSigner {
    override val supported = true
    override val why = ""
    val signed = ArrayList<String>()
    var cancel = false
    /** Each is one prompt on a real phone. */
    var approvals = 0
    override fun publicKey(): ByteArray? = ByteArray(32) { it.toByte() }
    override suspend fun approveVault(): OneSignature {
        if (cancel) throw SignerError("Cancelled: nothing was approved.")
        approvals++
        return OneSignature { signed += it; "sig".toByteArray() }
    }
    override suspend fun sign(text: String): ByteArray {
        if (cancel) throw SignerError("Cancelled: nothing was approved.")
        signed += text
        return "sig".toByteArray()
    }
    override fun delete() {}
}

private class FakeHolder : VaultKeyHolder {
    override val supported = true
    override val why = ""
    var kept: ByteArray? = null
    var opens = 0
    var cancel = false
    var failSave = false
    override fun has() = kept != null
    override suspend fun save(key: ByteArray) {
        if (failSave) throw SignerError("Cancelled.")
        kept = key.copyOf()
    }
    override suspend fun open(): ByteArray {
        if (cancel) throw SignerError("Cancelled: nothing was unsealed.")
        opens++
        return kept?.copyOf() ?: throw SignerError("No key.")
    }
    override fun forget() { kept = null }
}

private class VaultMem : SecretStore {
    var device: String? = "phone-test"
    var history: List<SecretEntry> = emptyList()
    override fun deviceId(bridge: String) = device
    override fun setDeviceId(bridge: String, id: String?) { device = id }
    override fun history(bridge: String) = history
    override fun setHistory(bridge: String, list: List<SecretEntry>) { history = list }
}

class VaultTest {
    private val bridge = FakeVaultBridge()
    private val signer = VaultFakeSigner()
    private val holder = FakeHolder()
    private val mem = VaultMem()
    private fun vault(work: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default) = VaultController("b1", bridge, signer, holder, mem, now = { bridge.clock }, work = work)
    private fun secrets(v: VaultController) = SecretsController("b1", bridge, signer, mem, now = { bridge.clock }, vault = v)
    private fun withKey() = holder.apply { kept = FAKE_UNSEAL_KEY.toByteArray() }
    private fun ready(): VaultController = vault().also { runBlocking { it.refresh() } }

    // ---- the seal, against the bridge's own code ----

    private val vsk = b64d.decode("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=")
    private val vpk = b64d.decode("B6N8vBQgk8i3VdwbEOhstCY3StFqqFPtC9/AsrhtHHw=")

    @Test fun `a vault seal is the bridge's, byte for byte`() {
        val sealed = sealVault("API-token-0123456789-fake".toByteArray(), vpk, "9b3f6c1e-2d4a-4e7b-8c5d-1a0f3e6b7c82", "5e0c7a44-6d1b-4c52-9f3e-2b8a1d7c9e60",
            ephemeral = b64d.decode("ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7fH1+f4CBgoM="), iv = b64d.decode("AQIDBAUGBwgJCgsM"))
        assertEquals("fZwkMWU5glwYluV/KBl3Rnk85gy+461H2p0HuF+lXioBAgMEBQYHCAkKCwzUreSJOQ3WrRIbT3IEGw/tquMskPnHe9DCFcOuzDrfnmxC44nN2A9Kaw==", b64e.encodeToString(sealed))
        assertEquals("API-token-0123456789-fake", openVault(sealed, vsk, vpk, "9b3f6c1e-2d4a-4e7b-8c5d-1a0f3e6b7c82", "5e0c7a44-6d1b-4c52-9f3e-2b8a1d7c9e60")?.toString(Charsets.UTF_8))
    }

    @Test fun `a key the bridge sealed to this phone's one-time key opens, and only for its request`() {
        val rsk = b64d.decode("yMnKy8zNzs/Q0dLT1NXW19jZ2tvc3d7f4OHi4+Tl5uc=")
        val rpk = b64d.decode("TVuribBzPZ2Nzs8E8yHJC3Ybd2WmvbK92/rT56vfH2Y=")
        val sealed = b64d.decode("35alNVSXdGUOPg07M02T7yRD44ch/8yJV9TLLROyNRZxAq93vQSoyJBHeFKJgd3QT4cSKIze/eKgCdV+317mUld29hC5LNHPMl2SY5JIA1+lNq1VyRwHP9gtwkHs3tvLPP82xFK8sHE=")
        val id = "9b3f6c1e-2d4a-4e7b-8c5d-1a0f3e6b7c82"
        val nonce = "5e0c7a44-6d1b-4c52-9f3e-2b8a1d7c9e60"
        assertEquals(FAKE_UNSEAL_KEY, openVault(sealed, rsk, rpk, id, nonce)?.toString(Charsets.UTF_8))
        assertNull(openVault(sealed, rsk, rpk, "another", nonce))
        assertNull(openVault(sealed, rsk, rpk, id, "another"))
        assertNull(openVault(sealed.copyOf().also { it[60] = (it[60] + 1).toByte() }, rsk, rpk, id, nonce))
    }

    @Test fun `the signed text is the bridge's vaultText`() {
        val r = PendingSecret("9b3f6c1e-2d4a-4e7b-8c5d-1a0f3e6b7c82", "", "", "5e0c7a44-6d1b-4c52-9f3e-2b8a1d7c9e60", 1797270000000, "", "", "", "", "vault", "API_TOKEN", "", "", "AAA8-FFF7-03B5-0B22", "store", b64e.encodeToString(vpk))
        assertEquals("AAA8-FFF7-03B5-0B22", inputFingerprint(vpk))
        // The hashes of two made-up ciphertexts: 32 bytes of 0xaa and of 0xbb are not what is hashed, so check the shape.
        val text = vaultText(r, ByteArray(3) { 1 }, ByteArray(3) { 2 }, "")
        val lines = text.split("\n")
        assertEquals(listOf("grove-vault-v1", r.id, "store", "API_TOKEN", r.nonce, "1797270000000", "AAA8-FFF7-03B5-0B22"), lines.take(7))
        assertEquals(hex(sha256(ByteArray(3) { 1 })), lines[7])
        assertEquals(hex(sha256(ByteArray(3) { 2 })), lines[8])
        assertEquals("", lines[9])
        assertEquals(10, lines.size)
        // Nothing sealed: empty hashes, as the bridge writes them.
        assertEquals("grove-vault-v1\n${r.id}\nstore\nAPI_TOKEN\n${r.nonce}\n1797270000000\nAAA8-FFF7-03B5-0B22\n\n\nREC", vaultText(r, null, null, "REC"))
    }

    // ---- the messages ----

    @Test fun `the vault's messages are read, and answer their request by id`() {
        assertEquals(Msg.VaultStatus(20, true, true), parseMessage("""{"t":"vault.status","id":20,"installed":true,"setup":true}"""))
        val req = parseMessage("""{"t":"vault.requested","id":21,"request":{"id":"r1","kind":"vault","ref":"","op":"store","name":"API_TOKEN","vaultKey":"abc","fingerprint":"A1B2-C3D4-E5F6-0789","reason":"","nonce":"n","expires":1797270000000,"machine":"build-box","worktree":"","agent":"","command":""}}""") as Msg.VaultRequested
        assertEquals("store", req.request?.op)
        assertEquals("abc", req.request?.vaultKey)
        assertTrue(req.request!!.isVault)
        assertEquals("API_TOKEN", req.request!!.title)
        val res = parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"list","ok":true,"names":["A","B"]}""") as Msg.VaultResult
        assertEquals(listOf("A", "B"), res.names)
        assertTrue(res.ok)
        val failed = parseMessage("""{"t":"vault.result","id":23,"request":"r1","op":"read","ok":false,"error":"The vault wouldn't unseal with that key."}""") as Msg.VaultResult
        assertFalse(failed.ok)
        val calls = Calls()
        val (id, answer) = calls.begin()
        assertTrue(calls.offer(Msg.VaultResult(id, "r1", "list", true, "", emptyList(), "", "")))
        assertTrue(answer.isCompleted)
        assertFalse(calls.offer(Msg.VaultStatus(999, true, true)))
    }

    @Test fun `a vault request in the pending list is told apart and an older bridge's requests are unchanged`() {
        val m = JSONObject("""{"requests":[{"id":"a","kind":"vault","op":"read","name":"API_TOKEN","vaultKey":"k","fingerprint":"f","nonce":"n","expires":5},{"id":"b","ref":"op://Grove/i/f","nonce":"n","expires":5}]}""")
        val list = parsePendingSecrets(m)
        assertTrue(list[0].isVault)
        assertEquals("read", list[0].op)
        assertFalse(list[1].isVault)
        assertEquals("read", list[1].kind)
        assertEquals("op://Grove/i/f", list[1].title)
    }

    // ---- status ----

    @Test fun `a bridge without the vault shows nothing of it`() = runBlocking {
        bridge.noVault = true
        val v = vault()
        v.refresh()
        assertFalse(v.ui.value.available)
        assertFalse(v.ui.value.canStore)
        assertEquals(listOf("vault.status"), bridge.sent.map { it.first })
    }

    @Test fun `the vault can remember only when it is set up here and this phone holds the key`() = runBlocking {
        val v = ready()
        assertFalse(v.ui.value.canStore)
        withKey()
        v.refresh()
        assertTrue(v.ui.value.canStore)
        bridge.setup = false
        v.refresh()
        assertFalse(v.ui.value.canStore)
    }

    // ---- setup ----

    @Test fun `setup keeps the key behind the phone's lock and shows it once for the backup`() = runBlocking {
        bridge.setup = false
        val v = ready()
        v.setUp()
        val u = v.ui.value
        assertTrue(u.setup)
        assertTrue(u.hasKey)
        assertEquals(FAKE_UNSEAL_KEY, u.backup)
        assertEquals(FAKE_UNSEAL_KEY, holder.kept?.toString(Charsets.US_ASCII))
        // The setup request carried no key and no value, only the one-time recipient, and was signed.
        val unseal = bridge.sent.last { it.first == "vault.unseal" }.second
        assertTrue(unseal.has("recipient"))
        assertFalse(unseal.has("key"))
        assertFalse(unseal.has("value"))
        assertEquals(1, signer.signed.size)
        assertTrue(signer.signed[0].startsWith("grove-vault-v1\nreq-1\nsetup\n"))
        assertEquals(bridge.lastSigned, signer.signed[0])
        v.dismissBackup()
        assertNull(v.ui.value.backup)
        assertNull(v.ui.value.message?.takeIf { !v.ui.value.ok })
    }

    @Test fun `if the phone can't keep the key it is still shown so it can be saved and restored`() = runBlocking {
        bridge.setup = false
        holder.failSave = true
        val v = ready()
        v.setUp()
        assertEquals(FAKE_UNSEAL_KEY, v.ui.value.backup)
        assertFalse(v.ui.value.hasKey)
        assertTrue(v.ui.value.message!!.contains("Save the key"))
    }

    @Test fun `setup is refused when the vault is missing, already set up, or the phone isn't paired`() = runBlocking {
        bridge.installed = false
        bridge.setup = false
        val v = ready()
        v.setUp()
        assertTrue(v.ui.value.message!!.contains("isn't installed"))
        bridge.installed = true
        bridge.setup = true
        v.refresh()
        v.setUp()
        assertTrue(v.ui.value.message!!.contains("already set up"))
        mem.device = null
        bridge.setup = false
        v.refresh()
        v.setUp()
        assertTrue(v.ui.value.message!!.contains("Pair this phone"))
        assertEquals(0, bridge.sent.count { it.first == "vault.request" })
    }

    // ---- remember, read, list, forget, restore ----

    @Test fun `remember seals the key and the value to the request's key and signs both hashes`() = runBlocking {
        withKey()
        val v = ready()
        v.store("API_TOKEN", "s3cret-fake-value")
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        assertEquals("s3cret-fake-value", bridge.openedValue)
        assertEquals(bridge.lastSigned, signer.signed.single())
        val unseal = bridge.sent.last { it.first == "vault.unseal" }.second
        // Only ciphertext went out.
        assertFalse(unseal.toString().contains("s3cret-fake-value"))
        assertFalse(unseal.toString().contains(FAKE_UNSEAL_KEY))
        assertEquals(1, holder.opens)
        // One prompt: the approval comes first and its fingerprint opens the key.
        assertEquals(1, signer.approvals)
    }

    @Test fun `every vault request asks for one approval, before the key is opened`() = runBlocking {
        withKey()
        bridge.names = mutableListOf("A")
        val v = ready()
        val order = ArrayList<String>()
        val s = object : SecretSigner by signer {
            override suspend fun approveVault(): OneSignature = signer.approveVault().also { order += "approve" }
        }
        val h = object : VaultKeyHolder by holder {
            override suspend fun open(): ByteArray = holder.open().also { order += "open" }
        }
        val c = VaultController("b1", bridge, s, h, mem, now = { bridge.clock }).also { it.refresh() }
        c.store("B", "v")
        c.loadNames()
        c.forget("B")
        assertEquals(List(3) { listOf("approve", "open") }.flatten(), order)
        assertEquals(3, signer.signed.size)
        assertNotNull(v)
    }

    @Test fun `remembering refuses a bad name, an empty value, a missing key or an unpaired phone before anything is asked`() = runBlocking {
        val v = ready()
        for (case in listOf<() -> Unit>({ withKey() }, {})) case()
        val failures = ArrayList<String>()
        suspend fun fails(name: String, value: String) { try { v.store(name, value); failures += "no failure" } catch (e: BridgeError) { failures += e.message.orEmpty() } }
        fails("bad name", "x")
        fails("OK_NAME", "")
        holder.kept = null
        fails("OK_NAME", "x")
        holder.kept = FAKE_UNSEAL_KEY.toByteArray()
        mem.device = null
        fails("OK_NAME", "x")
        assertTrue(failures[0].contains("letters, digits"))
        assertTrue(failures[1].contains("Type or paste"))
        assertTrue(failures[2].contains("restore it"))
        assertTrue(failures[3].contains("Pair this phone"))
        assertEquals(0, bridge.sent.count { it.first == "vault.request" })
    }

    @Test fun `a request whose fingerprint isn't its key's is refused and nothing is sealed`() = runBlocking {
        withKey()
        val v = ready()
        bridge.tamperFingerprint = true
        try { v.store("API_TOKEN", "x"); assertTrue("should have refused", false) } catch (e: BridgeError) { assertTrue(e.message!!.contains("fingerprint")) }
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
        assertEquals(0, holder.opens)
    }

    @Test fun `cancelling the fingerprint seals and sends nothing`() = runBlocking {
        withKey()
        val v = ready()
        holder.cancel = true
        try { v.store("API_TOKEN", "x"); assertTrue(false) } catch (e: BridgeError) { assertTrue(e.message!!.contains("Cancelled")) }
        holder.cancel = false
        signer.cancel = true
        try { v.store("API_TOKEN", "x"); assertTrue(false) } catch (e: BridgeError) { assertTrue(e.message!!.contains("Cancelled")) }
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
    }

    @Test fun `the vault's own refusal is shown as it is`() = runBlocking {
        withKey()
        val v = ready()
        bridge.denyUnseal = "The vault took too long and was stopped."
        try { v.store("API_TOKEN", "x"); assertTrue(false) } catch (e: BridgeError) { assertEquals("The vault took too long and was stopped.", e.message) }
    }

    @Test fun `approving an agent's read unseals for that request and is never a secrets decide`() = runBlocking {
        withKey()
        val v = ready()
        val c = secrets(v)
        val r = bridge.newRequest("read", "API_TOKEN").copy(reason = "deploy", worktree = "acme/GH-1-X")
        c.onPending(listOf(r))
        assertEquals(1, c.ui.value.pending.size)
        c.approve(r, SecretScope.Worktree)
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        assertNull(bridge.openedValue)
        assertEquals(0, bridge.sent.count { it.first == "secrets.decide" })
        assertTrue(c.ui.value.pending.isEmpty())
        val e = c.ui.value.history.single()
        assertEquals("approved", e.outcome)
        assertEquals("vault", e.scope)
        assertEquals("API_TOKEN", e.ref)
        assertEquals("approved, the vault unsealed for this one read", secretOutcomeWords(e))
    }

    // The match code is checked against values computed independently (python3 hashlib: sha256(b"grove-vault-match-v1\n" + raw key), first 12 hex digits, upper case).
    @Test fun `the enroll match code is derived from the recipient key alone, as an independent computation gives it`() {
        assertEquals("0710-056B-F674", enrollMatchCode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="))
        assertEquals("B824-171E-B030", enrollMatchCode("q6urq6urq6urq6urq6urq6urq6urq6urq6urq6urq6s="))
    }

    @Test fun `no code can be derived from a recipient that isn't 32 bytes of base64`() {
        assertNull(enrollMatchCode(""))
        assertNull(enrollMatchCode("not base64!"))
        assertNull(enrollMatchCode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh"))
        assertNull(enrollMatchCode(Base64.getEncoder().encodeToString(ByteArray(33) { 1 })))
    }

    @Test fun `a code or text in the bridge's detail never becomes the card's code`() {
        val (r, _) = bridge.newEnroll(detail = "Browser: X\nPasskey name: a\nMatch code: 1111-2222-3333")
        assertTrue(r.isEnroll)
        assertEquals(enrollMatchCode(r.recipient), r.enrollCode)
        assertFalse(r.enrollCode!!.contains("1111"))
        // With a different key under the same detail, the code follows the key.
        val other = r.copy(recipient = "q6urq6urq6urq6urq6urq6urq6urq6urq6urq6urq6s=")
        assertEquals("B824-171E-B030", other.enrollCode)
    }

    @Test fun `an enroll card is shown only when a code can be derived`() = runBlocking {
        val c = secrets(ready())
        val (good, _) = bridge.newEnroll()
        c.onPending(listOf(good, good.copy(id = "bad1", recipient = ""), good.copy(id = "bad2", recipient = "AAAA")))
        assertEquals(listOf(good.id), c.ui.value.pending.map { it.id })
    }

    @Test fun `approving an enroll seals the vault key to the browser's key, signs the usual text with it, and is never a secrets decide`() = runBlocking {
        withKey()
        val c = secrets(ready())
        val (r, pk) = bridge.newEnroll()
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Worktree)
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        assertNull(bridge.openedValue)
        val f = bridge.sent.last { it.first == "vault.unseal" }.second
        assertEquals(r.id, f.getString("request"))
        assertEquals(b64e.encodeToString(pk), f.getString("recipient"))
        // What the phone signed, not the fake's own expectation: it names the browser's key last.
        assertTrue(signer.signed.last().endsWith("\n" + b64e.encodeToString(pk)))
        assertEquals(bridge.lastSigned, signer.signed.last())
        assertEquals(0, bridge.sent.count { it.first == "secrets.decide" })
        assertTrue(c.ui.value.pending.isEmpty())
        val e = c.ui.value.history.single()
        assertEquals("approved", e.outcome)
        // Not "unsealed for this one read": the browser keeps lasting access, and the history says so.
        assertEquals("approved: a browser can now open the vault without the phone, until it's switched off", secretOutcomeWords(e))
    }

    @Test fun `an enroll with no usable key, a lapsed one, or no key on this phone sends nothing`() = runBlocking {
        val v = ready()
        val c = secrets(v)
        val (r, _) = bridge.newEnroll()
        c.approve(r, SecretScope.Once)
        assertTrue(c.ui.value.message!!.contains("doesn't hold the vault key"))
        withKey()
        c.approve(r.copy(recipient = "AAAA"), SecretScope.Once)
        assertTrue(c.ui.value.message!!.contains("no usable key"))
        bridge.clock += 400_000
        c.approve(r, SecretScope.Once)
        assertTrue(c.ui.value.message!!.contains("lapsed"))
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
    }

    @Test fun `an enroll can be denied like any request`() = runBlocking {
        val c = secrets(ready())
        val (r, _) = bridge.newEnroll()
        c.onPending(listOf(r))
        c.deny(r)
        assertEquals("deny", bridge.sent.single { it.first == "secrets.decide" }.second.getString("decision"))
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
    }

    @Test fun `a lapsed read, or one with no key on this phone, is refused`() = runBlocking {
        val v = ready()
        val c = secrets(v)
        val r = bridge.newRequest("read", "API_TOKEN")
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Once)
        assertTrue(c.ui.value.message!!.contains("doesn't hold the vault key"))
        withKey()
        bridge.clock += 400_000
        c.approve(r, SecretScope.Once)
        assertTrue(c.ui.value.message!!.contains("lapsed"))
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
    }

    @Test fun `a vault read can be denied like any request, and the phone's own vault requests draw no card`() = runBlocking {
        val c = secrets(ready())
        val read = bridge.newRequest("read", "API_TOKEN")
        val own = bridge.newRequest("store", "OTHER")
        c.onPending(listOf(read, own, bridge.newRequest("list", ""), bridge.newRequest("setup", ""), bridge.newRequest("forget", "X")))
        assertEquals(listOf(read.id), c.ui.value.pending.map { it.id })
        c.deny(read)
        val decide = bridge.sent.single { it.first == "secrets.decide" }.second
        assertEquals("deny", decide.getString("decision"))
        assertEquals(read.id, decide.getString("request"))
    }

    @Test fun `listing and forgetting names go through the vault, one approval each`() = runBlocking {
        withKey()
        bridge.names = mutableListOf("ZED", "API_TOKEN")
        val v = ready()
        v.loadNames()
        assertEquals(listOf("API_TOKEN", "ZED"), v.ui.value.names)
        v.forget("ZED")
        assertEquals(listOf("API_TOKEN"), v.ui.value.names)
        assertEquals(listOf("API_TOKEN"), bridge.names)
        assertEquals(2, holder.opens)
        assertEquals(2, signer.signed.size)
        assertEquals(2, signer.approvals)
    }

    @Test fun `remembering adds the name to a list already shown`() = runBlocking {
        withKey()
        val v = ready()
        v.loadNames()
        v.store("NEW_ONE", "v")
        assertEquals(listOf("API_TOKEN", "NEW_ONE"), v.ui.value.names)
    }

    @Test fun `restoring keeps a key only when the vault accepts it`() = runBlocking {
        val v = ready()
        v.restore("short")
        assertFalse(v.ui.value.hasKey)
        assertEquals(0, bridge.sent.count { it.first == "vault.request" })
        bridge.wrongKey = true
        v.restore(" $FAKE_UNSEAL_KEY \n")
        assertFalse(v.ui.value.hasKey)
        assertNull(holder.kept)
        assertEquals("The vault wouldn't unseal with that key.", v.ui.value.message)
        bridge.wrongKey = false
        val ok = v.restore(" $FAKE_UNSEAL_KEY \n")
        assertTrue(ok)
        assertTrue(v.ui.value.hasKey)
        assertEquals(FAKE_UNSEAL_KEY, holder.kept?.toString(Charsets.US_ASCII))
        assertEquals(listOf("API_TOKEN"), v.ui.value.names)
        // The text was trimmed before it was sealed, and the key was never sent as it is.
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
    }

    @Test fun `removing the key leaves the vault alone`() = runBlocking {
        withKey()
        val v = ready()
        v.forgetKey()
        assertFalse(v.ui.value.hasKey)
        assertNull(holder.kept)
        assertEquals(listOf("vault.status"), bridge.sent.map { it.first })
    }

    // ---- the typed-secret card ----

    private fun input() = PendingSecret("in1", "", "needs a token", "n1", 2_000_000L, "build-box", "acme/GH-1-X", "claude", "claude", "input", "API_TOKEN", "API token",
        b64e.encodeToString(vpk), inputFingerprint(vpk))

    @Test fun `ticking remember keeps the value in the vault and still sends it to the agent`() = runBlocking {
        withKey()
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals("s3cret-fake-value", bridge.openedValue)
        val order = bridge.sent.map { it.first }
        assertTrue(order.indexOf("vault.unseal") < order.indexOf("secrets.provide"))
        assertEquals("sent", c.ui.value.history.single().outcome)
        assertEquals("sent, sealed to the agent, and remembered in the vault", secretOutcomeWords(c.ui.value.history.single()))
    }

    // ---- one fingerprint to remember and send ----

    @Test fun `the together text is the bridge's, built from the vault text and the input text`() {
        val vaultPart = "grove-vault-v1\nr1\nstore\nAPI_TOKEN\nn1\n2000000\nAAA8-FFF7-03B5-0B22\nKH\nVH\n"
        val inputPart = "grove-input-v1\nin1\nAPI_TOKEN\nn1\n2000000\nAAA8-FFF7-03B5-0B22\nCH"
        assertEquals("grove-together-v1", TOGETHER_VERSION)
        assertEquals("grove-together-v1\n$vaultPart\n$inputPart", togetherText(vaultPart, inputPart))
    }

    @Test fun `the bridge's together and provided are read, and are false when it doesn't say`() {
        assertEquals(Msg.VaultStatus(20, true, true, true), parseMessage("""{"t":"vault.status","id":20,"installed":true,"setup":true,"together":true}"""))
        assertFalse((parseMessage("""{"t":"vault.status","id":20,"installed":true,"setup":true}""") as Msg.VaultStatus).together)
        assertTrue((parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"store","ok":true,"name":"A","provided":true}""") as Msg.VaultResult).provided)
        assertFalse((parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"store","ok":true,"name":"A"}""") as Msg.VaultResult).provided)
    }

    // ---- a file in the vault: remove mid-seal, time to upload, an answer that doesn't come, a stored file's reveal ----

    private fun pickedVaultFile(n: Int) = PickedSecretFile("cert.pem", n, "", ByteArray(n) { (it * 7 + 3).toByte() })

    @Test fun `a remove in the middle of sealing a stored file sends nothing at all`() = runBlocking {
        withKey()
        bridge.files = true
        val gate = GateDispatcher()
        val v = vault(gate).also { it.refresh() }
        val f = pickedVaultFile(50_000)
        val before = f.bytes!!.copyOf()
        val job = async(kotlinx.coroutines.Dispatchers.Default) { v.save("CERT", "", f) }
        gate.asked.await()
        f.wipe()
        org.junit.Assert.assertArrayEquals(before, f.bytes)
        job.cancel()
        gate.open()
        job.join()
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
        assertTrue(signer.signed.isEmpty())
        assertFalse(f.isFile)
    }

    @Test fun `a stored file is told its size's time, and one that changed after it was read is refused`() = runBlocking {
        withKey()
        bridge.files = true
        bridge.fileMax = 5_242_880
        val v = ready()
        assertTrue(v.save("CERT", "", pickedVaultFile(2_000_000)))
        assertTrue(bridge.lastTimeout > 45_000)
        assertEquals("cert.pem", bridge.lastFields!!.getString("filename"))
        val bad = pickedVaultFile(1_000)
        bad.bytes!![9] = (bad.bytes!![9] + 1).toByte()
        val unsealsBefore = bridge.sent.count { it.first == "vault.unseal" }
        assertFalse(v.save("OTHER", "", bad))
        assertEquals(FILE_CHANGED, v.ui.value.message)
        assertEquals(unsealsBefore, bridge.sent.count { it.first == "vault.unseal" })
    }

    @Test fun `a stored file with no answer in time may be there, and says so rather than failing`() = runBlocking {
        withKey()
        bridge.files = true
        val v = ready()
        bridge.onUnseal = { throw BridgeTimeout() }
        assertFalse(v.save("CERT", "", pickedVaultFile(1_000)))
        assertEquals(MAYBE_STORED, v.ui.value.message)
        assertTrue(v.ui.value.message!!.contains("may have been remembered"))
    }

    @Test fun `together with a file asks for time and says it may have arrived when no answer comes`() = runBlocking {
        withKey()
        bridge.files = true
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        c.setFileLimit(FileLimits.of(true, null))
        bridge.onUnseal = { throw BridgeTimeout() }
        assertFalse(c.provide(r, "", remember = true, file = pickedVaultFile(1_000)))
        assertEquals(MAYBE_ARRIVED, c.ui.value.message)
        assertTrue(r.id in c.ui.value.unsure)
        assertTrue(bridge.lastTimeout > 45_000)
    }

    @Test fun `a file too big for two to share a message is not remembered and sent in one go`() = runBlocking {
        withKey()
        bridge.files = true
        bridge.fileMax = 8_388_608
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        c.setFileLimit(FileLimits.of(true, 8_388_608))
        assertFalse(c.provide(r, "", remember = true, file = PickedSecretFile("big.bin", 6_000_000, "", ByteArray(6_000_000) { 1 })))
        assertTrue(c.ui.value.message!!.contains("too big"))
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" || it.first == "secrets.provide" })
    }

    @Test fun `a timeout in the vault's first request, with together, sent nothing so it is no unknown and a retry works`() = runBlocking {
        withKey()
        bridge.files = true
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        c.setFileLimit(FileLimits.of(true, null))
        bridge.onRequest = { throw BridgeTimeout() }
        assertFalse(c.provide(r, "", remember = true, file = pickedVaultFile(1_000)))
        assertTrue(c.ui.value.message!!.startsWith("Nothing was sent"))
        assertTrue(c.ui.value.unsure.isEmpty())
        assertEquals(0, bridge.sent.count { it.first == "vault.unseal" })
        // Retry with the request answering again: it goes.
        bridge.onRequest = {}
        assertTrue(c.provide(r, "", remember = true, file = pickedVaultFile(1_000)))
        assertEquals("sent", c.ui.value.history.first().outcome)
        // The same for a typed value.
        val r2 = input().copy(id = "in2")
        c.onPending(listOf(r2))
        bridge.onRequest = { throw BridgeTimeout() }
        assertFalse(c.provide(r2, "a-made-up-value", remember = true))
        assertTrue(c.ui.value.unsure.isEmpty())
        bridge.onRequest = {}
        assertTrue(c.provide(r2, "a-made-up-value", remember = true))
    }

    @Test fun `together with a typed value and no answer is unknown, and stays may have arrived`() = runBlocking {
        withKey()
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        bridge.onUnseal = { throw BridgeTimeout() }
        assertFalse(c.provide(r, "a-made-up-value", remember = true))
        assertEquals(MAYBE_ARRIVED_VALUE, c.ui.value.message)
        assertTrue(r.id in c.ui.value.unsure)
        bridge.clock += 400_000
        c.onPending(emptyList())
        assertEquals("may have arrived", c.ui.value.history.first().outcome)
    }

    @Test fun `a vault store with no answer says it may have been remembered, for a value as for a file, and offers no resend to the asker`() = runBlocking {
        withKey()
        bridge.files = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        c.setFileLimit(FileLimits.of(true, null))
        bridge.onUnseal = { throw BridgeTimeout() }
        // Not together: the store alone may have happened, and nothing was handed to the asker.
        assertFalse(c.provide(r, "a-made-up-value", remember = true))
        assertEquals(MAYBE_STORED_VALUE, c.ui.value.message)
        assertTrue(c.ui.value.unsure.isEmpty())
        assertFalse(c.provide(r, "", remember = true, file = pickedVaultFile(100)))
        assertEquals(MAYBE_STORED, c.ui.value.message)
        assertEquals(0, bridge.sent.count { it.first == "secrets.provide" })
    }

    @Test fun `every vault operation has its own words when no answer comes, and only a store speaks of remembering`() {
        val said = VaultOp.values().associateWith { noAnswerWords(it) }
        assertEquals(VaultOp.values().size, said.values.toSet().size)
        for ((op, words) in said) {
            assertTrue("$op: $words", words.startsWith("No answer yet"))
            if (op != VaultOp.Store) {
                assertFalse("$op: $words", words.contains("remembered"))
                assertFalse("$op: $words", words.contains("value"))
            }
        }
        assertTrue(noAnswerWords(VaultOp.Forget).contains("deleted"))
        assertEquals(MAYBE_STORED, noAnswerWords(VaultOp.Store, file = true))
        assertEquals(MAYBE_STORED_VALUE, noAnswerWords(VaultOp.Store))
        assertEquals(MAYBE_ARRIVED, noAnswerWords(VaultOp.Store, file = true, together = true))
        assertEquals(MAYBE_ARRIVED_VALUE, noAnswerWords(VaultOp.Store, together = true))
        // A wire op names its operation; a list is a list (restore says so itself).
        assertEquals(VaultOp.Setup, VaultOp.of("setup"))
        assertEquals(VaultOp.List, VaultOp.of("list"))
        assertEquals(VaultOp.Forget, VaultOp.of("forget"))
    }

    @Test fun `no answer to a forget, a list, a setup, a read, a reveal or a restore never says remembered`() = runBlocking {
        withKey()
        bridge.reveal = true
        bridge.onUnseal = { throw BridgeTimeout() }
        val v = ready()
        v.forget("API_TOKEN")
        assertEquals(noAnswerWords(VaultOp.Forget), v.ui.value.message)
        v.loadNames()
        assertEquals(noAnswerWords(VaultOp.List), v.ui.value.message)
        assertNull(v.reveal("API_TOKEN"))
        assertEquals(noAnswerWords(VaultOp.Reveal), v.ui.value.message)
        v.restore("a-made-up-vault-key-0123456789")
        assertEquals(noAnswerWords(VaultOp.Restore), v.ui.value.message)
        val read = bridge.newRequest("read", "API_TOKEN")
        val e = try { v.approve(read); null } catch (e: BridgeError) { e.message }
        assertEquals(noAnswerWords(VaultOp.Read), e)
        bridge.setup = false
        val fresh = ready()
        fresh.setUp()
        assertEquals(noAnswerWords(VaultOp.Setup), fresh.ui.value.message)
    }

    @Test fun `a stored file's reveal says it is a file, never garbage`() = runBlocking {
        withKey()
        bridge.reveal = true
        bridge.values["CERT"] = "\u0000binary"
        bridge.fileNames["CERT"] = "cert.pem"
        val v = ready()
        assertNull(v.reveal("CERT"))
        assertTrue(v.ui.value.message!!.contains("is a file"))
        assertTrue(v.ui.value.message!!.contains("cert.pem"))
        // Text still shows as it did.
        assertEquals("made-up-value-1", v.reveal("API_TOKEN"))
    }

    @Test fun `with together, remembering and sending asks once and sends one vault unseal that carries the input`() = runBlocking {
        withKey()
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        assertTrue(c.vaultUi.value.together)
        assertTrue(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(1, signer.approvals)
        assertEquals(1, signer.signed.size)
        assertEquals(0, bridge.sent.count { it.first == "secrets.provide" })
        val unseal = bridge.sent.single { it.first == "vault.unseal" }.second
        assertEquals("in1", unseal.getJSONObject("input").getString("request"))
        val ct = b64d.decode(unseal.getJSONObject("input").getString("ciphertext"))
        // The one signature is over the bridge's together text: the vault text and the input text, each as it is alone.
        val sealedKey = b64d.decode(unseal.getString("key"))
        val sealedValue = b64d.decode(unseal.getString("value"))
        val vt = bridge.requests[unseal.getString("request")]!!.first
        assertEquals(togetherText(vaultText(vt, sealedKey, sealedValue, ""), inputText(r, ct)), signer.signed.single())
        assertTrue(signer.signed.single().startsWith("grove-together-v1\ngrove-vault-v1\n"))
        assertTrue(signer.signed.single().contains("\ngrove-input-v1\nin1\nAPI_TOKEN\n"))
        assertEquals("s3cret-fake-value", bridge.openedValue)
        assertEquals("sent", c.ui.value.history.single().outcome)
        assertEquals(0, c.ui.value.pending.size)
    }

    @Test fun `with together a refused unseal sends nothing and says how to send without remembering`() = runBlocking {
        withKey()
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        bridge.denyUnseal = "The vault wouldn't unseal with that key."
        assertFalse(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(0, bridge.sent.count { it.first == "secrets.provide" })
        assertNull(bridge.provided)
        assertTrue(c.ui.value.message!!.startsWith("Nothing was sent:"))
        assertTrue(c.ui.value.message!!.contains("Untick"))
        assertEquals(1, c.ui.value.pending.size)
        assertTrue(c.ui.value.history.isEmpty())
    }

    @Test fun `with together a bridge that stored but didn't hand the value over is not a send`() = runBlocking {
        withKey()
        bridge.together = true
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        bridge.noProvided = true
        assertFalse(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(1, c.ui.value.pending.size)
    }

    @Test fun `without together the two steps are as they were`() = runBlocking {
        withKey()
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        assertFalse(c.vaultUi.value.together)
        assertTrue(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(2, signer.signed.size)
        assertEquals(1, bridge.sent.count { it.first == "secrets.provide" })
        assertFalse(bridge.sent.single { it.first == "vault.unseal" }.second.has("input"))
    }

    @Test fun `without the tick nothing touches the vault`() = runBlocking {
        withKey()
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "s3cret-fake-value"))
        assertEquals(0, bridge.sent.count { it.first.startsWith("vault.") && it.first != "vault.status" })
        assertEquals(0, holder.opens)
        assertEquals("sent, sealed to the agent", secretOutcomeWords(c.ui.value.history.single()))
    }

    @Test fun `if remembering fails nothing is sent to the agent, and the message says how to send without`() = runBlocking {
        withKey()
        val c = secrets(ready())
        val r = input()
        c.onPending(listOf(r))
        bridge.denyUnseal = "The vault wouldn't unseal with that key."
        assertFalse(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(0, bridge.sent.count { it.first == "secrets.provide" })
        assertTrue(c.ui.value.message!!.startsWith("Nothing was sent:"))
        assertTrue(c.ui.value.message!!.contains("Untick"))
        assertFalse(c.ui.value.message!!.contains("s3cret-fake-value"))
        assertEquals(1, c.ui.value.pending.size)
    }

    @Test fun `no value or key ever reaches the state or the history`() = runBlocking {
        withKey()
        val v = ready()
        val c = secrets(v)
        val r = input()
        c.onPending(listOf(r))
        c.provide(r, "s3cret-fake-value", remember = true)
        v.loadNames()
        val seen = listOf(c.ui.value.toString(), v.ui.value.toString(), SecretHistory.encode(c.ui.value.history))
        seen.forEach { assertFalse(it.contains("s3cret-fake-value")); assertFalse(it.contains(FAKE_UNSEAL_KEY)) }
        assertNotNull(c.ui.value.history.firstOrNull())
    }

    @Test fun `the vault key bytes are wiped after use`() = runBlocking {
        withKey()
        val v = ready()
        val seen = ArrayList<ByteArray>()
        val spy = object : VaultKeyHolder by holder {
            override suspend fun open(): ByteArray = holder.open().also { seen += it }
        }
        VaultController("b1", bridge, signer, spy, mem, now = { bridge.clock }).also { it.refresh() }.store("A", "v")
        assertEquals(1, seen.size)
        assertArrayEquals(ByteArray(FAKE_UNSEAL_KEY.length), seen[0])
        assertNotNull(v)
    }

    // ---- the Vault page ----

    @Test fun `reveal and the sealed value are read from the bridge, and absent means off`() {
        assertEquals(Msg.VaultStatus(20, true, true, true, true), parseMessage("""{"t":"vault.status","id":20,"installed":true,"setup":true,"together":true,"reveal":true}"""))
        assertFalse((parseMessage("""{"t":"vault.status","id":20,"installed":true,"setup":true}""") as Msg.VaultStatus).reveal)
        val res = parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"reveal","ok":true,"name":"API_TOKEN","value":"c2VhbGVk"}""") as Msg.VaultResult
        assertEquals("c2VhbGVk", res.value)
        assertEquals("", (parseMessage("""{"t":"vault.result","id":22,"request":"r1","op":"list","ok":true,"names":[]}""") as Msg.VaultResult).value)
    }

    @Test fun `a name is an environment variable's, not starting with a digit`() {
        assertTrue(validVaultName("API_TOKEN"))
        assertTrue(validVaultName("_x1"))
        assertFalse(validVaultName("1ABC"))
        assertFalse(validVaultName("has space"))
        assertFalse(validVaultName(""))
        assertFalse(validVaultName("A".repeat(65)))
        assertTrue(validVaultName("A".repeat(64)))
        assertEquals("Type a name.", vaultNameProblem(""))
        assertTrue(vaultNameProblem("1ABC")!!.contains("not starting with a digit"))
        assertNull(vaultNameProblem("API_TOKEN"))
        assertTrue(vaultReplaces("A", listOf("A", "B")))
        assertFalse(vaultReplaces("C", listOf("A", "B")))
        assertFalse(vaultReplaces("C", null))
    }

    @Test fun `the page's state and offers follow the bridge and this phone`() = runBlocking {
        bridge.noVault = true
        val v = vault()
        v.refresh()
        assertEquals(VaultPageState.NoVault, vaultPageState(v.ui.value))
        assertFalse(vaultOffers(v.ui.value).list)
        bridge.noVault = false
        bridge.installed = false
        v.refresh()
        assertEquals(VaultPageState.NotInstalled, vaultPageState(v.ui.value))
        bridge.installed = true
        bridge.setup = false
        v.refresh()
        assertEquals(VaultPageState.NotSetUp, vaultPageState(v.ui.value))
        bridge.setup = true
        v.refresh()
        assertEquals(VaultPageState.NoKey, vaultPageState(v.ui.value))
        assertFalse(vaultOffers(v.ui.value).add)
        withKey()
        v.refresh()
        assertEquals(VaultPageState.Ready, vaultPageState(v.ui.value))
        // An older bridge: list, add, replace and delete, with a note that viewing needs a newer one.
        val old = vaultOffers(v.ui.value)
        assertTrue(old.list && old.add && old.edit && old.delete)
        assertFalse(old.view)
        assertEquals(VAULT_VIEW_NEEDS_NEWER, old.note)
        bridge.reveal = true
        v.refresh()
        val new = vaultOffers(v.ui.value)
        assertTrue(new.view)
        assertNull(new.note)
        assertEquals(VaultPageState.Unsupported, vaultPageState(VaultUi(available = true, supported = false)))
    }

    @Test fun `reveal asks once, seals the answer to a one-time key and returns the value without keeping it`() = runBlocking {
        withKey()
        bridge.reveal = true
        val v = ready()
        val value = v.reveal("API_TOKEN")
        assertEquals("made-up-value-1", value)
        assertEquals(1, signer.approvals)
        assertEquals(1, holder.opens)
        val unseal = bridge.sent.last { it.first == "vault.unseal" }.second
        assertTrue(unseal.has("recipient"))
        assertTrue(unseal.has("key"))
        assertFalse(unseal.has("value"))
        // The signed text carries the key and the recipient, as the bridge rebuilds it.
        assertEquals(bridge.lastSigned, signer.signed.last())
        assertNull(v.ui.value.message)
        assertFalse(v.ui.value.toString().contains("made-up-value-1"))
        assertFalse(v.ui.value.names.orEmpty().contains("made-up-value-1"))
    }

    @Test fun `reveal is refused before anything is asked without reveal on the bridge, a key, or a good name`() = runBlocking {
        withKey()
        val v = ready()
        assertNull(v.reveal("API_TOKEN"))
        assertTrue(v.ui.value.message!!.contains("newer bridge"))
        bridge.reveal = true
        v.refresh()
        assertNull(v.reveal("bad name"))
        holder.kept = null
        assertNull(v.reveal("API_TOKEN"))
        assertTrue(v.ui.value.message!!.contains("restore it"))
        assertEquals(0, bridge.sent.count { it.first == "vault.request" })
    }

    @Test fun `a cancelled fingerprint or an unknown name reveals nothing and says so`() = runBlocking {
        withKey()
        bridge.reveal = true
        val v = ready()
        signer.cancel = true
        assertNull(v.reveal("API_TOKEN"))
        assertTrue(v.ui.value.message!!.contains("Cancelled"))
        signer.cancel = false
        assertNull(v.reveal("NOT_THERE"))
        assertTrue(v.ui.value.message!!.contains("no secret called"))
        assertFalse(v.ui.value.ok)
    }

    @Test fun `a value sealed to another request's key is not shown`() = runBlocking {
        withKey()
        bridge.reveal = true
        val v = VaultController("b1", object : Link {
            override suspend fun call(type: String, fields: JSONObject) = bridge.call(type, fields)
            override suspend fun ask(type: String, fields: JSONObject, timeoutMs: Long): Msg {
                val m = bridge.ask(type, fields, timeoutMs)
                // Altered in transit: the value no longer opens under this phone's one-time key.
                return if (m is Msg.VaultResult && m.op == "reveal") m.copy(value = b64e.encodeToString(ByteArray(80) { 7 })) else m
            }
        }, signer, holder, mem, now = { bridge.clock })
        v.refresh()
        assertNull(v.reveal("API_TOKEN"))
        assertTrue(v.ui.value.message!!.contains("couldn't be opened"))
    }

    @Test fun `saving adds or replaces a name with one approval and says so`() = runBlocking {
        withKey()
        val v = ready()
        v.loadNames()
        assertTrue(v.save("NEW_NAME", "made-up-value-2"))
        assertEquals("made-up-value-2", bridge.openedValue)
        assertTrue(v.ui.value.names!!.contains("NEW_NAME"))
        assertEquals("Saved NEW_NAME.", v.ui.value.message)
        assertTrue(v.ui.value.ok)
        // The same name again is a store of that name, not a second entry.
        assertTrue(v.save("NEW_NAME", "made-up-value-3"))
        assertEquals(1, v.ui.value.names!!.count { it == "NEW_NAME" })
        assertFalse(v.save("1bad", "x"))
        assertTrue(v.ui.value.message!!.contains("not starting with a digit"))
        assertFalse(v.ui.value.busy)
    }

    @Test fun `the page lists, adds, shows, edits and forgets in one run`() = runBlocking {
        withKey()
        bridge.reveal = true
        val v = ready()
        v.loadNames()
        assertEquals(listOf("API_TOKEN"), v.ui.value.names)
        assertTrue(v.save("API_TOKEN", "made-up-value-4"))
        assertEquals("made-up-value-4", v.reveal("API_TOKEN"))
        assertTrue(v.forget("API_TOKEN"))
        assertEquals(emptyList<String>(), v.ui.value.names)
        // list, store, reveal, forget: one approval each.
        assertEquals(4, signer.approvals)
    }

    // ---- review fixes ----

    @Test fun `leaving the page forgets the names, so the next visit asks for the list again`() = runBlocking {
        withKey()
        val v = ready()
        v.loadNames()
        assertEquals(listOf("API_TOKEN"), v.ui.value.names)
        v.leave()
        assertNull(v.ui.value.names)
        assertNull(v.ui.value.message)
        // Another phone changed the vault meanwhile: the new visit lists what is really there, with its own approval.
        bridge.names = mutableListOf("OTHER_NAME")
        v.loadNames()
        assertEquals(listOf("OTHER_NAME"), v.ui.value.names)
        assertEquals(2, signer.approvals)
    }

    @Test fun `a reply never overwrites what was typed meanwhile, and what was saved is what was sent`() {
        // A value arrives while the field is empty or untouched: it fills it.
        assertEquals(VaultEdit("v1", "v1"), VaultEdit().revealed("v1"))
        assertEquals(VaultEdit("v2", "v2"), VaultEdit("v1", "v1").revealed("v2"))
        // Typed before it arrived: the draft stays, the value is still known.
        assertEquals(VaultEdit("v1", "typed"), VaultEdit().typed("typed").revealed("v1"))
        // Saved A, then typed B before the answer: the value is A, the draft stays B and can still be saved.
        val after = VaultEdit("v1", "A").typed("B").saved("A", view = true)
        assertEquals(VaultEdit("A", "B"), after)
        assertTrue(after.canSave)
        // Saved and not edited since: nothing left to save.
        assertFalse(VaultEdit("v1", "A").saved("A", view = true).canSave)
        // A bridge that can't reveal never learns a value; the field is cleared only if it still holds what was sent.
        assertEquals(VaultEdit(null, ""), VaultEdit(null, "A").saved("A", view = false))
        assertEquals(VaultEdit(null, "B"), VaultEdit(null, "B").saved("A", view = false))
        assertFalse(VaultEdit().canSave)
        assertFalse(VaultEdit("v1", "v1").canSave)
    }

    @Test fun `a copied value is wiped when it is still ours, retried when the clipboard can't be read, and left when it is someone else's`() {
        assertEquals(ClipWipe.Clear, clipWipe("Grove vault value", "Grove vault value"))
        assertEquals(ClipWipe.Retry, clipWipe(null, "Grove vault value"))
        assertEquals(ClipWipe.Drop, clipWipe("Something else", "Grove vault value"))
        assertTrue(VAULT_CLIP_RETRY_SECONDS < VAULT_CLIP_GIVE_UP_SECONDS)
    }

    // ---- the hybrid seal (grove-vault-v2, grove-input-v2): offered by the request, answered in kind ----

    private fun unsealSent() = bridge.sent.filter { it.first == "vault.unseal" }

    @Test fun `hybrid setup hands the bridge a second key, signs the v2 text, and opens the hybrid key it gets back`() = runBlocking {
        bridge.hybrid = true
        bridge.setup = false
        val v = ready()
        v.setUp()
        assertEquals(FAKE_UNSEAL_KEY, v.ui.value.backup)
        assertEquals(FAKE_UNSEAL_KEY, holder.kept?.toString(Charsets.US_ASCII))
        val f = unsealSent().single().second
        // `seal` goes with a setup too, though it seals nothing: the bridge takes the text's version from it.
        assertEquals(VAULT_VERSION_V2, f.getString("seal"))
        assertEquals(KEM_PUBLIC_BYTES, b64d.decode(f.getString("recipient2")).size)
        assertFalse(f.has("key"))
        assertTrue(signer.signed.single().startsWith("grove-vault-v2\nreq-1\nsetup\n"))
        assertTrue(signer.signed.single().endsWith("\nrecipient2\n" + f.getString("recipient2")))
        assertEquals(bridge.lastSigned, signer.signed.single())
    }

    @Test fun `hybrid reveal seals the unseal key to both keys and opens the hybrid value`() = runBlocking {
        withKey()
        bridge.hybrid = true
        bridge.reveal = true
        val v = ready()
        assertEquals("made-up-value-1", v.reveal("API_TOKEN"))
        val f = unsealSent().single().second
        assertEquals(VAULT_VERSION_V2, f.getString("seal"))
        assertTrue(f.has("recipient2"))
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        assertEquals(bridge.lastSigned, signer.signed.last())
        assertTrue(signer.signed.last().startsWith("grove-vault-v2\n"))
    }

    @Test fun `hybrid store and list seal under v2 and carry no recipient`() = runBlocking {
        withKey()
        bridge.hybrid = true
        val v = ready()
        assertTrue(v.save("NEW_TOKEN", "made-up-value-2"))
        val f = unsealSent().single().second
        assertEquals(VAULT_VERSION_V2, f.getString("seal"))
        assertFalse(f.has("recipient2"))
        assertEquals("made-up-value-2", bridge.openedValue)
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        // The value box is long enough to hold the second key's ciphertext.
        assertTrue(b64d.decode(f.getString("value")).size >= 32 + KEM_CIPHERTEXT_BYTES + 12 + 16)
        assertEquals(bridge.lastSigned, signer.signed.single())
    }

    @Test fun `a bridge that doesn't offer a second key is asked as ever, with no seal and no recipient2`() = runBlocking {
        withKey()
        bridge.reveal = true
        val v = ready()
        assertEquals("made-up-value-1", v.reveal("API_TOKEN"))
        val f = unsealSent().single().second
        assertFalse(f.has("seal"))
        assertFalse(f.has("recipient2"))
        assertTrue(signer.signed.last().startsWith("grove-vault-v1\n"))
    }

    @Test fun `hybrid enroll seals to the browser's two keys, repeats its recipient2 and signs it`() = runBlocking {
        withKey()
        bridge.hybrid = true
        val c = secrets(ready())
        val (r, pk) = bridge.newEnroll()
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Worktree)
        val f = unsealSent().single().second
        assertEquals(VAULT_VERSION_V2, f.getString("seal"))
        assertEquals(r.recipient2, f.getString("recipient2"))
        assertEquals(b64e.encodeToString(pk), f.getString("recipient"))
        assertEquals(FAKE_UNSEAL_KEY, bridge.openedKey)
        assertTrue(signer.signed.last().endsWith("\n" + b64e.encodeToString(pk) + "\nrecipient2\n" + r.recipient2))
        assertEquals(bridge.lastSigned, signer.signed.last())
        assertEquals("approved", c.ui.value.history.single().outcome)
    }

    @Test fun `together with a typed value that offered pubkey2 carries the v2 input and signs one together text`() = runBlocking {
        withKey()
        bridge.together = true
        bridge.hybrid = true
        val c = secrets(ready())
        val kem = newKem768()
        val r = input().copy(pubkey2 = b64e.encodeToString(kem.publicRaw))
        c.onPending(listOf(r))
        assertTrue(c.provide(r, "s3cret-fake-value", remember = true))
        assertEquals(0, bridge.sent.count { it.first == "secrets.provide" })
        val unseal = unsealSent().single().second
        val input = unseal.getJSONObject("input")
        assertEquals(INPUT_VERSION_V2, input.getString("seal"))
        val ct = b64d.decode(input.getString("ciphertext"))
        assertEquals("s3cret-fake-value", String(openHybrid(INPUT_VERSION_V2, ct, vsk, vpk, kem.privateKey, kem.publicRaw, "in1", "n1")!!, Charsets.UTF_8))
        val vt = bridge.requests[unseal.getString("request")]!!.first
        val vaultPart = vaultText(vt, b64d.decode(unseal.getString("key")), b64d.decode(unseal.getString("value")), "", VAULT_VERSION_V2, "")
        assertEquals(togetherText(vaultPart, inputText(r, ct)), signer.signed.single())
        assertTrue(signer.signed.single().startsWith("grove-together-v1\ngrove-vault-v2\n"))
        assertTrue(signer.signed.single().contains("\ngrove-input-v2\nin1\nAPI_TOKEN\n"))
        assertEquals(VAULT_VERSION_V2, unseal.getString("seal"))
        assertEquals("s3cret-fake-value", bridge.openedValue)
    }

    @Test fun `a second key of the wrong length is refused and nothing is sent`() = runBlocking {
        withKey()
        bridge.hybrid = true
        bridge.kemOffer = { "AAAA" }
        val v = ready()
        assertFalse(v.save("NEW_TOKEN", "made-up-value-2"))
        assertTrue(unsealSent().isEmpty())
        assertTrue(signer.signed.isEmpty())
        assertNotNull(v.ui.value.message)
    }

    @Test fun `a second key of the right length that isn't a key is refused, not thrown, and nothing is sent`() = runBlocking {
        withKey()
        bridge.hybrid = true
        bridge.kemOffer = { b64e.encodeToString(ByteArray(KEM_PUBLIC_BYTES) { 0xFF.toByte() }) }
        val v = ready()
        assertFalse(v.save("NEW_TOKEN", "made-up-value-2"))
        assertTrue(unsealSent().isEmpty())
        assertNotNull(v.ui.value.message)
    }

    @Test fun `an enroll whose second key is malformed is refused and nothing is sent`() = runBlocking {
        withKey()
        bridge.hybrid = true
        bridge.kemOffer = { "AAAA" }
        val c = secrets(ready())
        val (r, _) = bridge.newEnroll()
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Worktree)
        assertTrue(unsealSent().isEmpty())
        assertTrue(signer.signed.isEmpty())
    }
}
