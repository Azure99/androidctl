package com.rainng.androidctl

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// The App binds a Shizuku UserService that executes device operations as shell UID.
internal class WorkerConnection(
    private val binding: WorkerBinding,
    private val allowedPairings: () -> List<String>,
    private val attached: () -> Unit,
    private val changed: () -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val scheduleBindingRetry: (Long, () -> Unit) -> Unit = { delayMs, action ->
        Handler(Looper.getMainLooper()).postDelayed({ action() }, delayMs)
    },
) {
    @Volatile private var connection: Attached? = null

    @Volatile private var detached = false

    @Volatile private var attempt: Attempt? = null

    @Volatile private var lastFailure: String? = null

    private var recoveryNoticePending = false

    fun isAttachedWorkerAlive(): Boolean = connection?.target?.asBinder()?.pingBinder() == true

    fun readAttachedWorker(): AttachedWorker? {
        val current = connection
        return current?.let { AttachedWorker(it.workerId, if (it.target.asBinder().pingBinder()) it.status else null) }
    }

    fun readFailure(): String? {
        val pending = attempt
        return if (connection == null && pending?.attaching == true) {
            if (now() - pending.started > BIND_TIMEOUT_MS) {
                if (pending.timeoutRetry) {
                    "Worker binding timed out after one automatic retry; ask the user to use Refresh status on the device"
                } else {
                    "Worker binding timed out; one automatic retry is scheduled 35 seconds after the binding request"
                }
            } else {
                CONNECTING_NOTICE
            }
        } else {
            lastFailure
        }
    }

    private inner class Attempt(
        val started: Long,
        var automatic: Boolean,
        val timeoutRetry: Boolean,
    ) : ServiceConnection {
        @Volatile var attaching = true

        fun scheduleTimeoutRetry(enqueueRebinding: (Attempt) -> Unit) {
            if (timeoutRetry) return
            val remaining = (started + BIND_RETRY_MS - now()).coerceAtLeast(0L)
            scheduleBindingRetry(remaining) {
                enqueueRebinding(this)
            }
        }

        // Platform/Binder attachment failures are reported without replacing a newer attempt.
        override fun onServiceConnected(
            name: ComponentName,
            binder: IBinder,
        ) {
            if (!current()) return
            var accepted = false
            try {
                val candidate = IExecutor.Stub.asInterface(binder)
                val identity = WorkerStatus.fromJson(decodeWorkerReply(candidate.status()))
                if (identity.version != BuildConfig.VERSION_NAME || identity.uid != android.os.Process.SHELL_UID) {
                    throw Rejected("protocolMismatch", "Worker release or identity differs; stop the old worker first")
                }
                val reconciled =
                    WorkerStatus.fromJson(
                        decodeWorkerReply(candidate.reconcile(JSONArray(allowedPairings()).toString())),
                    )
                synchronized(this@WorkerConnection) {
                    if (!current()) return
                    if (!binder.isBinderAlive) throw Rejected("workerUnavailable", "Worker died during attachment")
                    connection = Attached(candidate, reconciled, now(), automatic)
                    lastFailure = null
                    attaching = false
                    accepted = true
                }
            } catch (error: Exception) {
                synchronized(this@WorkerConnection) {
                    if (attempt === this) {
                        connection = null
                        attaching = false
                        lastFailure = "Worker attachment rejected: ${message(error)}; ask the user to use Refresh status on the device"
                    }
                }
            }
            if (accepted) attached()
            changed()
        }

        private fun current(): Boolean = !detached && attempt === this

        override fun onServiceDisconnected(name: ComponentName) {
            val recover =
                synchronized(this@WorkerConnection) {
                    if (!current()) return
                    if (!attaching && connection == null) return
                    val previous = connection
                    connection = null
                    attaching = false
                    if (previous == null) {
                        lastFailure = DISCONNECTED_NOTICE
                        return@synchronized false
                    }
                    if (previous.expectedStop) {
                        lastFailure = STOPPED_NOTICE
                        return@synchronized false
                    }
                    recoveryNoticePending = true
                    val minimum = if (previous.automatic) MIN_AUTOMATIC_CONNECTED_MS else MIN_CONNECTED_MS
                    val recover = now() - previous.connectedAt > minimum
                    lastFailure =
                        when {
                            recover -> CONNECTING_NOTICE
                            previous.automatic ->
                                "Worker exited again within 60 seconds of an automatic reconnection; " +
                                    "it will not reconnect automatically; ask the user to use Refresh status on the device"
                            else -> DISCONNECTED_NOTICE
                        }
                    recover
                }
            changed()
            // Shizuku clears its callback/cache after this callback; bind must stay queued.
            if (recover) bind(automatic = true)
        }
    }

    fun start() {
        binding.start { bind() }
    }

    fun bind(automatic: Boolean = false) = binding.mainExecutor.execute { bindOnMain(automatic) }

    private fun bindOnMain(
        automatic: Boolean,
        timedOutAttempt: Attempt? = null,
    ) {
        var reusedAttempt = false
        val previous =
            synchronized(this) {
                if (detached || isAttachedWorkerAlive()) return
                val previous = attempt
                if (timedOutAttempt != null) {
                    if (previous !== timedOutAttempt) return
                    if (!timedOutAttempt.attaching) return
                }
                if (previous?.attaching == true && now() - previous.started < BIND_TIMEOUT_MS) {
                    if (!automatic) previous.automatic = false
                    reusedAttempt = true
                } else {
                    if (connection?.expectedStop == false) recoveryNoticePending = true
                    attempt = null
                    connection = null
                }
                previous
            }
        if (reusedAttempt) {
            changed()
            return
        }
        try {
            binding.requireAvailable(forBinding = true)
            if (previous != null) binding.unbind(previous)
            val next = Attempt(now(), automatic, timeoutRetry = timedOutAttempt != null)
            synchronized(this) {
                if (detached) return
                attempt = next
                lastFailure = null
            }
            binding.bind(next)
            next.scheduleTimeoutRetry { timedOutBinding ->
                binding.mainExecutor.execute { bindOnMain(automatic = true, timedOutAttempt = timedOutBinding) }
            }
        } catch (error: Exception) {
            synchronized(this) {
                attempt?.attaching = false
                lastFailure = message(error)
            }
        }
        changed()
    }

    fun call(request: JSONObject): JSONObject {
        val encoded = request.toString()
        if (encoded.toByteArray().size > Limits.REQUEST_JSON_BYTES) throw Rejected("jsonLimit", "Request exceeds the JSON budget")
        val observed = connection
        val target = requireTarget(observed)
        try {
            return decodeWorkerReply(target.call(encoded)).also { value ->
                if (value.optJSONObject("error")?.optString("code") == "sessionRequired") {
                    recoveryNotice(observed)?.let { notice ->
                        val error = value.getJSONObject("error")
                        error.put("message", error.getString("message") + "; " + notice)
                        val reason = value.text("reason")
                        value.put("reason", if (reason.isEmpty()) notice else "$reason; $notice")
                    }
                } else if (request.optString("method") in setOf("session.open", "session.takeover") &&
                    value.optString("result") == Outcome.DONE
                ) {
                    synchronized(this) { if (connection === observed) recoveryNoticePending = false }
                }
            }
        } catch (error: Rejected) {
            if (error.code != "sessionRequired") throw error
            val notice = recoveryNotice(observed) ?: throw error
            throw Rejected(
                error.code,
                error.message + "; " + notice,
                error.uncertain,
                error.argument,
                error.subject,
            ).apply { initCause(error) }
        }
    }

    @Synchronized private fun recoveryNotice(observed: Attached?): String? {
        if (observed == null || connection !== observed || !recoveryNoticePending) return null
        recoveryNoticePending = false
        return "Worker exited unexpectedly; old sessions, work displays and their tasks are invalidated"
    }

    fun manage(action: (IExecutor) -> String) {
        val current = requireTarget()
        val value = WorkerStatus.fromJson(decodeWorkerReply(action(current)))
        synchronized(this) { if (connection?.target === current) connection?.status = value }
    }

    fun refreshStatus() {
        val observed = connection
        try {
            val target = requireTarget(observed)
            val value = WorkerStatus.fromJson(decodeWorkerReply(target.status()))
            synchronized(this) { if (connection === observed) observed?.status = value }
        } catch (error: Exception) {
            synchronized(this) { if (connection === observed) observed?.status = null }
            throw error
        }
    }

    fun stopExecutor() {
        val (current, previous) = synchronized(this) { requireTarget() to attempt }
        decodeWorkerReply(current.prepareStop())
        destroyAndConfirm(current, previous)
        synchronized(this) {
            if (attempt === previous && (connection == null || connection?.target === current)) {
                connection = null
                previous?.attaching = false
            }
        }
    }

    fun forceExecutor(workerId: String) {
        val (current, previous) =
            synchronized(this) {
                if (connection?.workerId != workerId) {
                    throw Rejected("staleWorker", "Worker changed; review the current worker before forcing it to exit")
                }
                val target = connection?.target ?: throw Rejected("workerUnavailable", "Worker is no longer attached")
                target to attempt
            }
        destroyAndConfirm(current, previous)
    }

    private fun destroyAndConfirm(
        current: IExecutor,
        stoppingAttempt: Attempt?,
    ) {
        synchronized(this) { connection?.takeIf { it.target === current }?.expectedStop = true }
        val binder = current.asBinder()
        val died = CountDownLatch(1)
        val observer = IBinder.DeathRecipient { died.countDown() }
        val deadline = SystemClock.elapsedRealtime() + FORCE_MS
        var linked = false
        var dispatchFailure: RemoteException? = null
        try {
            try {
                binder.linkToDeath(observer, 0)
                linked = true
                current.destroy()
            } catch (error: RemoteException) {
                // destroy exits the process before its synchronous reply can arrive.
                dispatchFailure = error
            }
            val confirmed =
                !binder.isBinderAlive ||
                    linked &&
                    died.await((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            if (!confirmed) {
                val detail = dispatchFailure?.let { "; ${message(it)}" }.orEmpty()
                throw Rejected(
                    "workerExitUnconfirmed",
                    "Worker exit is not confirmed; inspect status before another explicit action$detail",
                )
            }
            synchronized(this) {
                if (attempt === stoppingAttempt && (connection == null || connection?.target === current)) {
                    lastFailure = STOPPED_NOTICE
                    recoveryNoticePending = false
                }
            }
        } finally {
            if (linked) binder.unlinkToDeath(observer, 0)
        }
    }

    fun detach() {
        val previous =
            synchronized(this) {
                detached = true
                connection = null
                recoveryNoticePending = false
                val previous = attempt
                attempt = null
                previous
            }
        binding.stop(previous)
    }

    private fun requireTarget(observed: Attached? = connection): IExecutor {
        binding.requireAvailable()
        val current = observed?.target
        if (current?.asBinder()?.pingBinder() != true) {
            throw Rejected("workerUnavailable", readFailure() ?: "Worker is unavailable; check the device App")
        }
        return current
    }

    private class Attached(
        val target: IExecutor,
        initialStatus: WorkerStatus,
        val connectedAt: Long,
        val automatic: Boolean,
    ) {
        val workerId = initialStatus.workerId

        @Volatile var status: WorkerStatus? = initialStatus
        var expectedStop = false
    }

    private companion object {
        const val FORCE_MS = 5000L
        const val BIND_RETRY_MS = 35000L
        const val MIN_CONNECTED_MS = 5000L
        const val MIN_AUTOMATIC_CONNECTED_MS = 60000L
        const val CONNECTING_NOTICE = "Worker is connecting; retry in a few seconds"
        const val DISCONNECTED_NOTICE = "Worker disconnected; ask the user to use Refresh status on the device"
        const val STOPPED_NOTICE = "Worker stopped on the device; ask the user to use Refresh status on the device"
    }
}

internal fun requireShellShizuku() {
    if (!Shizuku.pingBinder()) throw Rejected("shizukuUnavailable", "Start Shizuku using ADB or wireless debugging on the device")
    val uid = Shizuku.getUid()
    if (uid != android.os.Process.SHELL_UID) {
        val reason =
            if (uid == 0) {
                "Stop root mode and start Shizuku using ADB or wireless debugging"
            } else {
                "Cannot confirm shell identity (Shizuku UID $uid); ask the user to check Shizuku and use Refresh status on the device"
            }
        throw Rejected("shizukuMode", reason)
    }
}

internal fun decodeWorkerReply(body: String): JSONObject {
    val response = JSONObject(body)
    val error = response.optJSONObject("error")
    if (error != null) {
        throw Rejected(
            error.getString("code"),
            error.getString("message"),
            response.optBoolean("uncertain"),
            argument = error.opt("argument") as? String,
            subject = error.opt("subject") as? String,
        )
    }
    return response.getJSONObject("result")
}

private const val BIND_TIMEOUT_MS = 5000L
