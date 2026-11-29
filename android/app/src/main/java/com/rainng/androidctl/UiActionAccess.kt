package com.rainng.androidctl

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

internal interface UiActionAccess {
    @Suppress("LongParameterList") // Preserve the original read arguments and cursor handoff at this platform boundary.
    fun readOriginal(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        requireInputFocus: Boolean,
        afterValueWrite: Boolean,
        until: Long,
        expectedRoot: Pair<Int, String>?,
        checking: ((UiCheck) -> Unit)?,
    ): JSONObject

    fun dispatch(
        run: UiRun,
        node: AccessibilityNodeInfo,
        id: Int,
        arguments: () -> Bundle?,
        pending: JSONObject,
        started: (() -> Unit)?,
    ): ActionReceipt

    fun requireCurrentInputFocus(
        node: AccessibilityNodeInfo,
        fresh: JSONObject,
        budget: UiBudget,
    ): JSONObject

    fun sample(
        run: UiRun,
        until: Long,
        before: JSONObject?,
        window: PostActionWindow?,
    ): UiSample
}

internal class AndroidUiActionAccess(
    private val ui: UiBackend,
) : UiActionAccess {
    override fun readOriginal(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        requireInputFocus: Boolean,
        afterValueWrite: Boolean,
        until: Long,
        expectedRoot: Pair<Int, String>?,
        checking: ((UiCheck) -> Unit)?,
    ): JSONObject {
        checking?.invoke(ui.platform(run).beginCheck(original.getInt("windowId")))
        ui.checkCurrentAndInvalidateReferences(run)
        run.budget.check(until)
        ui.targetInputReady(run)
        val connected = ui.platform(run)
        run.budget.check(until)
        val sampled = connected.windows()
        try {
            val windows = sampled
            requireOperatingWindow(run, JSONArray(windows.map(NodeFacts::window)), original)
            if (requireInputFocus && windows.singleOrNull { it.isFocused }?.id != original.getInt("windowId")) {
                throw Rejected("inputFocus", "Original target is outside the current input-focus window; run snapshot")
            }
            val window = windows.single { it.id == original.getInt("windowId") }
            val fresh = FreshNodes(run.budget, ui.ownPackage, until).read(node, window, expectedRoot)
            UiVerification.requireOriginalIdentity(original, fresh, afterValueWrite)
            return fresh
        } finally {
            sampled.forEach { it.recycle() }
        }
    }

    override fun dispatch(
        run: UiRun,
        node: AccessibilityNodeInfo,
        id: Int,
        arguments: () -> Bundle?,
        pending: JSONObject,
        started: (() -> Unit)?,
    ): ActionReceipt {
        val prepared = arguments()
        return ui.platform(run).action(node, id, prepared, run.budget) {
            ui.dispatchInput(run, pending)
            started?.invoke()
        }
    }

    override fun requireCurrentInputFocus(
        node: AccessibilityNodeInfo,
        fresh: JSONObject,
        budget: UiBudget,
    ): JSONObject = com.rainng.androidctl.requireCurrentInputFocus(node, fresh, budget)

    override fun sample(
        run: UiRun,
        until: Long,
        before: JSONObject?,
        window: PostActionWindow?,
    ): UiSample = ui.sample(run, until, before, window)
}
