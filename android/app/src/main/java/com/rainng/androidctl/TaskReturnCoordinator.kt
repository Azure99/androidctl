package com.rainng.androidctl

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

internal interface TaskReturnPower {
    fun release()
}

internal class AndroidTaskReturnPower(
    context: Context,
) : TaskReturnPower {
    private val lock =
        context
            .getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidCtl:task-return")

    init {
        lock.acquire(TaskReturnCoordinator.POWER_LIMIT_MS)
    }

    override fun release() {
        if (lock.isHeld) lock.release()
    }
}

/** Schedules returns; the original display controller retains every task fact. */
internal class TaskReturnCoordinator(
    private val acquirePower: () -> TaskReturnPower,
    private val event: (String, JSONObject) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { Thread(it, "androidctl-return") },
) {
    private var currentCycle: ReturnCycle? = null
    private val terminals = linkedMapOf<Long, TerminalReturn>()
    private var sequence = 0L

    @Volatile private var stopping = false

    fun authorizationEnded(
        controller: WorkTaskController,
        releaseDisplay: (Long) -> Unit,
        releaseResources: (Long) -> Unit,
        recordResult: (Result<TaskDisposition>) -> Unit,
    ): java.util.concurrent.Future<*> {
        val cycle =
            ReturnCycle(
                controller = controller,
                endedAt = now(),
                releaseDisplay = releaseDisplay,
                releaseResources = releaseResources,
                recordResult = recordResult,
            )
        synchronized(this) {
            if (stopping) throw Rejected("stopping", "Worker is exiting")
            check(currentCycle == null) { "Only one work display can be awaiting return" }
            currentCycle = cycle
        }
        if (controller.hasIncompleteTasks) holdPower(cycle)
        event("authorizationEnded", json("displayId" to controller.workDisplayId, "atElapsedMs" to cycle.endedAt))
        val initial = scheduler.submit { attempt(cycle, cycle.endedAt + FIRST_ATTEMPT_MS, retryAt = null) }
        for (offset in RETRY_OFFSETS_MS) {
            val planned = cycle.endedAt + offset
            scheduler.schedule({
                if (!isRetained(cycle)) return@schedule
                synchronized(this) { cycle.startedRetries.add(planned) }
                val deadline =
                    if (offset ==
                        TERMINAL_OFFSET_MS
                    ) {
                        now() + FINAL_ATTEMPT_MS
                    } else {
                        minOf(now() + RETRY_ATTEMPT_MS, cycle.endedAt + TERMINAL_OFFSET_MS)
                    }
                attempt(cycle, deadline, retryAt = planned)
                if (offset == TERMINAL_OFFSET_MS && isRetained(cycle)) finishAtTerminal(cycle)
            }, (planned - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        }
        return initial
    }

    private fun attempt(
        cycle: ReturnCycle,
        deadline: Long,
        retryAt: Long?,
    ) {
        if (!isRetained(cycle)) return
        event(
            "taskReturnStarted",
            json(
                "displayId" to cycle.controller.workDisplayId,
                "plannedAtElapsedMs" to retryAt,
                "atElapsedMs" to now(),
            ),
        )
        try {
            val result =
                cycle.controller.release(
                    handoffToMain = false,
                    deadline = deadline,
                    onSubmitted = { ownerCompletion ->
                        if (retryAt == null) synchronized(this) { cycle.initialAttempt = ownerCompletion }
                    },
                ) { checkContinuing(deadline) }
            reconcileConfirmedTasksAndRetireTerminals(cycle.controller, result.tasks, deadline)
            cycle.recordResult(Result.success(result))
            if (result.complete) closeCompletedCycleAndReleaseResources(cycle, deadline)
        } catch (error: Exception) {
            cycle.recordResult(Result.failure(error))
            event("taskReturnFailed", json("displayId" to cycle.controller.workDisplayId, "error" to problem(error)))
        } finally {
            if (isRetained(cycle)) {
                if (cycle.power.get() == null) holdPower(cycle)
                cycle.controller.enqueueCompletionAction {
                    scheduler.execute { if (isRetained(cycle)) closeCompletedCycleAndReleaseResources(cycle, now() + CLEANUP_MS) }
                }
            }
            event(
                "taskReturnEnded",
                json(
                    "displayId" to cycle.controller.workDisplayId,
                    "plannedAtElapsedMs" to retryAt,
                    "atElapsedMs" to now(),
                ),
            )
        }
    }

    private fun closeCompletedCycleAndReleaseResources(
        cycle: ReturnCycle,
        deadline: Long,
    ) {
        if (!isRetained(cycle)) return
        cycle.controller.stopCompletedTaskTrackingAndAwait(
            deadline = deadline,
            whenReturned = {
                scheduler.execute { if (isRetained(cycle)) closeCompletedCycleAndReleaseResources(cycle, now() + CLEANUP_MS) }
            },
            onStopped = {
                enqueueConfirmedReturnsIntoOlderControllers(cycle.controller, cycle.controller.publishedTaskResults())
                if (!isRetained(cycle)) return@stopCompletedTaskTrackingAndAwait
                // This callback enqueues UI cleanup. Admission must see that
                // queue entry before it sees the return cycle as settled.
                cycle.releaseResources(deadline.coerceAtLeast(now() + CLEANUP_MS))
                synchronized(this) {
                    if (stopping || currentCycle !== cycle) return@stopCompletedTaskTrackingAndAwait
                    currentCycle = null
                }
                releasePower(cycle)
            },
        )
    }

    private fun finishAtTerminal(cycle: ReturnCycle) {
        val deadline = now() + TERMINAL_ATTEMPT_MS
        try {
            cycle.controller.removeAgentsUnhideTasksReleaseDisplayAndStopTracking(
                deadline = deadline,
                releaseDisplay = cycle.releaseDisplay,
                current = { checkContinuing(deadline) },
                onCompleted = { result ->
                    enqueueConfirmedReturnsIntoOlderControllers(cycle.controller, result.tasks)
                    if (!isRetained(cycle)) return@removeAgentsUnhideTasksReleaseDisplayAndStopTracking
                    cycle.releaseResources(deadline)
                    val terminal =
                        synchronized(this) {
                            if (stopping || currentCycle !== cycle) return@removeAgentsUnhideTasksReleaseDisplayAndStopTracking
                            currentCycle = null
                            TerminalReturn(id = ++sequence, result = result, cycle = cycle).also {
                                terminals[it.id] = it
                            }
                        }
                    event("taskReturnTerminalCreated", terminal.toJson().put("createdAtElapsedMs", now()))
                },
            )
        } catch (error: Exception) {
            cycle.recordResult(Result.failure(error))
            event("taskReturnFailed", json("displayId" to cycle.controller.workDisplayId, "error" to problem(error)))
        }
    }

    fun retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(deadline: Long) {
        val work =
            scheduler.submit {
                recoverTerminalVisibilityOnQueue(deadline)
                val cycle = synchronized(this) { currentCycle }
                if (cycle != null) attempt(cycle, minOf(deadline, now() + RETRY_ATTEMPT_MS, cycle.endedAt + TERMINAL_OFFSET_MS), now())
            }
        try {
            awaitReturnWork(work, deadline)
        } catch (error: Rejected) {
            if (error.code != "timeout") throw error
            throwIfReturnPending()
            throw error
        }
        throwIfReturnPending()
    }

    @Synchronized fun throwIfReturnPending() {
        val cycle = currentCycle ?: return
        val remaining = cycle.endedAt + TERMINAL_OFFSET_MS - now()
        val retryGuidance =
            if (remaining < MILLISECONDS_PER_SECOND) {
                "Try again in a few seconds."
            } else if (remaining >= MILLISECONDS_PER_MINUTE) {
                val minutes = (remaining + MILLISECONDS_PER_MINUTE - 1) / MILLISECONDS_PER_MINUTE
                val unit = if (minutes == 1L) "minute" else "minutes"
                "Try again in about $minutes $unit."
            } else {
                val seconds = (remaining + MILLISECONDS_PER_SECOND - 1) / MILLISECONDS_PER_SECOND
                val unit = if (seconds == 1L) "second" else "seconds"
                "Try again in about $seconds $unit."
            }
        throw Rejected(
            "taskReturnPending",
            "Tasks from the previous session are still being returned to the main screen. $retryGuidance",
        )
    }

    fun recoverVisibility(deadline: Long) {
        awaitReturnWork(scheduler.submit { recoverTerminalVisibilityOnQueue(deadline) }, deadline)
    }

    private fun recoverTerminalVisibilityOnQueue(deadline: Long) {
        val waiting = synchronized(this) { terminals.values.filter { !it.recoveryAttempted && it.unconfirmedTasks.isNotEmpty() } }
        for (terminal in waiting) {
            checkContinuing(deadline)
            synchronized(this) { terminal.recoveryAttempted = true }
            terminal.result.controller.unhideTerminalResidualsAndReadVisibility(deadline) { checkContinuing(deadline) }
            event("taskVisibilityRecoveryFinished", terminal.toJson().put("recoveryAttemptedAtElapsedMs", now()))
            reconcileConfirmedTasksAndRetireTerminals(terminal.cycle.controller, terminal.result.tasks, deadline)
            retireAcknowledgedRestoredTerminal(terminal)
        }
    }

    fun enqueueConfirmedReturnsIntoOlderControllers(
        source: WorkTaskController,
        tasks: List<ControlledTaskResult>,
    ) {
        val ownership = taskFactOwnershipIncluding(source)
        val confirmed = ownership.confirmedReturnsHeldBy(source, tasks)
        if (confirmed.isEmpty() || stopping) return
        val waiting =
            olderTerminals(source, ownership).filter { terminal ->
                terminal.unconfirmedTasks.any { pending -> confirmed.any { it.identity == pending.identity } }
            }
        if (waiting.isNotEmpty()) scheduler.execute { applyConfirmedTasksAndRetireTerminals(confirmed, waiting, now() + CLEANUP_MS) }
    }

    fun awaitOlderControllerConfirmationWrites(deadline: Long) {
        if (stopping) return
        awaitReturnWork(scheduler.submit {}, deadline)
    }

    fun restoreTerminalTaskVisibilityForBorrow(request: BorrowedTaskVisibilityRequest) {
        val controller =
            synchronized(this) {
                if (stopping) throw Rejected("stopping", "Worker exit superseded visibility restoration")
                TaskFactOwnership(terminals.values.map { it.result.controller }).latestHolder(request.identity)
            } ?: return
        controller.restoreTerminalTaskVisibilityForBorrow(request)
    }

    private fun reconcileConfirmedTasksAndRetireTerminals(
        source: WorkTaskController,
        tasks: List<ControlledTaskResult>,
        deadline: Long,
    ) {
        if (stopping) return
        val ownership = taskFactOwnershipIncluding(source)
        applyConfirmedTasksAndRetireTerminals(
            ownership.confirmedReturnsHeldBy(source, tasks),
            olderTerminals(source, ownership),
            deadline,
        )
    }

    @Synchronized private fun taskFactOwnershipIncluding(source: WorkTaskController): TaskFactOwnership {
        val controllers = listOfNotNull(currentCycle?.controller) + terminals.values.map { it.cycle.controller }
        val candidates =
            if (source in controllers || source.isTaskTrackingStopped) {
                controllers
            } else {
                listOf(source) + controllers
            }
        return TaskFactOwnership(candidates)
    }

    @Synchronized private fun olderTerminals(
        source: WorkTaskController,
        ownership: TaskFactOwnership,
    ): List<TerminalReturn> {
        val older = ownership.olderControllers(source)
        return terminals.values.filter { it.cycle.controller in older }
    }

    private fun applyConfirmedTasksAndRetireTerminals(
        confirmed: List<ControlledTaskResult>,
        waiting: List<TerminalReturn>,
        deadline: Long,
    ) {
        if (stopping) return
        for (terminal in waiting) {
            val applicable = confirmed.filter { returned -> terminal.unconfirmedTasks.any { it.identity == returned.identity } }
            if (applicable.isEmpty()) continue
            terminal.result.controller.writeConfirmedReturnsAndAwait(deadline, applicable)
            retireAcknowledgedRestoredTerminal(terminal)
        }
    }

    fun acknowledgeTerminal(id: Long) {
        val terminal = recordTerminalAcknowledgement(id) ?: return
        event("taskReturnTerminalAcknowledged", json("id" to id, "atElapsedMs" to now()))
        val releaseAt = minOf(now() + ACK_HOLD_MS, terminal.cycle.powerAcquiredAt + POWER_LIMIT_MS)
        scheduler.schedule({
            if (!stopping) {
                releasePower(terminal.cycle)
                retireAcknowledgedRestoredTerminal(terminal)
            }
        }, (releaseAt - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
    }

    @Synchronized private fun recordTerminalAcknowledgement(id: Long): TerminalReturn? {
        val terminal = terminals[id]
        if (terminal == null) throw Rejected("taskReturn", "The task return result is no longer available")
        if (terminal.acknowledgedAt != null) return null
        terminal.acknowledgedAt = now()
        return terminal
    }

    @Synchronized private fun retireAcknowledgedRestoredTerminal(terminal: TerminalReturn) {
        if (terminal.acknowledgedAt == null || terminal.cycle.power.get() != null || terminal.unconfirmedTasks.isNotEmpty()) return
        terminals.remove(terminal.id)
    }

    @Synchronized fun timing(displayId: Int): JSONObject? {
        val cycle = currentCycle?.takeIf { it.controller.workDisplayId == displayId } ?: return null
        val next = RETRY_OFFSETS_MS.map { cycle.endedAt + it }.firstOrNull { it !in cycle.startedRetries }
        return json(
            "initialAttemptCompleted" to (cycle.initialAttempt?.isDone == true),
            "nextRetryAtElapsedMs" to next,
            "finalHandlingAtElapsedMs" to cycle.endedAt + TERMINAL_OFFSET_MS,
        )
    }

    @Synchronized fun terminalStatus(): JSONArray = JSONArray(terminals.values.map { it.toJson() })

    @Synchronized fun visibilityWarning(): JSONObject? {
        val tasks = terminals.values.filter { it.recoveryAttempted }.flatMap { it.unconfirmedTasks }
        if (tasks.isEmpty()) return null
        val names =
            taskApplicationNames(
                applications =
                    tasks.map { task ->
                        TaskApplicationName(appName = task.appName, packageName = task.fact.topActivityInfo?.packageName)
                    },
                unknownName = "unknown application",
            )
        return json(
            "message" to "AndroidCtl could not confirm that these apps from an earlier session are visible again: $names.",
            "taskResults" to JSONArray(tasks.map { it.toJson() }),
        )
    }

    /** Stop admission without acquiring the scheduler or any controller queue. */
    @Synchronized fun stopReturnsAndListExitCycles(): List<ReturnCycle> {
        stopping = true
        return listOfNotNull(currentCycle) +
            terminals.values
                .toList()
                .asReversed()
                .map { it.cycle }
    }

    private fun awaitReturnWork(
        work: java.util.concurrent.Future<*>,
        deadline: Long,
    ) {
        try {
            work.get((deadline - now()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw Rejected("timeout", "Task return work did not finish within its budget")
        } catch (error: java.util.concurrent.ExecutionException) {
            throw error.cause ?: error
        }
    }

    fun releaseReturnPowerAndStop(cycles: List<ReturnCycle>) {
        try {
            for (cycle in cycles) releasePower(cycle)
        } finally {
            scheduler.shutdownNow()
        }
    }

    private fun holdPower(cycle: ReturnCycle) {
        cycle.powerAcquiredAt = now()
        cycle.power.set(acquirePower())
        event("taskReturnPowerAcquired", json("displayId" to cycle.controller.workDisplayId, "atElapsedMs" to cycle.powerAcquiredAt))
        scheduler.schedule({ releasePower(cycle) }, POWER_LIMIT_MS, TimeUnit.MILLISECONDS)
    }

    private fun releasePower(cycle: ReturnCycle) {
        val power = cycle.power.getAndSet(null) ?: return
        power.release()
        event("taskReturnPowerReleased", json("displayId" to cycle.controller.workDisplayId, "atElapsedMs" to now()))
    }

    @Synchronized private fun isRetained(cycle: ReturnCycle): Boolean = !stopping && currentCycle === cycle

    private fun checkContinuing(deadline: Long) {
        if (stopping) throw Rejected("stopping", "Worker exit superseded task return")
        if (now() >= deadline) throw Rejected("timeout", "Task return budget exhausted")
    }

    internal class ReturnCycle(
        val controller: WorkTaskController,
        val endedAt: Long,
        val releaseDisplay: (Long) -> Unit,
        val releaseResources: (Long) -> Unit,
        val recordResult: (Result<TaskDisposition>) -> Unit,
    ) {
        val power = AtomicReference<TaskReturnPower?>(null)
        var powerAcquiredAt = endedAt

        // Guarded by the coordinator monitor; this is the controller's original
        // queue Future, whose completion follows publication of the task facts.
        var initialAttempt: Future<TaskDisposition>? = null
        val startedRetries = mutableSetOf<Long>()
    }

    private class TerminalReturn(
        val id: Long,
        val result: TaskTerminalResult,
        val cycle: ReturnCycle,
    ) {
        var acknowledgedAt: Long? = null
        var recoveryAttempted = false
        val unconfirmedTasks: List<ControlledTaskResult> get() = result.tasks.filter { !it.returnConfirmed }

        fun toJson(): JSONObject =
            json(
                "id" to id,
                "displayId" to result.displayId,
                "acknowledgedAtElapsedMs" to acknowledgedAt,
                "taskResults" to
                    JSONArray(
                        result.tasks.map { task ->
                            task
                                .toJson()
                                .put("displayIdBeforeFinalHandling", result.beforeTasks[task.fact.taskId]?.displayId)
                                .put("handledAsBeforeFinalHandling", result.beforeTasks[task.fact.taskId]?.handledAs?.wire)
                        },
                    ),
            )
    }

    companion object {
        const val POWER_LIMIT_MS = 315000L
        const val FIRST_ATTEMPT_MS = 10000L
        private const val RETRY_ATTEMPT_MS = 10000L
        private const val FINAL_ATTEMPT_MS = 2000L
        private const val TERMINAL_OFFSET_MS = 300000L
        private const val TERMINAL_ATTEMPT_MS = 10000L
        private const val ACK_HOLD_MS = 3000L
        private const val MILLISECONDS_PER_SECOND = 1000L
        private const val MILLISECONDS_PER_MINUTE = 60000L
        private const val CLEANUP_MS = 2000L
        private val RETRY_OFFSETS_MS = listOf(10000L, 60000L, TERMINAL_OFFSET_MS)
    }
}
