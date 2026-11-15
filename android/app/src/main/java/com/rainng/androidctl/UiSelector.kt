package com.rainng.androidctl

import org.json.JSONObject

internal class SelectorMatches(
    val matches: List<JSONObject>,
    val targets: List<JSONObject>,
    val unknown: Int,
    val complete: Boolean,
)

internal class UiSelector(
    selector: JSONObject,
) {
    private val fields =
        selector.keys().asSequence().associate { field ->
            if (field !in
                listOf("role", "name", "id", "text")
            ) {
                throw Rejected("arguments", "Unknown selector field: $field", argument = "selector")
            }
            field to forms(selector.getString(field))
        }

    fun inSample(tree: JSONObject): SelectorMatches {
        val nodes = tree.optJSONArray("nodes")?.objects().orEmpty()
        return inSample(tree, nodes, completeTree(tree))
    }

    fun inSelectionSample(tree: JSONObject): SelectorMatches =
        inSample(tree, tree.optJSONArray("nodes")?.objects().orEmpty(), selectionComplete(tree))

    fun inSample(
        tree: JSONObject,
        nodes: List<JSONObject>,
        complete: Boolean,
    ): SelectorMatches {
        val byRef =
            tree
                .optJSONArray("nodes")
                ?.objects()
                .orEmpty()
                .associateBy { it.getString("ref") }
        val included = nodes.map { it.getString("ref") }.toSet()
        val answers = nodes.map { it to matches(it) }
        val matched = answers.filter { it.second == true }.map { it.first }
        val targetRefs = matched.map { it.getJSONObject("view").text("selectionTarget").ifEmpty { it.getString("ref") } }.distinct()
        val unknown = answers.count { it.second == null }
        val targets = targetRefs.map(byRef::getValue).filter { it.getString("ref") in included }
        return SelectorMatches(matched, targets, unknown, complete && unknown == 0)
    }

    fun matches(node: JSONObject): Boolean? {
        if (!node.getBoolean("visible")) return false
        val answers =
            fields.map { (field, expected) -> matchField(node, field, expected) }
        return if (false in answers) {
            false
        } else if (null in answers) {
            null
        } else {
            true
        }
    }

    private fun matchField(
        node: JSONObject,
        field: String,
        expected: Set<String>,
    ): Boolean? {
        val (known, actual) =
            when (field) {
                "role" -> UiSemantics.roleComplete(node) to node.getJSONObject("view").text(field)
                "name" -> node.getJSONObject("view").getBoolean("nameComplete") to node.getJSONObject("view").text(field)
                "id" -> !node.unavailable("resourceId") to node.text("resourceId")
                else -> !node.unavailable("text") to node.text("text")
            }
        return if (!known) null else expected.any { actual == it || (field == "id" && ":id/" !in it && actual.endsWith(":id/$it")) }
    }

    companion object {
        private const val MAX_CANDIDATES = 5
        private const val SUMMARY_CHARS = 256
        private const val HEX = 16
        private val xmlCharacters = Regex("[\\x{9}\\x{A}\\x{D}\\x{20}-\\x{D7FF}\\x{E000}-\\x{FFFD}\\x{10000}-\\x{10FFFF}]")
        private val entity = Regex("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")

        fun selectionComplete(tree: JSONObject): Boolean {
            if (completeTree(tree)) return true
            val limits = treeLimits(tree)
            val nodes = tree.optJSONArray("nodes")?.objects() ?: return false
            val scope = observationScope(tree)
            if (limits.isEmpty() || scope.isEmpty() || scope.any { it.text("state") !in listOf("full", "partial") }) return false
            val rootWindows = nodes.filter { it.isNull("parent") }.map { it.getInt("windowId") }.toSet()
            if (scope.any { it.getInt("window") !in rootWindows }) return false
            val visibleChildrenMissing =
                nodes.any { node ->
                    val childrenMissing = node.optBoolean("childrenIncomplete") || !node.isNull("missingChildIndex")
                    node.getBoolean("visible") && childrenMissing
                }
            if (visibleChildrenMissing) return false
            val problems = listOfNotNull(tree.optJSONObject("treeProblem")) + scope.mapNotNull { it.optJSONObject("problem") }
            if (problems.any { it.text("code") !in limits }) return false
            return selectionGapsComplete(tree, nodes, limits)
        }

        private fun selectionGapsComplete(
            tree: JSONObject,
            nodes: List<JSONObject>,
            limits: Set<String>,
        ): Boolean {
            val byRef = nodes.associateBy { it.getString("ref") }
            return tree.optJSONArray("missing")?.objects().orEmpty().all { gap ->
                val owner = byRef[gap.text("ref")]
                val reason = gap.text("reason")
                (reason in limits || (reason.isEmpty() && owner != null)) &&
                    gap.optJSONObject("problem")?.text("code").let { it == null || it in limits } &&
                    owner?.getBoolean("visible") != true
            }
        }

        fun ambiguity(
            targets: List<JSONObject>,
            incomplete: Boolean,
        ): String =
            buildString {
                append("${targets.size} targets match; use a ref or narrower scope")
                for (node in targets.take(MAX_CANDIDATES)) {
                    val view = node.getJSONObject("view")
                    val ref =
                        if (node.optBoolean("refAvailable")) {
                            "ref=${node.getString("ref") }"
                        } else {
                            "ref-unavailable=${summary(node.text("refReason"))}"
                        }
                    append("\ncandidate $ref role=${summary(view.text("role"))} name=${summary(view.text("name"))}")
                    append(" id=${summary(node.text("resourceId"))} window=${node.opt("windowId")}")
                    append(rowSummary(node.getJSONObject("row")))
                }
                if (targets.size > MAX_CANDIDATES) append("\n${targets.size - MAX_CANDIDATES} candidates omitted; inspect snapshot")
                if (incomplete) append("\nObservation or selector fields incomplete; additional matches may be missing")
            }

        private fun rowSummary(row: JSONObject): String =
            buildString {
                if (!row.getBoolean("complete")) {
                    append(" row-unavailable")
                } else {
                    row.text("label").takeIf { it.isNotEmpty() }?.let { append(" row=${summary(it)}") }
                    row.optJSONObject("nearest")?.let { position ->
                        for (axis in listOf("row", "column")) {
                            if (!position.isNull(axis) && position.getInt(axis) >= 0) append(" ${axis}Index=${position.getInt(axis)}")
                        }
                    }
                }
            }

        private fun summary(value: String): String = JSONObject.quote(summaryText(value))

        fun summaryText(value: String): String =
            if (value.length > SUMMARY_CHARS) {
                value.take(SUMMARY_CHARS) + "... (${value.length - SUMMARY_CHARS} chars omitted)"
            } else {
                value
            }

        fun forms(value: String): Set<String> =
            setOf(
                value,
                entity.replace(value) { match ->
                    when (match.value) {
                        "&amp;" -> "&"
                        "&lt;" -> "<"
                        "&gt;" -> ">"
                        "&quot;" -> "\""
                        "&apos;" -> "'"
                        else -> {
                            val content = match.value.removePrefix("&#").removeSuffix(";")
                            val code = if (content.startsWith("x")) content.drop(1).toIntOrNull(HEX) else content.toIntOrNull()
                            code
                                ?.takeIf(Character::isValidCodePoint)
                                ?.let { String(Character.toChars(it)) }
                                ?.takeIf(xmlCharacters::matches) ?: match.value
                        }
                    }
                },
            )
    }
}
