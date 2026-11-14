package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeEncodingTest {
    @Test fun defaultsAreOmittedWithoutChangingUnknownValuesOrActionPositions() {
        val facts =
            copy(NodeEncoding.defaults)
                .put("ref", "e1")
                .put("parent", JSONObject.NULL)
                .put("heading", JSONObject.NULL)
                .put("description", "")
                .put(
                    "unavailable",
                    JSONArray(
                        listOf("heading", "text", "actions[0].label").map { field ->
                            json("field" to field, "reason" to "IllegalStateException")
                        },
                    ),
                ).put(
                    "actions",
                    JSONArray(
                        listOf(32 to null, 16 to "", 16 to null, 268435456 to "分享").map { (id, label) ->
                            json("id" to id, "name" to UiSemantics.actionName(id), "label" to label)
                        },
                    ),
                )
        val original = facts.toString()
        val encoded = NodeEncoding.node(facts)
        assertEquals(original, facts.toString())
        assertEquals(listOf(32, 16, 16, 268435456), (0 until 4).map(encoded.getJSONArray("actions")::getInt))
        assertEquals(structure(json("1" to "", "3" to "分享")), structure(encoded.getJSONObject("actionLabels")))
        assertEquals(structure(facts.getJSONArray("unavailable")), structure(encoded.getJSONArray("unavailable")))
        assertTrue(encoded.has("heading"))
        assertTrue(encoded.isNull("heading"))
        assertEquals("", encoded.getString("description"))
        assertFalse(encoded.has("text"))
        assertFalse(encoded.has("visible"))
        assertFalse(encoded.has("checked"))
        assertEquals(0, NodeEncoding.node(NodeEncoding.defaults).length())
    }

    @Test fun relationExclusionUsesTheSameFactsWithoutAssigningDerivedValues() {
        val facts = node("sample", "Target", "sample-parent")
        val fresh = copy(facts).put("ref", "target").put("parent", JSONObject.NULL)
        val encoded = NodeEncoding.node(facts, includeRelations = false)
        assertEquals(structure(encoded), structure(NodeEncoding.node(fresh, includeRelations = false)))
        for (field in listOf("ref", "parent", "view", "row", "refAvailable")) assertFalse(encoded.has(field))
        assertEquals("sample-parent", facts.getString("parent"))
    }
}
