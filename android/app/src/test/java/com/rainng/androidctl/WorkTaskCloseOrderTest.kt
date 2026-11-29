package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class WorkTaskCloseOrderTest {
    @Test fun anExplicitCloseKeepsTheSessionAndReportsReturnedUsersWhenAgentRemovalIsUnconfirmed() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(USER_TASK, WORK_DISPLAY))
        val controller = platform.controller(now = SystemClock::elapsedRealtime, pause = { Thread.sleep(REMOVAL_STEP_MS) })
        val sessions = Sessions(SystemClock::elapsedRealtime) {}
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, WORK_DISPLAY))
        lease.taskController = controller
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val ui = UiBackend(context, sessions, "fixture-worker", Executor { it.run() })
        try {
            controller.readStatusAndProtectMain()
            platform.tasks = platform.tasks + WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app")
            platform.onRemove = {}
            val response =
                ui.targets.execute(
                    WorkTaskFixture.owner,
                    "session.close",
                    json(),
                    SystemClock.elapsedRealtime() + ATTEMPT_BUDGET_MS,
                )
            assertEquals(Outcome.FAILED, response.getString("result"))
            assertSame(lease, sessions.activeLease())
            val results =
                response
                    .getJSONObject("data")
                    .getJSONArray("taskResults")
                    .objects()
                    .associateBy { it.getInt("taskId") }
            assertTrue(results.getValue(USER_TASK).getBoolean("returnConfirmed"))
            assertFalse(results.getValue(AGENT_TASK).getBoolean("returnConfirmed"))
        } finally {
            ui.taskReturns.releaseReturnPowerAndStop(ui.taskReturns.stopReturnsAndListExitCycles())
            controller.close()
        }
    }

    @Test fun usersAreReturnedBeforeAnUnconfirmedAgentRemovalConsumesTheAttemptBudget() {
        var instant = 0L
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(USER_TASK, WORK_DISPLAY))
        val controller = platform.controller(now = { instant }, pause = { instant += REMOVAL_STEP_MS })
        try {
            controller.readStatusAndProtectMain()
            platform.tasks = platform.tasks + WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app")
            platform.onRemove = {}
            val result =
                controller.release(handoffToMain = false, deadline = ATTEMPT_BUDGET_MS) {
                    if (instant >= ATTEMPT_BUDGET_MS) throw Rejected("timeout", "Close return budget exhausted")
                }
            val returnIndex = platform.operations.indexOf("unhide:$USER_TASK:BOTTOM")
            val removalIndex = platform.operations.indexOf("remove:$AGENT_TASK")
            assertTrue(returnIndex >= 0)
            assertTrue(removalIndex > returnIndex)
            assertTrue(result.tasks.single { it.fact.taskId == USER_TASK }.returnConfirmed)
            val agent = result.tasks.single { it.fact.taskId == AGENT_TASK }
            assertFalse(agent.returnConfirmed)
            assertEquals("timeout", (agent.returnError?.cause as? Rejected)?.code)
            assertFalse(result.complete)
        } finally {
            controller.close()
        }
    }

    @Test fun anAgentThatBecomesUserOwnedDuringRemovalIsReturnedWithoutWaitingForItsRemovalEvent() {
        val platform = WorkTaskFixture()
        val controller =
            platform.controller(pause = {
                platform.taskEvents.add(TaskDisplayChange(AGENT_TASK, 0))
                platform.taskEvents.add(TaskDisplayChange(AGENT_TASK, WORK_DISPLAY))
            })
        try {
            platform.tasks = listOf(WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app"))
            platform.onRemove = {}
            val result = controller.release(handoffToMain = false) {}
            val task = result.tasks.single()
            assertTrue(task.returnConfirmed)
            assertEquals(TaskOwner.USER, task.handledAs)
            assertEquals(TaskDestination.MAIN_BOTTOM, task.destination)
            assertEquals(
                listOf("remove:$AGENT_TASK", "hide:$AGENT_TASK", "move:$AGENT_TASK:0", "unhide:$AGENT_TASK:BOTTOM"),
                platform.operations,
            )
        } finally {
            controller.close()
        }
    }

    @Test fun theAdditionalReturnDoesNotExtendAnExpiredAttempt() {
        var instant = 0L
        val platform = WorkTaskFixture()
        val controller =
            platform.controller(now = { instant }, pause = {
                instant = ATTEMPT_BUDGET_MS
                platform.taskEvents.add(TaskDisplayChange(AGENT_TASK, 0))
                platform.taskEvents.add(TaskDisplayChange(AGENT_TASK, WORK_DISPLAY))
            })
        try {
            platform.tasks = listOf(WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app"))
            platform.onRemove = {}
            val result =
                controller.release(handoffToMain = false, deadline = ATTEMPT_BUDGET_MS) {
                    if (instant >= ATTEMPT_BUDGET_MS) throw Rejected("timeout", "Close return budget exhausted")
                }
            assertEquals(listOf("remove:$AGENT_TASK"), platform.operations)
            val task = result.tasks.single()
            assertEquals(TaskOwner.USER, task.handledAs)
            assertFalse(task.returnConfirmed)
            assertEquals("timeout", (task.returnError?.cause as? Rejected)?.code)
            assertEquals(ATTEMPT_BUDGET_MS, instant)
        } finally {
            controller.close()
        }
    }

    @Test fun aFailedFirstUserReturnIsNotRetriedByTheAdditionalReturnRound() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(USER_TASK, WORK_DISPLAY))
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            platform.tasks = platform.tasks + WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app")
            platform.returnError = SecurityException("Return movement is unavailable")
            val result = controller.release(handoffToMain = false) {}
            assertEquals(1, platform.operations.count { it == "hide:$USER_TASK" })
            assertEquals(TaskDestination.REMOVED, result.tasks.single { it.fact.taskId == AGENT_TASK }.destination)
            assertFalse(result.tasks.single { it.fact.taskId == USER_TASK }.returnConfirmed)
        } finally {
            controller.close()
        }
    }

    @Test fun theFiveMinuteOrdinaryAttemptReturnsUsersFirstAndTerminalCleanupStillRemovesAgentsFirst() {
        val clock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(USER_TASK, WORK_DISPLAY))
        val controller = platform.controller(now = { clock.now }, pause = { clock.now += REMOVAL_STEP_MS })
        val coordinator =
            TaskReturnCoordinator(
                acquirePower = { TaskReturnPowerFixture() },
                event = { _, _ -> },
                now = { clock.now },
                scheduler = clock,
            )
        try {
            controller.readStatusAndProtectMain()
            platform.tasks = platform.tasks + WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "agent.app")
            platform.onRemove = {}
            platform.returnError = SecurityException("Return movement is unavailable")
            coordinator
                .authorizationEnded(
                    controller,
                    releaseDisplay = {},
                    releaseResources = {},
                    recordResult = {
                        // End the ordinary movement fault before final cleanup so
                        // its successful unhide ordering remains observable.
                        if (clock.now >= TERMINAL_OFFSET_MS) platform.returnError = null
                    },
                ).get()
            clock.advanceTo(FIRST_RETRY_MS)
            clock.advanceTo(SECOND_RETRY_MS)
            platform.operations.clear()
            clock.advanceTo(TERMINAL_OFFSET_MS)
            assertEquals("hide:$USER_TASK", platform.operations.first())
            val removals = platform.operations.withIndex().filter { it.value == "remove:$AGENT_TASK" }
            assertEquals(2, removals.size)
            val terminalRemoval = removals.last().index
            val terminalUnhide = platform.operations.indexOf("unhide:$USER_TASK:UNCHANGED")
            assertTrue(terminalRemoval < terminalUnhide)
        } finally {
            coordinator.releaseReturnPowerAndStop(coordinator.stopReturnsAndListExitCycles())
            controller.close()
        }
    }

    private companion object {
        const val USER_TASK = 12
        const val AGENT_TASK = 20
        const val WORK_DISPLAY = 7
        const val ATTEMPT_BUDGET_MS = 1000L
        const val REMOVAL_STEP_MS = 250L
        const val FIRST_RETRY_MS = 10000L
        const val SECOND_RETRY_MS = 60000L
        const val TERMINAL_OFFSET_MS = 300000L
    }
}
