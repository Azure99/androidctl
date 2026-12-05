package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkerManagementTest {
    @Test fun knownAbsenceEndsWhenAnotherObservationStartsOrAWorkerIsAccepted() {
        val management = immediateManagement()
        assertFalse(management.executorNotRunning)
        management.recordNoExistingWorker()
        assertTrue(management.executorNotRunning)
        management.beginWorkerObservation()
        assertFalse(management.executorNotRunning)
        management.recordNoExistingWorker()
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { dispatchWorkerExit(worker.executor, it) }
        assertFalse(management.executorNotRunning)
        management.updateStatus(ORIGINAL_WORKER, null)
        assertFalse(management.executorNotRunning)
        management.recordNoExistingWorker()
        assertFalse(management.executorNotRunning)
    }

    @Test fun confirmedExitRemainsVisibleAfterTheOriginalWorkerDisconnects() {
        val timeouts = mutableListOf<() -> Unit>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, timeout -> timeouts.add(timeout) },
                stopRequests = Executor(Runnable::run),
                forceRequests = Executor(Runnable::run),
            )
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { dispatchWorkerExit(worker.executor, it) }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        assertNull(management.attachedWorker)
        assertTrue(management.executorNotRunning)
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
        assertEquals(ORIGINAL_WORKER, management.operation?.workerId)
        timeouts.single().invoke()
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
    }

    @Test fun attachingANewWorkerRemovesTheOldExitResult() {
        val management = immediateManagement()
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { dispatchWorkerExit(worker.executor, it) }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.FORCE)
        val replacement = WorkerConnectionTest.Worker(REPLACEMENT_WORKER)
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        assertNull(management.operation)
    }

    @Test fun aLateOriginalCompletionCannotChangeTheNewWorkersExitResult() {
        val requests = ArrayDeque<Runnable>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor { requests.add(it) },
            )
        val original = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(
            original.executor,
            readWorkerObservation(original.executor),
        ) { dispatchWorkerExit(original.executor, it) }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        val replacement = WorkerConnectionTest.Worker(REPLACEMENT_WORKER)
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        management.requestExit(REPLACEMENT_WORKER, ExecutorExitAction.STOP_IDLE)
        requests.removeFirst().run()
        assertEquals(ExecutorExitState.REQUESTED, management.operation?.state)
        assertEquals(REPLACEMENT_WORKER, management.operation?.workerId)
        requests.removeFirst().run()
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
    }

    @Test fun queueTimeCountsTowardTheExitDeadline() {
        val requests = ArrayDeque<Runnable>()
        val timeouts = mutableListOf<() -> Unit>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { delayMs, timeout ->
                    assertEquals(WorkerManagement.EXIT_CONFIRMATION_MS, delayMs)
                    timeouts.add(timeout)
                },
                stopRequests = Executor { requests.add(it) },
            )
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { dispatchWorkerExit(worker.executor, it) }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        assertEquals(ExecutorExitState.REQUESTED, management.operation?.state)
        assertEquals(0, worker.prepareCalls)
        timeouts.single().invoke()
        assertEquals(ExecutorExitState.UNCONFIRMED, management.operation?.state)
        requests.removeFirst().run()
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
    }

    @Test fun aBlockedSynchronousDispatchDoesNotBlockTheLocalTimeoutOrInventADeathNotification() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val timeouts = mutableListOf<() -> Unit>()
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, timeout -> timeouts.add(timeout) },
                stopRequests =
                    Executor { request ->
                        Thread {
                            try {
                                request.run()
                            } finally {
                                finished.countDown()
                            }
                        }.start()
                    },
                notifyExit = notifications::add,
            )
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { action ->
            entered.countDown()
            check(release.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            dispatchWorkerExit(worker.executor, action)
        }
        try {
            management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
            assertTrue(entered.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            timeouts.single().invoke()
            assertEquals(ExecutorExitState.UNCONFIRMED, management.operation?.state)
            assertTrue(notifications.isEmpty())
        } finally {
            release.countDown()
            assertTrue(finished.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
        }
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
    }

    @Test fun failedExitKeepsItsExplanationButSharesThePermissionDetailWithStatusAndRevocation() {
        val permission = "Authorize AndroidCtl in Shizuku"
        val operation = rejectedExit(Rejected("shizukuPermission", permission))
        val statusFailure = Rejected("shizukuPermission", permission)
        val withoutRevocation =
            managementPageFailures(
                facts = ManagementState(),
                shizukuState = Result.failure(statusFailure),
                authorizationFailure = null,
                workerRecoveryFailure = null,
                executorExit = operation,
            )
        assertEquals(
            ManagementFailureText(messageResource = R.string.management_shizuku_unavailable, details = permission),
            withoutRevocation.status.single(),
        )
        val exitExplanation = ManagementFailureText(messageResource = R.string.executor_exit_failed, details = null)
        assertEquals(exitExplanation, withoutRevocation.executorExit)

        val pairingFailure = localManagementFailure(Rejected("shizukuPermission", permission))
        val revocation = revocationConfirmationFailure(mapOf("revoked-pairing" to pairingFailure))
        val withRevocation =
            managementPageFailures(
                facts = ManagementState(failure = revocation, pendingRevocations = listOf("revoked-pairing")),
                shizukuState = Result.failure(statusFailure),
                authorizationFailure = null,
                workerRecoveryFailure = null,
                executorExit = operation,
            )
        assertEquals(
            listOf(R.string.management_shizuku_unavailable, R.string.pairing_revocation_unconfirmed),
            withRevocation.status.map { it.messageResource },
        )
        assertEquals(listOf(null, revocation.details), withRevocation.status.map { it.details })
        assertEquals(exitExplanation, withRevocation.executorExit)
    }

    @Test fun differentExitDetailStaysByTheExitControlsEvenWhenItContainsThePermissionMessage() {
        val permission = "Authorize AndroidCtl in Shizuku"
        val exitReason = "Exit rejected: $permission"
        val failures =
            managementPageFailures(
                facts = ManagementState(),
                shizukuState = Result.failure(Rejected("shizukuPermission", permission)),
                authorizationFailure = null,
                workerRecoveryFailure = null,
                executorExit = rejectedExit(Rejected("shizukuPermission", exitReason)),
            )
        assertEquals(
            ManagementFailureText(messageResource = R.string.management_shizuku_unavailable, details = permission),
            failures.status.single(),
        )
        assertEquals(
            ManagementFailureText(messageResource = R.string.executor_exit_failed, details = exitReason),
            failures.executorExit,
        )
    }

    private fun rejectedExit(failure: Rejected): ExecutorExitOperation {
        val management = immediateManagement()
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) { throw failure }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        val operation = requireNotNull(management.operation)
        assertEquals(ExecutorExitState.FAILED, operation.state)
        return operation
    }

    @Test fun rejectedIdleStopUsesTheBusyResultAndALaterDeathIsUnexpected() {
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor(Runnable::run),
                notifyExit = notifications::add,
            )
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        val observation = readWorkerObservation(worker.executor).copy(status = null)
        management.acceptBoundWorker(worker.executor, observation) { throw Rejected("busy", "Agent-only error") }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        assertEquals(ExecutorExitState.BUSY, management.operation?.state)
        worker.die()
        assertEquals("AndroidCtl executor stopped unexpectedly", notifications.single().title)
        assertEquals(ExecutorExitOrigin.UNEXPECTED, management.operation?.origin)
    }

    @Test fun aTimedOutBlockedStopDoesNotQueueForceBehindItOrRetargetItsLateContinuation() {
        val enteredStop = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val finishedStop = CountDownLatch(1)
        val stopRequests = Executors.newSingleThreadExecutor()
        val timeouts = mutableListOf<() -> Unit>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, timeout -> timeouts.add(timeout) },
                stopRequests = stopRequests,
                forceRequests = Executor(Runnable::run),
            )
        val original = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(original.executor, readWorkerObservation(original.executor)) { action ->
            when (action) {
                ExecutorExitAction.STOP_IDLE -> {
                    enteredStop.countDown()
                    try {
                        check(releaseStop.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
                        dispatchWorkerExit(original.executor, action)
                    } finally {
                        finishedStop.countDown()
                    }
                }
                ExecutorExitAction.FORCE -> dispatchWorkerExit(original.executor, action)
            }
        }
        try {
            management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
            assertTrue(enteredStop.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            timeouts.first().invoke()
            assertEquals(ExecutorExitState.UNCONFIRMED, management.operation?.state)
            management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.FORCE)
            assertEquals(1, original.destroyCalls)
            assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
            assertEquals(0, original.prepareCalls)
            val replacement = WorkerConnectionTest.Worker(REPLACEMENT_WORKER)
            management.acceptBoundWorker(
                replacement.executor,
                readWorkerObservation(replacement.executor),
            ) { dispatchWorkerExit(replacement.executor, it) }
            releaseStop.countDown()
            assertTrue(finishedStop.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(1, original.prepareCalls)
            assertEquals(0, replacement.prepareCalls)
            assertEquals(0, replacement.destroyCalls)
            assertNull(management.operation)
            assertEquals(REPLACEMENT_WORKER, management.attachedWorker?.workerId)
        } finally {
            releaseStop.countDown()
            stopRequests.shutdownNow()
        }
    }

    @Test fun oldDeathAndDispatchCompletionCannotOverwriteANewWorkersState() {
        val requests = ArrayDeque<Runnable>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor { requests.add(it) },
            )
        val oldWorker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(
            oldWorker.executor,
            readWorkerObservation(oldWorker.executor),
        ) { dispatchWorkerExit(oldWorker.executor, it) }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        val replacement = WorkerConnectionTest.Worker(REPLACEMENT_WORKER)
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        requests.removeFirst().run()
        assertNull(management.operation)
        assertEquals(REPLACEMENT_WORKER, management.attachedWorker?.workerId)
    }

    @Test fun aDispatchRejectionAfterTheDeathWasObservedCannotReplaceTheStoppedResult() {
        val management = immediateManagement()
        val worker = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        management.acceptBoundWorker(worker.executor, readWorkerObservation(worker.executor)) {
            worker.die()
            throw Rejected("busy", "The rejected reply arrived after death")
        }
        management.requestExit(ORIGINAL_WORKER, ExecutorExitAction.STOP_IDLE)
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
    }

    private fun immediateManagement(): WorkerManagement =
        WorkerManagement(
            getString = managementTestStrings(),
            scheduleTimeout = { _, _ -> },
            stopRequests = Executor(Runnable::run),
            forceRequests = Executor(Runnable::run),
        )

    @Test fun updateReplacementRejectsAWrongIdentityOrBinderWithoutRequestingAnotherWorkersExit() {
        val management = immediateManagement()
        val original = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        val other = WorkerConnectionTest.Worker(REPLACEMENT_WORKER)
        management.acceptBoundWorker(original.executor, readWorkerObservation(original.executor)) {}
        val wrongIdentity =
            assertThrows(ConnectionRejection::class.java) {
                management.bindUpdateReplacement(REPLACEMENT_WORKER, original.binder) { error("A stale identity requested replacement") }
            }
        assertEquals("staleWorker", wrongIdentity.code)
        assertEquals("Worker changed before the update replacement was requested", wrongIdentity.messages.agent)
        assertEquals("Executor changed before the update replacement was requested", wrongIdentity.message)
        val wrongBinder =
            assertThrows(ConnectionRejection::class.java) {
                management.bindUpdateReplacement(ORIGINAL_WORKER, other.binder) { error("A stale Binder requested replacement") }
            }
        assertEquals("staleWorker", wrongBinder.code)
        original.die()
        assertEquals(ExecutorExitOrigin.UNEXPECTED, management.operation?.origin)
        val detached =
            assertThrows(ConnectionRejection::class.java) {
                management.bindUpdateReplacement(ORIGINAL_WORKER, original.binder) { error("A detached worker requested replacement") }
            }
        assertEquals("workerUnavailable", detached.code)
        assertEquals("Worker is no longer attached", detached.messages.agent)
        assertEquals("Executor is no longer attached", detached.message)
    }

    @Test fun aDeathDuringASuccessfulReplacementBindingWaitsForTheConfirmedSource() {
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                notifyExit = notifications::add,
            )
        val original = WorkerConnectionTest.Worker(ORIGINAL_WORKER)
        val deathStarted = CountDownLatch(1)
        val deathCompleted = CountDownLatch(1)
        original.duringDeath = deathStarted::countDown
        // Unknown status requires a reminder, so its timing and confirmed source remain observable.
        val originalWithUnknownStatus = readWorkerObservation(original.executor).copy(status = null)
        management.acceptBoundWorker(original.executor, originalWithUnknownStatus) {}
        management.bindUpdateReplacement(ORIGINAL_WORKER, original.binder) {
            Thread {
                try {
                    original.die()
                } finally {
                    deathCompleted.countDown()
                }
            }.start()
            assertTrue(deathStarted.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
            assertTrue(notifications.isEmpty())
        }
        assertTrue(deathCompleted.await(TEST_WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(ExecutorExitOrigin.UPDATE_REPLACEMENT, management.operation?.origin)
        assertEquals("AndroidCtl executor replaced after an update", notifications.single().title)
    }

    private companion object {
        const val ORIGINAL_WORKER = "original-worker"
        const val REPLACEMENT_WORKER = "replacement-worker"
        const val TEST_WAIT_SECONDS = 5L
    }
}
