package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SessionExitHandoffTest {
    @Test fun lateOwnerSettlementQueuesOldUiCleanupBeforeNewSessionAdmission() {
        val clock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        val controller = platform.controller(now = { clock.now })
        controller.readStatusAndProtectMain()
        val enteredListenerCleanup = CountDownLatch(1)
        val finishListenerCleanup = CountDownLatch(1)
        val enteredPowerRelease = CountDownLatch(1)
        val finishPowerRelease = CountDownLatch(1)
        val uiQueue = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        lateinit var ui: UiBackend
        val sessions =
            Sessions(
                now = { clock.now },
                cleanupFailure = { ui.cleanupFailure },
                rejectPendingTaskReturns = { ui.taskReturns.throwIfReturnPending() },
                clearLeaseUi = { ui.clear(it) },
            )
        val returns =
            TaskReturnCoordinator(
                acquirePower = { TaskReturnPowerFixture() },
                event = { name, _ ->
                    if (name == "taskReturnPowerReleased") {
                        enteredPowerRelease.countDown()
                        check(finishPowerRelease.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    }
                },
                now = { clock.now },
                scheduler = clock,
            )
        ui = UiBackend(context(), sessions, "worker", executor = uiQueue, returnCoordinator = returns)
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        try {
            platform.returnError = SecurityException("Fixture retains the first return")
            sessions.releaseLocal(lease.id)
            uiQueue.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
            platform.beforeStopListening = {
                enteredListenerCleanup.countDown()
                check(finishListenerCleanup.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
            platform.tasks = platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            controller.readStatusAndProtectMain()
            val settling = caller.submit { clock.advanceTo(clock.now) }
            assertTrue(enteredListenerCleanup.await(WAIT_SECONDS, TimeUnit.SECONDS))
            // The scheduler's finite wait expires while the owner still holds
            // listener cleanup, making a subsequent admission independently runnable.
            settling.get(WAIT_SECONDS, TimeUnit.SECONDS)
            finishListenerCleanup.countDown()
            assertTrue(enteredPowerRelease.await(WAIT_SECONDS, TimeUnit.SECONDS))
            ui.retryReturnsRecoverVisibilityAndAwaitCleanupBeforeSession(SystemClock.elapsedRealtime() + EXIT_MS)
            assertTrue(ui.cleanupStatus().complete)
            val change = sessions.prepareChange(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 8))
            val next = sessions.publish(change)
            sessions.finished(change.resource)
            assertEquals(8, next.target.displayId)
            assertEquals(1L, finishPowerRelease.count)
        } finally {
            finishListenerCleanup.countDown()
            finishPowerRelease.countDown()
            caller.shutdownNow()
            uiQueue.shutdownNow()
            clock.shutdownNow()
            if (!controller.isTaskTrackingStopped) controller.close()
        }
    }

    @Test fun endingAMainLeaseAfterIdleExitReservationReleasesItsPowerExactlyOnce() {
        lateinit var ui: UiBackend
        val sessions = Sessions({ 0L }) { lease -> ui.clear(lease) }
        ui = UiBackend(context(), sessions, "worker", executor = Executor { it.run() })
        val lease = sessions.openForTest(WorkTaskFixture.owner)
        var releases = 0
        lease.mainPower =
            object : DisplayPowerHandle {
                override fun release() {
                    releases++
                }
            }
        sessions.reserveIdleExit()
        sessions.releaseLocal(lease.id)
        assertEquals(1, releases)
        assertNull(lease.mainPower)
        val plan = ui.stopAdmissionAndBeginTaskExit(3000)
        assertNull(plan.lease)
        ui.closeUiResourcesBeforeExit(plan)
        assertEquals(1, releases)
    }

    @Test fun forceWinsAWaitingAuthorizationEndWithoutLeakingItsStoppingSignalToReleaseLocal() {
        val clock = TaskReturnFixture()
        val returnClock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        val controller = platform.controller()
        controller.readStatusAndProtectMain()
        lateinit var ui: UiBackend
        val sessions = Sessions({ clock.now }) { ui.clear(it) }
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        ui = UiBackend(context(), sessions, "worker", executor = Executor { it.run() }, returnCoordinator = returns)
        val cleanup = ConcurrentLinkedQueue<Runnable>()
        val events = CopyOnWriteArrayList<TaskReturnEventRecord>()
        val exit =
            WorkerExit(
                ui = ui,
                event = { name, data -> events.add(TaskReturnEventRecord(name, data)) },
                terminate = {},
                invalidateSessionForExit = sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor(cleanup::add),
            )
        val releasing = FutureTask { sessions.releaseLocal(lease.id) }
        val releaseThread = Thread(releasing, "test-release-local")
        try {
            synchronized(returns) {
                releaseThread.start()
                val waitingUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
                while (releaseThread.state != Thread.State.BLOCKED && System.nanoTime() < waitingUntil) Thread.yield()
                // The only held foreign monitor is this real coordinator. Both
                // isExiting checks have passed; authorizationEnded is waiting.
                assertEquals(Thread.State.BLOCKED, releaseThread.state)
                assertEquals(EXIT_MS, exit.request(WorkerExitReason.FORCE))
            }
            releasing.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertNull(sessions.activeLease())
            checkNotNull(cleanup.poll()).run()
            assertTrue(controller.isTaskTrackingStopped)
            assertEquals(listOf("hide:12", "move:12:0", "unhide:12:BOTTOM"), platform.operations)
            val taskResults = events.single { it.name == "exitCleanupEnded" }.data.getJSONArray("taskResults")
            assertTrue(taskResults.getJSONObject(0).getBoolean("returnConfirmed"))
            assertFalse(events.any { it.name == "exitCleanupFailed" })
        } finally {
            releaseThread.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
            clock.shutdownNow()
            returnClock.shutdownNow()
            if (!controller.isTaskTrackingStopped) controller.returnAllExitPhases(EXIT_MS) {}
        }
    }

    @Test fun ordinaryCleanupLeavesAnAuthorizationEndOwnerForItsQueuedSettlementThenNewAdmissionSucceeds() {
        val clock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        val controller = platform.controller(now = { clock.now })
        controller.readStatusAndProtectMain()
        lateinit var ui: UiBackend
        val sessions = Sessions({ clock.now }, { ui.cleanupFailure }, { ui.taskReturns.throwIfReturnPending() }) { ui.clear(it) }
        val actions = ConcurrentLinkedQueue<Runnable>()
        val power = TaskReturnPowerFixture()
        val returns = TaskReturnCoordinator({ power }, { _, _ -> }, { clock.now }, clock)
        ui = UiBackend(context(), sessions, "worker", executor = Executor(actions::add), returnCoordinator = returns)
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        try {
            platform.returnError = SecurityException("Fixture leaves the first return incomplete")
            sessions.releaseLocal(lease.id)
            clock.advanceTo(clock.now)
            assertTrue(controller.hasIncompleteTasks)
            platform.tasks = platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            controller.readStatusAndProtectMain()
            assertFalse(controller.hasIncompleteTasks)
            // Run the real clear() initial-Future cleanup before the queued
            // coordinator callback. It must not retire the other queue's owner.
            checkNotNull(actions.poll()).run()
            ui.cleanupRetry()(EXIT_MS)
            assertFalse(controller.isTaskTrackingStopped)
            assertTrue(returns.timing(7) != null)
            assertEquals(0, power.releases)
            clock.advanceTo(clock.now)
            while (actions.isNotEmpty()) checkNotNull(actions.poll()).run()
            assertTrue(controller.isTaskTrackingStopped)
            assertNull(returns.timing(7))
            assertEquals(1, power.releases)
            assertTrue(ui.cleanupStatus().complete)
            returns.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(EXIT_MS)
            val change = sessions.prepareChange(WorkTaskFixture.owner, target = DisplayTarget.MAIN)
            val next = sessions.publish(change)
            sessions.finished(change.resource)
            assertEquals(DisplayKind.MAIN, next.target.kind)
        } finally {
            clock.shutdownNow()
            if (!controller.isTaskTrackingStopped) controller.close()
        }
    }

    @Test fun forceCapturesAReleasingLeaseAndReturnsItsTasksWhileDeliveryClearIsBlocked() {
        val clock = TaskReturnFixture()
        val returnClock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        val controller = platform.controller()
        controller.readStatusAndProtectMain()
        val enteringClear = CountDownLatch(1)
        lateinit var ui: UiBackend
        val sessions =
            Sessions({ clock.now }) { lease ->
                enteringClear.countDown()
                ui.clear(lease)
            }
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        val events = CopyOnWriteArrayList<TaskReturnEventRecord>()
        val returns =
            TaskReturnCoordinator({
                TaskReturnPowerFixture()
            }, { name, data -> events.add(TaskReturnEventRecord(name, data)) }, { clock.now }, returnClock)
        ui = UiBackend(context(), sessions, "worker", executor = Executor { it.run() }, returnCoordinator = returns)
        val terminated = CountDownLatch(1)
        val cleanup = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        val exit =
            WorkerExit(
                ui,
                { name, data -> events.add(TaskReturnEventRecord(name, data)) },
                { terminated.countDown() },
                sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = cleanup,
            )
        try {
            val releasing =
                synchronized(ui.delivery) {
                    val release = caller.submit { sessions.releaseLocal(lease.id) }
                    assertTrue(enteringClear.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    assertEquals(controller, lease.taskController)
                    assertEquals(EXIT_MS, exit.request(WorkerExitReason.FORCE))
                    // Delivery and the ordinary Sessions monitor remain blocked;
                    // EXIT must still claim the captured lease and run its owner.
                    assertTrue(terminated.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    assertTrue(controller.isTaskTrackingStopped)
                    assertEquals(listOf("hide:12", "move:12:0", "unhide:12:BOTTOM"), platform.operations)
                    release
                }
            releasing.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertNull(sessions.activeLease())
            assertTrue(sessions.stopped)
            val taskResults = events.single { it.name == "exitCleanupEnded" }.data.getJSONArray("taskResults")
            assertEquals(12, taskResults.getJSONObject(0).getInt("taskId"))
            assertTrue(taskResults.getJSONObject(0).getBoolean("returnConfirmed"))
            assertFalse(events.any { it.name == "exitCleanupFailed" || it.name == "authorizationEnded" })
            assertNull(returns.timing(7))
        } finally {
            caller.shutdownNow()
            cleanup.shutdownNow()
            clock.shutdownNow()
            returnClock.shutdownNow()
            if (!controller.isTaskTrackingStopped) controller.returnAllExitPhases(EXIT_MS) {}
        }
    }

    @Test fun aPreparedLeaseCannotPublishAfterForceHasCapturedExitOwners() {
        val clock = TaskReturnFixture()
        val returnClock = TaskReturnFixture()
        val publishing = CountDownLatch(1)
        val continuePublication = CountDownLatch(1)
        val pausePublication = AtomicBoolean()
        val sessions =
            Sessions({
                if (pausePublication.get()) {
                    publishing.countDown()
                    check(continuePublication.await(WAIT_SECONDS, TimeUnit.SECONDS))
                }
                clock.now
            }) {}
        val change = sessions.prepareChange(WorkTaskFixture.owner)
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        val ui = UiBackend(context(), sessions, "worker", returnCoordinator = returns)
        val exit =
            WorkerExit(
                ui = ui,
                event = { _, _ -> },
                terminate = {},
                invalidateSessionForExit = sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor {},
            )
        val caller = Executors.newSingleThreadExecutor()
        try {
            pausePublication.set(true)
            val publication = caller.submit<Lease> { sessions.publish(change) }
            assertTrue(publishing.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(EXIT_MS, exit.request(WorkerExitReason.FORCE))
            continuePublication.countDown()
            val failure =
                assertThrows(java.util.concurrent.ExecutionException::class.java) { publication.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            assertEquals("stopping", (failure.cause as Rejected).code)
            assertNull(sessions.activeLease())
        } finally {
            continuePublication.countDown()
            pausePublication.set(false)
            caller.shutdownNow()
            sessions.finished(change.resource)
            clock.shutdownNow()
            returnClock.shutdownNow()
        }
    }

    private fun context(): ContextWrapper =
        object : ContextWrapper(null) {
            override fun getPackageName(): String = "androidctl"
        }

    private companion object {
        const val EXIT_MS = 3000L
        const val WAIT_SECONDS = 5L
    }
}
