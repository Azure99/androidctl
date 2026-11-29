package com.rainng.androidctl

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class TargetManagement(
    private val ui: UiBackend,
    private val sessions: Sessions,
    private val executor: Executor,
) {
    fun execute(
        owner: SessionOwner,
        command: String,
        args: JSONObject,
        deadline: Long,
    ): JSONObject {
        val budget = UiBudget(deadline)
        if (command != "session.close") ui.retryReturnsRecoverVisibilityAndAwaitCleanupBeforeSession(deadline)
        var disposition: TaskDisposition? = null
        var previous: Lease? = null
        val release: (Lease?) -> Unit = { held ->
            previous = held
            if (held?.target?.kind == DisplayKind.VIRTUAL) {
                val current = {
                    budget.check()
                    sessions.requireAuthorized(owner)
                    sessions.requireCurrent(held)
                }
                val handoffToMain = command == "session.open" && args.optBoolean("replace") && args.optString("displayKind") == "main"
                disposition =
                    releaseDisplayTasks(
                        managementName(command),
                        held,
                        handoffToMain,
                        confirmedReturnsPublished = { returned ->
                            disposition = returned
                            ui.awaitOlderControllerConfirmationWrites(budget.deadline)
                        },
                        current = current,
                    )
            }
        }
        try {
            if (command == "session.close") {
                return closeSession(owner, budget, sessions, executor, ui.cleanupRetry(), ui::cleanupStatus, { held ->
                    budget.check()
                    release(held)
                    budget.check()
                }).also {
                    attachTaskDisposition(it, disposition)
                }
            }
            return execute(owner, command, args, budget, release, { disposition })
        } catch (error: TaskReleaseRefused) {
            return taskReleaseFailureReceipt(error.receipt, previous, sessions, ui::cleanupStatus)
        } catch (error: Exception) {
            val tasks = disposition ?: throw error
            val taskData = tasks.toJson()
            val result =
                outcome(
                    managementName(command),
                    Outcome.FAILED,
                    message(error),
                    json(
                        "taskResults" to taskData.getJSONArray("taskResults"),
                    ),
                ).put("error", problem(error))
            return taskReleaseFailureReceipt(result, previous, sessions, ui::cleanupStatus)
        }
    }

    private fun execute(
        owner: SessionOwner,
        command: String,
        args: JSONObject,
        budget: UiBudget,
        release: (Lease?) -> Unit,
        disposition: () -> TaskDisposition?,
    ): JSONObject {
        if (args.has("replace") && args.opt("replace") !is Boolean) throw Rejected("arguments", "replace must be a boolean")
        val mode =
            when {
                command == "session.takeover" -> SessionChangeMode.TAKEOVER
                args.optBoolean("replace") -> SessionChangeMode.REPLACE
                else -> SessionChangeMode.OPEN
            }
        val kind = DisplayKind.requested(args, allowOmitted = mode == SessionChangeMode.OPEN)
        val idle = if (command == "session.open") args.getLong("idleSeconds") else Sessions.DEFAULT_IDLE_MS / SECOND_MS
        if (idle !in
            1L..MAX_IDLE_SECONDS
        ) {
            throw Rejected("arguments", "Idle timeout must be 1 to $MAX_IDLE_SECONDS seconds", argument = "idle")
        }
        val target =
            when (kind) {
                DisplayKind.VIRTUAL -> DisplayTarget(kind, android.view.Display.INVALID_DISPLAY, WorkDisplay { ui.shellContext })
                DisplayKind.MAIN -> DisplayTarget.MAIN
                null -> null
            }
        val change =
            sessions.prepareChange(owner, idle * SECOND_MS, target, mode) { held, lease ->
                budget.check()
                lease.target.stream?.preflight()
                if (lease.target.kind == DisplayKind.MAIN) {
                    requireMainSessionReady(ui.deviceFacts(), WorkDisplay.knownPowerGroupShared)
                }
                release(held)
                budget.check()
            }
        val run = UiRun(command, change.lease, args, budget)
        run.remember(
            outcome(
                managementName(command),
                Outcome.UNKNOWN,
                "Target transition is pending",
                json("target" to if (change.reused) change.lease.target.json() else null),
            ),
        )
        val releasedTasks = disposition()
        executor.execute { changeTarget(run, change) }
        val completed = run.finished.await(run.budget.responseRemaining(), TimeUnit.MILLISECONDS)
        return run.response(expired = !completed).also {
            attachTaskDisposition(it, releasedTasks)
            it.getJSONObject("data").put("taskVisibilityWarning", ui.taskVisibilityWarning())
        }
    }

    private fun changeTarget(
        run: UiRun,
        change: SessionChange,
    ) {
        var published = false
        try {
            run.checkActive()
            if (!change.reused) sessions.requireTargetCleanup(run.lease.target.kind, replacing = change.previous != null)
            sessions.requireAuthorized(run.lease.owner)
            if (run.lease.target.kind == DisplayKind.MAIN) {
                requireMainSessionReady(ui.deviceFacts(), WorkDisplay.knownPowerGroupShared)
            }
            if (!change.reused) createTarget(run)
            synchronized(run) {
                run.checkActive()
                sessions.publish(change)
                published = true
                run.remember(targetReceipt(run, change))
            }
        } catch (error: Exception) {
            run.remember(targetFailure(run, change, published, error))
        } finally {
            if (!published && !change.reused) {
                run.lease.mainPower?.release()
                run.lease.mainPower = null
                ui.discardTarget(run.lease)
            }
            ui.cleanupFailure?.let(run::recordCleanup)
            sessions.finished(change.resource)
            run.finished.countDown()
        }
    }

    private fun targetFailure(
        run: UiRun,
        change: SessionChange,
        published: Boolean,
        error: Exception,
    ): JSONObject {
        val timedOut = (error as? Rejected)?.code in setOf("timeout", "requestEnded")
        val current = published || (change.reused && sessions.isCurrent(run.lease))
        val data = json("target" to if (current) run.lease.target.json() else null)
        if (!change.reused) {
            run.lease.target.stream?.takeIf { it.displayId != android.view.Display.INVALID_DISPLAY }?.let {
                data.put(
                    "createdDisplay",
                    json(
                        "displayId" to it.displayId,
                        "requestedFlags" to it.requestedFlags,
                        "actualFlags" to it.actualFlags,
                    ),
                )
            }
        }
        return outcome(
            managementName(run.command),
            if (timedOut) Outcome.UNKNOWN else Outcome.FAILED,
            message(error),
            data,
        ).put("error", problem(error))
    }

    private fun targetReceipt(
        run: UiRun,
        change: SessionChange,
    ): JSONObject {
        val target = run.lease.target
        val data = json("target" to target.json(), "previousSession" to change.previous)
        target.stream?.let { data.put("requestedFlags", it.requestedFlags).put("actualFlags", it.actualFlags) }
        run.lease.taskController?.mainProtectionRegistrationResult()?.let { protection ->
            data.put(
                "mainProtection",
                protection.toJson().apply {
                    if (!protection.listening) put("message", "Main-screen protection is active only while a command is running.")
                },
            )
        }
        return outcome(
            managementName(run.command),
            reason =
                listOfNotNull(
                    if (change.reused) "Target reused; idle configuration unchanged" else "Target established",
                    change.expiryGuidance,
                ).joinToString("; "),
            data = data,
        )
    }

    private fun createTarget(run: UiRun) {
        val stream = run.lease.target.stream
        if (stream == null) {
            run.checkActive()
            ui.holdMainDisplayPower(run.lease)
            return
        }
        val taskPlatform = AndroidWorkTasks(ui.shellContext)
        val initial = taskPlatform.readInitialSnapshot()
        run.checkActive()
        run.begin(outcome(managementName(run.command), Outcome.UNKNOWN, "Work display creation pending"))
        stream.create(run)
        stream.requireAdmissionReady(ui.deviceFacts())
        run.checkActive()
        run.lease.taskController =
            WorkTaskController(
                stream.displayId,
                taskPlatform,
                initial,
                sessions::withCurrentLease,
                originatingLeaseId = run.lease.id,
                event = ui::recordTaskReturnEvent,
                enqueueConfirmedReturnsIntoOlderControllers = ui::enqueueConfirmedReturnsIntoOlderControllers,
                restorePriorTerminalTaskVisibility = ui::restoreTerminalTaskVisibilityForBorrow,
            )
    }

    private fun managementName(command: String): String =
        when (command) {
            "session.open" -> "session open"
            "session.close" -> "session close"
            "session.takeover" -> "session takeover"
            else -> error("Unknown session command: $command")
        }

    private companion object {
        const val SECOND_MS = 1000L
        const val MAX_IDLE_SECONDS = 86400L
    }
}

internal fun closeSession(
    owner: SessionOwner,
    budget: UiBudget,
    sessions: Sessions,
    executor: Executor,
    retry: (Long) -> Unit,
    cleanup: () -> UiCleanupStatus,
    preflight: (Lease?) -> Unit = {},
): JSONObject {
    val change = sessions.prepareClose(owner, preflight)
    val completed = CountDownLatch(1)
    val receipt = AtomicReference<JSONObject>()
    executor.execute {
        try {
            budget.check()
            sessions.requireAuthorized(owner)
            retry(budget.deadline)
            receipt.set(sessionCloseReceipt(change.previous, cleanup()))
        } catch (error: Exception) {
            receipt.set(sessionCloseReceipt(change.previous, cleanup(), error))
        } finally {
            sessions.finished(change.resource)
            completed.countDown()
        }
    }
    val finished = completed.await(budget.responseRemaining(), TimeUnit.MILLISECONDS)
    return if (finished) {
        receipt.get()
    } else {
        sessionCloseReceipt(
            change.previous,
            cleanup(),
            Rejected("timeout", "Request budget exhausted before session close execution finished"),
        )
    }
}

internal fun sessionCloseReceipt(
    previous: String?,
    cleanup: UiCleanupStatus,
    requestError: Exception? = null,
): JSONObject {
    val ended = if (previous == null) "No current session" else "Session ended"
    val value =
        outcome(
            "session close",
            reason =
                when {
                    cleanup.failure != null -> ended
                    cleanup.complete -> "$ended; UI cleanup confirmed"
                    else -> "$ended; UI cleanup execution has not finished"
                },
            data = json("target" to null, "previousSession" to previous),
        )
    if (cleanup.failure != null) {
        withUiCleanup(value, cleanup.failure)
    } else if (!cleanup.complete) {
        value.setExit(UNCERTAIN_EXIT)
    }
    if (requestError != null) {
        value.put("error", problem(requestError)).setExit(UNCERTAIN_EXIT)
        value.put("reason", value.getString("reason") + "; " + message(requestError))
    }
    return value
}

internal fun attachTaskDisposition(
    result: JSONObject,
    disposition: TaskDisposition?,
): JSONObject {
    if (disposition != null) {
        val data = result.getJSONObject("data")
        val serialized = disposition.toJson()
        data.put("taskResults", serialized.getJSONArray("taskResults"))
    }
    return result
}

internal fun taskReleaseFailureReceipt(
    result: JSONObject,
    previous: Lease?,
    sessions: Sessions,
    cleanupStatus: () -> UiCleanupStatus,
): JSONObject {
    val (retained, cleanup) =
        synchronized(sessions) {
            val retained = previous != null && sessions.isCurrent(previous)
            if (retained) result.getJSONObject("data").put("idleRemainingSeconds", sessions.idleRemainingSeconds(requireNotNull(previous)))
            retained to cleanupStatus()
        }
    result.getJSONObject("data").put("target", if (retained) previous?.target?.json() else JSONObject.NULL)
    if (!retained) {
        val detail = if (cleanup.complete) "work-display cleanup confirmed" else "work-display cleanup unconfirmed"
        result.put("reason", "The original session ended during task processing; $detail")
    }
    cleanup.failure?.let { withUiCleanup(result, it) }
    return result
}

internal class TaskReleaseRefused(
    val receipt: JSONObject,
) : RuntimeException(receipt.getString("reason"))

internal fun releaseDisplayTasks(
    command: String,
    lease: Lease,
    handoffToMain: Boolean,
    confirmedReturnsPublished: (TaskDisposition) -> Unit = {},
    current: () -> Unit,
): TaskDisposition {
    val controller = checkNotNull(lease.taskController) { "A work display must have a task controller" }
    val disposition = controller.release(handoffToMain = handoffToMain, current = current)
    confirmedReturnsPublished(disposition)
    if (!disposition.complete) {
        val serialized = disposition.toJson()
        throw TaskReleaseRefused(
            outcome(
                command,
                Outcome.FAILED,
                "Some tasks were not returned or removed; the work display is retained",
                json(
                    "target" to lease.target.json(),
                    "taskResults" to serialized.getJSONArray("taskResults"),
                ),
            ).put("error", problem(Rejected("taskReturn", "Task return is incomplete; inspect status before continuing"))),
        )
    }
    return disposition
}
