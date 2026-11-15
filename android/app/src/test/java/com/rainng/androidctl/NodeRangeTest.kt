package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeRangeTest {
    @Test fun requestBoundaryRejectsCoercionAndFloatOverflow() {
        for (value in listOf(null, true, "0.1", Double.MAX_VALUE, JSONArray())) {
            assertThrows(Rejected::class.java) { NodeRange.validate(json("ref" to "e1", "value" to value)) }
        }
        for (args in listOf(json("value" to 1), json("ref" to "e1", "value" to 1, "selector" to json()))) {
            assertThrows(Rejected::class.java) { NodeRange.validate(args) }
        }
        val args = json("ref" to "e1", "value" to 0.1)
        NodeRange.validate(args)
        assertEquals(0.1f, NodeRange.platformValue(args))
        assertEquals(0.1, args.getDouble("value"), 0.0)
        assertEquals(0.1f.toDouble(), JSONObject(NodeRange.facts(1, 0f, 1f, 0.1f).toString()).getDouble("current"), 0.0)
        NodeRange.validate(json("ref" to "e1", "value" to Float.MAX_VALUE.toDouble()))
    }

    @Test fun platformRangeFactsPreserveSpecialValuesAndUnknownTypeInJson() {
        val facts = NodeRange.facts(97, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NaN)
        val decoded = JSONObject(facts.toString())
        assertEquals(97, decoded.getInt("type"))
        assertEquals("-Infinity", decoded.get("min"))
        assertEquals("Infinity", decoded.get("max"))
        assertEquals("NaN", decoded.get("current"))
        val target = target().put("rangeInfo", decoded)
        NodeRange.requireWithin(target, Float.MAX_VALUE)
        NodeRange.requireWithin(target, -Float.MAX_VALUE)
        assertTrue(UiAction.RANGE.ready(target))
    }

    @Test fun onlyCurrentComparableBoundsConstrainTheActualFloat() {
        val target = target()
        for ((min, max) in listOf(0f to 1f, Float.NEGATIVE_INFINITY to 1f, 0f to Float.POSITIVE_INFINITY)) {
            target.put("rangeInfo", NodeRange.facts(2, min, max, Float.NaN))
            NodeRange.requireWithin(target, 0.1f)
        }
        for ((min, max) in listOf(
            Float.NaN to 1f,
            0f to Float.NaN,
            2f to 1f,
            Float.POSITIVE_INFINITY to Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY to Float.NEGATIVE_INFINITY,
        )) {
            target.put("rangeInfo", NodeRange.facts(0, min, max, 0f))
            assertThrows(Rejected::class.java) { NodeRange.requireWithin(target, 0.1f) }
        }
        target.put("rangeInfo", NodeRange.facts(0, 0f, 1f, 0f))
        assertThrows(Rejected::class.java) { NodeRange.requireWithin(target, 2f) }
        target.put("rangeInfo", JSONObject.NULL)
        assertThrows(Rejected::class.java) { NodeRange.requireWithin(target, 0f) }
    }

    @Test fun readbackComparesTheSentFloatWithoutQuantizationOrTolerance() {
        val target = target().put("rangeInfo", NodeRange.facts(1, 0f, 1f, 0.1f))
        val args = json("value" to 0.1)
        assertEquals(VerificationState.MATCHES, UiVerification.evaluate(UiAction.RANGE, args, target).state)
        assertFalse(UiAction.RANGE.alreadySatisfied(args, target))
        target.put("rangeInfo", NodeRange.facts(0, 0f, 100f, 12f))
        val differs = UiVerification.evaluate(UiAction.RANGE, json("value" to 12.5), target)
        assertEquals(VerificationState.DIFFERS, differs.state)
        assertEquals(12.0, differs.facts.getDouble("actualValue"), 0.0)
        target.put("rangeInfo", NodeRange.facts(97, -1f, 2f, 0.1f))
        assertEquals(VerificationState.MATCHES, UiVerification.evaluate(UiAction.RANGE, args, target).state)
    }

    @Test fun lastUnavailableCheckReplacesEarlierActualValueAndKeepsDispatchFacts() {
        val target = target().put("rangeInfo", NodeRange.facts(0, 0f, 20f, 12f))
        val initial =
            outcome(
                "range",
                data =
                    json(
                        "platformValue" to 12.5f,
                        "beforeRange" to target.get("rangeInfo"),
                        "dispatchStarted" to true,
                    ),
            )
        val differs = UiVerification.verifiedResult(initial, NodeRange.evaluate(json("value" to 12.5), target))
        for (range in listOf(NodeRange.facts(0, 0f, 20f, Float.NaN), null)) {
            target.put("rangeInfo", range ?: JSONObject.NULL)
            val final = UiVerification.verifiedResult(differs, NodeRange.evaluate(json("value" to 12.5), target))
            assertEquals(Outcome.UNKNOWN, final.getString("result"))
            val data = final.getJSONObject("data")
            assertFalse(data.has("actualValue"))
            assertTrue(data.getBoolean("dispatchStarted"))
            assertTrue(data.has("beforeRange"))
            assertTrue(data.has("afterRange"))
        }
        val lost =
            UiVerification.verifiedResult(
                differs,
                Verification(facts = json("verificationError" to "Original root changed"), terminal = true),
            )
        assertFalse(lost.getJSONObject("data").has("afterRange"))
        assertFalse(lost.getJSONObject("data").has("actualValue"))
    }

    @Test fun rangeTargetsKeepTheirNameAndMarksWithoutChangingReadOnlyProgress() {
        val parent = node("parent").put("clickable", true)
        val target = target("target", "Current 0", "parent")
        UiSemantics.project(listOf(parent, target))
        assertEquals("", parent.getJSONObject("view").getString("name"))
        target.put("refAvailable", true)
        assertEquals(listOf("target"), ImageMarks.from(sampledTree(nodes = listOf(target)), 100, 100, 100, 100).boxes.map { it.ref })
        assertEquals("set-progress", target.getJSONArray("actions").getJSONObject(0).getString("name"))
        target.put("actions", JSONArray())
        assertFalse(UiSemantics.publicTarget(target))
        assertFalse(UiAction.RANGE.ready(target))
    }

    @Test fun writeNameExceptionStillRequiresTheSameCompleteRowAndSource() {
        val original = target()
        val after = copy(original)
        after.getJSONObject("view").put("name", "Current 12")
        UiVerification.requireOriginalIdentity(original, after, afterValueWrite = true)
        assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(original, after) }
        after.put("sourceId", "replacement")
        assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(original, after, afterValueWrite = true) }
        val root = node("root")
        val child = target("child", parent = "root")
        assertEquals(1 to "root", nodeRootAddress(listOf(root, child), child))
        root.put("windowId", 2)
        assertEquals(null, nodeRootAddress(listOf(root, child), child))
    }

    private fun target(
        ref: String = "e1",
        text: String = "Current 0",
        parent: String? = null,
    ): JSONObject =
        node(ref, text, parent)
            .put("actions", JSONArray(listOf(NodeFacts.actionFacts(UiAction.RANGE.platformId, 0, JSONArray()) { null })))
            .put("rangeInfo", NodeRange.facts(0, 0f, 20f, 0f))
            .also { UiSemantics.project(listOf(it)) }
}
