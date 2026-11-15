package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeActionsTest {
    @Test fun labelFailuresAndUtf8LimitsKeepTheAdvertisedIdentity() {
        val gaps = JSONArray()
        val custom = NodeFacts.actionFacts(CUSTOM, 0, gaps) { "分享" }
        assertEquals(CUSTOM, custom.getInt("id"))
        assertEquals("action-10000000", custom.getString("name"))
        assertEquals("分享", custom.getString("label"))
        val failed = NodeFacts.actionFacts(16, 1, gaps) { throw IllegalStateException("getter") }
        assertEquals(16, failed.getInt("id"))
        assertEquals("click", failed.getString("name"))
        assertTrue(failed.isNull("label"))
        val long = "\u0000".repeat(Limits.TEXT_BYTES - 4) + "😀" + "x"
        val limited = NodeFacts.actionFacts(CUSTOM, 2, gaps) { long }
        assertEquals(Limits.TEXT_BYTES, limited.getString("label").toByteArray().size)
        assertTrue(limited.getString("label").endsWith("😀"))
        assertEquals("actions[1].label", gaps.getJSONObject(0).getString("field"))
        assertEquals("actions[2].label", gaps.getJSONObject(1).getString("field"))
        assertEquals(long.length, gaps.getJSONObject(1).getInt("length"))
        assertTrue(NodeFacts.actionFacts(CUSTOM, 0, JSONArray()) { null }.isNull("label"))
        assertEquals("", NodeFacts.actionFacts(CUSTOM, 0, JSONArray()) { "" }.getString("label"))
    }

    @Test fun currentExactLabelAndExplicitIdHaveDifferentCompletenessRequirements() {
        val target = node("e1").put("actions", JSONArray(listOf(advertisement(CUSTOM, "Share"), advertisement(16, "share"))))
        assertEquals(CUSTOM, NodeActions.resolve(target, json("actionLabel" to "Share")))
        assertEquals(16, NodeActions.resolve(target, json("actionLabel" to "share")))
        assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionLabel" to "SHARE")) }
        target.getJSONArray("actions").put(advertisement(32, "Share"))
        assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionLabel" to "Share")) }
        target.put("unavailable", JSONArray(listOf(json("field" to "actions[1].label", "reason" to "truncated"))))
        assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionLabel" to "share")) }
        assertEquals(CUSTOM, NodeActions.resolve(target, json("actionId" to CUSTOM)))
        assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionId" to 8192)) }
        target.put("actions", JSONArray(listOf(advertisement(32, "Share"))))
        target.put("unavailable", JSONArray())
        assertEquals(32, NodeActions.resolve(target, json("actionLabel" to "Share")))
    }

    @Test fun knownParameterizedActionsCannotUseAnOverriddenLabelOrBecomeIndependentTargets() {
        for (id in listOf(2097152, 131072, 16908383, 256, 512, 1024, 2048, 16908343, 16908349, 16908354, 16908362, 16908382)) {
            val target = node("e1").put("actions", JSONArray(listOf(advertisement(id, "Safe"))))
            assertEquals(id == UiAction.RANGE.platformId, UiSemantics.publicTarget(target))
            val choices =
                listOf(
                    json("actionId" to id),
                    json("actionLabel" to "Safe"),
                    json("actionName" to UiSemantics.actionName(id)),
                )
            for (choice in choices) {
                assertEquals("actionUnsupported", assertThrows(Rejected::class.java) { NodeActions.resolve(target, choice) }.code)
            }
        }
    }

    @Test fun exactCurrentNamesDoNotDependOnLabelsOrDeduplicateAdvertisements() {
        val target = node("e1").put("actions", testActions("context-click", "action-10000000"))
        target.getJSONArray("unavailable").put(json("field" to "actions[0].label", "reason" to "IllegalStateException"))
        assertEquals(16908348, NodeActions.resolve(target, json("actionName" to "context-click")))
        assertEquals(CUSTOM, NodeActions.resolve(target, json("actionName" to "action-10000000")))
        for (name in listOf("Context-click", " context-click", "click")) {
            assertEquals("actionName", assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionName" to name)) }.code)
        }
        target.getJSONArray("actions").put(advertisement(16908348, "Different label"))
        val duplicate = assertThrows(Rejected::class.java) { NodeActions.resolve(target, json("actionName" to "context-click")) }
        assertEquals("actionName", duplicate.code)
        assertEquals(16908348, NodeActions.resolve(target, json("actionId" to 16908348)))
    }

    @Test fun ordinaryContextClickKeepsItsUsableRefAndExplicitAction() {
        val target = node("target", "Context").put("actions", testActions("context-click"))
        UiSemantics.project(listOf(target))
        val usable = UiRefs().replace(sampledTree(nodes = listOf(target)))
        assertTrue(usable.values.any { it === target })
        assertTrue(target.getBoolean("refAvailable"))
        assertFalse(UiSemantics.publicTarget(target))
        val id = NodeActions.resolve(target, json("actionName" to "context-click"))
        assertEquals(16908348, id)
        NodeActions.requireReady(target, id)
    }

    @Test fun explicitChoicesAreValidatedAtTheWorkerBoundary() {
        for (choice in listOf(
            json(),
            json("actionId" to 16, "actionLabel" to "click"),
            json("actionId" to 16, "actionName" to "click"),
            json("actionLabel" to "click", "actionName" to "click"),
            json("actionName" to ""),
            json("actionName" to true),
            json("actionLabel" to ""),
            json("actionId" to true),
            json(
                "actionId" to 16.0,
            ),
            json("actionId" to "16"),
            json("actionId" to 2147483648L),
        )) {
            assertThrows(Rejected::class.java) { NodeActions.validate("action", choice.put("ref", "e1")) }
        }
        NodeActions.validate("action", json("ref" to "e1", "actionId" to Int.MIN_VALUE))
        NodeActions.validate("action", json("ref" to "e1", "actionLabel" to " Share "))
        NodeActions.validate("action", json("ref" to "e1", "actionName" to "context-click"))
        NodeActions.validate("reveal", json("ref" to "e1"))
        assertThrows(Rejected::class.java) { NodeActions.validate("reveal", json("ref" to "e1", "actionId" to 16)) }
        assertThrows(Rejected::class.java) { NodeActions.validate("reveal", json("ref" to "e1", "actionName" to "context-click")) }
        assertThrows(Rejected::class.java) { NodeActions.validate("action", json("actionId" to 16)) }
    }

    @Test fun revealAloneAdmitsOffscreenGeometryAndImeStillRequiresFocus() {
        val target = node("e1").put("visible", false).put("bounds", JSONArray(listOf(0, 100, 5, 100)))
        NodeActions.requireReady(target, NodeActions.SHOW_ON_SCREEN)
        assertThrows(Rejected::class.java) { NodeActions.requireReady(target, CUSTOM) }
        target.put("visible", true)
        assertThrows(Rejected::class.java) { NodeActions.requireReady(target, UiAction.IME.platformId) }
        target.put("focused", true)
        NodeActions.requireReady(target, UiAction.IME.platformId)
        target.put("enabled", false)
        assertThrows(Rejected::class.java) { NodeActions.requireReady(target, NodeActions.SHOW_ON_SCREEN) }
    }

    @Test fun customTargetsKeepTheirOwnNameAndMarksWhileDefaultShowDoesNotChangeNameAggregation() {
        val parent = node("parent").put("clickable", true)
        val custom = node("custom", "Share", "parent").put("actions", JSONArray(listOf(advertisement(CUSTOM, null))))
        UiSemantics.project(listOf(parent, custom))
        assertEquals("", parent.getJSONObject("view").getString("name"))
        assertTrue(custom.getJSONObject("view").isNull("selectionTarget"))
        assertTrue(UiSemantics.publicTarget(custom))
        custom.put("refAvailable", true)
        assertEquals(listOf("custom"), ImageMarks.from(sampledTree(nodes = listOf(custom)), 100, 100, 100, 100).boxes.map { it.ref })
        custom.put("actions", testActions("focus", "select", "action-40", "show-on-screen", "context-click"))
        UiSemantics.project(listOf(parent, custom))
        assertFalse(UiSemantics.publicTarget(custom))
        assertEquals("Share", parent.getJSONObject("view").getString("name"))
        assertEquals("parent", custom.getJSONObject("view").getString("selectionTarget"))
    }

    @Test fun labelChangesAffectObservationButNeverTheRefIdentity() {
        val target = node("e1", "Share").put("actions", JSONArray(listOf(advertisement(CUSTOM, "Old"))))
        UiSemantics.project(listOf(target))
        val original = copy(target)
        val before = sampledTree(nodes = listOf(original))
        target.getJSONArray("actions").getJSONObject(0).put("label", "New")
        UiSemantics.project(listOf(target))
        val after = sampledTree(2, listOf(target))
        assertEquals(UiSemantics.identity(original), UiSemantics.identity(target))
        assertNotEquals(UiSnapshot.signature(before), UiSnapshot.signature(after))
        assertEquals("changed", UiEffect.compare(before, after, original).getString("state"))
        target.put("unavailable", JSONArray(listOf(json("field" to "actions[0].label", "reason" to "truncated"))))
        val unknown = UiEffect.compare(before, after, original).getJSONArray("unknownFields")
        assertTrue((0 until unknown.length()).any { unknown.getString(it) == "actions" })
        val refs = UiRefs(10)
        refs.replace(before)
        val held = before.getJSONArray("nodes").getJSONObject(0)
        refs.published(1, listOf(held))
        refs.replace(after)
        assertEquals(held.getString("ref"), target.getString("ref"))
    }

    private fun advertisement(
        id: Int,
        label: String?,
    ): JSONObject = NodeFacts.actionFacts(id, 0, JSONArray()) { label }

    companion object {
        private const val CUSTOM = 268435456
    }
}
