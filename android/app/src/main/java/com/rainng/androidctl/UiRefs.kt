package com.rainng.androidctl

import org.json.JSONObject
import java.security.SecureRandom
import java.util.ArrayDeque

@Suppress("MagicNumber")
internal fun randomStart(): Long = 100_000_000L + SecureRandom().nextInt(900_000_000)

internal class UiRefs(
    initial: Long = 1L,
) {
    private var next = initial

    private data class PublishedSample(
        val sequence: Long,
        val refs: Map<SelectionIdentity, String>,
    )

    private val recent = ArrayDeque<PublishedSample>()

    fun published(
        sequence: Long,
        nodes: Collection<JSONObject>,
    ) {
        if (recent.peekLast()?.sequence == sequence) return
        recent.addLast(
            PublishedSample(sequence, nodes.mapNotNull { node -> UiSemantics.identity(node)?.let { it to node.getString("ref") } }.toMap()),
        )
        if (recent.size > RECENT_SAMPLES) recent.removeFirst()
    }

    fun clear() = recent.clear()

    @Suppress("CyclomaticComplexMethod") // Ref retention requires complete identities and unique sources without clipped expansion.
    fun replace(
        raw: JSONObject,
        current: Collection<JSONObject> = emptyList(),
    ): Map<String, JSONObject> {
        val nodes = raw.getJSONArray("nodes").objects()
        val old =
            buildMap {
                recent.forEach { putAll(it.refs) }
                current.forEach { node -> UiSemantics.identity(node)?.let { put(it, node.getString("ref")) } }
            }
        val clipped = raw.getJSONArray("missing").objects().any { it.text("reason") == "repeatedSource" }
        val addresses = nodes.groupingBy { it.opt("windowId") to it.opt("sourceId") }.eachCount()

        fun unique(node: JSONObject) = !clipped && addresses[node.opt("windowId") to node.opt("sourceId")] == 1
        val aliases =
            nodes.associate { node ->
                val key = UiSemantics.identity(node)
                val retained = if (key != null && unique(node)) old[key] else null
                node.getString("ref") to (retained ?: "e${next++}")
            }
        val usable = linkedMapOf<String, JSONObject>()
        for (node in nodes) {
            val original = node.getString("ref")
            val key = UiSemantics.identity(node)
            node.put("ref", aliases.getValue(original))
            if (!node.isNull("parent")) node.put("parent", aliases[node.getString("parent")])
            val view = node.getJSONObject("view")
            if (!view.isNull("selectionTarget")) view.put("selectionTarget", aliases[view.getString("selectionTarget")])
            val available = key != null && unique(node)
            node.put("refAvailable", available)
            node.put(
                "refReason",
                when {
                    available -> JSONObject.NULL
                    clipped -> "Repeated source expansion was stopped; uniqueness is unknown"
                    key == null -> "Selection identity is incomplete"
                    else -> "Selection identity is not unique"
                },
            )
            if (available) usable[original] = node
        }
        raw
            .getJSONArray("missing")
            .objects()
            .filter { it.has("ref") }
            .forEach { it.put("ref", aliases[it.getString("ref")]) }
        return usable
    }

    companion object {
        private const val RECENT_SAMPLES = 3
    }
}
