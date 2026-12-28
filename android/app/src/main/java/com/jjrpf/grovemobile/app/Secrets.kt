package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

// Approving an agent's secret request from the phone, as docs/bridge-protocol.md ("Secrets" in
// grove-bridge) describes it. Plain Kotlin on org.json, so it is tested on the JVM; the Keystore
// and the biometric prompt are behind [SecretSigner] (SecretKeys.kt). The app never sees a secret:
// it only signs "approve this request" with a key that needs the person's fingerprint (or screen lock).

/** A request waiting for an answer (`PendingRequest`). It never holds a value. */
data class PendingSecret(
    val id: String,
    val ref: String,
    val reason: String,
    val nonce: String,
    val expires: Long,
    val machine: String,
    val worktree: String,
    val agent: String,
    val command: String,
    /** `read` (a 1Password reference to approve) or `input` (a value to type); a bridge that doesn't say sends `read`. */
    val kind: String = "read",
    /** `input` only: the environment variable and what to call it, the asker's X25519 key (base64) and its fingerprint. */
    val name: String = "",
    val label: String = "",
    val pubkey: String = "",
    val fingerprint: String = "",
    /** `vault` only: what is asked (`setup`, `store`, `read`, `list` or `forget`) and the bridge's one-time X25519 key (base64) to seal to. */
    val op: String = "",
    val vaultKey: String = "",
    /** `approve` only: the one line the agent asks to do, and more for the card. They are what [ref] is a hash of. */
    val what: String = "",
    val detail: String = "",
    /** `vault` `enroll` only: the browser's one-time X25519 public key (base64) the unseal key is sealed to. Nothing the bridge says about it is trusted: see [enrollCode]. */
    val recipient: String = "",
    /** The optional ML-KEM-768 encapsulation keys (base64) of the same requests, offered for `grove-input-v2` / `grove-vault-v2`; empty when not offered. */
    val pubkey2: String = "",
    val vaultKey2: String = "",
    val recipient2: String = "",
    /** `input` only: `file` when the asker wants a file (a hint, never a requirement: text may still be sent). */
    val want: String = "",
) {
    val isInput get() = kind == "input"
    /** The asker wants a file, so the card leads with the file picker and typing comes second. */
    val wantsFile get() = isInput && want == "file"
    val isVault get() = kind == "vault"
    /** A desktop browser asks to keep a copy of the vault's key behind one of its passkeys. */
    val isEnroll get() = isVault && op == "enroll"
    /** The code to compare with the desktop page, derived here from [recipient] alone; null when there is no usable key (such a card is not shown). */
    val enrollCode: String? get() = if (isEnroll) enrollMatchCode(recipient) else null
    /** The registration's text, only when this is a `pair` request whose complete [what] and [detail] are exactly the browser-registration format; null otherwise. */
    val pairDetail: PairDetail? get() = if (kind == "pair" && what == PAIR_WHAT) parsePairDetail(detail) else null
    /**
     * A desktop browser asks to register a passkey, and every line the ref hashes is the registration format: only then does the
     * card say so. `kind` isn't part of what is signed, so a `pair` request that is anything else is shown as the ordinary approval below.
     */
    val isPair get() = pairDetail != null
    /** A yes for one step. A `pair` request that isn't the registration format is one too, showing all of its signed text. */
    val isApprove get() = kind == "approve" || (kind == "pair" && !isPair)

    /** What to call the request in a list: the reference, or for an input or the vault the secret's name, for an approval what it asks. */
    val title get() = if (isEnroll) "Vault in a browser" else if (isInput || isVault) name else if (isApprove || isPair) what else ref

    fun lapsed(now: Long) = expires <= now
}

/** How far an approval reaches. */
enum class SecretScope(val wire: String) {
    Once("once"), Worktree("worktree");
}

/** The bridge's own limit for [SecretScope.Worktree] (grove-bridge `GM_SECRETS` grants): said to the person on the picker. */
const val WORKTREE_GRANT_MINUTES = 30

private fun JSONObject.s(k: String): String = if (isNull(k)) "" else optString(k, "")

fun parsePendingSecrets(m: JSONObject): List<PendingSecret> {
    val a = m.optJSONArray("requests") ?: return emptyList()
    return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull(::parsePendingSecret)
}

fun parsePendingSecret(o: JSONObject): PendingSecret? {
    val id = o.s("id").ifEmpty { return null }
    // A request with no expiry can't be answered (it is part of what is signed): leave it out.
    if (o.isNull("expires")) return null
    return PendingSecret(id, o.s("ref"), o.s("reason"), o.s("nonce"), o.optLong("expires", 0L), o.s("machine"), o.s("worktree"), o.s("agent"), o.s("command"),
        o.s("kind").ifEmpty { "read" }, o.s("name"), o.s("label"), o.s("pubkey"), o.s("fingerprint"), o.s("op"), o.s("vaultKey"), o.s("what"), o.s("detail"), o.s("recipient"),
        pubkey2 = o.s("pubkey2"), vaultKey2 = o.s("vaultKey2"), recipient2 = o.s("recipient2"), want = o.s("want"))
}

/**
 * The match code of an `enroll` request, from its `recipient` key alone: SHA-256 over `grove-vault-match-v1`, a line feed and the key's
 * 32 raw bytes, the first 12 hex digits in upper case as `XXXX-XXXX-XXXX`. Null unless [recipient] is base64 of exactly 32 bytes.
 * Never taken from anything else the bridge sends: a bridge that swapped in its own key can't also make this code agree with the page's.
 */
fun enrollMatchCode(recipient: String): String? {
    val raw = try { Base64.getDecoder().decode(recipient) } catch (e: IllegalArgumentException) { return null }
    if (raw.size != 32) return null
    val h = hex(sha256("grove-vault-match-v1\n".toByteArray(Charsets.UTF_8) + raw)).take(12).uppercase()
    return "${h.substring(0, 4)}-${h.substring(4, 8)}-${h.substring(8, 12)}"
}

/** The `ref` an approval request must carry: `approve:` and the lowercase hex SHA-256 of `what`, a newline, `detail`. */
fun approveRef(what: String, detail: String): String =
    "approve:" + java.security.MessageDigest.getInstance("SHA-256").digest((what + "\n" + detail).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** Whether an approval's (or a passkey request's) `ref` is the hash of the text its card shows. A card that shows one thing must not sign another. */
fun approveRefMatches(r: PendingSecret): Boolean = (r.isApprove || r.isPair) && r.ref == approveRef(r.what, r.detail)

/** The `what` of a browser-passkey registration, exactly. */
const val PAIR_WHAT = "register a browser passkey"

/**
 * What a registration's `detail` says, and it says nothing else: `Browser: <browser>`, `Passkey name: <name>` and `Match code: XXXX-XXXX`, on three lines.
 * The browser and name are the asking page's own claims; the match code is what the person compares with their desktop.
 */
data class PairDetail(val browser: String, val passkeyName: String, val matchCode: String)

// No control characters or line separators in the claims, so no line can hide another; nothing is trimmed, so the card shows what is hashed.
private val PAIR_DETAIL = Regex("Browser: ([^\\p{Cntrl}\\u2028\\u2029]*)\\nPasskey name: ([^\\p{Cntrl}\\u2028\\u2029]*)\\nMatch code: ([0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})")

/** The registration's fields, or null unless the whole [detail] is exactly that format. */
fun parsePairDetail(detail: String): PairDetail? =
    PAIR_DETAIL.matchEntire(detail)?.destructured?.let { (browser, name, code) -> PairDetail(browser, name, code) }

/** What a phone signs, byte for byte what the bridge checks: every field that makes an answer this request's. */
fun approvalText(r: PendingSecret, decision: String, scope: SecretScope): String =
    listOf("grove-secret-v1", r.id, r.ref, r.nonce, r.expires.toString(), decision, scope.wire).joinToString("\n")

/** One request this phone saw, and how it ended ([SendEnd.word] for a send: "sent", "may have arrived", "expired", "answered elsewhere"), or "approved" or "denied". */
data class SecretEntry(val id: String, val ref: String, val worktree: String, val agent: String, val machine: String, val outcome: String, val scope: String, val at: Long) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("ref", ref).put("worktree", worktree).put("agent", agent).put("machine", machine).put("outcome", outcome).put("scope", scope).put("at", at)

    companion object {
        fun from(o: JSONObject) = SecretEntry(o.s("id"), o.s("ref"), o.s("worktree"), o.s("agent"), o.s("machine"), o.s("outcome"), o.s("scope"), o.optLong("at", 0L))
    }
}

/** The recent requests and decisions kept on the phone (the bridge keeps its own audit trail, with no values). Newest first. */
object SecretHistory {
    const val KEEP = 50

    fun add(list: List<SecretEntry>, e: SecretEntry): List<SecretEntry> = (listOf(e) + list.filterNot { it.id == e.id }).take(KEEP)

    fun encode(list: List<SecretEntry>): String = JSONArray(list.map { it.toJson() }).toString()

    fun decode(s: String?): List<SecretEntry> = try {
        val a = JSONArray(s ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map(SecretEntry::from).filter { it.id.isNotEmpty() }
    } catch (e: Exception) {
        emptyList()
    }
}

/** Why the key couldn't sign: said in words for a person (cancelled, no biometrics, key lost). */
class SignerError(message: String) : Exception(message)

/** One approved signature: signs one text, once. */
fun interface OneSignature { suspend fun sign(text: String): ByteArray }

/** The phone's key for one bridge. Signing asks the person to authenticate, every time. */
interface SecretSigner {
    /** False when this phone can't hold such a key; [why] says so. */
    val supported: Boolean
    val why: String

    /** The raw 32-byte Ed25519 public key, made on first use; null when there is none and it can't be made. */
    fun publicKey(): ByteArray?

    /** Signs [text] after BiometricPrompt. Throws [SignerError] when the person cancels or the key is gone. */
    suspend fun sign(text: String): ByteArray

    /**
     * Asks the person once for a vault request, before the text to sign is known: a strong biometric only, which
     * also opens the phone's vault key for a few seconds (KeystoreVaultKey), so the request is one fingerprint.
     * The answer signs one text. Throws [SignerError] when the person cancels or the key is gone.
     */
    suspend fun approveVault(): OneSignature = OneSignature { sign(it) }

    /** Deletes the key: nothing can sign with it again. */
    fun delete()
}

/** What the phone remembers about secrets, per bridge. */
interface SecretStore {
    fun deviceId(bridge: String): String?
    fun setDeviceId(bridge: String, id: String?)
    fun history(bridge: String): List<SecretEntry>
    fun setHistory(bridge: String, list: List<SecretEntry>)
}

/** What a card says when a file was handed over and no answer came: it may well have arrived. */
internal const val MAYBE_ARRIVED = "No answer yet. The file may have arrived: check the agent's terminal before sending it again. This card settles by itself if the bridge answers."

/** The same for a typed value. */
internal const val MAYBE_ARRIVED_VALUE = "No answer yet. The value may have arrived: check the agent's terminal before sending it again. This card settles by itself if the bridge answers."

/** What is said when the bytes are not what was read (nothing is sent). */
internal const val FILE_CHANGED = "That file changed while it was being sent: nothing was sent. Choose it again."

/** How a send is going, for the screen: [what] is happening, [fraction] of the sealing done (null when it isn't measured), and whether a cancel still stops it. */
data class SendProgress(val what: String, val fraction: Float?, val cancellable: Boolean)

data class SecretsUi(
    /** This phone is registered with the bridge (it has a device id and a key). */
    val registered: Boolean = false,
    val supported: Boolean = true,
    val unsupportedWhy: String = "",
    val pending: List<PendingSecret> = emptyList(),
    val history: List<SecretEntry> = emptyList(),
    val busy: Boolean = false,
    /** What this bridge takes as a file ([FileLimits.of]): bytes, or 0 when it takes none (a small text file goes as a typed value). */
    val fileLimit: Int = 0,
    /** A file being sealed and sent: shown with a way to cancel while that still stops it. */
    val progress: SendProgress? = null,
    /** Requests whose file was sent but not answered in time: it may have arrived, so the card waits for the bridge to take it off its list instead of offering to send again. */
    val unsure: Set<String> = emptySet(),
    /** The last thing that went wrong, or a short confirmation, in words for a person. */
    val message: String? = null,
)

/**
 * Secrets on one bridge: register this phone's key (`secrets.register`), answer a waiting request
 * (`secrets.decide`), keep a short history. The bridge decides what is valid; this signs and shows
 * what it says. An approval is always signed, so it always asks for the fingerprint; a denial is
 * tried unsigned first (it releases nothing), and signed only when the bridge insists.
 */
class SecretsController(
    private val bridgeId: String,
    private val link: Link,
    private val signer: SecretSigner,
    private val store: SecretStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val newDeviceId: () -> String = { "phone-" + java.util.UUID.randomUUID().toString().take(8) },
    private val label: String = "",
    /** The Grove vault on this bridge, when the app has one: remembers a typed secret, and answers an agent's read of a stored one. */
    val vault: VaultController? = null,
    /** Where a file is sealed: never the main thread. */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {
    private val state = MutableStateFlow(
        SecretsUi(registered = store.deviceId(bridgeId) != null, supported = signer.supported, unsupportedWhy = signer.why, history = store.history(bridgeId)),
    )
    val ui: StateFlow<SecretsUi> = state

    /** The passkeys registered from a desktop browser on this bridge: listed and removed in Settings → Secrets. */
    val passkeys = PasskeysController(link, signer) { state.value.registered }

    /** The vault's own state (nothing drawn while it is off or missing). */
    val vaultUi: StateFlow<VaultUi> get() = vault?.ui ?: NO_VAULT

    /** What this bridge takes as a one-off file, as `secrets.pending` told it ([FileLimits.of]). */
    fun setFileLimit(limit: Int) = update { copy(fileLimit = limit) }

    /** The bridge's list of waiting requests, as it changed. Whatever left it without this phone answering is recorded as it ended. */
    fun onPending(all: List<PendingSecret>) {
        // The vault's setup, store, list and forget are opened by a phone, by hand: no card asks for them. Only an agent's read does.
        // A browser's enrol is shown, but only when a match code can be derived from its key.
        val list = all.filterNot { it.isVault && it.op != "read" && !(it.isEnroll && it.enrollCode != null) }
        val before = state.value.pending
        val gone = before.filter { b -> list.none { it.id == b.id } && state.value.history.none { it.id == b.id } }
        var history = state.value.history
        // A send that was handed over without an answer stays "may have arrived" when its request leaves the list: the bridge also drops expired and answered ones.
        val unsure = state.value.unsure
        gone.forEach { history = SecretHistory.add(history, entry(it, SendEnd.gone(it.id in unsure, it.lapsed(now())).word, "")) }
        if (history !== state.value.history) store.setHistory(bridgeId, history)
        // It stays unknown across a reconnect (which empties the list, and may list the request again), until the request is gone for good: lapsed.
        update { copy(pending = list, history = history, unsure = unsure.filterNot { id -> gone.any { it.id == id && it.lapsed(now()) } }.toSet()) }
    }

    /** Pairs this phone: makes the key (if there is none) and registers its public half with the one-time [code] the bridge's machine printed. */
    suspend fun register(code: String) = if (Shots.refuse()) Unit else guarded {
        if (!signer.supported) throw BridgeError(signer.why)
        val c = code.trim()
        if (c.isEmpty()) throw BridgeError("Enter the pairing code from the bridge's machine (bun run secrets:pair).")
        val key = signer.publicKey() ?: throw BridgeError("This phone couldn't make its key.")
        val device = store.deviceId(bridgeId) ?: newDeviceId()
        link.call("secrets.register", JSONObject().put("code", c).put("device", device).put("name", label).put("publicKey", Base64.getEncoder().encodeToString(key)))
        store.setDeviceId(bridgeId, device)
        update { copy(registered = true, message = "Paired. This phone can now approve requests.") }
    }

    /** Approves [r] with a fingerprint (or the screen lock), for [scope]. */
    suspend fun approve(r: PendingSecret, scope: SecretScope) = guarded {
        if (r.lapsed(now())) throw BridgeError("That request has lapsed.")
        if (r.isVault) {
            // Unsealing the vault is its own signed request, sealed to this request's key; never a `secrets.decide` approval.
            val v = vault ?: throw BridgeError("This phone can't unseal the vault.")
            if (r.isEnroll) v.approveEnroll(r) else v.approve(r)
            // An enroll isn't one read: the browser keeps its own copy of the key, so its history line says that.
            finish(r, "approved", if (r.isEnroll) "enroll" else "vault")
            return@guarded
        }
        val device = store.deviceId(bridgeId) ?: throw BridgeError("Pair this phone first: Settings → Secrets.")
        // An approval is for this one request: nothing about it is remembered per worktree. And what is signed must be what is shown.
        if ((r.isApprove || r.isPair) && !approveRefMatches(r)) throw BridgeError("This request's text doesn't match what it asks to sign, so it was not approved. Deny it.")
        val sc = if (r.worktree.isEmpty() || r.isApprove || r.isPair) SecretScope.Once else scope
        val signature = try { signer.sign(approvalText(r, "approve", sc)) } catch (e: SignerError) { throw BridgeError(e.message ?: "Not approved.") }
        sendDecision(r, device, "approve", sc, Base64.getEncoder().encodeToString(signature))
        finish(r, "approved", sc.wire)
    }

    /** Denies [r]: no fingerprint, as a denial releases nothing. */
    suspend fun deny(r: PendingSecret) = guarded {
        val device = store.deviceId(bridgeId) ?: throw BridgeError("Pair this phone first: Settings → Secrets.")
        try {
            sendDecision(r, device, "deny", SecretScope.Once, null)
        } catch (e: BridgeError) {
            // A bridge that wants every answer signed says so; then the denial asks like an approval would.
            if (!e.message.orEmpty().contains("signature", ignoreCase = true)) throw e
            val signature = try { signer.sign(approvalText(r, "deny", SecretScope.Once)) } catch (s: SignerError) { throw BridgeError(s.message ?: "Not denied.") }
            sendDecision(r, device, "deny", SecretScope.Once, Base64.getEncoder().encodeToString(signature))
        }
        finish(r, "denied", "")
    }

    /**
     * Sends the [value] typed for an `input` request (or, for a bridge that takes files, the bytes of the picked [file]): sealed to the asker's key,
     * signed with a fingerprint, handed to the bridge as ciphertext. Nothing keeps the value; true when it was sent, so the caller
     * clears its field (on a failure the person may try again until the request lapses). A sent file's bytes are wiped.
     *
     * A file is **owned by this send** from the moment it starts to the moment it ends: it claims the bytes, and nothing else reads or wipes them
     * (a wipe asked for meanwhile waits for this to end). It is sealed off the main thread, in pieces, with [SecretsUi.progress]; cancelling the
     * coroutine stops it, until the ciphertext is on its way. Just before it goes, the bytes are checked against the hash taken when the file was read.
     * Hashing, base64 and building the message happen off the main thread too. A message this big gets time to upload (its bar is indeterminate); the request is
     * marked in flight just before the message is handed over, and if no answer comes (a timeout, or a dropped connection) it stays [SendEnd.Unknown]:
     * the card says it may have arrived, offers no second send (also across a reconnect), and history says "may have arrived", never "sent".
     * With [remember] the value is first remembered in the Grove vault, the person's own choice for this one secret;
     * if that fails nothing is sent, so nothing happens that the person didn't tick.
     */
    suspend fun provide(r: PendingSecret, value: String, remember: Boolean = false, file: PickedSecretFile? = null): Boolean {
        var sent = false
        // Marked just before the message is handed to the connection, so a list update that arrives ahead of the answer (or a lost answer) can't be mistaken for "answered elsewhere";
        // cleared when the fate is known: the bridge answered (ok or an error), or the message never left.
        val inFlight = { update { copy(unsure = unsure + r.id) } }
        val settled = { update { copy(unsure = unsure - r.id) } }
        val raw = file?.claim()
        try {
            try {
                guarded {
                    if (!r.isInput) throw BridgeError("That request isn't asking for a typed value.")
                    if (r.lapsed(now())) throw BridgeError("That request has lapsed.")
                    if (r.id in state.value.unsure) throw BridgeError("That was already sent and the bridge hasn't answered yet: it may have arrived.")
                    val device = store.deviceId(bridgeId) ?: throw BridgeError("Pair this phone first: Settings → Secrets.")
                    val limit = if (raw != null) state.value.fileLimit else MAX_INPUT_BYTES
                    if (raw != null && limit <= 0) throw BridgeError("This bridge doesn't take files.")
                    val bytes = raw ?: value.toByteArray(Charsets.UTF_8)
                    if (bytes.isEmpty()) throw BridgeError(if (raw != null) "That file is empty." else "Type or paste the value first.")
                    if (bytes.size > limit) throw BridgeError(if (raw != null) "That file is too big for this bridge (at most ${fileSizeWords(limit)})." else "That value is too long to send (at most $MAX_INPUT_BYTES bytes).")
                    // Remembered and sent in one message, two files must fit the socket's message: a smaller limit than either alone.
                    if (raw != null && remember && vault?.ui?.value?.together == true && bytes.size > FileLimits.TOGETHER_FILE_MAX)
                        throw BridgeError("That file is too big to remember and send in one go (at most ${fileSizeWords(FileLimits.TOGETHER_FILE_MAX)}). Untick \"Remember in Grove vault\" to send it without keeping it.")
                    val fileName = file?.name.orEmpty()
                    val filename = if (raw != null) safeFilename(fileName) else null
                    val key = rawRequesterKey(r.pubkey) ?: throw BridgeError("This request has no usable key to seal to.")
                    // The code the person compares with the agent's terminal must be the key's own, not just what the bridge said.
                    if (!inputFingerprint(key).equals(r.fingerprint, ignoreCase = true)) throw BridgeError("This request's fingerprint doesn't match its key: nothing was sent.")
                    // An asker that offered a second key gets the hybrid seal; a malformed second key is refused, never quietly downgraded.
                    val key2 = if (r.pubkey2.isEmpty()) null else rawKemKey(r.pubkey2) ?: throw BridgeError("This request's post-quantum key isn't usable: nothing was sent.")
                    val sealed = try {
                        if (raw != null) {
                            // Off the main thread, in pieces: the screen keeps drawing, shows how far it is, and a cancel lands between pieces.
                            withContext(work) {
                                val say = SealProgress { done, total -> ensureActive(); setProgress("Sealing $fileName", if (total == 0) null else done.toFloat() / total, true) }
                                val out = if (key2 != null) sealInputV2(bytes, key, key2, r.id, r.nonce, limit, say) else sealInput(bytes, key, r.id, r.nonce, maxBytes = limit, progress = say)
                                if (file?.intact() != true) throw BridgeError(FILE_CHANGED)
                                out
                            }
                        } else {
                            if (key2 != null) sealInputV2(bytes, key, key2, r.id, r.nonce) else sealInput(bytes, key, r.id, r.nonce)
                        }
                    } catch (e: CancellationException) { throw e } catch (e: BridgeError) { throw e } catch (e: Exception) { throw BridgeError("This phone couldn't seal the value.") }
                    if (remember) {
                        val v = vault ?: throw BridgeError("This bridge has no vault.")
                        try {
                            if (v.ui.value.together) {
                                // One fingerprint, one signature, one message: the bridge remembers it and hands it over, or does neither.
                                v.storeAndProvide(r.name, value, r, sealed, file, onSend = inFlight)
                                finish(r, SendEnd.Sent.word, "vault")
                                sent = true
                                return@guarded
                            }
                            v.store(r.name, value, file)
                        } catch (e: SendUnknown) {
                            // Stays marked in flight when it was the one message that also hands the value over (marked just before it went); a store alone sent nothing to the asker.
                            // (A timeout in the vault's first, small request never comes here: nothing was handed over then, and it is retried.)
                            throw BridgeError(e.message.orEmpty())
                        } catch (e: BridgeError) {
                            settled()
                            throw BridgeError("Nothing was sent: ${e.message} Untick \"Remember in Grove vault\" to send it without keeping it.")
                        }
                    }
                    if (raw != null) setProgress("Preparing $fileName", null, false)
                    val signedText = background(raw != null) { inputText(r, sealed, filename = filename) }
                    setProgress("Waiting for your fingerprint", null, false)
                    val signature = try { signer.sign(signedText) } catch (e: SignerError) { throw BridgeError(e.message ?: "Not sent.") }
                    setProgress(if (raw != null) "Sending $fileName" else "Sending the value", null, false)
                    // From here the ciphertext is on its way: a cancel no longer stops it, so the answer is never lost.
                    withContext(NonCancellable) {
                        if (raw == null) {
                            val f = JSONObject().put("request", r.id).put("device", device)
                                .put("ciphertext", Base64.getEncoder().encodeToString(sealed)).put("signature", Base64.getEncoder().encodeToString(signature))
                            if (key2 != null) f.put("seal", INPUT_VERSION_V2)
                            inFlight()
                            try { link.call("secrets.provide", f) } catch (e: BridgeTimeout) { throw BridgeError(MAYBE_ARRIVED_VALUE) } catch (e: BridgeError) { settled(); throw e }
                        } else {
                            withContext(work) {
                                // The last guard: the bytes are still what was read (they were sealed a moment ago, and nothing may have touched them since).
                                if (file?.intact() != true) throw BridgeError(FILE_CHANGED)
                                val f = JSONObject().put("request", r.id).put("device", device)
                                    .put("ciphertext", Base64.getEncoder().encodeToString(sealed)).put("signature", Base64.getEncoder().encodeToString(signature))
                                    .put("kind", "file").put("filename", filename)
                                if (key2 != null) f.put("seal", INPUT_VERSION_V2)
                                val wire = sealed.size * 4L / 3 + 1024
                                inFlight()
                                try {
                                    // The connection says nothing about how much of a message has gone, so this bar is indeterminate, never a made-up percentage.
                                    link.ask("secrets.provide", f, FileLimits.answerTimeoutMs(wire)) as? Msg.Ok ?: throw BridgeError("The bridge answered something unexpected.")
                                } catch (e: BridgeTimeout) {
                                    throw BridgeError(MAYBE_ARRIVED)
                                } catch (e: BridgeError) {
                                    settled()
                                    throw e
                                }
                            }
                        }
                    }
                    finish(r, SendEnd.Sent.word, if (remember) "vault" else "")
                    sent = true
                }
            } catch (e: CancellationException) {
                update { copy(message = "Cancelled: nothing was sent.") }
                throw e
            }
            // Asked for while sending, so it happens when the claim is let go just below.
            if (sent) file?.wipe()
        } finally {
            if (raw != null) file?.release()
        }
        return sent
    }

    /** Runs [f] off the main thread when [off] (a file's hashing and message building), else right here, as ever. */
    private suspend fun <T> background(off: Boolean, f: () -> T): T = if (off) withContext(work) { f() } else f()

    private fun setProgress(what: String, fraction: Float?, cancellable: Boolean) = update { copy(progress = SendProgress(what, fraction, cancellable)) }

    /** Forgets this phone's key for the bridge: it can no longer sign anything. (The bridge keeps the public half, which is harmless alone.) */
    fun revoke() {
        if (Shots.refuse()) return
        signer.delete()
        store.setDeviceId(bridgeId, null)
        update { copy(registered = false, message = "This phone's key was deleted. Pair again to approve requests.") }
    }

    fun clearHistory() {
        if (Shots.refuse()) return
        store.setHistory(bridgeId, emptyList())
        update { copy(history = emptyList()) }
    }

    private suspend fun sendDecision(r: PendingSecret, device: String, decision: String, scope: SecretScope, signature: String?) {
        val f = JSONObject().put("request", r.id).put("device", device).put("decision", decision).put("scope", scope.wire)
        if (signature != null) f.put("signature", signature)
        link.call("secrets.decide", f)
    }

    private fun entry(r: PendingSecret, outcome: String, scope: String) = SecretEntry(r.id, r.title, r.worktree, r.agent, r.machine, outcome, scope, now())

    private fun finish(r: PendingSecret, outcome: String, scope: String) {
        val history = SecretHistory.add(state.value.history, entry(r, outcome, scope))
        store.setHistory(bridgeId, history)
        update { copy(pending = pending.filterNot { it.id == r.id }, history = history, message = null, unsure = unsure - r.id) }
    }

    private suspend fun guarded(block: suspend () -> Unit) {
        update { copy(busy = true) }
        try {
            block()
        } catch (e: BridgeError) {
            update { copy(message = e.message) }
        } finally {
            update { copy(busy = false, progress = null) }
        }
    }

    // Atomic: sealing reports progress from another thread while the screen's own updates go on.
    private fun update(f: SecretsUi.() -> SecretsUi) {
        state.update { it.f() }
    }
}
