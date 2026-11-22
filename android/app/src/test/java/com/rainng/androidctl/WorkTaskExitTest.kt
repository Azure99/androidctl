package com.rainng.androidctl

import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkTaskExitTest {
    @Test fun exitObservesAnExternallyMovedMainTaskWithoutRunningOrdinaryTopProtection() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true, packageName = "watched.app")
        val underneath = WorkTaskFixture.task(20, 0, packageName = "underneath.app")
        val pending = WorkTaskFixture.task(30, 7, packageName = "pending.app")
        platform.tasks = listOf(watched, underneath, pending)
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            platform.tasks =
                listOf(watched.copy(displayId = 7, visible = false), underneath, pending.copy(displayId = 0, forcedHidden = true))
            controller.requestExit(EXIT_MS)
            controller.returnExitPhaseAndCloseAtEnd(TaskExitPhase.MAIN_HIDDEN, EXIT_MS) {}
            assertEquals(listOf("unhide:30:UNCHANGED"), platform.operations)
            controller.returnExitPhaseAndCloseAtEnd(TaskExitPhase.USER_TASKS, EXIT_MS) {}
            controller.returnExitPhaseAndCloseAtEnd(TaskExitPhase.AGENT_TASKS, EXIT_MS) {}
            assertEquals(listOf("unhide:30:UNCHANGED", "hide:12", "move:12:0", "unhide:12:BOTTOM"), platform.operations)
            assertTrue(controller.publishedTaskResults().all { it.returnConfirmed })
            assertTrue(controller.isTaskTrackingStopped)
        } finally {
            if (!controller.isTaskTrackingStopped) controller.returnAllExitPhases(EXIT_MS) {}
        }
    }

    @Test fun exitInterruptsTheRemovalWaitAndRestoresHiddenMainThenUsersThenAgentTasks() {
        val platform = WorkTaskFixture()
        val hidden = WorkTaskFixture.task(12, 0)
        val borrowed = WorkTaskFixture.task(13, 0, packageName = "borrowed.app")
        platform.tasks = listOf(hidden, borrowed)
        val controller = platform.controller(now = SystemClock::elapsedRealtime, pause = { Thread.sleep(25) })
        val removing = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "borrowed.app")), checkNotNull(borrowed.topActivityInfo))
            platform.tasks =
                listOf(hidden.copy(displayId = 7), WorkTaskFixture.task(20, 7, packageName = "agent.app")) +
                platform.tasks.filter { it.taskId != 12 }
            controller.readStatusAndProtectMain()
            platform.tasks =
                platform.tasks.map { if (it.taskId == hidden.taskId) it.copy(displayId = 0, visible = false, forcedHidden = true) else it }
            controller.readStatusAndProtectMain()
            platform.onRemove = {
                if (removing.count > 0) {
                    // Ordinary close has already returned its users. Introduce
                    // the pending locations that this exit must handle while
                    // that close is waiting for Agent removal confirmation.
                    platform.tasks =
                        platform.tasks.map { task ->
                            when (task.taskId) {
                                hidden.taskId -> task.copy(displayId = 0, visible = false, forcedHidden = true)
                                borrowed.taskId -> task.copy(displayId = 7, visible = false)
                                else -> task
                            }
                        }
                    removing.countDown()
                }
            }
            val returning = caller.submit<TaskDisposition> { controller.release(handoffToMain = false) {} }
            assertTrue(removing.await(5, TimeUnit.SECONDS))
            val beforeExit = platform.operations.size
            val started = SystemClock.elapsedRealtime()
            val deadline = started + 3000
            controller.requestExit(deadline)
            val result =
                controller.returnAllExitPhases(deadline) {
                    platform.tasks = platform.tasks.map { it.copy(displayId = 0) }
                }
            returning.get(5, TimeUnit.SECONDS)
            val exitOperations = platform.operations.drop(beforeExit)
            assertTrue(exitOperations.indexOf("unhide:12:UNCHANGED") < exitOperations.indexOf("hide:13"))
            assertTrue(exitOperations.indexOf("unhide:13:BOTTOM") < exitOperations.indexOf("remove:20"))
            assertFalse(result.tasks.single { it.fact.taskId == 20 }.returnConfirmed)
            assertTrue(result.tasks.single { it.fact.taskId == 13 }.returnConfirmed)
            assertEquals(TaskReturnEvidence.CALL_RETURNED, result.tasks.single { it.fact.taskId == 13 }.returnEvidence)
            assertTrue(SystemClock.elapsedRealtime() - started < 3000)
            assertTrue(controller.isTaskTrackingStopped)
        } finally {
            caller.shutdownNow()
            if (!controller.isTaskTrackingStopped) controller.close()
        }
    }

    private companion object {
        const val EXIT_MS = 3000L
    }
}
