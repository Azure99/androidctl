package com.rainng.androidctl

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkTaskCompletionTest {
    @Test fun anOptionalPostEventVisibilityFailureDoesNotPreventAConfirmedReturnFromSettling() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val visibilityReadFailed = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val controller =
            WorkTaskController(
                displayId = 7,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                now = { 0L },
                event = { name, _ -> if (name == "taskVisibilityReadFailed") visibilityReadFailed.countDown() },
            )
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            assertTrue(controller.release(handoffToMain = false) {}.complete)
            platform.liveReadError = SecurityException("Fixture denies only the optional visibility read")
            platform.signal()
            assertTrue(visibilityReadFailed.await(WAIT_SECONDS, TimeUnit.SECONDS))
            controller.enqueueCompletionAction { settled.countDown() }
            assertTrue(settled.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertFalse(controller.hasIncompleteTasks)
            assertTrue(controller.publishedTaskResults().single().returnConfirmed)
        } finally {
            controller.close()
        }
    }

    @Test fun registeringCompletionAfterTheLedgerClearedStillRunsTheAction() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val completed = CountDownLatch(1)
        try {
            controller.enqueueCompletionAction { completed.countDown() }
            assertTrue(completed.await(5, TimeUnit.SECONDS))
        } finally {
            controller.close()
        }
    }

    @Test fun admissionWaitingBehindABlockedReturnUsesTheDedicatedPendingReason() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller(now = android.os.SystemClock::elapsedRealtime)
        controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
        val reading = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        platform.readTasks = {
            reading.countDown()
            check(finishRead.await(5, TimeUnit.SECONDS))
            platform.tasks
        }
        val coordinator = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> })
        try {
            coordinator.authorizationEnded(controller = controller, releaseDisplay = {}, releaseResources = {}, recordResult = {})
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val error =
                assertThrows(Rejected::class.java) {
                    coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(android.os.SystemClock.elapsedRealtime() + 100)
                }
            assertEquals("taskReturnPending", error.code)
        } finally {
            finishRead.countDown()
            coordinator.releaseReturnPowerAndStop(coordinator.stopReturnsAndListExitCycles())
            controller.close()
        }
    }

    @Test fun failedInspectionCannotReleaseAnUninspectedWorkDisplay() {
        val executor = Executors.newSingleThreadExecutor()
        lateinit var backend: UiBackend
        val sessions = Sessions({ 0L }, { backend.cleanupFailure }, { backend.taskReturns.throwIfReturnPending() }) { backend.clear(it) }
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        backend = UiBackend(context, sessions, "worker", executor, acquireTaskReturnPower = { TaskReturnPowerFixture() })
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        platform.readTasks = { error("Task inspection unavailable") }
        try {
            sessions.releaseLocal(lease.id)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals("taskReturnPending", assertThrows(Rejected::class.java) { backend.taskReturns.throwIfReturnPending() }.code)
            assertFalse(backend.cleanupStatus().complete)
            assertTrue(platform.listenerRegistered)
            val retained = backend.workDisplayStatus().getJSONArray("workDisplays").getJSONObject(0)
            assertEquals("partial", retained.getString("state"))
            assertEquals("Task inspection unavailable", retained.getString("taskInspectionError"))
            assertTrue(platform.operations.isEmpty())
        } finally {
            executor.shutdownNow()
            controller.close()
        }
    }

    @Test fun aUserReturnOrLateRemovalReleasesTheRetainedControllerWithoutAnotherAttempt() {
        for (completion in Completion.entries) {
            val executor = Executors.newSingleThreadExecutor()
            val returnQueue = Executors.newSingleThreadScheduledExecutor()
            lateinit var backend: UiBackend
            val sessions =
                Sessions(
                    now = { 0L },
                    cleanupFailure = { backend.cleanupFailure },
                    rejectPendingTaskReturns = { backend.taskReturns.throwIfReturnPending() },
                    clearLeaseUi = { backend.clear(it) },
                )
            val context =
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, scheduler = returnQueue)
            backend = UiBackend(context, sessions, "worker", executor, returnCoordinator = returns)
            val platform = WorkTaskFixture()
            val task = WorkTaskFixture.task(12, 0)
            if (completion == Completion.USER_RETURN) platform.tasks = listOf(task)
            val controller = platform.controller()
            if (completion == Completion.USER_RETURN) {
                controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
                platform.returnError = SecurityException("Movement refused")
            } else {
                platform.tasks = listOf(task.copy(displayId = 7))
                controller.readTasksAndProtectMain(WorkTaskFixture.run("snapshot"))
                platform.onRemove = { throw SecurityException("Removal result unavailable") }
            }
            val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
            lease.taskController = controller
            val stoppedListening = CountDownLatch(1)
            platform.beforeStopListening = { stoppedListening.countDown() }
            try {
                sessions.releaseLocal(lease.id)
                executor.submit {}.get(5, TimeUnit.SECONDS)
                assertEquals("taskReturnPending", assertThrows(Rejected::class.java) { backend.taskReturns.throwIfReturnPending() }.code)
                assertFalse(backend.cleanupStatus().complete)
                val previousOperations = platform.operations.toList()
                if (completion == Completion.USER_RETURN) {
                    platform.tasks = listOf(task.copy(visible = true, forcedHidden = false))
                } else {
                    platform.tasks = emptyList()
                    platform.removed.add(task.taskId)
                }
                platform.signal()
                assertTrue(stoppedListening.await(5, TimeUnit.SECONDS))
                // Owner closure precedes the coordinator's resource callback.
                // Drain that callback before waiting for its queued UI cleanup.
                returnQueue.submit {}.get(5, TimeUnit.SECONDS)
                executor.submit {}.get(5, TimeUnit.SECONDS)
                backend.taskReturns.throwIfReturnPending()
                assertTrue(backend.cleanupStatus().complete)
                assertFalse(platform.listenerRegistered)
                assertEquals(null, controller.readStatusAndProtectMainIfOpen())
                assertEquals(previousOperations, platform.operations)
                sessions.prepareChange(WorkTaskFixture.owner, target = DisplayTarget.MAIN)
            } finally {
                executor.shutdownNow()
                if (platform.listenerRegistered) controller.close()
                returnQueue.shutdownNow()
            }
        }
    }

    @Test fun aStartedReturnFinishesPlacementAndUnhideAfterTheRequestExpires() {
        for (interruption in ReturnInterruption.entries) {
            val platform = WorkTaskFixture()
            val task = WorkTaskFixture.task(12, 0)
            platform.tasks = listOf(task)
            val controller = platform.controller()
            var active = true
            try {
                controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
                when (interruption) {
                    ReturnInterruption.AFTER_HIDE -> platform.afterHide = { active = false }
                    ReturnInterruption.AFTER_MOVE -> platform.afterMove = { active = false }
                }
                val first =
                    controller.release(handoffToMain = false) {
                        if (!active) throw Rejected("timeout", "Request ended during task return")
                    }
                assertTrue(first.complete)
                assertEquals(TaskDestination.MAIN_BOTTOM, first.tasks.single().destination)
                assertEquals(listOf("move:12:7", "hide:12", "move:12:0", "unhide:12:BOTTOM"), platform.operations)
                val next = controller.release(handoffToMain = false) {}
                assertTrue(next.complete)
                assertEquals(TaskDestination.ON_MAIN, next.tasks.single().destination)
                assertEquals(1, platform.operations.count { it == "unhide:12:BOTTOM" })
            } finally {
                controller.close()
            }
        }
    }

    private enum class Completion { USER_RETURN, LATE_REMOVAL }

    private enum class ReturnInterruption { AFTER_HIDE, AFTER_MOVE }

    private companion object {
        const val WAIT_SECONDS = 5L
    }
}
