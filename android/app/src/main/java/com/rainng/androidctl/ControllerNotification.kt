package com.rainng.androidctl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import java.text.DateFormat
import java.util.Date

internal fun deleteLegacyDeviceConnectionChannel(context: Context) {
    context.getSystemService(NotificationManager::class.java).deleteNotificationChannel("androidctl-connection")
}

internal data class ControllerNotificationContent(
    val title: String,
    val text: String,
    val sessionStop: SessionStopAction? = null,
)

internal fun controllerNotificationContent(
    executor: AttachedWorker?,
    stoppedSession: SessionStopAction?,
    taskReturnMessages: List<String>,
    getString: (Int) -> String,
    executorNotRunning: Boolean = false,
): ControllerNotificationContent {
    val status = executor?.status
    val session = status?.session
    val lease =
        when {
            executorNotRunning -> getString(R.string.executor_not_running)
            session == null -> getString(R.string.controller_unavailable)
            session.leaseId != null ->
                getString(R.string.controller_lease).format(displayName(session.pairingName.orEmpty()), displayName(session.name.orEmpty()))
            stoppedSession?.workerId == executor.workerId && status.taskReturns.pending.isNotEmpty() ->
                getString(R.string.controller_session_stopped)
            else -> getString(R.string.controller_idle)
        }
    val target =
        session
            ?.targetKind
            ?.let {
                "\n" + getString(R.string.session_target).format(it, session.targetDisplayId)
            }.orEmpty()
    val stopAction =
        if (executor != null && session?.leaseId != null) {
            SessionStopAction(executor.workerId, session.leaseId)
        } else {
            null
        }
    return ControllerNotificationContent(
        title = getString(R.string.app_name),
        text = (listOf(lease + target) + taskReturnMessages).joinToString("\n"),
        sessionStop = stopAction,
    )
}

internal data class SessionStopAction(
    val workerId: String,
    val leaseId: Long,
) {
    fun createPendingIntent(context: Context): PendingIntent {
        val intent =
            Intent(ACTION)
                .setPackage(context.packageName)
                .setData(
                    Uri
                        .Builder()
                        .scheme(SCHEME)
                        .authority(AUTHORITY)
                        .appendPath(workerId)
                        .appendPath(leaseId.toString())
                        .build(),
                ).putExtra(WORKER_ID, workerId)
                .putExtra(LEASE_ID, leaseId)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        private const val ACTION = "com.rainng.androidctl.STOP_SESSION"
        private const val SCHEME = "androidctl"
        private const val AUTHORITY = "session-stop"
        private const val WORKER_ID = "workerId"
        private const val LEASE_ID = "leaseId"

        fun createIntentFilter(): IntentFilter =
            IntentFilter(ACTION).apply {
                addDataScheme(SCHEME)
                addDataAuthority(AUTHORITY, null)
            }

        fun fromIntent(intent: Intent): SessionStopAction? {
            val workerId = intent.getStringExtra(WORKER_ID) ?: return null
            if (!intent.hasExtra(LEASE_ID)) return null
            return SessionStopAction(workerId, intent.getLongExtra(LEASE_ID, 0))
        }
    }
}

// Callers serialize access: Gateway uses its main thread; WorkerManagement uses its monitor.
// A failed platform call does not publish the content.
internal class ControllerNotification {
    private var published: ControllerNotificationContent? = null
    private val publishedTerminals = mutableMapOf<TerminalNotificationIdentity, TaskReturnTerminalStatus>()

    fun publish(
        content: ControllerNotificationContent,
        send: () -> Unit,
    ) {
        if (content == published) return
        send()
        published = content
    }

    fun publishTerminal(
        workerId: String,
        terminal: TaskReturnTerminalStatus,
        send: () -> Unit,
    ) {
        val identity = TerminalNotificationIdentity(workerId, terminal.id)
        if (identity in publishedTerminals) return
        val allConfirmedRemoved =
            terminal.tasks.isNotEmpty() && terminal.tasks.all { it.result.confirmed && it.result.destination == TaskDestination.REMOVED }
        if (!allConfirmedRemoved) send()
        publishedTerminals[identity] = terminal
    }

    fun removePublishedTerminals(workerId: String): List<TaskReturnTerminalStatus> {
        val completed = publishedTerminals.filterKeys { it.workerId == workerId }
        for (identity in completed.keys) publishedTerminals.remove(identity)
        return completed.values.toList()
    }

    private data class TerminalNotificationIdentity(
        val workerId: String,
        val terminalId: Long,
    )
}

internal class TaskReturnNotifications(
    private val context: Context,
) {
    private val workerManagement by lazy { WorkerManagement.get(context) }

    fun pendingMessages(status: TaskReturnManagementStatus): List<String> =
        status.pending.map { pending ->
            taskReturnPendingMessage(pending, context::getString) { approximateTime(status, it) }
        }

    fun managementMessages(status: TaskReturnManagementStatus): List<String> {
        val messages = pendingMessages(status).toMutableList()
        status.visibilityWarning?.let { tasks ->
            messages.add(taskVisibilityWarningMessage(tasks, context::getString))
        }
        val confirmed = status.protectionReturns.filter { it.confirmed }
        if (confirmed.isNotEmpty()) messages.add(context.getString(R.string.tasks_protected_main, names(confirmed)))
        val unconfirmed = status.protectionReturns.filterNot { it.confirmed }
        if (unconfirmed.isNotEmpty()) messages.add(context.getString(R.string.tasks_protection_unconfirmed, names(unconfirmed)))
        return messages
    }

    // The caller acknowledges these IDs only after this method and management-state publication succeed.
    fun publishTerminals(worker: WorkerStatus): List<Long> {
        val awaitingAcknowledgement = worker.taskReturns.terminals.filter { it.acknowledgedAtElapsedMs == null }
        val publishedIds = mutableListOf<Long>()
        for (terminal in awaitingAcknowledgement) {
            val published =
                workerManagement.publishTerminal(worker.workerId, terminal) {
                    publishTerminalNotification(terminal)
                }
            if (published) publishedIds.add(terminal.id)
        }
        return publishedIds
    }

    private fun publishTerminalNotification(terminal: TaskReturnTerminalStatus) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel =
            NotificationChannel(TERMINAL_CHANNEL, context.getString(R.string.task_return_channel), NotificationManager.IMPORTANCE_HIGH)
        manager.createNotificationChannel(channel)
        val content = taskReturnTerminalContent(terminal, context::getString)
        val openApp =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            Notification
                .Builder(context, TERMINAL_CHANNEL)
                .setContentTitle(content.title)
                .setContentText(content.text)
                .setStyle(Notification.BigTextStyle().bigText(content.text))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(openApp)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .build()
        manager.notify("task-return-${terminal.id}", TERMINAL_NOTIFICATION, notification)
    }

    private fun names(tasks: List<ManagedTaskReturn>): String = taskReturnNames(tasks, context::getString)

    private fun approximateTime(
        status: TaskReturnManagementStatus,
        elapsedMs: Long,
    ): String {
        val epochMs = status.sampledAtEpochMs + elapsedMs - status.sampledAtElapsedMs
        return DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs))
    }

    private companion object {
        const val TERMINAL_CHANNEL = "androidctl-task-return"
        const val TERMINAL_NOTIFICATION = 2
    }
}

internal fun taskReturnPendingMessage(
    pending: PendingTaskReturnStatus,
    getString: (Int) -> String,
    approximateTime: (Long) -> String,
): String {
    if (pending.inspectionError != null || pending.tasks.isEmpty()) return getString(R.string.task_names_unknown)
    val messages = mutableListOf<String>()
    val userTasks = pending.tasks.filter { it.handledAs == TaskOwner.USER }
    if (userTasks.isNotEmpty()) {
        messages.add(getString(R.string.tasks_returning).format(taskReturnNames(userTasks, getString)))
    }
    val agentTasks = pending.tasks.filter { it.handledAs == TaskOwner.AGENT }
    if (agentTasks.isNotEmpty()) {
        messages.add(getString(R.string.tasks_closing).format(taskReturnNames(agentTasks, getString)))
    }
    if (!pending.initialAttemptCompleted) return messages.joinToString(" ")
    val nextRetry = pending.nextRetryAtElapsedMs
    val timing =
        when {
            nextRetry == null ->
                getString(R.string.task_return_in_progress).format(approximateTime(pending.finalHandlingAtElapsedMs))
            nextRetry == pending.finalHandlingAtElapsedMs ->
                getString(R.string.task_last_retry).format(approximateTime(nextRetry))
            else ->
                getString(R.string.task_next_retry).format(approximateTime(nextRetry), approximateTime(pending.finalHandlingAtElapsedMs))
        }
    messages.add(timing)
    messages.add(getString(R.string.task_return_awake))
    return messages.joinToString(" ")
}

internal fun taskReturnTerminalContent(
    terminal: TaskReturnTerminalStatus,
    getString: (Int) -> String,
): ControllerNotificationContent {
    if (terminal.tasks.isEmpty()) {
        return ControllerNotificationContent(
            title = getString(R.string.task_return_terminal_check_title),
            text = getString(R.string.tasks_terminal_unknown),
        )
    }
    val remaining = terminal.tasks.filterNot { it.result.confirmed && it.result.destination == TaskDestination.REMOVED }
    val mainDestinations = setOf(TaskDestination.ON_MAIN, TaskDestination.MAIN_TOP, TaskDestination.MAIN_BOTTOM)
    val userTasks = remaining.filter { it.handledAsBeforeFinalHandling == TaskOwner.USER }
    val visible = userTasks.filter { it.result.confirmed && it.result.destination in mainDestinations }
    val moved = visible.filter { it.displayIdBeforeFinalHandling == terminal.displayId }.map { it.result }
    val visibleAgain = visible.filter { it.displayIdBeforeFinalHandling != terminal.displayId }.map { it.result }
    val unconfirmedUsers = (userTasks - visible.toSet()).map { it.result }
    val unclosedAgentTasks = remaining.filter { it.handledAsBeforeFinalHandling == TaskOwner.AGENT }.map { it.result }
    val messages = mutableListOf<String>()
    if (moved.isNotEmpty()) messages.add(getString(R.string.tasks_terminal_moved).format(taskReturnNames(moved, getString)))
    if (visibleAgain.isNotEmpty()) messages.add(getString(R.string.tasks_terminal_visible).format(taskReturnNames(visibleAgain, getString)))
    if (unconfirmedUsers.isNotEmpty()) {
        messages.add(
            getString(R.string.tasks_terminal_unconfirmed).format(taskReturnNames(unconfirmedUsers, getString)),
        )
    }
    if (unclosedAgentTasks.isNotEmpty()) {
        messages.add(getString(R.string.tasks_terminal_unclosed).format(taskReturnNames(unclosedAgentTasks, getString)))
    }
    val title =
        if (moved.isNotEmpty()) {
            getString(R.string.task_return_terminal_title)
        } else {
            getString(R.string.task_return_terminal_check_title)
        }
    return ControllerNotificationContent(title = title, text = messages.joinToString("\n"))
}

internal fun taskReturnNames(
    tasks: List<ManagedTaskReturn>,
    getString: (Int) -> String,
): String =
    taskApplicationNames(
        applications = tasks.map { TaskApplicationName(appName = it.appName, packageName = it.packageName) },
        unknownName = getString(R.string.task_app_name_unknown),
    )

internal fun taskVisibilityWarningMessage(
    tasks: List<ManagedTaskReturn>,
    getString: (Int) -> String,
): String = getString(R.string.tasks_visibility_unconfirmed).format(taskReturnNames(tasks, getString))

internal fun requiresExecutorStopConfirmation(status: WorkerStatus?): Boolean {
    if (status == null) return true
    if (status.taskReturns.pending.isNotEmpty()) return true
    // Confirmation covers every remaining display, including ones whose authorization ended.
    return status.workDisplays.any { it.hasTasksOrUnknown }
}

internal fun executorExitNotificationContent(
    status: WorkerStatus?,
    action: ExecutorExitOrigin,
    publishedTerminals: List<TaskReturnTerminalStatus>,
    getString: (Int) -> String,
): ControllerNotificationContent? {
    val taskText =
        if (status == null) {
            getString(R.string.executor_exit_unknown)
        } else {
            executorExitTaskText(status, publishedTerminals, getString) ?: return null
        }
    val titleResource =
        when (action) {
            ExecutorExitOrigin.REQUESTED -> R.string.executor_exit_title
            ExecutorExitOrigin.UNEXPECTED -> R.string.executor_unexpected_exit_title
            ExecutorExitOrigin.UPDATE_REPLACEMENT -> R.string.executor_update_replacement_title
        }
    val title = getString(titleResource)
    val text =
        if (action == ExecutorExitOrigin.UPDATE_REPLACEMENT) {
            getString(R.string.executor_exit_unknown)
        } else {
            taskText
        }
    return ControllerNotificationContent(title, text)
}

private fun executorExitTaskText(
    status: WorkerStatus,
    publishedTerminals: List<TaskReturnTerminalStatus>,
    getString: (Int) -> String,
): String? {
    val exitTasks = mutableListOf<ManagedTaskReturn>()
    val pendingReturns = status.taskReturns.pending
    for (pending in pendingReturns) {
        for (task in pending.tasks) {
            if (!taskWasReportedAtTerminal(pending.displayId, task, publishedTerminals)) exitTasks.add(task)
        }
    }
    // Ended displays are represented by pending returns above; terminal-only residuals were already reported.
    val activeDisplays = status.workDisplays.filterNot { it.authorizationEnded }
    for (display in activeDisplays) {
        exitTasks.addAll(
            display.tasksOnDisplay.filterNot { task -> taskWasReportedAtTerminal(display.displayId, task, publishedTerminals) },
        )
    }
    val taskListUnavailable =
        pendingReturns.any { it.inspectionError != null } || activeDisplays.any { it.inspectionError != null }
    val userTasks = exitTasks.filter { it.handledAs == TaskOwner.USER }
    val hasAgentPages = exitTasks.any { it.handledAs == TaskOwner.AGENT }
    return when {
        userTasks.isNotEmpty() -> getString(R.string.executor_exit_apps).format(taskReturnNames(userTasks, getString))
        hasAgentPages -> getString(R.string.executor_exit_agent_pages)
        taskListUnavailable -> getString(R.string.executor_exit_unknown)
        else -> null
    }
}

private fun taskWasReportedAtTerminal(
    displayId: Int,
    task: ManagedTaskReturn,
    publishedTerminals: List<TaskReturnTerminalStatus>,
): Boolean =
    publishedTerminals.any { terminal ->
        terminal.displayId == displayId && terminal.tasks.any { it.result.identity == task.identity }
    }

internal fun publishExecutorExitNotification(
    context: Context,
    content: ControllerNotificationContent,
) {
    val channelId = "androidctl-executor-exit"
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(channelId, context.getString(R.string.executor_exit_channel), NotificationManager.IMPORTANCE_HIGH),
    )
    val openApp =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
    val notification =
        Notification
            .Builder(context, channelId)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setStyle(Notification.BigTextStyle().bigText(content.text))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openApp)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .build()
    manager.notify("executor-exit", EXECUTOR_EXIT_NOTIFICATION, notification)
}

private const val EXECUTOR_EXIT_NOTIFICATION = 3
