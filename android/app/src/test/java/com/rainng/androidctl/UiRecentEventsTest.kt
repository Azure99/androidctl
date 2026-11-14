package com.rainng.androidctl

import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRecentEventsTest {
    @Test fun emptyTextItemsStopAtTheRealJsonBudgetWithoutReadingTheTail() {
        val recent = UiRecentEvents(1)
        var readItems = 0
        val text =
            object : AbstractList<CharSequence>() {
                override val size = 10000

                override fun get(index: Int): CharSequence {
                    // A full description leaves no text budget; keep an old-code failure bounded.
                    check(index < 64) { "Projection continued reading the omitted text tail" }
                    readItems++
                    return ""
                }
            }
        recent.append(metadata(1), text, "x".repeat(UiRecentEvents.LIMIT * 2))
        val encoded = recent.read(null, 1, true)
        val record = JSONObject(encoded).getJSONArray("events").getJSONObject(0)
        assertTrue(encoded.toByteArray().size <= UiRecentEvents.LIMIT)
        assertEquals(text.size, record.getInt("textItemsOmitted"))
        assertTrue(readItems < text.size)
        assertTrue(record.optBoolean("contentOmitted") || !record.has("text") || record.getJSONArray("text").length() == 0)
    }

    @Test fun paneClassificationAndTextProjectionFollowBothRealProducerTypes() {
        for (type in listOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
            for (change in listOf(
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE,
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED,
                AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED,
            )) {
                val projection = requireNotNull(eventProjection(type, change))
                assertEquals("pane", projection.kind)
                assertTrue(projection.canProjectText)
            }
        }
        for (type in listOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED)) {
            val projection = requireNotNull(eventProjection(type, 0))
            assertEquals("window", projection.kind)
            assertFalse(projection.canProjectText)
        }
        assertNull(eventProjection(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 0))
    }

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

    @Test fun escapingUnicodeAndHugeListsUseTheActualJsonBudget() {
        val recent = UiRecentEvents(3)
        val text = "😀\u0001\"\\".repeat(20000)
        recent.append(metadata(1), listOf(text, "Must be reported as omitted"), "Description")
        val encoded = recent.read(null, 1, true)
        assertTrue(encoded.toByteArray().size <= UiRecentEvents.LIMIT)
        val event = JSONObject(encoded).getJSONArray("events").getJSONObject(0)
        assertEquals(text.length, event.getJSONObject("textTruncated").getInt("length"))
        assertEquals(1, event.getInt("textItemsOmitted"))
        val preview = event.getJSONArray("text").getString(0)
        assertTrue(preview.isNotEmpty())
        assertFalse(Character.isHighSurrogate(preview.last()))
        assertTrue(text.startsWith(preview))
        assertEquals(3, JSONObject(encoded).getJSONObject("source").getInt("connection"))
    }

    @Test fun oldestEvictionAndOperationSelectionDoNotConfuseReceiptGapsWithLoss() {
        val recent = UiRecentEvents(1)
        recent.append(metadata(1), listOf("First"))
        recent.append(metadata(3), listOf("Third"))
        val complete = JSONObject(recent.read(null, 5, true))
        assertFalse(complete.getBoolean("incomplete"))
        assertEquals(0, complete.getJSONObject("retained").getInt("evictedThrough"))
        val operation = JSONObject(recent.read(EventCursor(1, 1), 3, true))
        assertEquals(listOf(3L), operation.getJSONArray("events").objects().map { it.getLong("seq") })
        for (sequence in 6..12) recent.append(metadata(sequence.toLong()), listOf("x".repeat(10000)))
        val retained = recent.read(EventCursor(1, 1), 12, false)
        assertTrue(retained.toByteArray().size <= UiRecentEvents.LIMIT)
        val body = JSONObject(retained)
        assertTrue(body.getBoolean("incomplete"))
        assertTrue(body.getJSONObject("retained").getLong("evictedThrough") >= 3)
        assertEquals(
            12,
            body
                .getJSONArray("events")
                .objects()
                .last()
                .getInt("seq"),
        )
        recent.clear()
        assertEquals(0, JSONObject(recent.read(null, 12, true)).getJSONArray("events").length())
    }

    @Test fun deliveryReductionIsExplicitAndCanOmitTheEntireOptionalField() {
        val recent = UiRecentEvents(1)
        for (sequence in 1..3) recent.append(metadata(sequence.toLong()), listOf("body".repeat(500)))
        val selected = requireNotNull(fitRecentEvents(recent.read(null, 3, true), 600, "artifactByteLimit"))
        assertTrue(selected.toByteArray().size <= 600)
        val body = JSONObject(selected)
        assertTrue(body.getJSONObject("deliveryOmitted").getBoolean("content"))
        assertEquals("artifactByteLimit", body.getJSONObject("deliveryOmitted").getString("reason"))
        assertNull(fitRecentEvents(selected, 1, "artifactByteLimit"))
    }

    private fun metadata(sequence: Long): JSONObject =
        json(
            "seq" to sequence,
            "receivedMs" to sequence * 10,
            "eventTime" to sequence * 9,
            "type" to 64,
            "displayId" to 0,
            "windowId" to 7,
            "contentState" to "available",
            "kind" to "notification-state",
        )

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
