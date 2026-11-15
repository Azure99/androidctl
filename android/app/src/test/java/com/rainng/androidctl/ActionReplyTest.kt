package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ActionReplyTest {
    @Test fun validTrueAndFalseCallbacksKeepTheirKnownPlatformResults() {
        for (performed in listOf(true, false)) {
            val reply = ActionReply(100) { 0 }
            reply.receive {
                checkActionCallbackLayout(ACTION_INTERACTION, 0)
                performed
            }
            val receipt = reply.awaitResult(ActionAcceptance.Accepted(true))
            assertEquals(performed, receipt.callback)
            assertNull(receipt.callbackError)
            assertEquals(if (performed) Outcome.DONE else Outcome.FAILED, receipt.classify())
        }
    }

    @Test fun malformedLayoutsAndDecodeExceptionsReturnSpecificProtocolProblems() {
        val decoders: List<() -> Boolean> =
            listOf(
                {
                    checkActionCallbackLayout(2, 0)
                    true
                },
                {
                    checkActionCallbackLayout(ACTION_INTERACTION, 4)
                    true
                },
                { throw SecurityException("Incorrect interface token") },
                { throw IndexOutOfBoundsException("Missing action result integer") },
            )
        for ((decode, detail) in decoders.zip(
            listOf("interaction ID 2", "4 bytes of trailing data", "interface token", "result integer"),
        )) {
            val reply = ActionReply(60000) { 0 }
            reply.receive(decode)
            val receipt = reply.awaitResult(ActionAcceptance.Accepted(true))
            assertEquals(Outcome.UNKNOWN, receipt.classify())
            assertNull(receipt.callback)
            assertEquals("actionProtocol", receipt.callbackError!!.getString("code"))
            assertTrue(receipt.callbackError.getString("message").contains(detail))
        }
    }

    @Test fun aProtocolFailureWakesTheActionWaiterBeforeItsLongDeadline() {
        val reply = ActionReply(60000) { 0 }
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val receipt = AtomicReference<ActionReceipt>()
        val waiter =
            Thread {
                started.countDown()
                try {
                    receipt.set(reply.awaitResult(ActionAcceptance.Accepted(true)))
                } finally {
                    finished.countDown()
                }
            }.apply { isDaemon = true }
        waiter.start()
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            reply.receive {
                checkActionCallbackLayout(ACTION_INTERACTION, 4)
                true
            }
            assertTrue("The action waiter must wake on a protocol error before its 60-second deadline", finished.await(1, TimeUnit.SECONDS))
            assertEquals("actionProtocol", receipt.get().callbackError!!.getString("code"))
        } finally {
            reply.finish()
            waiter.interrupt()
            waiter.join(1000)
        }
        assertFalse(waiter.isAlive)
    }

    @Test(timeout = 1000)
    fun missingCallbacksUseTheDeadlineWhileARefusedCallDoesNotWait() {
        val now = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
        val started = now()
        val missing = ActionReply(started + 40, now).awaitResult(ActionAcceptance.Accepted(true))
        assertTrue("A missing callback must wait for its deadline", now() - started >= 20)
        assertEquals(Outcome.UNKNOWN, missing.classify())
        assertNull(missing.callbackError)
        val refused = ActionReply(60000) { 0 }.awaitResult(ActionAcceptance.Accepted(false))
        assertEquals(Outcome.FAILED, refused.classify())
        assertNull(refused.callback)
    }

    @Test fun firstReplyWinsAndClosedOrExpiredRepliesDoNotDecodeLateData() {
        val first = ActionReply(100) { 0 }
        first.receive { false }
        first.receive { error("A duplicate must not be decoded") }
        assertEquals(false, first.awaitResult(ActionAcceptance.Accepted(true)).callback)
        for (closed in listOf(true, false)) {
            var now = 0L
            val reply = ActionReply(100) { now }
            if (closed) reply.finish() else now = 101
            reply.receive { error("A late callback must not be decoded") }
            val receipt = reply.awaitResult(ActionAcceptance.Accepted(false))
            assertNull(receipt.callback)
            assertNull(receipt.callbackError)
        }
    }

    @Test fun callbackDiagnosticIsBoundedBeforeItEntersAnyActionReceipt() {
        val reply = ActionReply(100) { 0 }
        reply.receive { error("🦊\u0001".repeat(65536)) }
        val error = reply.awaitResult(ActionAcceptance.Accepted(true)).callbackError!!
        val text = error.getString("message")
        assertEquals(256, text.codePointCount(0, text.length))
        assertFalse(text.last().isHighSurrogate())
        assertTrue(error.getBoolean("diagnosticTruncated"))
        assertTrue(error.toString().toByteArray().size < 2048)
    }
}
