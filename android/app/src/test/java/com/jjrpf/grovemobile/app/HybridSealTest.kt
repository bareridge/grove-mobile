package com.jjrpf.grovemobile.app

import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

// grove-input-v2 / grove-vault-v2 (hybrid X25519 + ML-KEM-768): the shared vectors from grove's protocol/v1/vectors, made by
// another implementation, are opened here; and what this phone seals is opened by this phone's own reader.

private fun vector(name: String) = JSONObject(HybridSealTest::class.java.getResource("/vectors/$name")!!.readText())
private fun b64(s: String) = Base64.getDecoder().decode(s)

/** A random source that hands out [seed] once, so a key pair is made from a fixed 64-byte seed (d || z), as the vectors' keys were. */
private fun seeded(seed: ByteArray) = object : SecureRandom() {
    var at = 0
    override fun nextBytes(bytes: ByteArray) {
        System.arraycopy(seed, at, bytes, 0, bytes.size)
        at += bytes.size
    }
}

private fun kemFromSeed(seed: ByteArray): KemPair {
    val gen = MLKEMKeyPairGenerator().apply { init(MLKEMKeyGenerationParameters(seeded(seed), MLKEMParameters.ml_kem_768)) }
    val pair = gen.generateKeyPair()
    return KemPair(pair.private as MLKEMPrivateKeyParameters, (pair.public as MLKEMPublicKeyParameters).encoded)
}

class HybridSealTest {
    @Test fun theSeedMakesTheVectorsKey() {
        val v = vector("input-v2.json")
        assertArrayEquals(b64(v.getString("pubkey2")), kemFromSeed(b64(v.getString("kemSeed"))).publicRaw)
    }

    @Test fun opensTheSharedInputVector() {
        val v = vector("input-v2.json")
        val kem = kemFromSeed(b64(v.getString("kemSeed")))
        val plain = openHybrid(INPUT_VERSION_V2, b64(v.getString("ciphertext")), b64(v.getString("askerPrivateKey")), b64(v.getString("askerPublicKey")),
            kem.privateKey, kem.publicRaw, v.getString("request"), v.getString("nonce"))
        assertNotNull(plain)
        assertEquals(v.getString("plaintext"), String(plain!!, Charsets.UTF_8))
    }

    @Test fun theInputVectorsSignedTextIsBuiltTheSameWay() {
        val v = vector("input-v2.json")
        val r = PendingSecret(v.getString("request"), "", "", v.getString("nonce"), v.getLong("expires"), "", "", "", "",
            kind = "input", name = v.getString("name"), pubkey = v.getString("askerPublicKey"), fingerprint = v.getString("fingerprint"), pubkey2 = v.getString("pubkey2"))
        assertEquals(v.getString("signedText"), inputText(r, b64(v.getString("ciphertext"))))
        assertEquals(v.getString("fingerprint"), inputFingerprint(b64(v.getString("askerPublicKey"))))
    }

    @Test fun opensTheSharedVaultVector() {
        val v = vector("vault-v2.json")
        val kem = kemFromSeed(b64(v.getString("recipient2Seed")))
        assertArrayEquals(b64(v.getString("recipient2")), kem.publicRaw)
        val plain = openHybrid(VAULT_VERSION_V2, b64(v.getString("box")), b64(v.getString("recipientPrivateKey")), b64(v.getString("recipient")),
            kem.privateKey, kem.publicRaw, v.getString("request"), v.getString("nonce"))
        assertEquals(v.getString("plaintext"), String(plain!!, Charsets.UTF_8))
    }

    @Test fun theVaultVectorsSignedTextIsBuiltTheSameWay() {
        val v = vector("vault-v2.json")
        val r = PendingSecret(v.getString("request"), "", "", v.getString("nonce"), v.getLong("expires"), "", "", "", "",
            kind = "vault", op = v.getString("op"), name = v.getString("name"), fingerprint = v.getString("fingerprint"))
        assertEquals(v.getString("signedText"), vaultText(r, null, null, v.getString("recipient"), VAULT_VERSION_V2, v.getString("recipient2")))
    }

    @Test fun aV1TextIsUnchanged() {
        val r = PendingSecret("id", "", "", "n", 5L, "", "", "", "", kind = "vault", op = "list", fingerprint = "F")
        assertEquals("grove-vault-v1\nid\nlist\n\nn\n5\nF\n\n\n", vaultText(r, null, null, ""))
    }

    @Test fun sealsAndOpensWhatItSealed() {
        val (sk, pk) = newX25519()
        val kem = newKem768()
        val sealed = sealInputV2("hunter2 ✓".toByteArray(), pk, kem.publicRaw, "req", "nonce")
        assertEquals(32 + KEM_CIPHERTEXT_BYTES + 12 + "hunter2 ✓".toByteArray().size + 16, sealed.size)
        assertEquals("hunter2 ✓", String(openHybrid(INPUT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "req", "nonce")!!, Charsets.UTF_8))
    }

    @Test fun aBoxIsBoundToItsLabelItsRequestAndItsNonce() {
        val (sk, pk) = newX25519()
        val kem = newKem768()
        val sealed = sealVaultV2("v".toByteArray(), pk, kem.publicRaw, "req", "nonce")
        assertNotNull(openHybrid(VAULT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "req", "nonce"))
        assertNull(openHybrid(INPUT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "req", "nonce"))
        assertNull(openHybrid(VAULT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "other", "nonce"))
        assertNull(openHybrid(VAULT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "req", "other"))
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertNull(openHybrid(VAULT_VERSION_V2, sealed, sk, pk, kem.privateKey, kem.publicRaw, "req", "nonce"))
    }

    @Test fun onlyAWholeKemKeyIsAccepted() {
        assertNull(rawKemKey("AAAA"))
        assertNull(rawKemKey("not base64!"))
        assertTrue(rawKemKey(Base64.getEncoder().encodeToString(newKem768().publicRaw)) != null)
    }
}
