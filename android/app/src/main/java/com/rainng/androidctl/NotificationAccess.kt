package com.rainng.androidctl

import android.content.ComponentName
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.service.notification.StatusBarNotification

// Each instance owns one listener, including register calls that throw after registration.
internal class NotificationAccess(
    private val registerCall: () -> Unit,
    private val readCall: (Array<String>?) -> List<StatusBarNotification>,
    private val unregisterCall: () -> Unit,
) {
    var possibleRegistered = false
        private set

    fun register() {
        possibleRegistered = true
        registerCall()
    }

    fun read(keys: Array<String>?): List<StatusBarNotification> = readCall(keys)

    fun registrationMissing() {
        possibleRegistered = false
    }

    fun unregister() {
        if (!possibleRegistered) return
        unregisterCall()
        possibleRegistered = false
    }

    companion object {
        fun prepare(): NotificationAccess {
            // Resolve all local metadata before creating a remote cleanup obligation.
            val register = HiddenApi.registerNotificationListener
            val read = HiddenApi.activeNotifications
            val unregister = HiddenApi.unregisterNotificationListener
            val list = HiddenApi.parceledListContents
            val trim = HiddenApi.notificationTrimFull
            val manager =
                HiddenApi.notificationInterface.invoke(null, HiddenApi.serviceBinder.invoke(null, "notification"))
                    ?: throw Rejected("notificationsUnavailable", "The notification service is unavailable")
            val binder = NotificationListener()
            val listener = HiddenApi.notificationListenerInterface.invoke(null, binder)
            val component = ComponentName("com.android.shell", NotificationListener::class.java.name)
            return NotificationAccess(
                { register.invoke(manager, listener, component, 0) },
                { keys ->
                    val slice = read.invoke(manager, listener, keys, trim)
                    @Suppress("UNCHECKED_CAST")
                    (list.invoke(slice) as List<StatusBarNotification>)
                },
                { unregister.invoke(manager, listener, 0) },
            )
        }
    }
}

private class NotificationListener : Binder() {
    override fun onTransact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(HiddenApi.NOTIFICATION_LISTENER_DESCRIPTOR)
            return true
        }
        data.enforceInterface(HiddenApi.NOTIFICATION_LISTENER_DESCRIPTOR)
        // Framework listener callbacks are oneway. Reading uses the current platform list.
        return true
    }
}
