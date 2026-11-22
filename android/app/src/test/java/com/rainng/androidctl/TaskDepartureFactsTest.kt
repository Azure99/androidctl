package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskDepartureFactsTest {
    @Test fun aNewCommandReportsThatTheTaskIsBackUsingItsCurrentTaskResult() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            platform.tasks = listOf(WorkTaskFixture.task(TASK_ID, WORK_DISPLAY))
            controller.readStatusAndProtectMain()
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, 0))
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, WORK_DISPLAY))
            val run = WorkTaskFixture.run("snapshot")
            val error = assertThrows(Rejected::class.java) { controller.beginCommand(run) }
            assertEquals(BACK_ON_WORK_MESSAGE, error.message)
            assertBackOnWorkFacts(run)
        } finally {
            controller.close()
        }
    }

    @Test fun aDepartureDiscoveredDuringACommandIncludesTheSameCurrentFactsAndReason() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            platform.tasks = listOf(WorkTaskFixture.task(TASK_ID, WORK_DISPLAY))
            val run = WorkTaskFixture.run("click")
            controller.beginCommand(run)
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, 0))
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, WORK_DISPLAY))
            controller.readTasksAndProtectMain(run)
            val error = assertThrows(Rejected::class.java) { controller.checkCommandTarget(run) }
            assertEquals(BACK_ON_WORK_MESSAGE, error.message)
            assertBackOnWorkFacts(run)
        } finally {
            controller.close()
        }
    }

    @Test fun aTaskStillAwayRetainsTheOriginalReasonsAndItsActualLocation() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            val task = WorkTaskFixture.task(TASK_ID, WORK_DISPLAY)
            platform.tasks = listOf(task)
            val active = WorkTaskFixture.run("click")
            controller.beginCommand(active)
            platform.tasks = listOf(task.copy(displayId = 0))
            controller.readTasksAndProtectMain(active)
            val currentError = assertThrows(Rejected::class.java) { controller.checkCommandTarget(active) }
            assertEquals(
                "The selected task left the work display; explicitly open the application before continuing",
                currentError.message,
            )
            val next = WorkTaskFixture.run("click")
            val beginError = assertThrows(Rejected::class.java) { controller.beginCommand(next) }
            assertEquals("Task $TASK_ID left the work display; explicitly open the application before continuing", beginError.message)
            val taskResult = checkNotNull(next.taskReports).getJSONArray("taskResults").getJSONObject(0)
            assertEquals(0, taskResult.getInt("lastDisplayId"))
            assertEquals("onMain", taskResult.getString("destination"))
        } finally {
            controller.close()
        }
    }

    @Test fun aConfirmedRemovalDoesNotDescribeTheLastWorkLocationAsCurrent() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            platform.tasks = listOf(WorkTaskFixture.task(TASK_ID, WORK_DISPLAY))
            controller.readStatusAndProtectMain()
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, 0))
            platform.taskEvents.add(TaskDisplayChange(TASK_ID, WORK_DISPLAY))
            platform.removed.add(TASK_ID)
            platform.tasks = emptyList()

            val run = WorkTaskFixture.run("click")
            val error = assertThrows(Rejected::class.java) { controller.beginCommand(run) }
            assertEquals("Task $TASK_ID left the work display; explicitly open the application before continuing", error.message)
            val reports = checkNotNull(run.taskReports)
            assertEquals(TASK_ID, reports.getJSONObject("taskMovement").getJSONArray("leftTaskIds").getInt(0))
            val taskResult = reports.getJSONArray("taskResults").getJSONObject(0)
            assertEquals("removed", taskResult.getString("destination"))
            assertTrue(taskResult.getBoolean("returnConfirmed"))
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    private fun assertBackOnWorkFacts(run: UiRun) {
        val reports = checkNotNull(run.taskReports)
        assertEquals(TASK_ID, reports.getJSONObject("taskMovement").getJSONArray("leftTaskIds").getInt(0))
        assertTrue(reports.getBoolean("uiRefsInvalidated"))
        val taskResult = reports.getJSONArray("taskResults").getJSONObject(0)
        assertEquals(TASK_ID, taskResult.getInt("taskId"))
        assertEquals(WORK_DISPLAY, taskResult.getInt("lastDisplayId"))
        assertEquals("onWorkDisplay", taskResult.getString("destination"))
    }

    private companion object {
        const val TASK_ID = 20
        const val WORK_DISPLAY = 7
        const val BACK_ON_WORK_MESSAGE =
            "Task $TASK_ID left the work display unexpectedly and is on it again; " +
                "it must be explicitly opened again before this session can use it."
    }
}
