package com.jjrpf.grovemobile.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// A chosen file becomes a text value only when today's bridges would take it as one.

private fun refused(r: FileRead) = (r as FileRead.Refused).why
private fun ok(r: FileRead) = (r as FileRead.Ok).file

class SecretFileTest {
    private val pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END PRIVATE KEY-----\n"

    @Test fun textFileBecomesTheValueExactly() {
        val f = ok(classifyPickedFile("key.pem", pem.toByteArray()))
        assertEquals(pem, f.text)
        assertEquals("key.pem", f.name)
        assertEquals(pem.length, f.size)
    }

    @Test fun nonAsciiUtf8Survives() {
        val f = ok(classifyPickedFile("n.txt", "héllo ✓".toByteArray()))
        assertEquals("héllo ✓", f.text)
        assertEquals("héllo ✓".toByteArray().size, f.size)
    }

    @Test fun theLimitIsInclusive() {
        assertTrue(classifyPickedFile("a", ByteArray(MAX_INPUT_BYTES) { 'a'.code.toByte() }) is FileRead.Ok)
        val over = classifyPickedFile("a", ByteArray(MAX_INPUT_BYTES + 1) { 'a'.code.toByte() })
        assertTrue(refused(over).contains("too big"))
        assertTrue(refused(over).contains("needs updating"))
    }

    @Test fun aFileLongerThanWhatWasReadIsRefused() {
        assertTrue(classifyPickedFile("a", ByteArray(10) { 'a'.code.toByte() }, truncated = true) is FileRead.Refused)
    }

    @Test fun binaryAndInvalidUtf8AreRefused() {
        assertTrue(refused(classifyPickedFile("k.p12", byteArrayOf(0x30, 0x82.toByte(), 0, 5))).contains("isn't a text file"))
        assertTrue(refused(classifyPickedFile("k", byteArrayOf(0x41, 0xC3.toByte(), 0x28))).contains("isn't a text file"))
    }

    @Test fun emptyIsRefused() {
        assertTrue(refused(classifyPickedFile("e", ByteArray(0))).contains("empty"))
    }

    @Test fun theContentsNeverReachToString() {
        val f = ok(classifyPickedFile("key.pem", pem.toByteArray()))
        assertFalse(f.toString().contains("PRIVATE"))
        assertFalse(f.toString().contains("MIIE"))
    }

    @Test fun sizeWords() {
        assertEquals("12 bytes", fileSizeWords(12))
        assertEquals("1.5 KB", fileSizeWords(1536))
    }

    @Test fun aChosenFileSealsLikeATypedValue() {
        val f = ok(classifyPickedFile("key.pem", pem.toByteArray()))
        val pub = java.util.Base64.getDecoder().decode("D6poTtKIZ7l/Smot7l34zpdOdrcBjj8iocTPJnhXDyA=")
        val a = sealInput(f.text.toByteArray(), pub, "id", "n", ByteArray(32) { 0x11 }, ByteArray(12) { 0x33 })
        val b = sealInput(pem.toByteArray(), pub, "id", "n", ByteArray(32) { 0x11 }, ByteArray(12) { 0x33 })
        assertTrue(a.contentEquals(b))
    }
}
