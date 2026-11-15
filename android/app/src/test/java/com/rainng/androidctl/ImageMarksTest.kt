package com.rainng.androidctl

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageMarksTest {
    @Test fun publicTargetsUseBothAxesAndClipToTheDeliveredImage() {
        val target =
            node("e123456789")
                .put("clickable", true)
                .put("refAvailable", true)
                .put("bounds", JSONArray(listOf(-3, 2, 1922, 1078)))
        val marks = ImageMarks.from(sampledTree(nodes = listOf(target)), 1921, 1079, 1280, 719)
        val box = marks.boxes.single()
        assertEquals("e123456789", box.ref)
        assertEquals(0f, box.left)
        assertEquals(1280f, box.right)
        assertEquals(2 * 719f / 1079, box.top)
        assertEquals(1078 * 719f / 1079, box.bottom)
        assertEquals(1, marks.metadata().getInt("count"))
    }

    @Test fun namedPublicActionsAreTargetsButPlainRefsAndUnusableFactsAreNot() {
        val nodes =
            listOf("expand", "collapse", "dismiss").map { action ->
                node(action).put("actions", testActions(action)).put("refAvailable", true)
            } +
                listOf(
                    node("plain").put("refAvailable", true),
                    node("context-only").put("actions", testActions("context-click")).put("refAvailable", true),
                    node("no-ref").put("clickable", true),
                    node("hidden").put("clickable", true).put("refAvailable", true).put("visible", false),
                    node("unknown-bounds")
                        .put("clickable", true)
                        .put("refAvailable", true)
                        .put("unavailable", JSONArray(listOf(json("field" to "bounds", "reason" to "platform")))),
                    node("outside").put("clickable", true).put("refAvailable", true).put("bounds", JSONArray(listOf(200, 200, 220, 220))),
                )
        val marks = ImageMarks.from(sampledTree(nodes = nodes).put("partial", true), 100, 100, 100, 100)
        assertEquals(listOf("expand", "collapse", "dismiss"), marks.boxes.map { it.ref })
        assertTrue(marks.metadata().getBoolean("partial"))
        assertEquals(0, marks.omitted)
    }

    @Test fun targetLimitPreservesSourceOrderAndReportsOnlyOmittedEligibleTargets() {
        val context = (0 until 50).map { node("context$it").put("actions", testActions("context-click")).put("refAvailable", true) }
        val nodes = context + (0 until 43).map { node("e$it").put("scrollable", true).put("refAvailable", true) }
        val tree = sampledTree(17, nodes)
        val marks = ImageMarks.from(tree, 100, 100, 100, 100)
        assertEquals((0 until 40).map { "e$it" }, marks.boxes.map { it.ref })
        assertEquals(3, marks.omitted)
        assertEquals(structure(observationSource(tree)), structure(marks.metadata().getJSONObject("source")))
        assertFalse(marks.metadata().has("nodes"))
    }

    @Test fun photoRefKeepsTheSharedTopLeftCornerBeforeItsContainer() {
        val container =
            node("e123456789")
                .put("scrollable", true)
                .put("refAvailable", true)
                .put("bounds", JSONArray(listOf(0, 0, 720, 1000)))
        val photo =
            node("e987654321")
                .put("clickable", true)
                .put("refAvailable", true)
                .put("bounds", JSONArray(listOf(0, 0, 180, 180)))
        val marks = ImageMarks.from(sampledTree(nodes = listOf(container, photo)), 720, 1000, 720, 1000)

        val labels = marks.labels(720, 1000).associateBy { it.ref }
        val photoLabel = labels.getValue("e987654321")
        val containerLabel = labels.getValue("e123456789")
        assertEquals(0f, photoLabel.left)
        assertEquals(0f, photoLabel.top)
        assertTrue(containerLabel.left >= photoLabel.right)
        assertEquals(0f, containerLabel.top)
        assertEquals(listOf("e123456789", "e987654321"), marks.boxes.map { it.ref })
    }

    @Test fun smallerTargetRefIsPaintedLastWhenEveryContainerCornerOverlapsIt() {
        val photo =
            node("e987654321")
                .put("clickable", true)
                .put("refAvailable", true)
                .put("bounds", JSONArray(listOf(0, 0, 32, 12)))
        val container =
            node("e123456789")
                .put("scrollable", true)
                .put("refAvailable", true)
                .put("bounds", JSONArray(listOf(0, 0, 128, 20)))
        val marks = ImageMarks.from(sampledTree(nodes = listOf(photo, container)), 128, 20, 128, 20)

        val labels = marks.labels(128, 20)
        assertEquals(listOf("e123456789", "e987654321"), labels.map { it.ref })
        assertEquals(labels.first().left, labels.last().left)
        assertEquals(labels.first().top, labels.last().top)
        assertEquals(labels.first().right, labels.last().right)
        assertEquals(labels.first().bottom, labels.last().bottom)
    }

    @Test fun noAssociatedTreeDoesNotBorrowAnyOtherObservation() {
        for (observation in listOf(null, json("treeRequested" to false))) {
            val marks = ImageMarks.from(observation, 100, 100, 100, 100)
            assertTrue(marks.boxes.isEmpty())
            assertTrue(marks.metadata().isNull("source"))
            assertEquals("No associated node observation", marks.metadata().getString("reason"))
        }
        val empty = ImageMarks.from(sampledTree(), 100, 100, 100, 100)
        assertEquals(1, empty.metadata().getJSONObject("source").getInt("sequence"))
        assertEquals("No visible public targets with usable refs and bounds", empty.metadata().getString("reason"))
    }

    @Test fun marksAreExplicitImageModifiersAtTheWorkerBoundary() {
        ImageMarks.validateRequest("screenshot", json("marks" to true))
        ImageMarks.validateRequest("snapshot", json("marks" to false))
        ImageMarks.validateRequest("snapshot", json("marks" to true, "screenshot" to true))
        ImageMarks.validateRequest("home", json("screenshot" to true))
        for (args in listOf(json("marks" to false), json("marks" to true), json("marks" to true, "screenshot" to true))) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { ImageMarks.validateRequest("home", args) }.code)
        }
        for (args in listOf(json("marks" to true), json("marks" to "true", "screenshot" to true))) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { ImageMarks.validateRequest("snapshot", args) }.code)
        }
    }
}
