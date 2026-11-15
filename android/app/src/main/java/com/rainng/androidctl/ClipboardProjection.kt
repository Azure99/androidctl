package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal object ClipboardProjection {
    fun project(
        result: JSONObject,
        clip: ClipboardClip,
        current: () -> Unit,
    ) {
        val omissions = JSONArray()
        val mimes = JSONArray()
        val items = JSONArray()
        val value =
            json(
                "label" to null,
                "mimeTypeCount" to clip.mimeTypeCount,
                "mimeTypes" to mimes,
                "itemCount" to clip.itemCount,
                "items" to items,
                "complete" to false,
                "omissions" to omissions,
            )
        result.getJSONObject("data").put("clipboard", value)
        val globalOmissions = JSONArray()
        for (field in listOf("label", "mimeTypes", "items")) globalOmissions.put(omission(field, Int.MAX_VALUE, Int.MAX_VALUE))
        val budget = ClipboardBytes(Limits.REPLY_JSON_BYTES - clipboardEnvelopeBytes(result) - bytes(globalOmissions))
        current()
        val label = clip.label()
        val labelBytes = bytes(json("label" to label)) - bytes(json("label" to null))
        if (budget.take(labelBytes)) {
            value.put("label", label ?: JSONObject.NULL)
        } else {
            value.remove("label")
            omissions.put(textOmission("label", label))
        }
        for (index in 0 until clip.mimeTypeCount) {
            current()
            val mime = clip.mimeType(index)
            if (!budget.take(bytes(JSONArray().put(mime)) - 1)) {
                omissions.put(omission("mimeTypes", index, clip.mimeTypeCount - index))
                break
            }
            mimes.put(mime)
        }
        for (index in 0 until clip.itemCount) {
            current()
            val item = projectItem(clip, index, budget, current)
            if (item == null) {
                omissions.put(omission("items", index, clip.itemCount - index))
                break
            }
            items.put(item)
        }
        val complete = omissions.length() == 0 && items.objects().all { it.getJSONArray("omissions").length() == 0 }
        value.put("complete", complete)
        if (!complete) result.put("result", Outcome.FAILED).put("reason", "Clipboard structure is incomplete; see omissions")
    }

    private fun projectItem(
        clip: ClipboardClip,
        index: Int,
        budget: ClipboardBytes,
        current: () -> Unit,
    ): JSONObject? {
        val item = json("index" to index)
        val omissions = mutableListOf<JSONObject>()
        val texts = linkedMapOf<String, String>()
        for (field in ITEM_FIELDS) {
            current()
            val text =
                try {
                    clip.field(index, field)
                } catch (error: Exception) {
                    omissions.add(json("field" to field, "reason" to "unavailable", "error" to clipboardProblem(error)))
                    continue
                }
            if (text == null) {
                item.put(field, JSONObject.NULL)
            } else {
                val omitted = textOmission(field, text)
                if (bytes(json(field to text)) - 1 <= bytes(omitted)) {
                    item.put(field, text)
                } else {
                    texts[field] = text
                    omissions.add(omitted)
                }
            }
        }
        item.put("omissions", JSONArray(omissions))
        if (!budget.take(bytes(item) + if (index == 0) 0 else 1)) return null
        for ((field, text) in texts) {
            val omitted = omissions.first { it.getString("field") == field }
            val remaining = omissions.filterNot { it === omitted }
            val size = bytes(json(field to text)) - 1 + bytes(JSONArray(remaining)) - bytes(JSONArray(omissions))
            if (budget.take(size)) {
                item.put(field, text)
                omissions.remove(omitted)
                item.put("omissions", JSONArray(omissions))
            }
        }
        return item
    }

    private class ClipboardBytes(
        private var available: Int,
    ) {
        fun take(count: Int): Boolean {
            if (count > available) return false
            available -= count
            return true
        }
    }

    private fun textOmission(
        field: String,
        text: String?,
    ): JSONObject =
        json(
            "field" to field,
            "present" to (text != null),
            "length" to text?.length,
            "unit" to "utf16",
            "reason" to "jsonBudget",
        )

    private fun omission(
        field: String,
        from: Int,
        count: Int,
    ): JSONObject =
        json(
            "field" to field,
            "from" to from,
            "count" to count,
            "reason" to "jsonBudget",
        )

    private fun bytes(value: Any): Int = value.toString().toByteArray().size

    private fun clipboardEnvelopeBytes(result: JSONObject): Int {
        val reserve = copy(result)
        val worst = "\u0000".repeat(DIAGNOSTIC_UNITS)
        val issue = json("code" to worst, "message" to worst, "diagnosticTruncated" to true)
        reserve.put("reason", worst).put("error", issue)
        reserve.getJSONObject("data").put("dispatchStarted", true)
        reserve.getJSONObject("data").getJSONObject("read").put("error", issue)
        return bytes(json("result" to reserve))
    }

    private val ITEM_FIELDS = listOf("text", "htmlText", "uri", "intent")
}

internal fun clipboardDiagnostic(value: String): String {
    val end = minOf(value.length, DIAGNOSTIC_UNITS)
    val safeEnd = if (end < value.length && end > 0 && value[end - 1].isHighSurrogate()) end - 1 else end
    return value.substring(0, safeEnd)
}

internal fun clipboardProblem(error: Exception): JSONObject =
    problem(error).apply {
        for (field in listOf("code", "message")) {
            val original = getString(field)
            put(field, clipboardDiagnostic(original))
            if (original.length > DIAGNOSTIC_UNITS) put("diagnosticTruncated", true)
        }
    }

private const val DIAGNOSTIC_UNITS = 256
