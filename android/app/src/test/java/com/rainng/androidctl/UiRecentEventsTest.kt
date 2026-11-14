package com.rainng.androidctl

import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRecentEventsTest {
    @Test fun sampleProtectionSwitchesWithTheSampleAndClearsOnClose() {
        val signals = UiSignals(1, "androidctl")
        val snapshots = UiSnapshot()
        val first = protectedSample(1, 7)
        val second = protectedSample(2, 8)
        snapshots.install(SnapshotAssembly(first, emptyMap()), signals)
        assertEquals("protected", signals.contentProblem("external", 0, 7))
        snapshots.install(SnapshotAssembly(second, emptyMap()), signals)
        assertEquals(second, snapshots.observation)
        assertNull(signals.contentProblem("external", 0, 7))
        assertEquals("protected", signals.contentProblem("external", 0, 8))
        snapshots.close(signals)
        assertNull(snapshots.observation)
        assertNull(signals.contentProblem("external", 0, 7))
        assertNull(signals.contentProblem("external", 0, 8))
    }

    @Test fun sourcePolicyUsesOnlyTheCurrentConnectionProtectionFacts() {
        val protected = setOf(0 to 7)
        assertEquals("protected", eventContentProblem("androidctl", "androidctl", 0, 8, emptySet()))
        assertEquals("sourceUnknown", eventContentProblem(null, "androidctl", 0, 8, emptySet()))
        assertEquals("protected", eventContentProblem("external", "androidctl", 0, 7, protected))
        assertEquals("protected", eventContentProblem(null, "androidctl", 0, 7, protected))
        assertEquals("protected", eventContentProblem("", "androidctl", 0, 7, protected))
        assertNull(eventContentProblem("external", "androidctl", -1, -1, protected))
        val observation =
            sampledTree().put(
                "windows",
                org.json.JSONArray(
                    listOf(
                        json(
                            "id" to 7,
                            "displayId" to 0,
                            "content" to json("state" to "protected"),
                        ),
                    ),
                ),
            )
        assertEquals(protected, protectedWindows(observation, 1))
        assertTrue(protectedWindows(observation, 2).isEmpty())
        assertTrue(protectedWindows(copy(observation).put("windows", org.json.JSONArray()), 1).isEmpty())
    }

    private fun protectedSample(
        sequence: Int,
        window: Int,
    ): JSONObject =
        sampledTree(sequence).put(
            "windows",
            org.json.JSONArray(
                listOf(
                    json(
                        "id" to window,
                        "displayId" to 0,
                        "content" to json("state" to "protected"),
                    ),
                ),
            ),
        )
}
