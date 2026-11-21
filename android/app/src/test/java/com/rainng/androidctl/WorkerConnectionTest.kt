package com.rainng.androidctl

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        override val mainExecutor = Executor { queued.add(it) }

        override fun requireAvailable(forBinding: Boolean) {
            failure?.let { throw it }
        }

        override fun start(ready: () -> Unit) {
            this.ready = ready
            ready()
        }

        override fun bind(connection: ServiceConnection) {
            calls.add(connection)
            bindFailure?.let { throw it }
        }

        override fun unbind(connection: ServiceConnection) = Unit

        override fun stop(connection: ServiceConnection?) = Unit

        fun drain() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    private class Worker(
        id: String,
    ) {
        var alive = true
        var calls = 0
        var prepareFailure = false
        var duringPrepareStop: () -> Unit = {}
        var duringCall: () -> Unit = {}
        var duringDestroy: () -> Unit = {}
        var reply =
            json(
                "error" to problem(Rejected("sessionRequired", "No current session; run session open --display main|virtual explicitly")),
            )
        private val observers = mutableListOf<IBinder.DeathRecipient>()
        private val status =
            json(
                "version" to BuildConfig.VERSION_NAME,
                "uid" to 2000,
                "workerId" to id,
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
                        null
                    }
                    "unlinkToDeath" -> observers.remove(args!![0] as IBinder.DeathRecipient)
                    else -> error("Unexpected Binder call: ${method.name}")
                }
            } as IBinder
        val executor: IExecutor =
            Proxy.newProxyInstance(IExecutor::class.java.classLoader, arrayOf(IExecutor::class.java)) { _, method, _ ->
                when (method.name) {
                    "asBinder" -> binder
                    "status", "reconcile" -> json("result" to status).toString()
                    "prepareStop" -> {
                        val response =
                            if (prepareFailure) {
                                json("error" to problem(Rejected("busy", "Active work must finish")))
                            } else {
                                json("result" to status)
                            }
                        duringPrepareStop()
                        response.toString()
                    }
                    "call" -> {
                        calls++
                        val response = reply.toString()
                        duringCall()
                        response
                    }
                    "destroy" -> {
                        die()
                        duringDestroy()
                        null
                    }
                    else -> error("Unexpected worker call: ${method.name}")
                }
            } as IExecutor

        fun die() {
            alive = false
            observers.toList().forEach { it.binderDied() }
        }
    }

    private class Fixture {
        var now = 0L
        val binding = Binding()
        var changed: () -> Unit = {}

        private data class Scheduled(
            val deadline: Long,
            val action: () -> Unit,
        )

        private val scheduled = mutableListOf<Scheduled>()
        val connection =
            WorkerConnection(binding, { emptyList() }, {}, { changed() }, { now }) { delayMs, action ->
                scheduled.add(Scheduled(now + delayMs, action))
            }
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
    }

    @Test fun pendingBindNotifiesOnceOutsideTheConnectionLockWithoutAnotherBind() {
        val fixture = Fixture()
        fixture.connection.start()
        fixture.binding.drain()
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
        assertTrue(requireNotNull(fixture.connection.readFailure()).contains("after one automatic retry"))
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
        fixture.binding.bindFailure = IllegalStateException("Bind request failed")
        fixture.connection.start()
        fixture.binding.drain()
        fixture.runTimersAt(35000L)
        assertEquals(1, fixture.binding.calls.size)
        assertEquals("Bind request failed", fixture.connection.readFailure())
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
            assertTrue(requireNotNull(fixture.connection.readFailure()).contains("disconnected"))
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
        assertEquals("Start Shizuku", fixture.connection.readFailure())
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
                if (force) fixture.connection.forceExecutor("old") else fixture.connection.stopExecutor()
                val stopped = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
                assertEquals("workerUnavailable", stopped.code)
                assertTrue(stopped.message.contains("stopped on the device"))
                oldAttempt.onServiceDisconnected(fixture.component)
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
        assertEquals("busy", assertThrows(Rejected::class.java) { fixture.connection.stopExecutor() }.code)
        worker.die()
        attempt.onServiceDisconnected(fixture.component)
        assertEquals(1, fixture.binding.queued.size)
        fixture.connection.detach()
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
        assertNull(fixture.connection.readAttachedWorker())
    }

    @Test fun oldStopConfirmationPreservesANewerBindingsFailureAndRecoveryNotice() {
        for (bindFails in listOf(false, true)) {
            val fixture = Fixture()
            val old = Worker("old")
            val initial = fixture.start(old)
            fixture.now = 5001
            old.duringPrepareStop = {
                old.die()
                initial.onServiceDisconnected(fixture.component)
                if (bindFails) fixture.binding.bindFailure = IllegalStateException("New worker binding failed")
                fixture.binding.drain()
                assertEquals(2, fixture.binding.calls.size)
            }

            fixture.connection.stopExecutor()

            if (bindFails) {
                assertEquals("New worker binding failed", fixture.connection.readFailure())
                fixture.binding.bindFailure = null
                fixture.connection.bind()
                fixture.binding.drain()
            } else {
                assertEquals("Worker is connecting; retry in a few seconds", fixture.connection.readFailure())
            }
            fixture.connect(Worker("replacement"))
            val first = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
            assertTrue(first.message.contains("old sessions, work displays and their tasks are invalidated"))
            assertFalse(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("exited unexpectedly"))
        }
    }

    @Test fun forceCanConfirmAnAlreadyDeadTargetWithoutStartingItAgain() {
        val fixture = Fixture()
        val worker = Worker("old")
        val attempt = fixture.start(worker)
        fixture.now = 5001
        worker.die()
        fixture.connection.forceExecutor("old")
        attempt.onServiceDisconnected(fixture.component)
        fixture.binding.drain()
        assertEquals(1, fixture.binding.calls.size)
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
                    val error = assertThrows(Rejected::class.java) { fixture.connection.call(json()) }
                    assertEquals("workerUnavailable", error.code)
                    assertTrue(error.message.contains("within 60 seconds"))
                    assertTrue(error.message.contains("Refresh status"))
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
                assertTrue(requireNotNull(fixture.connection.readFailure()).contains("timed out"))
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
        assertTrue(assertThrows(Rejected::class.java) { fixture.connection.call(json()) }.message.contains("timed out"))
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
            assertEquals("Start Shizuku", fixture.connection.readFailure())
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
        fixture.connection.stopExecutor()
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
