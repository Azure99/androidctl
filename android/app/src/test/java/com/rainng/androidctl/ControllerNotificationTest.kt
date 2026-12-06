package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executor
import javax.xml.parsers.DocumentBuilderFactory

class ControllerNotificationTest {
    @Test fun stoppedAndUnavailableWorkersUseDifferentLocalizedDescriptions() {
        for (resources in listOf("values", "values-zh-rCN")) {
            val strings = localizedStrings(resources)
            val unavailable =
                controllerNotificationContent(
                    executor = null,
                    stoppedSession = null,
                    taskReturnMessages = emptyList(),
                    getString = strings,
                )
            val stopped =
                controllerNotificationContent(
                    executor = null,
                    stoppedSession = null,
                    taskReturnMessages = emptyList(),
                    getString = strings,
                    executorNotRunning = true,
                )
            assertEquals(strings(R.string.controller_unavailable), unavailable.text)
            assertEquals(strings(R.string.executor_not_running), stopped.text)
            val unreadable =
                controllerNotificationContent(
                    executor = AttachedWorker(WORKER_ID, null),
                    stoppedSession = null,
                    taskReturnMessages = emptyList(),
                    getString = strings,
                )
            assertEquals(unavailable.text, unreadable.text)
        }
    }

    @Test fun constructingTaskReturnNotificationsDoesNotRequireAnAttachedServiceContext() {
        TaskReturnNotifications(ContextWrapper(null))
    }

    @Test fun aSuccessfulInitialStopPublishesCurrentWorkAndThenIdleWithoutRetryPromises() {
        val fixture = InitialReturnFixture()
        val publisher = ControllerNotification()
        val published = mutableListOf<String>()
        try {
            fixture.stop()
            val processing =
                initialReturnContent(fixture.workerStatus(), fixture.stopAction) {
                    error("The initial attempt must not format a future return time")
                }
            publisher.publish(processing) { published.add(processing.text) }
            assertEquals(
                "Session stopped.\nAndroidCtl is still closing pages it opened in these apps: Notes.",
                processing.text,
            )
            fixture.finishInitialAttempt()
            val finished =
                initialReturnContent(fixture.workerStatus(), fixture.stopAction) {
                    error("A successful return must not format a retry time")
                }
            publisher.publish(finished) { published.add(finished.text) }
            assertEquals(listOf(processing.text, "No current control lease"), published)
            assertTrue(fixture.platform.removed.contains(INITIAL_PAGE_TASK))
            assertFalse(fixture.platform.listenerRegistered)
        } finally {
            fixture.close()
        }
    }

    @Test fun aRealUnconfirmedInitialReturnPublishesTheExistingRetryMessageOnlyAfterCompletion() {
        val fixture = InitialReturnFixture()
        fixture.platform.onRemove = {}
        try {
            fixture.stop()
            val processing =
                initialReturnContent(fixture.workerStatus(), fixture.stopAction) {
                    error("The initial attempt has not completed")
                }
            assertFalse(processing.text.contains("Next try"))
            fixture.finishInitialAttempt()
            val pending = fixture.workerStatus()
            assertTrue(
                pending.taskReturns.pending
                    .single()
                    .initialAttemptCompleted,
            )
            val content = initialReturnContent(pending, fixture.stopAction) { "12:05" }
            assertTrue(content.text.contains("Next try at about 12:05"))
            assertTrue(content.text.contains("up to about 5 minutes"))
            assertFalse(fixture.platform.removed.contains(INITIAL_PAGE_TASK))
        } finally {
            fixture.close()
        }
    }

    @Test fun onlyChangedVisibleContentIsPublished() {
        val publisher = ControllerNotification()
        val delivered = mutableListOf<ControllerNotificationContent>()
        val idle = ControllerNotificationContent("AndroidCtl", "No current control lease\nUI: 0 / Shell: 0 / File: 0")
        val active = idle.copy(text = "Control lease: host / task\nTarget: main / display 0\nUI: 0 / Shell: 1 / File: 0")
        for (content in listOf(idle, idle.copy(), active, active.copy(), active.copy(title = "AndroidCtl localized"), idle)) {
            publisher.publish(content) { delivered.add(content) }
        }
        assertEquals(listOf(idle, active, active.copy(title = "AndroidCtl localized"), idle), delivered)
    }

    @Test fun failedPlatformPublicationLeavesTheSameContentAvailableForTheNextAttempt() {
        val publisher = ControllerNotification()
        val previous = ControllerNotificationContent("AndroidCtl", "Unavailable")
        val replacement = previous.copy(text = "Control lease: host / task")
        val delivered = mutableListOf<ControllerNotificationContent>()
        publisher.publish(previous) { delivered.add(previous) }
        assertThrows(IllegalStateException::class.java) {
            publisher.publish(replacement) { error("Notification update failed") }
        }
        publisher.publish(replacement) { delivered.add(replacement) }
        publisher.publish(replacement) { error("The same visible content was already published") }
        assertEquals(listOf(previous, replacement), delivered)
    }

    @Test fun aNewSessionReplacesTheStopActionEvenWhenItsTextIsUnchanged() {
        val publisher = ControllerNotification()
        val first = ControllerNotificationContent("AndroidCtl", "Control lease: host / task", SessionStopAction("worker", 1))
        val second = first.copy(sessionStop = SessionStopAction("worker", 2))
        val pendingOnly = second.copy(sessionStop = null)
        val delivered = mutableListOf<ControllerNotificationContent>()
        for (content in listOf(first, second, pendingOnly)) {
            publisher.publish(content) { delivered.add(content) }
        }
        assertEquals(listOf(first, second, pendingOnly), delivered)
    }

    @Test fun terminalPublicationUsesWorkerAndResultIdentityAndRetriesFailedPublication() {
        val publisher = ControllerNotification()
        var deliveries = 0
        val terminal = terminalWith()
        assertThrows(IllegalStateException::class.java) {
            publisher.publishTerminal("first-worker", terminal) { error("Notifications unavailable") }
        }
        publisher.publishTerminal("first-worker", terminal) { deliveries++ }
        publisher.publishTerminal("first-worker", terminal) { error("The same terminal result was published twice") }
        publisher.publishTerminal("second-worker", terminal) { deliveries++ }
        publisher.publishTerminal("first-worker", terminal.copy(id = 2)) { deliveries++ }
        assertEquals(3, deliveries)
    }

    @Test fun aTerminalWithOnlyConfirmedRemovedTasksDoesNotPublishANotification() {
        val terminal =
            terminalWith(
                task(appName = "AndroidCtl", destination = TaskDestination.REMOVED, confirmed = true),
                task(appName = "Notes", destination = TaskDestination.REMOVED, confirmed = true),
            )
        val publisher = ControllerNotification()
        var deliveries = 0
        publisher.publishTerminal(WORKER_ID, terminal) { deliveries++ }
        publisher.publishTerminal(WORKER_ID, terminal) { deliveries++ }
        assertEquals(0, deliveries)
        assertEquals(2, terminal.tasks.size)
        val unconfirmed = terminal.tasks.first().let { it.copy(result = it.result.copy(confirmed = false)) }
        publisher.publishTerminal(WORKER_ID, terminal.copy(id = 2, tasks = listOf(unconfirmed))) { deliveries++ }
        assertEquals(1, deliveries)
    }

    @Test fun anEmptyTerminalReportsTheUnknownTerminalOutcome() {
        val terminal = terminalWith()
        assertEquals(
            "Some apps may now be in front on the main screen. Cannot confirm which ones.",
            terminalMessage(terminal, "values"),
        )
        assertEquals("可能有应用现在在主屏前台，无法确认是哪些。", terminalMessage(terminal, "values-zh-rCN"))
    }

    @Test fun aTerminalTitleReportsMovementOnlyWhenTheBodyReportsAMovedUserApp() {
        val moved = terminalWith(task(appName = "Notes", destination = TaskDestination.MAIN_TOP, confirmed = true))
        assertEquals("Apps moved to the front", terminalContent(moved, "values").title)
        assertEquals("应用已放到前台", terminalContent(moved, "values-zh-rCN").title)

        val visibleAgain =
            terminalWith(
                task(
                    appName = "Notes",
                    destination = TaskDestination.ON_MAIN,
                    confirmed = true,
                    previousDisplayId = MAIN_DISPLAY,
                ),
            )
        val unconfirmed = terminalWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
        val unclosedAgent =
            terminalWith(
                task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false, handledAs = TaskOwner.AGENT),
            )
        for (terminal in listOf(visibleAgain, unconfirmed, unclosedAgent, terminalWith())) {
            assertEquals("Check apps from the last AndroidCtl session", terminalContent(terminal, "values").title)
            assertEquals("请查看上次 AndroidCtl 会话的应用", terminalContent(terminal, "values-zh-rCN").title)
        }
    }

    @Test fun aMixedTerminalKeepsVisibleAndUnconfirmedAppsAndOmitsConfirmedRemovedTasks() {
        val terminal =
            terminalWith(
                task(appName = "AndroidCtl", destination = TaskDestination.REMOVED, confirmed = true),
                task(appName = "Notes", destination = TaskDestination.ON_MAIN, confirmed = true),
                task(
                    appName = "Mail",
                    destination = TaskDestination.MAIN_BOTTOM,
                    confirmed = true,
                    previousDisplayId = MAIN_DISPLAY,
                ),
                task(appName = "Calendar", destination = TaskDestination.UNKNOWN, confirmed = false),
            )
        assertEquals(
            "AndroidCtl could not put these apps back behind your current app, so they are now in front: Notes.\n" +
                "Visible again on the main screen: Mail.\n" +
                "Could not confirm that these apps are visible again: Calendar.",
            terminalMessage(terminal, "values"),
        )
        assertEquals(
            "AndroidCtl 没能把这些应用放回你当前应用的后面，所以它们现在显示在前台：Notes。\n" +
                "在主屏上已重新可见：Mail。\n无法确认这些应用已重新可见：Calendar。",
            terminalMessage(terminal, "values-zh-rCN"),
        )
    }

    @Test fun anUnconfirmedAgentRemovalReportsThePossiblyUnclosedPages() {
        val terminal =
            terminalWith(
                task(
                    appName = "Notes",
                    destination = TaskDestination.REMOVED,
                    confirmed = false,
                    handledAs = TaskOwner.AGENT,
                ),
            )
        assertEquals(
            "AndroidCtl could not confirm that pages it opened in these apps were closed. They may still be on the main screen: Notes.",
            terminalMessage(terminal, "values"),
        )
        assertEquals("AndroidCtl 无法确认它在这些应用中打开的页面已关闭，它们可能仍在主屏上：Notes。", terminalMessage(terminal, "values-zh-rCN"))
    }

    @Test fun anUnconfirmedTerminalWithoutAnAppNameUsesThePackageName() {
        val terminal =
            terminalWith(
                task(
                    appName = null,
                    packageName = "org.example.notes",
                    destination = TaskDestination.UNKNOWN,
                    confirmed = false,
                ),
            )
        assertEquals(
            "Could not confirm that these apps are visible again: org.example.notes.",
            terminalMessage(terminal, "values"),
        )
        assertEquals("无法确认这些应用已重新可见：org.example.notes。", terminalMessage(terminal, "values-zh-rCN"))
    }

    @Test fun residualWarningsUseLocalizedSentencesAndTheSharedApplicationList() {
        val tasks =
            listOf(
                task(appName = "Notes", packageName = "org.example.notes", destination = TaskDestination.UNKNOWN, confirmed = false).result,
                task(appName = "Notes", packageName = "org.example.notes", destination = TaskDestination.UNKNOWN, confirmed = false).result,
                task(appName = null, packageName = "org.example.mail", destination = TaskDestination.UNKNOWN, confirmed = false).result,
            )
        val sharedNames =
            taskApplicationNames(
                applications = tasks.map { TaskApplicationName(appName = it.appName, packageName = it.packageName) },
                unknownName = "unknown application",
            )
        assertEquals("Notes, org.example.mail", sharedNames)
        assertEquals(
            "AndroidCtl could not confirm that these apps from an earlier session are visible again: $sharedNames.",
            taskVisibilityWarningMessage(tasks, localizedStrings("values")),
        )
        assertEquals(
            "AndroidCtl 无法确认上次会话的这些应用已重新可见：$sharedNames。",
            taskVisibilityWarningMessage(tasks, localizedStrings("values-zh-rCN")),
        )
    }

    @Test fun residualWarningsKeepTheExistingLocalizedUnknownApplicationName() {
        val tasks = listOf(task(appName = null, destination = TaskDestination.UNKNOWN, confirmed = false).result)
        assertEquals(
            "AndroidCtl 无法确认上次会话的这些应用已重新可见：无法确认应用名。",
            taskVisibilityWarningMessage(tasks, localizedStrings("values-zh-rCN")),
        )
    }

    @Test fun pendingUserReturnsAndAgentClosuresUseSeparateLists() {
        val pending =
            pendingWith(
                task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false),
                task(appName = "Mail", destination = TaskDestination.UNKNOWN, confirmed = false, handledAs = TaskOwner.AGENT),
            )
        val message = pendingMessage(pending, "values")
        assertEquals(
            "Returning apps to the main screen: Notes. AndroidCtl is still closing pages it opened in these apps: Mail. " +
                "Next try at about 12:01. Apps still not returned by about 12:05 may appear in front. " +
                "AndroidCtl can keep the processor awake for up to about 5 minutes.",
            message,
        )
        assertFalse(message.contains("Returning apps to the main screen: Notes, Mail"))
        assertEquals(
            "正在把应用还回主屏：Notes。 AndroidCtl 仍在关闭它在这些应用中打开的页面：Mail。 " +
                "预计 12:01 再试。到 12:05 左右仍未还回的应用可能出现在前台。 AndroidCtl 最多可让处理器保持唤醒约 5 分钟。",
            pendingMessage(pending, "values-zh-rCN"),
        )
    }

    @Test fun pendingAgentClosuresDoNotClaimToReturnThePagesToTheUser() {
        val pending =
            pendingWith(
                task(appName = "Mail", destination = TaskDestination.UNKNOWN, confirmed = false, handledAs = TaskOwner.AGENT),
            )
        val message = pendingMessage(pending, "values")
        assertTrue(message.startsWith("AndroidCtl is still closing pages it opened in these apps: Mail."))
        assertFalse(message.contains("Returning apps"))
    }

    @Test fun anUnknownPendingListShowsOnlyTheUnknownMessage() {
        val pending = pendingWith()
        val withReadFailure =
            pendingWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
                .copy(inspectionError = "Task enumeration failed")
        for (unknown in listOf(pending, withReadFailure)) {
            assertEquals(
                "Some apps may still be waiting to return to the main screen. Cannot confirm which ones.",
                pendingMessage(unknown, "values"),
            )
            assertEquals("可能还有应用在等待还回主屏，无法确认是哪些。", pendingMessage(unknown, "values-zh-rCN"))
        }
    }

    @Test fun theLastAttemptShowsItsTimeOnce() {
        val pending =
            pendingWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
                .let { it.copy(nextRetryAtElapsedMs = it.finalHandlingAtElapsedMs) }
        assertEquals(
            "Returning apps to the main screen: Notes. Last try at about 12:05. Apps still not returned then may appear in front. " +
                "AndroidCtl can keep the processor awake for up to about 5 minutes.",
            pendingMessage(pending, "values"),
        )
        assertEquals(
            "正在把应用还回主屏：Notes。 预计 12:05 最后尝试一次。届时仍未还回的应用可能出现在前台。 AndroidCtl 最多可让处理器保持唤醒约 5 分钟。",
            pendingMessage(pending, "values-zh-rCN"),
        )
    }

    @Test fun anAttemptInProgressExplainsTheRemainingOutcome() {
        val pending =
            pendingWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
                .copy(nextRetryAtElapsedMs = null)
        assertEquals(
            "Returning apps to the main screen: Notes. " +
                "Trying again now. Apps still not returned by about 12:05 may appear in front. " +
                "AndroidCtl can keep the processor awake for up to about 5 minutes.",
            pendingMessage(pending, "values"),
        )
        assertEquals(
            "正在把应用还回主屏：Notes。 正在尝试归还。到 12:05 左右仍未还回的应用可能出现在前台。 " +
                "AndroidCtl 最多可让处理器保持唤醒约 5 分钟。",
            pendingMessage(pending, "values-zh-rCN"),
        )
    }

    @Test fun theStopActionTracksOnlyTheActiveLeaseAndDisappearsWhileTasksReturn() {
        val active =
            workerWith(
                SessionStatus(
                    name = "task",
                    pairingName = "host",
                    idleSeconds = 0,
                    ui = 0,
                    shell = 0,
                    file = 0,
                    leaseId = LEASE_ID,
                ),
            )
        val content = controllerContent(active)
        assertEquals(SessionStopAction(WORKER_ID, LEASE_ID), content.sessionStop)
        val pending = pendingWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
        val stopped = workerWith(active.session.copy(leaseId = null), listOf(pending))
        val returning = controllerContent(stopped, SessionStopAction(WORKER_ID, LEASE_ID))
        assertEquals("Session stopped.", returning.text)
        assertNull(returning.sessionStop)
        val idle = stopped.copy(taskReturns = stopped.taskReturns.copy(pending = emptyList()))
        assertEquals("No current control lease", controllerContent(idle, SessionStopAction(WORKER_ID, LEASE_ID)).text)
        assertNull(controllerContent(idle).sessionStop)
    }

    @Test fun aStoppedLeaseFromAnotherWorkerDoesNotChangeTheCurrentLeaseText() {
        val pending = pendingWith(task(appName = "Notes", destination = TaskDestination.UNKNOWN, confirmed = false))
        val worker =
            workerWith(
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
                pending = listOf(pending),
            )
        assertEquals("No current control lease", controllerContent(worker, SessionStopAction("older-worker", LEASE_ID)).text)
    }

    @Test fun anUnremovedAgentPageMigratedByDisplayReleaseKeepsTheClosureMessageForEitherHiddenState() {
        for (forcedHidden in listOf(false, true)) {
            val fixture = ControllerTerminalFixture()
            fixture.platform.hiddenReadback = forcedHidden
            try {
                val terminal = fixture.runToTerminal()
                val page = terminal.tasks.single()
                assertEquals(TaskOwner.USER, page.result.handledAs)
                assertEquals(TaskOwner.AGENT, page.handledAsBeforeFinalHandling)
                assertEquals(!forcedHidden, page.result.confirmed)
                assertEquals(
                    "AndroidCtl could not confirm that pages it opened in these apps were closed. " +
                        "They may still be on the main screen: Notes.",
                    terminalMessage(terminal, "values"),
                )
                assertEquals(
                    "AndroidCtl 无法确认它在这些应用中打开的页面已关闭，它们可能仍在主屏上：Notes。",
                    terminalMessage(terminal, "values-zh-rCN"),
                )
                val deliveries = mutableListOf<String>()
                ControllerNotification().publishTerminal(WORKER_ID, terminal) { deliveries.add(terminalMessage(terminal, "values")) }
                assertEquals(1, deliveries.size)
                assertEquals(1, fixture.platform.operations.count { it == "remove:$TERMINAL_PAGE" })
            } finally {
                fixture.close()
            }
        }
    }

    @Test fun aCreatedPageTakenByTheUserBeforeTerminalUsesTheUserVisibilityMessage() {
        val fixture = ControllerTerminalFixture()
        fixture.platform.hiddenReadback = false
        fixture.movePageToMain()
        try {
            val terminal = fixture.runToTerminal()
            assertUserPageVisibleAgain(terminal)
            assertFalse(fixture.platform.operations.any { it.startsWith("remove:") })
        } finally {
            fixture.close()
        }
    }

    @Test fun aUserTakebackDiscoveredJustBeforeRemovalChangesTheTerminalMessageToTheUserResult() {
        val fixture = ControllerTerminalFixture()
        fixture.platform.hiddenReadback = false
        fixture.afterFirstTerminalSnapshot = fixture::movePageToMain
        try {
            val terminal = fixture.runToTerminal()
            assertUserPageVisibleAgain(terminal)
            assertFalse(fixture.platform.operations.any { it.startsWith("remove:") })
        } finally {
            fixture.close()
        }
    }

    @Test fun aControllerTerminalWithConfirmedRemovalRemainsSilentAfterManagementParsing() {
        val fixture = ControllerTerminalFixture()
        fixture.platform.onRemove = { fixture.platform.removed.add(it) }
        try {
            val terminal = fixture.runToTerminal()
            assertEquals(
                TaskDestination.REMOVED,
                terminal.tasks
                    .single()
                    .result.destination,
            )
            assertTrue(
                terminal.tasks
                    .single()
                    .result.confirmed,
            )
            var deliveries = 0
            ControllerNotification().publishTerminal(WORKER_ID, terminal) { deliveries++ }
            assertEquals(0, deliveries)
        } finally {
            fixture.close()
        }
    }

    @Test fun laterTaskPreflightPreservesAnEarlierAgentRemovalAndIncludesANewConfirmedTask() {
        val firstPage = WorkTaskFixture.task(TERMINAL_PAGE, TERMINAL_WORK_DISPLAY, packageName = "fixture.notes")
        val secondPage = WorkTaskFixture.task(SECOND_TERMINAL_PAGE, TERMINAL_WORK_DISPLAY, packageName = "fixture.mail")
        val discoveredPage = WorkTaskFixture.task(DISCOVERED_TERMINAL_PAGE, TERMINAL_WORK_DISPLAY, packageName = "fixture.calendar")
        val fixture = ControllerTerminalFixture(pagesOnWorkDisplay = listOf(firstPage, secondPage))
        fixture.platform.hiddenReadback = true
        fixture.platform.onRemove = { taskId ->
            if (taskId == TERMINAL_PAGE) {
                fixture.platform.tasks =
                    fixture.platform.tasks.map { task ->
                        if (task.taskId == TERMINAL_PAGE) task.copy(displayId = MAIN_DISPLAY, forcedHidden = true) else task
                    }
                fixture.platform.readTasks = {
                    val snapshotWithNewPage = fixture.platform.tasks + discoveredPage
                    fixture.platform.removed.add(DISCOVERED_TERMINAL_PAGE)
                    fixture.platform.readTasks = null
                    snapshotWithNewPage
                }
            }
        }
        try {
            val terminal = fixture.runToTerminal()
            assertEquals(setOf("fixture.notes", "fixture.mail", "fixture.calendar"), terminal.tasks.map { it.result.packageName }.toSet())
            val firstResult = terminal.tasks.single { it.result.packageName == "fixture.notes" }
            assertEquals(TaskOwner.USER, firstResult.result.handledAs)
            assertEquals(TaskOwner.AGENT, firstResult.handledAsBeforeFinalHandling)
            assertEquals(TERMINAL_WORK_DISPLAY, firstResult.displayIdBeforeFinalHandling)
            assertFalse(firstResult.result.confirmed)
            val discoveredResult = terminal.tasks.single { it.result.packageName == "fixture.calendar" }
            assertEquals(TaskOwner.AGENT, discoveredResult.handledAsBeforeFinalHandling)
            assertEquals(TERMINAL_WORK_DISPLAY, discoveredResult.displayIdBeforeFinalHandling)
            assertEquals(TaskDestination.REMOVED, discoveredResult.result.destination)
            assertTrue(discoveredResult.result.confirmed)
            assertEquals(
                listOf("remove:$TERMINAL_PAGE", "remove:$SECOND_TERMINAL_PAGE"),
                fixture.platform.operations.filter {
                    it.startsWith("remove:")
                },
            )
            val delivered = mutableListOf<String>()
            ControllerNotification().publishTerminal(WORKER_ID, terminal) { delivered.add(terminalMessage(terminal, "values")) }
            assertEquals(
                listOf(
                    "AndroidCtl could not confirm that pages it opened in these apps were closed. " +
                        "They may still be on the main screen: Notes.",
                ),
                delivered,
            )
            val acknowledged = fixture.acknowledgeTerminalAndRead(terminal.id)
            assertEquals(fixture.clock.now, acknowledged.acknowledgedAtElapsedMs)
        } finally {
            fixture.close()
        }
    }

    private fun assertUserPageVisibleAgain(terminal: TaskReturnTerminalStatus) {
        val page = terminal.tasks.single()
        assertEquals(TaskOwner.USER, page.result.handledAs)
        assertEquals(TaskOwner.USER, page.handledAsBeforeFinalHandling)
        assertEquals("Visible again on the main screen: Notes.", terminalMessage(terminal, "values"))
        assertEquals("在主屏上已重新可见：Notes。", terminalMessage(terminal, "values-zh-rCN"))
    }

    internal class InitialReturnFixture {
        private val clock = TaskReturnFixture(runImmediateTasks = false)
        val platform = WorkTaskFixture()
        private val queuedUi = ArrayDeque<Runnable>()
        private val returns =
            TaskReturnCoordinator(
                acquirePower = { TaskReturnPowerFixture() },
                event = { _, _ -> },
                now = { clock.now },
                scheduler = clock,
            )
        private val backend: UiBackend
        private val sessions =
            Sessions(
                now = { clock.now },
                cleanupFailure = { backend.cleanupFailure },
                clearLeaseUi = { backend.clear(it) },
            )
        private val controller =
            WorkTaskController(
                displayId = TERMINAL_WORK_DISPLAY,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                now = { clock.now },
                pause = { clock.now += TERMINAL_SAMPLE_MS },
            )
        private val lease: Lease
        val stopAction: SessionStopAction

        init {
            val context =
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            backend =
                UiBackend(
                    context = context,
                    sessions = sessions,
                    workerId = WORKER_ID,
                    executor = Executor { queuedUi.addLast(it) },
                    returnCoordinator = returns,
                )
            lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, TERMINAL_WORK_DISPLAY))
            stopAction = SessionStopAction(WORKER_ID, lease.id)
            lease.taskController = controller
            platform.appName = "Notes"
            platform.tasks = listOf(WorkTaskFixture.task(INITIAL_PAGE_TASK, TERMINAL_WORK_DISPLAY, packageName = "fixture.notes"))
            controller.readStatusAndProtectMain()
        }

        fun stop() = sessions.releaseLocal(lease.id)

        fun finishInitialAttempt() {
            clock.advanceTo(0)
            while (queuedUi.isNotEmpty()) queuedUi.removeFirst().run()
        }

        fun statusData(): org.json.JSONObject =
            backend
                .workDisplayStatus()
                .put("sampledAtElapsedMs", clock.now)
                .put("sampledAtEpochMs", clock.now)
                .put("finalHandlings", returns.terminalStatus())
                .put("taskVisibilityWarning", returns.visibilityWarning() ?: org.json.JSONObject.NULL)

        fun workerStatus(): WorkerStatus {
            val source =
                statusData()
                    .put("version", "test")
                    .put("uid", 2000)
                    .put("workerId", WORKER_ID)
                    .put("session", sessions.localStatus())
                    .put("helpers", json("active" to JSONArray()))
                    .put("diagnostics", json("uiCleanup" to null, "notificationCleanup" to null, "maintenance" to json()))
            return WorkerStatus.fromJson(source)
        }

        fun close() {
            clock.shutdownNow()
            controller.close()
        }
    }

    private class ControllerTerminalFixture(
        pagesOnWorkDisplay: List<LiveTaskFact> =
            listOf(WorkTaskFixture.task(TERMINAL_PAGE, TERMINAL_WORK_DISPLAY, packageName = "fixture.notes")),
    ) {
        val clock = TaskReturnFixture()
        val platform = WorkTaskFixture()
        var afterFirstTerminalSnapshot: () -> Unit = {}
        private val terminalPlatform =
            object : WorkTaskPlatform by platform {
                override fun remove(
                    taskId: Int,
                    operation: TaskReturnOperation,
                ): Boolean {
                    if (operation == TaskReturnOperation.NORMAL) return false
                    return platform.remove(taskId, operation)
                }

                override fun reorderAndUnhide(
                    taskId: Int,
                    placement: TaskPlacement?,
                    operation: TaskReturnOperation,
                ) {
                    if (operation == TaskReturnOperation.NORMAL) {
                        throw Rejected("taskReturn", "Fixture keeps the page pending until terminal handling")
                    }
                    platform.reorderAndUnhide(taskId, placement, operation)
                }
            }
        private val controller =
            WorkTaskController(
                displayId = TERMINAL_WORK_DISPLAY,
                platform = terminalPlatform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                now = { clock.now },
                pause = { clock.now += TERMINAL_SAMPLE_MS },
                event = { name, _ ->
                    if (name == "taskReturnTerminalStarted") {
                        platform.afterRead = {
                            platform.afterRead = {}
                            afterFirstTerminalSnapshot()
                        }
                    }
                },
            )
        private val coordinator =
            TaskReturnCoordinator(
                acquirePower = { TaskReturnPowerFixture() },
                event = { _, _ -> },
                now = { clock.now },
                scheduler = clock,
            )

        init {
            platform.appName = "Notes"
            platform.onRemove = {}
            platform.tasks = pagesOnWorkDisplay
            controller.readStatusAndProtectMain()
            assertTrue(controller.publishedTaskResults().all { it.origin == TaskOrigin.CREATED })
        }

        fun movePageToMain() {
            platform.tasks = platform.tasks.map { it.copy(displayId = MAIN_DISPLAY, forcedHidden = true) }
        }

        fun runToTerminal(): TaskReturnTerminalStatus {
            coordinator
                .authorizationEnded(
                    controller = controller,
                    releaseDisplay = {
                        platform.tasks =
                            platform.tasks.map { it.copy(displayId = MAIN_DISPLAY, forcedHidden = platform.hiddenReadback) }
                    },
                    releaseResources = {},
                    recordResult = {},
                ).get()
            clock.advanceTo(TERMINAL_AT_MS)
            val source =
                json(
                    "sampledAtElapsedMs" to clock.now,
                    "sampledAtEpochMs" to clock.now,
                    "workDisplays" to JSONArray(),
                    "finalHandlings" to coordinator.terminalStatus(),
                    "taskVisibilityWarning" to null,
                    "mainProtection" to json("returned" to JSONArray()),
                )
            return TaskReturnManagementStatus.fromJson(source).terminals.single()
        }

        fun close() {
            clock.shutdownNow()
            controller.close()
        }

        fun acknowledgeTerminalAndRead(terminalId: Long): TaskReturnTerminalStatus {
            coordinator.acknowledgeTerminal(terminalId)
            val terminals = coordinator.terminalStatus().objects()
            return TaskReturnTerminalStatus.fromJson(terminals.single { it.getLong("id") == terminalId })
        }
    }

    private fun terminalWith(vararg tasks: TerminalTaskReturn): TaskReturnTerminalStatus =
        TaskReturnTerminalStatus(
            id = 1,
            displayId = WORK_DISPLAY,
            acknowledgedAtElapsedMs = null,
            tasks = tasks.toList(),
        )

    private fun task(
        appName: String?,
        destination: TaskDestination,
        confirmed: Boolean,
        previousDisplayId: Int = WORK_DISPLAY,
        packageName: String? = null,
        handledAs: TaskOwner = TaskOwner.USER,
    ): TerminalTaskReturn =
        TerminalTaskReturn(
            result =
                ManagedTaskReturn(
                    packageName = packageName,
                    appName = appName,
                    handledAs = handledAs,
                    destination = destination,
                    confirmed = confirmed,
                    identity = TaskIdentity(userId = 0, taskId = TERMINAL_PAGE),
                ),
            displayIdBeforeFinalHandling = previousDisplayId,
            handledAsBeforeFinalHandling = handledAs,
        )

    private fun terminalMessage(
        terminal: TaskReturnTerminalStatus,
        resourceDirectory: String,
    ): String = terminalContent(terminal, resourceDirectory).text

    private fun terminalContent(
        terminal: TaskReturnTerminalStatus,
        resourceDirectory: String,
    ): ControllerNotificationContent = taskReturnTerminalContent(terminal, localizedStrings(resourceDirectory))

    private fun pendingWith(vararg tasks: TerminalTaskReturn): PendingTaskReturnStatus =
        PendingTaskReturnStatus(
            displayId = WORK_DISPLAY,
            initialAttemptCompleted = true,
            nextRetryAtElapsedMs = FIRST_RETRY_AT_MS,
            finalHandlingAtElapsedMs = TERMINAL_AT_MS,
            tasks = tasks.map { it.result },
            inspectionError = null,
        )

    private fun pendingMessage(
        pending: PendingTaskReturnStatus,
        resourceDirectory: String,
    ): String =
        taskReturnPendingMessage(pending, localizedStrings(resourceDirectory)) { elapsedMs ->
            when (elapsedMs) {
                FIRST_RETRY_AT_MS -> "12:01"
                TERMINAL_AT_MS -> "12:05"
                else -> error("Unexpected attempt time $elapsedMs")
            }
        }

    private fun workerWith(
        session: SessionStatus,
        pending: List<PendingTaskReturnStatus> = emptyList(),
    ): WorkerStatus =
        WorkerStatus(
            raw = "{}",
            version = "0.3.0",
            uid = 2000,
            workerId = WORKER_ID,
            session = session,
            helpers = HelperStatus(emptyList()),
            diagnostics = WorkerDiagnostics(uiCleanup = null, notificationCleanup = null, maintenance = emptyMap()),
            workDisplays = emptyList(),
            taskReturns =
                TaskReturnManagementStatus(
                    sampledAtElapsedMs = 0,
                    sampledAtEpochMs = 0,
                    pending = pending,
                    terminals = emptyList(),
                    visibilityWarning = null,
                    protectionReturns = emptyList(),
                ),
        )

    private fun controllerContent(
        worker: WorkerStatus,
        stopped: SessionStopAction? = null,
    ): ControllerNotificationContent =
        controllerNotificationContent(
            executor = AttachedWorker(WORKER_ID, worker),
            stoppedSession = stopped,
            taskReturnMessages = emptyList(),
            getString = localizedStrings("values"),
        )

    private fun initialReturnContent(
        worker: WorkerStatus,
        stopped: SessionStopAction,
        approximateTime: (Long) -> String,
    ): ControllerNotificationContent {
        val strings = localizedStrings("values")
        return controllerNotificationContent(
            executor = AttachedWorker(WORKER_ID, worker),
            stoppedSession = stopped,
            taskReturnMessages = worker.taskReturns.pending.map { taskReturnPendingMessage(it, strings, approximateTime) },
            getString = strings,
        )
    }

    private fun localizedStrings(resourceDirectory: String): (Int) -> String {
        val resourceFile = File("src/main/res/$resourceDirectory/strings.xml")
        val document = resourceFile.inputStream().use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        val elements = document.getElementsByTagName("string")
        val strings =
            (0 until elements.length).associate { index ->
                val element = elements.item(index)
                element.attributes.getNamedItem("name").nodeValue to element.textContent.replace("\\'", "'")
            }
        val namesById = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        return { resourceId -> strings.getValue(namesById.getValue(resourceId)) }
    }

    private companion object {
        const val MAIN_DISPLAY = 0
        const val WORK_DISPLAY = 4
        const val WORKER_ID = "worker"
        const val LEASE_ID = 7L
        const val FIRST_RETRY_AT_MS = 60_000L
        const val TERMINAL_AT_MS = 300_000L
        const val TERMINAL_WORK_DISPLAY = 7
        const val TERMINAL_PAGE = 20
        const val SECOND_TERMINAL_PAGE = 21
        const val DISCOVERED_TERMINAL_PAGE = 22
        const val TERMINAL_SAMPLE_MS = 25L
        const val INITIAL_PAGE_TASK = 30
    }
}
