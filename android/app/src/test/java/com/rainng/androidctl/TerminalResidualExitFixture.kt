package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Uses the real return executor so an in-flight recovery cannot be mistaken for a stopped owner. */
internal class TerminalResidualExitFixture : AutoCloseable {
    val now = AtomicLong()
    val tasks = WorkTaskFixture()
    val events = CopyOnWriteArrayList<TaskReturnEventRecord>()
    val powers = CopyOnWriteArrayList<Power>()
    val controllers = CopyOnWriteArrayList<WorkTaskController>()
    val confirmationPublications = AtomicInteger()
    val returnQueue: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    var beforeUnhide: (TaskReturnOperation) -> Unit = {}
    var beforeRemove: (TaskReturnOperation) -> Unit = {}
    var onEvent: (String, JSONObject) -> Unit = { _, _ -> }
    var afterAuthorizationEnded: (Long) -> Unit = { endedAt -> now.set(endedAt + TERMINAL_OFFSET_MS) }
    var releaseDisplay: (Int) -> Unit = { displayId ->
        tasks.tasks = tasks.tasks.map { if (it.displayId == displayId) it.copy(displayId = 0) else it }
    }
    private val platform =
        object : WorkTaskPlatform by tasks {
            override fun reorderAndUnhide(
                taskId: Int,
                placement: TaskPlacement?,
                operation: TaskReturnOperation,
            ) {
                beforeUnhide(operation)
                tasks.reorderAndUnhide(taskId, placement, operation)
            }

            override fun remove(
                taskId: Int,
                operation: TaskReturnOperation,
            ): Boolean {
                beforeRemove(operation)
                return tasks.remove(taskId, operation)
            }
        }
    val returns =
        TaskReturnCoordinator(
            acquirePower = { Power().also(powers::add) },
            event = ::record,
            now = now::get,
            scheduler = returnQueue,
        )

    fun record(
        name: String,
        data: JSONObject,
    ) {
        events.add(TaskReturnEventRecord(name, data))
        onEvent(name, data)
        if (name == "authorizationEnded") {
            // Make the real executor's existing absolute retry schedules due;
            // terminal observation still advances through its production pause.
            afterAuthorizationEnded(data.getLong("atElapsedMs"))
        }
    }

    fun borrow(
        displayId: Int,
        borrowed: List<LiveTaskFact>,
    ): WorkTaskController {
        tasks.returnError = null
        val lease =
            Lease(
                (controllers.size + 1).toLong(),
                WorkTaskFixture.owner,
                now.get(),
                Sessions.DEFAULT_IDLE_MS,
                DisplayTarget(DisplayKind.VIRTUAL, displayId),
            )
        val controller =
            WorkTaskController(
                displayId,
                platform,
                tasks.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = lease.id,
                now = now::get,
                pause = { now.addAndGet(CONFIRMATION_SAMPLE_MS) },
                event = ::record,
                enqueueConfirmedReturnsIntoOlderControllers = { source, confirmed ->
                    confirmationPublications.incrementAndGet()
                    returns.enqueueConfirmedReturnsIntoOlderControllers(source, confirmed)
                },
            )
        controllers.add(controller)
        for (task in borrowed) {
            val handler = checkNotNull(task.topActivityInfo)
            controller.prepareOpen(
                UiRun("open", lease, json("package" to handler.packageName), UiBudget(now.get() + REQUEST_MS, now::get)),
                handler,
            )
        }
        return controller
    }

    fun terminal(controller: WorkTaskController) {
        tasks.returnError = SecurityException("Fixture leaves this return unconfirmed")
        tasks.tasks = tasks.tasks.map { it.copy(forcedHidden = true) }
        returns
            .authorizationEnded(
                controller,
                releaseDisplay = { releaseDisplay(controller.workDisplayId) },
                releaseResources = { if (!controller.isTaskTrackingStopped) controller.close() },
                recordResult = {},
            ).get(WAIT_SECONDS, TimeUnit.SECONDS)
        drainReturnQueue()
        check(controller.isTaskTrackingStopped) { "The actual terminal controller did not close" }
        check(returns.terminalStatus().length() > 0) { "The actual terminal result was not published" }
    }

    fun failedRecovery() {
        returns.recoverVisibility(now.get() + REQUEST_MS)
        check(returns.visibilityWarning() != null) { "The fixture recovery did not leave a current warning" }
    }

    fun ui(active: WorkTaskController? = null): UiBackend {
        val sessions = Sessions(now::get) {}
        if (active != null) {
            sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, active.workDisplayId)).taskController =
                active
        }
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        return UiBackend(context, sessions, "worker", returnCoordinator = returns, taskReturnEvent = ::record)
    }

    fun drainReturnQueue() {
        returnQueue.submit {}.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    override fun close() {
        returnQueue.shutdownNow()
        check(returnQueue.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)) { "The real return executor did not stop" }
        for (controller in controllers) controller.close()
    }

    class Power : TaskReturnPower {
        val releases = AtomicInteger()
        var beforeRelease: () -> Unit = {}

        override fun release() {
            beforeRelease()
            releases.incrementAndGet()
        }
    }

    companion object {
        const val WAIT_SECONDS = 5L
        const val REQUEST_MS = 2000L
        private const val CONFIRMATION_SAMPLE_MS = 25L
        private const val TERMINAL_OFFSET_MS = 300000L
    }
}
