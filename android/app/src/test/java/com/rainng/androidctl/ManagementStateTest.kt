package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagementStateTest {
    private fun visibleStatus(failures: List<LocalManagementFailure>): List<ManagementFailureText> =
        distinctManagementFailures(
            status = failures,
            pendingRevocations = emptyList(),
            executorExit = null,
            pairingRead = null,
        ).status

    @Test fun missingShizukuAndMissingAuthorizationUseTheApprovedExplanationOnce() {
        for (code in listOf("shizukuUnavailable", "shizukuPermission")) {
            val rejected = Rejected(code, "Start Shizuku and authorize AndroidCtl")
            val localFailure = localManagementFailure(rejected)
            val failures =
                managementPageFailures(
                    facts = ManagementState(failure = localFailure),
                    shizukuState = Result.failure(rejected),
                    authorizationFailure = localFailure,
                    workerRecoveryFailure = localFailure,
                )
            val failure = failures.status.single()
            val explanation = requireNotNull(failure.messageResource)
            assertEquals(
                "Shizuku isn’t running or hasn’t authorized AndroidCtl. Start Shizuku, then tap Authorize Shizuku.",
                managementTestStrings()(explanation),
            )
            assertEquals(
                "Shizuku 未运行或未授权 AndroidCtl。请先启动 Shizuku，再点“授权 Shizuku”。",
                managementTestStrings("values-zh-rCN")(explanation),
            )
            assertEquals("Start Shizuku and authorize AndroidCtl", failure.details)
        }
    }

    @Test fun onlyAGatewayStartupFailureUsesTheApprovedStartupExplanation() {
        val portFailure = IllegalStateException("Address already in use")
        val startup = gatewayListenerFailure(portFailure, stateBeforeFailure = GatewayState.STARTING)
        assertEquals(
            "Couldn’t start the Gateway. If another app is using its port, close that app, then tap Refresh status.",
            managementTestStrings()(startup.messageResource),
        )
        assertEquals(
            "无法启动网关。如果它的端口被其它应用占用，请先关掉那个应用，再点“刷新状态”。",
            managementTestStrings("values-zh-rCN")(startup.messageResource),
        )
        for (state in listOf(GatewayState.LISTENING, GatewayState.STOPPING)) {
            val other = gatewayListenerFailure(portFailure, stateBeforeFailure = state)
            assertEquals(R.string.management_operation_failed, other.messageResource)
        }
        val failures =
            managementPageFailures(
                facts =
                    ManagementState(
                        gateway = GatewayStatus(GatewayState.FAILED, startup),
                        failure = LocalManagementFailure(details = startup.details),
                    ),
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = null,
            )
        assertEquals(startup.messageResource, failures.status.single().messageResource)
        assertEquals("Address already in use", failures.status.single().details)
    }

    @Test fun equalDetailsDoNotHideDifferentSpecificExplanations() {
        val startup = gatewayListenerFailure(IllegalStateException("Permission denied"), stateBeforeFailure = GatewayState.STARTING)
        val permission = localManagementFailure(Rejected("shizukuPermission", "Permission denied"))
        val failures = visibleStatus(listOf(startup, permission))
        assertEquals(
            listOf(R.string.management_gateway_start_failed, R.string.management_shizuku_unavailable),
            failures.map { it.messageResource },
        )
        assertEquals(listOf("Permission denied"), failures.mapNotNull { it.details })
    }

    @Test fun aLocallyRevokedPairingAwaitingWorkerConfirmationHasNoGenericFailureExplanation() {
        val rejected = Rejected("revokeUnconfirmed", "Credentials revoked; worker confirmation pending")
        val facts =
            ManagementState(
                failure = localManagementFailure(rejected),
                pendingRevocations = listOf("revoked-pairing"),
            )
        val failures =
            managementPageFailures(
                facts = facts,
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = null,
            )
        val failure = failures.status.single()
        val explanation = requireNotNull(failure.messageResource)
        assertEquals(
            "Pairing revoked on this phone. The executor hasn’t confirmed it yet; AndroidCtl will tell it again when it connects or when you tap Refresh status.",
            managementTestStrings()(explanation),
        )
        assertEquals(
            "已在本机撤销配对。执行器还没有确认；执行器连接时或点“刷新状态”时，AndroidCtl 会再通知它。",
            managementTestStrings("values-zh-rCN")(explanation),
        )
        assertEquals("Credentials revoked; worker confirmation pending", facts.toJson(null).getString("error"))
        assertFalse(facts.toJson(null).has("failure"))
        assertFalse(facts.toJson(null).has("messageResource"))
    }

    @Test fun aPendingLocalRevocationIsExplainedBeforeTheWorkerRepliesAndDisappearsWhenConfirmed() {
        val pending = ManagementState(pendingRevocations = listOf("revoked-pairing"))
        val failures =
            managementPageFailures(
                facts = pending,
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = null,
            )
        assertEquals(R.string.pairing_revocation_unconfirmed, failures.status.single().messageResource)
        val confirmed = pending.copy(pendingRevocations = emptyList())
        assertTrue(
            managementPageFailures(
                facts = confirmed,
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = null,
            ).status.isEmpty(),
        )
    }

    @Test fun aLocalWriteFailureAndOtherManagementFailuresKeepTheGenericExplanation() {
        val localWrite = localManagementFailure(IllegalStateException("Credential write failed"))
        val wrongMode = localManagementFailure(Rejected("shizukuMode", "Start Shizuku without root"))
        assertEquals(R.string.management_operation_failed, localWrite.messageResource)
        assertEquals(R.string.management_operation_failed, wrongMode.messageResource)
        val failures =
            managementPageFailures(
                facts = ManagementState(failure = localWrite),
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = wrongMode,
            )
        assertEquals(
            listOf(
                ManagementFailureText(messageResource = R.string.management_operation_failed, details = localWrite.details),
                ManagementFailureText(messageResource = null, details = wrongMode.details),
            ),
            failures.status,
        )
    }

    @Test fun duplicatePairingStoreReadErrorsKeepOneDetailByThePairingControls() {
        val incompleteJson = "{"
        val gatewayRead = requireNotNull(runCatching { JSONObject(incompleteJson) }.exceptionOrNull())
        val pageRead = requireNotNull(runCatching { JSONObject(incompleteJson) }.exceptionOrNull())
        val failures =
            managementPageFailures(
                facts = ManagementState(failure = localManagementFailure(gatewayRead)),
                shizukuState = Result.success("Authorized"),
                authorizationFailure = null,
                workerRecoveryFailure = null,
                pairingReadFailure = pageRead,
            )
        assertTrue(failures.status.isEmpty())
        val byPairingControls = requireNotNull(failures.pairingRead)
        assertEquals(R.string.pairing_read_failed, byPairingControls.messageResource)
        assertEquals(pageRead.message, byPairingControls.details)
    }

    @Test fun differentTechnicalDetailsAreRetainedEvenWhenTheyShareAnExplanation() {
        val first = LocalManagementFailure(details = "First operation failed")
        val second = LocalManagementFailure(details = "Second operation failed")
        val status = visibleStatus(listOf(first, second, first))
        assertEquals(listOf(first.details, second.details), status.map { it.details })
        assertEquals(listOf(R.string.management_operation_failed, null), status.map { it.messageResource })
    }

    @Test fun aSharedShizukuDetailIsShownOnlyInsideTheCompleteRevocationDiagnostic() {
        val shizuku = Rejected("shizukuUnavailable", "Start Shizuku using ADB or wireless debugging on the device")
        val revocation = revocationConfirmationFailure(mapOf("revoked-pairing" to localManagementFailure(shizuku)))
        val failures =
            managementPageFailures(
                facts =
                    ManagementState(
                        failure = revocation,
                        pendingRevocations = listOf("revoked-pairing"),
                    ),
                shizukuState = Result.failure(shizuku),
                authorizationFailure = localManagementFailure(shizuku),
                workerRecoveryFailure = null,
            )
        assertEquals(2, failures.status.size)
        val shizukuExplanation = failures.status.single { it.messageResource == R.string.management_shizuku_unavailable }
        val revocationExplanation = failures.status.single { it.messageResource == R.string.pairing_revocation_unconfirmed }
        assertEquals(null, shizukuExplanation.details)
        assertEquals(
            "Credentials revoked; executor confirmation pending: revoked-pairing: ${shizuku.message}",
            revocationExplanation.details,
        )
    }

    @Test fun differentDetailsSurviveEvenWhenTheyReferToTheSameException() {
        val source = IllegalStateException("Credential write failed")
        val original = localManagementFailure(source)
        val withContext = localManagementFailure(source, details = "Pairing credential write failed: ${source.message}")
        val failures = listOf(original, withContext)
        assertEquals(listOf(original.details, withContext.details), visibleStatus(failures).map { it.details })
    }

    @Test fun identicalDetailsAppearOnceAcrossIndependentFailuresWithoutMatchingSubstrings() {
        val first = localManagementFailure(Rejected("workerUnavailable", "Worker died during attachment"))
        val second = localManagementFailure(Rejected("workerUnavailable", "Worker died during attachment"))
        val overlapping = localManagementFailure(Rejected("workerUnavailable", "Attachment failed: Worker died during attachment"))
        val withoutSource = LocalManagementFailure(details = "Independent failure")
        val equalWithoutSource = LocalManagementFailure(details = "Independent failure")
        val failures = listOf(first, second, overlapping, withoutSource, equalWithoutSource)
        assertEquals(listOf(first.details, overlapping.details, withoutSource.details), visibleStatus(failures).map { it.details })
    }

    @Test fun sharedShizukuDetailsAreShownOnceWithoutHidingDifferentDiagnosticsWithTheSameCode() {
        for (code in listOf("shizukuUnavailable", "shizukuPermission")) {
            val status = Rejected(code, "Local status check failed")
            val authorization = localManagementFailure(Rejected(code, status.message))
            val revocationCause = localManagementFailure(Rejected(code, status.message))
            val revocation = revocationConfirmationFailure(mapOf("revoked-pairing" to revocationCause))
            val remote = localManagementFailure(Rejected(code, "Worker did not confirm observing the Shizuku server"))
            val failures =
                managementPageFailures(
                    facts = ManagementState(failure = revocation, pendingRevocations = listOf("revoked-pairing")),
                    shizukuState = Result.failure(status),
                    authorizationFailure = authorization,
                    workerRecoveryFailure = remote,
                )
            assertEquals(listOf(revocation.details, remote.details), failures.status.mapNotNull { it.details })
            assertEquals(1, failures.status.count { it.messageResource == R.string.pairing_revocation_unconfirmed })
        }
    }

    @Test fun differentLocalShizukuStatesRemainSeparate() {
        val unreachable = localManagementFailure(Rejected("shizukuUnavailable", "Shizuku is not reachable"))
        val unauthorized = localManagementFailure(Rejected("shizukuPermission", "Shizuku has not authorized this App"))
        val status = visibleStatus(listOf(unreachable, unauthorized))
        assertEquals(listOf(unreachable.details, unauthorized.details), status.map { it.details })
        assertEquals(listOf(R.string.management_shizuku_unavailable, null), status.map { it.messageResource })
    }

    @Test fun revocationKeepsTheOriginalOrderAndOneReasonPerPairing() {
        val first = localManagementFailure(Rejected("shizukuUnavailable", "Start Shizuku"))
        val second = localManagementFailure(Rejected("shizukuUnavailable", "Start Shizuku on the device"))
        val remote = localManagementFailure(Rejected("shizukuUnavailable", "Worker did not confirm observing the Shizuku server"))
        val revocation =
            revocationConfirmationFailure(
                linkedMapOf("first-pairing" to first, "second-pairing" to second, "remote-pairing" to remote),
            )
        assertEquals(
            "Credentials revoked; executor confirmation pending: first-pairing: Start Shizuku, " +
                "second-pairing: Start Shizuku on the device, remote-pairing: Worker did not confirm observing the Shizuku server",
            revocation.details,
        )
        val page = visibleStatus(listOf(first, revocation))
        assertEquals(listOf(revocation.details), page.mapNotNull { it.details })
    }

    @Test fun aCombinedFailureKeepsTheActionOrderAndShowsTheSharedDetailOnlyInTheRevocation() {
        val shizuku = localManagementFailure(Rejected("shizukuUnavailable", "Start Shizuku"))
        val revocation = revocationConfirmationFailure(mapOf("revoked-pairing" to shizuku))
        val network = LocalManagementFailure(details = "Network recovery failed")
        val combined = combinedManagementFailure(listOf(network, revocation))
        val observed = localManagementFailure(LocalManagementException(combined))
        val failures = visibleStatus(listOf(shizuku, observed))
        assertEquals(2, failures.size)
        assertEquals(null, failures.single { it.messageResource == R.string.management_shizuku_unavailable }.details)
        val visible = failures.single { it.messageResource == R.string.management_operation_failed }
        assertEquals("Network recovery failed; ${revocation.details}", visible.details)
    }

    @Test fun combinedFailuresRetainEveryActionUntilThePageRemovesRepeatedDetails() {
        for (code in listOf("shizukuUnavailable", "shizukuPermission")) {
            val status = Rejected(code, "Start Shizuku")
            val direct = localManagementFailure(status)
            val revocationCause = localManagementFailure(Rejected(code, status.message))
            val revocation =
                revocationConfirmationFailure(
                    linkedMapOf("first-pairing" to revocationCause, "second-pairing" to revocationCause),
                )
            val firstIndependent = localManagementFailure(Rejected(code, status.message))
            val secondIndependent = localManagementFailure(Rejected(code, status.message))
            val combined = combinedManagementFailure(listOf(direct, revocation, firstIndependent, secondIndependent))
            val numbered = "Credentials revoked; executor confirmation pending: first-pairing: Start Shizuku, second-pairing: Start Shizuku"
            assertEquals("Start Shizuku; $numbered; Start Shizuku; Start Shizuku", combined.details)
            val failures =
                managementPageFailures(
                    facts =
                        ManagementState(
                            failure = localManagementFailure(LocalManagementException(combined)),
                            pendingRevocations = listOf("first-pairing", "second-pairing"),
                        ),
                    shizukuState = Result.failure(status),
                    authorizationFailure = null,
                    workerRecoveryFailure = null,
                )
            assertEquals(listOf(numbered), failures.status.mapNotNull { it.details })
            assertEquals(R.string.pairing_revocation_unconfirmed, revocation.messageResource)
            assertEquals(3, failures.status.size)
        }
    }

    @Test fun managementFailuresGiveLocalizedUserExplanationsAndKeepRawDetailsForDiagnostics() {
        val stopped = executorExitRequestFailure(Rejected("workerUnavailable", "Executor is no longer attached"))
        val changed = executorExitRequestFailure(Rejected("staleWorker", "Executor changed; review it before requesting exit"))
        val other = executorExitRequestFailure(IllegalStateException("Platform failure"))
        val english = managementTestStrings("values")
        val chinese = managementTestStrings("values-zh-rCN")
        assertEquals("Couldn’t stop the executor. Tap Refresh status and try again.", english(stopped.messageResource))
        assertEquals("无法停止执行器。请点“刷新状态”后再试。", chinese(stopped.messageResource))
        assertEquals("执行器已更换。请查看后再试。", chinese(changed.messageResource))
        assertEquals("操作未完成。请点“刷新状态”后再试。", chinese(other.messageResource))
        assertEquals("Executor is no longer attached", stopped.details)
        assertEquals("Executor changed; review it before requesting exit", changed.details)
        assertEquals("Platform failure", other.details)
    }

    @Test fun verifiedObservationTakesPriorityWhileSessionReleaseKeepsTheGatewayIdentity() {
        val gateway =
            ManagementState(
                gateway = GatewayStatus(GatewayState.LISTENING),
                executor = AttachedWorker("gateway-worker", null),
            )
        val observed = AttachedWorker("observed-worker", null)
        val management = gateway.withObservedWorker(observed)
        assertEquals(observed, management.executor)
        assertFalse(management.canReleaseSession(observed.workerId))
        assertTrue(management.canReleaseSession("gateway-worker"))
        assertEquals(null, gateway.withObservedWorker(null).executor)
    }

    @Test fun localObservationAllowsExitButCannotReleaseTheSessionThroughAnAbsentGateway() {
        val worker = WorkerStatus.fromJson(worker())
        val local =
            ManagementState(
                executor = AttachedWorker(worker.workerId, worker),
                sessionReleaseWorkerId = null,
            )
        assertEquals(
            7L,
            local.executor
                ?.status
                ?.session
                ?.leaseId,
        )
        assertTrue(local.executorControlsEnabled)
        assertFalse(local.canReleaseSession(worker.workerId))

        val gateway = local.copy(gateway = GatewayStatus(GatewayState.LISTENING), sessionReleaseWorkerId = worker.workerId)
        assertTrue(gateway.canReleaseSession(worker.workerId))
        assertFalse(gateway.canReleaseSession("replacement-worker"))
        assertFalse(gateway.copy(gateway = GatewayStatus(GatewayState.STOPPING)).canReleaseSession(worker.workerId))
    }

    @Test fun unavailableObservationKeepsIdentityAndExecutorControls() {
        val state =
            ManagementState(
                gateway = GatewayStatus(GatewayState.LISTENING),
                executor = AttachedWorker("known-worker", null),
            )
        val dump = state.toJson(null)
        assertEquals("known-worker", dump.getString("workerId"))
        assertTrue(dump.isNull("executor"))
        assertTrue(state.executorControlsEnabled)
        assertFalse(state.copy(executor = null).executorControlsEnabled)
        assertTrue(state.copy(gateway = GatewayStatus(GatewayState.FAILED)).executorControlsEnabled)
        val stopping = state.copy(gateway = GatewayStatus(GatewayState.STOPPING))
        assertFalse(stopping.controlsEnabled)
        assertFalse(stopping.executorControlsEnabled)
        assertEquals("known-worker", stopping.toJson(null).getString("workerId"))
    }

    @Test fun noLeaseRetainsBusyResourcesAndConfirmedCleanupDiagnostic() {
        val source =
            worker().apply {
                getJSONObject("session").put("name", JSONObject.NULL).put("leaseId", JSONObject.NULL).put("ui", 2)
                getJSONObject("diagnostics")
                    .put("uiCleanup", "UiAutomation disconnect failed")
                    .put("notificationCleanup", "Notification listener unregister failed")
            }
        val worker = WorkerStatus.fromJson(source)
        val state = ManagementState(executor = AttachedWorker("worker", worker))
        val observed = state.toJson(null).getJSONObject("executor")
        assertTrue(observed.getJSONObject("session").isNull("leaseId"))
        assertEquals(2, observed.getJSONObject("session").getInt("ui"))
        assertEquals("UiAutomation disconnect failed", observed.getJSONObject("diagnostics").getString("uiCleanup"))
        assertEquals("Notification listener unregister failed", worker.diagnostics.notificationCleanup)
        assertEquals("Notification listener unregister failed", observed.getJSONObject("diagnostics").getString("notificationCleanup"))
        assertTrue(state.executorControlsEnabled)
    }

    @Test fun workerSnapshotRetainsManagementFactsWithoutSharingMutableJson() {
        val source = worker()
        val value = WorkerStatus.fromJson(source)
        assertJson(source, value.toJson())
        assertEquals("0.3.0", value.version)
        assertEquals(2000, value.uid)
        assertEquals("worker", value.workerId)
        assertEquals(SessionStatus("task", "host", 3, 0, 1, 0, 7), value.session)
        assertEquals(listOf("job"), value.helpers.active)
        assertEquals(mapOf("session-expiry" to "failed"), value.diagnostics.maintenance)
        value.toJson().getJSONObject("session").put("leaseId", 999)
        assertEquals(7L, value.session.leaseId)
        assertEquals(value, WorkerStatus.fromJson(worker()))
        source.getJSONObject("session").put("name", "replacement")
        source.getJSONObject("helpers").getJSONArray("active").put("new-job")
        source.getJSONObject("diagnostics").getJSONObject("maintenance").put("new-cleanup", "failed")
        assertJson(worker(), value.toJson())
        assertNotEquals(value, WorkerStatus.fromJson(source))
    }

    @Test fun idleAndHelperFailureRetainNullAndAbsentFields() {
        val source =
            worker().apply {
                getJSONObject("session").put("name", JSONObject.NULL).put("leaseId", JSONObject.NULL).remove("pairingName")
                getJSONObject("helpers").remove("pids")
                getJSONObject("helpers").put("error", JSONObject.NULL)
            }
        val result = WorkerStatus.fromJson(source).toJson()
        assertJson(source, result)
        assertTrue(result.getJSONObject("session").has("leaseId"))
        assertTrue(result.getJSONObject("session").isNull("leaseId"))
        assertFalse(result.getJSONObject("helpers").has("pids"))
        assertTrue(result.getJSONObject("helpers").has("error"))
        assertTrue(result.getJSONObject("helpers").isNull("error"))
        assertFalse(result.getJSONObject("session").has("pairingName"))
    }

    @Test fun managementDumpPreservesLifecycleAndNetworkShapes() {
        val stopped =
            JSONObject(
                """{"gateway":{"state":"stopped","error":null,"port":null,"connections":null,
            "clients":null,"activeCalls":null,"activeQueries":null,"queuedCalls":null,
            "queuedQueries":null,"tlsActive":null,"tlsQueued":null},
            "workerId":null,"executor":null,"error":null,"deviceId":null,"pairings":null,"pendingRevocations":[]}""",
            )
        assertJson(stopped, ManagementState().toJson(null))
        val starting = ManagementState(gateway = GatewayStatus(GatewayState.STARTING)).toJson(null)
        assertTrue(starting.getJSONObject("gateway").isNull("error"))
        assertTrue(starting.has("executor"))
        assertTrue(starting.isNull("executor"))
        assertEquals("starting", starting.getJSONObject("gateway").getString("state"))
        val stopping = GatewayStatus(GatewayState.STOPPING).toJson()
        assertEquals("stopping", stopping.getString("state"))
        assertTrue(stopping.has("error"))
        assertTrue(stopping.isNull("error"))
        val failed = stopped.getJSONObject("gateway").put("state", "failed").put("error", "listener failed")
        assertJson(failed, GatewayStatus(GatewayState.FAILED, LocalManagementFailure(details = "listener failed")).toJson())
        val network = GatewayStatus(GatewayState.LISTENING, traffic = GatewayTraffic(2, 2, 0, 1, 0, 0, 0, 0))
        val snapshot =
            ManagementState(
                network,
                AttachedWorker("worker", WorkerStatus.fromJson(worker())),
                deviceId = "device",
                pendingRevocations = listOf("old"),
            )
        val dump = snapshot.toJson(listOf(PairingSummary("pair", "host", 123)))
        assertEquals("listening", dump.getJSONObject("gateway").getString("state"))
        assertTrue(dump.getJSONObject("gateway").isNull("error"))
        assertEquals(Limits.PORT, dump.getJSONObject("gateway").getInt("port"))
        assertEquals(1, dump.getJSONObject("gateway").getInt("activeQueries"))
        assertEquals("pair", dump.getJSONArray("pairings").getJSONObject(0).getString("id"))
        assertEquals("old", dump.getJSONArray("pendingRevocations").getString(0))
        val stoppedNetwork = snapshot.copy(gateway = network.copy(state = GatewayState.STOPPED))
        val duringRenewal = stoppedNetwork.toJson(emptyList())
        assertEquals("stopped", duringRenewal.getJSONObject("gateway").getString("state"))
        assertJson(dump.getJSONObject("executor"), duringRenewal.getJSONObject("executor"))
        assertEquals("device", duringRenewal.getString("deviceId"))
        assertEquals(0, duringRenewal.getJSONArray("pairings").length())
    }

    @Test fun pendingManagementStateIncludesUnconfirmedAgentRemoval() {
        val source = worker()
        val agentTask =
            json(
                "taskId" to 41,
                "lastDisplayId" to 7,
                "userId" to 0,
                "package" to "org.androidctl.research.taskfixture.agent",
                "appName" to "Agent fixture",
                "destination" to "unknown",
                "returnConfirmed" to false,
                "handledAs" to "agent",
            )
        source.getJSONArray("workDisplays").put(
            json(
                "displayId" to 7,
                "authorizationEnded" to true,
                "state" to "partial",
                "initialAttemptCompleted" to true,
                "nextRetryAtElapsedMs" to 10000,
                "finalHandlingAtElapsedMs" to 300000,
                "taskResults" to JSONArray().put(agentTask),
                "taskInspectionError" to null,
            ),
        )
        val status = WorkerStatus.fromJson(source).taskReturns
        val pending = status.pending.single()
        assertEquals("Agent fixture", pending.tasks.single().appName)
        assertEquals(TaskOwner.AGENT, pending.tasks.single().handledAs)
        assertEquals(TaskDestination.UNKNOWN, pending.tasks.single().destination)
        assertEquals(10000L, pending.nextRetryAtElapsedMs)
        assertEquals(300000L, pending.finalHandlingAtElapsedMs)

        source.getJSONArray("workDisplays").getJSONObject(0).put("state", "returned")
        assertTrue(
            WorkerStatus
                .fromJson(source)
                .taskReturns.pending
                .isEmpty(),
        )
        assertEquals(1, status.pending.size)
    }

    @Test fun anUnknownPendingListRemainsDistinctFromAnEmptyReturnedLedger() {
        val source = worker()
        source.getJSONArray("workDisplays").put(
            json(
                "displayId" to 7,
                "authorizationEnded" to true,
                "state" to "partial",
                "initialAttemptCompleted" to true,
                "nextRetryAtElapsedMs" to null,
                "finalHandlingAtElapsedMs" to 300000,
                "taskResults" to JSONArray(),
                "taskInspectionError" to "Task enumeration unavailable",
            ),
        )
        val pending =
            WorkerStatus
                .fromJson(source)
                .taskReturns.pending
                .single()
        assertEquals("Task enumeration unavailable", pending.inspectionError)
        assertTrue(pending.tasks.isEmpty())
        assertEquals(null, pending.nextRetryAtElapsedMs)
    }

    @Test fun terminalVisibilityAndRecoveryObservationsRetainTheirOwnFacts() {
        val source = worker()
        val task =
            json(
                "taskId" to 42,
                "userId" to 0,
                "package" to "org.androidctl.research.taskfixture.borrowed",
                "appName" to "Borrowed fixture",
                "handledAs" to "user",
                "destination" to "mainStillHidden",
                "returnConfirmed" to false,
                "displayIdBeforeFinalHandling" to 0,
                "handledAsBeforeFinalHandling" to "user",
            )
        source.getJSONArray("finalHandlings").put(
            json(
                "id" to 3,
                "displayId" to 7,
                "acknowledgedAtElapsedMs" to 301000,
                "taskResults" to JSONArray().put(task),
            ),
        )
        val warningMessage = "AndroidCtl could not confirm that these apps from an earlier session are visible again: Borrowed fixture."
        source.put("taskVisibilityWarning", json("message" to warningMessage, "taskResults" to JSONArray().put(task)))
        val status = WorkerStatus.fromJson(source).taskReturns
        assertTrue(status.pending.isEmpty())
        assertEquals(301000L, status.terminals.single().acknowledgedAtElapsedMs)
        assertEquals(
            0,
            status.terminals
                .single()
                .tasks
                .single()
                .displayIdBeforeFinalHandling,
        )
        assertEquals(listOf(ManagedTaskReturn.fromJson(task)), status.visibilityWarning)
        task.put("returnConfirmed", true)
        assertFalse(
            status.terminals
                .single()
                .tasks
                .single()
                .result.confirmed,
        )
    }

    private fun assertJson(
        expected: JSONObject,
        actual: JSONObject,
    ) = assertEquals(structure(expected), structure(actual))

    private fun worker(): JSONObject =
        JSONObject(
            """
            {"version":"0.3.0","uid":2000,"workerId":"worker","worker":"ready",
             "sampledAtElapsedMs":0,"sampledAtEpochMs":0,"workDisplays":[],
             "mainProtection":{"returned":[]},"finalHandlings":[],"taskVisibilityWarning":null,
             "session":{"name":"task","pairingName":"host","idleSeconds":3,"ui":0,"shell":1,"file":0,"leaseId":7},
             "helpers":{"pids":[1234],"active":["job"]},
             "capabilities":{"androidApi":36,"coordinates":{"apiSupported":true,"image":"not checked"}},
             "diagnostics":{"uiCleanup":null,"maintenance":{"session-expiry":"failed"}}}
            """.trimIndent(),
        )
}
