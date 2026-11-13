package com.rainng.androidctl

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.Executor

internal interface WorkerBinding {
    val mainExecutor: Executor

    fun requireAvailable(forBinding: Boolean = false)

    fun start(ready: () -> Unit)

    fun bind(connection: ServiceConnection)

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

    override fun start(ready: () -> Unit) {
        this.ready = ready
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListenerSticky(received)
    }

    override fun bind(connection: ServiceConnection) = Shizuku.bindUserService(args, connection)

    override fun unbind(connection: ServiceConnection) = Shizuku.unbindUserService(args, connection, false)

    override fun stop(connection: ServiceConnection?) {
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeRequestPermissionResultListener(permission)
        if (connection != null && Shizuku.pingBinder()) unbind(connection)
    }
}
