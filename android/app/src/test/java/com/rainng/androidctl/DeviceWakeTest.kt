package com.rainng.androidctl

import android.view.Display
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class DeviceWakeFixture {
    var time = 0L
    val run = UiRun("wake", null, json("timeoutMs" to 1000), UiBudget(1000) { time })
    val events = mutableListOf<KeyFrame>()
    var preparations = 0
    var pauses = 0
    var facts: () -> JSONObject = {
        json(
            "userId" to 0,
            "displayId" to Display.DEFAULT_DISPLAY,
            "interactive" to false,
            "displayInteractive" to false,
            "keyguardShowing" to true,
        )
    }
    var beforePrepare: () -> Unit = { }
    var receipt: (KeyFrame) -> InputReceipt = { InputReceipt(attempted = true, returned = true) }
    var check: () -> Unit = { run.checkActive() }

    fun execute(): JSONObject =
        DeviceWake(run, { facts() }, {
            preparations++
            beforePrepare()
            val prepare: (KeyFrame) -> (() -> InputReceipt) = { frame ->
                val send = {
                    events.add(frame)
                    receipt(frame)
                }
                send
            }
            prepare
        }, { check() }, {
            pauses++
            time += minOf(UiBudget.SAMPLE_MS, run.budget.remaining())
        }).perform()
}

class DeviceWakeTest {
    @Test fun wakeTargetsSleepingMainWhileAWorkDisplayKeepsTheDeviceInteractive() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            json(
                "userId" to 0,
                "interactive" to true,
                "displayInteractive" to fixture.events.isNotEmpty(),
                "displayState" to if (fixture.events.isEmpty()) Display.STATE_OFF else Display.STATE_ON,
            )
        }

        val result = fixture.execute()

        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), fixture.events.map { it.stroke.action })
        assertTrue(fixture.events.all { it.stroke.code == KeyEvent.KEYCODE_WAKEUP })
        assertTrue(result.getJSONObject("data").getJSONObject("display").getBoolean("displayInteractive"))
    }

    @Test fun mainDisplayOnWithoutInteractivityDoesNotConfirmWake() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            json(
                "userId" to 0,
                "interactive" to true,
                "displayInteractive" to false,
                "displayState" to Display.STATE_ON,
            )
        }

        val result = fixture.execute()

        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), fixture.events.map { it.stroke.action })
    }

    @Test fun alreadyInteractiveNeedsNoInputOrLeaseAndKeepsTheUnlockFact() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            json("userId" to 0, "displayInteractive" to true, "displayState" to Display.STATE_ON, "keyguardShowing" to true)
        }
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals("Main display is interactive and ON; user unlock required", result.getString("reason"))
        assertTrue(result.getJSONObject("data").getJSONObject("display").getBoolean("keyguardShowing"))
        assertEquals(0, fixture.preparations)
        assertTrue(fixture.events.isEmpty())
        assertFalse(fixture.run.dispatchStarted)
    }

    @Test fun wakeSendsOneDownUpAndRetainsTheKeyReceiptWhenDeviceFactsConfirm() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            json(
                "userId" to 0,
                "displayInteractive" to (fixture.events.size == 2),
                "displayState" to Display.STATE_ON,
                "keyguardShowing" to true,
            )
        }
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals(1, fixture.preparations)
        assertEquals(listOf(KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_WAKEUP), fixture.events.map { it.stroke.code })
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), fixture.events.map { it.stroke.action })
        assertTrue(fixture.events.all { it.mode == InputSender.WAIT_FOR_RESULT })
        assertEquals(fixture.events.first().downTime, fixture.events.last().downTime)
        val data = result.getJSONObject("data")
        assertEquals("[0,1]", data.getJSONObject("keys").getJSONArray("successfulPrefix").toString())
        assertTrue(data.getJSONObject("display").getBoolean("displayInteractive"))
        assertEquals("Main display is interactive and ON; user unlock required", result.getString("reason"))
        assertEquals(0, fixture.pauses)
    }

    @Test fun alreadyInteractiveWaitsForOnWithoutSendingWakeInput() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            val state = if (fixture.pauses == 0) Display.STATE_OFF else Display.STATE_ON
            json("userId" to 0, "displayInteractive" to true, "displayState" to state)
        }
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals(Display.STATE_ON, result.getJSONObject("data").getJSONObject("display").getInt("displayState"))
        assertEquals(1, fixture.pauses)
        assertEquals(0, fixture.preparations)
        assertTrue(fixture.events.isEmpty())
        assertFalse(fixture.run.dispatchStarted)
    }

    @Test fun interactiveOffAtTheDeadlineRemainsUnknownWithoutInput() {
        val fixture = DeviceWakeFixture()
        fixture.facts = { json("userId" to 0, "displayInteractive" to true, "displayState" to Display.STATE_OFF) }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("Main display ON state was not confirmed", result.getString("reason"))
        assertEquals(0L, fixture.run.budget.remaining())
        assertEquals(0, fixture.preparations)
        assertTrue(fixture.events.isEmpty())
    }

    @Test fun returnedWakeKeysWaitForOnWithoutRepeatingTheKeys() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            val state = if (fixture.pauses == 0) Display.STATE_OFF else Display.STATE_ON
            json("userId" to 0, "displayInteractive" to (fixture.events.size == 2), "displayState" to state)
        }
        val result = fixture.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals(2, fixture.events.size)
        assertEquals(1, fixture.preparations)
        assertEquals(1, fixture.pauses)
        assertEquals(
            "[0,1]",
            result
                .getJSONObject("data")
                .getJSONObject("keys")
                .getJSONArray("successfulPrefix")
                .toString(),
        )
    }

    @Test fun wakeChecksActualCleanupAfterTheExpiryQueueBeforeReadingOrInput() {
        for (failed in listOf(false, true)) {
            val owner = SessionOwner("pair", "task", "host")
            val executor = Executors.newSingleThreadExecutor()
            val release = CountDownLatch(1)
            val cleanup = AutomationCleanup(disconnect = { if (failed) error("disconnect failed") }, stopCallbacks = {})
            cleanup.register {}
            var time = 0L
            executor.execute { release.await() }
            val sessions = Sessions({ time }, { cleanup.failure }) { executor.execute { cleanup.close(1000L) } }
            sessions.openForTest(owner, idleMs = 10)
            time = 10L
            val resource = sessions.acquireDeviceUi(owner)
            val fixture = DeviceWakeFixture()
            var factsReads = 0
            fixture.facts = {
                factsReads++
                json("userId" to 0, "displayInteractive" to true, "displayState" to Display.STATE_ON)
            }
            fixture.check = {
                sessions.requireAuthorized(owner)
                fixture.run.checkActive()
                sessions.requireCleanUi()
            }
            try {
                val result =
                    executor.submit<JSONObject> {
                        try {
                            fixture.execute()
                        } finally {
                            sessions.finished(resource)
                        }
                    }
                release.countDown()
                if (failed) {
                    val error = assertThrows(ExecutionException::class.java) { result.get(2, TimeUnit.SECONDS) }.cause as Rejected
                    assertEquals("uiCleanup", error.code)
                    assertEquals(0, factsReads)
                } else {
                    assertEquals(Outcome.DONE, result.get(2, TimeUnit.SECONDS).getString("result"))
                    assertEquals(1, factsReads)
                }
                assertEquals(0, fixture.preparations)
                assertTrue(fixture.events.isEmpty())
                assertTrue(sessions.localStatus().isNull("leaseId"))
                sessions.stop()
            } finally {
                release.countDown()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun unconfirmedFactsUseOnlyTheBoundedPauseAndKeepTheSentPrefix() {
        val fixture = DeviceWakeFixture()
        fixture.facts = {
            json(
                "userId" to 0,
                "interactive" to true,
                "displayInteractive" to if (fixture.events.size == 2) null else false,
                "displayState" to Display.STATE_ON,
            )
        }
        val result = fixture.execute()
        fixture.run.remember(result)
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("Wake input returned; display state was not confirmed", result.getString("reason"))
        assertTrue(fixture.pauses in 1..4)
        assertEquals(0L, fixture.run.budget.remaining())
        assertEquals(2, result.getJSONObject("data").getJSONObject("keys").getInt("returned"))
        assertTrue(result.getJSONObject("data").getJSONObject("display").isNull("displayInteractive"))
        val response = fixture.run.response(expired = true)
        assertEquals(Outcome.UNKNOWN, response.getString("result"))
        assertTrue(response.getJSONObject("data").getBoolean("dispatchStarted"))
        assertFalse(response.getJSONObject("data").has("snapshotError"))
    }

    @Test fun uncertainDownKeepsItsFailureAndSendsTheNecessaryUpWithoutWaiting() {
        val fixture = DeviceWakeFixture()
        fixture.receipt = { frame ->
            if (frame.stroke.action == KeyEvent.ACTION_DOWN) {
                InputReceipt(attempted = true, error = json("message" to "Binder receipt unavailable"))
            } else {
                InputReceipt(attempted = true, returned = true)
            }
        }
        val result = fixture.execute()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(InputSender.WAIT_FOR_RESULT, InputSender.ASYNC), fixture.events.map { it.mode })
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), fixture.events.map { it.stroke.action })
        val keys = result.getJSONObject("data").getJSONObject("keys")
        assertEquals(1, keys.getInt("attempted"))
        assertEquals("Binder receipt unavailable", keys.getJSONObject("failure").getJSONObject("error").getString("message"))
        assertEquals("[]", keys.getJSONArray("possibleDown").toString())
        assertEquals(1, keys.getJSONArray("cleanup").length())
        assertEquals(0, fixture.pauses)
    }

    @Test fun missingStateAndNonzeroUserRejectBeforePreparingInput() {
        for ((state, code) in listOf(
            json("userId" to 0, "interactive" to true, "displayInteractive" to null) to "stateUnknown",
            json("userId" to 0, "interactive" to false) to "stateUnknown",
            json("userId" to 10, "displayInteractive" to false) to "userScope",
        )) {
            val fixture = DeviceWakeFixture()
            fixture.facts = { state }
            assertEquals(code, assertThrows(Rejected::class.java) { fixture.execute() }.code)
            assertEquals(0, fixture.preparations)
            assertTrue(fixture.events.isEmpty())
        }
        val changed = DeviceWakeFixture()
        changed.beforePrepare = { changed.facts = { json("userId" to 10, "displayInteractive" to false) } }
        val result = changed.execute()
        assertEquals(Outcome.NOT_SENT, result.getString("result"))
        assertEquals("userScope", result.getJSONObject("data").getJSONObject("keys").getString("stop"))
        assertTrue(changed.events.isEmpty())
    }

    @Test fun preparationFailureAndEarlyResponsePreserveTheActualDispatchBoundary() {
        val failed = DeviceWakeFixture()
        failed.beforePrepare = { throw Rejected("inputUnavailable", "Input service is unavailable") }
        val error = assertThrows(Rejected::class.java) { failed.execute() }
        assertEquals(Outcome.NOT_SENT, failed.run.failure(error).getString("result"))
        assertTrue(failed.events.isEmpty())

        val early = DeviceWakeFixture()
        var response: JSONObject? = null
        early.receipt = { frame ->
            if (frame.stroke.action == KeyEvent.ACTION_DOWN) response = early.run.response(expired = true)
            InputReceipt(attempted = true, returned = true)
        }
        early.execute()
        assertEquals(Outcome.UNKNOWN, requireNotNull(response).getString("result"))
        assertEquals(listOf(InputSender.WAIT_FOR_RESULT, InputSender.ASYNC), early.events.map { it.mode })
        val keys = requireNotNull(response).getJSONObject("data").getJSONObject("keys")
        assertEquals(0, keys.getInt("returned"))
        assertTrue(keys.getJSONObject("inFlight").getBoolean("pending"))
        assertEquals(0, early.pauses)
    }
}

internal fun wakeContractSamples(): JSONArray {
    val samples =
        listOf("already-interactive", "wake-unconfirmed", "interactive-off").map { name ->
            val fixture = DeviceWakeFixture()
            if (name == "already-interactive") {
                fixture.facts = {
                    json(
                        "userId" to 0,
                        "interactive" to true,
                        "displayInteractive" to true,
                        "displayState" to Display.STATE_ON,
                        "keyguardShowing" to true,
                    )
                }
            }
            if (name == "interactive-off") {
                fixture.facts = {
                    json("userId" to 0, "interactive" to true, "displayInteractive" to true, "displayState" to Display.STATE_OFF)
                }
            }
            fixture.run.select("wake")
            fixture.run.remember(fixture.execute())
            val response = fixture.run.response()
            // Samples retain the actual receipt shape, with monotonic timestamps fixed for comparison.
            response.getJSONObject("data").optJSONObject("keys")?.let { keys ->
                val frames =
                    listOfNotNull(keys.optJSONObject("lastReturned"), keys.optJSONObject("failure")) +
                        keys.getJSONArray("cleanup").objects()
                for (frame in frames) {
                    for (field in listOf("downTime", "eventTime", "callTime", "returnedAt")) if (frame.has(field)) frame.put(field, 100L)
                }
            }
            json("name" to name, "request" to json("command" to "wake", "args" to json("timeoutMs" to 1000)), "response" to response)
        }
    return JSONArray(samples)
}
