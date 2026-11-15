package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

internal data class UiTarget(
    val handle: AccessibilityNodeInfo,
    val facts: JSONObject,
)

internal data class SnapshotAssembly(
    val tree: JSONObject,
    val targets: Map<String, UiTarget>,
)

internal class UiSnapshot {
    private val refs = UiRefs(randomStart())
    private var sequence = 0L
    private var targets = emptyMap<String, UiTarget>()
    private var refreshBeforeFind = false
    var observation: JSONObject? = null
        private set
    val tree: JSONObject? get() = observation?.takeIf { it.has("nodes") }

    fun assemble(collected: TreeCollector): SnapshotAssembly {
        val assembled = collected.observation
        val nodes = assembled.optJSONArray("nodes")?.objects().orEmpty()
        if (assembled.has("nodes")) UiSemantics.project(nodes)
        val usable =
            if (assembled.has("nodes")) {
                refs.replace(assembled, targets.values.map { it.facts })
            } else {
                emptyMap()
            }
        assembled.put("sequence", sequence + 1)
        coverage(nodes)
        val retained = UiTreeBudget.fit(assembled)
        val replacement =
            usable.filterValues { it.getString("ref") in retained }.entries.associate { (original, node) ->
                node.getString("ref") to UiTarget(collected.targets.getValue(original), node)
            }
        collected.targets.clear()
        return SnapshotAssembly(assembled, replacement)
    }

    fun install(
        assembled: SnapshotAssembly,
        signals: UiSignals?,
    ) {
        val nextSequence = assembled.tree.getLong("sequence")
        val windows = signals?.let { protectedWindows(assembled.tree, it.connection) }.orEmpty()
        val change = {
            targets = assembled.targets
            observation = assembled.tree
            sequence = nextSequence
            refreshBeforeFind = false
        }
        if (signals == null) change() else signals.sampleChanged(windows, change)
    }

    fun defaultBaseline(
        connection: Int,
        displayId: Int,
    ): JSONObject? =
        tree?.takeIf {
            completeTree(it) &&
                it.optInt("connection", -1) == connection &&
                it.optJSONObject("target")?.optInt("displayId", -1) == displayId &&
                it.optJSONObject("selectionScope")?.length() == 0
        }

    fun targetOrNull(ref: String): UiTarget? = targets[ref]

    fun published(tree: JSONObject) {
        refs.published(tree.getLong("sequence"), tree.getJSONArray("nodes").objects().filter { it.getBoolean("refAvailable") })
    }

    fun target(ref: String): UiTarget {
        targetOrNull(ref)?.let { return it }
        val node = tree?.getJSONArray("nodes")?.objects()?.firstOrNull { it.getString("ref") == ref }
        val reason =
            node?.let { "Ref was not usable in this observation: ${it.text("refReason")}" }
                ?: "Ref is absent from the current observation; run snapshot"
        throw Rejected("stale", reason, subject = "ref")
    }

    fun cachedObservation(): JSONObject = observation ?: throw Rejected("noSnapshot", "No current snapshot; run snapshot")

    fun read(
        args: JSONObject,
        capture: () -> JSONObject,
    ): JSONObject {
        if (args.optBoolean("cached") && args.optBoolean("find") && refreshBeforeFind) {
            args.put("cached", false)
            args.put("scope", observation?.optJSONObject("selectionScope")?.let(::copy) ?: JSONObject())
        }
        return if (args.optBoolean("cached")) cachedObservation() else capture()
    }

    fun actionFinished(
        run: UiRun,
        result: JSONObject,
    ) {
        if (run.mayHaveDispatched(result)) {
            val beforeSequence = run.beforeSequence
            val postNodes =
                run.observation
                    ?.takeIf { beforeSequence == null || it.getLong("sequence") > beforeSequence }
                    ?.optJSONArray("nodes")
                    ?.objects()
            refreshBeforeFind =
                result.getJSONObject("data").text("settle") !in listOf("changed", "unchanged") ||
                postNodes?.let { UiSemantics.loading(it) } == true
        }
    }

    fun cached(): JSONObject =
        tree ?: run {
            val issue = observation?.optJSONObject("treeProblem")
            throw Rejected(issue?.text("code") ?: "noSnapshot", issue?.text("message") ?: "No current node snapshot; run snapshot")
        }

    fun close(signals: UiSignals?) {
        refs.clear()
        clearSample(signals)
    }

    fun clearSample(signals: UiSignals?) {
        val change = {
            targets = emptyMap()
            observation = null
            refreshBeforeFind = false
        }
        if (signals == null) change() else signals.sampleChanged(emptySet(), change)
    }

    companion object {
        private val signatureFields = NodeFacts.observationFields + listOf("drawingOrder", "unavailable", "childrenIncomplete")

        // Settlement, image invalidation and endpoint change reporting share this structure-and-facts signature.
        fun signature(tree: JSONObject): String =
            sha256(
                json(
                    "directory" to ObservedChange.directory(tree),
                    "target" to tree.opt("target"),
                    "scope" to JSONArray(observationScope(tree).sortedBy { it.getInt("window") }),
                    "partial" to tree.opt("partial"),
                    "content" to contentSignature(tree),
                ).toString().toByteArray(),
            )

        fun contentSignature(
            tree: JSONObject,
            includeBounds: Boolean = true,
        ): String {
            val nodes = tree.optJSONArray("nodes")?.objects().orEmpty()
            val children = nodes.groupBy { it.text("parent") }
            val roots = children[""].orEmpty().sortedWith(compareBy<JSONObject> { it.getInt("windowId") }.thenBy { it.text("sourceId") })
            val pending = ArrayDeque(roots)
            val ordered = mutableListOf<JSONObject>()
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                ordered.add(node)
                children[node.getString("ref")].orEmpty().asReversed().forEach(pending::addFirst)
            }
            val identities = nodes.associate { it.getString("ref") to JSONArray(listOf(it.opt("windowId"), it.opt("sourceId"))) }
            val values =
                ordered.map { node ->
                    val facts =
                        JSONObject().apply {
                            for (field in signatureFields) {
                                if (includeBounds || field != "bounds") put(field, node.opt(field) ?: JSONObject.NULL)
                            }
                        }
                    JSONArray(
                        listOf(
                            identities[node.getString("ref")],
                            identities[node.text("parent")],
                            node.getJSONObject("view").opt("role"),
                            node.getJSONObject("view").opt("name"),
                            node.getJSONObject("view").opt("detail"),
                            node.opt("row"),
                            NodeEncoding.node(facts),
                        ),
                    )
                }
            return sha256(JSONArray(values).toString().toByteArray())
        }

        fun coverage(nodes: List<JSONObject>) {
            val byRef = nodes.associateBy { it.getString("ref") }
            val paths = nodes.associate { node -> node.getString("ref") to path(node, byRef) }
            val coveringCandidates =
                nodes.filter { candidate ->
                    val box = candidate.getJSONArray("bounds")
                    candidate.optBoolean("visible") &&
                        candidate.optBoolean("clickable") &&
                        box.getDouble(0) < box.getDouble(2) &&
                        box.getDouble(1) < box.getDouble(BOTTOM)
                }
            for (target in nodes.filter(UiSemantics::independent)) {
                val bounds = target.getJSONArray("bounds")
                val x = (bounds.getDouble(0) + bounds.getDouble(2)) / 2
                val y = (bounds.getDouble(1) + bounds.getDouble(BOTTOM)) / 2
                val own = paths.getValue(target.getString("ref"))
                val covering =
                    coveringCandidates.firstOrNull { candidate ->
                        val box = candidate.getJSONArray("bounds")
                        candidate.opt("windowId") == target.opt("windowId") &&
                            x >= box.getDouble(0) &&
                            x < box.getDouble(2) &&
                            y >= box.getDouble(1) &&
                            y < box.getDouble(BOTTOM) &&
                            above(own, paths.getValue(candidate.getString("ref")))
                    }
                if (covering != null) target.put("covered", covering.getString("ref"))
            }
        }

        private fun path(
            node: JSONObject,
            byRef: Map<String, JSONObject>,
        ): List<JSONObject> {
            val result = mutableListOf<JSONObject>()
            var current: JSONObject? = node
            while (current != null && result.size < MAX_PATH) {
                result.add(current)
                current = byRef[current.text("parent")]
            }
            return result.reversed()
        }

        private fun above(
            own: List<JSONObject>,
            other: List<JSONObject>,
        ): Boolean {
            var index = 0
            while (index < minOf(own.size, other.size) && own[index] === other[index]) index++
            if (index == 0 || index == own.size || index == other.size) return false
            return other[index].getInt("drawingOrder") > own[index].getInt("drawingOrder")
        }

        private const val MAX_PATH = 64
        private const val BOTTOM = 3
    }
}
