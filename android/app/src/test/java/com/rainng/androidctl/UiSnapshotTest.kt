package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiSnapshotTest {
    @Test fun sameTitleLinkReportsRefreshFindBeforeReturningSharedTextAndReplaceCurrentTargets() {
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, Sessions({ 0L }) { }, "worker")
        val snapshots = backend.snapshots
        val scope = json("window" to 1)

        fun publish(nodes: List<JSONObject>): SnapshotAssembly {
            val collected = collectedTree(nodes)
            collected.observation
                .put("selectionScope", copy(scope))
                .put("windows", JSONArray(listOf(observedWindow().put("title", "Page"))))
            return snapshots.assemble(collected).also {
                snapshots.install(it, null)
                snapshots.published(it.tree)
            }
        }

        fun link() = node("link", "Next").put("clickable", true).put("targetUrl", "https://example.test/next")
        val before = publish(listOf(link(), node("shared", "Shared navigation"), node("body", "Old content")))
        val original =
            before.targets.values
                .single { it.facts.text("sourceId") == "link" }
                .facts
        val originalRef = original.getString("ref")
        val sharedRef =
            before.targets.values
                .single { it.facts.text("sourceId") == "shared" }
                .facts
                .getString("ref")
        val post = publish(listOf(link(), node("shared", "Shared navigation"), node("body", "Transition content")))
        val samples = SettledSamples(before.tree)
        repeat(2) { samples.accept(post.tree) }
        assertEquals(Settlement.CHANGED, samples.classification())
        val observation = PostActionObservation(samples.report(post.tree, 1500, navigation = true, originalTarget = original))
        val run = run("click")
        run.beforeSequence = before.tree.getLong("sequence")
        run.begin(null)
        run.recordSample(post.tree)
        val result = UiActions(backend).finishAction(run, before.tree, outcome("click"), original, original, observation = observation)
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals("unsettled", run.response().getJSONObject("data").getString("settle"))
        assertEquals("changed", result.getJSONObject("data").getJSONObject("observedChange").getString("state"))
        snapshots.actionFinished(run, result)
        assertSame(post.targets.getValue(originalRef), snapshots.target(originalRef))

        val args = findArgs()
        var captures = 0
        lateinit var fresh: SnapshotAssembly
        assertTrue(
            post.tree
                .getJSONArray("nodes")
                .objects()
                .any { it.text("text") == "Shared navigation" },
        )
        val found =
            snapshots.read(args) {
                captures++
                assertFalse(args.getBoolean("cached"))
                assertTrue(UiScope.same(scope, args.getJSONObject("scope")))
                fresh = publish(listOf(node("shared", "Shared navigation"), node("destination", "Destination page")))
                fresh.tree
            }
        assertEquals(1, captures)
        assertTrue(found.getLong("sequence") > post.tree.getLong("sequence"))
        assertTrue(found.getJSONArray("nodes").objects().any { it.text("text") == "Shared navigation" })
        assertTrue(found.getJSONArray("nodes").objects().any { it.text("text") == "Destination page" })
        assertEquals("stale", assertThrows(Rejected::class.java) { snapshots.target(originalRef) }.code)
        assertSame(fresh.targets.getValue(sharedRef), snapshots.target(sharedRef))
        val destination = fresh.targets.values.single { it.facts.text("sourceId") == "destination" }
        assertSame(destination, snapshots.target(destination.facts.getString("ref")))
        assertSame(found, snapshots.read(findArgs()) { error("The successful find refresh must satisfy the pending read") })
        snapshots.close(null)
    }

    @Test fun unsettledActionRefreshesTheNextFindInTheCurrentScopeButKeepsExplicitCachedReads() {
        val scopes = listOf(json(), json("window" to 1), json("package" to "fixture"), json("windows" to JSONArray(listOf(1, 2))))
        for (scope in scopes) {
            val snapshots = UiSnapshot()
            val before = install(snapshots, "Before", scope)
            finishAction(snapshots, json("settle" to "unsettled"))
            for (args in listOf(json("cached" to true), json("cached" to true, "renderRef" to "e1"))) {
                assertSame(before, snapshots.read(args) { error("Explicit cached reads must not collect") })
                assertTrue(args.getBoolean("cached"))
            }

            val args = findArgs()
            val run = run("snapshot", args)
            val after =
                snapshots.read(args) {
                    assertFalse(args.getBoolean("cached"))
                    assertTrue(UiScope.same(scope, args.getJSONObject("scope")))
                    assertEquals(scope.opt("window"), run.requestedWindow)
                    install(snapshots, "After", args.getJSONObject("scope"))
                }
            assertEquals("After", after.getJSONArray("nodes").getJSONObject(0).getString("text"))
            assertTrue(after.getLong("sequence") > before.getLong("sequence"))
            assertSame(after, snapshots.read(findArgs()) { error("One successful fresh sample satisfies the refresh") })
            snapshots.close(null)
        }
    }

    @Test fun settlementReportsDriveFindWithoutTreatingMissingBaselineOrMissingReportsAsStable() {
        for (settle in listOf("changed", "unchanged", "unsettled", "loading", null)) {
            val snapshots = UiSnapshot()
            install(snapshots, "Before")
            finishAction(snapshots, json("settle" to settle))
            var sampled = false
            snapshots.read(findArgs()) {
                sampled = true
                install(snapshots, "After")
            }
            assertEquals(settle !in listOf("changed", "unchanged"), sampled)
            snapshots.close(null)
        }

        val snapshots = UiSnapshot()
        val after = install(snapshots, "After")
        val samples = SettledSamples(null)
        repeat(2) { samples.accept(after) }
        assertTrue(samples.stableWithoutBaseline())
        finishAction(snapshots, samples.report(after, computedAtMs = 50L))
        var sampled = false
        snapshots.read(findArgs()) {
            sampled = true
            install(snapshots, "Later")
        }
        assertTrue(sampled)
        snapshots.close(null)
    }

    @Test fun anUnsentActionAndAFailedFreshReadDoNotConsumeThePendingFindRefresh() {
        val snapshots = UiSnapshot()
        val before = install(snapshots, "Before")
        finishAction(snapshots, json("settle" to "unsettled"))
        finishAction(snapshots, json(), sent = false)
        val failed = findArgs()
        assertThrows(Rejected::class.java) {
            snapshots.read(failed) { throw Rejected("snapshotBudget", "No new observation was collected") }
        }
        assertFalse(failed.getBoolean("cached"))
        assertSame(before, snapshots.cachedObservation())
        val retry = findArgs()
        snapshots.read(retry) { install(snapshots, "After") }
        assertFalse(retry.getBoolean("cached"))
        snapshots.close(null)
    }

    @Test fun newSamplesAndSnapshotLifecycleClearThePendingFindRefresh() {
        for (clear in listOf<(UiSnapshot) -> Unit>({ it.clearSample(null) }, { it.close(null) }, { install(it, "Fresh") })) {
            val snapshots = UiSnapshot()
            install(snapshots, "Before")
            finishAction(snapshots, json("settle" to "loading"))
            clear(snapshots)
            val args = findArgs()
            if (snapshots.observation == null) {
                assertEquals("noSnapshot", assertThrows(Rejected::class.java) { snapshots.read(args) { error("No pending refresh") } }.code)
            } else {
                assertSame(snapshots.observation, snapshots.read(args) { error("Fresh sample already installed") })
            }
            assertTrue(args.getBoolean("cached"))
            snapshots.close(null)
        }
    }

    @Test fun aDispatchedFailureWithoutAPostSampleRefreshesEvenWhenThereIsNoCachedScope() {
        val snapshots = UiSnapshot()
        finishAction(snapshots, json())
        val args = findArgs()
        snapshots.read(args) {
            assertEquals(0, args.getJSONObject("scope").length())
            install(snapshots, "Current")
        }
        assertFalse(args.getBoolean("cached"))
        snapshots.close(null)
    }

    @Test fun aLoadingPostSampleRefreshesFindEvenWhenWindowAbsenceReportsChanged() {
        for (postSample in listOf(false, true)) {
            val snapshots = UiSnapshot()
            val before = install(snapshots, "Before", loading = true)
            val run = run("click")
            run.recordSample(before)
            run.beforeSequence = before.getLong("sequence")
            run.begin(null)
            if (postSample) run.recordSample(install(snapshots, "Loading", loading = true))
            val result = outcome("click", data = json("settle" to "changed", "absentWindow" to 1))
            snapshots.actionFinished(run, result)
            var sampled = false
            snapshots.read(findArgs()) {
                sampled = true
                install(snapshots, "After")
            }
            assertEquals(postSample, sampled)
            assertEquals("changed", result.getJSONObject("data").getString("settle"))
            snapshots.close(null)
        }
    }

    private fun findArgs(): JSONObject = json("cached" to true, "find" to true)

    private fun run(
        command: String,
        args: JSONObject = json(),
    ): UiRun = UiRun(command, Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS), args, UiBudget(5000) { 0L })

    private fun finishAction(
        snapshots: UiSnapshot,
        data: JSONObject,
        sent: Boolean = true,
    ) {
        val run = run("back")
        if (sent) run.begin(null)
        snapshots.actionFinished(run, outcome("back", if (sent) Outcome.UNKNOWN else Outcome.NOT_SENT, data = data))
    }

    private fun install(
        snapshots: UiSnapshot,
        text: String,
        scope: JSONObject = json(),
        loading: Boolean = false,
    ): JSONObject {
        val target = node("target", text)
        if (loading) target.put("className", "android.widget.ProgressBar")
        val collected = collectedTree(listOf(target))
        collected.observation.put("selectionScope", copy(scope))
        val assembled = snapshots.assemble(collected)
        snapshots.install(assembled, null)
        return assembled.tree
    }
}
