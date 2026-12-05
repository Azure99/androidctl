package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal data class ManagementState(
    val gateway: GatewayStatus = GatewayStatus(GatewayState.STOPPED),
    val executor: AttachedWorker? = null,
    val failure: LocalManagementFailure? = null,
    val deviceId: String? = null,
    val pendingRevocations: List<String> = emptyList(),
    val sessionReleaseWorkerId: String? = executor?.workerId,
) {
    val controlsEnabled: Boolean get() = gateway.state != GatewayState.STOPPING
    val executorControlsEnabled: Boolean get() = executor != null && controlsEnabled

    // The observer verifies Binder identity and death independently of Gateway snapshots.
    // Its current attachment wins even when null, so stale Gateway facts cannot revive a dead Worker.
    // Session release still requires the Gateway's attachment because that is the dispatch path.
    fun withObservedWorker(worker: AttachedWorker?): ManagementState =
        copy(
            executor = worker,
            sessionReleaseWorkerId = executor?.workerId,
        )

    fun canReleaseSession(workerId: String): Boolean {
        if (!controlsEnabled) return false
        if (gateway.state == GatewayState.STOPPED) return false
        return sessionReleaseWorkerId == workerId
    }

    fun toJson(pairings: List<PairingSummary>?): JSONObject =
        json(
            "gateway" to gateway.toJson(),
            "workerId" to executor?.workerId,
            "executor" to executor?.status?.toJson(),
            "error" to failure?.details,
            "deviceId" to deviceId,
            "pairings" to pairings?.let { JSONArray(it.map(PairingSummary::toJson)) },
            "pendingRevocations" to JSONArray(pendingRevocations),
        )
}

// A current attachment retains its verified identity when its status observation is unavailable.
internal data class AttachedWorker(
    val workerId: String,
    val status: WorkerStatus?,
    val version: String? = status?.version,
    val buildIdentity: String? = status?.buildIdentity,
)

internal enum class ManagementCause { SHIZUKU_UNAVAILABLE, SHIZUKU_PERMISSION }

internal data class ManagementDiagnostic(
    val text: String,
    val cause: ManagementCause? = null,
)

internal data class RevocationDiagnostic(
    val pairingId: String,
    val reason: ManagementDiagnostic,
)

internal data class LocalManagementFailure(
    val messageResource: Int = R.string.management_operation_failed,
    val diagnostics: List<ManagementDiagnostic>,
    val revocations: List<RevocationDiagnostic> = emptyList(),
) {
    constructor(
        messageResource: Int = R.string.management_operation_failed,
        details: String? = null,
    ) : this(messageResource = messageResource, diagnostics = listOfNotNull(details?.let { ManagementDiagnostic(it) }))

    val details: String? get() = if (diagnostics.isEmpty()) null else diagnostics.joinToString("; ") { it.text }
}

internal class LocalManagementException(
    val failure: LocalManagementFailure,
) : RuntimeException(failure.details)

internal fun localManagementFailure(
    failure: Throwable,
    fallbackMessageResource: Int = R.string.management_operation_failed,
    details: String = message(failure),
): LocalManagementFailure {
    val source = rootCause(failure)
    val code =
        when (source) {
            is LocalManagementException -> return source.failure
            is ConnectionRejection -> source.code
            is Rejected -> source.code
            else -> null
        }
    val cause =
        when (code) {
            "shizukuUnavailable" -> ManagementCause.SHIZUKU_UNAVAILABLE
            "shizukuPermission" -> ManagementCause.SHIZUKU_PERMISSION
            "revokeUnconfirmed" ->
                return LocalManagementFailure(messageResource = R.string.pairing_revocation_unconfirmed, details = details)
            else -> return LocalManagementFailure(messageResource = fallbackMessageResource, details = details)
        }
    return LocalManagementFailure(
        messageResource = R.string.management_shizuku_unavailable,
        diagnostics = listOf(ManagementDiagnostic(text = details, cause = cause)),
    )
}

internal fun combinedManagementFailure(failures: List<LocalManagementFailure>): LocalManagementFailure =
    LocalManagementFailure(
        diagnostics = failures.flatMap { it.diagnostics },
        revocations = failures.flatMap { it.revocations },
    )

internal fun revocationConfirmationFailure(failuresByPairing: Map<String, LocalManagementFailure>): LocalManagementFailure {
    val revocations =
        failuresByPairing.map { (id, failure) ->
            RevocationDiagnostic(pairingId = id, reason = failure.diagnostics.single())
        }
    val rows = revocations.joinToString { "${it.pairingId}: ${it.reason.text}" }
    val rejected = Rejected("revokeUnconfirmed", "Credentials revoked; executor confirmation pending: $rows")
    return localManagementFailure(rejected).copy(revocations = revocations)
}

internal fun gatewayListenerFailure(
    failure: Exception,
    stateBeforeFailure: GatewayState,
): LocalManagementFailure {
    val explanation =
        if (stateBeforeFailure == GatewayState.STARTING) {
            R.string.management_gateway_start_failed
        } else {
            R.string.management_operation_failed
        }
    return LocalManagementFailure(messageResource = explanation, details = message(failure))
}

internal data class ManagementFailureText(
    val messageResource: Int?,
    val details: String?,
)

internal data class ManagementPageFailures(
    val status: List<ManagementFailureText>,
    val executorExit: ManagementFailureText?,
    val pairingRead: ManagementFailureText?,
)

internal fun managementPageFailures(
    facts: ManagementState,
    shizukuState: Result<String>,
    authorizationFailure: LocalManagementFailure?,
    workerRecoveryFailure: LocalManagementFailure?,
    executorExit: ExecutorExitOperation? = null,
    pairingReadFailure: Throwable? = null,
): ManagementPageFailures {
    // Status priority follows the order in which these sources appear on the page.
    val status = mutableListOf<LocalManagementFailure>()
    shizukuState.exceptionOrNull()?.let {
        status.add(localManagementFailure(it, fallbackMessageResource = R.string.shizuku_status_failed))
    }
    authorizationFailure?.let(status::add)
    facts.failure?.let(status::add)
    facts.gateway.failure?.let(status::add)
    workerRecoveryFailure?.let(status::add)
    if (facts.pendingRevocations.isNotEmpty()) {
        status.add(LocalManagementFailure(messageResource = R.string.pairing_revocation_unconfirmed))
    }

    val exitFailure =
        if (executorExit?.state == ExecutorExitState.FAILED) {
            val failure = executorExit.failure ?: LocalManagementFailure()
            failure.copy(messageResource = R.string.executor_exit_failed)
        } else {
            null
        }
    val pairingFailure =
        pairingReadFailure?.let {
            LocalManagementFailure(messageResource = R.string.pairing_read_failed, details = message(it))
        }
    return distinctManagementFailures(
        status = status,
        pendingRevocations = facts.pendingRevocations,
        executorExit = exitFailure,
        pairingRead = pairingFailure,
    )
}

internal fun distinctManagementFailures(
    status: List<LocalManagementFailure>,
    pendingRevocations: List<String>,
    executorExit: LocalManagementFailure?,
    pairingRead: LocalManagementFailure?,
): ManagementPageFailures {
    val controls = listOfNotNull(executorExit, pairingRead)
    val failures = status + controls
    val specific = failures.filter { it.messageResource != R.string.management_operation_failed }
    val specificallyExplained = specific.mapNotNull { it.details }.toSet()

    // Explanations belong to their controls first, then to the first status with that explanation.
    val reservedExplanations = controls.mapTo(mutableSetOf()) { it.messageResource }
    val shownDetails = mutableSetOf<String>()

    // Numbered revocations have first claim on shared Shizuku diagnostics.
    // For all other details, the first occurrence wins in status, exit, then pairing-read order.
    fun takeUnshownDetails(failure: LocalManagementFailure): String? {
        val separate =
            failure.diagnostics.filterNot { diagnostic ->
                failures.any { it.reportsRevocationReason(diagnostic, pendingRevocations) }
            }
        val details = separate.map { it.text }.distinct() - shownDetails
        if (details.isEmpty()) return null
        shownDetails.addAll(details)
        return details.joinToString("; ")
    }

    val visibleStatus = mutableListOf<ManagementFailureText>()
    for (failure in status) {
        val generic = failure.messageResource == R.string.management_operation_failed
        if (generic && failure.details in specificallyExplained) continue

        val explanation = failure.messageResource.takeUnless { it in reservedExplanations }
        val details = takeUnshownDetails(failure)
        if (explanation != null) reservedExplanations.add(explanation)
        if (explanation != null || details != null) {
            visibleStatus.add(ManagementFailureText(messageResource = explanation, details = details))
        }
    }

    fun takeControlTextWithUnshownDetails(failure: LocalManagementFailure?): ManagementFailureText? {
        if (failure == null) return null
        val details = takeUnshownDetails(failure)
        return ManagementFailureText(messageResource = failure.messageResource, details = details)
    }

    val exitText = takeControlTextWithUnshownDetails(executorExit)
    val pairingText = takeControlTextWithUnshownDetails(pairingRead)
    return ManagementPageFailures(status = visibleStatus, executorExit = exitText, pairingRead = pairingText)
}

private fun LocalManagementFailure.reportsRevocationReason(
    diagnostic: ManagementDiagnostic,
    pendingRevocations: List<String>,
): Boolean {
    if (diagnostic.cause == null || revocations.isEmpty()) return false
    if (revocations.any { it.reason == diagnostic }) return true

    // Before a queued rebind runs, requireTarget can repeat a prior Shizuku message
    // under workerUnavailable. Only a standalone report covering every pending ID
    // with the same full reason replaces that separate Shizuku detail.
    if (messageResource != R.string.pairing_revocation_unconfirmed) return false
    if (revocations.map { it.pairingId } != pendingRevocations) return false
    return revocations.all { it.reason.text == diagnostic.text }
}

internal fun executorExitRequestFailure(failure: Exception): LocalManagementFailure {
    val messageResource =
        when ((failure as? Rejected)?.code) {
            "staleWorker" -> R.string.executor_changed
            "workerUnavailable" -> R.string.executor_exit_failed
            else -> R.string.management_operation_failed
        }
    return LocalManagementFailure(messageResource = messageResource, details = message(failure))
}

internal enum class GatewayState {
    STARTING,
    LISTENING,
    STOPPING,
    STOPPED,
    FAILED,
    ;

    val wire: String get() = name.lowercase()
}

internal data class GatewayStatus(
    val state: GatewayState,
    val failure: LocalManagementFailure? = null,
    val traffic: GatewayTraffic? = null,
) {
    val error: String? get() = failure?.details

    fun toJson(): JSONObject =
        json(
            "state" to state.wire,
            "error" to error,
            "port" to traffic?.let { Limits.PORT },
            "connections" to traffic?.connections,
            "clients" to traffic?.clients,
            "activeCalls" to traffic?.activeCalls,
            "activeQueries" to traffic?.activeQueries,
            "queuedCalls" to traffic?.queuedCalls,
            "queuedQueries" to traffic?.queuedQueries,
            "tlsActive" to traffic?.tlsActive,
            "tlsQueued" to traffic?.tlsQueued,
        )
}

internal data class GatewayTraffic(
    val connections: Int,
    val clients: Int,
    val activeCalls: Int,
    val activeQueries: Int,
    val queuedCalls: Int,
    val queuedQueries: Int,
    val tlsActive: Int,
    val tlsQueued: Int,
)

// Immutable Binder result plus the fields used by local management actions.
internal data class WorkerStatus(
    private val raw: String,
    val version: String,
    val uid: Int,
    val workerId: String,
    val session: SessionStatus,
    val helpers: HelperStatus,
    val diagnostics: WorkerDiagnostics,
    val taskReturns: TaskReturnManagementStatus,
    val buildIdentity: String? = null,
    val workDisplays: List<WorkDisplayManagementStatus>,
) {
    fun toJson(): JSONObject = JSONObject(raw)

    val isStopping: Boolean get() = JSONObject(raw).optString("worker") == "stopping"

    companion object {
        fun fromJson(value: JSONObject): WorkerStatus =
            WorkerStatus(
                value.toString(),
                value.getString("version"),
                value.getInt("uid"),
                value.getString("workerId"),
                SessionStatus.fromJson(value.getJSONObject("session")),
                HelperStatus.fromJson(value.getJSONObject("helpers")),
                WorkerDiagnostics.fromJson(value.getJSONObject("diagnostics")),
                TaskReturnManagementStatus.fromJson(value),
                buildIdentity = value.nullableString("buildIdentity"),
                workDisplays = value.getJSONArray("workDisplays").objects().map(WorkDisplayManagementStatus::fromJson),
            )
    }
}

internal data class WorkDisplayManagementStatus(
    val displayId: Int,
    val authorizationEnded: Boolean,
    val tasksOnDisplay: List<ManagedTaskReturn>,
    val inspectionError: String?,
) {
    val hasTasksOrUnknown: Boolean get() = inspectionError != null || tasksOnDisplay.isNotEmpty()

    companion object {
        fun fromJson(value: JSONObject): WorkDisplayManagementStatus {
            val displayId = value.getInt("displayId")
            val tasksOnDisplay =
                value.getJSONArray("taskResults").objects().filter { task ->
                    task.getInt("lastDisplayId") == displayId && task.getString("destination") != TaskDestination.REMOVED.wire
                }
            return WorkDisplayManagementStatus(
                displayId = displayId,
                // The producer adds this marker only after authorization ends; active displays omit it.
                authorizationEnded = value.optBoolean("authorizationEnded"),
                tasksOnDisplay = tasksOnDisplay.map(ManagedTaskReturn::fromJson),
                inspectionError = value.nullableString("taskInspectionError"),
            )
        }
    }
}

internal data class TaskReturnManagementStatus(
    val sampledAtElapsedMs: Long,
    val sampledAtEpochMs: Long,
    val pending: List<PendingTaskReturnStatus>,
    val terminals: List<TaskReturnTerminalStatus>,
    val visibilityWarning: List<ManagedTaskReturn>?,
    val protectionReturns: List<ManagedTaskReturn>,
) {
    companion object {
        fun fromJson(value: JSONObject): TaskReturnManagementStatus {
            val endedDisplays = value.getJSONArray("workDisplays").objects().filter { it.optBoolean("authorizationEnded") }
            val pending = mutableListOf<PendingTaskReturnStatus>()
            for (display in endedDisplays) {
                if (display.getString("state") == "returned") continue
                val unfinished =
                    display
                        .getJSONArray("taskResults")
                        .objects()
                        .map(ManagedTaskReturn::fromJson)
                        .filterNot { it.confirmed }
                pending.add(
                    PendingTaskReturnStatus(
                        displayId = display.getInt("displayId"),
                        initialAttemptCompleted = display.getBoolean("initialAttemptCompleted"),
                        nextRetryAtElapsedMs = display.nullableLong("nextRetryAtElapsedMs"),
                        finalHandlingAtElapsedMs = display.getLong("finalHandlingAtElapsedMs"),
                        tasks = unfinished,
                        inspectionError = display.nullableString("taskInspectionError"),
                    ),
                )
            }
            return TaskReturnManagementStatus(
                sampledAtElapsedMs = value.getLong("sampledAtElapsedMs"),
                sampledAtEpochMs = value.getLong("sampledAtEpochMs"),
                pending = pending,
                terminals = value.getJSONArray("finalHandlings").objects().map(TaskReturnTerminalStatus::fromJson),
                visibilityWarning =
                    value
                        .optJSONObject("taskVisibilityWarning")
                        ?.getJSONArray("taskResults")
                        ?.objects()
                        ?.map(ManagedTaskReturn::fromJson),
                protectionReturns =
                    value
                        .getJSONObject(
                            "mainProtection",
                        ).getJSONArray("returned")
                        .objects()
                        .map(ManagedTaskReturn::fromJson),
            )
        }
    }
}

internal data class PendingTaskReturnStatus(
    val displayId: Int,
    val initialAttemptCompleted: Boolean,
    val nextRetryAtElapsedMs: Long?,
    val finalHandlingAtElapsedMs: Long,
    val tasks: List<ManagedTaskReturn>,
    val inspectionError: String?,
)

internal data class ManagedTaskReturn(
    val packageName: String?,
    val appName: String?,
    val handledAs: TaskOwner,
    val destination: TaskDestination,
    val confirmed: Boolean,
    val identity: TaskIdentity,
) {
    companion object {
        fun fromJson(value: JSONObject): ManagedTaskReturn =
            ManagedTaskReturn(
                packageName = value.nullableString("package"),
                appName = value.nullableString("appName"),
                handledAs = TaskOwner.entries.single { it.wire == value.getString("handledAs") },
                destination = TaskDestination.entries.single { it.wire == value.getString("destination") },
                confirmed = value.getBoolean("returnConfirmed"),
                identity = TaskIdentity(userId = value.getInt("userId"), taskId = value.getInt("taskId")),
            )
    }
}

internal data class TaskReturnTerminalStatus(
    val id: Long,
    val displayId: Int,
    val acknowledgedAtElapsedMs: Long?,
    val tasks: List<TerminalTaskReturn>,
) {
    companion object {
        fun fromJson(value: JSONObject): TaskReturnTerminalStatus =
            TaskReturnTerminalStatus(
                id = value.getLong("id"),
                displayId = value.getInt("displayId"),
                acknowledgedAtElapsedMs = value.nullableLong("acknowledgedAtElapsedMs"),
                tasks =
                    value.getJSONArray("taskResults").objects().map { task ->
                        TerminalTaskReturn(
                            result = ManagedTaskReturn.fromJson(task),
                            displayIdBeforeFinalHandling = task.getInt("displayIdBeforeFinalHandling"),
                            handledAsBeforeFinalHandling =
                                TaskOwner.entries.single {
                                    it.wire ==
                                        task.getString("handledAsBeforeFinalHandling")
                                },
                        )
                    },
            )
    }
}

internal data class TerminalTaskReturn(
    val result: ManagedTaskReturn,
    val displayIdBeforeFinalHandling: Int,
    val handledAsBeforeFinalHandling: TaskOwner,
)

private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)

internal data class SessionStatus(
    val name: String?,
    val pairingName: String?,
    val idleSeconds: Long,
    val ui: Int,
    val shell: Int,
    val file: Int,
    val leaseId: Long?,
    val targetKind: String? = null,
    val targetDisplayId: Int? = null,
) {
    companion object {
        fun fromJson(value: JSONObject): SessionStatus =
            SessionStatus(
                value.nullableString("name"),
                value.nullableString("pairingName"),
                value.getLong("idleSeconds"),
                value.getInt("ui"),
                value.getInt("shell"),
                value.getInt("file"),
                if (value.isNull("leaseId")) null else value.getLong("leaseId"),
                value.optJSONObject("target")?.getString("kind"),
                value.optJSONObject("target")?.getInt("displayId"),
            )
    }
}

internal data class HelperStatus(
    val active: List<String>,
) {
    companion object {
        fun fromJson(value: JSONObject): HelperStatus =
            HelperStatus(value.getJSONArray("active").let { active -> List(active.length(), active::getString) })
    }
}

internal data class WorkerDiagnostics(
    val uiCleanup: String?,
    val notificationCleanup: String?,
    val maintenance: Map<String, String>,
) {
    companion object {
        fun fromJson(value: JSONObject): WorkerDiagnostics =
            WorkerDiagnostics(
                value.nullableString("uiCleanup"),
                value.nullableString("notificationCleanup"),
                value.getJSONObject("maintenance").let { entries -> entries.keys().asSequence().associateWith(entries::getString) },
            )
    }
}

private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)
