package com.rainng.androidctl

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.Context
import android.os.Build
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SuppressLint("PrivateApi", "SoonBlockedPrivateApi") // Shizuku worker accesses the platform automation backend.
internal class UiBackend(
    private val context: Context,
    private val sessions: Sessions,
    private val workerId: String,
    private val expiryTasks: (Context) -> List<LiveTaskFact> = { liveActivityTasks(it) {} },
) {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "androidctl-ui") }
    private var automation: UiAutomation? = null
    private var connectionCleanup: AutomationCleanup? = null
    private var platform: AccessibilityConnection? = null
    private var generation = 0
    val snapshots = UiSnapshot()
    val delivery = UiDelivery(sessions, workerId)
    val ownPackage: String = context.packageName
    val shellContext by lazy { context.createPackageContext("com.android.shell", 0) }
    val packages get() = shellContext.packageManager

    private val visuals = VisualInput(this, randomStart())
    val postAction = UiPostAction(this)
    private val actions = UiActions(this)
    private val publication = UiPublication(this, sessions, visuals)
    val targets = TargetManagement(this, sessions, executor)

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

    fun submitEnter(
        run: UiRun,
        data: JSONObject,
        pending: JSONObject,
        started: () -> Unit,
    ): JSONObject = system.key(run, KeyEvent.KEYCODE_ENTER, data, pending, started).put("command", "submit")

    fun deviceFacts(): JSONObject = deviceFacts(context)
    fun targetFacts(run: UiRun): JSONObject = deviceFacts(context, run.lease.target.displayId)

    fun targetInputReady(
        run: UiRun,
        allowSimpleLockSwipe: Boolean = false,
    ) {
        val main = deviceFacts()
        if (run.lease.target.kind == DisplayKind.VIRTUAL) {
            mainReadyForWorkDisplay(main)
            if (targetFacts(run).optInt("displayState", -1) != android.view.Display.STATE_ON) {
                throw Rejected("inputUnavailable", "Work display must be ON before target input")
            }
        } else {
            val simpleLock =
                allowSimpleLockSwipe &&
                    main.optBoolean("keyguardShowing") &&
                    !main.optBoolean("keyguardSecure", true) &&
                    !main.optBoolean("deviceLocked", true)
            inputReady(if (simpleLock) copy(main).put("keyguardShowing", false) else main)
        }
        current(run)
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
                current(run)
                sessions.requireCleanUi()
                if (run.command !in RpcMethods.UI_READ_ONLY) {
                    run.eventStart = platform?.signals?.cursor()
                    run.listenedBeforeStart = run.eventStart != null
                }
                if (run.publishesObservation()) {
                    run.budget.reserveDelivery(delivery.sizes(run.lease, snapshots.observation?.getLong("sequence")))
                }
                perform(run)
            } catch (error: Exception) {
                finish(run, run.failure(error))
                cleanupFailure?.let(run::recordCleanup)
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
        if (run.command == "apps") {
            run.remember(system.apps())
            return
        }
        val result =
            when (run.command) {
                "screenshot" -> {
                    capture(run)
                    outcome("screenshot")
                }
                "locate" -> actions.locate(run)
                "wait" -> waitUiCondition(this, run)
                "tap", "swipe" -> visuals.perform(run)
                "key" ->
                    if (run.args.has("ref")) {
                        val code = system.keyCode(run)
                        actions.key(run) { system.key(run, code) }
                    } else {
                        system.perform(run)
                    }
                else -> actions.act(run)
            }
        finish(run, result)
    }
            "snapshot" -> {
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
            in RpcMethods.SYSTEM_ACTIONS -> system.perform(run)

    private fun finish(
        run: UiRun,
        result: JSONObject,
    ) {
        if (run.command != "screenshot") run.remember(result)
        val screenshot = run.command == "screenshot" || run.args.optBoolean("screenshot")
        if (screenshot) visuals.invalidate()
        if (screenshot && run.budget.remaining() == 0L) answer.getJSONObject("data").put("imageError", "Request budget exhausted")
        if (run.command == "screenshot") {
            val imagePending = answer.getString("result") == Outcome.DONE
            if (imagePending) {
                run.remember(copy(answer).put("result", Outcome.FAILED).put("reason", "Screenshot did not complete within the budget"))
            }
            if (capture != null) {
                val failure = attachImage(run, capture)
                if (imagePending && failure != null) answer.put("result", Outcome.FAILED).put("reason", failure)
            } else if (imagePending) {
                answer.put("result", Outcome.FAILED).put("reason", "Screenshot unavailable within the budget")
            }
            run.remember(answer)
        } else {
            run.remember(answer)
            if (screenshot && capture != null) attachImage(run, capture)
        }
        if (!run.publishesObservation()) return
        val events = if (run.command == "screenshot" || run.args.optBoolean("cached")) null else recentEvents(run)
        publication.finish(run, result, events)
    }

                .put(
                    "snapshotBeforeAction",
                    run.command !in RpcMethods.UI_READ_ONLY && (!run.dispatchStarted || tree.getLong("sequence") == run.beforeSequence),
                )
    private fun recentEvents(run: UiRun): String =
        try {
            val signals = platform?.signals
            if (signals == null || (run.command !in RpcMethods.UI_READ_ONLY && run.eventStart == null)) {
                json("state" to "unavailable", "reason" to "notListening").toString()
            } else {
                signals.recentEvents(run.eventStart, run.command in RpcMethods.UI_READ_ONLY || run.listenedBeforeStart)
            }
    private fun attachImage(
        run: UiRun,
        capture: String,
    ): String? =
        try {
            val image = visuals.screenshot(run)
            delivery.image(run.lease, capture, image.first, image.second)
            null
        } catch (error: Exception) {
            val reason = message(error)
            if (sessions.isCurrent(run.lease)) delivery.imageFailed(run.lease, capture, reason)
            reason
        } catch (error: Rejected) {
            json("state" to "unavailable", "reason" to error.code).toString()
        }

    fun current(run: UiRun) {
        run.budget.check()
        sessions.requireCurrent(run.lease)
    }

    fun dispatch(
        run: UiRun,
        pending: JSONObject? = null,
    ) {
        current(run)
        if (!run.dispatchStarted) run.beforeSequence = snapshots.tree?.getLong("sequence")
        run.begin(pending)
        visuals.invalidate()
    }

    fun capture(
        run: UiRun,
        until: Long = run.budget.deadline,
    ): JSONObject {
        var failure: Rejected? = null
        while (run.budget.remaining(until) > 0) {
            var check: UiCheck? = null
            try {
                val sampled = actionAccess.sample(run, until, null, null)
                check = sampled.check
                return sampled.requireScope()
            } catch (error: Rejected) {
                if (error.code != "scopeUnknown") throw error
                failure = error
            }
            awaitNextCheck(run, check, until = until, afterSample = true)
        }
        failure?.let { throw it }
        val exhausted = Rejected("snapshotBudget", "Snapshot budget exhausted")
        run.snapshotError = message(exhausted)
        throw exhausted
    }

    fun sample(
        run: UiRun,
        until: Long = run.budget.deadline,
        before: JSONObject? = null,
        postActionWindow: PostActionWindow? = null,
    ): UiSample {
        try {
            if (replacement.changed) visuals.invalidate()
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
            sessions.withCurrentLease(run.lease) {
                snapshots.install(assembled, platform?.signals)
                delivery.clear()
            }
            run.recordSample(assembled.tree)
            return UiSample(assembled.tree, check)
        } catch (error: Exception) {
            run.snapshotError = message(error)
            visuals.invalidate()
            throw error
        }
    }

    @Suppress("DEPRECATION")
    fun postCapture(
    private fun prepareCollection(
        run: UiRun,
        deadline: CollectionDeadline,
        before: JSONObject?,
        postActionWindow: PostActionWindow?,
    ): Pair<TreeCollector, UiCheck> {
        var sampled: List<AccessibilityWindowInfo>? = null
        return try {
            if (run.budget.currentTime() >= deadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            current(run)
            connect(run)
            if (run.budget.currentTime() >= deadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            val connected = requireNotNull(platform)
            val check = connected.beginCheck(run.requestedWindow)
            sampled = connected.windows()
            val scope = collectionScope(run, before, sampled)
            val directory = windowDirectory(sampled, run.lease.target.displayId, run.budget).put("connection", generation)
            if (run.budget.currentTime() >= selectedDeadline.until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
            val collector =
                TreeCollector(
                    sampled,
                    scope,
                    run.budget,
                    ownPackage,
                    selectedDeadline,
                    connected.collection(run.budget, selectedDeadline.until),
                    directory,
                )
            collector to check
        } catch (error: Exception) {
            sampled?.forEach { it.recycle() }
            throw error
        }
    }

        run: UiRun,
        before: JSONObject?,
        until: Long,
    ): JSONObject {
        val requested = run.requestedWindow
        if (requested == null) return capture(run, until)
        current(run)
        connect(run)
        val windows = requireNotNull(platform).windows()
        var handedToCollect = false
        try {
            val ids = NodeFacts.defaultWindows(windows).map { it.id }
            // The same default-display inventory establishes absence and owns the following collector.
            val absent = windowAbsent(requested, before, run.dispatchStarted, generation, ids)
            if (absent) {
                run.absentWindow = requested
                snapshots.close()
                delivery.clear()
            }
            handedToCollect = true
            return if (absent) collect(run, until, JSONObject(), windows) else collect(run, until, windows = windows)
        } finally {
            if (!handedToCollect) windows.forEach { it.recycle() }
        }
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
        current(run)
        if (platform != null) return
        sessions.requireCleanUi()
        run.measure("uiConnectMs") { connectPlatform(run) }
    }

    private fun connectPlatform(run: UiRun) {
        val ui = registerAutomation(run.budget)
        try {
            current(run)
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
        delivery.clear()
        val pending = PendingUiCleanup(detachActive = true, stream = lease.target.stream)
        synchronized(pendingCleanup) { pendingCleanup.add(pending) }
        executor.execute {
            try {
                lease.expiry?.recordTasks(lease) { expiryTasks(shellContext) }
                clean(pending, SystemClock.elapsedRealtime() + CLEANUP_MS)
            }
        }
    }

    fun discardTarget(
        stream: WorkDisplay,
        deadline: Long,
    ) {
        val pending = PendingUiCleanup(stream = stream)
        synchronized(pendingCleanup) { pendingCleanup.add(pending) }
        clean(pending, deadline)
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
                if (failure == null) failure = error else failure.addSuppressed(error)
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
                pending.localPending = false
            }
        }
        pending.connection?.close(deadline)
        attempt {
            pending.stream?.close(deadline)
            pending.stream = null
        }
        pending.error = failure?.let { (listOf(it) + it.suppressed.toList()).joinToString("; ", transform = ::message) }
        synchronized(pendingCleanup) { pendingCleanup.removeAll { it.complete } }
    }

    private class PendingUiCleanup(
        @Volatile var detachActive: Boolean = false,
        @Volatile var stream: WorkDisplay? = null,
        @Volatile var connection: AutomationCleanup? = null,
    ) {
        @Volatile var localPending = false

        @Volatile var error: String? = null

        val complete: Boolean get() = !detachActive && !localPending && stream == null && connection?.complete != false
        val failure: String?
            get() =
                listOfNotNull(
                    connection?.failure,
                    error,
                ).joinToString("; ").takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val CLEANUP_MS = 2000L
    }
}
