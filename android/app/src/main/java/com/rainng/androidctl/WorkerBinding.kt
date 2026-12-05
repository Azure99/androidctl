package com.rainng.androidctl

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.Executor

internal interface WorkerBinding {
    val mainExecutor: Executor

    fun requireAvailable(forBinding: Boolean = false)

    fun requireShizukuServerBinder(): IBinder

    fun start(ready: () -> Unit)

    fun bind(connection: ServiceConnection)

    fun peekExisting(connection: ServiceConnection): Int

    fun unbind(connection: ServiceConnection)

    fun stop(connection: ServiceConnection?)
}

internal class ShizukuWorkerBinding(
    context: Context,
) : WorkerBinding {
    override val mainExecutor: Executor = context.mainExecutor
    private val args =
        Shizuku
            .UserServiceArgs(ComponentName(context, WorkerService::class.java))
            .tag("androidctl-executor")
            .processNameSuffix("executor")
            .daemon(true)
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    private var ready: () -> Unit = {}
    private val received = Shizuku.OnBinderReceivedListener { ready() }
    private val permission =
        Shizuku.OnRequestPermissionResultListener { _, granted ->
            if (granted == PackageManager.PERMISSION_GRANTED) ready()
        }

    override fun requireAvailable(forBinding: Boolean) {
        if (forBinding) {
            requireShellShizuku()
        } else if (!Shizuku.pingBinder()) {
            throw Rejected("shizukuUnavailable", "Start Shizuku on the device")
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            throw Rejected("shizukuPermission", "Authorize AndroidCtl in Shizuku")
        }
    }

    override fun requireShizukuServerBinder(): IBinder =
        Shizuku.getBinder() ?: throw Rejected("shizukuUnavailable", "Shizuku server Binder is unavailable")

    override fun start(ready: () -> Unit) {
        this.ready = ready
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListenerSticky(received)
    }

    override fun bind(connection: ServiceConnection) = Shizuku.bindUserService(args, connection)

    override fun peekExisting(connection: ServiceConnection): Int = Shizuku.peekUserService(args, connection)

    override fun unbind(connection: ServiceConnection) = Shizuku.unbindUserService(args, connection, false)

    override fun stop(connection: ServiceConnection?) {
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeRequestPermissionResultListener(permission)
        if (connection != null && Shizuku.pingBinder()) unbind(connection)
    }
}

// Used only for one resumed Activity while the Gateway is absent. Shizuku binding ends before Worker calls begin.
internal class ExistingWorkerObservation(
    private val binding: WorkerBinding,
    private val operations: Executor,
    private val received: (ExistingWorkerObservation, WorkerStatus?) -> List<Long>,
    private val failed: (ExistingWorkerObservation, LocalManagementFailure) -> Unit,
    private val completed: (ExistingWorkerObservation) -> Unit,
    private val workerManagement: WorkerManagement? = null,
) : ServiceConnection,
    AutoCloseable {
    @Volatile private var active = true
    private var awaitingBinder = false
    private var bindingRegistered = false
    private var target: IExecutor? = null
    private var observedWorkerId: String? = null

    val connected: Boolean get() = target?.asBinder()?.isBinderAlive == true

    fun queryExistingWorker(request: ExistingWorkerRequest = ExistingWorkerRequest.OBSERVE) {
        if (!active) return
        workerManagement?.beginWorkerObservation()
        val existingVersion =
            try {
                binding.requireAvailable(forBinding = true)
                bindingRegistered = true
                awaitingBinder = true
                binding.peekExisting(this)
            } catch (failure: Exception) {
                val detail =
                    try {
                        close()
                        message(failure)
                    } catch (cleanup: Exception) {
                        "${message(failure)}; ${message(cleanup)}"
                    }
                failed(this, localManagementFailure(failure, details = detail))
                return
            }
        if (existingVersion < 0) {
            try {
                if (request == ExistingWorkerRequest.START_IF_MISSING) {
                    binding.bind(this)
                    return
                }
                close()
                workerManagement?.recordNoExistingWorker()
                received(this, null)
            } catch (failure: Exception) {
                failed(this, localManagementFailure(failure))
            }
        }
    }

    override fun onServiceConnected(
        name: ComponentName,
        binder: IBinder,
    ) {
        if (!active || !awaitingBinder) return
        awaitingBinder = false
        try {
            releaseBinding()
            val existing = IExecutor.Stub.asInterface(binder)
            registerWorkerShizukuServer(existing, binding)
            target = existing
            readAndPublish {
                val observation = readWorkerObservation(existing)
                if (observation.status == null) {
                    observation
                } else {
                    observation.copy(status = WorkerStatus.fromJson(decodeWorkerReply(existing.recoverTaskVisibility())))
                }
            }
        } catch (failure: Exception) {
            failed(this, localManagementFailure(failure))
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        if (!active || !awaitingBinder) return
        awaitingBinder = false
        try {
            releaseBinding()
            failed(this, LocalManagementFailure(details = "Existing executor disconnected before its Binder arrived"))
        } catch (failure: Exception) {
            failed(this, localManagementFailure(failure))
        }
    }

    fun readStatus() {
        val existing = target ?: return
        if (!existing.asBinder().isBinderAlive) return
        readAndPublish { readWorkerObservation(existing) }
    }

    private fun readAndPublish(read: () -> AttachedWorker) {
        val readingTarget = target ?: return
        // Once this source has accepted an identity, later polls can only update it.
        // The first discovery instead captures the owner it may replace.
        val expectedWorkerId = observedWorkerId ?: workerManagement?.captureWorkerIdForObservation()
        operations.execute {
            if (!active) return@execute
            try {
                val observation = read()
                binding.mainExecutor.execute publish@{
                    if (!active) return@publish
                    if (target !== readingTarget) return@publish
                    if (!readingTarget.asBinder().isBinderAlive) return@publish
                    try {
                        val existing = readingTarget
                        val accepted =
                            workerManagement?.publishExistingWorkerObservation(existing, observation, expectedWorkerId) {
                                dispatchWorkerExit(existing, it)
                            }
                        if (accepted == false) return@publish
                        observedWorkerId = observation.workerId
                        val status = observation.status
                        val terminalIds = received(this, status)
                        if (status == null) completed(this) else acknowledgeAndComplete(status, terminalIds)
                    } catch (failure: Exception) {
                        failed(this, localManagementFailure(failure))
                        completed(this)
                    }
                }
            } catch (failure: Exception) {
                binding.mainExecutor.execute report@{
                    if (!active) return@report
                    if (target?.asBinder()?.isBinderAlive == false) return@report
                    workerManagement?.clearCurrentStatusForBinder(readingTarget.asBinder())
                    failed(this, localManagementFailure(failure))
                    completed(this)
                }
            }
        }
    }

    private fun acknowledgeAndComplete(
        status: WorkerStatus,
        terminalIds: List<Long>,
    ) {
        val existing = target ?: return
        operations.execute {
            try {
                for (terminalId in terminalIds) {
                    decodeWorkerReply(existing.acknowledgeTaskReturnTerminal(status.workerId, terminalId))
                }
            } catch (failure: Exception) {
                binding.mainExecutor.execute { if (active) failed(this, localManagementFailure(failure)) }
            } finally {
                binding.mainExecutor.execute { if (active) completed(this) }
            }
        }
    }

    override fun close() {
        active = false
        awaitingBinder = false
        target = null
        releaseBinding()
    }

    private fun releaseBinding() {
        if (!bindingRegistered) return
        binding.unbind(this)
        bindingRegistered = false
    }
}

internal enum class ExistingWorkerRequest { OBSERVE, START_IF_MISSING }
