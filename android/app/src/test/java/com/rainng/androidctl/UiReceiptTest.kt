package com.rainng.androidctl

import org.junit.Assert.assertEquals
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

}
