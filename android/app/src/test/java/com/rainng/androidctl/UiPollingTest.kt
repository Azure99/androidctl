package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class UiPollingTest {
    @Test fun firstReadUsesTheRequestCutoffWhenTheLocalWindowHasEnded() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        now = 1500
        val cutoffs = mutableListOf<Long>()
        pollOriginal(budget, 1500, read = {
            cutoffs.add(it)
            false
        }, awaitNext = { error("Expired local window must not wait") })
        assertEquals(listOf(budget.deadline), cutoffs)
    }

    @Test fun subsequentReadsAndWaitingUseTheOriginalLocalWindow() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        val cutoffs = mutableListOf<Long>()
        var waits = 0
        pollOriginal(budget, 100, read = {
            cutoffs.add(it)
            now += 10
            false
        }, awaitNext = {
            waits++
            now = 95
        })
        assertEquals(listOf(budget.deadline, 100L), cutoffs)
        assertEquals(1, waits)
    }

    @Test fun completeLateFactsAreEvaluatedButAnExhaustedRequestDoesNotStartARead() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        var evaluated = false
        pollOriginal(budget, 1, read = {
            now = 5000
            evaluated = true
            true
        }, awaitNext = { error("Completed read must not wait") })
        assertEquals(true, evaluated)
        var read = false
        pollOriginal(budget, 1, read = {
            read = true
            true
        }, awaitNext = { error("Exhausted request must not wait") })
        assertFalse(read)
    }

    @Test fun readFailuresRemainAvailableToTheConsumersOwnErrorPolicy() {
        val failure = IllegalStateException("Original target is unavailable")
        val caught =
            assertThrows(IllegalStateException::class.java) {
                pollOriginal(UiBudget(5000) { 0L }, 100, read = { throw failure }, awaitNext = { error("Failed read must not wait") })
            }
        assertEquals(failure, caught)
    }
}
