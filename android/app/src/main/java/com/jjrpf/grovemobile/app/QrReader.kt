package com.jjrpf.grovemobile.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

/**
 * Reads a QR code from a camera frame's brightness plane, and turns what it says into a bridge address.
 * A QR code reads the same turned any of four ways, so the frame's rotation doesn't matter.
 */
object QrReader {
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)

    /** The text of the QR code in a frame of `width` x `height` brightness bytes (`rowStride` bytes a row), or null if there is none. */
    fun decode(luminance: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        val reader = MultiFormatReader().apply { setHints(hints) }
        return try {
            val source = PlanarYUVLuminanceSource(luminance, rowStride, height, 0, 0, width, height, false)
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (e: NotFoundException) {
            null
        } catch (e: Exception) {
            null
        }
    }

    /** The bridge address a scanned text holds, or null: a code for anything but an https address is not a bridge. */
    fun bridgeAddress(text: String): String? = BridgeAddress.parse(text)
}
