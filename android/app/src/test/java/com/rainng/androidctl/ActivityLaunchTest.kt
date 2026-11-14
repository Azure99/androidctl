package com.rainng.androidctl

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException

class ActivityLaunchTest {
    private val displays = listOf(DisplayTarget.MAIN, DisplayTarget(DisplayKind.VIRTUAL, 7))

    @Test fun systemPermissionPromptsConfirmOnlyTheTargetsOwnTask() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt))
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            val task =
                result
                    .getJSONObject("data")
                    .getJSONObject("landing")
                    .getJSONArray("matchingTasks")
                    .getJSONObject(0)
            assertEquals("permissionPrompt", task.getString("confirmation"))
            assertEquals(10020, task.getInt("uid"))
            assertEquals(fixture.permissionPrompt.actualComponent, task.getString("activity"))
            assertEquals(fixture.handler.component, task.getString("taskIdentityComponent"))
            assertEquals(1, fixture.starts)
            if (display.kind == DisplayKind.VIRTUAL) {
                val disposition =
                    releaseDisplayTasks(
                        "session close",
                        fixture.run.lease,
                        TaskReleaseMode.RETURN,
                        { fixture.afterLive },
                        { error("No move") },
                        {},
                    )
                assertEquals(1, disposition.getJSONArray("disposableTasks").length())
                assertEquals(0, disposition.getJSONArray("rescueTasks").length())
            }
        }
    }

    @Test fun permissionControllerPackageAloneWrongUidAndForeignTasksDoNotConfirmLanding() {
        for (display in displays) {
            val base = ActivityFixture(display)
            val prompt = base.live().copy(topActivityInfo = base.permissionPrompt)
            val foreign = prompt.copy(baseActivity = null, realActivity = null, origActivity = null, baseIntentComponent = null)
            val cases =
                listOf(
                    prompt.copy(topActivityInfo = base.permissionPrompt.copy(activity = "permission.controller.Manage")),
                    prompt.copy(topActivityInfo = base.permissionPrompt.copy(uid = 1010020)),
                    prompt.copy(topActivityInfo = base.permissionPrompt.copy(uid = null)),
                    foreign,
                    prompt.copy(displayId = if (display.displayId == 0) 7 else 0),
                )
            for (task in cases) {
                val fixture = ActivityFixture(display)
                fixture.afterLive = listOf(task)
                val result = fixture.execute()
                assertEquals(Outcome.UNKNOWN, result.getString("result"))
                assertEquals("unknown", result.getJSONObject("data").getJSONObject("landing").getString("state"))
                assertEquals(1, fixture.starts)
            }
        }
    }

    @Test fun promptResolutionFailureIsReportedOnlyWhenTheExtendedLandingNeedsIt() {
        for (display in displays) {
            val direct = ActivityFixture(display)
            direct.promptError = IllegalStateException("Permission controller unavailable")
            assertEquals(Outcome.DONE, direct.execute().getString("result"))
            assertEquals(0, direct.promptReads)
            val covered = ActivityFixture(display)
            covered.promptError = direct.promptError
            covered.afterLive = listOf(covered.live().copy(topActivityInfo = covered.permissionPrompt))
            val result = covered.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals(
                "Permission controller unavailable",
                result.getJSONObject("data").getJSONObject("permissionPromptError").getString("message"),
            )
            assertFalse(result.getJSONObject("data").has("landingError"))
            assertEquals(1, covered.promptReads)
        }
    }

    @Test fun latePermissionPromptsConfirmPendingLaunchesAndRefreshAcceptedWorkTasks() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = emptyList()
            fixture.duringObservation = { fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt)) }
            assertEquals(Outcome.DONE, fixture.execute().getString("result"))
            assertEquals(1, fixture.starts)
        }
        val virtual = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        virtual.duringObservation = {
            virtual.afterLive = listOf(virtual.live().copy(taskId = 11, topActivityInfo = virtual.permissionPrompt))
        }
        val result = virtual.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        val task =
            result
                .getJSONObject("data")
                .getJSONObject("landing")
                .getJSONArray("matchingTasks")
                .getJSONObject(0)
        assertEquals(11, task.getInt("taskId"))
        assertEquals("permissionPrompt", task.getString("confirmation"))
    }

    @Test fun permissionResolutionErrorsPreserveAlreadyKnownElsewhereTasks() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.promptError = IllegalStateException("Permission controller unavailable")
            fixture.afterLive =
                listOf(
                    fixture.live().copy(topActivityInfo = fixture.permissionPrompt),
                    fixture.live(displayId = if (display.displayId == 0) 7 else 0).copy(taskId = 10),
                )
            val result = fixture.execute()
            val data = result.getJSONObject("data")
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals("elsewhere", data.getJSONObject("landing").getString("state"))
            assertEquals("Permission controller unavailable", data.getJSONObject("permissionPromptError").getString("message"))
            assertFalse(data.has("landingError"))
            assertEquals(1, fixture.promptReads)
            assertEquals(1, fixture.starts)
        }
    }

    @Test fun permissionResolutionFailureDoesNotBlockOrdinaryLandingAfterObservation() {
        for (display in displays) {
            for (resolutionFails in listOf(false, true)) {
                val fixture = ActivityFixture(display)
                if (resolutionFails) fixture.promptError = IllegalStateException("Permission controller unavailable")
                val cover = ActivityInfoFact("other.app", "other.app.Cover", uid = 10030)
                fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = cover))
                fixture.duringObservation = { fixture.afterLive = listOf(fixture.live()) }
                val result = fixture.execute()
                val data = result.getJSONObject("data")
                assertEquals(Outcome.DONE, result.getString("result"))
                assertEquals("observed", data.getJSONObject("landing").getString("state"))
                assertEquals(resolutionFails, data.has("permissionPromptError"))
                assertFalse(data.has("landingError"))
                assertEquals(1, fixture.starts)
                assertEquals(1, fixture.observations)
                if (resolutionFails) assertEquals(1, fixture.promptReads) else assertTrue(fixture.promptReads > 1)
            }
        }
    }

    @Test fun permissionResolutionFailureDoesNotSkipMovementAfterObservation() {
        for (resolutionFails in listOf(false, true)) {
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
            if (resolutionFails) fixture.promptError = IllegalStateException("Permission controller unavailable")
            val external =
                fixture.live(displayId = 0).copy(
                    taskId = 30,
                    baseActivity = "other.app/Other",
                    realActivity = null,
                    origActivity = null,
                    baseIntentComponent = null,
                    topActivity = "other.app/other.app.Other",
                    topActivityInfo = ActivityInfoFact("other.app", "other.app.Other", uid = 10030),
                )
            fixture.beforeLive = listOf(external)
            fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt), external)
            fixture.duringObservation = { fixture.afterLive = listOf(fixture.live(), external.copy(displayId = 7)) }
            val result = fixture.execute()
            val data = result.getJSONObject("data")
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals("unexpectedTaskMove", result.getJSONObject("error").getString("code"))
            val unexpected = data.getJSONObject("taskMovement").getJSONArray("unexpectedTasks").getJSONObject(0)
            assertEquals(30, unexpected.getInt("taskId"))
            assertEquals(resolutionFails, data.has("permissionPromptError"))
            assertFalse(data.has("landingError"))
            val disposition =
                releaseDisplayTasks(
                    "session close",
                    fixture.run.lease,
                    TaskReleaseMode.DISCARD,
                    { fixture.afterLive },
                    { error("Discard must not return a task") },
                    {},
                )
            val rescued = disposition.getJSONArray("rescueTasks").objects()
            assertEquals(listOf(30), rescued.map { it.getInt("taskId") })
            assertEquals("foreign", rescued.single().getString("source"))
            assertTrue(disposition.getJSONArray("disposableTasks").objects().none { it.getInt("taskId") == 30 })
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
            assertEquals(1, fixture.promptReads)
        }
    }

    @Test fun unexpectedMovementStillTakesPriorityOverAPermissionCoveredLanding() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        val external =
            fixture
                .live(
                    displayId = 0,
                ).copy(taskId = 30, baseActivity = "other.app/Other", realActivity = null, origActivity = null, baseIntentComponent = null)
        fixture.beforeLive = listOf(external)
        fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt), external.copy(displayId = 7))
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("unexpectedTaskMove", result.getJSONObject("error").getString("code"))
        assertEquals(0, fixture.promptReads)
    }

    @Test fun permissionPromptsPreserveExternalTaskSources() {
        for (kind in listOf("old", "foreign", "moved")) {
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
            val task = fixture.live().copy(topActivityInfo = fixture.permissionPrompt, taskId = if (kind == "old") 3 else 9)
            if (kind == "old") fixture.beforeLive = listOf(task)
            if (kind == "foreign") requireNotNull(fixture.run.lease.taskHistory).foreign.add(task.taskId)
            if (kind == "moved") {
                fixture.beforeLive = listOf(task.copy(displayId = 0))
                fixture.run.args.put("moveExisting", true)
            }
            fixture.afterLive = listOf(task)
            assertEquals(Outcome.DONE, fixture.execute().getString("result"))
            val fact = displayTaskFact(task, requireNotNull(fixture.run.lease.taskHistory))
            assertEquals(if (kind == "moved") "moved" else "foreign", fact.getString("source"))
        }
    }

    @Test fun zeroSettleAndShortRequestsStillReachTheFirstObservationWithoutExtendingTheCommand() {
        for (timeout in listOf(1000L, 5000L)) {
            val fixture = ActivityFixture(timeoutMs = timeout)
            fixture.run.args.put("settleMs", 0)
            fixture.afterLive = emptyList()
            fixture.duringObservation = {
                assertTrue(fixture.now < fixture.observationUntil)
                assertEquals(fixture.run.budget.deadline - UiBudget.SAMPLE_MS, fixture.observationUntil)
                fixture.now = fixture.observationUntil
                fixture.afterLive = listOf(fixture.live())
            }
            assertEquals(Outcome.DONE, fixture.execute().getString("result"))
            assertTrue(fixture.now < fixture.run.budget.deadline)
            assertEquals(1, fixture.observations)
            val confirmed = ActivityFixture(timeoutMs = timeout)
            confirmed.run.args.put("settleMs", 0)
            assertEquals(Outcome.DONE, confirmed.execute().getString("result"))
            assertEquals(confirmed.run.budget.deadline, confirmed.observationUntil)
        }
    }

    @Test fun anImmediateDialogLeavesAnObservationWindowAndLateLandingCanStillComplete() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.handler.copy(packageName = "permission.controller")))
            fixture.duringObservation = {
                assertTrue(fixture.now < fixture.run.budget.deadline)
                assertEquals(fixture.run.budget.deadline - UiBudget.SAMPLE_MS, fixture.observationUntil)
                fixture.now = fixture.observationUntil
                fixture.afterLive = listOf(fixture.live())
            }
            assertEquals(Outcome.DONE, fixture.execute().getString("result"))
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
        }
    }

    @Test fun dialogsAfterConfirmedLandingDoNotUndoSuccessOnEitherDisplay() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.duringObservation = {
                fixture.afterLive =
                    listOf(fixture.live().copy(topActivityInfo = fixture.handler.copy(packageName = "permission.controller")))
            }
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals("observed", result.getJSONObject("data").getJSONObject("landing").getString("state"))
            assertEquals(1, fixture.starts)
        }
    }

    @Test fun virtualPreflightUsesTaskIdentityIncludingInvisibleTasks() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        val unrelated =
            fixture.live(displayId = 0).copy(
                baseActivity = null,
                topActivity = null,
                realActivity = null,
                origActivity = null,
                baseIntentComponent = null,
                topActivityInfo = null,
                visible = false,
            )
        val cases =
            listOf(
                unrelated.copy(baseActivity = fixture.handler.component),
                unrelated.copy(realActivity = fixture.handler.component),
                unrelated.copy(origActivity = fixture.handler.component),
                unrelated.copy(baseIntentComponent = fixture.handler.component),
            )
        for (task in cases) {
            val attempt = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7)).apply { beforeLive = listOf(task) }
            val result = attempt.execute()
            assertEquals(Outcome.NOT_SENT, result.getString("result"))
            assertEquals("taskOnOtherDisplay", result.getJSONObject("error").getString("code"))
            assertEquals(0, attempt.starts)
            assertEquals(0, attempt.observations)
            assertFalse(
                result
                    .getJSONObject("data")
                    .getJSONObject("preflight")
                    .getJSONArray("conflicts")
                    .getJSONObject(0)
                    .getBoolean("visible"),
            )
        }
        val embedded = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        embedded.beforeLive =
            listOf(unrelated.copy(topActivity = fixture.handler.component, topActivityInfo = fixture.handler, taskId = 21))
        assertEquals(Outcome.DONE, embedded.execute().getString("result"))
        val otherUser =
            ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7)).apply {
                beforeLive =
                    listOf(live(displayId = 0).copy(userId = 10))
            }
        assertEquals(Outcome.DONE, otherUser.execute().getString("result"))
        val main = ActivityFixture().apply { beforeLive = listOf(live(displayId = 7)) }
        assertEquals(Outcome.DONE, main.execute().getString("result"))
        assertEquals(1, main.liveReads)
    }

    @Test fun launchesObserveAfterLandingWithoutRequiringTheSameTopPackageAgain() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.code = 3
            fixture.beforeLive = fixture.afterLive
            fixture.afterLive =
                listOf(
                    fixture.live().copy(
                        topActivity = null,
                        topActivityInfo = fixture.handler.copy(activity = "contacts.app.Successor", targetActivity = null),
                    ),
                )
            fixture.duringObservation = {
                assertEquals(if (display.kind == DisplayKind.VIRTUAL) 2 else 1, fixture.liveReads)
                assertEquals(Outcome.DONE, fixture.run.failure(IllegalStateException("observer")).getString("result"))
            }
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
            val landing = result.getJSONObject("data").getJSONObject("landing")
            assertEquals("getTasks", landing.getString("source"))
            assertEquals("observed", landing.getString("state"))
            assertEquals(
                "contacts.app/contacts.app.Successor",
                landing.getJSONArray("matchingTasks").getJSONObject(0).getString("activity"),
            )
        }
    }

    @Test fun allMatchingTasksAreDeliveredWithoutTheDiagnosticEightTaskCutoff() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = (1..12).map { fixture.live().copy(taskId = it) } +
                (20..35).map { fixture.live().copy(taskId = it, topActivityInfo = fixture.handler.copy(packageName = "other.app")) }
            val result = fixture.execute()
            val landing = result.getJSONObject("data").getJSONObject("landing")
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals(12, landing.getInt("matchingTaskCount"))
            assertEquals((1..12).toList(), landing.getJSONArray("matchingTasks").objects().map { it.getInt("taskId") })
            assertEquals(8, landing.getJSONArray("visibleTasks").length())
            assertEquals(8, landing.getInt("visibleTasksOmitted"))
        }
    }

    @Test fun targetAppearingAfterTheFirstConfirmationWindowStillConfirmsWithoutRelaunching() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = emptyList()
            fixture.afterStart = { fixture.now = 3000L }
            fixture.duringLandingRead = {
                if (fixture.now >= 3500L) fixture.afterLive = listOf(fixture.live())
            }
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals("observed", result.getJSONObject("data").getJSONObject("landing").getString("state"))
            assertEquals(1, fixture.preparations)
            assertEquals(1, fixture.startPreparations)
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
            assertEquals(2, fixture.pauses)
            assertEquals(if (display.kind == DisplayKind.VIRTUAL) 5 else 4, fixture.liveReads)
        }
    }

    @Test fun aNormalMissUsesOnlyTheRemainingBudgetAndKeepsTheDispatchedPrefixUnknown() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = emptyList()
            fixture.afterStart = { fixture.now = 4300L }
            val result = fixture.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals(0, result.getJSONObject("data").getInt("launchCode"))
            assertFalse(result.getJSONObject("data").has("landingError"))
            assertEquals(fixture.run.budget.deadline, fixture.now)
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
            assertEquals(1, fixture.pauses)
            assertEquals(if (display.kind == DisplayKind.VIRTUAL) 3 else 2, fixture.liveReads)
            fixture.run.remember(result)
            assertTrue(
                fixture.run
                    .response()
                    .getJSONObject("data")
                    .getBoolean("dispatchStarted"),
            )
        }
    }

    @Test fun aFailedTaskQueryStopsImmediatelyWithoutSpendingTheRestOfTheBudget() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = emptyList()
            fixture.afterStart = { fixture.now = 3000L }
            fixture.duringLandingRead = { fixture.taskError = IllegalStateException("Task read failed") }
            val result = fixture.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals(0, result.getJSONObject("data").getInt("launchCode"))
            assertTrue(
                result
                    .getJSONObject("data")
                    .getJSONObject("landingError")
                    .getString("message")
                    .contains("Task read failed"),
            )
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
            assertEquals(0, fixture.pauses)
            assertEquals(if (display.kind == DisplayKind.VIRTUAL) 3 else 2, fixture.liveReads)
            assertTrue(fixture.run.budget.remaining() > 0)
        }
    }

    @Test fun aResponseDuringLandingWaitKeepsItsLastKnownFactsAndStopsFurtherQueries() {
        val fixture = ActivityFixture()
        fixture.afterLive = emptyList()
        var early: JSONObject? = null
        var frozen: String? = null
        fixture.duringPause = {
            early = fixture.run.response(expired = true)
            frozen = early.toString()
        }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("requestEnded", result.getJSONObject("data").getJSONObject("landingError").getString("code"))
        assertEquals(frozen, early.toString())
        assertEquals(0, requireNotNull(early).getJSONObject("data").getInt("launchCode"))
        assertEquals("unknown", requireNotNull(early).getJSONObject("data").getJSONObject("landing").getString("state"))
        assertEquals(1, fixture.starts)
        assertEquals(1, fixture.observations)
        assertEquals(1, fixture.liveReads)
        assertEquals(1, fixture.pauses)
    }

    @Test fun missingActualTopWrongFullUidSameUidOtherPackageAndInvisibleTasksCannotConfirm() {
        for (display in displays) {
            val base = ActivityFixture(display)
            val cases =
                listOf(
                    base.live().copy(topActivityInfo = null),
                    base.live().copy(topActivityInfo = base.handler.copy(uid = null)),
                    base.live(uid = 1010001),
                    base.live().copy(topActivityInfo = base.handler.copy(packageName = "other.app")),
                    base.live().copy(visible = false),
                    base.live().copy(userId = 10),
                )
            for (task in cases) {
                val fixture = ActivityFixture(display).apply { afterLive = listOf(task) }
                val result = fixture.execute()
                assertEquals(Outcome.UNKNOWN, result.getString("result"))
                assertEquals("unknown", result.getJSONObject("data").getJSONObject("landing").getString("state"))
                assertEquals(0, result.getJSONObject("data").getInt("launchCode"))
                assertEquals(1, fixture.starts)
            }
            val elsewhere = ActivityFixture(display).apply { afterLive = listOf(live(displayId = if (display.displayId == 0) 7 else 0)) }
            val result = elsewhere.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals("elsewhere", result.getJSONObject("data").getJSONObject("landing").getString("state"))
        }
    }

    @Test fun noBudgetOrTaskReadFailureKeepsUnknownAndAnEarlyResponseKeepsPending() {
        for (display in displays) {
            val exhausted = ActivityFixture(display).apply { afterStart = { now = 5000 } }
            val result = exhausted.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals(if (display.kind == DisplayKind.VIRTUAL) 1 else 0, exhausted.liveReads)
            assertEquals("pending", result.getJSONObject("data").getJSONObject("landing").getString("state"))
            val failed = ActivityFixture(display).apply { afterStart = { taskError = IllegalStateException("Task read failed") } }
            assertEquals(Outcome.UNKNOWN, failed.execute().getString("result"))
            assertEquals(0, failed.pauses)
            val early = ActivityFixture(display)
            var response: JSONObject? = null
            early.duringObservation = { response = early.run.response(expired = true) }
            val final = early.execute()
            assertEquals(Outcome.DONE, final.getString("result"))
            assertEquals(Outcome.DONE, requireNotNull(response).getString("result"))
            assertEquals("observed", requireNotNull(response).getJSONObject("data").getJSONObject("landing").getString("state"))
        }
    }

    @Test fun movementDuringPostLandingObservationIsRecheckedOnlyOnTheVirtualDisplay() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.duringObservation = {
                fixture.afterLive = listOf(fixture.live(displayId = if (display.displayId == 0) 7 else 0))
            }
            val result = fixture.execute()
            assertEquals(if (display.kind == DisplayKind.VIRTUAL) Outcome.UNKNOWN else Outcome.DONE, result.getString("result"))
            assertEquals(
                if (display.kind ==
                    DisplayKind.VIRTUAL
                ) {
                    "elsewhere"
                } else {
                    "observed"
                },
                result.getJSONObject("data").getJSONObject("landing").getString("state"),
            )
            assertEquals(1, fixture.starts)
            assertEquals(1, fixture.observations)
        }
    }

    @Test fun postLandingObservationExhaustingTheBudgetKeepsConfirmedSuccess() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            var reads = 0
            fixture.duringObservation = {
                reads = fixture.liveReads
                fixture.now = fixture.run.budget.deadline
            }
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals("observed", result.getJSONObject("data").getJSONObject("landing").getString("state"))
            assertEquals(reads, fixture.liveReads)
            assertEquals(1, fixture.starts)
        }
    }

    @Test fun postObservationTaskQueryFailureDoesNotEraseConfirmedVirtualLanding() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        fixture.duringObservation = { fixture.taskError = IllegalStateException("Task inspection failed") }
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals("Task inspection failed", result.getJSONObject("data").getJSONObject("landingError").getString("message"))
        assertEquals(1, fixture.starts)
    }

    @Test fun confirmedElsewhereCannotBecomeSuccessDuringTheFollowingObservation() {
        for (display in displays) {
            val fixture = ActivityFixture(display)
            fixture.afterLive = listOf(fixture.live(displayId = if (display.displayId == 0) 7 else 0))
            fixture.duringObservation = { fixture.afterLive = listOf(fixture.live()) }
            val result = fixture.execute()
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertEquals("elsewhere", result.getJSONObject("data").getJSONObject("landing").getString("state"))
            assertEquals(1, fixture.starts)
        }
    }

    @Test fun moveExistingBypassesKnownConflictWithoutChangingLaunchFlags() {
        for (mode in listOf(0, ActivityInfo.LAUNCH_SINGLE_TASK, ActivityInfo.LAUNCH_SINGLE_INSTANCE)) {
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
            fixture.run.args.put("moveExisting", true)
            val handler = fixture.handler.copy(launchMode = mode)
            fixture.prepared = fixture.prepared.copy(resolved = handler, candidates = listOf(handler))
            fixture.beforeLive = listOf(fixture.live(displayId = 0))
            val result = fixture.execute()
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals(1, fixture.starts)
            assertEquals(
                9,
                result
                    .getJSONObject("data")
                    .getJSONObject("taskMovement")
                    .getJSONArray("movedTasks")
                    .getJSONObject(0)
                    .getInt("taskId"),
            )
            assertTrue(9 in requireNotNull(fixture.run.lease.taskHistory).moved)
        }
        val permission =
            ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7)).apply {
                run.args.put("moveExisting", true)
                taskError = SecurityException("Complete task permission missing")
            }
        assertEquals(Outcome.NOT_SENT, permission.execute().getString("result"))
        assertEquals(0, permission.starts)
        val protected = ActivityFixture().apply { run.args.put("moveExisting", true) }
        assertEquals("protected", protected.execute("contacts.app").getJSONObject("error").getString("code"))
        assertEquals(0, protected.starts)
        assertThrows(Rejected::class.java) { ActivityIntent.request(json("package" to "contacts.app", "moveExisting" to "true")) }
    }

    @Test fun unexpectedIncomingTaskOverridesSuccessfulLandingAndRemainsProtected() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        val browser =
            fixture
                .live(
                    displayId = 0,
                ).copy(
                    taskId = 30,
                    baseActivity = "browser.app/Browser",
                    realActivity = "browser.app/Browser",
                    origActivity = null,
                    baseIntentComponent = "browser.app/Browser",
                    topActivity = "browser.app/Browser",
                    topActivityInfo = ActivityInfoFact("browser.app", "browser.app.Browser", uid = 10002),
                )
        fixture.beforeLive = listOf(browser)
        fixture.afterLive = fixture.afterLive + browser.copy(displayId = 7)
        fixture.duringObservation = { fixture.afterLive = listOf(fixture.live()) }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("unexpectedTaskMove", result.getJSONObject("error").getString("code"))
        assertEquals(1, fixture.starts)
        assertTrue(30 in requireNotNull(fixture.run.lease.taskHistory).foreign)
        assertEquals(0, fixture.pauses)
    }

    @Test fun incomingTaskDuringObservationIsCheckedAfterTheTreeWasCollected() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        val browser =
            fixture
                .live(
                    displayId = 0,
                ).copy(
                    taskId = 30,
                    baseActivity = "browser.app/Browser",
                    topActivity = "browser.app/Browser",
                    realActivity = "browser.app/Browser",
                    origActivity = null,
                    baseIntentComponent = "browser.app/Browser",
                    topActivityInfo = ActivityInfoFact("browser.app", "browser.app.Browser", uid = 10002),
                )
        fixture.beforeLive = listOf(browser)
        fixture.duringObservation = { fixture.afterLive = fixture.afterLive + browser.copy(displayId = 7) }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("unexpectedTaskMove", result.getJSONObject("error").getString("code"))
        assertEquals(1, fixture.starts)
        assertEquals(1, fixture.observations)
    }

    @Test fun observationFailureRetainsTheAlreadyConfirmedLaunchFact() {
        val fixture = ActivityFixture()
        fixture.duringObservation = { error("Node collection failed") }
        val error = assertThrows(IllegalStateException::class.java) { fixture.execute() }
        val preserved = fixture.run.failure(error)
        assertEquals(Outcome.DONE, preserved.getString("result"))
        assertEquals("observed", preserved.getJSONObject("data").getJSONObject("landing").getString("state"))
        assertEquals(1, fixture.starts)
    }

    @Test fun restoredRecentTaskKeepsItsOldIdentityAndReturnsByDefault() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        fixture.afterLive = listOf(fixture.live().copy(taskId = 3))
        assertEquals(Outcome.DONE, fixture.execute().getString("result"))
        val sent = mutableListOf<Int>()
        val disposition =
            releaseDisplayTasks(
                "session close",
                fixture.run.lease,
                TaskReleaseMode.requested(json()),
                { fixture.afterLive },
                {
                    sent.add(it.taskId)
                    fixture.afterLive = listOf(it.copy(displayId = 0))
                    0
                },
                {},
            )
        assertEquals(listOf(3), sent)
        assertEquals(3, disposition.getJSONArray("rescueTasks").getJSONObject(0).getInt("taskId"))
        assertEquals("foreign", disposition.getJSONArray("returnedTasks").getJSONObject(0).getString("source"))
    }

    @Test fun previouslyPresentExternalTasksAreNotReportedAsThisOpensMove() {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        val browser =
            fixture.live().copy(
                taskId = 30,
                baseActivity = "browser.app/Browser",
                realActivity = null,
                origActivity = null,
                baseIntentComponent = null,
            )
        fixture.beforeLive = listOf(browser)
        fixture.afterLive = fixture.afterLive + browser
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertFalse(result.getJSONObject("data").has("taskMovement"))
    }

    @Test fun typedFieldsAreCheckedBeforeAnyNativeIntentIsBuilt() {
        val request =
            json(
                "intent" to
                    json(
                        "action" to "action.test",
                        "data" to "content://task/video",
                        "mimeType" to "video/mp4",
                    ),
            )
        val parsed = requireNotNull(ActivityIntent.request(request))
        assertEquals("content://task/video", parsed.data)
        assertEquals("video/mp4", parsed.mimeType)
        assertFalse(parsed.grantRead)
        val url =
            requireNotNull(
                ActivityIntent.request(
                    json(
                        "url" to "content://task/video",
                        "intent" to
                            json(
                                "package" to "video.app",
                                "component" to "video.app/.Player",
                                "mimeType" to "video/mp4",
                                "categories" to JSONArray(listOf("category.extra")),
                            ),
                    ),
                ),
            )
        assertEquals(Intent.ACTION_VIEW, url.action)
        assertEquals("content://task/video", url.data)
        assertEquals(listOf(Intent.CATEGORY_BROWSABLE, "category.extra"), url.categories)
        assertEquals("video/mp4", url.mimeType)
        val ordinaryUrl = requireNotNull(ActivityIntent.request(json("url" to "https://example.org")))
        assertEquals(Intent.ACTION_VIEW, ordinaryUrl.action)
        assertEquals(listOf(Intent.CATEGORY_BROWSABLE), ordinaryUrl.categories)
        assertNull(ordinaryUrl.mimeType)
        assertFalse(ordinaryUrl.grantRead)
        assertTrue(
            requireNotNull(
                ActivityIntent.request(
                    copy(request).apply {
                        getJSONObject("intent").put("grantReadUriPermission", true)
                    },
                ),
            ).grantRead,
        )
        for (bad in listOf(
            json("package" to "old.app", "intent" to json("action" to "action.test")),
            json("intent" to json("flags" to 1)),
            json(
                "intent" to json("component" to "missing"),
            ),
            json("intent" to json("grantReadUriPermission" to 1)),
            json("intent" to json("package" to "first.app", "component" to "other.app/.Editor")),
            json("url" to "https://example.org", "intent" to json("action" to "action.test")),
        )) {
            assertThrows(Rejected::class.java) { ActivityIntent.request(bad) }
        }
    }

    @Test fun resolveHonorsConcreteDefaultsAndAliasesWithoutCountingOrSortingCandidates() {
        val selected = ActivityInfoFact("contacts.app", "contacts.app.Alias", "contacts.app.Editor")
        val other = ActivityInfoFact("contacts.app", "contacts.app.Compact")
        assertSame(selected, concreteActivity(selected, null, listOf(other, selected)))
        assertSame(selected, concreteActivity(selected, selected.component, emptyList()))
        val resolver = ActivityInfoFact("android", "com.android.internal.app.ResolverActivity")
        assertNull(concreteActivity(resolver, null, listOf(selected, other)))
        assertNull(concreteActivity(resolver, resolver.component, listOf(resolver)))
        assertNull(concreteActivity(other, null, listOf(selected)))
        assertNull(concreteActivity(null, null, listOf(selected)))
    }

    @Test fun resolverAndSelfHandlerNeverReachDispatchForTheSameOpenFlow() {
        for (url in listOf(false, true)) {
            val fixture = ActivityFixture()
            if (url) fixture.run.args.put("url", "https://example.org")
            fixture.prepared = fixture.prepared.copy(resolved = ActivityInfoFact("android", "com.android.internal.app.ResolverActivity"))
            assertEquals(Outcome.NOT_SENT, fixture.execute().getString("result"))
            assertEquals(0, fixture.starts)
            assertFalse(fixture.run.dispatchStarted)
        }
        val own = ActivityFixture()
        assertEquals("protected", own.execute("contacts.app").getJSONObject("error").getString("code"))
        assertEquals(0, own.starts)
        assertFalse(own.run.dispatchStarted)
        val absent = ActivityFixture()
        absent.prepared = absent.prepared.copy(resolved = null, candidates = emptyList())
        assertEquals(Outcome.FAILED, absent.execute().getString("result"))
        assertFalse(absent.run.dispatchStarted)
        val unknown = ActivityFixture()
        unknown.prepared = unknown.prepared.copy(resolved = ActivityInfoFact("other.app", "other.app.Page"))
        assertEquals(Outcome.NOT_SENT, unknown.execute().getString("result"))
        assertEquals(0, unknown.starts)
        assertFalse(unknown.run.dispatchStarted)
    }

    @Test fun actualCodesKeepTheirClassificationAndNeverClaimANewInstance() {
        for (code in listOf(0, 1, 2, 3, 77, 99, 100, 101, 102, -94, 222)) {
            val fixture = ActivityFixture().apply { this.code = code }
            val result = fixture.execute()
            assertEquals(
                if (code ==
                    1
                ) {
                    Outcome.UNKNOWN
                } else if (code in 0..99) {
                    Outcome.DONE
                } else {
                    Outcome.FAILED
                },
                result.getString("result"),
            )
            val data = result.getJSONObject("data")
            assertEquals(code, data.getInt("launchCode"))
            assertEquals(activityCodeName(code), data.opt("launchCodeName"))
            assertTrue(fixture.run.dispatchStarted)
            assertFalse(result.toString().contains("new instance"))
        }
        assertEquals("START_TASK_TO_FRONT", activityCodeName(2))
        assertEquals("START_DELIVERED_TO_TOP", activityCodeName(3))
        assertNull(activityCodeName(77))
    }

    @Test fun postReadAndResponseExpiryKeepTheAlreadyReturnedLaunchFact() {
        val fixture = ActivityFixture()
        fixture.afterStart = { fixture.taskError = IllegalStateException("Task read failed") }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(0, result.getJSONObject("data").getInt("launchCode"))
        assertTrue(result.getJSONObject("data").has("landingError"))
        assertEquals(Outcome.UNKNOWN, fixture.run.failure(IllegalStateException("Publication failed")).getString("result"))
        val expired = fixture.run.response(expired = true)
        assertEquals(0, expired.getJSONObject("data").getInt("launchCode"))
        assertTrue(expired.getJSONObject("data").has("landingError"))
        assertThrows(Rejected::class.java) { fixture.run.begin(null) }
        val ended = ActivityFixture()
        ended.run.response(expired = true)
        assertThrows(Rejected::class.java) { ended.execute() }
        assertEquals(0, ended.starts)
        val missingApi = ActivityFixture().apply { prepareStartError = IllegalStateException("IATM method unavailable") }
        val missing = missingApi.execute()
        assertEquals(Outcome.NOT_SENT, missing.getString("result"))
        assertEquals("IATM method unavailable", missing.getJSONObject("error").getString("message"))
        assertTrue(missing.getJSONObject("data").has("handler"))
        assertFalse(missingApi.run.dispatchStarted)
    }

    @Test fun trustworthyPlatformRejectionAndLostReplyKeepTheirDifferentFacts() {
        for (cause in listOf(SecurityException("Denied"), IllegalStateException("Binder reply lost"))) {
            val fixture = ActivityFixture().apply { startError = InvocationTargetException(cause) }
            val result = fixture.execute()
            assertEquals(if (cause is SecurityException) Outcome.FAILED else Outcome.UNKNOWN, result.getString("result"))
            assertTrue(fixture.run.dispatchStarted)
            assertFalse(result.getJSONObject("data").has("launchCode"))
            assertEquals(cause.message, result.getJSONObject("data").getJSONObject("launchError").getString("message"))
        }
    }

    @Test fun boundedCandidateAndLandingDiagnosticsFitTheRealWorkerEnvelope() {
        val fixture = ActivityFixture()
        val candidates = (0..400).map { ActivityInfoFact("app.$it", "Clazz" + "\\\"😀".repeat(1000)) }
        fixture.prepared = fixture.prepared.copy(resolved = null, candidates = candidates)
        val result = fixture.execute()
        val data = result.getJSONObject("data")
        assertEquals(candidates.size, data.getInt("candidateCount"))
        assertTrue(data.getInt("candidatesOmitted") > 0)
        val response = fixture.run.apply { remember(result) }.response(expired = true)
        assertTrue(encodeWorkerResult(response).toByteArray().size < Limits.REPLY_JSON_BYTES)
        assertEquals(Outcome.NOT_SENT, JSONObject(encodeWorkerResult(response)).getJSONObject("result").getString("result"))
        exportResult("candidates", response)
        val known = ActivityFixture()
        known.afterStart = { known.taskError = IllegalStateException("Task read \\\"😀".repeat(10000)) }
        known.execute()
        val delivered = known.run.response(expired = true)
        assertEquals(0, delivered.getJSONObject("data").getInt("launchCode"))
        assertTrue(encodeWorkerResult(delivered).toByteArray().size < Limits.REPLY_JSON_BYTES)
        exportResult("launch-with-landing-error", delivered)
        val preparing = ActivityFixture().apply { prepareError = IllegalStateException("PM \\\"😀".repeat(10000)) }
        val failed = preparing.execute()
        preparing.run.remember(failed)
        assertEquals(Outcome.NOT_SENT, failed.getString("result"))
        assertFalse(preparing.run.dispatchStarted)
        assertTrue(failed.getJSONObject("error").getString("message").contains("omitted"))
        assertTrue(encodeWorkerResult(preparing.run.response()).toByteArray().size < Limits.REPLY_JSON_BYTES)
    }

    private fun exportResult(
        name: String,
        result: JSONObject,
    ) {
        System.getenv("ANDROIDCTL_INTENTS_OUTPUT")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "$name.json").writeText(result.toString())
        }
    }

    class Services {
        val calls = mutableListOf<List<Any?>>()

        fun resolve(
            intent: Intent,
            type: String?,
            flags: Long,
            user: Int,
        ): Any? {
            calls.add(listOf(intent, type, flags, user))
            return null
        }

        @Suppress("LongParameterList", "UnusedParameter")
        fun start(
            caller: Any?,
            packageName: String,
            feature: String?,
            intent: Intent,
            type: String?,
            resultTo: Any?,
            who: String?,
            request: Int,
            flags: Int,
            profiler: Any?,
            options: Any?,
            user: Int,
        ): Int {
            calls.add(listOf(caller, packageName, feature, intent, type, resultTo, who, request, flags, profiler, options, user))
            return 3
        }
    }

    class RecordedIntent : Intent() {
        private var bound: ComponentName? = null
        var appliedFlags = 0
        var jointSetterCalls = 0
        var appliedType: String? = null

        override fun setDataAndType(
            data: Uri?,
            type: String?,
        ): Intent {
            jointSetterCalls++
            appliedType = type
            return this
        }

        override fun setPackage(packageName: String?): Intent = this

        override fun addFlags(flags: Int): Intent {
            appliedFlags = appliedFlags or flags
            return this
        }

        override fun setComponent(component: ComponentName?): Intent {
            bound = component
            return this
        }

        override fun getComponent(): ComponentName? = bound
    }

    @Test fun builderUsesTheJointSetterAndOnlyTheExplicitReadGrantBit() {
        for (grant in listOf(false, true)) {
            val parsed =
                requireNotNull(
                    ActivityIntent.request(
                        json(
                            "intent" to json("action" to "action.test", "mimeType" to "video/mp4", "grantReadUriPermission" to grant),
                        ),
                    ),
                )
            val intent = RecordedIntent()
            assertSame(intent, parsed.build(intent))
            assertEquals(1, intent.jointSetterCalls)
            assertEquals("video/mp4", intent.appliedType)
            assertEquals(if (grant) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0, intent.appliedFlags)
        }
    }

    @Test fun sameResolvedMimeIncludingNullReachesBothPmCallsAndTheRealIatmArgumentPositions() {
        val service = Services()
        val intent = RecordedIntent()
        val component = ComponentName("contacts.app", "contacts.app.EditorAlias")
        val query =
            Services::class.java.getMethod(
                "resolve",
                Intent::class.java,
                String::class.java,
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        val start = Services::class.java.methods.single { it.name == "start" }
        for (type in listOf("video/mp4", null)) {
            service.calls.clear()
            repeat(2) { queryActivityService(service, query, intent, type) }
            val launch = prepareActivityStart(service, start, PreparedActivity(intent, type, null, emptyList()), component)
            assertSame(component, intent.component)
            assertEquals(3, launch())
            assertEquals(listOf(intent, type, 65536L, 0), service.calls[0])
            assertEquals(service.calls[0], service.calls[1])
            assertEquals(listOf(null, "com.android.shell", null, intent, type, null, null, 0, 0, null, null, 0), service.calls[2])
        }
        service.calls.clear()
        assertEquals(
            "activityUnavailable",
            assertThrows(
                Rejected::class.java,
            ) { prepareActivityStart(null, start, PreparedActivity(intent, null, null, emptyList()), component) }.code,
        )
        assertTrue(service.calls.isEmpty())
    }

    @Test fun productionLaunchBindsTheResolvedAliasBeforeDispatchWithoutChangingTheImplicitRequest() {
        val fixture = ActivityFixture()
        val service = Services()
        val method = Services::class.java.methods.single { it.name == "start" }
        val alias = ComponentName(fixture.handler.packageName, fixture.handler.activity)
        val intent = RecordedIntent()
        val prepared = fixture.prepared.copy(intent = intent, explicitComponent = null)
        val platform =
            object : ActivityPlatform {
                override fun prepare(): PreparedActivity = prepared

                override fun liveTasks(): List<LiveTaskFact> = fixture.afterLive

                override fun permissionPrompts(): List<ActivityInfoFact> = error("Direct landing does not need permission resolution")

                override fun prepareStart(
                    prepared: PreparedActivity,
                    handler: ActivityInfoFact,
                ): () -> Int {
                    assertSame(fixture.handler, handler)
                    assertEquals("contacts.app.EditorAlias", handler.activity)
                    assertEquals("contacts.app.Editor", handler.targetActivity)
                    assertNull(prepared.explicitComponent)
                    return prepareActivityStart(service, method, prepared, alias)
                }
            }
        val result =
            ActivityLaunch(fixture.run, "controller.app", platform) { pending ->
                assertSame(alias, intent.component)
                fixture.run.begin(pending)
            }.perform { result, _ -> result }
        assertEquals(Outcome.DONE, result.getString("result"))
        assertSame(alias, (service.calls.single()[3] as Intent).component)
        assertNull(prepared.explicitComponent)
        assertEquals("contacts.app/contacts.app.EditorAlias", result.getJSONObject("data").getJSONObject("handler").getString("component"))
    }
}
