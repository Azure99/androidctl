package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRefRepairExecutionTest {
    @Test fun defaultStyleInternalSamplesPreserveThePublishedRefAndStillRejectChangedFreshIdentity() {
        val snapshots = UiSnapshot()
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val delivery = UiDelivery(sessions, "worker")

        fun install(nodes: List<JSONObject>): SnapshotAssembly =
            snapshots.assemble(collectedTree(nodes)).also { snapshots.install(it, null) }

        fun publish() {
            val tree = snapshots.cached()
            delivery.createCapture(lease, tree, false, UiBudget(5000) { 0L }) { snapshots.published(tree) }
        }

        val original = install(listOf(clickTarget())).targets.values.single()
        val originalRef = original.facts.getString("ref")
        publish()

        fun run() =
            UiRun(
                "click",
                Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                json("ref" to originalRef),
                UiBudget(5000) { 0L },
            )

        repeat(3) { install(listOf(node("popup", "Popup"))) }
        publish()
        val absent = run()
        assertEquals(
            "stale",
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(snapshots, absent, { error("An absent ref cannot trigger repair") }) { _, _ ->
                    error("An absent ref cannot reach action admission")
                }
            }.code,
        )
        assertFalse(absent.dispatchStarted)

        install(listOf(clickTarget()))
        val current = install(listOf(clickTarget())).targets.values.single()
        publish()
        assertEquals(originalRef, current.facts.getString("ref"))
        assertNotSame(original.handle, current.handle)
        val admitted = run()
        var dispatched = 0
        val answer =
            UiRefRepair.perform(snapshots, admitted, { error("A current original ref needs no repair") }) { target, method ->
                assertEquals("original", method)
                assertSame(current.handle, target.handle)
                // JVM stubs cannot refresh Android handles; exercise the real identity/readiness gates with fresh facts.
                val fresh = copy(current.facts)
                UiVerification.requireOriginalIdentity(target.facts, fresh)
                assertEquals(null, UiAction.CLICK.notReadyReason(fresh))
                admitted.begin(outcome("click", Outcome.UNKNOWN))
                dispatched++
                outcome("click", Outcome.DONE)
            }
        assertEquals(Outcome.DONE, answer.getString("result"))
        assertEquals(1, dispatched)

        val changed = copy(current.facts)
        changed.getJSONObject("view").put("name", "Different field")
        val rejected = run()
        var attempts = 0
        val error =
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(snapshots, rejected, {
                    sampledTree(nodes = listOf(changed)).put("sequence", 2).also(rejected::recordSample)
                }) { target, _ ->
                    attempts++
                    throw assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(target.facts, changed) }
                }
            }
        val failure = rejected.failure(error)
        assertEquals(Outcome.NOT_SENT, failure.getString("result"))
        assertEquals("stale", failure.getJSONObject("error").getString("code"))
        assertEquals("ref", failure.getJSONObject("error").getString("subject"))
        assertTrue(failure.getJSONObject("data").getBoolean("freshRepair"))
        assertEquals(1, attempts)
        assertFalse(rejected.dispatchStarted)
        assertEquals(1, dispatched)
        snapshots.close(null)
    }

    private fun clickTarget(): JSONObject =
        node("target", "Field").put("className", "android.widget.Button").put("clickable", true).put("actions", testActions("click"))

    private class Request(
        command: String = "click",
    ) {
        var now = 0L
        val budget = UiBudget(5000) { now }
        val run =
            UiRun(
                command,
                Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                json("ref" to "e1"),
                budget,
            )
        val snapshots = UiSnapshot()

        init {
            install("e1")
        }

        fun install(ref: String): JSONObject {
            val facts = node(ref, "Field").put("refAvailable", true)
            UiSemantics.project(listOf(facts))
            val tree = sampledTree(nodes = listOf(facts))
            // The repair orchestration only passes the handle through to the action callback.
            val target = UiTarget(AccessibilityNodeInfo(), facts)
            snapshots.install(SnapshotAssembly(tree, mapOf(ref to target)), null)
            return tree
        }
    }

    private fun rejection(): JSONObject =
        outcome("click", Outcome.NOT_SENT).put("error", json("code" to "changed", "subject" to "selection"))

    @Test fun callbackProtocolFailureKeepsTheReceiptAfterLaterFailureAndNeverRepairsOrResends() {
        val request = Request()
        var attempts = 0
        val answer =
            UiRefRepair.perform(request.snapshots, request.run, { error("A callback failure must not trigger ref repair") }) { _, _ ->
                attempts++
                request.run.begin(outcome("click", Outcome.UNKNOWN, "Platform action result pending"))
                val reply = ActionReply(5000) { 0 }
                reply.receive {
                    checkActionCallbackLayout(ACTION_INTERACTION, 4)
                    true
                }
                val receipt = reply.awaitResult(ActionAcceptance.Accepted(true))
                outcome("click", receipt.classify(), data = json("platform" to receipt.json()))
            }
        request.run.remember(answer)
        val failed = request.run.failure(Rejected("snapshotBudget", "Post-action observation exceeded its budget"))
        assertEquals(1, attempts)
        assertEquals(Outcome.UNKNOWN, failed.getString("result"))
        assertEquals(
            "actionProtocol",
            failed
                .getJSONObject("data")
                .getJSONObject("platform")
                .getJSONObject("callbackError")
                .getString("code"),
        )
    }

    @Test fun returnedOutcomesOtherThanNotSentNeverRepair() {
        for (result in listOf(Outcome.UNKNOWN, Outcome.FAILED, Outcome.DONE)) {
            val request = Request()
            val first = rejection().put("result", result)
            var attempts = 0
            val answer =
                UiRefRepair.perform(request.snapshots, request.run, { error("$result must not trigger capture") }) { _, _ ->
                    attempts++
                    first
                }
            assertEquals(structure(first), structure(answer))
            assertEquals(1, attempts)
        }
    }

    @Test fun aRejectionNeedsARepairableObjectAndCode() {
        for (issue in listOf(
            null,
            json("code" to "arguments"),
            json("code" to "notReady"),
            json("code" to "stale"),
            json("code" to "changed"),
            json("code" to "stale", "subject" to "image"),
            json("code" to "changed", "subject" to "container"),
        )) {
            val request = Request()
            val first = outcome("click", Outcome.NOT_SENT)
            if (issue != null) first.put("error", issue)
            val answer = UiRefRepair.perform(request.snapshots, request.run, { error("$issue must not trigger capture") }) { _, _ -> first }
            assertEquals(structure(first), structure(answer))
        }
    }

    @Test fun dispatchedReturnAndExceptionNeverRepair() {
        for (throwAfterDispatch in listOf(false, true)) {
            val request = Request()
            val first = rejection()
            val error = Rejected("changed", "Rejected after dispatch", subject = "selection")
            val pending = outcome("click", Outcome.UNKNOWN)
            var attempts = 0
            val perform = {
                UiRefRepair.perform(request.snapshots, request.run, { error("A dispatched action must not trigger capture") }) { _, _ ->
                    attempts++
                    request.run.begin(pending)
                    if (throwAfterDispatch) throw error
                    first
                }
            }
            if (throwAfterDispatch) {
                assertSame(error, assertThrows(Rejected::class.java) { perform() })
            } else {
                assertEquals(structure(first), structure(perform()))
            }
            assertEquals(1, attempts)
            assertEquals(Outcome.UNKNOWN, request.run.failure(error).getString("result"))
        }
    }

    @Test fun aReturnedRejectionCannotStartRepairAfterItsBudgetExpires() {
        val request = Request()
        val first = rejection()
        val answer =
            UiRefRepair.perform(request.snapshots, request.run, { error("An exhausted budget must not trigger capture") }) { _, _ ->
                request.now = request.budget.deadline
                first
            }
        assertEquals(structure(first), structure(answer))
    }

    @Test fun aReplacementRejectionEndsTheOnlyRepairAndClearsOriginalFacts() {
        for ((code, subject) in listOf("stale" to "ref", "changed" to "selection", "identityUnknown" to null)) {
            val request = Request()
            val events = mutableListOf<String>()
            val answer =
                UiRefRepair.perform(request.snapshots, request.run, {
                    events.add("capture")
                    request.install("e2")
                }) { target, method ->
                    events.add("$method:${target.facts.getString("ref")}")
                    if (method == "original") {
                        request.run.resolve(method, target.facts)
                        request.run.select("click", target.facts)
                        throw Rejected(code, "Original target changed", subject = subject)
                    }
                    request.run.failure(Rejected(code, "Replacement also changed", subject = subject))
                }
            assertEquals(listOf("original:e1", "capture", "signature:e2"), events)
            assertEquals("Replacement also changed", answer.getString("reason"))
            assertEquals(code, answer.getJSONObject("error").getString("code"))
            assertFalse(answer.getJSONObject("data").has("resolved"))
            assertFalse(answer.getJSONObject("data").has("selected"))
        }
    }

    @Test fun positionalAmbiguityReturnsTheNewObservationWithoutASecondAction() {
        for (singleAnchor in listOf(false, true)) {
            val request = Request()
            val source = request.snapshots.target("e1").facts
            source
                .put("packageName", "fixture")
                .put("resourceId", "fixture:id/field")
                .put("text", if (singleAnchor) "" else "Field")
                .put("actions", if (singleAnchor) JSONArray() else testActions("click", "focus"))
            UiSemantics.project(listOf(source))
            val near = copy(source).put("ref", "near").put("sourceId", "near")
            val far = copy(source).put("ref", "far").put("sourceId", "far").put("bounds", JSONArray(listOf(0, 200, 100, 300)))
            val tree = sampledTree(sequence = 2, nodes = listOf(near, far))
            UiRefs(100).replace(tree)
            var attempts = 0
            val error =
                assertThrows(Rejected::class.java) {
                    UiRefRepair.perform(request.snapshots, request.run, { tree.also(request.run::recordSample) }) { _, _ ->
                        attempts++
                        rejection()
                    }
                }
            val result = request.run.failure(error)
            assertEquals(1, attempts)
            assertEquals("ambiguous", result.getJSONObject("error").getString("code"))
            assertEquals(Outcome.NOT_SENT, result.getString("result"))
            assertFalse(result.getJSONObject("data").getBoolean("dispatchStarted"))
            assertTrue(result.getJSONObject("data").getBoolean("freshRepair"))
            assertSame(tree, request.run.observation)
            request.snapshots.close(null)
        }
    }

    @Test fun aRepairSelectionFailureDoesNotRetryAndReportsTheRecoveryError() {
        val request = Request()
        var attempts = 0
        val failure =
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(request.snapshots, request.run, {
                    json("partial" to true, "nodes" to JSONArray())
                }) { _, _ ->
                    attempts++
                    rejection()
                }
            }
        val answer = request.run.failure(failure)
        assertEquals(1, attempts)
        assertEquals(Outcome.NOT_SENT, answer.getString("result"))
        assertEquals("identityUnknown", answer.getJSONObject("error").getString("code"))
        assertFalse(request.run.dispatchStarted)
    }

    @Test fun anExistingAmbiguousPoolReachesOrdinaryKeyAndFillFailuresWithoutDispatch() {
        for (command in listOf("click", "key", "fill")) {
            val request = Request(command)
            val root = node("root").put("className", "android.widget.FrameLayout")
            val candidates = (1..7).map { node("candidate$it", "Field", "root").put("refAvailable", true) }
            UiSemantics.project(listOf(root) + candidates)
            val error =
                assertThrows(Rejected::class.java) {
                    UiRefRepair.perform(request.snapshots, request.run, { sampledTree(nodes = listOf(root) + candidates) }) { _, _ ->
                        outcome(command, Outcome.NOT_SENT).put("error", json("code" to "changed", "subject" to "selection"))
                    }
                }
            val answer =
                if (command == "fill") {
                    val progress = FillProgress(null, false)
                    progress.fail(FillStep.FILL, error)
                    progress.result()
                } else {
                    request.run.failure(error)
                }
            val deliveredError = if (command == "fill") answer.getJSONObject("data").getJSONObject("fill") else answer
            assertEquals("ambiguous", deliveredError.getJSONObject("error").getString("code"))
            org.junit.Assert.assertTrue(deliveredError.getString("reason").contains("candidate ref=candidate"))
            org.junit.Assert.assertTrue(deliveredError.getString("reason").contains("candidates omitted"))
            assertFalse(request.run.dispatchStarted)
        }
    }

    @Test fun responseDuringCaptureKeepsTheFirstFactAndPreventsReplacementDispatch() {
        val request = Request()
        var returned: JSONObject? = null
        val failure =
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(request.snapshots, request.run, {
                    returned = request.run.response(expired = true)
                    request.install("e2")
                }) { _, method ->
                    if (method == "original") {
                        rejection()
                    } else {
                        request.run.begin(null)
                        error("The replacement dispatched after the response")
                    }
                }
            }
        assertEquals("requestEnded", failure.code)
        assertFalse(request.run.dispatchStarted)
        val response = requireNotNull(returned)
        assertEquals(Outcome.NOT_SENT, response.getString("result"))
        assertEquals("changed", response.getJSONObject("error").getString("code"))
        assertEquals("selection", response.getJSONObject("error").getString("subject"))
        assertFalse(response.getJSONObject("data").getBoolean("dispatchStarted"))
    }

    @Test fun responseAfterReplacementSelectionHasNoOriginalFactAndPreventsDispatch() {
        val request = Request()
        var returned: JSONObject? = null
        val failure =
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(request.snapshots, request.run, { request.install("e2") }) { _, method ->
                    if (method == "original") {
                        rejection()
                    } else {
                        returned = request.run.response(expired = true)
                        request.run.begin(null)
                        error("The replacement dispatched after the response")
                    }
                }
            }
        assertEquals("requestEnded", failure.code)
        assertFalse(request.run.dispatchStarted)
        val response = requireNotNull(returned)
        assertEquals(Outcome.NOT_SENT, response.getString("result"))
        assertFalse(response.has("error"))
    }
}
