package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskTerminalObservationTest {
    @Test fun delayedNativeCompletionIsObservedAfterActionsWithoutReorderingAnExistingMainTask() {
        val fixture = TerminalFixture()
        var earlyCompletion = false
        fixture.controller.enqueueCompletionAction { earlyCompletion = true }
        fixture.afterPause = {
            assertTrue(fixture.platform.listenerRegistered)
            val operations = fixture.terminalOperations
            assertTrue(operations.indexOf("remove:$AGENT_TASK") < operations.indexOf("unhide:$WORK_USER_TASK:UNCHANGED"))
            assertTrue(operations.indexOf("unhide:$MAIN_USER_TASK:UNCHANGED") < operations.indexOf("releaseDisplay"))
            assertFalse(operations.any { it.startsWith("move:$MAIN_USER_TASK:") })
            fixture.platform.tasks =
                fixture.platform.tasks
                    .filter { it.taskId != AGENT_TASK }
                    .map { it.copy(displayId = 0, forcedHidden = false) }
            fixture.platform.removed.add(AGENT_TASK)
            fixture.platform.signal()
        }
        try {
            val result = fixture.terminal()
            assertEquals(SAMPLE_MS, fixture.now)
            assertEquals(
                TaskDestination.REMOVED,
                result.tasks
                    .single { it.fact.taskId == AGENT_TASK }
                    .destination,
            )
            assertTrue(result.tasks.all { it.returnConfirmed })
            assertEquals(WORK_DISPLAY, result.beforeTasks[WORK_USER_TASK]?.displayId)
            assertEquals(0, result.beforeTasks[MAIN_USER_TASK]?.displayId)
            assertFalse(earlyCompletion)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertFalse(fixture.platform.listenerRegistered)
            assertTrue(fixture.controller.publishedTaskResults().all { it.returnConfirmed })
        } finally {
            fixture.close()
        }
    }

    @Test fun theOriginalDeadlineRetainsUnknownRemovalAndTheLastKnownWorkDisplay() {
        val fixture = TerminalFixture()
        fixture.platform.onRemove = { taskId ->
            fixture.platform.tasks = fixture.platform.tasks.filter { it.taskId != taskId }
        }
        try {
            val result = fixture.terminal()
            assertEquals(TERMINAL_BUDGET_MS, fixture.now)
            val agent = result.tasks.single { it.fact.taskId == AGENT_TASK }
            assertEquals(TaskDestination.UNKNOWN, agent.destination)
            assertFalse(agent.returnConfirmed)
            val user = result.tasks.single { it.fact.taskId == WORK_USER_TASK }
            assertEquals(WORK_DISPLAY, user.fact.displayId)
            assertFalse(user.returnConfirmed)
            assertEquals(1, fixture.terminalOperations.count { it == "remove:$AGENT_TASK" })
            assertEquals(1, fixture.terminalOperations.count { it == "releaseDisplay" })
            assertEquals(1, fixture.terminalOperations.count { it == "unhide:$WORK_USER_TASK:UNCHANGED" })
            assertTrue(fixture.controller.isTaskTrackingStopped)
        } finally {
            fixture.close()
        }
    }

    @Test fun exitTakesTheSameLedgerBeforeTerminalClosureOrTransfer() {
        val fixture = TerminalFixture()
        val exitBudget = 3000L
        fixture.afterPause = { fixture.controller.requestExit(fixture.now + exitBudget) }
        try {
            val error = assertThrows(Rejected::class.java) { fixture.terminal() }
            assertEquals("stopping", error.code)
            assertFalse(fixture.controller.isTaskTrackingStopped)
            assertTrue(fixture.platform.listenerRegistered)
            fixture.platform.onRemove = { fixture.platform.removed.add(it) }
            val exit = fixture.controller.returnAllExitPhases(fixture.now + exitBudget) {}
            assertTrue(exit.complete)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertTrue(fixture.platform.operations.contains("unhide:$WORK_USER_TASK:BOTTOM"))
        } finally {
            fixture.close()
        }
    }

    private class TerminalFixture {
        val platform = WorkTaskFixture()
        var now = 0L
        var afterPause: () -> Unit = {}
        val controller: WorkTaskController
        private val terminalOperationsStart: Int
        val terminalOperations: List<String> get() = platform.operations.drop(terminalOperationsStart)

        init {
            val workUser = WorkTaskFixture.task(WORK_USER_TASK, 0, packageName = "fixture.work.user")
            val mainUser = WorkTaskFixture.task(MAIN_USER_TASK, 0, packageName = "fixture.main.user")
            platform.tasks = listOf(workUser, mainUser)
            controller =
                platform.controller(now = { now }, pause = {
                    now += SAMPLE_MS
                    afterPause()
                })
            for (task in listOf(workUser, mainUser)) {
                val packageName = checkNotNull(task.topActivityInfo).packageName
                controller.prepareOpen(WorkTaskFixture.run("open", json("package" to packageName)), checkNotNull(task.topActivityInfo))
            }
            platform.tasks =
                platform.tasks.map {
                    if (it.taskId == MAIN_USER_TASK) it.copy(displayId = 0, forcedHidden = true) else it
                } + WorkTaskFixture.task(AGENT_TASK, WORK_DISPLAY, packageName = "fixture.agent")
            controller.readStatusAndProtectMain()
            platform.onRemove = {}
            platform.beforeUnhide = { operation ->
                check(operation == TaskReturnOperation.TERMINAL || operation == TaskReturnOperation.EXIT)
            }
            terminalOperationsStart = platform.operations.size
        }

        fun terminal(): TaskTerminalResult =
            controller.releaseAtTerminal(TERMINAL_BUDGET_MS, {
                platform.operations.add("releaseDisplay")
            }) {}

        fun close() {
            if (!controller.isTaskTrackingStopped) controller.close()
        }
    }

    private companion object {
        const val WORK_DISPLAY = 7
        const val WORK_USER_TASK = 12
        const val MAIN_USER_TASK = 13
        const val AGENT_TASK = 20
        const val SAMPLE_MS = 25L
        const val TERMINAL_BUDGET_MS = 10000L
    }
}
