package com.rainng.androidctl

import android.view.Display
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceFactsTest {
    private fun mainDisplay(): JSONObject =
        json(
            "userId" to 0,
            "displayId" to Display.DEFAULT_DISPLAY,
            "displayGroupId" to 0,
            "displayState" to Display.STATE_ON,
            "displayInteractive" to true,
            "keyguardShowing" to false,
            "deviceLocked" to false,
        )

    private fun workDisplay(): JSONObject =
        json(
            "userId" to 0,
            "displayId" to 7,
            "displayGroupId" to 3,
            "displayState" to Display.STATE_ON,
            "displayInteractive" to true,
            "alwaysUnlocked" to true,
        )

    @Test fun independentWorkDisplayAcceptsInputWhileMainIsOffAndLocked() {
        val main =
            mainDisplay()
                .put("displayState", Display.STATE_OFF)
                .put("displayInteractive", false)
                .put("keyguardShowing", true)
                .put("deviceLocked", true)
        assertFalse(workDisplaySharesPowerGroup(main, workDisplay()))
        requireWorkDisplayReady(main, workDisplay(), expectedDisplayId = 7, powerGroupShared = false)
    }

    @Test fun independentDisplayStillRequiresUserZeroAndItsOwnInputTarget() {
        val otherUser = mainDisplay().put("userId", 10)
        val wrongUser =
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(otherUser, workDisplay(), expectedDisplayId = 7, powerGroupShared = false)
            }
        assertEquals("userScope", wrongUser.code)

        val wrongDisplay =
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(mainDisplay(), workDisplay(), expectedDisplayId = 8, powerGroupShared = false)
            }
        assertEquals("inputUnavailable", wrongDisplay.code)
    }

    @Test fun independentDisplayRequiresAnUnlockedPolicyAndInteractiveOnState() {
        val withoutPolicy =
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(
                    mainDisplay(),
                    workDisplay().put("alwaysUnlocked", false),
                    expectedDisplayId = 7,
                    powerGroupShared = false,
                )
            }
        assertEquals("displayUnsupported", withoutPolicy.code)

        val offTarget =
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(
                    mainDisplay(),
                    workDisplay().put("displayState", Display.STATE_OFF).put("displayInteractive", false),
                    expectedDisplayId = 7,
                    powerGroupShared = false,
                )
            }
        assertEquals("inputUnavailable", offTarget.code)
    }

    @Test fun sharedDisplayRejectsLockedMainThenAcceptsTheSameTargetAfterUnlock() {
        val main = mainDisplay().put("keyguardShowing", true)
        val target = workDisplay().put("displayGroupId", 0).put("alwaysUnlocked", false)
        assertTrue(workDisplaySharesPowerGroup(main, target))
        val locked =
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(main, target, expectedDisplayId = 7, powerGroupShared = true)
            }
        assertEquals("inputUnavailable", locked.code)
        assertTrue(locked.message.contains("Unlock the phone"))
        assertFalse(locked.message.contains("--display virtual"))
        main.put("keyguardShowing", false)
        requireWorkDisplayReady(main, target, expectedDisplayId = 7, powerGroupShared = true)
    }

    @Test fun lockedMainGuidanceUsesOnlyAnAlreadyObservedPowerGroup() {
        val main = mainDisplay().put("keyguardShowing", true)
        for (knownShared in listOf(null, true, false)) {
            val locked = assertThrows(Rejected::class.java) { requireMainSessionReady(main, knownShared) }
            assertEquals("inputUnavailable", locked.code)
            assertTrue(locked.message.contains("Unlock the phone"))
            assertEquals(knownShared == false, locked.message.contains("--display virtual"))
        }
    }

    @Test fun missingLockFactsDoNotAdmitAMainSession() {
        val main = mainDisplay()
        main.remove("keyguardShowing")
        assertEquals(
            "inputUnavailable",
            assertThrows(Rejected::class.java) { requireMainSessionReady(main, knownPowerGroupShared = null) }.code,
        )
    }

    @Test fun mainSessionRequiresItsDisplayToBeOnEvenWhenGloballyInteractive() {
        val main = mainDisplay().put("interactive", true).put("displayState", Display.STATE_OFF)
        assertEquals(
            "inputUnavailable",
            assertThrows(Rejected::class.java) { requireMainSessionReady(main, knownPowerGroupShared = null) }.code,
        )
    }

    @Test fun unreadAndChangedPowerGroupsAreExplicitFailures() {
        val unknownTarget = workDisplay().put("displayGroupId", JSONObject.NULL)
        assertEquals(
            "displayUnsupported",
            assertThrows(Rejected::class.java) { workDisplaySharesPowerGroup(mainDisplay(), unknownTarget) }.code,
        )
        val changedTarget = workDisplay().put("displayGroupId", 0)
        assertEquals(
            "displayUnsupported",
            assertThrows(Rejected::class.java) {
                requireWorkDisplayReady(mainDisplay(), changedTarget, expectedDisplayId = 7, powerGroupShared = false)
            }.code,
        )
    }
}
