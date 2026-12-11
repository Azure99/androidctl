package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class CurrentVisibilityWarningTest {
    @Test fun borrowingTheTaskAgainKeepsTheEarlierUnconfirmedResidualUntilReturnIsConfirmed() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        val warningBefore = checkNotNull(fixture.coordinator.visibilityWarning()).toString()
        val lease = borrowOnNewController(fixture, task)
        try {
            fixture.clock.advanceTo(fixture.clock.now)
            assertEquals(warningBefore, fixture.coordinator.visibilityWarning().toString())
            assertFalse(checkNotNull(lease.taskController).publishedTaskResults().single().returnConfirmed)
            assertTrue(closeAndPublish(fixture, lease).tasks.single().returnConfirmed)
            assertNull(fixture.coordinator.visibilityWarning())
        } finally {
            lease.taskController?.close()
            fixture.close()
        }
    }

    @Test fun aMissingApplicationLabelKeepsTheTaskAndShowsItsPackageInTheWarning() {
        val task = WorkTaskFixture.task(12, 0, packageName = "missing.label.app")
        val fixture =
            TaskReturnCoordinatorTest.RetainedReturn(
                initialTasks = listOf(task),
                applicationNameFailure =
                    android.content.pm.PackageManager
                        .NameNotFoundException(task.topActivityInfo?.packageName),
            )
        try {
            fixture.start()
            fixture.clock.advanceTo(300000)
            fixture.coordinator.recoverVisibility(fixture.clock.now + 2000)
            val warning = checkNotNull(fixture.coordinator.visibilityWarning())
            assertEquals(
                "AndroidCtl could not confirm that these apps from an earlier session are visible again: missing.label.app.",
                warning.getString("message"),
            )
            assertEquals(task.taskId, warning.getJSONArray("taskResults").getJSONObject(0).getInt("taskId"))
        } finally {
            fixture.close()
        }
    }

    @Test fun laterConfirmedCloseClearsOnlyThatTaskInTheOriginalTerminal() {
        val first = WorkTaskFixture.task(12, 0, packageName = "first.app")
        val second = WorkTaskFixture.task(13, 0, packageName = "second.app")
        val fixture = failedRecovery(listOf(first, second))
        val recoveryEvent =
            fixture.events
                .single { it.name == "taskVisibilityRecoveryFinished" }
                .data
                .toString()
        val lease = borrowOnNewController(fixture, first)
        try {
            val disposition = closeAndPublish(fixture, lease)
            assertTrue(disposition.tasks.single().returnConfirmed)
            assertEquals(TaskReturnEvidence.CALL_RETURNED, disposition.tasks.single().returnEvidence)
            val warning = checkNotNull(fixture.coordinator.visibilityWarning())
            val remaining = warning.getJSONArray("taskResults")
            assertEquals(1, remaining.length())
            assertEquals(second.taskId, remaining.getJSONObject(0).getInt("taskId"))
            assertFalse(remaining.getJSONObject(0).getBoolean("returnConfirmed"))
            assertTrue(
                fixture.coordinator
                    .terminalStatus()
                    .getJSONObject(
                        0,
                    ).getJSONArray("taskResults")
                    .getJSONObject(0)
                    .getBoolean("returnConfirmed"),
            )
            assertEquals(
                recoveryEvent,
                fixture.events
                    .single { it.name == "taskVisibilityRecoveryFinished" }
                    .data
                    .toString(),
            )
        } finally {
            lease.taskController?.close()
            fixture.close()
        }
    }

    @Test fun aLaterFailedCloseDoesNotClearTheCurrentWarningOrRetryRecovery() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        val lease = borrowOnNewController(fixture, task)
        fixture.platform.returnError = SecurityException("Fixture still refuses this independent close")
        val warningBefore = fixture.coordinator.visibilityWarning().toString()
        try {
            val failed = assertThrows(TaskReleaseRefused::class.java) { closeAndPublish(fixture, lease) }
            val result =
                failed.receipt
                    .getJSONObject("data")
                    .getJSONArray("taskResults")
                    .getJSONObject(0)
            assertFalse(result.getBoolean("returnConfirmed"))
            assertEquals(warningBefore, fixture.coordinator.visibilityWarning().toString())
            assertEquals(1, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
        } finally {
            lease.taskController?.close()
            fixture.close()
        }
    }

    @Test fun allConfirmedReturnsClearTheWarningAndRetireHistoryOnlyAfterAcknowledgementAndPowerRelease() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        val lease = borrowOnNewController(fixture, task)
        try {
            closeAndPublish(fixture, lease)
            assertNull(fixture.coordinator.visibilityWarning())
            assertTrue(
                fixture.coordinator
                    .terminalStatus()
                    .getJSONObject(
                        0,
                    ).getJSONArray("taskResults")
                    .getJSONObject(0)
                    .getBoolean("returnConfirmed"),
            )
            assertEquals(0, fixture.power.releases)
            val terminal = fixture.coordinator.terminalStatus().getJSONObject(0)
            fixture.coordinator.acknowledgeTerminal(terminal.getLong("id"))
            fixture.clock.advanceTo(fixture.clock.now + 2999)
            assertEquals(1, fixture.coordinator.terminalStatus().length())
            fixture.clock.advanceTo(fixture.clock.now + 1)
            assertEquals(1, fixture.power.releases)
            assertEquals(0, fixture.coordinator.terminalStatus().length())
        } finally {
            lease.taskController?.close()
            fixture.close()
        }
    }

    @Test fun returningAnotherTaskFromTheSameApplicationDoesNotClearTheEarlierTask() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        val differentTask = WorkTaskFixture.task(14, 0)
        val anotherPlatform = WorkTaskFixture().also { it.tasks = listOf(differentTask) }
        val lease = borrowOnNewController(fixture, differentTask, platform = anotherPlatform)
        try {
            assertTrue(closeAndPublish(fixture, lease).tasks.single().returnConfirmed)
            val warning = checkNotNull(fixture.coordinator.visibilityWarning())
            assertEquals(task.taskId, warning.getJSONArray("taskResults").getJSONObject(0).getInt("taskId"))
        } finally {
            lease.taskController?.close()
            fixture.close()
        }
    }

    @Test fun aDeliveryTimeoutKeepsTheCompletedTaskFactsInTheCloseFailureReceipt() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        val borrowed = borrowOnNewController(fixture, task)
        val sessions = Sessions(SystemClock::elapsedRealtime) {}
        val held = sessions.openForTest(WorkTaskFixture.owner, target = borrowed.target)
        held.taskController = borrowed.taskController
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val ui =
            UiBackend(
                context,
                sessions,
                "worker",
                executor = Executor { it.run() },
                returnCoordinator = fixture.coordinator,
            )
        val caller = Executors.newSingleThreadExecutor()
        try {
            // Anchor the controlled return queue to the request's monotonic time,
            // then leave it paused so only delivery of the completed facts times out.
            fixture.clock.now = SystemClock.elapsedRealtime()
            val beforeClose = fixture.platform.operations.size
            val result =
                caller
                    .submit<JSONObject> {
                        ui.targets.execute(WorkTaskFixture.owner, "session.close", json(), SystemClock.elapsedRealtime() + 1000)
                    }.get(5, TimeUnit.SECONDS)
            assertEquals(Outcome.FAILED, result.getString("result"))
            assertEquals("timeout", result.getJSONObject("error").getString("code"))
            val returned = result.getJSONObject("data").getJSONArray("taskResults").getJSONObject(0)
            assertEquals(task.taskId, returned.getInt("taskId"))
            assertTrue(returned.getBoolean("returnConfirmed"))
            assertEquals("mainBottom", returned.getString("destination"))
            assertEquals("callReturned", returned.getString("returnEvidence"))
            assertSame(held, sessions.activeLease())
            assertEquals(
                listOf("hide:${task.taskId}", "move:${task.taskId}:0", "unhide:${task.taskId}:BOTTOM"),
                fixture.platform.operations.drop(beforeClose),
            )
        } finally {
            caller.shutdownNow()
            borrowed.taskController?.close()
            fixture.close()
        }
    }

    @Test fun lateNativeConfirmationInANewerReturnCycleClearsTheOlderWarning() {
        val task = WorkTaskFixture.task(12, 0)
        val fixture = failedRecovery(listOf(task))
        // This controller reports through its real completion callback rather
        // than the active-command publication callback used by ordinary close.
        val lease = borrowOnNewController(fixture, task, enqueueConfirmedReturnsIntoOlderControllers = { _, _ -> })
        val controller = checkNotNull(lease.taskController)
        var resourceCleanupFinished = false
        fixture.platform.returnError = SecurityException("Fixture holds the newer return cycle")
        try {
            fixture.coordinator
                .authorizationEnded(
                    controller,
                    releaseDisplay = {},
                    releaseResources = {
                        if (!controller.isTaskTrackingStopped) controller.close()
                        resourceCleanupFinished = true
                    },
                    recordResult = {},
                ).get()
            assertNotNull(fixture.coordinator.visibilityWarning())
            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            fixture.platform.signal()
            controller.readStatusAndProtectMainIfOpen()
            val beforeSettled = fixture.platform.operations.toList()
            fixture.clock.advanceTo(fixture.clock.now)
            assertNull(fixture.coordinator.visibilityWarning())
            assertEquals(beforeSettled, fixture.platform.operations)
            assertTrue(controller.isTaskTrackingStopped)
            assertTrue(resourceCleanupFinished)
        } finally {
            if (!controller.isTaskTrackingStopped) controller.close()
            fixture.close()
        }
    }

    private fun failedRecovery(tasks: List<LiveTaskFact>): TaskReturnCoordinatorTest.RetainedReturn {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn(tasks)
        fixture.start()
        fixture.clock.advanceTo(300000)
        fixture.coordinator.recoverVisibility(fixture.clock.now + 2000)
        assertNotNull(fixture.coordinator.visibilityWarning())
        fixture.platform.returnError = null
        return fixture
    }

    private fun borrowOnNewController(
        fixture: TaskReturnCoordinatorTest.RetainedReturn,
        task: LiveTaskFact,
        platform: WorkTaskFixture = fixture.platform,
        enqueueConfirmedReturnsIntoOlderControllers: (WorkTaskController, List<ControlledTaskResult>) -> Unit =
            fixture.coordinator::enqueueConfirmedReturnsIntoOlderControllers,
    ): Lease {
        val controller =
            WorkTaskController(
                displayId = 8,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 2L,
                now = { fixture.clock.now },
                enqueueConfirmedReturnsIntoOlderControllers = enqueueConfirmedReturnsIntoOlderControllers,
            )
        val lease = Lease(2, WorkTaskFixture.owner, fixture.clock.now, Sessions.DEFAULT_IDLE_MS, DisplayTarget(DisplayKind.VIRTUAL, 8))
        lease.taskController = controller
        val handler = checkNotNull(task.topActivityInfo)
        controller.prepareOpen(
            UiRun(
                "open",
                lease,
                json("package" to handler.packageName),
                UiBudget(fixture.clock.now + 5000, { fixture.clock.now }),
            ),
            handler,
        )
        return lease
    }

    private fun closeAndPublish(
        fixture: TaskReturnCoordinatorTest.RetainedReturn,
        lease: Lease,
    ): TaskDisposition {
        val caller = Executors.newSingleThreadExecutor()
        val closing =
            caller.submit<TaskDisposition> {
                releaseDisplayTasks(
                    "session close",
                    lease,
                    handoffToMain = false,
                    confirmedReturnsPublished = {
                        val afterReturn = fixture.platform.operations.toList()
                        fixture.coordinator.awaitOlderControllerConfirmationWrites(fixture.clock.now + 2000)
                        assertEquals(afterReturn, fixture.platform.operations)
                    },
                    current = {},
                )
            }
        try {
            val testDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < testDeadline) {
                // The real external caller queues its barrier behind the
                // controller's publication. Only this test thread advances due work.
                fixture.clock.advanceTo(fixture.clock.now)
                try {
                    return closing.get(10, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    continue
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
            }
            error("The external close did not finish after advancing the return queue")
        } finally {
            caller.shutdownNow()
        }
    }
}
