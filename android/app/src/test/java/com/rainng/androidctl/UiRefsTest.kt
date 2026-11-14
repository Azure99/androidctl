package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRefsTest {
    @Test fun visibilityAndBoundsKeepDerivedNamesRowsAndRefsButContentChangesReject() {
        val refs = UiRefs()
        val before = namedRow(visible = false)
        val first = refs.replace(before)
        val original = first.getValue("target")
        refs.published(1, first.values)
        val after = namedRow(visible = true)
        val current = refs.replace(after).getValue("target")
        assertEquals(original.getString("ref"), current.getString("ref"))
        assertEquals("Alpha", current.getJSONObject("view").getString("name"))
        assertEquals("Record A", current.getJSONObject("row").getString("label"))
        assertEquals(UiSemantics.identity(original), UiSemantics.identity(current))
        UiVerification.requireOriginalIdentity(original, current)

        for ((name, rowLabel) in listOf("Bravo" to "Record A", "Alpha" to "Record B")) {
            val changedTree = namedRow(visible = true, name = name, rowLabel = rowLabel)
            val changed = refs.replace(changedTree).getValue("target")
            assertNotEquals(original.getString("ref"), changed.getString("ref"))
            assertEquals(
                "changed",
                assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(original, changed) }.code,
            )
        }
    }

    @Test fun optionalMetadataAndItsGapsKeepTheOriginalSelectionAndRef() {
        val refs = UiRefs()
        val first = tree()
        refs.published(1, refs.replace(first).values)
        val original = first.getJSONArray("nodes").getJSONObject(0)
        val second = tree()
        val target = second.getJSONArray("nodes").getJSONObject(0)
        target
            .put("roleDescription", "New role description")
            .put("paneTitle", "New pane")
            .put("tooltipText", "Readable prefix")
            .put("heading", true)
            .put("dataSensitive", true)
            .put("chromeRole", "link")
            .put("targetUrl", "https://example.test/new")
        target.getJSONArray("unavailable").put(json("field" to "tooltipText", "reason" to "truncated", "length" to 70000))
        UiSemantics.project(second.getJSONArray("nodes").objects())
        val usable = refs.replace(second)

        assertEquals(original.getString("ref"), target.getString("ref"))
        assertEquals(UiSemantics.identity(original), UiSemantics.identity(target))
        assertEquals(original.getJSONObject("view").getString("name"), target.getJSONObject("view").getString("name"))
        assertEquals(original.getJSONObject("view").getString("role"), target.getJSONObject("view").getString("role"))
        assertTrue(usable.values.any { it === target })
    }

    @Test fun uniqueSelectionKeepsItsRefAndRewritesRelations() {
        val refs = UiRefs()
        refs.replace(tree())
        val first = tree()
        refs.published(1, refs.replace(first).values)
        val second = tree()
        refs.replace(second)
        val button = second.getJSONArray("nodes").getJSONObject(0)
        val label = second.getJSONArray("nodes").getJSONObject(1)
        assertEquals(first.getJSONArray("nodes").getJSONObject(0).getString("ref"), button.getString("ref"))
        assertEquals(button.getString("ref"), label.getString("parent"))
        assertFalse(button.getJSONObject("view").has("nameSource"))
        assertEquals(button.getString("ref"), label.getJSONObject("view").getString("selectionTarget"))
        assertEquals(button.getString("ref"), second.getJSONArray("missing").getJSONObject(0).getString("ref"))
        assertTrue(button.getBoolean("refAvailable"))
    }

    @Test fun changedSelectionGetsANewRef() {
        val changes: List<(JSONObject) -> Unit> =
            listOf(
                { it.put("sourceId", "new-source") },
                { it.put("windowId", 22) },
                { it.getJSONObject("view").put("name", "Different") },
                { it.getJSONObject("view").put("role", "item") },
                { it.getJSONObject("row").put("label", "Different row") },
                { it.getJSONObject("row").getJSONArray("chain").put(json("row" to 1, "column" to 0)) },
            )
        for (change in changes) {
            val refs = UiRefs()
            val first = tree()
            refs.published(1, refs.replace(first).values)
            val second = tree()
            val target = second.getJSONArray("nodes").getJSONObject(0)
            change(target)
            refs.replace(second)
            assertTrue(target.getBoolean("refAvailable"))
            assertNotEquals(first.getJSONArray("nodes").getJSONObject(0).getString("ref"), target.getString("ref"))
        }
    }

    @Test fun incompleteOrDuplicateIdentityCannotSupplyATarget() {
        for (sameName in listOf(true, false)) {
            val raw = tree()
            val nodes = raw.getJSONArray("nodes")
            val duplicate = copy(nodes.getJSONObject(0)).put("ref", "duplicate")
            if (!sameName) duplicate.getJSONObject("view").put("name", "Other name at same address")
            nodes.put(duplicate)
            val usable = UiRefs().replace(raw)
            assertFalse(usable.containsKey("e1"))
            assertFalse(usable.containsKey("duplicate"))
            assertTrue(usable.containsKey("e2"))
            assertFalse(usable.containsKey("e3"))
            assertTrue(usable.containsKey("e4"))
            assertFalse(usable.containsKey("e5"))
            assertFalse(nodes.getJSONObject(0).getBoolean("refAvailable"))
            assertEquals("Selection identity is not unique", duplicate.getString("refReason"))
            assertEquals("Selection identity is incomplete", nodes.getJSONObject(2).getString("refReason"))
        }
    }

    @Test fun clippedExpansionCannotMakeDescendantsOrOtherBranchesSelectable() {
        val nodes =
            listOf(
                node("parent").put("sourceId", "repeated"),
                node("child", "Child", "parent"),
                node("duplicate").put("sourceId", "repeated").put("childrenIncomplete", true).put("missingChildIndex", 0),
                node("sibling", "Independent"),
            )
        UiSemantics.project(nodes)
        val raw = json("nodes" to JSONArray(nodes), "missing" to JSONArray(), "partial" to true)
        val withoutGap = UiRefs().replace(copy(raw))
        assertTrue(withoutGap.containsKey("child"))
        assertTrue(withoutGap.containsKey("sibling"))
        raw.getJSONArray("missing").put(json("ref" to "duplicate", "reason" to "repeatedSource", "unreadChildren" to 1))

        val usable = UiRefs().replace(raw)
        assertTrue(usable.isEmpty())
        for (node in nodes) {
            assertFalse(node.getBoolean("refAvailable"))
            assertEquals("Repeated source expansion was stopped; uniqueness is unknown", node.getString("refReason"))
        }
    }

    @Test fun uninstalledSamplesDoNotReuseIssuedReferences() {
        val refs = UiRefs()
        val first =
            refs
                .replace(tree())
                .values
                .map { it.getString("ref") }
                .toSet()
        val fresh =
            refs
                .replace(tree())
                .values
                .map { it.getString("ref") }
                .toSet()
        assertTrue(first.intersect(fresh).isEmpty())
    }

    @Test fun bothNineDigitEndpointsRetainRefsAndContinueBeyondNineDigits() {
        for (initial in listOf(100_000_000L, 999_999_999L)) {
            val refs = UiRefs(initial)
            val first = tree()
            refs.published(1, refs.replace(first).values)
            assertEquals("e$initial", first.getJSONArray("nodes").getJSONObject(0).getString("ref"))
            val retained = tree()
            refs.replace(retained)
            assertEquals("e$initial", retained.getJSONArray("nodes").getJSONObject(0).getString("ref"))
            refs.clear()
            val nextLease = tree()
            refs.replace(nextLease)
            // Two incomplete nodes received new refs in the retained observation.
            assertEquals("e${initial + 7}", nextLease.getJSONArray("nodes").getJSONObject(0).getString("ref"))
        }
    }

    @Test fun recentPublishedSamplesKeepTheSameRefAcrossAnAbsentSample() {
        val snapshots = UiSnapshot()
        val first = install(snapshots, listOf(node("target", "Field")))
        val originalRef = first.targets.keys.single()
        repeat(3) {
            assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())
        }
        install(snapshots, emptyList())
        assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)

        val current = install(snapshots, listOf(node("target", "Field")))
        assertEquals(originalRef, current.targets.keys.single())
        assertSame(current.targets.getValue(originalRef), snapshots.target(originalRef))
        snapshots.close(null)
    }

    @Test fun threeSubsequentPublishedSamplesEvictAnAbsentIdentity() {
        val snapshots = UiSnapshot()
        val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        repeat(3) { install(snapshots, emptyList()) }
        val currentRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        assertNotEquals(originalRef, currentRef)
        assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)
        snapshots.close(null)
    }

    @Test fun internalSamplesKeepTheirCurrentRefsWithoutSpendingPublishedHistory() {
        val snapshots = UiSnapshot()
        val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        val otherRef = install(snapshots, listOf(node("other", "Other")), publish = false).targets.keys.single()
        repeat(5) {
            assertEquals(otherRef, install(snapshots, listOf(node("other", "Other")), publish = false).targets.keys.single())
        }
        assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)
        assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())
        snapshots.close(null)
    }

    @Test fun republishingTheSameSequenceDoesNotEvictEarlierPublishedIdentities() {
        val snapshots = UiSnapshot()
        val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        val other = install(snapshots, listOf(node("other", "Other")))
        repeat(5) { snapshots.published(other.tree) }
        assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())
        snapshots.close(null)
    }

    @Test fun releasingASampleKeepsHistoryButClosingTheConnectionClearsItWithoutReissuingRefs() {
        val snapshots = UiSnapshot()
        val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        snapshots.clearSample(null)
        assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)
        assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())

        snapshots.close(null)
        val nextRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        assertTrue(nextRef.removePrefix("e").toLong() > originalRef.removePrefix("e").toLong())
        assertNull(snapshots.targetOrNull(originalRef))
        snapshots.close(null)
    }

    @Test fun historicalRefsDoNotMakeIncompleteOrNonUniqueCurrentTargetsUsable() {
        for (condition in listOf("incomplete", "duplicate", "repeatedSource")) {
            val snapshots = UiSnapshot()
            val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
            val target = node("target", "Field")
            val nodes = mutableListOf(target)
            if (condition == "incomplete") target.put("sourceId", JSONObject.NULL)
            if (condition == "duplicate") nodes.add(copy(target).put("ref", "duplicate"))
            val collected = collectedTree(nodes)
            if (condition == "repeatedSource") {
                collected.observation.getJSONArray("missing").put(json("reason" to "repeatedSource"))
            }
            val unusable = snapshots.assemble(collected)
            snapshots.install(unusable, null)
            assertTrue(unusable.targets.isEmpty())
            assertFalse(target.getBoolean("refAvailable"))
            assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)
            assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())
            snapshots.close(null)
        }
    }

    @Test fun unsuccessfulAssembliesAndUninstalledSamplesDoNotAgeHistory() {
        val snapshots = UiSnapshot()
        val originalRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        repeat(3) {
            snapshots.assemble(collectedTree(emptyList()))
            val invalid = collectedTree(listOf(node("different", "Other")))
            invalid.targets.clear()
            assertThrows(NoSuchElementException::class.java) { snapshots.assemble(invalid) }
        }
        assertEquals(originalRef, install(snapshots, listOf(node("target", "Field"))).targets.keys.single())
        snapshots.close(null)
    }

    @Test fun budgetOmittedTargetsAreNotRememberedAsPublishedRefs() {
        val snapshots = UiSnapshot()
        val padding = "x".repeat(Limits.TEXT_BYTES)
        val nodes =
            (0..Limits.TREE_BYTES / Limits.TEXT_BYTES).map { node("padding$it").put("tooltipText", padding) } +
                node("target", "Field")
        val first = install(snapshots, nodes)
        val omittedRef = nodes.last().getString("ref")
        assertFalse(omittedRef in first.targets)
        assertNull(snapshots.targetOrNull(omittedRef))
        val currentRef = install(snapshots, listOf(node("target", "Field"))).targets.keys.single()
        assertNotEquals(omittedRef, currentRef)
        snapshots.close(null)
    }

    private fun install(
        snapshots: UiSnapshot,
        nodes: List<JSONObject>,
        publish: Boolean = true,
    ): SnapshotAssembly =
        snapshots.assemble(collectedTree(nodes)).also {
            snapshots.install(it, null)
            if (publish) snapshots.published(it.tree)
        }

    private fun namedRow(
        visible: Boolean,
        name: String = "Alpha",
        rowLabel: String = "Record A",
    ): JSONObject {
        val nodes =
            listOf(
                node("root"),
                node("row", rowLabel, "root").put("collectionItemInfo", json("rowIndex" to 2, "columnIndex" to 0)),
                node("target", parent = "row").put("className", "android.widget.Button").put("clickable", true),
                node("label", name, "target"),
            )
        nodes.forEach { it.put("visible", visible) }
        if (visible) nodes[2].put("bounds", JSONArray(listOf(0, 10, 100, 110)))
        UiSemantics.project(nodes)
        return sampledTree(nodes = nodes)
    }

    private fun tree(): JSONObject {
        val fixture = javaClass.getResourceAsStream("/wire-contract.json")!!.bufferedReader().use { JSONObject(it.readText()) }
        return copy(fixture.getJSONObject("raw")).also {
            UiSemantics.project(it.getJSONArray("nodes").objects())
            it.put("missing", JSONArray(listOf(json("ref" to "e1", "reason" to "test gap"))))
        }
    }
}
