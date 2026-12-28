package com.jjrpf.grovemobile.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext
import org.json.JSONObject
import java.util.Base64

// The Grove vault from the phone, as docs/bridge-protocol.md ("The vault" in grove-bridge) describes it.
// A secret typed on the phone can be remembered in a sealed vault on the bridge's machine, and read back
// for an agent later, each time only by this phone's approval. The vault key lives HERE: wrapped under a
// Keystore key that needs the person's biometrics for every use (VaultKeyHolder, in SecretKeys.kt), and
// in a backup the person keeps (1Password). The bridge never keeps it: for one approved operation the phone
// seals the key (and a value to remember) to the request's one-time key, signs the request with the device
// key (the same one that approves a secret), and the bridge unseals, does the one thing and seals again.
// Plain Kotlin on org.json, tested on the JVM against vectors made by the bridge's own code. What no test
// covers: a real Keystore and a real fingerprint.
//
// Everything here is additive: a bridge without the vault answers `vault.status` with "unknown message",
// and then nothing of this is drawn.

/** An environment variable's name, at most 64: what the bridge takes as a secret's name (letters, digits and `_`, not starting with a digit). */
private val VAULT_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")

fun validVaultName(name: String) = VAULT_NAME.matches(name)

/** What a phone signs to unseal for one request, byte for byte what the bridge checks (`vaultText`). [key] and [value] are the sealed bytes. */
fun vaultText(r: PendingSecret, key: ByteArray?, value: ByteArray?, recipient: String, version: String = VAULT_VERSION, recipient2: String = "", filename: String? = null): String =
    listOf(version, r.id, r.op, r.name, r.nonce, r.expires.toString(), r.fingerprint,
        key?.let { hex(sha256(it)) }.orEmpty(), value?.let { hex(sha256(it)) }.orEmpty(), recipient)
        // A stored file adds its kind and name after the recipient, before a second recipient key; a text value's text is unchanged.
        .plus(if (filename != null) listOf("file", filename) else emptyList())
        .plus(if (recipient2.isEmpty()) emptyList() else listOf("recipient2", recipient2)).joinToString("\n")

/**
 * The vault key this phone holds for one bridge. The key is a few dozen characters of text; it is kept
 * encrypted under a Keystore key that needs biometrics every time it is used, so only the person, at the
 * phone, can ever use it. Throws [SignerError], in words for a person, when the person cancels or the key is gone.
 */
interface VaultKeyHolder {
    /** False when this phone can't hold such a key; [why] says so. */
    val supported: Boolean
    val why: String

    /** Whether a key is kept (it may still be unusable, for example after the biometrics changed). */
    fun has(): Boolean

    /** Keeps [key], asking for a fingerprint. Replaces any key kept before. */
    suspend fun save(key: ByteArray)

    /** The kept key, after a fingerprint. The caller wipes it when done. */
    suspend fun open(): ByteArray

    /** Deletes the kept key (and the Keystore key that wraps it). */
    fun forget()
}

data class VaultUi(
    /** The bridge has the vault turned on (it answered `vault.status`). Nothing is drawn when it hasn't. */
    val available: Boolean = false,
    val installed: Boolean = false,
    /** The bridge takes a remembered, typed secret under one signature (`vault.status` said `together`); without it the app asks twice, as before. */
    val together: Boolean = false,
    /** The bridge can show a stored value to this phone (`vault.status` said `reveal`); an older one lists, stores and forgets only. */
    val reveal: Boolean = false,
    /** The vault was set up on the bridge's machine. */
    val setup: Boolean = false,
    /** This phone holds the vault key. */
    val hasKey: Boolean = false,
    val supported: Boolean = true,
    val unsupportedWhy: String = "",
    /** The stored names, once asked for (never values). Null until then. */
    val names: List<String>? = null,
    /** The key just made, to be saved in the person's 1Password: shown once, until [VaultController.dismissBackup]. */
    val backup: String? = null,
    val busy: Boolean = false,
    /** What the vault remembers as a file ([FileLimits.of] from `vault.status`): bytes, or 0 when it takes none. */
    val fileLimit: Int = 0,
    /** A file being sealed and stored: shown with a way to cancel while that still stops it. */
    val progress: SendProgress? = null,
    /** The last thing that went wrong, or a short confirmation ([ok]), in words for a person. */
    val message: String? = null,
    val ok: Boolean = false,
) {
    /** A secret typed on this phone can be remembered right now. */
    val canStore get() = available && installed && setup && hasKey && supported
}

/** What is said when a stored file went and no answer came in time: it may well be there. */
internal const val MAYBE_STORED = "No answer yet. The file may have been remembered: check the vault's list before saving it again."

/** What the vault can be asked to do through one `vault.unseal`: each has its own words when no answer comes (see [noAnswerWords]). */
enum class VaultOp(val wire: String) {
    Setup("setup"), Store("store"), Read("read"), Enroll("enroll"), List("list"), Reveal("reveal"), Forget("forget"),
    /** Gets the key back from the backup: asks the vault to list its names with it (the wire op is `list`, so it is named, never derived). */
    Restore("list");

    companion object {
        /** The operation a request's wire `op` names (a `list` is a list: restore says so itself). */
        fun of(op: String): VaultOp = values().firstOrNull { it.wire == op && it != Restore } ?: List
    }
}

/**
 * What to say when [op] was handed to the bridge and no answer came (a timeout, or the connection dropped): the one place these words are made,
 * with no default branch, so a new operation can't get another one's words. Only a store speaks of a value that "may have been remembered";
 * [file] and [together] (the same message also hands the value to the asker) only matter to it.
 */
fun noAnswerWords(op: VaultOp, file: Boolean = false, together: Boolean = false): String = when (op) {
    VaultOp.Store -> if (together) (if (file) MAYBE_ARRIVED else MAYBE_ARRIVED_VALUE) else (if (file) MAYBE_STORED else MAYBE_STORED_VALUE)
    VaultOp.Setup -> "No answer yet. The vault may have been set up: check Settings → Vault before setting it up again."
    VaultOp.Read -> "No answer yet. The read may have been approved: check the agent's terminal before approving it again."
    VaultOp.Enroll -> "No answer yet. The browser may have been given the key: check Settings → Vault before approving it again."
    VaultOp.List -> "No answer yet. The list didn't load: try again."
    VaultOp.Reveal -> "No answer yet. Nothing was shown: try again."
    VaultOp.Forget -> "No answer yet: it may have been deleted. Check the list."
    VaultOp.Restore -> "No answer yet, so the key wasn't kept: try again."
}

/** The same for a typed value. */
internal const val MAYBE_STORED_VALUE = "No answer yet. The value may have been remembered: check the vault's list before saving it again."

/** An empty vault, for a controller built without one. */
internal val NO_VAULT: StateFlow<VaultUi> = MutableStateFlow(VaultUi())

/**
 * The vault on one bridge: its status, setting it up, remembering a value, approving an agent's read, listing
 * and forgetting names, and restoring the key from the backup. The bridge decides what is valid; this seals,
 * signs and shows what it says. No value or key is ever kept in [ui], a log or a message.
 */
class VaultController(
    private val bridgeId: String,
    private val link: Link,
    private val signer: SecretSigner,
    private val keys: VaultKeyHolder,
    private val devices: SecretStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val newRecipient: () -> Pair<ByteArray, ByteArray> = ::newX25519,
    private val newKem: () -> KemPair = { newKem768() },
    /** Where a file is sealed: never the main thread. */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {
    private val state = MutableStateFlow(VaultUi(supported = signer.supported && keys.supported, unsupportedWhy = signer.why.ifEmpty { keys.why }, hasKey = keys.has()))
    val ui: StateFlow<VaultUi> = state

    /** Asks the bridge whether it has the vault, and whether it is set up. A bridge without it (or out of reach) leaves it undrawn. */
    suspend fun refresh() {
        val s = try { link.ask("vault.status") as? Msg.VaultStatus } catch (e: BridgeError) { null }
        update { copy(available = s != null, installed = s?.installed ?: false, setup = s?.setup ?: false, together = s?.together ?: false, reveal = s?.reveal ?: false, fileLimit = if (s != null) FileLimits.of(s.files, s.vaultFileMax) else 0, hasKey = keys.has()) }
    }

    /** Sets the vault up: the bridge makes the key and hands it back sealed to a one-time key of this phone, which keeps it and shows it once for the backup. */
    suspend fun setUp() = guarded {
        requirePaired()
        if (!state.value.installed) throw BridgeError("The vault isn't installed on this machine.")
        if (state.value.setup) throw BridgeError("The vault is already set up. Restore its key from your backup instead.")
        val r = open("setup", "")
        val (sk, pk) = newRecipient()
        // A bridge that offered a second key gets ours back, so the new key returns as a hybrid box; one that didn't is asked as ever.
        val kem = if (r.vaultKey2.isNotEmpty()) newKem() else null
        val res = unseal(r, null, null, pk, recipient2 = kem?.publicRaw)
        val sealed = try { Base64.getDecoder().decode(res.key) } catch (e: IllegalArgumentException) { ByteArray(0) }
        val key = openAnswer(res, sealed, sk, pk, kem, r)
        sk.fill(0)
        if (key == null) {
            update { copy(setup = true) }
            throw BridgeError("The vault was set up, but its key couldn't be opened on this phone, so nothing can unseal it. Set the vault up again on the bridge's machine.")
        }
        try {
            // Shown first: if this phone then can't keep it, it can still be saved by hand and restored.
            update { copy(setup = true, backup = String(key, Charsets.US_ASCII)) }
            try {
                keys.save(key)
                update { copy(hasKey = true) }
            } catch (e: SignerError) {
                update { copy(message = "The vault is set up, but this phone couldn't keep its key (${e.message}). Save the key shown here, then restore it in Settings → Vault.", ok = false) }
                return@guarded false
            }
        } finally {
            key.fill(0)
        }
        update { copy(message = "The vault is set up. Save its backup key now: it is shown only once.", ok = true) }
        true
    }

    /** The backup key was saved (or declined): it is no longer kept in memory. */
    fun dismissBackup() = update { copy(backup = null) }

    /**
     * Remembers [value] as [name] in the vault, for a value being sent to an agent right now. Throws [BridgeError],
     * in words for a person, when it can't (the caller sends nothing then). One fingerprint: it approves the request and opens the key.
     */
    suspend fun store(name: String, value: String, file: PickedSecretFile? = null) {
        // A picked file is owned by this save from here to its end: nothing else reads or wipes it meanwhile (a wipe asked for waits), and a failed save can be tried again.
        val raw = file?.claim()
        try {
            val bytes = if (raw != null) storableFile(name, raw, false) else storable(name, value)
            try {
                requireKey()
                val r = open("store", name)
                withKey { key, ok -> unseal(r, key, bytes, null, ok, file = if (raw != null) file else null) }
            } finally {
                if (raw == null) bytes.fill(0)
            }
        } finally {
            if (raw != null) file?.release()
        }
        update { copy(names = names?.let { (it + name).distinct().sorted() }) }
    }

    /**
     * Remembers [value] as [name] and hands [sealed] (the value sealed for the waiting input request [input]) to its asker,
     * under one fingerprint and one signature, for a bridge that said `together`. Throws [BridgeError] when it can't; then
     * nothing was handed over (the bridge checks everything before it stores, and hands over only after it stored).
     */
    suspend fun storeAndProvide(name: String, value: String, input: PendingSecret, sealed: ByteArray, file: PickedSecretFile? = null, onSend: (() -> Unit)? = null) {
        val raw = file?.claim()
        try {
            val bytes = if (raw != null) storableFile(name, raw, true) else storable(name, value)
            try {
                requireKey()
                val r = open("store", name)
                val res = withKey { key, ok -> unseal(r, key, bytes, null, ok, input to sealed, file = if (raw != null) file else null, onSend = onSend) }
                if (!res.provided) throw BridgeError("The value was remembered, but the bridge didn't hand it over.")
            } finally {
                if (raw == null) bytes.fill(0)
            }
        } finally {
            if (raw != null) file?.release()
        }
        update { copy(names = names?.let { (it + name).distinct().sorted() }) }
    }

    /** A picked file's own bytes (not a copy), when the vault takes files and this one fits. */
    private fun storableFile(name: String, raw: ByteArray, together: Boolean): ByteArray {
        if (!validVaultName(name)) throw BridgeError("A secret's name is an environment variable's: letters, digits and _, not starting with a digit (at most 64), so it can't be remembered under \"$name\".")
        // Remembered and handed over in one message, two files must fit the socket's message: a smaller limit.
        val limit = if (together) FileLimits.forTogether(state.value.fileLimit) else state.value.fileLimit
        if (state.value.fileLimit <= 0) throw BridgeError("This bridge's vault doesn't remember files.")
        if (raw.isEmpty()) throw BridgeError("That file is empty.")
        if (raw.size > limit) throw BridgeError("That file is too big to remember (at most ${fileSizeWords(limit)}).")
        return raw
    }

    private fun storable(name: String, value: String): ByteArray {
        if (!validVaultName(name)) throw BridgeError("A secret's name is an environment variable's: letters, digits and _, not starting with a digit (at most 64), so it can't be remembered under \"$name\".")
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) throw BridgeError("Type or paste the value first.")
        if (bytes.size > MAX_INPUT_BYTES) { bytes.fill(0); throw BridgeError("That value is too long to remember (at most $MAX_INPUT_BYTES bytes).") }
        return bytes
    }

    /** Approves an agent's read of a stored secret ([r], kind `vault`, op `read`): unseals for that one read. Throws [BridgeError] when it can't. */
    suspend fun approve(r: PendingSecret) {
        if (!r.isVault || r.op != "read") throw BridgeError("That isn't a request to read a stored secret.")
        if (r.lapsed(now())) throw BridgeError("That request has lapsed.")
        requireKey(fromStatus = false)
        checkKey(r)
        withKey { key, ok -> unseal(r, key, null, null, ok) }
    }

    /**
     * Approves a desktop browser's `enroll` ([r]): the vault's key sealed to the browser's one-time key (`recipient`), which only that
     * browser can open, under one fingerprint. The request is refused here unless a match code can be derived from that key, the one
     * the person compared on the card. Throws [BridgeError] when it can't.
     */
    suspend fun approveEnroll(r: PendingSecret) {
        if (!r.isEnroll) throw BridgeError("That isn't a browser's request to keep the vault's key.")
        if (r.lapsed(now())) throw BridgeError("That request has lapsed.")
        val target = rawRequesterKey(r.recipient)?.takeIf { r.enrollCode != null } ?: throw BridgeError("This request has no usable key to seal to: nothing was sent.")
        requireKey(fromStatus = false)
        // A browser that offered an ML-KEM key (`recipient2`) gets the hybrid box; a malformed one is refused, never quietly downgraded.
        val target2 = if (r.recipient2.isEmpty()) null else rawKemKey(r.recipient2) ?: throw BridgeError("This request has no usable key to seal to: nothing was sent.")
        withKey { key, ok -> unseal(r, key, null, target, ok, sealTo = target, recipient2 = target2) }
    }

    /** Asks the vault which names it holds (one approval). */
    suspend fun loadNames() = guarded {
        requireKey()
        val r = open("list", "")
        val res = withKey { key, ok -> unseal(r, key, null, null, ok) }
        update { copy(names = res.names.sorted()) }
        true
    }

    /**
     * Remembers [value] as [name] from the Vault page (add or edit: a `store` of the same name replaces it), one approval.
     * Returns whether it was saved; if not, [VaultUi.message] says why.
     */
    suspend fun save(name: String, value: String, file: PickedSecretFile? = null) = guarded {
        store(name, value, file)
        update { copy(message = "Saved $name.", ok = true) }
        true
    }

    /**
     * Reads [name] from the vault as the person may see it: text as text, a stored file (`kind: "file"`) as a [Revealed.File] whose bytes are held in memory
     * only, owned by that object until it is saved or dismissed, then wiped. A stored file is never decoded as text for showing, except one that really is
     * text (valid UTF-8, no control bytes, small), which is shown as a value is. Null when it couldn't be read ([VaultUi.message] says why).
     */
    suspend fun revealItem(name: String): Revealed? {
        var out: Revealed? = null
        guarded(cancelled = "Cancelled: nothing was opened.") {
            if (!state.value.reveal) throw BridgeError("Viewing a value needs a newer bridge.")
            if (!validVaultName(name)) throw BridgeError("That isn't a name the vault can hold.")
            requireKey()
            val r = open("reveal", name)
            val (sk, pk) = newRecipient()
            val kem = if (r.vaultKey2.isNotEmpty()) newKem() else null
            var openedFile: PickedSecretFile? = null
            try {
                val res = withKey { key, ok -> unseal(r, key, null, pk, ok, recipient2 = kem?.publicRaw) }
                val isFile = res.kind == "file"
                // A file's box can be megabytes: decoded and opened off the main thread, and never larger than this phone holds.
                if (isFile && res.value.length > FileLimits.CEILING * 4L / 3 + 4096) throw BridgeError("That file is too big for this phone to open (at most ${fileSizeWords(FileLimits.CEILING)}).")
                if (isFile) setProgress("Opening ${safeFilename(res.filename)}", null, true)
                out = withContext(work) {
                    val sealed = try { Base64.getDecoder().decode(res.value) } catch (e: IllegalArgumentException) { ByteArray(0) }
                    currentCoroutineContext().ensureActive()
                    val plain = openAnswer(res, sealed, sk, pk, kem, r) ?: throw BridgeError("The value couldn't be opened on this phone.")
                    try {
                        currentCoroutineContext().ensureActive()
                        if (isFile) {
                            if (plain.size > FileLimits.CEILING) throw BridgeError("That file is too big for this phone to open (at most ${fileSizeWords(FileLimits.CEILING)}).")
                            // The bytes now belong to the PickedSecretFile (the one owner): nothing else keeps them.
                            val file = PickedSecretFile(safeFilename(res.filename), plain.size, "", plain)
                            openedFile = file
                            currentCoroutineContext().ensureActive()
                            Revealed.File(file, textPreview(plain))
                        } else {
                            Revealed.Text(String(plain, Charsets.UTF_8)).also { plain.fill(0) }
                        }
                    } catch (t: Throwable) {
                        plain.fill(0)
                        throw t
                    }
                }
            } finally {
                sk.fill(0)
                if (out == null) openedFile?.wipe()
            }
            true
        }
        return out
    }

    /**
     * Saves a revealed file's bytes through [sink] (the document the person chose: nothing is written before that), off the main thread, with progress
     * and a Cancel. Nothing is left behind when it is cancelled or fails halfway: the half-written file is deleted, or renamed to end in `.incomplete`
     * when it can't be, and the message says which. The file stays the caller's to wipe once this has returned (it is claimed only while writing).
     */
    suspend fun saveFile(file: PickedSecretFile, sink: SaveSink): SaveEnd? {
        var end: SaveEnd? = null
        update { copy(busy = true, message = null, progress = SendProgress("Saving ${file.name}", 0f, true)) }
        try {
            // The words are set inside: a cancelled coroutine would lose an answer returned out of withContext.
            withContext(work) {
                val e = saveBytes(file, sink) { f -> setProgress("Saving ${file.name}", f, true) }
                end = e
                update { copy(message = saveWords(e, file.name), ok = e is SaveEnd.Saved) }
            }
        } catch (e: CancellationException) {
            if (end == null) {
                withContext(NonCancellable + work) {
                    val c = SaveEnd.Cancelled(cleanupSink(sink, file.name))
                    end = c
                    update { copy(message = saveWords(c, file.name), ok = false) }
                }
            }
            throw e
        } finally {
            update { copy(busy = false, progress = null) }
        }
        return end
    }

    /** Text only, as [revealItem] gives it: a stored file isn't text, so it is wiped and the message says what it is. */
    suspend fun reveal(name: String): String? = when (val r = revealItem(name)) {
        is Revealed.Text -> r.value
        is Revealed.File -> { r.file.wipe(); update { copy(message = "$name is a file (${r.file.name}), not text.", ok = false) }; null }
        null -> null
    }

    /** Forgets [name] in the vault (one approval). */
    suspend fun forget(name: String) = guarded {
        requireKey()
        val r = open("forget", name)
        withKey { key, ok -> unseal(r, key, null, null, ok) }
        update { copy(names = names?.filterNot { it == name }, message = "Forgot $name.", ok = true) }
        true
    }

    /**
     * Gets the key back from the backup: the vault is asked to list its names with it, so a wrong key keeps
     * nothing; a right one is kept on this phone again. [text] is the key as 1Password has it.
     */
    suspend fun restore(text: String) = guarded {
        requirePaired()
        val key = text.trim().toByteArray(Charsets.US_ASCII)
        try {
            if (key.size < 16 || key.size > 200 || !text.trim().all { it.code in 33..126 }) throw BridgeError("That doesn't look like the vault's key: paste it as it is in 1Password.")
            if (!state.value.setup) throw BridgeError("The vault isn't set up yet.")
            val r = open("list", "")
            val res = unseal(r, key, null, null, op = VaultOp.Restore)
            try { keys.save(key) } catch (e: SignerError) { throw BridgeError(e.message ?: "This phone couldn't keep the key.") }
            update { copy(hasKey = true, names = res.names.sorted(), message = "The vault key is back on this phone.", ok = true) }
        } finally {
            key.fill(0)
        }
        true
    }

    /** The Vault page was left: the names (and any message) are forgotten, so the next visit asks for the list again and never shows an old one. */
    fun leave() = update { copy(names = null, message = null, ok = false) }

    /** Removes the vault key from this phone (the backup is untouched): it can't unseal anything until restored. */
    fun forgetKey() {
        if (Shots.refuse()) return
        keys.forget()
        update { copy(hasKey = false, names = null, message = "This phone's vault key was removed. Restore it from your backup to use the vault again.", ok = true) }
    }

    // ---- one operation ----------------------------------------------------------------

    private fun requirePaired() {
        if (!state.value.supported) throw BridgeError(state.value.unsupportedWhy)
        if (devices.deviceId(bridgeId) == null) throw BridgeError("Pair this phone first: Settings → Secrets.")
    }

    /** [fromStatus] is false for an agent's read: the request itself says the vault is on and set up. */
    private fun requireKey(fromStatus: Boolean = true) {
        requirePaired()
        if (fromStatus && !state.value.available) throw BridgeError("This bridge has no vault turned on.")
        if (fromStatus && !state.value.setup) throw BridgeError("The vault isn't set up yet: Settings → Vault.")
        if (!keys.has()) throw BridgeError("This phone doesn't hold the vault key: restore it from your backup in Settings → Vault.")
    }

    /** Opens a request of [op] (a phone's own: `setup`, `store`, `list`, `forget`) and checks what came back is what was asked. */
    private suspend fun open(op: String, name: String): PendingSecret {
        val f = JSONObject().put("op", op)
        if (name.isNotEmpty()) f.put("name", name)
        val r = (link.ask("vault.request", f) as? Msg.VaultRequested)?.request ?: throw BridgeError("The bridge answered something unexpected.")
        if (!r.isVault || r.op != op || r.name != name) throw BridgeError("The bridge answered a different request than the one asked.")
        checkKey(r)
        return r
    }

    /** The code the bridge shows for a request must be its key's own, not just what it said. */
    private fun checkKey(r: PendingSecret) {
        val raw = rawRequesterKey(r.vaultKey) ?: throw BridgeError("This request has no usable key to seal to.")
        if (!inputFingerprint(raw).equals(r.fingerprint, ignoreCase = true)) throw BridgeError("This request's fingerprint doesn't match its key: nothing was sent.")
    }

    /** Runs [block] with the kept key, opened with a fingerprint and wiped after. */
    private suspend fun <T> withKey(block: suspend (ByteArray, OneSignature) -> T): T {
        // One fingerprint: it approves the request and opens the kept key, which the phone then uses right away.
        val approved = try { signer.approveVault() } catch (e: SignerError) { throw BridgeError(e.message ?: "Not approved.") }
        val key = try { keys.open() } catch (e: SignerError) { throw BridgeError(e.message ?: "The vault key couldn't be opened.") }
        try {
            return block(key, approved)
        } finally {
            key.fill(0)
        }
    }

    /**
     * Seals [key] and [value] (when given) to the request's one-time key, signs the request, and asks the bridge to
     * unseal for it. A setup carries no key, only the one-time [recipient] the new key comes back sealed to.
     * Returns the result, or throws [BridgeError] with the bridge's own fixed words.
     */
    private suspend fun unseal(r: PendingSecret, key: ByteArray?, value: ByteArray?, recipient: ByteArray?, approved: OneSignature? = null, input: Pair<PendingSecret, ByteArray>? = null, sealTo: ByteArray? = null, recipient2: ByteArray? = null, file: PickedSecretFile? = null, op: VaultOp = VaultOp.of(r.op), onSend: (() -> Unit)? = null): Msg.VaultResult {
        if (r.lapsed(now())) throw BridgeError("That request has lapsed.")
        val device = devices.deviceId(bridgeId) ?: throw BridgeError("Pair this phone first: Settings → Secrets.")
        // An enroll seals to the browser's own key (`sealTo`), not the bridge's `vaultKey`.
        val vaultKey = sealTo ?: rawRequesterKey(r.vaultKey) ?: throw BridgeError("This request has no usable key to seal to.")
        val enc = Base64.getEncoder()
        // Hybrid (`grove-vault-v2`) only where the request offered a second key: the bridge's `vaultKey2`, or for an enroll the browser's `recipient2`.
        val offered2 = if (sealTo != null) r.recipient2 else r.vaultKey2
        val vaultKey2 = if (offered2.isEmpty()) null else rawKemKey(offered2) ?: throw BridgeError("This request's post-quantum key isn't usable: nothing was sent.")
        // A file: its name as the bridge takes it, and the work off the main thread (the value is the file's own bytes, owned by the caller for this whole call).
        val filename = if (file != null && value != null) safeFilename(file.name) else null
        val sealVal: (ByteArray, Int, SealProgress?) -> ByteArray = { v, max, say -> if (vaultKey2 != null) sealVaultV2(v, vaultKey, vaultKey2, r.id, r.nonce, max, say) else sealVault(v, vaultKey, r.id, r.nonce, maxBytes = max, progress = say) }
        // A second key of the right length can still be invalid: that is a refusal with nothing sent, not a crash.
        val sealedKey = try { key?.let { sealVal(it, MAX_INPUT_BYTES, null) } } catch (e: Exception) { throw BridgeError("This phone couldn't seal the key: nothing was sent.") }
        val sealedValue = try {
            if (value != null && filename != null) {
                // A file: off the main thread, in pieces, so the screen draws, shows how far it is, and a cancel lands between pieces.
                withContext(work) {
                    val out = sealVal(value, state.value.fileLimit, SealProgress { done, total -> ensureActive(); setProgress("Sealing $filename", if (total == 0) null else done.toFloat() / total, true) })
                    if (file?.intact() != true) throw BridgeError(FILE_CHANGED)
                    out
                }
            } else value?.let { sealVal(it, MAX_INPUT_BYTES, null) }
        } catch (e: CancellationException) { throw e } catch (e: BridgeError) { throw e } catch (e: Exception) { throw BridgeError("This phone couldn't seal the value: nothing was sent.") }
        val recipientText = recipient?.let { enc.encodeToString(it) }.orEmpty()
        val recipient2Text = if (recipient != null) recipient2?.let { enc.encodeToString(it) }.orEmpty() else ""
        val big = filename != null
        // Hashing a big file's ciphertext is work too: off the main thread. With an input request the one signature covers both texts, each built as it is alone.
        val text = background(big) {
            val vaultPart = vaultText(r, sealedKey, sealedValue, recipientText, if (vaultKey2 != null) VAULT_VERSION_V2 else VAULT_VERSION, recipient2Text, filename)
            input?.let { (ir, ct) -> togetherText(vaultPart, inputText(ir, ct, filename = filename)) } ?: vaultPart
        }
        if (big) setProgress("Waiting for your fingerprint", null, false)
        val signature = try { (approved ?: signer.approveVault()).sign(text) } catch (e: SignerError) { throw BridgeError(e.message ?: "Not approved.") }
        if (big) setProgress("Sending $filename", null, false)
        fun buildPayload(): JSONObject {
            val f = JSONObject().put("request", r.id).put("device", device).put("signature", enc.encodeToString(signature))
            sealedKey?.let { f.put("key", enc.encodeToString(it)) }
            sealedValue?.let { f.put("value", enc.encodeToString(it)) }
            if (filename != null) f.put("kind", "file").put("filename", filename)
            if (recipient != null) f.put("recipient", recipientText)
            if (recipient2Text.isNotEmpty()) f.put("recipient2", recipient2Text)
            // `seal` also picks the v2 signed text, so it goes with every request that offered a second key, even one that seals nothing (a setup).
            if (vaultKey2 != null) f.put("seal", VAULT_VERSION_V2)
            input?.let { (ir, ct) -> f.put("input", JSONObject().put("request", ir.id).put("ciphertext", enc.encodeToString(ct)).also { if (ir.pubkey2.isNotEmpty()) it.put("seal", INPUT_VERSION_V2); if (filename != null) it.put("kind", "file").put("filename", filename) }) }
            return f
        }
        val res = if (op == VaultOp.Reveal) {
            setProgress("Reading ${r.name}", null, true)
            val timeout = if (state.value.fileLimit > 0) FileLimits.answerTimeoutMs(state.value.fileLimit * 4L / 3 + 2048, 45_000) else 45_000L
            try {
                link.ask("vault.unseal", buildPayload(), timeout)
            } catch (e: BridgeTimeout) {
                throw SendUnknown(noAnswerWords(op, file = false, together = false))
            }
        } else {
            // From here the ciphertext is on its way: a cancel no longer stops it, so the answer is never lost.
            withContext(NonCancellable) {
                withContext(if (big) work else EmptyCoroutineContext) {
                    // The last guard: the bytes are still what was read.
                    if (big && file?.intact() != true) throw BridgeError(FILE_CHANGED)
                    val f = buildPayload()
                    if (!big) {
                        // A second or two on a Pi, and the bridge stops the vault itself after 30 s: wait a little longer than that.
                        onSend?.invoke()
                        try { link.ask("vault.unseal", f, 45_000) } catch (e: BridgeTimeout) { throw SendUnknown(noAnswerWords(op, file = false, together = input != null)) }
                    } else {
                        // A big message gets time to upload (its bar is indeterminate: the connection can't say how much has gone); no answer in time means it may have arrived.
                        val wire = (sealedValue?.size ?: 0) * 4L / 3 + (input?.second?.size ?: 0) * 4L / 3 + 2048
                        onSend?.invoke()
                        try {
                            link.ask("vault.unseal", f, FileLimits.answerTimeoutMs(wire, 45_000))
                        } catch (e: BridgeTimeout) {
                            throw SendUnknown(noAnswerWords(op, file = true, together = input != null))
                        }
                    }
                }
            }
        } as? Msg.VaultResult ?: throw BridgeError("The bridge answered something unexpected.")
        if (!res.ok) throw BridgeError(res.error.ifEmpty { "The vault didn't do that." })
        return res
    }

    /** Opens what the bridge sealed to this phone's one-time keys: the hybrid box when its answer says `seal`, else the X25519 one. */
    private fun openAnswer(res: Msg.VaultResult, sealed: ByteArray, sk: ByteArray, pk: ByteArray, kem: KemPair?, r: PendingSecret): ByteArray? =
        if (res.seal == VAULT_VERSION_V2 && kem != null) openHybrid(VAULT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, r.id, r.nonce)
        else if (res.seal.isEmpty()) openVault(sealed, sk, pk, r.id, r.nonce)
        else null

    private suspend fun guarded(cancelled: String = "Cancelled: nothing was saved.", block: suspend () -> Boolean): Boolean {
        update { copy(busy = true, message = null) }
        var done = false
        try {
            done = block()
        } catch (e: BridgeError) {
            update { copy(message = e.message, ok = false) }
        } catch (e: CancellationException) {
            update { copy(message = cancelled, ok = false) }
            throw e
        } finally {
            update { copy(busy = false, progress = null) }
        }
        return done
    }

    /** Runs [f] off the main thread when [off] (a file's hashing and message building), else right here, as ever. */
    private suspend fun <T> background(off: Boolean, f: () -> T): T = if (off) withContext(work) { f() } else f()

    private fun setProgress(what: String, fraction: Float?, cancellable: Boolean) = update { copy(progress = SendProgress(what, fraction, cancellable)) }

    // Atomic: sealing reports progress from another thread while the screen's own updates go on.
    private fun update(f: VaultUi.() -> VaultUi) {
        state.update { it.f() }
    }
}
