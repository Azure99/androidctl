package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FillProgressTest {
    @Test fun relocatedPendingDoesNotUpgradeTheStoredFillBeforeDispatchAdmission() {
        val fixture = FocusedInputFixture()
        val before = fixture.progress.step(FillStep.FILL).toString()
        val confirmed = fixture.confirmedFill()
        fixture.progress.record(
            FillStep.SUBMIT,
            outcome("submit", Outcome.NOT_SENT, data = json("selected" to UiRun.selection("ime", fixture.current))),
        )
        val pending = fixture.progress.pending(FillStep.SUBMIT, "Submit result pending", confirmed)
        assertEquals(
            "matches",
            pending
                .getJSONObject("data")
                .getJSONObject("fill")
                .getJSONObject("data")
                .getString("verification"),
        )
        assertEquals(before, fixture.progress.step(FillStep.FILL).toString())
        val inFlight = run()
        inFlight.begin(pending)
        val response = inFlight.response()
        assertEquals(
            "matches",
            response
                .getJSONObject("data")
                .getJSONObject("fill")
                .getJSONObject("data")
                .getString("verification"),
        )
        assertTrue(
            response
                .getJSONObject("data")
                .getJSONObject("submit")
                .getJSONObject("data")
                .getBoolean("sent"),
        )
        fixture.progress.fail(FillStep.SUBMIT, Rejected("timeout", "Request budget exhausted"))
        val result = fixture.progress.result()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(before, fixture.progress.step(FillStep.FILL).toString())
        assertFalse(
            result
                .getJSONObject("data")
                .getJSONObject("submit")
                .getJSONObject("data")
                .getBoolean("sent"),
        )
    }

    @Test fun relocatedSubmitKeepsTheWriteAndVerificationTargetsThroughReceiptClassification() {
        for (receipt in listOf(
            ActionReceipt(ActionAcceptance.Accepted(true), true),
            ActionReceipt(ActionAcceptance.Accepted(true), false),
            ActionReceipt(ActionAcceptance.Accepted(true), null),
            ActionReceipt(ActionAcceptance.Accepted(false), true),
        )) {
            val fixture = FocusedInputFixture()
            val result = JSONObject(encodeWorkerResult(fixture.submitted(receipt))).getJSONObject("result")
            assertEquals(receipt.classify(), result.getString("result"))
            val data = result.getJSONObject("data")
            val fill = data.getJSONObject("fill").getJSONObject("data")
            val submit = data.getJSONObject("submit").getJSONObject("data")
            assertEquals("old", fill.getJSONObject("selected").getJSONObject("target").getString("ref"))
            assertEquals("new", fill.getJSONObject("verificationTarget").getString("ref"))
            assertTrue(fill.getJSONObject("platform").getBoolean("accepted"))
            assertTrue(fill.getJSONObject("platform").getBoolean("callback"))
            assertEquals("new", submit.getJSONObject("selected").getJSONObject("target").getString("ref"))
            assertTrue(fill.getBoolean("sent"))
            assertTrue(submit.getBoolean("sent"))
            assertFalse(fill.has("verificationError"))
            assertEquals(structure(receipt.json()), structure(submit.getJSONObject("platform")))
        }
    }

    @Test fun callbackProtocolFailureKeepsTheAttemptedFillAndLeavesSubmitUnsent() {
        val progress = FillProgress(target(), true)
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        val receipt = ActionReceipt(ActionAcceptance.Accepted(true), null, actionCallbackProblem(IllegalStateException("Trailing bytes")))
        progress.record(FillStep.FILL, outcome("fill", receipt.classify(), data = json("platform" to receipt.json())))
        val response = JSONObject(encodeWorkerResult(progress.result())).getJSONObject("result")
        assertEquals(Outcome.UNKNOWN, response.getString("result"))
        val fill = response.getJSONObject("data").getJSONObject("fill")
        assertTrue(fill.getJSONObject("data").getBoolean("sent"))
        assertEquals(
            "actionProtocol",
            fill
                .getJSONObject("data")
                .getJSONObject("platform")
                .getJSONObject("callbackError")
                .getString("code"),
        )
        assertFalse(
            response
                .getJSONObject("data")
                .getJSONObject("submit")
                .getJSONObject("data")
                .getBoolean("sent"),
        )
    }

    @Test fun targetedSubmitMismatchKeepsTheAttemptAndEarlierFillFacts() {
        for (prefix in listOf(null, FillStep.FOCUS, FillStep.FILL)) {
            val progress = FillProgress(target(), true)
            if (prefix != null) progress.started(prefix)
            progress.record(FillStep.FOCUS, outcome("focus"))
            progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "Existing value")))
            val fixture = KeyFixture(KeyPlan.single(66), "fill")
            val submitted =
                fixture.execute(
                    wrap = { progress.withStep(FillStep.SUBMIT, it.put("command", "submit")) },
                    started = { progress.started(FillStep.SUBMIT) },
                ) { InputReceipt(attempted = true, mismatch = true, error = json("message" to "target mismatch")) }
            progress.record(FillStep.SUBMIT, submitted.put("command", "submit"))
            val result = progress.result()
            assertEquals(if (prefix == null) Outcome.NOT_SENT else Outcome.FAILED, result.getString("result"))
            assertEquals(prefix != null, fixture.run.mayHaveDispatched(result))
            val data = result.getJSONObject("data")
            assertEquals("matches", data.getJSONObject("fill").getJSONObject("data").getString("verification"))
            val submit = data.getJSONObject("submit")
            assertEquals(Outcome.NOT_SENT, submit.getString("result"))
            assertTrue(submit.getJSONObject("data").getBoolean("sent"))
            assertTrue(
                submit
                    .getJSONObject("data")
                    .getJSONObject("keys")
                    .getJSONObject("failure")
                    .getBoolean("targetMismatch"),
            )
            assertEquals(1, fixture.events.size)
        }
    }

    @Test fun submitInFlightResponseAndCleanupKeepTheVerifiedFill() {
        val progress = FillProgress(target(), true)
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "Written value")))
        val fixture = KeyFixture(KeyPlan.single(66), "fill")
        var response: JSONObject? = null
        var frozen = ""
        val submitted =
            fixture.execute(
                wrap = { progress.withStep(FillStep.SUBMIT, it.put("command", "submit")) },
                started = { progress.started(FillStep.SUBMIT) },
            ) { frame ->
                if (frame.index == 1 && frame.mode == InputSender.WAIT_FOR_RESULT) {
                    response = fixture.run.response(expired = true)
                    frozen = response.toString()
                }
                if (frame.stroke.action ==
                    1
                ) {
                    InputReceipt(attempted = true, error = json("message" to "UP failed"))
                } else {
                    InputReceipt(attempted = true, returned = true)
                }
            }
        progress.record(FillStep.SUBMIT, submitted.put("command", "submit"))
        assertEquals(frozen, response.toString())
        val inFlight = requireNotNull(response).getJSONObject("data")
        assertEquals("Written value", inFlight.getJSONObject("fill").getJSONObject("data").getString("actualValue"))
        assertEquals(
            1,
            inFlight
                .getJSONObject("submit")
                .getJSONObject("data")
                .getJSONObject("keys")
                .getJSONObject("inFlight")
                .getInt("index"),
        )
        val result = progress.result()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        val submit =
            result
                .getJSONObject("data")
                .getJSONObject("submit")
                .getJSONObject("data")
                .getJSONObject("keys")
        assertEquals("UP failed", submit.getJSONObject("failure").getJSONObject("error").getString("message"))
        assertEquals(
            "UP failed",
            submit
                .getJSONArray("cleanup")
                .getJSONObject(0)
                .getJSONObject("error")
                .getString("message"),
        )
    }

    @Test fun actualEnterFallbackFailureKeepsTheParentThroughPublicationAndEncoding() {
        val progress = FillProgress(target(), true)
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "Written value")))
        val fixture = KeyFixture(KeyPlan.single(66), "fill")
        val submitted =
            fixture.execute(
                wrap = { progress.withStep(FillStep.SUBMIT, it.put("command", "submit")) },
                started = { progress.started(FillStep.SUBMIT) },
            ) { frame -> InputReceipt(attempted = true, returned = frame.stroke.action == 0) }
        progress.record(FillStep.SUBMIT, submitted.put("command", "submit"))
        val backend =
            UiBackend(
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                },
                fixture.sessions,
                "worker",
            )
        fixture.run.observation = sampledTree(nodes = listOf(node("e1", "Current")))
        UiPublication(backend, fixture.sessions, VisualInput(backend)).finish(fixture.run, progress.result(), null)
        val result = fixture.run.response()
        val encoded = encodeWorkerResult(result)
        assertTrue(encoded.toByteArray().size < Limits.REPLY_JSON_BYTES)
        val data = result.getJSONObject("data")
        assertEquals("matches", data.getJSONObject("fill").getJSONObject("data").getString("verification"))
        assertEquals("Written value", data.getJSONObject("fill").getJSONObject("data").getString("actualValue"))
        assertEquals(
            2,
            data
                .getJSONObject("submit")
                .getJSONObject("data")
                .getJSONObject("keys")
                .getInt("plannedEvents"),
        )
        System.getenv("ANDROIDCTL_KEYS_OUTPUT")?.let { File(it, "fill-enter-failed.json").writeText(result.toString()) }
    }

    @Test fun preselectionFailureKeepsOnlyKnownUnsentFactsAndTheRunsResolvedTarget() {
        for (submit in listOf(false, true)) {
            val progress = FillProgress(null, submitRequested = submit)
            progress.fail(FillStep.FOCUS, Rejected("scopeMismatch", "Ref belongs to a different window"))
            val run = run()
            run.resolve("original", target())
            run.remember(progress.result())
            val result = run.response()
            assertEquals(Outcome.NOT_SENT, result.getString("result"))
            assertEquals("scopeMismatch", result.getJSONObject("error").getString("code"))
            val data = result.getJSONObject("data")
            assertFalse(data.getBoolean("dispatchStarted"))
            assertFalse(data.has("selected"))
            assertEquals("e7", data.getJSONObject("resolved").getJSONObject("target").getString("ref"))
            assertEquals(submit, data.has("submit"))
            for (step in listOfNotNull("focus", "fill", "submit".takeIf { submit })) {
                val value = data.getJSONObject(step)
                assertEquals(Outcome.NOT_SENT, value.getString("result"))
                assertEquals(
                    setOf("sent"),
                    value
                        .getJSONObject("data")
                        .keys()
                        .asSequence()
                        .toSet(),
                )
                assertFalse(value.getJSONObject("data").getBoolean("sent"))
            }
            assertEquals("Fill has not been dispatched", data.getJSONObject("fill").getString("reason"))
        }
    }

    @Test fun pendingCopiesFreshPreparationAndFailuresUseOnlyTheExplicitStepsDispatchFact() {
        val original = target()
        val fresh = node("e7", "Fresh target").put("bounds", JSONArray(listOf(10, 20, 110, 120)))
        UiSemantics.project(listOf(fresh))
        for (step in FillStep.entries) {
            for (started in listOf(false, true)) {
                val progress = FillProgress(original, submitRequested = true)
                val action =
                    when (step) {
                        FillStep.FOCUS -> UiAction.FOCUS
                        FillStep.FILL -> UiAction.FILL
                        FillStep.SUBMIT -> UiAction.IME
                    }
                val prepared = outcome(step.command, Outcome.NOT_SENT, "Prepared without dispatch", fillStepData(action, fresh))
                progress.record(step, prepared)
                val stored = progress.step(step).toString()
                val pendingReason = "${step.command} result pending"
                val pending = progress.pending(step, pendingReason)
                assertEquals(Outcome.UNKNOWN, pending.getString("result"))
                assertFalse(pending.getJSONObject("data").has("dispatchStarted"))
                for (other in FillStep.entries.filter { it != step }) {
                    assertEquals(progress.step(other).toString(), pending.getJSONObject("data").getJSONObject(other.command).toString())
                }
                val pendingStep = pending.getJSONObject("data").getJSONObject(step.command)
                assertEquals(Outcome.UNKNOWN, pendingStep.getString("result"))
                assertEquals(pendingReason, pendingStep.getString("reason"))
                assertTrue(pendingStep.getJSONObject("data").getBoolean("sent"))
                val pendingTarget = pendingStep.getJSONObject("data").getJSONObject("selected").getJSONObject("target")
                assertEquals("Fresh target", pendingTarget.getString("name"))
                assertEquals("[10,20,110,120]", pendingTarget.getJSONArray("bounds").toString())
                pendingTarget.put("name", "Caller changed pending")
                pendingStep.put("reason", "Caller changed pending")
                assertEquals(stored, progress.step(step).toString())
                if (started) progress.started(step)
                progress.fail(step, IllegalStateException("Platform failed"))
                val failed = progress.step(step)
                assertEquals(if (started) Outcome.UNKNOWN else Outcome.NOT_SENT, failed.getString("result"))
                assertEquals(started, failed.getJSONObject("data").getBoolean("sent"))
                assertEquals("workerFailure", failed.getJSONObject("error").getString("code"))
                assertEquals("Platform failed", failed.getString("reason"))
                val failedData = failed.getJSONObject("data")
                assertEquals("Fresh target", failedData.getJSONObject("selected").getJSONObject("target").getString("name"))
                if (step == FillStep.FILL) assertEquals("e7", failedData.getJSONObject("verificationTarget").getString("ref"))
                assertFalse(prepared.getJSONObject("data").has("sent"))
            }
        }
    }

    @Test fun responseBetweenTheGateAndStepRecordingFreezesTheStartedStep() {
        val progress = FillProgress(target(), submitRequested = true)
        val run = run()
        val pending = progress.pending(FillStep.FOCUS, "Focus result pending")
        run.begin(pending)
        val response = run.response()
        val frozen = response.toString()
        val data = response.getJSONObject("data")
        assertTrue(data.getBoolean("dispatchStarted"))
        assertEquals(Outcome.UNKNOWN, data.getJSONObject("focus").getString("result"))
        assertTrue(data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
        assertFalse(progress.step(FillStep.FOCUS).getJSONObject("data").getBoolean("sent"))
        progress.started(FillStep.FOCUS)
        progress.record(FillStep.FOCUS, outcome("focus", reason = "Input focus confirmed"))
        assertTrue(progress.step(FillStep.FOCUS).getJSONObject("data").getBoolean("sent"))
        val error = assertThrows(Rejected::class.java) { run.begin(progress.pending(FillStep.FILL, "Fill result pending")) }
        assertEquals("requestEnded", error.code)
        progress.fail(FillStep.FILL, error)
        run.remember(progress.result())
        assertEquals(frozen, response.toString())
        assertFalse(progress.step(FillStep.FILL).getJSONObject("data").getBoolean("sent"))
        assertEquals(Outcome.FAILED, progress.result().getString("result"))
    }

    @Test fun recordedStepsKeepTheirDispatchFactsWhenSubmitPreparationFails() {
        val progress = FillProgress(target(), submitRequested = true)
        for (step in listOf(FillStep.FOCUS, FillStep.FILL)) {
            progress.started(step)
            val result = outcome(step.command, data = json("verification" to "matches"))
            progress.record(step, result)
            result.put("result", Outcome.UNKNOWN)
            assertEquals(Outcome.DONE, progress.step(step).getString("result"))
        }
        progress.fail(
            FillStep.SUBMIT,
            Rejected("changed", "Filled target is no longer identifiable; submit was not sent", subject = "selection"),
        )
        val result = progress.result()
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertEquals("changed", result.getJSONObject("error").getString("code"))
        assertEquals("selection", result.getJSONObject("error").getString("subject"))
        val data = result.getJSONObject("data")
        for (step in listOf("focus", "fill")) assertTrue(data.getJSONObject(step).getJSONObject("data").getBoolean("sent"))
        assertFalse(data.getJSONObject("submit").getJSONObject("data").getBoolean("sent"))
        data.getJSONObject("fill").getJSONObject("data").put("sent", false)
        assertTrue(progress.step(FillStep.FILL).getJSONObject("data").getBoolean("sent"))
        progress.fail(FillStep.FILL, Rejected("workerFailure", "Fill result became unavailable"))
        val unknown = progress.result()
        assertEquals(Outcome.UNKNOWN, unknown.getString("result"))
        assertEquals("workerFailure", unknown.getJSONObject("error").getString("code"))
    }

    @Test fun blockedSubmitUsesTheWholeRunsDispatchAndPreservesEarlierFillFacts() {
        for (dispatched in listOf(null, FillStep.FOCUS, FillStep.FILL)) {
            val progress = FillProgress(target(), submitRequested = true)
            val run = run()
            if (dispatched != null) {
                run.begin(null)
                progress.started(dispatched)
            }
            progress.record(FillStep.FOCUS, outcome("focus"))
            progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "Earlier value")))
            val gate =
                Verification(VerificationState.DIFFERS, json("actualValue" to "Later value"))
                    .json()
                    .put("verificationTarget", json("ref" to "e7"))
            progress.record(FillStep.SUBMIT, outcome("submit", Outcome.NOT_SENT, "Current field did not match", gate))
            run.remember(progress.result())
            val result = run.response()
            assertEquals(if (dispatched != null) Outcome.FAILED else Outcome.NOT_SENT, result.getString("result"))
            assertFalse(result.has("error"))
            val data = result.getJSONObject("data")
            assertEquals(dispatched != null, data.getBoolean("dispatchStarted"))
            assertEquals(dispatched == FillStep.FOCUS, data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
            val fill = data.getJSONObject("fill").getJSONObject("data")
            assertEquals(dispatched == FillStep.FILL, fill.getBoolean("sent"))
            assertEquals("matches", fill.getString("verification"))
            assertEquals("Earlier value", fill.getString("actualValue"))
            val submit = data.getJSONObject("submit")
            assertFalse(submit.has("error"))
            assertFalse(submit.getJSONObject("data").getBoolean("sent"))
            assertEquals("differs", submit.getJSONObject("data").getString("verification"))
            assertEquals("e7", submit.getJSONObject("data").getJSONObject("verificationTarget").getString("ref"))
            assertEquals("Later value", submit.getJSONObject("data").getString("actualValue"))
        }
    }

    @Test fun localMatchAndUnsentSubmitSurviveFinalObservationAndResponseFailure() {
        val progress = FillProgress(target(), submitRequested = true)
        val run = run()
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        run.begin(progress.pending(FillStep.FILL, "Fill result pending"))
        val verified =
            UiVerification.verifiedResult(
                outcome("fill", data = fillStepData(UiAction.FILL, target())),
                Verification(VerificationState.MATCHES, json("actualValue" to "Written value")),
            )
        progress.record(FillStep.FILL, verified)
        progress.fail(FillStep.SUBMIT, Rejected("changed", "Confirmed identity changed before submit", subject = "selection"))
        val known = progress.result()
        run.remember(known)
        val observed = PostActionObservation(json("settle" to "unsettled", "snapshotError" to "Final tree unavailable"))
        run.remember(observed.appliedTo(known))
        val response = run.failure(IllegalStateException("Attachment failed later"))
        assertEquals(Outcome.FAILED, response.getString("result"))
        val data = response.getJSONObject("data")
        assertTrue(data.getBoolean("dispatchStarted"))
        assertEquals("Final tree unavailable", data.getString("snapshotError"))
        assertEquals(structure(progress.step(FillStep.FILL)), structure(data.getJSONObject("fill")))
        assertFalse(data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
        assertFalse(data.getJSONObject("submit").getJSONObject("data").getBoolean("sent"))
        assertEquals("changed", data.getJSONObject("submit").getJSONObject("error").getString("code"))
    }

    @Test fun skippedFillDoesNotTreatLiteralHintTextAsEmptyBeforeSubmit() {
        val args = json("value" to "")
        for (focusSent in listOf(false, true)) {
            val progress = FillProgress(target(), submitRequested = true)
            if (focusSent) progress.started(FillStep.FOCUS)
            progress.record(FillStep.FOCUS, outcome("focus"))
            progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "")))
            val current = node("e7", "Enter text").put("hint", "Enter text").put("showingHintText", false)
            val filled = progress.step(FillStep.FILL)
            val verified =
                UiVerification.evaluate(
                    UiAction.FILL,
                    args,
                    current,
                    afterAcceptedTextWrite = filled.getJSONObject("data").getBoolean("sent"),
                )
            assertEquals(VerificationState.DIFFERS, verified.state)
            progress.record(FillStep.SUBMIT, outcome("submit", Outcome.NOT_SENT, "Current field did not match", verified.json()))
            val result = progress.result()
            assertEquals(if (focusSent) Outcome.FAILED else Outcome.NOT_SENT, result.getString("result"))
            val data = result.getJSONObject("data")
            assertFalse(data.getJSONObject("fill").getJSONObject("data").getBoolean("sent"))
            assertEquals("matches", data.getJSONObject("fill").getJSONObject("data").getString("verification"))
            val submit = data.getJSONObject("submit")
            assertEquals(Outcome.NOT_SENT, submit.getString("result"))
            assertFalse(submit.getJSONObject("data").getBoolean("sent"))
            assertEquals("differs", submit.getJSONObject("data").getString("verification"))
            assertEquals("Enter text", submit.getJSONObject("data").getString("actualValue"))
        }
    }

    @Test fun acceptedFillWithADifferingValueKeepsThePrefixUnknownAndSubmitUnsent() {
        val progress = FillProgress(target(), submitRequested = true)
        progress.started(FillStep.FOCUS)
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        val filled =
            UiVerification.verifiedResult(
                outcome("fill", data = fillStepData(UiAction.FILL, target())),
                Verification(VerificationState.DIFFERS, json("actualValue" to "Filtered value")),
            )
        progress.record(FillStep.FILL, filled)
        val run = run()
        run.begin(null)
        val observation = PostActionObservation(json("settle" to "unsettled", "snapshotError" to "Final tree unavailable"))
        val result = observation.appliedTo(progress.result())
        run.remember(result)
        val response = run.response()
        assertEquals(Outcome.UNKNOWN, response.getString("result"))
        val data = response.getJSONObject("data")
        assertTrue(data.getBoolean("dispatchStarted"))
        assertTrue(data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
        val fill = data.getJSONObject("fill")
        assertEquals(Outcome.UNKNOWN, fill.getString("result"))
        assertTrue(fill.getJSONObject("data").getBoolean("sent"))
        assertEquals("differs", fill.getJSONObject("data").getString("verification"))
        assertEquals("Filtered value", fill.getJSONObject("data").getString("actualValue"))
        assertEquals("Final tree unavailable", data.getString("snapshotError"))
        val submit = data.getJSONObject("submit")
        assertEquals(Outcome.NOT_SENT, submit.getString("result"))
        assertFalse(submit.getJSONObject("data").getBoolean("sent"))
    }

    private fun target(): JSONObject = node("e7", "Original target").also { UiSemantics.project(listOf(it)) }

    private fun run(): UiRun =
        UiRun(
            "fill",
            Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
            JSONObject(),
            UiBudget(5000) { 0 },
        )
}
