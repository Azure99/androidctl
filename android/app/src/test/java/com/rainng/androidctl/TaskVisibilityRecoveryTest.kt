package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskVisibilityRecoveryTest {
    @Test fun anAbsentTerminalTaskDoesNotReuseItsHistoricalMainVisibility() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(30, 0)
            fixture.tasks.tasks = listOf(task)
            val controller = fixture.borrow(7, listOf(task.copy(visible = false)))
            fixture.terminal(controller)
            fixture.tasks.tasks = emptyList()
            fixture.tasks.returnError = null
            val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            val result = plan.taskResults().single()
            assertFalse(result.returnConfirmed)
            assertNull(result.returnEvidence)
            assertEquals(TaskDestination.UNKNOWN, result.destination)
        }
    }

    @Test fun aFailedReadCannotReuseHistoricalMainVisibilityAsObservedSuccess() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(30, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            fixture.tasks.readTasks = { throw SecurityException("Fixture cannot read current task positions") }
            val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            val result = plan.taskResults().single()
            assertFalse(result.returnConfirmed)
            assertNull(result.returnEvidence)
            assertTrue(checkNotNull(result.returnError).cause is SecurityException)
        }
    }

    @Test fun aNewUnhiddenFactIsObservedByTheOriginalController() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(30, 0)
            fixture.tasks.tasks = listOf(task)
            val controller = fixture.borrow(7, listOf(task))
            fixture.terminal(controller)
            fixture.tasks.returnError = null
            fixture.tasks.hiddenReadback = false
            val plan = fixture.ui().returnTasksAndCleanForTest(fixture.now.get() + EXIT_MS)
            assertEquals(TaskReturnEvidence.OBSERVED, plan.taskResults().single().returnEvidence)
            assertTrue(controller.publishedTaskResults().single().returnConfirmed)
        }
    }

    private companion object {
        const val EXIT_MS = 3000L
    }
}
