package com.rainng.androidctl

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal fun requireInputFocusAddress(
    original: JSONObject,
    focused: JSONObject,
): JSONObject {
    if (!focused.getBoolean("focused") ||
        focused.opt("sourceId") != original.opt("sourceId") ||
        focused.opt("windowId") != original.opt("windowId")
    ) {
        throw Rejected("inputFocus", "Current input-focus address differs from the original target")
    }
    return json("sourceId" to focused.opt("sourceId"), "windowId" to focused.opt("windowId"))
}

// One original AX target, optional focus, one selection dispatch and one post-settle read.
@Suppress("DEPRECATION")
internal class UiSelection(
    private val ui: UiBackend,
    private val actions: UiActions,
    private val run: UiRun,
    private val node: AccessibilityNodeInfo,
    private val original: JSONObject,
) {
    private val beforeTree = ui.snapshots.cached()
    private val root =
        nodeRootAddress(beforeTree.getJSONArray("nodes").objects(), original)
            ?: throw Rejected("identityUnknown", "Original selection target root address is unavailable")
    private val data = json("request" to NodeSelection.request(run.args), "selectionAttempted" to false)
    private var result = outcome("select", Outcome.NOT_SENT, "Selection has not been dispatched", data)

    fun perform(): JSONObject {
        var sent: JSONObject? = null
        try {
            focus()
            val fresh = actions.awaitInputFocus(run, node, original, root)
            data.put("focusIdentity", requireCurrentInputFocus(node, fresh, run.budget))
            val before = selectionFacts()
            data.put("beforeSelection", before)
            if (NodeSelection.verification(run.args, before) == "matches") {
                data.put("afterSelection", before).put("verification", "matches")
                result = outcome("select", reason = "Focused original target selection already matches", data = data)
            } else {
                sent = setSelection(fresh)
            }
        } catch (error: Exception) {
            failedRead(error)
        }
        run.remember(result)
        if (!run.dispatchStarted) return result
        val observed = ui.postAction.settle(run, beforeTree)
        if (sent != null) {
            try {
                verifySelection(sent)
            } catch (error: Exception) {
                failedRead(error)
            }
        }
        return observed.appliedTo(result).also(run::remember)
    }

    private fun focus() {
        val current = actions.readOriginal(run, node, original, expectedRoot = root)
        if (current.getBoolean("focused")) return
        val ready = actions.awaitAction(run, node, original, UiAction.FOCUS, expectedRoot = root).fresh
        if (ready.getBoolean("focused")) return
        data.put("focus", outcome("focus", Outcome.UNKNOWN, "Focus action pending"))
        result = outcome("select", Outcome.UNKNOWN, "Focus action pending", data)
        val focused = actions.invoke(run, node, UiAction.FOCUS, result)
        data.put("focus", focused)
        run.remember(result)
        if (focused.getString("result") != Outcome.DONE) {
            throw Rejected("inputFocus", "Focus action did not complete for the original selection target")
        }
    }

    private fun selectionFacts(): JSONObject =
        NodeSelection.facts(if (node.isPassword) null else node.text?.toString(), node.textSelectionStart, node.textSelectionEnd)

    private fun setSelection(fresh: JSONObject): JSONObject {
        if (AccessibilityNodeInfo.ACTION_SET_SELECTION !in NodeActions.ids(fresh)) {
            throw Rejected("actionUnavailable", "Original target does not currently advertise SET_SELECTION")
        }
        val arguments =
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, NodeSelection.start(run.args))
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, NodeSelection.end(run.args))
            }
        result = outcome("select", Outcome.UNKNOWN, "Selection action pending", data)
        val pending = copy(result)
        pending.getJSONObject("data").put("selectionAttempted", true)
        val sent =
            actions.invokePlatform(
                run,
                node,
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                { arguments },
                pending,
                JSONObject(),
                "select",
            ) {
                data.put("selectionAttempted", true)
            }
        data.put("platform", sent.getJSONObject("data").getJSONObject("platform"))
        result = outcome("select", Outcome.UNKNOWN, "Selection read-back pending", data)
        run.remember(result)
        return sent
    }

    private fun verifySelection(sent: JSONObject) {
        val after = actions.readOriginal(run, node, original, requireInputFocus = true, expectedRoot = root)
        data.put("focusIdentity", requireCurrentInputFocus(node, after, run.budget))
        val observed = selectionFacts()
        val verification = NodeSelection.verification(run.args, observed)
        data.put("afterSelection", observed).put("verification", verification)
        val state = NodeSelection.outcome(run.args, data.getJSONObject("beforeSelection"), observed, sent.getString("result"))
        result = outcome("select", state, "Fresh original AX selection $verification the requested interval", data)
    }

    private fun failedRead(error: Exception) {
        result =
            outcome(
                "select",
                if (run.dispatchStarted) Outcome.UNKNOWN else Outcome.NOT_SENT,
                message(error),
                data.put("verification", "unobservable"),
            ).put("error", problem(error))
    }
}
