package com.rainng.androidctl

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.util.concurrent.TimeUnit

@Composable
@Suppress("LongParameterList", "MagicNumber") // The screen names each operation and preserves the existing palette.
internal fun ManagementScreen(
    facts: ManagementState,
    workerManagement: WorkerManagement,
    readings: LocalManagementReadings,
    exportMessage: Result<String>?,
    onGatewayEnabled: (Boolean) -> Unit,
    onAuthorize: () -> LocalManagementFailure?,
    onRefresh: () -> Unit,
    onBatterySettings: () -> String?,
    onBrowserSettings: () -> String?,
    onReleaseSession: (String, Long) -> Unit,
    onStopExecutor: (String) -> Unit,
    onForceExecutor: (String) -> Unit,
    onOpenPairingWindow: () -> Unit,
    onClosePairingWindow: () -> Unit,
    onRevokePairing: (String) -> Result<Unit>,
    onExportCertificate: () -> Unit,
    onRenewCertificate: () -> Unit,
) {
    var authorizationFailure by remember { mutableStateOf<LocalManagementFailure?>(null) }
    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF256C54), secondary = Color(0xFF526466))) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, Modifier.size(40.dp))
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(BuildConfig.VERSION_NAME, style = MaterialTheme.typography.labelMedium)
                }
                Text(stringResource(R.string.app_build, BuildConfig.BUILD_IDENTITY), style = MaterialTheme.typography.bodySmall)
                facts.executor?.let { worker ->
                    val identity = worker.buildIdentity ?: stringResource(R.string.build_identity_unavailable)
                    Text(stringResource(R.string.executor_build, identity), style = MaterialTheme.typography.bodySmall)
                }
                GatewayControls(
                    facts = facts,
                    workerManagement = workerManagement,
                    shizukuState = readings.shizukuState,
                    onGatewayEnabled = onGatewayEnabled,
                    onAuthorize = { authorizationFailure = onAuthorize() },
                    onRefresh = onRefresh,
                )
                val failures =
                    managementPageFailures(
                        facts = facts,
                        shizukuState = readings.shizukuState,
                        authorizationFailure = authorizationFailure,
                        workerRecoveryFailure = readings.workerRecoveryError,
                        executorExit = workerManagement.operation,
                        pairingReadFailure = readings.pairs.exceptionOrNull(),
                    )
                for (failure in failures.status) {
                    ManagementFailure(failure)
                }
                BatteryControls(facts, readings.batteryExempt, onBatterySettings)
                BrowserSupportControls(readings, onBrowserSettings)
                HorizontalDivider()
                SessionControls(facts, workerManagement, onReleaseSession, onStopExecutor, onForceExecutor)
                ExecutorExitResult(workerManagement.operation, failures.executorExit)
                TaskReturnStatus(facts.executor?.status?.taskReturns)
                workerManagement.notificationFailure?.let {
                    ManagementFailure(ManagementFailureText(messageResource = R.string.executor_notification_failed, details = it))
                }
                HorizontalDivider()
                PairingControls(facts, readings, failures.pairingRead, onOpenPairingWindow, onClosePairingWindow, onRevokePairing)
                HorizontalDivider()
                CertificateControls(facts, exportMessage, onExportCertificate, onRenewCertificate)
            }
        }
    }
}

@Composable
private fun TaskReturnStatus(status: TaskReturnManagementStatus?) {
    if (status == null) return
    val context = LocalContext.current
    val notifications = remember(context) { TaskReturnNotifications(context) }
    val activeMessages = notifications.managementMessages(status.copy(visibilityWarning = null))
    if (activeMessages.isNotEmpty()) Text(stringResource(R.string.returning_apps), style = MaterialTheme.typography.titleMedium)
    for (message in activeMessages) {
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
    status.visibilityWarning?.let { tasks ->
        Text(stringResource(R.string.earlier_session_apps), style = MaterialTheme.typography.titleMedium)
        Text(taskVisibilityWarningMessage(tasks, context::getString), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ExecutorExitResult(
    operation: ExecutorExitOperation?,
    failure: ManagementFailureText?,
) {
    val messageResource =
        when (operation?.state) {
            ExecutorExitState.REQUESTED -> R.string.executor_stopping
            ExecutorExitState.UNCONFIRMED -> R.string.executor_exit_unconfirmed
            ExecutorExitState.STOPPED -> R.string.executor_stopped
            ExecutorExitState.BUSY -> R.string.executor_running_command
            ExecutorExitState.FAILED -> failure?.messageResource
            null -> null
        }
    if (messageResource != null) Text(stringResource(messageResource), style = MaterialTheme.typography.bodySmall)
    failure?.details?.let { DiagnosticDetails(it) }
}

@Composable
private fun ManagementFailure(failure: ManagementFailureText) {
    failure.messageResource?.let {
        Text(stringResource(it), color = MaterialTheme.colorScheme.error)
    }
    failure.details?.let { DiagnosticDetails(it) }
}

@Composable
private fun DiagnosticDetails(details: String) {
    Text(stringResource(R.string.management_diagnostics), style = MaterialTheme.typography.labelMedium)
    SelectionContainer { Text(details, style = MaterialTheme.typography.bodySmall) }
}

@Composable
// Shizuku/Binder failures must be visible in the permission UI.
private fun GatewayControls(
    facts: ManagementState,
    workerManagement: WorkerManagement,
    shizukuState: Result<String>,
    onGatewayEnabled: (Boolean) -> Unit,
    onAuthorize: () -> Unit,
    onRefresh: () -> Unit,
) {
    val gateway = facts.gateway.state
    val gatewayName = stringResource(R.string.gateway)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Column {
            Text(stringResource(R.string.gateway))
            Text(
                when (gateway) {
                    GatewayState.STARTING -> stringResource(R.string.gateway_starting)
                    GatewayState.LISTENING -> stringResource(R.string.gateway_listening)
                    GatewayState.STOPPING -> stringResource(R.string.gateway_stopping)
                    GatewayState.STOPPED -> stringResource(R.string.gateway_stopped)
                    GatewayState.FAILED -> stringResource(R.string.gateway_failed)
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = gateway in listOf(GatewayState.STARTING, GatewayState.LISTENING, GatewayState.FAILED),
            onCheckedChange = onGatewayEnabled,
            modifier = Modifier.semantics { contentDescription = gatewayName },
            enabled = facts.controlsEnabled,
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onAuthorize, enabled = facts.controlsEnabled) { Text(stringResource(R.string.authorize_shizuku)) }
        TextButton(onClick = onRefresh, enabled = facts.controlsEnabled) { Text(stringResource(R.string.refresh_status)) }
    }
    shizukuState.getOrNull()?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    val workerState =
        when {
            workerManagement.executorNotRunning -> R.string.executor_not_running
            facts.executor?.status != null -> R.string.executor_attached
            else -> R.string.worker_status_unavailable
        }
    Text(stringResource(workerState))
    facts.executor?.workerId?.let {
        Text(stringResource(R.string.worker_identity, it.take(SHORT_ID_LENGTH)), style = MaterialTheme.typography.bodySmall)
    }
    ExecutorDiagnostics(facts)
}

@Composable
private fun ExecutorDiagnostics(facts: ManagementState) {
    facts.executor?.status?.diagnostics?.let { diagnostics ->
        if (diagnostics.uiCleanup == null && diagnostics.notificationCleanup == null && diagnostics.maintenance.isEmpty()) return
        Text(stringResource(R.string.executor_cleanup_failed), color = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.management_diagnostics), style = MaterialTheme.typography.labelMedium)
        diagnostics.uiCleanup?.let { Text(stringResource(R.string.ui_cleanup, it), color = MaterialTheme.colorScheme.error) }
        diagnostics.notificationCleanup?.let {
            Text(stringResource(R.string.notification_cleanup, it), color = MaterialTheme.colorScheme.error)
        }
        diagnostics.maintenance.forEach { (key, value) -> Text("$key: $value", color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun BatteryControls(
    facts: ManagementState,
    batteryExempt: Boolean?,
    onBatterySettings: () -> String?,
) {
    var error by remember { mutableStateOf<String?>(null) }
    Text(
        stringResource(
            when (batteryExempt) {
                true -> R.string.battery_unrestricted
                false -> R.string.battery_optimized
                null -> R.string.battery_unchecked
            },
        ),
        style = MaterialTheme.typography.bodySmall,
    )
    TextButton(onClick = {
        error = onBatterySettings()
    }, enabled = facts.controlsEnabled) { Text(stringResource(R.string.battery_settings)) }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun BrowserSupportControls(
    readings: LocalManagementReadings,
    onBrowserSettings: () -> String?,
) {
    var error by remember { mutableStateOf<String?>(null) }
    Text(stringResource(R.string.browser_support), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.browser_support_description), style = MaterialTheme.typography.bodySmall)
    Text(
        stringResource(
            when (readings.browserSupportEnabled?.getOrNull()) {
                true -> R.string.browser_support_enabled
                false -> R.string.browser_support_disabled
                null -> R.string.browser_support_unchecked
            },
        ),
        style = MaterialTheme.typography.bodySmall,
    )
    readings.browserSupportEnabled?.exceptionOrNull()?.let {
        ManagementFailure(ManagementFailureText(messageResource = R.string.browser_status_failed, details = message(it)))
    }
    Text(stringResource(R.string.browser_settings_instruction), style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { error = onBrowserSettings() }) { Text(stringResource(R.string.browser_settings)) }
    error?.let { ManagementFailure(ManagementFailureText(messageResource = R.string.browser_settings_failed, details = it)) }
}

@Composable
private fun SessionControls(
    facts: ManagementState,
    workerManagement: WorkerManagement,
    onReleaseSession: (String, Long) -> Unit,
    onStopExecutor: (String) -> Unit,
    onForceExecutor: (String) -> Unit,
) {
    val session = facts.executor?.status?.session
    val leaseId = session?.leaseId
    var stopping by remember { mutableStateOf<AttachedWorker?>(null) }
    val exitEnabled = facts.executorControlsEnabled && workerManagement.operation?.state != ExecutorExitState.REQUESTED
    Text(stringResource(R.string.current_session), style = MaterialTheme.typography.titleMedium)
    if (leaseId == null) {
        val sessionState =
            when {
                workerManagement.executorNotRunning -> R.string.executor_not_running
                session == null -> R.string.session_unavailable
                else -> R.string.no_session
            }
        Text(stringResource(sessionState))
    }
    if (session != null) SessionSummary(session)
    SessionReleaseControls(facts, onReleaseSession)
    TextButton(
        onClick = {
            val worker = facts.executor ?: return@TextButton
            if (requiresExecutorStopConfirmation(worker.status)) stopping = worker else onStopExecutor(worker.workerId)
        },
        enabled = exitEnabled,
    ) { Text(stringResource(R.string.stop_executor)) }
    ForceExecutorControls(facts, exitEnabled, onForceExecutor)
    stopping?.let { worker ->
        AlertDialog(
            onDismissRequest = { stopping = null },
            title = { Text(stringResource(R.string.stop_executor_title)) },
            text = { Text(stringResource(R.string.executor_exit_return_body)) },
            confirmButton = {
                TextButton(onClick = {
                    stopping = null
                    onStopExecutor(worker.workerId)
                }, enabled = exitEnabled && facts.executor?.workerId == worker.workerId) { Text(stringResource(R.string.controller_stop)) }
            },
            dismissButton = { TextButton(onClick = { stopping = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SessionReleaseControls(
    facts: ManagementState,
    onReleaseSession: (String, Long) -> Unit,
) {
    var releasing by remember { mutableStateOf<SessionReleaseConfirmation?>(null) }
    val worker = facts.executor
    val leaseId = worker?.status?.session?.leaseId
    if (worker != null && leaseId != null) {
        Button(
            onClick = { releasing = SessionReleaseConfirmation(worker.workerId, leaseId) },
            enabled = facts.canReleaseSession(worker.workerId),
        ) { Text(stringResource(R.string.release_session)) }
    }
    val expected = releasing
    if (expected != null) {
        AlertDialog(
            onDismissRequest = { releasing = null },
            title = { Text(stringResource(R.string.release_session_title)) },
            text = {
                Text(stringResource(R.string.release_session_body, TimeUnit.MILLISECONDS.toMinutes(FileJob.TRANSFER_IDLE_MS)))
            },
            confirmButton = {
                TextButton(onClick = {
                    releasing = null
                    onReleaseSession(expected.workerId, expected.leaseId)
                }, enabled = facts.canReleaseSession(expected.workerId)) { Text(stringResource(R.string.release)) }
            },
            dismissButton = { TextButton(onClick = { releasing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SessionSummary(session: SessionStatus) {
    if (session.leaseId != null) {
        Text("${displayName(session.pairingName.orEmpty())} / ${displayName(session.name.orEmpty())}")
        Text(stringResource(R.string.session_idle, session.idleSeconds))
        if (session.targetKind != null && session.targetDisplayId != null) {
            Text(stringResource(R.string.session_target, session.targetKind, session.targetDisplayId))
        }
    }
    Text(stringResource(R.string.session_resources, session.ui, session.shell, session.file))
}

@Composable
private fun ForceExecutorControls(
    facts: ManagementState,
    exitEnabled: Boolean,
    onForceExecutor: (String) -> Unit,
) {
    val current = facts.executor
    var expected by remember { mutableStateOf<AttachedWorker?>(null) }
    TextButton(onClick = {
        expected = current
    }, enabled = exitEnabled) { Text(stringResource(R.string.force_executor)) }
    expected?.let { worker ->
        AlertDialog(
            onDismissRequest = { expected = null },
            title = { Text(stringResource(R.string.force_executor_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.executor_exit_return_body))
                    Text(stringResource(R.string.worker_identity, worker.workerId))
                    val observation = worker.status
                    if (observation == null) {
                        Text(stringResource(R.string.worker_status_unavailable))
                    } else {
                        Text(stringResource(R.string.worker_snapshot))
                        if (observation.session.leaseId == null) Text(stringResource(R.string.no_session))
                        SessionSummary(observation.session)
                        Text(stringResource(R.string.helper_jobs, observation.helpers.active.joinToString(prefix = "[", postfix = "]")))
                    }
                    Text(stringResource(R.string.force_executor_body))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    expected = null
                    onForceExecutor(worker.workerId)
                }, enabled = exitEnabled && facts.executor?.workerId == worker.workerId) { Text(stringResource(R.string.force_executor)) }
            },
            dismissButton = { TextButton(onClick = { expected = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PairingControls(
    facts: ManagementState,
    readings: LocalManagementReadings,
    pairingReadFailure: ManagementFailureText?,
    onOpenPairingWindow: () -> Unit,
    onClosePairingWindow: () -> Unit,
    onRevokePairing: (String) -> Result<Unit>,
) {
    Text(stringResource(R.string.pair_host), style = MaterialTheme.typography.titleMedium)
    Text(
        stringResource(R.string.pairing_expiry, TimeUnit.MILLISECONDS.toSeconds(Pairings.WINDOW_MS), Pairings.MAX_FAILURES),
        style = MaterialTheme.typography.bodySmall,
    )
    SelectionContainer {
        Text(
            stringResource(R.string.candidate_addresses, readings.candidateAddresses.joinToString()),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    readings.pairingDisplay?.let { window ->
        AlertDialog(
            onDismissRequest = onClosePairingWindow,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.pair_host)) },
            text = {
                Column {
                    Text(window.code, style = MaterialTheme.typography.headlineMedium)
                    Text(stringResource(R.string.pairing_remaining, window.remainingSeconds))
                }
            },
            confirmButton = { TextButton(onClick = onClosePairingWindow) { Text(stringResource(R.string.close_pairing)) } },
        )
    }
    Button(
        onClick = onOpenPairingWindow,
        enabled = facts.gateway.state == GatewayState.LISTENING,
    ) { Text(stringResource(R.string.show_pairing)) }
    pairingReadFailure?.let { ManagementFailure(it) }
    PairingRevocationControls(facts, readings.pairs.getOrNull().orEmpty(), onRevokePairing)
}

@Composable
private fun PairingRevocationControls(
    facts: ManagementState,
    pairings: List<PairingSummary>,
    onRevokePairing: (String) -> Result<Unit>,
) {
    var revoking by remember { mutableStateOf<PairingSummary?>(null) }
    var revokeResult by remember { mutableStateOf<Result<Unit>?>(null) }
    revokeResult?.let { result ->
        val failure = result.exceptionOrNull()
        if (failure == null && facts.pendingRevocations.isEmpty()) {
            Text(stringResource(R.string.pairing_revoked))
        } else if (failure != null) {
            val local = localManagementFailure(failure)
            ManagementFailure(ManagementFailureText(messageResource = local.messageResource, details = local.details))
        }
    }
    facts.pendingRevocations.takeIf { it.isNotEmpty() }?.let {
        Text(stringResource(R.string.pairing_revocations_pending, it.size))
    }
    for (pair in pairings) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${displayName(pair.name)} [${pair.id.take(SHORT_ID_LENGTH)}]",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                revoking = pair
            }, enabled = facts.controlsEnabled) { Text(stringResource(R.string.revoke)) }
        }
    }
    revoking?.let { pair ->
        AlertDialog(
            onDismissRequest = { revoking = null },
            title = { Text(stringResource(R.string.revoke_pairing_title, displayName(pair.name), pair.id.take(SHORT_ID_LENGTH))) },
            text = { Text(stringResource(R.string.revoke_pairing_body)) },
            confirmButton = {
                TextButton(onClick = {
                    revoking = null
                    revokeResult = onRevokePairing(pair.id)
                }, enabled = facts.controlsEnabled) { Text(stringResource(R.string.revoke)) }
            },
            dismissButton = { TextButton(onClick = { revoking = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun CertificateControls(
    facts: ManagementState,
    exportMessage: Result<String>?,
    onExportCertificate: () -> Unit,
    onRenewCertificate: () -> Unit,
) {
    var renewing by remember { mutableStateOf(false) }
    val available = facts.deviceId != null && facts.controlsEnabled
    Text(stringResource(R.string.device_certificate), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onExportCertificate, enabled = available) { Text(stringResource(R.string.export_certificate)) }
        TextButton(onClick = { renewing = true }, enabled = available) { Text(stringResource(R.string.renew_certificate)) }
    }
    exportMessage?.getOrNull()?.let { Text(it) }
    exportMessage?.exceptionOrNull()?.let {
        ManagementFailure(ManagementFailureText(messageResource = R.string.certificate_export_failed, details = message(it)))
    }
    if (renewing) {
        AlertDialog(
            onDismissRequest = { renewing = false },
            title = { Text(stringResource(R.string.renew_certificate_title)) },
            text = {
                Text(
                    stringResource(R.string.renew_certificate_body),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    renewing = false
                    onRenewCertificate()
                }, enabled = facts.controlsEnabled) { Text(stringResource(R.string.renew)) }
            },
            dismissButton = { TextButton(onClick = { renewing = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private data class SessionReleaseConfirmation(
    val workerId: String,
    val leaseId: Long,
)

private const val SHORT_ID_LENGTH = 8
