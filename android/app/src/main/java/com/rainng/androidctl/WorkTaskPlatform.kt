package com.rainng.androidctl

import android.app.ActivityManager
import android.app.TaskInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet

internal data class WorkTaskSnapshot(
    val tasks: List<LiveTaskFact>,
    val mainDisplayState: Int?,
    val mainDisplayLockState: MainDisplayLockState,
    val recentTaskIds: Set<Int> = emptySet(),
    val mainFrontTask: MainTaskFrontFact? = null,
) {
    fun task(taskId: Int): LiveTaskFact? = tasks.singleOrNull { it.userId == 0 && it.taskId == taskId }

    fun focusedMainTask(): MainTaskFrontFact? {
        val task = tasks.singleOrNull { it.userId == 0 && it.displayId == 0 && it.focused } ?: return null
        return MainTaskFrontFact(taskId = task.taskId, activityType = task.activityType)
    }

    fun watching(task: LiveTaskFact): Boolean {
        if (task.displayId != 0) return false
        if (!task.visible) return false
        if (mainDisplayState != android.view.Display.STATE_ON) return false
        // TaskInfo visibility and the main display's lock state are separate facts.
        // When the keyguard is showing, only an explicitly occluding activity is watched.
        when (val lockState = mainDisplayLockState) {
            is MainDisplayLockState.Unknown -> throw Rejected("taskPreflightUnknown", lockState.failure.message)
            is MainDisplayLockState.Locked -> return lockState.occluded
            MainDisplayLockState.Unlocked -> Unit
        }
        if (mainFrontTask?.activityType == HOME_ACTIVITY && mainFrontTask.taskId != task.taskId) return false
        return true
    }
}

internal sealed interface MainDisplayLockState {
    data class Unknown(
        val failure: MainDisplayLockFailure,
    ) : MainDisplayLockState

    data object Unlocked : MainDisplayLockState

    data class Locked(
        val occluded: Boolean,
    ) : MainDisplayLockState
}

internal enum class MainDisplayLockFailure(
    val message: String,
) {
    KEYGUARD_UNAVAILABLE("Main display lock state is unavailable"),
    OCCLUSION_UNAVAILABLE("Keyguard occlusion state is unavailable"),
}

internal fun readMainDisplayLockState(
    keyguardShowing: Boolean?,
    readWindowPolicy: () -> String,
): MainDisplayLockState {
    if (keyguardShowing == null) return MainDisplayLockState.Unknown(MainDisplayLockFailure.KEYGUARD_UNAVAILABLE)
    if (!keyguardShowing) return MainDisplayLockState.Unlocked
    val policy = readWindowPolicy()
    val occlusion = Regex("(?:mKeyguardOccluded|mOccluded|occluded)=(true|false)").find(policy)?.groupValues?.get(1)
    if (occlusion == null) return MainDisplayLockState.Unknown(MainDisplayLockFailure.OCCLUSION_UNAVAILABLE)
    return MainDisplayLockState.Locked(occluded = occlusion == "true")
}

internal enum class TaskPlacement {
    TOP,
    BOTTOM,
}

internal sealed interface WorkTaskEvent

internal data class MainTaskFrontFact(
    val taskId: Int,
    val activityType: Int,
)

internal data class TaskDisplayChange(
    val taskId: Int,
    val displayId: Int,
) : WorkTaskEvent

internal data class TaskMovedToFront(
    val taskId: Int,
    val userId: Int,
    val displayId: Int,
    val activityType: Int,
) : WorkTaskEvent

internal interface WorkTaskPlatform {
    fun read(): WorkTaskSnapshot

    fun readInitialSnapshot(): WorkTaskSnapshot = read()

    fun readBefore(deadline: Long): WorkTaskSnapshot = read()

    fun interruptInspectionForExit() {}

    fun applicationName(packageName: String): String? = null

    fun readLiveTasks(): List<LiveTaskFact>

    fun move(
        taskId: Int,
        displayId: Int,
        commit: (() -> Unit) -> Unit,
    )

    fun hide(taskId: Int)

    fun unhideBorrowedTaskIfOwned(
        taskId: Int,
        workDisplayId: Int,
        commit: (() -> Unit) -> Unit,
    )

    fun reorderAndUnhide(
        taskId: Int,
        placement: TaskPlacement?,
        operation: TaskReturnOperation = TaskReturnOperation.NORMAL,
    )

    fun remove(
        taskId: Int,
        operation: TaskReturnOperation = TaskReturnOperation.NORMAL,
    ): Boolean

    fun wasRemoved(taskId: Int): Boolean

    fun startListening(changed: () -> Unit)

    fun stopListening()

    fun takeTaskEvents(): List<WorkTaskEvent> = emptyList()
}

internal enum class TaskEligibilityCheck { INITIAL_SELECTION, BEFORE_BORROW, RETURN_TO_MAIN }

internal fun requireTaskEligibility(
    task: LiveTaskFact,
    check: TaskEligibilityCheck,
) {
    when (check) {
        TaskEligibilityCheck.INITIAL_SELECTION -> {
            if (task.activityType != STANDARD_APP_ACTIVITY) {
                throw Rejected(
                    "taskNotBorrowable",
                    "The app's task is not a standard app task and cannot be borrowed. The user cannot change this.",
                )
            }
            if (task.windowingMode == FULLSCREEN_APP_WINDOW) return
            val currentWindow =
                when (task.windowingMode) {
                    PINNED_APP_WINDOW -> "picture-in-picture"
                    FREEFORM_APP_WINDOW -> "a floating window"
                    SPLIT_PRIMARY_WINDOW, SPLIT_SECONDARY_WINDOW, MULTI_APP_WINDOW -> "split screen"
                    else -> throw Rejected("taskPreflightUnknown", "The app's task windowing mode is unavailable for borrowing")
                }
            throw Rejected(
                "taskNotBorrowable",
                "The app's task is in $currentWindow. It can be borrowed after the user returns it to full screen.",
            )
        }
        TaskEligibilityCheck.BEFORE_BORROW -> {
            if (task.displayId != 0) {
                throw Rejected("taskPreflightUnknown", "The selected launcher task changed displays before borrowing")
            }
            if (task.activityType != STANDARD_APP_ACTIVITY) {
                throw Rejected("taskPreflightUnknown", "The selected launcher task's activity type changed before borrowing")
            }
            if (task.windowingMode != FULLSCREEN_APP_WINDOW) {
                throw Rejected("taskPreflightUnknown", "The selected launcher task's windowing mode changed before borrowing")
            }
        }
        TaskEligibilityCheck.RETURN_TO_MAIN -> {
            if (task.activityType != STANDARD_APP_ACTIVITY) {
                throw Rejected("taskPreflightUnknown", "Only a standard application task can be moved")
            }
        }
    }
}

internal const val STANDARD_APP_ACTIVITY = 1
internal const val HOME_ACTIVITY = 2
private const val FULLSCREEN_APP_WINDOW = 1
internal const val PINNED_APP_WINDOW = 2
private const val SPLIT_PRIMARY_WINDOW = 3
private const val SPLIT_SECONDARY_WINDOW = 4
private const val FREEFORM_APP_WINDOW = 5
private const val MULTI_APP_WINDOW = 6

/** All task inspection and system mutations used by a work display enter here. */
internal class AndroidWorkTasks(
    private val context: Context,
) : WorkTaskPlatform {
    private val service = HiddenApi.activityService.invoke(null)
    private val removed = CopyOnWriteArraySet<Int>()
    private val taskEvents = ConcurrentLinkedQueue<WorkTaskEvent>()
    private val hiddenTokens = mutableMapOf<Int, Parcelable>()
    private var listener: TaskEventListener? = null
    private val inspectionProcesses = CopyOnWriteArraySet<Process>()

    override fun applicationName(packageName: String): String =
        context.packageManager
            .getApplicationInfo(packageName, 0)
            .loadLabel(context.packageManager)
            .toString()

    override fun interruptInspectionForExit() {
        inspectionProcesses.forEach { it.destroy() }
    }

    override fun readLiveTasks(): List<LiveTaskFact> = liveActivityTasks(context) {}

    override fun read(): WorkTaskSnapshot = readBefore(Long.MAX_VALUE)

    @Suppress("DEPRECATION")
    override fun readInitialSnapshot(): WorkTaskSnapshot {
        val manager = context.getSystemService(ActivityManager::class.java)
        val recent = manager.getRecentTasks(Int.MAX_VALUE, ActivityManager.RECENT_WITH_EXCLUDED)
        val recentIds = recent.filter { HiddenApi.field(it.javaClass, "userId").getInt(it) == 0 }.map { it.taskId }.toSet()
        return read().copy(recentTaskIds = recentIds)
    }

    override fun readBefore(deadline: Long): WorkTaskSnapshot {
        val tasks = readLiveTasks()
        val recentsDump = readDump(deadline, "activity", "-a", "recents")
        val details = parseTaskMetadata(recentsDump)
        val live =
            tasks.map { task ->
                val metadata: TaskMetadata = details[task.taskId] ?: TaskMetadata()
                val manifest = if (metadata.affinityKnown) null else manifestRootAffinity(task)
                task.copy(
                    rootAffinity =
                        if (metadata.affinityKnown) {
                            metadata.affinity
                        } else {
                            manifest?.taskAffinity?.let { "${manifest.applicationInfo.uid}:$it" }
                        },
                    rootAffinitySource =
                        if (metadata.affinityKnown) {
                            "recents.rootAffinity"
                        } else if (manifest != null) {
                            "manifest.rootComponent"
                        } else {
                            null
                        },
                    affinityIntentComponent = metadata.affinityIntentComponent,
                    forcedHidden = metadata.hidden,
                )
            }
        val main = deviceFacts(context)
        val keyguardShowing = if (main.isNull("keyguardShowing")) null else main.getBoolean("keyguardShowing")
        val lockState =
            readMainDisplayLockState(keyguardShowing) {
                readDump(deadline, "window", "policy")
            }
        val displayState = if (main.isNull("displayState")) null else main.getInt("displayState")
        return WorkTaskSnapshot(tasks = live, mainDisplayState = displayState, mainDisplayLockState = lockState)
    }

    @Suppress("DEPRECATION")
    private fun manifestRootAffinity(task: LiveTaskFact): android.content.pm.ActivityInfo? {
        if (task.userId != 0) return null
        // A current top activity may belong to another package. Only an intact root
        // identity with no original alias is sufficient for this inference.
        if (task.origActivity != null) return null
        val root = task.realActivity ?: return null
        if (task.baseActivity != root || task.baseIntentComponent != root) return null
        val component = ComponentName.unflattenFromString(root) ?: return null
        return context.packageManager.getActivityInfo(component, PackageManager.MATCH_DISABLED_COMPONENTS)
    }

    override fun move(
        taskId: Int,
        displayId: Int,
        commit: (() -> Unit) -> Unit,
    ) {
        val snapshot = liveActivityTasks(context) {}
        val task: LiveTaskFact? = snapshot.singleOrNull { it.taskId == taskId && it.userId == 0 }
        if (task == null) throw Rejected("taskPreflightUnknown", "Task $taskId is unavailable for movement")
        val eligibilityCheck =
            if (displayId == 0) TaskEligibilityCheck.RETURN_TO_MAIN else TaskEligibilityCheck.BEFORE_BORROW
        requireTaskEligibility(task, check = eligibilityCheck)
        val roots = HiddenApi.rootTaskInfos.invoke(service) as List<*>
        val root: TaskInfo? = roots.map { it as TaskInfo }.singleOrNull { it.taskId == taskId }
        val independentRoot =
            if (root == null) {
                false
            } else {
                val children = HiddenApi.field(root.javaClass, "childTaskIds").get(root) as IntArray
                children.all { it == taskId }
            }
        if (!independentRoot) {
            if (displayId == 0) throw Rejected("taskPreflightUnknown", "The task is no longer an independent application task")
            throw Rejected(
                "taskNotBorrowable",
                "The app's task is combined with other tasks and cannot be borrowed as it is. The user cannot change this from AndroidCtl.",
            )
        }
        // Preflight can block. The owner commits its deadline and authorization
        // immediately around the actual mutation, after those reads have finished.
        commit { HiddenApi.moveRootTask.invoke(service, taskId, displayId) }
    }

    override fun hide(taskId: Int) {
        val token = readTaskToken(taskId)
        applyTransaction { transaction ->
            HiddenApi.hideTask.invoke(transaction, token, true)
        }
        hiddenTokens[taskId] = token
    }

    override fun unhideBorrowedTaskIfOwned(
        taskId: Int,
        workDisplayId: Int,
        commit: (() -> Unit) -> Unit,
    ) {
        val ownedToken: Parcelable? = hiddenTokens[taskId]
        if (ownedToken == null) return
        val currentToken = readTaskToken(taskId, expectedDisplayId = workDisplayId)
        if (ownedToken != currentToken) {
            throw Rejected("taskPreflightUnknown", "The product-hidden task token changed before borrowing completed")
        }
        commit {
            applyTransaction { transaction ->
                HiddenApi.hideTask.invoke(transaction, currentToken, false)
            }
            hiddenTokens.remove(taskId)
        }
    }

    override fun reorderAndUnhide(
        taskId: Int,
        placement: TaskPlacement?,
        operation: TaskReturnOperation,
    ) {
        val token = hiddenTokens[taskId] ?: readTaskToken(taskId)
        applyTransaction { transaction ->
            if (placement != null) {
                HiddenApi.reorderTask.invoke(transaction, token, placement == TaskPlacement.TOP)
            }
            HiddenApi.hideTask.invoke(transaction, token, false)
        }
        hiddenTokens.remove(taskId)
    }

    private fun readTaskToken(
        taskId: Int,
        expectedDisplayId: Int? = null,
    ): Parcelable {
        val tasks = HiddenApi.liveTasks.invoke(service, Int.MAX_VALUE, false, false, android.view.Display.INVALID_DISPLAY) as List<*>
        val task: TaskInfo? = tasks.map { it as TaskInfo }.singleOrNull { it.taskId == taskId }
        if (task == null) throw Rejected("taskReturn", "Task $taskId has no live window token")
        if (HiddenApi.field(task.javaClass, "userId").getInt(task) != 0) throw Rejected("taskReturn", "Task belongs to another user")
        if (expectedDisplayId != null && HiddenApi.field(task.javaClass, "displayId").getInt(task) != expectedDisplayId) {
            throw Rejected("taskPreflightUnknown", "The borrowed task left the expected work display before unhide")
        }
        return HiddenApi.field(task.javaClass, "token").get(task) as Parcelable
    }

    private fun applyTransaction(build: (Parcelable) -> Unit) {
        val transaction = HiddenApi.newWindowTransaction.newInstance() as Parcelable
        build(transaction)
        HiddenApi.applyWindowTransaction.invoke(HiddenApi.newWindowOrganizer.newInstance(), transaction)
    }

    override fun remove(
        taskId: Int,
        operation: TaskReturnOperation,
    ): Boolean = HiddenApi.removeTask.invoke(service, taskId) as Boolean

    override fun wasRemoved(taskId: Int): Boolean = taskId in removed

    override fun startListening(changed: () -> Unit) {
        val created = TaskEventListener(removed, taskEvents, changed)
        listener = created
        HiddenApi.registerTaskListener.invoke(service, created.remote)
    }

    override fun stopListening() {
        val registered = listener ?: return
        HiddenApi.unregisterTaskListener.invoke(service, registered.remote)
        listener = null
    }

    override fun takeTaskEvents(): List<WorkTaskEvent> {
        val changes = mutableListOf<WorkTaskEvent>()
        while (true) {
            val change = taskEvents.poll() ?: break
            changes.add(change)
        }
        return changes
    }

    private fun readDump(
        deadline: Long,
        vararg arguments: String,
    ): String {
        val process = ProcessBuilder(listOf("/system/bin/dumpsys") + arguments).redirectErrorStream(true).start()
        inspectionProcesses.add(process)
        val output =
            java.util.concurrent.Executors
                .newSingleThreadExecutor { Thread(it, "androidctl-task-dump") }
        try {
            val reading = output.submit<String> { process.inputStream.bufferedReader().use { it.readText() } }
            val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1)
            if (!process.waitFor(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroy()
                throw Rejected("timeout", "Task inspection exceeded its return budget")
            }
            val readRemaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1)
            val text = reading.get(readRemaining, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (process.exitValue() != 0) throw Rejected("taskPreflightUnknown", "Task inspection failed: ${arguments.joinToString(" ")}")
            return text
        } finally {
            inspectionProcesses.remove(process)
            output.shutdownNow()
        }
    }
}

internal data class TaskMetadata(
    val affinity: String? = null,
    val affinityKnown: Boolean = false,
    val hidden: Boolean? = null,
    val affinityIntentComponent: String? = null,
)

internal fun parseTaskMetadata(output: String): Map<Int, TaskMetadata> {
    val result = mutableMapOf<Int, TaskMetadata>()
    var taskId: Int? = null
    for (line in output.lineSequence()) {
        val header = Regex("^\\s*\\* (?:Recent #\\d+: )?Task\\{\\S+ #(\\d+)\\b").find(line)
        if (header != null) {
            taskId = header.groupValues[1].toInt()
            result.putIfAbsent(taskId, TaskMetadata())
        }
        val id = taskId ?: continue
        val affinity = Regex("^\\s*affinity=(\\S+)(?: root=(\\S+))?\\s*$").find(line)
        if (affinity != null) {
            // Task.dump emits root= only when it differs from affinity.
            val root = affinity.groupValues[2].ifEmpty { affinity.groupValues[1] }
            val value = root.takeUnless { it == "null" }
            result[id] = result.getValue(id).copy(affinity = value, affinityKnown = true)
        }
        if (line.trimStart().startsWith("affinityIntent=")) {
            val component = Regex("(?:[ {])cmp=([^\\s}]+)").find(line)?.groupValues?.get(1)
            val normalized = component?.let(ComponentName::unflattenFromString)?.flattenToString()
            result[id] = result.getValue(id).copy(affinityIntentComponent = normalized)
        }
        val hidden = Regex("(?:isForceHidden|mForceHidden)=(true|false)").find(line)?.groupValues?.get(1)
        if (hidden != null) result[id] = result.getValue(id).copy(hidden = hidden == "true")
    }
    return result
}

private class TaskEventListener(
    private val removed: MutableSet<Int>,
    private val taskEvents: ConcurrentLinkedQueue<WorkTaskEvent>,
    private val changed: () -> Unit,
) : Binder() {
    private val removedCode = HiddenApi.taskRemovedTransaction
    private val displayChangedCode = HiddenApi.taskDisplayChangedTransaction
    private val movedToFrontCode = HiddenApi.taskMovedToFrontTransaction
    val remote: android.os.IInterface = HiddenApi.taskListenerInterface.invoke(null, this) as android.os.IInterface

    override fun onTransact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(HiddenApi.TASK_STACK_LISTENER_DESCRIPTOR)
            return true
        }
        data.enforceInterface(HiddenApi.TASK_STACK_LISTENER_DESCRIPTOR)
        if (code == removedCode) removed.add(data.readInt())
        if (code == displayChangedCode) {
            taskEvents.add(
                TaskDisplayChange(
                    taskId = data.readInt(),
                    displayId = data.readInt(),
                ),
            )
        }
        if (code == movedToFrontCode) {
            val task = data.readTypedObject(ActivityManager.RunningTaskInfo.CREATOR)
            if (task != null) {
                taskEvents.add(
                    TaskMovedToFront(
                        taskId = task.taskId,
                        userId = HiddenApi.field(task.javaClass, "userId").getInt(task),
                        displayId = HiddenApi.field(task.javaClass, "displayId").getInt(task),
                        activityType = task.javaClass.getMethod("getActivityType").invoke(task) as Int,
                    ),
                )
            }
        }
        changed()
        return true
    }
}
