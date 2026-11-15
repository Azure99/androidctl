package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class UiWindowObservationTest {
    @Test fun nullTitlesAreKnownForApplicationAndSystemWindows() {
        for (type in listOf("application", "system")) {
            val before = observation()
            before
                .getJSONArray("windows")
                .getJSONObject(0)
                .put("type", type)
                .put("title", JSONObject.NULL)
            val after = copy(before).put("sequence", 2)
            assertEquals("unchanged", ObservedChange.compare(before, after).getString("state"))
            val settled = SettledSamples(before)
            repeat(2) { settled.accept(after) }
            assertEquals(Settlement.UNCHANGED, settled.classification())
            for (title in listOf("", "Title")) {
                val titled = copy(after)
                titled.getJSONArray("windows").getJSONObject(0).put("title", title)
                for ((old, current) in listOf(before to titled, titled to before)) {
                    val windows = ObservedChange.compare(old, current).getJSONObject("windows")
                    assertEquals("changed", windows.getString("state"))
                    assertEquals("[\"title\"]", windows.getJSONArray("fields").toString())
                }
            }
            val missing = copy(after)
            missing.getJSONArray("windows").getJSONObject(0).remove("title")
            val truncated = copy(after)
            truncated.getJSONArray("windows").getJSONObject(0).put("titleTruncated", true)
            for (unknown in listOf(missing, truncated)) {
                assertEquals("unknown", ObservedChange.compare(before, unknown).getJSONObject("windows").getString("state"))
            }
        }
    }

    @Test fun selectionPolicyAndRootReadMetadataDoNotInventAWindowChange() {
        val before = observation()
        val after = copy(before).put("selectionScope", json("windows" to JSONArray(listOf(1))))
        after.getJSONArray("windows").put(window(2).put("content", json("state" to "notRead", "packageName" to "system")))
        before.getJSONArray("windows").put(window(2))
        val change = ObservedChange.compare(before, after)
        assertEquals("unchanged", change.getString("state"))
        assertEquals("unchanged", change.getJSONObject("content").getString("state"))
        assertEquals(UiSnapshot.signature(before), UiSnapshot.signature(after))
        after.put("windows", JSONArray(after.getJSONArray("windows").objects().asReversed()))
        assertEquals("unchanged", ObservedChange.compare(before, after).getString("state"))
        val samples = SettledSamples(before)
        samples.accept(after)
        samples.accept(after)
        assertEquals(Settlement.UNCHANGED, samples.classification())
    }

    @Test fun directoryChangesRemainPositiveWhenTheNewRootOrScopeIsUnreadable() {
        val before = observation()
        val after = copy(before).put("sequence", 2).put("partial", true)
        after.getJSONArray("windows").put(window(2))
        after.remove("nodes")
        after.remove("scope")
        after.put("treeProblem", json("code" to "scopeUnknown", "message" to "No unique active window"))
        val change = ObservedChange.compare(before, after)
        assertEquals("changed", change.getString("state"))
        assertEquals("changed", change.getJSONObject("windows").getString("state"))
        assertEquals("unknown", change.getJSONObject("selection").getString("state"))
        assertEquals("unknown", change.getJSONObject("content").getString("state"))
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val delivery = UiDelivery(sessions, "worker")
        delivery.createCapture(lease, before, false, UiBudget(5000) { 0L })
        val wait = UiWait(json("screenChange" to true))
        wait.start(delivery, lease, before, computedAtMs = 1500L)
        val signals = UiSignals(1, "androidctl")
        val sample = UiSample(after, UiCheck(signals, signals.beforeCheck(null)))
        val result = wait.observe(sample, UiBudget(5000) { 1500L })
        assertEquals(Outcome.DONE, result.getString("result"))
        val predicate = result.getJSONObject("data").getJSONObject("predicate")
        assertFalse(predicate.getBoolean("complete"))
        assertEquals("scopeUnknown", predicate.getJSONObject("observationProblem").getString("code"))
        assertFalse(predicate.has("currentScope"))
        assertEquals(
            "scopeUnknown",
            assertThrows(Rejected::class.java) {
                UiWait(json("selector" to json("name" to "Missing"))).observe(sample, UiBudget(5000) { 0L })
            }.code,
        )
        val settled = SettledSamples(before)
        settled.accept(after)
        assertEquals(Settlement.UNSETTLED, settled.classification())
    }

    @Test fun scopeChangesContentGapsAndSourceChangesStaySeparate() {
        val before = observation()
        before.getJSONArray("windows").put(window(2))
        val after = observation(2).put("windows", before.getJSONArray("windows")).put("partial", true)
        after.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        val changed = ObservedChange.compare(before, after)
        assertEquals("changed", changed.getJSONObject("selection").getString("state"))
        assertEquals("unknown", changed.getJSONObject("content").getString("state"))
        after.put("selectionScope", json("window" to 2))
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        after.put("selectionScope", JSONObject()).put("connection", 2)
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        after.put("connection", 1).put("target", json("displayId" to 1))
        assertEquals("unknown", ObservedChange.compare(before, after).getString("state"))
        val partial = copy(before).put("partial", true)
        assertEquals("unknown", ObservedChange.compare(before, partial).getString("state"))
        assertFalse(
            UiCondition(json("gone" to true, "selector" to json("name" to "Missing"))).evaluate(partial, computedAtMs = 1500L).matched,
        )
        for ((field, value) in listOf(
            "active" to false,
            "focused" to true,
            "bounds" to JSONArray(listOf(0, 0, 100, 120)),
            "type" to "inputMethod",
        )) {
            val moved = copy(partial)
            moved.getJSONArray("windows").getJSONObject(0).put(field, value)
            assertEquals("changed", ObservedChange.compare(before, moved).getString("state"))
        }
    }

    @Test fun changingRootLayerOrderDoesNotInventContentChanges() {
        val before = observation()
        val second = node("other-root", "Other").put("windowId", 2)
        UiSemantics.project(listOf(second))
        before.getJSONArray("nodes").put(second)
        before.getJSONArray("windows").put(window(2))
        before.getJSONArray("scope").put(json("window" to 2, "package" to "fixture", "state" to "full"))
        val after = copy(before)
        after.getJSONArray("windows").getJSONObject(0).put("layer", 3)
        after.put("nodes", JSONArray(after.getJSONArray("nodes").objects().asReversed()))
        val change = ObservedChange.compare(before, after)
        assertEquals("changed", change.getJSONObject("windows").getString("state"))
        assertEquals("unchanged", change.getJSONObject("content").getString("state"))
    }

    private fun observation(id: Int = 1): JSONObject {
        val root = node("root", "Ready").put("windowId", id)
        UiSemantics.project(listOf(root))
        return sampledTree(nodes = listOf(root)).put("windows", JSONArray(listOf(window(id)))).put("scope", rootScope(id))
    }

    private fun window(id: Int): JSONObject =
        json(
            "id" to id,
            "displayId" to 0,
            "layer" to id,
            "type" to "application",
            "active" to true,
            "focused" to false,
            "bounds" to JSONArray(listOf(0, 0, 100, 100)),
            "title" to "Title",
            "titleTruncated" to false,
            "content" to json("state" to "full", "packageName" to "fixture"),
        )
}
