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

// The secrets conversation with a fake bridge, a fake key and a fake store: no Android, no Keystore.
// What no test covers: a real Keystore Ed25519 key and a real fingerprint.

private fun pending(id: String = "r1", worktree: String = "acme-web/GH-12-Preview", expires: Long = 2_000_000L) =
    PendingSecret(id, "op://Grove/item/field", "deploy the preview", "n1", expires, "build-box", worktree, "claude", "claude")

private class SecretsBridge : Link {
    val sent = ArrayList<Pair<String, JSONObject>>()
    /** Decisions without a signature are refused, as a bridge that signs every answer does. */
    var wantsSignedDeny = false
    var failWith: String? = null

    override suspend fun call(type: String, fields: JSONObject): Msg.Ok {
        sent += type to fields
        failWith?.let { throw BridgeError(it) }
        if (type == "secrets.decide" && wantsSignedDeny && !fields.has("signature")) throw BridgeError("The signature doesn't match this request.")
        return Msg.Ok(1, false)
    }
}

private class FakeKey(override val supported: Boolean = true, var cancel: Boolean = false) : SecretSigner {
    override val why = if (supported) "" else "Needs Android 13."
    val signed = ArrayList<String>()
    var deleted = false
    override fun publicKey(): ByteArray? = if (supported) ByteArray(32) { it.toByte() } else null
    override suspend fun sign(text: String): ByteArray {
        if (cancel) throw SignerError("Cancelled: nothing was approved.")
        signed += text
        return "sig".toByteArray()
    }
    override fun delete() { deleted = true }
}

private class MemSecrets : SecretStore {
    var device: String? = null
    var history: List<SecretEntry> = emptyList()
    override fun deviceId(bridge: String) = device
    override fun setDeviceId(bridge: String, id: String?) { device = id }
    override fun history(bridge: String) = history
    override fun setHistory(bridge: String, list: List<SecretEntry>) { history = list }
}

class SecretsTest {
    private val bridge = SecretsBridge()
    private val signer = FakeKey()
    private val store = MemSecrets()
    private var clock = 1_000_000L
    private fun controller() = SecretsController("b1", bridge, signer, store, now = { clock }, newDeviceId = { "phone-test" }, label = "Pixel")

    @Test fun `what is signed is what the bridge checks`() {
        // Pinned to the output of grove-bridge's approvalText for the same fields.
        val r = PendingSecret("r1", "op://Grove/item/field", "", "n1", 1764322260000L, "", "", "", "")
        assertEquals("grove-secret-v1\nr1\nop://Grove/item/field\nn1\n1764322260000\napprove\nworktree", approvalText(r, "approve", SecretScope.Worktree))
    }

    @Test fun `a pending list is read, ignoring what it doesn't know and what can't be answered`() {
        val m = JSONObject("""{"t":"secrets.pending","requests":[
            {"id":"a","ref":"op://Grove/x/y","reason":"why","nonce":"n","expires":5,"machine":"m","worktree":"r/f","agent":"claude","command":"claude","later":1},
            {"ref":"no id","expires":5},{"id":"b","ref":"no expiry"}]}""")
        val list = parsePendingSecrets(m)
        assertEquals(listOf("a"), list.map { it.id })
        assertEquals("r/f", list[0].worktree)
        assertTrue(parsePendingSecrets(JSONObject("""{"t":"secrets.pending"}""")).isEmpty())
    }

    @Test fun `time left counts down and says expired`() {
        assertEquals("1:05 left", secretTimeLeft(65_000, 0))
        assertEquals("Expired", secretTimeLeft(1_000, 1_000))
    }

    @Test fun `pairing registers the public key with the code and remembers the device`() = runBlocking {
        val c = controller()
        c.register(" 04817362 ")
        val (type, f) = bridge.sent.single()
        assertEquals("secrets.register", type)
        assertEquals("04817362", f.getString("code"))
        assertEquals("phone-test", f.getString("device"))
        assertEquals(Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }), f.getString("publicKey"))
        assertTrue(c.ui.value.registered)
        assertEquals("phone-test", store.device)
    }

    @Test fun `a refused pairing says why and registers nothing`() = runBlocking {
        bridge.failWith = "That pairing code isn't valid. Ask the bridge's machine for a new one."
        val c = controller()
        c.register("1")
        assertFalse(c.ui.value.registered)
        assertNull(store.device)
        assertEquals(bridge.failWith, c.ui.value.message)
    }

    @Test fun `a phone that can't hold the key says so and asks nothing of the bridge`() = runBlocking {
        val c = SecretsController("b1", bridge, FakeKey(supported = false), store)
        assertFalse(c.ui.value.supported)
        c.register("12345678")
        assertTrue(bridge.sent.isEmpty())
        assertEquals("Needs Android 13.", c.ui.value.message)
    }

    @Test fun `approving signs the request and sends the signature with the scope`() = runBlocking {
        store.device = "phone-test"
        val c = controller()
        val r = pending()
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Worktree)
        assertEquals(listOf(approvalText(r, "approve", SecretScope.Worktree)), signer.signed)
        val f = bridge.sent.single().second
        assertEquals("secrets.decide", bridge.sent.single().first)
        assertEquals("approve", f.getString("decision"))
        assertEquals("worktree", f.getString("scope"))
        assertEquals("phone-test", f.getString("device"))
        assertEquals(Base64.getEncoder().encodeToString("sig".toByteArray()), f.getString("signature"))
        assertTrue(c.ui.value.pending.isEmpty())
        assertEquals("approved", c.ui.value.history.single().outcome)
    }

    @Test fun `a request with no worktree is approved for once only`() = runBlocking {
        store.device = "phone-test"
        val c = controller()
        val r = pending(worktree = "")
        c.approve(r, SecretScope.Worktree)
        assertEquals("once", bridge.sent.single().second.getString("scope"))
    }

    @Test fun `cancelling the fingerprint approves nothing`() = runBlocking {
        store.device = "phone-test"
        signer.cancel = true
        val c = controller()
        val r = pending()
        c.onPending(listOf(r))
        c.approve(r, SecretScope.Once)
        assertTrue(bridge.sent.isEmpty())
        assertEquals(1, c.ui.value.pending.size)
        assertEquals("Cancelled: nothing was approved.", c.ui.value.message)
        assertTrue(c.ui.value.history.isEmpty())
    }

    @Test fun `a lapsed request is not approved or sent`() = runBlocking {
        store.device = "phone-test"
        val c = controller()
        c.approve(pending(expires = clock), SecretScope.Once)
        assertTrue(bridge.sent.isEmpty())
        assertTrue(signer.signed.isEmpty())
        assertEquals("That request has lapsed.", c.ui.value.message)
    }

    @Test fun `an unpaired phone is told to pair and signs nothing`() = runBlocking {
        val c = controller()
        c.approve(pending(), SecretScope.Once)
        assertTrue(signer.signed.isEmpty())
        assertTrue(c.ui.value.message!!.contains("Pair this phone first"))
    }

    @Test fun `denying needs no fingerprint`() = runBlocking {
        store.device = "phone-test"
        val c = controller()
        val r = pending()
        c.onPending(listOf(r))
        c.deny(r)
        assertTrue(signer.signed.isEmpty())
        val f = bridge.sent.single().second
        assertEquals("deny", f.getString("decision"))
        assertFalse(f.has("signature"))
        assertEquals("denied", c.ui.value.history.single().outcome)
        assertTrue(c.ui.value.pending.isEmpty())
    }

    @Test fun `a bridge that wants every answer signed gets a signed denial`() = runBlocking {
        store.device = "phone-test"
        bridge.wantsSignedDeny = true
        val c = controller()
        val r = pending()
        c.deny(r)
        assertEquals(listOf(approvalText(r, "deny", SecretScope.Once)), signer.signed)
        assertEquals(2, bridge.sent.size)
        assertTrue(bridge.sent[1].second.has("signature"))
        assertEquals("denied", c.ui.value.history.single().outcome)
    }

    @Test fun `a request that leaves the list unanswered is recorded as expired or answered elsewhere`() {
        val c = controller()
        c.onPending(listOf(pending("a", expires = 1_500_000), pending("b", expires = 9_000_000)))
        clock = 2_000_000
        c.onPending(emptyList())
        val ended = c.ui.value.history.associate { it.id to it.outcome }
        assertEquals("expired", ended["a"])
        assertEquals("answered elsewhere", ended["b"])
        assertEquals(ended.keys, store.history.map { it.id }.toSet())
    }

    @Test fun `revoking deletes the key and forgets the device`() {
        store.device = "phone-test"
        val c = controller()
        assertTrue(c.ui.value.registered)
        c.revoke()
        assertTrue(signer.deleted)
        assertNull(store.device)
        assertFalse(c.ui.value.registered)
    }

    @Test fun `history keeps the newest first, one per request, and is capped`() {
        var list = emptyList<SecretEntry>()
        for (i in 1..60) list = SecretHistory.add(list, SecretEntry("r$i", "ref", "", "", "", "approved", "once", i.toLong()))
        assertEquals(SecretHistory.KEEP, list.size)
        assertEquals("r60", list.first().id)
        list = SecretHistory.add(list, SecretEntry("r60", "ref", "", "", "", "denied", "", 99))
        assertEquals(SecretHistory.KEEP, list.size)
        assertEquals("denied", list.first().outcome)
        assertEquals(list, SecretHistory.decode(SecretHistory.encode(list)))
        assertTrue(SecretHistory.decode("not json").isEmpty())
    }

    @Test fun `the Ed25519 key is the 32 bytes after the SPKI prefix`() {
        val prefix = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
        val raw = ByteArray(32) { (it + 1).toByte() }
        assertEquals(raw.toList(), rawEd25519(prefix + raw)?.toList())
        assertNull(rawEd25519(ByteArray(44)))
        assertNotNull(rawEd25519(prefix + raw))
    }

    @Test fun `a secrets pending frame parses as a message`() {
        val m = parseMessage("""{"t":"secrets.pending","requests":[{"id":"a","ref":"op://Grove/x/y","nonce":"n","expires":5}]}""")
        assertEquals(listOf("a"), (m as Msg.SecretsPending).requests.map { it.id })
    }

    // Approvals (`grove approve`): kind "approve", with what and detail, and a ref that is a hash of both.
    private val approveJson = """{"id":"p1","kind":"approve","what":"boot a test kernel","detail":"on the bench board","ref":"approve:HASH","reason":"stage 1 bring-up","nonce":"n1","expires":2000000,"machine":"m","worktree":"r/f","agent":"claude","command":"grove approve"}"""
    private val approveHash = java.security.MessageDigest.getInstance("SHA-256").digest("boot a test kernel\non the bench board".toByteArray()).joinToString("") { "%02x".format(it) }
    private fun approval(json: String = approveJson.replace("HASH", approveHash)) = parsePendingSecret(JSONObject(json))!!

    @Test fun `an approval request is read with what and detail, and its ref is the hash of both`() {
        val r = approval()
        assertTrue(r.isApprove)
        assertEquals("boot a test kernel", r.what)
        assertEquals("on the bench board", r.detail)
        assertEquals("boot a test kernel", r.title)
        assertEquals("approve:$approveHash", approveRef(r.what, r.detail))
        assertTrue(approveRefMatches(r))
    }

    @Test fun `an approval is signed once, over the ref the card's text hashes to`() = runBlocking {
        val c = controller().also { store.device = "phone-test" }
        val r = approval()
        c.approve(r, SecretScope.Worktree)
        assertEquals("grove-secret-v1\np1\napprove:$approveHash\nn1\n2000000\napprove\nonce", signer.signed.single())
        val (type, f) = bridge.sent.single()
        assertEquals("secrets.decide", type)
        assertEquals("once", f.getString("scope"))
        assertEquals("approve", f.getString("decision"))
    }

    @Test fun `a tampered what or detail is refused, and nothing is signed or sent`() = runBlocking {
        for (json in listOf(
            approveJson.replace("HASH", approveHash).replace("boot a test kernel", "flash the firmware"),
            approveJson.replace("HASH", approveHash).replace("on the bench board", "on every board"),
            approveJson.replace("HASH", approveHash.uppercase()),
            approveJson.replace("approve:HASH", ""),
        )) {
            val c = controller().also { store.device = "phone-test" }
            val r = approval(json)
            assertFalse(approveRefMatches(r))
            c.approve(r, SecretScope.Once)
            assertTrue(signer.signed.isEmpty())
            assertTrue(bridge.sent.isEmpty())
            assertTrue(c.ui.value.message!!.contains("doesn't match"))
        }
    }

    @Test fun `an approval can still be denied when its text doesn't match`() = runBlocking {
        val c = controller().also { store.device = "phone-test" }
        c.deny(approval(approveJson.replace("HASH", "0")))
        assertEquals("deny", bridge.sent.single().second.getString("decision"))
    }

    @Test fun `an approval's history line says what was approved`() = runBlocking {
        val c = controller().also { store.device = "phone-test" }
        c.approve(approval(), SecretScope.Once)
        assertEquals("boot a test kernel", c.ui.value.history.single().ref)
        assertEquals("approved", c.ui.value.history.single().outcome)
    }

    @Test fun `the ref is fixed, not recomputed the way production does`() {
        // Expected values from `printf '<what>\n<detail>' | sha256sum`, computed outside this code.
        assertEquals("approve:9e51146e2169a626a360597d210a893f20f8f492ac107e6c66778970883b6225", approveRef("boot a test kernel", "on the bench board"))
        // Non-ASCII text and a multi-line detail: UTF-8 bytes, newlines kept as they are.
        assertEquals("approve:6f0a36291dd9a300f6ccc0ff314cd0d067647f12d4979a30da643fa843d164d1", approveRef("flash the firmware: caf\u00e9 \u2713", "line one\nline two"))
        // No detail: the separator is still there.
        assertEquals("approve:73cb3858a687a8494ca3323053016282f3dad39d42cf62ca4e79dda2aac7d9ac", approveRef("x", ""))
    }

    // A browser's passkey registration (`kind: "pair"`): the same ref as an approval, over a three-line detail ending in the match code.
    private val pairDetail = "Browser: Firefox on Linux\nPasskey name: desk\nMatch code: 3F9A-0C1D"
    private val pairRef = "approve:cc06ce5c9719034ce767696a4045b9fa4e4750eeade5040b04972648b4743581"
    private fun pairJson(detail: String = pairDetail, ref: String = pairRef, what: String = "register a browser passkey") =
        JSONObject().put("id", "q1").put("kind", "pair").put("what", what).put("detail", detail).put("ref", ref).put("nonce", "n2").put("expires", 2000000).put("machine", "m").put("worktree", "").put("agent", "").put("command", "")

    @Test fun `a pair request shows the browser, the name and the match code, each as the page claims`() {
        val r = parsePendingSecret(pairJson())!!
        assertTrue(r.isPair)
        assertFalse(r.isApprove)
        assertEquals("register a browser passkey", r.title)
        assertEquals(PairDetail("Firefox on Linux", "desk", "3F9A-0C1D"), r.pairDetail)
        assertTrue(approveRefMatches(r))
    }

    @Test fun `its ref is fixed, computed outside this code`() {
        assertEquals(pairRef, approveRef("register a browser passkey", pairDetail))
    }

    @Test fun `a pair request is signed once, with no scope choice, over the ref`() = runBlocking {
        val c = controller().also { store.device = "phone-test" }
        c.approve(parsePendingSecret(pairJson())!!, SecretScope.Worktree)
        assertEquals("grove-secret-v1\nq1\n$pairRef\nn2\n2000000\napprove\nonce", signer.signed.single())
        val (type, f) = bridge.sent.single()
        assertEquals("secrets.decide", type)
        assertEquals("once", f.getString("scope"))
    }

    @Test fun `a pair request whose text or code was changed is not signed, but can be denied`() = runBlocking {
        for (json in listOf(
            pairJson(detail = pairDetail.replace("3F9A-0C1D", "0000-0000")),
            pairJson(detail = pairDetail.replace("desk", "other")),
        )) {
            val c = controller().also { store.device = "phone-test" }
            val r = parsePendingSecret(json)!!
            assertTrue(r.isPair)
            assertFalse(approveRefMatches(r))
            c.approve(r, SecretScope.Once)
            assertTrue(signer.signed.isEmpty())
            assertTrue(bridge.sent.isEmpty())
        }
        val c = controller().also { store.device = "phone-test" }
        c.deny(parsePendingSecret(pairJson(detail = "x"))!!)
        assertEquals("deny", bridge.sent.single().second.getString("decision"))
    }

    // The card says "Register a browser passkey" only when every line the ref hashes is the registration format.
    // `kind` isn't signed, so anything else sent as `pair` must show as the ordinary approval, with all its text.
    private fun relabeled(what: String = "register a browser passkey", detail: String = pairDetail) =
        parsePendingSecret(pairJson(detail = detail, what = what, ref = approveRef(what, detail)))!!

    @Test fun `another operation relabeled as pair is not a pair card and shows all its signed text`() {
        val r = relabeled(what = "flash the firmware", detail = pairDetail)
        assertFalse(r.isPair)
        assertNull(r.pairDetail)
        assertTrue(r.isApprove)
        assertEquals("flash the firmware", r.title)
        assertEquals(pairDetail, r.detail)
        assertTrue(approveRefMatches(r))
    }

    @Test fun `a pair request with any extra or reordered detail is not a pair card`() {
        for (detail in listOf(
            "$pairDetail\nAlso: erase the boot partition",
            "Also: erase the boot partition\n$pairDetail",
            "Match code: 3F9A-0C1D\nBrowser: Firefox on Linux\nPasskey name: desk",
            "Browser: Firefox on Linux\nPasskey name: desk\nMatch code: nope",
            "Browser: Firefox on Linux\nMatch code: 3F9A-0C1D",
            "$pairDetail\n",
            "Browser: Firefox\nflash the firmware\nPasskey name: desk\nMatch code: 3F9A-0C1D",
            "Browser: Firefox\u2028Also: this\nPasskey name: desk\nMatch code: 3F9A-0C1D",
        )) {
            val r = relabeled(detail = detail)
            assertFalse(detail, r.isPair)
            assertTrue(detail, r.isApprove)
            assertEquals(detail, r.detail)
        }
        assertFalse(relabeled(what = "register a browser passkey ").isPair)
        assertFalse(relabeled(what = "Register a browser passkey").isPair)
    }

    @Test fun `the exact registration format is a pair card`() {
        assertTrue(relabeled().isPair)
        assertFalse(relabeled().isApprove)
    }
}
