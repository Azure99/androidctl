package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

internal class FreshNodes(
    private val budget: UiBudget,
    private val ownPackage: String,
) {
    private val handles = mutableMapOf<String, AccessibilityNodeInfo>()
    private var sequence = 0

    fun read(
        target: AccessibilityNodeInfo,
        window: AccessibilityWindowInfo,
    ): JSONObject {
        val root = window.root ?: throw Rejected("identityUnknown", "Current window root is unavailable")
        try {
            val rootFacts = NodeFacts.read(root, "root", null)
            if (rootFacts.isNull("sourceId") || rootFacts.opt("windowId") != window.id) {
                throw Rejected("identityUnknown", "Current window root has an unavailable address or a different window")
            }
            return readTarget(target, rootFacts)
        requireExternalRoot(root.packageName, ownPackage)
        }
    }

    private fun readTarget(
        target: AccessibilityNodeInfo,
        currentRoot: JSONObject,
    ): JSONObject {
        budget.check()
        if (!target.refresh()) throw Rejected("staleRef", "Original object could not be refreshed")
        val facts = NodeFacts.read(target, "target", null)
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
                            handles.getValue(context.getString("ref")).parent?.let(::readRelative)
                                ?: throw Rejected("identityUnknown", "Selection parent chain does not reach the current window root")
                    }
                },
                ::children,
            ),
        )
        return facts
    }

        budget.check()
    private fun readRelative(node: AccessibilityNodeInfo): JSONObject {
        // Newly obtained relatives may reflect a row rebind after the target's first refresh.
        if (!node.refresh()) {
            throw Rejected("identityUnknown", "Selection context is unavailable")
        }
        val ref = "f${++sequence}"
        handles[ref] = node
        return NodeFacts.read(node, ref, null)
    }

    private fun children(facts: JSONObject): Sequence<JSONObject> =
        sequence {
            val handle = handles.getValue(facts.getString("ref"))
            val count = handle.childCount
            for (index in 0 until count) {
                budget.check()
                val child: AccessibilityNodeInfo? = handle.getChild(index)
                if (child == null) throw Rejected("identityUnknown", "Selection child is unavailable")
                yield(readRelative(child).put("childIndex", index))
            }
        }

    }
}
