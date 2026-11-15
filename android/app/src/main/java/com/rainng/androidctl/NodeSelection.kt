package com.rainng.androidctl

import org.json.JSONObject

internal object NodeSelection {
    fun validate(args: JSONObject) {
        if ((args.opt("ref") as? String).isNullOrEmpty() || args.has("selector")) {
            throw Rejected("arguments", "select requires an explicit REF without selector flags")
        }
        for (field in listOf("start", "end")) {
            val value = args.opt(field)
            if ((value !is Int && value !is Long) || (value as Number).toLong() !in 0L..Int.MAX_VALUE.toLong()) {
                throw Rejected("arguments", "Selection endpoints must be nonnegative 32-bit UTF-16 positions")
            }
        }
    }

    fun request(args: JSONObject): JSONObject = json("start" to args.getInt("start"), "end" to args.getInt("end"), "unit" to "utf16")

    fun start(args: JSONObject): Int = minOf(args.getInt("start"), args.getInt("end"))

    fun end(args: JSONObject): Int = maxOf(args.getInt("start"), args.getInt("end"))

    fun facts(
        text: String?,
        start: Int,
        end: Int,
    ): JSONObject {
        val low = minOf(start, end)
        val high = maxOf(start, end)
        val readable = text?.takeIf { low >= 0 && high <= it.length }
        val preview =
            readable?.let {
                var previewEnd = low + minOf(high - low, SELECTION_PREVIEW_UNITS)
                if (previewEnd > low && previewEnd < high && Character.isHighSurrogate(it[previewEnd - 1])) previewEnd--
                it.substring(low, previewEnd)
            }
        return json(
            "start" to start,
            "end" to end,
            "unit" to "utf16",
            "textSource" to "accessibility node text; may include labels",
            "textLength" to text?.length,
            "selectedText" to preview,
            "selectedTextTruncated" to (readable != null && preview?.length != high - low),
        )
    }

    fun verification(
        args: JSONObject,
        actual: JSONObject,
    ): String {
        val low = minOf(actual.getInt("start"), actual.getInt("end"))
        val high = maxOf(actual.getInt("start"), actual.getInt("end"))
        if (low < 0) return "unobservable"
        return if (low == start(args) && high == end(args)) "matches" else "differs"
    }

    fun outcome(
        args: JSONObject,
        before: JSONObject,
        after: JSONObject,
        platformState: String,
    ): String =
        when {
            verification(args, after) == "matches" -> Outcome.DONE
            verification(args, after) == "unobservable" -> Outcome.UNKNOWN
            sameInterval(before, after) -> Outcome.UNKNOWN
            platformState == Outcome.UNKNOWN -> Outcome.UNKNOWN
            else -> Outcome.FAILED
        }

    private fun sameInterval(
        left: JSONObject,
        right: JSONObject,
    ): Boolean =
        minOf(left.getInt("start"), left.getInt("end")) == minOf(right.getInt("start"), right.getInt("end")) &&
            maxOf(left.getInt("start"), left.getInt("end")) == maxOf(right.getInt("start"), right.getInt("end"))
}

private const val SELECTION_PREVIEW_UNITS = 512
