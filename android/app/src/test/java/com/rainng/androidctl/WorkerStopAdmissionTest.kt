package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WorkerStopAdmissionTest {
    @Test fun aCommandRegisteredAfterTheFastCheckRejectsStopWithoutStartingExit() {
        StopFixture().use { fixture ->
            val checkedJobs = CountDownLatch(1)
            val reserveExit = CountDownLatch(1)
            val caller = Executors.newSingleThreadExecutor()
            val stopping =
                caller.submit<Long> {
                    fixture.stop(
                        prepareFileStop = { action ->
                            fixture.fileJobs.prepareStop {
                                checkedJobs.countDown()
                                check(reserveExit.await(WAIT_SECONDS, TimeUnit.SECONDS))
                                action()
                            }
                        },
                    )
                }
            try {
                assertTrue(checkedJobs.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val (_, command) = fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false)
                reserveExit.countDown()
                val failure = assertThrows(ExecutionException::class.java) { stopping.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                assertEquals("busy", (failure.cause as Rejected).code)
                assertTrue(fixture.events.isEmpty())
                assertTrue(fixture.cleanup.isEmpty())
                fixture.clock.advanceTo(RECEIVED_AT_MS + EXIT_MS)
                assertEquals(0, fixture.terminations.get())
                fixture.sessions.requireCurrent(fixture.lease)
                fixture.sessions.finished(command)
                val (_, nextCommand) = fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false)
                fixture.sessions.finished(nextCommand)
                assertFalse(fixture.sessions.stopped)
            } finally {
                reserveExit.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun aStopReservationRejectsANewCommandBeforeIrreversibleExitStarts() {
        StopFixture().use { fixture ->
            val exitStarted = CountDownLatch(1)
            val finishReceipt = CountDownLatch(1)
            fixture.onEvent = { name, _ ->
                if (name == "exitReceived") {
                    exitStarted.countDown()
                    check(finishReceipt.await(WAIT_SECONDS, TimeUnit.SECONDS))
                }
            }
            val caller = Executors.newSingleThreadExecutor()
            val stopping = caller.submit<Long> { fixture.stop() }
            try {
                assertTrue(exitStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertEquals(
                    "stopping",
                    assertThrows(Rejected::class.java) { fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false) }.code,
                )
                finishReceipt.countDown()
                assertEquals(RECEIVED_AT_MS + EXIT_MS, stopping.get(WAIT_SECONDS, TimeUnit.SECONDS).toLong())
                val received = fixture.events.single { it.name == "exitReceived" }.data
                assertEquals(RECEIVED_AT_MS, received.getLong("receivedAtElapsedMs"))
                assertEquals(RECEIVED_AT_MS + EXIT_MS, received.getLong("deadlineElapsedMs"))
                fixture.cleanup.single().run()
                assertEquals(1, fixture.terminations.get())
                assertTrue(fixture.sessions.stopped)
            } finally {
                finishReceipt.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun anActiveCommandIsRefusedWithoutWaitingForAJobRegistry() {
        StopFixture().use { fixture ->
            val (_, command) = fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false)
            val holdingRegistry = CountDownLatch(1)
            val releaseRegistry = CountDownLatch(1)
            val callers = Executors.newFixedThreadPool(2)
            val registry =
                callers.submit {
                    fixture.shellJobs.prepareStop {
                        holdingRegistry.countDown()
                        check(releaseRegistry.await(PLATFORM_WAIT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            try {
                assertTrue(holdingRegistry.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val stopping = callers.submit<Long> { fixture.stop() }
                val failure = assertThrows(ExecutionException::class.java) { stopping.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                assertEquals("busy", (failure.cause as Rejected).code)
                assertFalse(registry.isDone)
                assertTrue(fixture.events.isEmpty())
                assertSame(fixture.lease, fixture.sessions.activeLease())
            } finally {
                fixture.sessions.finished(command)
                releaseRegistry.countDown()
                registry.get(WAIT_SECONDS, TimeUnit.SECONDS)
                callers.shutdownNow()
            }
        }
    }

    @Test fun refusalByEitherRealJobGuardLeavesSessionAdmissionOpen() {
        for (kind in listOf(ResourceKind.SHELL, ResourceKind.FILE)) {
            StopFixture().use { fixture ->
                val registry = if (kind == ResourceKind.SHELL) fixture.shellJobs else fixture.fileJobs
                registry.start(ActiveJob()) {}
                assertEquals("busy", assertThrows(Rejected::class.java) { fixture.stop() }.code)
                assertTrue(fixture.events.isEmpty())
                assertTrue(fixture.cleanup.isEmpty())
                val (_, command) = fixture.sessions.acquireUi(WorkTaskFixture.owner, changing = false)
                fixture.sessions.finished(command)
            }
        }
    }

    private class ActiveJob : Job {
        override val id = "active-job"
        override val owner = WorkTaskFixture.owner
        override val ended = false

        override fun cancel() = Unit
    }

    private class StopFixture : AutoCloseable {
        val clock = TaskReturnFixture().also { it.now = RECEIVED_AT_MS }
        private val returnClock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val lease = sessions.openForTest(WorkTaskFixture.owner)
        val shellJobs = JobTable<Job>("Job", "Shell jobs are still active")
        val fileJobs = JobTable<Job>("Transfer", "File jobs are still active")
        val events = CopyOnWriteArrayList<TaskReturnEventRecord>()
        val cleanup = CopyOnWriteArrayList<Runnable>()
        val terminations = AtomicInteger()
        var onEvent: (String, JSONObject) -> Unit = { _, _ -> }
        private val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        private val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        private val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        private val exit =
            WorkerExit(
                ui,
                { name, data ->
                    events.add(TaskReturnEventRecord(name, data))
                    onEvent(name, data)
                },
                { terminations.incrementAndGet() },
                sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor(cleanup::add),
            )

        fun stop(prepareFileStop: (action: () -> Unit) -> Unit = fileJobs::prepareStop): Long =
            requestIdleWorkerExit(
                sessions = sessions,
                receivedAt = clock.now,
                prepareShellStop = shellJobs::prepareStop,
                prepareFileStop = prepareFileStop,
                requestExit = exit::request,
            )

        override fun close() {
            clock.shutdownNow()
            returnClock.shutdownNow()
        }
    }

    private companion object {
        const val RECEIVED_AT_MS = 1000L
        const val EXIT_MS = 3000L
        const val WAIT_SECONDS = 5L
        const val PLATFORM_WAIT_SECONDS = 10L
    }
}
