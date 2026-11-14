package com.rainng.androidctl

import org.json.JSONObject

internal fun nodeCollectionLimit(
    nodes: Int,
    withinTime: Boolean,
): String? =
    when {
        nodes >= Limits.NODES -> "nodeLimit"
        !withinTime -> "collectionLimit"
        else -> null
    }

internal class CollectedChildren(
    private val count: Int,
) {
    private var attempted = 0
    private var unavailable = 0
    private var firstMissing: Int? = null

    fun <T : Any> read(
        canRead: () -> Boolean,
        child: (Int) -> T?,
        accept: (T, Int) -> Unit,
    ) {
        while (attempted < count && canRead()) {
            val value = child(attempted)
            if (value == null) {
                unavailable++
                if (firstMissing == null) firstMissing = attempted
            } else {
                accept(value, attempted)
            }
            attempted++
        }
    }

    fun gap(
        facts: JSONObject,
        reason: String?,
        issue: JSONObject?,
    ): JSONObject? {
        val incomplete = unavailable > 0 || attempted < count
        facts.put("childrenIncomplete", incomplete)
        if (!incomplete) return null
        val index = firstMissing ?: attempted
        facts.put("missingChildIndex", minOf(index, facts.optInt("missingChildIndex", Int.MAX_VALUE)))
        return json(
            "ref" to facts.getString("ref"),
            "reason" to (reason ?: "nodeUnavailable"),
            "unavailableChildren" to unavailable,
            "unreadChildren" to count - attempted,
        ).also { if (issue != null) it.put("problem", issue) }
    }
}
