package com.rainng.androidctl

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.PriorityQueue

@Suppress("DEPRECATION")
internal class TreeCollector(
    private val sampled: List<AccessibilityWindowInfo>,
    private val scope: JSONObject,
    private val budget: UiBudget,
    private val ownPackage: String,
    val deadline: CollectionDeadline,
    private val collection: CollectionNodes,
    directory: JSONObject,
    private val workDisplayTasks: List<LiveTaskFact>? = null,
) {
    val observation: JSONObject = directory.put("treeRequested", true).put("selectionScope", copy(scope))
    val targets = LinkedHashMap<String, AccessibilityNodeInfo>()
    private val nodes = mutableListOf<CollectedNode>()
    private val missing = JSONArray()
    private val expanded = mutableSetOf<Pair<Int, String>>()

    private class Root(
        val entry: JSONObject,
        val content: JSONObject?,
        val bounds: Rect?,
    ) {
        fun state(
            value: String,
            issue: JSONObject? = null,
        ) {
            entry.put("state", value)
            content?.put("state", value)
            if (issue != null) {
                entry.put("problem", issue)
                content?.put("problem", issue)
            }
        }

        fun partial() = state("partial")
    }

    private data class Pending(
        val node: AccessibilityNodeInfo,
        val root: Root,
        val parentIndex: Int?,
        val childIndex: Int,
        val depth: Int,
        val hidden: Boolean,
        val order: Int,
    )

    private data class CollectedNode(
        val facts: JSONObject,
        val parentIndex: Int?,
    )

    private val queue = PriorityQueue(compareBy<Pending> { it.hidden }.thenBy { it.depth }.thenBy { it.order })
    private var order = 0
    private var bytes = 0L
    private var discovered = 0
    private var stopReason: String? = null

    fun collect(): JSONObject =
        try {
            collectObservation()
        } finally {
            collection.close()
            sampled.forEach { it.recycle() }
        }

    private fun collectObservation(): JSONObject {
        budget.check()
        val visible = sampled.sortedWith(compareByDescending<AccessibilityWindowInfo> { it.layer }.thenBy { it.id })
        val windows = observation.getJSONArray("windows").objects().associateBy { it.getInt("id") }
        val roots = mutableListOf<Root>()
        try {
            checkTime()
            val cached = mutableMapOf<Int, AccessibilityNodeInfo?>()
            val selected = readPackageSourcesAndSelectWindows(visible, windows, cached)
            roots.addAll(
                selected.map { id ->
                    Root(
                        json("window" to id, "state" to "notRead", "package" to JSONObject.NULL),
                        windows[id]?.getJSONObject("content"),
                        visible.singleOrNull { it.id == id }?.let { window -> Rect().also(window::getBoundsInScreen) },
                    )
                },
            )
            observation.put("scope", JSONArray(roots.map { it.entry }))
            val byId = visible.associateBy { it.id }
            for (root in roots) readSelectedRoot(root, byId[root.entry.getInt("window")], cached)
            while (queue.isNotEmpty()) {
                collection.checkFailure()
                stopReason = nodeCollectionLimit(nodes.size, withinTime())
                if (stopReason != null || !addNode()) break
            }
        } catch (error: Exception) {
            val issue = problem(error)
            observation.put("treeProblem", issue)
            roots.filter { it.entry.text("state") == "notRead" }.forEach { it.state("failed", issue) }
        } finally {
            collection.finish()?.let { error ->
                val issue = problem(error)
                observation.remove("selectionFailure")
                observation.put("treeProblem", issue)
                roots.filter { it.entry.text("state") == "notRead" }.forEach { it.state("failed", issue) }
                if (missing.objects().none { it.optJSONObject("problem")?.text("code") == error.code }) {
                    missing.put(json("reason" to error.code, "problem" to issue))
                }
            }
        }
        return finishObservation(roots)
    }

    private fun readSelectedRoot(
        root: Root,
        window: AccessibilityWindowInfo?,
        cached: Map<Int, AccessibilityNodeInfo?>,
    ) {
        val id = root.entry.getInt("window")
        if (window == null) {
            root.state(
                "failed",
                json(
                    "code" to "windowUnavailable",
                    "message" to "Requested window $id is absent from the current directory",
                ),
            )
            return
        }
        checkTime()
        val content = requireNotNull(root.content)
        val node = if (cached.containsKey(id)) cached[id] else readRoot(window, content)
        root.entry.put("package", content.opt("packageName") ?: JSONObject.NULL)
        root.state(content.text("state"), content.optJSONObject("problem"))
        if (node != null && content.text("state") == "notRead") {
            checkTime()
            try {
                enqueue(node, root, null, 0, 0)
                root.state("full")
            } catch (error: Exception) {
                root.state("failed", problem(error))
            }
        }
    }

    private fun finishObservation(roots: List<Root>): JSONObject {
        stopReason?.let { missing.put(json("reason" to it)) }
        if (queue.isNotEmpty()) {
            queue.forEach {
                it.root.partial()
                markMissing(it.parentIndex, it.childIndex)
            }
        }
        queue.clear()
        if (nodes.isNotEmpty()) {
            val partial = observation.has("treeProblem") || missing.length() > 0 || roots.any { it.entry.text("state") != "full" }
            observation.put("nodes", structureOrder()).put("missing", missing).put("partial", partial)
        } else if (!observation.has("treeProblem")) {
            val failed = roots.firstOrNull { it.entry.text("state") != "full" }
            observation.put(
                "treeProblem",
                failed?.entry?.optJSONObject("problem")
                    ?: stopReason?.let {
                        json("code" to it, "message" to "Snapshot collection limit exhausted before any node facts could be retained")
                    }
                    ?: json(
                        "code" to (failed?.entry?.text("state") ?: "rootUnavailable"),
                        "message" to "Selected window roots could not be read",
                    ),
            )
        }
        nodes.clear()
        return observation.put("finishedMs", budget.currentTime())
    }

    private fun enqueue(
        node: AccessibilityNodeInfo,
        root: Root,
        parentIndex: Int?,
        index: Int,
        depth: Int,
    ) {
        val hidden = !NodeFacts.visible(node.isVisibleToUser, Rect().also(node::getBoundsInScreen), requireNotNull(root.bounds))
        queue.add(Pending(node, root, parentIndex, index, depth, hidden, order++))
    }

    private fun markMissing(
        parentIndex: Int?,
        index: Int,
    ) {
        if (parentIndex == null) return
        val facts = nodes[parentIndex].facts
        facts.put("childrenIncomplete", true)
        facts.put("missingChildIndex", minOf(index, facts.optInt("missingChildIndex", Int.MAX_VALUE)))
    }

    private fun structureOrder(): JSONArray {
        val children = nodes.withIndex().groupBy { it.value.parentIndex }
        val rootOrder = observationScope(observation).mapIndexed { index, root -> root.getInt("window") to index }.toMap()
        val pending = ArrayDeque(children[null].orEmpty().sortedBy { rootOrder[it.value.facts.getInt("windowId")] })
        val result = JSONArray()
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            result.put(node.value.facts)
            children[node.index]
                .orEmpty()
                .sortedBy { it.value.facts.getInt("childIndex") }
                .asReversed()
                .forEach(pending::addFirst)
        }
        return result
    }

    private fun readPackageSourcesAndSelectWindows(
        windows: List<AccessibilityWindowInfo>,
        facts: Map<Int, JSONObject>,
        roots: MutableMap<Int, AccessibilityNodeInfo?>,
    ): List<Int> {
        if (scope.has("package")) {
            for (window in windows) {
                checkTime()
                roots[window.id] = readRoot(window, facts.getValue(window.id).getJSONObject("content"))
            }
        }
        val selection =
            UiScope.select(
                scope,
                facts.values.toList(),
                workDisplayId = observation.optJSONObject("target")?.getInt("displayId"),
                workDisplayTasks = workDisplayTasks,
            )
        return when (selection) {
            is UiScope.Selected -> selection.windowIds
            is UiScope.Failure -> {
                selection.recordInObservation(observation)
                throw selection.rejection(observation)
            }
        }
    }

    private fun readRoot(
        window: AccessibilityWindowInfo,
        content: JSONObject,
    ): AccessibilityNodeInfo? {
        if (discovered >= Limits.NODES) {
            content.put("state", "notRead").put(
                "problem",
                json(
                    "code" to "nodeLimit",
                    "message" to "Node discovery limit exhausted before this root",
                ),
            )
            return null
        }
        discovered++
        return try {
            val root = budget.readWindowRoot { window.root }
            val name = root?.packageName?.toString()
            content.put("packageName", name ?: JSONObject.NULL)
            content.put(
                "state",
                when {
                    root == null -> "rootUnavailable"
                    name.isNullOrEmpty() -> "sourceUnknown"
                    name == ownPackage -> "protected"
                    else -> "notRead"
                },
            )
            root
        } catch (error: Exception) {
            content.put("state", "failed").put("problem", problem(error))
            null
        }
    }

    private fun addNode(): Boolean {
        val pending = queue.remove()
        val node = pending.node
        val parentIndex = pending.parentIndex
        val childIndex = pending.childIndex
        val index = nodes.size
        val ref = "n$index"
        val facts: JSONObject =
            try {
                NodeFacts.read(node, ref, parentIndex?.let { "n$it" }, requireNotNull(pending.root.bounds)).put("childIndex", childIndex)
            } catch (error: Exception) {
                pending.root.state("partial", problem(error))
                markMissing(parentIndex, childIndex)
                missing.put(
                    json("window" to pending.root.entry.getInt("window"), "reason" to "nodeUnavailable", "problem" to problem(error)),
                )
                return true
            }
        if (!withinTime()) {
            stopReason = "collectionLimit"
            pending.root.partial()
            markMissing(parentIndex, childIndex)
            return false
        }
        bytes += UiTreeBudget.rawBytes(facts)
        if (bytes > Limits.TREE_BYTES) {
            stopReason = "treeByteLimit"
            pending.root.partial()
            markMissing(parentIndex, childIndex)
            return false
        }
        nodes.add(CollectedNode(facts, parentIndex))
        targets[ref] = node
        try {
            addChildren(pending, facts, index)
        } catch (error: Exception) {
            pending.root.state("partial", problem(error))
            if (!facts.optBoolean("childrenIncomplete")) {
                facts.put("childrenIncomplete", true)
                missing.put(json("ref" to ref, "reason" to "collectionFailed", "problem" to problem(error)))
            }
            throw error
        }
        return true
    }

    private fun addChildren(
        pending: Pending,
        facts: JSONObject,
        parentIndex: Int,
    ) {
        val node = pending.node
        val count = node.childCount
        val addressKnown = !facts.isNull("sourceId")
        if (
            count > 0 &&
            addressKnown &&
            !expanded.add(facts.getInt("windowId") to facts.getString("sourceId"))
        ) {
            facts.put("childrenIncomplete", true).put("missingChildIndex", 0)
            pending.root.partial()
            missing.put(json("ref" to facts.getString("ref"), "reason" to "repeatedSource", "unreadChildren" to count))
            return
        }
        val children = CollectedChildren(count)
        var reason: String? = null
        var issue: JSONObject? = null
        try {
            children.read(
                canRead = {
                    collection.checkFailure()
                    reason = nodeCollectionLimit(discovered, withinTime())
                    if (reason == null) discovered++
                    reason == null
                },
                child = { index -> collection.child(node, index) },
                accept = { child, index -> enqueue(child, pending.root, parentIndex, index, pending.depth + 1) },
            )
        } catch (error: LocalCollectionDeadline) {
            reason = "collectionLimit"
            issue = error.replyNotice?.let { json("code" to "collectionLimit", "message" to it) }
        } catch (error: Exception) {
            issue = problem(error)
            reason = if (issue.text("code") == "collectionProtocol") "collectionProtocol" else "collectionFailed"
            throw error
        } finally {
            children.gap(facts, reason, issue)?.let { gap ->
                pending.root.partial()
                missing.put(gap)
            }
        }
    }

    private fun withinTime() = budget.currentTime() < deadline.until

    private fun checkTime() {
        budget.check()
        if (!withinTime()) throw Rejected("snapshotBudget", "Snapshot collection budget exhausted")
    }
}
