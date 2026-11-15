package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class UiBudgetTest {
    @Test fun stepTimingsUseTheRequestClockAndKeepElapsedTimeWhenAStepFails() {
        var now = 1000L
        val run = UiRun("fill", null, json(), UiBudget(5000) { now })
        run.measure("preWaitMs") { now += 25 }
        assertThrows(IllegalStateException::class.java) {
            run.measure("preWaitMs") {
                now += 75
                error("Read failed")
            }
        }
        assertEquals(100L, run.response().getJSONObject("data").getLong("preWaitMs"))
    }

    @Test fun expiryReportsTheRootReadStillPendingOnTheWorkerWithoutChangingItsBudget() {
        val now = AtomicLong(0)
        val budget = UiBudget(5000, now::get)
        val run = UiRun("snapshot", null, json(), budget)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val worker =
            Thread {
                try {
                    budget.readWindowRoot {
                        entered.countDown()
                        check(release.await(1, TimeUnit.SECONDS)) { "The root read was not released by the test" }
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            now.set(4800)
            val response = run.response(expired = true)
            assertEquals(Outcome.NOT_SENT, response.getString("result"))
            assertEquals(
                "Window root accessibility read is still pending after 4800 ms; the app may be unresponsive",
                response.getJSONObject("data").getString("snapshotError"),
            )
            assertEquals(4500L, budget.deadline)
        } finally {
            release.countDown()
            worker.join(1000)
        }
        assertFalse(worker.isAlive)
        assertNull(failure.get())
        assertNull(budget.pendingRootReadNotice())
    }

    @Test fun aRootReadFailureClearsItsNoticeAndOrdinaryExpiryKeepsTheOriginalMessage() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        val source = IllegalStateException("Root unavailable")
        assertSame(
            source,
            assertThrows(IllegalStateException::class.java) {
                budget.readWindowRoot<Unit> {
                    now = 4800
                    throw source
                }
            },
        )
        assertNull(budget.pendingRootReadNotice())
        val response = UiRun("snapshot", null, json(), budget).response(expired = true)
        assertEquals("Request budget exhausted before snapshot delivery", response.getJSONObject("data").getString("snapshotError"))
        assertEquals(4500L, budget.deadline)
    }

    @Test fun regionTimeoutReportsTheImageAndPreservesARecordedSourceFailure() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0L, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("screenshot", lease, json("ref" to "e1"), UiBudget(5000) { 0L })
        val expired = run.response(expired = true)
        assertTrue(expired.getString("reason").contains("image"))
        assertTrue(expired.getJSONObject("data").has("imageError"))
        assertFalse(expired.getJSONObject("data").has("snapshotError"))
        assertFalse(expired.getJSONObject("data").has("dispatchStarted"))
        val failed = UiRun("screenshot", lease, json("ref" to "e1"), UiBudget(5000) { 0L })
        failed.remember(failed.failure(Rejected("stale", "Take a new screenshot first", subject = "image")))
        val response = failed.response(expired = true)
        assertEquals(Outcome.NOT_SENT, response.getString("result"))
        assertEquals("stale", response.getJSONObject("error").getString("code"))
        assertEquals("image", response.getJSONObject("error").getString("subject"))
        assertEquals("Take a new screenshot first", response.getString("reason"))
        assertFalse(response.getJSONObject("data").has("snapshotError"))
    }

    @Test fun explicitReadCutoffStopsNewWorkWhileTheFirstReadKeepsTheRequestCutoff() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        assertEquals(4500L, budget.deadline)
        now = 1490L
        budget.check(until = 1500)
        now = 1510L
        val expired = assertThrows(Rejected::class.java) { budget.check(until = 1500) }
        assertEquals("timeout", expired.code)
        assertEquals("Local UI read budget exhausted", expired.message)
        // The first required read uses the existing request cutoff, including settle zero.
        budget.check()
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check(until = 0) }.code)
        now = budget.deadline
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check() }.code)
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check(until = 9000) }.code)
    }

    @Test fun postActionTimerLeavesTheLastFeasibleCheckInsideTheOriginalCutoff() {
        var now = 1000L
        val budget = UiBudget(5000) { now }
        budget.beginSample(2000) { now += it }
        assertEquals(1250L, budget.nextCheckDeadline(previousWork = 400, until = 2000, afterSample = true))
        now = 1500L
        assertEquals(1500L, budget.nextCheckDeadline(previousWork = 400, until = 2000, afterSample = true))
        now = 1600L
        assertTrue(budget.canSample(400, until = 2000))
        assertEquals(now, budget.nextCheckDeadline(400, until = 2000, afterSample = true))
        now = 1601L
        assertFalse(budget.canSample(400, until = 2000))
        assertEquals(1600L, budget.nextCheckDeadline(400, until = 2000, afterSample = true))
        // Other consumers retain their ordinary timer and original deadline without this estimate.
        assertEquals(1851L, budget.nextCheckDeadline(0, until = 2000))
        assertEquals(399L, budget.remaining(until = 2000))
        now = 4600L
        assertEquals(0L, budget.remaining(until = 9000))
        assertFalse(budget.canSample(0, until = 9000))
    }

    @Test fun collectionHasOneThreeSecondCutoffWithinTheExistingRequestAndSettleBudget() {
        var now = 100L
        val budget = UiBudget(10000) { now }
        val read = budget.beginSample(9000) { now += it }
        val collection = read.until
        assertEquals("sampleLimit", read.source)
        assertEquals(3100L, collection)
        now += 700L // Connection setup and window enumeration consume the original allowance.
        assertTrue(budget.canSample(2300, collection))
        assertFalse(budget.canSample(2301, collection))
        assertEquals(2300L, budget.remaining(collection))
        val observation = budget.sampleDeadline(1200)
        assertEquals(1200L, observation.until)
        assertEquals("observation", observation.source)
        assertEquals(700L, budget.sampleWork())
        assertEquals(read, budget.sampleDeadline(9000))
        assertEquals("observation", budget.sampleDeadline(collection).source)
        now = collection
        assertEquals(0L, budget.remaining(collection))
        // Remaining request time does not restart the collection allowance after connection setup.
        assertTrue(budget.remaining() > 0)
        now = 9000L
        val request = budget.beginSample(10000) { now += it }
        assertEquals(budget.deadline, request.until)
        assertEquals("request", request.source)
        assertEquals("request", budget.sampleDeadline(budget.deadline).source)
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES))
        assertEquals(budget.deadline, budget.beginSample(10000) { now += it }.until)
    }

    @Test fun theFirstAttemptAndASampleSlowerThanTheIntervalNeedNoExtraPause() {
        var now = 1000L
        val budget = UiBudget(5000) { now }
        val pauses = mutableListOf<Long>()
        val sleep = { delay: Long ->
            pauses.add(delay)
            now += delay
        }
        assertEquals(4000L, budget.beginSample(5000, sleep = sleep).until)
        assertEquals(1000L, now)
        now += 400L
        assertEquals(400L, budget.sampleWork())
        assertEquals(now, budget.nextCheckDeadline(0, until = 5000, afterSample = true))
        assertEquals(4400L, budget.beginSample(5000, sleep = sleep).until)
        assertEquals(1400L, now)
        assertTrue(pauses.isEmpty())
    }

    @Test fun intervalWaitIsExcludedFromWorkButIncludedInTheNextSampleAdmission() {
        var now = 1000L
        val budget = UiBudget(5000) { now }
        budget.beginSample(2000) { now += it }
        now += 20L
        val previousWork = budget.sampleWork()
        assertEquals(20L, previousWork)
        assertTrue(budget.canSample(previousWork, until = 1270))
        assertFalse(budget.canSample(previousWork + 1, until = 1270))
        budget.beginSample(2000) { now += it }
        assertEquals(1250L, now)
        now += 20L
        assertEquals(20L, budget.sampleWork())
        assertTrue(budget.canSample(budget.sampleWork(), until = 1520))
        assertFalse(budget.canSample(budget.sampleWork(), until = 1519))
    }

    @Test fun anInsufficientCutoffDoesNotRecordAnAttemptOrExtendTheRequest() {
        var now = 1000L
        val budget = UiBudget(5000) { now }
        val pauses = mutableListOf<Long>()
        val sleep = { delay: Long ->
            pauses.add(delay)
            now += delay
        }
        budget.beginSample(5000, sleep = sleep)
        now += 10L
        val local = assertThrows(Rejected::class.java) { budget.beginSample(1200, sleep = sleep) }
        assertEquals("snapshotBudget", local.code)
        assertEquals(1200L, now)
        budget.beginSample(5000, sleep = sleep)
        assertEquals(1250L, now)
        assertEquals(listOf(190L, 50L), pauses)
        now = 4400L
        budget.beginSample(9000, sleep = sleep)
        now += 10L
        val exhausted = assertThrows(Rejected::class.java) { budget.beginSample(9000, sleep = sleep) }
        assertEquals("snapshotBudget", exhausted.code)
        assertEquals(budget.deadline, now)
        assertTrue(budget.responseRemaining() > 0)
        assertEquals(4500L, budget.deadline)
    }

    @Test fun uiChunksCountEachBlobSeparatelyWithoutRepeatingHostReserve() {
        val budget = UiBudget(5000) { 0 }
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES))
        assertEquals(4650L, budget.deadline)
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES + 1))
        assertEquals(4600L, budget.deadline)
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES / 2, Limits.UI_CHUNK_BYTES / 2))
        assertEquals(4600L, budget.deadline)
    }

    @Test fun sampleAdmissionHonorsBothTheSettleAndDeliveryCutoffs() {
        var now = 1000L
        val budget = UiBudget(6000) { now }
        assertTrue(budget.remaining() < 5000)
        assertTrue(budget.canSample(200, until = 1200))
        assertFalse(budget.canSample(201, until = 1200))
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES))
        val smallDeliveryDeadline = budget.deadline
        budget.reserveDelivery(listOf(2 * Limits.UI_CHUNK_BYTES))
        assertTrue(budget.deadline < smallDeliveryDeadline)
        now = budget.deadline - 100
        assertTrue(budget.canSample(100, budget.deadline))
        assertFalse(budget.canSample(101, until = 9000))
        assertTrue(budget.responseRemaining() > budget.remaining())
        now = budget.deadline + 1
        assertFalse(budget.canSample(0, budget.deadline))
        assertEquals(0L, budget.remaining())
        assertTrue(budget.responseRemaining() > 0)
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check() }.code)
    }

    @Test fun handoffTimeIsNotGrantedAgainToUiWorkOrDelivery() {
        var now = 4000L
        val budget = UiBudget(5000) { now }
        assertEquals(800L, budget.remaining())
        assertEquals(800L, budget.responseRemaining())
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES))
        now = 4650L
        assertEquals(0L, budget.remaining())
        assertEquals(150L, budget.responseRemaining())
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check() }.code)
        now = 5000L
        assertEquals(0L, budget.responseRemaining())
    }

    @Test fun completedEncodingKeepsOnlyTheRemainingHostAndBlockReserve() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        budget.reserveDelivery(listOf(Limits.UI_CHUNK_BYTES))
        assertEquals(4650L, budget.deadline)
        now = 4700L
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.check() }.code)
        budget.checkDelivery(listOf(Limits.UI_CHUNK_BYTES))
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.checkDelivery(listOf(4 * Limits.UI_CHUNK_BYTES)) }.code)
        now = 4750L
        assertEquals("timeout", assertThrows(Rejected::class.java) { budget.checkDelivery(listOf(Limits.UI_CHUNK_BYTES)) }.code)
    }

    @Test fun expiredArrivalCannotCreateANewUiBudget() {
        for (now in listOf(5000L, 5001L)) {
            assertEquals("timeout", assertThrows(Rejected::class.java) { UiBudget(5000) { now } }.code)
        }
    }

    @Test fun queuedUiActionCannotDispatchAfterItsOriginalDeadline() {
        var now = 4000L
        val lease = Lease(1, SessionOwner("pair", "task", "host"), now, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("click", lease, json(), UiBudget(5000) { now })
        now = 5001L
        assertEquals("timeout", assertThrows(Rejected::class.java) { run.begin(null) }.code)
        assertFalse(run.dispatchStarted)
        assertEquals(Outcome.NOT_SENT, run.response().getString("result"))
    }
}
