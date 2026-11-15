package com.rainng.androidctl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiReceiptTest {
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

    @Test fun longStateDescriptionIsSummarizedOnlyAtTheOuterLimit() {
        val field = node("e1").put("checked", "true").put("stateDescription", "\u0001".repeat(65536))
        val receipt = UiVerification.verifiedResult(outcome("check"), UiVerification.evaluate(UiAction.CHECK, json(), field))
        val data = JSONObject(encodeWorkerResult(receipt)).getJSONObject("result").getJSONObject("data")
        assertEquals("matches", data.getString("verification"))
        assertFalse(data.has("stateDescription"))
        assertEquals(65536, data.getJSONObject("stateDescriptionSummary").getInt("length"))
    }
}
