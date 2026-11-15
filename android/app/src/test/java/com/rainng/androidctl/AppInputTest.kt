package com.rainng.androidctl

import android.os.Process
import android.view.InputEvent
import android.view.KeyEvent
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInputTest {
    @Test fun offscreenNodeTouchSuggestsRevealOrScrollingWhileDisabledVisibleMessageStaysTheSame() {
        val target = node("e19").put("visible", false).put("actions", testActions("show-on-screen"))
        val reveal = assertThrows(Rejected::class.java) { nodeTouchPoint(target, json()) }
        assertEquals("notReady", reveal.code)
        assertTrue(message(reveal).contains("androidctl reveal e19"))
        target.put("actions", JSONArray())
        val scroll = assertThrows(Rejected::class.java) { nodeTouchPoint(target, json()) }
        assertTrue(message(scroll).contains("androidctl snapshot"))
        assertTrue(message(scroll).contains("scroll"))
        target.put("visible", true).put("enabled", false)
        val disabled = assertThrows(Rejected::class.java) { nodeTouchPoint(target, json()) }
        assertEquals("Touch requires a visible, enabled original target", message(disabled))
    }

    private fun task(): LiveTaskFact = LiveTaskFact(9, 0, 7, true, null, null, null, null, null, null)

    @Test fun coordinateInputKeepsTheDisplayAndHasNoUidRecipient() {
        var reads = 0
        val target =
            coordinateTarget("controller.app", 7, 0) {
                reads++
                listOf(task().copy(baseActivity = "launcher.app/Home"))
            }.json()
        assertEquals(1, reads)
        assertTrue(target.isNull("package"))
        assertEquals(Process.INVALID_UID, target.getInt("uid"))
        assertEquals("coordinates", target.getString("source"))
        assertEquals(7, target.getInt("displayId"))
        assertEquals(0, target.getInt("userId"))
    }

    @Test fun anyKnownSelfTaskIdentityRejectsCoordinatesOnTheVisibleTargetDisplay() {
        val own = "controller.app/Management"
        val cases =
            listOf(
                task().copy(baseActivity = own),
                task().copy(topActivity = own),
                task().copy(realActivity = own),
                task().copy(origActivity = own),
                task().copy(baseIntentComponent = own),
                task().copy(topActivityInfo = ActivityInfoFact("controller.app", "Management")),
                task().copy(baseActivity = own, topActivity = "settings.app/Accessibility", userId = 10),
            )
        for (self in cases) {
            val error = assertThrows(Rejected::class.java) { coordinateTarget("controller.app", 7, 0) { listOf(self) } }
            assertEquals("protected", error.code)
            for (ignored in listOf(self.copy(displayId = 0), self.copy(visible = false))) {
                assertEquals(Process.INVALID_UID, coordinateTarget("controller.app", 7, 0) { listOf(ignored) }.uid)
            }
        }
    }

    @Test fun failedTaskInspectionCannotDispatchCoordinates() {
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)), "tap")
        val failure =
            assertThrows(IllegalStateException::class.java) {
                fixture.target = coordinateTarget("controller.app", 7, 0) { error("Task inspection failed") }
                fixture.execute { error("Failed inspection must not reach input dispatch") }
            }
        val result = fixture.run.failure(failure)
        assertEquals(Outcome.NOT_SENT, result.getString("result"))
        assertFalse(fixture.run.dispatchStarted)
    }

    @Test fun packageTargetsKeepTheirPmAndOwnUidAdmission() {
        val queried = mutableListOf<String>()
        val lookup = { name: String ->
            queried.add(name)
            1012345
        }
        assertEquals(1012345, inputUid("renderer.app", "controller.app", 10001, lookup))
        assertEquals(listOf("renderer.app"), queried)
        queried.clear()
        for (name in listOf(null, "", "controller.app")) {
            assertThrows(Rejected::class.java) { inputUid(name, "controller.app", 10001, lookup) }
        }
        assertTrue(queried.isEmpty())
        assertEquals("protected", assertThrows(Rejected::class.java) { inputUid("shared.app", "controller.app", 10001) { 10001 } }.code)
        val missing = IllegalStateException("PM package not found")
        assertEquals(
            missing,
            assertThrows(IllegalStateException::class.java) {
                inputUid("missing.app", "controller.app", 10001) { throw missing }
            },
        )
    }

    @Test fun mismatchRequiresTheActualPlatformCauseAndCompletePidAndUidMessage() {
        val message = "Targeted input event injection from pid 321 was not directed at a window owned by uid 10089."
        assertTrue(isTargetMismatch(IllegalArgumentException(message), 321, 10089))
        assertFalse(isTargetMismatch(IllegalStateException(message), 321, 10089))
        assertFalse(isTargetMismatch(IllegalArgumentException(message), 322, 10089))
        assertFalse(isTargetMismatch(IllegalArgumentException(message), 321, 10090))
        val globalMessage = "Targeted input event injection from pid 321 was not directed at a window owned by uid -1."
        assertFalse(isTargetMismatch(IllegalArgumentException(globalMessage), 321, Process.INVALID_UID))
        for (text in listOf("mode is invalid", "$message more", message.removeSuffix("."), "Targeted input event injection from pid ")) {
            assertFalse(isTargetMismatch(IllegalArgumentException(text), 321, 10089))
        }
    }

    class InputService {
        val calls = mutableListOf<Triple<InputEvent, Int, Int>>()

        fun inject(
            event: InputEvent,
            mode: Int,
            uid: Int,
        ): Boolean {
            calls.add(Triple(event, mode, uid))
            return false
        }
    }

    @Test fun senderPassesTheExplicitUidForNormalAndCleanupCalls() {
        val method = InputService::class.java.getMethod("inject", InputEvent::class.java, Int::class.java, Int::class.java)
        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
        for (uid in listOf(Process.INVALID_UID, 10089)) {
            val service = InputService()
            val sender = InputSender(service, uid, method)
            for (mode in listOf(InputSender.WAIT_FOR_RESULT, InputSender.ASYNC)) {
                val receipt = sender.send(event, mode)
                assertTrue(receipt.attempted)
                assertEquals(false, receipt.returned)
                assertFalse(receipt.mismatch)
            }
            assertEquals(listOf(Triple(event, 1, uid), Triple(event, 0, uid)), service.calls)
        }
    }

    @Test fun localReflectionArgumentRejectionDoesNotInventAPlatformAttempt() {
        val method = InputService::class.java.getMethod("inject", InputEvent::class.java, Int::class.java, Int::class.java)
        val sender = InputSender(Any(), 10089, method)
        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
        val receipt = sender.send(event, InputSender.WAIT_FOR_RESULT)
        assertFalse(receipt.attempted)
        assertFalse(receipt.mayHaveSent)
        assertFalse(receipt.mismatch)
        assertEquals(null, receipt.returned)
        assertTrue(receipt.error != null)
    }

    @Test fun nodeTouchUsesFreshBoundsWithoutClickAdvertisementOrImageMetadata() {
        val current =
            json(
                "visible" to true,
                "enabled" to true,
                "bounds" to JSONArray(listOf(-1, 2, 8, 9)),
                "actions" to JSONArray(),
                "windowId" to 1,
            )
        val display =
            json(
                "width" to 10,
                "height" to 10,
                "windows" to JSONArray(listOf(json("id" to 1, "layer" to 1, "bounds" to JSONArray(listOf(0, 0, 10, 10))))),
            )
        assertEquals(TouchPoint(4f, 5f), nodeTouchPoint(current, display))
        for (changed in listOf(
            copy(current).put("visible", false),
            copy(current).put("enabled", false),
            copy(current).put("bounds", JSONArray(listOf(2, 2, 2, 9))),
            copy(current).put("bounds", JSONArray(listOf(10, 2, 12, 9))),
        )) {
            assertThrows(Rejected::class.java) { nodeTouchPoint(changed, display) }
        }
    }

    @Test fun requestValidationRestrictsTouchToClickWithAnExplicitRef() {
        InputRequest.validate("click", json("ref" to "e1", "touch" to true))
        InputRequest.validate("tap", json("point" to JSONArray(listOf(1, 2))))
        InputRequest.validate(
            "swipe",
            json(
                "from" to JSONArray(listOf(1, 2)),
                "to" to JSONArray(listOf(3, 4)),
                "durationMs" to 400,
            ),
        )
        for ((command, args) in listOf(
            "click" to json("touch" to true),
            "click" to json("ref" to "e1", "touch" to "true"),
            "focus" to json("ref" to "e1", "touch" to true),
        )) {
            assertThrows(Rejected::class.java) { InputRequest.validate(command, args) }
        }
    }

    @Test fun nodeTouchRejectsOnlyHigherWindowBoundsCoveringTheFreshCenter() {
        val target = node("e1").put("bounds", JSONArray(listOf(0, 0, 100, 100)))

        fun window(
            id: Int,
            layer: Int,
            bounds: List<Int>,
        ) = json("id" to id, "layer" to layer, "bounds" to JSONArray(bounds))
        val own = window(1, 2, listOf(0, 0, 100, 100))
        for (type in listOf("inputMethod", "system", "accessibilityOverlay")) {
            val overlay = window(2, 3, listOf(40, 40, 60, 60)).put("type", type)
            val shape = json("width" to 100, "height" to 100, "windows" to JSONArray(listOf(own, overlay)))
            assertEquals("covered", assertThrows(Rejected::class.java) { nodeTouchPoint(target, shape) }.code)
            overlay.put("layer", 1)
            assertEquals(TouchPoint(50f, 50f), nodeTouchPoint(target, shape))
            overlay.put("layer", 3).put("bounds", JSONArray(listOf(0, 0, 50, 50)))
            assertEquals(TouchPoint(50f, 50f), nodeTouchPoint(target, shape))
        }
    }

    @Test fun nodeTouchUsesTheOriginalWindowIntersectionAndChecksCoverageAtThatPoint() {
        val target = node("e1").put("bounds", JSONArray(listOf(-200, -20, 80, 160)))
        val own = json("id" to 1, "layer" to 1, "bounds" to JSONArray(listOf(20, 30, 100, 90)))
        val shape = json("width" to 100, "height" to 100, "windows" to JSONArray(listOf(own)))
        assertEquals(TouchPoint(50f, 60f), nodeTouchPoint(target, shape))
        val overlay = json("id" to 2, "layer" to 2, "bounds" to JSONArray(listOf(40, 50, 60, 70)))
        shape.getJSONArray("windows").put(overlay)
        assertEquals("covered", assertThrows(Rejected::class.java) { nodeTouchPoint(target, shape) }.code)
        own.put("bounds", JSONArray(listOf(80, 30, 100, 90)))
        assertEquals("notReady", assertThrows(Rejected::class.java) { nodeTouchPoint(target, shape) }.code)
        shape.put("windows", JSONArray(listOf(overlay)))
        assertEquals("changed", assertThrows(Rejected::class.java) { nodeTouchPoint(target, shape) }.code)
    }
}
