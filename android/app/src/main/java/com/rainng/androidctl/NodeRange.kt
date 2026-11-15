package com.rainng.androidctl

import org.json.JSONObject

internal object NodeRange {
    fun validate(args: JSONObject) {
        if ((args.opt("ref") as? String).isNullOrEmpty() || args.has("selector")) {
            throw Rejected("arguments", "range requires an explicit REF without selector flags")
        }
        val value = args.opt("value") as? Number
        if (value == null || !value.toDouble().isFinite() || !value.toFloat().isFinite()) {
            throw Rejected("arguments", "range value must be a JSON number convertible to a finite Android Float")
        }
    }

    fun platformValue(args: JSONObject): Float = args.getDouble("value").toFloat()

    fun facts(
        type: Int,
        min: Float,
        max: Float,
        current: Float,
    ): JSONObject = json("type" to type, "min" to floatFact(min), "max" to floatFact(max), "current" to floatFact(current))

    private fun floatFact(value: Float): Any = if (value.isFinite()) value.toDouble() else value.toString()

    private fun value(fact: Any?): Float? =
        when (fact) {
            is Number -> fact.toFloat()
            "-Infinity" -> Float.NEGATIVE_INFINITY
            "Infinity" -> Float.POSITIVE_INFINITY
            "NaN" -> Float.NaN
            else -> null
        }

    fun requireWithin(
        node: JSONObject,
        requested: Float,
    ) {
        val range =
            node.optJSONObject("rangeInfo")
                ?: throw Rejected("rangeUnavailable", "Original target has no current range information")
        val min =
            value(range.opt("min"))
                ?: throw Rejected("range", "Current range minimum is unavailable for comparison")
        val max =
            value(range.opt("max"))
                ?: throw Rejected("range", "Current range maximum is unavailable for comparison")
        if (!(requested >= min && requested <= max)) {
            throw Rejected("range", "Platform value must lie within the original target's current comparable min/max range")
        }
    }

    fun evaluate(
        args: JSONObject,
        node: JSONObject,
    ): Verification {
        val range = node.optJSONObject("rangeInfo")
        val current = range?.let { value(it.opt("current")) }?.takeIf { it.isFinite() }
        val facts =
            json(
                "afterRange" to range,
                "afterName" to UiSelector.summaryText(node.getJSONObject("view").getString("name")),
            )
        if (current == null) {
            return Verification(facts = facts.put("verificationError", "Original target has no finite current range value"))
        }
        facts.put("actualValue", current.toDouble())
        return Verification(
            if (current == platformValue(args)) VerificationState.MATCHES else VerificationState.DIFFERS,
            facts,
        )
    }
}
