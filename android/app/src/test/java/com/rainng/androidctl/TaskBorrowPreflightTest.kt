package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TaskBorrowPreflightTest {
    @Test fun theLastMovementReadRefusesASelectedTaskThatHasAlreadyChangedDisplays() {
        val current = WorkTaskFixture.task(APP_TASK_ID, ANOTHER_WORK_DISPLAY_ID)
        val rejected =
            assertThrows(Rejected::class.java) {
                requireTaskEligibility(current, check = TaskEligibilityCheck.BEFORE_BORROW)
            }
        assertEquals("taskPreflightUnknown", rejected.code)
    }

    @Test fun theLastMovementReadReportsStructuralChangesAsAnOutdatedSelection() {
        val selected = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID)
        val changedTasks =
            listOf(
                selected.copy(activityType = HOME_ACTIVITY),
                selected.copy(windowingMode = PINNED_WINDOW),
                selected.copy(windowingMode = FREEFORM_WINDOW),
                selected.copy(windowingMode = MULTI_WINDOW),
            )
        for (current in changedTasks) {
            val rejected =
                assertThrows(Rejected::class.java) {
                    requireTaskEligibility(current, check = TaskEligibilityCheck.BEFORE_BORROW)
                }
            assertEquals("taskPreflightUnknown", rejected.code)
        }
    }

    private companion object {
        const val APP_TASK_ID = 12
        const val MAIN_DISPLAY_ID = 0
        const val ANOTHER_WORK_DISPLAY_ID = 8
        const val HOME_ACTIVITY = 2
        const val PINNED_WINDOW = 2
        const val FREEFORM_WINDOW = 5
        const val MULTI_WINDOW = 6
    }
}
