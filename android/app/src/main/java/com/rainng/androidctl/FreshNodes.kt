package com.rainng.androidctl

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

internal class FreshNodes(
    private val budget: UiBudget,
    private val ownPackage: String,
    private val until: Long,
) {
    private val handles = mutableMapOf<String, AccessibilityNodeInfo>()
    private var sequence = 0
    private val windowBounds = Rect()

    fun read(
        target: AccessibilityNodeInfo,
        window: AccessibilityWindowInfo,
        expectedRoot: Pair<Int, String>? = null,
    ): JSONObject {
        budget.check(until)
        window.getBoundsInScreen(windowBounds)
        val root = window.root ?: throw Rejected("rootUnavailable", "Current window root is unavailable")
        requireExternalRoot(root.packageName, ownPackage)
        val rootFacts = NodeFacts.read(root, "root", null, windowBounds)
        if (rootFacts.isNull("sourceId") || rootFacts.opt("windowId") != window.id) {
            throw Rejected("identityUnknown", "Current window root has an unavailable address or a different window")
        }
        if (expectedRoot != null && (window.id to rootFacts.getString("sourceId")) != expectedRoot) {
            throw Rejected("changed", "Original container window root changed", subject = "container")
        }
        return readTarget(target, rootFacts)
    }

    private fun readTarget(
        target: AccessibilityNodeInfo,
        currentRoot: JSONObject,
    ): JSONObject {
        budget.check(until)
        if (!target.refresh()) throw Rejected("stale", "Original object could not be refreshed", subject = "ref")
        val facts = NodeFacts.read(target, "target", null, windowBounds)
        handles["target"] = target
        facts.put("view", UiSemantics.selection(facts, ::children, nameOnly = true).view)
        facts.put(
            "row",
            UiSemantics.row(
                facts,
                { context ->
                    when {
                        context.isNull("sourceId") || context.opt("windowId") != currentRoot.opt("windowId") ->
                            throw Rejected("identityUnknown", "Selection parent chain has an unavailable address or a different window")
                        context.text("sourceId") == currentRoot.text("sourceId") -> null
                        else -> {
                            budget.check(until)
                            handles.getValue(context.getString("ref")).parent?.let(::readRelative)
                                ?: throw Rejected("identityUnknown", "Selection parent chain does not reach the current window root")
                        }
                    }
                },
                ::children,
            ),
        )
        return facts
    }

    private fun readRelative(node: AccessibilityNodeInfo): JSONObject {
        budget.check(until)
        // Newly obtained relatives may reflect a row rebind after the target's first refresh.
        if (!node.refresh()) {
            throw Rejected("identityUnknown", "Selection context is unavailable")
        }
        val ref = "f${++sequence}"
        handles[ref] = node
        return NodeFacts.read(node, ref, null, windowBounds)
    }

    private fun children(facts: JSONObject): Sequence<JSONObject> =
        sequence {
            val handle = handles.getValue(facts.getString("ref"))
            val count = handle.childCount
            for (index in 0 until count) {
                budget.check(until)
                val child: AccessibilityNodeInfo? = handle.getChild(index)
                if (child == null) throw Rejected("identityUnknown", "Selection child is unavailable")
                yield(readRelative(child).put("childIndex", index))
            }
        }
}

internal fun nodeRootAddress(
    nodes: List<JSONObject>,
    target: JSONObject,
): Pair<Int, String>? {
    val byRef = nodes.associateBy { it.getString("ref") }
    var current = target
    while (!current.isNull("parent")) {
        val parent: JSONObject = byRef[current.getString("parent")] ?: return null
        if (parent.opt("windowId") != target.opt("windowId")) return null
        current = parent
    }
    if (current.isNull("sourceId")) return null
    return current.getInt("windowId") to current.getString("sourceId")
}
