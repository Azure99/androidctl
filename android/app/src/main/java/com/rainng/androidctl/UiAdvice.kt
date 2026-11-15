package com.rainng.androidctl

import org.json.JSONObject

internal data class RowSelection(
    val row: JSONObject,
    val verificationControl: JSONObject,
)

internal object UiAdvice {
    fun visibilityAdvice(
        target: JSONObject,
        tree: JSONObject? = null,
    ): String {
        if (target.getBoolean("visible")) return ""
        return if (NodeActions.SHOW_ON_SCREEN in NodeActions.ids(target)) {
            "; reveal it with androidctl reveal ${target.getString("ref")}, then retry"
        } else {
            scrollAncestorAdvice(tree, target)
        }
    }

    fun revealUnavailableAdvice(
        target: JSONObject,
        tree: JSONObject?,
    ): String =
        "This target does not advertise reveal" +
            (if (UiAction.CLICK.ready(target)) "; click it with androidctl click ${target.getString("ref")}" else "") +
            scrollAncestorAdvice(tree, target)

    fun clickAncestorAdvice(
        tree: JSONObject?,
        target: JSONObject,
    ): String {
        val ancestor =
            tree?.let { sample ->
                nearestAncestor(sample, target) {
                    it.optBoolean("refAvailable") && UiAction.CLICK.platformId in NodeActions.ids(it)
                }
            } ?: return ""
        val ref = ancestor.getString("ref")
        return "; nearest ancestor advertising click is $ref; inspect it before choosing androidctl click $ref"
    }

    private fun scrollAncestorAdvice(
        tree: JSONObject?,
        target: JSONObject,
    ): String {
        val ancestor =
            tree?.let {
                nearestAncestor(it, target) { node ->
                    node.optBoolean("refAvailable") &&
                        NodeActions.ids(node).any { id ->
                            val name = UiSemantics.actionName(id)
                            name.startsWith("scroll-") || name.startsWith("page-")
                        }
                }
            }
        return if (ancestor != null) {
            "; nearest scrollable ancestor is ${ancestor.getString("ref")}; scroll it in an advertised direction before retrying"
        } else {
            "; run androidctl snapshot to find a visible container, then scroll it before retrying"
        }
    }

    private fun nearestAncestor(
        tree: JSONObject,
        target: JSONObject,
        accepts: (JSONObject) -> Boolean,
    ): JSONObject? {
        val byRef: Map<String, JSONObject> = tree.getJSONArray("nodes").objects().associateBy { it.getString("ref") }
        var current: JSONObject? = byRef[target.getString("ref")]
        while (current != null) {
            current = byRef[current.text("parent")]
            if (current != null && accepts(current)) return current
        }
        return null
    }

    fun directionAdvice(
        action: UiAction,
        target: JSONObject?,
    ): String {
        if (!action.isScroll) return ""
        if (target == null) return "; current scroll directions: unknown"
        val available =
            NodeActions
                .ids(target)
                .map(UiSemantics::actionName)
                .filter { it.startsWith("scroll-") || it.startsWith("page-") }
                .map { it.removePrefix("scroll-") }
        return buildString {
            append("; current scroll directions: ${available.joinToString(", ").ifEmpty { "none" }}")
            for (direction in available) append("; use androidctl scroll ${target.getString("ref")} $direction")
        }
    }

    fun checkAdvice(
        tree: JSONObject,
        target: JSONObject,
        action: UiAction,
    ) {
        if (action == UiAction.UNCHECK && UiSemantics.roleComplete(target) && UiSemantics.role(target) == Role.RADIO) {
            requireUncheckedRadio(target)
        }
        if (!action.changesChecked || action.ready(target)) return
        val suggestion = rowSuggestion(tree, target, action) ?: return
        val row = suggestion.row
        val check = suggestion.verificationControl
        if (check.getString("checked") == if (action == UiAction.CHECK) "true" else "false") {
            throw Rejected(
                "valueAlreadyMatches",
                "The row's checkable already matches; do not click the row" +
                    if (check.optBoolean("refAvailable")) ". Use control ${check.getString("ref")} directly" else "",
            )
        }
        throw Rejected(
            "explicitRowClick",
            "The checkable has no click action; check/uncheck can use row ${row.getString("ref")} and verify its unique checkable",
        )
    }

    fun suggestedRow(
        tree: JSONObject,
        target: JSONObject,
        action: UiAction,
    ): RowSelection? = rowSuggestion(tree, target, action)?.takeIf { it.verificationControl.optBoolean("refAvailable") }

    private fun rowSuggestion(
        tree: JSONObject,
        target: JSONObject,
        action: UiAction,
    ): RowSelection? {
        if (!action.changesChecked || action.ready(target)) return null
        val nodes = tree.getJSONArray("nodes").objects()
        val row = collectionRow(target, nodes.associateBy { it.getString("ref") }) ?: return null
        val check = rowCheckable(row, nodes) ?: return null
        return if (row.optBoolean("refAvailable") && UiAction.CLICK.ready(row)) {
            RowSelection(row, check)
        } else {
            null
        }
    }

    fun requireUncheckedRadio(node: JSONObject) {
        val state =
            when (node.text("checked")) {
                "false" -> return
                "true" -> "selected"
                "mixed" -> "mixed"
                else -> "unknown"
            }
        throw Rejected("radioUncheck", "Radio state is $state; it cannot be unchecked directly; explicitly choose another option")
    }

    private fun rowCheckable(
        row: JSONObject,
        nodes: List<JSONObject>,
    ): JSONObject? {
        val members = rowMembers(row, nodes) ?: return null
        return members.filter { it.optBoolean("checkable") }.singleOrNull()?.takeIf(::rowControlReady)
    }

    fun rowControlReady(check: JSONObject): Boolean = rowControlNotReadyReason(check) == null

    fun rowControlNotReadyReason(check: JSONObject): String? =
        when {
            !check.getBoolean("checkable") -> "control is not checkable"
            !check.getBoolean("visible") -> "control is not visible"
            !check.getBoolean("enabled") -> "control is disabled"
            check.text("checked") !in listOf("false", "true", "mixed") -> "checked state is not false, true, or mixed"
            UiAction.CLICK.platformId in NodeActions.ids(check) -> "control now exposes the click action"
            else -> null
        }

    private fun rowMembers(
        row: JSONObject,
        nodes: List<JSONObject>,
    ): List<JSONObject>? {
        val children = nodes.groupBy { it.text("parent") }
        val members = mutableListOf<JSONObject>()
        val pending = java.util.ArrayDeque(listOf(row))
        while (pending.isNotEmpty()) {
            val member = pending.removeFirst()
            val nested = !member.isNull("collectionItemInfo") || !member.isNull("collectionInfo")
            if (member !== row && nested) continue
            if (member.optBoolean("childrenIncomplete")) return null
            if (member.getBoolean("visible")) members.add(member)
            pending.addAll(children[member.getString("ref")].orEmpty())
        }
        return members
    }

    private fun collectionRow(
        node: JSONObject,
        byRef: Map<String, JSONObject>,
    ): JSONObject? {
        var current: JSONObject? = node
        while (current != null) {
            val parent = byRef[current.text("parent")]
            val item = !current.isNull("collectionItemInfo")
            if (item || (parent != null && !parent.isNull("collectionInfo"))) return current
            current = parent
        }
        return null
    }
}
