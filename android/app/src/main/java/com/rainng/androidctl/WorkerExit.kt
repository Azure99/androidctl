package com.rainng.androidctl

import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal class TaskReturnEvents(
    private val output: File,
    private val workerId: String,
) {
    @Suppress("TooGenericExceptionCaught") // Logging must not alter task restoration, including after a worker Error.
    @Synchronized
    fun record(
        name: String,
        data: JSONObject,
    ) {
        val exitResults = name == "exitCleanupEnded" || name == "exitDeadlineReached"
        if (!BuildConfig.DEBUG && !exitResults) return
        try {
            val entry =
                json(
                    "event" to name,
                    "workerId" to workerId,
                    "buildIdentity" to BuildConfig.BUILD_IDENTITY,
                    "elapsedMs" to SystemClock.elapsedRealtime(),
                    "data" to data,
                )
            val record = (entry.toString() + "\n").toByteArray(Charsets.UTF_8)
            check(record.size <= MAX_LOG_BYTES) { "Task return event $name exceeds the log size limit" }
            val append = output.length() + record.size <= MAX_LOG_BYTES
            java.io.FileOutputStream(output, append).use { it.write(record) }
        } catch (failure: Throwable) {
            try {
                android.util.Log.e("AndroidCtl", "Cannot write task return event $name", failure)
            } catch (_: Throwable) {
                // The secondary logger is best effort at this process boundary too.
            }
        }
    }

    internal companion object {
        const val MAX_LOG_BYTES = 1024 * 1024
    }
}

internal enum class WorkerExitReason { STOP_IDLE, FORCE, UNCAUGHT_ERROR, SYSTEM_SERVICE_DIED, SHIZUKU_DIED, VM_SHUTDOWN }

/** Keeps the actual server Binder alive and routes launcher shutdown through the same exit deadline. */
internal class WorkerProcessLifetime(
    private val requestExit: (WorkerExitReason, Long) -> Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile private var shizukuServer: IBinder? = null
    private val serverDeath = IBinder.DeathRecipient { requestExit(WorkerExitReason.SHIZUKU_DIED, now()) }

    @Synchronized fun observeShizukuServer(server: IBinder) {
        val previous = shizukuServer
        if (previous != null && previous != server) {
            throw Rejected("workerUnavailable", "Worker is already observing another Shizuku server; stop it before reconnecting")
        }
        if (previous == null) {
            try {
                server.linkToDeath(serverDeath, 0)
            } catch (failure: RemoteException) {
                requestExit(WorkerExitReason.SHIZUKU_DIED, now())
                throw Rejected("shizukuUnavailable", "Shizuku died before its server could be observed: ${message(failure)}")
            }
            shizukuServer = server
        }
        if (!server.isBinderAlive) {
            requestExit(WorkerExitReason.SHIZUKU_DIED, now())
            throw Rejected("shizukuUnavailable", "Shizuku died during server observation")
        }
    }

    fun requireObservedShizukuServer() {
        if (shizukuServer == null) throw Rejected("shizukuUnavailable", "Worker has not received the Shizuku server Binder")
    }

    fun installShutdownHook() {
        Runtime.getRuntime().addShutdownHook(
            Thread({ awaitRuntimeShutdown() }, "androidctl-runtime-shutdown"),
        )
    }

    private fun awaitRuntimeShutdown() {
        requestExit(WorkerExitReason.VM_SHUTDOWN, now())
        // Keep Runtime.exit waiting for cleanup or the absolute termination callback.
        // The hook has no separate deadline and never requires journal completion.
        Semaphore(0).acquireUninterruptibly()
    }
}

/** Receives the request, returns in three phases, cleans resources, records once, then terminates. */
internal class WorkerExit(
    private val ui: UiBackend,
    private val event: (String, JSONObject) -> Unit,
    private val terminate: (Int) -> Unit,
    private val invalidateSessionForExit: (WorkerExitReason) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val deadlineTimer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "androidctl-exit-deadline") },
    private val cleanup: Executor = Executors.newSingleThreadExecutor { Thread(it, "androidctl-exit") },
    private val deadlineResults: Executor = Executor { work -> Thread(work, "androidctl-exit-results").start() },
) {
    private var deadline: Long? = null
    private val finishing =
        java.util.concurrent.atomic
            .AtomicBoolean()
    private val terminating =
        java.util.concurrent.atomic
            .AtomicBoolean()

    @Synchronized fun request(
        reason: WorkerExitReason,
        receivedAt: Long = now(),
    ): Long {
        deadline?.let { return it }
        val until = receivedAt + EXIT_MS
        deadline = until
        val plan = ui.stopAdmissionAndBeginTaskExit(until)
        // This absolute termination callback must never touch the journal or platform.
        deadlineTimer.schedule({ terminateOnce() }, (until + PROCESS_END_MARGIN_MS - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        deadlineTimer.schedule({
            deadlineResults.execute { finishAndTerminate(plan, reason, reachedDeadline = true) }
        }, (until - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        event("exitReceived", json("reason" to reason.name, "receivedAtElapsedMs" to receivedAt, "deadlineElapsedMs" to until))
        ui.interruptTaskInspectionsForExit(plan)
        cleanup.execute { returnTasksCleanAndTerminate(plan, reason) }
        return until
    }

    // This final process boundary also handles Error failures after an uncaught error.
    @Suppress("TooGenericExceptionCaught")
    private fun returnTasksCleanAndTerminate(
        plan: WorkerExitPlan,
        reason: WorkerExitReason,
    ) {
        try {
            invalidateSessionForExit(reason)
            if (reason != WorkerExitReason.SYSTEM_SERVICE_DIED) {
                ui.returnTaskOwnersBeforeExitPhase(plan, TaskExitPhase.MAIN_HIDDEN)
                ui.returnTaskOwnersBeforeExitPhase(plan, TaskExitPhase.USER_TASKS)
                ui.returnTaskOwnersBeforeExitPhase(plan, TaskExitPhase.AGENT_TASKS)
            }
        } catch (error: Throwable) {
            event("exitCleanupFailed", json("error" to problem(error)))
        } finally {
            try {
                ui.closeUiResourcesBeforeExit(plan)
            } catch (error: Throwable) {
                event("exitCleanupFailed", json("error" to problem(error)))
            } finally {
                finishAndTerminate(plan, reason, reachedDeadline = now() >= plan.deadline)
            }
        }
    }

    private fun finishAndTerminate(
        plan: WorkerExitPlan,
        reason: WorkerExitReason,
        reachedDeadline: Boolean,
    ) {
        if (!finishing.compareAndSet(false, true)) return
        try {
            val results =
                plan.participants
                    .flatMap { participant ->
                        participant.taskResults()
                    }.map { task ->
                        val failure =
                            when {
                                reason == WorkerExitReason.SYSTEM_SERVICE_DIED ->
                                    Rejected(
                                        "workerFailure",
                                        "System task service died; restoration is unconfirmed",
                                    )
                                !task.returnConfirmed -> Rejected("timeout", "Exit completed before task restoration could be confirmed")
                                else -> null
                            }
                        if (failure ==
                            null
                        ) {
                            task
                        } else {
                            task.copy(returnConfirmed = false, returnEvidence = null, returnError = TaskReturnFailure(failure))
                        }
                    }
            val data =
                json(
                    "reason" to reason.name,
                    "atElapsedMs" to now(),
                    "deadlineElapsedMs" to plan.deadline,
                    "taskResults" to JSONArray(results.map { it.toJson() }),
                )
            event(if (reachedDeadline) "exitDeadlineReached" else "exitCleanupEnded", data)
        } finally {
            terminateOnce()
        }
    }

    private fun terminateOnce() {
        if (terminating.compareAndSet(false, true)) terminate(0)
    }

    private companion object {
        const val EXIT_MS = 3000L
        const val PROCESS_END_MARGIN_MS = 100L
    }
}
