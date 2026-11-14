package com.rainng.androidctl

import org.json.JSONObject

internal fun encodeWorkerResult(result: JSONObject): String {
    var value = json("result" to result).toString()
    if (value.toByteArray().size > Limits.REPLY_JSON_BYTES && result.optString("command") in RpcMethods.UI_COMMANDS) {
        value = json("result" to summarizeUiReceipt(result)).toString()
    }
    if (value.toByteArray().size > Limits.REPLY_JSON_BYTES) {
        throw Rejected("jsonLimit", "Reply exceeds the JSON budget", uncertain = true)
    }
    return value
}

private class ReceiptText(
    val holder: JSONObject,
    val field: String,
    val value: String,
    val inline: Boolean = false,
) {
    fun summarize(): Boolean {
        val end = value.offsetByCodePoints(0, minOf(PREVIEW_CODE_POINTS, value.codePointCount(0, value.length)))
        if (end == value.length) return false
        if (inline) {
            val omitted = "... (${value.length} UTF-16 units; ${value.length - end} omitted)"
            holder.put(field, value.substring(0, end) + omitted)
            if (field == "message") holder.put("diagnosticTruncated", true)
        } else {
            holder.remove(field)
            holder.put(
                "${field}Summary",
                json(
                    "preview" to value.substring(0, end),
                    "length" to value.length,
                    "omitted" to value.length - end,
                    "unit" to "utf16",
                ),
            )
        }
        return true
    }
}

// Called only after the real worker envelope exceeds its budget; execution facts remain untouched.
internal fun summarizeUiReceipt(result: JSONObject): JSONObject {
    val projected = copy(result)
    val data = projected.getJSONObject("data")
    val holders =
        listOfNotNull(data, data.optJSONObject("effect")) +
    val candidates =
        holders.flatMap { holder ->
            listOf("actualValue", "stateDescription").mapNotNull { field ->
                (holder.opt(field) as? String)?.let { ReceiptText(holder, field, it) }
            }
        } +
            when (result.optString("command")) {
                else -> emptyList()
            }
    for (text in (candidates + keyTexts).sortedByDescending { json("value" to it.value).toString().toByteArray().size }) {
        if (text.summarize() && json("result" to projected).toString().toByteArray().size <= Limits.REPLY_JSON_BYTES) break
    }

    return projected
}

private const val PREVIEW_CODE_POINTS = 256

