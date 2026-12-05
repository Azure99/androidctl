package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkerExitTest {
    @Test fun theHardTerminationDoesNotWaitForTheLoggerHoldingExitReceived() {
        assertHardTerminationWithBlockedJournal(BlockedJournalStage.RECEIPT)
    }

    @Test fun theHardTerminationDoesNotWaitWhenTheWatchdogIsTheFirstResultWriter() {
        assertHardTerminationWithBlockedJournal(BlockedJournalStage.DEADLINE_RESULTS)
    }

    private fun assertHardTerminationWithBlockedJournal(stage: BlockedJournalStage) {
        val clock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val platform = WorkTaskFixture().apply { tasks = listOf(WorkTaskFixture.task(12, 7)) }
        val controller = platform.controller(now = { clock.now })
        controller.readStatusAndProtectMain()
        sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).taskController = controller
        val returnClock = TaskReturnFixture()
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        val journal = Any()
        val journalBlocked = CountDownLatch(1)
        val cleanupBlocked = CountDownLatch(1)
        val releaseJournal = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val recorderStarted = CountDownLatch(1)
        val cleanup = Executors.newSingleThreadExecutor()
        val recorder = Executors.newSingleThreadExecutor()
        val requester = Executors.newSingleThreadExecutor()
        val terminations =
            java.util.concurrent.atomic
                .AtomicInteger()
        val exit =
            WorkerExit(
                ui = ui,
                event = { name, _ ->
                    synchronized(journal) {
                        val blocksHere =
                            when (stage) {
                                BlockedJournalStage.RECEIPT -> name == "exitReceived"
                                BlockedJournalStage.DEADLINE_RESULTS -> name == "exitDeadlineReached"
                            }
                        if (blocksHere) {
                            journalBlocked.countDown()
                            check(releaseJournal.await(5, TimeUnit.SECONDS))
                        }
                    }
                },
                terminate = { terminations.incrementAndGet() },
                invalidateSessionForExit = { reason ->
                    if (stage == BlockedJournalStage.DEADLINE_RESULTS) {
                        cleanupBlocked.countDown()
                        check(releaseCleanup.await(5, TimeUnit.SECONDS))
                    }
                    sessions.invalidateSessionAndStopForExit(reason)
                },
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = cleanup,
                deadlineResults =
                    Executor { work ->
                        recorder.execute {
                            recorderStarted.countDown()
                            work.run()
                        }
                    },
            )
        val requesting = requester.submit<Long> { exit.request(WorkerExitReason.FORCE) }
        try {
            val deadline = 3000L
            if (stage == BlockedJournalStage.RECEIPT) {
                assertTrue(journalBlocked.await(5, TimeUnit.SECONDS))
            } else {
                assertTrue(cleanupBlocked.await(5, TimeUnit.SECONDS))
            }
            clock.advanceTo(deadline)
            assertTrue(recorderStarted.await(5, TimeUnit.SECONDS))
            if (stage == BlockedJournalStage.DEADLINE_RESULTS) assertTrue(journalBlocked.await(5, TimeUnit.SECONDS))
            assertEquals(0, terminations.get())
            clock.advanceTo(deadline + 100)
            assertEquals(1, terminations.get())
        } finally {
            releaseJournal.countDown()
            releaseCleanup.countDown()
            requesting.get(5, TimeUnit.SECONDS)
            cleanup.submit {}.get(5, TimeUnit.SECONDS)
            recorder.submit {}.get(5, TimeUnit.SECONDS)
            cleanup.shutdownNow()
            recorder.shutdownNow()
            requester.shutdownNow()
            returns.releaseReturnPowerAndStop(returns.stopReturnsAndListExitCycles())
            controller.stopTaskTrackingAndAwaitBeforeExit(clock.now + 100)
        }
    }

    private enum class BlockedJournalStage { RECEIPT, DEADLINE_RESULTS }

    @Test fun theHardDeadlineTerminatesEvenWhenFinalResultRecordingIsBlocked() {
        val clock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        val controller = platform.controller(now = { clock.now })
        controller.readStatusAndProtectMain()
        sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).taskController = controller
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, TaskReturnFixture())
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        val recording = CountDownLatch(1)
        val finishRecording = CountDownLatch(1)
        val cleanup = Executors.newSingleThreadExecutor()
        val terminations =
            java.util.concurrent.atomic
                .AtomicInteger()
        val records =
            java.util.concurrent.atomic
                .AtomicInteger()
        val exit =
            WorkerExit(
                ui = ui,
                event = { name, _ ->
                    if (name == "exitCleanupEnded" || name == "exitDeadlineReached") {
                        records.incrementAndGet()
                        recording.countDown()
                        check(finishRecording.await(5, TimeUnit.SECONDS))
                    }
                },
                terminate = { terminations.incrementAndGet() },
                invalidateSessionForExit = sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = cleanup,
            )
        try {
            val deadline = exit.request(WorkerExitReason.FORCE)
            assertTrue(recording.await(5, TimeUnit.SECONDS))
            clock.advanceTo(deadline)
            clock.advanceTo(deadline + 100)
            assertEquals(1, terminations.get())
            finishRecording.countDown()
            cleanup.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, terminations.get())
            assertEquals(1, records.get())
        } finally {
            finishRecording.countDown()
            cleanup.shutdownNow()
            controller.close()
        }
    }

    @Test fun theDeadlineKeepsCompletedTasksWhileALaterConfirmationReadIsStillBlocked() {
        val clock = TaskReturnFixture()
        val returnClock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val platform = WorkTaskFixture()
        val first = WorkTaskFixture.task(12, 0, packageName = "first.app")
        val second = WorkTaskFixture.task(13, 0, packageName = "second.app")
        platform.tasks = listOf(first, second)
        val events = ConcurrentLinkedQueue<RecordedEvent>()
        val recordEvent: (String, JSONObject) -> Unit = { name, data -> events.add(RecordedEvent(name, data)) }
        val controller =
            WorkTaskController(
                displayId = 7,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                now = { clock.now },
                event = recordEvent,
            )
        for (task in listOf(first, second)) {
            val handler = checkNotNull(task.topActivityInfo)
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to handler.packageName)), handler)
        }
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        var ordinaryCompletions = 0
        controller.enqueueCompletionAction { ordinaryCompletions++ }
        var terminated = false
        val exit =
            WorkerExit(
                ui = ui,
                event = recordEvent,
                terminate = { terminated = true },
                invalidateSessionForExit = sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor { },
                deadlineResults = Executor { it.run() },
            )
        val deadline = exit.request(WorkerExitReason.FORCE)
        val readingSecond = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        platform.readTasks = {
            val movedToMain = platform.tasks.single { it.taskId == second.taskId }.displayId == 0
            if (movedToMain) {
                readingSecond.countDown()
                check(releaseRead.await(5, TimeUnit.SECONDS)) { "The test did not release the second confirmation read" }
            }
            platform.tasks
        }
        val caller = Executors.newSingleThreadExecutor()
        val returning = caller.submit<TaskDisposition> { controller.returnAllExitPhases(deadline) {} }
        try {
            assertTrue(readingSecond.await(5, TimeUnit.SECONDS))
            val publishedBeforeDeadline = controller.publishedTaskResults()
            assertTrue(publishedBeforeDeadline.single { it.fact.taskId == first.taskId }.returnConfirmed)
            assertFalse(publishedBeforeDeadline.single { it.fact.taskId == second.taskId }.returnConfirmed)
            assertFalse(events.any { it.name == "exitCleanupEnded" || it.name == "exitDeadlineReached" })
            clock.advanceTo(deadline)
            assertTrue(terminated)
            assertFalse(returning.isDone)
            val result = events.single { it.name == "exitDeadlineReached" }.data.getJSONArray("taskResults")
            assertEquals(1, events.count { it.name == "exitCleanupEnded" || it.name == "exitDeadlineReached" })
            val taskResults = (0 until result.length()).map { result.getJSONObject(it) }
            val confirmed = taskResults.single { it.getInt("taskId") == first.taskId }
            val unconfirmed = taskResults.single { it.getInt("taskId") == second.taskId }
            assertTrue(confirmed.getBoolean("returnConfirmed"))
            assertEquals(0, confirmed.getInt("lastDisplayId"))
            assertEquals("callReturned", confirmed.getString("returnEvidence"))
            assertFalse(unconfirmed.getBoolean("returnConfirmed"))
            assertEquals(7, unconfirmed.getInt("lastDisplayId"))
            // The fake termination callback lets the JVM finish this read late;
            // those facts must not replace the deadline's published task list.
            releaseRead.countDown()
            val late = returning.get(5, TimeUnit.SECONDS)
            assertTrue(late.tasks.all { it.returnConfirmed })
            assertFalse(unconfirmed.getBoolean("returnConfirmed"))
            assertFalse(controller.publishedTaskResults().single { it.fact.taskId == second.taskId }.returnConfirmed)
            assertFalse(publishedBeforeDeadline.single { it.fact.taskId == second.taskId }.returnConfirmed)
            assertEquals(0, ordinaryCompletions)
            assertTrue(controller.isTaskTrackingStopped)
        } finally {
            releaseRead.countDown()
            returning.get(5, TimeUnit.SECONDS)
            caller.shutdownNow()
        }
    }

    @Test fun aQueuedCleanupCannotDelayTheSingleExitDeadlineOrResetItWithAnotherRequest() {
        val clock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val returnClock = TaskReturnFixture()
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, returnClock)
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        val queued = mutableListOf<Runnable>()
        val terminated = mutableListOf<Long>()
        val exit =
            WorkerExit(
                ui = ui,
                event = { _, _ -> },
                terminate = { terminated.add(clock.now) },
                invalidateSessionForExit = sessions::invalidateSessionAndStopForExit,
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor { queued.add(it) },
                deadlineResults = Executor { it.run() },
            )
        clock.now = 1000
        assertEquals(4000L, exit.request(WorkerExitReason.FORCE))
        clock.now = 2000
        assertEquals(4000L, exit.request(WorkerExitReason.FORCE))
        assertEquals(1, queued.size)
        clock.advanceTo(3999)
        assertTrue(terminated.isEmpty())
        clock.advanceTo(4000)
        assertEquals(listOf(4000L), terminated)
    }

    @Test fun stoppingIdleRefusesAnActiveCommandAndThenClosesResourceAdmission() {
        val sessions = Sessions({ 0L }) {}
        val lease = sessions.openForTest(WorkTaskFixture.owner)
        val resource = sessions.reserve(lease, ResourceKind.UI, changing = false)
        assertEquals("busy", assertThrows(Rejected::class.java) { sessions.reserveIdleExit() }.code)
        sessions.requireCurrent(lease)
        sessions.finished(resource)
        sessions.reserveIdleExit()
        assertEquals("stopping", assertThrows(Rejected::class.java) { sessions.acquireUi(lease.owner, changing = false) }.code)
    }

    @Test fun anErrorDuringUncaughtFailureCleanupIsRecordedBeforeTermination() {
        val clock = TaskReturnFixture()
        val sessions = Sessions({ clock.now }) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, TaskReturnFixture())
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        val events = mutableListOf<String>()
        val failure = NoClassDefFoundError("Fixture task service binding failed during cleanup")
        val exit =
            WorkerExit(
                ui,
                { name, data ->
                    events.add(name)
                    if (name == "exitCleanupFailed") assertEquals(problem(failure).toString(), data.getJSONObject("error").toString())
                },
                { events.add("terminated") },
                { throw failure },
                now = { clock.now },
                deadlineTimer = clock,
                cleanup = Executor { it.run() },
            )
        exit.request(WorkerExitReason.UNCAUGHT_ERROR)
        assertEquals(listOf("exitReceived", "exitCleanupFailed", "exitCleanupEnded", "terminated"), events)
    }

    private data class RecordedEvent(
        val name: String,
        val data: JSONObject,
    )
}
