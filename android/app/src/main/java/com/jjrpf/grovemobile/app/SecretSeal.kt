package com.jjrpf.grovemobile.app

import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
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

/** The hybrid seals (X25519 + ML-KEM-768): used only when the request offers a second key, else the v1 seals above, byte for byte as before. */
const val INPUT_VERSION_V2 = "grove-input-v2"
const val VAULT_VERSION_V2 = "grove-vault-v2"
const val KEM_PUBLIC_BYTES = 1184
const val KEM_CIPHERTEXT_BYTES = 1088
const val TOGETHER_VERSION = "grove-together-v1"

/** The longest value (bytes) the bridge accepts. */
const val MAX_INPUT_BYTES = 4096

/** Seals a file in pieces of this many bytes, so progress can be shown and a cancel takes effect between them. */
const val SEAL_CHUNK = 64 * 1024

/**
 * Told as sealing goes: [done] of [total] plaintext bytes are sealed. It may throw a CancellationException to stop the sealing
 * (nothing is kept of a stopped one); it runs on the sealing thread, so it must not touch the screen.
 */
fun interface SealProgress { fun at(done: Int, total: Int) }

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

/** The hybrid key: HKDF input `ss1 || ss2`, salt `epk || pubkey || pubkey2 || ct`, info `<label>\n<request id>`. */
internal fun hybridKey(ss1: ByteArray, ss2: ByteArray, epk: ByteArray, pubkey: ByteArray, pubkey2: ByteArray, ct: ByteArray, requestId: String, label: String): ByteArray =
    hkdf32(ss1 + ss2, epk + pubkey + pubkey2 + ct, "$label\n$requestId".toByteArray(Charsets.UTF_8))

/** The raw 1184 bytes of a base64 ML-KEM-768 encapsulation key, or null when it isn't one (the caller then refuses; it never falls back silently). */
fun rawKemKey(b64: String): ByteArray? {
    val raw = try { java.util.Base64.getDecoder().decode(b64) } catch (e: IllegalArgumentException) { return null }
    return if (raw.size == KEM_PUBLIC_BYTES) raw else null
}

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
    maxBytes: Int = MAX_INPUT_BYTES,
    progress: SealProgress? = null,
): ByteArray = sealWith(INPUT_VERSION, value, pubkey, requestId, nonce, ephemeral, iv, maxBytes, progress)

/** The same, for the vault ("grove-vault-v1"): the unseal key or a value to remember, sealed to the request's one-time [vaultKey]. */
fun sealVault(
    value: ByteArray, vaultKey: ByteArray, requestId: String, nonce: String,
    ephemeral: ByteArray = randomBytes(32),
    iv: ByteArray = randomBytes(12),
    maxBytes: Int = MAX_INPUT_BYTES,
    progress: SealProgress? = null,
): ByteArray = sealWith(VAULT_VERSION, value, vaultKey, requestId, nonce, ephemeral, iv, maxBytes, progress)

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

/** An ML-KEM-768 key pair of this phone's, for a vault box to come back hybrid: [publicRaw] is sent as `recipient2`, [privateKey] opens the answer. */
class KemPair(val privateKey: MLKEMPrivateKeyParameters, val publicRaw: ByteArray)

fun newKem768(random: SecureRandom = SecureRandom()): KemPair {
    val gen = MLKEMKeyPairGenerator().apply { init(MLKEMKeyGenerationParameters(random, MLKEMParameters.ml_kem_768)) }
    val pair = gen.generateKeyPair()
    return KemPair(pair.private as MLKEMPrivateKeyParameters, (pair.public as MLKEMPublicKeyParameters).encoded)
}

/**
 * Seals [value] under [label] (`grove-input-v2` or `grove-vault-v2`) to the X25519 key [pubkey] and the ML-KEM-768 key [pubkey2]:
 * `epk (32) || kemCt (1088) || iv (12) || encrypted value || tag (16)`. [ephemeral], [iv] and [kemRandom] are made fresh unless a test pins them.
 */
fun sealHybrid(
    label: String, value: ByteArray, pubkey: ByteArray, pubkey2: ByteArray, requestId: String, nonce: String,
    ephemeral: ByteArray = randomBytes(32),
    iv: ByteArray = randomBytes(12),
    kemRandom: SecureRandom = SecureRandom(),
    maxBytes: Int = MAX_INPUT_BYTES,
    progress: SealProgress? = null,
): ByteArray {
    require(value.size <= maxBytes) { "That value is too long to send." }
    val encapsulated = MLKEMGenerator(kemRandom).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, pubkey2))
    val ct = encapsulated.encapsulation
    val ss2 = encapsulated.secret
    val epk = x25519(ephemeral, BASE_POINT)
    val key = hybridKey(x25519(ephemeral, pubkey), ss2, epk, pubkey, pubkey2, ct, requestId, label)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD("$requestId\n$nonce".toByteArray(Charsets.UTF_8))
    return encryptAfter(cipher, epk + ct + iv, value, progress)
}

fun sealInputV2(value: ByteArray, pubkey: ByteArray, pubkey2: ByteArray, requestId: String, nonce: String, maxBytes: Int = MAX_INPUT_BYTES, progress: SealProgress? = null): ByteArray =
    sealHybrid(INPUT_VERSION_V2, value, pubkey, pubkey2, requestId, nonce, maxBytes = maxBytes, progress = progress)

fun sealVaultV2(value: ByteArray, vaultKey: ByteArray, vaultKey2: ByteArray, requestId: String, nonce: String, maxBytes: Int = MAX_INPUT_BYTES, progress: SealProgress? = null): ByteArray =
    sealHybrid(VAULT_VERSION_V2, value, vaultKey, vaultKey2, requestId, nonce, maxBytes = maxBytes, progress = progress)

/**
 * Opens a hybrid box ([label]) made to the X25519 pair ([privateRaw], [publicRaw]) and the ML-KEM pair ([kemPrivate], [kemPublic]).
 * Null when it isn't this request's or was altered.
 */
fun openHybrid(label: String, sealed: ByteArray, privateRaw: ByteArray, publicRaw: ByteArray, kemPrivate: MLKEMPrivateKeyParameters, kemPublic: ByteArray, requestId: String, nonce: String): ByteArray? {
    if (sealed.size < 32 + KEM_CIPHERTEXT_BYTES + 12 + 16) return null
    return try {
        val epk = sealed.copyOfRange(0, 32)
        val ct = sealed.copyOfRange(32, 32 + KEM_CIPHERTEXT_BYTES)
        val ivAt = 32 + KEM_CIPHERTEXT_BYTES
        val iv = sealed.copyOfRange(ivAt, ivAt + 12)
        val ss2 = MLKEMExtractor(kemPrivate).extractSecret(ct)
        val key = hybridKey(x25519(privateRaw, epk), ss2, epk, publicRaw, kemPublic, ct, requestId, label)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$requestId\n$nonce".toByteArray(Charsets.UTF_8))
        cipher.doFinal(sealed, ivAt + 12, sealed.size - ivAt - 12)
    } catch (e: Exception) {
        null
    }
}

private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

private fun sealWith(label: String, value: ByteArray, pubkey: ByteArray, requestId: String, nonce: String, ephemeral: ByteArray, iv: ByteArray, maxBytes: Int, progress: SealProgress?): ByteArray {
    require(value.size <= maxBytes) { "That value is too long to send." }
    val epk = x25519(ephemeral, BASE_POINT)
    val key = inputKey(x25519(ephemeral, pubkey), epk, pubkey, requestId, label)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD("$requestId\n$nonce".toByteArray(Charsets.UTF_8))
    return encryptAfter(cipher, epk + iv, value, progress)
}

/**
 * [prefix] followed by [value] encrypted with [cipher] (its tag at the end): the same bytes `prefix + cipher.doFinal(value)` gives, made in
 * [SEAL_CHUNK] pieces so [progress] hears of each and may stop it. Only the sealed result is returned; the value is the caller's to wipe.
 */
private fun encryptAfter(cipher: Cipher, prefix: ByteArray, value: ByteArray, progress: SealProgress?): ByteArray {
    val out = ByteArray(prefix.size + cipher.getOutputSize(value.size))
    prefix.copyInto(out)
    var at = prefix.size
    var pos = 0
    while (pos < value.size) {
        progress?.at(pos, value.size)
        val n = minOf(SEAL_CHUNK, value.size - pos)
        at += cipher.update(value, pos, n, out, at)
        pos += n
    }
    progress?.at(value.size, value.size)
    at += cipher.doFinal(out, at)
    return if (at == out.size) out else out.copyOf(at)
}

/** What a device signs to provide a value, byte for byte what the bridge checks: every field that makes it this request's, and a hash of the ciphertext. */
fun inputText(r: PendingSecret, ciphertext: ByteArray, version: String = if (r.pubkey2.isEmpty()) INPUT_VERSION else INPUT_VERSION_V2, filename: String? = null): String =
    // A file adds its kind and name (`file`, then the name), so a relay can't turn a text into a file, or rename one; a text value's text is what it always was.
    (listOf(version, r.id, r.name, r.nonce, r.expires.toString(), r.fingerprint, hex(sha256(ciphertext))) + (if (filename != null) listOf("file", filename) else emptyList())).joinToString("\n")

/** What a device signs to remember a typed value and hand it to its asker in one go: the vault text and the input text, as each is built alone (the bridge's `togetherText`). */
fun togetherText(vault: String, input: String): String = listOf(TOGETHER_VERSION, vault, input).joinToString("\n")
