package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal fun validateScrollUntil(args: JSONObject) {
    if ((args.opt("ref") as? String).isNullOrEmpty()) {
        throw Rejected("arguments", "Provide a container REF: androidctl scroll-until e15 down --max-steps 10 --contains Settings")
    }
    val direction = args.opt("direction")
    if (direction !in UiScroll.directions) {
        val choices = UiScroll.directions.joinToString("|")
        throw Rejected(
            "arguments",
            "Direction must be $choices; use androidctl scroll-until e15 down --max-steps 10 --contains Settings",
        )
    }
    val steps = args.opt("maxSteps")
    if ((steps !is Int && steps !is Long) || (steps as Number).toLong() !in 1..Int.MAX_VALUE.toLong()) {
        throw Rejected(
            "arguments",
            "maxSteps must be a positive platform Int: androidctl scroll-until e15 down --max-steps 10 --contains Settings",
        )
    }
    validateScrollTarget(args)
}

private fun validateScrollTarget(args: JSONObject) {
    if (args.has("contains")) {
        if (args.has("selector") || args.opt("contains") !is String || UiCondition.folded(args.getString("contains")).isEmpty()) {
            throw Rejected(
                "arguments",
                "Use a nonempty --contains without selector flags: androidctl scroll-until e15 down --max-steps 10 --contains Settings",
            )
        }
        return
    }
    val selector: JSONObject =
        args.optJSONObject("selector")
            ?: throw Rejected(
                "arguments",
                "Provide a target: androidctl scroll-until e15 down --max-steps 10 --contains Settings",
                argument = "selector",
            )
    if (selector.length() == 0 || selector.keys().asSequence().any { selector.opt(it) !is String }) {
        throw Rejected(
            "arguments",
            "Use role/name/text/id string fields: androidctl scroll-until e15 down --max-steps 10 --text Settings",
            argument = "selector",
        )
    }
    if (selector.has("role") && Role.entries.none { it.wire == selector.getString("role") }) {
        throw Rejected(
            "arguments",
            "Use a supported role: androidctl scroll-until e15 down --max-steps 10 --role button --name Settings",
            argument = "selector",
        )
    }
    UiSelector(selector)
}

/** One request, one retained container handle and one final publication. */
internal class UiScrollUntil(
    private val ui: UiBackend,
    private val actions: UiActions,
    private val run: UiRun,
    private val node: AccessibilityNodeInfo,
    private val container: ScrollContainer,
) {
    private val action = UiAction.parse("scroll-${run.args.getString("direction")}")
    private val progress = ScrollProgress(container, run.args)

    fun perform(): JSONObject {
        run.resolve("original", container.original)
        remember()
        return try {
            inspect(ui.sample(run).requireScope())
            while (progress.needsScroll || progress.needsObservation) {
                when {
                    run.budget.remaining() == 0L -> progress.deadline()
                    progress.needsObservation -> recoverObservation()
                    progress.completedSteps == run.args.getInt("maxSteps") ->
                        progress.stop("maxSteps", "After scrolling ${progress.completedSteps} steps, no target matched within maxSteps")
                    else -> scroll()
                }
            }
            remember()
        } catch (error: Exception) {
            progress.failure(error)
            remember()
        }
    }

    private fun recoverObservation() {
        val sampled = ui.sample(run)
        inspect(sampled.requireScope())
        if (progress.needsObservation && run.budget.remaining() > 0) {
            ui.awaitNextCheck(run, sampled.check, afterSample = true)
        }
    }

    private fun scroll() {
        progress.nextStep(action)
        remember()
        val fresh = actions.awaitAction(run, node, container.original, action, expectedRoot = container.root).fresh
        val route = UiScroll.route(fresh, action) ?: throw Rejected("routeUnavailable", "Original container has no advertised route")
        run.select(UiSemantics.actionName(route), copy(fresh).put("ref", container.original.getString("ref")))
        val before = ui.snapshots.cached()
        val receipt =
            actions.invoke(
                run,
                node,
                action,
                progress.pending(),
                data = json("action" to UiSemantics.actionName(route)),
                platformId = route,
                started = progress::dispatched,
            )
        progress.receipt(receipt)
        remember()
        var inspected = false
        val observed =
            ui.postAction.settle(run, before, inspect = { observation ->
                inspected = true
                val keepObserving = progress.inspect(observation)
                remember()
                keepObserving
            })
        progress.observed(observed.facts)
        if (!inspected && receipt.getString("result") == Outcome.DONE) {
            run.budget.check()
            inspect(ui.sample(run).requireScope())
        }
    }

    private fun inspect(tree: JSONObject) {
        progress.inspect(Result.success(tree))
        remember()
    }

    private fun remember(): JSONObject = progress.result(run.samples).also(run::remember)
}
