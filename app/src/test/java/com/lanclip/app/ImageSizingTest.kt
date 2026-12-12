package com.lanclip.app

import com.lanclip.app.camera.CameraXImagePayloadProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
}
