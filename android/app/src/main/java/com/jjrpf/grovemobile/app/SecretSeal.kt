package com.jjrpf.grovemobile.app

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Typing a secret on the phone: the value is sealed to the one process that asked ("grove-input-v1",
// as grove-bridge's docs/bridge-protocol.md "Secrets" describes it, byte for byte), so the bridge
// relays ciphertext it cannot open. Plain JVM crypto (X25519, HKDF-SHA256, AES-256-GCM), tested on the
// JVM against vectors made by the bridge's own code. The Keystore signature over the result is
// SecretKeys.kt's job; nothing here keeps a value.

const val INPUT_VERSION = "grove-input-v1"

/** The vault's seal: the same shape under its own label, so a ciphertext of one can never be taken for the other. */
const val VAULT_VERSION = "grove-vault-v1"
const val TOGETHER_VERSION = "grove-together-v1"

/** The longest value (bytes) the bridge accepts. */
const val MAX_INPUT_BYTES = 4096

private val SPKI_X25519 = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00)
private val PKCS8_X25519 = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x04, 0x22, 0x04, 0x20)
private val BASE_POINT = ByteArray(32).also { it[0] = 9 }

/** X25519 of a raw 32-byte private scalar and a raw 32-byte public key. */
internal fun x25519(sk: ByteArray, pk: ByteArray): ByteArray {
    val kf = KeyFactory.getInstance("X25519")
    val agreement = KeyAgreement.getInstance("X25519")
    agreement.init(kf.generatePrivate(PKCS8EncodedKeySpec(PKCS8_X25519 + sk)))
    agreement.doPhase(kf.generatePublic(X509EncodedKeySpec(SPKI_X25519 + pk)), true)
    return agreement.generateSecret()
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

/** HKDF-SHA256 (RFC 5869) for one 32-byte block, which is all a key needs. */
internal fun hkdf32(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray =
    hmac(hmac(salt, ikm), info + byteArrayOf(1))

internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** The key a value is sealed under: shared with the asker's key, bound to this request (and to [label], which kind of seal it is). */
internal fun inputKey(shared: ByteArray, epk: ByteArray, pubkey: ByteArray, requestId: String, label: String = INPUT_VERSION): ByteArray =
    hkdf32(shared, epk + pubkey, "$label\n$requestId".toByteArray(Charsets.UTF_8))

/** The raw 32 bytes of a base64 X25519 public key, or null when it isn't one. */
fun rawRequesterKey(b64: String): ByteArray? {
    val raw = try { java.util.Base64.getDecoder().decode(b64) } catch (e: IllegalArgumentException) { return null }
    return if (raw.size == 32 && raw.any { it.toInt() != 0 }) raw else null
}

/** A short code for a public key, four groups of four hex digits (`A1B2-C3D4-E5F6-0789`): the phone and the asker both show it. */
fun inputFingerprint(raw: ByteArray): String =
    hex(sha256(raw)).take(16).uppercase().chunked(4).joinToString("-")

/**
 * Seals [value] to [pubkey] (the asker's raw X25519 key) for request [requestId] with [nonce]:
 * `epk (32) || iv (12) || encrypted value || tag (16)`. [ephemeral] (a raw 32-byte private scalar) and
 * [iv] are made fresh unless a test pins them.
 */
fun sealInput(
    value: ByteArray, pubkey: ByteArray, requestId: String, nonce: String,
    ephemeral: ByteArray = randomBytes(32),
    iv: ByteArray = randomBytes(12),
): ByteArray = sealWith(INPUT_VERSION, value, pubkey, requestId, nonce, ephemeral, iv)

/** The same, for the vault ("grove-vault-v1"): the unseal key or a value to remember, sealed to the request's one-time [vaultKey]. */
fun sealVault(
    value: ByteArray, vaultKey: ByteArray, requestId: String, nonce: String,
    ephemeral: ByteArray = randomBytes(32),
    iv: ByteArray = randomBytes(12),
): ByteArray = sealWith(VAULT_VERSION, value, vaultKey, requestId, nonce, ephemeral, iv)

/**
 * Opens a vault seal made to the public key [publicRaw] whose private half is [privateRaw]: what the
 * bridge sends back at setup (sealed to the one-time key this phone gave). Null when it isn't this
 * request's, or was altered. The same derivation the bridge uses to open what the phone sealed.
 */
fun openVault(sealed: ByteArray, privateRaw: ByteArray, publicRaw: ByteArray, requestId: String, nonce: String): ByteArray? {
    if (sealed.size < 32 + 12 + 16) return null
    return try {
        val epk = sealed.copyOfRange(0, 32)
        val iv = sealed.copyOfRange(32, 44)
        val key = inputKey(x25519(privateRaw, epk), epk, publicRaw, requestId, VAULT_VERSION)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$requestId\n$nonce".toByteArray(Charsets.UTF_8))
        cipher.doFinal(sealed, 44, sealed.size - 44)
    } catch (e: Exception) {
        null
    }
}

/** A fresh X25519 key pair as raw bytes: (private, public). */
fun newX25519(): Pair<ByteArray, ByteArray> {
    val sk = randomBytes(32)
    return sk to x25519(sk, BASE_POINT)
}

private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

private fun sealWith(label: String, value: ByteArray, pubkey: ByteArray, requestId: String, nonce: String, ephemeral: ByteArray, iv: ByteArray): ByteArray {
    require(value.size <= MAX_INPUT_BYTES) { "That value is too long to send." }
    val epk = x25519(ephemeral, BASE_POINT)
    val key = inputKey(x25519(ephemeral, pubkey), epk, pubkey, requestId, label)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD("$requestId\n$nonce".toByteArray(Charsets.UTF_8))
    return epk + iv + cipher.doFinal(value)
}

/** What a device signs to provide a value, byte for byte what the bridge checks: every field that makes it this request's, and a hash of the ciphertext. */
fun inputText(r: PendingSecret, ciphertext: ByteArray): String =
    listOf(INPUT_VERSION, r.id, r.name, r.nonce, r.expires.toString(), r.fingerprint, hex(sha256(ciphertext))).joinToString("\n")

/** What a device signs to remember a typed value and hand it to its asker in one go: the vault text and the input text, as each is built alone (the bridge's `togetherText`). */
fun togetherText(vault: String, input: String): String = listOf(TOGETHER_VERSION, vault, input).joinToString("\n")
