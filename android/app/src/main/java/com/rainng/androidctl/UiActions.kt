package com.rainng.androidctl

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

internal data class ActionAdmission(
    val fresh: JSONObject,
    val rowSelection: RowSelection? = null,
)

private data class CheckedAction(
    val result: JSONObject,
    val verification: Verification?,
    val started: Long,
)

internal fun platformActionResult(
    command: String,
    receipt: ActionReceipt,
    data: JSONObject = JSONObject(),
): JSONObject {
    val result = receipt.classify()
    return outcome(
        command,
        result,
        if (result == Outcome.FAILED) "Platform returned false for the requested action" else null,
        copy(data).put("platform", receipt.json()),
    )
}

// UI actions share original-target guards and one request budget.
@Suppress("DEPRECATION", "LargeClass") // Keep original-target admission and value verification together.
internal class UiActions(
    private val ui: UiBackend,
) {
    fun locate(run: UiRun): JSONObject {
        val requested = run.args.getString("action")
        val action =
            UiAction.entries.firstOrNull { it.wire == requested }
                ?: throw Rejected(
                    "arguments",
                    "Unsupported action: $requested; use ${UiAction.entries.filter { it.locatable }.joinToString("|") { it.wire }}",
                    argument = "action",
                )
        if (!action.locatable) {
            throw Rejected(
                "arguments",
                "locate does not support ${action.wire}; use its explicit REF command",
                argument = "action",
            )
        }
        val target = run.measure("preWaitMs") { selected(run, action) }
        return outcome(
            "locate",
            reason = "${target.facts.getString("ref")} ready for ${action.wire}",
            data =
                json(
                    "ref" to target.facts.getString("ref"),
                ),
        )
    }

    fun act(run: UiRun): JSONObject = withFillFailure(run) { actOnTarget(run) }

    fun scrollUntil(run: UiRun): JSONObject {
        val source = ui.snapshots.target(run.args.getString("ref"))
        val original = copy(source.facts)
        requireScope(run, original)
        val container = ScrollContainer(ui.snapshots.cached(), original)
        val node = AccessibilityNodeInfo.obtain(source.handle)
        return UiScrollUntil(ui, this, run, node, container).perform()
    }

    private fun withFillFailure(
        run: UiRun,
        action: () -> JSONObject,
    ): JSONObject =
        try {
            action()
        } catch (error: Exception) {
            if (run.command != "fill" || run.dispatchStarted) throw error
            val progress = FillProgress(null, run.args.optBoolean("submit"))
            progress.fail(FillStep.FOCUS, error)
            progress.result(run.dispatchStarted)
        }

    private fun actOnTarget(run: UiRun): JSONObject {
        if (run.command in setOf("action", "reveal")) return advertisedAction(run)
        val action = action(run)
        return if (run.args.has("ref")) {
            UiRefRepair.perform(ui.snapshots, run, { ui.capture(run) }) { source, method ->
                withFillFailure(run) { performAction(run, action, source, method) }
            }
        } else {
            val source = run.measure("preWaitMs") { selected(run, action) }
            performAction(run, action, source, "selector")
        }
    }

    private fun advertisedAction(run: UiRun): JSONObject =
        UiRefRepair.perform(ui.snapshots, run, { ui.capture(run) }) { source, method ->
            withOriginalTarget(run, source, { run.resolve(method, it) }) { original, node ->
                val current = readOriginal(run, node, original)
                if (run.command == "reveal" && NodeActions.SHOW_ON_SCREEN !in NodeActions.ids(current)) {
                    throw Rejected(
                        "actionUnavailable",
                        UiAdvice.revealUnavailableAdvice(copy(current).put("ref", original.getString("ref")), ui.snapshots.tree),
                    )
                }
                val choice = if (run.command == "reveal") json("actionId" to NodeActions.SHOW_ON_SCREEN) else run.args
                val id = NodeActions.resolve(current, choice)
                NodeActions.requireReady(current, id)
                val reported = copy(current).put("ref", original.getString("ref"))
                run.resolve(method, reported)
                run.selectAction(id, reported)
                val before = ui.snapshots.cached()
                val pending = outcome(run.command, Outcome.UNKNOWN, "Platform action result pending")
                val result = invokePlatform(run, node, id, { null }, pending, JSONObject(), run.command)
                run.remember(result)
                val started = run.budget.currentTime()
                if (id == NodeActions.SHOW_ON_SCREEN) {
                    result.getJSONObject("data").put("reveal", awaitReveal(run, node, original, started))
                    run.remember(result)
                }
                finishAction(run, before, result, reported, reported, started)
            }
        }

    @Suppress("LoopWithTooManyJumpStatements") // Stop on visibility, the shared cutoff, or an original-target read failure.
    private fun awaitReveal(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        started: Long,
    ): JSONObject {
        val until = observationDeadline(started, run.args.getLong("settleMs"), run.budget.deadline)
        var reads = 0
        var last = json("state" to "unobservable", "reason" to "No original-target read completed within the budget")
        var check: UiCheck? = null
        try {
            pollOriginal(run.budget, until, read = { readUntil ->
                check = ui.platform(run).beginCheck(original.getInt("windowId"))
                reads++
                val current = readOriginal(run, node, original, until = readUntil)
                val bounds = current.getJSONArray("bounds")
                val nonzero = bounds.getInt(2) > bounds.getInt(0) && bounds.getInt(BOTTOM) > bounds.getInt(1)
                last =
                    json("state" to "observed", "visible" to current.getBoolean("visible"), "bounds" to bounds, "nonzeroBounds" to nonzero)
                current.getBoolean("visible") && nonzero
            }, awaitNext = { ui.awaitNextCheck(run, check, until = until) })
        } catch (error: Exception) {
            last = json("state" to "unobservable", "reason" to message(error), "error" to problem(error))
        }
        return last.put("source", "fresh original target").put("reads", reads).put("cutoffMs", until)
    }


    private fun performAction(
        run: UiRun,
        action: UiAction,
        source: UiTarget,
        method: String,
    ): JSONObject {
        val report =
            { target: JSONObject ->
                run.resolve(method, target)
                if (action != UiAction.FILL) run.select(action.wire, target)
            }
        return withOriginalTarget(run, source, report) { original, node ->
            val root =
                if (action == UiAction.RANGE) {
                    nodeRootAddress(
                        ui.snapshots
                            .cached()
                            .getJSONArray("nodes")
                            .objects(),
                        original,
                    )
                        ?: throw Rejected("identityUnknown", "Original range target root address is unavailable")
                } else {
                    null
                }
            val admitted = run.measure("preWaitMs") { awaitAction(run, node, original, action, expectedRoot = root) }
            val current = admitted.fresh
            val reported = copy(current).put("ref", original.getString("ref"))
            report(reported)
            val focused = action == UiAction.FOCUS && current.getBoolean("focused")
            when {
                action == UiAction.UNCHECK && UiSemantics.role(current) == Role.RADIO ->
                    radioUncheck(run, current)
                action == UiAction.FILL ->
                    FillSequence(run, node, original, current).perform()
                action == UiAction.RANGE ->
                    setRange(run, node, original, current, requireNotNull(root))
                action.alreadySatisfied(run.args, current) ->
                    unchanged(run, current, action, if (focused) "Target is already focused" else "Value already matches")
                action.changesChecked && !action.ready(current) ->
                    rowCheck(run, node, original, action, requireNotNull(admitted.rowSelection), method)
                else -> sendAction(run, node, original, current, action)
            }
        }
    }

    fun key(
        run: UiRun,
        send: (JSONObject) -> JSONObject,
    ): JSONObject =
        UiRefRepair.perform(ui.snapshots, run, { ui.capture(run) }) { source, method ->
            keyOnTarget(run, source, method, send)
        }

    private fun keyOnTarget(
        run: UiRun,
        source: UiTarget,
        method: String,
        send: (JSONObject) -> JSONObject,
    ): JSONObject {
        val report =
            { target: JSONObject ->
                run.resolve(method, target)
                run.select(run.command, target, run.args.text("key").takeIf { run.command == "key" })
            }
        return withOriginalTarget(run, source, report) { original, node ->
            val current = run.measure("preWaitMs") { awaitInputFocus(run, node, original) }
            val reported = copy(current).put("ref", original.getString("ref"))
            report(reported)
            val before = ui.snapshots.cached()
            val result = send(reported)
            run.remember(result)
            if (!run.mayHaveDispatched(result)) return@withOriginalTarget result
            finishAction(run, before, result, reported, reported)
        }
    }

    private fun setRange(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        current: JSONObject,
        root: Pair<Int, String>,
    ): JSONObject {
        val value = NodeRange.platformValue(run.args)
        NodeRange.requireWithin(current, value)
        val target = copy(current).put("ref", original.getString("ref"))
        run.selectAction(UiAction.RANGE.platformId, target)
        val before = ui.snapshots.cached()
        val data =
            json(
                "platformValue" to value.toDouble(),
                "beforeRange" to copy(current.getJSONObject("rangeInfo")),
                "beforeName" to UiSelector.summaryText(current.getJSONObject("view").getString("name")),
                "verificationTarget" to json("ref" to original.getString("ref")),
            )
        val pending = outcome("range", Outcome.UNKNOWN, "Platform action result pending", copy(data))
        val result = invoke(run, node, UiAction.RANGE, pending, data)
        val checked =
            checkDispatchedValue(run, result, "Value verification pending") { started ->
                val until = observationDeadline(started, run.args.getLong("settleMs").coerceAtLeast(0), run.budget.deadline)
                result.getJSONObject("data").put("verificationSource", "fresh original target").put("verificationCutoffMs", until)
                awaitValue(run, node, original, UiAction.RANGE, until, expectedRoot = root).verification
            }
        return finishAction(run, before, checked.result, target, target, checked.started, checked.verification?.terminal == true)
    }

    private fun withOriginalTarget(
        run: UiRun,
        source: UiTarget,
        report: (JSONObject) -> Unit,
        perform: (JSONObject, AccessibilityNodeInfo) -> JSONObject,
    ): JSONObject {
        val original = copy(source.facts)
        report(original)
        requireScope(run, original)
        val node = AccessibilityNodeInfo.obtain(source.handle)
        return perform(original, node)
    }

    private fun requireScope(
        run: UiRun,
        original: JSONObject,
    ) {
        requireWindow(run, original)
        val requestedPackage =
            run.args
                .optJSONObject("scope")
                ?.text("package")
                .orEmpty()
        if (requestedPackage.isNotEmpty() && requestedPackage != original.text("packageName")) {
            throw Rejected("scopeMismatch", "Ref belongs to a different package; select its original scope")
        }
    }

    private fun radioUncheck(
        run: UiRun,
        current: JSONObject,
    ): JSONObject {
        UiAdvice.requireUncheckedRadio(current)
        return unchanged(run, current, UiAction.UNCHECK, "Radio is already unchecked")
    }

    private fun unchanged(
        run: UiRun,
        current: JSONObject,
        action: UiAction,
        reason: String,
    ): JSONObject =
        outcome(
            run.command,
            reason = reason,
            data =
                (if (action.verifiesValue) UiVerification.evaluate(action, run.args, current).json() else JSONObject())
                    .put("settle", "unchanged"),
        )

    private fun sendAction(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        current: JSONObject,
        action: UiAction,
    ): JSONObject {
        val before = ui.snapshots.cached()
        val route = if (action.isScroll) requireNotNull(UiScroll.route(current, action)) else null
        if (route != null) {
            run.select(UiSemantics.actionName(route), copy(current).put("ref", original.getString("ref")))
        }
        val pending =
            outcome(
                run.command,
                Outcome.UNKNOWN,
                "Platform action result pending",
            )
        val result = invoke(run, node, action, pending, platformId = route ?: action.platformId).put("command", run.command)
        val verify: ((Long) -> Verification)? =
            if (action.verifiesValue) ({ awaitValue(run, node, original, action).verification }) else null
        val checked = checkDispatchedValue(run, result, "Value verification pending", verify)
        return finishAction(
            run,
            before,
            checked.result,
            current,
            copy(current).put("ref", original.getString("ref")),
            checked.started,
            checked.verification?.terminal == true,
            run.args,
        )
    }

    private fun rowCheck(
        run: UiRun,
        originalNode: AccessibilityNodeInfo,
        original: JSONObject,
        action: UiAction,
        selection: RowSelection,
        method: String,
    ): JSONObject {
        val row = selection.row
        val control = selection.verificationControl
        val data = json("verificationTarget" to json("ref" to control.getString("ref")))
        run.select("click", row)
        run.remember(outcome(run.command, Outcome.NOT_SENT, "Suggested row has not been dispatched", data))
        val checkNode = AccessibilityNodeInfo.obtain(ui.snapshots.target(control.getString("ref")).handle)
        checkedNoop(run, readOriginal(run, checkNode, control), action, data)?.let { return it }
        val clickNode = AccessibilityNodeInfo.obtain(ui.snapshots.target(row.getString("ref")).handle)
        val currentRow = awaitAction(run, clickNode, row, UiAction.CLICK).fresh
        run.select("click", copy(currentRow).put("ref", row.getString("ref")))
        val sameControl = original.getString("ref") == control.getString("ref")
        val freshTarget =
            if (original.getString("ref") == row.getString("ref")) currentRow else readOriginal(run, originalNode, original)
        val freshControl = if (sameControl) freshTarget else readOriginal(run, checkNode, control)
        run.resolve(method, copy(freshTarget).put("ref", original.getString("ref")))
        checkedNoop(run, freshControl, action, data)?.let { return it }
        val before = ui.snapshots.cached()
        val pending = outcome(run.command, Outcome.UNKNOWN, "Suggested row click pending", copy(data))
        val result = invoke(run, clickNode, UiAction.CLICK, pending, data).put("command", run.command)
        val checked =
            checkDispatchedValue(run, result, "Checked-state verification pending") {
                awaitValue(run, checkNode, control, action).verification
            }
        return finishAction(
            run,
            before,
            checked.result,
            null,
            copy(freshControl).put("ref", control.getString("ref")),
            checked.started,
            checked.verification?.terminal == true,
            run.args,
        )
    }

    private fun checkDispatchedValue(
        run: UiRun,
        result: JSONObject,
        pendingReason: String,
        verify: ((Long) -> Verification)?,
    ): CheckedAction {
        val positive = result.getString("result") == Outcome.DONE && verify != null
        run.remember(if (positive) copy(result).put("result", Outcome.UNKNOWN).put("reason", pendingReason) else result)
        val started = run.budget.currentTime()
        val verified = if (positive) requireNotNull(verify)(started) else null
        val checked = verified?.let { UiVerification.verifiedResult(result, it) } ?: result
        run.remember(checked)
        return CheckedAction(checked, verified, started)
    }

    internal fun finishAction(
        run: UiRun,
        before: JSONObject,
        result: JSONObject,
        originalTarget: JSONObject?,
        effectTarget: JSONObject,
        started: Long = run.budget.currentTime(),
        checkedIdentityEnded: Boolean = false,
        args: JSONObject? = null,
        observation: PostActionObservation? = null,
    ): JSONObject {
        val observed =
            observation ?: ui.postAction.settle(run, before, started, checkedIdentityEnded, originalTarget = originalTarget)
        return UiEffect.apply(observed.appliedTo(result), before, run.observation, effectTarget, args).also(run::remember)
    }

    private fun checkedNoop(
        run: UiRun,
        current: JSONObject,
        action: UiAction,
        data: JSONObject,
    ): JSONObject? {
        val result =
            when {
                action == UiAction.UNCHECK && UiSemantics.role(current) == Role.RADIO -> radioUncheck(run, current)
                action.alreadySatisfied(run.args, current) -> unchanged(run, current, action, "Row control already matches")
                else -> null
            }
        if (result == null) {
            UiAdvice.rowControlNotReadyReason(current)?.let { condition ->
                throw Rejected("notReady", "The suggested row's control is no longer ready for checked-state input: $condition")
            }
        }
        return result?.apply { for (field in data.keys()) getJSONObject("data").put(field, data.get(field)) }
    }

    private inner class FillSequence(
        private val run: UiRun,
        private val node: AccessibilityNodeInfo,
        private val original: JSONObject,
        private val initial: JSONObject,
    ) {
        private val before = ui.snapshots.cached()
        private val progress = FillProgress(original, run.args.optBoolean("submit"))
        private var fillObservation: PostActionObservation? = null

        fun perform(): JSONObject {
            performSteps()
            return finish()
        }

        private fun performSteps() {
            var step = FillStep.FOCUS
            try {
                if (skipMatchingValue()) return
                focus()
                if (progress.step(FillStep.FOCUS).getString("result") != Outcome.DONE) return
                step = FillStep.FILL
                val filledInput = fill()
                if (progress.step(FillStep.FILL).getString("result") != Outcome.DONE || !progress.hasSubmit) return
                step = FillStep.SUBMIT
                submit(filledInput)
            } catch (error: Exception) {
                progress.fail(step, error)
            }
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
                    data = stepData(UiAction.FOCUS, target),
                ),
            )
            progress.record(
                FillStep.FILL,
                UiVerification.verifiedResult(
                    outcome("fill", reason = "Value already matches", data = stepData(UiAction.FILL, target)),
                    verified,
                ),
            )
            return true
        }

        private fun result(): JSONObject = progress.result(run.dispatchStarted)

        private fun finish(): JSONObject {
            var answer = result()
            run.remember(answer)
            val submitSent =
                progress.hasSubmit && progress.step(FillStep.SUBMIT).getJSONObject("data").getBoolean("sent")
            val observed =
                when {
                    !run.dispatchStarted -> null
                    fillObservation != null && !submitSent -> fillObservation
                    else -> ui.postAction.settle(run, before)
                }
            if (observed != null) {
                answer = observed.appliedTo(answer)
                run.remember(answer)
            } else {
                answer.getJSONObject("data").put("settle", "unchanged")
            }
            return answer
        }

        private fun focus() {
            run.remember(result())
            val ready = if (initial.getBoolean("focused")) initial else awaitAction(run, node, original, UiAction.FOCUS).fresh
            val data = stepData(UiAction.FOCUS, copy(ready).put("ref", original.getString("ref")))
            if (ready.getBoolean("focused")) {
                progress.record(FillStep.FOCUS, outcome("focus", reason = "Target is already focused", data = data))
                return
            }
            progress.record(FillStep.FOCUS, outcome("focus", Outcome.NOT_SENT, "Focus has not been dispatched", data))
            val pending = progress.pending(FillStep.FOCUS, "Focus result pending")
            val focused = invoke(run, node, UiAction.FOCUS, pending, data, started = { progress.started(FillStep.FOCUS) })
            progress.record(FillStep.FOCUS, focused)
            if (focused.getString("result") != Outcome.DONE) return
            focused.put("result", Outcome.UNKNOWN).put("reason", "Input focus verification pending")
            progress.record(FillStep.FOCUS, focused)
            run.remember(result())
            awaitInputFocus(run, node, original)
            progress.record(
                FillStep.FOCUS,
                focused.put("result", Outcome.DONE).put("reason", "Input focus confirmed for the original target"),
            )
        }

        private fun fill(): JSONObject {
            progress.record(
                FillStep.FILL,
                outcome("fill", Outcome.NOT_SENT, "Fill has not been dispatched", stepData(UiAction.FILL, original)),
            )
            run.remember(result())
            val fresh = awaitFocusedFill(run, node, original)
            val verified = UiVerification.evaluate(UiAction.FILL, run.args, fresh)
            val password = UiVerification.knownPassword(fresh)
            val data = stepData(UiAction.FILL, copy(fresh).put("ref", original.getString("ref")))
            if (verified.state == VerificationState.MATCHES) {
                progress.record(
                    FillStep.FILL,
                    UiVerification.verifiedResult(outcome("fill", reason = "Value already matches", data = data), verified),
                )
                return fresh
            }
            progress.record(FillStep.FILL, outcome("fill", Outcome.NOT_SENT, "Fill has not been dispatched", data))
            val pending = progress.pending(FillStep.FILL, "Fill result pending")
            val filled = invoke(run, node, UiAction.FILL, pending, data, started = { progress.started(FillStep.FILL) })
            progress.record(FillStep.FILL, filled)
            if (filled.getString("result") != Outcome.DONE) return fresh
            if (password) {
                filled.getJSONObject("data").put("verification", "unobservable")
                progress.record(FillStep.FILL, filled)
                return fresh
            }
            filled.put("result", Outcome.UNKNOWN).put("reason", "Value verification pending")
            progress.record(FillStep.FILL, filled)
            run.remember(result())
            fillObservation =
                ui.postAction.settle(
                    run,
                    before,
                    requirePostSample = true,
                    keepObserving = { observedFillValue().state == VerificationState.DIFFERS },
                )
            val observed = observedFillValue()
            val answer = UiVerification.verifiedResult(filled, observed)
            when (observed.state) {
                VerificationState.MATCHES -> answer.put("reason", "Requested value matches the observed original field")
                VerificationState.DIFFERS -> answer.put("reason", "Observed value differs from the requested value")
                VerificationState.UNOBSERVABLE -> Unit
            }
            progress.record(FillStep.FILL, answer)
            run.remember(result())
            return fresh
        }

        private fun observedFillValue(): Verification {
            val tree = ui.snapshots.tree
            if (run.absentWindow != null || tree == null || tree.getLong("sequence") <= before.getLong("sequence")) {
                return Verification(facts = json("verificationError" to "No post-write observation is available for the original field"))
            }
            val retained =
                filledTarget()?.facts
                    ?: return Verification(
                        facts = json("verificationError" to "Filled target identity is not retained in the current observation"),
                    )
            if (!retained.getBoolean("visible")) {
                return Verification(
                    facts = json("verificationError" to "The original filled field is no longer visible in the current observation"),
                )
            }
            return UiVerification.evaluate(UiAction.FILL, run.args, retained)
        }

        private fun submit(filledInput: JSONObject) {
            run.remember(result())
            val filled = progress.step(FillStep.FILL)
            val submitOriginal =
                if (filled.getJSONObject("data").getBoolean("sent") && !UiVerification.knownPassword(filledInput)) {
                    filledTarget()?.facts
                        ?: throw Rejected("selectionChanged", "Filled target is no longer identifiable; submit was not sent")
                } else {
                    original
                }
            val focused = awaitInputFocus(run, node, submitOriginal)
            if (!UiVerification.knownPassword(filledInput)) {
                val verified = UiVerification.evaluate(UiAction.FILL, run.args, focused)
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
            val selection = submitSelection(copy(focused).put("ref", submitOriginal.getString("ref")))
            val data = json("selected" to selection)
            progress.record(FillStep.SUBMIT, outcome("submit", Outcome.NOT_SENT, "Submit has not been dispatched", data))
            run.remember(result())
            val pending = progress.pending(FillStep.SUBMIT, "Submit result pending")
            val submitted =
                if (selection.getString("action") == "ime") {
                    invoke(run, node, UiAction.IME, pending, data, started = { progress.started(FillStep.SUBMIT) }).put("command", "submit")
                } else {
                    ui.submitEnter(run, data, pending) { progress.started(FillStep.SUBMIT) }
                }
            progress.record(FillStep.SUBMIT, submitted)
        }

        private fun filledTarget(): UiTarget? {
            val expected = UiSemantics.identity(original) ?: return null
            val retained = ui.snapshots.atSource(original) ?: return null
            val current = UiSemantics.identity(retained.facts) ?: return null
            return retained.takeIf { expected.copy(name = current.name) == current }
        }
    }

    internal fun invoke(
        run: UiRun,
        node: AccessibilityNodeInfo,
        action: UiAction,
        pending: JSONObject,
        data: JSONObject = JSONObject(),
        platformId: Int = action.platformId,
        started: (() -> Unit)? = null,
    ): JSONObject {
        val args = {
            if (action == UiAction.FILL) {
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, run.args.getString("value"))
                }
            } else if (action == UiAction.RANGE) {
                Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, NodeRange.platformValue(run.args)) }
            } else {
                null
            }
        }
        return invokePlatform(run, node, platformId, args, pending, data, action.wire, started = started)
    }

    internal fun invokePlatform(
        run: UiRun,
        node: AccessibilityNodeInfo,
        id: Int,
        arguments: () -> Bundle?,
        pending: JSONObject,
        data: JSONObject,
        command: String,
        started: (() -> Unit)? = null,
    ): JSONObject {
        val callback = ui.actionAccess.dispatch(run, node, id, arguments, pending, started)
        return platformActionResult(command, callback, data)
    }

    private fun selected(
        run: UiRun,
        action: UiAction,
    ): UiTarget {
        val fields =
            run.args.optJSONObject("selector")
                ?: throw Rejected("arguments", "Provide a ref or at least one selector flag", argument = "selector")
        if (fields.length() == 0) throw Rejected("arguments", "At least one selector flag is required", argument = "selector")
        val selector = UiSelector(fields)
        var reason = "No matching ready target"
        var scopeFailure: Rejected? = null
        while (run.budget.remaining() > 0) {
            var check: UiCheck? = null
            try {
                val sampled = ui.sample(run)
                check = sampled.check
                val tree = sampled.requireScope()
                scopeFailure = null
                val matches = selector.inSelectionSample(tree)
                val limits = treeLimits(tree)
                if (limits.isNotEmpty() && !UiSelector.selectionComplete(tree)) {
                    throw Rejected(
                        limits.first(),
                        "Observation hit ${limits.joinToString()} before selector uniqueness could be established. " +
                            UiSelector.ambiguity(matches.targets, incomplete = true),
                    )
                }
                if (matches.targets.size > 1) {
                    throw Rejected("ambiguous", UiSelector.ambiguity(matches.targets, incomplete = !matches.complete))
                }
                val condition = selectionReason(run, action, tree, matches)
                if (condition == null) {
                    val target = matches.targets.single()
                    inputReady(tree.getJSONObject("display"))
                    requireOperatingWindow(run, tree.getJSONArray("windows"), target)
                    return ui.snapshots.target(target.getString("ref"))
                }
                reason = condition
            } catch (error: Rejected) {
                if (error.code != "scopeUnknown") throw error
                scopeFailure = error
            }
            ui.awaitNextCheck(run, check, afterSample = true)
        }
        scopeFailure?.let { throw it }
        throw Rejected("notReady", reason)
    }

    private fun selectionReason(
        run: UiRun,
        action: UiAction,
        tree: JSONObject,
        matches: SelectorMatches,
    ): String? {
        if (!matches.complete) return "Task observation is incomplete; uniqueness is unknown"
        val target =
            matches.targets.singleOrNull()
                ?: return "No target matches the selector in the complete observation" + UiAdvice.directionAdvice(action, null)
        if (run.command != "locate") return null
        UiAdvice.checkAdvice(tree, target, action)
        val condition = action.notReadyReason(target) ?: return null
        return "Unique target is not ready for ${action.wire}: $condition" +
            UiAdvice.visibilityAdvice(target) + UiAdvice.directionAdvice(action, target)
    }

    internal fun readOriginal(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        requireInputFocus: Boolean = false,
        afterValueWrite: Boolean = false,
        until: Long = run.budget.deadline,
        expectedRoot: Pair<Int, String>? = null,
        checking: ((UiCheck) -> Unit)? = null,
    ): JSONObject = ui.actionAccess.readOriginal(run, node, original, requireInputFocus, afterValueWrite, until, expectedRoot, checking)

    internal fun awaitAction(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        action: UiAction,
        expectedRoot: Pair<Int, String>? = null,
    ): ActionAdmission {
        var reason: String? = null
        while (run.budget.remaining() > 0) {
            var check: UiCheck? = null
            val fresh =
                readWithLastNotReady(reason) {
                    readOriginal(run, node, original, expectedRoot = expectedRoot, checking = { check = it })
                }
            if (action.alreadySatisfied(run.args, fresh)) return ActionAdmission(fresh)
            val condition = action.notReadyReason(fresh) ?: return ActionAdmission(fresh)
            if (action.changesChecked) {
                val lastReadReason = "Original target is not ready for ${action.wire}: $condition"
                captureSuggestedRow(run, original, action, lastReadReason)?.let { selection ->
                    val confirmed = readWithLastNotReady(lastReadReason) { readOriginal(run, node, original) }
                    return ActionAdmission(confirmed, selection)
                }
            }
            val reported = copy(fresh).put("ref", original.getString("ref"))
            reason = "Original target is not ready for ${action.wire}: $condition" +
                UiAdvice.visibilityAdvice(reported, ui.snapshots.tree) + UiAdvice.directionAdvice(action, reported)
            val routeMissing = action.isScroll && UiScroll.route(fresh, action) == null
            if (routeMissing && fresh.getBoolean("visible") && fresh.getBoolean("enabled")) {
                throw Rejected("routeUnavailable", reason)
            }
            ui.awaitNextCheck(run, check)
        }
        val ancestorAdvice = if (action == UiAction.CLICK) UiAdvice.clickAncestorAdvice(ui.snapshots.tree, original) else ""
        throw Rejected("notReady", (reason ?: "Original target is not ready within the request budget") + ancestorAdvice)
    }

    internal fun awaitInputFocus(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        expectedRoot: Pair<Int, String>? = null,
        until: Long = run.budget.deadline,
    ): JSONObject {
    internal fun awaitFocusedFill(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
    ): JSONObject {
        var reason = "Original target is not ready within the request budget"
        while (run.budget.remaining() > 0) {
            val fresh = readOriginal(run, node, original, requireInputFocus = true)
            val focusCondition = UiAction.inputFocusNotReadyReason(fresh)
            if (focusCondition == null && UiAction.FILL.alreadySatisfied(run.args, fresh)) return fresh
            val condition = focusCondition ?: UiAction.FILL.notReadyReason(fresh) ?: return fresh
            reason = "Original target is not ready for fill: $condition"
            run.budget.pause()
        }
        throw Rejected("notReady", reason)
        var reason: String? = null
        var ready: JSONObject? = null
        var check: UiCheck? = null
        pollOriginal(run.budget, until, read = { readUntil ->
            val fresh =
                readWithLastNotReady(reason) {
                    readOriginal(
                        run,
                        node,
                        original,
                        requireInputFocus = true,
                        expectedRoot = expectedRoot,
                        until = readUntil,
                        checking = { check = it },
                    )
                }
            val condition = UiAction.inputFocusNotReadyReason(fresh)
            if (condition == null) ready = fresh else reason = "Original target is not ready for input focus: $condition"
            condition == null
        }, awaitNext = { ui.awaitNextCheck(run, check, until = until) })
        ready?.let { return it }
        throw Rejected("notReady", reason ?: "Original target is not ready within the request budget")
    }

    private fun captureSuggestedRow(
        run: UiRun,
        original: JSONObject,
        action: UiAction,
        lastReadReason: String,
    ): RowSelection? {
        val tree = readWithLastNotReady(lastReadReason) { ui.capture(run) }
        val retained = ui.snapshots.target(original.getString("ref"))
        return UiAdvice.suggestedRow(tree, retained.facts, action)
    }

    private fun action(run: UiRun): UiAction =
        UiAction.parse(if (run.command == "scroll") "scroll-${run.args.getString("direction")}" else run.command)

    companion object {
        fun submitSelection(target: JSONObject): JSONObject {
            if (!target.getBoolean("editable") || !target.getBoolean("focused")) {
                throw Rejected("submitUnsupported", "Submit requires the same editable, focused field")
            }
            val actions = target.getJSONArray("actions")
            if ((0 until actions.length()).any { actions.getString(it) == UiAction.IME.wire }) {
                return UiRun.selection("ime", target)
            }
            if (target.opt("isMultiLine") != false) {
                throw Rejected("submitUnsupported", "Enter requires a known single-line original field; submit was not sent")
            }
            return UiRun.selection("key", target, "enter")
        }

        fun stepData(
            action: UiAction,
            target: JSONObject,
        ): JSONObject =
            json("selected" to UiRun.selection(action.wire, target)).apply {
                if (action.verifiesValue) put("verificationTarget", json("ref" to target.getString("ref")))
            }
    private companion object {
        const val BOTTOM = 3
    }
}

internal fun requireWindow(
    run: UiRun,
    target: JSONObject,
) {
    val scope = run.args.optJSONObject("scope") ?: JSONObject()
    if (!UiScope.contains(scope, target.getInt("windowId"))) {
        throw Rejected(
            "scopeMismatch",
            "Ref belongs to window ${target.getInt("windowId")}; include its original window in the action scope",
        )
    }
}

internal fun requireOperatingWindow(
    run: UiRun,
    windows: JSONArray,
    target: JSONObject,
) {
    if (windows.objects().none { it.getInt("id") == target.getInt("windowId") }) {
        throw Rejected("changed", "Original target window is no longer available; run snapshot", subject = "selection")
    }
    requireWindow(run, target)
    if (UiScope.explicit(run.args.optJSONObject("scope") ?: JSONObject())) return
    val operating = windows.objects().filter(UiScope::operatingWindow)
    if (operating.singleOrNull()?.getInt("id") != target.getInt("windowId")) {
        throw Rejected("covered", "Target is outside the current operating window; run snapshot to inspect the current scope")
    }
}
