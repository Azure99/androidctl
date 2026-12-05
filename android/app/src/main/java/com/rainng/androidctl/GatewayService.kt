package com.rainng.androidctl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class GatewayService : Service() {
    @Volatile private var network: NetworkGateway? = null

    @Volatile private var worker: WorkerConnection? = null

    @Volatile private var identity: DeviceIdentity? = null

    @Volatile private var pairings: Pairings? = null
    private val pendingRevocations = linkedSetOf<String>()
    private val management = NetworkGateway.pool("management", 1)
    private val statusHandler = Handler(Looper.getMainLooper())
    private val controllerNotification = ControllerNotification()
    private val taskReturnNotifications = TaskReturnNotifications(this)
    private val workerManagement by lazy { WorkerManagement.get(this) }
    private var pendingVisibilityRecovery: (() -> Unit)? = null

    @Volatile private var stoppedSession: SessionStopAction? = null
    private val sessionStopReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                val action = SessionStopAction.fromIntent(intent) ?: return
                releaseSession(action.workerId, action.leaseId) { stoppedSession = action }
            }
        }
    private val observeWorker =
        Runnable {
            if (current !== this || stopping) return@Runnable
            enqueueManagement(completed = ::scheduleWorkerObservation, failed = { workerObservationError = it }) {
                val connection = worker
                if (connection?.isAttachedWorkerAlive() == true) {
                    connection.refreshStatus()
                    workerObservationError = null
                    publishManagementStatus()
                    publishTaskReturnTerminalsAndAcknowledgeRead(connection)
                }
            }
        }
    private val notificationIntent by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }

    @Volatile private var stopping = false

    @Volatile private var error: LocalManagementFailure? = null

    @Volatile private var workerObservationError: LocalManagementFailure? = null

    @Volatile private var stopFailure: LocalManagementFailure? = null
    private var stopOwner: Thread? = null
    private var pendingDetach: FutureTask<Unit>? = null

    override fun onCreate() {
        super.onCreate()
        showForegroundNotification()
        registerReceiver(sessionStopReceiver, SessionStopAction.createIntentFilter(), RECEIVER_NOT_EXPORTED)
        synchronized(lifecycleGate) {
            if (current != null) {
                stopSelf()
                return
            }
            current = this
        }
        publishStatus()
        enqueueManagementCommand(action = ::initializeManagedResources)
        statusHandler.post(observeWorker)
    }

    private fun showForegroundNotification() {
        deleteLegacyDeviceConnectionChannel(this)
        val notifications = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, getString(R.string.gateway_channel), NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(null, null)
        channel.enableVibration(false)
        notifications.createNotificationChannel(channel)
        val content = controllerNotificationContent()
        controllerNotification.publish(content) { startForeground(NOTIFICATION, foregroundNotification(content)) }
    }

    private fun controllerNotificationContent(): ControllerNotificationContent {
        val executor = workerManagement.attachedWorker
        if (executor?.status?.session?.leaseId != null) stoppedSession = null
        val returns =
            executor
                ?.status
                ?.taskReturns
                ?.let(taskReturnNotifications::managementMessages)
                .orEmpty()
        return controllerNotificationContent(
            executor = executor,
            stoppedSession = stoppedSession,
            taskReturnMessages = returns,
            getString = ::getString,
            executorNotRunning = workerManagement.executorNotRunning,
        )
    }

    private fun foregroundNotification(content: ControllerNotificationContent): Notification =
        Notification
            .Builder(this, CHANNEL)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.text))
            .setOnlyAlertOnce(true)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(notificationIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .apply {
                content.sessionStop?.let { action ->
                    val stop = action.createPendingIntent(this@GatewayService)
                    addAction(
                        Notification.Action
                            .Builder(null, getString(R.string.controller_stop), stop)
                            .setAuthenticationRequired(false)
                            .build(),
                    )
                }
            }.build()

    private fun publishNotification() {
        if (current !== this || stopping) return
        mainExecutor.execute {
            if (current !== this || stopping) return@execute
            try {
                val content = controllerNotificationContent()
                controllerNotification.publish(content) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, foregroundNotification(content))
                }
            } catch (failure: Exception) {
                error = LocalManagementFailure(details = "Notification update failed: ${message(failure)}")
                publishManagementStatus()
            }
        }
    }

    private fun scheduleWorkerObservation() {
        if (current === this && !stopping) statusHandler.postDelayed(observeWorker, WORKER_STATUS_MS)
    }

    private fun initializeManagedResources() {
        val newIdentity = DeviceIdentity(this)
        val newPairings = Pairings.get(this)
        val newWorker =
            WorkerConnection(
                ShizukuWorkerBinding(this),
                { newPairings.list().map { it.id } },
                {
                    enqueueManagement {
                        runAllManagementActions(::recoverRequestedTaskVisibility, ::replayRevocations)
                    }
                },
                ::publishStatus,
                workerManagement = workerManagement,
            )
        synchronized(lifecycleGate) {
            if (stopping) return
            identity = newIdentity
            pairings = newPairings
            worker = newWorker
        }
        newWorker.start()
        if (!stopping) startNetwork()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_NOT_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    fun refreshAndRecover() {
        if (stopping) {
            stopAsync()
            return
        }
        enqueueManagementCommand {
            runAllManagementActions(::recoverNetwork, ::refreshWorker)
        }
    }

    private fun runAllManagementActions(vararg actionsInOrder: () -> Unit) {
        val failures = mutableListOf<Exception>()
        for (action in actionsInOrder) {
            try {
                action()
            } catch (failure: Exception) {
                failures.add(failure)
            }
        }
        if (failures.size == 1) throw failures.single()
        if (failures.isNotEmpty()) {
            throw LocalManagementException(
                combinedManagementFailure(failures.map { localManagementFailure(it) }),
            )
        }
    }

    private fun recoverNetwork() {
        val previous = network
        if (previous != null && previous.state == GatewayState.FAILED) {
            previous.stop()
            network = null
        }
        if (network == null) startNetwork()
    }

    private fun refreshWorker() {
        val connection = worker
        val alive = connection?.isAttachedWorkerAlive() == true
        if (!alive) connection?.bind()
        val hasPending = synchronized(pendingRevocations) { pendingRevocations.isNotEmpty() }
        if (hasPending) {
            replayRevocations()
        } else if (alive) {
            connection.refreshStatus()
        }
    }

    fun openPairingWindow(finished: () -> Unit) =
        enqueueManagementCommand {
            requireNotNull(network).openPairing()
            finished()
        }

    fun revoke(id: String) {
        Pairings.get(this).revoke(id)
        synchronized(pendingRevocations) { pendingRevocations.add(id) }
        publishStatus()
        enqueueManagementCommand(action = ::replayRevocations)
    }

    // Each explicit event attempts every pending UUID once, retaining failures.
    private fun replayRevocations() {
        val pending = synchronized(pendingRevocations) { pendingRevocations.toList() }
        val failuresByPairing = linkedMapOf<String, LocalManagementFailure>()
        for (id in pending) {
            try {
                network?.disconnectPairing(id)
                val connection = worker ?: throw Rejected("workerUnavailable", "Executor is unavailable")
                connection.manage { it.revoke(id) }
                synchronized(pendingRevocations) { pendingRevocations.remove(id) }
            } catch (failure: Exception) {
                failuresByPairing[id] = localManagementFailure(failure)
            }
        }
        if (failuresByPairing.isNotEmpty()) {
            throw LocalManagementException(revocationConfirmationFailure(failuresByPairing))
        }
    }

    fun requestCertificate(received: (String) -> Unit) = enqueueManagement { received(requireNotNull(identity).pem) }

    // Only a failure before renewal may claim the certificate was not renewed.
    fun renewCertificate() =
        enqueueManagementCommand {
            val previous = network
            try {
                previous?.stop()
            } catch (failure: Exception) {
                throw Rejected(
                    "gatewayStopping",
                    "Certificate not renewed: ${message(failure)}",
                )
            }
            network = null
            requireNotNull(identity).renew()
            startNetwork()
        }

    private fun startNetwork() {
        val candidate = NetworkGateway(requireNotNull(identity), requireNotNull(pairings), requireNotNull(worker)) { publishStatus() }
        synchronized(lifecycleGate) {
            network = candidate
            if (stopping) candidate.beginStop() else candidate.start()
        }
    }

    fun releaseSession(
        workerId: String,
        leaseId: Long,
        released: () -> Unit = {},
    ) = enqueueManagementCommand {
        requireNotNull(worker).manage { it.release(workerId, leaseId) }
        released()
    }

    fun recoverTaskVisibility(afterGatewayDetached: () -> Unit) {
        synchronized(lifecycleGate) {
            if (current === this) {
                pendingVisibilityRecovery = afterGatewayDetached
                enqueueManagementCommand(action = ::recoverRequestedTaskVisibility)
                return
            }
        }
        mainExecutor.execute(afterGatewayDetached)
    }

    private fun recoverRequestedTaskVisibility() {
        val connection = worker ?: return
        if (!connection.isAttachedWorkerAlive()) return
        synchronized(lifecycleGate) {
            if (stopping || pendingVisibilityRecovery == null) return
            pendingVisibilityRecovery = null
        }
        connection.manage { it.recoverTaskVisibility() }
        publishManagementStatus()
        publishTaskReturnTerminalsAndAcknowledgeRead(connection)
    }

    private fun publishTaskReturnTerminalsAndAcknowledgeRead(connection: WorkerConnection) {
        val observed = connection.readAttachedWorker()?.status ?: return
        val publication = FutureTask { taskReturnNotifications.publishTerminals(observed) }
        mainExecutor.execute(publication)
        val terminalIds = publication.get()
        for (terminalId in terminalIds) {
            connection.acknowledgeTaskReturnTerminal(observed.workerId, terminalId)
        }
    }

    // Successful commands clear management errors; plain enqueueManagement calls retain them.
    private fun enqueueManagementCommand(
        executor: java.util.concurrent.ThreadPoolExecutor = management,
        action: () -> Unit,
    ) = enqueueManagement(executor = executor) {
        action()
        error = null
    }

    // Local management reports platform and persistence failures to the UI.
    private fun enqueueManagement(
        executor: java.util.concurrent.ThreadPoolExecutor = management,
        completed: () -> Unit = {},
        failed: (LocalManagementFailure) -> Unit = { error = it },
        action: () -> Unit,
    ) {
        if (stopping) return
        try {
            executor.execute {
                synchronized(lifecycleGate) { if (stopping) return@execute }
                try {
                    action()
                } catch (failure: Exception) {
                    failed(localManagementFailure(failure))
                }
                publishStatus()
                completed()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            failed(LocalManagementFailure(details = "Management is busy"))
            publishStatus()
            completed()
        }
    }

    private fun publishStatus() {
        publishManagementStatus()
        publishNotification()
    }

    private fun publishManagementStatus() {
        if (current !== this) return
        val managementError = error ?: workerObservationError
        val gateway = network?.snapshot()
        val executor = worker?.readAttachedWorker()
        val workerError = worker?.readManagementFailure()
        val deviceId = identity?.id
        val revocations = synchronized(pendingRevocations) { pendingRevocations.toList() }
        synchronized(lifecycleGate) {
            if (current !== this) return
            val stopError = stopFailure
            val gatewayStatus =
                if (stopping) {
                    val state = if (stopError == null) GatewayState.STOPPING else GatewayState.FAILED
                    GatewayStatus(state, stopError)
                } else {
                    gateway ?: GatewayStatus(if (managementError != null) GatewayState.FAILED else GatewayState.STARTING)
                }
            status.value =
                ManagementState(
                    gateway = gatewayStatus,
                    executor = executor,
                    failure = stopError ?: managementError ?: gatewayStatus.failure ?: workerError,
                    deviceId = deviceId,
                    pendingRevocations = revocations,
                )
        }
    }

    // Failure cannot publish a false stopped state.
    override fun onDestroy() {
        unregisterReceiver(sessionStopReceiver)
        if (current === this) {
            beginStopping()
            stopAsync()
        }
        super.onDestroy()
    }

    private fun beginStopping() {
        synchronized(lifecycleGate) {
            stopping = true
            network?.beginStop()
        }
        statusHandler.removeCallbacks(observeWorker)
        management.queue.clear()
        management.shutdown()
    }

    // A blocked platform cleanup retains this owner and publishes failure.
    private fun stopAsync() {
        synchronized(lifecycleGate) {
            if (stopOwner?.isAlive == true || current !== this) return
            stopFailure = null
            val deadline = SystemClock.elapsedRealtime() + NetworkGateway.STOP_MS
            stopOwner =
                Thread({
                    try {
                        publishStatus()
                        awaitManagedResources(deadline)
                        detachWorker(deadline)
                        val recoveryAfterDetach =
                            synchronized(lifecycleGate) {
                                current = null
                                status.value = ManagementState()
                                val requested = pendingVisibilityRecovery
                                pendingVisibilityRecovery = null
                                requested
                            }
                        if (recoveryAfterDetach != null) mainExecutor.execute { recoveryAfterDetach() }
                    } catch (failure: Exception) {
                        stopFailure = localManagementFailure(failure)
                        publishStatus()
                    }
                }, "androidctl-gateway-stop").also { it.start() }
        }
    }

    private fun awaitManagedResources(deadline: Long) {
        val remaining = maxOf(0, deadline - SystemClock.elapsedRealtime())
        if (!management.awaitTermination(remaining, TimeUnit.MILLISECONDS)) {
            throw Rejected(
                "gatewayStopping",
                "Stop incomplete: management is still active; use Refresh status after work ends",
            )
        }
        network?.stop(deadline)
    }

    @Suppress("SwallowedException", "UnsafeCallOnNullableType") // FutureTask wraps the original failure as a non-null cause.
    private fun detachWorker(deadline: Long) {
        if (pendingDetach == null) {
            worker?.let { connection ->
                val task = FutureTask { connection.detach() }
                mainExecutor.execute(task)
                pendingDetach = task
            }
        }
        try {
            pendingDetach?.get(maxOf(0, deadline - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw Rejected(
                "gatewayStopping",
                "Stop incomplete: executor detach is still active; use Refresh status after work ends",
            )
        } catch (failure: ExecutionException) {
            pendingDetach = null
            throw failure.cause!!
        }
    }

    override fun dump(
        fd: FileDescriptor,
        writer: PrintWriter,
        args: Array<out String>,
    ) {
        writer.println(status.value.toJson(pairings?.list()))
    }

    companion object {
        private val lifecycleGate = Any()

        @Volatile var current: GatewayService? = null
            private set
        internal val status = MutableStateFlow(ManagementState())
        private const val CHANNEL = "androidctl-controller"
        private const val NOTIFICATION = 1
        private const val WORKER_STATUS_MS = 2000L
    }
}
