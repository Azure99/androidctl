package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ActivityBorrowSelectionTest {
    @Test fun aKnownNonStandardLauncherTaskRefusesBeforeActivityDispatch() {
        for (matchAffinityIntent in listOf(false, true)) {
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, WORK_DISPLAY_ID))
            fixture.run.args.put("package", fixture.handler.packageName)
            val rootMatch = fixture.live(displayId = MAIN_DISPLAY_ID).copy(visible = false, activityType = HOME_ACTIVITY)
            val target =
                if (matchAffinityIntent) {
                    rootMatch.copy(realActivity = OTHER_COMPONENT, affinityIntentComponent = fixture.handler.actualComponent)
                } else {
                    rootMatch
                }
            fixture.beforeLive = listOf(target)
            try {
                val receipt = fixture.execute()
                assertEquals(Outcome.NOT_SENT, receipt.getString("result"))
                assertEquals("taskNotBorrowable", receipt.getJSONObject("error").getString("code"))
                assertEquals(0, fixture.starts)
                assertFalse(fixture.run.dispatchStarted)
                assertEquals(MAIN_DISPLAY_ID, fixture.beforeLive.single().displayId)
            } finally {
                fixture.run.lease.taskController
                    ?.close()
            }
        }
    }

    @Test fun anUnrelatedNonStandardTaskFromTheSamePackageDoesNotBlockTheLauncher() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, WORK_DISPLAY_ID))
        fixture.run.args.put("package", fixture.handler.packageName)
        fixture.beforeLive =
            listOf(
                fixture.live(displayId = MAIN_DISPLAY_ID).copy(
                    taskId = OTHER_TASK_ID,
                    visible = false,
                    activityType = HOME_ACTIVITY,
                    realActivity = OTHER_COMPONENT,
                    affinityIntentComponent = OTHER_COMPONENT,
                ),
            )
        try {
            val receipt = fixture.execute()
            assertEquals(Outcome.DONE, receipt.getString("result"))
            assertEquals("start", receipt.getJSONObject("data").getJSONObject("taskAction").getString("kind"))
            assertEquals(1, fixture.starts)
            assertEquals(MAIN_DISPLAY_ID, fixture.beforeLive.single().displayId)
        } finally {
            fixture.run.lease.taskController
                ?.close()
        }
    }

    @Test fun theExistingOrdinaryAffinityCandidateKeepsPriorityOverANonStandardExactMatch() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, WORK_DISPLAY_ID))
        val handler = fixture.handler.copy(taskAffinity = fixture.handler.packageName)
        fixture.prepared = fixture.prepared.copy(resolved = handler, candidates = listOf(handler))
        fixture.run.args.put("package", handler.packageName)
        val exactNonStandard =
            fixture.live(displayId = MAIN_DISPLAY_ID).copy(
                taskId = OTHER_TASK_ID,
                visible = false,
                activityType = HOME_ACTIVITY,
            )
        val ordinaryAffinityMatch =
            fixture.live(displayId = MAIN_DISPLAY_ID).copy(
                taskId = ORDINARY_TASK_ID,
                visible = false,
                realActivity = OTHER_COMPONENT,
                affinityIntentComponent = OTHER_COMPONENT,
                rootAffinity = "${handler.uid}:${handler.taskAffinity}",
                rootAffinitySource = "fixture.rootAffinity",
            )
        fixture.beforeLive = listOf(exactNonStandard, ordinaryAffinityMatch)
        try {
            val receipt = fixture.execute()
            val action = receipt.getJSONObject("data").getJSONObject("taskAction")
            assertEquals(Outcome.DONE, receipt.getString("result"))
            assertEquals("borrow", action.getString("kind"))
            assertEquals(ORDINARY_TASK_ID, action.getInt("taskId"))
            assertEquals(1, fixture.starts)
            assertEquals(MAIN_DISPLAY_ID, fixture.beforeLive.single { it.taskId == OTHER_TASK_ID }.displayId)
        } finally {
            fixture.run.lease.taskController
                ?.close()
        }
    }

    @Test fun aDocumentOrAnotherUsersExactNonStandardTaskDoesNotBlockANewLauncherStart() {
        for (documentTask in listOf(false, true)) {
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, WORK_DISPLAY_ID))
            fixture.run.args.put("package", fixture.handler.packageName)
            fixture.beforeLive =
                listOf(
                    fixture.live(displayId = MAIN_DISPLAY_ID).copy(
                        taskId = OTHER_TASK_ID,
                        visible = false,
                        activityType = HOME_ACTIVITY,
                        documentTask = documentTask,
                        userId = if (documentTask) PRIMARY_USER_ID else ANOTHER_USER_ID,
                    ),
                )
            try {
                val receipt = fixture.execute()
                assertEquals(Outcome.DONE, receipt.getString("result"))
                assertEquals("start", receipt.getJSONObject("data").getJSONObject("taskAction").getString("kind"))
                assertEquals(1, fixture.starts)
            } finally {
                fixture.run.lease.taskController
                    ?.close()
            }
        }
    }

    private companion object {
        const val MAIN_DISPLAY_ID = 0
        const val WORK_DISPLAY_ID = 7
        const val ORDINARY_TASK_ID = 11
        const val OTHER_TASK_ID = 12
        const val PRIMARY_USER_ID = 0
        const val ANOTHER_USER_ID = 10
        const val HOME_ACTIVITY = 2
        const val OTHER_COMPONENT = "contacts.app/contacts.app.Other"
    }
}
