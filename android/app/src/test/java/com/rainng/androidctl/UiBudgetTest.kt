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
