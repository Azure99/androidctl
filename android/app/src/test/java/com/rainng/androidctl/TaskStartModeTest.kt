package com.rainng.androidctl

import android.content.Intent
import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskStartModeTest {
    @Test fun allThreeEntryKindsApplyMultipleTaskOnlyWhenEveryRequiredFactHolds() {
        for (entry in Entry.entries) verifyEntry(entry)
    }

    private fun verifyEntry(entry: Entry) {
        for (scenario in Scenario.entries) {
            val fixture =
                ActivityFixture(
                    target =
                        if (scenario ==
                            Scenario.MAIN_SESSION
                        ) {
                            DisplayTarget.MAIN
                        } else {
                            DisplayTarget(DisplayKind.VIRTUAL, 7)
                        },
                )
            val sentIntent = RecordingActivityIntent()
            var handler = fixture.handler
            if (scenario == Scenario.NONSTANDARD_ACTIVITY) {
                handler = handler.copy(launchMode = ActivityInfo.LAUNCH_SINGLE_TOP)
            }
            if (scenario == Scenario.DOCUMENT_ACTIVITY) {
                handler = handler.copy(documentLaunchMode = ActivityInfo.DOCUMENT_LAUNCH_ALWAYS)
            }
            fixture.prepared = PreparedActivity(sentIntent, null, handler, listOf(handler))
            when (entry) {
                Entry.PACKAGE -> fixture.run.args.put("package", handler.packageName)
                Entry.URL -> fixture.run.args.put("url", "https://example.test")
                Entry.TYPED_INTENT ->
                    fixture.run.args.put(
                        "intent",
                        json("action" to Intent.ACTION_VIEW, "mimeType" to "video/mp4"),
                    )
            }
            val userTask =
                WorkTaskFixture.task(20, 0, packageName = handler.packageName).copy(
                    realActivity = "${handler.packageName}/${handler.packageName}.ExistingUserPage",
                    affinityIntentComponent = "${handler.packageName}/${handler.packageName}.ExistingUserPage",
                    rootAffinity = "10001:user-page",
                )
            fixture.beforeLive = listOf(userTask)
            when (scenario) {
                Scenario.REUSE_ON_WORK -> fixture.beforeLive = listOf(userTask, fixture.live(7))
                Scenario.REUSABLE_ON_ANOTHER_DISPLAY -> fixture.beforeLive = listOf(userTask, fixture.live(9))
                Scenario.AGENT_TASK_EXISTS ->
                    fixture.afterTaskControllerCreated = { tasks ->
                        val agent = userTask.copy(taskId = 30, displayId = 7)
                        fixture.beforeLive = fixture.beforeLive + agent
                        tasks.tasks = fixture.beforeLive
                    }
                Scenario.NO_USER_TASK -> fixture.beforeLive = emptyList()
                else -> Unit
            }
            try {
                fixture.execute()
                val flagApplied = sentIntent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK != 0
                assertEquals("$entry $scenario", scenario == Scenario.ELIGIBLE, flagApplied)
                if (scenario == Scenario.ELIGIBLE) {
                    assertEquals(1, fixture.starts)
                }
            } finally {
                fixture.run.lease.taskController
                    ?.close()
            }
        }
    }

    private enum class Scenario {
        ELIGIBLE,
        REUSE_ON_WORK,
        NONSTANDARD_ACTIVITY,
        DOCUMENT_ACTIVITY,
        REUSABLE_ON_ANOTHER_DISPLAY,
        AGENT_TASK_EXISTS,
        NO_USER_TASK,
        MAIN_SESSION,
    }

    private enum class Entry { PACKAGE, URL, TYPED_INTENT }
}
