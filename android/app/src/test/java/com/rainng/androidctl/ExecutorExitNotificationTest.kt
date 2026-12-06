package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class ExecutorExitNotificationTest {
    @Test fun requestedAndUnexpectedExitsUseDifferentTitlesAndTheSameUserList() {
        val notes = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val status = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, notes)))
        val requested = content(status, ExecutorExitOrigin.REQUESTED)
        val unexpected = content(status, ExecutorExitOrigin.UNEXPECTED)
        assertEquals("AndroidCtl executor stopped", requested?.title)
        assertEquals("AndroidCtl executor stopped unexpectedly", unexpected?.title)
        assertEquals(
            "These apps may now be in front: Notes. AndroidCtl was using them and tried to put them back before it stopped.",
            requested?.text,
        )
        assertEquals(requested?.text, unexpected?.text)
        assertEquals(
            "这些应用可能出现在前台：Notes。AndroidCtl 停止前正在使用它们，并已尝试放回。",
            content(status, ExecutorExitOrigin.REQUESTED, resources = "values-zh-rCN")?.text,
        )
    }

    @Test fun pendingUserAppsAreIncludedEvenWhenTheyAreAlreadyOnMainAndAgentPagesAreNotNamed() {
        val pending =
            workDisplay(
                WORK_DISPLAY,
                task(owner = TaskOwner.USER, displayId = MAIN_DISPLAY, appName = "Mail"),
                task(owner = TaskOwner.AGENT, displayId = WORK_DISPLAY, appName = "Browser"),
            ).put("authorizationEnded", true)
        val status = workerStatus(listOf(pending))
        val message = content(status, ExecutorExitOrigin.REQUESTED)?.text.orEmpty()
        assertTrue(message.contains("Mail"))
        assertFalse(message.contains("Browser"))
    }

    @Test fun unknownStateUsesTheApprovedSentenceAndKnownEmptyStateDoesNotNotify() {
        assertEquals(
            "AndroidCtl tried to put the apps it was using back; any it couldn’t may be in front.",
            content(null, ExecutorExitOrigin.REQUESTED)?.text,
        )
        assertEquals(
            "AndroidCtl 已尝试把它正在使用的应用放回；没能放回的可能出现在前台。",
            content(null, ExecutorExitOrigin.UNEXPECTED, resources = "values-zh-rCN")?.text,
        )
        assertNull(content(workerStatus(emptyList()), ExecutorExitOrigin.REQUESTED))
    }

    @Test fun agentOnlyExitsUseTheApprovedSingleSentenceForBothTitles() {
        val browserPage = task(owner = TaskOwner.AGENT, displayId = WORK_DISPLAY, appName = "Browser")
        val status = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, browserPage)))
        for (origin in listOf(ExecutorExitOrigin.REQUESTED, ExecutorExitOrigin.UNEXPECTED)) {
            assertEquals("Pages AndroidCtl opened may still be open and in front.", content(status, origin)?.text)
            assertEquals(
                "AndroidCtl 打开的页面可能还开着，并出现在前台。",
                content(status, origin, resources = "values-zh-rCN")?.text,
            )
        }
    }

    @Test fun anUpdateReplacementUsesItsOwnTitleAndNeverNamesTheOldWorkersApps() {
        val notes = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val status = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, notes)))
        for (observation in listOf(status, null)) {
            val english = content(observation, ExecutorExitOrigin.UPDATE_REPLACEMENT)
            assertEquals("AndroidCtl executor replaced after an update", english?.title)
            assertEquals("AndroidCtl tried to put the apps it was using back; any it couldn’t may be in front.", english?.text)
            val chinese = content(observation, ExecutorExitOrigin.UPDATE_REPLACEMENT, resources = "values-zh-rCN")
            assertEquals("AndroidCtl 更新后替换了执行器", chinese?.title)
            assertEquals("AndroidCtl 已尝试把它正在使用的应用放回；没能放回的可能出现在前台。", chinese?.text)
        }
    }

    @Test fun allExitOriginsUseTheSameTaskAndTerminalEligibility() {
        val notes = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val published = listOf(terminal(notes))
        val alreadyReported = workerStatus(listOf(workDisplay(WORK_DISPLAY, notes).put("authorizationEnded", true)))
        val terminalOnly = workerStatus(emptyList(), terminals = published)
        val newBorrow = task(owner = TaskOwner.USER, displayId = NEW_WORK_DISPLAY, appName = "Notes")
        val activeBorrow = workerStatus(listOf(workDisplay(NEW_WORK_DISPLAY, newBorrow)))
        val page = task(owner = TaskOwner.AGENT, displayId = WORK_DISPLAY, appName = "Browser")
        val agentOnly = workerStatus(listOf(workDisplay(WORK_DISPLAY, page)))
        val unavailable = workerStatus(listOf(workDisplay(WORK_DISPLAY).put("taskInspectionError", "Task enumeration unavailable")))

        for (origin in ExecutorExitOrigin.entries) {
            assertNull(content(workerStatus(emptyList()), origin))
            assertNull(content(alreadyReported, origin, published))
            assertNull(content(terminalOnly, origin))
            assertNotNull(content(activeBorrow, origin, published))
            assertNotNull(content(agentOnly, origin))
            assertNotNull(content(unavailable, origin))
            assertNotNull(content(null, origin))
        }
    }

    @Test fun aPublishedTerminalSuppressesOnlyItsRecordsAndAnActiveNewBorrowIsIncluded() {
        val originalTask = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val terminal = terminal(originalTask)
        val pending = workDisplay(WORK_DISPLAY, originalTask).put("authorizationEnded", true)
        val status = workerStatus(listOf(pending))
        assertNull(content(status, ExecutorExitOrigin.REQUESTED, published = listOf(terminal)))

        val previousActiveStatus = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, originalTask)))
        assertNull(content(previousActiveStatus, ExecutorExitOrigin.REQUESTED, published = listOf(terminal)))

        val newBorrowTask = task(owner = TaskOwner.USER, displayId = NEW_WORK_DISPLAY, appName = "Notes")
        val newBorrow = workDisplay(NEW_WORK_DISPLAY, newBorrowTask)
        val newStatus = workerStatus(listOf(newBorrow))
        assertTrue(content(newStatus, ExecutorExitOrigin.REQUESTED, published = listOf(terminal))?.text.orEmpty().contains("Notes"))

        val differentTask = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Mail").put("taskId", SECOND_USER_TASK)
        val mixedPending = workDisplay(WORK_DISPLAY, originalTask, differentTask).put("authorizationEnded", true)
        val mixed = workerStatus(displays = listOf(mixedPending))
        val remaining = content(mixed, ExecutorExitOrigin.REQUESTED, published = listOf(terminal))?.text.orEmpty()
        assertTrue(remaining.contains("Mail"))
        assertFalse(remaining.contains("Notes"))
    }

    @Test fun terminalResidualsByThemselvesDoNotProduceAnExitReminder() {
        val task = task(owner = TaskOwner.USER, displayId = MAIN_DISPLAY, appName = "Notes")
        val status = workerStatus(emptyList(), terminals = listOf(terminal(task)))
        assertNull(content(status, ExecutorExitOrigin.REQUESTED))
    }

    @Test fun stopConfirmationCoversActiveTasksPendingAndUnknownButSkipsKnownEmptyState() {
        assertTrue(requiresExecutorStopConfirmation(null))
        assertFalse(requiresExecutorStopConfirmation(workerStatus(emptyList())))
        val activeTask = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val activeStatus = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, activeTask)))
        assertTrue(requiresExecutorStopConfirmation(activeStatus))
        val returnedTask = task(owner = TaskOwner.USER, displayId = MAIN_DISPLAY, appName = "Notes")
        val pending = workDisplay(WORK_DISPLAY, returnedTask).put("authorizationEnded", true)
        assertTrue(requiresExecutorStopConfirmation(workerStatus(listOf(pending))))
        val returned = workDisplay(WORK_DISPLAY, returnedTask)
        assertFalse(requiresExecutorStopConfirmation(workerStatus(listOf(returned))))
    }

    @Test fun typedWorkDisplayTasksExcludeRemovedAndReturnedTasksForBothConsumers() {
        val removed =
            task(owner = TaskOwner.AGENT, displayId = WORK_DISPLAY, appName = "Removed")
                .put("destination", TaskDestination.REMOVED.wire)
        val returned = task(owner = TaskOwner.USER, displayId = MAIN_DISPLAY, appName = "Returned")
        val empty = workerStatus(listOf(workDisplay(WORK_DISPLAY, removed, returned)))
        assertTrue(
            empty.workDisplays
                .single()
                .tasksOnDisplay
                .isEmpty(),
        )
        assertFalse(requiresExecutorStopConfirmation(empty))
        assertNull(content(empty, ExecutorExitOrigin.REQUESTED))

        val unavailableDisplay = workDisplay(WORK_DISPLAY).put("taskInspectionError", "Task enumeration unavailable")
        val unavailable = workerStatus(listOf(unavailableDisplay))
        assertTrue(requiresExecutorStopConfirmation(unavailable))
        assertEquals(content(null, ExecutorExitOrigin.REQUESTED)?.text, content(unavailable, ExecutorExitOrigin.REQUESTED)?.text)

        // Confirmation still covers an ended display, but its already completed tasks do not create an exit reminder.
        unavailableDisplay.put("authorizationEnded", true).put("state", "returned")
        val ended = workerStatus(listOf(unavailableDisplay))
        assertTrue(requiresExecutorStopConfirmation(ended))
        assertNull(content(ended, ExecutorExitOrigin.REQUESTED))
    }

    @Test fun bothObservationSourcesUseOneTerminalPublisherAndDeathUsesTheLastSuccessfulStatus() {
        val published = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor(Runnable::run),
                forceRequests = Executor(Runnable::run),
                notifyExit = published::add,
            )
        val worker = WorkerConnectionTest.Worker(WORKER_ID)
        val notes = task(owner = TaskOwner.USER, displayId = NEW_WORK_DISPLAY, appName = "Notes")
        val status = workerStatus(displays = listOf(workDisplay(NEW_WORK_DISPLAY, notes)))
        val observation = AttachedWorker(WORKER_ID, status)
        management.acceptBoundWorker(worker.executor, observation) { dispatchWorkerExit(worker.executor, it) }
        management.acceptBoundWorker(worker.executor, observation) { dispatchWorkerExit(worker.executor, it) }
        assertEquals(status.taskReturns, management.attachedWorker?.status?.taskReturns)
        val terminal = terminal(task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Mail"))
        var terminalSends = 0
        management.publishTerminal(WORKER_ID, terminal) { terminalSends++ }
        management.publishTerminal(WORKER_ID, terminal) { terminalSends++ }
        assertEquals(1, terminalSends)
        management.clearCurrentStatusForBinder(worker.binder)
        assertNull(management.attachedWorker?.status)
        assertFalse(management.executorNotRunning)
        worker.die()
        assertEquals(1, published.size)
        assertTrue(published.single().text.contains("Notes"))
    }

    @Test fun deathEndsTerminalPublicationForThatWorkerAndKeepsTheNewWorkersPublication() {
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
            )
        val original = WorkerConnectionTest.Worker(WORKER_ID)
        management.acceptBoundWorker(
            original.executor,
            readWorkerObservation(original.executor),
        ) { dispatchWorkerExit(original.executor, it) }
        val terminal = terminal(task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes"))
        var deliveries = 0
        assertTrue(management.publishTerminal(WORKER_ID, terminal) { deliveries++ })
        original.die()
        assertFalse(management.publishTerminal(WORKER_ID, terminal) { deliveries++ })
        val replacement = WorkerConnectionTest.Worker(REPLACEMENT_WORKER_ID)
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        assertTrue(management.publishTerminal(REPLACEMENT_WORKER_ID, terminal) { deliveries++ })
        assertFalse(management.publishTerminal(WORKER_ID, terminal) { deliveries++ })
        assertTrue(management.publishTerminal(REPLACEMENT_WORKER_ID, terminal) { deliveries++ })
        assertEquals(2, deliveries)
    }

    @Test fun aStoppingStatusDoesNotEraseTheLastSuccessfulBusinessTaskList() {
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                notifyExit = notifications::add,
            )
        val worker = WorkerConnectionTest.Worker(WORKER_ID)
        val notes = task(owner = TaskOwner.USER, displayId = WORK_DISPLAY, appName = "Notes")
        val live = workerStatus(displays = listOf(workDisplay(WORK_DISPLAY, notes)))
        management.acceptBoundWorker(worker.executor, AttachedWorker(WORKER_ID, live)) { dispatchWorkerExit(worker.executor, it) }
        val stopping = workerStatus(displays = emptyList(), workerState = "stopping")
        management.updateStatus(WORKER_ID, stopping)
        assertTrue(checkNotNull(management.attachedWorker?.status).isStopping)
        worker.die()
        assertTrue(notifications.single().text.contains("Notes"))
    }

    private fun content(
        status: WorkerStatus?,
        origin: ExecutorExitOrigin,
        published: List<TaskReturnTerminalStatus> = emptyList(),
        resources: String = "values",
    ): ControllerNotificationContent? =
        executorExitNotificationContent(
            status = status,
            action = origin,
            publishedTerminals = published,
            getString = managementTestStrings(resources),
        )

    private fun task(
        owner: TaskOwner,
        displayId: Int,
        appName: String,
    ): JSONObject =
        json(
            "userId" to PRIMARY_USER,
            "taskId" to USER_TASK,
            "lastDisplayId" to displayId,
            "package" to "org.example.notes",
            "appName" to appName,
            "handledAs" to owner.wire,
            "destination" to if (displayId == MAIN_DISPLAY) TaskDestination.ON_MAIN.wire else TaskDestination.ON_WORK_DISPLAY.wire,
            "returnConfirmed" to false,
        )

    private fun workDisplay(
        displayId: Int,
        vararg tasks: JSONObject,
    ): JSONObject =
        json(
            "displayId" to displayId,
            "state" to "partial",
            "taskResults" to JSONArray(tasks.toList()),
            "taskInspectionError" to null,
            "initialAttemptCompleted" to true,
            "nextRetryAtElapsedMs" to null,
            "finalHandlingAtElapsedMs" to TERMINAL_AT_MS,
        )

    private fun terminal(task: JSONObject): TaskReturnTerminalStatus =
        TaskReturnTerminalStatus(
            id = 1,
            displayId = WORK_DISPLAY,
            acknowledgedAtElapsedMs = null,
            tasks =
                listOf(
                    TerminalTaskReturn(
                        result = ManagedTaskReturn.fromJson(task),
                        displayIdBeforeFinalHandling = WORK_DISPLAY,
                        handledAsBeforeFinalHandling = TaskOwner.USER,
                    ),
                ),
        )

    private fun workerStatus(
        displays: List<JSONObject>,
        terminals: List<TaskReturnTerminalStatus> = emptyList(),
        workerState: String = "ready",
    ): WorkerStatus {
        val raw =
            json(
                "worker" to workerState,
                "sampledAtElapsedMs" to 0,
                "sampledAtEpochMs" to 0,
                "workDisplays" to JSONArray(displays),
                "mainProtection" to json("returned" to JSONArray()),
                "finalHandlings" to JSONArray(),
                "taskVisibilityWarning" to null,
            )
        val returns = TaskReturnManagementStatus.fromJson(raw).copy(terminals = terminals)
        return WorkerStatus(
            raw = raw.toString(),
            version = BuildConfig.VERSION_NAME,
            uid = android.os.Process.SHELL_UID,
            workerId = WORKER_ID,
            session =
                SessionStatus(
                    name = null,
                    pairingName = null,
                    idleSeconds = 0,
                    ui = 0,
                    shell = 0,
                    file = 0,
                    leaseId = null,
                ),
            helpers = HelperStatus(emptyList()),
            diagnostics = WorkerDiagnostics(uiCleanup = null, notificationCleanup = null, maintenance = emptyMap()),
            taskReturns = returns,
            buildIdentity = "source-commit",
            workDisplays = displays.map(WorkDisplayManagementStatus::fromJson),
        )
    }

    private companion object {
        const val WORKER_ID = "worker"
        const val REPLACEMENT_WORKER_ID = "replacement-worker"
        const val MAIN_DISPLAY = 0
        const val WORK_DISPLAY = 5
        const val NEW_WORK_DISPLAY = 6
        const val USER_TASK = 31
        const val SECOND_USER_TASK = 32
        const val PRIMARY_USER = 0
        const val TERMINAL_AT_MS = 300_000L
    }
}
