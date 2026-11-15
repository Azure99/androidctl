package com.rainng.androidctl

import android.os.Process
import android.view.InputEvent
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInputTest {
    private fun task(): LiveTaskFact = LiveTaskFact(9, 0, 7, true, null, null, null, null, null, null)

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

}
