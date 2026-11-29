package com.rainng.androidctl

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.Display
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DisplayTargetTest {
    private val owner = SessionOwner("pair", "task", "host")

    private fun backend(
        sessions: Sessions,
        acquireMainPower: (Lease) -> Unit = {},
    ): UiBackend =
        UiBackend(
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            },
            sessions,
            "worker",
            readDeviceFacts = {
                json(
                    "userId" to 0,
                    "displayId" to Display.DEFAULT_DISPLAY,
                    "displayState" to Display.STATE_ON,
                    "interactive" to true,
                    "displayInteractive" to true,
                    "keyguardShowing" to false,
                    "deviceLocked" to false,
                )
            },
            acquireMainPower = acquireMainPower,
        )

    @Test fun aNewMainTargetCannotPassTaskReturnsThatBecamePendingAfterPreparation() {
        var blocked = false
        val sessions =
            Sessions(
                now = { 0L },
                cleanupFailure = { if (blocked) "Tasks remain pending return" else null },
                rejectPendingTaskReturns = {
                    if (blocked) throw Rejected("taskReturnPending", "Fixture tasks became pending before target publication")
                },
                clearLeaseUi = {},
            )
        var acquiredPower = false
        val targets =
            TargetManagement(
                backend(sessions) { acquiredPower = true },
                sessions,
                Executor {
                    blocked = true
                    it.run()
                },
            )
        val result = targets.execute(owner, "session.open", json("idleSeconds" to 600), SystemClock.elapsedRealtime() + 5000)
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertEquals("taskReturnPending", result.getJSONObject("error").getString("code"))
        assertFalse(acquiredPower)
        assertTrue(sessions.localStatus().isNull("leaseId"))
    }

    @Test fun anUnpublishedTargetReleasesItsControllerAfterRevocationOrExpiry() {
        for (expireRequest in listOf(false, true)) {
            val sessions = Sessions({ 0L }) {}
            val platform = WorkTaskFixture()
            val controller = platform.controller()
            val budgetMs = if (expireRequest) 500L else 5000L
            val requestDeadline = SystemClock.elapsedRealtime() + budgetMs
            val ui =
                backend(sessions) { lease ->
                    lease.taskController = controller
                    if (expireRequest) {
                        Thread.sleep((requestDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 1)
                    } else {
                        sessions.revoke(owner.pairing)
                    }
                }
            val targets = TargetManagement(ui, sessions, Executor { it.run() })
            try {
                val result = targets.execute(owner, "session.open", json("idleSeconds" to 600), requestDeadline)
                assertEquals(if (expireRequest) Outcome.UNKNOWN else Outcome.FAILED, result.getString("result"))
                assertTrue(sessions.localStatus().isNull("leaseId"))
                assertFalse(platform.listenerRegistered)
                assertEquals(null, controller.readStatusAndProtectMainIfOpen())
                assertTrue(ui.cleanupStatus().complete)
            } finally {
                if (platform.listenerRegistered) controller.close()
            }
        }
    }

    @Test fun omittedDisplayReusesVirtualAndExpiredVirtualReopensMainWithGuidance() {
        var now = 0L
        val sessions = Sessions({ now }) {}
        val held = sessions.openForTest(owner, idleMs = 1000, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        val targets = TargetManagement(backend(sessions), sessions, Executor { it.run() })
        val args = json("idleSeconds" to 600)
        val reused = targets.execute(owner, "session.open", args, SystemClock.elapsedRealtime() + 5000)
        assertEquals(7, reused.getJSONObject("data").getJSONObject("target").getInt("displayId"))
        assertSame(held, sessions.acquire(owner))
        now = 1000L
        sessions.expire()
        val created = targets.execute(owner, "session.open", args, SystemClock.elapsedRealtime() + 5000)
        assertEquals(Outcome.DONE, created.getString("result"))
        assertEquals("main", created.getJSONObject("data").getJSONObject("target").getString("kind"))
        assertTrue(created.getString("reason").contains("To continue on the work display, use --display virtual"))
        val next = targets.execute(owner, "session.open", args, SystemClock.elapsedRealtime() + 5000)
        assertFalse(next.getString("reason").contains("use --display virtual"))
    }

    @Test fun replacementAndTakeoverRequireExplicitDisplayAtTheDeviceBoundary() {
        val sessions = Sessions({ 0L }) {}
        val targets = TargetManagement(backend(sessions), sessions, Executor { it.run() })
        for ((command, args) in listOf("session.open" to json("idleSeconds" to 600, "replace" to true), "session.takeover" to json())) {
            val error = assertThrows(Rejected::class.java) { targets.execute(owner, command, args, SystemClock.elapsedRealtime() + 5000) }
            assertEquals("arguments", error.code)
            assertTrue(error.message.contains("--display main|virtual"))
        }
    }

    @Test fun expiredManagementBudgetLeavesCurrentTargetAndResourcesUntouched() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val held = sessions.openForTest(owner)
        var queued = 0
        val targets = TargetManagement(backend(sessions), sessions, Executor { queued++ })
        assertEquals(
            "timeout",
            assertThrows(Rejected::class.java) {
                targets.execute(owner, "session.open", json("displayKind" to "main", "idleSeconds" to 600), 0L)
            }.code,
        )
        assertTrue(sessions.isCurrent(held))
        assertTrue(cleared.isEmpty())
        assertEquals(0, sessions.localStatus().getInt("ui"))
        assertEquals(0, queued)
    }

    @Test fun onlyManagementRequestsParseAnExactDisplayKind() {
        for (args in listOf(JSONObject(), json("displayKind" to null), json("displayKind" to "Main"), json("displayKind" to 0))) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { DisplayKind.requested(args) }.code)
        }
        assertEquals(DisplayKind.MAIN, DisplayKind.requested(json("displayKind" to "main")))
        assertEquals(DisplayKind.VIRTUAL, DisplayKind.requested(json("displayKind" to "virtual")))
        assertEquals(setOf("session.open", "session.close", "session.takeover"), RpcMethods.SESSION_COMMANDS)
    }

    @Test fun managementSameKindReturnsTheOriginalTargetWithoutClearingIt() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val held = sessions.openForTest(owner, idleMs = 1000)
        val targets = TargetManagement(backend(sessions), sessions, Executor { it.run() })
        val result =
            targets.execute(
                owner,
                "session.open",
                json("displayKind" to "main", "idleSeconds" to 2),
                SystemClock.elapsedRealtime() + 5000,
            )
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals("main", result.getJSONObject("data").getJSONObject("target").getString("kind"))
        assertSame(held, sessions.acquire(owner))
        assertEquals(1000L, held.idleMs)
        assertTrue(cleared.isEmpty())
    }

    @Test fun actualStaticPermissionRejectionPreservesTheOldTargetAndSkipsExecution() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val held = sessions.openForTest(owner)
        val shell =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"

                override fun createPackageContext(
                    packageName: String,
                    flags: Int,
                ): Context = this

                override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED
            }
        var queued = false
        val targets = TargetManagement(UiBackend(shell, sessions, "worker"), sessions, Executor { queued = true })
        val error =
            assertThrows(Rejected::class.java) {
                targets.execute(
                    owner,
                    "session.open",
                    json("displayKind" to "virtual", "replace" to true, "idleSeconds" to 600),
                    SystemClock.elapsedRealtime() + 5000,
                )
            }
        assertEquals("displayUnsupported", error.code)
        assertTrue(error.message.contains("ADD_TRUSTED_DISPLAY"))
        assertSame(held, sessions.acquire(owner))
        assertTrue(cleared.isEmpty())
        assertFalse(queued)
    }

    @Test fun responseBeforeExecutionCannotPublishALateTarget() {
        val sessions = Sessions({ 0L }) { }
        lateinit var pending: Runnable
        val targets = TargetManagement(backend(sessions), sessions, Executor { pending = it })
        val result =
            targets.execute(
                owner,
                "session.open",
                json("displayKind" to "main", "idleSeconds" to 600),
                SystemClock.elapsedRealtime() + 50,
            )
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertTrue(sessions.localStatus().isNull("leaseId"))
        pending.run()
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals(0, sessions.localStatus().getInt("ui"))
    }

    @Test fun earlyReuseResponseKeepsTheActualTargetWithoutClaimingCreation() {
        val sessions = Sessions({ 0L }) { }
        val held = sessions.openForTest(owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        lateinit var pending: Runnable
        val targets = TargetManagement(backend(sessions), sessions, Executor { pending = it })
        val result =
            targets.execute(
                owner,
                "session.open",
                json("displayKind" to "virtual", "idleSeconds" to 600),
                SystemClock.elapsedRealtime() + 50,
            )
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        val data = result.getJSONObject("data")
        assertEquals(7, data.getJSONObject("target").getInt("displayId"))
        assertFalse(data.has("createdDisplay"))
        pending.run()
        assertSame(held, sessions.acquire(owner))
    }

    @Test fun expiredReuseExecutionReportsTheRetainedTargetWithoutClaimingCreation() {
        val sessions = Sessions({ 0L }) { }
        val held = sessions.openForTest(owner)
        val targets =
            TargetManagement(
                backend(sessions),
                sessions,
                Executor { task ->
                    Thread.sleep(80)
                    task.run()
                },
            )
        val result =
            targets.execute(
                owner,
                "session.open",
                json("displayKind" to "main", "idleSeconds" to 600),
                SystemClock.elapsedRealtime() + 50,
            )
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        val data = result.getJSONObject("data")
        assertEquals(0, data.getJSONObject("target").getInt("displayId"))
        assertFalse(data.has("createdDisplay"))
        assertSame(held, sessions.acquire(owner))
    }

    @Test fun publicationBeforeResponseReturnsItsDoneFactEvenAcrossTheDeadline() {
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var inPublication = false
        val sessions =
            Sessions({
                if (inPublication) {
                    publishing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                0L
            }) { }
        val executor = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        try {
            val targets =
                TargetManagement(
                    backend(sessions),
                    sessions,
                    Executor { task ->
                        executor.execute {
                            inPublication = true
                            task.run()
                        }
                    },
                )
            val response =
                caller.submit<JSONObject> {
                    targets.execute(
                        owner,
                        "session.open",
                        json("displayKind" to "main", "idleSeconds" to 600),
                        SystemClock.elapsedRealtime() + 250,
                    )
                }
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            Thread.sleep(300)
            assertFalse(response.isDone)
            release.countDown()
            val result = response.get(5, TimeUnit.SECONDS)
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals("main", result.getJSONObject("data").getJSONObject("target").getString("kind"))
        } finally {
            release.countDown()
            executor.shutdownNow()
            caller.shutdownNow()
        }
    }
}
