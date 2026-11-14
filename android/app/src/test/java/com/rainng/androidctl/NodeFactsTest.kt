package com.rainng.androidctl

import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeFactsTest {
    @Test fun visibilityRequiresPlatformVisibilityAndPositiveAreaInsideTheOwningWindow() {
        fun bounds(
            left: Int,
            top: Int,
            right: Int,
            bottom: Int,
        ): Rect =
            Rect().apply {
                this.left = left
                this.top = top
                this.right = right
                this.bottom = bottom
            }
        val window = bounds(100, 200, 500, 700)
        for (node in listOf(bounds(100, 200, 500, 700), bounds(99, 199, 101, 201), bounds(499, 699, 600, 800))) {
            assertTrue(NodeFacts.visible(true, node, window))
            assertEquals(false, NodeFacts.visible(false, node, window))
        }
        for (node in listOf(
            bounds(100, 700, 500, 700),
            bounds(500, 200, 600, 300),
            bounds(0, 0, 50, 50),
            bounds(100, 200, 100, 700),
            bounds(300, 400, 200, 500),
        )) {
            assertEquals(false, NodeFacts.visible(true, node, window))
        }
    }

    @Test fun actionFactsAndLabelGapsKeepTheSameOrderAcrossPlatformPermutations() {
        val longLabel = "x".repeat(Limits.TEXT_BYTES - 4) + "😀" + "tail"
        val actions =
            listOf(
                Action(268435456) { "分享" },
                Action(32) { throw IllegalStateException("label unavailable") },
                Action(64) { longLabel },
                Action(16) { null },
                Action(1) { "" },
            )
        val first = actionNode(actions)
        val reordered = actionNode(actions.reversed())
        assertEquals(first.toString(), reordered.toString())
        val facts = first.getJSONArray("actions").objects()
        assertEquals(listOf(1, 16, 32, 64, 268435456), facts.map { it.getInt("id") })
        assertEquals("", facts[0].getString("label"))
        assertTrue(facts[1].isNull("label"))
        assertTrue(facts[2].isNull("label"))
        assertEquals(longLabel.dropLast(4), facts[3].getString("label"))
        assertEquals("action-10000000", facts[4].getString("name"))
        assertEquals("分享", facts[4].getString("label"))
        val gaps = first.getJSONArray("unavailable").objects()
        assertEquals(listOf("actions[2].label", "actions[3].label"), gaps.map { it.getString("field") })
        assertEquals(listOf("IllegalStateException", "truncated"), gaps.map { it.getString("reason") })
        assertEquals(longLabel.length, gaps[1].getInt("length"))
        assertEquals(
            UiSnapshot.signature(sampledTree(nodes = listOf(first))),
            UiSnapshot.signature(sampledTree(nodes = listOf(reordered))),
        )
    }

    @Test fun actionOrderAloneDoesNotReportAnObservationChange() {
        val actions = listOf(Action(16) { "Open" }, Action(1) { null }, Action(268435456) { "分享" })
        val first = sampledTree(nodes = listOf(actionNode(actions))).put("windows", JSONArray(listOf(observedWindow())))
        val reordered = sampledTree(2, listOf(actionNode(actions.reversed()))).put("windows", JSONArray(listOf(observedWindow())))
        assertEquals(UiSnapshot.contentSignature(first), UiSnapshot.contentSignature(reordered))
        assertEquals(UiSnapshot.signature(first), UiSnapshot.signature(reordered))
        assertEquals("unchanged", ObservedChange.compare(first, reordered).getString("state"))
    }

    @Test fun completeTextPreservesUnicodeAndCharSequenceContent() {
        for (value in listOf("", "Metadata 汉🙂\"\\\n\uFFFD")) {
            assertEquals(value to false, NodeFacts.limitedText(StringBuilder(value)))
        }
    }

    @Test fun exactUtf8ByteLimitDoesNotTruncate() {
        val value = "汉🙂".repeat(9362) + "é"
        assertEquals(Limits.TEXT_BYTES, value.toByteArray(Charsets.UTF_8).size)
        assertEquals(value to false, NodeFacts.limitedText(value))
    }

    @Test fun overflowKeepsTheLargestCompleteCodePointPrefix() {
        val prefix = "汉🙂".repeat(9362) + "a"
        val value = prefix + "🙂"
        assertEquals(65539, value.toByteArray(Charsets.UTF_8).size)
        assertEquals(prefix to true, NodeFacts.limitedText(value))

        for (suffix in listOf("a", "é", "汉", "🙂")) {
            for (remaining in 0 until suffix.toByteArray(Charsets.UTF_8).size) {
                val asciiPrefix = "x".repeat(Limits.TEXT_BYTES - remaining)
                assertEquals(asciiPrefix to true, NodeFacts.limitedText(asciiPrefix + suffix))
            }
        }
    }

    @Test fun malformedUtf16StillUsesTheEncoderReplacement() {
        val value = "a\uD800b\uDC00c"
        assertEquals("a?b?c" to false, NodeFacts.limitedText(value))
        val prefix = "x".repeat(Limits.TEXT_BYTES - 1)
        assertEquals((prefix + "?") to true, NodeFacts.limitedText(prefix + "\uD800b"))
    }

    private fun actionNode(actions: List<Action>): JSONObject {
        val target = node("e1", "Ready")
        target.put("actions", NodeFacts.readActions(actions, target.getJSONArray("unavailable"), { it.id }, { it.label() }))
        UiSemantics.project(listOf(target))
        return target
    }

    private class Action(
        val id: Int,
        val label: () -> CharSequence?,
    )
}
