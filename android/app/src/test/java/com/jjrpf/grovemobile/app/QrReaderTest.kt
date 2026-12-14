package com.jjrpf.grovemobile.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrReaderTest {
    /** A camera-like frame: dark modules 0, light 255, a quiet zone and extra bytes at the end of each row, like a real stride. */
    private fun frame(text: String, scale: Int = 6, pad: Int = 5): Triple<ByteArray, Int, Pair<Int, Int>> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 4))
        val w = m.width * scale
        val h = m.height * scale
        val stride = w + pad
        val bytes = ByteArray(stride * h) { 0x80.toByte() }
        for (y in 0 until h) for (x in 0 until w) bytes[y * stride + x] = if (m.get(x / scale, y / scale)) 0 else 255.toByte()
        return Triple(bytes, stride, w to h)
    }

    @Test fun `a code in a frame is read`() {
        val (bytes, stride, size) = frame("https://box.tail1234.ts.net")
        assertEquals("https://box.tail1234.ts.net", QrReader.decode(bytes, stride, size.first, size.second))
    }

    @Test fun `a frame with no code gives nothing`() {
        val blank = ByteArray(200 * 200) { 255.toByte() }
        assertNull(QrReader.decode(blank, 200, 200, 200))
    }

    @Test fun `only an https address is a bridge`() {
        assertEquals("https://box.tail1234.ts.net", QrReader.bridgeAddress("https://box.tail1234.ts.net"))
        assertEquals("https://box.tail1234.ts.net:8443", QrReader.bridgeAddress("https://Box.tail1234.ts.net:8443/"))
        assertNull(QrReader.bridgeAddress("http://box.tail1234.ts.net"))
        assertNull(QrReader.bridgeAddress("WIFI:T:WPA;S:cafe;P:secret;;"))
        assertNull(QrReader.bridgeAddress("two words"))
    }
}
