package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TaskReturnCoordinatorTest {
    @Test fun admissionChecksUseTheSamePendingRuleAndReadableTimeBoundaries() {
        val fixture = RetainedReturn()
        val sessions =
            Sessions(
                now = { fixture.clock.now },
                rejectPendingTaskReturns = fixture.coordinator::throwIfReturnPending,
                clearLeaseUi = {},
            )
        try {
            fixture.start()
            val expectedGuidance =
                mapOf(
                    0L to "Try again in about 5 minutes.",
                    240000L to "Try again in about 1 minute.",
                    298000L to "Try again in about 2 seconds.",
                    299000L to "Try again in about 1 second.",
                    299500L to "Try again in a few seconds.",
                    301000L to "Try again in a few seconds.",
                )
            for ((instant, guidance) in expectedGuidance) {
                fixture.clock.now = instant
                val coordinated = assertThrows(Rejected::class.java) { fixture.coordinator.throwIfReturnPending() }
                val admission = assertThrows(Rejected::class.java) { sessions.prepareChange(WorkTaskFixture.owner) }
                assertEquals("taskReturnPending", admission.code)
                assertEquals(coordinated.message, admission.message)
                assertTrue(admission.message.endsWith(guidance))
            }
        } finally {
            fixture.close()
        }
    }

    @Test fun initialCompletionWaitsForTheOwnerAfterItsWaitingCallerTimesOut() {
        val clock = TaskReturnFixture(runImmediateTasks = false)
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller =
            WorkTaskController(
                displayId = 7,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                now = { clock.now },
            )
        val coordinator =
            TaskReturnCoordinator(
                acquirePower = { TaskReturnPowerFixture() },
                event = { _, _ -> },
                now = { clock.now },
                scheduler = clock,
            )
        val enteredUnhide = CountDownLatch(1)
        val releaseUnhide = CountDownLatch(1)
        val caller = Executors.newSingleThreadExecutor()
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            platform.beforeUnhide = {
                enteredUnhide.countDown()
                check(releaseUnhide.await(TaskReturnCoordinator.FIRST_ATTEMPT_MS + 2000, TimeUnit.MILLISECONDS))
            }
            val waitingAttempt =
                coordinator.authorizationEnded(
                    controller = controller,
                    releaseDisplay = {},
                    releaseResources = {},
                    recordResult = {},
                )
            val runAttempt = caller.submit { clock.advanceTo(0) }
            assertTrue(enteredUnhide.await(5, TimeUnit.SECONDS))
            runAttempt.get(TaskReturnCoordinator.FIRST_ATTEMPT_MS + 1000, TimeUnit.MILLISECONDS)
            assertTrue(waitingAttempt.isDone)
            assertFalse(checkNotNull(coordinator.timing(7)).getBoolean("initialAttemptCompleted"))
            releaseUnhide.countDown()
            val published = controller.readStatusAndProtectMain().toJson(authorizationEnded = true)
            assertTrue(published.getJSONArray("taskResults").objects().all { it.getBoolean("returnConfirmed") })
            assertTrue(checkNotNull(coordinator.timing(7)).getBoolean("initialAttemptCompleted"))
        } finally {
            releaseUnhide.countDown()
            caller.shutdownNow()
            clock.shutdownNow()
            controller.close()
        }
    }

    @Test fun successfulSettlementRetiresTheClosedOwnerEvenWhenListenerUnregistrationFails() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.platform.beforeStopListening = { throw SecurityException("Fixture refuses listener unregistration") }
            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            fixture.controller.readStatusAndProtectMain()
            fixture.clock.advanceTo(1)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertTrue(fixture.controller.publishedTaskResults().all { it.returnConfirmed })
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.power.releases)
            assertTrue(fixture.released)
            val failedUnregister = fixture.events.single { it.name == "taskListenerUnregistered" }.data
            assertFalse(failedUnregister.getBoolean("success"))
            assertTrue(failedUnregister.has("error"))
            fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(2000)
        } finally {
            fixture.close()
        }
    }

    @Test fun exitKeepsAnAlreadyClosingSuccessfulSettlementAndItsPowerForExitCleanup() {
        val fixture = RetainedReturn()
        var exitDeadline: Long? = null
        try {
            fixture.start()
            fixture.platform.beforeStopListening = {
                val deadline = fixture.clock.now + 3000
                exitDeadline = deadline
                fixture.beginExit(deadline)
            }
            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            fixture.controller.readStatusAndProtectMain()
            fixture.clock.advanceTo(1)
            assertNotNull(exitDeadline)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertFalse(fixture.released)
            assertEquals(0, fixture.power.releases)
            val cycles = fixture.coordinator.stopReturnsAndListExitCycles()
            assertTrue(
                fixture.controller
                    .publishedTaskResults()
                    .single()
                    .returnConfirmed,
            )
            fixture.coordinator.releaseReturnPowerAndStop(cycles)
            assertEquals(1, fixture.power.releases)
            assertFalse(fixture.events.any { it.name == "taskReturnTerminalCreated" })
        } finally {
            fixture.close()
        }
    }

    @Test fun aQueuedSettlementKeepsTheCycleWhenItsOwnerBecamePendingAgainAndSettlesAfterTheNextClear() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            val returned = WorkTaskFixture.task(12, 0, visible = true)
            fixture.platform.tasks = listOf(returned)
            fixture.controller.readStatusAndProtectMain()
            assertFalse(fixture.controller.hasIncompleteTasks)
            fixture.platform.tasks = listOf(returned, WorkTaskFixture.task(13, 7, packageName = "other.app"))
            fixture.controller.readStatusAndProtectMain()
            assertTrue(fixture.controller.hasIncompleteTasks)
            fixture.clock.advanceTo(1)
            assertEquals(300000L, fixture.coordinator.timing(7)?.getLong("finalHandlingAtElapsedMs"))
            assertEquals(10000L, fixture.coordinator.timing(7)?.getLong("nextRetryAtElapsedMs"))
            assertEquals(0, fixture.power.releases)
            assertFalse(fixture.released)
            assertFalse(fixture.controller.isTaskTrackingStopped)
            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(displayId = 0, visible = true, forcedHidden = false) }
            fixture.controller.readStatusAndProtectMain()
            fixture.clock.advanceTo(2)
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.power.releases)
            assertTrue(fixture.released)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertFalse(fixture.events.any { it.name == "taskReturnTerminalCreated" })
        } finally {
            fixture.close()
        }
    }

    @Test fun anImmediateAttemptStopsAtTheOriginalTerminalInsteadOfTakingAnotherTenSeconds() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(10000)
            fixture.clock.advanceTo(60000)
            fixture.clock.now = 299000
            fixture.platform.returnError = null
            val previousOperations = fixture.platform.operations.toList()
            fixture.platform.afterRead = { fixture.clock.now = 300000 }
            val error =
                assertThrows(Rejected::class.java) { fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(320000) }
            assertEquals("taskReturnPending", error.code)
            assertEquals(previousOperations, fixture.platform.operations)
            assertEquals(300000L, fixture.coordinator.timing(7)?.getLong("finalHandlingAtElapsedMs"))
        } finally {
            fixture.close()
        }
    }

    @Test fun terminalUnhideWithNoHiddenReadbackReportsTheProductsReturnedCall() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(10000)
            fixture.clock.advanceTo(60000)
            fixture.platform.returnError = null
            fixture.platform.beforeUnhide = { operation ->
                if (operation == TaskReturnOperation.NORMAL) throw SecurityException("Ordinary fixture return refused")
                fixture.platform.tasks = fixture.platform.tasks.map { it.copy(visible = true) }
            }
            fixture.clock.advanceTo(300000)
            val task =
                fixture.coordinator
                    .terminalStatus()
                    .getJSONObject(0)
                    .getJSONArray("taskResults")
                    .getJSONObject(0)
            assertTrue(task.getBoolean("returnConfirmed"))
            assertEquals("callReturned", task.getString("returnEvidence"))
        } finally {
            fixture.close()
        }
    }

    @Test fun anOverdueRetryStillMakesOneRealAttemptUsingItsActualStartBudget() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.platform.returnError = null
            fixture.clock.advanceTo(20000)
            assertTrue(fixture.released)
            assertEquals(1, fixture.power.releases)
            val retry =
                fixture.events
                    .filter { it.name == "taskReturnStarted" }
                    .last()
                    .data
            assertEquals(10000L, retry.getLong("plannedAtElapsedMs"))
            assertEquals(20000L, retry.getLong("atElapsedMs"))
            assertTrue(fixture.platform.operations.contains("unhide:12:BOTTOM"))
        } finally {
            fixture.close()
        }
    }

    @Test fun bothMainAndVirtualSessionRequestsTryPendingTasksBeforeRefusing() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            val context =
                object : android.content.ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            val sessions = Sessions({ 0L }) {}
            val ui =
                UiBackend(context, sessions, "worker", java.util.concurrent.Executor { it.run() }, returnCoordinator = fixture.coordinator)
            for (kind in listOf("main", "virtual")) {
                val error =
                    assertThrows(Rejected::class.java) {
                        ui.targets.execute(
                            WorkTaskFixture.owner,
                            "session.open",
                            json("displayKind" to kind, "idleSeconds" to 600),
                            android.os.SystemClock.elapsedRealtime() + 5000,
                        )
                    }
                assertEquals("taskReturnPending", error.code)
            }
            assertEquals(3, fixture.events.count { it.name == "taskReturnStarted" })
            assertEquals(300000L, fixture.coordinator.timing(7)?.getLong("finalHandlingAtElapsedMs"))
        } finally {
            fixture.close()
        }
    }

    @Test fun terminalResultStillExistsWhenListenerCleanupFails() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.platform.beforeStopListening = { error("Listener unregister refused") }
            fixture.clock.advanceTo(300000)
            assertTrue(fixture.controller.isTaskTrackingStopped)
            assertEquals(1, fixture.coordinator.terminalStatus().length())
            assertTrue(fixture.released)
        } finally {
            fixture.close()
        }
    }

    @Test fun retriesKeepTheAuthorizationAnchorAndStopAfterAnIntermediateSuccess() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            assertEquals(10000L, fixture.coordinator.timing(7)?.getLong("nextRetryAtElapsedMs"))
            fixture.clock.advanceTo(10000)
            assertEquals(60000L, fixture.coordinator.timing(7)?.getLong("nextRetryAtElapsedMs"))
            fixture.platform.returnError = null
            fixture.platform.hiddenReadback = false
            fixture.clock.advanceTo(60000)
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.power.releases)
            assertTrue(fixture.released)
            fixture.clock.advanceTo(300000)
            assertEquals(0, fixture.coordinator.terminalStatus().length())
            val starts = fixture.events.filter { it.name == "taskReturnStarted" }.map { it.data.getLong("atElapsedMs") }
            assertEquals(listOf(0L, 10000L, 60000L), starts)
        } finally {
            fixture.close()
        }
    }

    @Test fun theLastRetryPrecedesTerminalAndAcknowledgementReleasesPowerThreeSecondsLater() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(10000)
            fixture.clock.advanceTo(60000)
            fixture.platform.returnError = null
            fixture.platform.hiddenReadback = true
            fixture.platform.beforeUnhide = { operation ->
                if (operation == TaskReturnOperation.TERMINAL) {
                    fixture.platform.readTasks = {
                        if (fixture.clock.now > 300000) {
                            fixture.platform.tasks = fixture.platform.tasks.map { it.copy(forcedHidden = false) }
                        }
                        fixture.platform.tasks
                    }
                }
            }
            fixture.clock.advanceTo(300000)
            assertEquals(0, fixture.power.releases)
            assertTrue(fixture.released)
            val terminal = fixture.coordinator.terminalStatus().getJSONObject(0)
            assertEquals(
                300025L,
                fixture.events
                    .single { it.name == "taskReturnTerminalCreated" }
                    .data
                    .getLong("createdAtElapsedMs"),
            )
            val task = terminal.getJSONArray("taskResults").getJSONObject(0)
            assertTrue(task.getBoolean("returnConfirmed"))
            assertEquals(
                false,
                fixture.platform.tasks
                    .single()
                    .forcedHidden,
            )
            assertEquals(0, task.getInt("lastDisplayId"))
            val events = fixture.events.map { it.name }
            assertTrue(events.lastIndexOf("taskReturnEnded") < events.indexOf("taskReturnTerminalCreated"))
            fixture.coordinator.acknowledgeTerminal(terminal.getLong("id"))
            val acknowledgedAt = fixture.clock.now
            fixture.clock.advanceTo(acknowledgedAt + 2999)
            assertEquals(0, fixture.power.releases)
            fixture.clock.advanceTo(acknowledgedAt + 3000)
            assertEquals(1, fixture.power.releases)
        } finally {
            fixture.close()
        }
    }

    @Test fun terminalVisibilityRecoveryIsSharedByAdmissionAndAppAndFailureDoesNotBlockAdmission() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(300000)
            val terminal = fixture.coordinator.terminalStatus().getJSONObject(0)
            assertFalse(terminal.getJSONArray("taskResults").getJSONObject(0).getBoolean("returnConfirmed"))
            assertNull(fixture.coordinator.visibilityWarning())
            val recoveryDeadline = fixture.clock.now + 2000
            fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(recoveryDeadline)
            assertNotNull(fixture.coordinator.visibilityWarning())
            val recoveryEvents = fixture.events.count { it.name == "taskVisibilityRecoveryFinished" }
            val before = fixture.platform.operations.toList()
            fixture.coordinator.recoverVisibility(recoveryDeadline)
            assertEquals(before, fixture.platform.operations)
            assertEquals(recoveryEvents, fixture.events.count { it.name == "taskVisibilityRecoveryFinished" })
            fixture.clock.advanceTo(315000)
            assertEquals(1, fixture.power.releases)
        } finally {
            fixture.close()
        }
    }

    @Test fun anImmediateAttemptUsesTheDedicatedRefusalAndDoesNotMoveTheTerminalTime() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.now = 2000
            val error =
                assertThrows(Rejected::class.java) { fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(12000) }
            assertEquals("taskReturnPending", error.code)
            assertTrue(error.message.contains("5 minutes"))
            assertEquals(300000L, fixture.coordinator.timing(7)?.getLong("finalHandlingAtElapsedMs"))
            fixture.platform.returnError = null
            fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(12000)
            assertNull(fixture.coordinator.timing(7))
            assertEquals(1, fixture.power.releases)
        } finally {
            fixture.close()
        }
    }

    @Test fun aLateAcknowledgementNeverExtendsTheOriginalPowerLimit() {
        val fixture = RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(300000)
            fixture.clock.now = 314000
            fixture.coordinator.acknowledgeTerminal(
                fixture.coordinator
                    .terminalStatus()
                    .getJSONObject(0)
                    .getLong("id"),
            )
            fixture.clock.advanceTo(315000)
            assertEquals(1, fixture.power.releases)
            fixture.clock.advanceTo(317000)
            assertEquals(1, fixture.power.releases)
        } finally {
            fixture.close()
        }
    }

    @Test fun exitDuringTerminalObservationLeavesTheControllerAndPowerForExitCleanup() {
        val fixture = RetainedReturn()
        var exitDeadline: Long? = null
        try {
            fixture.start()
            fixture.platform.afterRead = {
                val terminalStarted = fixture.events.any { it.name == "taskReturnTerminalStarted" }
                val displayReleased = fixture.platform.tasks.all { it.displayId == 0 }
                if (terminalStarted && displayReleased && exitDeadline == null) {
                    assertTrue(fixture.controller.hasIncompleteTasks)
                    assertTrue(fixture.platform.listenerRegistered)
                    assertEquals(0, fixture.power.releases)
                    val deadline = fixture.clock.now + 3000
                    exitDeadline = deadline
                    fixture.beginExit(deadline)
                }
            }
            fixture.clock.advanceTo(300000)
            assertNotNull(exitDeadline)
            assertEquals(0, fixture.coordinator.terminalStatus().length())
            assertFalse(fixture.events.any { it.name == "taskReturnTerminalCreated" })
            assertFalse(fixture.controller.isTaskTrackingStopped)
            assertTrue(fixture.platform.listenerRegistered)
            assertEquals(0, fixture.power.releases)
            fixture.platform.returnError = null
            fixture.controller.returnAllExitPhases(checkNotNull(exitDeadline)) {}
            fixture.coordinator.releaseReturnPowerAndStop(fixture.coordinator.stopReturnsAndListExitCycles())
            assertEquals(1, fixture.power.releases)
        } finally {
            fixture.close()
        }
    }

    internal class RetainedReturn(
        initialTasks: List<LiveTaskFact> = listOf(WorkTaskFixture.task(12, 0)),
        applicationNameFailure: android.content.pm.PackageManager.NameNotFoundException? = null,
    ) {
        val clock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        val power = TaskReturnPowerFixture()
        val events = CopyOnWriteArrayList<TaskReturnEventRecord>()
        var onEvent: (String, org.json.JSONObject) -> Unit = { _, _ -> }
        val coordinator =
            TaskReturnCoordinator({ power }, { name, data ->
                events.add(TaskReturnEventRecord(name, data))
                onEvent(name, data)
            }, { clock.now }, clock)
        val controller: WorkTaskController
        var released = false
            private set

        init {
            platform.appName = "Fixture Notes"
            platform.appNameError = applicationNameFailure
            platform.tasks = initialTasks
            controller =
                WorkTaskController(
                    displayId = 7,
                    platform = platform,
                    initial = platform.read(),
                    withCurrentLease = { _, action -> action() },
                    originatingLeaseId = 1L,
                    now = { clock.now },
                    pause = { clock.now += CONFIRMATION_SAMPLE_MS },
                    event = { name, data -> events.add(TaskReturnEventRecord(name, data)) },
                    enqueueConfirmedReturnsIntoOlderControllers = coordinator::enqueueConfirmedReturnsIntoOlderControllers,
                )
            for (task in initialTasks) {
                val handler = checkNotNull(task.topActivityInfo)
                controller.prepareOpen(WorkTaskFixture.run("open", json("package" to handler.packageName)), handler)
            }
            platform.returnError = SecurityException("Fixture refused task return")
        }

        fun start() {
            coordinator
                .authorizationEnded(
                    controller,
                    releaseDisplay = { platform.tasks = platform.tasks.map { it.copy(displayId = 0) } },
                    releaseResources = {
                        released = true
                        if (!controller.isTaskTrackingStopped) controller.close()
                    },
                    recordResult = {},
                ).get()
        }

        fun beginExit(deadline: Long) {
            coordinator.stopReturnsAndListExitCycles().forEach { it.controller.requestExit(deadline) }
        }

        fun close() {
            clock.shutdownNow()
            controller.close()
        }

        private companion object {
            const val CONFIRMATION_SAMPLE_MS = 25L
        }
    }
}
