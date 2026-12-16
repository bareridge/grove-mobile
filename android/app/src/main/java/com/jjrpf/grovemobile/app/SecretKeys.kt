package com.jjrpf.grovemobile.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.lang.ref.WeakReference
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKeyFactory
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

// The Android parts of approving a secret: a key in the Android Keystore that can sign only after
// the person authenticates (BiometricPrompt: strong biometrics or the screen lock, on every use),
// and where the app remembers things. Thin on purpose: Secrets.kt decides, this only holds the key.
// What no test covers: a real Keystore, a real fingerprint. The Keystore holds Ed25519 keys from
// Android 13 (API 33); an older phone says so instead of approving with something weaker.

/** The activity BiometricPrompt shows over, while the app is on screen. */
object PromptHost {
    private var ref = WeakReference<FragmentActivity>(null)
    var activity: FragmentActivity?
        get() = ref.get()
        set(v) { ref = WeakReference(v) }
}

/** What the SPKI encoding of an Ed25519 public key starts with; the raw 32 bytes follow it. */
private val SPKI_ED25519 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

/** The raw 32-byte key inside an Ed25519 SPKI, or null when it isn't one. */
internal fun rawEd25519(spki: ByteArray): ByteArray? =
    if (spki.size == SPKI_ED25519.size + 32 && spki.copyOfRange(0, SPKI_ED25519.size).contentEquals(SPKI_ED25519)) spki.copyOfRange(SPKI_ED25519.size, spki.size) else null

class KeystoreSigner(private val context: Context, bridgeId: String) : SecretSigner {
    private val alias = "grove-secret-$bridgeId"

    override val supported: Boolean get() = Build.VERSION.SDK_INT >= 33
    override val why: String get() = if (supported) "" else "Approving secrets needs Android 13 or newer: the phone's Keystore can't hold an Ed25519 key before that."

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun publicKey(): ByteArray? {
        if (!supported) return null
        return try {
            val ks = keyStore()
            val cert = ks.getCertificate(alias)
            val spki = cert?.publicKey?.encoded ?: make().public.encoded
            rawEd25519(spki)
        } catch (e: Exception) {
            null
        }
    }

    private fun make(): java.security.KeyPair {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("ed25519"))
            .setDigests(KeyProperties.DIGEST_NONE)
            // Every signature asks the person: no "recently unlocked" window an app (or a thief with the phone unlocked) could use.
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
    }

    override suspend fun sign(text: String): ByteArray {
        val authed = authenticate(PromptHost.activity ?: throw SignerError("Open the app to approve."), signature(), vault = false)
        return signWith(authed, text)
    }

    // A strong biometric only (no screen lock), so the same touch opens the vault key too: one prompt per vault request.
    override suspend fun approveVault(): OneSignature {
        val authed = authenticate(PromptHost.activity ?: throw SignerError("Open the app to approve."), signature(), vault = true)
        var used = false
        return OneSignature { text -> if (used) throw SignerError("That approval was already used.") else { used = true; signWith(authed, text) } }
    }

    private fun signWith(authed: Signature, text: String): ByteArray =
        try {
            authed.update(text.toByteArray(Charsets.UTF_8))
            authed.sign()
        } catch (e: Exception) {
            throw SignerError("Signing failed: ${e.message ?: "unknown error"}.")
        }

    private fun signature(): Signature {
        if (!supported) throw SignerError(why)
        val sig = try {
            Signature.getInstance("Ed25519").apply { initSign(keyStore().getKey(alias, null) as? java.security.PrivateKey ?: throw SignerError("This phone's key is gone. Pair it again in Settings → Secrets.")) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SignerError("Your biometrics changed, so this phone's key was locked for good. Pair it again in Settings → Secrets.")
        } catch (e: SignerError) {
            throw e
        } catch (e: Exception) {
            throw SignerError("This phone's key can't sign: ${e.message ?: "unknown error"}. Pair it again in Settings → Secrets.")
        }
        val allowed = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (BiometricManager.from(context).canAuthenticate(allowed) != BiometricManager.BIOMETRIC_SUCCESS) {
            throw SignerError("Set up a fingerprint or a screen lock on this phone to approve secrets.")
        }
        return sig
    }

    private suspend fun authenticate(activity: FragmentActivity, sig: Signature, vault: Boolean): Signature = suspendCancellableCoroutine { cont ->
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val s = result.cryptoObject?.signature
                if (cont.isActive) if (s != null) cont.resume(s) else cont.resumeWithException(SignerError("The phone didn't unlock the key."))
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (cont.isActive) cont.resumeWithException(SignerError(if (errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON || errorCode == BiometricPrompt.ERROR_CANCELED) "Cancelled: nothing was approved." else errString.toString()))
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .apply {
                if (vault) {
                    setTitle("Open the vault").setSubtitle("For this one request")
                    setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG).setNegativeButtonText("Cancel")
                } else {
                    setTitle("Approve this secret").setSubtitle("The agent gets it only if you do")
                    setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                }
            }
            .setConfirmationRequired(false)
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(sig))
        cont.invokeOnCancellation { prompt.cancelAuthentication() }
    }

    override fun delete() {
        try { keyStore().deleteEntry(alias) } catch (_: Exception) {}
    }
}

/** What the phone remembers about secrets, in its private preferences. */
class PrefsSecretStore(context: Context) : SecretStore {
    private val prefs = context.getSharedPreferences("grove-secrets", 0)

    override fun deviceId(bridge: String): String? = prefs.getString("device-$bridge", null)
    override fun setDeviceId(bridge: String, id: String?) { prefs.edit().apply { if (id == null) remove("device-$bridge") else putString("device-$bridge", id) }.apply() }
    override fun history(bridge: String): List<SecretEntry> = SecretHistory.decode(prefs.getString("history-$bridge", null))
    override fun setHistory(bridge: String, list: List<SecretEntry>) { prefs.edit().putString("history-$bridge", SecretHistory.encode(list)).apply() }
}

/**
 * The Grove vault's key on this phone, for one bridge: wrapped (AES-256-GCM) under an Android Keystore key that
 * opens only for a few seconds after a strong biometric (fingerprint or face; no screen-lock fallback): the vault
 * request's own prompt (SecretSigner.approveVault), so one fingerprint both opens it and signs the request. It is
 * locked for good when the enrolled biometrics change. Only the wrapped bytes
 * are kept (in private preferences); the key itself exists in memory only while an approved operation uses it.
 * If it is lost, it is restored from the person's backup (Settings → Secrets).
 */
class KeystoreVaultKey(private val context: Context, bridgeId: String) : VaultKeyHolder {
    private companion object { const val UNLOCKED_SECONDS = 10 }
    private val base = "grove-vault-$bridgeId"
    private val slot = "wrapped-$bridgeId"
    private val prefs = context.getSharedPreferences("grove-vault", 0)
    // Which Keystore entry wraps the kept key: moving an older key to the new kind writes a second one first.
    private val aliasSlot = "alias-$bridgeId"
    private val alias: String get() = prefs.getString(aliasSlot, null) ?: base

    override val supported: Boolean get() = Build.VERSION.SDK_INT >= 33
    override val why: String get() = if (supported) "" else "Keeping the vault key needs Android 13 or newer."

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun has(): Boolean = prefs.contains(slot) && try { keyStore().containsAlias(alias) } catch (e: Exception) { false }

    private fun make(name: String = alias): SecretKey {
        try { keyStore().deleteEntry(name) } catch (_: Exception) {}
        val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // Usable for a few seconds after a strong biometric (the vault request's own prompt, so one fingerprint
            // opens the key and signs the request), and a new fingerprint or face being enrolled locks it for good.
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(UNLOCKED_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG)
            .setInvalidatedByBiometricEnrollment(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    override suspend fun save(key: ByteArray) {
        if (!supported) throw SignerError(why)
        val activity = PromptHost.activity ?: throw SignerError("Open the app to keep the vault key.")
        needBiometrics()
        val secret = try { make() } catch (e: Exception) { throw SignerError("This phone couldn't make a key for the vault: ${e.message ?: "unknown error"}.") }
        // Right after a vault request's fingerprint the new key is already open; otherwise it asks.
        val cipher = encryptor(secret) ?: run { prompt(activity, null, "Keep the vault key", "It is locked behind your fingerprint or face"); encryptor(secret) }
            ?: throw SignerError("This phone couldn't use its new vault key.")
        wrap(cipher, key)
    }

    private fun encryptor(secret: SecretKey): Cipher? = try {
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret) }
    } catch (e: UserNotAuthenticatedException) {
        null
    } catch (e: Exception) {
        throw SignerError("This phone couldn't make a key for the vault: ${e.message ?: "unknown error"}.")
    }

    private fun wrap(cipher: Cipher, key: ByteArray, name: String = alias) {
        val wrapped = try { cipher.iv + cipher.doFinal(key) } catch (e: Exception) { throw SignerError("Keeping the vault key failed: ${e.message ?: "unknown error"}.") }
        prefs.edit().putString(slot, java.util.Base64.getEncoder().encodeToString(wrapped)).putString(aliasSlot, name).commit()
    }

    /** Whether [secret] asks for a fingerprint on every use: kept by a build before the one-fingerprint vault. */
    private fun perUse(secret: SecretKey): Boolean = try {
        val info = SecretKeyFactory.getInstance(secret.algorithm, "AndroidKeyStore").getKeySpec(secret, KeyInfo::class.java) as KeyInfo
        @Suppress("DEPRECATION") (info.userAuthenticationValidityDurationSeconds <= 0)
    } catch (e: Exception) {
        false
    }

    override suspend fun open(): ByteArray {
        if (!supported) throw SignerError(why)
        val activity = PromptHost.activity ?: throw SignerError("Open the app to approve.")
        val wrapped = try { java.util.Base64.getDecoder().decode(prefs.getString(slot, null) ?: "") } catch (e: IllegalArgumentException) { ByteArray(0) }
        if (wrapped.size <= 12 + 16) throw SignerError("This phone doesn't hold the vault key: restore it from your backup in Settings → Secrets.")
        needBiometrics()
        var old = false
        val cipher = try {
            val secret = keyStore().getKey(alias, null) as? SecretKey ?: throw SignerError("This phone's vault key is gone: restore it from your backup in Settings → Secrets.")
            old = perUse(secret)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            try {
                c.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, wrapped, 0, 12))
            } catch (e: UserNotAuthenticatedException) {
                // No vault fingerprint in the last few seconds (approved with the screen lock, or too slow): ask now.
                prompt(activity, null, "Unseal the vault", "The vault opens only for this one request")
                c.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, wrapped, 0, 12))
            }
            c
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SignerError("Your biometrics changed, so this phone's vault key was locked for good: restore it from your backup in Settings → Secrets.")
        } catch (e: SignerError) {
            throw e
        } catch (e: Exception) {
            throw SignerError("This phone's vault key can't be used: ${e.message ?: "unknown error"}. Restore it from your backup in Settings → Secrets.")
        }
        // A key kept by an older build needs its own fingerprint, every time: once more, then it moves to the new kind.
        val authed = if (old) prompt(activity, cipher, "Unseal the vault", "The vault opens only for this one request")!! else cipher
        val key = try { authed.doFinal(wrapped, 12, wrapped.size - 12) } catch (e: Exception) { throw SignerError("The vault key couldn't be opened: restore it from your backup in Settings → Secrets.") }
        if (old) try { rewrap(key) } catch (_: Exception) { /* kept as it was: it still works, with two fingerprints */ }
        return key
    }

    /** Wraps [key] again under a key of the new kind, just after a fingerprint, so the next request asks once. */
    private fun rewrap(key: ByteArray) {
        // The new Keystore entry is made beside the old one, and the old one is deleted only once the key is kept under the new.
        val was = alias
        val next = if (was == base) "$base-1" else base
        try {
            val cipher = encryptor(make(next)) ?: throw SignerError("The new vault key isn't open.")
            wrap(cipher, key, next)
        } catch (e: Exception) {
            try { keyStore().deleteEntry(next) } catch (_: Exception) {}
            throw e
        }
        try { keyStore().deleteEntry(was) } catch (_: Exception) {}
    }

    override fun forget() {
        val name = alias
        prefs.edit().remove(slot).remove(aliasSlot).apply()
        try { keyStore().deleteEntry(name) } catch (_: Exception) {}
    }

    private fun needBiometrics() {
        if (BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) != BiometricManager.BIOMETRIC_SUCCESS) {
            throw SignerError("The vault key needs a fingerprint or face unlock set up on this phone (a screen lock alone isn't enough).")
        }
    }

    /** A strong-biometric prompt: bound to [cipher] for a per-use key (returns it unlocked), or plain for a timed key (returns null). */
    private suspend fun prompt(activity: FragmentActivity, cipher: Cipher?, title: String, subtitle: String): Cipher? = suspendCancellableCoroutine { cont ->
        val p = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (cipher == null) { if (cont.isActive) cont.resume(null); return }
                val c = result.cryptoObject?.cipher
                if (cont.isActive) if (c != null) cont.resume(c) else cont.resumeWithException(SignerError("The phone didn't unlock the key."))
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (cont.isActive) cont.resumeWithException(SignerError(if (errorCode == BiometricPrompt.ERROR_USER_CANCELED || errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON || errorCode == BiometricPrompt.ERROR_CANCELED) "Cancelled: nothing was unsealed." else errString.toString()))
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Cancel")
            .setConfirmationRequired(false)
            .build()
        if (cipher != null) p.authenticate(info, BiometricPrompt.CryptoObject(cipher)) else p.authenticate(info)
        cont.invokeOnCancellation { p.cancelAuthentication() }
    }
}
