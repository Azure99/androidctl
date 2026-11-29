package com.rainng.androidctl

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionExpiryTest {
    @Test fun authorizationEndAttemptsReturnOnceAndRetainsTheFailedController() {
        for (reason in listOf("expiry", "release", "revoke")) {
            var instant = 0L
            lateinit var backend: UiBackend
            val sessions =
                Sessions(
                    now = { instant },
                    cleanupFailure = { backend.cleanupFailure },
                    rejectPendingTaskReturns = { backend.taskReturns.throwIfReturnPending() },
                    clearLeaseUi = { backend.clear(it) },
                )
            val owner = WorkTaskFixture.owner
            val executor = Executors.newSingleThreadExecutor()
            val context =
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            backend = UiBackend(context, sessions, "worker", executor, acquireTaskReturnPower = { TaskReturnPowerFixture() })
            val platform = WorkTaskFixture()
            platform.tasks = listOf(WorkTaskFixture.task(12, 0))
            val controller = platform.controller()
            controller.prepareOpen(
                WorkTaskFixture.run("open", json("package" to "example.app")),
                checkNotNull(platform.tasks.single().topActivityInfo),
            )
            platform.returnError = SecurityException("Task movement refused")
            sessions.openForTest(owner, idleMs = 1000, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).taskController = controller
            when (reason) {
                "expiry" -> {
                    instant = 1000
                    sessions.expire()
                }
                "release" -> sessions.releaseLocal(sessions.localStatus().getLong("leaseId"))
                else -> sessions.revoke(owner.pairing)
            }
            executor.submit {}.get(5, TimeUnit.SECONDS)
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(sessions.localStatus().isNull("target"))
            assertFalse(backend.cleanupStatus().complete)
            val status = backend.workDisplayStatus()
            val retained = status.getJSONArray("workDisplays").getJSONObject(0)
            assertEquals("eventDriven", status.getJSONObject("mainProtection").getString("mode"))
            assertEquals(status.getJSONObject("mainProtection").toString(), retained.getJSONObject("mainProtection").toString())
            assertTrue(retained.getBoolean("authorizationEnded"))
            assertTrue(retained.getJSONArray("taskResults").objects().any { !it.getBoolean("returnConfirmed") })
            assertTrue(checkNotNull(backend.cleanupFailure).contains("pending return"))
            val nextOwner = owner.copy(pairing = "next-pair", name = "next-task")
            assertEquals("taskReturnPending", assertThrows(Rejected::class.java) { sessions.prepareChange(nextOwner) }.code)
            if (reason == "expiry") {
                val rejected = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
                assertTrue(rejected.message.contains("Task return incomplete"))
                assertFalse(rejected.message.contains("Task record pending"))
            }
            assertEquals(1, platform.operations.count { it == "hide:12" })
            controller.close()
            backend.taskReturns.releaseReturnPowerAndStop(backend.taskReturns.stopReturnsAndListExitCycles())
        }
    }

    @Test fun anExpiredSessionReportsTheCompletedFirstReturnInsteadOfPending() {
        var instant = 0L
        lateinit var backend: UiBackend
        val sessions = Sessions({ instant }, { backend.cleanupFailure }) { backend.clear(it) }
        val executor = Executors.newSingleThreadExecutor()
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        backend = UiBackend(context, sessions, "worker", executor, acquireTaskReturnPower = { TaskReturnPowerFixture() })
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
        val owner = WorkTaskFixture.owner
        sessions.openForTest(owner, idleMs = 1000, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).taskController = controller
        instant = 1000
        sessions.expire()
        executor.submit {}.get(5, TimeUnit.SECONDS)
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(backend.cleanupStatus().complete)
        val rejected = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
        assertTrue(rejected.message.contains("Task return completed"))
        assertFalse(rejected.message.contains("Task record pending"))
    }
}
