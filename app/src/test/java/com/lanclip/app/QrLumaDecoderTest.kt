package com.lanclip.app

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.lanclip.app.qr.QrLumaDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class QrLumaDecoderTest {
    private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val random = Random(7)
    private fun base64Url(length: Int) = String(CharArray(length) { alphabet[random.nextInt(64)] })

    /** Same size as a real pairing code: the ML-KEM key alone is 1184 bytes. */
    private val payload = """{"v":1,"host":"DESKTOP-ABCDEFG","ip":"192.168.100.200","port":54821,""" +
        """"sid":"${base64Url(22)}","x25519":"${base64Url(43)}","kem":"${base64Url(1579)}","exp":1798186150}"""

    private val width = 1280
    private val height = 960

    /** Draws the code turned by [degrees], applies a 3x3 blur, and pads each row to [stride]. */
    private fun frame(degrees: Double, stride: Int): ByteArray {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 4)
        val code = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0, hints)
        val scale = 5.0
        val rad = Math.toRadians(degrees)
        val sharp = Array(height) { y ->
            IntArray(width) { x ->
                val dx = x - width / 2.0
                val dy = y - height / 2.0
                val mx = ((dx * cos(rad) + dy * sin(rad)) / scale + code.width / 2.0).toInt()
                val my = ((-dx * sin(rad) + dy * cos(rad)) / scale + code.height / 2.0).toInt()
                val dark = mx in 0 until code.width && my in 0 until code.height && code.get(mx, my)
                if (dark) 40 else 215
            }
        }
        val out = ByteArray(stride * height) { 0x55 }
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            var sum = 0
            for (oy in -1..1) for (ox in -1..1) sum += sharp[y + oy][x + ox]
            out[y * stride + x] = (sum / 9.0).roundToInt().toByte()
        }
        return out
    }

    @Test
    fun decodesFullSizePairingCodeWhenRotatedBlurredAndPadded() {
        for (degrees in listOf(0.0, 90.0, 180.0, 270.0, 6.0)) {
            assertEquals("at $degrees degrees", payload, QrLumaDecoder.decode(frame(degrees, 1344), 1344, width, height))
        }
    }

    @Test
    fun acceptsMissingPaddingAfterLastRowAndRejectsShortFrames() {
        val full = frame(0.0, 1344)
        val trimmed = full.copyOf(full.size - (1344 - width))
        assertEquals(payload, QrLumaDecoder.decode(trimmed, 1344, width, height))
        assertNull(QrLumaDecoder.decode(full.copyOf(full.size / 2), 1344, width, height))
        assertNull(QrLumaDecoder.decode(ByteArray(width * height), width, width, height))
    }
}
