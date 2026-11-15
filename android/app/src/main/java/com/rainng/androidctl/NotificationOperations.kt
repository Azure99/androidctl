package com.rainng.androidctl

import android.app.Notification
import android.service.notification.StatusBarNotification
import org.json.JSONObject

internal object NotificationMethods {
    val commands = setOf("notifications.list", "notifications.get")

    fun validate(
        command: String,
        args: JSONObject,
    ) {
        if (command == "notifications.get" && (args.opt("key") !is String || args.getString("key").isEmpty())) {
            throw Rejected("arguments", "Notification key must be a nonempty string")
        }
    }
}

internal typealias NotificationReadCall = (Array<String>?) -> List<StatusBarNotification>

internal class NotificationOperations {
    private var access: NotificationAccess? = null

    @Volatile var cleanupFailure: String? = null
        private set

    fun execute(
        run: UiRun,
        current: () -> Unit,
        user: () -> Int,
        prepare: () -> NotificationAccess = NotificationAccess::prepare,
        operation: (NotificationReadCall) -> JSONObject,
    ): JSONObject {
        var primary: JSONObject? = null
        try {
            if (user() != 0) throw Rejected("userScope", "The current user must be user 0")
            current()
            val owned = access ?: prepare().also { access = it }
            current()
            primary = outcome(run.command, Outcome.NOT_SENT, "Notification operation has not returned a result")
            run.remember(primary)
            if (!owned.possibleRegistered) run.measure("notificationRegisterMs") { owned.register() }
            current()
            var repaired = false
            val read: NotificationReadCall = { keys ->
                try {
                    readOnce(run, current, owned, keys)
                } catch (error: Exception) {
                    if (!unknownNotificationListener(error) || repaired) throw error
                    repaired = true
                    current()
                    run.measure("notificationRegisterMs") { owned.register() }
                    readOnce(run, current, owned, keys)
                }
            }
            primary = operation(read)
            run.remember(primary)
        } catch (error: Exception) {
            // Do not let UiRun.failure replace bounded not-sent diagnostics with an unbounded message.
            primary =
                outcome(
                    run.command,
                    Outcome.NOT_SENT,
                    notificationDiagnostic(message(error)),
                    primary?.getJSONObject("data")?.let(::copy) ?: JSONObject(),
                ).put("error", notificationProblem(error))
            run.remember(primary)
        }
        return requireNotNull(primary)
    }

    fun endLease() {
        val owned = access ?: return
        try {
            owned.unregister()
            cleanupFailure = null
        } catch (error: Exception) {
            cleanupFailure =
                notificationDiagnostic(
                    "Notification listener unregister is unconfirmed; it may remain registered: ${message(error)}",
                )
        }
    }

    private fun readOnce(
        run: UiRun,
        current: () -> Unit,
        owned: NotificationAccess,
        keys: Array<String>?,
    ): List<StatusBarNotification> {
        current()
        val result =
            try {
                run.measure("notificationReadMs") { owned.read(keys) }
            } catch (error: Exception) {
                if (unknownNotificationListener(error)) {
                    // A second unknown rejection still proves absence after the request's repair allowance is spent.
                    owned.registrationMissing()
                    cleanupFailure = null
                }
                throw error
            }
        current()
        return result
    }
}

internal fun unknownNotificationListener(error: Throwable): Boolean {
    val cause = rootCause(error)
    return cause is SecurityException && cause.message?.startsWith("Disallowed call from unknown notification listener:") == true
}

internal fun readNotifications(
    run: UiRun,
    current: () -> Unit,
    read: NotificationReadCall,
    project: (List<StatusBarNotification>) -> JSONObject = { notifications ->
        NotificationProjection.read(run.command, notifications.map(::NativeNotificationRecord), notificationKey(run))
    },
): JSONObject {
    val keys = notificationKey(run)?.let { arrayOf(it) }
    val notifications = read(keys)
    current()
    return project(notifications)
}

internal fun notificationKey(run: UiRun): String? = if (run.command == "notifications.get") run.args.getString("key") else null

private class NativeNotificationRecord(
    private val sbn: StatusBarNotification,
) : NotificationRecord {
    private val notification = sbn.notification
    override val key: String get() = sbn.key
    override val userId: Int = HiddenApi.method(android.os.UserHandle::class.java, "getIdentifier").invoke(sbn.user) as Int
    override val actionCount: Int get() = notification.actions?.size ?: 0

    override fun identity(): JSONObject =
        json(
            "key" to sbn.key,
            "postTime" to sbn.postTime,
            "package" to sbn.packageName,
            "uid" to sbn.uid,
            "userId" to userId,
            "id" to sbn.id,
            "tag" to sbn.tag,
            "category" to notification.category,
            "channel" to notification.channelId,
            "flags" to notification.flags,
            "group" to notification.group,
            "groupKey" to sbn.groupKey,
            "overrideGroupKey" to sbn.overrideGroupKey,
            "isGroupSummary" to (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0),
        )

    override fun text(field: String): String? = notification.extras?.getCharSequence(notificationExtra(field))?.toString()

    override fun lines(field: String): List<String?>? =
        notification.extras?.getCharSequenceArray(notificationExtra(field))?.map {
            it?.toString()
        }

    override fun actionTitle(index: Int): String? = notification.actions[index].title?.toString()
}

internal fun notificationExtra(field: String): String =
    when (field) {
        "title" -> Notification.EXTRA_TITLE
        "text" -> Notification.EXTRA_TEXT
        "bigText" -> Notification.EXTRA_BIG_TEXT
        "subText" -> Notification.EXTRA_SUB_TEXT
        "textLines" -> Notification.EXTRA_TEXT_LINES
        "remoteInputHistory" -> Notification.EXTRA_REMOTE_INPUT_HISTORY
        else -> error("Unknown notification text field: $field")
    }
