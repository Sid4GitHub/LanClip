package com.lanclip.app.camera

const val MAX_CAPTURE_QUEUE_SIZE = 5
const val SHUTTER_COOLDOWN_MS = 500L

enum class ReserveOutcome {
    RESERVED,
    COOLDOWN,
    QUEUE_FULL,
}

data class CaptureReservation(
    val outcome: ReserveOutcome,
    val generation: Long = 0L,
    val remainingCooldownMs: Long = 0L,
)

data class EnqueueResult(
    val accepted: Boolean,
    val shouldStartWorker: Boolean = false,
)

data class CaptureQueueSnapshot(
    val hardwareCapturesPending: Int = 0,
    val queuedUploadCount: Int = 0,
) {
    val totalPending: Int
        get() = hardwareCapturesPending + queuedUploadCount
}

/**
 * Thread-safe bounded FIFO coordinator for non-crop camera captures.
 *
 * Tracks hardware reservations, queued raw frames, and the active worker slot under a single lock
 * so capacity checks (max 5), 500 ms monotonic shutter throttling, generation-guarded handoffs,
 * and synchronous wipe-on-drain teardown stay atomic and race-free.
 */
class CaptureQueue<T>(
    private val maxQueueSize: Int = MAX_CAPTURE_QUEUE_SIZE,
    private val cooldownMs: Long = SHUTTER_COOLDOWN_MS,
) {
    private val lock = Any()
    private val pendingItems = ArrayDeque<T>()
    private var hardwarePendingCount = 0
    private var activeWorkerItem = false
    private var workerRunning = false
    private var hasAcceptedTap = false
    private var lastAcceptedTapElapsedMs = 0L
    private var sessionGeneration = 0L

    fun tryReserveCapture(nowElapsedMs: Long): CaptureReservation = synchronized(lock) {
        if (hasAcceptedTap) {
            val elapsed = nowElapsedMs - lastAcceptedTapElapsedMs
            if (elapsed in 0L until cooldownMs) {
                return@synchronized CaptureReservation(
                    outcome = ReserveOutcome.COOLDOWN,
                    remainingCooldownMs = cooldownMs - elapsed,
                )
            }
        }
        val currentTotal = hardwarePendingCount + pendingItems.size + if (activeWorkerItem) 1 else 0
        if (currentTotal >= maxQueueSize) {
            return@synchronized CaptureReservation(outcome = ReserveOutcome.QUEUE_FULL)
        }
        hasAcceptedTap = true
        lastAcceptedTapElapsedMs = nowElapsedMs
        hardwarePendingCount += 1
        CaptureReservation(outcome = ReserveOutcome.RESERVED, generation = sessionGeneration)
    }

    fun completeReservation(generation: Long, item: T): EnqueueResult = synchronized(lock) {
        if (generation != sessionGeneration) {
            return@synchronized EnqueueResult(accepted = false, shouldStartWorker = false)
        }
        if (hardwarePendingCount > 0) {
            hardwarePendingCount -= 1
        }
        pendingItems.addLast(item)
        val shouldStart = !workerRunning
        workerRunning = true
        EnqueueResult(accepted = true, shouldStartWorker = shouldStart)
    }

    fun abortReservation(generation: Long) {
        synchronized(lock) {
            if (generation == sessionGeneration && hardwarePendingCount > 0) {
                hardwarePendingCount -= 1
            }
        }
    }

    fun pollNextOrStopWorker(): T? = synchronized(lock) {
        val next = pendingItems.removeFirstOrNull()
        if (next == null) {
            activeWorkerItem = false
            workerRunning = false
            null
        } else {
            activeWorkerItem = true
            next
        }
    }

    fun finishCurrentItem() {
        synchronized(lock) {
            activeWorkerItem = false
        }
    }

    fun markWorkerStopped() {
        synchronized(lock) {
            activeWorkerItem = false
            workerRunning = false
        }
    }

    /**
     * Atomically discards waiting items, resets active queue slots, and advances
     * [sessionGeneration] so any still-completing hardware capture from an aborted batch
     * cannot enter the queue after an error or unpair.
     */
    fun drainAndWipe(wipe: (T) -> Unit): Int {
        val toWipe: List<T>
        synchronized(lock) {
            sessionGeneration += 1L
            hardwarePendingCount = 0
            activeWorkerItem = false
            workerRunning = false
            toWipe = pendingItems.toList()
            pendingItems.clear()
        }
        for (item in toWipe) {
            wipe(item)
        }
        return toWipe.size
    }

    fun remainingCooldownMs(nowElapsedMs: Long): Long = synchronized(lock) {
        if (!hasAcceptedTap) return@synchronized 0L
        val elapsed = nowElapsedMs - lastAcceptedTapElapsedMs
        if (elapsed < 0L) 0L else (cooldownMs - elapsed).coerceAtLeast(0L)
    }

    fun snapshot(): CaptureQueueSnapshot = synchronized(lock) {
        CaptureQueueSnapshot(
            hardwareCapturesPending = hardwarePendingCount,
            queuedUploadCount = pendingItems.size + if (activeWorkerItem) 1 else 0,
        )
    }
}
