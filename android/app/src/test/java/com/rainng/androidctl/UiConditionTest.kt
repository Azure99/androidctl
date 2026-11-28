package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiConditionTest {
    @Test fun aTimelySampleThatMatchesDuringEvaluationStillWinsWhenEvaluationUsesTheRemainingBudget() {
        for (matches in listOf(false, true)) {
            var now = 0L
            val budget = UiBudget(5000) { now }
            val sample =
                object : JSONObject(canonicalTree(node("target", "Ready")).toString()) {
                    override fun optJSONArray(name: String?): JSONArray? {
                        if (name == "nodes") now = budget.deadline
                        return super.optJSONArray(name)
                    }
                }
            val args = json("selector" to json("name" to if (matches) "Ready" else "Absent"))
            val result = UiWait(args).observe(sample, budget)
            assertEquals(0L, budget.remaining())
            assertEquals(if (matches) Outcome.DONE else Outcome.FAILED, result.getString("result"))
            val data = result.getJSONObject("data")
            if (matches) {
                assertFalse(data.has("cutoffStage"))
            } else {
                assertEquals("evaluation", data.getString("cutoffStage"))
            }
        }
    }

    @Test fun positiveWaitsRetainLimitsAndCandidatesWithoutStoppingEarly() {
        val budget = UiBudget(5000) { 0L }
        for (args in listOf(
            json("text" to "Missing"),
            json("selector" to json("text" to "Missing")),
            json("app" to "missing.app"),
        )) {
            val wait = UiWait(args)
            repeat(3) { index ->
                val result = wait.observe(limitedTree("nodeLimit", index + 1), budget)
                assertFalse(result.has("error"))
                assertEquals(Outcome.FAILED, result.getString("result"))
                assertEquals(
                    "nodeLimit",
                    result
                        .getJSONObject("data")
                        .getJSONObject("predicate")
                        .getJSONArray("limits")
                        .getString(0),
                )
            }
        }
    }

    @Test fun unicodeDashPunctuationMatchesWithoutFoldingOtherPunctuation() {
        for (dash in listOf("-", "‐", "‑", "–", "—", String(Character.toChars(0x10EAD)))) {
            assertEquals("target name", UiCondition.folded("Target${dash}Name"))
        }
        assertEquals("target/name", UiCondition.folded("Target/Name"))
    }

    @Test fun textMatchingRetainsUnknownEligibleFieldsButIgnoresHintsAndInvisibleNodes() {
        val known = node("known", "Straße")
        known.getJSONArray("unavailable").put(json("field" to "stateDescription", "reason" to "readFailed"))
        val positive = UiCondition.matchText(known, UiCondition.folded("STRASSE"))
        assertEquals("text", positive.field)
        assertFalse(positive.unknown)
        for (field in listOf("text", "description", "stateDescription")) {
            for (reason in listOf("truncated", "readFailed")) {
                val target = node("e1").put(field, "Unavailable prefix")
                target.getJSONArray("unavailable").put(json("field" to field, "reason" to reason))
                val unknown = UiCondition.matchText(target, "needle")
                assertEquals(null, unknown.field)
                assertTrue(unknown.unknown)
                target.put("visible", false)
                assertFalse(UiCondition.matchText(target, "needle").unknown)
            }
        }
        val hint = node("hint").put("showingHintText", true)
        hint.getJSONArray("unavailable").put(json("field" to "text", "reason" to "truncated"))
        val excluded = UiCondition.matchText(hint, "needle")
        assertEquals(null, excluded.field)
        assertFalse(excluded.unknown)
        hint.getJSONArray("unavailable").put(json("field" to "description", "reason" to "readFailed"))
        assertTrue(UiCondition.matchText(hint, "needle").unknown)
    }

    @Test fun appConditionUsesTheVirtualTargetsFocusedWindowRatherThanMainActiveState() {
        val sample = canonicalTree(node("target", "Ready"))
        val window = sample.getJSONArray("windows").getJSONObject(0)
        val name = window.getJSONObject("content").getString("packageName")
        window.put("displayId", 7).put("active", false).put("focused", true)
        assertTrue(UiCondition(json("app" to name)).evaluate(sample, computedAtMs = 1500L).matched)
        window.put("active", true).put("focused", false)
        assertFalse(UiCondition(json("app" to name)).evaluate(sample, computedAtMs = 1500L).matched)
    }

    @Test fun goneRequiresACompleteTreeWithNoTrueOrUnknownSelectorMatches() {
        val condition = UiCondition(json("gone" to true, "selector" to json("text" to "Saving")))
        val target = node("e1", "Saving")
        var evaluation = condition.evaluate(tree(target), computedAtMs = 1500L)
        assertFalse(evaluation.matched)
        assertEquals(1, evaluation.predicate!!.getInt("matches"))
        target.getJSONArray("unavailable").put(json("field" to "text", "reason" to "truncated"))
        evaluation = condition.evaluate(tree(target), computedAtMs = 1500L)
        assertFalse(evaluation.matched)
        assertEquals(0, evaluation.predicate!!.getInt("matches"))
        assertEquals(1, evaluation.predicate.getInt("unknown"))
        val differentRole = UiCondition(json("gone" to true, "selector" to json("role" to "button", "text" to "Saving")))
        assertTrue(differentRole.evaluate(tree(target), computedAtMs = 1500L).matched)
        target.put("visible", false)
        evaluation = condition.evaluate(tree(target), computedAtMs = 1500L)
        assertTrue(evaluation.matched)
        assertEquals(0, evaluation.predicate!!.getInt("unknown"))
        evaluation = condition.evaluate(tree().put("partial", true), computedAtMs = 1500L)
        assertFalse(evaluation.matched)
        assertFalse(evaluation.predicate!!.getBoolean("complete"))
        evaluation = condition.evaluate(tree(), computedAtMs = 1500L)
        assertTrue(evaluation.matched)
        assertTrue(evaluation.predicate!!.getBoolean("complete"))
    }

    @Test fun conditionsRejectConflictsAndSelectorsOutsideGoneAtTheDeviceBoundary() {
        for (args in listOf(
            json("gone" to true, "text" to "Ready", "selector" to json("text" to "Saving")),
            json("app" to "fixture", "gone" to true),
            json("gone" to true),
            json("gone" to true, "selector" to JSONObject()),
            json("gone" to true, "selector" to json("unknown" to "Saving")),
            json("screenChange" to true, "selector" to json("text" to "Saving")),
            json("app" to "fixture", "selector" to json("text" to "Saving")),
            json("screenChange" to false),
            json("screenChange" to true, "text" to "Ready"),
        )) {
            val error = assertThrows(Rejected::class.java) { UiCondition(args) }
            assertEquals("arguments", error.code)
            assertEquals("condition", error.argument)
            val run = UiRun("wait", Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS), args, UiBudget(5000) { 0 })
            assertEquals(Outcome.NOT_SENT, run.failure(error).getString("result"))
        }
    }

    @Test fun publishedChangeKeepsCompleteBaselineAndSeparatesCurrentWindowEvidence() {
        for (selection in listOf(JSONObject(), json("package" to "fixture"), json("window" to 1))) {
            val sessions = Sessions({ 0L }) { }
            val delivery = UiDelivery(sessions, "worker")
            val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
            val before =
                tree(
                    node("e1", "Before"),
                ).put("selectionScope", selection).put("scope", rootScope())
            delivery.createCapture(lease, before, false, UiBudget(5000) { 0L })
            val baseline = delivery.publishedBaseline(lease, before)
            val condition = UiCondition(json("screenChange" to true))
            condition.published(baseline, copy(selection), computedAtMs = 1500L)
            assertFalse(condition.evaluate(copy(before).put("sequence", 2), computedAtMs = 1500L).matched)
            val after =
                tree(node("e1", "After").put("windowId", if (selection.has("window")) 1 else 2))
                    .put("selectionScope", copy(selection))
                    .put("sequence", 3)
                    .put(
                        "scope",
                        rootScope(if (selection.has("window")) 1 else 2, if (selection.length() == 0) "other" else "fixture"),
                    )
            val partial = condition.evaluate(copy(after).put("partial", true), computedAtMs = 1500L)
            assertEquals(!selection.has("window"), partial.matched)
            assertFalse(partial.predicate!!.getBoolean("complete"))
            val changed = condition.evaluate(after, computedAtMs = 1500L)
            assertTrue(changed.matched)
            assertEquals(
                1,
                changed.predicate!!
                    .getJSONArray("scope")
                    .getJSONObject(0)
                    .getInt("window"),
            )
            assertEquals(
                if (selection.has("window")) 1 else 2,
                changed.predicate
                    .getJSONArray("currentScope")
                    .getJSONObject(0)
                    .getInt("window"),
            )
            val mismatch =
                if (selection.has("window")) {
                    json("window" to 2)
                } else if (selection.has("package")) {
                    json("package" to "other")
                } else {
                    json(
                        "window" to 1,
                    )
                }
            val error =
                assertThrows(
                    Rejected::class.java,
                ) { UiCondition(json("screenChange" to true)).published(baseline, mismatch, computedAtMs = 1500L) }
            assertEquals("scopeMismatch", error.code)
        }
    }

    @Test fun waitFailureKeepsLastPredicateAndOnlyRetriesTransientSamplingErrors() {
        val wait = UiWait(json("text" to "Ready"))
        val sample = tree(node("e1", "Ready"))
        val budget = UiBudget(5000) { 0 }
        wait.observe(sample, budget)
        val matched = wait.observe(copy(sample).put("sequence", 2), budget)
        assertEquals(Outcome.DONE, matched.getString("result"))
        assertEquals("", matched.getString("reason"))
        for (code in listOf("snapshotBudget", "timeout")) {
            val failed = wait.observationFailed(Rejected(code, "Unavailable"))
            assertTrue(failed.retryable)
            assertEquals(Outcome.FAILED, failed.result.getString("result"))
            assertEquals("Observation failed: Unavailable", failed.result.getString("reason"))
            assertFalse(failed.result.has("error"))
            assertEquals(
                2L,
                failed.result
                    .getJSONObject("data")
                    .getJSONObject("predicate")
                    .getLong("sequence"),
            )
        }
        assertEquals(Outcome.FAILED, wait.observe(tree(node("e1", "Other")).put("sequence", 3), budget).getString("result"))
        for (error in listOf(
            Rejected("session", "Session ended"),
            Rejected("scopeMismatch", "Published scope differs"),
            IllegalStateException("Collector failed"),
        )) {
            val failed = wait.observationFailed(error)
            assertFalse(failed.retryable)
            assertEquals(message(error), failed.result.getString("reason"))
            assertEquals(problem(error).toString(), failed.result.getJSONObject("error").toString())
        }
    }

    @Test fun everySelectionFailureRemainsRetryableWithoutMakingOtherScopeMismatchesRetryable() {
        val wait = UiWait(json("text" to "Ready"))
        for (selectionFailure in UiScope.Failure.entries) {
            val failure = wait.observationFailed(selectionFailure.rejection(json()), selectionFailure)
            assertTrue(failure.retryable)
            assertFalse(failure.result.has("error"))
            assertEquals("Observation failed: ${selectionFailure.message}", failure.result.getString("reason"))
        }
        val unrelated = wait.observationFailed(Rejected("scopeMismatch", "Ref belongs to another package"))
        assertFalse(unrelated.retryable)
        assertEquals("scopeMismatch", unrelated.result.getJSONObject("error").getString("code"))
    }

    @Test fun anExplicitPackageWaitCanMatchAfterTheRequestedWindowAppears() {
        val scope = json("package" to "fixture")
        val wait = UiWait(json("text" to "Ready", "scope" to scope))
        val unavailable = tree().put("selectionScope", scope)
        unavailable.remove("nodes")
        unavailable.remove("scope")
        unavailable
            .getJSONArray("windows")
            .getJSONObject(0)
            .getJSONObject("content")
            .put("packageName", "other.app")
        val selection = UiScope.select(scope, unavailable.getJSONArray("windows").objects())
        when (selection) {
            is UiScope.Failure -> selection.recordInObservation(unavailable)
            is UiScope.Selected -> error("The requested package must be absent")
        }
        val signals = UiSignals(1, "androidctl")
        val sample = UiSample(unavailable, UiCheck(signals, signals.beforeCheck(null)))
        val budget = UiBudget(5000) { 0L }
        val error = assertThrows(Rejected::class.java) { wait.observe(sample, budget) }
        assertEquals("scopeMismatch", error.code)
        assertTrue(wait.observationFailed(error, sample.selectionFailure).retryable)
        val ready = tree(node("ready", "Ready")).put("selectionScope", scope).put("sequence", 2)
        assertEquals(Outcome.DONE, wait.observe(UiSample(ready, sample.check), budget).getString("result"))
    }

    @Test fun aLateCompleteSampleCannotTurnTheExplicitWaitIntoDone() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        val wait = UiWait(json("text" to "Missing"))
        val sample = tree(node("e1", "Ready"))
        val first = wait.observe(sample, budget)
        assertEquals(Outcome.FAILED, first.getString("result"))
        now = budget.deadline
        val late = wait.observe(copy(sample).put("sequence", 2), budget)
        assertEquals(Outcome.FAILED, late.getString("result"))
        assertTrue(late.getString("reason").contains("within the request budget"))
        assertEquals("observation", late.getJSONObject("data").getString("cutoffStage"))
        assertEquals(
            structure(first.getJSONObject("data").getJSONObject("predicate")),
            structure(late.getJSONObject("data").getJSONObject("predicate")),
        )
    }

    @Test fun waitOwnsPublishedBaselineRejections() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val delivery = UiDelivery(sessions, "worker")
        val args = json("screenChange" to true)
        val missing = UiWait(args).start(delivery, lease, null, computedAtMs = 1500L)
        assertEquals(Outcome.NOT_SENT, missing.getString("result"))
        assertEquals("noSnapshot", missing.getJSONObject("error").getString("code"))
        val partial = tree(node("e1", "Before")).put("partial", true).put("selectionScope", JSONObject())
        delivery.createCapture(lease, partial, false, UiBudget(5000) { 0L })
        val rejected = UiWait(args).start(delivery, lease, partial, computedAtMs = 1500L)
        assertEquals(Outcome.NOT_SENT, rejected.getString("result"))
        assertEquals("partialBaseline", rejected.getJSONObject("error").getString("code"))
    }

    @Test fun selectorWaitReturnsACurrentStaticDisabledTargetWithoutActionReadiness() {
        val target = node("static", "Create new contact").put("enabled", false)
        val sample = canonicalTree(target).put("sequence", 17)
        val condition = UiCondition(json("selector" to json("name" to "Create new contact")))
        val result = condition.evaluate(sample, computedAtMs = 1500L)
        assertTrue(result.matched)
        assertEquals(listOf(target.getString("ref")), refs(result.predicate!!))
        assertEquals(17L, result.predicate.getLong("sequence"))
        assertFalse(target.getBoolean("clickable"))
        assertEquals(0, target.getJSONArray("actions").length())
        target.put("refAvailable", false)
        assertTrue(condition.evaluate(sample, computedAtMs = 1500L).matched)
        assertFalse(target.getBoolean("refAvailable"))
        target.put("refAvailable", true).put("visible", false)
        assertFalse(condition.evaluate(sample, computedAtMs = 1500L).matched)
    }

    @Test fun selectorWaitReturnsActualNodesIndependentlyOfActionCanonicalGroups() {
        val button = node("button").put("className", "android.widget.Button").put("clickable", true)
        val label = node("label", "Continue", "button")
        val sample = canonicalTree(button, label)
        val selector = UiSelector(json("name" to "Continue"))
        val matches = selector.inSample(sample)
        assertEquals(2, matches.matches.size)
        assertEquals(listOf(button), matches.targets)
        val condition = UiCondition(json("selector" to json("name" to "Continue")))
        val evaluation = condition.evaluate(sample, computedAtMs = 1500L)
        assertTrue(evaluation.matched)
        assertEquals(listOf(button.getString("ref"), label.getString("ref")), refs(evaluation.predicate!!))
        val gone = UiCondition(json("gone" to true, "selector" to json("name" to "Continue"))).evaluate(sample, computedAtMs = 1500L)
        assertFalse(gone.matched)
        assertEquals(2, gone.predicate!!.getInt("matches"))
        button.put("visible", false)
        assertTrue(condition.evaluate(sample, computedAtMs = 1500L).matched)
        assertEquals(listOf(label.getString("ref")), refs(condition.evaluate(sample, computedAtMs = 1500L).predicate!!))
    }

    @Test fun selectorWaitAcceptsKnownPartialMatchesButDoesNotGuessUnknownFields() {
        val condition = UiCondition(json("selector" to json("text" to "Ready")))
        val target = node("one", "Ready")
        val sample = canonicalTree(target)
        assertTrue(condition.evaluate(sample, computedAtMs = 1500L).matched)
        sample.put("partial", true)
        assertTrue(condition.evaluate(sample, computedAtMs = 1500L).matched)
        sample.put("partial", false).getJSONArray("scope").put(json("window" to 99, "state" to "failed", "package" to null))
        assertTrue(condition.evaluate(sample, computedAtMs = 1500L).matched)
        val unknown = canonicalTree(node("unknown", "Ready"))
        unknown
            .getJSONArray("nodes")
            .getJSONObject(0)
            .getJSONArray("unavailable")
            .put(json("field" to "text", "reason" to "truncated"))
        val evaluation = condition.evaluate(unknown, computedAtMs = 1500L)
        assertFalse(evaluation.matched)
        assertEquals(1, evaluation.predicate!!.getInt("unknown"))
        val multiple = condition.evaluate(canonicalTree(node("one", "Ready"), node("two", "Ready")), computedAtMs = 1500L)
        assertTrue(multiple.matched)
        assertEquals(2, multiple.predicate!!.getInt("targets"))
        assertEquals(2, refs(multiple.predicate).size)
        assertTrue(UiCondition(json("selector" to json("name" to ""))).evaluate(canonicalTree(node("empty")), computedAtMs = 1500L).matched)
    }

    @Test fun goneStopsAfterTwoConsecutiveLimitsOfTheSameKind() {
        val wait = UiWait(json("gone" to true, "selector" to json("name" to "Missing")))
        val budget = UiBudget(5000) { 0L }
        assertFalse(wait.observe(limitedTree("nodeLimit", 1), budget).has("error"))
        assertFalse(wait.observe(limitedTree("treeByteLimit", 2), budget).has("error"))
        val result = wait.observe(limitedTree("treeByteLimit", 3), budget)
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertEquals("treeByteLimit", result.getJSONObject("error").getString("code"))
        assertEquals(0, refs(result.getJSONObject("data").getJSONObject("predicate")).size)
    }

    @Test fun positiveMatchesWinBeforeTheRepeatedLimitFailure() {
        val wait = UiWait(json("selector" to json("text" to "Ready")))
        val budget = UiBudget(5000) { 0L }
        assertFalse(wait.observe(limitedTree("nodeLimit", 1), budget).has("error"))
        val sample = limitedTree("nodeLimit", 2, "Ready")
        val result = wait.observe(sample, budget)
        assertEquals(Outcome.DONE, result.getString("result"))
        assertFalse(result.has("error"))
        assertEquals(
            listOf(sample.getJSONArray("nodes").getJSONObject(0).getString("ref")),
            refs(result.getJSONObject("data").getJSONObject("predicate")),
        )
    }

    @Test fun timeLimitsAndFailedObservationsBreakTheConsecutiveNodeLimitCount() {
        val wait = UiWait(json("gone" to true, "selector" to json("name" to "Missing")))
        val budget = UiBudget(5000) { 0L }
        for ((index, reason) in listOf("nodeLimit", "collectionLimit", "collectionLimit", "nodeLimit").withIndex()) {
            assertFalse(wait.observe(limitedTree(reason, index + 1), budget).has("error"))
        }
        wait.observationFailed(Rejected("snapshotBudget", "No completed sample"))
        assertFalse(wait.observe(limitedTree("nodeLimit", 5), budget).has("error"))
        assertEquals("nodeLimit", wait.observe(limitedTree("nodeLimit", 6), budget).getJSONObject("error").getString("code"))
    }

    @Test fun metadataAndRootLimitsAreRecognizedWithoutInventingNodes() {
        val metadata =
            limitedTree("treeByteLimit", 1).apply {
                remove("nodes")
                remove("missing")
                put("treeProblem", json("code" to "treeByteLimit", "message" to "Metadata exceeded the byte budget"))
            }
        val wait = UiWait(json("gone" to true, "selector" to json("name" to "Missing")))
        val budget = UiBudget(5000) { 0L }
        assertFalse(wait.observe(metadata, budget).has("error"))
        assertEquals("treeByteLimit", wait.observe(copy(metadata).put("sequence", 2), budget).getJSONObject("error").getString("code"))
        val roots =
            canonicalTree().put(
                "scope",
                JSONArray(
                    listOf(
                        json(
                            "window" to 1,
                            "state" to "failed",
                            "problem" to json("code" to "nodeLimit"),
                        ),
                    ),
                ),
            )
        assertEquals(setOf("nodeLimit"), treeLimits(roots))
    }

    private fun refs(predicate: JSONObject): List<String> =
        predicate.getJSONArray("refs").let { values -> (0 until values.length()).map(values::getString) }

    private fun limitedTree(
        reason: String,
        sequence: Int,
        text: String = "Other",
    ): JSONObject =
        canonicalTree(node("target", text))
            .put("sequence", sequence)
            .put("partial", true)
            .put("missing", JSONArray(listOf(json("reason" to reason))))

    private fun canonicalTree(vararg nodes: JSONObject): JSONObject {
        val sample = tree(*nodes).put("missing", JSONArray())
        UiRefs(1).replace(sample)
        return sample
    }

    private fun tree(vararg nodes: JSONObject): JSONObject {
        UiSemantics.project(nodes.toList())
        return json(
            "partial" to false,
            "sequence" to 1,
            "finishedMs" to 1000,
            "connection" to 1,
            "target" to json("displayId" to 0),
            "scope" to rootScope(),
            "windows" to
                JSONArray(
                    nodes
                        .map { it.getInt("windowId") }
                        .distinct()
                        .ifEmpty { listOf(1) }
                        .map(::observedWindow),
                ),
            "selectionScope" to json(),
            "nodes" to JSONArray(nodes.toList()),
        )
    }
}
