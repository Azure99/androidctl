package com.rainng.androidctl

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.Context
import android.os.Build
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

@SuppressLint("PrivateApi", "SoonBlockedPrivateApi") // Shizuku worker accesses the platform automation backend.
@Suppress("LargeClass") // Dispatch, sampling and cleanup share the executor's platform and image owner.
internal class UiBackend(
    private val context: Context,
    private val sessions: Sessions,
    private val workerId: String,
    private val executor: Executor = Executors.newSingleThreadExecutor { Thread(it, "androidctl-ui") },
    actionAccess: UiActionAccess? = null,
    private val taskReturnEvent: (String, JSONObject) -> Unit = { _, _ -> },
    acquireTaskReturnPower: () -> TaskReturnPower = { AndroidTaskReturnPower(context.createPackageContext("com.android.shell", 0)) },
    returnCoordinator: TaskReturnCoordinator? = null,
    private val readDeviceFacts: () -> JSONObject = { deviceFacts(context) },
    private val acquireMainPower: (Lease) -> Unit = { lease ->
        val power = DisplayPowerLock(context.createPackageContext("com.android.shell", 0), Display.DEFAULT_DISPLAY)
        power.acquire()
        lease.mainPower = power
    },
) {
    @Volatile private var automation: UiAutomation? = null

    @Volatile private var connectionCleanup: AutomationCleanup? = null

    @Volatile private var platform: AccessibilityConnection? = null
    private var generation = 0
    private var taskInvalidation = 0L
    val snapshots = UiSnapshot()
    val actionAccess: UiActionAccess = actionAccess ?: AndroidUiActionAccess(this)
    val delivery = UiDelivery(sessions, workerId)
    val ownPackage: String = context.packageName
    val shellContext by lazy { context.createPackageContext("com.android.shell", 0) }
    val packages get() = shellContext.packageManager
    val appInput = AppInput(context, this)
    val connectionGeneration: Int get() = generation

    private val visuals = VisualInput(this, randomStart())
    val postAction = UiPostAction(this)
    private val actions = UiActions(this)
    private val system = SystemActions(this)
    private val publication = UiPublication(this, sessions, visuals)
    private val notifications = NotificationOperations()
    val targets = TargetManagement(this, sessions, executor)
    val taskReturns = returnCoordinator ?: TaskReturnCoordinator(acquireTaskReturnPower, taskReturnEvent)

    private val pendingCleanup = mutableListOf<PendingUiCleanup>()
    val cleanupFailure: String? get() = cleanupStatus().failure

    fun cleanupStatus(): UiCleanupStatus =
        synchronized(pendingCleanup) {
            val pending = pendingCleanup.filterNot { it.complete }
            UiCleanupStatus(
                complete = pending.isEmpty(),
                failure = pending.mapNotNull { it.failure }.joinToString("; ").takeIf { it.isNotEmpty() },
            )
        }

    val notificationCleanupFailure: String? get() = notifications.cleanupFailure

    fun submitEnter(
        run: UiRun,
        target: JSONObject,
        data: JSONObject,
        wrap: (JSONObject) -> JSONObject,
        started: () -> Unit,
    ): JSONObject =
        system.keys(run, KeyPlan.single(android.view.KeyEvent.KEYCODE_ENTER), target, data, wrap, started).put("command", "submit")

    fun touch(
        run: UiRun,
        target: JSONObject,
    ): JSONObject = visuals.touch(run, target)

    fun deviceFacts(): JSONObject = readDeviceFacts()

    fun holdMainDisplayPower(lease: Lease) = acquireMainPower(lease)

    fun targetFacts(run: UiRun): JSONObject = deviceFacts(context, run.lease.target.displayId)

    fun targetInputReady(
        run: UiRun,
        allowSimpleLockSwipe: Boolean = false,
    ) {
        val main = deviceFacts()
        if (run.lease.target.kind == DisplayKind.VIRTUAL) {
            checkNotNull(run.lease.target.stream).requireInputReady(main, targetFacts(run))
        } else {
            val simpleLock =
                allowSimpleLockSwipe &&
                    main.optBoolean("keyguardShowing") &&
                    !main.optBoolean("keyguardSecure", true) &&
                    !main.optBoolean("deviceLocked", true)
            inputReady(if (simpleLock) copy(main).put("keyguardShowing", false) else main)
        }
        checkCurrentAndInvalidateReferences(run)
    }

    fun capabilities(owner: SessionOwner?): JSONObject =
        synchronized(sessions) {
            json(
                "androidApi" to Build.VERSION.SDK_INT,
                "coordinates" to visuals.status(sessions.ownsIdleUi(owner) && cleanupFailure == null),
            )
        }

    fun execute(
        owner: SessionOwner,
        command: String,
        args: JSONObject,
        deadline: Long,
    ): JSONObject {
        validateRequest(command, args)
        val budget = UiBudget(deadline)
        val (lease, resource) = sessions.acquireUi(owner, command !in RpcMethods.UI_READ_ONLY)
        val run = UiRun(command, lease, args, budget)
        executor.execute {
            try {
                checkCurrentAndInvalidateReferences(run)
                sessions.requireCleanUi()
                lease.target.stream?.requireAdmissionReady(deviceFacts())
                val invalidate = lease.taskController?.beginCommand(run) == true
                if (invalidate) {
                    snapshots.close(platform?.signals)
                    visuals.invalidateInput()
                }
                if (run.command !in RpcMethods.UI_READ_ONLY) {
                    run.eventStart = platform?.signals?.cursor()
                    run.listenedBeforeStart = run.eventStart != null
                }
                if (run.publishesObservation()) {
                    run.budget.reserveDelivery(delivery.sizes(run.lease, snapshots.observation?.getLong("sequence")))
                }
                perform(run)
            } catch (error: Exception) {
                if ((error as? Rejected)?.code == "taskLeftWorkDisplay") {
                    snapshots.close(platform?.signals)
                    visuals.invalidateInput()
                }
                if (ImageRegion.requested(run.command, run.args) || run.command in ClipboardMethods.commands) {
                    run.remember(run.failure(error))
                } else if (run.command in NotificationMethods.commands) {
                    run.remember(
                        outcome(
                            run.command,
                            Outcome.NOT_SENT,
                            notificationDiagnostic(message(error)),
                        ).put("error", notificationProblem(error)),
                    )
                } else {
                    finish(run, run.failure(error))
                }
            } finally {
                try {
                    lease.taskController?.endCommand(run)
                } catch (error: Exception) {
                    run.remember(run.failure(error))
                }
                cleanupFailure?.let(run::recordCleanup)
                sessions.finished(resource)
                run.finished.countDown()
            }
        }
        val completed = run.finished.await(run.budget.responseRemaining(), TimeUnit.MILLISECONDS)
        return run.response(expired = !completed)
    }

    fun wake(
        owner: SessionOwner,
        args: JSONObject,
        deadline: Long,
    ): JSONObject {
        if (args.keys().asSequence().any { it != "timeoutMs" }) throw Rejected("arguments", "Wake accepts only the request timeout")
        val run = UiRun("wake", null, args, UiBudget(deadline))
        val resource = sessions.acquireDeviceUi(owner)
        val check = {
            sessions.requireAuthorized(owner)
            run.checkActive()
            sessions.requireCleanUi()
        }
        executor.execute {
            try {
                run.select("wake")
                val result = DeviceWake(run, ::deviceFacts, ::prepareWakeInput, check).perform()
                if (run.mayHaveDispatched(result)) visuals.invalidateInput()
                run.remember(result)
            } catch (error: Exception) {
                val result = run.failure(error)
                if (run.mayHaveDispatched(result)) visuals.invalidateInput()
                run.remember(result)
            } finally {
                sessions.finished(resource)
                run.finished.countDown()
            }
        }
        val completed = run.finished.await(run.budget.responseRemaining(), TimeUnit.MILLISECONDS)
        return run.response(expired = !completed)
    }

    private fun prepareWakeInput(): (KeyFrame) -> (() -> InputReceipt) {
        val sender = appInput.sender(Process.INVALID_UID)
        // Resolve display metadata before any input; each event is prepared before its dispatch gate.
        HiddenApi.displayId
        return { frame ->
            val event = prepareKey(frame, Display.DEFAULT_DISPLAY)
            val send = { sender.send(event, frame.mode) }
            send
        }
    }

    private fun validateRequest(
        command: String,
        args: JSONObject,
    ) {
        if (command == "scroll-until") validateScrollUntil(args)
        NotificationMethods.validate(command, args)
        ClipboardMethods.validate(command, args)
        ImageFormat.validateRequest(command, args)
        ImageMarks.validateRequest(command, args)
        ImageRegion.validateRequest(command, args)
        InputRequest.validate(command, args)
        NodeActions.validate(command, args)
        if (command == "range") NodeRange.validate(args)
        if (command == "select") NodeSelection.validate(args)
        val scope = UiScope.normalize(args.optJSONObject("scope") ?: JSONObject())
        if (args.has("scope")) args.put("scope", scope)
        if (command == "snapshot" && args.optBoolean("cached") && scope.length() > 0) {
            throw Rejected("arguments", "Cached observations cannot select a new scope", argument = "scope")
        }
        if (command == "snapshot" && args.optBoolean("cached") && args.optBoolean("screenshot")) {
            throw Rejected("arguments", "Cached observations cannot request a new screenshot", argument = "cachedScreenshot")
        }
    }

    private fun perform(run: UiRun) {
        if (ImageRegion.requested(run.command, run.args)) {
            publication.region(run)
            return
        }
        if (run.command in ClipboardMethods.commands) {
            ClipboardOperations(
                run,
                AndroidClipboardAccess(context),
                { checkCurrentAndInvalidateReferences(run) },
                { pending -> dispatch(run, pending) },
            ).execute { HiddenApi.currentUser.invoke(null) as Int }
            return
        }
        if (run.command in NotificationMethods.commands) {
            val result =
                notifications.execute(
                    run,
                    { checkCurrentAndInvalidateReferences(run) },
                    { HiddenApi.currentUser.invoke(null) as Int },
                    operation = { read -> readNotifications(run, { checkCurrentAndInvalidateReferences(run) }, read) },
                )
            finish(run, result)
            return
        }
        if (run.command == "apps") {
            run.remember(system.apps())
            return
        }
        val result = observedOperation(run)
        finish(run, result)
    }

    private fun observedOperation(run: UiRun): JSONObject {
        val result =
            try {
                routeObservedOperation(run)
            } catch (error: Exception) {
                if (run.mayHaveDispatched(run.failure(error))) visuals.invalidateInput()
                throw error
            }
        // Settle input qualification before publication can install a new screenshot.
        if (run.mayHaveDispatched(result)) visuals.invalidateInput()
        return result
    }

    private fun routeObservedOperation(run: UiRun): JSONObject =
        when (run.command) {
            "snapshot" -> {
                val tree = snapshots.read(run.args) { capture(run) }
                run.observation = tree
                if (run.args.has("renderRef") &&
                    tree
                        .optJSONArray("nodes")
                        ?.objects()
                        .orEmpty()
                        .none { it.getString("ref") == run.args.getString("renderRef") }
                ) {
                    throw Rejected("stale", "Ref is not in the current snapshot; run snapshot", subject = "ref")
                }
                outcome("snapshot")
            }
            "screenshot" -> outcome("screenshot")
            "locate" -> actions.locate(run)
            "wait" -> waitUiCondition(this, run)
            "scroll-until" -> actions.scrollUntil(run)
            "select" -> actions.select(run)
            in PointerPlan.COMMANDS -> visuals.perform(run)
            "key", "type" -> textOrKey(run)
            in RpcMethods.SYSTEM_ACTIONS -> system.perform(run)
            else -> actions.act(run)
        }

    private fun textOrKey(run: UiRun): JSONObject =
        if (run.args.has("ref")) {
            val plan = system.requestPlan(run)
            actions.key(run) { target -> system.keys(run, plan, target) }
        } else {
            system.perform(run)
        }

    private fun finish(
        run: UiRun,
        result: JSONObject,
    ) {
        snapshots.actionFinished(run, result)
        if (run.command != "screenshot") run.remember(result)
        if (!run.publishesObservation()) return
        val events = if (run.command == "screenshot" || run.args.optBoolean("cached")) null else recentEvents(run)
        publication.finish(run, result, events)
    }

    private fun recentEvents(run: UiRun): String =
        try {
            val signals = platform?.signals
            if (signals == null || (run.command !in RpcMethods.UI_READ_ONLY && run.eventStart == null)) {
                json("state" to "unavailable", "reason" to "notListening").toString()
            } else {
                signals.recentEvents(run.eventStart, run.command in RpcMethods.UI_READ_ONLY || run.listenedBeforeStart)
            }
        } catch (error: Rejected) {
            json("state" to "unavailable", "reason" to error.code).toString()
        }

    fun checkCurrentAndInvalidateReferences(run: UiRun) {
        run.budget.check()
        sessions.requireCurrent(run.lease)
        try {
            val invalidation = run.lease.taskController?.checkCommandTarget(run) ?: return
            if (invalidation != taskInvalidation) {
                snapshots.close(platform?.signals)
                visuals.invalidateInput()
                run.observation = null
                taskInvalidation = invalidation
            }
        } catch (error: Rejected) {
            if (error.code == "taskLeftWorkDisplay") {
                snapshots.close(platform?.signals)
                visuals.invalidateInput()
                run.observation = null
            }
            throw error
        }
    }

    fun awaitNextCheck(
        run: UiRun,
        check: UiCheck?,
        previousWork: Long = 0,
        until: Long = run.budget.deadline,
        afterSample: Boolean = false,
    ) {
        sessions.requireCurrent(run.lease)
        val wakeAt = run.budget.nextCheckDeadline(previousWork, until, afterSample)
        if (check == null) {
            // A failed check may not have acquired a cursor; preserve its finite timer retry.
            run.budget.pause(wakeAt)
        } else {
            check.signals.await(check.sequence, run.budget, wakeAt)
        }
        sessions.requireCurrent(run.lease)
    }

    fun dispatch(
        run: UiRun,
        pending: JSONObject? = null,
    ) {
        beginDispatch(run, pending)
        visuals.invalidateInput()
    }

    fun beginDispatch(
        run: UiRun,
        pending: JSONObject?,
    ) {
        checkCurrentAndInvalidateReferences(run)
        rememberDispatchBaseline(run)
        run.begin(pending)
    }

    /** Captures the cached observation before the first task move or input mutation. */
    fun rememberDispatchBaseline(run: UiRun) {
        if (!run.dispatchStarted) {
            run.beforeSequence = snapshots.tree?.getLong("sequence")
            if (UiPostAction.waitsForFirstTree(run)) {
                run.beforeWindowIdentity =
                    snapshots.observation?.let { before ->
                        copy(
                            json(
                                "connection" to before.opt("connection"),
                                "target" to before.opt("target"),
                                "selectionScope" to before.opt("selectionScope"),
                                "windows" to before.opt("windows"),
                            ),
                        )
                    }
            }
        }
    }

    fun dispatchInput(
        run: UiRun,
        pending: JSONObject? = null,
    ) {
        targetInputReady(run)
        dispatch(run, pending)
    }

    fun capture(
        run: UiRun,
        until: Long = run.budget.deadline,
    ): JSONObject {
        var failure: Rejected? = null
        while (run.budget.remaining(until) > 0) {
            var check: UiCheck? = null
            var sampled: UiSample? = null
            try {
                sampled = actionAccess.sample(run, until, null, null)
                check = sampled.check
                return sampled.requireScope()
            } catch (error: Rejected) {
                if (sampled?.selectionFailure == null) throw error
                failure = error
            }
            awaitNextCheck(run, check, until = until, afterSample = true)
        }
        failure?.let { throw it }
        val exhausted = Rejected("snapshotBudget", "Snapshot budget exhausted")
        run.snapshotError = message(exhausted)
        visuals.invalidateInput()
        throw exhausted
    }

    fun sample(
        run: UiRun,
        until: Long = run.budget.deadline,
        before: JSONObject? = null,
        postActionWindow: PostActionWindow? = null,
    ): UiSample {
        try {
            val collectionDeadline = run.budget.beginSample(until)
            val previous = snapshots.observation
            val (collected, check) = prepareCollection(run, collectionDeadline, before, postActionWindow)
            collected
                .collect()
                .put("display", targetFacts(run))
            if (collectionTimeTruncated(collected.observation)) {
                collected.observation.put("collectionCutoff", collected.deadline.source)
            }
            val assembled = snapshots.assemble(collected)
            visuals.observed(previous, assembled.tree)
            sessions.withCurrentLease(run.lease) {
                snapshots.install(assembled, platform?.signals)
                delivery.clear()
            }
            run.recordSample(assembled.tree)
            return UiSample(assembled.tree, check)
        } catch (error: Exception) {
            run.snapshotError = message(error)
            visuals.invalidateInput()
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun prepareCollection(
        run: UiRun,
        deadline: CollectionDeadline,
        before: JSONObject?,
        postActionWindow: PostActionWindow?,
    ): Pair<TreeCollector, UiCheck> {
        var sampled: List<AccessibilityWindowInfo>? = null
        return try {
            if (run.budget.currentTime() >= deadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            checkCurrentAndInvalidateReferences(run)
            connect(run)
            if (run.budget.currentTime() >= deadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            val connected = requireNotNull(platform)
            val check = connected.beginCheck(run.requestedWindow)
            sampled = connected.windows()
            val scope = collectionScope(run, before, sampled)
            val directory = windowDirectory(sampled, run.lease.target.displayId, run.budget).put("connection", generation)
            val selectedDeadline =
                postActionWindow?.let {
                    run.budget.sampleDeadline(it.observeWindows(run.beforeWindowIdentity ?: before, directory, scope))
                } ?: deadline
            if (run.budget.currentTime() >= selectedDeadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            val workDisplayTasks = run.lease.taskController?.currentCommandTasks(run)
            val collector =
                TreeCollector(
                    sampled,
                    scope,
                    run.budget,
                    ownPackage,
                    selectedDeadline,
                    connected.collection(run.budget, selectedDeadline.until),
                    directory,
                    workDisplayTasks = workDisplayTasks,
                )
            collector to check
        } catch (error: Exception) {
            sampled?.forEach { it.recycle() }
            throw error
        }
    }

    private fun collectionScope(
        run: UiRun,
        before: JSONObject?,
        windows: List<AccessibilityWindowInfo>,
    ): JSONObject {
        val scope = run.args.optJSONObject("scope") ?: JSONObject()
        val requested = run.requestedWindow ?: return scope
        if (!windowAbsent(requested, before, run.dispatchStarted, generation, windows.map { it.id })) return scope
        // The same inventory establishes absence and supplies the following default-root collection.
        run.absentWindow = requested
        snapshots.clearSample(platform?.signals)
        delivery.clear()
        return JSONObject()
    }

    fun automation(run: UiRun): UiAutomation {
        connect(run)
        return requireNotNull(automation)
    }

    fun platform(run: UiRun): AccessibilityConnection {
        connect(run)
        return requireNotNull(platform)
    }

    private fun connect(run: UiRun) {
        checkCurrentAndInvalidateReferences(run)
        if (platform != null) return
        sessions.requireCleanUi()
        run.measure("uiConnectMs") { connectPlatform(run) }
    }

    private fun connectPlatform(run: UiRun) {
        val ui = registerAutomation(run.budget)
        try {
            checkCurrentAndInvalidateReferences(run)
            ui.serviceInfo =
                ui.serviceInfo.apply {
                    flags =
                        flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                }
            platform = AccessibilityConnection(ui, context, generation + 1, run.lease.target.displayId)
            generation++
            if (run.command !in RpcMethods.UI_READ_ONLY && run.eventStart == null) run.eventStart = EventCursor(generation, 0)
        } catch (error: Exception) {
            discardConnection(run.budget.deadline)
            throw error
        }
    }

    private fun registerAutomation(budget: UiBudget): UiAutomation {
        val deadline = budget.deadline
        val thread = HandlerThread("androidctl-ui-callbacks").apply { start() }
        var ui: UiAutomation? = null
        var remote: HandlerThread? = null
        var capturedRemote = false

        fun captureRemote() {
            if (!capturedRemote) {
                remote = ui?.let { HiddenApi.remoteCallbackThread.get(it) as? HandlerThread }
                capturedRemote = true
            }
        }
        val cleanup =
            AutomationCleanup(
                disconnect = {
                    captureRemote()
                    HiddenApi.disconnect.invoke(requireNotNull(ui))
                },
                stopCallbacks = { until ->
                    captureRemote()
                    stopCallbacks(listOfNotNull(remote, thread), until)
                },
            )
        connectionCleanup = cleanup
        try {
            val connection = HiddenApi.newAutomationConnection.newInstance()
            val connected = HiddenApi.newAutomation.newInstance(thread.looper, connection)
            ui = connected
            automation = connected
            val remaining = budget.remaining()
            if (remaining <= 0L) throw Rejected("timeout", "Request budget exhausted before UiAutomation registration")
            cleanup.register {
                HiddenApi.connectWithTimeout.invoke(connected, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, remaining)
            }
            return connected
        } catch (error: Exception) {
            discardConnection(deadline)
            throw error
        }
    }

    private fun stopCallbacks(
        threads: List<HandlerThread>,
        deadline: Long,
    ) {
        threads.filter { it.isAlive }.forEach { it.quitSafely() }
        threads.forEach { thread ->
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining > 0L && thread.isAlive) thread.join(remaining)
        }
        val active = threads.filter { it.isAlive }
        if (active.isNotEmpty()) {
            throw Rejected("uiCleanup", "${active.joinToString { it.name }} did not stop; callbacks remain owned")
        }
    }

    private fun discardConnection(deadline: Long) {
        platform?.signals?.close()
        val pending = PendingUiCleanup(connection = connectionCleanup)
        platform = null
        automation = null
        connectionCleanup = null
        synchronized(pendingCleanup) { pendingCleanup.add(pending) }
        clean(pending, deadline)
    }

    fun clear(lease: Lease) {
        val pending =
            PendingUiCleanup(detachActive = true, stream = lease.target.stream, tasks = lease.taskController, authorizationEnded = true)
        synchronized(pendingCleanup) { pendingCleanup.add(pending) }
        releaseMainPower(lease)
        // The exit plan captures either this registered owner or the active lease.
        // Once exit has claimed it, authorization cleanup yields at this one entry.
        if (sessions.isExiting) return
        delivery.clear()
        val returning: Future<*>? =
            try {
                pending.tasks?.let { tasks ->
                    taskReturns.authorizationEnded(
                        controller = tasks,
                        releaseDisplay = { deadline ->
                            pending.stream?.close(deadline)
                            pending.stream = null
                        },
                        releaseResources = { deadline -> executor.execute { cleanUnlessExitOwnsResources(pending, deadline) } },
                        recordResult = { result -> lease.expiry?.recordTaskReturn(result) },
                    )
                }
            } catch (failure: Rejected) {
                if (failure.code == "stopping") return
                throw failure
            }
        lease.target.stream?.releasePower()
        taskReturnEvent("sessionPowerReleased", json("displayId" to lease.target.displayId, "atElapsedMs" to SystemClock.elapsedRealtime()))
        executor.execute {
            try {
                returning?.get(TaskReturnCoordinator.FIRST_ATTEMPT_MS, TimeUnit.MILLISECONDS)
            } catch (error: Exception) {
                pending.error = message(error)
                lease.expiry?.recordTaskReturn(Result.failure(error))
            } finally {
                cleanUnlessExitOwnsResources(pending, SystemClock.elapsedRealtime() + CLEANUP_MS)
            }
        }
    }

    private fun cleanUnlessExitOwnsResources(
        pending: PendingUiCleanup,
        deadline: Long,
    ) {
        if (sessions.isExiting) return
        clean(pending, deadline)
        notifications.endLease()
    }

    fun rejectFurtherWorkForExit() = sessions.rejectFurtherWorkForExit()

    private fun releaseMainPower(lease: Lease) {
        val power = synchronized(lease) { lease.mainPower.also { lease.mainPower = null } }
        power?.release()
    }

    fun retryReturnsRecoverVisibilityAndAwaitCleanupBeforeSession(deadline: Long) {
        taskReturns.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(deadline)
        val barrier = java.util.concurrent.CountDownLatch(1)
        executor.execute { barrier.countDown() }
        if (!barrier.await((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1), TimeUnit.MILLISECONDS)) {
            throwIfTaskReturnPending()
            throw Rejected("timeout", "Previous work display cleanup did not finish within the request budget")
        }
        throwIfTaskReturnPending()
    }

    fun throwIfTaskReturnPending() {
        taskReturns.throwIfReturnPending()
        // A target that failed before publication has no authorization-end cycle.
        // Its retained controller still belongs to the same session-admission gate.
        val unpublishedReturnPending =
            synchronized(pendingCleanup) {
                pendingCleanup.any { pending ->
                    !pending.authorizationEnded && pending.tasks?.hasIncompleteTasks == true
                }
            }
        if (unpublishedReturnPending) {
            throw Rejected("taskReturnPending", "Tasks from an unpublished work display are still being returned to the main screen")
        }
    }

    fun taskVisibilityWarning(): JSONObject? = taskReturns.visibilityWarning()

    fun enqueueConfirmedReturnsIntoOlderControllers(
        source: WorkTaskController,
        tasks: List<ControlledTaskResult>,
    ) = taskReturns.enqueueConfirmedReturnsIntoOlderControllers(source, tasks)

    fun awaitOlderControllerConfirmationWrites(deadline: Long) = taskReturns.awaitOlderControllerConfirmationWrites(deadline)

    fun restoreTerminalTaskVisibilityForBorrow(request: BorrowedTaskVisibilityRequest) =
        taskReturns.restoreTerminalTaskVisibilityForBorrow(request)

    fun recordTaskReturnEvent(
        name: String,
        data: JSONObject,
    ) = taskReturnEvent(name, data)

    /** Stops session admission and return scheduling, then starts every captured controller's exit. */
    fun stopAdmissionAndBeginTaskExit(deadline: Long): WorkerExitPlan {
        val lease = sessions.rejectFurtherWorkForExit()
        val cycles = taskReturns.stopReturnsAndListExitCycles()
        val pending = synchronized(pendingCleanup) { pendingCleanup.toList() }
        val owners = mutableListOf<ExitTaskOwner>()
        lease?.taskController?.let { controller ->
            owners.add(ExitTaskOwner(controller = controller, releaseDisplay = { until -> lease.target.stream?.close(until) }))
        }
        for (item in pending) {
            item.tasks?.let { controller ->
                owners.add(ExitTaskOwner(controller = controller, releaseDisplay = { until -> item.stream?.close(until) }))
            }
        }
        owners.addAll(cycles.map { ExitTaskOwner(controller = it.controller, releaseDisplay = it.releaseDisplay) })
        val distinctOwners = owners.distinctBy { it.controller }
        val ownership = TaskFactOwnership(distinctOwners.map { it.controller })
        val participants = mutableListOf<TaskExitParticipant>()
        for (owner in distinctOwners) {
            val controller = owner.controller
            controller.beginExit(deadline)
            val selection =
                if (controller.isTaskTrackingStopped) {
                    TaskExitSelection.UnconfirmedResiduals(
                        controller
                            .publishedTaskResults()
                            .filter { !it.returnConfirmed }
                            .map { it.identity }
                            .toSet(),
                    )
                } else {
                    TaskExitSelection.AllTasks
                }
            participants.add(
                TaskExitParticipant(
                    controller = controller,
                    selection = selection,
                    ownership = ownership,
                    releaseDisplay = owner.releaseDisplay,
                ),
            )
        }
        val signals = platform?.signals
        val connections = (listOfNotNull(connectionCleanup) + pending.mapNotNull { it.connection }).distinct()
        return WorkerExitPlan(
            deadline = deadline,
            lease = lease,
            participants = participants,
            closeConnections = { until ->
                signals?.close()
                connections.forEach { it.close(until) }
            },
            releaseReturnPower = { taskReturns.releaseReturnPowerAndStop(cycles) },
        )
    }

    fun interruptTaskInspectionsForExit(plan: WorkerExitPlan) {
        plan.participants.forEach { it.controller.interruptInspectionForExit() }
    }

    fun returnTaskOwnersBeforeExitPhase(
        plan: WorkerExitPlan,
        phase: TaskExitPhase,
    ) {
        for (participant in plan.participants) {
            try {
                participant.controller.returnBeforeExitPhase(phase, plan.deadline, participant::ownsTask)
            } catch (error: Exception) {
                taskReturnEvent(
                    "exitControllerFailed",
                    json(
                        "displayId" to participant.controller.workDisplayId,
                        "phase" to phase.wire,
                        "error" to problem(error),
                    ),
                )
            }
        }
    }

    fun closeUiResourcesBeforeExit(plan: WorkerExitPlan) {
        val cleanupEvent = json("displayId" to null, "taskId" to null, "operation" to "cleanup")
        taskReturnEvent("exitOperationStarted", cleanupEvent)
        try {
            for (participant in plan.participants) {
                try {
                    participant.releaseDisplay(plan.deadline)
                    participant.controller.stopTaskTrackingAndAwaitBeforeExit(plan.deadline)
                } catch (error: Exception) {
                    taskReturnEvent(
                        "exitCleanupFailed",
                        json("displayId" to participant.controller.workDisplayId, "error" to problem(error)),
                    )
                }
            }
            plan.closeConnections(plan.deadline)
            plan.lease
                ?.target
                ?.stream
                ?.releasePower()
            plan.lease?.let(::releaseMainPower)
        } finally {
            plan.releaseReturnPower()
            taskReturnEvent("exitOperationEnded", cleanupEvent)
        }
    }

    fun discardTarget(lease: Lease) {
        val pending = PendingUiCleanup(stream = lease.target.stream, tasks = lease.taskController)
        synchronized(pendingCleanup) { pendingCleanup.add(pending) }
        val deadline = SystemClock.elapsedRealtime() + CLEANUP_MS
        try {
            pending.stream?.releasePower()
            pending.tasks?.release(handoffToMain = false) {
                if (SystemClock.elapsedRealtime() >= deadline) throw Rejected("timeout", "Unpublished target cleanup budget exhausted")
            }
        } catch (error: Exception) {
            pending.error = message(error)
        } finally {
            clean(pending, deadline)
        }
    }

    // Capture the existing owners before close invalidates its current lease. Each owner gets
    // one attempt for this command; the newly invalidated lease already has its initial attempt queued.
    fun cleanupRetry(): (Long) -> Unit {
        val existing = synchronized(pendingCleanup) { pendingCleanup.toList() }
        return { deadline ->
            existing.forEach { clean(it, deadline) }
        }
    }

    private fun clean(
        pending: PendingUiCleanup,
        deadline: Long,
    ) {
        var failure: Exception? = null

        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        if (pending.detachActive) {
            pending.connection = connectionCleanup
            platform?.signals?.close()
            platform = null
            automation = null
            connectionCleanup = null
            pending.detachActive = false
            pending.localPending = true
        }
        if (pending.localPending) {
            attempt {
                snapshots.close(null)
                visuals.clear()
                taskInvalidation = 0
                pending.localPending = false
            }
        }
        pending.connection?.close(deadline)
        if (pending.tasks?.isTaskTrackingStopped == true) pending.tasks = null
        val taskFailure = pending.tasks?.hasIncompleteTasks == true
        if (taskFailure) {
            failure = Rejected("taskReturn", "Tasks remain pending return; the work display is retained")
        } else if (!pending.authorizationEnded || pending.tasks == null) {
            attempt {
                pending.stream?.close(deadline)
                pending.stream = null
                pending.tasks?.close()
                pending.tasks = null
            }
        }
        pending.error = failure?.let { (listOf(it) + it.suppressed.toList()).joinToString("; ", transform = ::message) }
        synchronized(pendingCleanup) { pendingCleanup.removeAll { it.complete } }
    }

    private class PendingUiCleanup(
        @Volatile var detachActive: Boolean = false,
        @Volatile var stream: WorkDisplay? = null,
        @Volatile var connection: AutomationCleanup? = null,
        @Volatile var tasks: WorkTaskController? = null,
        val authorizationEnded: Boolean = false,
    ) {
        @Volatile var localPending = false

        @Volatile var error: String? = null

        val complete: Boolean get() = !detachActive && !localPending && stream == null && tasks == null && connection?.complete != false
        val failure: String?
            get() =
                listOfNotNull(
                    connection?.failure,
                    error,
                ).joinToString("; ").takeIf { it.isNotEmpty() }
    }

    fun workDisplayStatus(): JSONObject {
        // Capture identities in the same lock order used by lease invalidation.
        // Platform reads and controller waits happen after both locks are released.
        val owners =
            synchronized(sessions) {
                val lease = sessions.activeLease()
                synchronized(pendingCleanup) {
                    listOfNotNull(lease?.taskController?.let { WorkDisplayOwner(it, lease.target.stream, authorizationEnded = false) }) +
                        pendingCleanup.mapNotNull { pending ->
                            pending.tasks?.let { WorkDisplayOwner(it, pending.stream, pending.authorizationEnded) }
                        }
                }
            }
        val displays =
            owners.mapNotNull { owner ->
                // Capture completion first: a true value must precede the owner
                // read, so it cannot accompany a task list from before completion.
                val timing = if (owner.authorizationEnded) taskReturns.timing(owner.tasks.workDisplayId) else null
                val status: WorkTaskControllerStatus? = owner.tasks.readStatusAndProtectMainIfOpen()
                if (status == null) return@mapNotNull null
                status.toJson(authorizationEnded = owner.authorizationEnded).apply {
                    if (owner.authorizationEnded) {
                        timing?.let { capturedTiming ->
                            for (key in capturedTiming.keys()) put(key, capturedTiming.get(key))
                        }
                    }
                    put("display", owner.stream?.status())
                }
            }
        val protection = displays.map { it.getJSONObject("mainProtection") }
        val mode =
            when {
                protection.isEmpty() -> "inactive"
                protection.any { it.getString("mode") == "commandOnly" } -> "commandOnly"
                else -> "eventDriven"
            }
        val returned = protection.flatMap { it.getJSONArray("returned").objects() }
        val errors = protection.map { it.text("listenerError") }.filter { it.isNotEmpty() }
        return json(
            "workDisplays" to org.json.JSONArray(displays),
            "mainProtection" to
                json(
                    "mode" to mode,
                    "returned" to org.json.JSONArray(returned),
                    "listenerError" to errors.takeIf { it.isNotEmpty() }?.joinToString("; "),
                ),
        )
    }

    private data class WorkDisplayOwner(
        val tasks: WorkTaskController,
        val stream: WorkDisplay?,
        val authorizationEnded: Boolean,
    )

    private data class ExitTaskOwner(
        val controller: WorkTaskController,
        val releaseDisplay: (Long) -> Unit,
    )

    private companion object {
        const val CLEANUP_MS = 2000L
    }
}
