package com.rainng.androidctl

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Keep
class WorkerService(
    context: Context,
) : IExecutor.Stub() {
    private val systemServer =
        requireNotNull(HiddenApi.serviceBinder.invoke(null, "activity") as IBinder?) { "System activity service is unavailable" }

    private val appUid = context.applicationInfo.uid
    private val workerLock = WorkerLock()
    private val workerId = token()
    private val taskEvents = TaskReturnEvents(java.io.File(workerLock.directory, "task-return.log"), workerId)
    private val sessions: Sessions =
        Sessions(
            now = SystemClock::elapsedRealtime,
            cleanupFailure = { ui.cleanupFailure },
            rejectPendingTaskReturns = { ui.throwIfTaskReturnPending() },
            clearLeaseUi = { lease -> ui.clear(lease) },
        )
    private val ui: UiBackend = UiBackend(context, sessions, workerId, taskReturnEvent = taskEvents::record)
    private val exit = WorkerExit(ui, taskEvents::record, Runtime.getRuntime()::halt, sessions::invalidateSessionAndStopForExit)
    private val processLifetime = WorkerProcessLifetime(::requestExit)
    private val shell = ShellJobs(context, sessions, workerLock.directory, workerLock::check)
    private val files = FileJobs(sessions)
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "androidctl-idle") }
    private val maintenanceFailures = ConcurrentHashMap<String, String>()

    init {
        systemServer.linkToDeath({ requestExit(WorkerExitReason.SYSTEM_SERVICE_DIED) }, 0)
        processLifetime.installShutdownHook()
        installBoundedFailureExit()
        maintenance("sessionExpiry", sessions::expire)
        maintenance("fileExpiry", files::expire)
    }

    // RuntimeInit's default handler kills this shell process immediately. The
    // Worker must first return tasks within its exit deadline, then terminate.
    @SuppressLint("DefaultUncaughtExceptionDelegation")
    private fun installBoundedFailureExit() {
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            taskEvents.record("uncaughtWorkerError", json("error" to problem(error)))
            requestExit(WorkerExitReason.UNCAUGHT_ERROR)
        }
    }

    // Unexpected failure ends only this periodic responsibility and remains visible.
    private fun maintenance(
        name: String,
        action: () -> Unit,
    ) {
        timer.scheduleWithFixedDelay({
            try {
                action()
            } catch (error: Exception) {
                maintenanceFailures[name] = "Periodic maintenance stopped: $error"
                throw error
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    override fun status(): String = guarded { status(sessions.localStatus()) }

    override fun observeShizukuServer(serverBinder: IBinder): String =
        guarded {
            processLifetime.observeShizukuServer(serverBinder)
            accepting()
            json("observing" to true)
        }

    override fun call(request: String): String =
        guarded {
            val body = JSONObject(request)
            val deadline = body.getLong("deadlineMs")
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw Rejected("timeout", "Request budget exhausted before worker dispatch")
            }
            val method = body.getString("method")
            val owner = SessionOwner(body.getString("pairingId"), body.getString("session"), body.getString("pairingName"))
            sessions.requireAuthorized(owner)
            if (method == "status") {
                outcome(method, data = status(sessions.callerStatus(owner), owner))
            } else {
                if (method !in RpcMethods.ALLOWED_WHILE_STOPPING) accepting()
                dispatch(owner, method, body.getJSONObject("args"), deadline)
            }
        }

    private fun dispatch(
        owner: SessionOwner,
        method: String,
        args: JSONObject,
        deadline: Long,
    ): JSONObject =
        when (method) {
            "file.begin" -> files.start(owner, args)
            "file.get", "file.cancel", "file.chunk", "file.finish" -> files.call(owner, method, args)
            "shell.start" -> shell.start(owner, args)
            "job.get" -> shell.get(owner, args)
            "job.cancel" -> shell.cancel(owner, args)
            "output.read" -> shell.output(owner, args)
            in RpcMethods.SESSION_COMMANDS -> ui.targets.execute(owner, method, args, deadline)
            "ui.read" -> ui.delivery.read(owner, args)
            in RpcMethods.DEVICE_UI_COMMANDS -> ui.wake(owner, args, deadline)
            in RpcMethods.UI_COMMANDS -> ui.execute(owner, method, args, deadline)
            else -> throw Rejected("method", "Unsupported worker method")
        }

    override fun release(
        expectedWorkerId: String,
        leaseId: Long,
    ): String =
        managed {
            if (expectedWorkerId != workerId) {
                throw Rejected("sessionChanged", "The displayed worker has changed; refresh first")
            }
            sessions.releaseLocal(leaseId)
        }

    override fun revoke(pairingId: String): String =
        managed {
            sessions.revoke(pairingId)
            shell.revoke(pairingId)
            files.revoke(pairingId)
        }

    override fun reconcile(allowedPairings: String): String =
        managed {
            val values = JSONArray(allowedPairings)
            val allowed = (0 until values.length()).map(values::getString).toSet()
            val retained = sessions.retainedPairings() + shell.retainedPairings() + files.retainedPairings()
            for (pairing in retained - allowed) {
                sessions.revoke(pairing)
                shell.revoke(pairing)
                files.revoke(pairing)
            }
        }

    override fun prepareStop(): String =
        guarded {
            val receivedAt = SystemClock.elapsedRealtime()
            val until =
                requestIdleWorkerExit(
                    sessions = sessions,
                    receivedAt = receivedAt,
                    prepareShellStop = shell::prepareStop,
                    prepareFileStop = files::prepareStop,
                    requestExit = ::requestExit,
                )
            json("accepted" to true, "workerId" to workerId, "deadlineElapsedMs" to until)
        }

    override fun acknowledgeTaskReturnTerminal(
        expectedWorkerId: String,
        terminalId: Long,
    ): String =
        guarded {
            if (expectedWorkerId != workerId) throw Rejected("sessionChanged", "Worker changed before task return acknowledgement")
            ui.taskReturns.acknowledgeTerminal(terminalId)
            json("acknowledged" to true, "workerId" to workerId, "terminalId" to terminalId)
        }

    override fun recoverTaskVisibility(): String =
        guarded {
            ui.taskReturns.recoverVisibility(SystemClock.elapsedRealtime() + RECOVERY_MS)
            status(sessions.localStatus())
        }

    private fun requestExit(
        reason: WorkerExitReason,
        receivedAt: Long = SystemClock.elapsedRealtime(),
    ): Long {
        val until = exit.request(reason, receivedAt)
        timer.shutdownNow()
        return until
    }

    private fun managed(action: () -> Unit): String =
        guarded {
            action()
            status(sessions.localStatus())
        }

    override fun destroy() {
        val receivedAt = SystemClock.elapsedRealtime()
        if (Binder.getCallingUid() != appUid && Binder.getCallingUid() != Process.SHELL_UID) throw SecurityException("caller")
        requestExit(WorkerExitReason.FORCE, receivedAt)
    }

    private fun accepting() {
        if (sessions.stopped) throw Rejected("stopping", "Worker is stopping")
        processLifetime.requireObservedShizukuServer()
        workerLock.check()
    }

    private fun status(
        session: JSONObject,
        owner: SessionOwner? = null,
    ): JSONObject {
        val displays = ui.workDisplayStatus()
        return json(
            "version" to BuildConfig.VERSION_NAME,
            "buildIdentity" to BuildConfig.BUILD_IDENTITY,
            "uid" to Process.myUid(),
            "workerId" to workerId,
            "worker" to if (sessions.stopped) "stopping" else "ready",
            "session" to session,
            "mainDisplay" to ui.deviceFacts(),
            "mainProtection" to displays.getJSONObject("mainProtection"),
            "workDisplays" to displays.getJSONArray("workDisplays"),
            "sampledAtElapsedMs" to SystemClock.elapsedRealtime(),
            "sampledAtEpochMs" to System.currentTimeMillis(),
            "finalHandlings" to ui.taskReturns.terminalStatus(),
            "taskVisibilityWarning" to ui.taskVisibilityWarning(),
            "helpers" to shell.snapshot(owner),
            "capabilities" to ui.capabilities(owner),
            "diagnostics" to
                json(
                    "uiCleanup" to ui.cleanupFailure,
                    "notificationCleanup" to ui.notificationCleanupFailure,
                    "maintenance" to JSONObject(maintenanceFailures),
                ),
        )
    }

    private companion object {
        const val RECOVERY_MS = 2000L
    }

    // Binder returns structured platform failures to the gateway.
    private fun guarded(action: () -> JSONObject): String =
        try {
            if (Binder.getCallingUid() != appUid) throw SecurityException("Only the gateway App can call this worker")
            encodeWorkerResult(action())
        } catch (error: Exception) {
            json("error" to problem(error), "uncertain" to uncertain(error)).toString()
        }
}

/** Both job registries remain guarded until session admission is atomically closed. */
internal fun requestIdleWorkerExit(
    sessions: Sessions,
    receivedAt: Long,
    prepareShellStop: (action: () -> Unit) -> Unit,
    prepareFileStop: (action: () -> Unit) -> Unit,
    requestExit: (reason: WorkerExitReason, receivedAt: Long) -> Long,
): Long {
    if (sessions.hasActiveResources) throw Rejected("busy", "Active commands must finish before stopping the idle worker")
    var until = 0L
    prepareShellStop {
        prepareFileStop {
            sessions.reserveIdleExit()
            until = requestExit(WorkerExitReason.STOP_IDLE, receivedAt)
        }
    }
    return until
}
