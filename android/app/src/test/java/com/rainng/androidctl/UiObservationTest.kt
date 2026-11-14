package com.rainng.androidctl

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiObservationTest {
    @Test fun managementAndUnknownSourcesCannotAdmitContent() {
        assertEquals("protected", assertThrows(Rejected::class.java) { requireExternalRoot("androidctl", "androidctl") }.code)
        for (name in listOf(null, "")) {
            assertEquals("sourceUnknown", assertThrows(Rejected::class.java) { requireExternalRoot(name, "androidctl") }.code)
        }
        requireExternalRoot("moe.shizuku.privileged.api", "androidctl")
        requireExternalRoot("example.app", "androidctl")
    }

    @Test fun absenceNeedsDispatchPriorPresenceAndTheSameConnection() {
        val before = json("connection" to 7, "windows" to JSONArray(listOf(json("id" to 1))))
        assertTrue(windowAbsent(1, before, true, 7, listOf(2)))
        assertFalse(windowAbsent(1, before, true, 7, listOf(1)))
        assertFalse(windowAbsent(1, before, true, 8, listOf(2)))
        assertFalse(windowAbsent(1, before, false, 7, listOf(2)))
        assertFalse(windowAbsent(1, json("connection" to 7, "windows" to JSONArray()), true, 7, listOf(2)))
        assertFalse(windowAbsent(null, before, true, 7, listOf(2)))
        assertFalse(windowAbsent(1, null, true, 7, listOf(2)))
    }

    @Test fun settlementAndObservedChangeUseTheSameSignatureWithoutExpandingItsFields() {
        val target = node("e1", "Ready").put("hint", "Old").put("password", false).put("checkedModel", "binary")
        target.put("actions", JSONArray(listOf("click", "focus")))
        UiSemantics.project(listOf(target))
        val before =
            json(
                "connection" to 1,
                "scope" to json("window" to 1, "package" to "fixture"),
                "nodes" to JSONArray(listOf(target)),
                "windows" to JSONArray(),
                "partial" to false,
            )
        for ((field, value) in listOf("hint" to "New", "password" to true, "checkedModel" to "triState")) {
            val after = copy(before)
            after.getJSONArray("nodes").getJSONObject(0).put(field, value)
            assertEquals("unchanged", ObservedChange.compare(before, after).getString("state"))
            assertEquals(UiSnapshot.signature(before), UiSnapshot.signature(after))
        }
        val reordered = copy(before)
        reordered.getJSONArray("nodes").getJSONObject(0).put("actions", JSONArray(listOf("focus", "click")))
        assertEquals("changed", ObservedChange.compare(before, reordered).getString("state"))
        assertNotEquals(UiSnapshot.signature(before), UiSnapshot.signature(reordered))
    @Test fun refAssignmentSequenceAndCoverageDoNotChangeTheImageSignature() {
        val nodes =
            listOf(
                node("root").put("drawingOrder", 0),
                node("target", "Target", "root").put("drawingOrder", 0).put("clickable", true),
                node("overlay", "Overlay", "root").put("drawingOrder", 1).put("clickable", true),
            )
        UiSemantics.project(nodes)
        val collected = sampledTree(nodes = nodes)
        val beforeAssembly = UiSnapshot.signature(collected)
        val refs = UiRefs(10)
        refs.replace(collected)
        collected.put("sequence", 2)
        UiSnapshot.coverage(nodes)
        assertEquals("e10", nodes[0].getString("ref"))
        assertEquals("e10", nodes[1].getString("parent"))
        assertEquals(nodes[2].getString("ref"), nodes[1].getString("covered"))
        assertEquals(beforeAssembly, UiSnapshot.signature(collected))
    }

    @Test fun coverageKeepsTheFirstCoveringSiblingInCollectionOrder() {
        val target = node("target", parent = "root").put("clickable", true).put("drawingOrder", 0)
        val hidden = node("hidden", parent = "root").put("clickable", true).put("visible", false).put("drawingOrder", 1)
        val notClickable = node("not-clickable", parent = "root").put("drawingOrder", 1)
        val empty =
            node("empty", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 1)
                .put("bounds", JSONArray(listOf(50, 50, 50, 50)))
        val inverted =
            node("inverted", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 1)
                .put("bounds", JSONArray(listOf(60, 60, 40, 40)))
        val first = node("first", parent = "root").put("clickable", true).put("drawingOrder", 1)
        val highest = node("highest", parent = "root").put("clickable", true).put("drawingOrder", 2)
        val nodes = listOf(node("root"), target, hidden, notClickable, empty, inverted, first, highest)
        UiSemantics.project(nodes)

        UiSnapshot.coverage(nodes)

        assertEquals("first", target.getString("covered"))
    }

    @Test fun coverageChecksZeroAreaTargetsWithHalfOpenCoveringBounds() {
        val inside =
            node("inside", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 0)
                .put("bounds", JSONArray(listOf(50, 50, 50, 50)))
        val right =
            node("right", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 0)
                .put("bounds", JSONArray(listOf(100, 50, 100, 50)))
        val bottom =
            node("bottom", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 0)
                .put("bounds", JSONArray(listOf(50, 100, 50, 100)))
        val overlay =
            node("overlay", parent = "root")
                .put("clickable", true)
                .put("drawingOrder", 1)
                .put("bounds", JSONArray(listOf(50, 50, 100, 100)))
        val nodes = listOf(node("root"), inside, right, bottom, overlay)
        UiSemantics.project(nodes)

        UiSnapshot.coverage(nodes)

        assertEquals("overlay", inside.getString("covered"))
        assertFalse(right.has("covered"))
        assertFalse(bottom.has("covered"))
    }

    @Test fun platformFeedbackParticipatesInCompleteObservationChanges() {
        val target = node("e1", "Quantity")
        UiSemantics.project(listOf(target))
        val before = json("nodes" to JSONArray(listOf(target)), "windows" to JSONArray(), "partial" to false)
        val changes =
            listOf(
                "error" to "Address is incomplete",
                "contentInvalid" to true,
                "rangeInfo" to json("current" to 35),
                "collectionInfo" to json("rows" to 2),
                "collectionItemInfo" to json("rowIndex" to 1),
            )
        for ((field, value) in changes) {
            val after = copy(before)
            after.getJSONArray("nodes").getJSONObject(0).put(field, value)
            assertNotEquals(UiSnapshot.signature(before), UiSnapshot.signature(after))
            assertEquals(UiSnapshot.signature(after), UiSnapshot.signature(copy(after)))
        }
    }

    @Test fun parentAddressesIncludeTheirWindowWhileRefRenumberingDoesNotChangeFacts() {
        val nodes =
            listOf(
                node("p1").put("sourceId", "same").put("windowId", 1),
                node("p2").put("sourceId", "same").put("windowId", 2),
                node("child", parent = "p1"),
            )
        UiSemantics.project(nodes)
        val before = sampledTree(nodes = nodes)
        val renumbered = copy(before)
        renumbered.getJSONArray("nodes").getJSONObject(0).put("ref", "new-parent")
        renumbered.getJSONArray("nodes").getJSONObject(2).put("parent", "new-parent")
        assertEquals(UiSnapshot.signature(before), UiSnapshot.signature(renumbered))
        val reparented = copy(before)
        reparented.getJSONArray("nodes").getJSONObject(2).put("parent", "p2")
        assertNotEquals(UiSnapshot.signature(before), UiSnapshot.signature(reparented))
    }

    @Test fun endpointChangeRequiresCompleteObservationsInTheSameConnectionAndScope() {
        val before =
            json(
                "connection" to 7,
                "scope" to json("window" to 1, "package" to "fixture"),
                "nodes" to JSONArray(listOf(node("a", "Original").put("checked", "false").put("checkedModel", "binary"))),
                "windows" to JSONArray(),
                "partial" to false,
            )
        UiSemantics.project(before.getJSONArray("nodes").objects())
        val after = copy(before)
        after.getJSONArray("nodes").getJSONObject(0).put("ref", "new-ref")
        assertEquals("unchanged", ObservedChange.compare(before, after).getString("state"))
        after.getJSONArray("nodes").getJSONObject(0).put("text", "Different")
        assertEquals("changed", ObservedChange.compare(before, after).getString("state"))
        after.put("partial", true)
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        assertEquals("unknown", ObservedChange.compare(after, before).getString("state"))
        after.put("partial", false)
        after.put("connection", 8)
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        after.put("connection", 7).getJSONObject("scope").put("window", 2)
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        assertEquals("unknown", ObservedChange.compare(null, after).getString("state"))
        assertEquals("unknown", ObservedChange.compare(before, null).getString("state"))
        assertFalse(ObservedChange.compare(before, after).has("comparableFields"))
    }
}
