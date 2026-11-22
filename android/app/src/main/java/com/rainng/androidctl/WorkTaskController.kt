package com.rainng.androidctl

import android.os.SystemClock
import org.json.JSONArray
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** The only writer of a work display's task history and outstanding returns. */
@Suppress("LargeClass") // Ownership, expected moves, protection and pending returns advance on this display's one serial owner.
internal class WorkTaskController(
    private val displayId: Int,
    private val platform: WorkTaskPlatform,
    initial: WorkTaskSnapshot,
    private val withCurrentLease: (Lease, () -> Unit) -> Unit,
    val originatingLeaseId: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val pause: () -> Unit = { Thread.sleep(REMOVAL_SAMPLE_MS) },
    private val event: (String, org.json.JSONObject) -> Unit = { _, _ -> },
    private val enqueueConfirmedReturnsIntoOlderControllers: (WorkTaskController, List<ControlledTaskResult>) -> Unit = { _, _ -> },
    private val restorePriorTerminalTaskVisibility: (BorrowedTaskVisibilityRequest) -> Unit = {},
) {
    private val queue =
        Executors.newSingleThreadExecutor { work ->
            Thread({
                try {
                    work.run()
                } finally {
                    event("taskControllerThreadEnding", json("displayId" to displayId, "atElapsedMs" to now()))
                }
            }, "androidctl-tasks-$displayId")
        }
    private val refreshQueued = AtomicBoolean()
    private val initialTaskIds = initial.recentTaskIds + initial.tasks.map { it.taskId }
    private val observedOnOtherDisplay = mutableSetOf<Int>()
    private val records = linkedMapOf<Int, ControlledTask>()
    private val expectedMoves = mutableMapOf<Int, ArrayDeque<Int>>()
    private val pendingTaskArrivals = mutableMapOf<Int, PendingTaskArrival>()
    private val protectionReports = mutableListOf<TaskProtectionReturn>()
    private val recentReturns = mutableMapOf<Int, MutableList<Long>>()
    private var departure: LiveTaskFact? = null
    private var repeatedProtection = false
    private var mainFrontTask: MainTaskFrontFact? = initial.focusedMainTask()
    private var last = initial.copy(mainFrontTask = mainFrontTask)
    private var selectedTaskId: Int? = null

    @Volatile private var listenerError: String? = null
    private var inspectionError: String? = null

    @Volatile private var listening = false
    private var closing = false

    @Volatile private var trackingStopped = false
    private var activeCommand: UiRun? = null
    private var invalidation = 0L
    private var inspectionDeadline = Long.MAX_VALUE

    @Volatile private var exit: TaskControllerExit? = null
    private val isExiting: Boolean get() = exit != null
    val workDisplayId: Int get() = displayId

    // Publish an immutable view for admission while the session lock is held.
    // Readers must not wait for this queue: task moves acquire that same lock.
    @Volatile private var publishedDisposition = TaskDisposition(displayId, tasks = emptyList())
    private var onTasksReturned: (() -> Unit)? = null

    val hasIncompleteTasks: Boolean get() = !publishedDisposition.complete
    val isTaskTrackingStopped: Boolean get() = trackingStopped

    fun enqueueCompletionAction(action: () -> Unit) {
        synchronized(queue) {
            if (queue.isShutdown) return
            queue.execute {
                if (isExiting) return@execute
                if (disposition().complete) action() else onTasksReturned = action
            }
        }
    }

    fun stopCompletedTaskTrackingAndAwait(
        deadline: Long,
        whenReturned: () -> Unit,
        onStopped: () -> Unit,
    ): Boolean =
        submitRuntimeAction(waitUntil = deadline, onCompleted = { result ->
            if (result.getOrNull() == true) onStopped()
        }) {
            if (!disposition().complete) {
                onTasksReturned = whenReturned
                return@submitRuntimeAction false
            }
            onTasksReturned = null
            try {
                closeOwnedQueue()
            } catch (error: Exception) {
                inspectionError = message(error)
            }
            true
        }

    init {
        serial {
            try {
                platform.startListening(::queueRefresh)
                listening = true
            } catch (error: Exception) {
                listenerError = message(error)
            }
        }
    }

    private fun queueRefresh() {
        if (!refreshQueued.compareAndSet(false, true)) return
        synchronized(queue) {
            if (queue.isShutdown) return
            queue.execute {
                refreshQueued.set(false)
                if (trackingStopped || isExiting) return@execute
                try {
                    inspectTasksAndProtectMain()
                    readMainTaskVisibilityAfterEvent()
                } catch (_: Exception) {
                    // The inspection records its failure before it reaches this callback.
                } finally {
                    publishDispositionAndNotifyCompletion()
                }
            }
        }
    }

    private fun readMainTaskVisibilityAfterEvent() {
        if (isExiting) return
        try {
            val live = platform.readLiveTasks()
            // A task sampled after crossing displays cannot supply negative
            // evidence about whether the user watched it before that crossing.
            val stillOnMain = live.filter { it.userId == 0 && it.displayId == 0 }.associateBy { it.taskId }
            last =
                last.copy(
                    tasks =
                        last.tasks.map { previous ->
                            if (previous.displayId != 0) {
                                previous
                            } else {
                                val current = stillOnMain[previous.taskId]
                                if (current == null) previous else previous.copy(visible = current.visible)
                            }
                        },
                )
        } catch (error: Exception) {
            event("taskVisibilityReadFailed", json("displayId" to displayId, "atElapsedMs" to now(), "error" to problem(error)))
        }
    }

    fun readTasksAndProtectMain(run: UiRun): List<LiveTaskFact> =
        serial {
            run.checkActive()
            val snapshot = inspectTasksAndProtectMain()
            run.checkActive()
            snapshot.tasks
        }

    /** Reuses the complete read admitted for this command without inspecting the platform again. */
    fun currentCommandTasks(run: UiRun): List<LiveTaskFact>? =
        serial {
            run.checkActive()
            if (activeCommand !== run || inspectionError != null) return@serial null
            last.tasks
        }

    /** Reads queue-owned departure facts without claiming the next command's report. */
    fun checkCommandTarget(run: UiRun): Long =
        serial {
            run.checkActive()
            if (activeCommand === run && run.command != "open" && run.command !in RpcMethods.UI_READ_ONLY) {
                val left = departure
                val selected = selectedTaskId?.let(records::get)
                if (left != null || selected?.requiresOpen == true) {
                    val task = left ?: checkNotNull(selected).fact
                    recordCommandDepartureFacts(run, task.taskId)
                    throw taskDepartureRejection(
                        task.taskId,
                        messageWhenAway = "The selected task left the work display; explicitly open the application before continuing",
                    )
                }
            }
            invalidation
        }

    /** Returns whether references from an earlier command must be invalidated. */
    fun beginCommand(run: UiRun): Boolean =
        serial {
            run.checkActive()
            activeCommand = run
            inspectTasksAndProtectMain()
            synchronized(run) {
                run.checkActive()
                if (repeatedProtection) {
                    repeatedProtection = false
                    attachReports(run)
                    throw Rejected("mainProtectionLimit", "A task was repeatedly pulled away from the user; stop and tell the user")
                }
                val left = departure
                val selected = selectedTaskId?.let(records::get)
                if (left != null || selected?.requiresOpen == true) {
                    val task = left ?: checkNotNull(selected).fact
                    recordCommandDepartureFacts(run, task.taskId)
                    departure = null
                    val mayReadExposedTask = selected?.requiresOpen != true && run.command in RpcMethods.UI_READ_ONLY
                    if (run.command != "open" && !mayReadExposedTask) {
                        throw taskDepartureRejection(
                            task.taskId,
                            messageWhenAway =
                                "Task ${task.taskId} left the work display; " +
                                    "explicitly open the application before continuing",
                        )
                    }
                    last.tasks.firstOrNull { it.userId == 0 && it.displayId == displayId }?.let {
                        run.taskReports?.put("exposedTaskId", it.taskId)
                    }
                    return@serial true
                }
                false
            }
        }

    private fun recordCommandDepartureFacts(
        run: UiRun,
        taskId: Int,
    ) {
        synchronized(run) {
            run.checkActive()
            run.taskReports =
                (run.taskReports ?: json())
                    .put("taskMovement", json("leftTaskIds" to JSONArray(listOf(taskId))))
                    .put("uiRefsInvalidated", true)
                    .put("taskResults", JSONArray(disposition().tasks.map { it.toJson() }))
        }
    }

    private fun taskDepartureRejection(
        taskId: Int,
        messageWhenAway: String,
    ): Rejected {
        val record = records[taskId]
        val message =
            if (record?.requiresOpen == true && record.result(displayId).destination == TaskDestination.ON_WORK_DISPLAY) {
                "Task $taskId left the work display unexpectedly and is on it again; " +
                    "it must be explicitly opened again before this session can use it."
            } else {
                messageWhenAway
            }
        return Rejected("taskLeftWorkDisplay", message)
    }

    fun endCommand(run: UiRun) =
        serial {
            try {
                run.checkActive()
                inspectTasksAndProtectMain()
                synchronized(run) {
                    run.checkActive()
                    attachReports(run)
                }
            } catch (error: Rejected) {
                if (error.code != "requestEnded" && error.code != "timeout") throw error
            } finally {
                if (activeCommand === run) activeCommand = null
            }
        }

    private fun attachReports(run: UiRun) {
        if (protectionReports.isEmpty() && listenerError == null) return
        run.taskReports = (run.taskReports ?: json()).put("mainProtection", protectionStatus().toJson())
        protectionReports.clear()
    }

    fun prepareOpen(
        run: UiRun,
        handler: ActivityInfoFact,
    ): TaskOpenResult? =
        serial {
            run.checkActive()
            var snapshot = inspectTasksAndProtectMain()
            synchronized(run) {
                run.checkActive()
                run.taskDeparturesBeforeOpen = records.mapValues { it.value.departures }
            }
            rejectWatchedPackage(snapshot, handler.packageName)
            if (!run.args.has("package")) return@serial null
            val candidate = matchingTask(snapshot, handler)
            if (candidate == null) {
                rejectKnownNonStandardLauncherTask(snapshot, handler)
                return@serial null
            }
            requireTaskEligibility(candidate, check = TaskEligibilityCheck.INITIAL_SELECTION)
            val previous = records[candidate.taskId]
            val reborrowed = previous?.requiresOpen == true
            if (candidate.displayId == displayId) {
                return@serial reuseWorkTaskWithCurrentLease(run, candidate, reborrowed = reborrowed)
            }
            if (candidate.displayId != 0) throw Rejected("taskOnOtherDisplay", "The launcher task is on another display")
            // Re-read immediately before the actual move. Neither the earlier lookup nor
            // queue admission authorizes a later move after the request has ended.
            snapshot = inspectTasksAndProtectMain()
            val current =
                snapshot.task(candidate.taskId) ?: throw Rejected("taskPreflightUnknown", "The launcher task changed before borrowing")
            requireTaskEligibility(current, check = TaskEligibilityCheck.BEFORE_BORROW)
            rejectWatchedPackage(snapshot, handler.packageName)
            if (snapshot.watching(current)) {
                throw Rejected("taskVisibleConflict", "The user is watching the selected launcher task on the main display")
            }
            borrowTaskWithCurrentLease(run, current, reborrowed)
            val borrowed = inspectTasksAndProtectMain().task(current.taskId)
            if (borrowed?.displayId !=
                displayId
            ) {
                throw Rejected("taskPreflightUnknown", "The original launcher task was not confirmed on the work display")
            }
            unhideBorrowedTaskWithCurrentLease(run, borrowed)
            val record = records.getValue(current.taskId)
            val authorizedDepartures = run.taskDeparturesBeforeOpen[current.taskId] ?: 0
            if (record.departures == authorizedDepartures) record.requiresOpen = false
            TaskOpenResult(
                taskId = current.taskId,
                userId = current.userId,
                borrowed = true,
                reborrowed = reborrowed,
                origin = record.origin,
                handledAs = record.handledAs,
            )
        }

    private fun reuseWorkTaskWithCurrentLease(
        run: UiRun,
        task: LiveTaskFact,
        reborrowed: Boolean,
    ): TaskOpenResult {
        unhideBorrowedTaskWithCurrentLease(run, task)
        val record = records.getValue(task.taskId)
        synchronized(run) {
            run.checkActive()
            record.requiresOpen = false
        }
        return TaskOpenResult(
            taskId = task.taskId,
            userId = task.userId,
            borrowed = false,
            reborrowed = reborrowed,
            origin = record.origin,
            handledAs = record.handledAs,
        )
    }

    private fun unhideBorrowedTaskWithCurrentLease(
        run: UiRun,
        task: LiveTaskFact,
    ) {
        try {
            val record = records.getValue(task.taskId)
            val pendingReceipt =
                outcome(
                    "open",
                    Outcome.UNKNOWN,
                    "Task visibility restoration pending; activity launch has not been sent",
                    json(
                        "taskAction" to
                            json(
                                "kind" to "reuse",
                                "taskId" to task.taskId,
                                "origin" to record.origin.wire,
                                "handledAs" to record.handledAs.wire,
                                "reborrowed" to record.requiresOpen,
                            ),
                    ),
                )
            val commitWithCurrentLease: (() -> Unit) -> Unit = { unhide ->
                synchronized(run) {
                    withCurrentLease(run.lease) {
                        run.checkActive()
                        if (isExiting) throw Rejected("stopping", "Worker exit superseded visibility restoration")
                        if (!run.dispatchStarted) run.begin(pendingReceipt)
                        unhide()
                    }
                }
            }
            platform.unhideBorrowedTaskIfOwned(task.taskId, displayId, commitWithCurrentLease)
            restorePriorTerminalTaskVisibility(
                BorrowedTaskVisibilityRequest(
                    identity = TaskIdentity(task.userId, task.taskId),
                    workDisplayId = displayId,
                    deadline = run.budget.deadline,
                    commitWithCurrentLease = commitWithCurrentLease,
                ),
            )
        } catch (error: Exception) {
            if (run.dispatchStarted) {
                run.remember(
                    run
                        .failure(error)
                        .put("reason", "Task borrowed or reused; visibility restoration failed and activity launch has not been sent")
                        .put("error", activityProblem(error)),
                )
            }
            throw error
        }
    }

    /** The old owner changes its own credential; borrowing does not settle its return facts. */
    fun restoreTerminalTaskVisibilityForBorrow(request: BorrowedTaskVisibilityRequest) {
        if (queue.isShutdown) return
        submitRuntimeAction(waitUntil = request.deadline) {
            if (now() >= request.deadline) throw Rejected("timeout", "Borrowed task visibility restoration budget exhausted")
            if (!trackingStopped) return@submitRuntimeAction
            val record: ControlledTask? = records[request.identity.taskId]
            if (record == null) return@submitRuntimeAction
            if (record.fact.userId != request.identity.userId || record.returnConfirmed) return@submitRuntimeAction
            platform.unhideBorrowedTaskIfOwned(
                taskId = request.identity.taskId,
                workDisplayId = request.workDisplayId,
            ) { unhide ->
                if (isExiting) throw Rejected("stopping", "Worker exit superseded visibility restoration")
                if (now() >= request.deadline) throw Rejected("timeout", "Borrowed task visibility restoration budget exhausted")
                request.commitWithCurrentLease(unhide)
            }
        }
    }

    private fun borrowTaskWithCurrentLease(
        run: UiRun,
        task: LiveTaskFact,
        reborrowed: Boolean,
    ) {
        moveTaskAndRegisterExpectedEvent(task.taskId, displayId) { move ->
            // Match target publication's lock order: request, then session.
            // Never hold the session lock while waiting for this queue.
            synchronized(run) {
                withCurrentLease(run.lease) {
                    run.checkActive()
                    run.taskDeparturesBeforeOpen = records.mapValues { it.value.departures }
                    run.begin(
                        outcome(
                            "open",
                            Outcome.UNKNOWN,
                            "Task borrow pending; activity launch has not been sent",
                            json(
                                "taskAction" to
                                    json(
                                        "kind" to "borrow",
                                        "taskId" to task.taskId,
                                        "origin" to (records[task.taskId]?.origin ?: TaskOrigin.BORROWED).wire,
                                        "handledAs" to "user",
                                        "reborrowed" to reborrowed,
                                    ),
                            ),
                        ),
                    )
                    move()
                }
            }
        }
    }

    fun recordLaunch(
        run: UiRun,
        handler: ActivityInfoFact,
    ) = serial {
        run.checkActive()
        val snapshot = inspectTasksAndProtectMain()
        synchronized(run) {
            run.checkActive()
            val landing =
                snapshot.tasks.firstOrNull {
                    it.userId == 0 &&
                        it.displayId == displayId &&
                        it.visible &&
                        it.topActivityInfo?.packageName == handler.packageName &&
                        handler.uid != null &&
                        it.topActivityInfo.uid == handler.uid
                }
            if (landing != null) {
                val record = records.getValue(landing.taskId)
                val authorizedDepartures = run.taskDeparturesBeforeOpen[landing.taskId] ?: 0
                if (record.departures == authorizedDepartures) record.requiresOpen = false
                selectedTaskId = landing.taskId
            }
        }
    }

    private fun rejectWatchedPackage(
        snapshot: WorkTaskSnapshot,
        packageName: String,
    ) {
        if (snapshot.tasks.any { it.userId == 0 && it.containsPackage(packageName) && snapshot.watching(it) }) {
            throw Rejected("taskVisibleConflict", "The user is watching $packageName on the main display")
        }
    }

    fun inspectProtectAndChooseTaskStart(
        run: UiRun,
        handler: ActivityInfoFact,
    ): TaskStartMode =
        serial {
            run.checkActive()
            if (handler.launchMode != android.content.pm.ActivityInfo.LAUNCH_MULTIPLE) return@serial TaskStartMode.ORDINARY
            if (handler.documentLaunchMode != android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_NONE) return@serial TaskStartMode.ORDINARY
            val snapshot = inspectTasksAndProtectMain()
            rejectWatchedPackage(snapshot, handler.packageName)
            if (matchingTask(snapshot, handler) != null) return@serial TaskStartMode.ORDINARY
            val sameApplication = snapshot.tasks.filter { it.userId == 0 && it.containsPackage(handler.packageName) }
            val agentTaskOnWork =
                sameApplication.any { task ->
                    task.displayId == displayId && records[task.taskId]?.handledAs == TaskOwner.AGENT
                }
            if (agentTaskOnWork) return@serial TaskStartMode.ORDINARY
            val userTask = sameApplication.any { task -> task.displayId != displayId || records[task.taskId]?.handledAs == TaskOwner.USER }
            return@serial if (userTask) TaskStartMode.SEPARATE else TaskStartMode.ORDINARY
        }

    private fun matchingTask(
        snapshot: WorkTaskSnapshot,
        handler: ActivityInfoFact,
    ): LiveTaskFact? {
        val eligible = snapshot.tasks.filter { it.userId == 0 && it.activityType == STANDARD_APP_ACTIVITY && !it.documentTask }
        val exact =
            eligible.firstOrNull {
                handler.actualComponent in listOf(it.realActivity, it.affinityIntentComponent)
            }
        if (exact != null) return exact
        val declaredAffinity = handler.taskAffinity ?: return null
        val uid = handler.uid ?: return null
        val affinity = "$uid:$declaredAffinity"
        return eligible.firstOrNull { it.rootAffinityKnown && it.rootAffinity == affinity }
    }

    private fun rejectKnownNonStandardLauncherTask(
        snapshot: WorkTaskSnapshot,
        handler: ActivityInfoFact,
    ) {
        val knownTarget: LiveTaskFact? =
            snapshot.tasks.firstOrNull { task ->
                task.userId == 0 &&
                    task.activityType != STANDARD_APP_ACTIVITY &&
                    !task.documentTask &&
                    handler.actualComponent in listOf(task.realActivity, task.affinityIntentComponent)
            }
        if (knownTarget == null) return
        requireTaskEligibility(knownTarget, check = TaskEligibilityCheck.INITIAL_SELECTION)
    }

    private fun inspectTasksAndProtectMain(): WorkTaskSnapshot {
        try {
            val snapshot = readPlatformSnapshot()
            val previous = last
            last = snapshot
            recordTaskLocationsAndProtectMain(snapshot, previous)
            inspectionError = null
            return last
        } catch (error: Exception) {
            inspectionError = message(error)
            throw error
        }
    }

    private fun recordTaskLocationsAndProtectMain(
        snapshot: WorkTaskSnapshot,
        previous: WorkTaskSnapshot,
    ) {
        val observedEvents = adoptTaskEvents(snapshot, previous)
        // Main-front callbacks take priority within this batch. Otherwise every
        // full read with one focused main task replaces the front fact, assuming
        // platform focus does not lag a delivered front callback.
        if (!observedEvents.mainFrontEventReceived) snapshot.focusedMainTask()?.let { mainFrontTask = it }
        last = snapshot.copy(mainFrontTask = mainFrontTask)
        val primaryUserTasks = snapshot.tasks.filter { it.userId == 0 }
        for (task in primaryUserTasks) {
            recordTaskLocationAndProtectMain(task, snapshot, previous, observedEvents)
        }
        for (record in records.values) {
            if (platform.wasRemoved(record.fact.taskId)) recordConfirmedRemoval(record)
        }
        selectedTaskId = last.tasks.firstOrNull { it.userId == 0 && it.displayId == displayId }?.taskId
    }

    private fun recordTaskLocationAndProtectMain(
        task: LiveTaskFact,
        snapshot: WorkTaskSnapshot,
        previous: WorkTaskSnapshot,
        observedEvents: ObservedTaskEvents,
    ) {
        val old = previous.task(task.taskId)
        val arrival = if (task.displayId == displayId) pendingTaskArrivals.remove(task.taskId) else null
        val expected =
            arrival?.expectedMove == true ||
                observedEvents.authorizedMoves[task.taskId] == task.displayId ||
                expectedMoves[task.taskId]?.peekLast() == task.displayId
        if (expected && !listening) expectedMoves.remove(task.taskId)
        if (task.displayId != displayId) {
            records[task.taskId]?.let { recordTaskOutsideWorkDisplay(it, task, old, expectedMove = expected) }
            return
        }
        recordTaskOnWorkDisplay(task, previousTask = old, expectedMove = expected)
        if (old != null && !expected) {
            protectUnexpectedMainTaskArrival(old, previous, snapshot, arrival)
        }
    }

    private fun protectUnexpectedMainTaskArrival(
        previousTask: LiveTaskFact,
        previous: WorkTaskSnapshot,
        snapshot: WorkTaskSnapshot,
        arrival: PendingTaskArrival?,
    ) {
        val frontBeforeArrival = if (arrival != null) arrival.mainFrontTask else previous.mainFrontTask
        val beforeArrival = previous.copy(mainFrontTask = frontBeforeArrival)
        val atArrival = snapshot.copy(mainFrontTask = beforeArrival.mainFrontTask)
        val protect = shouldProtectMainTask(previousTask, before = beforeArrival, current = atArrival)
        if (protect) protectMainTask(previousTask, beforeArrival)
    }

    private fun shouldProtectMainTask(
        task: LiveTaskFact,
        before: WorkTaskSnapshot,
        current: WorkTaskSnapshot,
    ): Boolean {
        if (!before.watching(task)) return false
        if (current.mainDisplayState != android.view.Display.STATE_ON) return false
        // Moving a page shown above the keyguard exposes the keyguard itself. That
        // change in occlusion must not discard the page's prior positive visibility.
        if (before.mainDisplayLockState is MainDisplayLockState.Locked) return true
        // An ordinary page may instead have become locked since the earlier sample.
        return current.watching(task)
    }

    private fun recordTaskOnWorkDisplay(
        task: LiveTaskFact,
        previousTask: LiveTaskFact?,
        expectedMove: Boolean,
    ) {
        val existing = records[task.taskId]
        if (existing != null) {
            existing.fact = task
            if (previousTask?.displayId == displayId) return
            existing.returnConfirmed = false
            existing.returnEvidence = null
            existing.destination = null
            return
        }
        val existedBeforeDisplay = task.taskId in initialTaskIds
        val observedElsewhere = task.taskId in observedOnOtherDisplay
        val arrivedFromAnotherDisplay = previousTask != null && previousTask.displayId != displayId
        val userTask = existedBeforeDisplay || observedElsewhere || arrivedFromAnotherDisplay
        val origin =
            when {
                expectedMove -> TaskOrigin.BORROWED
                userTask -> TaskOrigin.PULLED_IN
                !listening -> TaskOrigin.UNKNOWN
                else -> TaskOrigin.CREATED
            }
        val handledAs = if (origin == TaskOrigin.CREATED) TaskOwner.AGENT else TaskOwner.USER
        val appName =
            try {
                task.topActivityInfo?.packageName?.let(platform::applicationName)
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                null
            }
        records[task.taskId] = ControlledTask(task, origin, handledAs, appName)
    }

    private fun recordTaskOutsideWorkDisplay(
        record: ControlledTask,
        task: LiveTaskFact,
        previousTask: LiveTaskFact?,
        expectedMove: Boolean,
    ) {
        val positionChanged = record.fact.displayId != task.displayId
        record.fact = task
        record.handledAs = TaskOwner.USER
        val externalDeparture = previousTask?.displayId == displayId && !expectedMove
        if (externalDeparture && !closing && !record.requiresOpen) recordDeparture(record, task)
        if (task.displayId != 0) {
            record.destination = TaskDestination.OTHER_DISPLAY
            if (record.returnConfirmed || positionChanged) record.returnError = null
            record.returnConfirmed = false
            record.returnEvidence = null
            return
        }
        if (record.returnConfirmed) return
        if (task.visible && task.forcedHidden != true) {
            record.destination = TaskDestination.ON_MAIN
            record.returnConfirmed = true
            record.returnEvidence = TaskReturnEvidence.MOVED_OUTSIDE_PRODUCT
            record.returnError = null
        }
    }

    private fun recordConfirmedRemoval(record: ControlledTask) {
        pendingTaskArrivals.remove(record.fact.taskId)
        record.destination = TaskDestination.REMOVED
        record.returnEvidence = TaskReturnEvidence.REMOVED
        record.returnConfirmed = true
        record.returnError = null
    }

    private fun adoptTaskEvents(
        snapshot: WorkTaskSnapshot,
        previous: WorkTaskSnapshot,
    ): ObservedTaskEvents {
        val authorized = mutableMapOf<Int, Int>()
        var mainFrontEventReceived = false
        for (observed in platform.takeTaskEvents()) {
            when (observed) {
                is TaskMovedToFront -> {
                    if (adoptMainTaskFrontEvent(observed)) mainFrontEventReceived = true
                }
                is TaskDisplayChange -> adoptTaskDisplayChange(observed, snapshot, previous, authorized)
            }
        }
        return ObservedTaskEvents(
            authorizedMoves = authorized,
            mainFrontEventReceived = mainFrontEventReceived,
        )
    }

    private fun adoptMainTaskFrontEvent(observed: TaskMovedToFront): Boolean {
        if (observed.userId != 0 || observed.displayId != 0) return false
        mainFrontTask = MainTaskFrontFact(taskId = observed.taskId, activityType = observed.activityType)
        return true
    }

    private fun adoptTaskDisplayChange(
        change: TaskDisplayChange,
        snapshot: WorkTaskSnapshot,
        previous: WorkTaskSnapshot,
        authorizedMoves: MutableMap<Int, Int>,
    ) {
        if (change.displayId < 0) return
        val fact: LiveTaskFact? = snapshot.task(change.taskId) ?: previous.task(change.taskId) ?: records[change.taskId]?.fact
        if (fact == null) return
        val expected = acknowledgeExpectedDisplayChange(change)
        if (expected) {
            authorizedMoves[change.taskId] = change.displayId
        } else {
            authorizedMoves.remove(change.taskId)
        }
        if (change.displayId == displayId) {
            // A full read may have sampled the old display before this event
            // arrived. Keep its ordering facts until a work-position sample.
            pendingTaskArrivals[change.taskId] =
                PendingTaskArrival(
                    mainFrontTask = mainFrontTask,
                    expectedMove = expected,
                )
            val previousTask = records[change.taskId]?.fact ?: previous.task(change.taskId)
            recordTaskOnWorkDisplay(fact.copy(displayId = displayId), previousTask, expectedMove = expected)
        } else {
            recordTaskDisplayDeparture(change, fact, expectedMove = expected)
        }
    }

    private data class PendingTaskArrival(
        val mainFrontTask: MainTaskFrontFact?,
        val expectedMove: Boolean,
    )

    private data class ObservedTaskEvents(
        val authorizedMoves: Map<Int, Int>,
        val mainFrontEventReceived: Boolean,
    )

    private fun recordTaskDisplayDeparture(
        change: TaskDisplayChange,
        identity: LiveTaskFact,
        expectedMove: Boolean,
    ) {
        pendingTaskArrivals.remove(change.taskId)
        observedOnOtherDisplay.add(change.taskId)
        val record: ControlledTask? = records[change.taskId]
        if (record == null) return
        record.handledAs = TaskOwner.USER
        val eventPosition = identity.copy(displayId = change.displayId)
        if (!expectedMove && record.fact.displayId == displayId && !closing) recordDeparture(record, eventPosition)
        // The callback gives a position, not a visibility sample at that position.
        record.fact = eventPosition
    }

    private fun acknowledgeExpectedDisplayChange(change: TaskDisplayChange): Boolean {
        val pending: ArrayDeque<Int>? = expectedMoves[change.taskId]
        if (pending == null) return false
        if (pending.peekFirst() != change.displayId) return false
        pending.removeFirst()
        if (pending.isEmpty()) expectedMoves.remove(change.taskId)
        return true
    }

    private fun recordDeparture(
        record: ControlledTask,
        task: LiveTaskFact,
    ) {
        record.departures++
        record.requiresOpen = true
        record.returnConfirmed = false
        record.returnEvidence = null
        record.destination = null
        if (selectedTaskId == task.taskId) departure = task
        invalidation++
    }

    private fun moveTaskAndRegisterExpectedEvent(
        taskId: Int,
        destination: Int,
        commit: (() -> Unit) -> Unit,
    ) {
        recordExitPlatformCall("move", taskId) {
            platform.move(taskId, destination) { move ->
                commit {
                    expectedMoves.getOrPut(taskId) { ArrayDeque() }.addLast(destination)
                    move()
                }
            }
        }
    }

    private fun protectMainTask(
        task: LiveTaskFact,
        before: WorkTaskSnapshot,
    ) {
        if (isExiting) return
        val record = records.getValue(task.taskId)
        record.handledAs = TaskOwner.USER
        record.requiresOpen = true
        record.departures++
        invalidation++
        val mainBefore = before.tasks.filter { it.displayId == 0 && it.windowingMode != PINNED_APP_WINDOW }
        val index = mainBefore.indexOfFirst { it.taskId == task.taskId }
        val underneath = mainBefore.getOrNull(index + 1)
        val returnSnapshot =
            returnTask(record, current = {}) {
                readPlacementForMainProtection(task, underneath)
            }
        if (returnSnapshot != null) last = returnSnapshot.copy(mainFrontTask = last.mainFrontTask)
        if (record.fact.displayId == 0 &&
            record.destination != TaskDestination.MAIN_STILL_HIDDEN
        ) {
            record.destination = TaskDestination.ON_MAIN
        }
        protectionReports.add(TaskProtectionReturn(record.result(displayId), protectionTiming()))
        val timestamps = recentReturns.getOrPut(task.taskId) { mutableListOf() }
        val instant = now()
        timestamps.removeAll { instant - it > REPEATED_RETURN_WINDOW_MS }
        timestamps.add(instant)
        if (timestamps.size > REPEATED_RETURN_LIMIT) repeatedProtection = true
    }

    private fun readPlacementForMainProtection(
        task: LiveTaskFact,
        underneath: LiveTaskFact?,
    ): TaskPlacement {
        val mainTasks = platform.readLiveTasks().filter { it.displayId == 0 }
        val mainNow =
            mainTasks.firstOrNull { it.taskId != task.taskId && it.windowingMode != PINNED_APP_WINDOW }
        return if (mainNow?.activityType == HOME_ACTIVITY || underneath != null && mainNow?.taskId == underneath.taskId) {
            TaskPlacement.TOP
        } else {
            TaskPlacement.BOTTOM
        }
    }

    fun release(
        handoffToMain: Boolean,
        deadline: Long = Long.MAX_VALUE,
        onSubmitted: ((Future<TaskDisposition>) -> Unit)? = null,
        current: () -> Unit,
    ): TaskDisposition =
        submitRuntimeAction(waitUntil = deadline, onSubmitted = onSubmitted) {
            inspectWithin(deadline) {
                val continuing = {
                    if (isExiting) throw Rejected("stopping", "Worker exit superseded task return")
                    current()
                }
                continuing()
                val snapshot = inspectTasksAndProtectMain()
                continuing()
                // These placements belong to an earlier return. Only this close's new
                // ordering operations may report mainTop or mainBottom in its receipt.
                for (record in records.values) {
                    if (snapshot.task(record.fact.taskId)?.displayId != 0) continue
                    when (record.destination) {
                        TaskDestination.MAIN_TOP, TaskDestination.MAIN_BOTTOM -> record.destination = TaskDestination.ON_MAIN
                        else -> Unit
                    }
                }
                if (records.values.all { it.returnConfirmed }) return@inspectWithin disposition()
                closing = true
                try {
                    val top = if (handoffToMain) snapshot.tasks.firstOrNull { it.userId == 0 && it.displayId == displayId } else null
                    top?.let { records.getValue(it.taskId).handledAs = TaskOwner.USER }
                    returnUsersThenRemoveAgents(top?.taskId, continuing)
                } finally {
                    closing = false
                }
            }
        }

    private fun returnUsersThenRemoveAgents(
        topTaskId: Int?,
        current: () -> Unit,
    ): TaskDisposition {
        val initialUserTasks = records.values.filter { it.handledAs == TaskOwner.USER && !it.returnConfirmed }
        for (record in initialUserTasks) {
            if (isExiting) return disposition()
            val placement = if (record.fact.taskId == topTaskId) TaskPlacement.TOP else TaskPlacement.BOTTOM
            returnTask(record, current = current) { placement }
        }
        for (record in records.values.filter { it.handledAs == TaskOwner.AGENT }) {
            if (isExiting) return disposition()
            removeAgentTask(record, current)
        }
        // Reuse this attempt's selected batch: only tasks newly owned by the user
        // during removal handling receive the extra return, not failed first returns.
        val additionalUserTasks =
            records.values.filter { it.handledAs == TaskOwner.USER && !it.returnConfirmed && it !in initialUserTasks }
        for (record in additionalUserTasks) {
            if (isExiting) return disposition()
            val placement = if (record.fact.taskId == topTaskId) TaskPlacement.TOP else TaskPlacement.BOTTOM
            returnTask(record, current = current) { placement }
        }
        return disposition()
    }

    private fun removeAgentTask(
        record: ControlledTask,
        current: () -> Unit,
        operation: TaskReturnOperation = TaskReturnOperation.NORMAL,
    ): TaskBeforeTerminal? {
        if (record.handledAs != TaskOwner.AGENT || record.destination == TaskDestination.REMOVED) return null
        val taskId = record.fact.taskId
        var handlingBeforeRemoval: TaskBeforeTerminal? = null
        try {
            current()
            val present = inspectTasksAndProtectMain().task(taskId)
            if (record.handledAs != TaskOwner.AGENT || record.destination == TaskDestination.REMOVED) return null
            if (present?.displayId != displayId) {
                record.returnError = TaskReturnFailure(Rejected("taskReturn", "Agent task location is unknown; removal was not confirmed"))
                return null
            }
            current()
            handlingBeforeRemoval = TaskBeforeTerminal(displayId = record.fact.displayId, handledAs = record.handledAs)
            if (!recordExitPlatformCall("remove", taskId) { platform.remove(taskId, operation) }) {
                throw Rejected("taskReturn", "The platform refused to remove task $taskId")
            }
            event("taskRemovalWaitStarted", json("displayId" to displayId, "taskId" to taskId))
            try {
                if (operation == TaskReturnOperation.NORMAL) {
                    inspectUntilAgentRemovedOrUserOwned(agentTask = record, checkAttemptMayContinue = current)
                }
            } finally {
                event("taskRemovalWaitEnded", json("displayId" to displayId, "taskId" to taskId))
            }
            if (platform.wasRemoved(taskId)) {
                recordConfirmedRemoval(record)
            } else if (record.handledAs != TaskOwner.AGENT) {
                return handlingBeforeRemoval
            } else {
                throw Rejected("taskReturn", "Task removal was requested but not confirmed")
            }
        } catch (error: Exception) {
            if (operation != TaskReturnOperation.NORMAL && (error as? Rejected)?.code == "stopping") throw error
            record.returnError = TaskReturnFailure(error)
        }
        return handlingBeforeRemoval
    }

    private fun inspectUntilAgentRemovedOrUserOwned(
        agentTask: ControlledTask,
        checkAttemptMayContinue: () -> Unit,
    ) {
        while (!platform.wasRemoved(agentTask.fact.taskId) && agentTask.handledAs == TaskOwner.AGENT) {
            checkAttemptMayContinue()
            pause()
            // The Binder callback records removal before queuing reconciliation.
            inspectTasksAndProtectMain()
        }
    }

    private fun returnTask(
        record: ControlledTask,
        current: () -> Unit,
        operation: TaskReturnOperation = TaskReturnOperation.NORMAL,
        choosePlacement: () -> TaskPlacement,
    ): WorkTaskSnapshot? {
        record.returnConfirmed = false
        record.returnEvidence = null
        var latestSnapshot: WorkTaskSnapshot? = null
        try {
            current()
            val snapshot = readPlatformSnapshot()
            latestSnapshot = snapshot
            val destination = moveTaskToMainUsingSnapshot(record, snapshot, choosePlacement, current, operation)
            if (destination != null) {
                val confirmation = readPlatformSnapshot()
                latestSnapshot = confirmation
                recordTaskReturnConfirmation(record, destination, confirmation)
            }
            if (record.returnConfirmed) record.returnError = null
        } catch (error: Exception) {
            val failureSnapshot = readAndRecordFailedReturnLocation(record, error)
            if (failureSnapshot != null) latestSnapshot = failureSnapshot
        }
        return latestSnapshot
    }

    private fun moveTaskToMainUsingSnapshot(
        record: ControlledTask,
        snapshot: WorkTaskSnapshot,
        choosePlacement: () -> TaskPlacement,
        current: () -> Unit,
        operation: TaskReturnOperation,
    ): TaskDestination? {
        val taskId = record.fact.taskId
        val task = snapshot.task(taskId)
        if (platform.wasRemoved(taskId)) {
            recordConfirmedRemoval(record)
            return null
        }
        if (task == null) throw Rejected("taskReturn", "Task $taskId was not found; removal is not confirmed")
        if (task.displayId == 0 && task.visible && task.forcedHidden != true) {
            record.fact = task
            record.destination = TaskDestination.ON_MAIN
            record.returnEvidence = TaskReturnEvidence.MOVED_OUTSIDE_PRODUCT
            record.returnConfirmed = true
            record.returnError = null
            return null
        }
        return moveTaskToMainAndUnhide(record, task, choosePlacement, current, operation)
    }

    private fun moveTaskToMainAndUnhide(
        record: ControlledTask,
        task: LiveTaskFact,
        choosePlacement: () -> TaskPlacement,
        current: () -> Unit,
        operation: TaskReturnOperation,
    ): TaskDestination {
        val taskId = task.taskId
        record.fact = task
        current()
        return when (task.displayId) {
            displayId -> {
                recordExitPlatformCall("hide", taskId) { platform.hide(taskId) }
                moveTaskAndRegisterExpectedEvent(taskId, 0) { move -> move() }
                // Protection reads the main task order while this task is still hidden.
                val placement = choosePlacement()
                recordExitPlatformCall("reorderAndUnhide", taskId) { platform.reorderAndUnhide(taskId, placement, operation) }
                if (placement == TaskPlacement.TOP) TaskDestination.MAIN_TOP else TaskDestination.MAIN_BOTTOM
            }
            0 -> {
                recordExitPlatformCall("reorderAndUnhide", taskId) { platform.reorderAndUnhide(taskId, null, operation) }
                TaskDestination.ON_MAIN
            }
            else -> throw Rejected("taskReturn", "Task $taskId is on display ${task.displayId}; it was not moved")
        }
    }

    private fun recordTaskReturnConfirmation(
        record: ControlledTask,
        arrangedDestination: TaskDestination,
        snapshot: WorkTaskSnapshot,
    ) {
        val taskId = record.fact.taskId
        val result = visibilityResultAfterUnhide(record.result(displayId), snapshot.task(taskId), platform.wasRemoved(taskId))
        record.applyResult(result)
        if (record.returnConfirmed && record.destination != TaskDestination.REMOVED) record.destination = arrangedDestination
    }

    private fun readAndRecordFailedReturnLocation(
        record: ControlledTask,
        error: Exception,
    ): WorkTaskSnapshot? {
        val taskId = record.fact.taskId
        record.returnError = TaskReturnFailure(error)
        val snapshot: WorkTaskSnapshot? =
            try {
                readPlatformSnapshot()
            } catch (inspection: Exception) {
                record.returnError = TaskReturnFailure(error, locationError = inspection)
                null
            }
        val located = snapshot?.task(taskId)
        if (located == null) {
            record.destination = TaskDestination.UNKNOWN
            return snapshot
        }
        record.fact = located
        record.destination =
            when {
                located.displayId == 0 && located.forcedHidden == true -> TaskDestination.MAIN_STILL_HIDDEN
                located.displayId == 0 -> TaskDestination.ON_MAIN
                located.displayId == displayId -> TaskDestination.ON_WORK_DISPLAY
                else -> TaskDestination.OTHER_DISPLAY
            }
        return snapshot
    }

    /** A settled controller with stopped task tracking is omitted instead of submitting to its stopped queue. */
    fun readStatusAndProtectMainIfOpen(): WorkTaskControllerStatus? {
        val read =
            synchronized(queue) {
                if (queue.isShutdown) return null
                queue.submit(
                    Callable {
                        if (trackingStopped) return@Callable null
                        if (isExiting) return@Callable WorkTaskControllerStatus(disposition(), protectionStatus())
                        try {
                            inspectTasksAndProtectMain()
                        } catch (_: Exception) {
                            // The inspection records its failure for this status result.
                        } finally {
                            publishDispositionAndNotifyCompletion()
                        }
                        WorkTaskControllerStatus(disposition(), protectionStatus())
                    },
                )
            }
        return await(read)
    }

    private fun disposition(): TaskDisposition =
        TaskDisposition(
            displayId = displayId,
            tasks = records.values.map { it.result(displayId) },
            inspectionError = inspectionError,
        )

    private fun protectionStatus(): TaskProtectionStatus = TaskProtectionStatus(listening, listenerError, protectionReports.toList())

    private fun protectionTiming(): String {
        val command = activeCommand ?: return "betweenCommands"
        return try {
            command.checkActive()
            "duringCommand"
        } catch (_: Rejected) {
            "betweenCommands"
        }
    }

    fun close() {
        if (queue.isShutdown) return
        serial { closeOwnedQueue() }
    }

    private fun closeOwnedQueue() {
        try {
            stopTaskTrackingAndAttemptListenerUnregistration()
        } finally {
            shutdownQueue()
        }
    }

    private fun stopTaskTrackingAndAttemptListenerUnregistration() {
        try {
            if (listening) {
                platform.stopListening()
                event("taskListenerUnregistered", json("displayId" to displayId, "atElapsedMs" to now(), "success" to true))
            }
        } catch (error: Exception) {
            listenerError = message(error)
            event(
                "taskListenerUnregistered",
                json(
                    "displayId" to displayId,
                    "atElapsedMs" to now(),
                    "success" to false,
                    "error" to problem(error),
                ),
            )
        } finally {
            listening = false
            trackingStopped = true
        }
    }

    private fun shutdownQueue() {
        synchronized(queue) { queue.shutdown() }
        event("taskControllerQueueClosed", json("displayId" to displayId, "atElapsedMs" to now()))
    }

    private fun readPlatformSnapshot(): WorkTaskSnapshot =
        recordExitPlatformCall("read", null) {
            platform.readBefore(minOf(inspectionDeadline, exit?.deadline ?: Long.MAX_VALUE))
        }

    private fun <T> recordExitPlatformCall(
        operation: String,
        taskId: Int?,
        action: () -> T,
    ): T {
        if (!isExiting) return action()
        val data = json("displayId" to displayId, "taskId" to taskId, "operation" to operation)
        event("exitOperationStarted", data)
        try {
            return action()
        } finally {
            event("exitOperationEnded", data)
        }
    }

    private fun <T> inspectWithin(
        deadline: Long,
        action: () -> T,
    ): T {
        val previous = inspectionDeadline
        inspectionDeadline = deadline
        try {
            return action()
        } finally {
            inspectionDeadline = previous
        }
    }

    fun beginExit(deadline: Long) {
        exit = TaskControllerExit(deadline)
    }

    fun interruptInspectionForExit() {
        platform.interruptInspectionForExit()
    }

    fun publishedTaskResults(): List<ControlledTaskResult> = publishedDisposition.tasks

    fun mainProtectionRegistrationResult(): TaskProtectionStatus =
        TaskProtectionStatus(listening = listening, listenerError = listenerError, returned = emptyList())

    fun removeAgentsUnhideTasksReleaseDisplayAndStopTracking(
        deadline: Long,
        releaseDisplay: (Long) -> Unit,
        current: () -> Unit,
        onCompleted: (TaskTerminalResult) -> Unit,
    ): TaskTerminalResult =
        submitRuntimeAction(waitUntil = deadline, onCompleted = { result -> result.onSuccess(onCompleted) }) {
            inspectWithin(deadline) {
                onTasksReturned = null
                event("taskReturnTerminalStarted", json("displayId" to displayId, "atElapsedMs" to now()))
                try {
                    current()
                    inspectTasksAndProtectMain()
                } catch (error: Exception) {
                    if ((error as? Rejected)?.code == "stopping") throw error
                    inspectionError = message(error)
                }
                closing = true
                val before = mutableMapOf<Int, TaskBeforeTerminal>()
                for (record in records.values.filter { it.handledAs == TaskOwner.AGENT && !it.returnConfirmed }) {
                    val handling = removeAgentTask(record, current, TaskReturnOperation.TERMINAL)
                    if (handling != null) before[record.fact.taskId] = handling
                }
                // Keep the role selected for an actual removal even when a later
                // task's inspection observes it on main. Include newly discovered
                // and already confirmed tasks before choosing visibility handling.
                for (record in records.values) {
                    before.putIfAbsent(
                        record.fact.taskId,
                        TaskBeforeTerminal(displayId = record.fact.displayId, handledAs = record.handledAs),
                    )
                }
                val unhidden = unhidePendingTasks(TaskReturnOperation.TERMINAL, current)
                try {
                    releaseDisplay(deadline)
                } catch (error: Exception) {
                    if ((error as? Rejected)?.code == "stopping") throw error
                    inspectionError = message(error)
                }
                observeTerminalTaskReturns(deadline, unhidden, current)
                if (isExiting) throw Rejected("stopping", "Worker exit superseded terminal closure")
                stopTaskTrackingAndAttemptListenerUnregistration()
                if (records.values.all { it.returnConfirmed }) shutdownQueue()
                TaskTerminalResult(displayId = displayId, beforeTasks = before.toMap(), controller = this)
            }
        }

    private fun unhidePendingTasks(
        operation: TaskReturnOperation,
        current: () -> Unit,
        selected: TaskExitSelection = TaskExitSelection.AllTasks,
    ): Set<Int> {
        val unhidden = mutableSetOf<Int>()
        for (record in records.values.filter { !it.returnConfirmed }) {
            if (!selected.includes(record.result(displayId).identity)) continue
            try {
                current()
                recordExitPlatformCall("reorderAndUnhide", record.fact.taskId) {
                    platform.reorderAndUnhide(record.fact.taskId, null, operation)
                }
                unhidden.add(record.fact.taskId)
            } catch (error: Exception) {
                if ((error as? Rejected)?.code == "stopping") throw error
                record.returnError = TaskReturnFailure(error)
            }
        }
        return unhidden
    }

    fun unhideTerminalResidualsAndReadVisibility(
        deadline: Long,
        current: () -> Unit,
    ) = submitRuntimeAction(waitUntil = deadline) {
        inspectWithin(deadline) {
            for (record in records.values.filter { !it.returnConfirmed }) {
                current()
                unhideTaskAndRecordVisibility(record, TaskReturnOperation.RECOVERY, current)
                publishDispositionAndNotifyCompletion()
            }
            if (records.values.all { it.returnConfirmed }) shutdownQueue()
        }
    }

    private fun unhideTaskAndRecordVisibility(
        record: ControlledTask,
        operation: TaskReturnOperation,
        current: () -> Unit,
    ) {
        val selected = TaskExitSelection.UnconfirmedResiduals(setOf(record.result(displayId).identity))
        val unhidden = unhidePendingTasks(operation, current, selected)
        val snapshot =
            try {
                readPlatformSnapshot()
            } catch (error: Exception) {
                record.returnError = TaskReturnFailure(error)
                null
            }
        recordVisibilityResults(snapshot, unhidden, selected)
    }

    fun writeConfirmedReturnsAndAwait(
        deadline: Long,
        confirmed: List<ControlledTaskResult>,
    ) {
        if (confirmed.isEmpty() || queue.isShutdown) return
        val applicable =
            confirmed.filter { returned ->
                publishedDisposition.tasks.any { !it.returnConfirmed && it.identity == returned.identity }
            }
        if (applicable.isEmpty()) return
        submitRuntimeAction(waitUntil = deadline) {
            for (record in records.values.filter { !it.returnConfirmed }) {
                val returned: ControlledTaskResult? =
                    applicable.firstOrNull { it.identity == record.result(displayId).identity }
                if (returned != null) record.applyResult(returned)
            }
            if (trackingStopped && records.values.all { it.returnConfirmed }) shutdownQueue()
        }
    }

    private fun observeTerminalTaskReturns(
        deadline: Long,
        unhidden: Set<Int>,
        current: () -> Unit,
    ) {
        while (true) {
            if (isExiting) throw Rejected("stopping", "Worker exit superseded terminal confirmation")
            if (now() >= deadline) return
            val snapshot =
                try {
                    current()
                    readPlatformSnapshot()
                } catch (error: Exception) {
                    if (isExiting || (error as? Rejected)?.code == "stopping") throw error
                    inspectionError = message(error)
                    null
                }
            if (snapshot != null) inspectionError = null
            recordVisibilityResults(snapshot, unhidden)
            publishDispositionAndNotifyCompletion()
            if (snapshot == null || disposition().complete || deadline - now() < REMOVAL_SAMPLE_MS) return
            pause()
        }
    }

    private fun recordVisibilityResults(
        snapshot: WorkTaskSnapshot?,
        unhidden: Set<Int>,
        selected: TaskExitSelection = TaskExitSelection.AllTasks,
    ) {
        for (record in records.values.filter { !it.returnConfirmed }) {
            if (!selected.includes(record.result(displayId).identity)) continue
            val result =
                visibilityResultAfterUnhide(
                    record.result(displayId),
                    snapshot?.task(record.fact.taskId),
                    platform.wasRemoved(record.fact.taskId),
                    unhideReturned = record.fact.taskId in unhidden,
                )
            record.applyResult(result)
        }
    }

    fun returnBeforeExitPhase(
        phase: TaskExitPhase,
        deadline: Long,
        ownsTask: (TaskIdentity) -> Boolean,
    ): TaskDisposition {
        if (queue.isShutdown) return publishedDisposition
        event("exitControllerSubmitted", json("displayId" to displayId, "phase" to phase.wire, "atElapsedMs" to now()))
        return submitOwnedAction(waitUntil = deadline) {
            inspectWithin(deadline) {
                closing = true
                onTasksReturned = null
                val current = {
                    if (now() >= deadline) throw Rejected("timeout", "Worker exit return budget exhausted")
                }
                event("exitControllerAcquired", json("displayId" to displayId, "phase" to phase.wire, "atElapsedMs" to now()))
                if (!trackingStopped && phase == TaskExitPhase.MAIN_HIDDEN) {
                    try {
                        current()
                        inspectTasksAndProtectMain()
                    } catch (error: Exception) {
                        inspectionError = message(error)
                    }
                    publishDispositionAndNotifyCompletion()
                }
                val pending =
                    records.values.filter { record ->
                        if (record.returnConfirmed || !ownsTask(record.result(displayId).identity)) return@filter false
                        record.belongsToExitPhase(phase)
                    }
                if (!trackingStopped && phase != TaskExitPhase.AGENT_TASKS) {
                    returnExitTasksAndPublishConfirmations(pending, current)
                } else {
                    for (record in pending) {
                        current()
                        if (trackingStopped) {
                            unhideTaskAndRecordVisibility(record, TaskReturnOperation.EXIT, current)
                        } else {
                            removeAgentTask(record, current, TaskReturnOperation.EXIT)
                        }
                        publishDispositionAndNotifyCompletion()
                    }
                }
                if (phase == TaskExitPhase.AGENT_TASKS && !trackingStopped) {
                    val selected =
                        records.values
                            .map { it.result(displayId).identity }
                            .filter(ownsTask)
                            .toSet()
                    unhidePendingTasks(TaskReturnOperation.EXIT, current, TaskExitSelection.UnconfirmedResiduals(selected))
                }
                disposition()
            }
        }
    }

    private fun returnExitTasksAndPublishConfirmations(
        tasks: List<ControlledTask>,
        current: () -> Unit,
    ) {
        var pendingConfirmation: PendingTaskReturnConfirmation? = null
        for (record in tasks) {
            current()
            val snapshot =
                try {
                    readPlatformSnapshot()
                } catch (error: Exception) {
                    val previousReturn = pendingConfirmation
                    if (previousReturn == null) {
                        record.returnConfirmed = false
                        record.returnEvidence = null
                        readAndRecordFailedReturnLocation(record, error)
                    } else {
                        // The shared read first confirms the previous return.
                        // Failure there leaves this task its own first preflight.
                        readAndRecordFailedReturnLocation(previousReturn.record, error)
                        publishDispositionAndNotifyCompletion()
                        returnTask(record, current, TaskReturnOperation.EXIT) { TaskPlacement.BOTTOM }
                    }
                    pendingConfirmation = null
                    publishDispositionAndNotifyCompletion()
                    continue
                }
            // Confirm and publish the preceding task before checking or mutating
            // this one, including when this task is missing or already removed.
            pendingConfirmation?.let { recordTaskReturnConfirmation(it.record, it.destination, snapshot) }
            pendingConfirmation = null
            publishDispositionAndNotifyCompletion()
            record.returnConfirmed = false
            record.returnEvidence = null
            try {
                val destination =
                    moveTaskToMainUsingSnapshot(record, snapshot, { TaskPlacement.BOTTOM }, current, TaskReturnOperation.EXIT)
                if (destination != null) pendingConfirmation = PendingTaskReturnConfirmation(record, destination)
            } catch (error: Exception) {
                readAndRecordFailedReturnLocation(record, error)
            }
            publishDispositionAndNotifyCompletion()
        }
        val finalConfirmation = pendingConfirmation ?: return
        try {
            current()
            val snapshot = readPlatformSnapshot()
            recordTaskReturnConfirmation(finalConfirmation.record, finalConfirmation.destination, snapshot)
        } catch (error: Exception) {
            readAndRecordFailedReturnLocation(finalConfirmation.record, error)
        }
        publishDispositionAndNotifyCompletion()
    }

    private data class PendingTaskReturnConfirmation(
        val record: ControlledTask,
        val destination: TaskDestination,
    )

    fun stopTaskTrackingAndAwaitBeforeExit(deadline: Long) {
        if (queue.isShutdown) return
        event("exitControllerCleanupSubmitted", json("displayId" to displayId, "atElapsedMs" to now()))
        submitOwnedAction(waitUntil = deadline) { closeOwnedQueue() }
    }

    private fun <T> serial(action: () -> T): T = submitRuntimeAction(action = action)

    private fun <T> submitRuntimeAction(
        waitUntil: Long? = null,
        onCompleted: ((Result<T>) -> Unit)? = null,
        onSubmitted: ((Future<T>) -> Unit)? = null,
        action: () -> T,
    ): T =
        submitOwnedAction(waitUntil = waitUntil, onCompleted = onCompleted, onSubmitted = onSubmitted) {
            if (isExiting) throw Rejected("stopping", "Worker is exiting")
            action()
        }

    private fun <T> submitOwnedAction(
        waitUntil: Long? = null,
        onCompleted: ((Result<T>) -> Unit)? = null,
        onSubmitted: ((Future<T>) -> Unit)? = null,
        action: () -> T,
    ): T {
        val submitted =
            synchronized(queue) {
                queue.submit(
                    Callable {
                        val result =
                            try {
                                Result.success(action())
                            } catch (error: Exception) {
                                Result.failure(error)
                            } finally {
                                publishDispositionAndNotifyCompletion()
                            }
                        onCompleted?.invoke(result)
                        result.getOrThrow()
                    },
                )
            }
        // The bounded wait below never completes or cancels this owner Future.
        onSubmitted?.invoke(submitted)
        return if (waitUntil == null || waitUntil == Long.MAX_VALUE) await(submitted) else awaitBeforeDeadline(submitted, waitUntil)
    }

    private fun <T> awaitBeforeDeadline(
        submitted: Future<T>,
        deadline: Long,
    ): T =
        try {
            submitted.get((deadline - now()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw Rejected("timeout", "Task operation budget exhausted waiting for its task controller")
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }

    private fun publishDispositionAndNotifyCompletion() {
        // This is the sole confirmation cutoff. Deadline readers use this view
        // without waiting for an owner or accepting a late platform response.
        exit?.let { if (now() >= it.deadline) return }
        val previous = publishedDisposition
        publishedDisposition = disposition()
        if (isExiting) return
        // The return scheduler may be waiting for this controller. Only enqueue
        // facts here; the close caller awaits their delivery after release returns.
        // Stopped controllers can receive newer confirmations, but must not echo them back to older owners.
        if (!trackingStopped) {
            val newlyConfirmed =
                publishedDisposition.tasks.filter { task ->
                    task.returnConfirmed && previous.tasks.none { it.identity == task.identity && it.returnConfirmed }
                }
            if (newlyConfirmed.isNotEmpty()) enqueueConfirmedReturnsIntoOlderControllers(this, newlyConfirmed)
        }
        if (!publishedDisposition.complete) return
        if (!previous.complete) event("taskLedgerCleared", json("displayId" to displayId, "atElapsedMs" to now()))
        val completed = onTasksReturned ?: return
        onTasksReturned = null
        completed()
    }

    private fun <T> await(submitted: Future<T>): T {
        try {
            return submitted.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private class ControlledTask(
        var fact: LiveTaskFact,
        val origin: TaskOrigin,
        var handledAs: TaskOwner,
        val appName: String?,
    ) {
        var requiresOpen = false
        var departures = 0
        var destination: TaskDestination? = null
        var returnConfirmed = false
        var returnEvidence: TaskReturnEvidence? = null
        var returnError: TaskReturnFailure? = null

        fun belongsToExitPhase(phase: TaskExitPhase): Boolean =
            when {
                fact.displayId == 0 -> phase == TaskExitPhase.MAIN_HIDDEN
                handledAs == TaskOwner.USER -> phase == TaskExitPhase.USER_TASKS
                else -> phase == TaskExitPhase.AGENT_TASKS
            }

        fun applyResult(result: ControlledTaskResult) {
            fact = result.fact
            handledAs = result.handledAs
            destination = result.destination
            returnConfirmed = result.returnConfirmed
            returnEvidence = result.returnEvidence
            returnError = result.returnError
        }

        fun result(workDisplayId: Int): ControlledTaskResult {
            val location =
                destination ?: when (fact.displayId) {
                    0 -> TaskDestination.ON_MAIN
                    workDisplayId -> TaskDestination.ON_WORK_DISPLAY
                    else -> if (fact.displayId >= 0) TaskDestination.OTHER_DISPLAY else TaskDestination.UNKNOWN
                }
            return ControlledTaskResult(fact, origin, handledAs, location, returnConfirmed, returnEvidence, returnError, appName)
        }
    }

    private companion object {
        const val REMOVAL_SAMPLE_MS = 25L
        const val REPEATED_RETURN_WINDOW_MS = 10000L
        const val REPEATED_RETURN_LIMIT = 3
    }

    private data class TaskControllerExit(
        val deadline: Long,
    )
}
