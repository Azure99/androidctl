package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PostActionFactsTest {
    private fun tree(vararg nodes: JSONObject): JSONObject {
        UiSemantics.project(nodes.toList())
        return sampledTree(nodes = nodes.toList()).put("windows", JSONArray(listOf(observedWindow())))
    }

    @Test fun openDispatchRetainsPartialWindowIdentityWithoutPromotingItToAComparisonBaseline() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, sessions, "worker")
        val partial = tree(node("e1", "Long page")).put("partial", true).put("connection", backend.connectionGeneration)
        backend.snapshots.install(SnapshotAssembly(partial, emptyMap()), null)
        val before = backend.snapshots.defaultBaseline(backend.connectionGeneration, lease.target.displayId)
        assertEquals(null, before)
        val run = UiRun("open", lease, json("url" to "https://example.test/next"), UiBudget(5000) { 0L })
        backend.dispatch(run, outcome("open", Outcome.UNKNOWN))
        val identity = requireNotNull(run.beforeWindowIdentity)
        assertFalse(identity.has("nodes"))
        assertFalse(identity.has("scope"))
        partial
            .getJSONArray("windows")
            .getJSONObject(0)
            .put("id", 9)
        backend.snapshots.clearSample(null)
        backend.dispatch(run, outcome("open", Outcome.UNKNOWN))
        assertSame(identity, run.beforeWindowIdentity)
        assertEquals(1, identity.getJSONArray("windows").getJSONObject(0).getInt("id"))
        val current = tree().put("connection", backend.connectionGeneration)
        val window = PostActionWindow(0, 1500, 4250, UiPostAction.waitsForFirstTree(run))
        assertEquals(1500L, window.observeWindows(identity, current, JSONObject()))
        val change = SettledSamples(before).report(current, 1000).getJSONObject("observedChange")
        assertEquals("No before observation for change comparison", change.getString("reason"))
        backend.snapshots.close(null)
    }

    @Test fun usableTreesRequireRetainedSelectedRootFacts() {
        val valid = tree(node("e1", "Ready"))
        assertTrue(usableTree(valid))
        assertTrue(usableTree(copy(valid).put("partial", true).put("scope", JSONArray(listOf(json("window" to 1, "state" to "partial"))))))
        assertFalse(usableTree(copy(valid).put("nodes", JSONArray())))
        assertFalse(usableTree(copy(valid).put("scope", JSONArray(listOf(json("window" to 1, "state" to "failed"))))))
        assertFalse(usableTree(copy(valid).apply { getJSONArray("nodes").getJSONObject(0).put("parent", "absent") }))
    }

}
