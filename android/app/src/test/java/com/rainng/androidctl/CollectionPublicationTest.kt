package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionPublicationTest {
    @Test fun collectionAndDirectoryTimesUseTheClockThatCreatedTheirCutoff() {
        var now = 1_000_000_000_000L
        val budget = UiBudget(now + 5000) { now }
        val directory = windowDirectory(emptyList(), 0, budget)
        assertEquals(now, directory.getLong("startedMs"))
        assertEquals(now, directory.getLong("finishedMs"))
        val until = now + 1000
        val collection = CollectionNodes(Any(), 1, until, budget)
        now = until
        try {
            assertThrows(LocalCollectionDeadline::class.java) {
                collection.child(android.view.accessibility.AccessibilityNodeInfo(), 0)
            }
        } finally {
            collection.close()
        }
        val tree =
            TreeCollector(
                emptyList(),
                json(),
                budget,
                "androidctl",
                CollectionDeadline(until, "observation"),
                CollectionNodes(Any(), 1, until, budget),
                directory,
            ).collect()
        assertEquals(now, tree.getLong("finishedMs"))
    }

    @Test fun onlyAMissingReplyAddsAnAppNoticeToASuccessfullyDeliveredPartialTree() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, sessions, "worker")
        val publication = UiPublication(backend, sessions, VisualInput(backend))
        for (notice in listOf(
            null,
            "No primary accessibility node reply was available by the collection deadline; the app may be unresponsive",
        )) {
            val gap = json("reason" to "collectionLimit", "unreadChildren" to 1)
            if (notice != null) gap.put("problem", json("code" to "collectionLimit", "message" to notice))
            val collected = collectedTree(listOf(node("prefix", "Read prefix")))
            collected.observation.put("partial", true).put("missing", JSONArray(listOf(gap)))
            val assembled = backend.snapshots.assemble(collected)
            backend.snapshots.install(assembled, null)
            val run = UiRun("snapshot", lease, json(), UiBudget(5000) { 0L })
            run.recordSample(assembled.tree)
            publication.finish(run, outcome("snapshot"), null)
            val response = run.response()
            val data = response.getJSONObject("data")
            assertEquals(Outcome.DONE, response.getString("result"))
            assertEquals("available", data.getJSONObject("artifacts").getJSONObject("tree").getString("state"))
            assertFalse(data.has("snapshotError"))
            assertFalse(data.has("snapshotProblem"))
            assertEquals(notice != null, data.text("notice").contains("may be unresponsive"))
            val deliveredGap = treePayload(assembled.tree).getJSONArray("missing").getJSONObject(0)
            assertEquals("collectionLimit", deliveredGap.getString("reason"))
            assertEquals(notice != null, deliveredGap.has("problem"))
        }
        backend.snapshots.close(null)
    }

    @Test fun publicationsReportOnlyActuallyDetectedLoadingIncludingPartialSystemSamples() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, sessions, "worker")
        val publication = UiPublication(backend, sessions, VisualInput(backend))
        for (loading in listOf(false, true)) {
            val target = node("target").put("className", if (loading) "android.widget.ProgressBar" else "android.widget.TextView")
            val collected = collectedTree(listOf(target))
            collected.observation.put("partial", true)
            collected.observation
                .getJSONArray("windows")
                .getJSONObject(0)
                .put("type", "system")
            val assembled = backend.snapshots.assemble(collected)
            backend.snapshots.install(assembled, null)
            val sample = assembled.tree
            val run = UiRun("snapshot", lease, json(), UiBudget(5000) { 0L })
            run.recordSample(sample)
            publication.finish(run, outcome("snapshot"), null)
            val data = run.response().getJSONObject("data")
            assertEquals(loading, data.has("loading"))
            if (loading) assertTrue(data.getBoolean("loading"))
            assertEquals("available", data.getJSONObject("artifacts").getJSONObject("tree").getString("state"))
            assertTrue(sample.getBoolean("partial"))
        }
        backend.snapshots.close(null)
    }

    @Test fun protocolFailureEndsTheSampleAfterRetainingItsPartialFacts() {
        val run = run("snapshot")
        val partial = requireNotNull(run.observation)
        val error = assertThrows(Rejected::class.java) { run.recordSample(partial) }
        assertEquals("collectionProtocol", error.code)
        assertSame(partial, run.observation)
        assertEquals(1, run.samples)
        val failed = run.failure(error)
        assertEquals(Outcome.FAILED, failed.getString("result"))
        assertEquals("collectionProtocol", failed.getJSONObject("error").getString("code"))
    }

    @Test fun aSnapshotProtocolFailureKeepsThePartialTreeAndReportsItsCode() {
        val run = run("snapshot")
        val answer = outcome("snapshot")
        UiPublication.attachSnapshotProblem(run, answer.getJSONObject("data"))
        UiPublication.reportSnapshotDelivery(run, answer, run.observation, true, null)
        assertEquals(Outcome.FAILED, answer.getString("result"))
        assertEquals("collectionProtocol", answer.getJSONObject("error").getString("code"))
        assertEquals("collectionProtocol", answer.getJSONObject("data").getJSONObject("snapshotProblem").getString("code"))
        val tree = treePayload(requireNotNull(run.observation))
        assertTrue(tree.getBoolean("partial"))
        assertEquals("Read prefix", tree.getJSONArray("nodes").getJSONObject(0).getString("text"))
        val gap = tree.getJSONArray("missing").getJSONObject(0)
        assertEquals("collectionProtocol", gap.getJSONObject("problem").getString("code"))
    }

    private fun run(command: String): UiRun {
        val lease = Sessions({ 0 }) {}.openForTest(SessionOwner("pair", "task", "host"))
        val run = UiRun(command, lease, json(), UiBudget(5000) { 0 })
        val issue = json("code" to "collectionProtocol", "message" to "Unexpected node callback trailing data")
        run.observation =
            sampledTree(nodes = listOf(node("prefix", "Read prefix")))
                .put("partial", true)
                .put("treeProblem", issue)
                .put("missing", JSONArray(listOf(json("reason" to "collectionProtocol", "problem" to issue))))
        run.snapshotError = issue.getString("message")
        return run
    }
}
