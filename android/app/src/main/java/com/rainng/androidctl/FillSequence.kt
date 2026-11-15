package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal fun fillSubmitSelection(target: JSONObject): JSONObject {
    if (!target.getBoolean("editable") || !target.getBoolean("focused")) {
        throw Rejected("submitUnsupported", "Submit requires the same editable, focused field")
    }
    if (UiAction.IME.platformId in NodeActions.ids(target)) {
        return UiRun.selection("ime", target)
    }
    if (target.opt("isMultiLine") != false) {
        throw Rejected("submitUnsupported", "Enter requires a known single-line original field; submit was not sent")
    }
    return UiRun.selection("key", target, "enter")
}

internal fun fillStepData(
    action: UiAction,
    target: JSONObject,
): JSONObject =
    json("selected" to UiRun.selection(action.wire, target)).apply {
        if (action.verifiesValue) put("verificationTarget", json("ref" to target.getString("ref")))
    }

internal fun verifiedRelocatedFill(
    filled: JSONObject,
    verified: Verification,
    target: JSONObject,
): JSONObject =
    UiVerification.verifiedResult(filled, verified).apply {
        put("reason", "Requested value matches the relocated input")
        getJSONObject("data").put("verificationTarget", json("ref" to target.getString("ref")))
    }

private class FilledInput(
    val input: JSONObject,
    val check: UiActions.ValueCheck? = null,
)

internal class FillSequence(
    private val ui: UiBackend,
    private val actions: UiActions,
    private val run: UiRun,
    private val node: AccessibilityNodeInfo,
    private val original: JSONObject,
    private val initial: JSONObject,
) {
    private val before = ui.snapshots.cached()
    private val progress = FillProgress(original, run.args.optBoolean("submit"))
    private var verificationStarted: Long? = null
    private var submitIdentity: JSONObject? = null
    private var lastInputDispatchAt: Long? = null

    fun perform(): JSONObject {
        val observation = performSteps()
        return finish(observation)
    }

    private fun performSteps(): PostActionObservation? {
        var step = FillStep.FOCUS
        try {
            if (skipMatchingValue()) return null
            focus()
            if (progress.step(FillStep.FOCUS).getString("result") != Outcome.DONE) return null
            step = FillStep.FILL
            val filledInput = fill()
            if (!progress.hasSubmit) return null
            if (progress.step(FillStep.FILL).getString("result") != Outcome.DONE) {
                if (filledInput.check?.verification?.state == VerificationState.UNOBSERVABLE && run.args.getString("value").isNotEmpty()) {
                    return submitRelocated()
                }
                return null
            }
            step = FillStep.SUBMIT
            submit(filledInput.input)
        } catch (error: Exception) {
            progress.fail(step, error)
        }
        return null
    }

    private fun skipMatchingValue(): Boolean {
        if (progress.hasSubmit) return false
        val verified = UiVerification.evaluate(UiAction.FILL, run.args, initial)
        if (verified.state != VerificationState.MATCHES) return false
        val target = copy(initial).put("ref", original.getString("ref"))
        progress.record(
            FillStep.FOCUS,
            outcome(
                "focus",
                reason = "Focus is unnecessary because the value already matches",
                data = fillStepData(UiAction.FOCUS, target),
            ),
        )
        progress.record(
            FillStep.FILL,
            UiVerification.verifiedResult(
                outcome("fill", reason = "Value already matches", data = fillStepData(UiAction.FILL, target)),
                verified,
            ),
        )
        return true
    }

    private fun result(): JSONObject = progress.result()

    private fun finish(observation: PostActionObservation?): JSONObject {
        val answer = result()
        run.remember(answer)
        val submitSent =
            progress.hasSubmit && progress.step(FillStep.SUBMIT).getJSONObject("data").getBoolean("sent")
        if (run.mayHaveDispatched(answer)) {
            val started = verificationStarted?.takeIf { !submitSent } ?: run.budget.currentTime()
            return actions.finishAction(
                run,
                before,
                answer,
                original,
                copy(initial).put("ref", original.getString("ref")),
                started,
                args = run.args,
                observation = observation,
            )
        }
        if (answer.getString("result") == Outcome.DONE) {
            answer.getJSONObject("data").put("settle", "unchanged")
        }
        return answer
    }

    private fun focus() {
        run.remember(result())
        val ready = if (initial.getBoolean("focused")) initial else actions.awaitAction(run, node, original, UiAction.FOCUS).fresh
        val data = fillStepData(UiAction.FOCUS, copy(ready).put("ref", original.getString("ref")))
        if (ready.getBoolean("focused")) {
            progress.record(FillStep.FOCUS, outcome("focus", reason = "Target is already focused", data = data))
            return
        }
        progress.record(FillStep.FOCUS, outcome("focus", Outcome.NOT_SENT, "Focus has not been dispatched", data))
        val pending = progress.pending(FillStep.FOCUS, "Focus result pending")
        val focused =
            actions.invoke(run, node, UiAction.FOCUS, pending, data, started = {
                progress.started(FillStep.FOCUS)
                lastInputDispatchAt = run.budget.currentTime()
            })
        progress.record(FillStep.FOCUS, focused)
        if (focused.getString("result") != Outcome.DONE) return
        focused.put("result", Outcome.UNKNOWN).put("reason", "Input focus verification pending")
        progress.record(FillStep.FOCUS, focused)
        run.remember(result())
        actions.awaitInputFocus(run, node, original, until = inputFocusDeadline())
        progress.record(
            FillStep.FOCUS,
            focused.put("result", Outcome.DONE).put("reason", "Input focus confirmed for the original target"),
        )
    }

    private fun fill(): FilledInput {
        progress.record(
            FillStep.FILL,
            outcome("fill", Outcome.NOT_SENT, "Fill has not been dispatched", fillStepData(UiAction.FILL, original)),
        )
        run.remember(result())
        val fresh = awaitFocusedFill()
        val verified = UiVerification.evaluate(UiAction.FILL, run.args, fresh)
        val password = UiVerification.knownPassword(fresh)
        val data = fillStepData(UiAction.FILL, copy(fresh).put("ref", original.getString("ref")))
        if (verified.state == VerificationState.MATCHES) {
            progress.record(
                FillStep.FILL,
                UiVerification.verifiedResult(outcome("fill", reason = "Value already matches", data = data), verified),
            )
            return FilledInput(fresh)
        }
        progress.record(FillStep.FILL, outcome("fill", Outcome.NOT_SENT, "Fill has not been dispatched", data))
        val pending = progress.pending(FillStep.FILL, "Fill result pending")
        val filled =
            actions.invoke(run, node, UiAction.FILL, pending, data, started = {
                progress.started(FillStep.FILL)
                lastInputDispatchAt = run.budget.currentTime()
            })
        progress.record(FillStep.FILL, filled)
        if (filled.getString("result") != Outcome.DONE) return FilledInput(fresh)
        if (password) {
            filled.getJSONObject("data").put("verification", "unobservable")
            progress.record(FillStep.FILL, filled)
            return FilledInput(fresh)
        }
        filled.put("result", Outcome.UNKNOWN).put("reason", "Value verification pending")
        progress.record(FillStep.FILL, filled)
        run.remember(result())
        val started = run.budget.currentTime()
        verificationStarted = started
        val until = observationDeadline(started, run.args.getLong("settleMs").coerceAtLeast(0), run.budget.deadline)
        val checked = actions.awaitValue(run, node, original, UiAction.FILL, until)
        val observed = checked.verification
        if (observed.state == VerificationState.MATCHES && progress.hasSubmit) {
            submitIdentity = copy(requireNotNull(checked.target)).put("ref", original.getString("ref"))
        }
        val answer = UiVerification.verifiedResult(filled, observed)
        when (observed.state) {
            VerificationState.MATCHES -> answer.put("reason", "Requested value matches the observed original field")
            VerificationState.DIFFERS -> answer.put("reason", "Observed value differs from the requested value")
            VerificationState.UNOBSERVABLE -> Unit
        }
        progress.record(FillStep.FILL, answer)
        run.remember(result())
        return FilledInput(fresh, checked)
    }

    private fun submit(filledInput: JSONObject) {
        run.remember(result())
        val filled = progress.step(FillStep.FILL)
        val submitOriginal =
            if (filled.getJSONObject("data").getBoolean("sent") && !UiVerification.knownPassword(filledInput)) {
                submitIdentity
                    ?: throw Rejected("changed", "Filled target is no longer identifiable; submit was not sent", subject = "selection")
            } else {
                original
            }
        val focused = actions.awaitInputFocus(run, node, submitOriginal, until = inputFocusDeadline())
        if (!UiVerification.knownPassword(filledInput)) {
            val verified =
                UiVerification.evaluate(
                    UiAction.FILL,
                    run.args,
                    focused,
                    afterAcceptedTextWrite = filled.getJSONObject("data").getBoolean("sent"),
                )
            if (verified.state != VerificationState.MATCHES) {
                val data = verified.json().put("verificationTarget", json("ref" to submitOriginal.getString("ref")))
                progress.record(
                    FillStep.SUBMIT,
                    outcome(
                        "submit",
                        Outcome.NOT_SENT,
                        "Current original field could not be confirmed as an exact match; submit was not sent",
                        data,
                    ),
                )
                run.remember(result())
                return
            }
        }
        val selection = fillSubmitSelection(copy(focused).put("ref", submitOriginal.getString("ref")))
        dispatchSubmit(node, focused, selection)
    }

    private fun dispatchSubmit(
        submitNode: AccessibilityNodeInfo,
        focused: JSONObject,
        selection: JSONObject,
        verifiedFill: JSONObject? = null,
    ) {
        val data = json("selected" to selection)
        progress.record(FillStep.SUBMIT, outcome("submit", Outcome.NOT_SENT, "Submit has not been dispatched", data))
        run.remember(result())
        val pending = progress.pending(FillStep.SUBMIT, "Submit result pending", verifiedFill)
        val started = {
            verifiedFill?.let { progress.record(FillStep.FILL, it) }
            progress.started(FillStep.SUBMIT)
        }
        val submitted =
            if (selection.getString("action") == "ime") {
                actions
                    .invoke(run, submitNode, UiAction.IME, pending, data, started = started)
                    .put("command", "submit")
            } else {
                ui.submitEnter(run, focused, data, { value -> progress.withStep(FillStep.SUBMIT, value.put("command", "submit")) }, started)
            }
        progress.record(FillStep.SUBMIT, submitted)
    }

    @Suppress("DEPRECATION")
    private fun submitRelocated(): PostActionObservation? {
        var candidate: JSONObject? = null
        val observation =
            ui.postAction.settle(
                run,
                before,
                requireNotNull(verificationStarted),
                inspect = { sample ->
                    candidate = sample.getOrNull()?.let { relocatedInput(before, it, original, run.args) }
                    candidate == null
                },
                originalTarget = original,
            )
        val target = candidate ?: return observation
        var currentNode: AccessibilityNodeInfo? = null
        try {
            val handle = AccessibilityNodeInfo.obtain(ui.snapshots.target(target.getString("ref")).handle)
            currentNode = handle
            val fresh = actions.readOriginal(run, handle, target, requireInputFocus = true)
            val verified =
                relocatedInputVerification(original, fresh, run.args)
                    ?: throw Rejected("changed", "Relocated input no longer qualifies for IME submit", subject = "selection")
            ui.actionAccess.requireCurrentInputFocus(handle, fresh, run.budget)
            val confirmed = verifiedRelocatedFill(progress.step(FillStep.FILL), verified, target)
            val reported = copy(fresh).put("ref", target.getString("ref"))
            dispatchSubmit(handle, fresh, UiRun.selection("ime", reported), confirmed)
        } catch (error: Exception) {
            progress.fail(FillStep.SUBMIT, error)
            run.remember(result())
        } finally {
            currentNode?.recycle()
        }
        return observation.takeUnless { progress.step(FillStep.SUBMIT).getJSONObject("data").getBoolean("sent") }
    }

    private fun awaitFocusedFill(): JSONObject {
        var reason: String? = null
        while (run.budget.remaining() > 0) {
            var check: UiCheck? = null
            val fresh =
                readWithLastNotReady(reason) {
                    actions.readOriginal(run, node, original, requireInputFocus = true, checking = { check = it })
                }
            val focusCondition = UiAction.inputFocusNotReadyReason(fresh)
            if (focusCondition == null && UiAction.FILL.alreadySatisfied(run.args, fresh)) return fresh
            val condition = focusCondition ?: UiAction.FILL.notReadyReason(fresh) ?: return fresh
            reason = "Original target is not ready for fill: $condition"
            ui.awaitNextCheck(run, check)
        }
        throw Rejected("notReady", reason ?: "Original target is not ready within the request budget")
    }

    private fun inputFocusDeadline(): Long =
        lastInputDispatchAt?.let { observationDeadline(it, run.args.getLong("settleMs").coerceAtLeast(0), run.budget.deadline) }
            ?: run.budget.deadline
}

internal enum class FillStep(
    val command: String,
) {
    FOCUS("focus"),
    FILL("fill"),
    SUBMIT("submit"),
}

internal class FillProgress(
    original: JSONObject?,
    submitRequested: Boolean,
) {
    private var focus =
        outcome(
            "focus",
            Outcome.NOT_SENT,
            "Focus has not been dispatched",
            (original?.let { fillStepData(UiAction.FOCUS, copy(it)) } ?: JSONObject()).put("sent", false),
        )
    private var fill = outcome("fill", Outcome.NOT_SENT, "Fill has not been dispatched", json("sent" to false))
    private var submit =
        outcome("submit", Outcome.NOT_SENT, "Submit has not been dispatched", json("sent" to false)).takeIf { submitRequested }
    val hasSubmit: Boolean get() = submit != null

    fun step(step: FillStep): JSONObject = copy(stored(step))

    fun started(step: FillStep) {
        stored(step).getJSONObject("data").put("sent", true)
    }

    fun record(
        step: FillStep,
        value: JSONObject,
    ) {
        val result = copy(value)
        result.getJSONObject("data").put("sent", stored(step).getJSONObject("data").getBoolean("sent"))
        when (step) {
            FillStep.FOCUS -> focus = result
            FillStep.FILL -> fill = result
            FillStep.SUBMIT -> submit = result
        }
    }

    fun fail(
        step: FillStep,
        error: Exception,
    ) {
        val data = copy(stored(step).getJSONObject("data"))
        record(step, outcome(step.command, Outcome.undelivered(data.getBoolean("sent")), message(error), data).put("error", problem(error)))
    }

    fun pending(
        step: FillStep,
        reason: String,
        verifiedFill: JSONObject? = null,
    ): JSONObject {
        val pending = copy(stored(step)).put("result", Outcome.UNKNOWN).put("reason", reason)
        pending.getJSONObject("data").put("sent", true)
        return compoundResult(
            if (step == FillStep.FOCUS) pending else focus,
            if (step == FillStep.FILL) pending else verifiedFill ?: fill,
            if (step == FillStep.SUBMIT) pending else submit,
            Outcome.UNKNOWN,
        )
    }

    fun result(): JSONObject = aggregate(focus, fill, submit)

    fun withStep(
        step: FillStep,
        value: JSONObject,
    ): JSONObject {
        val replacement = copy(value)
        val keys = value.getJSONObject("data").optJSONObject("keys")
        val attempted = keys != null && (keys.optInt("attempted") > 0 || keys.optJSONObject("inFlight")?.optBoolean("attempted") == true)
        replacement.getJSONObject("data").put("sent", stored(step).getJSONObject("data").getBoolean("sent") || attempted)
        return aggregate(
            if (step == FillStep.FOCUS) replacement else focus,
            if (step == FillStep.FILL) replacement else fill,
            if (step == FillStep.SUBMIT) replacement else submit,
        )
    }

    private fun aggregate(
        focus: JSONObject,
        fill: JSONObject,
        submit: JSONObject?,
    ): JSONObject {
        val steps = listOfNotNull(focus, fill, submit)
        val states = steps.map { it.getString("result") }
        val possiblePrefix = steps.any { it.getJSONObject("data").getBoolean("sent") && it.getString("result") != Outcome.NOT_SENT }
        val state =
            when {
                Outcome.UNKNOWN in states -> Outcome.UNKNOWN
                states.all { it == Outcome.DONE } -> Outcome.DONE
                !possiblePrefix && Outcome.NOT_SENT in states -> Outcome.NOT_SENT
                else -> Outcome.FAILED
            }
        return compoundResult(focus, fill, submit, state)
    }

    private fun stored(step: FillStep): JSONObject =
        when (step) {
            FillStep.FOCUS -> focus
            FillStep.FILL -> fill
            FillStep.SUBMIT -> requireNotNull(submit)
        }

    private fun compoundResult(
        focus: JSONObject,
        fill: JSONObject,
        submit: JSONObject?,
        state: String,
    ): JSONObject {
        val steps = listOfNotNull(focus, fill, submit)
        val data = json("focus" to copy(focus), "fill" to copy(fill))
        if (submit != null) data.put("submit", copy(submit))
        val answer =
            outcome(
                "fill",
                state,
                steps.joinToString("; ") { "${it.getString("command")}=${it.getString("result")}" },
                data,
            )
        steps
            .firstOrNull {
                it.getString("result") != Outcome.DONE && it.has("error")
            }?.optJSONObject("error")
            ?.let { answer.put("error", copy(it)) }
        return answer
    }
}
