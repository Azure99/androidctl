package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MainTaskFrontProtectionTest {
    @Test fun mainProtectionRequiresSystemReportedVisibility() {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = false).copy(focused = true)
        platform.tasks = listOf(app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        try {
            platform.tasks = listOf(app.copy(displayId = WORK_DISPLAY_ID))
            val result = controller.readStatusAndProtectMain()
            assertTrue(result.mainProtection.returned.isEmpty())
            assertFalse(platform.operations.contains("hide:$APP_TASK_ID"))
        } finally {
            controller.close()
        }
    }

    @Test fun homeBeforeTheCrossingLeavesTheAppOnTheWorkDisplay() {
        assertArrivalProtected(
            events = listOf(homeAtFront(), TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID)),
            expectedProtection = false,
        )
    }

    @Test fun aWorkDisplayFrontEventDoesNotDiscardTheMainHomesEvidence() {
        assertArrivalProtected(
            events =
                listOf(
                    homeAtFront(),
                    appAtFront(WORK_DISPLAY_ID),
                    TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID),
                ),
            expectedProtection = false,
        )
    }

    @Test fun anotherUsersFrontEventDoesNotDiscardTheMainHomesEvidence() {
        assertArrivalProtected(
            events =
                listOf(
                    homeAtFront(),
                    appAtFront(MAIN_DISPLAY_ID).copy(userId = ANOTHER_USER_ID),
                    TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID),
                ),
            expectedProtection = false,
        )
    }

    @Test fun takingTheAppBackOnMainDiscardsTheEarlierHomeEvidence() {
        assertArrivalProtected(
            events =
                listOf(
                    homeAtFront(),
                    appAtFront(MAIN_DISPLAY_ID),
                    TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID),
                ),
            expectedProtection = true,
        )
    }

    @Test fun homeAfterTheCrossingDoesNotChangeWhatTheUserWasWatchingAtTheCrossing() {
        assertArrivalProtected(
            events = listOf(TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID), homeAtFront()),
            expectedProtection = true,
        )
    }

    @Test fun homeAfterTheCrossingStillProtectsWhenTheFirstSnapshotPrecedesTheEvents() {
        assertArrivalAfterStaleSnapshot(
            events =
                listOf(
                    TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID),
                    homeAtFront(),
                ),
            expectedProtection = true,
        )
    }

    @Test fun homeBeforeTheCrossingStillAllowsItWhenTheFirstSnapshotPrecedesTheEvents() {
        assertArrivalAfterStaleSnapshot(
            events =
                listOf(
                    homeAtFront(),
                    TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID),
                    appAtFront(MAIN_DISPLAY_ID).copy(taskId = ANOTHER_APP_TASK_ID),
                ),
            expectedProtection = false,
        )
    }

    @Test fun aDepartureDiscardsFrontEvidenceFromAnArrivalThatSnapshotsDidNotObserve() {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true).copy(focused = true)
        val home =
            WorkTaskFixture
                .task(HOME_TASK_ID, MAIN_DISPLAY_ID, visible = true, packageName = "example.launcher")
                .copy(activityType = HOME_ACTIVITY, focused = true)
        platform.tasks = listOf(app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        platform.afterRead = {
            platform.afterRead = {}
            platform.tasks = listOf(app.copy(displayId = WORK_DISPLAY_ID))
            platform.taskEvents.add(TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID))
            platform.taskEvents.add(homeAtFront())
        }
        try {
            assertTrue(
                controller
                    .readStatusAndProtectMain()
                    .mainProtection.returned
                    .isEmpty(),
            )
            platform.tasks = listOf(home, app.copy(focused = false))
            platform.taskEvents.add(TaskDisplayChange(APP_TASK_ID, MAIN_DISPLAY_ID))
            assertTrue(
                controller
                    .readStatusAndProtectMain()
                    .mainProtection.returned
                    .isEmpty(),
            )

            platform.tasks = listOf(home, app.copy(displayId = WORK_DISPLAY_ID))
            val laterArrival = controller.readStatusAndProtectMain()
            assertTrue(laterArrival.mainProtection.returned.isEmpty())
            assertEquals(WORK_DISPLAY_ID, platform.tasks.single { it.taskId == APP_TASK_ID }.displayId)
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun anAuthorizedArrivalKeepsItsMoveAuthorizationUntilAWorkPositionSnapshotArrives() {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true)
        val home =
            WorkTaskFixture
                .task(HOME_TASK_ID, MAIN_DISPLAY_ID, visible = true, packageName = "example.launcher")
                .copy(activityType = HOME_ACTIVITY, focused = true)
        platform.tasks = listOf(home, app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        platform.afterMove = {
            platform.readTasks = { listOf(home, app) }
            platform.afterRead = {
                platform.afterRead = {}
                platform.readTasks = null
                platform.taskEvents.add(appAtFront(MAIN_DISPLAY_ID))
                platform.taskEvents.add(TaskDisplayChange(APP_TASK_ID, WORK_DISPLAY_ID))
                platform.taskEvents.add(homeAtFront())
            }
        }
        try {
            val staleConfirmation =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(app.topActivityInfo),
                    )
                }
            assertEquals("taskPreflightUnknown", staleConfirmation.code)

            val arrival = controller.readStatusAndProtectMain()
            assertTrue(arrival.mainProtection.returned.isEmpty())
            assertEquals(WORK_DISPLAY_ID, platform.tasks.single { it.taskId == APP_TASK_ID }.displayId)
            assertFalse(platform.operations.any { it == "move:$APP_TASK_ID:$MAIN_DISPLAY_ID" })
        } finally {
            controller.close()
        }
    }

    @Test fun openingUsesTheSameHomeEvidenceAsEventProtection() {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true)
        platform.tasks = listOf(app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        try {
            platform.taskEvents.add(homeAtFront())
            val borrowed =
                controller.prepareOpen(
                    WorkTaskFixture.run("open", json("package" to "example.app")),
                    checkNotNull(app.topActivityInfo),
                )
            assertTrue(checkNotNull(borrowed).borrowed)
            assertEquals(WORK_DISPLAY_ID, platform.tasks.single().displayId)
            assertFalse(platform.operations.any { it == "move:$APP_TASK_ID:$MAIN_DISPLAY_ID" })
        } finally {
            controller.close()
        }
    }

    @Test fun openingAfterHomeWasAlreadyFocusedBeforeListenerRegistrationUsesTheInitialFocusFact() {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true)
        val home =
            WorkTaskFixture
                .task(HOME_TASK_ID, MAIN_DISPLAY_ID, visible = true, packageName = "example.launcher")
                .copy(activityType = HOME_ACTIVITY, focused = true)
        platform.tasks = listOf(home, app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        try {
            val borrowed =
                controller.prepareOpen(
                    WorkTaskFixture.run("open", json("package" to "example.app")),
                    checkNotNull(app.topActivityInfo),
                )
            assertTrue(checkNotNull(borrowed).borrowed)
            assertEquals(WORK_DISPLAY_ID, platform.tasks.single { it.taskId == APP_TASK_ID }.displayId)
            assertFalse(platform.operations.any { it == "move:$APP_TASK_ID:$MAIN_DISPLAY_ID" })
        } finally {
            controller.close()
        }
    }

    private fun assertArrivalProtected(
        events: List<WorkTaskEvent>,
        expectedProtection: Boolean,
    ) {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true)
        platform.tasks = listOf(app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        try {
            platform.tasks = listOf(app.copy(displayId = WORK_DISPLAY_ID))
            platform.taskEvents.addAll(events)
            val status = controller.readStatusAndProtectMain()
            assertEquals(expectedProtection, status.mainProtection.returned.isNotEmpty())
            assertEquals(if (expectedProtection) MAIN_DISPLAY_ID else WORK_DISPLAY_ID, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    private fun assertArrivalAfterStaleSnapshot(
        events: List<WorkTaskEvent>,
        expectedProtection: Boolean,
    ) {
        val platform = WorkTaskFixture()
        val app = WorkTaskFixture.task(APP_TASK_ID, MAIN_DISPLAY_ID, visible = true).copy(focused = true)
        platform.tasks = listOf(app)
        val controller = platform.controller(displayId = WORK_DISPLAY_ID)
        platform.afterRead = {
            platform.afterRead = {}
            platform.tasks = listOf(app.copy(displayId = WORK_DISPLAY_ID))
            platform.taskEvents.addAll(events)
        }
        try {
            val staleStatus = controller.readStatusAndProtectMain()
            assertTrue(staleStatus.mainProtection.returned.isEmpty())
            assertTrue(platform.operations.isEmpty())
            assertEquals(WORK_DISPLAY_ID, platform.tasks.single().displayId)

            val arrivalStatus = controller.readStatusAndProtectMain()
            assertEquals(expectedProtection, arrivalStatus.mainProtection.returned.isNotEmpty())
            assertEquals(if (expectedProtection) MAIN_DISPLAY_ID else WORK_DISPLAY_ID, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    private fun homeAtFront(): TaskMovedToFront =
        TaskMovedToFront(
            taskId = HOME_TASK_ID,
            userId = 0,
            displayId = MAIN_DISPLAY_ID,
            activityType = HOME_ACTIVITY,
        )

    private fun appAtFront(displayId: Int): TaskMovedToFront =
        TaskMovedToFront(
            taskId = APP_TASK_ID,
            userId = 0,
            displayId = displayId,
            activityType = STANDARD_ACTIVITY,
        )

    private companion object {
        const val APP_TASK_ID = 12
        const val ANOTHER_APP_TASK_ID = 13
        const val HOME_TASK_ID = 90
        const val MAIN_DISPLAY_ID = 0
        const val WORK_DISPLAY_ID = 7
        const val ANOTHER_USER_ID = 10
        const val STANDARD_ACTIVITY = 1
        const val HOME_ACTIVITY = 2
    }
}
