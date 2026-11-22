package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal enum class TaskReturnOperation { NORMAL, TERMINAL, EXIT, RECOVERY }

internal enum class TaskExitPhase(
    val wire: String,
) {
    MAIN_HIDDEN("mainHidden"),
    USER_TASKS("userTasks"),
    AGENT_TASKS("agentTasks"),
}

internal data class TaskIdentity(
    val userId: Int,
    val taskId: Int,
)

internal data class BorrowedTaskVisibilityRequest(
    val identity: TaskIdentity,
    val workDisplayId: Int,
    val deadline: Long,
    val commitWithCurrentLease: (() -> Unit) -> Unit,
)

internal enum class TaskStartMode { ORDINARY, SEPARATE }

internal enum class TaskOrigin(
    val wire: String,
) {
    BORROWED("borrowed"),
    PULLED_IN("pulledIn"),
    CREATED("created"),
    UNKNOWN("unknown"),
}

internal enum class TaskOwner(
    val wire: String,
) {
    USER("user"),
    AGENT("agent"),
}

internal enum class TaskDestination(
    val wire: String,
) {
    MAIN_TOP("mainTop"),
    MAIN_BOTTOM("mainBottom"),
    ON_MAIN("onMain"),
    ON_WORK_DISPLAY("onWorkDisplay"),
    MAIN_STILL_HIDDEN("mainStillHidden"),
    OTHER_DISPLAY("otherDisplay"),
    REMOVED("removed"),
    UNKNOWN("unknown"),
}

internal enum class TaskReturnEvidence(
    val wire: String,
) {
    OBSERVED("observed"),
    CALL_RETURNED("callReturned"),
    MOVED_OUTSIDE_PRODUCT("movedOutsideProduct"),
    REMOVED("removed"),
}

internal data class TaskReturnFailure(
    val cause: Throwable,
    val locationError: Throwable? = null,
) {
    fun toJson(): JSONObject =
        activityProblem(cause).apply {
            locationError?.let { put("locationError", activityProblem(it)) }
        }
}

internal data class TaskOpenResult(
    val taskId: Int,
    val userId: Int,
    val borrowed: Boolean,
    val reborrowed: Boolean,
    val origin: TaskOrigin,
    val handledAs: TaskOwner,
)

internal data class ControlledTaskResult(
    val fact: LiveTaskFact,
    val origin: TaskOrigin,
    val handledAs: TaskOwner,
    val destination: TaskDestination,
    val returnConfirmed: Boolean,
    val returnEvidence: TaskReturnEvidence?,
    val returnError: TaskReturnFailure?,
    val appName: String? = null,
) {
    val identity: TaskIdentity get() = TaskIdentity(fact.userId, fact.taskId)

    fun toJson(): JSONObject =
        json(
            "taskId" to fact.taskId,
            "userId" to fact.userId,
            "lastDisplayId" to fact.displayId,
            "package" to fact.topActivityInfo?.packageName,
            "appName" to appName,
            "origin" to origin.wire,
            "handledAs" to handledAs.wire,
            "destination" to destination.wire,
            "returnConfirmed" to returnConfirmed,
        ).apply {
            returnEvidence?.let { put("returnEvidence", it.wire) }
            returnError?.let { put("returnError", it.toJson()) }
        }
}

internal data class TaskTerminalResult(
    val displayId: Int,
    val beforeTasks: Map<Int, TaskBeforeTerminal>,
    val controller: WorkTaskController,
) {
    val tasks: List<ControlledTaskResult> get() = controller.publishedTaskResults()
}

internal data class TaskBeforeTerminal(
    val displayId: Int,
    val handledAs: TaskOwner,
)

/** A newer controller holds the current fact even before it confirms a return. */
internal class TaskFactOwnership(
    controllers: List<WorkTaskController>,
) {
    private val controllersNewestFirst = controllers.distinct().sortedByDescending { it.originatingLeaseId }

    fun latestHolder(identity: TaskIdentity): WorkTaskController? =
        controllersNewestFirst.firstOrNull { candidate ->
            candidate.publishedTaskResults().any { it.identity == identity }
        }

    fun ownsTask(
        controller: WorkTaskController,
        identity: TaskIdentity,
    ): Boolean = latestHolder(identity) === controller

    fun olderControllers(source: WorkTaskController): List<WorkTaskController> {
        val sourceIndex = controllersNewestFirst.indexOf(source)
        if (sourceIndex < 0) return emptyList()
        return controllersNewestFirst.drop(sourceIndex + 1)
    }

    fun confirmedReturnsHeldBy(
        source: WorkTaskController,
        tasks: List<ControlledTaskResult>,
    ): List<ControlledTaskResult> = tasks.filter { it.returnConfirmed && ownsTask(source, it.identity) }
}

internal sealed interface TaskExitSelection {
    fun includes(identity: TaskIdentity): Boolean

    data object AllTasks : TaskExitSelection {
        override fun includes(identity: TaskIdentity): Boolean = true
    }

    data class UnconfirmedResiduals(
        val identities: Set<TaskIdentity>,
    ) : TaskExitSelection {
        override fun includes(identity: TaskIdentity): Boolean = identity in identities
    }
}

internal data class TaskExitParticipant(
    val controller: WorkTaskController,
    val selection: TaskExitSelection,
    val ownership: TaskFactOwnership,
    val releaseDisplay: (Long) -> Unit,
) {
    fun ownsTask(identity: TaskIdentity): Boolean = selection.includes(identity) && ownership.ownsTask(controller, identity)

    fun taskResults(): List<ControlledTaskResult> = controller.publishedTaskResults().filter { ownsTask(it.identity) }
}

internal data class WorkerExitPlan(
    val deadline: Long,
    val lease: Lease?,
    val participants: List<TaskExitParticipant>,
    val closeConnections: (Long) -> Unit,
    val releaseReturnPower: () -> Unit,
)

internal fun visibilityResultAfterUnhide(
    previous: ControlledTaskResult,
    fact: LiveTaskFact?,
    removed: Boolean,
    unhideReturned: Boolean = true,
): ControlledTaskResult {
    if (removed) {
        return previous.copy(
            destination = TaskDestination.REMOVED,
            returnConfirmed = true,
            returnEvidence = TaskReturnEvidence.REMOVED,
            returnError = null,
        )
    }
    if (fact == null) {
        return previous.copy(
            destination = TaskDestination.UNKNOWN,
            returnConfirmed = false,
            returnEvidence = null,
            returnError = previous.returnError ?: TaskReturnFailure(Rejected("taskReturn", "Task location and visibility are unconfirmed")),
        )
    }
    if (fact.displayId != 0) {
        return previous.copy(
            fact = fact,
            destination = TaskDestination.OTHER_DISPLAY,
            returnConfirmed = false,
            returnEvidence = null,
            returnError = previous.returnError ?: TaskReturnFailure(Rejected("taskReturn", "Task visibility is unconfirmed")),
        )
    }
    val evidence =
        when {
            fact.forcedHidden == true -> null
            fact.forcedHidden == false -> TaskReturnEvidence.OBSERVED
            unhideReturned -> TaskReturnEvidence.CALL_RETURNED
            fact.visible -> TaskReturnEvidence.OBSERVED
            else -> null
        }
    return previous.copy(
        fact = fact,
        handledAs = TaskOwner.USER,
        destination = if (fact.forcedHidden == true) TaskDestination.MAIN_STILL_HIDDEN else TaskDestination.ON_MAIN,
        returnConfirmed = evidence != null,
        returnEvidence = evidence,
        returnError =
            if (evidence == null) {
                previous.returnError ?: TaskReturnFailure(Rejected("taskReturn", "Task visibility is unconfirmed"))
            } else {
                null
            },
    )
}

internal data class TaskDisposition(
    val displayId: Int,
    val tasks: List<ControlledTaskResult>,
    val inspectionError: String? = null,
) {
    val complete: Boolean get() = inspectionError == null && tasks.all { it.returnConfirmed }

    fun toJson(): JSONObject =
        json(
            "displayId" to displayId,
            "taskResults" to JSONArray(tasks.map { it.toJson() }),
        )
}

internal data class TaskProtectionReturn(
    val task: ControlledTaskResult,
    val timing: String,
) {
    fun toJson(): JSONObject =
        task.toJson().put("timing", timing).put(
            "message",
            if (task.returnConfirmed) {
                "The action reached the user's application; its task was returned and its page may have changed. Do not repeat the action; tell the user"
            } else {
                "The action reached the user's application; return was not confirmed. Do not repeat the action; tell the user"
            },
        )
}

internal data class TaskProtectionStatus(
    val listening: Boolean,
    val listenerError: String?,
    val returned: List<TaskProtectionReturn>,
) {
    fun toJson(): JSONObject =
        json(
            "mode" to if (listening) "eventDriven" else "commandOnly",
            "listenerError" to listenerError,
            "returned" to JSONArray(returned.map { it.toJson() }),
        )
}

internal data class WorkTaskControllerStatus(
    val disposition: TaskDisposition,
    val mainProtection: TaskProtectionStatus,
) {
    fun toJson(authorizationEnded: Boolean = false): JSONObject =
        disposition
            .toJson()
            .put("mainProtection", mainProtection.toJson())
            .put("taskInspectionError", disposition.inspectionError)
            .apply {
                if (authorizationEnded) {
                    put("authorizationEnded", true)
                    put("state", if (disposition.complete) "returned" else "partial")
                }
            }
}
