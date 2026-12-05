package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.IBinder
import android.os.RemoteException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class WorkerProcessLifetimeTest {
    @Test fun serverDeathReturnsTasksThroughTheExistingExitPath() {
        val fixture = Fixture()
        val server = ShizukuServerFixture()
        fixture.lifetime.observeShizukuServer(server.binder)
        fixture.lifetime.requireObservedShizukuServer()

        server.die()
        assertEquals(
            "stopping",
            assertThrows(Rejected::class.java) { fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false) }.code,
        )
        fixture.cleanup.single().run()

        assertEquals(
            "SHIZUKU_DIED",
            fixture.events
                .single { it.name == "exitReceived" }
                .data
                .getString("reason"),
        )
        assertEquals(
            0,
            fixture.platform.tasks
                .single()
                .displayId,
        )
        assertTrue(
            fixture.controller
                .publishedTaskResults()
                .single()
                .returnConfirmed,
        )
        assertTrue(fixture.controller.isTaskTrackingStopped)
        assertEquals(1, fixture.terminations)
        assertFalse(fixture.events.any { it.name == "exitSystemServiceUnavailable" })
    }

    @Test fun aMissingOrAlreadyDeadServerCannotCompleteTheHandoff() {
        val fixture = Fixture()
        assertEquals("shizukuUnavailable", assertThrows(Rejected::class.java) { fixture.lifetime.requireObservedShizukuServer() }.code)
        val server = ShizukuServerFixture()
        server.die()

        val rejected = assertThrows(Rejected::class.java) { fixture.lifetime.observeShizukuServer(server.binder) }
        assertEquals("shizukuUnavailable", rejected.code)
        assertEquals("shizukuUnavailable", assertThrows(Rejected::class.java) { fixture.lifetime.requireObservedShizukuServer() }.code)
        assertEquals(
            "SHIZUKU_DIED",
            fixture.events
                .single { it.name == "exitReceived" }
                .data
                .getString("reason"),
        )
        assertEquals(1, fixture.cleanup.size)
        fixture.cleanup.single().run()
    }

    @Test fun deathDuringRegistrationRejectsTheHandoffWithoutStartingAnotherCleanup() {
        val fixture = Fixture()
        val server = ShizukuServerFixture()
        server.duringLink = server::die

        assertEquals(
            "shizukuUnavailable",
            assertThrows(Rejected::class.java) { fixture.lifetime.observeShizukuServer(server.binder) }.code,
        )
        assertEquals(1, fixture.cleanup.size)
        assertEquals(1, fixture.events.count { it.name == "exitReceived" })
        fixture.cleanup.single().run()
    }

    @Test fun repeatedHandoffKeepsTheSameServerAndLaterExitRequestsKeepItsDeadline() {
        val fixture = Fixture()
        val server = ShizukuServerFixture()
        fixture.lifetime.observeShizukuServer(server.binder)
        fixture.lifetime.observeShizukuServer(server.binder)
        assertEquals(1, server.links.get())
        val replacement = ShizukuServerFixture()
        assertEquals(
            "workerUnavailable",
            assertThrows(Rejected::class.java) { fixture.lifetime.observeShizukuServer(replacement.binder) }.code,
        )
        assertEquals(0, replacement.links.get())

        fixture.clock.now = 1000
        server.die()
        fixture.clock.now = 2000
        assertEquals(4000L, fixture.exit.request(WorkerExitReason.FORCE))
        assertEquals(4000L, fixture.exit.request(WorkerExitReason.STOP_IDLE))
        assertEquals(4000L, fixture.exit.request(WorkerExitReason.VM_SHUTDOWN))
        assertEquals(1, fixture.events.count { it.name == "exitReceived" })
        assertEquals(1, fixture.cleanup.size)
        fixture.cleanup.single().run()
    }

    private class Fixture {
        val clock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val platform = WorkTaskFixture()
        val events = mutableListOf<RecordedEvent>()
        val cleanup = mutableListOf<Runnable>()
        var terminations = 0
        val controller: WorkTaskController
        val exit: WorkerExit
        val lifetime: WorkerProcessLifetime

        init {
            val context =
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            val user = WorkTaskFixture.task(12, 0)
            platform.tasks = listOf(user)
            controller = platform.controller(now = { clock.now })
            val handler = checkNotNull(user.topActivityInfo)
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to handler.packageName)), handler)
            val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
            lease.taskController = controller
            val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, TaskReturnFixture())
            val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
            exit =
                WorkerExit(
                    ui,
                    { name, data -> events.add(RecordedEvent(name, data)) },
                    { terminations++ },
                    sessions::invalidateSessionAndStopForExit,
                    now = { clock.now },
                    deadlineTimer = clock,
                    cleanup = Executor { cleanup.add(it) },
                    deadlineResults = Executor { it.run() },
                )
            lifetime =
                WorkerProcessLifetime({ reason, receivedAt ->
                    val deadline = exit.request(reason, receivedAt)
                    sessions.rejectFurtherWorkForExit()
                    deadline
                }, { clock.now })
        }
    }

    private data class RecordedEvent(
        val name: String,
        val data: JSONObject,
    )
}

internal class ShizukuServerFixture {
    @Volatile private var alive = true
    private val recipients = CopyOnWriteArrayList<IBinder.DeathRecipient>()
    val links = AtomicInteger()
    var duringLink: () -> Unit = {}
    val binder: IBinder =
        Proxy.newProxyInstance(IBinder::class.java.classLoader, arrayOf(IBinder::class.java)) { proxy, method, arguments ->
            when (method.name) {
                "linkToDeath" -> {
                    if (!alive) throw RemoteException("Shizuku server already died")
                    recipients.add(arguments!![0] as IBinder.DeathRecipient)
                    links.incrementAndGet()
                    duringLink()
                    null
                }
                "isBinderAlive", "pingBinder" -> alive
                "equals" -> proxy === arguments!![0]
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Fixture Shizuku server"
                else -> error("Unexpected server Binder call: ${method.name}")
            }
        } as IBinder

    fun die() {
        alive = false
        recipients.forEach { it.binderDied() }
    }
}
