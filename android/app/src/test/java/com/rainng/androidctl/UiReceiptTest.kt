package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiReceiptTest {
    @Test fun largeContainsEchoIsSummarizedWhileAllMatchesAndTheScrollReceiptRemainComplete() {
        val contains = " ".repeat(97_000) + "Needle"
        val args = scrollArgs().apply { remove("selector") }.put("contains", contains)
        val request = json("command" to "scroll-until", "args" to args)
        assertTrue(request.toString().toByteArray().size < Limits.REQUEST_JSON_BYTES)
        validateScrollUntil(args)
        val tree = scrollTree()
        val progress = ScrollProgress(ScrollContainer(tree, tree.getJSONArray("nodes").getJSONObject(1)), args)
        progress.inspect(Result.success(tree))
        progress.nextStep(UiAction.SCROLL_FORWARD)
        progress.dispatched()
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), true)
        progress.receipt(outcome("scroll-forward", receipt.classify(), data = json("platform" to receipt.json())))
        progress.inspect(Result.success(scrollTree(true, 2)))
        val result = progress.result(2)
        val data = result.getJSONObject("data")
        val refs = JSONArray((0 until Limits.NODES - 2).map { "e${100_000_000L + it}" })
        val predicate = data.getJSONObject("predicate").put("refs", refs).put("matches", refs.length())
        val originalStep = structure(data.getJSONObject("step"))
        val originalBytes = json("result" to result).toString().toByteArray().size
        assertTrue(originalBytes > Limits.REPLY_JSON_BYTES)

        val encoded = encodeWorkerResult(result)
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val delivered = JSONObject(encoded).getJSONObject("result")
        val deliveredData = delivered.getJSONObject("data")
        assertEquals(Outcome.DONE, delivered.getString("result"))
        assertEquals(1, deliveredData.getInt("completedSteps"))
        assertEquals("found", deliveredData.getString("stopReason"))
        assertEquals(originalStep, structure(deliveredData.getJSONObject("step")))
        assertEquals(structure(predicate), structure(deliveredData.getJSONObject("predicate")))
        assertFalse(deliveredData.has("contains"))
        val summary = deliveredData.getJSONObject("containsSummary")
        assertEquals(contains.length, summary.getInt("length"))
        assertEquals(contains.length, summary.getString("preview").length + summary.getInt("omitted"))
        assertEquals("utf16", summary.getString("unit"))
        assertEquals(contains, data.getString("contains"))
        assertEquals(contains, args.getString("contains"))
        println(
            "scroll-until request=${request.toString().toByteArray().size}, original reply=$originalBytes, encoded=${encoded.toByteArray().size} bytes",
        )
    }

    @Test fun problemQualifiersSurviveWorkerErrorsAndOversizedReceipts() {
        for (error in listOf(
            Rejected("arguments", "\u0001".repeat(65536), argument = "selector"),
            Rejected("changed", "\u0001".repeat(65536), subject = "container"),
        )) {
            val issue = problem(error)
            val received =
                assertThrows(Rejected::class.java) {
                    decodeWorkerReply(json("error" to issue, "uncertain" to true).toString())
                }
            assertEquals(error.code, received.code)
            assertEquals(error.argument, received.argument)
            assertEquals(error.subject, received.subject)
            assertTrue(received.uncertain)
            val response = outcome("scroll-until", Outcome.NOT_SENT, data = json("completedSteps" to 0)).put("error", issue)
            val delivered = decodeWorkerReply(encodeWorkerResult(response))
            val deliveredIssue = delivered.getJSONObject("error")
            assertEquals(error.code, deliveredIssue.getString("code"))
            assertEquals(error.argument.orEmpty(), deliveredIssue.text("argument"))
            assertEquals(error.subject.orEmpty(), deliveredIssue.text("subject"))
            assertTrue(deliveredIssue.getBoolean("diagnosticTruncated"))
            assertEquals(Outcome.NOT_SENT, delivered.getString("result"))
            assertEquals(0, delivered.getJSONObject("data").getInt("completedSteps"))
        }
    }

    @Test fun legalFullValuesRemainCompleteWhenTheActualWorkerEnvelopeFits() {
        for (actual in listOf("x".repeat(64 * 1024), "\"".repeat(64 * 1024), "\\".repeat(64 * 1024))) {
            val verified =
                UiVerification.verifiedResult(
                    outcome("fill"),
                    Verification(
                        VerificationState.MATCHES,
                        facts =
                            json(
                                "actualValue" to actual,
                            ),
                    ),
                )
            val encoded = encodeWorkerResult(verified)
            assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
            val delivered = JSONObject(encoded).getJSONObject("result")
            assertEquals(actual, delivered.getJSONObject("data").getString("actualValue"))
            assertFalse(delivered.getJSONObject("data").has("actualValueSummary"))
        }
    }

    @Test fun escapedLegalTextKeepsVerificationAndMainFactsWithAnExplicitSummary() {
        val actual = "\u0001".repeat(64 * 1024)
        val verified =
            UiVerification.verifiedResult(
                outcome("fill", data = json("sent" to true)),
                Verification(
                    VerificationState.MATCHES,
                    facts =
                        json(
                            "actualValue" to actual,
                        ),
                ),
            )
        val before = sampledTree(17).put("finishedMs", 1000)
        val after = sampledTree(19).put("finishedMs", 1400)
        val observed = PostActionObservation(SettledSamples(before).report(after, computedAtMs = 1500L)).appliedTo(verified)
        assertTrue(json("result" to observed).toString().toByteArray().size > Limits.REPLY_JSON_BYTES)
        val delivered = JSONObject(encodeWorkerResult(observed)).getJSONObject("result")
        val data = delivered.getJSONObject("data")
        assertEquals(Outcome.DONE, delivered.getString("result"))
        assertTrue(data.getBoolean("sent"))
        assertEquals("matches", data.getString("verification"))
        assertFalse(data.has("actualValue"))
        assertEquals(actual.length, data.getJSONObject("actualValueSummary").getInt("length"))
        val change = data.getJSONObject("observedChange")
        assertEquals(17L, change.getLong("baselineSequence"))
        assertEquals(1000L, change.getLong("baselineFinishedMs"))
        assertEquals(500L, change.getLong("baselineAgeMs"))
        assertEquals(1500L, change.getLong("baselineComputedAtMs"))
        assertEquals(actual, verified.getJSONObject("data").getString("actualValue"))
        assertTrue(encodeWorkerResult(verified).toByteArray().size <= Limits.REPLY_JSON_BYTES)
    }

    @Test fun compoundPrefixSurvivesWithoutUsingThePreviewAsAValue() {
        val actual = "\uD83D\uDE00\u0001\u0001\u0001".repeat(9000)
        assertTrue(actual.toByteArray().size <= 64 * 1024)
        val field = node("e1", actual).put("editable", true)
        UiSemantics.project(listOf(field))
        val run =
            UiRun(
                "fill",
                Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                json(
                    "value" to "Expected",
                    "submit" to true,
                ),
                UiBudget(5000) { 0 },
            )
        val progress = FillProgress(field, submitRequested = true)
        run.begin(progress.pending(FillStep.FOCUS, "Focus pending"))
        progress.started(FillStep.FOCUS)
        progress.record(FillStep.FOCUS, outcome("focus"))
        run.begin(progress.pending(FillStep.FILL, "Fill pending"))
        progress.started(FillStep.FILL)
        progress.record(
            FillStep.FILL,
            UiVerification.verifiedResult(outcome("fill"), UiVerification.evaluate(UiAction.FILL, run.args, field)),
        )
        run.remember(progress.result())
        val compound = run.response()
        assertEquals(Outcome.UNKNOWN, compound.getString("result"))
        assertTrue(json("result" to compound).toString().toByteArray().size > Limits.REPLY_JSON_BYTES)
        val delivered = JSONObject(encodeWorkerResult(compound)).getJSONObject("result")
        val data = delivered.getJSONObject("data")
        assertTrue(data.getBoolean("dispatchStarted"))
        assertTrue(data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
        assertTrue(data.getJSONObject("fill").getJSONObject("data").getBoolean("sent"))
        assertEquals(Outcome.UNKNOWN, delivered.getString("result"))
        assertEquals(Outcome.DONE, data.getJSONObject("focus").getString("result"))
        assertEquals(Outcome.NOT_SENT, data.getJSONObject("submit").getString("result"))
        val summary = data.getJSONObject("fill").getJSONObject("data").getJSONObject("actualValueSummary")
        assertEquals("utf16", summary.getString("unit"))
        assertEquals(actual.length, summary.getInt("length"))
        assertEquals(actual.length, summary.getString("preview").length + summary.getInt("omitted"))
    }

    @Test fun matchedWaitTextIsSummarizedWithoutChangingTheMatchingOutcome() {
        val matchedText = "Ready" + "\u0001".repeat(65531)
        assertEquals(Limits.TEXT_BYTES, matchedText.toByteArray().size)
        // This tests the public receipt projection; Android ICU text matching requires a device.
        val wait =
            outcome(
                "wait",
                data =
                    json(
                        "predicate" to json("condition" to "text", "field" to "text", "windowId" to 1, "matchedText" to matchedText),
                    ),
            )
        val delivered = JSONObject(encodeWorkerResult(wait)).getJSONObject("result")
        val predicate = delivered.getJSONObject("data").getJSONObject("predicate")
        assertEquals(Outcome.DONE, delivered.getString("result"))
        assertEquals("text", predicate.getString("condition"))
        assertFalse(predicate.has("matchedText"))
        assertTrue(predicate.has("matchedTextSummary"))
        assertEquals(matchedText, wait.getJSONObject("data").getJSONObject("predicate").getString("matchedText"))
    }

    @Test fun longStateDescriptionIsSummarizedOnlyAtTheOuterLimit() {
        val field = node("e1").put("checked", "true").put("stateDescription", "\u0001".repeat(65536))
        val receipt = UiVerification.verifiedResult(outcome("check"), UiVerification.evaluate(UiAction.CHECK, json(), field))
        val data = JSONObject(encodeWorkerResult(receipt)).getJSONObject("result").getJSONObject("data")
        assertEquals("matches", data.getString("verification"))
        assertFalse(data.has("stateDescription"))
        assertEquals(65536, data.getJSONObject("stateDescriptionSummary").getInt("length"))
    }
}
