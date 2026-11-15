package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

/** The original object and its actual root; a new sample never selects a replacement. */
internal class ScrollContainer(
    tree: JSONObject,
    val original: JSONObject,
) {
    private val source = observationSource(tree)
    val root =
        nodeRootAddress(tree.getJSONArray("nodes").objects(), original)
            ?: throw Rejected("identityUnknown", "Original container root address is unavailable")

    init {
        if (!original.optBoolean("refAvailable") || UiSemantics.identity(original) == null) {
            throw Rejected("identityUnknown", "Original container identity is incomplete or its ref is unavailable")
        }
    }

    fun inspect(
        tree: JSONObject,
        selector: UiSelector,
    ): JSONObject = inspect(tree) { descendants, complete -> predicate(tree, selector.inSample(tree, descendants, complete)) }

    fun inspectText(
        tree: JSONObject,
        foldedNeedle: String,
    ): JSONObject =
        inspect(tree) { descendants, complete ->
            val answers = descendants.map { it to UiCondition.matchText(it, foldedNeedle) }
            val matched = answers.filter { it.second.field != null }.map { it.first }
            val unknown = answers.count { it.second.unknown }
            json(
                "condition" to "scroll-until",
                "sequence" to tree.getLong("sequence"),
                "sampleMs" to tree.getLong("finishedMs"),
                "complete" to (complete && unknown == 0),
                "matches" to matched.size,
                "unknown" to unknown,
                "refs" to JSONArray(matched.map { it.getString("ref") }),
            ).apply {
                answers.firstOrNull { it.second.field != null }?.let { (node, match) ->
                    val field = requireNotNull(match.field)
                    put("field", field)
                    put("matchedText", node.text(field))
                    put("windowId", node.getInt("windowId"))
                }
            }
        }

    private fun inspect(
        tree: JSONObject,
        match: (List<JSONObject>, Boolean) -> JSONObject,
    ): JSONObject {
        val nodes = tree.optJSONArray("nodes")?.objects().orEmpty()
        val container = currentContainer(tree, nodes)
        val children = nodes.groupBy { it.text("parent") }
        val pending = ArrayDeque(children[container.getString("ref")].orEmpty())
        val descendants = mutableListOf<JSONObject>()
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            descendants.add(node)
            pending.addAll(children[node.getString("ref")].orEmpty())
        }
        val complete = completeSubtree(tree, nodes, listOf(container) + descendants)
        return match(descendants, complete)
    }

    private fun currentContainer(
        tree: JSONObject,
        nodes: List<JSONObject>,
    ): JSONObject {
        ObservedChange.sourceProblem(source, tree)?.let { throw Rejected("changed", it, subject = "container") }
        val container: JSONObject =
            nodes.singleOrNull {
                it.opt("windowId") == original.opt("windowId") && it.opt("sourceId") == original.opt("sourceId")
            } ?: throw Rejected("changed", "Original container is absent from the current observation", subject = "container")
        UiVerification.requireOriginalIdentity(original, container)
        if (!container.optBoolean("refAvailable") || nodeRootAddress(nodes, container) != root) {
            throw Rejected("changed", "Original container ref or root is no longer comparable", subject = "container")
        }
        return container
    }

    private fun predicate(
        tree: JSONObject,
        matches: SelectorMatches,
    ): JSONObject =
        json(
            "condition" to "scroll-until",
            "sequence" to tree.getLong("sequence"),
            "sampleMs" to tree.getLong("finishedMs"),
            "complete" to matches.complete,
            "matches" to matches.matches.size,
            "refs" to JSONArray(matches.matches.map { it.getString("ref") }),
            "unknown" to matches.unknown,
        )

    fun rootJson(): JSONObject = json("windowId" to root.first, "sourceId" to root.second)

    private fun completeSubtree(
        tree: JSONObject,
        nodes: List<JSONObject>,
        subtree: List<JSONObject>,
    ): Boolean {
        if (subtree.any {
                it.opt("windowId") != root.first || it.optBoolean("childrenIncomplete") || !it.isNull("missingChildIndex")
            }
        ) {
            return false
        }
        val scope = observationScope(tree).singleOrNull { it.getInt("window") == root.first } ?: return false
        if (scope.text("state") !in listOf("full", "partial")) return false
        val byRef = nodes.associateBy { it.getString("ref") }
        val included = subtree.map { it.getString("ref") }.toSet()
        val gaps =
            tree.optJSONArray("missing")?.objects().orEmpty().filter {
                it.isNull("window") || it.getInt("window") == root.first
            }
        val owners = gaps.map { byRef[it.text("ref")] }
        if (owners.any { it == null }) return false
        val rootGaps = owners.filterNotNull().filter { it.getInt("windowId") == root.first }
        if (rootGaps.any { it.getString("ref") in included }) return false
        return scope.text("state") == "full" || rootGaps.isNotEmpty()
    }
}
