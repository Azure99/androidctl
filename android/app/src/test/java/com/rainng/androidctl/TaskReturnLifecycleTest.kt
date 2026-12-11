package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TaskReturnLifecycleTest {
    @Test fun mixedTerminalRecoveryDoesNotRebroadcastHistoricalConfirmations() {
        TerminalResidualExitFixture().use { fixture ->
            val confirmed = WorkTaskFixture.task(12, 0, packageName = "confirmed.app")
            val pending = WorkTaskFixture.task(13, 0, packageName = "pending.app")
            fixture.tasks.tasks = listOf(confirmed, pending)
            fixture.releaseDisplay = { displayId ->
                fixture.tasks.tasks =
                    fixture.tasks.tasks.map { task ->
                        task.copy(
                            displayId = if (task.displayId == displayId) 0 else task.displayId,
                            forcedHidden = task.taskId == pending.taskId,
                        )
                    }
            }
            fixture.terminal(fixture.borrow(7, listOf(confirmed, pending)))
            fixture.failedRecovery()
            val publications = fixture.confirmationPublications.get()
            fixture.drainReturnQueue()
            fixture.returns.recoverVisibility(fixture.now.get() + 2000)
            fixture.drainReturnQueue()
            assertEquals(publications, fixture.confirmationPublications.get())
            val warning = checkNotNull(fixture.returns.visibilityWarning())
            assertEquals(pending.taskId, warning.getJSONArray("taskResults").getJSONObject(0).getInt("taskId"))
            assertEquals(1, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
        }
    }

    @Test fun aNewerCompletedTerminalShadowsOldFailureBeforeItsConfirmationDelivery() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.failedRecovery()
            val newer = fixture.borrow(8, listOf(task))
            val published = CountDownLatch(1)
            val finishPublication = CountDownLatch(1)
            fixture.releaseDisplay = { displayId ->
                fixture.tasks.tasks =
                    fixture.tasks.tasks.map {
                        it.copy(
                            displayId =
                                if (it.displayId ==
                                    displayId
                                ) {
                                    0
                                } else {
                                    it.displayId
                                },
                            forcedHidden = false,
                        )
                    }
            }
            fixture.onEvent = { name, data ->
                if (name == "taskReturnTerminalCreated" && data.getInt("displayId") == 8) {
                    published.countDown()
                    check(finishPublication.await(5, TimeUnit.SECONDS))
                }
            }
            val caller = Executors.newSingleThreadExecutor()
            try {
                val finalizing = caller.submit { fixture.terminal(newer) }
                assertTrue(published.await(5, TimeUnit.SECONDS))
                val ui = fixture.ui()
                val plan = ui.stopAdmissionAndBeginTaskExit(fixture.now.get() + 3000)
                assertTrue(plan.taskResults().isEmpty())
                val beforeExit = fixture.tasks.operations.toList()
                ui.returnTasksBeforeExit(plan)
                assertEquals(beforeExit, fixture.tasks.operations)
                finishPublication.countDown()
                finalizing.get(5, TimeUnit.SECONDS)
                ui.closeUiResourcesBeforeExit(plan)
            } finally {
                finishPublication.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun terminalCompletionStillSettlesAfterItsCallerTimedOutWaitingForListenerCleanup() {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        val enteredCleanup = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val terminalPublished = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        try {
            fixture.start()
            fixture.platform.beforeStopListening = {
                enteredCleanup.countDown()
                check(releaseCleanup.await(15, TimeUnit.SECONDS))
            }
            fixture.onEvent = { name, _ -> if (name == "taskReturnTerminalCreated") terminalPublished.countDown() }
            val waiting = caller.submit { fixture.clock.advanceTo(300000) }
            assertTrue(enteredCleanup.await(5, TimeUnit.SECONDS))
            waiting.get(12, TimeUnit.SECONDS)
            assertEquals(0, fixture.coordinator.terminalStatus().length())
            releaseCleanup.countDown()
            assertTrue(terminalPublished.await(5, TimeUnit.SECONDS))
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.coordinator.terminalStatus().length())
            fixture.coordinator.recoverVisibility(fixture.clock.now + 2000)
            fixture.coordinator.recoverVisibility(fixture.clock.now + 2000)
            assertEquals(1, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
        } finally {
            releaseCleanup.countDown()
            caller.shutdownNow()
            fixture.close()
        }
    }

    @Test fun earlySettlementStillReleasesResourcesAfterTheCallerWaitExpired() {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        val enteredCleanup = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val released = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        try {
            fixture.start()
            fixture.platform.beforeStopListening = {
                enteredCleanup.countDown()
                check(releaseCleanup.await(8, TimeUnit.SECONDS))
            }
            fixture.onEvent = { name, _ -> if (name == "taskReturnPowerReleased") released.countDown() }
            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            fixture.controller.readStatusAndProtectMain()
            val waiting = caller.submit { fixture.clock.advanceTo(1) }
            assertTrue(enteredCleanup.await(5, TimeUnit.SECONDS))
            waiting.get(5, TimeUnit.SECONDS)
            releaseCleanup.countDown()
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.power.releases)
        } finally {
            releaseCleanup.countDown()
            caller.shutdownNow()
            fixture.close()
        }
    }

    @Test fun exhaustingTheTerminalBudgetBeforeUnhideStillPublishesOneTerminalAndOneRecovery() {
        TerminalResidualExitFixture().use { fixture ->
            val user = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(user)
            val controller = fixture.borrow(7, listOf(user))
            fixture.tasks.tasks = fixture.tasks.tasks + WorkTaskFixture.task(20, 7, packageName = "agent.app")
            controller.readStatusAndProtectMain()
            fixture.tasks.onRemove = {}
            fixture.beforeRemove = { operation ->
                if (operation == TaskReturnOperation.NORMAL) throw Rejected("taskReturn", "Fixture retains the Agent until terminal")
                if (operation == TaskReturnOperation.TERMINAL) fixture.now.addAndGet(10000)
            }
            fixture.terminal(controller)
            assertTrue(controller.isTaskTrackingStopped)
            assertEquals(1, fixture.returns.terminalStatus().length())
            assertNull(fixture.returns.timing(7))
            assertTrue(fixture.tasks.tasks.all { it.displayId == 0 })
            fixture.failedRecovery()
            fixture.returns.recoverVisibility(fixture.now.get() + 2000)
            assertEquals(1, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
            assertNotNull(fixture.returns.visibilityWarning())
            assertFalse(fixture.tasks.removed.contains(20))
        }
    }
}
