package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

/** The selection strategy shared by collection, original-target admission and published baselines. */
internal object UiScope {
    private val fields = listOf("window", "package", "windows", "allWindows")

    fun normalize(scope: JSONObject): JSONObject {
        if (fields.count(scope::has) > 1) {
            throw Rejected("arguments", "Use only one of window, package, windows or allWindows", argument = "scope")
        }
        if (scope.has("allWindows") && scope.opt("allWindows") != true) {
            throw Rejected("arguments", "allWindows must be true", argument = "scope")
        }
        if (!scope.has("windows")) return scope
        val values =
            scope.optJSONArray("windows")
                ?: throw Rejected("arguments", "windows must be a nonempty array of platform integer IDs", argument = "scope")
        if (values.length() == 0) throw Rejected("arguments", "windows must contain at least one window ID", argument = "scope")
        val ids =
            (0 until values.length()).map { index ->
                val value = values.get(index)
                if ((value !is Int && value !is Long) || (value as Number).toLong() !in Int.MIN_VALUE..Int.MAX_VALUE) {
                    throw Rejected("arguments", "windows must contain platform integer IDs", argument = "scope")
                }
                value.toInt()
            }
        return copy(scope).put("windows", JSONArray(ids.distinct().sorted()))
    }

    fun explicit(scope: JSONObject): Boolean = scope.has("window") || scope.has("windows") || scope.has("allWindows")

    fun contains(
        scope: JSONObject,
        window: Int,
    ): Boolean =
        when {
            scope.has("window") -> scope.getInt("window") == window
            scope.has("windows") -> ids(scope).contains(window)
            else -> true
        }

    fun ids(scope: JSONObject): List<Int> = scope.getJSONArray("windows").let { values -> (0 until values.length()).map(values::getInt) }

    fun same(
        first: JSONObject,
        second: JSONObject,
    ): Boolean = fields.all { field -> first.opt(field)?.toString() == second.opt(field)?.toString() }

    fun absentWindow(observation: JSONObject): Int? {
        val selection = observation.optJSONObject("selectionScope") ?: return null
        if (selection.length() != 1 || !selection.has("window")) return null
        if (!observation.optBoolean("treeRequested") || observation.has("nodes") || observationScope(observation).isNotEmpty()) return null
        if (observation.has("windowsProblem") || observation.optJSONObject("treeProblem")?.text("code") != "scopeUnknown") {
            return null
        }
        val directory = observation.optJSONArray("windows") ?: return null
        val window = selection.getInt("window")
        return window.takeIf { directory.objects().none { it.getInt("id") == window } }
    }

    fun operatingWindow(window: JSONObject): Boolean =
        window.text("type") != "inputMethod" &&
            window.optBoolean(if (window.getInt("displayId") == 0) "active" else "focused")

    fun selected(
        scope: JSONObject,
        directory: List<JSONObject>,
    ): List<Int> {
        val ordered = directory.sortedWith(compareByDescending<JSONObject> { it.getInt("layer") }.thenBy { it.getInt("id") })
        if (scope.has("allWindows")) return ordered.map { it.getInt("id") }
        if (scope.has("windows")) {
            val requested = ids(scope).toSet()
            val present = ordered.map { it.getInt("id") }.filter { it in requested }
            return present + (requested - present.toSet()).sorted()
        }
        val matches =
            ordered.filter { window ->
                when {
                    scope.has("window") -> window.getInt("id") == scope.getInt("window")
                    scope.has("package") -> window.getJSONObject("content").text("packageName") == scope.getString("package")
                    else -> operatingWindow(window)
                }
            }
        val unknownSource = scope.has("package") && ordered.any { it.getJSONObject("content").isNull("packageName") }
        if (matches.size != 1 || unknownSource) {
            val choices = ordered.filter { it.text("type") == "application" }.joinToString("; ") { "snapshot --window ${it.getInt("id")}" }
            throw Rejected(
                "scopeUnknown",
                "One complete task window is required; " +
                    if (choices.isEmpty()) {
                        "no App window on the target display yet; run snapshot when it appears"
                    } else {
                        "inspect a listed window: $choices"
                    },
            )
        }
        return listOf(matches.single().getInt("id"))
    }
}
