package com.jjrpf.grovemobile.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

// The passkeys registered from a desktop browser to type secrets there (`secrets.passkeys` and
// `secrets.passkey.remove`, docs/bridge-protocol.md in grove-bridge), listed in Settings → Secrets and
// removed one at a time. Plain Kotlin, tested on the JVM; the screen only draws it. A bridge without
// the messages answers "unknown message", and then nothing is drawn.

/** One registered passkey. The bridge sends no key material, only who it is and when it was made. */
data class Passkey(val id: String, val name: String, /** Milliseconds; 0 when the bridge didn't say. */ val created: Long) {
    /** What to call it in a list: its name, or the id when it has none. */
    val title get() = name.ifEmpty { id }
}

fun parsePasskeys(m: JSONObject): List<Passkey> {
    val a = m.optJSONArray("passkeys") ?: return emptyList()
    return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
        val id = if (o.isNull("id")) "" else o.optString("id", "")
        if (id.isEmpty()) null else Passkey(id, if (o.isNull("name")) "" else o.optString("name", ""), o.optLong("created", 0L))
    }
}

/** What the phone's fingerprint is asked to confirm for a removal. The bridge takes the removal unsigned, so this is never sent: it is only the question the person answers. */
fun passkeyRemoveText(p: Passkey): String = listOf("grove-passkey-remove", p.id).joinToString("\n")

data class PasskeysUi(
    /** The bridge answered `secrets.passkeys`. Nothing is drawn when it hasn't. */
    val available: Boolean = false,
    val passkeys: List<Passkey> = emptyList(),
    val busy: Boolean = false,
    /** The last thing that went wrong, or a short confirmation, in words for a person. */
    val message: String? = null,
    val ok: Boolean = true,
)

/**
 * The desktop passkeys of one bridge. Removing one takes a fingerprint (or the screen lock) on this
 * phone first, so a handed-over unlocked phone can't do it with a tap; the bridge's own checks are its own
 * (it takes the removal from any login it already trusts), and its refusal is shown as it said it.
 */
class PasskeysController(
    private val link: Link,
    private val signer: SecretSigner,
    private val registered: () -> Boolean,
) {
    private val state = MutableStateFlow(PasskeysUi())
    val ui: StateFlow<PasskeysUi> = state

    /** Asks the bridge for the list. A bridge without the messages (or out of reach) leaves it undrawn. */
    suspend fun refresh() {
        val r = try { link.ask("secrets.passkeys") as? Msg.SecretsPasskeys } catch (e: BridgeError) { null }
        update { copy(available = r != null, passkeys = r?.passkeys ?: emptyList()) }
    }

    /** Removes [p] after a fingerprint, then reads the list again so it shows what the bridge holds. */
    suspend fun remove(p: Passkey) {
        // One removal at a time: a second tap while one waits for the fingerprint or the bridge does nothing.
        if (state.value.busy) return
        update { copy(busy = true, message = null) }
        // Busy until the list shows what the bridge holds now, so no tap acts on a passkey already gone; and never
        // left busy, even when leaving Settings cancels this while it waits for the fingerprint or the bridge.
        try {
            try {
                if (!registered()) throw BridgeError("Pair this phone first: Settings → Secrets.")
                try { signer.sign(passkeyRemoveText(p)) } catch (e: SignerError) { throw BridgeError(e.message ?: "Not removed.") }
                link.call("secrets.passkey.remove", JSONObject().put("device", p.id))
                update { copy(message = "Removed ${p.title}.", ok = true) }
            } catch (e: BridgeError) {
                update { copy(message = e.message, ok = false) }
            }
            refresh()
        } finally {
            update { copy(busy = false) }
        }
    }

    private fun update(f: PasskeysUi.() -> PasskeysUi) {
        state.value = state.value.f()
    }
}
