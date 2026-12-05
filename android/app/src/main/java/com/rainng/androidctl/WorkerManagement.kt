package com.rainng.androidctl

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.Executor

// Owns the App's verified Worker attachment, exit observations and terminal-notification history.
internal class WorkerManagement(
    private val getString: (Int) -> String,
    private val scheduleTimeout: (Long, () -> Unit) -> Unit = { delayMs, action ->
        Handler(Looper.getMainLooper()).postDelayed({ action() }, delayMs)
    },
    private val stopRequests: Executor = NetworkGateway.pool("executor-stop", 1),
    private val forceRequests: Executor = NetworkGateway.pool("executor-force", 1),
    private val notifyExit: (ControllerNotificationContent) -> Unit = {},
) {
    private var observedWorker: ObservedWorker? = null
    private val terminalNotifications = ControllerNotification()

    var operation: ExecutorExitOperation? by mutableStateOf(null)
        private set

    var attachedWorker: AttachedWorker? by mutableStateOf(null)
        private set

    // True only after a missing-service observation or Binder death, until another observation/bind starts.
    var executorNotRunning: Boolean by mutableStateOf(false)
        private set

    @Synchronized fun beginWorkerObservation() {
        executorNotRunning = false
    }

    @Synchronized fun recordNoExistingWorker() {
        if (attachedWorker == null) executorNotRunning = true
    }

    var notificationFailure: String? by mutableStateOf(null)
        private set

    @Synchronized fun captureWorkerIdForObservation(): String? = attachedWorker?.workerId ?: operation?.workerId

    @Synchronized fun acceptBoundWorker(
        target: IExecutor,
        worker: AttachedWorker,
        dispatchExit: (ExecutorExitAction) -> Unit,
    ): Boolean {
        if (!target.asBinder().isBinderAlive) return false
        return publishAcceptedWorker(target, worker, dispatchExit)
    }

    @Synchronized fun publishExistingWorkerObservation(
        target: IExecutor,
        worker: AttachedWorker,
        expectedWorkerId: String?,
        dispatchExit: (ExecutorExitAction) -> Unit,
    ): Boolean {
        if (!target.asBinder().isBinderAlive) return false
        val currentWorkerId = captureWorkerIdForObservation()
        if (currentWorkerId != expectedWorkerId && currentWorkerId != worker.workerId) return false
        return publishAcceptedWorker(target, worker, dispatchExit)
    }

    private fun publishAcceptedWorker(
        target: IExecutor,
        worker: AttachedWorker,
        dispatchExit: (ExecutorExitAction) -> Unit,
    ): Boolean {
        if (operation?.workerId != worker.workerId) operation = null
        executorNotRunning = false
        attachedWorker = worker
        val current = observedWorker
        if (current?.workerId == worker.workerId) {
            current.recordSuccessfulStatusBeforeExit(worker.status)
            return true
        }
        val observed = ObservedWorker(target, worker, dispatchExit)
        observedWorker = observed
        try {
            target.asBinder().linkToDeath({ recordWorkerDeath(observed) }, 0)
        } catch (_: RemoteException) {
            recordWorkerDeath(observed)
        }
        return !observed.deathReported
    }

    @Synchronized fun updateStatus(
        workerId: String,
        status: WorkerStatus?,
    ) {
        val observed = observedWorker ?: return
        if (observed.workerId != workerId) return
        observed.recordSuccessfulStatusBeforeExit(status)
        attachedWorker = attachedWorker?.copy(status = status)
    }

    @Synchronized fun bindUpdateReplacement(
        workerId: String,
        binder: IBinder,
        bindReplacement: () -> Unit,
    ) {
        val replaced =
            observedWorker ?: throw ConnectionRejection(code = "workerUnavailable", messages = ConnectionMessages.NO_LONGER_ATTACHED)
        if (replaced.workerId != workerId || replaced.target.asBinder() !== binder) {
            throw ConnectionRejection(code = "staleWorker", messages = ConnectionMessages.CHANGED_BEFORE_REPLACEMENT)
        }
        if (!binder.isBinderAlive) {
            throw ConnectionRejection(code = "workerUnavailable", messages = ConnectionMessages.DIED_BEFORE_REPLACEMENT)
        }
        // The death callback uses this monitor too. Only a successful binding RPC
        // confirms the replacement request; a lost reply leaves its source unknown.
        bindReplacement()
        replaced.updateReplacementRequested = true
    }

    @Synchronized fun clearCurrentStatusForBinder(binder: IBinder) {
        val observed = observedWorker ?: return
        if (observed.target.asBinder() !== binder) return
        attachedWorker = attachedWorker?.copy(status = null)
    }

    private fun beginExit(workerId: String): ExecutorExitOperation {
        val request =
            ExecutorExitOperation(
                workerId = workerId,
                state = ExecutorExitState.REQUESTED,
            )
        operation = request
        return request
    }

    fun requestExit(
        workerId: String,
        action: ExecutorExitAction,
    ) {
        val observed: ObservedWorker
        val request: ExecutorExitOperation
        synchronized(this) {
            observed = observedWorker ?: throw Rejected("workerUnavailable", ConnectionMessages.NO_LONGER_ATTACHED.management)
            if (observed.workerId != workerId) throw Rejected("staleWorker", "Executor changed; review it before requesting exit")
            if (operation?.state == ExecutorExitState.REQUESTED) return
            request = beginExit(workerId)
            observed.requestedExit = request
            scheduleTimeout(EXIT_CONFIRMATION_MS) { markExitUnconfirmed(request) }
        }
        val requests =
            when (action) {
                ExecutorExitAction.STOP_IDLE -> stopRequests
                ExecutorExitAction.FORCE -> forceRequests
            }
        try {
            requests.execute {
                try {
                    observed.dispatchExit(action)
                    if (!observed.target.asBinder().isBinderAlive) recordWorkerDeath(observed)
                } catch (_: RemoteException) {
                    // A synchronous reply can be lost when the accepted exit kills the Binder.
                    if (!observed.target.asBinder().isBinderAlive) recordWorkerDeath(observed)
                } catch (failure: Exception) {
                    recordRequestFailure(observed, request, failure)
                }
            }
        } catch (failure: Exception) {
            recordRequestFailure(observed, request, failure)
        }
    }

    @Synchronized fun expectsExit(workerId: String): Boolean {
        val current = operation ?: return false
        if (current.workerId != workerId || current.origin != ExecutorExitOrigin.REQUESTED) return false
        return current.state != ExecutorExitState.BUSY && current.state != ExecutorExitState.FAILED
    }

    @Synchronized fun publishTerminal(
        workerId: String,
        terminal: TaskReturnTerminalStatus,
        send: () -> Unit,
    ): Boolean {
        val observed = observedWorker ?: return false
        if (observed.workerId != workerId || observed.deathReported) return false
        if (!observed.target.asBinder().isBinderAlive) return false
        terminalNotifications.publishTerminal(workerId, terminal, send)
        return true
    }

    @Synchronized private fun markExitUnconfirmed(request: ExecutorExitOperation) {
        if (operation !== request) return
        if (request.state != ExecutorExitState.REQUESTED) return
        request.state = ExecutorExitState.UNCONFIRMED
    }

    @Synchronized private fun recordRequestFailure(
        observed: ObservedWorker,
        request: ExecutorExitOperation,
        failure: Exception,
    ) {
        if (observed.requestedExit !== request) return
        if (observed.deathReported) return
        observed.requestedExit = null
        if (operation !== request) return
        val busy = failure is Rejected && failure.code == "busy"
        request.state = if (busy) ExecutorExitState.BUSY else ExecutorExitState.FAILED
        request.failure = if (busy) null else localManagementFailure(failure)
    }

    private fun recordWorkerDeath(observed: ObservedWorker) {
        val status: WorkerStatus?
        val origin: ExecutorExitOrigin
        val published: List<TaskReturnTerminalStatus>
        synchronized(this) {
            if (observed.deathReported) return
            observed.deathReported = true
            status = observed.lastSuccessfulStatus
            origin =
                when {
                    observed.updateReplacementRequested -> ExecutorExitOrigin.UPDATE_REPLACEMENT
                    observed.requestedExit != null -> ExecutorExitOrigin.REQUESTED
                    else -> ExecutorExitOrigin.UNEXPECTED
                }
            published = terminalNotifications.removePublishedTerminals(observed.workerId)
            if (observedWorker === observed) {
                observedWorker = null
                attachedWorker = null
                executorNotRunning = true
                val request = operation
                if (request?.workerId == observed.workerId) {
                    request.state = ExecutorExitState.STOPPED
                    request.origin = origin
                } else {
                    operation =
                        ExecutorExitOperation(
                            workerId = observed.workerId,
                            state = ExecutorExitState.STOPPED,
                            origin = origin,
                        )
                }
            }
        }
        try {
            val content = executorExitNotificationContent(status, origin, published, getString)
            if (content != null) notifyExit(content)
        } catch (failure: Exception) {
            notificationFailure = message(failure)
        }
    }

    private class ObservedWorker(
        val target: IExecutor,
        initial: AttachedWorker,
        val dispatchExit: (ExecutorExitAction) -> Unit,
    ) {
        val workerId = initial.workerId
        var lastSuccessfulStatus: WorkerStatus? = null
            private set
        var requestedExit: ExecutorExitOperation? = null
        var updateReplacementRequested = false
        var deathReported = false

        init {
            recordSuccessfulStatusBeforeExit(initial.status)
        }

        fun recordSuccessfulStatusBeforeExit(status: WorkerStatus?) {
            if (status == null || status.isStopping) return
            lastSuccessfulStatus = status
        }
    }

    companion object {
        const val EXIT_CONFIRMATION_MS = 5000L
        private var applicationOwner: WorkerManagement? = null

        @Synchronized fun get(context: Context): WorkerManagement {
            val existing = applicationOwner
            if (existing != null) return existing
            val application = context.applicationContext
            return WorkerManagement(
                getString = application::getString,
                notifyExit = { publishExecutorExitNotification(application, it) },
            ).also { applicationOwner = it }
        }
    }
}

internal class ExecutorExitOperation(
    val workerId: String,
    state: ExecutorExitState,
    origin: ExecutorExitOrigin = ExecutorExitOrigin.REQUESTED,
) {
    var state: ExecutorExitState by mutableStateOf(state)
    var failure: LocalManagementFailure? by mutableStateOf(null)
    var origin: ExecutorExitOrigin = origin
}

internal enum class ExecutorExitState { REQUESTED, UNCONFIRMED, STOPPED, BUSY, FAILED }

internal enum class ExecutorExitAction { STOP_IDLE, FORCE }

internal enum class ExecutorExitOrigin { REQUESTED, UNEXPECTED, UPDATE_REPLACEMENT }
