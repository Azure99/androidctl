package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WorkerExitTerminalResidualTest {
    @Test fun aDelayedReceiptJournalKeepsCapturedResidualsAndRejectsConfirmationAfterTheDeadline() {
        TerminalResidualExitFixture().use { fixture ->
            val first = WorkTaskFixture.task(12, 0, packageName = "first.app")
            val second = WorkTaskFixture.task(13, 0, packageName = "second.app")
            fixture.tasks.tasks = listOf(first, second)
            fixture.terminal(fixture.borrow(7, listOf(first, second)))
            val secondRead = CountDownLatch(1)
            val finishRead = CountDownLatch(1)
            val deliveredFirst = CountDownLatch(1)
            fixture.tasks.returnError = null
            fixture.beforeUnhide = { operation ->
                if (operation == TaskReturnOperation.RECOVERY) deliveredFirst.countDown()
            }
            fixture.tasks.readTasks = {
                val secondUnhidden = fixture.tasks.operations.contains("unhide:13:UNCHANGED")
                if (secondUnhidden) {
                    secondRead.countDown()
                    check(finishRead.await(WAIT_SECONDS, TimeUnit.SECONDS))
                }
                fixture.tasks.tasks
            }
            val receiptJournal = CountDownLatch(1)
            val finishJournal = CountDownLatch(1)
            fixture.onEvent = { name, _ ->
                if (name == "exitReceived") {
                    receiptJournal.countDown()
                    check(finishJournal.await(PLATFORM_WAIT_SECONDS, TimeUnit.SECONDS))
                }
            }
            val caller = Executors.newFixedThreadPool(2)
            val recovering = caller.submit { fixture.returns.recoverVisibility(fixture.now.get() + EXIT_MS) }
            val timer = TaskReturnFixture().also { it.now = fixture.now.get() }
            val terminations = AtomicInteger()
            val ui = fixture.ui()
            val cleanup = Executors.newSingleThreadExecutor()
            val exit =
                WorkerExit(
                    ui = ui,
                    event = fixture::record,
                    terminate = { terminations.incrementAndGet() },
                    invalidateSessionForExit = { null },
                    now = fixture.now::get,
                    deadlineTimer = timer,
                    cleanup = cleanup,
                    deadlineResults = Executor { it.run() },
                )
            try {
                assertTrue(deliveredFirst.await(WAIT_SECONDS, TimeUnit.SECONDS))
                assertTrue(secondRead.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val requesting = caller.submit<Long> { exit.request(WorkerExitReason.FORCE) }
                assertTrue(receiptJournal.await(WAIT_SECONDS, TimeUnit.SECONDS))
                val deadline =
                    fixture.events
                        .single { it.name == "exitReceived" }
                        .data
                        .getLong("deadlineElapsedMs")
                fixture.now.set(deadline)
                finishRead.countDown()
                recovering.get(WAIT_SECONDS, TimeUnit.SECONDS)
                timer.advanceTo(deadline)
                assertEquals(1, terminations.get())
                val results =
                    fixture.events
                        .single { it.name == "exitDeadlineReached" }
                        .data
                        .getJSONArray("taskResults")
                assertEquals(1, results.length())
                val pending = results.objects().single { it.getInt("taskId") == second.taskId }
                assertFalse(pending.getBoolean("returnConfirmed"))
                val after = fixture.controllers.single().publishedTaskResults()
                assertTrue(after.single { it.fact.taskId == first.taskId }.returnConfirmed)
                assertFalse(after.single { it.fact.taskId == second.taskId }.returnConfirmed)
                assertFalse(pending.getBoolean("returnConfirmed"))
                finishJournal.countDown()
                assertEquals(deadline, requesting.get(WAIT_SECONDS, TimeUnit.SECONDS).toLong())
            } finally {
                finishRead.countDown()
                finishJournal.countDown()
                caller.shutdownNow()
                timer.shutdownNow()
                cleanup.shutdownNow()
            }
        }
    }

    @Test fun systemServiceDeathRecordsEachTerminalResidualWithoutCallingTheDeadTaskService() {
        TerminalResidualExitFixture().use { fixture ->
            val task = WorkTaskFixture.task(12, 0)
            fixture.tasks.tasks = listOf(task)
            fixture.terminal(fixture.borrow(7, listOf(task)))
            val beforeExit = fixture.tasks.operations.toList()
            val timer = TaskReturnFixture().also { it.now = fixture.now.get() }
            var terminated = false
            val exit =
                WorkerExit(
                    ui = fixture.ui(),
                    event = fixture::record,
                    terminate = { terminated = true },
                    invalidateSessionForExit = { null },
                    now = fixture.now::get,
                    deadlineTimer = timer,
                    cleanup = Executor { it.run() },
                )
            exit.request(WorkerExitReason.SYSTEM_SERVICE_DIED)
            assertTrue(terminated)
            assertEquals(beforeExit, fixture.tasks.operations)
            val results =
                fixture.events
                    .single { it.name == "exitCleanupEnded" }
                    .data
                    .getJSONArray("taskResults")
            assertEquals(1, results.length())
            val result = results.getJSONObject(0)
            assertEquals(task.taskId, result.getInt("taskId"))
            assertFalse(result.getBoolean("returnConfirmed"))
            assertEquals("workerFailure", result.getJSONObject("returnError").getString("code"))
            timer.shutdownNow()
        }
    }

    private companion object {
        const val EXIT_MS = 3000L
        const val BEFORE_CAP_MS = 1000L
        const val WAIT_SECONDS = 5L
        const val PLATFORM_WAIT_SECONDS = 10L
    }
}
