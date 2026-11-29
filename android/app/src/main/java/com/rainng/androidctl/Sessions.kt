package com.rainng.androidctl

import org.json.JSONObject

internal data class SessionOwner(
    val pairing: String,
    val name: String,
    val pairingName: String,
) {
    val sessionKey: Pair<String, String> get() = pairing to name

    fun sameSession(other: SessionOwner): Boolean = sessionKey == other.sessionKey
}

internal class Lease(
    val id: Long,
    val owner: SessionOwner,
    var touched: Long,
    val idleMs: Long,
    val target: DisplayTarget = DisplayTarget.MAIN,
) {
    var taskController: WorkTaskController? = null
    var mainPower: DisplayPowerHandle? = null
    var expiry: SessionExpiry? = null
}

internal enum class SessionChangeMode {
    OPEN,
    REPLACE,
    TAKEOVER,
}

internal class SessionChange(
    val resource: LeaseResource,
    val previous: String?,
    val reused: Boolean = false,
    val expiryGuidance: String? = null,
) {
    val lease: Lease get() = resource.lease
}

internal enum class ResourceKind(
    val wire: String,
) {
    UI("ui"),
    SHELL("shell"),
    FILE("file"),
}

internal open class Resource(
    val owner: SessionOwner,
    val kind: ResourceKind,
)

internal class LeaseResource(
    val lease: Lease,
    kind: ResourceKind,
) : Resource(lease.owner, kind)

internal class SessionClose(
    val resource: Resource,
    val previous: String?,
)

internal class Sessions(
    private val now: () -> Long,
    private val cleanupFailure: () -> String? = { null },
    private val rejectPendingTaskReturns: () -> Unit = {},
    private val clearLeaseUi: (Lease) -> Unit,
) {
    private var sequence = 0L

    @Volatile private var current: Lease? = null
    private val released = mutableSetOf<Pair<String, String>>()
    private val expired = mutableMapOf<Pair<String, String>, SessionExpiry>()
    private val revoked = mutableSetOf<String>()
    private val resources =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet<Resource>()

    private val resourceAdmission = Any()

    @Volatile private var exitRequested = false
    val isExiting: Boolean get() = exitRequested

    val hasActiveResources: Boolean get() = resources.isNotEmpty()

    fun rejectFurtherWorkForExit(): Lease? =
        synchronized(resourceAdmission) {
            exitRequested = true
            current
        }

    fun reserveIdleExit() =
        synchronized(resourceAdmission) {
            if (resources.isNotEmpty()) throw Rejected("busy", "Active commands must finish before stopping the idle worker")
            exitRequested = true
        }

    private fun registerResource(resource: Resource) =
        synchronized(resourceAdmission) {
            accepting()
            resources.add(resource)
        }

    @Volatile var stopped = false
        private set

    @Synchronized fun acquire(owner: SessionOwner): Lease {
        val held = admitted(owner)
        if (held == null) {
            requireIdle()
            throw sessionRequired(owner)
        }
        held.touched = now()
        return held
    }

    private fun admitted(owner: SessionOwner): Lease? {
        val held = beginAdmission(owner)
        requireNotReleased(owner)
        requireSameSession(held, owner)
        return held
    }

    private fun requireNotReleased(owner: SessionOwner) {
        if (owner.sessionKey in released) {
            throw Rejected(
                "sessionReleased",
                "The user released this session on the device. Resume the original task only if the user has since asked to continue.",
            )
        }
    }

    private fun beginAdmission(owner: SessionOwner): Lease? {
        accepting()
        validate(owner)
        expire()
        return current
    }

    private fun requireSameSession(
        held: Lease?,
        owner: SessionOwner,
    ) {
        if (held != null && !held.owner.sameSession(owner)) busy(held)
    }

    fun prepareChange(
        owner: SessionOwner,
        idleMs: Long = DEFAULT_IDLE_MS,
        target: DisplayTarget? = null,
        mode: SessionChangeMode = SessionChangeMode.OPEN,
        preflight: (Lease?, Lease) -> Unit = { _, _ -> },
    ): SessionChange {
        val (held, change) =
            synchronized(this) {
                val checked = checkChange(owner, mode)
                val selected = target ?: checked?.target ?: DisplayTarget.MAIN
                if (mode != SessionChangeMode.TAKEOVER && checked?.target?.kind == selected.kind) {
                    checked.touched = now()
                    val resource = LeaseResource(checked, ResourceKind.UI)
                    registerResource(resource)
                    return SessionChange(resource, checked.owner.name, reused = true)
                }
                checkTargetChange(checked, selected.kind, mode)
                val lease = Lease(++sequence, owner, now(), idleMs, selected)
                val resource = LeaseResource(lease, ResourceKind.UI)
                registerResource(resource)
                checked to
                    SessionChange(
                        resource,
                        checked?.owner?.name,
                        expiryGuidance = if (target == null) expired[owner.sessionKey]?.virtualGuidance else null,
                    )
            }
        finishPreflight(owner, held, change.resource, "The current session changed during target preflight; inspect status first") {
            preflight(held, change.lease)
        }
        return change
    }

    private fun checkChange(
        owner: SessionOwner,
        mode: SessionChangeMode,
    ): Lease? {
        val held = beginAdmission(owner)
        if (mode == SessionChangeMode.TAKEOVER) {
            requireNotReleased(owner)
            if (held != null && held.owner.pairing != owner.pairing) busy(held)
        } else {
            requireSameSession(held, owner)
        }
        requireIdle()
        return held
    }

    private fun checkTargetChange(
        held: Lease?,
        kind: DisplayKind,
        mode: SessionChangeMode,
    ) {
        if (held != null && mode == SessionChangeMode.OPEN) {
            throw Rejected(
                "displayMismatch",
                "Current target is ${held.target.kind.wire}; run session close first or session open --display ${kind.wire} --replace",
            )
        }
        requireTargetCleanup(kind, replacing = held != null)
    }

    fun prepareClose(
        owner: SessionOwner,
        preflight: (Lease?) -> Unit = {},
    ): SessionClose {
        val (held, change) =
            synchronized(this) {
                val checked = beginAdmission(owner)
                requireSameSession(checked, owner)
                requireIdle()
                expired.remove(owner.sessionKey)
                val resource = Resource(owner, ResourceKind.UI)
                registerResource(resource)
                checked to SessionClose(resource, checked?.owner?.name)
            }
        finishPreflight(owner, held, change.resource, "The current session changed during close preflight; inspect status first") {
            preflight(held)
        }
        return change
    }

    private fun finishPreflight(
        owner: SessionOwner,
        held: Lease?,
        resource: Resource,
        changedReason: String,
        preflight: () -> Unit,
    ) {
        try {
            // The reservation prevents expiry and concurrent work while platform IPC runs outside the lock.
            preflight()
            synchronized(this) {
                accepting()
                validate(owner)
                if (current !== held) throw Rejected("sessionChanged", changedReason)
                if (held != null) invalidateLease(held)
            }
        } catch (error: Exception) {
            finished(resource)
            throw error
        }
    }

    @Synchronized fun publish(change: SessionChange): Lease {
        accepting()
        validate(change.lease.owner)
        check(change.resource in resources)
        if (change.reused) {
            requireCurrent(change.lease)
            change.lease.touched = now()
            return change.lease
        }
        val lease = change.lease
        lease.touched = now()
        synchronized(resourceAdmission) {
            accepting()
            check(current == null)
            if (resources.any { it !== change.resource }) throw Rejected("busy", "Previous target resources have not finished")
            current = lease
        }
        released.remove(lease.owner.sessionKey)
        expired.remove(lease.owner.sessionKey)
        return lease
    }

    @Synchronized fun acquireUi(
        owner: SessionOwner,
        changing: Boolean,
    ): Pair<Lease, Resource> {
        val held = admitted(owner)
        requireResources(changing)
        if (held == null) {
            requireIdle()
            throw sessionRequired(owner)
        }
        requireCleanUi()
        val lease = held
        lease.touched = now()
        return lease to LeaseResource(lease, ResourceKind.UI).also { registerResource(it) }
    }

    @Synchronized fun acquireDeviceUi(owner: SessionOwner): Resource {
        val held = beginAdmission(owner)
        requireSameSession(held, owner)
        requireIdle()
        requireCleanUi()
        return Resource(owner, ResourceKind.UI).also { registerResource(it) }
    }

    @Synchronized fun requireCleanUi() {
        cleanupFailure()?.let { throw Rejected("uiCleanup", cleanupGuidance(it)) }
    }

    @Synchronized fun requireTargetCleanup(
        kind: DisplayKind,
        replacing: Boolean,
    ) {
        rejectPendingTaskReturns()
        if (replacing || kind == DisplayKind.VIRTUAL) requireCleanUi()
    }

    @Synchronized fun releaseLocal(expected: Long) {
        val held = current ?: throw Rejected("sessionChanged", "There is no current session")
        if (held.id != expected) throw Rejected("sessionChanged", "The displayed session has changed; refresh first")
        released.add(held.owner.sessionKey)
        invalidateLease(held)
    }

    @Synchronized fun retainedPairings(): Set<String> =
        resources.map { it.owner.pairing }.toSet() +
            listOfNotNull(current?.owner?.pairing)

    @Synchronized fun revoke(pairing: String) {
        revoked.add(pairing)
        current?.takeIf { it.owner.pairing == pairing }?.let(::invalidateLease)
    }

    @Synchronized fun reserve(
        lease: Lease,
        kind: ResourceKind,
        changing: Boolean,
    ): LeaseResource {
        requireCurrent(lease)
        requireResources(changing)
        return LeaseResource(lease, kind).also { registerResource(it) }
    }

    private fun requireResources(changing: Boolean) {
        if (resources.any { it.kind == ResourceKind.UI } || (changing && resources.isNotEmpty())) {
            throw Rejected("busy", "Active ${resources.joinToString { it.kind.wire }} must finish")
        }
    }

    @Synchronized fun finished(resource: Resource) {
        if (resources.remove(resource)) current?.touched = now()
    }

    @Synchronized fun requireCurrent(lease: Lease) {
        accepting()
        validate(lease.owner)
        if (current !== lease) throw Rejected("sessionChanged", "The session was closed or released; inspect status first")
    }

    @Synchronized fun isCurrent(lease: Lease): Boolean = current === lease

    @Synchronized fun activeLease(): Lease? = current

    @Synchronized fun <T> withCurrentLease(
        lease: Lease,
        action: () -> T,
    ): T {
        requireCurrent(lease)
        return action()
    }

    @Synchronized fun requireAuthorized(owner: SessionOwner) = validate(owner)

    @Synchronized fun requireIdle() {
        if (resources.isNotEmpty()) throw Rejected("busy", "Active ${resources.joinToString { it.kind.wire }} must finish")
    }

    @Synchronized fun stop() {
        requireIdle()
        stopped = true
    }

    fun invalidateSessionAndStopForExit(reason: WorkerExitReason) =
        synchronized(resourceAdmission) {
            if (reason == WorkerExitReason.STOP_IDLE && resources.isNotEmpty()) {
                throw Rejected("busy", "Active commands must finish before stopping the idle worker")
            }
            exitRequested = true
            stopped = true
            current = null
        }

    private fun accepting() {
        if (stopped || exitRequested) throw Rejected("stopping", "Worker is stopping")
    }

    @Synchronized fun expire() {
        val held = current ?: return
        if (resources.isEmpty() && now() - held.touched >= held.idleMs) {
            val expiry = SessionExpiry(held.target.kind, held.target.displayId)
            expired[held.owner.sessionKey] = expiry
            held.expiry = expiry
            invalidateLease(held)
        }
    }

    @Synchronized fun ownsIdleUi(owner: SessionOwner?): Boolean {
        expire()
        return owner != null && current?.owner?.sameSession(owner) == true && resources.none { it.kind == ResourceKind.UI }
    }

    @Synchronized fun localStatus(): JSONObject {
        expire()
        return statusFields().put("leaseId", current?.id ?: JSONObject.NULL)
    }

    @Synchronized fun callerStatus(owner: SessionOwner): JSONObject {
        expire()
        return statusFields().put("callerState", callerState(owner))
    }

    private fun statusFields(): JSONObject {
        val held = current
        return json(
            "name" to held?.owner?.name,
            "pairingName" to held?.owner?.pairingName,
            "target" to held?.target?.json(),
            "idleSeconds" to if (held == null || resources.isNotEmpty()) 0L else (now() - held.touched) / SECOND_MS,
            "idleRemainingSeconds" to held?.let(::idleRemainingSeconds),
            "ui" to resources.count { it.kind == ResourceKind.UI },
            "shell" to resources.count { it.kind == ResourceKind.SHELL },
            "file" to resources.count { it.kind == ResourceKind.FILE },
        )
    }

    @Synchronized fun idleRemainingSeconds(lease: Lease): Long? {
        if (current !== lease) return null
        val elapsed = if (resources.isEmpty()) now() - lease.touched else 0L
        return ((lease.idleMs - elapsed).coerceAtLeast(0L) + SECOND_MS - 1) / SECOND_MS
    }

    private fun callerState(owner: SessionOwner): String =
        when {
            owner.sessionKey in released -> "released"
            current?.owner?.sameSession(owner) == true -> "active"
            owner.sessionKey in expired -> "expired"
            else -> "none"
        }

    private fun invalidateLease(held: Lease) {
        try {
            clearLeaseUi(held)
        } finally {
            synchronized(resourceAdmission) { if (current === held) current = null }
        }
    }

    private fun sessionRequired(owner: SessionOwner): Rejected {
        val reason = expired[owner.sessionKey]?.description() ?: "No current session"
        return Rejected("sessionRequired", "$reason; run session open --display main|virtual explicitly")
    }

    private fun validate(owner: SessionOwner) {
        if (owner.pairing in revoked) throw Rejected("revoked", "This pairing has been revoked")
        if (owner.name.isBlank() || owner.name.length > MAX_NAME || owner.name.any { it.isISOControl() }) {
            throw Rejected(
                "arguments",
                "Session name must contain 1 to 64 printable characters; for example, --session task",
                argument = "sessionName",
            )
        }
    }

    private fun busy(held: Lease): Nothing =
        throw Rejected(
            "busy",
            "busy: ${displayName(held.owner.pairingName)}/${displayName(held.owner.name)} " +
                "idle=${if (resources.isEmpty()) (now() - held.touched) / SECOND_MS else 0}s",
        )

    companion object {
        const val DEFAULT_IDLE_MS = 1800000L
        private const val SECOND_MS = 1000L
        private const val MAX_NAME = 64
    }
}

internal fun cleanupGuidance(detail: String): String =
    "UI cleanup unconfirmed; ask the user to use Stop idle executor, then Refresh status on the device: $detail"
