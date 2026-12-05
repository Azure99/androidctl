package com.rainng.androidctl

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.Executor

class WorkerConnectionTest {
    private class Binding : WorkerBinding {
        val queued = ArrayDeque<Runnable>()
        val calls = mutableListOf<ServiceConnection>()
        var failure: Exception? = null
        var bindFailure: Exception? = null
        var ready: () -> Unit = {}
        var existingVersion = BuildConfig.VERSION_CODE
        var peekFailure: Exception? = null
        var peekCalls = 0
        var bindCalls = 0
        var duringBind: () -> Unit = {}
        var serverFailure: Exception? = null
        var shizukuServerBinder: IBinder? =
            Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, _ ->
                error("Unexpected Shizuku server Binder call: ${method.name}")
            } as IBinder
        val unbound = mutableListOf<ServiceConnection>()
        override val mainExecutor = Executor { queued.add(it) }

        override fun requireAvailable(forBinding: Boolean) {
            failure?.let { throw it }
        }

        override fun requireShizukuServerBinder(): IBinder {
            serverFailure?.let { throw it }
            return checkNotNull(shizukuServerBinder) { "Shizuku server Binder is unavailable" }
        }

        override fun start(ready: () -> Unit) {
            this.ready = ready
            ready()
        }

        override fun bind(connection: ServiceConnection) {
            calls.add(connection)
            bindCalls++
            duringBind()
            bindFailure?.let { throw it }
        }

        override fun peekExisting(connection: ServiceConnection): Int {
            peekCalls++
            if (existingVersion >= 0) calls.add(connection)
            peekFailure?.let { throw it }
            return existingVersion
        }

        override fun unbind(connection: ServiceConnection) {
            unbound.add(connection)
        }

        override fun stop(connection: ServiceConnection?) = Unit

        fun drain() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    internal class Worker(
        id: String,
        version: String = BuildConfig.VERSION_NAME,
        uid: Int = android.os.Process.SHELL_UID,
        buildIdentity: String? = null,
    ) {
        @Volatile var alive = true
        var calls = 0
        var prepareFailure = false
        var prepareCalls = 0
        var destroyCalls = 0
        var recoveryCalls = 0
        var statusFailure: Exception? = null
        val connectionCalls = mutableListOf<String>()
        var observedServer: IBinder? = null
        var serverObservationFailure: Exception? = null
        var serverObservationReply = json("result" to json("observing" to true)).toString()
        val acknowledgedTerminals = mutableListOf<Long>()
        var acknowledgedWorkerId: String? = null
        var duringPrepareStop: () -> Unit = {}
        var duringCall: () -> Unit = {}
        var duringDestroy: () -> Unit = {}
        var duringDeath: () -> Unit = {}
        var afterDeathRegistration: () -> Unit = {}
        var reply =
            json(
                "error" to problem(Rejected("sessionRequired", "No current session; run session open --display main|virtual explicitly")),
            )
        private val observers = mutableListOf<IBinder.DeathRecipient>()
        private val status =
            json(
                "version" to version,
                "uid" to uid,
                "workerId" to id,
                "buildIdentity" to buildIdentity,
                "sampledAtElapsedMs" to 0,
                "sampledAtEpochMs" to 0,
                "workDisplays" to JSONArray(),
                "mainProtection" to json("returned" to JSONArray()),
                "finalHandlings" to JSONArray(),
                "taskVisibilityWarning" to null,
                "session" to
                    json(
                        "name" to null,
                        "pairingName" to null,
                        "idleSeconds" to 0,
                        "ui" to 0,
                        "shell" to 0,
                        "file" to 0,
                        "leaseId" to null,
                    ),
                "helpers" to json("active" to JSONArray()),
                "diagnostics" to json("uiCleanup" to null, "notificationCleanup" to null, "maintenance" to json()),
            )
        val binder: IBinder =
            Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { _, method, args ->
                when (method.name) {
                    "queryLocalInterface" -> executor
                    "isBinderAlive", "pingBinder" -> alive
                    "linkToDeath" -> {
                        if (!alive) throw RemoteException("Worker already died")
                        observers.add(args!![0] as IBinder.DeathRecipient)
                        afterDeathRegistration()
                        null
                    }
                    "unlinkToDeath" -> observers.remove(args!![0] as IBinder.DeathRecipient)
                    else -> error("Unexpected Binder call: ${method.name}")
                }
            } as IBinder
        val executor: IExecutor =
            Proxy.newProxyInstance(IExecutor::class.java.classLoader, arrayOf(IExecutor::class.java)) { _, method, arguments ->
                when (method.name) {
                    "asBinder" -> binder
                    "observeShizukuServer" -> {
                        connectionCalls.add(method.name)
                        observedServer = arguments!![0] as IBinder
                        serverObservationFailure?.let { throw it }
                        serverObservationReply
                    }
                    "status", "reconcile" -> {
                        connectionCalls.add(method.name)
                        statusFailure?.let { throw it }
                        json("result" to status).toString()
                    }
                    "recoverTaskVisibility" -> {
                        connectionCalls.add(method.name)
                        recoveryCalls++
                        json("result" to status).toString()
                    }
                    "acknowledgeTaskReturnTerminal" -> {
                        acknowledgedWorkerId = arguments!![0] as String
                        acknowledgedTerminals.add(arguments[1] as Long)
                        json("result" to json("acknowledged" to true)).toString()
                    }
                    "prepareStop" -> {
                        prepareCalls++
                        val response =
                            if (prepareFailure) {
                                json("error" to problem(Rejected("busy", "Active work must finish")))
                            } else {
                                json("result" to status)
                            }
                        duringPrepareStop()
                        if (!prepareFailure) die()
                        response.toString()
                    }
                    "call" -> {
                        calls++
                        val response = reply.toString()
                        duringCall()
                        response
                    }
                    "destroy" -> {
                        destroyCalls++
                        die()
                        duringDestroy()
                        null
                    }
                    else -> error("Unexpected worker call: ${method.name}")
                }
            } as IExecutor

        fun die() {
            alive = false
            duringDeath()
            observers.toList().forEach { it.binderDied() }
        }
    }

    private class Fixture(
        val binding: Binding = Binding(),
    ) {
        var now = 0L
        var changed: () -> Unit = {}
        var attachments = 0

        private data class Scheduled(
            val deadline: Long,
            val action: () -> Unit,
        )

        private val scheduled = mutableListOf<Scheduled>()
        val workerManagement =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { delayMs, action ->
                    scheduled.add(Scheduled(deadline = now + delayMs, action = action))
                },
                stopRequests = Executor(Runnable::run),
                forceRequests = Executor(Runnable::run),
            )
        val connection =
            WorkerConnection(
                binding = binding,
                allowedPairings = { emptyList() },
                attached = { attachments++ },
                changed = { changed() },
                now = { now },
                scheduleBindingRetry = { delayMs, action ->
                    scheduled.add(Scheduled(deadline = now + delayMs, action = action))
                },
                workerManagement = workerManagement,
            )
        val component = ComponentName("androidctl", "WorkerService")

        fun runTimersAt(time: Long) {
            now = time
            val due = scheduled.filter { it.deadline <= now }
            scheduled.removeAll(due.toSet())
            due.forEach { it.action() }
            binding.drain()
        }

        fun connect(worker: Worker): ServiceConnection {
            binding.calls.last().onServiceConnected(component, worker.binder)
            assertTrue(connection.isAttachedWorkerAlive())
            return binding.calls.last()
        }

        fun start(worker: Worker): ServiceConnection {
            connection.start()
            binding.drain()
            return connect(worker)
        }

        fun unavailableAgentMessage(): String {
            val failure = assertThrows(Rejected::class.java) { connection.call(json()) }
            assertEquals("workerUnavailable", failure.code)
            return failure.message
        }

        fun assertUnavailable(
            agent: String,
            management: String,
        ) {
            assertEquals(agent, unavailableAgentMessage())
            val failure = assertThrows(Rejected::class.java) { connection.refreshStatus() }
            assertEquals("workerUnavailable", failure.code)
            assertEquals(management, failure.message)
        }
    }

    private data class ShizukuHandoffFailure(
        val binding: Binding = Binding(),
        val worker: Worker,
    )

    private fun failedShizukuHandoffs(): List<ShizukuHandoffFailure> =
        listOf(
            ShizukuHandoffFailure(
                binding = Binding().apply { shizukuServerBinder = null },
                worker = Worker("missing-server"),
            ),
            ShizukuHandoffFailure(
                binding = Binding().apply { serverFailure = IllegalStateException("SDK server lookup failed") },
                worker = Worker("lookup-failed"),
            ),
            ShizukuHandoffFailure(
                worker = Worker("old-worker").apply { serverObservationFailure = RemoteException("Unknown Binder transaction") },
            ),
            ShizukuHandoffFailure(
                worker =
                    Worker("server-rejected").apply {
                        serverObservationReply =
                            json("error" to problem(Rejected("shizukuUnavailable", "Shizuku server is dead"))).toString()
                    },
            ),
            ShizukuHandoffFailure(
                worker =
                    Worker("unconfirmed-server").apply {
                        serverObservationReply =
                            json("result" to json("observing" to false)).toString()
                    },
            ),
            ShizukuHandoffFailure(
                worker = Worker("missing-receipt").apply { serverObservationReply = json("result" to json()).toString() },
            ),
        )

    @Test fun aDifferentVersionCodeDetachesThePeekBeforeRequestingOnlyThatWorkersReplacement() {
        val binding = Binding().apply { existingVersion = BuildConfig.VERSION_CODE - 1 }
        val fixture = Fixture(binding)
        val original = Worker("before-update")
        fixture.connection.start()
        binding.drain()
        val peek = binding.calls.single()
        binding.duringBind = {
            assertEquals(listOf(peek), binding.unbound)
            assertEquals("before-update", fixture.workerManagement.attachedWorker?.workerId)
        }
        peek.onServiceConnected(fixture.component, original.binder)
        assertEquals(1, binding.bindCalls)
        assertFalse(peek === binding.calls.last())
        val replacement = Worker("after-update")
        fixture.connect(replacement)
        original.die()
        assertEquals("after-update", fixture.workerManagement.attachedWorker?.workerId)
        assertNull(fixture.workerManagement.operation)
        replacement.die()
        assertEquals(ExecutorExitOrigin.UNEXPECTED, fixture.workerManagement.operation?.origin)
    }

    @Test fun theSameVersionCodeKeepsTheOldBuildAndItsDeathIsNotAnUpdateReplacement() {
        val fixture = Fixture()
        val original = Worker("covered-install", buildIdentity = "earlier-build-with-the-same-version-code")
        fixture.start(original)
        assertEquals(0, fixture.binding.bindCalls)
        assertEquals("earlier-build-with-the-same-version-code", fixture.connection.readAttachedWorker()?.buildIdentity)
        original.die()
        assertEquals(ExecutorExitOrigin.UNEXPECTED, fixture.workerManagement.operation?.origin)
    }

    @Test fun aFailedReplacementBindingLeavesItsSourceUnconfirmed() {
        val binding =
            Binding().apply {
                existingVersion = BuildConfig.VERSION_CODE - 1
                bindFailure = RemoteException("Replacement binding reply was lost")
            }
        val fixture = Fixture(binding)
        val original = Worker("before-failed-update")
        fixture.connection.start()
        binding.drain()
        binding.calls.single().onServiceConnected(fixture.component, original.binder)
        assertTrue(fixture.unavailableAgentMessage().isNotEmpty())
        original.die()
        assertEquals(ExecutorExitOrigin.UNEXPECTED, fixture.workerManagement.operation?.origin)
    }

    @Test fun anUnknownServiceVersionDoesNotClaimAnUpdateReplacement() {
        val binding = Binding().apply { existingVersion = 0 }
        val fixture = Fixture(binding)
        val original = Worker("unknown-service-version")
        fixture.connection.start()
        binding.drain()
        assertEquals(1, binding.bindCalls)
        fixture.connect(original)
        original.die()
        assertEquals(ExecutorExitOrigin.UNEXPECTED, fixture.workerManagement.operation?.origin)
    }

    @Test fun attachmentRegistersTheActualShizukuServerBeforeStatusAndReconciliation() {
        val fixture = Fixture()
        val worker = Worker("observed-server")
        fixture.start(worker)
        assertSame(fixture.binding.shizukuServerBinder, worker.observedServer)
        assertEquals(listOf("observeShizukuServer", "status", "reconcile"), worker.connectionCalls)
        assertEquals(1, fixture.attachments)
    }

    @Test fun unavailableAndIncompatibleTargetsReportTheOriginalCodeToEachCaller() {
        val fixture = Fixture()
        fixture.assertUnavailable(
            agent = "Worker is unavailable; check the device App",
            management = "Executor is unavailable; check the device App",
        )
        fixture.start(Worker("old-version", version = "earlier-release"))
        val agent = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
        val management = assertThrows(Rejected::class.java) { fixture.connection.refreshStatus() }
        assertEquals("protocolMismatch", agent.code)
        assertEquals("Worker release or identity differs; stop the old worker first", agent.message)
        assertEquals("protocolMismatch", management.code)
        assertEquals("Executor release or identity differs; stop the old executor first", management.message)
    }

    @Test fun aFailedAttachmentIncludesTheExactLocalReasonOrUnmodifiedPlatformMessage() {
        fun checkAttachment(
            worker: Worker,
            agent: String,
            management: String,
        ) {
            val fixture = Fixture()
            fixture.connection.start()
            fixture.binding.drain()
            fixture.binding.calls
                .single()
                .onServiceConnected(fixture.component, worker.binder)
            fixture.assertUnavailable(
                agent = "Worker attachment rejected: $agent; ask the user to use Refresh status on the device",
                management = "Executor attachment rejected: $management; ask the user to use Refresh status on the device",
            )
        }
        checkAttachment(
            worker = Worker("root-mode", uid = 0),
            agent = "Worker release or identity differs; stop the old worker first",
            management = "Executor release or identity differs; stop the old executor first",
        )
        checkAttachment(
            worker = Worker("died-during-attachment").apply { alive = false },
            agent = "Worker died during attachment",
            management = "Executor died during attachment",
        )
        checkAttachment(
            worker = Worker("died-before-publication").apply { afterDeathRegistration = ::die },
            agent = "Worker died before its attachment was published",
            management = "Executor died before its attachment was published",
        )
        val platformReason = "Worker lookup failed for the worker process"
        checkAttachment(
            worker = Worker("failed-lookup").apply { statusFailure = IllegalStateException(platformReason) },
            agent = platformReason,
            management = platformReason,
        )
    }

    @Test fun replacementOfADeadWorkerRetainsBothConnectionMessages() {
        val binding = Binding().apply { existingVersion = BuildConfig.VERSION_CODE - 1 }
        val fixture = Fixture(binding)
        val worker = Worker("dead-before-update").apply { alive = false }
        fixture.connection.start()
        binding.drain()
        binding.calls.single().onServiceConnected(fixture.component, worker.binder)
        fixture.assertUnavailable(
            agent = "Worker died before the update replacement was requested",
            management = "Executor died before the update replacement was requested",
        )
    }

    @Test fun aRevocationBeforeTheQueuedRebindUsesTheLastBindingMessageWithTheUnavailableCode() {
        val reason = "Start Shizuku using ADB or wireless debugging on the device"
        val shizuku = Rejected("shizukuUnavailable", reason)
        val fixture = Fixture()
        fixture.binding.failure = shizuku
        fixture.connection.start()
        fixture.binding.drain()
        fixture.binding.failure = null
        fixture.connection.bind()

        val rejection = assertThrows(Rejected::class.java) { fixture.connection.manage { it.revoke("first") } }
        assertEquals("workerUnavailable", rejection.code)
        assertEquals(reason, rejection.message)
        assertEquals(reason, fixture.unavailableAgentMessage())
        val unconfirmed = localManagementFailure(rejection)
        val revocation = revocationConfirmationFailure(mapOf("first" to unconfirmed))

        fun visibleDetails(
            failure: LocalManagementFailure,
            pending: List<String>,
        ): List<String> {
            val page =
                managementPageFailures(
                    facts = ManagementState(failure = failure, pendingRevocations = pending),
                    shizukuState = Result.failure(shizuku),
                    authorizationFailure = null,
                    workerRecoveryFailure = null,
                )
            return page.status.mapNotNull { it.details }
        }

        val numbered = "Credentials revoked; executor confirmation pending: first: $reason"
        assertEquals(listOf(numbered), visibleDetails(revocation, listOf("first")))
        assertEquals(listOf(reason, numbered), visibleDetails(revocation, listOf("first", "new")))
        val mixed =
            revocationConfirmationFailure(
                linkedMapOf("first" to unconfirmed, "second" to LocalManagementFailure(details = "Executor is unavailable")),
            )
        assertEquals(
            listOf(reason, "$numbered, second: Executor is unavailable"),
            visibleDetails(mixed, listOf("first", "second")),
        )
        val network = LocalManagementFailure(details = "Network recovery failed")
        val combined = combinedManagementFailure(listOf(network, revocation))
        assertEquals(listOf(reason, "Network recovery failed; $numbered"), visibleDetails(combined, listOf("first")))
    }

    @Test fun failedShizukuHandoffNeverPublishesAnAttachmentOrReadsWorkerStatus() {
        for (failure in failedShizukuHandoffs()) {
            val fixture = Fixture(failure.binding)
            fixture.connection.start()
            fixture.binding.drain()
            fixture.binding.calls
                .single()
                .onServiceConnected(fixture.component, failure.worker.binder)
            assertEquals(0, fixture.attachments)
            assertFalse(fixture.connection.isAttachedWorkerAlive())
            assertNull(fixture.connection.readAttachedWorker())
            assertTrue(fixture.unavailableAgentMessage().startsWith("Worker attachment rejected:"))
            assertTrue(failure.worker.connectionCalls.all { it == "observeShizukuServer" })
        }
    }

    @Test fun managementFailuresKeepTheirExplanationThroughBindingAndAttachmentContext() {
        for (code in listOf("shizukuUnavailable", "shizukuPermission")) {
            val bindingFailure = Rejected(code, "Local Shizuku state rejected binding")
            val bindingFixture = Fixture()
            bindingFixture.binding.failure = bindingFailure
            bindingFixture.connection.start()
            bindingFixture.binding.drain()
            val observedBinding = requireNotNull(bindingFixture.connection.readManagementFailure())
            assertEquals(R.string.management_shizuku_unavailable, observedBinding.messageResource)
            assertEquals(bindingFailure.message, observedBinding.details)

            val attachmentFailure = Rejected(code, "Local Shizuku state rejected server handoff")
            val attachmentFixture = Fixture()
            attachmentFixture.binding.serverFailure = attachmentFailure
            attachmentFixture.connection.start()
            attachmentFixture.binding.drain()
            val worker = Worker("rejected-handoff")
            attachmentFixture.binding.calls
                .single()
                .onServiceConnected(attachmentFixture.component, worker.binder)
            val observedAttachment = requireNotNull(attachmentFixture.connection.readManagementFailure())
            assertEquals(R.string.management_shizuku_unavailable, observedAttachment.messageResource)
            assertEquals(
                "Worker attachment rejected: ${attachmentFailure.message}; ask the user to use Refresh status on the device",
                attachmentFixture.unavailableAgentMessage(),
            )
            assertEquals(
                "Executor attachment rejected: ${attachmentFailure.message}; ask the user to use Refresh status on the device",
                observedAttachment.details,
            )
        }
    }

    @Test fun attachmentRejectionNamesTheExecutorOnlyInAppAuthoredMessages() {
        val agentReason = "Worker did not confirm observing the Shizuku server"
        val localCheck =
            Worker("unconfirmed-server").apply {
                serverObservationReply = json("result" to json("observing" to false)).toString()
            }
        val remoteFailure =
            Worker("rejected-server").apply {
                serverObservationReply = json("error" to problem(Rejected("shizukuUnavailable", agentReason))).toString()
            }
        val appReason = "Executor did not confirm observing the Shizuku server"
        for ((worker, expectedReason) in mapOf(localCheck to appReason, remoteFailure to agentReason)) {
            val fixture = Fixture()
            fixture.connection.start()
            fixture.binding.drain()
            fixture.binding.calls
                .single()
                .onServiceConnected(fixture.component, worker.binder)
            val failure = requireNotNull(fixture.connection.readManagementFailure())
            assertEquals(R.string.management_shizuku_unavailable, failure.messageResource)
            assertEquals(
                "Executor attachment rejected: $expectedReason; ask the user to use Refresh status on the device",
                failure.details,
            )
            val rejected = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
            assertEquals("workerUnavailable", rejected.code)
            assertEquals("Worker attachment rejected: $agentReason; ask the user to use Refresh status on the device", rejected.message)
        }
    }

    @Test fun failedExistingWorkerHandoffCannotBeBypassedByStatusObservation() {
        for (failure in failedShizukuHandoffs()) {
            val failures = mutableListOf<String>()
            val observation =
                ExistingWorkerObservation(
                    failure.binding,
                    Executor { error("A rejected Shizuku handoff dispatched Worker operations") },
                    { _, _ -> error("A rejected Shizuku handoff published management state") },
                    { _, observedFailure -> failures.add(requireNotNull(observedFailure.details)) },
                    {},
                )
            observation.queryExistingWorker()
            observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), failure.worker.binder)
            assertFalse(observation.connected)
            observation.readStatus()
            assertEquals(1, failures.size)
            assertTrue(failure.worker.connectionCalls.all { it == "observeShizukuServer" })
            assertEquals(0, failure.worker.recoveryCalls)
            assertEquals(listOf(observation), failure.binding.unbound)
            observation.close()
            assertEquals(listOf(observation), failure.binding.unbound)
        }
    }

    @Test fun pendingBindNotifiesOnceOutsideTheConnectionLockWithoutAnotherBind() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.binding.drain()
        assertEquals("Executor is connecting; retry in a few seconds", fixture.connection.readManagementFailure()?.details)
        val notAttached = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
        assertEquals("Worker is connecting; retry in a few seconds", notAttached.message)
        var notifications = 0
        fixture.changed = {
            assertFalse(Thread.holdsLock(fixture.connection))
            notifications++
        }
        fixture.connection.bind()
        fixture.binding.drain()
        assertEquals(1, notifications)
        assertEquals(1, fixture.binding.calls.size)
    }

    @Test fun initialBindingRetriesOnceThirtyFiveSecondsAfterTheActualRequestWithoutStatusPolling() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.now = 100000L
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
        fixture.runTimersAt(134999L)
        assertEquals(1, fixture.binding.calls.size)
        fixture.runTimersAt(135000L)
        assertEquals(2, fixture.binding.calls.size)
        fixture.runTimersAt(205000L)
        assertEquals(2, fixture.binding.calls.size)
        fixture.assertUnavailable(
            agent = "Worker binding timed out after one automatic retry; ask the user to use Refresh status on the device",
            management = "Executor binding timed out after one automatic retry; ask the user to use Refresh status on the device",
        )
    }

    @Test fun staleBindingCallbacksCannotAttachAfterTheTimeoutRetry() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.binding.drain()
        val firstAttempt = fixture.binding.calls.single()
        fixture.runTimersAt(35000L)
        firstAttempt.onServiceConnected(fixture.component, Worker("late").binder)
        assertFalse(fixture.connection.isAttachedWorkerAlive())
        fixture.connect(Worker("retry"))
        fixture.runTimersAt(70000L)
        assertEquals("retry", requireNotNull(fixture.connection.readAttachedWorker()).workerId)
        assertEquals(2, fixture.binding.calls.size)
    }

    @Test fun successfulAndDetachedBindingsDoNotRunTheirTimeoutRetry() {
        val attached = Fixture()
        attached.start(Worker("ready"))
        attached.runTimersAt(35000L)
        assertEquals(1, attached.binding.calls.size)

        val detached = Fixture()
        detached.connection.start()
        detached.binding.drain()
        detached.connection.detach()
        detached.runTimersAt(35000L)
        assertEquals(1, detached.binding.calls.size)
    }

    @Test fun manualRefreshReplacesOnlyItsOwnBindingTimer() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.binding.drain()
        fixture.now = 6000L
        fixture.connection.bind()
        fixture.binding.drain()
        assertEquals(2, fixture.binding.calls.size)
        fixture.runTimersAt(35000L)
        assertEquals(2, fixture.binding.calls.size)
        fixture.runTimersAt(41000L)
        assertEquals(3, fixture.binding.calls.size)
        fixture.runTimersAt(76000L)
        assertEquals(3, fixture.binding.calls.size)
    }

    @Test fun failedBindingRequestDoesNotAutomaticallyRepeat() {
        val fixture = Fixture()
        fixture.binding.existingVersion = -1
        fixture.binding.bindFailure = IllegalStateException("Bind request failed")
        fixture.connection.start()
        fixture.binding.drain()
        fixture.runTimersAt(35000L)
        assertEquals(1, fixture.binding.calls.size)
        assertEquals("Bind request failed", fixture.unavailableAgentMessage())
    }

    @Test fun everyEligibleUnexpectedDeathQueuesOneBindAndNeverReplaysARequest() {
        val fixture = Fixture()
        var worker = Worker("first")
        var attempt = fixture.start(worker)
        repeat(3) { index ->
            worker.reply = json("result" to outcome("click"))
            fixture.connection.call(json("method" to "click"))
            fixture.now += if (index == 0) 5001 else 60001
            worker.die()
            attempt.onServiceDisconnected(fixture.component)
            attempt.onServiceDisconnected(fixture.component)
            assertEquals(index + 1, fixture.binding.calls.size)
            fixture.binding.drain()
            assertEquals(index + 2, fixture.binding.calls.size)
            assertEquals(1, worker.calls)
            worker = Worker("recovered-$index")
            val oldAttempt = attempt
            attempt = fixture.connect(worker)
            assertEquals(0, worker.calls)
            oldAttempt.onServiceDisconnected(fixture.component)
            assertTrue(fixture.connection.isAttachedWorkerAlive())
        }
    }

    @Test fun shortLivedWorkerAndFailedBindingDoNotLoop() {
        for (lifetime in listOf(0L, 5000L)) {
            val fixture = Fixture()
            val worker = Worker("short")
            val attempt = fixture.start(worker)
            fixture.now = lifetime
            worker.die()
            attempt.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            assertEquals(1, fixture.binding.calls.size)
            fixture.assertUnavailable(
                agent = "Worker disconnected; ask the user to use Refresh status on the device",
                management = "Executor disconnected; ask the user to use Refresh status on the device",
            )
        }
        val fixture = Fixture()
        val worker = Worker("mature")
        val attempt = fixture.start(worker)
        fixture.now = 5001
        fixture.binding.failure = Rejected("shizukuUnavailable", "Start Shizuku")
        worker.die()
        attempt.onServiceDisconnected(fixture.component)
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
        assertEquals("Start Shizuku", fixture.connection.readManagementFailure()?.details)
        assertTrue(fixture.binding.queued.isEmpty())
    }

    @Test fun explicitStopAndForceDoNotRebindButANewWorkersDeathStillDoes() {
        for (force in listOf(false, true)) {
            for (disconnectDuringDestroy in listOf(false, true)) {
                val fixture = Fixture()
                val worker = Worker("old")
                val oldAttempt = fixture.start(worker)
                fixture.now = 10000
                if (disconnectDuringDestroy) worker.duringDestroy = { oldAttempt.onServiceDisconnected(fixture.component) }
                val action = if (force) ExecutorExitAction.FORCE else ExecutorExitAction.STOP_IDLE
                fixture.workerManagement.requestExit("old", action)
                fixture.assertUnavailable(
                    agent = "Worker stopped on the device; ask the user to use Refresh status on the device",
                    management = "Executor stopped on the device; ask the user to use Refresh status on the device",
                )
                assertNull(fixture.connection.readManagementFailure())
                oldAttempt.onServiceDisconnected(fixture.component)
                assertNull(fixture.connection.readManagementFailure())
                fixture.binding.drain()
                assertEquals(1, fixture.binding.calls.size)
                assertFalse(fixture.connection.isAttachedWorkerAlive())
                fixture.connection.bind()
                fixture.binding.drain()
                val fresh = Worker("fresh")
                val freshAttempt = fixture.connect(fresh)
                val sessionError = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
                assertFalse(sessionError.message.contains("exited unexpectedly"))
                oldAttempt.onServiceDisconnected(fixture.component)
                fixture.now += 5001
                fresh.die()
                freshAttempt.onServiceDisconnected(fixture.component)
                fixture.binding.drain()
                assertEquals(3, fixture.binding.calls.size)
            }
        }
    }

    @Test fun rejectedStopDoesNotMarkTheWorkerAsExpectedToExitAndDetachPreventsRecovery() {
        val fixture = Fixture()
        val worker = Worker("busy")
        val attempt = fixture.start(worker)
        fixture.now = 5001
        worker.prepareFailure = true
        fixture.workerManagement.requestExit("busy", ExecutorExitAction.STOP_IDLE)
        assertEquals(ExecutorExitState.BUSY, fixture.workerManagement.operation?.state)
        worker.die()
        attempt.onServiceDisconnected(fixture.component)
        assertEquals(1, fixture.binding.queued.size)
        fixture.connection.detach()
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
        assertNull(fixture.connection.readAttachedWorker())
    }

    @Test fun oldStopConfirmationPreservesANewerExplicitBindingsFailure() {
        for (bindFails in listOf(false, true)) {
            val fixture = Fixture()
            val old = Worker("old")
            val initial = fixture.start(old)
            fixture.now = 5001
            old.duringPrepareStop = {
                old.die()
                initial.onServiceDisconnected(fixture.component)
                if (bindFails) {
                    fixture.binding.existingVersion = -1
                    fixture.binding.bindFailure = IllegalStateException("New worker binding failed")
                }
                fixture.connection.bind()
                fixture.binding.drain()
                assertEquals(2, fixture.binding.calls.size)
            }

            fixture.workerManagement.requestExit("old", ExecutorExitAction.STOP_IDLE)

            if (bindFails) {
                assertEquals("New worker binding failed", fixture.unavailableAgentMessage())
                fixture.binding.bindFailure = null
                fixture.connection.bind()
                fixture.binding.drain()
            } else {
                assertEquals("Worker is connecting; retry in a few seconds", fixture.unavailableAgentMessage())
            }
            fixture.connect(Worker("replacement"))
            val first = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
            assertFalse(first.message.contains("exited unexpectedly"))
            assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
        }
    }

    @Test fun aNewGatewayAttachmentPublishesTheReplacementAfterThePreviousWorkerStopped() {
        val fixture = Fixture()
        val original = Worker("old")
        fixture.start(original)
        fixture.workerManagement.requestExit("old", ExecutorExitAction.FORCE)
        assertEquals(ExecutorExitState.STOPPED, fixture.workerManagement.operation?.state)
        fixture.connection.bind()
        fixture.binding.drain()
        fixture.connect(Worker("replacement"))
        assertEquals("replacement", fixture.connection.readAttachedWorker()?.workerId)
        assertEquals("replacement", fixture.workerManagement.attachedWorker?.workerId)
        assertNull(fixture.workerManagement.operation)
    }

    @Test fun observedDeathConfirmsTheExitWithoutDispatchingAnotherExitRequest() {
        val fixture = Fixture()
        val worker = Worker("old")
        val attempt = fixture.start(worker)
        worker.die()
        assertEquals(ExecutorExitState.STOPPED, fixture.workerManagement.operation?.state)
        assertNull(fixture.workerManagement.attachedWorker)
        assertEquals(0, worker.prepareCalls)
        assertEquals(0, worker.destroyCalls)
        attempt.onServiceDisconnected(fixture.component)
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
    }

    @Test fun stopAndForceEachDispatchOnlyTheirOwnExitEntry() {
        val stopped = Fixture()
        val stopWorker = Worker("stopped")
        stopped.start(stopWorker)
        stopped.workerManagement.requestExit("stopped", ExecutorExitAction.STOP_IDLE)
        assertEquals(1, stopWorker.prepareCalls)
        assertEquals(0, stopWorker.destroyCalls)

        val forced = Fixture()
        val forceWorker = Worker("forced")
        forced.start(forceWorker)
        forced.workerManagement.requestExit("forced", ExecutorExitAction.FORCE)
        assertEquals(0, forceWorker.prepareCalls)
        assertEquals(1, forceWorker.destroyCalls)
    }

    @Test fun aPendingExitDoesNotDispatchASecondActionAndABusyResultAllowsANewExplicitRequest() {
        val fixture = Fixture()
        val worker = Worker("overlap")
        val attempt = fixture.start(worker)
        fixture.now = 10000
        worker.prepareFailure = true
        worker.duringPrepareStop = { fixture.workerManagement.requestExit("overlap", ExecutorExitAction.FORCE) }
        fixture.workerManagement.requestExit("overlap", ExecutorExitAction.STOP_IDLE)
        assertEquals(ExecutorExitState.BUSY, fixture.workerManagement.operation?.state)
        assertEquals(1, worker.prepareCalls)
        assertEquals(0, worker.destroyCalls)
        fixture.workerManagement.requestExit("overlap", ExecutorExitAction.FORCE)
        assertEquals(1, worker.destroyCalls)
        attempt.onServiceDisconnected(fixture.component)
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
        assertFalse(fixture.connection.isAttachedWorkerAlive())
    }

    @Test fun existingWorkerObservationUnbindsBeforeRecoveryAndNeverStartsAWorker() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val observations = mutableListOf<WorkerStatus?>()
        val worker = Worker("existing")
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { operations.add(it) },
                { _, status ->
                    observations.add(status)
                    emptyList()
                },
                { _, failure -> error(failure) },
                {},
            )
        binding.mainExecutor.execute(observation::queryExistingWorker)
        assertEquals(0, binding.peekCalls)
        binding.drain()
        assertEquals(1, binding.peekCalls)
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        assertEquals(listOf(observation), binding.unbound)
        assertSame(binding.shizukuServerBinder, worker.observedServer)
        assertEquals(listOf("observeShizukuServer"), worker.connectionCalls)
        assertEquals(0, worker.recoveryCalls)
        operations.removeFirst().run()
        binding.drain()
        operations.removeFirst().run()
        binding.drain()
        assertEquals("existing", observations.single()?.workerId)
        assertEquals(1, worker.recoveryCalls)
        assertEquals(listOf("observeShizukuServer", "status", "recoverTaskVisibility"), worker.connectionCalls)

        observation.readStatus()
        operations.removeFirst().run()
        binding.drain()
        operations.removeFirst().run()
        binding.drain()
        assertEquals(1, worker.recoveryCalls)
        assertEquals(2, observations.size)
        observation.close()
        assertEquals(listOf(observation), binding.unbound)
    }

    @Test fun missingAndClosedExistingQueriesDoNotCreateOrRecoverWorkers() {
        val binding = Binding().apply { existingVersion = -1 }
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
            )
        val observations = mutableListOf<WorkerStatus?>()
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { error("No Worker operation should have been dispatched") },
                { _, status ->
                    observations.add(status)
                    emptyList()
                },
                { _, failure -> error(failure) },
                {},
                workerManagement = management,
            )
        observation.queryExistingWorker()
        assertTrue(management.executorNotRunning)
        assertEquals(listOf<WorkerStatus?>(null), observations)
        assertEquals(1, binding.peekCalls)
        assertEquals(listOf(observation), binding.unbound)
        observation.close()
        val late = Worker("late")
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), late.binder)
        assertEquals(0, late.recoveryCalls)
        assertEquals(listOf(observation), binding.unbound)
    }

    @Test fun aSuccessfulLocalReadPublishedAfterObservedDeathCannotReattachOrNotifyAgain() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor(Runnable::run),
                forceRequests = Executor(Runnable::run),
                notifyExit = notifications::add,
            )
        val worker = Worker("old-local", version = "earlier-release")
        var publications = 0
        val observation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor { operations.add(it) },
                received = { _, _ ->
                    publications++
                    emptyList()
                },
                failed = { _, failure -> error(failure) },
                completed = {},
                workerManagement = management,
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        operations.removeFirst().run()
        binding.drain()
        observation.readStatus()
        operations.removeFirst().run()
        management.requestExit("old-local", ExecutorExitAction.FORCE)
        assertEquals(1, notifications.size)
        binding.drain()
        assertEquals(1, publications)
        assertEquals(1, notifications.size)
        assertEquals("AndroidCtl executor stopped", notifications.single().title)
        assertEquals(ExecutorExitOrigin.REQUESTED, management.operation?.origin)
        assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
        assertNull(management.attachedWorker)
        observation.close()
    }

    @Test fun aSuccessfulOldLocalReadCannotReplaceTheNewWorkersAttachmentOrPendingExit() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val exitRequests = ArrayDeque<Runnable>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                stopRequests = Executor { exitRequests.add(it) },
            )
        val original = Worker("old-local", version = "earlier-release")
        var publications = 0
        val observation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor { operations.add(it) },
                received = { _, _ ->
                    publications++
                    emptyList()
                },
                failed = { _, failure -> error(failure) },
                completed = {},
                workerManagement = management,
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), original.binder)
        operations.removeFirst().run()
        binding.drain()
        val replacement = Worker("new-local")
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        management.requestExit("new-local", ExecutorExitAction.STOP_IDLE)
        val expectedOperation = management.operation
        observation.readStatus()
        operations.removeFirst().run()
        binding.drain()
        assertEquals(1, publications)
        assertEquals("new-local", management.attachedWorker?.workerId)
        assertSame(expectedOperation, management.operation)
        assertEquals(ExecutorExitState.REQUESTED, management.operation?.state)
        exitRequests.removeFirst().run()
        observation.close()
    }

    @Test fun aFirstDiscoveryCanAttachTheNewWorkerAfterThePreviousWorkerDiedDuringItsRead() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
            )
        val original = Worker("old-local")
        management.acceptBoundWorker(
            original.executor,
            readWorkerObservation(original.executor),
        ) { dispatchWorkerExit(original.executor, it) }
        val replacement = Worker("new-local", version = "earlier-release")
        var publications = 0
        val observation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor { operations.add(it) },
                received = { _, _ ->
                    publications++
                    emptyList()
                },
                failed = { _, failure -> error(failure) },
                completed = {},
                workerManagement = management,
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), replacement.binder)
        operations.removeFirst().run()
        original.die()
        binding.drain()
        assertEquals(1, publications)
        assertEquals("new-local", management.attachedWorker?.workerId)
        assertNull(management.operation)
        observation.close()
    }

    @Test fun reopeningManagementWithAnUnreadableWorkerClearsCurrentFactsButKeepsTheLastSuccessfulExitFacts() {
        val binding = Binding()
        val notifications = mutableListOf<ControllerNotificationContent>()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
                notifyExit = notifications::add,
            )
        val worker = Worker("reopened-management")
        val firstObservation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor(Runnable::run),
                received = { _, _ -> emptyList() },
                failed = { _, failure -> error(failure) },
                completed = {},
                workerManagement = management,
            )
        firstObservation.queryExistingWorker()
        firstObservation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        binding.drain()
        assertFalse(requiresExecutorStopConfirmation(checkNotNull(management.attachedWorker?.status)))
        firstObservation.close()

        val failures = mutableListOf<String>()
        val reopenedObservation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor(Runnable::run),
                received = { _, _ -> error("An unreadable Worker must not publish a successful status") },
                failed = { _, failure -> failures.add(requireNotNull(failure.details)) },
                completed = {},
                workerManagement = management,
            )
        worker.statusFailure = RemoteException()
        reopenedObservation.queryExistingWorker()
        reopenedObservation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        binding.drain()

        assertEquals(1, failures.size)
        assertEquals("reopened-management", management.attachedWorker?.workerId)
        assertNull(management.attachedWorker?.status)
        assertFalse(management.executorNotRunning)
        assertTrue(requiresExecutorStopConfirmation(management.attachedWorker?.status))
        val strings = managementTestStrings()
        val notification =
            controllerNotificationContent(
                executor = management.attachedWorker,
                stoppedSession = null,
                taskReturnMessages = emptyList(),
                getString = strings,
                executorNotRunning = management.executorNotRunning,
            )
        assertEquals(strings(R.string.controller_unavailable), notification.text)

        worker.die()
        // The last successful observation was known empty; clearing that history would emit an unknown-app reminder.
        assertTrue(notifications.isEmpty())
        reopenedObservation.close()
    }

    @Test fun aLateFailedReadFromReopenedManagementCannotClearAnotherWorkersCurrentStatus() {
        val binding = Binding()
        val management =
            WorkerManagement(
                getString = managementTestStrings(),
                scheduleTimeout = { _, _ -> },
            )
        val original = Worker("previous-management-worker")
        val firstObservation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor(Runnable::run),
                received = { _, _ -> emptyList() },
                failed = { _, failure -> error(failure) },
                completed = {},
                workerManagement = management,
            )
        firstObservation.queryExistingWorker()
        firstObservation.onServiceConnected(ComponentName("androidctl", "WorkerService"), original.binder)
        binding.drain()
        firstObservation.close()

        val failures = mutableListOf<String>()
        val reopenedObservation =
            ExistingWorkerObservation(
                binding = binding,
                operations = Executor(Runnable::run),
                received = { _, _ -> error("An unreadable Worker must not publish a successful status") },
                failed = { _, failure -> failures.add(requireNotNull(failure.details)) },
                completed = {},
                workerManagement = management,
            )
        original.statusFailure = RemoteException()
        reopenedObservation.queryExistingWorker()
        reopenedObservation.onServiceConnected(ComponentName("androidctl", "WorkerService"), original.binder)
        val replacement = Worker("current-management-worker")
        management.acceptBoundWorker(
            replacement.executor,
            readWorkerObservation(replacement.executor),
        ) { dispatchWorkerExit(replacement.executor, it) }
        val current = checkNotNull(management.attachedWorker)
        binding.drain()

        assertEquals(1, failures.size)
        assertEquals(current, management.attachedWorker)
        assertEquals("current-management-worker", management.attachedWorker?.workerId)
        assertFalse(management.executorNotRunning)
        reopenedObservation.close()
    }

    @Test fun existingWorkerAcknowledgementFollowsSuccessfulManagementPublication() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val worker = Worker("existing")
        var published = false
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { operations.add(it) },
                { _, _ ->
                    published = true
                    listOf(17L)
                },
                { _, failure -> error(failure) },
                {},
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        operations.removeFirst().run()
        assertFalse(published)
        assertTrue(worker.acknowledgedTerminals.isEmpty())
        binding.drain()
        assertTrue(published)
        assertTrue(worker.acknowledgedTerminals.isEmpty())
        operations.removeFirst().run()
        binding.drain()
        assertEquals("existing", worker.acknowledgedWorkerId)
        assertEquals(listOf(17L), worker.acknowledgedTerminals)
        observation.close()
    }

    @Test fun staleWorkerCannotReceiveATerminalAcknowledgement() {
        val fixture = Fixture()
        val worker = Worker("current")
        fixture.start(worker)
        val failure =
            assertThrows(Rejected::class.java) {
                fixture.connection.acknowledgeTaskReturnTerminal("old-worker", 17)
            }
        assertEquals("staleWorker", failure.code)
        assertTrue(worker.acknowledgedTerminals.isEmpty())
        fixture.connection.acknowledgeTaskReturnTerminal("current", 17)
        assertEquals(listOf(17L), worker.acknowledgedTerminals)
    }

    @Test fun closingAnExistingObservationDropsAReadThatAlreadyReturned() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val worker = Worker("existing")
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { operations.add(it) },
                { _, _ -> error("An old Activity observation published state") },
                { _, failure -> error(failure) },
                {},
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        operations.removeFirst().run()
        observation.close()
        binding.drain()
        assertTrue(operations.isEmpty())
        assertTrue(worker.acknowledgedTerminals.isEmpty())
        assertEquals(listOf(observation), binding.unbound)
    }

    @Test fun closingAnObservationBeforeItsDeferredGatewayHandoffDoesNotBind() {
        val binding = Binding()
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { error("A closed Gateway handoff dispatched Worker operations") },
                { _, _ -> error("A closed Gateway handoff published management state") },
                { _, failure -> error(failure) },
                {},
            )
        binding.mainExecutor.execute(observation::queryExistingWorker)
        observation.close()
        binding.drain()
        assertEquals(0, binding.peekCalls)
        assertTrue(binding.calls.isEmpty())
        assertTrue(binding.unbound.isEmpty())
    }

    @Test fun aDeferredGatewayHandoffReportsQueryFailureAndRemovesItsBinding() {
        val binding = Binding().apply { peekFailure = IllegalStateException("Existing Worker query failed") }
        val failures = mutableListOf<String>()
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { error("A failed Gateway handoff dispatched Worker operations") },
                { _, _ -> error("A failed Gateway handoff published management state") },
                { _, failure -> failures.add(requireNotNull(failure.details)) },
                {},
            )
        binding.mainExecutor.execute(observation::queryExistingWorker)
        binding.drain()
        assertEquals(listOf("Existing Worker query failed"), failures)
        assertEquals(1, binding.peekCalls)
        assertEquals(listOf(observation), binding.unbound)
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), Worker("late").binder)
        assertEquals(listOf(observation), binding.unbound)
    }

    @Test fun existingObservationKeepsRejectingAnUntrustedUid() {
        val rejectedWorkers =
            listOf(
                Worker("root-mode", uid = 0),
            )
        for (worker in rejectedWorkers) {
            val binding = Binding()
            val operations = ArrayDeque<Runnable>()
            val failures = mutableListOf<String>()
            val observation =
                ExistingWorkerObservation(
                    binding,
                    Executor { operations.add(it) },
                    { _, _ -> error("An unverified worker published management state") },
                    { _, failure -> failures.add(requireNotNull(failure.details)) },
                    {},
                )
            observation.queryExistingWorker()
            observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
            operations.removeFirst().run()
            binding.drain()
            observation.readStatus()
            operations.removeFirst().run()
            binding.drain()
            assertEquals(2, failures.size)
            assertTrue(failures.all { it == "Executor release or identity differs; stop the old executor first" })
            assertEquals(0, worker.recoveryCalls)
            assertTrue(worker.acknowledgedTerminals.isEmpty())
            observation.close()
        }
    }

    @Test fun anOlderReleaseCanBeObservedAndStoppedWithoutRecoveringOrAcknowledgingIt() {
        for (action in ExecutorExitAction.entries) {
            val worker = Worker("old-release", version = "earlier-release")
            val binding = Binding()
            val operations = ArrayDeque<Runnable>()
            val management =
                WorkerManagement(
                    getString = managementTestStrings(),
                    scheduleTimeout = { _, _ -> },
                    stopRequests = Executor(Runnable::run),
                    forceRequests = Executor(Runnable::run),
                )
            val observations = mutableListOf<WorkerStatus?>()
            val observation =
                ExistingWorkerObservation(
                    binding = binding,
                    operations = Executor { operations.add(it) },
                    received = { _, status ->
                        observations.add(status)
                        emptyList()
                    },
                    failed = { _, failure -> error(failure) },
                    completed = {},
                    workerManagement = management,
                )
            observation.queryExistingWorker()
            observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
            operations.removeFirst().run()
            binding.drain()
            assertEquals(listOf<WorkerStatus?>(null), observations)
            assertEquals("old-release", management.attachedWorker?.workerId)
            assertEquals("earlier-release", management.attachedWorker?.version)
            management.requestExit("old-release", action)
            assertEquals(ExecutorExitState.STOPPED, management.operation?.state)
            assertEquals(0, worker.recoveryCalls)
            assertTrue(worker.acknowledgedTerminals.isEmpty())
            assertEquals(if (action == ExecutorExitAction.STOP_IDLE) 1 else 0, worker.prepareCalls)
            assertEquals(if (action == ExecutorExitAction.FORCE) 1 else 0, worker.destroyCalls)
            observation.close()
        }
    }

    @Test fun failedManagementPublicationDoesNotAcknowledgeTheTerminal() {
        val binding = Binding()
        val operations = ArrayDeque<Runnable>()
        val failures = mutableListOf<String>()
        val worker = Worker("existing")
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { operations.add(it) },
                { _, _ -> error("Terminal notification could not be published") },
                { _, failure -> failures.add(requireNotNull(failure.details)) },
                {},
            )
        observation.queryExistingWorker()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), worker.binder)
        operations.removeFirst().run()
        binding.drain()
        assertEquals(listOf("Terminal notification could not be published"), failures)
        assertTrue(operations.isEmpty())
        assertTrue(worker.acknowledgedTerminals.isEmpty())
        observation.close()
    }

    @Test fun closingAnExistingQueryDropsItsLateBinderWithoutAnotherUnbind() {
        val binding = Binding()
        val observation =
            ExistingWorkerObservation(
                binding,
                Executor { error("Closed observation dispatched work") },
                { _, _ -> error("Closed observation published state") },
                { _, failure -> error(failure) },
                {},
            )
        observation.queryExistingWorker()
        observation.close()
        observation.onServiceConnected(ComponentName("androidctl", "WorkerService"), Worker("late").binder)
        assertEquals(listOf(observation), binding.unbound)
    }

    @Test fun eitherNeedsSessionShapeReceivesOneRecoveryNoticeWithoutAnEmptyReasonPrefix() {
        for (resultShape in listOf(false, true)) {
            val fixture = Fixture()
            val worker = Worker("old")
            val attempt = fixture.start(worker)
            fixture.now = 5001
            worker.die()
            attempt.onServiceDisconnected(fixture.component)
            assertEquals("workerUnavailable", assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.code)
            fixture.binding.drain()
            val fresh = Worker("fresh")
            if (resultShape) {
                fresh.reply =
                    json(
                        "result" to
                            outcome(
                                "snapshot",
                                Outcome.NOT_SENT,
                            ).put("error", problem(Rejected("sessionRequired", "No current session"))),
                    )
            }
            fixture.connect(fresh)

            fun call(): String =
                if (resultShape) {
                    val result = fixture.connection.call(json())
                    assertEquals(
                        result.text("reason").contains("exited unexpectedly"),
                        result.getJSONObject("error").getString("message").contains("exited unexpectedly"),
                    )
                    result.text("reason")
                } else {
                    assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message
                }
            val notice = call()
            assertTrue(notice.contains("exited unexpectedly"))
            assertFalse(notice.startsWith("; "))
            assertFalse(call().contains("exited unexpectedly"))
            assertEquals(2, fresh.calls)
        }
    }

    @Test fun automaticConnectionsNeedMoreThanSixtySecondsEvenAfterTheirNoticeIsCleared() {
        for ((lifetime, expectedBinds) in listOf(5001L to 2, 60000L to 2, 60001L to 3)) {
            for (openSession in listOf(false, true)) {
                val fixture = Fixture()
                val first = Worker("first")
                val initial = fixture.start(first)
                fixture.now = 5001
                first.die()
                initial.onServiceDisconnected(fixture.component)
                fixture.binding.drain()
                val recovered = Worker("recovered")
                val attempt = fixture.connect(recovered)
                if (openSession) {
                    recovered.reply = json("result" to outcome("session open"))
                    fixture.connection.call(json("method" to "session.open"))
                } else {
                    val notice = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
                    assertTrue(notice.message.contains("exited unexpectedly"))
                }
                fixture.now += lifetime
                recovered.die()
                attempt.onServiceDisconnected(fixture.component)
                fixture.binding.drain()
                assertEquals(expectedBinds, fixture.binding.calls.size)
                if (expectedBinds == 2) {
                    fixture.assertUnavailable(
                        agent =
                            "Worker exited again within 60 seconds of an automatic reconnection; " +
                                "it will not reconnect automatically; ask the user to use Refresh status on the device",
                        management =
                            "Executor exited again within 60 seconds of an automatic reconnection; " +
                                "it will not reconnect automatically; ask the user to use Refresh status on the device",
                    )
                }
            }
        }
    }

    @Test fun manualAndReadyConnectionsRegainAutomaticRecoveryAfterAShortAutomaticWorkersDeath() {
        for (ready in listOf(false, true)) {
            val fixture = Fixture()
            val first = Worker("first")
            val initial = fixture.start(first)
            fixture.now = 5001
            first.die()
            initial.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            val recovered = Worker("recovered")
            val recovery = fixture.connect(recovered)
            fixture.now += 30000
            recovered.die()
            recovery.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            assertEquals(2, fixture.binding.calls.size)
            if (ready) fixture.binding.ready() else fixture.connection.bind()
            fixture.binding.drain()
            val manual = Worker("manual")
            val attempt = fixture.connect(manual)
            fixture.now += 5001
            manual.die()
            attempt.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            assertEquals(4, fixture.binding.calls.size)
        }
    }

    @Test fun manualOrReadyEventsShareAQueuedAutomaticBindAndRestoreItsRecoveryEligibility() {
        for (ready in listOf(false, true)) {
            for (manualFirst in listOf(false, true)) {
                val fixture = Fixture()
                val first = Worker("first")
                val initial = fixture.start(first)

                fun manualBind() {
                    if (ready) fixture.binding.ready() else fixture.connection.bind()
                }
                fixture.now = 5001
                if (manualFirst) manualBind()
                first.die()
                initial.onServiceDisconnected(fixture.component)
                if (!manualFirst) {
                    fixture.binding.drain()
                    fixture.now += 2000
                    manualBind()
                }
                fixture.binding.drain()
                assertEquals(2, fixture.binding.calls.size)
                fixture.now = 10002
                assertTrue(fixture.unavailableAgentMessage().contains("timed out"))
                val manual = Worker("manual")
                val attempt = fixture.connect(manual)
                fixture.now += 5001
                manual.die()
                attempt.onServiceDisconnected(fixture.component)
                fixture.binding.drain()
                assertEquals(3, fixture.binding.calls.size)
            }
        }
    }

    @Test fun connectingRequestsSuggestRetryBeforeTheBindingTimeout() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.binding.drain()
        val initial = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
        assertEquals("workerUnavailable", initial.code)
        assertTrue(initial.message.contains("retry in a few seconds"))
        assertFalse(initial.message.contains("Refresh"))
        fixture.now = 5001
        fixture.assertUnavailable(
            agent = "Worker binding timed out; one automatic retry is scheduled 35 seconds after the binding request",
            management = "Executor binding timed out; one automatic retry is scheduled 35 seconds after the binding request",
        )
        val first = Worker("first")
        val attempt = fixture.connect(first)
        fixture.now += 5001
        first.die()
        attempt.onServiceDisconnected(fixture.component)
        val queued = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
        assertTrue(queued.message.contains("retry in a few seconds"))
        assertFalse(queued.message.contains("Refresh"))
        fixture.binding.drain()
        assertTrue(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("retry in a few seconds"))
    }

    @Test fun failedAutomaticBindingPreservesTheInvalidationNoticeForAManualOrReadyConnection() {
        for (ready in listOf(false, true)) {
            val fixture = Fixture()
            val first = Worker("first")
            val initial = fixture.start(first)
            fixture.now = 5001
            first.die()
            fixture.binding.failure = Rejected("shizukuUnavailable", "Start Shizuku")
            initial.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            assertEquals("Start Shizuku", fixture.connection.readManagementFailure()?.details)
            fixture.binding.failure = null
            if (ready) fixture.binding.ready() else fixture.connection.bind()
            fixture.binding.drain()
            fixture.connect(Worker("manual"))
            val firstError = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
            assertTrue(firstError.message.contains("old sessions, work displays and their tasks are invalidated"))
            assertFalse(firstError.message.contains("automatically"))
            assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
        }
    }

    @Test fun manualRefreshBeforeTheDisconnectCallbackPreservesTheInvalidationNotice() {
        val fixture = Fixture()
        val first = Worker("first")
        val initial = fixture.start(first)
        first.die()
        fixture.connection.bind()
        fixture.binding.drain()
        fixture.connect(Worker("manual"))
        initial.onServiceDisconnected(fixture.component)
        val notice = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
        assertTrue(notice.message.contains("old sessions, work displays and their tasks are invalidated"))
        assertFalse(notice.message.contains("automatically"))
    }

    @Test fun stoppingARecoveredWorkerClearsItsOldNotice() {
        val fixture = Fixture()
        val first = Worker("first")
        val initial = fixture.start(first)
        fixture.now = 5001
        first.die()
        initial.onServiceDisconnected(fixture.component)
        fixture.binding.drain()
        fixture.connect(Worker("recovered"))
        fixture.workerManagement.requestExit("recovered", ExecutorExitAction.STOP_IDLE)
        fixture.connection.bind()
        fixture.binding.drain()
        fixture.connect(Worker("manual"))
        assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
    }

    @Test fun onlySuccessfulOpenAndTakeoverClearThePendingNotice() {
        val cases =
            listOf(
                Triple("session.open", Outcome.DONE, false),
                Triple("session.takeover", Outcome.DONE, false),
                Triple("session.open", Outcome.NOT_SENT, true),
                Triple("session.takeover", Outcome.FAILED, true),
                Triple("session.open", Outcome.UNKNOWN, true),
                Triple("snapshot", Outcome.DONE, true),
            )
        for ((method, state, expectNotice) in cases) {
            val fixture = Fixture()
            val first = Worker("first")
            val initial = fixture.start(first)
            fixture.now = 5001
            first.die()
            initial.onServiceDisconnected(fixture.component)
            fixture.binding.drain()
            val recovered = Worker("recovered")
            fixture.connect(recovered)
            val needsSession = recovered.reply
            recovered.reply = json("result" to outcome(method.replace('.', ' '), state))
            fixture.connection.call(json("method" to method))
            recovered.reply = needsSession
            assertEquals(
                expectNotice,
                assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"),
            )
        }
    }

    @Test fun oldInflightRepliesCannotConsumeANewConnectionsNotice() {
        for (replyKind in listOf("error", "resultError", "session.open", "session.takeover")) {
            val fixture = Fixture()
            val first = Worker("first")
            val initial = fixture.start(first)
            val replacement = Worker("replacement")
            first.reply =
                when (replyKind) {
                    "error" -> first.reply
                    "resultError" ->
                        json(
                            "result" to
                                outcome("snapshot", Outcome.NOT_SENT)
                                    .put("error", problem(Rejected("sessionRequired", "No current session"))),
                        )
                    else -> json("result" to outcome(replyKind.replace('.', ' ')))
                }
            first.duringCall = {
                fixture.now = 5001
                first.die()
                initial.onServiceDisconnected(fixture.component)
                fixture.binding.drain()
                fixture.connect(replacement)
            }
            val request = json("method" to replyKind)
            if (replyKind == "error") {
                assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(request) }.message.contains("exited unexpectedly"))
            } else {
                assertFalse(
                    fixture.connection
                        .call(request)
                        .toString()
                        .contains("exited unexpectedly"),
                )
            }
            assertTrue(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
            assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
        }
    }
}
