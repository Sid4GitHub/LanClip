package com.lanclip.app

import com.lanclip.app.camera.CaptureQueue
import com.lanclip.app.camera.MAX_CAPTURE_QUEUE_SIZE
import com.lanclip.app.camera.ReserveOutcome
import com.lanclip.app.camera.SHUTTER_COOLDOWN_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureQueueTest {

    private class FakeFrame(val id: Int) {
        var wiped: Boolean = false
    }

    @Test
    fun enforcesMonotonic500MsCooldownAcrossTaps() {
        val queue = CaptureQueue<FakeFrame>()

        val first = queue.tryReserveCapture(nowElapsedMs = 1_000L)
        assertEquals(ReserveOutcome.RESERVED, first.outcome)
        assertEquals(500L, SHUTTER_COOLDOWN_MS)
        assertEquals(500L, queue.remainingCooldownMs(1_000L))

        val tooEarly1 = queue.tryReserveCapture(nowElapsedMs = 1_100L)
        assertEquals(ReserveOutcome.COOLDOWN, tooEarly1.outcome)
        assertEquals(400L, tooEarly1.remainingCooldownMs)

        val tooEarly499 = queue.tryReserveCapture(nowElapsedMs = 1_499L)
        assertEquals(ReserveOutcome.COOLDOWN, tooEarly499.outcome)
        assertEquals(1L, tooEarly499.remainingCooldownMs)

        assertEquals(0L, queue.remainingCooldownMs(1_500L))
        val second = queue.tryReserveCapture(nowElapsedMs = 1_500L)
        assertEquals(ReserveOutcome.RESERVED, second.outcome)
        assertEquals(2, queue.snapshot().hardwareCapturesPending)
    }

    @Test
    fun enforcesFiveItemCapAcrossHardwareQueuedAndActiveWorkerSlots() {
        val queue = CaptureQueue<FakeFrame>()
        assertEquals(5, MAX_CAPTURE_QUEUE_SIZE)

        var now = 1_000L
        for (i in 1..MAX_CAPTURE_QUEUE_SIZE) {
            val res = queue.tryReserveCapture(now)
            assertEquals(ReserveOutcome.RESERVED, res.outcome)
            val enq = queue.completeReservation(res.generation, FakeFrame(i))
            assertTrue(enq.accepted)
            assertEquals(i == 1, enq.shouldStartWorker)
            now += SHUTTER_COOLDOWN_MS
        }

        assertEquals(5, queue.snapshot().totalPending)
        val sixth = queue.tryReserveCapture(now)
        assertEquals(ReserveOutcome.QUEUE_FULL, sixth.outcome)

        // Worker picks up item 1: activeWorker still keeps totalPending == 5 until item finishes upload.
        val active = queue.pollNextOrStopWorker()
        assertEquals(1, active?.id)
        assertEquals(5, queue.snapshot().totalPending)
        assertEquals(ReserveOutcome.QUEUE_FULL, queue.tryReserveCapture(now).outcome)

        // Completing item 1 frees one slot cleanly (4 remaining -> 80%).
        queue.finishCurrentItem()
        assertEquals(4, queue.snapshot().totalPending)
        val next = queue.tryReserveCapture(now)
        assertEquals(ReserveOutcome.RESERVED, next.outcome)
        assertEquals(5, queue.snapshot().totalPending)
    }

    @Test
    fun preservesFifoOrderAndRestartsWorkerAfterIdleDrain() {
        val queue = CaptureQueue<FakeFrame>()

        val r1 = queue.tryReserveCapture(100L)
        val r2 = queue.tryReserveCapture(600L)
        assertTrue(queue.completeReservation(r1.generation, FakeFrame(10)).shouldStartWorker)
        assertFalse(queue.completeReservation(r2.generation, FakeFrame(20)).shouldStartWorker)

        assertEquals(10, queue.pollNextOrStopWorker()?.id)
        queue.finishCurrentItem()
        assertEquals(20, queue.pollNextOrStopWorker()?.id)
        queue.finishCurrentItem()

        // Empty poll marks worker stopped so next enqueue restarts worker cleanly.
        assertNull(queue.pollNextOrStopWorker())
        assertEquals(0, queue.snapshot().totalPending)

        val r3 = queue.tryReserveCapture(1_200L)
        assertTrue(queue.completeReservation(r3.generation, FakeFrame(30)).shouldStartWorker)
        assertEquals(30, queue.pollNextOrStopWorker()?.id)
    }

    @Test
    fun drainAndWipeClearsWaitingFramesAndRejectsStaleHardwareGenerations() {
        val queue = CaptureQueue<FakeFrame>()

        val r1 = queue.tryReserveCapture(100L)
        val r2 = queue.tryReserveCapture(600L)
        val r3InFlight = queue.tryReserveCapture(1_100L)

        val f1 = FakeFrame(1)
        val f2 = FakeFrame(2)
        queue.completeReservation(r1.generation, f1)
        queue.completeReservation(r2.generation, f2)
        assertEquals(1, queue.snapshot().hardwareCapturesPending)
        assertEquals(2, queue.snapshot().queuedUploadCount)

        val discarded = queue.drainAndWipe { it.wiped = true }
        assertEquals(2, discarded)
        assertTrue(f1.wiped)
        assertTrue(f2.wiped)
        assertEquals(0, queue.snapshot().totalPending)

        // If r3's camera exposure completes after drain, generation check rejects it cleanly.
        val late = FakeFrame(3)
        val enqLate = queue.completeReservation(r3InFlight.generation, late)
        assertFalse(enqLate.accepted)
        assertFalse(enqLate.shouldStartWorker)
        assertEquals(0, queue.snapshot().totalPending)
    }

    private fun CaptureQueue<FakeFrame>.add(id: Int): FakeFrame = FakeFrame(id).also {
        completeReservation(tryReserveCapture(id * SHUTTER_COOLDOWN_MS).generation, it)
    }

    @Test
    fun aFailedItemGoesBackInFrontAndWaitsForResume() {
        val queue = CaptureQueue<FakeFrame>()
        val first = queue.add(1)
        queue.add(2)
        val inFlight = queue.tryReserveCapture(2_000L)

        assertEquals(1, queue.pollNextOrStopWorker()?.id)
        assertTrue(queue.requeueAndPause(first))
        assertNull(queue.pollNextOrStopWorker())
        assertTrue(queue.snapshot().paused)
        assertEquals(3, queue.snapshot().totalPending)

        // A capture that was already running may join, but starts nothing. New ones are refused.
        val joined = queue.completeReservation(inFlight.generation, FakeFrame(3))
        assertTrue(joined.accepted)
        assertFalse(joined.shouldStartWorker)
        assertEquals(ReserveOutcome.PAUSED, queue.tryReserveCapture(9_000L).outcome)

        assertTrue(queue.resume())
        assertEquals(listOf(1, 2, 3), List(3) { queue.pollNextOrStopWorker()?.id })
        assertFalse(first.wiped)
    }

    @Test
    fun aPauseEndsWithItsLastPhoto() {
        val queue = CaptureQueue<FakeFrame>()
        queue.pause()
        assertFalse(queue.snapshot().paused)

        val held = queue.add(1)
        queue.pollNextOrStopWorker()
        queue.pause()
        assertTrue(queue.snapshot().paused)
        queue.finishCurrentItem()
        assertFalse(queue.snapshot().paused)

        queue.add(2)
        queue.pollNextOrStopWorker()
        queue.drainAndWipe { it.wiped = true }
        // Discarded in the meantime, so the worker keeps and wipes it.
        assertFalse(queue.requeueAndPause(held))
        assertEquals(0, queue.snapshot().totalPending)
        assertFalse(queue.snapshot().paused)
    }

    @Test
    fun abortReservationReleasesSlotCleanlyOnCaptureCancelOrError() {
        val queue = CaptureQueue<FakeFrame>()
        val res = queue.tryReserveCapture(1_000L)
        assertEquals(1, queue.snapshot().hardwareCapturesPending)

        queue.abortReservation(res.generation)
        assertEquals(0, queue.snapshot().totalPending)
        // Idempotent against repeated abort calls.
        queue.abortReservation(res.generation)
        assertEquals(0, queue.snapshot().totalPending)
    }
}
