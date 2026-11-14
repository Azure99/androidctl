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
        val budget = UiBudget(deadline)
        val (lease, resource) = sessions.acquireUi(owner, command !in RpcMethods.UI_READ_ONLY)
        val run = UiRun(command, lease, args, budget)
        executor.execute {
            try {
                current(run)
                run.budget.reserveDelivery(snapshots.deliveryTree()?.size)
                sessions.requireCleanUi()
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

        if (command == "snapshot" && args.optBoolean("cached") && args.optBoolean("screenshot")) {
            throw Rejected("arguments", "Cached observations cannot request a new screenshot", argument = "cachedScreenshot")
        }
    private fun perform(run: UiRun) {
        if (run.command == "apps") {
            run.remember(system.apps())
            return
        }
        val result =
            when (run.command) {
                "snapshot" -> {
                    val tree = if (run.args.optBoolean("cached")) snapshots.cached() else capture(run)
                    if (run.args.has("renderRef") &&
                        tree.getJSONArray("nodes").objects().none { it.getString("ref") == run.args.getString("renderRef") }
                    ) {
                        throw Rejected("staleRef", "Ref is not in the current snapshot; run snapshot")
                    }
                    outcome("snapshot")
                }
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
            in RpcMethods.SYSTEM_ACTIONS -> system.perform(run)

    private fun finish(
        run: UiRun,
        result: JSONObject,
    ) {
        if (run.command != "screenshot") run.remember(result)
        val screenshot = run.command == "screenshot" || run.args.optBoolean("screenshot")
        if (screenshot) visuals.invalidate()
        val answer = copy(result)
        val capture = attachObservation(run, answer, screenshot)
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
    }

    private fun attachObservation(
        run: UiRun,
        answer: JSONObject,
        screenshot: Boolean,
    ): String? {
        val data = answer.getJSONObject("data")
        data.put("samples", run.samples)
        run.snapshotError?.let { data.put("snapshotError", it) }
        snapshots.tree?.let { tree ->
            data
                .put("snapshotCached", run.samples == 0)
                .put("snapshotSequence", tree.getLong("sequence"))
                .put("snapshotSampleMs", tree.getLong("finishedMs"))
                .put("snapshotAgeMs", (SystemClock.elapsedRealtime() - tree.getLong("finishedMs")).coerceAtLeast(0))
                .put("snapshotScope", copy(tree.getJSONObject("scope")))
                .put(
                    "snapshotBeforeAction",
                    run.command !in RpcMethods.UI_READ_ONLY && (!run.dispatchStarted || tree.getLong("sequence") == run.beforeSequence),
                )
        }
        var captureProblem: JSONObject? = null
        val capture =
            try {
                prepareCapture(run, screenshot)
            } catch (error: Exception) {
                val issue = problem(error)
                captureProblem = issue
                data.put("snapshotError", issue.getString("message")).put("snapshotProblem", issue)
                null
            }
        if (capture != null) {
            data.put("capture", capture)
            snapshots.notice()?.let { notice ->
                data.put("notice", listOf(data.text("notice"), notice).filter(String::isNotEmpty).joinToString("; "))
            }
        } else if (!data.has("snapshotError")) {
            data.put("snapshotError", "No current snapshot")
        }
        val missing = capture == null || run.snapshotError != null
        if (run.command == "snapshot" && missing && answer.getString("result") == Outcome.DONE) {
            answer.put("result", Outcome.FAILED).put("reason", data.optString("snapshotError", "Snapshot unavailable"))
            captureProblem?.let { answer.put("error", it) }
        }
        return capture
    }

    private fun prepareCapture(
        run: UiRun,
        screenshot: Boolean,
    ): String? {
        if (snapshots.tree == null) return null
        if (!sessions.isCurrent(run.lease)) return null
        val prepared = requireNotNull(snapshots.deliveryTree())
        return if (run.args.optBoolean("cached")) {
            delivery.cached(run.lease, prepared)
        } else {
            delivery.createCapture(run.lease, prepared, screenshot && run.budget.remaining() > 0)
        }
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
        while (true) {
            try {
                return collect(run, until)
            } catch (error: Rejected) {
                if (error.code != "scopeUnknown" || SystemClock.elapsedRealtime() >= until) throw error
                run.budget.pause(until)
                if (SystemClock.elapsedRealtime() >= until || run.budget.remaining() == 0L) throw error
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun collect(
        run: UiRun,
        until: Long,
        scope: JSONObject = run.args.optJSONObject("scope") ?: JSONObject(),
        windows: List<AccessibilityWindowInfo>? = null,
    ): JSONObject {
        try {
            var sampled = windows
            val collected =
                try {
                    if (SystemClock.elapsedRealtime() >= minOf(until, run.budget.deadline)) {
                        throw Rejected("snapshotBudget", "Snapshot budget exhausted")
                    }
                    current(run)
                    connect(run)
                    if (SystemClock.elapsedRealtime() >= until) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
                    sampled = sampled ?: requireNotNull(platform).windows()
                    TreeCollector(sampled, scope, run.budget, until)
                } catch (error: Exception) {
                    sampled?.forEach { it.recycle() }
                    throw error
                }
            var collector: TreeCollector? = collected
            val replacement =
                try {
                    collected
                        .collect()
                        .put("connection", generation)
                    val assembled = snapshots.assemble(collected)
                    sessions.withCurrentLease(run.lease) {
                        snapshots.install(assembled)
                        collector = null
                        delivery.clear()
                    }
                    assembled
                } catch (error: Exception) {
                    collector?.close()
                    throw error
                }
            run.samples++
            run.snapshotError = null
            if (replacement.changed) visuals.invalidate()
            run.budget.reserveDelivery(snapshots.deliveryTree()?.size)
            return replacement.tree
                .put("display", targetFacts(run))
        } catch (error: Exception) {
            run.snapshotError = message(error)
            visuals.invalidate()
            throw error
        }
    }

    @Suppress("DEPRECATION")
    fun postCapture(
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
