package com.rainng.androidctl

import android.os.Parcel
import android.os.Parcelable
import android.view.Display
import org.json.JSONObject

internal class WorkTaskFixture(
    val systemTasks: SystemTasks = SystemTasks(),
) : WorkTaskPlatform {
    var tasks: List<LiveTaskFact>
        get() = systemTasks.tasks
        set(value) {
            systemTasks.tasks = value
        }
    var recentTaskIds = emptySet<Int>()
    var mainDisplayState: Int? = Display.STATE_ON
    var mainDisplayLockState: MainDisplayLockState = MainDisplayLockState.Unlocked
    var fullReads = 0
        private set
    var beforeRead: () -> Unit = {}
    var readTasks: (() -> List<LiveTaskFact>)? = null
    var afterRead: () -> Unit = {}
    var afterMove: () -> Unit = {}
    var afterHide: () -> Unit = {}
    var beforeMoveCommit: () -> Unit = {}
    var beforeStopListening: () -> Unit = {}
    var beforeUnhide: (TaskReturnOperation) -> Unit = {}
    var onInterruptInspection: () -> Unit = {}
    var appName: String? = null
    var appNameError: android.content.pm.PackageManager.NameNotFoundException? = null

    override fun applicationName(packageName: String): String? {
        appNameError?.let { throw it }
        return appName
    }

    override fun interruptInspectionForExit() = onInterruptInspection()

    var listenerRegistered = false
        private set
    var onRemove: (Int) -> Unit = { removed.add(it) }
    var listenerError: Exception? = null
    var returnError: Exception? = null
    var liveReadError: Exception? = null
    var hiddenReadback: Boolean? = null
    var beforeBorrowedUnhide: () -> Unit = {}
    var borrowedUnhideError: Exception? = null
    val taskTokens: MutableMap<Int, Parcelable> get() = systemTasks.tokens
    private val hiddenTokens = mutableMapOf<Int, Parcelable>()
    val removed = mutableSetOf<Int>()
    val operations = mutableListOf<String>()
    val taskEvents = mutableListOf<WorkTaskEvent>()
    private var changed: () -> Unit = {}

    override fun readLiveTasks(): List<LiveTaskFact> {
        liveReadError?.let { throw it }
        return readTasks?.invoke() ?: tasks
    }

    override fun read(): WorkTaskSnapshot {
        fullReads++
        beforeRead()
        val snapshot =
            WorkTaskSnapshot(
                tasks = readTasks?.invoke() ?: tasks,
                recentTaskIds = recentTaskIds,
                mainDisplayState = mainDisplayState,
                mainDisplayLockState = mainDisplayLockState,
            )
        afterRead()
        return snapshot
    }

    override fun move(
        taskId: Int,
        displayId: Int,
        commit: (() -> Unit) -> Unit,
    ) {
        returnError?.let { throw it }
        beforeMoveCommit()
        commit {
            operations.add("move:$taskId:$displayId")
            tasks = tasks.map { if (it.taskId == taskId) it.copy(displayId = displayId, visible = false) else it }
            afterMove()
        }
    }

    override fun hide(taskId: Int) {
        operations.add("hide:$taskId")
        afterHide()
        val token = taskTokens.getOrPut(taskId) { FixtureTaskToken() }
        hiddenTokens[taskId] = token
    }

    override fun unhideBorrowedTaskIfOwned(
        taskId: Int,
        workDisplayId: Int,
        commit: (() -> Unit) -> Unit,
    ) {
        val ownedToken: Parcelable? = hiddenTokens[taskId]
        if (ownedToken == null) return
        val task = readLiveTasks().single { it.userId == 0 && it.taskId == taskId }
        check(task.displayId == workDisplayId) { "Borrowed task left its work display" }
        check(ownedToken === taskTokens[taskId]) { "Task token changed" }
        beforeBorrowedUnhide()
        commit {
            borrowedUnhideError?.let { throw it }
            operations.add("borrowedUnhide:$taskId")
            tasks = tasks.map { if (it.taskId == taskId) it.copy(forcedHidden = false, visible = true) else it }
            hiddenTokens.remove(taskId)
        }
    }

    override fun reorderAndUnhide(
        taskId: Int,
        placement: TaskPlacement?,
        operation: TaskReturnOperation,
    ) {
        beforeUnhide(operation)
        returnError?.let { throw it }
        operations.add("unhide:$taskId:${placement?.name ?: "UNCHANGED"}")
        tasks = tasks.map { if (it.taskId == taskId) it.copy(forcedHidden = hiddenReadback) else it }
        hiddenTokens.remove(taskId)
    }

    override fun remove(
        taskId: Int,
        operation: TaskReturnOperation,
    ): Boolean {
        operations.add("remove:$taskId")
        onRemove(taskId)
        if (taskId in removed) tasks = tasks.filter { it.taskId != taskId }
        return true
    }

    override fun wasRemoved(taskId: Int): Boolean = taskId in removed

    override fun takeTaskEvents(): List<WorkTaskEvent> {
        val observed = taskEvents.toList()
        taskEvents.clear()
        return observed
    }

    override fun startListening(changed: () -> Unit) {
        listenerError?.let { throw it }
        this.changed = changed
        listenerRegistered = true
    }

    override fun stopListening() {
        beforeStopListening()
        changed = {}
        listenerRegistered = false
    }

    fun signal() = changed()

    internal class FixtureTaskToken : Parcelable {
        override fun describeContents(): Int = 0

        override fun writeToParcel(
            destination: Parcel,
            flags: Int,
        ) = error("The fixture task token is never parceled")
    }

    internal class SystemTasks {
        @Volatile var tasks: List<LiveTaskFact> = emptyList()
        val tokens = mutableMapOf<Int, Parcelable>()
    }

    fun controller(
        displayId: Int = 7,
        originatingLeaseId: Long = 1L,
        now: () -> Long = { 0 },
        pause: () -> Unit = {},
        withCurrentLease: (Lease, () -> Unit) -> Unit = { _, action -> action() },
    ): WorkTaskController =
        WorkTaskController(
            displayId = displayId,
            platform = this,
            initial =
                WorkTaskSnapshot(
                    tasks = tasks,
                    recentTaskIds = recentTaskIds,
                    mainDisplayState = mainDisplayState,
                    mainDisplayLockState = mainDisplayLockState,
                ),
            withCurrentLease = withCurrentLease,
            originatingLeaseId = originatingLeaseId,
            now = now,
            pause = pause,
        )

    companion object {
        val owner = SessionOwner("pair", "task", "host")

        fun task(
            taskId: Int,
            displayId: Int,
            visible: Boolean = false,
            packageName: String = "example.app",
        ): LiveTaskFact {
            val activity = "$packageName/$packageName.Editor"
            return LiveTaskFact(
                taskId = taskId,
                userId = 0,
                displayId = displayId,
                visible = visible,
                baseActivity = activity,
                topActivity = activity,
                realActivity = activity,
                origActivity = null,
                baseIntentComponent = activity,
                topActivityInfo = ActivityInfoFact(packageName, "$packageName.Editor", uid = 10001, taskAffinity = packageName),
                rootAffinity = packageName,
                rootAffinitySource = "fixture.rootAffinity",
            )
        }

        fun run(
            command: String,
            args: JSONObject = JSONObject(),
            now: () -> Long = { 0 },
        ): UiRun =
            UiRun(command, Lease(1, owner, 0, Sessions.DEFAULT_IDLE_MS, DisplayTarget(DisplayKind.VIRTUAL, 7)), args, UiBudget(5000, now))
    }
}

internal fun WorkTaskController.returnAllExitPhases(
    deadline: Long,
    releaseDisplay: (Long) -> Unit,
): TaskDisposition {
    var lastDisposition: TaskDisposition? = null
    for (phase in TaskExitPhase.entries) {
        lastDisposition = returnExitPhaseAndCloseAtEnd(phase, deadline, releaseDisplay)
    }
    return checkNotNull(lastDisposition)
}

internal fun WorkTaskController.readStatusAndProtectMain(): WorkTaskControllerStatus = checkNotNull(readStatusAndProtectMainIfOpen())

internal fun WorkTaskController.releaseAtTerminal(
    deadline: Long,
    releaseDisplay: (Long) -> Unit,
    current: () -> Unit,
): TaskTerminalResult =
    removeAgentsUnhideTasksReleaseDisplayAndStopTracking(
        deadline = deadline,
        releaseDisplay = releaseDisplay,
        current = current,
        onCompleted = {},
    )

internal fun WorkTaskController.requestExit(deadline: Long) {
    beginExit(deadline)
    interruptInspectionForExit()
}

internal fun WorkTaskController.returnExitPhaseAndCloseAtEnd(
    phase: TaskExitPhase,
    deadline: Long,
    releaseDisplay: (Long) -> Unit,
): TaskDisposition {
    val result = returnBeforeExitPhase(phase, deadline) { true }
    if (phase == TaskExitPhase.AGENT_TASKS) {
        releaseDisplay(deadline)
        stopTaskTrackingAndAwaitBeforeExit(deadline)
    }
    return result
}

internal fun WorkerExitPlan.taskResults(): List<ControlledTaskResult> = participants.flatMap { it.taskResults() }

internal fun UiBackend.returnTasksAndCleanForTest(deadline: Long): WorkerExitPlan {
    val plan = stopAdmissionAndBeginTaskExit(deadline)
    interruptTaskInspectionsForExit(plan)
    try {
        returnTasksBeforeExit(plan)
    } finally {
        closeUiResourcesBeforeExit(plan)
    }
    return plan
}

internal fun UiBackend.returnTasksBeforeExit(plan: WorkerExitPlan) {
    for (phase in TaskExitPhase.entries) returnTaskOwnersBeforeExitPhase(plan, phase)
}
