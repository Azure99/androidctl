package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal object ObservedChange {
    fun sameDirectoryIgnoringBounds(
        before: JSONObject,
        after: JSONObject,
    ): Boolean {
        val previous = directory(before) ?: return false
        val current = directory(after) ?: return false
        for (entries in listOf(previous, current)) {
            if (entries.objects().any { !completeDirectoryFields(it) }) return false
            entries.objects().forEach { it.remove("bounds") }
        }
        return previous.toString() == current.toString()
    }

    fun compare(
        before: JSONObject?,
        after: JSONObject?,
    ): JSONObject {
        if (before == null && after == null) return unknown("No before or post-action observation")
        if (before == null) return unknown("No before observation for change comparison")
        if (after == null) return unknown("No post-action observation")
        return compareFacts(facts(before), facts(after)) {
            UiSnapshot.contentSignature(before) == UiSnapshot.contentSignature(after)
        }
    }

    fun comparePublished(
        baseline: JSONObject,
        current: JSONObject,
    ): JSONObject =
        compareFacts(baseline, facts(current)) {
            baseline.getString("contentSignature") == UiSnapshot.contentSignature(current)
        }

    fun sourceProblem(
        before: JSONObject,
        after: JSONObject,
    ): String? {
        if (before.isNull("connection") || before.opt("connection") != after.opt("connection")) return "Connection changed or unknown"
        val target = before.optJSONObject("target") ?: return "Target changed or unknown"
        if (target.length() == 0 || !equal(target, after.opt("target"))) return "Target changed or unknown"
        return null
    }

    /** The published baseline keeps comparison facts, never old nodes or handles. */
    fun facts(tree: JSONObject): JSONObject =
        json(
            "connection" to tree.opt("connection"),
            "target" to tree.opt("target"),
            "selectionScope" to tree.opt("selectionScope"),
            "scope" to tree.opt("scope"),
            "directory" to directory(tree),
            "roots" to rootAddresses(tree),
            "complete" to completeTree(tree),
        )

    fun directory(tree: JSONObject): JSONArray? =
        tree.optJSONArray("windows")?.objects()?.sortedBy { it.getInt("id") }?.let { windows ->
            JSONArray(
                windows.map { window ->
                    JSONObject().apply {
                        put("id", window.getInt("id"))
                        for (field in directoryFields) {
                            if (knownDirectoryField(window, field) && (field != "title" || !window.optBoolean("titleTruncated"))) {
                                val value = window.get(field)
                                put(
                                    field,
                                    when (field) {
                                        "title" -> if (value == JSONObject.NULL) value else sha256(value.toString().toByteArray())
                                        "bounds" -> JSONArray(value.toString())
                                        else -> value
                                    },
                                )
                            }
                        }
                    }
                },
            )
        }

    private fun compareFacts(
        before: JSONObject,
        after: JSONObject,
        sameContent: () -> Boolean,
    ): JSONObject {
        sourceProblem(before, after)?.let { return unknown(it) }
        val windows = compareDirectory(before.optJSONArray("directory"), after.optJSONArray("directory"))
        val selection = compareSelection(before, after)
        val content =
            when {
                !before.optBoolean("complete") || !after.optBoolean("complete") -> unknown("Node observation incomplete")
                selection.text("state") != "unchanged" -> unknown("Actual roots differ or are unknown")
                before.isNull("roots") || after.isNull("roots") || !equal(before.opt("roots"), after.opt("roots")) ->
                    unknown("Root addresses differ or are unknown")
                else ->
                    json(
                        "state" to
                            if (sameContent()) "unchanged" else "changed",
                    )
            }
        val dimensions = listOf(windows, selection, content)
        val state =
            when {
                dimensions.any { it.text("state") == "changed" } -> "changed"
                dimensions.all { it.text("state") == "unchanged" } -> "unchanged"
                else -> "unknown"
            }
        return json("state" to state, "windows" to windows, "selection" to selection, "content" to content)
    }

    private fun compareDirectory(
        before: JSONArray?,
        after: JSONArray?,
    ): JSONObject {
        if (before == null || after == null) return unknown("Current directory unavailable")
        val old = before.objects().associateBy { it.getInt("id") }
        val current = after.objects().associateBy { it.getInt("id") }
        val appeared = current.keys - old.keys
        val disappeared = old.keys - current.keys
        val changed = mutableSetOf<String>()
        var incomplete = false
        for (id in old.keys.intersect(current.keys)) {
            val previous = old.getValue(id)
            val now = current.getValue(id)
            changed.addAll(changedDirectoryFields(previous, now))
            if (!completeDirectoryFields(previous) || !completeDirectoryFields(now)) incomplete = true
        }
        return directoryResult(appeared, disappeared, changed, incomplete)
    }

    private fun directoryResult(
        appeared: Set<Int>,
        disappeared: Set<Int>,
        changed: Set<String>,
        incomplete: Boolean,
    ): JSONObject {
        val state =
            when {
                appeared.isNotEmpty() || disappeared.isNotEmpty() || changed.isNotEmpty() -> "changed"
                incomplete -> "unknown"
                else -> "unchanged"
            }
        return json("state" to state).apply {
            if (appeared.isNotEmpty()) put("appeared", appeared.size)
            if (disappeared.isNotEmpty()) put("disappeared", disappeared.size)
            if (changed.isNotEmpty()) put("fields", JSONArray(changed.sorted()))
            if (incomplete) put("reason", "Some directory fields are unknown")
        }
    }

    private fun changedDirectoryFields(
        before: JSONObject,
        after: JSONObject,
    ): List<String> =
        directoryFields.filter { field ->
            knownDirectoryField(before, field) && knownDirectoryField(after, field) && !equal(before.get(field), after.get(field))
        }

    private fun completeDirectoryFields(window: JSONObject): Boolean = directoryFields.all { knownDirectoryField(window, it) }

    private fun knownDirectoryField(
        window: JSONObject,
        field: String,
    ): Boolean = window.has(field) && (field == "title" || !window.isNull(field))

    private fun compareSelection(
        before: JSONObject,
        after: JSONObject,
    ): JSONObject {
        val old: JSONArray = selectedRoots(before) ?: return unknown("Before root selection is unavailable")
        val current: JSONArray = selectedRoots(after) ?: return unknown("Current root selection is unavailable")
        val changedAddress = !before.isNull("roots") && !after.isNull("roots") && !equal(before.get("roots"), after.get("roots"))
        if (equal(old, current) && !changedAddress) return json("state" to "unchanged")
        val oldPolicy: JSONObject = before.optJSONObject("selectionScope") ?: return unknown("Before selection policy unavailable")
        val currentPolicy: JSONObject = after.optJSONObject("selectionScope") ?: return unknown("Current selection policy unavailable")
        val samePolicy = UiScope.same(oldPolicy, currentPolicy)
        return json(
            "state" to if (samePolicy) "changed" else "unknown",
            "reason" to if (samePolicy) "Actual root selection changed" else "Caller selected a different scope",
            "before" to scopeSummary(old.objects()),
            "after" to scopeSummary(current.objects()),
        )
    }

    private fun selectedRoots(facts: JSONObject): JSONArray? {
        val scope: List<JSONObject> = facts.optJSONArray("scope")?.objects()?.takeIf { it.isNotEmpty() } ?: return null
        val directory: Set<Int> =
            facts
                .optJSONArray("directory")
                ?.objects()
                ?.map { it.getInt("id") }
                ?.toSet() ?: return null
        if (scope.any {
                it.getInt("window") !in directory ||
                    it.isNull("package") ||
                    it.text("state") !in listOf("full", "partial", "protected")
            }
        ) {
            return null
        }
        return JSONArray(
            scope.sortedBy { it.getInt("window") }.map { json("window" to it.getInt("window"), "package" to it.get("package")) },
        )
    }

    private fun scopeSummary(scope: List<JSONObject>): JSONObject =
        json("count" to scope.size, "windows" to JSONArray(scope.take(SCOPE_PREVIEW).map { it.getInt("window") })).apply {
            if (scope.size > SCOPE_PREVIEW) put("omitted", scope.size - SCOPE_PREVIEW)
        }

    private fun rootAddresses(tree: JSONObject): JSONArray? {
        val roots = tree.optJSONArray("nodes")?.objects()?.filter { it.isNull("parent") } ?: return null
        if (roots.isEmpty() || roots.any { it.isNull("sourceId") }) return null
        return JSONArray(roots.sortedBy { it.getInt("windowId") }.map { JSONArray(listOf(it.getInt("windowId"), it.get("sourceId"))) })
    }

    private fun unknown(reason: String): JSONObject = json("state" to "unknown", "reason" to reason)

    private fun equal(
        first: Any?,
        second: Any?,
    ): Boolean = json("value" to first).toString() == json("value" to second).toString()

    private val directoryFields = listOf("displayId", "type", "layer", "active", "focused", "bounds", "title")
    private const val SCOPE_PREVIEW = 5
}

internal fun windowAbsent(
    requested: Int?,
    before: JSONObject?,
    sent: Boolean,
    connection: Int,
    ids: List<Int>,
): Boolean {
    val wasPresent = before?.optJSONArray("windows")?.objects()?.any { it.optInt("id", -1) == requested } == true
    return sent && requested != null && wasPresent && before.optInt("connection", -1) == connection && requested !in ids
}
