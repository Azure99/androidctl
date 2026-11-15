package com.rainng.androidctl

import org.json.JSONObject

/** A continuous done count and one current/last receipt, independent of the requested bound. */
internal class ScrollProgress(
    private val container: ScrollContainer,
    args: JSONObject,
) {
    private val data =
        json(
            "container" to UiRun.targetFacts(container.original).put("root", container.rootJson()),
            "direction" to args.getString("direction"),
            "maxSteps" to args.getInt("maxSteps"),
            "completedSteps" to 0,
        ).apply {
            if (args.has("contains")) {
                put("contains", args.getString("contains"))
            } else {
                put("selector", args.getJSONObject("selector"))
            }
        }
    private val answer = outcome("scroll-until", Outcome.NOT_SENT, "Initial target inspection pending", data)
    private val selector = args.optJSONObject("selector")?.let(::UiSelector)
    private val contains = if (args.has("contains")) UiCondition.folded(args.getString("contains")) else null
    val completedSteps: Int get() = data.getInt("completedSteps")
    val step: JSONObject? get() = data.optJSONObject("step")
    val needsScroll: Boolean get() = data.text("stopReason") == "notFound"
    val needsObservation: Boolean get() = data.text("stopReason") == "observationPending"

    fun result(samples: Int): JSONObject = answer.apply { data.put("samples", samples) }

    fun inspect(observation: Result<JSONObject>): Boolean {
        try {
            val tree = observation.getOrThrow()
            if (step == null || step?.getString("result") == Outcome.DONE) {
                val predicate =
                    if (contains != null) {
                        container.inspectText(tree, contains)
                    } else {
                        container.inspect(tree, requireNotNull(selector))
                    }
                checked(predicate)
            }
        } catch (error: Exception) {
            failure(error)
        }
        return needsScroll || needsObservation
    }

    private fun checked(predicate: JSONObject) {
        data.put("predicate", predicate).remove("finalCheckUnavailable")
        data.remove("snapshotError")
        when {
            predicate.getInt("matches") > 0 ->
                stop("found", "Visible matches observed in the original container subtree", Outcome.DONE)
            !predicate.getBoolean("complete") ->
                stop(
                    "observationPending",
                    "After scrolling $completedSteps steps, the original container subtree or target fields remain incomplete",
                    unsentOrFailed(),
                )
            else -> stop("notFound", "Target has not been observed in the complete container subtree", Outcome.FAILED)
        }
    }

    fun nextStep(action: UiAction) {
        data.put(
            "step",
            outcome(action.wire, Outcome.NOT_SENT, "Original container admission pending", json("dispatchStarted" to false))
                .put("index", completedSteps + 1),
        )
        stop("admissionPending", "Next scroll has not been dispatched", unsentOrFailed())
    }

    fun pending(): JSONObject =
        copy(answer).apply {
            put("result", Outcome.UNKNOWN).put("reason", "Current scroll result pending")
            getJSONObject("data").put("stopReason", "platformPending")
            getJSONObject("data").getJSONObject("step").apply {
                put("result", Outcome.UNKNOWN).put("reason", "Platform scroll result pending")
                getJSONObject("data").put("dispatchStarted", true)
            }
        }

    fun dispatched() {
        requireNotNull(step).put("result", Outcome.UNKNOWN).getJSONObject("data").put("dispatchStarted", true)
        stop("platformPending", "Current scroll result pending", Outcome.UNKNOWN)
    }

    fun receipt(value: JSONObject) {
        val previous = requireNotNull(step)
        val result = value.put("index", previous.getInt("index"))
        result.getJSONObject("data").put("dispatchStarted", previous.getJSONObject("data").getBoolean("dispatchStarted"))
        data.put("step", result)
        when (value.getString("result")) {
            Outcome.DONE -> {
                data.put("completedSteps", completedSteps + 1)
                data.put("finalCheckUnavailable", json("code" to "checkPending", "message" to "Post-scroll target check has not completed"))
                stop("checking", "Post-scroll target check has not completed", Outcome.FAILED)
            }
            Outcome.UNKNOWN -> stop("platformUnknown", "Current scroll effect is unknown", Outcome.UNKNOWN)
            else ->
                stop(
                    "platformRejected",
                    "After scrolling $completedSteps steps, the platform did not scroll at step ${result.getInt("index")}; " +
                        "the container may be at its end or blocked; no target matched",
                    Outcome.FAILED,
                )
        }
    }

    fun observed(facts: JSONObject) {
        data.remove("snapshotError")
        for (field in facts.keys()) data.put(field, facts.get(field))
    }

    fun failure(error: Exception) {
        val detail = UiSelector.summaryText(message(error))
        val current = step
        if (current?.getString("result") == Outcome.DONE) {
            data.put("finalCheckUnavailable", problem(error))
            if (needsObservation) {
                stop(
                    "observationIncomplete",
                    "After scrolling $completedSteps steps, the container observation remained incomplete: $detail",
                )
            } else {
                stop(
                    "finalCheckUnavailable",
                    "After scrolling $completedSteps steps, the post-scroll target inspection could not complete: $detail",
                )
            }
        } else if (current?.getJSONObject("data")?.has("platform") == true) {
            data.put("finalCheckUnavailable", problem(error))
        } else if (current != null) {
            val pending = current.getString("result") == Outcome.UNKNOWN
            val routeEnded = completedSteps > 0 && !pending && (error as? Rejected)?.code == "routeUnavailable"
            val index = current.getInt("index")
            val reason =
                if (pending) {
                    "After scrolling $completedSteps steps, scroll step $index did not return a receipt: $detail"
                } else if (routeEnded) {
                    "After scrolling $completedSteps steps, the container is at its end; no target matched"
                } else {
                    "After scrolling $completedSteps steps, the next scroll was not sent: $detail"
                }
            val issue = problem(error).apply { if (routeEnded) put("message", reason) }
            current.put("reason", reason).put("error", issue)
            stop((error as? Rejected)?.code ?: "scrollFailed", reason, if (pending) Outcome.UNKNOWN else unsentOrFailed())
        } else {
            answer.put("error", problem(error))
            stop(
                (error as? Rejected)?.code ?: "observationFailed",
                "Original container could not be inspected: $detail",
                Outcome.NOT_SENT,
            )
        }
    }

    fun deadline() {
        if (needsObservation) {
            stop(
                "observationIncomplete",
                "After scrolling $completedSteps steps, the container observation remained incomplete at the request cutoff",
                unsentOrFailed(),
            )
        } else {
            stop("budgetExhausted", "After scrolling $completedSteps steps, no target matched before the request cutoff")
        }
    }

    fun stop(
        code: String,
        reason: String,
        state: String = Outcome.FAILED,
    ) {
        data.put("stopReason", code)
        answer.put("result", state).put("reason", reason)
    }

    private fun unsentOrFailed(): String =
        if (completedSteps > 0 || step?.getJSONObject("data")?.optBoolean("dispatchStarted") == true) Outcome.FAILED else Outcome.NOT_SENT
}
