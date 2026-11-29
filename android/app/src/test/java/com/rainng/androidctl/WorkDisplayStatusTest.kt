package com.rainng.androidctl

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkDisplayStatusTest {
    private val context =
        object : ContextWrapper(null) {
            override fun getPackageName(): String = "androidctl"
        }

    @Test fun activeAndRetainedProtectionUseOneScreenReadWithoutWaitingForTheUiExecutor() {
        val queued = mutableListOf<Runnable>()
        lateinit var backend: UiBackend
        val sessions = Sessions({ 0L }, { backend.cleanupFailure }) { backend.clear(it) }
        val clock = TaskReturnFixture(runImmediateTasks = false)
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> }, { clock.now }, clock)
        backend = UiBackend(context, sessions, "worker", Executor { queued.add(it) }, returnCoordinator = returns)
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        var reads = 0
        platform.afterRead = { reads++ }
        try {
            val active = backend.workDisplayStatus()
            assertEquals(1, reads)
            assertFalse(active.getJSONArray("workDisplays").getJSONObject(0).has("state"))
            assertEquals("eventDriven", active.getJSONObject("mainProtection").getString("mode"))
            assertEquals(
                active.getJSONObject("mainProtection").toString(),
                active
                    .getJSONArray("workDisplays")
                    .getJSONObject(0)
                    .getJSONObject("mainProtection")
                    .toString(),
            )
            sessions.releaseLocal(lease.id)
            assertEquals(1, queued.size)
            val retained = backend.workDisplayStatus()
            assertEquals(2, reads)
            assertTrue(retained.getJSONArray("workDisplays").getJSONObject(0).getBoolean("authorizationEnded"))
            assertEquals("returned", retained.getJSONArray("workDisplays").getJSONObject(0).getString("state"))
            assertEquals("eventDriven", retained.getJSONObject("mainProtection").getString("mode"))
            assertEquals(
                retained.getJSONObject("mainProtection").toString(),
                retained
                    .getJSONArray("workDisplays")
                    .getJSONObject(0)
                    .getJSONObject("mainProtection")
                    .toString(),
            )
        } finally {
            clock.advanceTo(0)
            while (queued.isNotEmpty()) queued.removeAt(0).run()
            clock.shutdownNow()
        }
        assertFalse(platform.listenerRegistered)
    }

    @Test fun anUnpublishedFailedReturnKeepsItsControllerWithoutClaimingAuthorizationEnded() {
        lateinit var backend: UiBackend
        val sessions = Sessions({ 0L }, rejectPendingTaskReturns = { backend.throwIfTaskReturnPending() }) {}
        backend = UiBackend(context, sessions, "worker")
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        val lease = Lease(1, WorkTaskFixture.owner, 0, Sessions.DEFAULT_IDLE_MS, DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
        platform.returnError = SecurityException("Unhide refused")
        try {
            backend.discardTarget(lease)
            assertFalse(backend.cleanupStatus().complete)
            val status = backend.workDisplayStatus()
            val display = status.getJSONArray("workDisplays").getJSONObject(0)
            assertFalse(display.has("authorizationEnded"))
            assertFalse(display.getJSONArray("taskResults").getJSONObject(0).getBoolean("returnConfirmed"))
            assertFalse(display.has("state"))
            assertTrue(platform.listenerRegistered)
            assertEquals("eventDriven", status.getJSONObject("mainProtection").getString("mode"))
            assertEquals("taskReturnPending", assertThrows(Rejected::class.java) { backend.throwIfTaskReturnPending() }.code)
            for (nextTarget in listOf(DisplayTarget.MAIN, DisplayTarget(DisplayKind.VIRTUAL, 8))) {
                val refusal =
                    assertThrows(Rejected::class.java) {
                        sessions.prepareChange(WorkTaskFixture.owner, target = nextTarget)
                    }
                assertEquals("taskReturnPending", refusal.code)
            }
            platform.returnError = null
            assertTrue(controller.release(handoffToMain = false) {}.complete)
            backend.throwIfTaskReturnPending()
            backend.cleanupRetry()(android.os.SystemClock.elapsedRealtime() + CLEANUP_MS)
            val next = sessions.prepareChange(WorkTaskFixture.owner, target = DisplayTarget.MAIN)
            sessions.publish(next)
            sessions.finished(next.resource)
            assertTrue(backend.cleanupStatus().complete)
        } finally {
            controller.close()
        }
    }

    @Test fun statusRacingWithTheFinalControllerCloseOmitsTheSettledDisplay() {
        lateinit var backend: UiBackend
        val sessions = Sessions({ 0L }, { backend.cleanupFailure }) { backend.clear(it) }
        val uiExecutor = Executors.newSingleThreadExecutor()
        backend = UiBackend(context, sessions, "worker", uiExecutor, acquireTaskReturnPower = { TaskReturnPowerFixture() })
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lease.taskController = controller
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        platform.beforeStopListening = {
            closing.countDown()
            check(allowClose.await(5, TimeUnit.SECONDS))
        }
        val caller = Executors.newSingleThreadExecutor()
        try {
            sessions.releaseLocal(lease.id)
            assertTrue(closing.await(5, TimeUnit.SECONDS))
            val status = caller.submit<org.json.JSONObject> { backend.workDisplayStatus() }
            allowClose.countDown()
            val result = status.get(5, TimeUnit.SECONDS)
            assertEquals(0, result.getJSONArray("workDisplays").length())
            assertEquals("inactive", result.getJSONObject("mainProtection").getString("mode"))
            assertEquals(null, controller.readStatusAndProtectMainIfOpen())
        } finally {
            allowClose.countDown()
            caller.shutdownNow()
            uiExecutor.shutdown()
            assertTrue(uiExecutor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private companion object {
        const val CLEANUP_MS = 2000L
    }
}
