@file:Suppress("MatchingDeclarationName") // The virtual lease's task history and release policy share these task facts.

package com.rainng.androidctl

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

// Management preflight holds a UI reservation; actions update history on the UI executor.
// Expiry reads it on that executor after invalidation. Local release/revoke can still end
// the lease during preflight, so each later platform step checks the original current lease.
internal class DisplayTaskHistory(
    val initialMaxTaskId: Int,
) {
    val moved = mutableSetOf<Int>()
    val foreign = mutableSetOf<Int>()
}

@Suppress("DEPRECATION") // The shell's REAL_GET_TASKS permission allows the public recent-task query.
internal fun initialDisplayTaskHistory(
    context: Context,
    current: () -> Unit,
): DisplayTaskHistory {
    val live = liveActivityTasks(context, current)
    val recent = context.getSystemService(ActivityManager::class.java).getRecentTasks(Int.MAX_VALUE, ActivityManager.RECENT_WITH_EXCLUDED)
    val recentIds =
        recent.filter { HiddenApi.field(it.javaClass, "userId").getInt(it) == 0 }.map { it.taskId }
    current()
    return DisplayTaskHistory((live.filter { it.userId == 0 }.map { it.taskId } + recentIds).maxOrNull() ?: 0)
}

internal enum class TaskReleaseMode {
    RETURN,
    DISCARD,
    ;

    companion object {
        fun requested(args: JSONObject): TaskReleaseMode {
            if (args.has("discardTasks") && args.opt("discardTasks") !is Boolean) {
                throw Rejected("arguments", "discardTasks must be a boolean")
            }
            return if (args.optBoolean("discardTasks")) DISCARD else RETURN
        }
    }
}

internal class TaskReleaseRefused(
    val receipt: JSONObject,
) : RuntimeException(receipt.getString("reason"))

internal fun releaseDisplayTasks(
    command: String,
    lease: Lease,
    mode: TaskReleaseMode,
    liveTasks: () -> List<LiveTaskFact>,
    startOnMain: (LiveTaskFact) -> Int,
    current: () -> Unit,
): JSONObject {
    val history = checkNotNull(lease.taskHistory) { "A virtual lease must have its initial task history" }
    val disposition =
        json(
            "state" to "clear",
            "displayId" to lease.target.displayId,
            "destroyed" to false,
            "rescueTasks" to JSONArray(),
            "disposableTasks" to JSONArray(),
            "returnedTasks" to JSONArray(),
            "unreturnedTasks" to JSONArray(),
        )

    fun refuse(
        result: String,
        reason: String,
        error: JSONObject,
    ): Nothing =
        throw TaskReleaseRefused(
            outcome(command, result, reason, json("target" to lease.target.json(), "taskDisposition" to disposition)).put("error", error),
        )

    val live =
        try {
            current()
            liveTasks()
        } catch (error: Exception) {
            disposition.put("inspectionError", activityProblem(error))
            if (mode == TaskReleaseMode.DISCARD) return disposition.put("state", "discard")
            disposition.put("state", "inspectionFailed")
            refuse(Outcome.NOT_SENT, "Task inspection failed; keep the work display or use --discard-tasks", activityProblem(error))
        }
    val protected = mutableListOf<LiveTaskFact>()
    for (task in live.filter { it.displayId == lease.target.displayId }) {
        val category = displayTaskCategory(task, history)
        disposition.getJSONArray(category).put(displayTaskFact(task, history))
        if (category == "rescueTasks") protected.add(task)
    }
    if (mode == TaskReleaseMode.DISCARD) return disposition.put("state", "discard")
    if (protected.isEmpty()) return disposition
    val failure = returnDisplayTasks(protected, history, disposition, liveTasks, startOnMain, current)
    if (failure != null) refuse(Outcome.FAILED, "Some tasks were not returned; the session and work display are retained", failure)
    return disposition.put("state", "returned")
}

internal fun displayTaskCategory(
    task: LiveTaskFact,
    history: DisplayTaskHistory,
): String = if (displayTaskSource(task, history) == null) "disposableTasks" else "rescueTasks"

private fun displayTaskSource(
    task: LiveTaskFact,
    history: DisplayTaskHistory,
): String? {
    if (task.userId != 0) return null
    return when (task.taskId) {
        in history.moved -> "moved"
        in history.foreign -> "foreign"
        else -> if (task.taskId <= history.initialMaxTaskId) "foreign" else null
    }
}

internal fun displayTaskFact(
    task: LiveTaskFact,
    history: DisplayTaskHistory,
): JSONObject = task.json().apply { displayTaskSource(task, history)?.let { put("source", it) } }

private fun returnDisplayTasks(
    tasks: List<LiveTaskFact>,
    history: DisplayTaskHistory,
    disposition: JSONObject,
    liveTasks: () -> List<LiveTaskFact>,
    startOnMain: (LiveTaskFact) -> Int,
    current: () -> Unit,
): JSONObject? {
    for ((index, task) in tasks.withIndex()) {
        try {
            current()
            val code = startOnMain(task)
            if (!activityStartSuccessful(code) || code == START_RETURN_INTENT_TO_CALLER) {
                throw Rejected("taskReturn", "Platform did not start the task on the main display (code $code)")
            }
            current()
            val returned = liveTasks().any { it.taskId == task.taskId && it.userId == task.userId && it.displayId == 0 }
            if (!returned) throw Rejected("taskReturn", "The original task was not confirmed on the main display")
            disposition.getJSONArray("returnedTasks").put(displayTaskFact(task, history).put("displayId", 0))
        } catch (error: Exception) {
            val remaining = disposition.getJSONArray("unreturnedTasks")
            remaining.put(displayTaskFact(task, history).put("returnError", activityProblem(error)))
            tasks.drop(index + 1).forEach { remaining.put(displayTaskFact(it, history).put("notAttempted", true)) }
            disposition.put("state", "partial")
            return activityProblem(error)
        }
    }
    return null
}

internal fun startTaskOnMain(task: LiveTaskFact): Int {
    val text = task.baseIntentComponent ?: task.origActivity ?: task.realActivity ?: task.baseActivity
    val component = text?.let(ComponentName::unflattenFromString) ?: throw Rejected("taskReturn", "Task has no launchable base component")
    val intent = Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val prepared = PreparedActivity(intent, null, null, emptyList(), component.flattenToString())
    return prepareActivityStart(
        HiddenApi.activityService.invoke(null),
        HiddenApi.startActivity,
        prepared,
        component,
        ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle(),
    )()
}
