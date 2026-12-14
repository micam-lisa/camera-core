package org.micam.lisa.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureQueueTest {

    @Test
    fun idle_executesImmediately() {
        val q = CaptureQueue<String>()
        assertEquals(CaptureDecision.EXECUTE, q.decide())
    }

    @Test
    fun duringRebind_queuesThenDrainsOnBindFinish() {
        val q = CaptureQueue<String>()
        q.onBindingStarted()
        assertEquals(CaptureDecision.QUEUE, q.decide())
        assertTrue(q.enqueue("still-1"))
        assertNull(q.pollNextToExecute()) // still binding: must not execute yet
        assertEquals("still-1", q.onBindingFinished())
    }

    @Test
    fun duringCapture_queuesThenDrainsOnCaptureFinish() {
        val q = CaptureQueue<String>()
        q.onCaptureStarted()
        assertEquals(CaptureDecision.QUEUE, q.decide())
        assertTrue(q.enqueue("still-2"))
        assertEquals("still-2", q.onCaptureFinished())
    }

    @Test
    fun fifoOrderPreserved() {
        val q = CaptureQueue<Int>()
        q.onBindingStarted()
        q.enqueue(1); q.enqueue(2); q.enqueue(3)
        assertEquals(1, q.onBindingFinished())
        q.onCaptureStarted()
        assertEquals(2, q.onCaptureFinished())
        q.onCaptureStarted()
        assertEquals(3, q.onCaptureFinished())
        q.onCaptureStarted()
        assertNull(q.onCaptureFinished())
    }

    @Test
    fun overflow_rejectsExplicitly() {
        val q = CaptureQueue<Int>(maxPending = 2)
        q.onBindingStarted()
        assertTrue(q.enqueue(1))
        assertTrue(q.enqueue(2))
        assertEquals(CaptureDecision.REJECT_BUSY, q.decide())
        assertFalse(q.enqueue(3))
    }

    @Test
    fun finishThenPoll_doesNotDiscardQueuedItem() {
        // Regression (found on-device 2026-12-14): CameraCore previously called
        // onBindingFinished()/onCaptureFinished() (which poll internally) and
        // discarded the returned item before draining — losing one capture
        // per completion. The flag-only finishers + explicit poll must not.
        val q = CaptureQueue<String>()
        q.onBindingStarted()
        q.enqueue("still-queued")
        q.finishBinding()
        assertEquals("still-queued", q.pollNextToExecute())
        // Capture-completion path, same pattern:
        q.enqueue("still-2")
        q.onCaptureStarted()
        q.finishCapture()
        assertEquals("still-2", q.pollNextToExecute())
    }

    @Test
    fun enqueueFirst_retryJumpsQueueHead() {
        val q = CaptureQueue<String>()
        q.onBindingStarted()
        q.enqueue("later")
        assertTrue(q.enqueueFirst("retry"))
        assertEquals("retry", q.onBindingFinished())
    }

    @Test
    fun clear_drainsAllInOrder() {
        val q = CaptureQueue<Int>()
        q.enqueue(1); q.enqueue(2)
        assertEquals(listOf(1, 2), q.clear())
        assertEquals(0, q.pendingCount)
    }
}
