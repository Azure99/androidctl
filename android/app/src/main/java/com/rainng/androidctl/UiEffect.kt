package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

/** Context about the original admitted object, independent of action/value outcomes. */
internal object UiEffect {
    fun apply(
        result: JSONObject,
        before: JSONObject,
        after: JSONObject?,
        original: JSONObject,
        args: JSONObject? = null,
    ): JSONObject {
        if (after == null || after.optLong("sequence", -1) <= before.optLong("sequence", Long.MAX_VALUE)) return result
        val effect =
            try {
                compare(before, after, original)
            } catch (error: Exception) {
                json("state" to "unknown", "reason" to "Original target context could not be read: ${message(error)}")
            }
        effect.put(
            "source",
            json(
                "beforeObservation" to observationSource(before),
                "afterObservation" to observationSource(after),
                "beforeValues" to "fresh original target",
            ),
        )
        if (args != null && ObservedChange.sourceProblem(before, after) == null) {
            addObservedTarget(effect, result, after, original, args)
        }
        return result.apply { getJSONObject("data").put("effect", effect) }
    }

    private fun addObservedTarget(
        effect: JSONObject,
        result: JSONObject,
        after: JSONObject,
        original: JSONObject,
        args: JSONObject,
    ) {
        if (!after.has("nodes") || result.text("result") != Outcome.UNKNOWN || result.text("command") != "fill") return
        focusedInput(result, after, original, args)?.let { effect.put("focusedInput", it) }
    }

    private fun focusedInput(
        result: JSONObject,
        after: JSONObject,
        original: JSONObject,
        args: JSONObject,
    ): JSONObject? {
        val data = result.getJSONObject("data")
        val fill = data.optJSONObject("fill") ?: return null
        if (fill.text("result") != Outcome.UNKNOWN ||
            !fill.getJSONObject("data").optBoolean("sent") ||
            fill.getJSONObject("data").text("verification") != "unobservable"
        ) {
            return null
        }
        if (original.optBoolean("password")) return null
        val current = matchingFocusedInput(after, original, args) ?: return null
        val observed = json("ref" to current.getString("ref"), "windowId" to current.getInt("windowId"))
        val submit = data.optJSONObject("submit") ?: return observed
        if (submit.has("error")) return observed
        if (args.optBoolean("submit") && !submit.getJSONObject("data").optBoolean("sent") && UiAction.IME.ready(current)) {
            observed.put("action", "ime")
        }
        return observed
    }

    fun compare(
        before: JSONObject,
        after: JSONObject,
        original: JSONObject,
    ): JSONObject {
        val target = json("ref" to original.getString("ref"), "windowId" to original.getInt("windowId"))

        fun unknown(reason: String) = json("state" to "unknown", "target" to target, "reason" to reason)
        ObservedChange.sourceProblem(before, after)?.let { return unknown(it) }
        val identity = UiSemantics.identity(original) ?: return unknown("Original target identity is incomplete")
        val oldNodes = before.optJSONArray("nodes")?.objects().orEmpty()
        val currentNodes = after.optJSONArray("nodes")?.objects().orEmpty()
        val previous: JSONObject =
            oldNodes.singleOrNull { sameAddress(it, original) }
                ?: return unknown("Original target is not identifiable in the before observation")
        val current: JSONObject =
            currentNodes.singleOrNull { sameAddress(it, original) }
                ?: return unknown("Original target is not identifiable in the final observation")
        if (UiSemantics.identity(previous) != identity ||
            UiSemantics.identity(current) != identity
        ) {
            return unknown("Original target identity changed or is incomplete")
        }
        val root = root(previous, oldNodes) ?: return unknown("Original root address is unavailable")
        if (root(current, currentNodes) != root) return unknown("Original root changed or is unavailable")
        return fieldDifferences(original, current, target)
    }

    private fun fieldDifferences(
        original: JSONObject,
        current: JSONObject,
        target: JSONObject,
    ): JSONObject {
        val changes = JSONObject()
        val unknown = mutableListOf<String>()
        for (field in NodeFacts.observationFields) {
            val privateText = field in textFields && (!readableText(original) || !readableText(current))
            if (privateText || !known(original, field) || !known(current, field)) {
                unknown.add(field)
            } else if (json("value" to original.opt(field)).toString() != json("value" to current.opt(field)).toString()) {
                changes.put(field, json("before" to value(original.opt(field)), "after" to value(current.opt(field))))
            }
        }
        val state =
            when {
                changes.length() > 0 -> "changed"
                unknown.isEmpty() -> "unchanged"
                else -> "unknown"
            }
        return json(
            "state" to state,
            "target" to target,
            "fields" to changes,
        ).apply {
            if (unknown.isNotEmpty()) put("unknownFields", JSONArray(unknown))
            if (changes.length() == 0) put("reason", "No difference in the comparable known fields of the original target")
        }
    }

    private fun readableText(node: JSONObject): Boolean = !node.optBoolean("password") && node.optBoolean("visible")

    private fun known(
        node: JSONObject,
        field: String,
    ): Boolean =
        node.has(field) &&
            !node.unavailable(field) &&
            (field != "actions" || node.getJSONArray("unavailable").objects().none { it.text("field").startsWith("actions[") })

    private fun sameAddress(
        first: JSONObject,
        second: JSONObject,
    ): Boolean =
        !first.isNull("sourceId") && first.opt("windowId") == second.opt("windowId") && first.opt("sourceId") == second.opt("sourceId")

    private fun root(
        node: JSONObject,
        nodes: List<JSONObject>,
    ): Pair<Int, String>? {
        val byRef = nodes.associateBy { it.getString("ref") }
        var current = node
        while (!current.isNull("parent")) {
            val parent: JSONObject = byRef[current.getString("parent")] ?: return null
            if (parent.opt("windowId") != node.opt("windowId") || UiSemantics.gapBefore(parent, current)) return null
            current = parent
        }
        if (current.isNull("sourceId")) return null
        return current.getInt("windowId") to current.getString("sourceId")
    }

    private fun value(value: Any?): Any? {
        val text =
            when (value) {
                is String -> value
                is JSONObject, is JSONArray -> value.toString()
                else -> return value
            }
        if (text.codePointCount(0, text.length) <= PREVIEW_POINTS) return value
        val end = text.offsetByCodePoints(0, PREVIEW_POINTS)
        return json(
            if (value is String) "preview" to text.substring(0, end) else "jsonPreview" to text.substring(0, end),
            "length" to text.length,
            "omitted" to text.length - end,
            "unit" to "utf16",
        )
    }

    private val textFields =
        setOf("text", "description", "stateDescription", "roleDescription", "paneTitle", "tooltipText", "chromeRole", "targetUrl", "error")
    private const val PREVIEW_POINTS = 256
}
