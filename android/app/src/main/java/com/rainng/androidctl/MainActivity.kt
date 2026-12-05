package com.rainng.androidctl

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import rikka.shizuku.Shizuku
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

class MainActivity : ComponentActivity() {
    private val statusHandler = Handler(Looper.getMainLooper())
    private val existingWorkerOperations = NetworkGateway.pool("activity-worker", 1)
    private val taskReturnNotifications by lazy { TaskReturnNotifications(this) }
    private val workerManagement by lazy { WorkerManagement.get(this) }
    private var existingWorkerObservation: ExistingWorkerObservation? = null
    private var workerRecoveryError by mutableStateOf<LocalManagementFailure?>(null)
    private val observeExistingWorker = Runnable { existingWorkerObservation?.readStatus() }
    private var batteryExempt by mutableStateOf<Boolean?>(null)
    private var browserSupportEnabled by mutableStateOf<Result<Boolean>?>(null)
    private var shizukuState by mutableStateOf<Result<String>>(Result.success(""))
    private var pairingDisplay by mutableStateOf<PairingDisplay?>(null)
    private var localPairs: Result<List<PairingSummary>> by mutableStateOf(Result.success(emptyList()))
    private var candidateAddresses by mutableStateOf<List<String>>(emptyList())
    private val pollStatus =
        object : Runnable {
            override fun run() {
                refreshLocalManagementState()
                statusHandler.postDelayed(this, STATUS_REFRESH_MS)
            }
        }

    override fun onResume() {
        super.onResume()
        batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        statusHandler.post(pollStatus)
        observeOpenedManagement()
    }

    override fun onPause() {
        statusHandler.removeCallbacks(pollStatus)
        try {
            closeExistingWorkerObservation()
        } catch (failure: Exception) {
            workerRecoveryError = LocalManagementFailure(details = message(failure))
        }
        super.onPause()
    }

    override fun onDestroy() {
        existingWorkerOperations.queue.clear()
        existingWorkerOperations.shutdown()
        super.onDestroy()
    }

    private fun observeOpenedManagement(request: ExistingWorkerRequest = ExistingWorkerRequest.OBSERVE) {
        try {
            closeExistingWorkerObservation()
            workerRecoveryError = null
            val observation =
                ExistingWorkerObservation(
                    binding = ShizukuWorkerBinding(this),
                    operations = existingWorkerOperations,
                    received = { source, status ->
                        if (existingWorkerObservation !== source) {
                            emptyList()
                        } else {
                            workerRecoveryError = null
                            status?.let(taskReturnNotifications::publishTerminals).orEmpty()
                        }
                    },
                    failed = { source, failure ->
                        if (existingWorkerObservation === source) workerRecoveryError = failure
                    },
                    completed = { source ->
                        if (existingWorkerObservation === source && source.connected) {
                            statusHandler.postDelayed(observeExistingWorker, STATUS_REFRESH_MS)
                        }
                    },
                    workerManagement = workerManagement,
                )
            existingWorkerObservation = observation
            val gateway = GatewayService.current
            if (gateway == null) {
                observation.queryExistingWorker(request)
            } else {
                val observerReference = WeakReference(observation)
                gateway.recoverTaskVisibility(afterGatewayDetached = { observerReference.get()?.queryExistingWorker(request) })
            }
        } catch (failure: Exception) {
            workerRecoveryError = localManagementFailure(failure)
            try {
                closeExistingWorkerObservation()
            } catch (cleanup: Exception) {
                workerRecoveryError = localManagementFailure(failure, details = "${message(failure)}; ${message(cleanup)}")
            }
        }
    }

    private fun closeExistingWorkerObservation() {
        statusHandler.removeCallbacks(observeExistingWorker)
        val observation = existingWorkerObservation ?: return
        existingWorkerObservation = null
        try {
            observation.close()
        } catch (failure: Exception) {
            // Keep the inactive resource handle so a later explicit action can finish removing its binding.
            existingWorkerObservation = observation
            throw failure
        }
    }

    // Local management remains visible when the Gateway service is absent.
    internal fun refreshLocalManagementState() {
        browserSupportEnabled = runCatching { readBrowserSupportEnabled() }
        pairingDisplay = runCatching { Pairings.get(this).display() }.getOrNull()
        localPairs = runCatching { Pairings.get(this).list() }
        shizukuState =
            runCatching {
                requireShellShizuku()
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    throw Rejected("shizukuPermission", "Authorize AndroidCtl in Shizuku")
                }
                getString(R.string.shizuku_authorized)
            }
        candidateAddresses = readCandidateEndpoints()
    }

    private fun readCandidateEndpoints(): List<String> =
        candidateEndpoints(NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() })

    private fun readBrowserSupportEnabled(): Boolean {
        val component = ComponentName(this, BrowserAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        deleteLegacyDeviceConnectionChannel(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val bars = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        candidateAddresses = readCandidateEndpoints()
        setContent { Management() }
    }

    @Composable
    private fun Management() {
        val facts by GatewayService.status.collectAsState()
        val notification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        var material by rememberSaveable { mutableStateOf("") }
        var exportMessage by remember { mutableStateOf<Result<String>?>(null) }
        val save =
            rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-pem-file")) { uri ->
                try {
                    exportMessage = writeCertificate(uri, material)
                } finally {
                    material = ""
                }
            }
        ManagementScreen(
            facts = facts.withObservedWorker(workerManagement.attachedWorker),
            workerManagement = workerManagement,
            readings =
                LocalManagementReadings(
                    batteryExempt = batteryExempt,
                    browserSupportEnabled = browserSupportEnabled,
                    shizukuState = shizukuState,
                    pairingDisplay = pairingDisplay,
                    pairs = localPairs,
                    candidateAddresses = candidateAddresses,
                    workerRecoveryError =
                        workerRecoveryError.takeUnless { workerManagement.executorNotRunning },
                ),
            exportMessage = exportMessage,
            onGatewayEnabled = { enabled ->
                setGatewayEnabled(enabled) { notification.launch(Manifest.permission.POST_NOTIFICATIONS) }
            },
            onAuthorize = ::requestAuthorization,
            onRefresh = ::refreshManagement,
            onBatterySettings = ::openBatterySettings,
            onBrowserSettings = ::openBrowserSettings,
            onReleaseSession = ::releaseGatewaySession,
            onStopExecutor = { requestExecutorExit(it, ExecutorExitAction.STOP_IDLE) },
            onForceExecutor = { requestExecutorExit(it, ExecutorExitAction.FORCE) },
            onOpenPairingWindow = ::openPairingWindow,
            onClosePairingWindow = ::closePairingWindow,
            onRevokePairing = ::revokePairing,
            onExportCertificate = {
                requestCertificateExport { value ->
                    exportMessage = null
                    material = value
                    save.launch("androidctl-device.pem")
                }
            },
            onRenewCertificate = { GatewayService.current?.renewCertificate() },
        )
    }

    private fun setGatewayEnabled(
        enabled: Boolean,
        requestNotifications: () -> Unit,
    ) {
        if (enabled) {
            try {
                closeExistingWorkerObservation()
            } catch (failure: Exception) {
                workerRecoveryError = LocalManagementFailure(details = message(failure))
                return
            }
            requestNotifications()
            startForegroundService(Intent(this, GatewayService::class.java))
        } else {
            stopService(Intent(this, GatewayService::class.java))
        }
    }

    private fun requestAuthorization(): LocalManagementFailure? =
        try {
            requireShellShizuku()
            Shizuku.requestPermission(0)
            null
        } catch (error: Exception) {
            localManagementFailure(error)
        }

    private fun refreshManagement() {
        refreshLocalManagementState()
        val gateway = GatewayService.current
        if (gateway == null) observeOpenedManagement(ExistingWorkerRequest.START_IF_MISSING) else gateway.refreshAndRecover()
    }

    private fun openBatterySettings(): String? =
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            null
        } catch (_: ActivityNotFoundException) {
            getString(R.string.battery_settings_unavailable)
        }

    private fun openBrowserSettings(): String? =
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            null
        } catch (error: Exception) {
            message(error)
        }

    private fun requestExecutorExit(
        workerId: String,
        action: ExecutorExitAction,
    ) {
        try {
            workerManagement.requestExit(workerId, action)
        } catch (failure: Exception) {
            workerRecoveryError = executorExitRequestFailure(failure)
        }
    }

    private fun releaseGatewaySession(
        workerId: String,
        leaseId: Long,
    ) {
        val gateway = GatewayService.current
        if (gateway == null) {
            workerRecoveryError = LocalManagementFailure(messageResource = R.string.session_release_gateway_unavailable)
            return
        }
        try {
            gateway.releaseSession(workerId, leaseId)
        } catch (failure: Exception) {
            workerRecoveryError = LocalManagementFailure(details = message(failure))
        }
    }

    private fun openPairingWindow() {
        GatewayService.current?.openPairingWindow { runOnUiThread(::refreshLocalManagementState) }
    }

    // A failed local credential write must not claim revocation.
    private fun revokePairing(id: String): Result<Unit> =
        runCatching {
            val service = GatewayService.current
            if (service != null) {
                service.revoke(id)
            } else {
                Pairings.get(this).revoke(id)
            }
            refreshLocalManagementState()
        }

    private fun closePairingWindow() {
        Pairings.get(this).closeWindow()
        refreshLocalManagementState()
    }

    private fun requestCertificateExport(ready: (String) -> Unit) {
        GatewayService.current?.requestCertificate { value ->
            runOnUiThread { ready(value) }
        }
    }

    // Document providers report I/O and access failures through the export result.
    private fun writeCertificate(
        uri: Uri?,
        material: String,
    ): Result<String> =
        runCatching {
            if (uri == null) {
                getString(R.string.certificate_export_cancelled)
            } else {
                contentResolver.openOutputStream(uri)?.use { it.write(material.toByteArray()) }
                    ?: throw IOException(getString(R.string.certificate_export_unavailable))
                getString(R.string.certificate_export_saved)
            }
        }

    private companion object {
        const val STATUS_REFRESH_MS = 2000L
    }
}

internal data class LocalManagementReadings(
    val batteryExempt: Boolean?,
    val browserSupportEnabled: Result<Boolean>?,
    val shizukuState: Result<String>,
    val pairingDisplay: PairingDisplay?,
    val pairs: Result<List<PairingSummary>>,
    val candidateAddresses: List<String>,
    val workerRecoveryError: LocalManagementFailure? = null,
)

internal fun candidateEndpoints(addresses: List<InetAddress>): List<String> =
    addresses
        .filter { !it.isLoopbackAddress }
        .map { if (it is Inet6Address) "[${it.hostAddress}]:${Limits.PORT}" else "${it.hostAddress}:${Limits.PORT}" }
        .distinct()
