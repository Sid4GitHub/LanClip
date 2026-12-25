package com.lanclip.app

import com.lanclip.app.camera.CameraXImagePayloadProvider
import com.lanclip.app.camera.ImagePayloadEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import com.lanclip.app.camera.WipingOutputStream
import org.junit.Test

class ImageSizingTest {

    @Test
    fun targetMaxEdgeScalesMonotonicallyFrom50KbTo2900Kb() {
        assertEquals(720, CameraXImagePayloadProvider.targetMaxEdgeForKb(50))
        assertEquals(2048, CameraXImagePayloadProvider.targetMaxEdgeForKb(2900))
        assertTrue(
            CameraXImagePayloadProvider.targetMaxEdgeForKb(500) in 721..2047,
        )
    }

    @Test
    fun fitWithinByteBudgetShrinksQualityAndEdgeUntilUnder50Kb() {
        var sawSmallerEdge = false
        val result = CameraXImagePayloadProvider.fitWithinByteBudget(
            sourceLongestEdge = 2400,
            maxKb = 50,
        ) { edge, quality ->
            if (edge < 720) sawSmallerEdge = true
            // Synthetic size model proportional to edge^2 * quality so 720px@42 exceeds 50 KB
            val simulatedBytes = ((edge.toLong() * edge.toLong() * quality) / 300L).toInt()
            ByteArray(simulatedBytes) { 0x5A }
        }
        assertTrue(result.size <= 50 * 1024)
        assertTrue(sawSmallerEdge)
    }

    @Test
    fun sampleSizeKeepsLargePhotosWithinThePixelBudget() {
        val normal = ImagePayloadEncoder.DEFAULT_MAX_DECODE_PIXELS
        val low = ImagePayloadEncoder.LOW_MEMORY_MAX_DECODE_PIXELS
        fun sample(w: Int, h: Int, budget: Long, edge: Int = 4096) =
            ImagePayloadEncoder.computeInSampleSize(w, h, edge, budget)

        assertEquals(1, sample(4096, 4096, low))
        assertEquals(1, sample(4080, 3060, low))
        // 50 MP used to decode at full size.
        assertEquals(2, sample(8160, 6120, normal))
        assertEquals(2, sample(8160, 6120, low))
        // 108 MP
        assertEquals(2, sample(12000, 9000, normal))
        assertEquals(4, sample(12000, 9000, low))
        // A small KB limit allows a much smaller decode.
        assertEquals(8, sample(8160, 6120, normal, edge = 720))
    }

    @Test
    fun decodeIsRetriedOnceAtDoubleTheSampleSize() {
        val tried = mutableListOf<Int>()
        val result = ImagePayloadEncoder.retrySmallerOnOutOfMemory(2) { sample ->
            tried += sample
            if (tried.size == 1) throw OutOfMemoryError("simulated")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf(2, 4), tried)
    }

    @Test
    fun hopelessSizesAreSkippedAndTheResultStillFits() {
        val edges = mutableListOf<Int>()
        // A very detailed picture: far too big at the first size, even at low quality.
        val result = ImagePayloadEncoder.fitWithinByteBudget(4096, 100) { edge, quality ->
            edges += edge
            ByteArray((edge.toLong() * edge * quality / 40 * 9 / 10).toInt().coerceAtMost(4_000_000))
        }
        assertTrue(result.size <= 100 * 1024)
        assertTrue("sizes tried: ${edges.distinct()}", edges.distinct().size <= 3)
    }

    @Test
    fun jpegBufferKeepsItsContentWhileGrowingAndIsEmptyAfterAWipe() {
        val out = WipingOutputStream(4)
        val data = ByteArray(1000) { it.toByte() }
        out.write(data, 0, 3)
        out.write(data, 3, 997)
        assertArrayEquals(data, out.toByteArray())
        out.wipe()
        assertEquals(0, out.toByteArray().size)
    }
}
