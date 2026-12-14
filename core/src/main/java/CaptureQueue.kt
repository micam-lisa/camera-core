package org.micam.lisa.core

/** What [CameraCore.takePhoto] should do with a new capture request. */
enum class CaptureDecision {
    /** Bound and idle: execute immediately. */
    EXECUTE,

    /** Binding (rebind in flight) or another capture running: queue FIFO. */
    QUEUE,

    /** Queue full: reject immediately (caller surfaces "camera busy"). */
    REJECT_BUSY,
}

/**
 * Pure FIFO gate for still captures vs. session rebinds.
 *
 * On-device verification (micam-lisa/docs verification bundle, 2026-12-14)
 * showed captures issued while a mode/spinner rebind was in flight could be
 * dropped silently (use-case detached mid-capture). This gate serialises
 * captures with binds: requests arriving while [binding] or while a capture
 * is [captureInFlight] are queued and drained in order once the session is
 * idle; overflow beyond [maxPending] is rejected explicitly instead of
 * growing unboundedly or vanishing.
 *
 * No Android types — JVM-unit-testable (`CaptureQueueTest`).
 * All methods must be called under the owner's synchronisation (CameraCore
 * synchronises on the queue instance).
 */
class CaptureQueue<T>(private val maxPending: Int = DEFAULT_MAX_PENDING) {

    private val pending = ArrayDeque<T>()

    var binding: Boolean = false
        private set
    var captureInFlight: Boolean = false
        private set

    val pendingCount: Int get() = pending.size

    fun decide(): CaptureDecision = when {
        binding || captureInFlight ->
            if (pending.size < maxPending) CaptureDecision.QUEUE else CaptureDecision.REJECT_BUSY
        else -> CaptureDecision.EXECUTE
    }

    /** Queue [item]; returns false when the queue is full. */
    fun enqueue(item: T): Boolean {
        if (pending.size >= maxPending) return false
        pending.addLast(item)
        return true
    }

    /** Re-queue at the head (retry priority); returns false when full. */
    fun enqueueFirst(item: T): Boolean {
        if (pending.size >= maxPending) return false
        pending.addFirst(item)
        return true
    }

    fun onBindingStarted() {
        binding = true
    }

    /** Binding finished; returns the next queued item to execute, or null. */
    fun onBindingFinished(): T? {
        binding = false
        return pollNextToExecute()
    }

    /** Flag-only binding finish — caller drains via [pollNextToExecute]. */
    fun finishBinding() {
        binding = false
    }

    /** Flag-only capture finish — caller drains via [pollNextToExecute]. */
    fun finishCapture() {
        captureInFlight = false
    }

    fun onCaptureStarted() {
        captureInFlight = true
    }

    /** Capture finished (saved or error); returns next queued item, or null. */
    fun onCaptureFinished(): T? {
        captureInFlight = false
        return pollNextToExecute()
    }

    /** Poll the next item iff idle (not binding, no capture running). */
    fun pollNextToExecute(): T? {
        if (binding || captureInFlight) return null
        return pending.removeFirstOrNull()
    }

    /** Drop all queued items (e.g. on teardown); returns them in FIFO order. */
    fun clear(): List<T> {
        val drained = pending.toList()
        pending.clear()
        return drained
    }

    companion object {
        const val DEFAULT_MAX_PENDING = 8
    }
}
