package com.rainng.androidctl

import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AccessibilityWindowDisplayTest {
    @Test fun matchingDisplayKeepsTheWholeListForTheCaller() {
        for (displayId in listOf(MAIN_DISPLAY_ID, WORK_DISPLAY_ID)) {
            val windows = listOf(AccessibilityWindowInfo(displayId), AccessibilityWindowInfo(displayId))

            assertSame(windows, requireDisplayWindowsOrRecycle(windows, displayId))
            assertEquals(listOf(0, 0), windows.map { it.recycleCalls })
        }
    }

    @Test fun emptyTargetDisplayRemainsAnEmptyList() {
        val windows = emptyList<AccessibilityWindowInfo>()

        assertSame(windows, requireDisplayWindowsOrRecycle(windows, WORK_DISPLAY_ID))
    }

    @Test fun mainDisplayWindowsRejectTheWholeWorkDisplayList() {
        val windows = listOf(AccessibilityWindowInfo(MAIN_DISPLAY_ID), AccessibilityWindowInfo(MAIN_DISPLAY_ID))

        val rejection =
            assertThrows(Rejected::class.java) {
                requireDisplayWindowsOrRecycle(windows, WORK_DISPLAY_ID)
            }

        assertEquals("windowsUnavailable", rejection.code)
        assertEquals(
            "Window enumeration for display $WORK_DISPLAY_ID contains a window from display $MAIN_DISPLAY_ID",
            rejection.message,
        )
        assertEquals(listOf(1, 1), windows.map { it.recycleCalls })
    }

    @Test fun oneMisplacedWindowRejectsAndRecyclesEveryMemberInEitherOrder() {
        for (displayIds in listOf(
            listOf(MAIN_DISPLAY_ID, WORK_DISPLAY_ID, WORK_DISPLAY_ID),
            listOf(WORK_DISPLAY_ID, MAIN_DISPLAY_ID, WORK_DISPLAY_ID),
            listOf(WORK_DISPLAY_ID, WORK_DISPLAY_ID, MAIN_DISPLAY_ID),
        )) {
            val windows = displayIds.map(::AccessibilityWindowInfo)

            val rejection =
                assertThrows(Rejected::class.java) {
                    requireDisplayWindowsOrRecycle(windows, WORK_DISPLAY_ID)
                }

            assertEquals("windowsUnavailable", rejection.code)
            assertEquals(listOf(1, 1, 1), windows.map { it.recycleCalls })
        }
    }

    @Test fun workDisplayWindowAlsoRejectsAMainDisplayList() {
        val window = AccessibilityWindowInfo(WORK_DISPLAY_ID)

        val rejection =
            assertThrows(Rejected::class.java) {
                requireDisplayWindowsOrRecycle(listOf(window), MAIN_DISPLAY_ID)
            }

        assertEquals("windowsUnavailable", rejection.code)
        assertEquals(1, window.recycleCalls)
    }

    private companion object {
        const val MAIN_DISPLAY_ID = 0
        const val WORK_DISPLAY_ID = 6
    }
}
