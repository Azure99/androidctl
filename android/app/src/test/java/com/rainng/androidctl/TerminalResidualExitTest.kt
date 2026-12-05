package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TerminalResidualExitTest {
    @Test fun exitDiscoversAnUnpublishedUserTaskAndClaimsItAheadOfItsOlderTerminal() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.failedRecovery()
            val active = fixture.borrow(8, emptyList())
            fixture.tasks.returnError = null
            fixture.tasks.tasks = fixture.tasks.tasks.map { it.copy(displayId = 8, forcedHidden = false) }
            assertTrue(active.publishedTaskResults().isEmpty())
            val ui = fixture.ui(active)
            val plan = ui.stopAdmissionAndBeginTaskExit(fixture.now.get() + EXIT_MS)
            val beforeExit = fixture.tasks.operations.size
            ui.returnTasksBeforeExit(plan)
            ui.closeUiResourcesBeforeExit(plan)
            assertEquals(listOf("hide:12", "move:12:0", "unhide:12:BOTTOM"), fixture.tasks.operations.drop(beforeExit))
            val returned = plan.taskResults().single()
            assertEquals(task.taskId, returned.fact.taskId)
            assertEquals(TaskOwner.USER, returned.handledAs)
            assertTrue(returned.returnConfirmed)
            assertFalse(fixture.tasks.removed.contains(task.taskId))
        }
    }

    @Test fun exitDiscoversAnAgentTaskThatWasPresentBeforeReceiptButNotYetPublished() {
        TerminalResidualExitFixture().use { fixture ->
            val active = fixture.borrow(8, emptyList())
            val task = WorkTaskFixture.task(20, 8, packageName = "agent.app")
            fixture.tasks.tasks = listOf(task)
            assertTrue(active.publishedTaskResults().isEmpty())
            val plan = fixture.ui(active).returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            assertTrue(fixture.tasks.removed.contains(task.taskId))
            assertEquals(TaskReturnEvidence.REMOVED, plan.taskResults().single().returnEvidence)
        }
    }

    @Test fun exitOnlyUnhidesTerminalResidualsWhetherTheSharedRecoveryWasUnusedOrFailed() {
        for (alreadyAttempted in listOf(false, true)) {
            TerminalResidualExitFixture().use { fixture ->
                val task = WorkTaskFixture.task(12, 0)
                fixture.tasks.tasks = listOf(task)
                val controller = fixture.borrow(7, listOf(task))
                fixture.terminal(controller)
                if (alreadyAttempted) fixture.failedRecovery()
                assertFalse(fixture.tasks.listenerRegistered)
                val beforeExit = fixture.tasks.operations.size
                fixture.tasks.returnError = null
                val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
                assertEquals(listOf("unhide:12:UNCHANGED"), fixture.tasks.operations.drop(beforeExit))
                val returned = plan.taskResults().single()
                assertTrue(returned.returnConfirmed)
                assertEquals(TaskDestination.ON_MAIN, returned.destination)
                assertEquals(TaskReturnEvidence.CALL_RETURNED, returned.returnEvidence)
                assertTrue(
                    fixture.returns
                        .terminalStatus()
                        .getJSONObject(
                            0,
                        ).getJSONArray("taskResults")
                        .getJSONObject(0)
                        .getBoolean("returnConfirmed"),
                )
                assertEquals(
                    1,
                    fixture.powers
                        .single()
                        .releases
                        .get(),
                )
            }
        }
    }

    @Test fun aLaterSessionConfirmationClearsTheOriginalResidualFacts() {
        TerminalResidualExitFixture().use { fixture ->
            val first = WorkTaskFixture.task(12, 0, packageName = "first.app")
            val second = WorkTaskFixture.task(13, 0, packageName = "second.app")
            fixture.tasks.tasks = listOf(first, second)
            fixture.terminal(fixture.borrow(7, listOf(first, second)))
            fixture.failedRecovery()
            val renewed = fixture.borrow(8, listOf(first))
            val completed = renewed.release(handoffToMain = false) {}
            fixture.returns.enqueueConfirmedReturnsIntoOlderControllers(renewed, completed.tasks)
            fixture.drainReturnQueue()
            renewed.close()
            val beforeExit = fixture.tasks.operations.size
            val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            assertEquals(listOf("unhide:13:UNCHANGED"), fixture.tasks.operations.drop(beforeExit))
            assertEquals(listOf(second.taskId), plan.taskResults().map { it.fact.taskId })
        }
    }

    @Test fun aCurrentControllerOwnsTheReborrowedTaskInsteadOfTheOldTerminal() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.failedRecovery()
            val renewed = fixture.borrow(8, listOf(task))
            val beforeExit = fixture.tasks.operations.size
            val plan = fixture.ui(renewed).returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            assertEquals(listOf("hide:12", "move:12:0", "unhide:12:BOTTOM"), fixture.tasks.operations.drop(beforeExit))
            val result = plan.taskResults().single()
            assertTrue(result.returnConfirmed)
            assertEquals(TaskDestination.MAIN_BOTTOM, result.destination)
        }
    }

    @Test fun aTerminalWithoutCurrentResidualsDoesNotReadOrTouchThePlatformAtExit() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.failedRecovery()
            val renewed = fixture.borrow(8, listOf(task))
            fixture.returns.enqueueConfirmedReturnsIntoOlderControllers(renewed, renewed.release(handoffToMain = false) {}.tasks)
            fixture.drainReturnQueue()
            renewed.close()
            fixture.tasks.readTasks = { error("A fully restored terminal must not read the task service") }
            val operations = fixture.tasks.operations.toList()
            val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            assertTrue(plan.taskResults().isEmpty())
            assertEquals(operations, fixture.tasks.operations)
        }
    }

    @Test fun allMainHiddenTasksAreHandledBeforeUsersAndAgentsAcrossControllers() {
        TerminalResidualExitFixture().use { fixture ->
            val residual = WorkTaskFixture.task(12, 0, packageName = "residual.app")
            fixture.tasks.tasks = listOf(residual)
            fixture.terminal(fixture.borrow(7, listOf(residual)))
            val user = WorkTaskFixture.task(13, 0, packageName = "user.app")
            fixture.tasks.tasks = fixture.tasks.tasks + user
            val active = fixture.borrow(8, listOf(user))
            val agent = WorkTaskFixture.task(20, 8, packageName = "agent.app")
            fixture.tasks.tasks = fixture.tasks.tasks + agent
            active.readStatusAndProtectMain()
            val beforeExit = fixture.tasks.operations.size
            val plan = fixture.ui(active).returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            val operations = fixture.tasks.operations.drop(beforeExit)
            assertTrue(operations.indexOf("unhide:12:UNCHANGED") < operations.indexOf("hide:13"))
            assertTrue(operations.indexOf("unhide:13:BOTTOM") < operations.indexOf("remove:20"))
            assertTrue(plan.taskResults().all { it.returnConfirmed })
            assertTrue(fixture.tasks.removed.contains(agent.taskId))
        }
    }

    @Test fun exitUsesTheOriginalWriterWhileRecoveryIsInFlight() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.tasks.returnError = null
            val recoveryEntered = CountDownLatch(1)
            val finishRecovery = CountDownLatch(1)
            fixture.beforeUnhide = { operation ->
                if (operation == TaskReturnOperation.RECOVERY) {
                    recoveryEntered.countDown()
                    check(finishRecovery.await(WAIT_SECONDS, TimeUnit.SECONDS))
                }
            }
            val callers = Executors.newFixedThreadPool(2)
            try {
                val recovering = callers.submit { fixture.returns.recoverVisibility(fixture.now.get() + EXIT_MS) }
                assertTrue(recoveryEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val ui = fixture.ui()
                val plan = ui.stopAdmissionAndBeginTaskExit(fixture.now.get() + EXIT_MS)
                ui.interruptTaskInspectionsForExit(plan)
                val exiting =
                    callers.submit {
                        ui.returnTasksBeforeExit(plan)
                        ui.closeUiResourcesBeforeExit(plan)
                    }
                finishRecovery.countDown()
                recovering.get(WAIT_SECONDS, TimeUnit.SECONDS)
                exiting.get(WAIT_SECONDS, TimeUnit.SECONDS)
                assertTrue(plan.taskResults().single().returnConfirmed)
                assertEquals(1, fixture.tasks.operations.count { it == "unhide:12:UNCHANGED" })
                assertEquals(1, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
            } finally {
                finishRecovery.countDown()
                callers.shutdownNow()
            }
        }
    }

    @Test fun terminalClosureAlreadyInFlightKeepsTheCapturedControllerWithoutAnotherParticipantScan() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            val controller = fixture.borrow(7, listOf(task))
            fixture.tasks.returnError = SecurityException("Fixture retains terminal visibility")
            fixture.tasks.tasks = fixture.tasks.tasks.map { it.copy(forcedHidden = true) }
            val closing = CountDownLatch(1)
            val finishClose = CountDownLatch(1)
            fixture.tasks.beforeStopListening = {
                closing.countDown()
                check(finishClose.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }
            try {
                fixture.returns
                    .authorizationEnded(
                        controller = controller,
                        releaseDisplay = { fixture.releaseDisplay(7) },
                        releaseResources = {},
                        recordResult = {},
                    ).get(WAIT_SECONDS, TimeUnit.SECONDS)
                assertTrue(closing.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val ui = fixture.ui()
                val plan = ui.stopAdmissionAndBeginTaskExit(fixture.now.get() + EXIT_MS)
                assertEquals(listOf(task.taskId), plan.taskResults().map { it.fact.taskId })
                finishClose.countDown()
                fixture.drainReturnQueue()
                assertEquals(0, fixture.returns.terminalStatus().length())
                fixture.tasks.returnError = null
                val beforeExit = fixture.tasks.operations.size
                ui.returnTasksBeforeExit(plan)
                ui.closeUiResourcesBeforeExit(plan)
                assertEquals(listOf("unhide:12:UNCHANGED"), fixture.tasks.operations.drop(beforeExit))
                assertTrue(plan.taskResults().single().returnConfirmed)
            } finally {
                finishClose.countDown()
            }
        }
    }

    private companion object {
        const val EXIT_MS = 3000L
        const val WAIT_SECONDS = 5L
    }
}
