package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScopeTest {
    @Test fun collectionScopesNormalizeAndRejectInvalidWireShapes() {
        val scope = UiScope.normalize(json("windows" to JSONArray(listOf(7, -2, 7, 1))))
        assertEquals(listOf(-2, 1, 7), UiScope.ids(scope))
        assertTrue(UiScope.contains(scope, 7))
        assertFalse(UiScope.contains(scope, 8))
        assertTrue(UiScope.explicit(scope))
        assertTrue(UiScope.contains(json("allWindows" to true), 8))
        for (bad in listOf(
            JSONArray(),
            JSONArray(listOf("1")),
            JSONArray(listOf(true)),
            JSONArray(listOf(1.5)),
            JSONArray(listOf(2147483648L)),
        )) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { UiScope.normalize(json("windows" to bad)) }.code)
        }
        for (bad in listOf(
            json("allWindows" to false),
            json("windows" to 1),
            json("window" to 1, "allWindows" to true),
            json(
                "package" to "app",
                "windows" to JSONArray(listOf(1)),
            ),
        )) {
            assertThrows(Rejected::class.java) { UiScope.normalize(bad) }
        }
    }

    @Test fun collectionSelectionKeepsMissingMembersAndUsesTheCurrentFullDirectory() {
        val directory = (1..25).map { window(it, it % 3) }
        val expected =
            directory
                .sortedWith(
                    compareByDescending<JSONObject> {
                        it.getInt("layer")
                    }.thenBy { it.getInt("id") },
                ).map { it.getInt("id") }
        assertEquals(expected, UiScope.selected(json("allWindows" to true), directory))
        assertEquals(listOf(2, 1, 99), UiScope.selected(json("windows" to JSONArray(listOf(99, 1, 2))), directory))
        assertEquals(listOf(26), UiScope.selected(json("allWindows" to true), listOf(window(26))))
        assertThrows(Rejected::class.java) { UiScope.selected(json("window" to 99), directory) }
    }

    @Test fun defaultAndPackageRemainUniqueAndPublishedScopesCompareTheWholeStrategy() {
        val first = window(1).put("active", true)
        val ime = window(2).put("active", true).put("type", "inputMethod")
        assertEquals(listOf(1), UiScope.selected(JSONObject(), listOf(first, ime)))
        assertThrows(Rejected::class.java) { UiScope.selected(JSONObject(), listOf(first, window(3).put("active", true))) }
        val packageScope = json("package" to "app")
        assertThrows(Rejected::class.java) { UiScope.selected(packageScope, listOf(first, window(3))) }
        val unknown = window(3).put("content", json("state" to "rootUnavailable", "packageName" to null))
        assertThrows(Rejected::class.java) { UiScope.selected(packageScope, listOf(first, unknown)) }
        assertEquals(listOf(1), UiScope.selected(packageScope, listOf(first)))
        val selected = UiScope.normalize(json("windows" to JSONArray(listOf(2, 1))))
        val baseline = sampledTree().put("capture", "worker:1").put("selectionScope", selected)
        val condition = UiCondition(json("screenChange" to true))
        condition.published(baseline, UiScope.normalize(json("windows" to JSONArray(listOf(1, 2, 1)))), computedAtMs = 1500L)
        for (different in listOf(JSONObject(), json("window" to 1), json("allWindows" to true), json("windows" to JSONArray(listOf(1))))) {
            assertEquals(
                "scopeMismatch",
                assertThrows(Rejected::class.java) { condition.published(baseline, different, computedAtMs = 1500L) }.code,
            )
        }
    }

    @Test fun virtualDefaultUsesItsFocusedWindowAndPreservesExplicitSelection() {
        val active = window(1, displayId = 6).put("active", true)
        val focused = window(2, layer = 1, displayId = 6).put("focused", true)
        val directory = listOf(active, focused)
        assertEquals(listOf(2), UiScope.selected(JSONObject(), directory))
        assertEquals(listOf(1), UiScope.selected(json("window" to 1), directory))
        assertEquals(listOf(2, 1), UiScope.selected(json("allWindows" to true), directory))

        focused.put("focused", false)
        assertEquals("scopeUnknown", assertThrows(Rejected::class.java) { UiScope.selected(JSONObject(), directory) }.code)
        active.put("focused", true)
        focused.put("focused", true)
        assertEquals("scopeUnknown", assertThrows(Rejected::class.java) { UiScope.selected(JSONObject(), directory) }.code)
    }

    @Test fun virtualDefaultKeepsFocusedSystemWindowsAndDoesNotFallThroughIme() {
        val application = window(1, displayId = 6).put("active", true)
        val system = window(2, displayId = 6).put("type", "system").put("focused", true)
        assertEquals(listOf(2), UiScope.selected(JSONObject(), listOf(application, system)))

        val ime = window(3, displayId = 6).put("type", "inputMethod").put("focused", true)
        assertEquals(
            "scopeUnknown",
            assertThrows(Rejected::class.java) { UiScope.selected(JSONObject(), listOf(application, ime)) }.code,
        )
        assertEquals(listOf(1), UiScope.selected(json("window" to 1), listOf(application, ime)))
    }

    @Test fun oneUnreadRootPreventsCompleteTreeAndGoneAcrossTheForest() {
        val tree = sampledTree(nodes = listOf(node("root", "Ready")))
        tree.getJSONArray("scope").put(
            json(
                "window" to 2,
                "state" to "failed",
                "package" to null,
                "problem" to json("code" to "windowUnavailable"),
            ),
        )
        assertFalse(completeTree(tree))
        val gone = UiCondition(json("gone" to true, "selector" to json("text" to "Saving")))
        assertFalse(gone.evaluate(tree, computedAtMs = 1500L).matched)
    }

    private fun window(
        id: Int,
        layer: Int = 0,
        displayId: Int = 0,
    ): JSONObject =
        json(
            "id" to id,
            "displayId" to displayId,
            "layer" to layer,
            "active" to false,
            "focused" to false,
            "type" to "application",
            "content" to json("state" to "notRead", "packageName" to "app"),
        )
}
