package com.rainng.androidctl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NodeSelectionTest {
    @Test fun utf16RequestKeepsDirectionButPlatformIntervalIsNormalized() {
        val args = json("ref" to "e7", "start" to 6, "end" to 2)
        NodeSelection.validate(args)
        assertEquals(6, NodeSelection.request(args).getInt("start"))
        assertEquals(2, NodeSelection.start(args))
        assertEquals(6, NodeSelection.end(args))
        val facts = NodeSelection.facts("AB😀中文Z", 6, 2)
        assertEquals("😀中文", facts.getString("selectedText"))
        assertEquals("matches", NodeSelection.verification(args, facts))
    }

    @Test fun onlyAChangedKnownMismatchWithAKnownPlatformResultIsFailed() {
        val args = json("ref" to "e7", "start" to 1, "end" to 2)
        val before = NodeSelection.facts("abc", 0, 0)
        val cases =
            listOf(
                Triple(NodeSelection.facts("abc", 2, 1), Outcome.UNKNOWN, Outcome.DONE),
                Triple(before, Outcome.DONE, Outcome.UNKNOWN),
                Triple(NodeSelection.facts("abc", 0, 1), Outcome.DONE, Outcome.FAILED),
                Triple(NodeSelection.facts("abc", 0, 1), Outcome.UNKNOWN, Outcome.UNKNOWN),
                Triple(NodeSelection.facts(null, -1, -1), Outcome.DONE, Outcome.UNKNOWN),
            )
        for ((after, platform, expected) in cases) assertEquals(expected, NodeSelection.outcome(args, before, after, platform))
    }

    @Test fun invalidEndpointsAndSelectorRequestsAreRejected() {
        val requests =
            listOf(
                json("start" to 0, "end" to 1),
                json("ref" to "e7", "start" to -1, "end" to 1),
                json("ref" to "e7", "start" to true, "end" to 1),
                json("ref" to "e7", "start" to 0, "end" to 2147483648L),
            )
        for (args in requests) {
            assertThrows(Rejected::class.java) { NodeSelection.validate(args) }
        }
    }

    @Test fun verifiedSelectionKeepsItsDoneOutcomeAndTheUnknownPlatformProtocolDiagnostic() {
        val args = json("ref" to "e7", "start" to 1, "end" to 2)
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), null, actionCallbackProblem(IllegalStateException("Trailing bytes")))
        val state = NodeSelection.outcome(args, NodeSelection.facts("abc", 0, 0), NodeSelection.facts("abc", 1, 2), receipt.classify())
        val response =
            JSONObject(encodeWorkerResult(outcome("select", state, data = json("verification" to "matches", "platform" to receipt.json()))))
                .getJSONObject("result")
        assertEquals(Outcome.DONE, response.getString("result"))
        assertEquals(
            "actionProtocol",
            response
                .getJSONObject("data")
                .getJSONObject("platform")
                .getJSONObject("callbackError")
                .getString("code"),
        )
    }

    @Test fun samePackageDoesNotSubstituteForTheCurrentInputFocusAddress() {
        val original = json("packageName" to "pkg", "sourceId" to "field-a", "windowId" to 7, "focused" to true)
        assertEquals("field-a", requireInputFocusAddress(original, copy(original)).getString("sourceId"))
        val focusedNodes =
            listOf(
                copy(original).put("sourceId", "field-b"),
                copy(original).put("windowId", 8),
                copy(original).put("focused", false),
            )
        for (focused in focusedNodes) {
            assertEquals("inputFocus", assertThrows(Rejected::class.java) { requireInputFocusAddress(original, focused) }.code)
        }
    }

    @Test fun selectedPreviewIsBoundedWithoutChangingTheRequestedInterval() {
        val text = "A".repeat(511) + "🦊" + "B".repeat(5000)
        val facts = NodeSelection.facts(text, 0, text.length)
        assertEquals(text.length, facts.getInt("end"))
        assertEquals("A".repeat(511), facts.getString("selectedText"))
        assertEquals(true, facts.getBoolean("selectedTextTruncated"))
    }
}
