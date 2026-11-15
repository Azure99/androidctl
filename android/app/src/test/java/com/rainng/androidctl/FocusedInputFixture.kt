package com.rainng.androidctl

import org.json.JSONObject

internal class FocusedInputFixture {
    val args = json("value" to "https://example.org/", "submit" to true)
    val original: JSONObject = node("old").put("packageName", "fixture").put("editable", true)
    val current: JSONObject =
        node("new", args.getString("value"))
            .put("packageName", "fixture")
            .put("editable", true)
            .put("focused", true)
            .put("refAvailable", true)
            .put("actions", testActions("fill", "ime"))
    val before = sampledTree(nodes = listOf(original))
    val after = sampledTree(2, listOf(current))
    val progress: FillProgress

    init {
        UiSemantics.project(listOf(original, current))
        progress = FillProgress(original, true)
        progress.started(FillStep.FOCUS)
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        progress.record(
            FillStep.FILL,
            outcome(
                "fill",
                Outcome.UNKNOWN,
                "Original field is no longer visible",
                json(
                    "verification" to "unobservable",
                ),
            ),
        )
    }

    fun result(): JSONObject = UiEffect.apply(progress.result(), before, after, original, args)

    fun confirmedFill(): JSONObject {
        val target = requireNotNull(relocatedInput(before, after, original, args))
        val verified = requireNotNull(relocatedInputVerification(original, target, args))
        val filled = progress.step(FillStep.FILL)
        filled
            .getJSONObject("data")
            .put("selected", UiRun.selection("fill", original))
            .put("platform", ActionReceipt(ActionAcceptance.Accepted(true), true).json())
        return verifiedRelocatedFill(filled, verified, target)
    }

    fun submitted(receipt: ActionReceipt = ActionReceipt(ActionAcceptance.Accepted(true), true)): JSONObject {
        progress.record(FillStep.FILL, confirmedFill())
        progress.started(FillStep.SUBMIT)
        progress.record(
            FillStep.SUBMIT,
            platformActionResult("submit", receipt, json("selected" to UiRun.selection("ime", current))),
        )
        return progress.result()
    }
}
