package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ProductHiddenTaskBorrowTest {
    @Test fun theOldControllerPerformsTheVisibilityMutationOnItsOwnQueue() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            var mutatingThread: Thread? = null
            fixture.retained.platform.beforeBorrowedUnhide = { mutatingThread = Thread.currentThread() }
            borrowing.open()
            assertSame(checkNotNull(fixture.originalControllerThread), mutatingThread)
            assertEquals(
                "borrowedUnhide:12",
                fixture.retained.platform.operations
                    .last(),
            )
            assertFalse(borrowing.platform.operations.any { it.startsWith("borrowedUnhide:") })
            assertFalse(
                fixture.retained.controller
                    .publishedTaskResults()
                    .single()
                    .returnConfirmed,
            )
        }
    }

    @Test fun aBorrowWhoseDeadlineExpiresInTheOldQueueDoesNotUnhideAndKeepsTheCredential() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            val oldQueueEntered = CountDownLatch(1)
            val releaseOldQueue = CountDownLatch(1)
            val caller = Executors.newFixedThreadPool(2)
            fixture.retained.platform.beforeUnhide = {
                oldQueueEntered.countDown()
                check(releaseOldQueue.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
            try {
                val recovery =
                    caller.submit {
                        fixture.retained.controller.unhideTerminalResidualsAndReadVisibility(fixture.retained.clock.now + REQUEST_MS) {}
                    }
                assertTrue(oldQueueEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))
                borrowing.platform.afterMove = { fixture.retained.clock.now = borrowing.run.budget.deadline }
                val opening = caller.submit<TaskOpenResult?> { borrowing.open() }
                releaseOldQueue.countDown()
                recovery.get(WAIT_SECONDS, TimeUnit.SECONDS)
                val failure =
                    assertThrows(java.util.concurrent.ExecutionException::class.java) { opening.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                assertEquals("timeout", (failure.cause as Rejected).code)
                assertFalse(
                    fixture.retained.platform.operations
                        .any { it.startsWith("borrowedUnhide:") },
                )
                borrowing.platform.afterMove = {}
                borrowing.controller.prepareOpen(borrowing.newOpenRun(), checkNotNull(fixture.task.topActivityInfo))
                assertEquals(
                    "borrowedUnhide:12",
                    fixture.retained.platform.operations
                        .last(),
                )
            } finally {
                releaseOldQueue.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun exitAfterFailedBorrowUnhideUsesTheNewOwnersOrdinaryReturnWithoutAnOldOwnerTransfer() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            fixture.retained.platform.borrowedUnhideError = SecurityException("Fixture denies borrowed unhide")
            assertThrows(SecurityException::class.java) { borrowing.open() }
            val oldOperations =
                fixture.retained.platform.operations
                    .toList()
            val deadline = fixture.retained.clock.now + EXIT_MS
            borrowing.controller.requestExit(deadline)
            val returned = borrowing.controller.returnAllExitPhases(deadline) {}
            assertTrue(returned.tasks.single().returnConfirmed)
            assertEquals(
                0,
                borrowing.platform.tasks
                    .single()
                    .displayId,
            )
            assertEquals(listOf("move:12:8", "hide:12", "move:12:0", "unhide:12:BOTTOM"), borrowing.platform.operations)
            assertEquals(oldOperations, fixture.retained.platform.operations)
        }
    }

    @Test fun explicitBorrowUnhidesTheOwnedTaskButOnlyItsLaterReturnClearsTheOldWarning() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            val coordinator = fixture.retained.coordinator
            val warningBefore = coordinator.visibilityWarning().toString()
            borrowing.open()
            val visibleTask = borrowing.platform.tasks.single()
            assertTrue(visibleTask.visible)
            assertFalse(checkNotNull(visibleTask.forcedHidden))
            assertEquals(listOf("move:12:8"), borrowing.platform.operations)
            assertEquals(
                "borrowedUnhide:12",
                fixture.retained.platform.operations
                    .last(),
            )
            val borrowedResult = borrowing.controller.publishedTaskResults().single()
            assertFalse(borrowedResult.returnConfirmed)
            fixture.retained.clock.advanceTo(fixture.retained.clock.now)
            assertEquals(warningBefore, coordinator.visibilityWarning().toString())

            val returned = borrowing.controller.release(handoffToMain = false) {}
            assertTrue(returned.tasks.single().returnConfirmed)
            fixture.retained.clock.advanceTo(fixture.retained.clock.now)
            assertNull(fixture.retained.coordinator.visibilityWarning())
        }
    }

    @Test fun anUnhideFailureKeepsTheBorrowReceiptAndTheOldOwnerCanRetryItsCredential() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            fixture.retained.platform.borrowedUnhideError = SecurityException("Fixture denies visibility restoration")
            val error = assertThrows(SecurityException::class.java) { borrowing.open() }
            val receipt = borrowing.run.failure(error)
            assertEquals(Outcome.UNKNOWN, receipt.getString("result"))
            assertEquals("borrow", receipt.getJSONObject("data").getJSONObject("taskAction").getString("kind"))
            assertTrue(receipt.getString("reason").contains("activity launch has not been sent"))
            assertEquals("Fixture denies visibility restoration", receipt.getJSONObject("error").getString("message"))
            val borrowedResult = borrowing.controller.publishedTaskResults().single()
            assertEquals(8, borrowedResult.fact.displayId)
            assertNotNull(fixture.retained.coordinator.visibilityWarning())

            fixture.retained.platform.borrowedUnhideError = null
            val nextOpen = borrowing.newOpenRun()
            borrowing.controller.prepareOpen(nextOpen, checkNotNull(fixture.task.topActivityInfo))
            assertEquals(
                1,
                fixture.retained.platform.operations
                    .count { it == "borrowedUnhide:12" },
            )
            assertEquals(1, borrowing.platform.operations.count { it == "move:12:8" })
            assertNotNull(fixture.retained.coordinator.visibilityWarning())
        }
    }

    @Test fun expiryDuringTheUnhidePreflightPreventsTheFalseCallAndPreservesTheBorrowFact() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            fixture.retained.platform.beforeBorrowedUnhide = { fixture.retained.clock.now = borrowing.run.budget.deadline }
            val error = assertThrows(Rejected::class.java) { borrowing.open() }
            assertEquals("timeout", error.code)
            assertEquals(Outcome.UNKNOWN, borrowing.run.failure(error).getString("result"))
            assertFalse(
                fixture.retained.platform.operations
                    .any { it.startsWith("borrowedUnhide:") },
            )
            assertNotNull(fixture.retained.coordinator.visibilityWarning())
        }
    }

    @Test fun aDifferentRealTokenIsNeverUnhiddenUsingTheOldCredential() {
        HiddenResidual().use { fixture ->
            val borrowing = fixture.newBorrow()
            borrowing.platform.taskTokens[fixture.task.taskId] = WorkTaskFixture.FixtureTaskToken()
            assertThrows(IllegalStateException::class.java) { borrowing.open() }
            assertFalse(
                fixture.retained.platform.operations
                    .any { it.startsWith("borrowedUnhide:") },
            )
            val borrowedResult = borrowing.controller.publishedTaskResults().single()
            assertEquals(8, borrowedResult.fact.displayId)
            assertNotNull(fixture.retained.coordinator.visibilityWarning())
        }
    }

    @Test fun leaseInvalidationDuringUnhidePreflightPreventsTheFalseCall() {
        HiddenResidual().use { fixture ->
            var leaseCurrent = true
            val borrowing =
                fixture.newBorrow(withCurrentLease = { _, action ->
                    if (!leaseCurrent) throw Rejected("sessionChanged", "Fixture lease ended during unhide preflight")
                    action()
                })
            fixture.retained.platform.beforeBorrowedUnhide = { leaseCurrent = false }
            val error = assertThrows(Rejected::class.java) { borrowing.open() }
            assertEquals("sessionChanged", error.code)
            assertFalse(
                fixture.retained.platform.operations
                    .any { it.startsWith("borrowedUnhide:") },
            )
            assertEquals(Outcome.UNKNOWN, borrowing.run.failure(error).getString("result"))
        }
    }

    @Test fun aHiddenTaskWithoutProductProvenanceIsBorrowedWithoutAFalseCall() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0).copy(forcedHidden = true, visible = false)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            assertEquals(listOf("move:12:7"), platform.operations)
            assertTrue(checkNotNull(platform.tasks.single().forcedHidden))
        } finally {
            controller.close()
        }
    }

    @Test fun theLatestTerminalWithoutACredentialBlocksAnOlderCredentialForTheSameTask() {
        HiddenResidual().use { fixture ->
            val latest = fixture.newBorrow(restorePriorTerminalTaskVisibility = {})
            latest.open()
            latest.platform.afterHide = { throw SecurityException("Hide was not applied") }
            latest.platform.returnError = SecurityException("Fixture prevents terminal unhide")
            val endedAt = fixture.retained.clock.now
            val coordinator = fixture.retained.coordinator
            coordinator
                .authorizationEnded(
                    controller = latest.controller,
                    releaseDisplay = { latest.platform.tasks = latest.platform.tasks.map { it.copy(displayId = 0) } },
                    releaseResources = {},
                    recordResult = {},
                ).get()
            fixture.retained.clock.advanceTo(endedAt + TERMINAL_OFFSET_MS)
            assertEquals(2, coordinator.terminalStatus().length())
            val oldOperations =
                fixture.retained.platform.operations
                    .toList()
            coordinator.restoreTerminalTaskVisibilityForBorrow(
                BorrowedTaskVisibilityRequest(
                    identity = TaskIdentity(0, fixture.task.taskId),
                    workDisplayId = 8,
                    deadline = fixture.retained.clock.now + REQUEST_MS,
                    commitWithCurrentLease = { it() },
                ),
            )
            assertEquals(oldOperations, fixture.retained.platform.operations)
        }
    }

    private class HiddenResidual : AutoCloseable {
        val task = WorkTaskFixture.task(12, 0)
        val retained = TaskReturnCoordinatorTest.RetainedReturn(listOf(task))
        private val borrowingControllers = mutableListOf<WorkTaskController>()
        var originalControllerThread: Thread? = null
            private set

        init {
            retained.platform.beforeStopListening = { originalControllerThread = Thread.currentThread() }
            retained.start()
            retained.clock.advanceTo(TERMINAL_OFFSET_MS)
            retained.coordinator.recoverVisibility(retained.clock.now + REQUEST_MS)
            assertNotNull(retained.coordinator.visibilityWarning())
        }

        fun newBorrow(
            restorePriorTerminalTaskVisibility: (BorrowedTaskVisibilityRequest) -> Unit =
                retained.coordinator::restoreTerminalTaskVisibilityForBorrow,
            withCurrentLease: (Lease, () -> Unit) -> Unit = { _, action -> action() },
        ): Borrow {
            val platform = WorkTaskFixture(retained.platform.systemTasks)
            platform.tasks = listOf(task.copy(forcedHidden = true, visible = false))
            val lease = Lease(2, WorkTaskFixture.owner, retained.clock.now, Sessions.DEFAULT_IDLE_MS, DisplayTarget(DisplayKind.VIRTUAL, 8))
            val controller =
                WorkTaskController(
                    displayId = 8,
                    platform = platform,
                    initial = platform.read(),
                    withCurrentLease = withCurrentLease,
                    originatingLeaseId = lease.id,
                    now = { retained.clock.now },
                    pause = { retained.clock.now += CONFIRMATION_SAMPLE_MS },
                    enqueueConfirmedReturnsIntoOlderControllers = retained.coordinator::enqueueConfirmedReturnsIntoOlderControllers,
                    restorePriorTerminalTaskVisibility = restorePriorTerminalTaskVisibility,
                )
            borrowingControllers.add(controller)
            lease.taskController = controller
            return Borrow(task, platform, controller, lease, retained.clock)
        }

        override fun close() {
            for (controller in borrowingControllers) controller.close()
            retained.close()
        }
    }

    private class Borrow(
        val task: LiveTaskFact,
        val platform: WorkTaskFixture,
        val controller: WorkTaskController,
        val lease: Lease,
        val clock: TaskReturnFixture,
    ) {
        val run = newOpenRun()

        fun newOpenRun(): UiRun = UiRun("open", lease, json("package" to "example.app"), UiBudget(clock.now + REQUEST_MS, { clock.now }))

        fun open(): TaskOpenResult? = controller.prepareOpen(run, checkNotNull(task.topActivityInfo))
    }

    private companion object {
        const val TERMINAL_OFFSET_MS = 300000L
        const val REQUEST_MS = 5000L
        const val CONFIRMATION_SAMPLE_MS = 25L
        const val EXIT_MS = 3000L
        const val WAIT_SECONDS = 5L
    }
}
