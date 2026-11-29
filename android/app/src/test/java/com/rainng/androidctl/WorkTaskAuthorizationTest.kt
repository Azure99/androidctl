package com.rainng.androidctl

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class WorkTaskAuthorizationTest {
    @Test fun anUnconfirmedReborrowKeepsTheTasksOriginalCreatedOrPulledInOrigin() {
        for (origin in listOf("created", "pulledIn")) {
            val platform = WorkTaskFixture()
            val task = WorkTaskFixture.task(12, 0)
            platform.tasks = if (origin == "pulledIn") listOf(task) else emptyList()
            val controller = platform.controller()
            try {
                platform.tasks = listOf(task.copy(displayId = 7))
                controller.readTasksAndProtectMain(WorkTaskFixture.run("snapshot"))
                platform.tasks = listOf(task)
                controller.readStatusAndProtectMain().toJson()
                platform.afterMove = { error("Task move reply lost") }
                val run = WorkTaskFixture.run("open", json("package" to "example.app"))
                val error =
                    assertThrows(IllegalStateException::class.java) {
                        controller.prepareOpen(run, checkNotNull(task.topActivityInfo))
                    }
                val receipt = run.failure(error)
                val action = receipt.getJSONObject("data").getJSONObject("taskAction")
                assertEquals(Outcome.UNKNOWN, receipt.getString("result"))
                assertEquals(origin, action.getString("origin"))
                assertEquals("user", action.getString("handledAs"))
                assertTrue(action.getBoolean("reborrowed"))
                assertEquals(listOf("move:12:7"), platform.operations)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun aBorrowWithoutANewObservationPublishesTheCachedTreeAsBeforeTheAction() {
        val sessions = Sessions({ 0L }) {}
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, sessions, "worker")
        val previous = sampledTree(7).apply { getJSONObject("target").put("displayId", 7) }
        backend.snapshots.install(SnapshotAssembly(previous, emptyMap()), null)
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller(withCurrentLease = sessions::withCurrentLease)
        lease.taskController = controller
        val run = UiRun("open", lease, json("package" to "example.app"), UiBudget(5000) { 0 })
        platform.afterMove = {
            assertEquals(7L, run.beforeSequence)
            assertEquals(
                previous.getJSONArray("windows").toString(),
                checkNotNull(run.beforeWindowIdentity).getJSONArray("windows").toString(),
            )
            error("Task move reply lost")
        }
        try {
            backend.rememberDispatchBaseline(run)
            val error = assertThrows(IllegalStateException::class.java) { controller.prepareOpen(run, checkNotNull(task.topActivityInfo)) }
            UiPublication(backend, sessions, VisualInput(backend)).finish(run, run.failure(error), null)
            val receipt = run.response()
            val data = receipt.getJSONObject("data")
            assertEquals(Outcome.UNKNOWN, receipt.getString("result"))
            assertTrue(data.getBoolean("snapshotCached"))
            assertTrue(data.getBoolean("snapshotBeforeAction"))
            assertEquals(7, data.getInt("snapshotSequence"))
            assertEquals("borrow", data.getJSONObject("taskAction").getString("kind"))
        } finally {
            backend.snapshots.close(null)
            controller.close()
        }
    }

    @Test fun releaseOrRevocationDuringPlatformPreflightPreventsBorrowAndExpectedMoveRegistration() {
        for (revoke in listOf(false, true)) {
            val sessions = Sessions({ 0L }) {}
            val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
            val platform = WorkTaskFixture()
            val task = WorkTaskFixture.task(12, 0)
            platform.tasks = listOf(task)
            val controller = platform.controller(withCurrentLease = sessions::withCurrentLease)
            val run = UiRun("open", lease, json("package" to "example.app"), UiBudget(5000) { 0 })
            platform.beforeMoveCommit = {
                if (revoke) sessions.revoke(lease.owner.pairing) else sessions.releaseLocal(lease.id)
            }
            try {
                val error = assertThrows(Rejected::class.java) { controller.prepareOpen(run, checkNotNull(task.topActivityInfo)) }
                assertEquals(if (revoke) "revoked" else "sessionChanged", error.code)
                assertFalse(run.dispatchStarted)
                assertTrue(platform.operations.isEmpty())
                // This real external arrival must not acknowledge a product move
                // that the expired authorization never sent.
                platform.tasks = listOf(task.copy(displayId = 7))
                platform.taskEvents.add(TaskDisplayChange(task.taskId, 7))
                val external =
                    controller
                        .readStatusAndProtectMain()
                        .toJson()
                        .getJSONArray("taskResults")
                        .getJSONObject(0)
                assertEquals("pulledIn", external.getString("origin"))
            } finally {
                controller.close()
            }
        }
    }

    @Test fun expiryDuringPlatformPreflightDoesNotRegisterOrSendABorrow() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        var instant = 0L
        val run = WorkTaskFixture.run("open", json("package" to "example.app"), now = { instant })
        platform.beforeMoveCommit = { instant = 5000 }
        try {
            val error = assertThrows(Rejected::class.java) { controller.prepareOpen(run, checkNotNull(task.topActivityInfo)) }
            assertEquals("timeout", error.code)
            assertFalse(run.dispatchStarted)
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun localReleaseCannotCrossAnAlreadyCommittedBorrowMutation() {
        val sessions = Sessions({ 0L }) {}
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller(withCurrentLease = sessions::withCurrentLease)
        val moved = CountDownLatch(1)
        val finishMove = CountDownLatch(1)
        val releasing = CountDownLatch(1)
        platform.afterMove = {
            moved.countDown()
            check(finishMove.await(5, TimeUnit.SECONDS))
        }
        val caller = Executors.newFixedThreadPool(2)
        val run = UiRun("open", lease, json("package" to "example.app"), UiBudget(5000) { 0 })
        try {
            val borrowing = caller.submit { controller.prepareOpen(run, checkNotNull(task.topActivityInfo)) }
            assertTrue(moved.await(5, TimeUnit.SECONDS))
            val release =
                caller.submit {
                    releasing.countDown()
                    sessions.releaseLocal(lease.id)
                }
            assertTrue(releasing.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { release.get(100, TimeUnit.MILLISECONDS) }
            finishMove.countDown()
            borrowing.get(5, TimeUnit.SECONDS)
            release.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("move:12:7"), platform.operations)
            assertTrue(run.dispatchStarted)
            assertEquals(
                "borrow",
                run
                    .failure(Rejected("sessionChanged", "Session released"))
                    .getJSONObject("data")
                    .getJSONObject("taskAction")
                    .getString("kind"),
            )
        } finally {
            finishMove.countDown()
            caller.shutdownNow()
            controller.close()
        }
    }
}
