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
