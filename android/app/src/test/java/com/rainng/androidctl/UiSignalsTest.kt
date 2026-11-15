package com.rainng.androidctl

import android.view.accessibility.AccessibilityEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class UiSignalsTest {
    @Test fun aSingleSampleKeepsItsActualCheckWhenScopeSelectionIsUnavailable() {
        val signals = UiSignals(1, "androidctl")
        val check = UiCheck(signals, signals.beforeCheck(7))
        val sample = UiSample(json("treeProblem" to json("code" to "scopeUnknown", "message" to "No unique active window")), check)
        signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 0, 8)
        assertEquals("scopeUnknown", assertThrows(Rejected::class.java) { sample.requireScope() }.code)
        assertTrue(sample.check === check)
        assertNotEquals(sample.check.sequence, signals.beforeCheck(7))
        val unread = json("treeProblem" to json("code" to "rootUnavailable", "message" to "Root unavailable"))
        assertTrue(UiSample(unread, check).requireScope() === unread)
    }

    @Test fun anUnknownInterestReplacesThePreviousWindowFilter() {
        val signals = UiSignals(1, "androidctl")
        val previous = signals.beforeCheck(7)
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, 0, 8)
        assertEquals(previous, signals.beforeCheck(null))
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, 0, 8)
        assertNotEquals(previous, signals.beforeCheck(null))
    }

    @Test fun knownUnrelatedContentDoesNotWakeButUnknownAndContextChangesDo() {
        val signals = UiSignals(1, "androidctl")
        val first = signals.beforeCheck(7)
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 0, 8)
        signals.receive(AccessibilityEvent.TYPE_VIEW_SCROLLED, 1, 7)
        assertEquals(first, signals.beforeCheck(7))
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, -1, 8)
        val unknownDisplay = signals.beforeCheck(7)
        assertNotEquals(first, unknownDisplay)
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, 0, -1)
        val unknownWindow = signals.beforeCheck(7)
        assertNotEquals(unknownDisplay, unknownWindow)
        signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 0, 8)
        val windowsChanged = signals.beforeCheck(7)
        assertNotEquals(unknownWindow, windowsChanged)
        signals.receive(AccessibilityEvent.TYPE_VIEW_FOCUSED, 0, 8)
        assertNotEquals(windowsChanged, signals.beforeCheck(7))
    }

    @Test fun aVirtualInterestIgnoresOtherDisplaysIncludingTheirContextChanges() {
        val signals = UiSignals(1, "androidctl")
        val before = signals.beforeCheck(7, 6)
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 0, 7)
        signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 0, 7)
        signals.receive(AccessibilityEvent.TYPE_VIEW_FOCUSED, 0, -1)
        signals.receive(AccessibilityEvent.TYPE_VIEW_SCROLLED, 5, 7)
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 6, 8)
        assertEquals(before, signals.beforeCheck(7, 6))

        signals.receive(AccessibilityEvent.TYPE_VIEW_FOCUSED, 6, 8)
        val contextChanged = signals.beforeCheck(7, 6)
        assertNotEquals(before, contextChanged)
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 6, 7)
        assertNotEquals(contextChanged, signals.beforeCheck(7, 6))
    }

    @Test fun unknownSourcesWakeAVirtualInterestAndANewCheckReplacesTheDisplayFilter() {
        val signals = UiSignals(1, "androidctl")
        val before = signals.beforeCheck(7, 6)
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, -1, 8)
        val unknownDisplay = signals.beforeCheck(7, 6)
        assertNotEquals(before, unknownDisplay)
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, 6, -1)
        val unknownWindow = signals.beforeCheck(7)
        assertNotEquals(unknownDisplay, unknownWindow)

        signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 6, 7)
        assertEquals(unknownWindow, signals.beforeCheck(7))
        signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 0, 7)
        assertNotEquals(unknownWindow, signals.beforeCheck(7))
    }

    @Test fun anEventDuringTheCheckRemainsAReasonForTheNextCheck() {
        val signals = UiSignals(1, "androidctl")
        val before = signals.beforeCheck(7)
        signals.receive(AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED, 0, 7)
        // With a fixed clock a timer wait cannot finish; the already-received seq must release it.
        val budget = UiBudget(5000) { 1000L }
        val done = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        val worker =
            Thread {
                try {
                    signals.await(before, budget, 1250)
                } catch (error: Exception) {
                    failure.set(error)
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        try {
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertNull(failure.get())
        } finally {
            signals.close()
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test(timeout = 5000)
    fun continuousEventsAndScopeFailuresStillKeepTheSampleStartInterval() {
        var now = 1000L
        val budget = UiBudget(5000) { now }
        val signals = UiSignals(1, "androidctl")
        val starts = mutableListOf<Long>()
        try {
            repeat(4) {
                budget.beginSample(4000) { now += it }
                starts.add(now)
                val sequence = signals.beforeCheck(null)
                val sample =
                    UiSample(
                        json("treeProblem" to json("code" to "scopeUnknown", "message" to "No unique selected window")),
                        UiCheck(signals, sequence),
                    )
                now += 10L
                assertEquals("scopeUnknown", assertThrows(Rejected::class.java) { sample.requireScope() }.code)
                repeat(3) { signals.receive(AccessibilityEvent.TYPE_WINDOWS_CHANGED, 0, 8) }
                val beforeAwait = now
                signals.await(sequence, budget, budget.nextCheckDeadline(0, until = 4000, afterSample = true))
                assertEquals(beforeAwait, now)
            }
            assertEquals(listOf(1000L, 1250L, 1500L, 1750L), starts)
        } finally {
            signals.close()
        }
        val nextRequest = UiBudget(5000) { now }
        nextRequest.beginSample(4000) { now += it }
        assertEquals(1760L, now)
    }

    @Test fun closingTheOriginalConnectionRejectsLateSignalsAndReleasesItsWaiter() {
        val signals = UiSignals(1, "androidctl")
        val before = signals.beforeCheck(7)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        val budget = UiBudget(5000) { 1000L }
        val worker =
            Thread {
                try {
                    signals.await(before, budget, 1250)
                } catch (error: Exception) {
                    failure.set(error)
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        try {
            signals.close()
            signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 0, 7)
            val replacement = UiSignals(1, "androidctl")
            assertEquals(0L, replacement.beforeCheck(7))
            assertEquals("backendConnection", assertThrows(Rejected::class.java) { signals.beforeCheck(7) }.code)
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals("backendConnection", (failure.get() as Rejected).code)
        } finally {
            signals.close()
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test fun withoutEventsTheSameClockBoundsTheTimer() {
        val signals = UiSignals(1, "androidctl")

        fun now() = System.nanoTime() / 1_000_000

        val started = now()
        val budget = UiBudget(started + 5000, ::now)
        val before = signals.beforeCheck(null)
        signals.await(before, budget, started + 15)
        assertTrue(now() >= started + 15)
        assertEquals(before, signals.beforeCheck(null))
    }
}
