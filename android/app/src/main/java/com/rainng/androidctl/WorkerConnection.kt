package com.rainng.androidctl

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku

// Only App-authored connection messages have two wordings. Both recipients
// keep the original text from the platform and from Binder replies.
internal class ConnectionMessages(
    val agent: String,
    val management: String,
) {
    companion object {
        val UNAVAILABLE =
            ConnectionMessages(
                agent = "Worker is unavailable; check the device App",
                management = "Executor is unavailable; check the device App",
            )
        val CONNECTING =
            ConnectionMessages(
                agent = "Worker is connecting; retry in a few seconds",
                management = "Executor is connecting; retry in a few seconds",
            )
        val BIND_TIMEOUT =
            ConnectionMessages(
                agent = "Worker binding timed out; one automatic retry is scheduled 35 seconds after the binding request",
                management = "Executor binding timed out; one automatic retry is scheduled 35 seconds after the binding request",
            )
        val RETRY_TIMEOUT =
            ConnectionMessages(
                agent = "Worker binding timed out after one automatic retry; ask the user to use Refresh status on the device",
                management = "Executor binding timed out after one automatic retry; ask the user to use Refresh status on the device",
            )
        val STOPPED =
            ConnectionMessages(
                agent = "Worker stopped on the device; ask the user to use Refresh status on the device",
                management = "Executor stopped on the device; ask the user to use Refresh status on the device",
            )
        val DISCONNECTED =
            ConnectionMessages(
                agent = "Worker disconnected; ask the user to use Refresh status on the device",
                management = "Executor disconnected; ask the user to use Refresh status on the device",
            )
        val REPEATED_EXIT =
            ConnectionMessages(
                agent =
                    "Worker exited again within 60 seconds of an automatic reconnection; " +
                        "it will not reconnect automatically; ask the user to use Refresh status on the device",
                management =
                    "Executor exited again within 60 seconds of an automatic reconnection; " +
                        "it will not reconnect automatically; ask the user to use Refresh status on the device",
            )
        val IDENTITY_MISMATCH =
            ConnectionMessages(
                agent = "Worker release or identity differs; stop the old worker first",
                management = "Executor release or identity differs; stop the old executor first",
            )
        val SERVER_NOT_OBSERVED =
            ConnectionMessages(
                agent = "Worker did not confirm observing the Shizuku server",
                management = "Executor did not confirm observing the Shizuku server",
            )
        val DIED_DURING_ATTACHMENT =
            ConnectionMessages(
                agent = "Worker died during attachment",
                management = "Executor died during attachment",
            )
        val DIED_BEFORE_PUBLICATION =
            ConnectionMessages(
                agent = "Worker died before its attachment was published",
                management = "Executor died before its attachment was published",
            )
        val DIED_BEFORE_REPLACEMENT =
            ConnectionMessages(
                agent = "Worker died before the update replacement was requested",
                management = "Executor died before the update replacement was requested",
            )
        val CHANGED_BEFORE_REPLACEMENT =
            ConnectionMessages(
                agent = "Worker changed before the update replacement was requested",
                management = "Executor changed before the update replacement was requested",
            )
        val NO_LONGER_ATTACHED =
            ConnectionMessages(
                agent = "Worker is no longer attached",
                management = "Executor is no longer attached",
            )

        fun from(error: Exception): ConnectionMessages {
            if (error is ConnectionRejection) return error.messages
            val original = message(error)
            return ConnectionMessages(agent = original, management = original)
        }

        fun attachmentRejected(error: Exception): ConnectionMessages {
            val reason = from(error)
            return ConnectionMessages(
                agent = "Worker attachment rejected: ${reason.agent}; ask the user to use Refresh status on the device",
                management = "Executor attachment rejected: ${reason.management}; ask the user to use Refresh status on the device",
            )
        }
    }
}

internal class ConnectionRejection(
    val code: String,
    val messages: ConnectionMessages,
) : RuntimeException(messages.management)

private enum class Recipient {
    AGENT,
    MANAGEMENT,
    ;

    fun text(messages: ConnectionMessages): String =
        when (this) {
            AGENT -> messages.agent
            MANAGEMENT -> messages.management
        }
}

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
    private val workerManagement: WorkerManagement,
) {
    @Volatile private var connection: Attached? = null

    @Volatile private var detached = false

    @Volatile private var attempt: Attempt? = null

    @Volatile private var lastProblem: ConnectionProblem? = null

    private var recoveryNoticePending = false

    fun isAttachedWorkerAlive(): Boolean = connection?.target?.asBinder()?.pingBinder() == true

    fun readAttachedWorker(): AttachedWorker? {
        val current = connection
        return current?.let {
            it.identity.copy(status = if (it.target.asBinder().pingBinder()) it.status else null)
        }
    }

    fun readManagementFailure(): LocalManagementFailure? = readConnectionProblem()?.managementFailure

    private fun readConnectionProblem(): ConnectionProblem? {
        val observed = connection
        if (observed != null && !observed.target.asBinder().isBinderAlive && workerManagement.expectsExit(observed.workerId)) {
            return ConnectionProblem.STOPPED
        }
        val pending = attempt
        if (connection != null || pending?.attaching != true) return lastProblem
        val notice =
            when {
                now() - pending.started <= BIND_TIMEOUT_MS -> ConnectionMessages.CONNECTING
                pending.timeoutRetry -> ConnectionMessages.RETRY_TIMEOUT
                else -> ConnectionMessages.BIND_TIMEOUT
            }
        return ConnectionProblem(notice)
    }

    internal inner class Attempt(
        val started: Long,
        var automatic: Boolean,
        val timeoutRetry: Boolean,
    ) : ServiceConnection {
        @Volatile var attaching = true
        private var existingVersion: Int? = null

        fun bindOrObserveExisting() {
            val version = binding.peekExisting(this)
            // Pre-v13 Shizuku reports zero instead of an actual service version.
            existingVersion = version.takeIf { it > 0 }
            if (version <= 0) {
                binding.unbind(this)
                binding.bind(this)
            }
        }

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
            val version = existingVersion
            if (version != null && version != BuildConfig.VERSION_CODE) {
                replaceVersionedWorkerAndBind(binder)
                return
            }
            var accepted = false
            try {
                val candidate = IExecutor.Stub.asInterface(binder)
                registerWorkerShizukuServer(candidate, binding)
                val observation = readWorkerObservation(candidate)
                val reconciled =
                    if (observation.status == null) {
                        observation
                    } else {
                        observation.copy(
                            status = WorkerStatus.fromJson(decodeWorkerReply(candidate.reconcile(JSONArray(allowedPairings()).toString()))),
                        )
                    }
                val acceptedWorker = Attached(candidate, reconciled, now(), automatic)
                synchronized(this@WorkerConnection) {
                    if (!current()) return
                    if (!binder.isBinderAlive) {
                        throw ConnectionRejection(code = "workerUnavailable", messages = ConnectionMessages.DIED_DURING_ATTACHMENT)
                    }
                    connection = acceptedWorker
                    lastProblem = null
                    attaching = false
                }
                val published =
                    workerManagement.acceptBoundWorker(candidate, reconciled) { action ->
                        binding.requireAvailable()
                        dispatchWorkerExit(candidate, action)
                    }
                if (!published) {
                    throw ConnectionRejection(code = "workerUnavailable", messages = ConnectionMessages.DIED_BEFORE_PUBLICATION)
                }
                accepted = true
            } catch (error: Exception) {
                recordAttachmentFailure(error)
            }
            if (accepted) attached()
            changed()
        }

        private fun recordAttachmentFailure(error: Exception) {
            val failure = ConnectionProblem(error, messages = ConnectionMessages.attachmentRejected(error))
            synchronized(this@WorkerConnection) {
                if (attempt !== this) return
                connection = null
                attaching = false
                lastProblem = failure
            }
        }

        private fun replaceVersionedWorkerAndBind(binder: IBinder) {
            var replacement: Attempt? = null
            try {
                // Shizuku caches connections by tag. Detach the peek before binding,
                // so the old Binder's queued death cannot clear the new connection.
                binding.unbind(this)
                val target = IExecutor.Stub.asInterface(binder)
                val oldWorker = readWorkerObservation(target)
                if (!current()) return
                val observed =
                    workerManagement.acceptBoundWorker(target, oldWorker) { action ->
                        binding.requireAvailable()
                        dispatchWorkerExit(target, action)
                    }
                if (!observed) {
                    throw ConnectionRejection(code = "workerUnavailable", messages = ConnectionMessages.DIED_BEFORE_REPLACEMENT)
                }
                val next = Attempt(started, automatic, timeoutRetry)
                synchronized(this@WorkerConnection) {
                    if (!current()) return
                    attaching = false
                    attempt = next
                    replacement = next
                }
                bindReplacementAndScheduleRetry(oldWorker.workerId, binder, next)
            } catch (failure: Exception) {
                synchronized(this@WorkerConnection) {
                    val failedAttempt = replacement ?: this
                    if (attempt === failedAttempt) {
                        failedAttempt.attaching = false
                        lastProblem = ConnectionProblem(error = failure)
                    }
                }
            }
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
                        lastProblem = ConnectionProblem(ConnectionMessages.DISCONNECTED)
                        return@synchronized false
                    }
                    if (workerManagement.expectsExit(previous.workerId)) {
                        lastProblem = ConnectionProblem.STOPPED
                        recoveryNoticePending = false
                        return@synchronized false
                    }
                    recoveryNoticePending = true
                    val minimum = if (previous.automatic) MIN_AUTOMATIC_CONNECTED_MS else MIN_CONNECTED_MS
                    val recover = now() - previous.connectedAt > minimum
                    val notice =
                        when {
                            recover -> ConnectionMessages.CONNECTING
                            previous.automatic -> ConnectionMessages.REPEATED_EXIT
                            else -> ConnectionMessages.DISCONNECTED
                        }
                    lastProblem = ConnectionProblem(notice)
                    recover
                }
            changed()
            // Shizuku clears its callback/cache after this callback; bind must stay queued.
            if (recover) bind(automatic = true)
        }
    }

    internal fun bindReplacementAndScheduleRetry(
        workerId: String,
        binder: IBinder,
        next: Attempt,
    ) {
        workerManagement.bindUpdateReplacement(workerId, binder) { binding.bind(next) }
        next.scheduleTimeoutRetry { timedOutBinding ->
            binding.mainExecutor.execute { bindOnMain(automatic = true, timedOutAttempt = timedOutBinding) }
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
                    val disconnectedWorker = connection
                    if (disconnectedWorker != null) {
                        recoveryNoticePending = !workerManagement.expectsExit(disconnectedWorker.workerId)
                    }
                    attempt = null
                    connection = null
                }
                previous
            }
        if (reusedAttempt) {
            changed()
            return
        }
        workerManagement.beginWorkerObservation()
        try {
            binding.requireAvailable(forBinding = true)
            if (previous != null) binding.unbind(previous)
            val next = Attempt(now(), automatic, timeoutRetry = timedOutAttempt != null)
            synchronized(this) {
                if (detached) return
                attempt = next
                lastProblem = null
            }
            next.bindOrObserveExisting()
            next.scheduleTimeoutRetry { timedOutBinding ->
                binding.mainExecutor.execute { bindOnMain(automatic = true, timedOutAttempt = timedOutBinding) }
            }
        } catch (error: Exception) {
            synchronized(this) {
                attempt?.attaching = false
                lastProblem = ConnectionProblem(error = error)
            }
        }
        changed()
    }

    fun call(request: JSONObject): JSONObject {
        val encoded = request.toString()
        if (encoded.toByteArray().size > Limits.REQUEST_JSON_BYTES) throw Rejected("jsonLimit", "Request exceeds the JSON budget")
        val observed = connection
        val target = requireTarget(observed, recipient = Recipient.AGENT)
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
        synchronized(this) {
            if (connection?.target === current) {
                connection?.status = value
                workerManagement.updateStatus(value.workerId, value)
            }
        }
    }

    fun refreshStatus() {
        val observed = connection
        try {
            val target = requireTarget(observed)
            val value = WorkerStatus.fromJson(decodeWorkerReply(target.status()))
            synchronized(this) {
                if (connection === observed) {
                    observed?.status = value
                    workerManagement.updateStatus(value.workerId, value)
                }
            }
        } catch (error: Exception) {
            synchronized(this) {
                if (connection === observed) {
                    observed?.status = null
                    observed?.let { workerManagement.updateStatus(it.workerId, null) }
                }
            }
            throw error
        }
    }

    fun acknowledgeTaskReturnTerminal(
        workerId: String,
        terminalId: Long,
    ) {
        val observed = connection
        if (observed?.workerId != workerId) {
            throw Rejected("staleWorker", "Executor changed before the task-return acknowledgement")
        }
        val target = requireTarget(observed)
        decodeWorkerReply(target.acknowledgeTaskReturnTerminal(workerId, terminalId))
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

    private fun requireTarget(
        observed: Attached? = connection,
        recipient: Recipient = Recipient.MANAGEMENT,
    ): IExecutor {
        binding.requireAvailable()
        val current = observed?.target
        if (current?.asBinder()?.pingBinder() != true) {
            val messages = readConnectionProblem()?.messages ?: ConnectionMessages.UNAVAILABLE
            throw Rejected("workerUnavailable", recipient.text(messages))
        }
        if (observed.identity.version != BuildConfig.VERSION_NAME) {
            throw Rejected("protocolMismatch", recipient.text(ConnectionMessages.IDENTITY_MISMATCH))
        }
        return current
    }

    private class Attached(
        val target: IExecutor,
        val identity: AttachedWorker,
        val connectedAt: Long,
        val automatic: Boolean,
    ) {
        val workerId = identity.workerId

        @Volatile var status: WorkerStatus? = identity.status
    }

    private class ConnectionProblem(
        val messages: ConnectionMessages,
        val managementFailure: LocalManagementFailure? = LocalManagementFailure(details = messages.management),
    ) {
        constructor(
            error: Exception,
            messages: ConnectionMessages = ConnectionMessages.from(error),
        ) : this(messages, managementFailure = localManagementFailure(error, details = messages.management))

        companion object {
            val STOPPED = ConnectionProblem(ConnectionMessages.STOPPED, managementFailure = null)
        }
    }

    private companion object {
        const val BIND_RETRY_MS = 35000L
        const val MIN_CONNECTED_MS = 5000L
        const val MIN_AUTOMATIC_CONNECTED_MS = 60000L
    }
}

internal fun registerWorkerShizukuServer(
    target: IExecutor,
    binding: WorkerBinding,
) {
    val registration = decodeWorkerReply(target.observeShizukuServer(binding.requireShizukuServerBinder()))
    if (!registration.optBoolean("observing")) {
        throw ConnectionRejection(code = "shizukuUnavailable", messages = ConnectionMessages.SERVER_NOT_OBSERVED)
    }
}

internal fun readWorkerObservation(target: IExecutor): AttachedWorker {
    val value = decodeWorkerReply(target.status())
    if (value.getInt("uid") != android.os.Process.SHELL_UID) {
        throw ConnectionRejection(code = "protocolMismatch", messages = ConnectionMessages.IDENTITY_MISMATCH)
    }
    val version = value.getString("version")
    return AttachedWorker(
        workerId = value.getString("workerId"),
        status = if (version == BuildConfig.VERSION_NAME) WorkerStatus.fromJson(value) else null,
        version = version,
        buildIdentity = value.opt("buildIdentity") as? String,
    )
}

internal fun dispatchWorkerExit(
    target: IExecutor,
    action: ExecutorExitAction,
) {
    when (action) {
        ExecutorExitAction.STOP_IDLE -> decodeWorkerReply(target.prepareStop())
        ExecutorExitAction.FORCE -> target.destroy()
    }
}

internal fun requireShellShizuku() {
    if (!Shizuku.pingBinder()) {
        throw Rejected("shizukuUnavailable", "Start Shizuku using ADB or wireless debugging on the device")
    }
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
