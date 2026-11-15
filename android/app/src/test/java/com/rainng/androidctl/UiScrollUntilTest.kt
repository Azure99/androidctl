package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScrollUntilTest {
    @Test fun aMissingRouteKeepsDirectionAdviceBeforeAnyStepAndTheExecutedPrefixAfterScrolling() {
        val before = scrollTree()
        for (completed in listOf(0, 1)) {
            val progress = ScrollProgress(bound(before), scrollArgs())
            if (completed == 1) completeStep(progress)
            progress.inspect(Result.success(before))
            progress.nextStep(UiAction.SCROLL_FORWARD)
            progress.failure(Rejected("routeUnavailable", "No forward route; use androidctl scroll container up"))
            val response = JSONObject(encodeWorkerResult(progress.result(2))).getJSONObject("result")
            assertEquals(if (completed == 0) Outcome.NOT_SENT else Outcome.FAILED, response.getString("result"))
            assertEquals(
                if (completed == 0) {
                    "After scrolling 0 steps, the next scroll was not sent: No forward route; use androidctl scroll container up"
                } else {
                    "After scrolling 1 steps, the container is at its end; no target matched"
                },
                response.getString("reason"),
            )
            val data = response.getJSONObject("data")
            assertEquals(completed, data.getInt("completedSteps"))
            assertEquals("routeUnavailable", data.getString("stopReason"))
            val step = data.getJSONObject("step")
            assertEquals(Outcome.NOT_SENT, step.getString("result"))
            assertFalse(step.getJSONObject("data").getBoolean("dispatchStarted"))
            assertEquals("routeUnavailable", step.getJSONObject("error").getString("code"))
            assertEquals(completed == 0, response.toString().contains("androidctl scroll container up"))
        }
    }

    @Test fun containsCannotTreatUnreadOrTruncatedFieldsAsACompleteNegativeSample() {
        val before = scrollTree()
        val container = bound(before)
        for (field in listOf("text", "description", "stateDescription")) {
            val current = scrollTree(false, 2)
            val inside =
                current
                    .getJSONArray("nodes")
                    .getJSONObject(2)
                    .put("text", "")
                    .put(field, "Unread prefix")
            inside.getJSONArray("unavailable").put(json("field" to field, "reason" to "truncated"))
            UiSemantics.project(current.getJSONArray("nodes").objects())
            val unknown = container.inspectText(current, "needle")
            assertEquals(1, unknown.getInt("unknown"))
            assertEquals(0, unknown.getInt("matches"))
            assertFalse(unknown.getBoolean("complete"))
            assertFalse(unknown.has("ref"))
            inside.put("visible", false)
            assertTrue(container.inspectText(current, "needle").getBoolean("complete"))
            inside.put("visible", true).put(field, "").put("unavailable", JSONArray())
            UiSemantics.project(current.getJSONArray("nodes").objects())
            assertTrue(container.inspectText(current, "needle").getBoolean("complete"))
        }
    }

    @Test fun callbackProtocolFailureStopsTheBoundedScrollAndKeepsItsStepDiagnostic() {
        val tree = scrollTree()
        val progress = ScrollProgress(bound(tree), containsArgs())
        progress.inspect(Result.success(tree))
        progress.nextStep(UiAction.SCROLL_FORWARD)
        progress.dispatched()
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), null, actionCallbackProblem(IllegalStateException("Trailing bytes")))
        progress.receipt(outcome("scroll-forward", receipt.classify(), data = json("platform" to receipt.json())))
        assertFalse(progress.needsScroll)
        assertFalse(progress.inspect(Result.success(scrollTree(true, 2))))
        val response = JSONObject(encodeWorkerResult(progress.result(2))).getJSONObject("result")
        assertEquals(Outcome.UNKNOWN, response.getString("result"))
        assertEquals(0, progress.completedSteps)
        assertEquals(
            "actionProtocol",
            response
                .getJSONObject("data")
                .getJSONObject("step")
                .getJSONObject("data")
                .getJSONObject("platform")
                .getJSONObject("callbackError")
                .getString("code"),
        )
    }

    @Test fun containsReturnsActualVisibleMatchesWithoutCanonicalOrActionIdentityRequirements() {
        val before = scrollTree()
        assertEquals(0, bound(before).inspectText(before, "results").getInt("matches"))
        assertEquals(0, bound(before).inspectText(before, "needle").getInt("matches"))
        val tree = scrollTree(true)
        val nodes = tree.getJSONArray("nodes").objects() + node("second", "Needle too", "container")
        val original = nodes[1].put("scrollable", false).put("clickable", true).put("text", "")
        nodes[2].put("enabled", false).put("refAvailable", false).remove("sourceId")
        nodes.last().put("refAvailable", true)
        UiSemantics.project(nodes)
        tree.put("nodes", JSONArray(nodes))
        assertEquals("container", nodes[2].getJSONObject("view").getString("selectionTarget"))
        val progress = ScrollProgress(ScrollContainer(tree, copy(original)), containsArgs())
        assertFalse(progress.inspect(Result.success(tree)))
        val result = progress.result(1)
        assertEquals(Outcome.DONE, result.getString("result"))
        val data = result.getJSONObject("data")
        assertEquals(0, data.getInt("completedSteps"))
        assertFalse(data.has("step"))
        val predicate = data.getJSONObject("predicate")
        assertEquals(structure(JSONArray(listOf("inside", "second"))), structure(predicate.getJSONArray("refs")))
        assertEquals(2, predicate.getInt("matches"))
        assertEquals("text", predicate.getString("field"))
        assertEquals("Needle", predicate.getString("matchedText"))
        assertTrue(predicate.getBoolean("complete"))
        assertFalse(predicate.has("ref"))
        assertFalse(predicate.has("candidates"))
    }

    @Test fun containsPartialPositiveCompletesRecoveryAndKeepsTheActualScrollReceipt() {
        val before = scrollTree()
        val container = bound(before)
        val partial = scrollTree(false, 2)
        partial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
        val inside = partial.getJSONArray("nodes").getJSONObject(2).put("text", "Needle unread")
        inside.getJSONArray("unavailable").put(json("field" to "text", "reason" to "truncated"))
        val initial = ScrollProgress(container, containsArgs())
        assertTrue(initial.inspect(Result.success(partial)))
        assertEquals(Outcome.NOT_SENT, initial.result(1).getString("result"))
        val progress = ScrollProgress(container, containsArgs())
        completeStep(progress)
        val receipt = structure(progress.step!!)
        assertTrue(progress.inspect(Result.success(partial)))
        assertTrue(progress.needsObservation)
        assertFalse(progress.needsScroll)
        inside.put("description", "Known Needle description").put("refAvailable", false)
        assertFalse(progress.inspect(Result.success(partial)))
        assertEquals(Outcome.DONE, progress.result(3).getString("result"))
        assertEquals(1, progress.completedSteps)
        assertEquals(receipt, structure(progress.step!!))
        val predicate = progress.result(3).getJSONObject("data").getJSONObject("predicate")
        assertFalse(predicate.getBoolean("complete"))
        assertEquals(structure(JSONArray(listOf("inside"))), structure(predicate.getJSONArray("refs")))
        assertEquals("description", predicate.getString("field"))
        assertEquals(0, predicate.getInt("unknown"))
        val initialPositive = ScrollProgress(container, containsArgs())
        assertFalse(initialPositive.inspect(Result.success(partial)))
        assertEquals(Outcome.DONE, initialPositive.result(1).getString("result"))
        inside.put("visible", false)
        val hidden = ScrollProgress(container, containsArgs())
        assertTrue(hidden.inspect(Result.success(partial)))
        assertEquals(Outcome.NOT_SENT, hidden.result(1).getString("result"))
        assertEquals(
            0,
            hidden
                .result(1)
                .getJSONObject("data")
                .getJSONObject("predicate")
                .getInt("matches"),
        )
        inside.put("visible", true)
        partial.getJSONArray("nodes").getJSONObject(0).put("sourceId", "replacement-root")
        assertEquals("changed", assertThrows(Rejected::class.java) { container.inspectText(partial, "needle") }.code)
    }

    @Test fun initialFoundIsReadOnlyAndSearchExcludesTheContainerAndOutsideCanonicalTargets() {
        val before = scrollTree()
        val container = bound(before)
        val selector = UiSelector(json("text" to "Needle"))
        assertEquals(0, container.inspect(before, selector).getInt("matches"))
        assertEquals(0, container.inspect(before, UiSelector(json("text" to "Results"))).getInt("matches"))
        val after = scrollTree(true, 2)
        after.getJSONArray("nodes").getJSONObject(1).put("actions", JSONArray())
        after.getJSONArray("nodes").getJSONObject(2).put("enabled", false)
        val progress = ScrollProgress(container, scrollArgs())
        progress.inspect(Result.success(after))
        assertEquals(Outcome.DONE, progress.result(1).getString("result"))
        assertEquals(0, progress.completedSteps)
        assertFalse(progress.result(1).getJSONObject("data").has("step"))
        assertEquals(
            "inside",
            progress
                .result(1)
                .getJSONObject("data")
                .getJSONObject("predicate")
                .getJSONArray("refs")
                .getString(0),
        )
        val absorbed = scrollTree(true, 2)
        absorbed
            .getJSONArray("nodes")
            .getJSONObject(1)
            .put("text", "")
            .put("scrollable", false)
            .put("clickable", true)
        UiSemantics.project(absorbed.getJSONArray("nodes").objects())
        assertEquals(
            "container",
            absorbed
                .getJSONArray("nodes")
                .getJSONObject(2)
                .getJSONObject("view")
                .getString("selectionTarget"),
        )
        assertEquals(1, bound(absorbed).inspect(absorbed, selector).getInt("matches"))
    }

    @Test fun onlyProvablyExternalGapsCanBeExcludedFromSubtreeCompleteness() {
        val original = scrollTree()
        val container = bound(original)
        val selector = UiSelector(json("text" to "Needle"))
        val otherRoot = scrollTree(true, 2).put("partial", true)
        otherRoot.getJSONArray("missing").put(json("window" to 2, "reason" to "nodeUnavailable"))
        otherRoot.getJSONArray("scope").put(json("window" to 2, "state" to "failed"))
        assertTrue(container.inspect(otherRoot, selector).getBoolean("complete"))
        val otherBranch = scrollTree(true, 2).put("partial", true)
        otherBranch.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        otherBranch.getJSONArray("missing").put(json("ref" to "outside", "unreadChildren" to 1))
        otherBranch.getJSONArray("nodes").getJSONObject(3).put("childrenIncomplete", true)
        assertTrue(container.inspect(otherBranch, selector).getBoolean("complete"))
        for (gap in listOf(json("reason" to "collectionLimit"), json("window" to 1, "reason" to "nodeUnavailable"))) {
            val unknown = scrollTree(true, 2).put("partial", true)
            unknown.getJSONArray("missing").put(gap)
            assertFalse(container.inspect(unknown, selector).getBoolean("complete"))
        }
        val innerGap = scrollTree(true, 2)
        innerGap
            .getJSONArray("nodes")
            .getJSONObject(1)
            .put("childrenIncomplete", true)
            .put("missingChildIndex", 3)
        assertFalse(container.inspect(innerGap, selector).getBoolean("complete"))
        val unknownField = scrollTree(true, 2)
        unknownField
            .getJSONArray("nodes")
            .getJSONObject(2)
            .getJSONArray("unavailable")
            .put(json("field" to "text"))
        assertEquals(1, container.inspect(unknownField, selector).getInt("unknown"))
    }

    @Test fun originalSourceIdentityAndRootCannotBeReplacedByMatchingNames() {
        val before = scrollTree()
        val container = bound(before)
        val selector = UiSelector(json("text" to "Needle"))
        val newSource = scrollTree(true, 2)
        newSource.getJSONArray("nodes").getJSONObject(1).put("sourceId", "replacement")
        assertThrows(Rejected::class.java) { container.inspect(newSource, selector) }
        val newRoot = scrollTree(true, 2)
        newRoot.getJSONArray("nodes").getJSONObject(0).put("sourceId", "replacement-root")
        assertEquals("changed", assertThrows(Rejected::class.java) { container.inspect(newRoot, selector) }.code)
        val changedName = scrollTree(true, 2)
        changedName
            .getJSONArray("nodes")
            .getJSONObject(1)
            .getJSONObject("view")
            .put("name", "Other container")
        assertEquals("changed", assertThrows(Rejected::class.java) { container.inspect(changedName, selector) }.code)
        assertThrows(Rejected::class.java) { container.inspect(scrollTree(true).put("connection", 2), selector) }
    }

    @Test fun initialPartialWaitsAndMultipleVisibleMatchesSucceedWithoutAnotherScroll() {
        val tree = scrollTree()
        val partial = scrollTree(false, 2).put("partial", true)
        partial.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        partial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
        partial.getJSONArray("missing").put(json("ref" to "container", "unreadChildren" to 1))
        val multiple = scrollTree(true, 3)
        val nodes = multiple.getJSONArray("nodes").objects() + node("duplicate", "Needle", "container").put("refAvailable", true)
        UiSemantics.project(nodes)
        multiple.put("nodes", JSONArray(nodes))
        for (afterScroll in listOf(false, true)) {
            val progress = ScrollProgress(bound(tree), scrollArgs())
            if (afterScroll) completeStep(progress)
            assertTrue(progress.inspect(Result.success(partial)))
            assertTrue(progress.needsObservation)
            assertFalse(progress.needsScroll)
            assertFalse(progress.inspect(Result.success(multiple)))
            assertEquals(Outcome.DONE, progress.result(2).getString("result"))
            assertEquals(if (afterScroll) 1 else 0, progress.completedSteps)
            assertEquals(
                2,
                progress
                    .result(2)
                    .getJSONObject("data")
                    .getJSONObject("predicate")
                    .getJSONArray("refs")
                    .length(),
            )
        }
    }

    @Test fun freshFailurePendingUnknownAndFailedFinalCheckKeepTheActualContinuousPrefix() {
        val tree = scrollTree()
        val progress = ScrollProgress(bound(tree), scrollArgs())
        completeStep(progress)
        progress.nextStep(UiAction.SCROLL_FORWARD)
        val request = run()
        request.remember(progress.result(2))
        val beforeDispatch = request.failure(Rejected("stale", "Original container refresh failed", subject = "ref"))
        assertEquals(1, beforeDispatch.getJSONObject("data").getInt("completedSteps"))
        assertFalse(
            beforeDispatch
                .getJSONObject("data")
                .getJSONObject("step")
                .getJSONObject("data")
                .getBoolean("dispatchStarted"),
        )
        request.begin(progress.pending())
        val pending = request.response(expired = true)
        assertEquals(Outcome.UNKNOWN, pending.getString("result"))
        val pendingData = pending.getJSONObject("data")
        assertEquals(1, pendingData.getInt("completedSteps"))
        assertEquals(2, pendingData.getJSONObject("step").getInt("index"))
        assertTrue(pendingData.getJSONObject("step").getJSONObject("data").getBoolean("dispatchStarted"))
        progress.dispatched()
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), null)
        progress.receipt(outcome("scroll-forward", receipt.classify(), data = json("platform" to receipt.json())))
        assertEquals(Outcome.UNKNOWN, progress.result(2).getString("result"))
        assertEquals(1, progress.completedSteps)
        assertFalse(progress.inspect(Result.success(scrollTree(true, 3))))
        assertEquals(Outcome.UNKNOWN, progress.result(3).getString("result"))
        assertEquals(1, progress.completedSteps)
        val checked = ScrollProgress(bound(tree), scrollArgs())
        completeStep(checked)
        checked.failure(Rejected("finalCheckUnavailable", "Request cutoff reached before target check"))
        assertEquals(Outcome.FAILED, checked.result(2).getString("result"))
        assertEquals(Outcome.DONE, checked.step!!.getString("result"))
        assertTrue(checked.result(2).getJSONObject("data").has("finalCheckUnavailable"))
    }

    @Test fun lastAllowedScrollCanFindTheTargetAndRepeatedCompleteSamplesDoNotDeclareAnEnd() {
        val before = scrollTree()
        val container = bound(before)
        val progress = ScrollProgress(container, scrollArgs(1))
        progress.inspect(Result.success(before))
        assertTrue(progress.needsScroll)
        completeStep(progress)
        progress.inspect(Result.success(scrollTree(true, 2)))
        assertEquals(Outcome.DONE, progress.result(2).getString("result"))
        assertFalse(progress.needsScroll)
        val lazy = ScrollProgress(container, scrollArgs())
        repeat(2) {
            lazy.inspect(Result.success(scrollTree()))
            assertTrue(lazy.needsScroll)
        }
        lazy.nextStep(UiAction.SCROLL_FORWARD)
        lazy.dispatched()
        val rejected = ActionReceipt(ActionAcceptance.Accepted(false), false)
        lazy.receipt(outcome("scroll-forward", rejected.classify(), data = json("platform" to rejected.json())))
        assertEquals(Outcome.FAILED, lazy.result(1).getString("result"))
        assertEquals(0, lazy.completedSteps)
        assertFalse(lazy.needsScroll)
        assertEquals(structure(rejected.json()), structure(lazy.step!!.getJSONObject("data").getJSONObject("platform")))
    }

    @Test fun platformIntRequestBoundsAreValidatedBeforeAnyUiWork() {
        validateScrollUntil(scrollArgs(Int.MAX_VALUE))
        for (value in listOf(0, -1, Int.MAX_VALUE.toLong() + 1, 1.5, "2", true)) {
            assertThrows(Rejected::class.java) { validateScrollUntil(scrollArgs().put("maxSteps", value)) }
        }
        for (invalid in listOf(
            scrollArgs().put("ref", ""),
            scrollArgs().put("direction", "next"),
            scrollArgs().put("selector", JSONObject()),
        )) {
            assertThrows(Rejected::class.java) { validateScrollUntil(invalid) }
        }
    }

    @Test fun maximumLegalSelectorAndFailurePrefixFitTheActualWorkerEnvelope() {
        val args = scrollArgs(Int.MAX_VALUE).put("selector", json("name" to "x".repeat(Limits.REQUEST_JSON_BYTES - 1024)))
        assertTrue(json("command" to "scroll-until", "args" to args).toString().toByteArray().size <= Limits.REQUEST_JSON_BYTES)
        validateScrollUntil(args)
        val tree = scrollTree()
        val container = bound(tree)
        val progress = ScrollProgress(container, args)
        progress.inspect(Result.success(tree))
        completeStep(progress)
        val data = progress.result(2).getJSONObject("data")
        data.put("completedSteps", Int.MAX_VALUE)
        data.getJSONObject("step").put("index", Int.MAX_VALUE)
        progress.failure(Rejected("snapshotBudget", "\u0001".repeat(65536)))
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val budget = UiBudget(5000) { 0L }
        val request = UiRun("scroll-until", lease, args, budget)
        val delivery = UiDelivery(sessions, "worker")
        val capture = delivery.createCapture(lease, tree, true, budget)
        val image =
            json(
                "id" to "i1",
                "format" to "jpeg",
                "mimeType" to "image/jpeg",
                "sourceWidth" to 1921,
                "sourceHeight" to 1079,
                "width" to 1280,
                "height" to 719,
                "mappingKnown" to false,
            )
        delivery.image(lease, capture, byteArrayOf(1, 2), image, budget)
        data.put("capture", capture).put("artifacts", delivery.describe(lease, capture)).put("image", image)
        request.begin(progress.result(2))
        request.remember(progress.result(2))
        val response = request.response(expired = true)
        val rawBytes = json("result" to response).toString().toByteArray().size
        assertTrue(rawBytes > Limits.REPLY_JSON_BYTES)
        println("scroll-until unprojected worker envelope: $rawBytes bytes")
        val encoded = encodeWorkerResult(response)
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val result = JSONObject(encoded).getJSONObject("result")
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertEquals(Int.MAX_VALUE, result.getJSONObject("data").getInt("completedSteps"))
        assertEquals(Outcome.DONE, result.getJSONObject("data").getJSONObject("step").getString("result"))
        assertTrue(result.getJSONObject("data").has("finalCheckUnavailable"))
        assertEquals(
            args.getJSONObject("selector").getString("name"),
            result.getJSONObject("data").getJSONObject("selector").getString("name"),
        )
        assertTrue(result.getJSONObject("data").getJSONObject("finalCheckUnavailable").getBoolean("diagnosticTruncated"))
        assertTrue(
            result
                .getJSONObject("data")
                .getJSONObject("finalCheckUnavailable")
                .getString("message")
                .contains("65536 UTF-16 units"),
        )
        assertEquals(capture, result.getJSONObject("data").getString("capture"))
        assertEquals(structure(image), structure(result.getJSONObject("data").getJSONObject("image")))
        assertEquals(
            "image/jpeg",
            result
                .getJSONObject("data")
                .getJSONObject("artifacts")
                .getJSONObject("image")
                .getString("mimeType"),
        )
        delivery.imageFailed(lease, capture, problem(Rejected("screenshotUnavailable", "JPEG encoding failed")), budget)
        data.remove("image")
        data.put("imageError", "JPEG encoding failed").put("artifacts", delivery.describe(lease, capture))
        request.remember(progress.result(2))
        val imageFailure = JSONObject(encodeWorkerResult(request.response())).getJSONObject("result")
        assertEquals(Outcome.FAILED, imageFailure.getString("result"))
        assertEquals(Int.MAX_VALUE, imageFailure.getJSONObject("data").getInt("completedSteps"))
        assertEquals(Outcome.DONE, imageFailure.getJSONObject("data").getJSONObject("step").getString("result"))
        assertEquals("JPEG encoding failed", imageFailure.getJSONObject("data").getString("imageError"))

        val pending = ScrollProgress(container, args)
        pending.result(2).getJSONObject("data").put("completedSteps", Int.MAX_VALUE - 1)
        pending.nextStep(UiAction.SCROLL_FORWARD)
        pending.dispatched()
        val failedCall = ActionReceipt(ActionAcceptance.Failed(problem(Rejected("callback", "\u0001".repeat(65536)))), null)
        pending.receipt(outcome("scroll-forward", failedCall.classify(), data = json("platform" to failedCall.json())))
        val unknown = JSONObject(encodeWorkerResult(pending.result(2))).getJSONObject("result")
        assertEquals(Outcome.UNKNOWN, unknown.getString("result"))
        assertEquals(Int.MAX_VALUE - 1, unknown.getJSONObject("data").getInt("completedSteps"))
        assertEquals(Int.MAX_VALUE, unknown.getJSONObject("data").getJSONObject("step").getInt("index"))
        assertTrue(
            unknown
                .getJSONObject("data")
                .getJSONObject("step")
                .getJSONObject("data")
                .getBoolean("dispatchStarted"),
        )
    }

    @Test fun postObservationConsumerWaitsForCompleteRecoveryWithoutAnotherScroll() {
        val before = scrollTree()
        val container = bound(before)
        val partial = scrollTree(false, 2).put("partial", true)
        partial.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        partial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
        partial.getJSONArray("missing").put(json("ref" to "container", "unreadChildren" to 1))
        val stopped = ScrollProgress(container, scrollArgs())
        completeStep(stopped)
        assertTrue(stopped.inspect(Result.success(partial)))
        assertFalse(stopped.needsScroll)
        assertTrue(stopped.needsObservation)
        val response = run()
        response.remember(stopped.result(2))
        val saved = response.response().getJSONObject("data")
        assertEquals(1, saved.getInt("completedSteps"))
        assertEquals(Outcome.DONE, saved.getJSONObject("step").getString("result"))
        assertEquals(2, saved.getJSONObject("predicate").getInt("sequence"))
        assertEquals("observationPending", saved.getString("stopReason"))
        assertFalse(stopped.inspect(Result.success(scrollTree(true, 3))))
        assertEquals(Outcome.DONE, stopped.result(3).getString("result"))
        assertEquals(1, stopped.completedSteps)
        val resumed = ScrollProgress(container, scrollArgs())
        completeStep(resumed)
        assertTrue(resumed.inspect(Result.success(partial)))
        assertTrue(resumed.inspect(Result.success(scrollTree(false, 3))))
        assertTrue(resumed.needsScroll)
        assertFalse(resumed.needsObservation)
        val cutoff = ScrollProgress(container, scrollArgs())
        completeStep(cutoff)
        cutoff.inspect(Result.success(partial))
        cutoff.deadline()
        assertFalse(cutoff.needsObservation)
        assertEquals("observationIncomplete", cutoff.result(2).getJSONObject("data").getString("stopReason"))
        assertTrue(cutoff.result(2).getString("reason").contains("1 steps"))
        assertTrue(cutoff.result(2).getString("reason").contains("cutoff"))
        for (error in listOf(
            Rejected("collectionFailed", "Collector failed after sequence 2"),
            Rejected("leaseEnded", "Next check failed"),
        )) {
            val progress = ScrollProgress(container, scrollArgs())
            completeStep(progress)
            assertTrue(progress.inspect(Result.success(scrollTree(false, 2))))
            val request = run()
            assertTrue(request.budget.remaining() > 0)
            request.remember(progress.result(2))
            assertFalse(progress.inspect(Result.failure(error)))
            request.remember(progress.result(2))
            val result = request.response()
            assertEquals(Outcome.FAILED, result.getString("result"))
            val data = result.getJSONObject("data")
            assertEquals(1, data.getInt("completedSteps"))
            assertEquals(Outcome.DONE, data.getJSONObject("step").getString("result"))
            assertEquals(2, data.getJSONObject("predicate").getInt("sequence"))
            assertEquals(error.code, data.getJSONObject("finalCheckUnavailable").getString("code"))
            assertFalse(progress.needsScroll)
        }
    }

    @Test fun containsRejectsConflictingSelectorsAndNonStringValues() {
        assertThrows(Rejected::class.java) { validateScrollUntil(scrollArgs().put("contains", "Needle")) }
        for (value in listOf(5, true, JSONObject.NULL)) {
            val args = scrollArgs().apply { remove("selector") }.put("contains", value)
            assertThrows(Rejected::class.java) { validateScrollUntil(args) }
        }
    }

    @Test fun responseCutoffDuringPartialRecoveryReportsTheActualStopAndPreservesItsPrefix() {
        val before = scrollTree()
        val progress = ScrollProgress(bound(before), scrollArgs())
        completeStep(progress)
        val partial = scrollTree(false, 2).put("partial", true)
        partial.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        partial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
        partial.getJSONArray("missing").put(json("ref" to "container", "unreadChildren" to 1))
        progress.inspect(Result.success(partial))
        assertTrue(progress.needsObservation)
        for (state in listOf(Outcome.FAILED, Outcome.UNKNOWN)) {
            val pending = copy(progress.result(2)).put("result", state)
            val expectedData = pending.getJSONObject("data")
            val request = run()
            request.remember(pending)
            val response = request.response(expired = true)
            assertEquals(state, response.getString("result"))
            assertTrue(response.getString("reason").contains("1 steps"))
            assertTrue(response.getString("reason").contains("incomplete at the request cutoff"))
            val data = response.getJSONObject("data")
            assertEquals("observationIncomplete", data.getString("stopReason"))
            assertEquals(1, data.getInt("completedSteps"))
            assertEquals(structure(expectedData.getJSONObject("step")), structure(data.getJSONObject("step")))
            assertEquals(structure(expectedData.getJSONObject("predicate")), structure(data.getJSONObject("predicate")))
        }
    }

    @Test fun selectorExistenceUsesTheVisibleMatchInsteadOfItsInvisibleCanonicalActionTarget() {
        val before = scrollTree()
        val container = bound(before)
        val canonical = node("button", parent = "container").put("clickable", true).put("visible", false).put("refAvailable", true)
        val label = node("label", "Needle", "button").put("refAvailable", true)
        val nodes = before.getJSONArray("nodes").objects().filter { it.getString("ref") != "inside" } + listOf(canonical, label)
        UiSemantics.project(nodes)
        val tree = scrollTree(false, 2).put("nodes", JSONArray(nodes))
        assertEquals("button", label.getJSONObject("view").getString("selectionTarget"))
        val invisible = container.inspect(tree, UiSelector(json("text" to "Needle")))
        assertEquals(1, invisible.getInt("matches"))
        assertTrue(invisible.getBoolean("complete"))
        assertEquals(0, invisible.getInt("unknown"))
        assertEquals(1, invisible.getInt("matches"))
        canonical.put("visible", true).put("enabled", false)
        UiSemantics.project(nodes)
        val visible = container.inspect(tree, UiSelector(json("text" to "Needle")))
        assertEquals("label", visible.getJSONArray("refs").getString(0))
        assertTrue(visible.getBoolean("complete"))
    }

    private fun bound(tree: JSONObject) = ScrollContainer(tree, copy(tree.getJSONArray("nodes").getJSONObject(1)))

    private fun containsArgs(): JSONObject = scrollArgs().apply { remove("selector") }.put("contains", "Needle")

    private fun completeStep(progress: ScrollProgress) {
        progress.nextStep(UiAction.SCROLL_FORWARD)
        progress.dispatched()
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), true)
        progress.receipt(outcome("scroll-forward", receipt.classify(), data = json("platform" to receipt.json())))
    }

    private fun run(args: JSONObject = scrollArgs()): UiRun {
        val sessions = Sessions({ 0L }) { }
        return UiRun("scroll-until", sessions.openForTest(SessionOwner("pair", "task", "host")), args, UiBudget(5000) { 0L })
    }
}
