package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRefRepairTest {
    @Test fun singleAnchorPositionSupportCannotExcludeAnEqualOrStrongerSemanticCompetitor() {
        for (nearClass in listOf("android.widget.TextView", "fixture.OtherWidget")) {
            val source = singleAnchorCandidate("original")
            UiSemantics.project(listOf(source))
            val near = singleAnchorCandidate("near").put("className", nearClass)
            val far = singleAnchorCandidate("far", far = true)
            val tree = singleAnchorTree(near, far)
            for (candidate in listOf(near, far)) {
                assertNotNull(UiSemantics.identity(candidate))
                assertTrue(candidate.getBoolean("refAvailable"))
                assertEquals("", candidate.getJSONObject("view").getString("name"))
                assertEquals(0, candidate.getJSONArray("actions").length())
            }
            val error = assertThrows(Rejected::class.java) { UiRefRepair.select(source, tree) }
            assertEquals("ambiguous", error.code)
        }
    }

    @Test fun aUniqueSingleAnchorNearCandidateStillRepairsButAnUnsupportedFarCandidateDoesNot() {
        val source = singleAnchorCandidate("original")
        UiSemantics.project(listOf(source))
        val near = singleAnchorCandidate("near")
        val nearTree = singleAnchorTree(near)
        assertEquals(near.getString("ref"), UiRefRepair.select(source, nearTree).getString("ref"))
        val farTree = singleAnchorTree(singleAnchorCandidate("far", far = true))
        val error = assertThrows(Rejected::class.java) { UiRefRepair.select(source, farTree) }
        assertEquals("stale", error.code)
        assertEquals("ref", error.subject)
    }

    private fun singleAnchorCandidate(
        ref: String,
        far: Boolean = false,
    ): JSONObject =
        node(ref)
            .put("packageName", "fixture")
            .put("resourceId", "fixture:id/area")
            .apply { if (far) put("bounds", JSONArray(listOf(0, 200, 100, 300))) }

    private fun singleAnchorTree(vararg nodes: JSONObject): JSONObject {
        UiSemantics.project(nodes.toList())
        return sampledTree(nodes = nodes.toList()).also { UiRefs(100).replace(it) }
    }

    @Test fun positionAloneCannotChooseBetweenOtherwiseEqualCandidates() {
        val source = candidate("original")
        val near = candidate("near")
        val far = candidate("far", far = true)
        val error = assertThrows(Rejected::class.java) { UiRefRepair.select(source, sampledTree(nodes = listOf(near, far))) }
        assertEquals("ambiguous", error.code)
    }

    @Test fun aThirdCandidateTiedOnNonPositionEvidenceCannotBeHiddenByTheOldRanking() {
        val source = candidate("original")
        val near = candidate("near")
        val weakerNear = candidate("weaker").put("actions", testActions("click"))
        val far = candidate("far", far = true)
        val error =
            assertThrows(Rejected::class.java) {
                UiRefRepair.select(source, sampledTree(nodes = listOf(near, weakerNear, far)))
            }
        assertEquals("ambiguous", error.code)
    }

    @Test fun oneMoreSharedActionStillProvidesEnoughEvidenceToChoose() {
        val source = candidate("original")
        val stronger = candidate("stronger", far = true)
        val weaker = candidate("weaker").put("actions", testActions("click"))
        assertEquals("stronger", UiRefRepair.select(source, sampledTree(nodes = listOf(weaker, stronger))).getString("ref"))
    }

    private fun candidate(
        ref: String,
        far: Boolean = false,
    ): JSONObject {
        val facts =
            node(ref, "Field")
                .put("refAvailable", true)
                .put("resourceId", "fixture:id/field")
                .put("className", "android.widget.Button")
                .put("actions", testActions("click", "focus"))
        if (far) facts.put("bounds", JSONArray(listOf(0, 200, 100, 300)))
        UiSemantics.project(listOf(facts))
        return facts
    }

    @Test fun savedCandidatePoolsRecoverTheIntendedTargetOrReject() {
        // Recorded node pools use a synthetic complete root context; they test matching, not window provenance.
        val pools = javaClass.getResourceAsStream("/ref-repair-pools.json")!!.bufferedReader().use { JSONArray(it.readText()) }
        for (pool in pools.objects()) {
            val expected = pool.getJSONObject("expect")
            val recorded = pool.getJSONObject("tree")
            val nodes = recorded.getJSONArray("nodes").objects()
            // Recorded pools lack complete row projection; candidate formatting must report that context as unavailable.
            nodes.forEach { it.getJSONObject("row").put("complete", false) }
            val tree = sampledTree(nodes = nodes).put("partial", recorded.getBoolean("partial"))
            val intended = expected.text("intendedRef")
            if (intended.isNotEmpty()) assertNotNull(tree.getJSONArray("nodes").objects().singleOrNull { it.text("ref") == intended })
            if (expected.getString("result") == "selected") {
                assertEquals(pool.getString("case"), intended, UiRefRepair.select(pool.getJSONObject("source"), tree).getString("ref"))
            } else {
                assertThrows(pool.getString("case"), Rejected::class.java) { UiRefRepair.select(pool.getJSONObject("source"), tree) }
            }
        }
    }
}
