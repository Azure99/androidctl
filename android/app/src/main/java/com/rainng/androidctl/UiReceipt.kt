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
            listOf("focus", "fill", "submit").mapNotNull { data.optJSONObject(it)?.optJSONObject("data") }
    val candidates =
        holders.flatMap { holder ->
            listOf("actualValue", "stateDescription").mapNotNull { field ->
                (holder.opt(field) as? String)?.let { ReceiptText(holder, field, it) }
            }
        } +
            listOfNotNull(data.optJSONObject("predicate")).flatMap { predicate ->
                listOf("matchedText", "expected").mapNotNull { field ->
                    (predicate.opt(field) as? String)?.let { ReceiptText(predicate, field, it) }
                }
            } +
            when (result.optString("command")) {
                "scroll-until" -> scrollReceiptTexts(projected)
                "action", "reveal", "range" -> actionReceiptTexts(projected)
                else -> emptyList()
            }
    val keyTexts = holders.flatMap(::keyReceiptTexts)
    for (text in (candidates + keyTexts).sortedByDescending { json("value" to it.value).toString().toByteArray().size }) {
        if (text.summarize() && json("result" to projected).toString().toByteArray().size <= Limits.REPLY_JSON_BYTES) break
    }

    return projected
}

// These are the bounded scroll's actual new text outlets; Problem/reason types stay intact.
private fun scrollReceiptTexts(result: JSONObject): List<ReceiptText> {
    val data = result.getJSONObject("data")
    val texts = mutableListOf<ReceiptText>()
    (data.opt("contains") as? String)?.let { texts.add(ReceiptText(data, "contains", it)) }
    val step = data.optJSONObject("step")
    val problems =
        listOfNotNull(
            result.optJSONObject("error"),
            step?.optJSONObject("error"),
            step?.optJSONObject("data")?.optJSONObject("platform")?.optJSONObject("acceptedError"),
            data.optJSONObject("finalCheckUnavailable"),
        )
    for (holder in problems) {
        (holder.opt("message") as? String)?.let { texts.add(ReceiptText(holder, "message", it, inline = true)) }
    }
    (data.opt("snapshotError") as? String)?.let { texts.add(ReceiptText(data, "snapshotError", it, inline = true)) }
    return texts
}

private const val PREVIEW_CODE_POINTS = 256

private fun actionReceiptTexts(result: JSONObject): List<ReceiptText> {
    val data = result.getJSONObject("data")
    val reveal = data.optJSONObject("reveal")
    val texts = mutableListOf<ReceiptText>()
    (data.opt("verificationError") as? String)?.let { texts.add(ReceiptText(data, "verificationError", it, inline = true)) }
    for (holder in listOfNotNull(result, reveal)) {
        (holder.opt("reason") as? String)?.let { texts.add(ReceiptText(holder, "reason", it, inline = true)) }
    }
    for (holder in listOfNotNull(
        result.optJSONObject("error"),
        reveal?.optJSONObject("error"),
        data.optJSONObject("platform")?.optJSONObject("acceptedError"),
    )) {
        (holder.opt("message") as? String)?.let { texts.add(ReceiptText(holder, "message", it, inline = true)) }
    }
    return texts
}

private fun keyReceiptTexts(data: JSONObject): List<ReceiptText> {
    val keys = data.optJSONObject("keys") ?: return emptyList()
    val events =
        listOfNotNull(keys.optJSONObject("lastReturned"), keys.optJSONObject("failure")) + keys.optJSONArray("cleanup")?.objects().orEmpty()
    return events.mapNotNull { event ->
        event.optJSONObject("error")?.let { error ->
            (error.opt("message") as? String)?.let { ReceiptText(error, "message", it, inline = true) }
        }
    }
}
