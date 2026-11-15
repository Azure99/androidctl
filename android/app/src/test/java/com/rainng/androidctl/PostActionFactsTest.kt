package com.rainng.androidctl

import android.content.ContextWrapper
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PostActionFactsTest {
    @Test fun observationStartAndReportedTimesUseTheRequestClock() {
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, Sessions({ 0L }) { }, "worker")
        var now = 0L
        val budget = UiBudget(5000) { now }
        val before = tree(node("e1", "Old page")).put("finishedMs", 1000)
        now = budget.deadline
        for (explicitStart in listOf(null, 500L)) {
            val run = UiRun("click", null, json("settleMs" to 1500), budget)
            run.absentWindow = 2
            val observed =
                if (explicitStart == null) {
                    backend.postAction.settle(run, before)
                } else {
                    backend.postAction.settle(run, before, start = explicitStart)
                }
            val data = observed.facts
            assertEquals(if (explicitStart == null) 0L else now - explicitStart, data.getLong("settleMs"))
            assertEquals(now, data.getJSONObject("observedChange").getLong("baselineComputedAtMs"))
            assertEquals(now - 1000, data.getJSONObject("observedChange").getLong("baselineAgeMs"))
        }
    }

    @Test fun anAbsentExplicitWindowKeepsLoadingFromTheDefaultObservation() {
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, Sessions({ 0L }) { }, "worker")
        for (loading in listOf(false, true)) {
            val target = node("e1", "Current page")
            if (loading) target.put("className", "android.widget.ProgressBar")
            val current = tree(target)
            backend.snapshots.install(SnapshotAssembly(current, emptyMap()), null)
            var now = 0L
            val budget = UiBudget(5000) { now }
            val run = UiRun("click", null, json("scope" to json("window" to 2)), budget)
            run.absentWindow = 2
            now = budget.deadline
            val result = backend.postAction.settle(run, before = null, start = 0).facts
            assertEquals(if (loading) "loading" else "changed", result.getString("settle"))
            assertEquals(2, result.getInt("absentWindow"))
            assertTrue(result.getString("notice").contains("default operating scope"))
        }
        backend.snapshots.close(null)
    }

    private fun tree(vararg nodes: JSONObject): JSONObject {
        UiSemantics.project(nodes.toList())
        return sampledTree(nodes = nodes.toList()).put("windows", JSONArray(listOf(observedWindow())))
    }

    @Test fun theFirstTreeCanFinishPastSettleWhileFailuresDoNotExtendRetryAndNoAppGetsANewWindow() {
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(4250L, window.collectionUntil)
        assertTrue(window.canStart(1600))
        val failed = tree().put("scope", JSONArray(listOf(json("window" to 1, "state" to "rootUnavailable"))))
        window.observed(failed)
        assertFalse(window.canStart(1600))
        val noApp = PostActionWindow(0, 1500, 4250, firstTree = true)
        noApp.observed(copy(failed).put("windows", JSONArray()))
        assertTrue(noApp.canStart(2000))
        val usable = tree(node("e1", "Ready")).put("startedMs", 2000).put("finishedMs", 3900)
        noApp.observed(usable)
        assertEquals(3500L, noApp.until)
        assertEquals(3500L, noApp.collectionUntil)
        assertFalse(noApp.canStart(3900))
        val ordinary = PostActionWindow(0, 1500, 4250, firstTree = false)
        ordinary.observed(copy(failed).put("windows", JSONArray()))
        assertFalse(ordinary.canStart(1500))
    }

    @Test fun unchangedWindowsKeepPartialPagesAndSettleZeroInsideTheirOrdinaryCutoff() {
        val before = tree(node("e1", "Old page")).put("partial", true)
        val after = tree(node("e2", "New page"))
        after
            .getJSONArray("windows")
            .getJSONObject(0)
            .put("title", "New page title")
            .put("bounds", JSONArray(listOf(0, 0, 200, 200)))
            .put("layer", 9)
        for (settleMs in listOf(0L, 1500L)) {
            val window = PostActionWindow(0, settleMs, 4250, firstTree = true)
            assertEquals(settleMs, window.observeWindows(before, after, JSONObject()))
            window.observed(after)
            assertEquals(settleMs, window.retryUntil)
            assertTrue(window.estimateNextSample)
            assertFalse(window.canStart(settleMs))
        }
    }

    @Test fun aFreshInventoryCanAdmitAChangedWindowAfterAnEarlierRootFailure() {
        val before = tree(node("e1", "Before"))
        val failed = tree().put("scope", JSONArray(listOf(json("window" to 1, "state" to "rootUnavailable"))))
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(1500L, window.observeWindows(before, failed, JSONObject()))
        window.observed(failed)
        assertTrue(window.canStart(1000))
        val changedWindow = copy(failed).put("windows", JSONArray(listOf(observedWindow(2))))
        assertEquals(4250L, window.observeWindows(before, changedWindow, JSONObject()))
        assertEquals(4250L, window.observeWindows(null, failed, JSONObject()))
        assertEquals(4250L, window.observeWindows(before, copy(failed).put("connection", 2), JSONObject()))
        assertEquals(4250L, window.observeWindows(before, failed, json("window" to 1)))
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

    @Test fun anAppToSystemTransitionUpdatesIdentityAfterTheFirstUsableTree() {
        val app = tree(node("e1", "App"))
        val system =
            tree(node("system", "Notification shade").put("windowId", 2))
                .put("windows", JSONArray(listOf(observedWindow(2).put("type", "system"))))
                .put("scope", rootScope(2))
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(1500L, window.observeWindows(app, app, JSONObject()))
        window.observed(app)
        assertEquals(1500L, window.observeWindows(app, system, JSONObject()))
        window.observed(system)
        assertEquals(4250L, window.retryUntil)
        assertTrue(window.canStart(1600))
        assertEquals(1500L, window.observeWindows(app, app, JSONObject()))
        window.observed(copy(app).put("startedMs", 1000))
        assertEquals(2500L, window.retryUntil)
        assertFalse(window.waitingForApp)
    }

    @Test fun aSystemToAppTransitionDoesNotKeepAnOldChangedWindowAdmissionOnReturn() {
        val system = tree(node("e1", "Notification shade"))
        system.getJSONArray("windows").getJSONObject(0).put("type", "system")
        val app =
            tree(node("app", "App").put("windowId", 2))
                .put("windows", JSONArray(listOf(observedWindow(2))))
                .put("scope", rootScope(2))
                .put("startedMs", 1000)
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(1500L, window.observeWindows(system, system, JSONObject()))
        window.observed(system)
        assertEquals(4250L, window.observeWindows(system, app, JSONObject()))
        window.observed(app)
        assertEquals(2500L, window.observeWindows(system, system, JSONObject()))
        window.observed(system)
        assertTrue(window.waitingForApp)
        assertEquals(2500L, window.retryUntil)
        assertFalse(window.canStart(2500))
    }

    @Test fun operatingWindowChangesUseTheSharedSelectionRulesWhileExplicitScopesKeepTheirIdentity() {
        val before = tree().put("windows", JSONArray(listOf(observedWindow(1), observedWindow(2).put("active", false))))
        val after = copy(before)
        after.getJSONArray("windows").getJSONObject(0).put("active", false)
        after.getJSONArray("windows").getJSONObject(1).put("active", true)
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(4250L, window.observeWindows(before, after, JSONObject()))
        val explicit = json("window" to 1)
        before.put("selectionScope", explicit)
        assertEquals(1500L, window.observeWindows(before, after, explicit))
    }

    @Test fun unchangedSystemWindowsDoNotKeepRetryingAfterTheOrdinaryCutoff() {
        val system = tree(node("e1", "Notification shade"))
        system.getJSONArray("windows").getJSONObject(0).put("type", "system")
        val window = PostActionWindow(0, 1500, 4250, firstTree = true)
        assertEquals(1500L, window.observeWindows(system, system, JSONObject()))
        window.observed(copy(system).put("partial", true))
        assertTrue(window.waitingForApp)
        assertEquals(1500L, window.retryUntil)
        assertFalse(window.canStart(1500))
        assertTrue(window.estimateNextSample)
    }

    @Test fun twoCompleteSystemSamplesCanEndObservationWhileRetainingLoading() {
        val system = tree(node("e1", "Loading").put("className", "android.widget.ProgressBar"))
        system.getJSONArray("windows").getJSONObject(0).put("type", "system")
        for (before in listOf(null, tree(node("old", "App")), copy(system))) {
            val samples = SettledSamples(before)
            samples.accept(system)
            assertFalse(samples.repeatedWithoutApp())
            samples.accept(copy(system).put("sequence", 2))
            assertTrue(samples.repeatedWithoutApp())
            assertEquals("loading", samples.report(system, 500, completeWindow = false, navigation = true).getString("settle"))
            samples.accept(copy(system).put("partial", true))
            assertFalse(samples.repeatedWithoutApp())
            samples.accept(system)
            assertFalse(samples.repeatedWithoutApp())
            samples.missing("Read failed")
            samples.accept(system)
            assertFalse(samples.repeatedWithoutApp())
            samples.accept(copy(system).apply { getJSONArray("nodes").getJSONObject(0).put("text", "Other") })
            assertFalse(samples.repeatedWithoutApp())
        }
    }

    @Test fun checkedCommandsKeepTheirOrdinaryFirstReadEvenWhenTheWindowWasRebuilt() {
        for (command in listOf("check", "uncheck")) {
            val run = UiRun(command, null, json("ref" to "e1"), UiBudget(5000) { 0L })
            assertFalse(UiPostAction.waitsForFirstTree(run))
            val window = PostActionWindow(0, 1500, 4250, UiPostAction.waitsForFirstTree(run))
            assertEquals(1500L, window.observeWindows(tree(), tree().put("windows", JSONArray(listOf(observedWindow(2)))), JSONObject()))
        }
    }

    @Test fun usableTreesRequireRetainedSelectedRootFacts() {
        val valid = tree(node("e1", "Ready"))
        assertTrue(usableTree(valid))
        assertTrue(usableTree(copy(valid).put("partial", true).put("scope", JSONArray(listOf(json("window" to 1, "state" to "partial"))))))
        assertFalse(usableTree(copy(valid).put("nodes", JSONArray())))
        assertFalse(usableTree(copy(valid).put("scope", JSONArray(listOf(json("window" to 1, "state" to "failed"))))))
        assertFalse(usableTree(copy(valid).apply { getJSONArray("nodes").getJSONObject(0).put("parent", "absent") }))
    }

    @Test fun onlyCompleteDefaultSamplesFromTheCurrentConnectionAndDisplayAreBaselines() {
        val snapshots = UiSnapshot()

        fun install(value: JSONObject) = snapshots.install(SnapshotAssembly(value, emptyMap()), null)
        val valid = tree(node("e1", "Ready"))
        install(valid)
        assertEquals(valid, snapshots.defaultBaseline(1, 0))
        assertEquals(null, snapshots.defaultBaseline(2, 0))
        assertEquals(null, snapshots.defaultBaseline(1, 7))
        install(copy(valid).put("partial", true))
        assertEquals(null, snapshots.defaultBaseline(1, 0))
        install(copy(valid).put("selectionScope", json("window" to 1)))
        assertEquals(null, snapshots.defaultBaseline(1, 0))
    }

    @Test fun linkFocusAndSearchFocusLossAreTransitionEvidenceButCheckedAndOtherTextChangesAreNot() {
        val input =
            node(
                "e1",
                "query",
            ).put("editable", true).put("description", "Search").put("focused", true).put("actions", testActions("clear-focus"))
        val link = node("e2", "Link").put("clickable", true).put("actions", testActions("click", "focus"))
        val before = tree(input, link)
        val after = copy(before).put("sequence", 2)
        val nodes = after.getJSONArray("nodes").objects()
        nodes[0].put("focused", false).put("actions", testActions("focus"))
        nodes[1].put("focused", true).put("actions", testActions("click", "clear-focus"))
        UiSemantics.project(nodes)

        fun settlement(value: JSONObject): String {
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(value) }
            return samples.report(value, 1500, navigation = true, originalTarget = link).getString("settle")
        }
        assertEquals("unsettled", settlement(after))
        val checked = copy(after).apply { getJSONArray("nodes").getJSONObject(1).put("checked", "true") }
        assertEquals("changed", settlement(checked))
        val otherText = copy(after).apply { getJSONArray("nodes").getJSONObject(0).put("text", "new query") }
        assertEquals("changed", settlement(otherText))
        val unknownTitle = copy(after).apply { getJSONArray("windows").getJSONObject(0).put("titleTruncated", true) }
        assertEquals("changed", settlement(unknownTitle))
        val otherId = copy(after).apply { getJSONArray("nodes").getJSONObject(0).put("resourceId", "changed:id/input") }
        assertEquals("changed", settlement(otherId))
    }

    @Test fun sameTitleLinksRemainUnsettledWhenOtherContentChangesIncludingSamePageAnchors() {
        for (url in listOf("https://example.test/next", "https://example.test/page#section")) {
            val link = node("link", "Next").put("targetUrl", url)
            val before = tree(link, node("body", "Old content"))
            before.getJSONArray("windows").getJSONObject(0).put("title", "Page")
            val after = copy(before).put("sequence", 2)
            after.getJSONArray("nodes").getJSONObject(1).put("text", "Other content changed")
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(after) }
            assertEquals(Settlement.CHANGED, samples.classification())
            assertEquals("changed", samples.report(after, 1500, originalTarget = link).getString("settle"))
            val reported = samples.report(after, 1500, navigation = true, originalTarget = link)
            assertEquals("unsettled", reported.getString("settle"))
            assertEquals("changed", reported.getJSONObject("observedChange").getString("state"))
            after.getJSONArray("nodes").getJSONObject(1).put("className", "android.widget.ProgressBar")
            assertEquals("loading", samples.report(after, 1500, navigation = true, originalTarget = link).getString("settle"))
        }
    }

    @Test fun linkDowngradeRequiresItsOwnKnownCompleteTitleAndComparableSource() {
        val link = node("link", "Next").put("targetUrl", "https://example.test/next")
        val baseline = tree(link, node("body", "Old content"))
        baseline.getJSONArray("windows").getJSONObject(0).put("title", "Page")
        val current = copy(baseline).put("sequence", 2)
        current.getJSONArray("nodes").getJSONObject(1).put("text", "Other content changed")

        fun settlement(
            before: JSONObject = baseline,
            after: JSONObject = current,
            target: JSONObject? = link,
        ): String {
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(after) }
            assertEquals(Settlement.CHANGED, samples.classification())
            return samples.report(after, 1500, navigation = true, originalTarget = target).getString("settle")
        }

        for (title in listOf("Other page", "", JSONObject.NULL, null)) {
            for (beforeSide in listOf(false, true)) {
                val before = copy(baseline)
                val after = copy(current)
                val window = (if (beforeSide) before else after).getJSONArray("windows").getJSONObject(0)
                if (title == null) window.remove("title") else window.put("title", title)
                assertEquals(
                    "Unknown, empty or changed titles must not prove the page title unchanged",
                    "changed",
                    settlement(before, after),
                )
            }
        }
        val emptyBefore = copy(baseline)
        val emptyAfter = copy(current)
        for (page in listOf(emptyBefore, emptyAfter)) page.getJSONArray("windows").getJSONObject(0).put("title", "")
        assertEquals("Two empty titles must not prove the page title unchanged", "changed", settlement(emptyBefore, emptyAfter))
        for (beforeSide in listOf(false, true)) {
            val before = copy(baseline)
            val after = copy(current)
            (if (beforeSide) before else after).getJSONArray("windows").getJSONObject(0).put("titleTruncated", true)
            assertEquals("changed", settlement(before, after))
        }
        assertEquals("changed", settlement(target = null))
        assertEquals("changed", settlement(target = copy(link).put("targetUrl", "")))
        assertEquals("changed", settlement(target = copy(link).apply { remove("targetUrl") }))
        assertEquals("changed", settlement(after = copy(current).put("connection", 2)))
        assertEquals("changed", settlement(after = copy(current).put("selectionScope", json("window" to 1))))
        assertEquals("changed", settlement(before = copy(baseline).put("windows", JSONArray())))
        assertEquals("changed", settlement(after = copy(current).put("windows", JSONArray())))
        val anotherWindow = copy(current)
        anotherWindow.getJSONArray("windows").getJSONObject(0).put("title", "Other page")
        anotherWindow.getJSONArray("windows").put(observedWindow(2).put("title", "Page"))
        assertEquals("A different window's equal title must not downgrade the clicked window", "changed", settlement(after = anotherWindow))
    }

    @Test fun submittedFillAllowsOnlyItsOwnTextAndSystemNoChangeRetainsTheComparisonFact() {
        val input = node("e1", "old").put("editable", true).put("description", "Search")
        val before = tree(input)
        val after = tree(copy(input).put("text", "new")).put("sequence", 2)
        val samples = SettledSamples(before)
        repeat(2) { samples.accept(after) }
        assertEquals(
            "unsettled",
            samples.report(after, 1500, navigation = true, originalTarget = input, submitted = true).getString("settle"),
        )
        assertEquals("changed", samples.report(after, 1500, navigation = true, originalTarget = input).getString("settle"))
        val same = SettledSamples(before)
        repeat(2) { same.accept(copy(before).put("sequence", 2)) }
        val data = same.report(copy(before).put("sequence", 2), 1500, systemAction = true)
        assertEquals("unsettled", data.getString("settle"))
        assertTrue(data.getBoolean("noChangeObserved"))
        assertEquals("unchanged", data.getJSONObject("observedChange").getString("state"))
    }

    @Test fun sharedUnreadableFieldsDoNotProveNavigationOnlyChangesWhileKnownNullsRemainComparable() {
        for ((owner, field) in listOf(0 to "actions[0].label", 1 to "stateDescription", 0 to null)) {
            val target = node("e1", "Link").put("clickable", true).put("actions", testActions("click"))
            val other = node("e2", "Other").put("stateDescription", JSONObject.NULL)
            val nodes = listOf(target, other)
            if (field != null) nodes[owner].put("unavailable", JSONArray(listOf(json("field" to field))))
            val before = tree(*nodes.toTypedArray())
            val after = copy(before).put("sequence", 2)
            val currentNodes = after.getJSONArray("nodes").objects()
            currentNodes[0].put("focused", true)
            UiSemantics.project(currentNodes)
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(after) }
            assertEquals(Settlement.CHANGED, samples.classification())
            val facts = samples.report(after, 1500, navigation = true, originalTarget = target)
            assertEquals(if (field == null) "unsettled" else "changed", facts.getString("settle"))
            if (field == null) {
                assertTrue(target.isNull("description"))
                assertEquals(0, target.getJSONArray("unavailable").length())
            }
        }
    }

    @Test fun accessibilityFocusLossDoesNotAllowAnotherNodeToGainInputFocus() {
        fun action(id: Int) = json("id" to id, "name" to UiSemantics.actionName(id), "label" to null)
        val other = node("e1", "Other").put("actions", JSONArray(listOf(action(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS))))
        val target = node("e2", "Link").put("clickable", true).put("actions", testActions("click"))
        val before = tree(other, target)
        val after = copy(before).put("sequence", 2)
        after
            .getJSONArray(
                "nodes",
            ).getJSONObject(0)
            .put("actions", JSONArray(listOf(action(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS))))
        after.getJSONArray("nodes").getJSONObject(1).put("focused", true)

        fun settlement(): String {
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(after) }
            return samples.report(after, 1500, navigation = true, originalTarget = target).getString("settle")
        }
        assertEquals("unsettled", settlement())
        after.getJSONArray("nodes").getJSONObject(0).put("focused", true)
        assertEquals("changed", settlement())
    }

    @Test fun combinedInputAndAccessibilityFocusLossPreservesActionLabels() {
        fun actions(vararg ids: Int) = JSONArray(ids.map { json("id" to it, "name" to UiSemantics.actionName(it), "label" to "Focus") })
        val other =
            node("other", "Other")
                .put("focused", true)
                .put("actions", actions(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS, AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS))
        val target = node("link", "Link").put("clickable", true).put("actions", testActions("click"))
        val before = tree(other, target)
        val after = copy(before).put("sequence", 2)
        after
            .getJSONArray("nodes")
            .getJSONObject(0)
            .put("focused", false)
            .put("actions", actions(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, AccessibilityNodeInfo.ACTION_FOCUS))
        after.getJSONArray("nodes").getJSONObject(1).put("focused", true)

        fun settlement(): String {
            val samples = SettledSamples(before)
            repeat(2) { samples.accept(after) }
            return samples.report(after, 1500, navigation = true, originalTarget = target).getString("settle")
        }
        assertEquals("unsettled", settlement())
        after
            .getJSONArray("nodes")
            .getJSONObject(0)
            .getJSONArray("actions")
            .getJSONObject(0)
            .put("label", "Different action")
        assertEquals("changed", settlement())
    }

    @Test fun aLaterSuccessfulSampleReplacesTheFailedObservationAndClearsItsSamplingError() {
        val run = UiRun("check", null, JSONObject(), UiBudget(5000) { 0L })
        val samples = SettledSamples(null)
        val failed = tree().put("scope", JSONArray(listOf(json("window" to 1, "state" to "rootUnavailable"))))
        samples.observe(
            {
                run.recordSample(failed)
                throw Rejected("rootUnavailable", "Selected root unavailable")
            },
            inspect = null,
        )
        assertEquals("Selected root unavailable", samples.report(run.observation, 100).getString("snapshotError"))
        val recovered = tree(node("e1", "Checked")).put("sequence", 2)
        samples.observe({ recovered.also(run::recordSample) }, inspect = null)
        val facts = samples.report(run.observation, 300)
        assertEquals(recovered, run.observation)
        assertFalse(facts.has("snapshotError"))
    }

    @Test fun sampleLimitsStopNegativeWaitsButRequestCutoffsDoNotAndLateSamplesStayUnevaluated() {
        fun limited(source: String) =
            tree(node("e1", "Other"))
                .put("partial", true)
                .put("missing", JSONArray(listOf(json("reason" to "collectionLimit"))))
                .put("collectionCutoff", source)
        val longBudget = UiBudget(11000) { 0L }
        val args = json("gone" to true, "selector" to json("text" to "Missing"))
        val wait = UiWait(args)
        assertFalse(wait.observe(limited("sampleLimit"), longBudget).has("error"))
        val limitedResult = wait.observe(limited("sampleLimit"), longBudget)
        assertEquals("collectionLimit", limitedResult.getJSONObject("error").getString("code"))
        assertTrue(limitedResult.getString("reason").contains("cannot prove absence"))
        assertTrue(limitedResult.getString("reason").contains("use a positive condition"))
        val requestOnly = UiWait(args)
        repeat(2) { assertFalse(requestOnly.observe(limited("request"), longBudget).has("error")) }
        var now = 0L
        val shortBudget = UiBudget(5000) { now }
        val shortWait = UiWait(args)
        shortWait.observe(limited("sampleLimit"), shortBudget)
        now = shortBudget.deadline
        val late = shortWait.observe(limited("request"), shortBudget)
        assertEquals("observation", late.getJSONObject("data").getString("cutoffStage"))
        assertTrue(late.getString("reason").contains("per-sample collection time limit"))
        assertTrue(late.getString("reason").contains("use a positive condition"))
        assertFalse(late.has("error"))
    }

    @Test fun positiveWaitFailuresReportSampleLimitsWithoutSuggestingAnotherPositiveCondition() {
        var now = 0L
        val budget = UiBudget(11000) { now }
        val wait = UiWait(json("text" to "Missing"))
        val limited =
            tree(node("e1", "Other"))
                .put("partial", true)
                .put("missing", JSONArray(listOf(json("reason" to "collectionLimit"))))
                .put("collectionCutoff", "sampleLimit")
        repeat(2) {
            val result = wait.observe(limited, budget)
            assertFalse(result.has("error"))
            assertTrue(result.getString("reason").startsWith("Condition was not met within the request budget"))
            assertTrue(result.getString("reason").contains("per-sample collection time limit"))
            assertFalse(result.getString("reason").contains("use a positive condition"))
            assertFalse(result.getString("reason").contains("cannot prove absence"))
        }
        now = budget.deadline
        val expired = wait.observe(limited, budget)
        assertTrue(expired.getString("reason").contains("per-sample collection time limit"))
        assertFalse(expired.getString("reason").contains("use a positive condition"))
        assertFalse(expired.has("error"))
    }

    @Test fun aMissingTextMatchDoesNotClaimCompletenessWhenAnEligibleTextFieldCouldNotBeRead() {
        val unreadable = node("e1", "").put("unavailable", JSONArray(listOf(json("field" to "text"))))
        val result = UiWait(json("text" to "Missing")).observe(tree(unreadable), UiBudget(5000) { 0L })
        val predicate = result.getJSONObject("data").getJSONObject("predicate")
        assertFalse(predicate.getBoolean("complete"))
        assertEquals(1, predicate.getInt("unknown"))
    }

    @Test fun successfulScrollOmitsOnlyThePreviouslySuppressedSettleAndKeepsObservedFacts() {
        val data =
            json(
                "stopReason" to "found",
                "predicate" to json("matches" to 1),
                "settle" to "unsettled",
                "observedChange" to json("state" to "changed"),
            )
        val found = outcome("scroll-until", data = copy(data))
        UiPublication.settleFoundScroll(found)
        assertFalse(found.getJSONObject("data").has("settle"))
        assertEquals("changed", found.getJSONObject("data").getJSONObject("observedChange").getString("state"))
        val loading = outcome("scroll-until", data = copy(data).put("loading", true))
        UiPublication.settleFoundScroll(loading)
        assertEquals("unsettled", loading.getJSONObject("data").getString("settle"))
    }

    @Test fun repairProvenanceSurvivesAChangedRefusalReasonButDoesNotDescribeOtherSamplesOrDispatches() {
        val sampled = tree(node("e1", "Ready")).put("sequence", 2)

        fun run() = UiRun("click", null, json("ref" to "e1"), UiBudget(5000) { 0L })
        val repaired = run()
        repaired.recordSample(sampled)
        repaired.repairedFrom(sampled)
        val rejected = repaired.failure(Rejected("ambiguous", "Fresh candidates were ambiguous"))
        assertTrue(rejected.getJSONObject("data").getBoolean("freshRepair"))
        assertEquals(Outcome.NOT_SENT, rejected.getString("result"))
        val cached = run()
        cached.recordSample(sampled)
        assertFalse(cached.failure(Rejected("notReady", "No click action")).getJSONObject("data").has("freshRepair"))
        repaired.recordSample(copy(sampled).put("sequence", 3))
        assertTrue(
            repaired.failure(Rejected("notReady", "A later row-read stage rejected")).getJSONObject("data").getBoolean("freshRepair"),
        )
        repaired.recordSample(copy(sampled).put("sequence", 1))
        assertFalse(repaired.failure(Rejected("notReady", "Older sample")).getJSONObject("data").has("freshRepair"))
        val dispatched = run()
        dispatched.recordSample(sampled)
        dispatched.repairedFrom(sampled)
        dispatched.begin(outcome("click", Outcome.UNKNOWN))
        assertFalse(dispatched.failure(IllegalStateException("No reply")).getJSONObject("data").has("freshRepair"))
    }
}
