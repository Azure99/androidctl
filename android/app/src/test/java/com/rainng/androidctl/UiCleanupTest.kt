package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UiCleanupTest {
    @Test fun synchronousRegistrationFailureOwnsCallbacksButNoRegistration() {
        for (cause in listOf(IllegalStateException("platform failure"), SecurityException("already registered is only message text"))) {
            var disconnects = 0
            var callbacks = 0
            val cleanup = AutomationCleanup(disconnect = { disconnects++ }, stopCallbacks = { callbacks++ })
            val wrapped = InvocationTargetException(cause)
            assertEquals(wrapped, assertThrows(InvocationTargetException::class.java) { cleanup.register { throw wrapped } })
            cleanup.close(100L)
            assertEquals(0, disconnects)
            assertEquals(1, callbacks)
            assertTrue(cleanup.complete)
            assertNull(cleanup.failure)
        }
    }

    @Test fun alreadyRegisteredIsBusyWithAutomationSubjectAndNoTakeoverAdvice() {
        val cleanup = AutomationCleanup(disconnect = { error("No registration was accepted") }, stopCallbacks = {})
        val error =
            assertThrows(Rejected::class.java) {
                cleanup.register { throw InvocationTargetException(IllegalStateException("UiAutomationService binderalready registered!")) }
            }
        assertEquals("busy", error.code)
        assertEquals("automation", error.subject)
        assertTrue(error.message.contains("takeover has no effect"))
        assertTrue(error.message.contains("wait for it to exit"))
        assertTrue(error.message.contains("if it does not exit, ask the user to stop the other automation tool"))
        cleanup.close(100L)
        assertTrue(cleanup.complete)
    }

    @Test fun wrappedTimeoutRetainsRegistrationDebtAndCallbackFailureStaysVisible() {
        var disconnects = 0
        val cleanup = AutomationCleanup(disconnect = { disconnects++ }, stopCallbacks = {})
        assertThrows(InvocationTargetException::class.java) {
            cleanup.register { throw InvocationTargetException(TimeoutException("connect timed out")) }
        }
        cleanup.close(100L)
        assertEquals(1, disconnects)
        assertTrue(cleanup.complete)
        val callbacks = AutomationCleanup(disconnect = { error("Not registered") }, stopCallbacks = { error("callback still active") })
        assertThrows(SecurityException::class.java) { callbacks.register { throw SecurityException("denied") } }
        callbacks.close(100L)
        assertFalse(callbacks.complete)
        assertEquals("callback still active", callbacks.failure)
    }

    @Test fun failedDisconnectIsNeverRetriedThroughTheSameWrapper() {
        var disconnects = 0
        var callbacks = 0
        val cleanup =
            AutomationCleanup(
                disconnect = {
                    disconnects++
                    error("server disconnect failed")
                },
                stopCallbacks = { callbacks++ },
            )
        cleanup.register {}
        cleanup.close(100L)
        assertFalse(cleanup.complete)
        assertTrue(requireNotNull(cleanup.failure).contains("server disconnect failed"))
        cleanup.close(200L)
        assertEquals(1, disconnects)
        assertEquals(1, callbacks)
        assertFalse(cleanup.complete)
        assertTrue(requireNotNull(cleanup.failure).contains("server disconnect failed"))
    }

    @Test fun callbackStopCanRetryWithoutRepeatingConfirmedDisconnect() {
        var callbacks = 0
        var disconnects = 0
        val cleanup =
            AutomationCleanup(
                disconnect = { disconnects++ },
                stopCallbacks = {
                    callbacks++
                    if (callbacks == 1) error("callback thread remains alive")
                },
            )
        cleanup.register {}
        cleanup.close(100L)
        assertFalse(cleanup.complete)
        assertTrue(requireNotNull(cleanup.failure).contains("callback thread remains alive"))
        cleanup.close(200L)
        assertTrue(cleanup.complete)
        assertEquals(2, callbacks)
        assertEquals(1, disconnects)
        assertNull(cleanup.failure)
    }

    @Test fun successfulDisconnectAndCallbacksFinishWithoutAnotherRegistration() {
        val cleanup = AutomationCleanup(disconnect = {}, stopCallbacks = {})
        cleanup.register {}
        cleanup.close(100L)
        assertTrue(cleanup.complete)
    }

    @Test fun anUnattemptedOwnerIsPendingWithoutAnActualFailure() {
        val cleanup = AutomationCleanup(disconnect = { error("Not attempted") }, stopCallbacks = { error("Not attempted") })
        cleanup.register {}
        assertFalse(cleanup.complete)
        assertNull(cleanup.failure)
    }

    @Test fun releaseReturnDoesNotProveThatTheDisplayIsGone() {
        var present = true
        var releases = 0
        val error =
            assertThrows(Rejected::class.java) {
                confirmWorkDisplayRemoval(7, { present }) { releases++ }
            }
        assertEquals("uiCleanup", error.code)
        assertTrue(error.message.contains("7"))
        assertEquals(1, releases)
        present = false
        confirmWorkDisplayRemoval(7, { present }) { releases++ }
        assertEquals(1, releases)
    }

    @Test fun displayQueryFailureAndReleaseFailureRemainExplicit() {
        var queries = 0
        var releases = 0
        assertThrows(IllegalStateException::class.java) {
            confirmWorkDisplayRemoval(7, {
                queries++
                if (queries == 2) error("display query failed")
                true
            }) { releases++ }
        }
        assertEquals(1, releases)
        assertThrows(IllegalStateException::class.java) {
            confirmWorkDisplayRemoval(7, { true }) { error("release failed") }
        }
    }

    @Test fun cleanupPreservesTheEndedSessionFactAndUsesExitThreeUntilConfirmed() {
        val pending = sessionCloseReceipt("task", UiCleanupStatus(false, "UiAutomation registration release is unconfirmed"))
        assertEquals(Outcome.DONE, pending.getString("result"))
        assertEquals(3, pending.getInt("exit"))
        assertEquals("task", pending.getJSONObject("data").getString("previousSession"))
        assertTrue(pending.getJSONObject("data").isNull("target"))
        assertTrue(pending.getString("reason").contains("ask the user to use Stop idle executor"))
        assertFalse(pending.getString("reason").contains("Force executor exit"))
        val completed = sessionCloseReceipt(null, UiCleanupStatus(true, null))
        assertEquals(Outcome.DONE, completed.getString("result"))
        assertFalse(completed.has("exit"))
        assertFalse(completed.getJSONObject("data").has("cleanupError"))
    }

    @Test fun closeDeadlineBeforeQueuedCleanupPreservesPendingAndTheEndedLease() {
        val owner = SessionOwner("pair", "task", "host")
        val executor = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val cleanup = AutomationCleanup(disconnect = {}, stopCallbacks = {})
        cleanup.register {}
        executor.execute { release.await() }
        val sessions = Sessions({ 0L }, { cleanup.failure }) { executor.execute { cleanup.close(1000L) } }
        sessions.openForTest(owner)
        var time = 0L
        val budget = UiBudget(1000L) { time }
        time = 1000L
        try {
            val early = closeSession(owner, budget, sessions, executor, {}, { UiCleanupStatus(cleanup.complete, cleanup.failure) })
            val frozen = early.toString()
            assertEquals(Outcome.DONE, early.getString("result"))
            assertEquals(3, early.getInt("exit"))
            assertEquals("timeout", early.getJSONObject("error").getString("code"))
            assertEquals("task", early.getJSONObject("data").getString("previousSession"))
            assertFalse(early.getJSONObject("data").has("cleanupError"))
            assertFalse(early.getString("reason").contains("UI cleanup confirmed"))
            assertTrue(sessions.localStatus().isNull("leaseId"))
            assertEquals("busy", assertThrows(Rejected::class.java) { sessions.stop() }.code)
            release.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            assertTrue(cleanup.complete)
            assertEquals(frozen, early.toString())
            sessions.stop()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun closeRequestTimeoutIsSeparateFromActualCleanupSuccessOrFailure() {
        for (failed in listOf(false, true)) {
            val owner = SessionOwner("pair", "task", "host")
            val cleanup = AutomationCleanup(disconnect = { if (failed) error("disconnect failed") }, stopCallbacks = {})
            cleanup.register {}
            val sessions = Sessions({ 0L }, { cleanup.failure }) { cleanup.close(1000L) }
            sessions.openForTest(owner)
            var time = 0L
            val budget = UiBudget(1000L) { time }
            time = 1000L
            val result =
                closeSession(owner, budget, sessions, Executor { it.run() }, {}, { UiCleanupStatus(cleanup.complete, cleanup.failure) })
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals(3, result.getInt("exit"))
            assertEquals("timeout", result.getJSONObject("error").getString("code"))
            assertEquals(failed, result.getJSONObject("data").has("cleanupError"))
            assertEquals(!failed, result.getString("reason").contains("UI cleanup confirmed"))
            if (failed) {
                assertTrue(
                    result
                        .getJSONObject("data")
                        .getJSONObject("cleanupError")
                        .getString("message")
                        .contains("disconnect failed"),
                )
            }
            sessions.stop()
        }
    }

    @Test fun cleanupPreservesTheRecordedNotSentReasonAndMainError() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0L, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("click", lease, json(), UiBudget(5000L) { 0L })
        val original = Rejected("sessionChanged", "The session was closed before dispatch")
        run.remember(run.failure(original))
        run.recordCleanup("UiAutomation release is unconfirmed")
        val result = run.response()
        assertEquals(Outcome.NOT_SENT, result.getString("result"))
        assertEquals("sessionChanged", result.getJSONObject("error").getString("code"))
        assertEquals(original.message, result.getJSONObject("error").getString("message"))
        assertTrue(result.getString("reason").endsWith(original.message))
        assertEquals("uiCleanup", result.getJSONObject("data").getJSONObject("cleanupError").getString("code"))
        assertFalse(result.getJSONObject("data").getBoolean("dispatchStarted"))
        assertEquals(3, result.getInt("exit"))
    }

    @Test fun cleanupPreservesDoneAndDoesNotRewriteAnEarlierResponse() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0L, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("click", lease, json(), UiBudget(5000L) { 0L })
        run.begin(outcome("click", Outcome.UNKNOWN, "Action pending"))
        val early = run.response()
        val frozen = early.toString()
        run.remember(outcome("click", reason = "Platform returned"))
        run.recordCleanup("Callbacks have not stopped")
        val late = run.response()
        assertEquals(Outcome.DONE, late.getString("result"))
        assertTrue(late.getString("reason").endsWith("Platform returned"))
        assertTrue(late.getJSONObject("data").getBoolean("dispatchStarted"))
        assertEquals(3, late.getInt("exit"))
        assertEquals(frozen, early.toString())
        assertEquals(Outcome.UNKNOWN, early.getString("result"))
        assertFalse(early.getJSONObject("data").has("cleanupError"))
    }
}
