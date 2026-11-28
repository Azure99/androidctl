package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

/** The selection strategy shared by collection, original-target admission and published baselines. */
internal object UiScope {
    private val fields = listOf("window", "package", "windows", "allWindows")

    sealed interface Selection

    data class Selected(
        val windowIds: List<Int>,
    ) : Selection

    enum class Failure(
        val code: String,
        val message: String,
    ) : Selection {
        WORK_DISPLAY_EMPTY(
            code = "workDisplayEmpty",
            message = "No app is open on the work display.",
        ),
        NO_OPERATING_WINDOW(
            code = "scopeUnknown",
            message = "One task window is required; no window on the target display is active or focused.",
        ),
        MULTIPLE_OPERATING_WINDOWS(
            code = "scopeUnknown",
            message = "One task window is required; more than one window on the target display is active or focused.",
        ),
        PACKAGE_SOURCE_UNKNOWN(
            code = "scopeUnknown",
            message = "One complete task window is required; an App window's package on the target display is unavailable.",
        ),
        REQUESTED_SCOPE_MISMATCH(
            code = "scopeMismatch",
            message = "The requested window or package does not match exactly one App window on the target display.",
        ),
        REQUESTED_WINDOW_ABSENT(
            code = "scopeMismatch",
            message = "The requested window is not in the target display's current window list.",
        ),
        ;

        fun rejection(observation: JSONObject): Rejected {
            if (this != REQUESTED_WINDOW_ABSENT) return Rejected(code, message)
            val windowId = requestedWindow(observation) ?: return Rejected(code, message)
            return Rejected(code, "Requested window $windowId is not in the target display's current window list.")
        }

        fun recordInObservation(observation: JSONObject) {
            // The category stays with this sample for waiting and absence; public failures use treeProblem.
            observation.put("selectionFailure", name).put("treeProblem", problem(rejection(observation)))
        }
    }

    fun failure(observation: JSONObject): Failure? {
        val category = observation.text("selectionFailure")
        return if (category.isEmpty()) null else Failure.valueOf(category)
    }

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
        if (failure(observation) != Failure.REQUESTED_WINDOW_ABSENT || observation.has("windowsProblem")) return null
        return requestedWindow(observation)
    }

    fun requestedWindow(observation: JSONObject): Int? {
        val scope = observation.optJSONObject("selectionScope") ?: return null
        return if (scope.length() == 1 && scope.has("window")) scope.getInt("window") else null
    }

    fun operatingWindow(window: JSONObject): Boolean =
        window.text("type") != "inputMethod" &&
            window.optBoolean(if (window.getInt("displayId") == 0) "active" else "focused")

    fun select(
        scope: JSONObject,
        directory: List<JSONObject>,
        workDisplayId: Int? = null,
        workDisplayTasks: List<LiveTaskFact>? = null,
    ): Selection {
        val ordered = directory.sortedWith(compareByDescending<JSONObject> { it.getInt("layer") }.thenBy { it.getInt("id") })
        if (scope.has("allWindows")) return Selected(ordered.map { it.getInt("id") })
        if (scope.has("windows")) {
            val requested = ids(scope).toSet()
            val present = ordered.map { it.getInt("id") }.filter { it in requested }
            return Selected(present + (requested - present.toSet()).sorted())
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
        if (unknownSource) return Failure.PACKAGE_SOURCE_UNKNOWN
        if (matches.size == 1) return Selected(listOf(matches.single().getInt("id")))
        if (scope.has("window") && matches.isEmpty()) return Failure.REQUESTED_WINDOW_ABSENT
        if (scope.has("window") || scope.has("package")) return Failure.REQUESTED_SCOPE_MISMATCH
        if (matches.isNotEmpty()) return Failure.MULTIPLE_OPERATING_WINDOWS
        return failureWithoutOperatingWindow(
            directory = ordered,
            workDisplayId = workDisplayId,
            workDisplayTasks = workDisplayTasks,
        )
    }

    private fun failureWithoutOperatingWindow(
        directory: List<JSONObject>,
        workDisplayId: Int?,
        workDisplayTasks: List<LiveTaskFact>?,
    ): Failure {
        if (directory.any { it.text("type") != "inputMethod" }) return Failure.NO_OPERATING_WINDOW
        if (workDisplayId == null || workDisplayTasks == null) return Failure.NO_OPERATING_WINDOW
        if (workDisplayTasks.any { it.displayId == workDisplayId }) return Failure.NO_OPERATING_WINDOW
        return Failure.WORK_DISPLAY_EMPTY
    }
}
