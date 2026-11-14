package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.InflaterInputStream

class UiTreeBudgetTest {
    @Test fun aWholeSelectedRootLostToByteFitCannotEstablishSelectorUniqueness() {
        val first = paddingNodes()
        first[1].put("text", "Needle").put("clickable", true)
        val second = facts("second", "Needle", window = 2).put("clickable", true).put("tooltipText", "x".repeat(Limits.TEXT_BYTES))
        val observation = observation(first + second, listOf(1, 2))
        project(observation)
        val selector = UiSelector(json("name" to "Needle"))
        assertEquals(2, selector.inSelectionSample(observation).targets.size)
        padPayloadTo(observation, Limits.TREE_BYTES - 1024L, included = first)

        UiTreeBudget.fit(observation)

        val retained = observation.getJSONArray("nodes").objects()
        assertEquals(first, retained)
        assertFalse(retained.any { it.optBoolean("childrenIncomplete") })
        assertRootStates(observation, listOf("full", "partial"))
        assertTrue(observation.getJSONArray("missing").objects().any { it.text("reason") == "treeByteLimit" && !it.has("ref") })
        val selection = selector.inSelectionSample(observation)
        assertEquals(1, selection.targets.size)
        assertFalse(selection.complete)
    }

    @Test fun rawLowerBoundUsesActualUtf8AndExcludesOnlyReplacedRelations() {
        val facts = facts("raw", "中文\"\n\\🙂", "parent", 3).put("tooltipText", "\u0001".repeat(Limits.TEXT_BYTES))
        val original = facts.toString()
        val withoutRelations =
            copy(facts).apply {
                remove("ref")
                remove("parent")
            }
        assertEquals(encodedBytes(NodeEncoding.node(withoutRelations)), UiTreeBudget.rawBytes(facts))
        assertEquals(original, facts.toString())
        val bytes = UiTreeBudget.rawBytes(facts)
        facts.put("ref", "e999999999999").put("parent", "e1000000000000")
        assertEquals(bytes, UiTreeBudget.rawBytes(facts))
        UiSemantics.project(listOf(facts.put("parent", JSONObject.NULL)))
        assertTrue(bytes < encodedBytes(facts))
    }

    @Test fun exactLimitKeepsAllFactsAndOneMoreByteRequiresAPartialPrefix() {
        val nodes = paddingNodes()
        val observation = observation(nodes)
        project(observation)
        padPayloadTo(observation, Limits.TREE_BYTES.toLong())
        assertEquals(Limits.TREE_BYTES.toLong(), measuredPayloadBytes(observation))
        val originalArray = observation.getJSONArray("nodes")
        val refs = nodes.map { it.getString("ref") }.toSet()

        assertEquals(refs, UiTreeBudget.fit(observation))
        assertSame(originalArray, observation.getJSONArray("nodes"))
        assertTrue(completeTree(observation))
        assertEquals(0, observation.getJSONArray("missing").length())
        assertEquals(measuredPayloadBytes(observation), encodedBytes(NodeEncoding.tree(treePayload(observation))))

        val lastPadding = nodes.last { it.text("tooltipText").length < Limits.TEXT_BYTES }
        lastPadding.put("tooltipText", lastPadding.text("tooltipText") + "x")
        assertEquals(Limits.TREE_BYTES + 1L, measuredPayloadBytes(observation))
        val retained = UiTreeBudget.fit(observation)
        assertTrue(retained.isNotEmpty())
        assertTrue(retained.size < refs.size)
        assertPartial(observation)
        assertBounded(observation)
        assertRelations(observation)
    }

    @Test fun denseSevenThousandNodeForestKeepsOnlyItsFinalRefsAndActualRootGaps() {
        val nodes =
            mutableListOf(
                facts("first", "First root"),
                facts("first-child", "First child", "first"),
                facts("second", "Second root", window = 2),
                facts("branch", "Branch", "second", window = 2).put("childrenIncomplete", true).put("missingChildIndex", 100),
                facts("target", "Target", "branch", window = 2).put("clickable", true),
                facts("deep", "Deep child", "target", window = 2),
            )
        for (index in 0 until 6991) {
            val childIndex = if (index >= 99) index + 2 else index + 1
            nodes.add(facts("dense-$index", "Value $index " + "x".repeat(600), "branch", childIndex, if (index > 6000) 999 else 2))
        }
        val overlay = facts("overlay", "Overlay", "branch", 6993, 2).put("clickable", true).put("drawingOrder", 10000)
        // The duplicate is after the cut, but its address already makes the retained target ambiguous.
        overlay.put("sourceId", "target")
        nodes.add(overlay)
        nodes.add(facts("third", "Third root", window = 3))
        nodes.add(facts("third-child", "Third child", "third", window = 3))
        assertEquals(7000, nodes.size)
        assertTrue(nodes.sumOf(UiTreeBudget::rawBytes) < Limits.TREE_BYTES)
        val observation = observation(nodes, listOf(1, 2, 3))
        val issue = json("code" to "nodeFailed", "message" to "A child was unavailable")
        val omittedGap = json("ref" to "dense-6990", "reason" to "collectionFailed", "problem" to issue, "unreadChildren" to 2)
        observation
            .put("partial", true)
            .getJSONArray("missing")
            .put(json("ref" to "branch", "unavailableChildren" to 1, "unreadChildren" to 0))
            .put(omittedGap)
        observationScope(observation)[1].put("state", "partial").put("problem", issue)
        observation
            .getJSONArray("windows")
            .getJSONObject(1)
            .getJSONObject("content")
            .put("state", "partial")
            .put("problem", issue)
        val usable = project(observation, UiRefs(999_999_998L))
        val target = nodes[4]
        val targetRef = target.getString("ref")
        assertEquals(overlay.getString("ref"), target.getString("covered"))
        assertFalse(target.getBoolean("refAvailable"))
        assertFalse(usable.values.any { it === target })
        assertEquals("e1000000000", nodes[2].getString("ref"))

        val retained = UiTreeBudget.fit(observation)
        val finalNodes = observation.getJSONArray("nodes").objects()
        val finalUsable = usable.filterValues { it.getString("ref") in retained }
        assertEquals(nodes.take(finalNodes.size), finalNodes)
        assertEquals(finalNodes.map { it.getString("ref") }.toSet(), retained)
        assertTrue(retained.contains(targetRef))
        assertFalse(retained.contains(overlay.getString("ref")))
        assertFalse(finalUsable.values.any { it === target })
        assertFalse(target.getBoolean("refAvailable"))
        assertFalse(target.has("covered"))
        assertFalse(nodes[2].getBoolean("childrenIncomplete"))
        assertFalse(target.getBoolean("childrenIncomplete"))
        assertTrue(nodes[3].getBoolean("childrenIncomplete"))
        assertEquals(100, nodes[3].getInt("missingChildIndex"))
        assertRootStates(observation, listOf("full", "partial", "partial"))
        assertEquals("fixture", observationScope(observation)[1].getString("package"))
        assertSame(issue, observationScope(observation)[1].getJSONObject("problem"))
        assertSame(
            issue,
            observation
                .getJSONArray("windows")
                .getJSONObject(1)
                .getJSONObject("content")
                .getJSONObject("problem"),
        )
        assertFalse(omittedGap.has("ref"))
        assertEquals(2, omittedGap.getInt("window"))
        assertSame(issue, omittedGap.getJSONObject("problem"))
        assertEquals(2, omittedGap.getInt("unreadChildren"))
        assertPartial(observation)
        assertRelations(observation)
        assertBounded(observation)
        val delivered = Publication(observation).decoded("tree")
        assertEquals(
            retained,
            delivered
                .getJSONArray("nodes")
                .objects()
                .map { it.getString("ref") }
                .toSet(),
        )
        assertEquals(structure(NodeEncoding.tree(treePayload(observation))), structure(delivered))
    }

    @Test fun anOmittedReadLabelDoesNotEraseTheRetainedNameOrRowIdentity() {
        val nodes = paddingNodes().toMutableList()
        val item =
            facts("item", parent = "root", childIndex = nodes.size)
                .put("clickable", true)
                .put("className", "android.widget.Button")
                .put("collectionItemInfo", itemPosition(4))
        val label = facts("label", "L".repeat(Limits.TEXT_BYTES), "item")
        nodes.add(item)
        nodes.add(label)
        val observation = observation(nodes)
        val usable = project(observation)
        val identity = UiSemantics.identity(item)
        val itemRef = item.getString("ref")
        assertTrue(identity != null)
        assertEquals(label.getString("text"), item.getJSONObject("view").getString("name"))
        assertEquals(label.getString("text"), item.getJSONObject("row").getString("label"))
        padPayloadTo(observation, Limits.TREE_BYTES - 1024L, nodes.dropLast(1))

        val retained = UiTreeBudget.fit(observation)
        assertTrue(itemRef in retained)
        assertFalse(label.getString("ref") in retained)
        assertEquals(identity, UiSemantics.identity(item))
        assertTrue(item.getJSONObject("view").getBoolean("nameComplete"))
        assertTrue(item.getJSONObject("row").getBoolean("complete"))
        assertTrue(item.getBoolean("childrenIncomplete"))
        assertEquals(0, item.getInt("missingChildIndex"))
        assertTrue(usable.filterValues { it.getString("ref") in retained }.values.any { it === item })
        assertFalse(UiSelector(json("name" to identity!!.name)).inSample(observation).complete)
        val gone = UiCondition(json("gone" to true, "selector" to json("text" to "Absent")))
        assertFalse(gone.evaluate(observation, computedAtMs = 30L).matched)
        assertPartial(observation)
        assertRelations(observation)
        assertBounded(observation)
    }

    @Test fun aLabelUnreadBeforeProjectionCannotSupplyARetainedIdentity() {
        val item =
            facts("item", parent = "root")
                .put("className", "android.widget.Button")
                .put("clickable", true)
                .put("collectionItemInfo", itemPosition(4))
                .put("childrenIncomplete", true)
                .put("missingChildIndex", 0)
        val observation = observation(listOf(facts("root"), item))
        observation.put("partial", true).getJSONArray("missing").put(json("ref" to "item", "unreadChildren" to 1))
        observationScope(observation).single().put("state", "partial")
        observation
            .getJSONArray("windows")
            .getJSONObject(0)
            .getJSONObject("content")
            .put("state", "partial")
        val usable = project(observation)
        val retained = UiTreeBudget.fit(observation)
        assertTrue(item.getString("ref") in retained)
        assertFalse(item.getJSONObject("view").getBoolean("nameComplete"))
        assertFalse(item.getJSONObject("row").getBoolean("complete"))
        assertTrue(UiSemantics.identity(item) == null)
        assertFalse(item.getBoolean("refAvailable"))
        assertFalse(usable.values.any { it === item })
    }

    @Test fun sharedLegalRowLabelIsBoundedWithoutEncodingTheHugeProjectedSuffix() {
        val text = "行".repeat(Limits.TEXT_BYTES / 3) + "x"
        assertEquals(Limits.TEXT_BYTES, text.toByteArray(Charsets.UTF_8).size)
        val nodes =
            mutableListOf(
                facts("root").put("collectionInfo", json("rows" to 1, "columns" to 1, "hierarchical" to false, "selectionMode" to 0)),
                facts("row", text, "root").put("collectionItemInfo", itemPosition(0)),
            )
        for (index in 0 until 4000) nodes.add(facts("descendant-$index", parent = "row", childIndex = index))
        assertTrue(nodes.sumOf(UiTreeBudget::rawBytes) < Limits.TREE_BYTES)
        val observation = observation(nodes)
        val repeated = json("ref" to nodes.last().getString("ref"), "reason" to "repeatedSource", "unreadChildren" to 7)
        observation.getJSONArray("missing").put(repeated)
        val usable = project(observation)
        assertTrue(usable.isEmpty())
        assertSame(text, nodes.last().getJSONObject("row").getString("label"))
        val retainedIdentity = UiSemantics.identity(nodes[2])

        // No complete pre-cut payload is serialized: row.label alone expands to more than 250 MiB.
        val retained = UiTreeBudget.fit(observation)
        assertTrue(retained.isNotEmpty())
        assertTrue(retained.size < nodes.size)
        assertEquals(retainedIdentity, UiSemantics.identity(nodes[2]))
        assertFalse(nodes[2].getBoolean("refAvailable"))
        assertTrue(nodes[2].getJSONObject("row").getBoolean("complete"))
        assertFalse(repeated.has("ref"))
        assertEquals(1, repeated.getInt("window"))
        assertEquals(7, repeated.getInt("unreadChildren"))
        assertEquals("repeatedSource", repeated.getString("reason"))
        assertPartial(observation)
        assertRelations(observation)
        assertBounded(observation)
    }

    @Test fun irreducibleMetadataFailsOnlyTheTreeAndKeepsDirectoryAndImageIndependent() {
        val observation = observation(listOf(facts("root").put("childrenIncomplete", true).put("missingChildIndex", 0)))
        val issue = json("code" to "nodeUnavailable", "message" to "x".repeat(1280))
        repeat(7000) {
            observation.getJSONArray("missing").put(json("window" to 1, "reason" to "nodeUnavailable", "problem" to issue))
        }
        observation.put("partial", true)
        observationScope(observation).single().put("state", "partial")
        observation
            .getJSONArray("windows")
            .getJSONObject(0)
            .getJSONObject("content")
            .put("state", "partial")
        project(observation)
        val windows = observation.getJSONArray("windows")

        assertTrue(UiTreeBudget.fit(observation).isEmpty())
        assertFalse(observation.has("nodes"))
        assertEquals("treeByteLimit", observation.getJSONObject("treeProblem").getString("code"))
        assertSame(windows, observation.getJSONArray("windows"))
        assertPartial(observation)
        val publication = Publication(observation, withImage = true)
        assertEquals("treeByteLimit", publication.read("tree").getString("code"))
        assertEquals("unavailable", publication.read("tree").getString("state"))
        assertEquals("available", publication.read("image").getString("state"))
        assertEquals(structure(windowsPayload(observation)), structure(publication.decoded("windows")))
        val directory = json("treeProblem" to json("code" to "rootUnavailable"))
        assertTrue(UiTreeBudget.fit(directory).isEmpty())
        assertFalse(directory.has("nodes"))
    }

    private fun facts(
        ref: String,
        text: String = "",
        parent: String? = null,
        childIndex: Int = 0,
        window: Int = 1,
    ): JSONObject =
        node(ref, text, parent)
            .put("childIndex", childIndex)
            .put("drawingOrder", childIndex)
            .put("windowId", window)
            .put("childrenIncomplete", false)

    private fun itemPosition(row: Int): JSONObject =
        json("rowIndex" to row, "rowSpan" to 1, "columnIndex" to 0, "columnSpan" to 1, "heading" to false, "selected" to false)

    private fun observation(
        nodes: List<JSONObject>,
        windows: List<Int> = listOf(1),
    ): JSONObject =
        sampledTree(nodes = nodes)
            .put("scope", JSONArray(windows.map { rootScope(it).getJSONObject(0) }))
            .put("windows", JSONArray(windows.map(::observedWindow)))
            .put(
                "display",
                json("sampleMs" to 20, "displayId" to 0, "width" to 100, "height" to 100, "rotation" to 0, "interactive" to true),
            )

    private fun project(
        observation: JSONObject,
        refs: UiRefs = UiRefs(),
    ): Map<String, JSONObject> {
        val nodes = observation.getJSONArray("nodes").objects()
        UiSemantics.project(nodes)
        val usable = refs.replace(observation)
        UiSnapshot.coverage(nodes)
        return usable
    }

    private fun paddingNodes(): List<JSONObject> =
        listOf(facts("root")) + (0 until 132).map { facts("padding-$it", "Padding $it", "root", it) }

    private fun padPayloadTo(
        observation: JSONObject,
        target: Long,
        included: List<JSONObject> = observation.getJSONArray("nodes").objects(),
    ) {
        included.forEach { it.put("tooltipText", "") }
        var remaining = target - measuredPayloadBytes(observation, included)
        assertTrue("Padding must extend an already bounded prefix", remaining >= 0)
        for (node in included) {
            val count = minOf(remaining, Limits.TEXT_BYTES.toLong()).toInt()
            node.put("tooltipText", "x".repeat(count))
            remaining -= count
        }
        assertEquals("Legal tooltip fields must supply the requested byte budget", 0L, remaining)
        assertEquals(target, measuredPayloadBytes(observation, included))
    }

    private fun measuredPayloadBytes(
        observation: JSONObject,
        nodes: List<JSONObject> = observation.getJSONArray("nodes").objects(),
    ): Long =
        encodedBytes(treePayload(observation).put("nodes", JSONArray())) +
            nodes.sumOf { encodedBytes(NodeEncoding.node(it)) } + (nodes.size - 1).coerceAtLeast(0)

    private fun encodedBytes(value: JSONObject): Long =
        value
            .toString()
            .toByteArray(Charsets.UTF_8)
            .size
            .toLong()

    private fun assertPartial(observation: JSONObject) {
        assertTrue(observation.getBoolean("partial"))
        assertFalse(completeTree(observation))
        assertEquals(1, observation.getJSONArray("missing").objects().count { it.text("reason") == "treeByteLimit" })
    }

    private fun assertBounded(observation: JSONObject) {
        val actual = encodedBytes(NodeEncoding.tree(treePayload(observation)))
        assertEquals(measuredPayloadBytes(observation), actual)
        assertTrue("Final decoded tree must fit its 8 MiB limit", actual <= Limits.TREE_BYTES)
    }

    private fun assertRootStates(
        observation: JSONObject,
        expected: List<String>,
    ) {
        assertEquals(expected, observationScope(observation).map { it.getString("state") })
        assertEquals(expected, observation.getJSONArray("windows").objects().map { it.getJSONObject("content").getString("state") })
    }

    private fun assertRelations(observation: JSONObject) {
        val nodes = observation.getJSONArray("nodes").objects()
        val refs = nodes.map { it.getString("ref") }.toSet()
        for (node in nodes) {
            if (!node.isNull("parent")) assertTrue(node.getString("parent") in refs)
            if (node.has("covered")) assertTrue(node.getString("covered") in refs)
            val view = node.getJSONObject("view")
            if (!view.isNull("selectionTarget")) assertTrue(view.getString("selectionTarget") in refs)
        }
        for (gap in observation.getJSONArray("missing").objects()) {
            if (gap.has("ref")) assertTrue(gap.getString("ref") in refs)
        }
    }

    private class Publication(
        observation: JSONObject,
        withImage: Boolean = false,
    ) {
        private val owner = SessionOwner("pair", "task", "host")
        private val sessions = Sessions({ 0L }) { }
        private val lease = sessions.openForTest(owner)
        private val delivery = UiDelivery(sessions, "budget")
        private val budget = UiBudget(60000) { 0L }
        private val capture =
            if (withImage) {
                delivery.screenshotCapture(lease, observation, byteArrayOf(1, 2) to json("id" to "image"), null, budget)
            } else {
                delivery.createCapture(lease, observation, false, budget)
            }

        fun read(
            kind: String,
            offset: Int = 0,
        ): JSONObject =
            delivery
                .read(owner, json("capture" to capture, "kind" to kind, "offset" to offset))
                .getJSONObject("data")

        fun decoded(kind: String): JSONObject {
            val first = read(kind)
            assertEquals("available", first.getString("state"))
            val output = ByteArrayOutputStream()
            var block = first
            while (true) {
                output.write(Base64.getDecoder().decode(block.getString("bytes")))
                if (output.size() == first.getInt("size")) break
                block = read(kind, output.size())
            }
            val bytes = output.toByteArray()
            val raw = if (first.getString("encoding") == "zlib") InflaterInputStream(bytes.inputStream()).use { it.readBytes() } else bytes
            assertEquals(first.getInt("decodedSize"), raw.size)
            assertEquals(first.getString("sha256"), sha256(bytes))
            assertEquals(first.getString("decodedSha256"), sha256(raw))
            if (kind == "tree") assertTrue(raw.size <= Limits.TREE_BYTES)
            return JSONObject(String(raw, Charsets.UTF_8))
        }
    }
}
