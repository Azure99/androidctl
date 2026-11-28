package com.rainng.androidctl

import android.icu.lang.UCharacter
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

internal class ConditionEvaluation(
    val matched: Boolean,
    val predicate: JSONObject?,
)

internal data class NodeTextMatch(
    val field: String? = null,
    val unknown: Boolean = false,
)

internal class UiCondition(
    args: JSONObject,
) {
    private val kind: String =
        listOf("text", "app", "gone", "screenChange").filter(args::has).let { fields ->
            when {
                fields.size == 1 -> fields.single()
                fields.isEmpty() && args.has("selector") -> "selector"
                else -> throw Rejected("arguments", "Provide exactly one wait condition", argument = "condition")
            }
        }
    val needsPublishedBaseline: Boolean get() = kind == "screenChange"
    val acceptsWindowAbsence: Boolean get() = kind == "gone"
    val stopsOnRepeatedLimits: Boolean get() = kind == "gone"
    private val expected: String
    private val selector: UiSelector?
    private var publishedBaseline: JSONObject? = null

    init {
        expected = if (kind in listOf("text", "app")) args.getString(kind) else ""
        if (kind in listOf("text", "app")) {
            if (expected.isEmpty() || kind == "text" && folded(expected).isEmpty()) {
                throw Rejected("arguments", "Wait condition must not be empty; for example, --contains Ready", argument = "condition")
            }
        }
        if (kind in listOf("gone", "screenChange") && !args.getBoolean(kind)) {
            throw Rejected(
                "arguments",
                "${if (kind == "screenChange") "--screen-change" else "--$kind"} must be enabled",
                argument = "condition",
            )
        }
        if (args.has("selector") &&
            kind !in listOf("gone", "selector")
        ) {
            throw Rejected("arguments", "Selector fields cannot accompany this condition", argument = "condition")
        }
        selector =
            if (kind in listOf("gone", "selector")) {
                val fields =
                    args.optJSONObject("selector")?.takeIf { it.length() > 0 }
                        ?: throw Rejected("arguments", "Selector conditions require at least one selector field", argument = "condition")
                if (kind == "selector") validateWaitSelector(fields)
                try {
                    UiSelector(fields)
                } catch (error: Rejected) {
                    throw Rejected("arguments", message(error), argument = "condition")
                }
            } else {
                null
            }
    }

    fun evaluate(
        tree: JSONObject,
        computedAtMs: Long,
    ): ConditionEvaluation =
        if (!tree.has("nodes") && kind !in listOf("app", "screenChange")) {
            val code: String? = tree.optJSONObject("treeProblem")?.text("code")
            ConditionEvaluation(
                false,
                json(
                    "condition" to kind,
                    "complete" to false,
                    "code" to code,
                ),
            )
        } else {
            when (kind) {
                "selector" -> selected(tree)
                "gone" -> gone(tree)
                "screenChange" -> screenChange(tree, computedAtMs)
                "text" -> text(tree)
                else -> {
                    val predicate = app(tree)?.put("condition", kind)
                    ConditionEvaluation(
                        predicate != null,
                        predicate ?: json(
                            "condition" to kind,
                            "expected" to expected,
                            "sequence" to tree.getLong("sequence"),
                            "complete" to completeTree(tree),
                            "reason" to "No visible $kind match was observed",
                        ),
                    )
                }
            }
        }

    fun published(
        baseline: JSONObject,
        requestedScope: JSONObject,
        computedAtMs: Long,
    ): JSONObject {
        val selectionScope = baseline.getJSONObject("selectionScope")
        if (!UiScope.same(requestedScope, selectionScope)) {
            throw Rejected("scopeMismatch", "Screen change requires the published observation selection scope")
        }
        publishedBaseline = baseline
        return publishedPredicate(computedAtMs)
    }

    private fun publishedPredicate(computedAtMs: Long): JSONObject {
        val baseline = requireNotNull(publishedBaseline)
        return json(
            "condition" to "screen-change",
            "baseline" to "published",
            "baselineCapture" to baseline.getString("capture"),
            "scope" to baseline.getJSONArray("scope"),
            "selectionScope" to copy(baseline.getJSONObject("selectionScope")),
        ).apply {
            val timing = baselineTiming(baseline, computedAtMs)
            for (field in timing.keys()) put(field, timing.get(field))
        }
    }

    @Suppress("UnreachableCode") // Android SDK JSON stubs differ from the real JSON exercised by condition tests.
    private fun screenChange(tree: JSONObject, computedAtMs: Long): ConditionEvaluation {
        val change = ObservedChange.comparePublished(requireNotNull(publishedBaseline), tree)
        val tested =
            publishedPredicate(computedAtMs)
                .put("sequence", tree.getLong("sequence"))
                .put("complete", completeTree(tree))
                .put("change", change)
        tree.optJSONArray("scope")?.let { tested.put("currentScope", it) }
        tree.optJSONObject("treeProblem")?.let { tested.put("observationProblem", it) }
        return ConditionEvaluation(change.text("state") == "changed", tested)
    }

    private fun selected(tree: JSONObject): ConditionEvaluation {
        val matches = requireNotNull(selector).inSample(tree)
        val tested =
            json(
                "condition" to "selector",
                "sequence" to tree.getLong("sequence"),
                "matches" to matches.matches.size,
                "targets" to matches.targets.size,
                "unknown" to matches.unknown,
                "complete" to matches.complete,
                "refs" to JSONArray(matches.matches.map { it.getString("ref") }),
            )
        if (matches.matches.isEmpty()) {
            tested.put("reason", "No known visible node matches the selector in this observation")
        }
        return ConditionEvaluation(matches.matches.isNotEmpty(), tested)
    }

    @Suppress("UnreachableCode") // Android SDK JSON stubs differ from the real JSON exercised by condition tests.
    private fun gone(tree: JSONObject): ConditionEvaluation {
        val selected = requireNotNull(selector).inSample(tree)
        val matches = selected.matches.size
        val unknown = selected.unknown
        val complete = completeTree(tree)
        val tested =
            json(
                "condition" to kind,
                "matches" to matches,
                "unknown" to unknown,
                "complete" to complete,
                "refs" to JSONArray(selected.matches.map { it.getString("ref") }),
            )
        return ConditionEvaluation(complete && matches == 0 && unknown == 0, tested)
    }

    @Suppress("UnreachableCode") // Android SDK JSON nullability analysis marks this device-exercised path unreachable.
    private fun text(tree: JSONObject): ConditionEvaluation {
        val needle = folded(expected)
        val refs = mutableListOf<String>()
        var first: JSONObject? = null
        var unknown = 0
        for (node in tree.getJSONArray("nodes").objects()) {
            val match = matchText(node, needle)
            if (match.unknown) unknown++
            val field = match.field ?: continue
            refs.add(node.getString("ref"))
            if (first == null) first = json("field" to field, "matchedText" to node.text(field), "windowId" to node.opt("windowId"))
        }
        val predicate =
            first?.put("refs", JSONArray(refs))?.put("sequence", tree.getLong("sequence"))
                ?: json(
                    "expected" to expected,
                    "sequence" to tree.getLong("sequence"),
                    "complete" to (completeTree(tree) && unknown == 0),
                    "unknown" to unknown,
                    "refs" to JSONArray(),
                    "reason" to "No visible text match was observed",
                )
        return ConditionEvaluation(first != null, predicate.put("condition", "text"))
    }

    @Suppress("UnreachableCode") // SDK nullability analysis differs from the real window JSON tested on device.
    private fun app(tree: JSONObject): JSONObject? {
        val operating = tree.getJSONArray("windows").objects().filter(UiScope::operatingWindow)
        val window = operating.singleOrNull() ?: return null
        val content = window.getJSONObject("content")
        if (observationScope(tree).none { it.getInt("window") == window.getInt("id") } ||
            content.text("state") in listOf("rootUnavailable", "sourceUnknown") ||
            content.text("packageName") != expected
        ) {
            return null
        }
        return json("field" to "packageName", "matchedText" to expected, "windowId" to window.getInt("id"))
    }

    companion object {
        fun matchText(
            node: JSONObject,
            foldedNeedle: String,
        ): NodeTextMatch {
            if (!node.getBoolean("visible")) return NodeTextMatch()
            var unknown = false
            for (field in listOf("text", "description", "stateDescription")) {
                if (field == "text" && node.getBoolean("showingHintText")) continue
                if (node.unavailable(field)) {
                    unknown = true
                } else {
                    val value = node.text(field)
                    if (value.isNotEmpty() && folded(value).contains(foldedNeedle)) return NodeTextMatch(field)
                }
            }
            return NodeTextMatch(unknown = unknown)
        }

        fun folded(value: String): String =
            UCharacter
                .foldCase(Normalizer.normalize(value, Normalizer.Form.NFKC), true)
                .codePoints()
                .toArray()
                .joinToString("") {
                    if (Character.getType(it) ==
                        Character.DASH_PUNCTUATION.toInt()
                    ) {
                        " "
                    } else {
                        String(Character.toChars(it))
                    }
                }.split(Regex("[\\s\\u001C-\\u001F]+"))
                .filter { it.isNotEmpty() }
                .joinToString(" ")
    }
}

internal fun validateWaitSelector(selector: JSONObject) {
    if (selector.length() == 0) throw Rejected("arguments", "Selector conditions require at least one field", argument = "condition")
    for (field in selector.keys()) {
        if (field !in listOf("role", "name", "text", "id") || selector.opt(field) !is String) {
            throw Rejected("arguments", "Selector fields must be role/name/text/id strings", argument = "condition")
        }
    }
    if (selector.has("role") && Role.entries.none { it.wire == selector.getString("role") }) {
        throw Rejected("arguments", "Selector role must be a supported exact role", argument = "condition")
    }
}

internal class WaitFailure(
    val result: JSONObject,
    val retryable: Boolean,
)

internal class UiWait(
    private val args: JSONObject,
) {
    private val condition = UiCondition(args)
    private var predicate: JSONObject? = null
    private val absentSamples = mutableListOf<JSONObject>()
    private var previousLimits = emptySet<String>()
    private var sampleLimitObserved = false
    private var cutoffStage: String? = null

    fun start(
        delivery: UiDelivery,
        lease: Lease,
        currentTree: JSONObject?,
        computedAtMs: Long,
    ): JSONObject {
        if (!condition.needsPublishedBaseline) return result()
        return try {
            val baseline = delivery.publishedBaseline(lease, currentTree)
            val scope = args.optJSONObject("scope") ?: JSONObject()
            predicate = condition.published(baseline, scope, computedAtMs)
            result()
        } catch (error: Rejected) {
            if (error.code !in setOf("noSnapshot", "partialBaseline", "scopeMismatch")) throw error
            outcome("wait", Outcome.NOT_SENT, message(error)).put("error", problem(error))
        }
    }

    fun observe(
        sample: UiSample,
        budget: UiBudget,
    ): JSONObject {
        if (budget.remaining() == 0L) {
            cutoffStage = "observation"
            return observationFailed(Rejected("snapshotBudget", "Condition was not observed within the request budget")).result
        }
        val tree = sample.observation
        val window =
            UiScope.absentWindow(tree)?.takeIf {
                UiScope.same(args.optJSONObject("scope") ?: JSONObject(), tree.getJSONObject("selectionScope"))
            }
        if (window != null) {
            if (condition.acceptsWindowAbsence) {
                absentSamples.add(
                    observationSource(tree).put("windowIds", JSONArray(tree.getJSONArray("windows").objects().map { it.getInt("id") })),
                )
            }
            return evaluate(tree, budget, window)
        }
        absentSamples.clear()
        if (!condition.needsPublishedBaseline) sample.requireScope()
        val result = observe(sample.observation, budget)
        val selectionFailure = sample.selectionFailure
        if (selectionFailure != null && result.getString("result") != Outcome.DONE) {
            return observationFailed(selectionFailure.rejection(tree), selectionFailure).result
        }
        return result
    }

    fun observe(
        tree: JSONObject,
        budget: UiBudget,
    ): JSONObject {
        absentSamples.clear()
        return evaluate(tree, budget)
    }

    private fun evaluate(
        tree: JSONObject,
        budget: UiBudget,
        absentWindow: Int? = null,
    ): JSONObject {
        if (budget.remaining() == 0L) {
            cutoffStage = "observation"
            return observationFailed(Rejected("snapshotBudget", "Condition was not observed within the request budget")).result
        }
        val computedAtMs = budget.currentTime()
        val evaluation =
            if (absentWindow != null && condition.acceptsWindowAbsence) {
                ConditionEvaluation(
                    absentSamples.size >= 2,
                    json(
                        "condition" to "gone",
                        "basis" to "windowAbsent",
                        "windowId" to absentWindow,
                        "sequence" to tree.getLong("sequence"),
                        "complete" to false,
                        "observations" to JSONArray(absentSamples),
                        "reason" to "Window $absentWindow is absent from the sampled window directories; node query was not started",
                    ),
                )
            } else {
                condition.evaluate(tree, computedAtMs)
            }
        predicate = evaluation.predicate
        if (!evaluation.matched && budget.remaining() == 0L) {
            cutoffStage = "evaluation"
            return observationFailed(Rejected("snapshotBudget", "Condition was not observed within the request budget")).result
        }
        val reason =
            if (absentWindow != null) {
                "Window $absentWindow is absent; it may be obscured"
            } else {
                "Condition was not met within the request budget"
            }
        val limits = observationLimits(tree)
        if (limits.isNotEmpty()) predicate?.put("limits", JSONArray(limits))
        val repeatedLimits = limits.isNotEmpty() && limits == previousLimits
        previousLimits = limits
        if (!evaluation.matched && repeatedLimits && condition.stopsOnRepeatedLimits) {
            val error =
                Rejected(limits.first(), "Two consecutive observations hit ${limits.joinToString()} before the wait condition matched")
            return result(reason = message(error)).put("error", problem(error))
        }
        return result(evaluation.matched, reason)
    }

    private fun observationLimits(tree: JSONObject): Set<String> {
        val timeLimit = tree.text("collectionCutoff") == "sampleLimit" && collectionTimeTruncated(tree)
        if (timeLimit) sampleLimitObserved = true
        return treeLimits(tree) + if (timeLimit) setOf("collectionLimit") else emptySet()
    }

    fun observationFailed(
        error: Exception,
        selectionFailure: UiScope.Failure? = null,
    ): WaitFailure {
        absentSamples.clear()
        previousLimits = emptySet()
        val retryable =
            when {
                selectionFailure != null -> true
                error is Rejected -> error.code in setOf("snapshotBudget", "timeout")
                else -> false
            }
        val result = result(reason = if (retryable) "Observation failed: ${message(error)}" else message(error))
        if (!retryable) result.put("error", problem(error))
        return WaitFailure(result, retryable)
    }

    private fun result(
        matched: Boolean = false,
        reason: String = "Condition was not met within the request budget",
    ): JSONObject =
        outcome(
            "wait",
            if (matched) Outcome.DONE else Outcome.FAILED,
            if (matched) {
                ""
            } else {
                reason +
                    if (sampleLimitObserved) {
                        "; the tree was truncated at the per-sample collection time limit" +
                            if (condition.stopsOnRepeatedLimits) {
                                "; cannot prove absence; use a positive condition"
                            } else {
                                ""
                            }
                    } else {
                        ""
                    }
            },
            JSONObject().apply {
                predicate?.let { put("predicate", copy(it)) }
                cutoffStage?.takeUnless { matched }?.let { put("cutoffStage", it) }
            },
        )
}

internal fun waitUiCondition(
    ui: UiBackend,
    run: UiRun,
): JSONObject {
    val wait = UiWait(run.args)
    var result = wait.start(ui.delivery, run.lease, ui.snapshots.tree, run.budget.currentTime())
    if (result.getJSONObject("data").has("predicate")) run.remember(result)
    if (result.getString("result") == Outcome.NOT_SENT) return result
    while (run.budget.remaining() > 0) {
        var check: UiCheck? = null
        var sampled: UiSample? = null
        var retryable = true
        result =
            try {
                sampled = ui.sample(run)
                check = sampled.check
                wait.observe(sampled, run.budget)
            } catch (error: Exception) {
                val failure = wait.observationFailed(error, sampled?.selectionFailure)
                retryable = failure.retryable
                failure.result
            }
        run.remember(result)
        if (result.getString("result") == Outcome.DONE || result.has("error") || !retryable) return result
        ui.awaitNextCheck(run, check, afterSample = true)
    }
    return result
}
