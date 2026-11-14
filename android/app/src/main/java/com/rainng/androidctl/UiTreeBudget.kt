package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal object UiTreeBudget {
    fun rawBytes(facts: JSONObject): Long = encodedBytes(NodeEncoding.node(facts, includeRelations = false))

    fun fit(observation: JSONObject): Set<String> {
        var retained = observation.optJSONArray("nodes")?.objects() ?: return emptySet()
        val byRef = retained.associateBy { it.getString("ref") }
        val rootWindows = mutableMapOf<String, Int>()
        for (node in retained) {
            rootWindows[node.getString("ref")] =
                if (node.isNull("parent")) node.getInt("windowId") else rootWindows.getValue(node.getString("parent"))
        }

        while (true) {
            val count = fittingPrefix(observation, retained)
            if (count == retained.size) return retained.map { it.getString("ref") }.toSet()
            markLimit(observation)
            if (retained.isEmpty()) {
                observation.remove("nodes")
                observation.put("treeProblem", json("code" to "treeByteLimit", "message" to "Tree metadata exceeds its transfer budget"))
                return emptySet()
            }
            val prefix = count.coerceAtLeast(0)
            val omitted = retained.subList(prefix, retained.size)
            retained = retained.take(prefix)
            observation.put("nodes", JSONArray(retained))
            repair(observation, retained, omitted, byRef, rootWindows)
        }
    }

    private fun fittingPrefix(
        observation: JSONObject,
        nodes: List<JSONObject>,
    ): Int {
        // The empty array already contributes both brackets; each later node adds one comma.
        var bytes = encodedBytes(treePayload(observation).put("nodes", JSONArray()))
        if (bytes > Limits.TREE_BYTES) return -1
        for ((index, node) in nodes.withIndex()) {
            bytes += encodedBytes(NodeEncoding.node(node)) + if (index == 0) 0L else 1L
            if (bytes > Limits.TREE_BYTES) return index
        }
        return nodes.size
    }

    private fun markLimit(observation: JSONObject) {
        val missing = observation.getJSONArray("missing")
        if (missing.objects().none { it.text("reason") == "treeByteLimit" }) missing.put(json("reason" to "treeByteLimit"))
        observation.put("partial", true)
    }

    private fun repair(
        observation: JSONObject,
        retained: List<JSONObject>,
        omitted: List<JSONObject>,
        byRef: Map<String, JSONObject>,
        rootWindows: Map<String, Int>,
    ) {
        val omittedRefs = omitted.map { it.getString("ref") }.toSet()
        val retainedRefs = retained.map { it.getString("ref") }.toSet()
        val partialWindows = omittedRefs.map(rootWindows::getValue).toSet()
        for (node in omitted) {
            val parent = node.text("parent")
            if (parent in retainedRefs) {
                val facts = byRef.getValue(parent)
                facts.put("childrenIncomplete", true)
                facts.put("missingChildIndex", minOf(facts.optInt("missingChildIndex", Int.MAX_VALUE), node.getInt("childIndex")))
            }
        }
        for (root in observationScope(observation)) {
            if (root.getInt("window") in partialWindows) root.put("state", "partial")
        }
        for (window in observation.optJSONArray("windows")?.objects().orEmpty()) {
            if (window.getInt("id") in partialWindows) window.getJSONObject("content").put("state", "partial")
        }
        for (node in retained) {
            if (node.text("covered") in omittedRefs) node.remove("covered")
        }
        for (gap in observation.getJSONArray("missing").objects()) {
            val ref = gap.text("ref")
            if (ref in omittedRefs) {
                gap.remove("ref")
                gap.put("window", rootWindows.getValue(ref))
            }
        }
    }

    private fun encodedBytes(value: JSONObject): Long =
        value
            .toString()
            .toByteArray(Charsets.UTF_8)
            .size
            .toLong()
}
