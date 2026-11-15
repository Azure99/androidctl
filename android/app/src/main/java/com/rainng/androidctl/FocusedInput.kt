package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal fun matchingFocusedInput(
    after: JSONObject,
    original: JSONObject,
    args: JSONObject,
): JSONObject? {
    val scope = observationScope(after).singleOrNull { it.opt("window") == original.opt("windowId") } ?: return null
    if (scope.text("state") != "full" || scope.text("package") != original.text("packageName")) return null
    val candidates =
        after.getJSONArray("nodes").objects().filter {
            it.unavailable("packageName") || it.isNull("packageName") || it.text("packageName") == original.text("packageName")
        }
    val current: JSONObject = candidates.singleOrNull { visibleFocusedInput(it, original.getInt("windowId")) } ?: return null
    if (sameInputAddress(current, original) || current.text("packageName") != original.text("packageName")) return null
    if (!current.optBoolean("refAvailable") || current.optBoolean("password")) return null
    if (UiVerification.evaluate(UiAction.FILL, args, current, afterAcceptedTextWrite = true).state != VerificationState.MATCHES) return null
    return current
}

private fun visibleFocusedInput(
    node: JSONObject,
    window: Int,
): Boolean = node.optInt("windowId") == window && node.optBoolean("visible") && node.optBoolean("editable") && node.optBoolean("focused")

internal fun relocatedInput(
    before: JSONObject,
    after: JSONObject,
    original: JSONObject,
    args: JSONObject,
): JSONObject? {
    if (args.getString("value").isEmpty() || original.optBoolean("password") || !after.has("nodes")) return null
    if (ObservedChange.sourceProblem(before, after) != null) return null
    val current = matchingFocusedInput(after, original, args) ?: return null
    if (!UiAction.IME.ready(current) || !inputChangedSinceSample(before, current, args)) return null
    return current
}

internal fun relocatedInputVerification(
    original: JSONObject,
    current: JSONObject,
    args: JSONObject,
): Verification? {
    if (current.opt("windowId") != original.opt("windowId") ||
        current.unavailable("packageName") ||
        current.text("packageName") != original.text("packageName")
    ) {
        return null
    }
    if (!current.optBoolean("editable") || current.optBoolean("password") || !UiAction.IME.ready(current)) return null
    return UiVerification
        .evaluate(UiAction.FILL, args, current, afterAcceptedTextWrite = true)
        .takeIf { it.state == VerificationState.MATCHES }
}

private fun inputChangedSinceSample(
    before: JSONObject,
    current: JSONObject,
    args: JSONObject,
): Boolean {
    val nodes =
        before
            .optJSONArray("nodes")
            ?.objects()
            .orEmpty()
            .filter { it.opt("windowId") == current.opt("windowId") }
    val previous = nodes.filter { sameInputAddress(it, current) }
    if (previous.isNotEmpty()) {
        val old: JSONObject = previous.singleOrNull() ?: return false
        return UiVerification.evaluate(UiAction.FILL, args, old).state == VerificationState.DIFFERS
    }
    val scope = observationScope(before).singleOrNull { it.opt("window") == current.opt("windowId") } ?: return false
    return scope.text("state") == "full" &&
        scope.text("package") == current.text("packageName") &&
        nodes.none { it.isNull("sourceId") || it.unavailable("sourceId") }
}

private fun sameInputAddress(
    first: JSONObject,
    second: JSONObject,
): Boolean = !first.isNull("sourceId") && first.opt("windowId") == second.opt("windowId") && first.opt("sourceId") == second.opt("sourceId")

@Suppress("DEPRECATION")
internal fun requireCurrentInputFocus(
    node: AccessibilityNodeInfo,
    fresh: JSONObject,
    budget: UiBudget,
): JSONObject {
    val reason = UiAction.inputFocusNotReadyReason(fresh)
    if (reason != null) throw Rejected("inputFocus", "Original target is not the current ready input focus: $reason")
    budget.check()
    val focused =
        node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: throw Rejected("inputFocus", "Current input-focus node is unavailable")
    try {
        budget.check()
        if (!focused.refresh()) throw Rejected("inputFocus", "Current input-focus node could not be refreshed")
        val sourceId =
            try {
                HiddenApi.sourceNodeId.invoke(focused)?.toString()
            } catch (error: Exception) {
                throw Rejected("inputFocus", "Current input-focus source address is unavailable: ${message(error)}")
            }
        return requireInputFocusAddress(fresh, json("windowId" to focused.windowId, "sourceId" to sourceId, "focused" to focused.isFocused))
    } finally {
        focused.recycle()
    }
}
