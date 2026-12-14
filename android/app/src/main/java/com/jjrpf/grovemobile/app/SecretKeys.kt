package com.jjrpf.grovemobile.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.lang.ref.WeakReference
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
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
        if (!supported) throw SignerError(why)
        val activity = PromptHost.activity ?: throw SignerError("Open the app to approve.")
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
        val authed = authenticate(activity, sig)
        return try {
            authed.update(text.toByteArray(Charsets.UTF_8))
            authed.sign()
        } catch (e: Exception) {
            throw SignerError("Signing failed: ${e.message ?: "unknown error"}.")
        }
    }

    private suspend fun authenticate(activity: FragmentActivity, sig: Signature): Signature = suspendCancellableCoroutine { cont ->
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
            .setTitle("Approve this secret")
            .setSubtitle("The agent gets it only if you do")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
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
