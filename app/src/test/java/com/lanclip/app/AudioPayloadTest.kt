package com.lanclip.app

import com.lanclip.app.audio.BUNDLE_ENVELOPE_VERSION
import com.lanclip.app.audio.ChunkedPcmBuffer
import com.lanclip.app.audio.MediaBundleEncoder
import com.lanclip.app.audio.WavEncoder
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.ui.formatAudioSizeKb
import com.lanclip.app.ui.formatDurationMs
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioPayloadTest {

    @Test
    fun chunkedPcmBufferSpansChunksRespectsCapAndWipesOnDrain() {
        val buf = ChunkedPcmBuffer(maxBytes = 10, chunkSize = 4)
        assertEquals(4, buf.append(byteArrayOf(1, 2, 3, 4), 4))
        assertEquals(4, buf.append(byteArrayOf(5, 6, 7, 8), 4))
        // Cap leaves room for only 2 bytes
        assertEquals(2, buf.append(byteArrayOf(9, 10, 11, 12), 4))
        assertEquals(10, buf.totalBytes)

        val drained = buf.drainIntoContiguousAndWipe()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), drained)
        assertEquals(0, buf.totalBytes)
        assertEquals(0, buf.drainIntoContiguousAndWipe().size)
    }

    @Test
    fun wavEncoderProducesCanonical44ByteRiffHeader() {
        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val wav = WavEncoder.encodePcm16Mono(pcm, sampleRateHz = 16_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val le = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, le.getInt(4))
        assertEquals(16, le.getInt(16)) // fmt size
        assertEquals(1, le.getShort(20).toInt()) // PCM
        assertEquals(1, le.getShort(22).toInt()) // Mono
        assertEquals(16_000, le.getInt(24)) // Sample rate
        assertEquals(32_000, le.getInt(28)) // Byte rate
        assertEquals(2, le.getShort(32).toInt()) // Block align
        assertEquals(16, le.getShort(34).toInt()) // Bits per sample
        assertEquals(pcm.size, le.getInt(40)) // Data length
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))

        assertThrows(IllegalArgumentException::class.java) {
            WavEncoder.encodePcm16Mono(byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun mediaBundleEncoderMatchesRustWireEnvelopeExactly() {
        val img = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val wav = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x00)
        val bundle = MediaBundleEncoder.encode(FrameCipher.FLAG_JPEG, img, wav)

        assertEquals(10 + img.size + wav.size, bundle.size)
        val be = ByteBuffer.wrap(bundle).order(ByteOrder.BIG_ENDIAN)
        assertEquals(BUNDLE_ENVELOPE_VERSION, be.get())
        assertEquals(FrameCipher.FLAG_JPEG, be.get())
        assertEquals(img.size, be.getInt())
        val readImg = ByteArray(img.size)
        be.get(readImg)
        assertArrayEquals(img, readImg)
        assertEquals(wav.size, be.getInt())
        val readWav = ByteArray(wav.size)
        be.get(readWav)
        assertArrayEquals(wav, readWav)
        assertEquals(0, be.remaining())

        assertThrows(IllegalArgumentException::class.java) {
            MediaBundleEncoder.encode(FrameCipher.FLAG_AUDIO_WAV, img, wav)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MediaBundleEncoder.encode(FrameCipher.FLAG_JPEG, ByteArray(0), wav)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MediaBundleEncoder.encode(FrameCipher.FLAG_JPEG, img, ByteArray(0))
        }
    }

    @Test
    fun formatsDurationAndSizeCleanly() {
        assertEquals("00:00", formatDurationMs(0L))
        assertEquals("00:14", formatDurationMs(14_900L))
        assertEquals("02:00", formatDurationMs(120_000L))
        assertEquals("0 KB", formatAudioSizeKb(0))
        assertEquals("1 KB", formatAudioSizeKb(1))
        assertEquals("2 KB", formatAudioSizeKb(1025))
    }
}
