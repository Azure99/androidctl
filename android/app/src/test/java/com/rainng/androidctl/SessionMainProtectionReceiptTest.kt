package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class SessionMainProtectionReceiptTest {
    @Test fun aWorkSessionReportsTheCompletedListenerRegistration() {
        val response = workSessionReceipt(listenerFailure = null)
        val protection = response.getJSONObject("data").getJSONObject("mainProtection")
        assertEquals("eventDriven", protection.getString("mode"))
        assertFalse(protection.has("message"))
    }

    @Test fun aWorkSessionExplainsCommandOnlyProtectionWhenRegistrationFailed() {
        val response = workSessionReceipt(SecurityException("Fixture listener registration refused"))
        val protection = response.getJSONObject("data").getJSONObject("mainProtection")
        assertEquals("commandOnly", protection.getString("mode"))
        assertEquals("Main-screen protection is active only while a command is running.", protection.getString("message"))
        assertEquals("Fixture listener registration refused", protection.getString("listenerError"))
    }

    @Test fun aMainSessionDoesNotReportWorkScreenProtection() {
        val sessions = Sessions(SystemClock::elapsedRealtime) {}
        sessions.openForTest(WorkTaskFixture.owner)
        val ui =
            UiBackend(
                context(),
                sessions,
                "fixture-worker",
                Executor { it.run() },
                acquireMainPower = {},
                readDeviceFacts = {
                    json(
                        "userId" to 0,
                        "displayId" to 0,
                        "displayState" to android.view.Display.STATE_ON,
                        "displayInteractive" to true,
                        "keyguardShowing" to false,
                        "deviceLocked" to false,
                    )
                },
            )
        try {
            val response =
                ui.targets.execute(
                    WorkTaskFixture.owner,
                    "session.open",
                    args("main"),
                    SystemClock.elapsedRealtime() + REQUEST_MS,
                )
            assertEquals(Outcome.DONE, response.getString("result"))
            assertFalse(response.getJSONObject("data").has("mainProtection"))
        } finally {
            ui.taskReturns.releaseReturnPowerAndStop(ui.taskReturns.stopReturnsAndListExitCycles())
        }
    }

    companion object {
        fun workSessionReceipt(listenerFailure: Exception?): JSONObject {
            val platform = WorkTaskFixture().apply { listenerError = listenerFailure }
            val controller = platform.controller()
            val sessions = Sessions(SystemClock::elapsedRealtime) {}
            sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).taskController = controller
            val ui = UiBackend(context(), sessions, "fixture-worker", Executor { it.run() })
            return try {
                val response =
                    ui.targets.execute(
                        WorkTaskFixture.owner,
                        "session.open",
                        args("virtual"),
                        SystemClock.elapsedRealtime() + REQUEST_MS,
                    )
                assertEquals(Outcome.DONE, response.getString("result"))
                assertTrue(response.getJSONObject("data").has("mainProtection"))
                response
            } finally {
                controller.close()
                ui.taskReturns.releaseReturnPowerAndStop(ui.taskReturns.stopReturnsAndListExitCycles())
            }
        }

        private fun args(kind: String): JSONObject = json("displayKind" to kind, "idleSeconds" to 600)

        private fun context(): ContextWrapper =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }

        private const val REQUEST_MS = 5000L
    }
}
