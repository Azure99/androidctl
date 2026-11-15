package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Random
import java.util.zip.InflaterInputStream

class WireContractTest {
    @Test fun deviceProjectionAndTransferMatchTheSharedContract() {
        val fixture = javaClass.getResourceAsStream("/wire-contract.json")!!.bufferedReader().use { JSONObject(it.readText()) }
        val produced = generateContract(fixture)
        System.getenv("ANDROIDCTL_CONTRACT_OUTPUT")?.let { exportCandidate(produced, it) }
        compareContract(fixture, produced)
    }

    @Test fun contractComparisonRejectsAnExtraTopLevelSection() {
        val fixture = javaClass.getResourceAsStream("/wire-contract.json")!!.bufferedReader().use { JSONObject(it.readText()) }
        val produced = generateContract(fixture).put("extra", JSONObject())
        val failure = assertThrows(AssertionError::class.java) { compareContract(fixture, produced) }
        assertTrue(failure.message.orEmpty().contains("Contract sections differ"))
    }

    @Test fun namedSamplesIgnoreOnlyTheirOuterOrder() {
        val first = json("name" to "first", "nodes" to JSONArray(listOf(1, 2)))
        val second = json("name" to "second", "nodes" to JSONArray(listOf(3)))
        val reviewed = JSONArray(listOf(first, second))
        compareNamedSamples("actionResults", reviewed, JSONArray(listOf(second, first)))

        for (changed in listOf(
            JSONArray(listOf(first)),
            JSONArray(listOf(first, second, json("name" to "extra"))),
            JSONArray(listOf(copy(first).put("nodes", JSONArray(listOf(2, 1))), second)),
        )) {
            val failure = assertThrows(AssertionError::class.java) { compareNamedSamples("actionResults", reviewed, changed) }
            assertTrue(failure.message.orEmpty().contains("actionResults"))
        }
        val duplicates = JSONArray(listOf(first, first, second))
        for ((saved, actual) in listOf(reviewed to duplicates, duplicates to reviewed)) {
            val failure = assertThrows(AssertionError::class.java) { compareNamedSamples("actionResults", saved, actual) }
            assertTrue(failure.message.orEmpty().contains("duplicate name: first"))
        }
        val forms = JSONArray(listOf(json("input" to "&amp;"), json("input" to "&amp;")))
        val failure = assertThrows(AssertionError::class.java) { indexSamples("entityForms", forms, "input") }
        assertTrue(failure.message.orEmpty().contains("duplicate input: &amp;"))
    }

    private fun generateContract(fixture: JSONObject): JSONObject {
        val raw = copy(fixture.getJSONObject("raw"))
        for (target in raw.getJSONArray("nodes").objects()) {
            val gaps = target.getJSONArray("unavailable")
            target.put(
                "actions",
                JSONArray(
                    target.getJSONArray("actions").objects().mapIndexed { index, action ->
                        NodeFacts.actionFacts(
                            action.getInt("id"),
                            index,
                            gaps,
                        ) { if (action.isNull("label")) null else action.getString("label") }
                    },
                ),
            )
        }
        val projected = copy(raw)
        UiSemantics.project(projected.getJSONArray("nodes").objects())
        projectionFacts(projected)
        val entityForms =
            JSONArray(
                fixture.getJSONArray("entityForms").objects().map { sample ->
                    val input = sample.getString("input")
                    json("input" to input, "forms" to JSONArray(UiSelector.forms(input)))
                },
            )
        val limits =
            json(
                "MESSAGE_BYTES" to Limits.MESSAGE_BYTES,
                "REQUEST_JSON_BYTES" to Limits.REQUEST_JSON_BYTES,
                "REPLY_JSON_BYTES" to Limits.REPLY_JSON_BYTES,
                "CHUNK_BYTES" to Limits.CHUNK_BYTES,
                "UI_CHUNK_BYTES" to Limits.UI_CHUNK_BYTES,
                "TREE_BYTES" to Limits.TREE_BYTES,
                "IMAGE_BYTES" to Limits.IMAGE_BYTES,
                "OUTPUT_BYTES" to Limits.OUTPUT_BYTES,
                "MAX_RUN_MS" to Limits.MAX_RUN_MS,
                "PAIRING_NAME_UNITS" to Pairings.PAIRING_NAME_UNITS,
                "HELPER_PAYLOAD_BYTES" to HELPER_PAYLOAD_BYTES,
                "MAX_POINTERS" to PointerPlan.MAX_POINTERS,
                "MAX_GESTURE_MS" to PointerPlan.MAX_GESTURE_MS,
            )
        return json(
            "raw" to raw,
            "projected" to NodeEncoding.tree(projected),
            "nodeEncoding" to nodeEncoding(),
            "nodeTargets" to nodeTargets(),
            "captures" to captures(projected),
            "compoundResults" to compoundResults(),
            "actionResults" to actionResults(),
            "sessionResults" to sessionResults(),
            "sessionManagementResults" to sessionManagementResults(),
            "wakeResults" to wakeContractSamples(),
            "textResults" to textResults(),
            "notificationResults" to notificationContractSamples(),
            "clipboardResults" to clipboardContractSamples(),
            "waitResults" to waitResults(),
            "output" to outputChunks(),
            "shellCleanupFailure" to shellCleanupFailure(),
            "fileFailures" to fileFailures(),
            "vocabulary" to selectorVocabulary(),
            "entityForms" to entityForms,
            "textFolding" to
                JSONArray(
                    listOf(
                        "compatibility" to "Ｒｅａｄｙ",
                        "case-fold" to "Straße",
                        "dash-space" to "  A—B\tC  ",
                        "punctuation" to "A_B/C",
                    ).map { (name, input) -> json("name" to name, "input" to input, "folded" to UiCondition.folded(input)) },
                ),
            "limits" to limits,
            "queryMethods" to JSONArray(RpcMethods.QUERY_METHODS.sorted()),
            "sessionKinds" to JSONArray(DisplayKind.entries.map { it.wire }),
        )
    }

    private fun exportCandidate(
        produced: JSONObject,
        path: String,
    ): Nothing {
        File(path).writeText(produced.toString(2))
        throw AssertionError(
            "Contract candidate exported to ${File(path).absolutePath}; the reviewed contract was not validated. " +
                "Unset ANDROIDCTL_CONTRACT_OUTPUT and rerun the tests.",
        )
    }

    private fun compareContract(
        fixture: JSONObject,
        produced: JSONObject,
    ) {
        assertEquals("Contract sections differ from the reviewed contract", fields(fixture), fields(produced))
        assertEquals(
            "Device projection differs from the reviewed contract",
            structure(fixture.getJSONObject("projected")),
            structure(produced.getJSONObject("projected")),
        )
        compareCaptures(fixture.getJSONArray("captures"), produced.getJSONArray("captures"))
        for (section in listOf(
            "compoundResults",
            "actionResults",
            "nodeTargets",
            "sessionResults",
            "sessionManagementResults",
            "wakeResults",
            "textResults",
            "notificationResults",
            "clipboardResults",
            "waitResults",
            "textFolding",
        )) {
            compareNamedSamples(section, fixture.getJSONArray(section), produced.getJSONArray(section))
        }
        for (section in listOf("nodeEncoding", "output", "shellCleanupFailure")) {
            assertEquals(section, structure(fixture.getJSONObject(section)), structure(produced.getJSONObject(section)))
        }
        compareNamedSamples("fileFailures", fixture.getJSONArray("fileFailures"), produced.getJSONArray("fileFailures"))
        assertEquals(structure(fixture.getJSONObject("vocabulary")), structure(produced.getJSONObject("vocabulary")))
        val savedForms = indexSamples("entityForms reviewed", fixture.getJSONArray("entityForms"), "input")
        val actualForms = indexSamples("entityForms produced", produced.getJSONArray("entityForms"), "input")
        assertEquals("entityForms inputs differ from the reviewed contract", savedForms.keys, actualForms.keys)
        for ((input, sample) in actualForms) {
            fun forms(value: JSONObject): Set<String> =
                value.getJSONArray("forms").let { values -> (0 until values.length()).map { values.getString(it) }.toSet() }
            assertEquals(input, forms(savedForms.getValue(input)), forms(sample))
        }
        assertEquals(
            "Shared limits differ from the reviewed contract",
            structure(fixture.getJSONObject("limits")),
            structure(produced.getJSONObject("limits")),
        )
        assertEquals(
            "Query methods differ from the reviewed contract",
            structure(fixture.getJSONArray("queryMethods")),
            structure(produced.getJSONArray("queryMethods")),
        )
        assertEquals(
            "Session kinds differ from the reviewed contract",
            structure(fixture.getJSONArray("sessionKinds")),
            structure(produced.getJSONArray("sessionKinds")),
        )
    }

    private fun nodeTargets(): JSONArray =
        JSONArray(
            listOf(
                "context-only" to testActions("context-click"),
                "custom-no-label" to testActions("action-10000000"),
                "context-and-custom" to testActions("context-click", "action-10000000"),
                "typed-only" to testActions("fill"),
                "range" to testActions("set-progress"),
                "clickable-context" to testActions("context-click"),
                "offscreen-show-on-screen" to testActions("show-on-screen"),
            ).map { (name, actions) ->
                val target = node("e1", "Target").put("actions", actions).put("refAvailable", true)
                if (name == "clickable-context") target.put("clickable", true)
                if (name == "offscreen-show-on-screen") target.put("visible", false)
                UiSemantics.project(listOf(target))
                json("name" to name, "node" to NodeEncoding.node(target), "target" to UiSemantics.publicTarget(target)).apply {
                    // Device semantics excludes SHOW_ON_SCREEN as an independent capability; host keeps its offscreen REF for reveal.
                    if (name == "offscreen-show-on-screen") put("hostTarget", true)
                }
            },
        )

    private fun nodeEncoding(): JSONObject {
        val defaults = copy(NodeEncoding.defaults)
        val unknown =
            copy(defaults)
                .put("heading", JSONObject.NULL)
                .put("description", "")
                .put(
                    "unavailable",
                    JSONArray(
                        listOf(
                            json("field" to "heading", "reason" to "IllegalStateException"),
                            json("field" to "text", "reason" to "IllegalStateException"),
                            json("field" to "actions[0].label", "reason" to "IllegalStateException"),
                        ),
                    ),
                ).put(
                    "actions",
                    JSONArray(
                        listOf(32 to null, 16 to "", 16 to null, 268435456 to "分享").map { (id, label) ->
                            json("id" to id, "name" to UiSemantics.actionName(id), "label" to label)
                        },
                    ),
                )
        return json(
            "defaults" to defaults,
            "actionNames" to JSONObject(UiSemantics.actionNames.mapKeys { it.key.toString() }),
            "parameterizedActions" to JSONArray(NodeActions.parameterized.sorted()),
            "ordinaryViewActions" to JSONArray(NodeActions.ordinaryViewActions.sorted()),
            "cases" to
                JSONArray(
                    listOf("defaults" to defaults, "unknown-and-actions" to unknown).map { (name, facts) ->
                        json("name" to name, "facts" to facts, "encoded" to NodeEncoding.node(facts))
                    },
                ),
        )
    }

    private fun indexSamples(
        section: String,
        samples: JSONArray,
        key: String = "name",
    ): Map<String, JSONObject> {
        val names = mutableSetOf<String>()
        val objects = samples.objects()
        for (sample in objects) {
            val name = sample.getString(key)
            assertTrue("$section contains duplicate $key: $name", names.add(name))
        }
        return objects.associateBy { it.getString(key) }
    }

    private fun compareNamedSamples(
        section: String,
        reviewed: JSONArray,
        produced: JSONArray,
    ) {
        val saved = indexSamples("$section reviewed", reviewed)
        val actual = indexSamples("$section produced", produced)
        assertEquals("$section sample names differ from the reviewed contract", saved.keys, actual.keys)
        for ((name, sample) in actual) {
            assertEquals("$section/$name differs from the reviewed contract", structure(saved.getValue(name)), structure(sample))
        }
    }

    private fun compareCaptures(
        reviewed: JSONArray,
        actual: JSONArray,
    ) {
        val golden = indexSamples("captures reviewed", reviewed)
        val current = indexSamples("captures produced", actual)
        assertEquals("captures sample names differ from the reviewed contract", golden.keys, current.keys)
        for ((name, produced) in current) {
            val saved = golden.getValue(name)
            assertEquals(fields(saved), fields(produced))
            assertEquals(saved.getString("kind"), produced.getString("kind"))
            assertEquals(structure(saved.getJSONObject("expect")), structure(produced.getJSONObject("expect")))
            val encoding = produced.getJSONObject("expect").getString("encoding")
            assertEquals(
                encoding,
                produced
                    .getJSONArray("chunks")
                    .getJSONObject(0)
                    .getJSONObject("data")
                    .getString("encoding"),
            )
            assertEquals(
                encoding,
                saved
                    .getJSONArray("chunks")
                    .getJSONObject(0)
                    .getJSONObject("data")
                    .getString("encoding"),
            )
            val currentBytes = decode(produced)
            val savedBytes = decode(saved)
            if (produced.getString("kind") != "image") {
                assertEquals(
                    structure(JSONObject(savedBytes.toString(Charsets.UTF_8))),
                    structure(JSONObject(currentBytes.toString(Charsets.UTF_8))),
                )
            } else {
                assertArrayEquals(savedBytes, currentBytes)
                assertEquals(
                    structure(
                        saved
                            .getJSONArray("chunks")
                            .getJSONObject(0)
                            .getJSONObject("data")
                            .getJSONObject("image"),
                    ),
                    structure(
                        produced
                            .getJSONArray("chunks")
                            .getJSONObject(0)
                            .getJSONObject("data")
                            .getJSONObject("image"),
                    ),
                )
            }
            assertEquals(
                fields(saved.getJSONArray("chunks").getJSONObject(0).getJSONObject("data")),
                fields(produced.getJSONArray("chunks").getJSONObject(0).getJSONObject("data")),
            )
        }
    }

    private fun shellCleanupFailure(): JSONObject {
        val protocol = ShellProtocol("j-cleanup", OutputStore { 0L }) { }
        protocol.sent = true
        val execution =
            json(
                "event" to "foreground",
                "created" to true,
                "cancelled" to false,
                "reason" to "finished",
                "domainEmpty" to true,
                "rootDone" to true,
                "exitCode" to 7,
                "signal" to 0,
                "signalOK" to 0,
                "signalFailed" to 0,
                "cleanupUnknown" to false,
                "startupUnknown" to false,
                "startupStage" to 0,
                "startupErrno" to 0,
            )
        protocol.accept(ShellFrame('S', execution.toString().toByteArray()))
        val cleanup = json("event" to "helperEnd", "cleanupUnknown" to true, "signalFailed" to 0)
        protocol.accept(ShellFrame('S', cleanup.toString().toByteArray()))
        protocol.ended()
        return protocol.view(ended = true)
    }

    private fun selectorVocabulary(): JSONObject {
        val samples =
            listOf(
                json("editable" to true) to Role.TEXTBOX,
                json("checkable" to true, "className" to "android.widget.CheckBox") to Role.CHECKBOX,
                json("checkable" to true, "className" to "android.widget.RadioButton") to Role.RADIO,
                json("checkable" to true, "className" to "android.widget.Switch") to Role.SWITCH,
                json("className" to "android.widget.Button") to Role.BUTTON,
                json("collectionInfo" to json()) to Role.LIST,
                json("collectionItemInfo" to json()) to Role.ITEM,
                json("scrollable" to true) to Role.SCROLL,
                json("className" to "android.widget.ImageView") to Role.IMAGE,
                json() to Role.TEXT,
            )
        for ((node, expected) in samples) assertEquals(expected, UiSemantics.role(node))
        val roles = Role.entries.map { it.wire }.sorted()
        val actions =
            UiAction.entries
                .filter { it.locatable }
                .map { it.wire }
                .sorted()
        UiAction.entries.forEach { assertTrue(it.platformId > 0) }
        return json(
            "roles" to JSONArray(roles),
            "actions" to JSONArray(actions),
            "keys" to JSONArray(KeyPlan.keys.keys.sorted()),
            "modifiers" to JSONArray(KeyPlan.modifiers.keys.sorted()),
        )
    }

    private fun fields(value: JSONObject): Set<String> = value.keys().asSequence().toSet()

    private fun projectionFacts(tree: JSONObject) {
        val nodes = tree.getJSONArray("nodes").objects().associateBy { it.getString("ref") }
        assertEquals("Pay & finish", nodes.getValue("e1").getJSONObject("view").getString("name"))
        assertEquals("e1", nodes.getValue("e2").getJSONObject("view").getString("selectionTarget"))
        assertTrue(nodes.getValue("e4").getJSONObject("row").getBoolean("complete"))
        assertEquals(
            -1,
            nodes
                .getValue("e4")
                .getJSONObject("row")
                .getJSONObject("nearest")
                .getInt("row"),
        )
        assertFalse(nodes.getValue("e5").getJSONObject("view").getBoolean("nameComplete"))
        assertEquals("mixed", nodes.getValue("e3").getString("checked"))
        assertEquals("triState", nodes.getValue("e3").getString("checkedModel"))
        assertFalse(nodes.getValue("e3").getBoolean("refAvailable"))
        assertTrue(tree.getBoolean("partial"))
    }

    private fun captures(projected: JSONObject): JSONArray {
        val sessions = Sessions({ 0L }) { }
        val owner = SessionOwner("pair", "task", "host")
        val lease = sessions.openForTest(owner)
        val delivery = UiDelivery(sessions, "contract")
        val budget = UiBudget(5000) { 0L }
        val result = JSONArray()
        var capture = delivery.createCapture(lease, projected, true, budget)
        result.put(
            read(delivery, owner, capture, "windows", multiple = false)
                .put("name", "window-directory")
                .put("expect", json("encoding" to "zlib", "body" to "windows")),
        )
        result.put(
            read(delivery, owner, capture, "tree", multiple = false)
                .put("name", "projected-tree")
                .put("expect", json("encoding" to "zlib", "tree" to "projected")),
        )
        // Synthetic image bytes exercise raw transport; JPEG/PNG encoding is a device acceptance check.
        val image = byteArrayOf(0, 1, 2, 3)
        delivery.image(
            lease,
            capture,
            image,
            json(
                "id" to "synthetic-image",
                "format" to "jpeg",
                "mimeType" to "image/jpeg",
                "sourceWidth" to 1921,
                "sourceHeight" to 1079,
                "width" to 1280,
                "height" to 719,
                "at" to 0,
                "finishedMs" to 1,
                "connection" to 1,
                "target" to json("displayId" to 0),
                "mappingKnown" to false,
                "mappingError" to "Synthetic transport sample",
                "shape" to null,
            ),
            budget,
        )
        result.put(
            read(delivery, owner, capture, "image", multiple = false)
                .put("name", "raw-image")
                .put("expect", json("encoding" to "raw", "bytes" to image.size)),
        )
        val large = copy(projected)
        for (index in 0..1) {
            val noise = ByteArray(Limits.CHUNK_BYTES + 1).also { Random(23L + index).nextBytes(it) }
            val value = Base64.getEncoder().encodeToString(noise)
            assertTrue(value.toByteArray().size <= Limits.TEXT_BYTES)
            large.getJSONArray("nodes").getJSONObject(index).put("stateDescription", value)
        }
        capture = delivery.createCapture(lease, large, false, budget)
        result.put(
            read(delivery, owner, capture, "tree", multiple = true)
                .put("name", "large-tree")
                .put("expect", json("encoding" to "zlib", "tree" to "projected-with-noise")),
        )
        capture = delivery.createCapture(lease, sampledTree(9), false, budget)
        result.put(
            read(delivery, owner, capture, "tree", multiple = false)
                .put("name", "minimal-tree")
                .put("expect", json("encoding" to "zlib", "tree" to "minimal")),
        )
        val events = UiRecentEvents(projected.getInt("connection"))
        events.append(
            eventMetadata(1, "notification-state", "available", AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED, 8),
            listOf("\u0001".repeat(20000)),
        )
        events.append(eventMetadata(3, "window", "protected", AccessibilityEvent.TYPE_WINDOWS_CHANGED, 7))
        events.append(eventMetadata(4, "pane", "available", AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, 8), listOf("Saved"))
        capture =
            delivery.createCapture(lease, projected, false, budget, events.read(EventCursor(projected.getInt("connection"), 0), 4, false))
        result.put(
            read(delivery, owner, capture, "windows", multiple = false)
                .put("name", "recent-event-directory")
                .put("expect", json("encoding" to "zlib", "body" to "windows-with-recent")),
        )
        for (mixed in listOf(false, true)) {
            val forest = forest(mixed)
            capture = delivery.createCapture(lease, forest, false, budget, events.read(null, 4, true))
            val name = if (mixed) "mixed-forest" else "complete-forest"
            result.put(
                read(delivery, owner, capture, "tree", multiple = false)
                    .put("name", "$name-tree")
                    .put("expect", json("encoding" to "zlib", "tree" to name)),
            )
            result.put(
                read(delivery, owner, capture, "windows", multiple = false)
                    .put("name", "$name-directory")
                    .put("expect", json("encoding" to "zlib", "body" to name)),
            )
        }
        val marked = sampledTree(23, listOf(node("menu", "Menu").put("clickable", true)))
        UiSemantics.project(marked.getJSONArray("nodes").objects())
        UiRefs(100).replace(marked)
        capture = delivery.createCapture(lease, marked, true, budget)
        val markedBytes = byteArrayOf(1, 2)
        delivery.image(
            lease,
            capture,
            markedBytes,
            json(
                "id" to "synthetic-marked-image",
                "format" to "jpeg",
                "mimeType" to "image/jpeg",
                "width" to 1280,
                "height" to 719,
                "sourceWidth" to 1921,
                "sourceHeight" to 1079,
                "mappingKnown" to false,
                "marks" to ImageMarks.from(marked, 1921, 1079, 1280, 719).metadata(),
            ),
            budget,
        )
        result.put(
            read(delivery, owner, capture, "image", multiple = false)
                .put("name", "marked-image")
                .put("expect", json("encoding" to "raw", "bytes" to markedBytes.size)),
        )
        val complete =
            json(
                "id" to "i1",
                "format" to "jpeg",
                "mimeType" to "image/jpeg",
                "width" to 1280,
                "height" to 719,
                "sourceWidth" to 1921,
                "sourceHeight" to 1079,
                "mappingKnown" to true,
                "at" to 10,
                "finishedMs" to 11,
                "connection" to 1,
                "target" to json("displayId" to 0),
                "shape" to json("displayId" to 0),
            )
        val region = ImageRegion.fromCoordinates(json("region" to JSONArray(listOf(1, 2, 11, 12))), complete)
        val crop = region.metadata(complete, "r2", 200000, 200001)
        capture = delivery.imageCapture(lease, markedBytes to crop, budget)
        assertEquals("not requested", delivery.describe(lease, capture).getJSONObject("tree").getString("state"))
        assertEquals("not requested", delivery.describe(lease, capture).getJSONObject("windows").getString("state"))
        assertEquals("i1", complete.getString("id"))
        assertEquals(10, complete.getInt("at"))
        assertTrue(complete.getBoolean("mappingKnown"))
        result.put(
            read(delivery, owner, capture, "image", multiple = false)
                .put("name", "fresh-region-image")
                .put("expect", json("encoding" to "raw", "bytes" to markedBytes.size)),
        )
        return result
    }

    private fun forest(mixed: Boolean): JSONObject {
        val nodes =
            listOf(
                node("root1", "Task").put("sourceId", "same").put("windowId", 1),
                node("child", "Value", "root1").put("windowId", 1),
                node("root2", "Keyboard").put("sourceId", "same").put("windowId", 2),
            )
        val forest = sampledTree(nodes = nodes)
        val scope =
            JSONArray(
                listOf(
                    json("window" to 1, "package" to "fixture", "state" to "full"),
                    json("window" to 2, "package" to "ime", "state" to "full"),
                ),
            )
        val windows =
            JSONArray(
                listOf(
                    json(
                        "id" to 1,
                        "displayId" to 0,
                        "layer" to 1,
                        "type" to "application",
                        "active" to true,
                        "content" to json("state" to "full", "packageName" to "fixture"),
                    ),
                    json(
                        "id" to 2,
                        "displayId" to 0,
                        "layer" to 0,
                        "type" to "inputMethod",
                        "content" to json("state" to "full", "packageName" to "ime"),
                    ),
                ),
            )
        if (mixed) {
            scope.put(json("window" to 3, "package" to "androidctl", "state" to "protected"))
            scope.put(
                json(
                    "window" to 99,
                    "package" to null,
                    "state" to "failed",
                    "problem" to
                        json("code" to "windowUnavailable", "message" to "Requested window 99 is absent from the current directory"),
                ),
            )
            windows.put(
                json(
                    "id" to 3,
                    "displayId" to 0,
                    "layer" to -1,
                    "type" to "application",
                    "content" to json("state" to "protected", "packageName" to "androidctl"),
                ),
            )
        }
        forest
            .put("scope", scope)
            .put("windows", windows)
            .put("partial", mixed)
            .put("keyboard", "shown")
        forest.put(
            "selectionScope",
            if (mixed) {
                UiScope.normalize(json("windows" to JSONArray(listOf(99, 2, 1, 3, 1))))
            } else {
                json(
                    "allWindows" to true,
                )
            },
        )
        UiSemantics.project(nodes)
        UiRefs(200).replace(forest)
        assertTrue(nodes.all { it.getBoolean("refAvailable") })
        assertEquals(!mixed, completeTree(forest))
        return forest
    }

    private fun eventMetadata(
        sequence: Long,
        kind: String,
        state: String,
        type: Int,
        window: Int,
    ): JSONObject =
        json(
            "seq" to sequence,
            "receivedMs" to sequence * 10,
            "eventTime" to sequence * 9,
            "type" to type,
            "displayId" to 0,
            "windowId" to window,
            "contentChangeTypes" to if (kind == "pane") AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED else 0,
            "windowChanges" to if (kind == "window") AccessibilityEvent.WINDOWS_CHANGE_ADDED else 0,
            "kind" to kind,
            "contentState" to state,
        )

    private fun compoundResults(): JSONArray {
        val target = node("e7", "Search").put("editable", true).put("focused", true).put("isMultiLine", false)
        target.put("actions", testActions("fill", "ime"))
        UiSemantics.project(listOf(target))

        fun sample(
            name: String,
            submitField: JSONObject? = null,
            blockedSubmit: Boolean = false,
        ): JSONObject {
            val args = json("ref" to "e7", "value" to "hello")
            val submitRequested = submitField != null || blockedSubmit
            if (submitRequested) args.put("submit", true)
            val progress = FillProgress(target, submitRequested)
            val run = contractRun("fill", args)
            run.resolve("original", target)
            for ((step, action) in listOf(FillStep.FOCUS to UiAction.FOCUS, FillStep.FILL to UiAction.FILL)) {
                if (!blockedSubmit) {
                    run.begin(progress.pending(step, "${step.command} result pending"))
                    progress.started(step)
                }
                val stepResult = outcome(step.command, data = fillStepData(action, target))
                val result =
                    if (step == FillStep.FILL) {
                        UiVerification.verifiedResult(stepResult, Verification(VerificationState.MATCHES))
                    } else {
                        stepResult
                    }
                progress.record(step, result)
            }
            if (blockedSubmit) {
                progress.fail(FillStep.SUBMIT, Rejected("stale", "Original field is stale", subject = "ref"))
            } else if (submitField != null) {
                run.begin(progress.pending(FillStep.SUBMIT, "Submit result pending"))
                progress.started(FillStep.SUBMIT)
                progress.record(FillStep.SUBMIT, outcome("submit", data = json("selected" to fillSubmitSelection(submitField))))
            }
            run.remember(progress.result())
            val result = run.response()
            val expected = if (blockedSubmit) Outcome.NOT_SENT else Outcome.DONE
            assertEquals(expected, result.getString("result"))
            val data = result.getJSONObject("data")
            assertEquals(structure(progress.step(FillStep.FOCUS)), structure(data.getJSONObject("focus")))
            assertEquals(structure(progress.step(FillStep.FILL)), structure(data.getJSONObject("fill")))
            assertEquals(submitRequested, data.has("submit"))
            if (submitRequested) assertEquals(structure(progress.step(FillStep.SUBMIT)), structure(data.getJSONObject("submit")))
            return json(
                "name" to name,
                "expect" to expected,
                "request" to json("command" to run.command, "args" to copy(run.args)),
                "response" to result,
            )
        }

        val enterField = copy(target).put("actions", testActions("fill"))
        return JSONArray(
            listOf(
                sample("ordinary-write"),
                sample("no-op-fill-submit-not-sent", blockedSubmit = true),
                sample("ime-done", submitField = target),
                sample("enter-done", submitField = enterField),
            ) + inputCompoundResults(enterField),
        )
    }

    private fun inputCompoundResults(target: JSONObject): List<JSONObject> =
        listOf("enter-first-mismatch", "enter-up-failure").map { name ->
            val run = contractRun("fill", json("ref" to "e7", "value" to "hello", "submit" to true))
            val progress = FillProgress(target, true)
            progress.record(FillStep.FOCUS, outcome("focus"))
            if (name == "enter-up-failure") progress.started(FillStep.FILL)
            progress.record(FillStep.FILL, outcome("fill", data = json("verification" to "matches", "actualValue" to "hello")))
            val fixture = KeyFixture(KeyPlan.single(66), "fill")
            val submitted =
                fixture
                    .execute(
                        data =
                            json(
                                "selected" to fillSubmitSelection(target),
                                "inputTarget" to InputTarget("pkg", 10089, "node", 0, 0).json(),
                            ),
                        wrap = { progress.withStep(FillStep.SUBMIT, it.put("command", "submit")) },
                        started = { progress.started(FillStep.SUBMIT) },
                    ) { frame ->
                        if (name == "enter-first-mismatch") {
                            InputReceipt(
                                attempted = true,
                                mismatch = true,
                                error =
                                    json(
                                        "code" to "workerFailure",
                                        "message" to "Target mismatch",
                                    ),
                            )
                        } else {
                            InputReceipt(attempted = true, returned = frame.stroke.action == 0)
                        }
                    }.put("command", "submit")
            run.begin(progress.withStep(FillStep.SUBMIT, submitted))
            progress.record(FillStep.SUBMIT, submitted)
            run.remember(progress.result())
            json(
                "name" to name,
                "expect" to
                    if (name ==
                        "enter-first-mismatch"
                    ) {
                        Outcome.NOT_SENT
                    } else {
                        Outcome.UNKNOWN
                    },
                "request" to json("command" to run.command, "args" to run.args),
                "response" to run.response(),
            )
        }

    private fun contractRun(
        command: String,
        args: JSONObject,
        budget: UiBudget = UiBudget(5000) { 0 },
    ): UiRun = UiRun(command, Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS), args, budget)

    private fun textResults(): JSONArray = JSONArray(selectionResults())

    private fun selectionResults(): List<JSONObject> =
        listOf("select-matches", "select-unchanged", "select-differs", "select-unobservable", "select-already-matches").map { name ->
            val args = json("ref" to "e7", "start" to 2, "end" to 1)
            val run = contractRun("select", args)
            run.select("select", node("e7").put("editable", true).put("view", json("name" to "Field")))
            val before = NodeSelection.facts("abc", 0, 0)
            val after =
                when (name) {
                    "select-matches", "select-already-matches" -> NodeSelection.facts("abc", 1, 2)
                    "select-unchanged" -> before
                    "select-differs" -> NodeSelection.facts("abc", 0, 1)
                    else -> NodeSelection.facts(null, -1, -1)
                }
            val dispatched = name != "select-already-matches"
            val data =
                json(
                    "request" to NodeSelection.request(args),
                    "selectionAttempted" to dispatched,
                    "beforeSelection" to if (dispatched) before else after,
                    "afterSelection" to after,
                    "verification" to NodeSelection.verification(args, after),
                )
            if (dispatched) {
                run.begin(outcome("select", Outcome.UNKNOWN, "Selection action pending", data))
                data.put("platform", ActionReceipt(ActionAcceptance.Accepted(true), true).json())
            }
            run.remember(outcome("select", NodeSelection.outcome(args, before, after, Outcome.DONE), data = data))
            json("name" to name, "request" to json("command" to "select", "args" to args), "response" to run.response())
        }

    private fun waitResults(): JSONArray {
        fun tree(
            target: JSONObject,
            sequence: Int = 1,
        ): JSONObject {
            UiSemantics.project(listOf(target))
            return json(
                "sequence" to sequence,
                "finishedMs" to 1000,
                "partial" to false,
                "connection" to 1,
                "target" to json("displayId" to 0),
                "scope" to rootScope(),
                "windows" to JSONArray(listOf(observedWindow(target.getInt("windowId")))),
                "selectionScope" to JSONObject(),
                "nodes" to JSONArray(listOf(target)),
            )
        }
        val ready = node("e1", "Ready")
        val gone = json("gone" to true, "selector" to json("text" to "Saving"))
        val goneSessions = Sessions({ 0L }) { }
        val goneDelivery = UiDelivery(goneSessions, "contract-worker")
        val goneLease = goneSessions.openForTest(SessionOwner("pair", "task", "host"))
        val goneWait = UiWait(gone)
        val goneRun = contractRun("wait", gone)
        goneRun.remember(goneWait.start(goneDelivery, goneLease, null, computedAtMs = 1500L))
        goneRun.remember(goneWait.observe(tree(ready), goneRun.budget))
        val results =
            JSONArray().put(
                json(
                    "name" to "gone-absent",
                    "request" to json("command" to "wait", "args" to copy(gone)),
                    "response" to goneRun.response(),
                ),
            )
        val invalidArgs = json("text" to "")
        val invalidCondition = assertThrows(Rejected::class.java) { UiWait(invalidArgs) }
        results.put(
            json(
                "name" to "invalid-condition",
                "request" to json("command" to "wait", "args" to invalidArgs),
                "response" to contractRun("wait", invalidArgs).failure(invalidCondition),
            ),
        )
        for (name in listOf(
            "screen-change-cross-window",
            "screen-change-scope-mismatch",
        )) {
            val sessions = Sessions({ 0L }) { }
            val delivery = UiDelivery(sessions, "worker")
            val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
            val args =
                json(
                    "screenChange" to true,
                    "scope" to if (name == "screen-change-scope-mismatch") json("window" to 1) else JSONObject(),
                )
            val run = UiRun("wait", lease, args, UiBudget(5000) { 1500L })
            val wait = UiWait(args)
            val before =
                tree(node("e1", "Before"))
                    .put("selectionScope", JSONObject())
                    .put("scope", rootScope())
            delivery.createCapture(lease, before, false, run.budget)
            val initial = wait.start(delivery, lease, before, computedAtMs = 1500L)
            run.remember(initial)
            if (initial.getString("result") != Outcome.NOT_SENT) {
                val after =
                    tree(node("e1", "After").put("windowId", 2), sequence = 2)
                        .put("selectionScope", JSONObject())
                        .put("scope", rootScope(2, "other"))
                run.remember(wait.observe(after, run.budget))
            }
            results.put(
                json(
                    "name" to name,
                    "request" to json("command" to "wait", "args" to args),
                    "response" to run.response(),
                ),
            )
        }
        val static = node("static", "Create new contact").put("enabled", false)
        val sample = sampledTree(sequence = 7, nodes = listOf(static))
        UiSemantics.project(listOf(static))
        UiRefs(300).replace(sample)
        val selectorArgs = json("selector" to json("name" to "Create new contact"))
        val selectorRun = contractRun("wait", selectorArgs)
        selectorRun.remember(UiWait(selectorArgs).observe(sample, selectorRun.budget))
        results.put(
            json(
                "name" to "selector-static",
                "request" to json("command" to "wait", "args" to selectorArgs),
                "response" to selectorRun.response(),
            ),
        )
        val nodes =
            listOf(
                node("root"),
                node("first", "Ready", "root"),
                node("second", "Ready", "root"),
                node("hidden", "Ready", "root").put("visible", false),
            )
        UiSemantics.project(nodes)
        val multiple =
            sampledTree(sequence = 11, nodes = nodes)
                .put("partial", true)
                .put("missing", JSONArray(listOf(json("reason" to "nodeLimit"))))
        UiRefs(400).replace(multiple)
        for ((name, args, observations) in listOf(
            Triple("selector-multiple-partial", json("selector" to json("name" to "Ready")), listOf(multiple)),
            Triple(
                "gone-repeated-node-limit",
                json("gone" to true, "selector" to json("name" to "Ready")),
                listOf(multiple, copy(multiple).put("sequence", 12)),
            ),
        )) {
            val run = contractRun("wait", args)
            val wait = UiWait(args)
            for (observation in observations) run.remember(wait.observe(observation, run.budget))
            results.put(json("name" to name, "request" to json("command" to "wait", "args" to args), "response" to run.response()))
        }
        val sessions = Sessions({ 0L }) { }
        val delivery = UiDelivery(sessions, "worker")
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val directoryBefore =
            sampledTree(nodes = listOf(node("root", "Ready"))).put("finishedMs", 1000).put("windows", JSONArray(listOf(observedWindow())))
        UiSemantics.project(directoryBefore.getJSONArray("nodes").objects())
        delivery.createCapture(lease, directoryBefore, false, UiBudget(5000) { 0L })
        val directoryArgs = json("screenChange" to true)
        val directoryWait = UiWait(directoryArgs)
        directoryWait.start(delivery, lease, directoryBefore, computedAtMs = 1500L)
        val directoryAfter =
            copy(directoryBefore).put("sequence", 2).put(
                "treeProblem",
                json(
                    "code" to "scopeUnknown",
                    "message" to "No unique active window",
                ),
            )
        directoryAfter.remove("nodes")
        directoryAfter.remove("scope")
        directoryAfter.getJSONArray("windows").put(observedWindow(2))
        val signals = UiSignals(1, "androidctl")
        val directoryResult =
            directoryWait.observe(
                UiSample(directoryAfter, UiCheck(signals, signals.beforeCheck(null))),
                UiBudget(5000) { 1500L },
            )
        results.put(
            json(
                "name" to "screen-change-directory-without-scope",
                "request" to json("command" to "wait", "args" to directoryArgs),
                "response" to directoryResult,
            ),
        )
        results.put(windowAbsenceResult())
        return results
    }

    private fun windowAbsenceResult(): JSONObject {
        val sessions = Sessions({ 0L }) { }
        val owner = SessionOwner("pair", "task", "host")
        val lease = sessions.openForTest(owner)
        val delivery = UiDelivery(sessions, "absence")
        val args = json("gone" to true, "selector" to json("text" to "Saving"), "scope" to json("window" to 1))
        val run = UiRun("wait", lease, args, UiBudget(5000) { 1500L })
        val wait = UiWait(args)
        val signals = UiSignals(1, "androidctl")
        for (sequence in 1..2) {
            val observation = absentWindowObservation(sequence)
            run.recordSample(observation)
            run.remember(wait.observe(UiSample(observation, UiCheck(signals, signals.beforeCheck(1))), run.budget))
        }
        val observation = requireNotNull(run.observation)
        val capture = delivery.createCapture(lease, observation, false, run.budget)
        val answer = run.response()
        val data = answer.getJSONObject("data")
        data.put("samples", run.samples).put("capture", capture).put("artifacts", delivery.describe(lease, capture))
        UiPublication.attachSnapshotProblem(run, data)
        UiPublication.reportSnapshotDelivery(run, answer, observation, false, null)
        return json(
            "name" to "gone-window-absent",
            "request" to json("command" to "wait", "args" to args),
            "response" to answer,
            "treeRead" to
                delivery.read(
                    owner,
                    json("capture" to capture, "kind" to "tree", "offset" to 0),
                ),
        )
    }

    private fun actionResults(): JSONArray {
        val target = node("e7", "Search").put("clickable", true).put("className", "android.widget.Button")
        UiSemantics.project(listOf(target))

        fun sample(
            name: String,
            run: UiRun,
            result: JSONObject? = null,
            expired: Boolean = false,
        ): JSONObject {
            result?.let(run::remember)
            return json(
                "name" to name,
                "request" to json("command" to run.command, "args" to copy(run.args)),
                "response" to run.response(expired),
            )
        }
        val click = contractRun("click", json("ref" to "e7"))
        click.resolve("original", target)
        click.select("click", target)
        click.begin(outcome("click", Outcome.UNKNOWN, "Platform action result pending"))
        val selector = contractRun("click", json("selector" to json("name" to "Search")))
        selector.resolve("selector", target)
        selector.select("click", target)
        selector.begin(null)
        val refused = contractRun("click", json("ref" to "e7"))
        refused.resolve("original", target)
        refused.select("click", target)
        refused.begin(outcome("click", Outcome.UNKNOWN, "Platform action result pending"))
        val tap = contractRun("tap", json("point" to JSONArray(listOf(10, 20))))
        tap.select("tap")
        tap.begin(null)
        return JSONArray(
            listOf(
                sample("plain-click", click, outcome("click")),
                sample("selector-click", selector, outcome("click")),
                sample("platform-false", refused, platformActionResult("click", ActionReceipt(ActionAcceptance.Accepted(true), false))),
                sample("coordinate-pending-at-expiry", tap, expired = true),
                rowResult(),
                refRepairRefusedResult(),
                scrollResult(),
            ) + resultContextSamples() + observedTargetResults() + scrollUntilResults() + inputResults(target) +
                coordinateAdmissionResults() +
                globalBackResult() +
                advertisedResults() +
                rangeResults() + timelineResults() + keyResults() + activityResults() +
                permissionPromptResults() + permissionPromptFailureResults() + displayReleaseResults(),
        )
    }

    private fun displayReleaseResults(): List<JSONObject> =
        listOf("discard", "returned", "partial", "inspectionFailed").map { state ->
            val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
            val lease = fixture.run.lease
            requireNotNull(lease.taskHistory).moved.add(9)
            val external = fixture.live()
            val unknown = fixture.live().copy(taskId = 12)
            var returned = false
            val args = if (state == "discard") json("discardTasks" to true) else JSONObject()
            val mode = TaskReleaseMode.requested(args)
            val result =
                try {
                    val tasks =
                        releaseDisplayTasks("session close", lease, mode, {
                            if (state == "inspectionFailed") error("Task inspection unavailable")
                            listOf(external.copy(displayId = if (returned) 0 else 7), unknown)
                        }, {
                            if (state == "partial") throw SecurityException("Task entry is not exported")
                            returned = true
                            0
                        }, {})
                    attachTaskDisposition(sessionCloseReceipt("task", UiCleanupStatus(true, null)), tasks, true)
                } catch (error: TaskReleaseRefused) {
                    error.receipt
                }
            json("name" to "session-close-$state", "request" to json("command" to "session.close", "args" to args), "response" to result)
        }

    private fun activityResults(): List<JSONObject> =
        listOf(
            "open-alias",
            "open-video",
            "open-resolver",
            "open-delivered",
            "open-landing-error",
            "open-virtual",
            "open-multiple-match",
            "open-unmatched",
            "open-pending",
            "open-move-existing",
            "open-unexpected-task-move",
        ).map { name ->
            val fixture =
                ActivityFixture(
                    if (name in
                        setOf("open-virtual", "open-move-existing", "open-unexpected-task-move")
                    ) {
                        DisplayTarget(DisplayKind.VIRTUAL, 7)
                    } else {
                        DisplayTarget.MAIN
                    },
                )
            var early: JSONObject? = null
            val typed =
                json(
                    "action" to "android.intent.action.INSERT",
                    "data" to "content://contacts/Task 😀中文",
                    "mimeType" to "vnd.android.cursor.dir/contact",
                )
            fixture.run.args.put("intent", typed)
            fixture.prepared = fixture.prepared.copy(resolvedType = typed.getString("mimeType"))
            fixture.run.select("open")
            when (name) {
                "open-video" -> {
                    fixture.run.args.put("url", "content://task/video/1")
                    typed.remove("action")
                    typed.remove("data")
                    typed.put("mimeType", "video/mp4")
                    typed.put("grantReadUriPermission", true)
                    typed.put("package", "video.app")
                    fixture.code = 2
                    val handler = ActivityInfoFact("video.app", "video.app.Player", uid = 10002)
                    fixture.prepared = fixture.prepared.copy(resolvedType = "video/mp4", resolved = handler, candidates = listOf(handler))
                    fixture.afterLive = listOf(fixture.live(uid = 10002).copy(topActivityInfo = handler))
                }
                "open-resolver" -> {
                    fixture.run.args.remove("intent")
                    fixture.run.args.put("url", "https://example.org")
                    fixture.prepared =
                        fixture.prepared.copy(
                            resolved = ActivityInfoFact("android", "com.android.internal.app.ResolverActivity"),
                            resolvedType = null,
                        )
                }
                "open-delivered" -> {
                    fixture.code = 3
                    fixture.beforeLive = fixture.afterLive
                }
                "open-landing-error" ->
                    fixture.afterStart =
                        { fixture.taskError = IllegalStateException("Task service unavailable") }
                "open-multiple-match" -> fixture.afterLive = (1..3).map { fixture.live().copy(taskId = it) }
                "open-unmatched" ->
                    fixture.afterLive =
                        listOf(fixture.live().copy(topActivityInfo = fixture.handler.copy(packageName = "other.app")))
                "open-pending" -> fixture.duringLandingRead = { early = fixture.run.response(expired = true) }
                "open-move-existing" -> {
                    fixture.run.args.put("moveExisting", true)
                    fixture.beforeLive = listOf(fixture.live(displayId = 0))
                }
                "open-unexpected-task-move" -> {
                    val browser =
                        fixture
                            .live(
                                displayId = 0,
                            ).copy(
                                taskId = 30,
                                baseActivity = "browser.app/Browser",
                                realActivity = "browser.app/Browser",
                                origActivity = null,
                                baseIntentComponent = "browser.app/Browser",
                                topActivity = "browser.app/Browser",
                                topActivityInfo = ActivityInfoFact("browser.app", "browser.app.Browser", uid = 10002),
                            )
                    fixture.beforeLive = listOf(browser)
                    fixture.afterLive = fixture.afterLive + browser.copy(displayId = 7)
                }
            }
            val parsed = ActivityIntent.request(fixture.run.args)
            assertEquals(fixture.prepared.resolvedType, parsed?.mimeType)
            fixture.run.remember(fixture.execute())
            json(
                "name" to name,
                "request" to json("command" to "open", "args" to fixture.run.args),
                "response" to (early ?: fixture.run.response()),
            )
        }

    private fun keyResults(): List<JSONObject> =
        listOf("chord-done", "type-done", "type-pending", "type-unmappable").map { name ->
            val command = if (name == "chord-done") "key" else "type"
            val args = if (command == "key") json("key" to "ctrl+a") else json("value" to "Aa")
            val plan =
                when (name) {
                    "type-unmappable" -> null
                    "chord-done" -> KeyPlan.chord("ctrl+a")
                    else ->
                        listOf(
                            KeyStroke(59, 0, 65),
                            KeyStroke(29, 0, 65),
                            KeyStroke(29, 1, 65),
                            KeyStroke(59, 1),
                            KeyStroke(29, 0),
                            KeyStroke(29, 1),
                        )
                }
            val fixture = KeyFixture(plan, command)
            for (field in args.keys()) fixture.run.args.put(field, args.get(field))
            fixture.run.select(command, key = args.text("key").takeIf { command == "key" })
            var response: JSONObject? = null
            val result =
                fixture.execute(
                    data =
                        if (command ==
                            "type"
                        ) {
                            json("textLength" to 2)
                        } else {
                            JSONObject()
                        },
                ) { frame ->
                    if (name == "type-pending" &&
                        frame.index == 1 &&
                        frame.mode == InputSender.WAIT_FOR_RESULT
                    ) {
                        response = fixture.run.response(true)
                    }
                    InputReceipt(attempted = true, returned = true)
                }
            fixture.run.remember(result)
            json(
                "name" to name,
                "request" to json("command" to command, "args" to args),
                "response" to (response ?: fixture.run.response()),
            )
        }

    private fun globalBackResult(): JSONObject {
        val run = contractRun("back", JSONObject())
        run.select("back")
        val fixture = KeyFixture(KeyPlan.single(4), "back")
        val result = fixture.execute()
        run.begin(result)
        run.remember(result)
        return json(
            "name" to "global-back",
            "request" to json("command" to "back", "args" to JSONObject()),
            "response" to run.response(),
        )
    }

    private fun timelineResults(): List<JSONObject> =
        listOf("timeline-dual", "timeline-failure", "timeline-pending").map { name ->
            val pointers = JSONArray("[[[0,10,20],[48,30,40]],[[16,50,60],[64,70,80]]]")
            val fixture = PointerFixture(PointerPlan.parse(pointers))
            fixture.run.select("timeline")
            var response: JSONObject? = null
            fixture.execute { frame ->
                if (name == "timeline-pending" && response == null && frame.step.action == PointerPlan.MOVE) {
                    response = fixture.run.response(expired = true)
                }
                InputReceipt(attempted = true, returned = name != "timeline-failure" || frame.step.action != PointerPlan.POINTER_UP)
            }
            json(
                "name" to name,
                "request" to json("command" to "timeline", "args" to json("pointers" to pointers)),
                "response" to (response ?: fixture.run.response()),
            )
        }

    private fun rangeResults(): List<JSONObject> =
        listOf("range-matches", "range-differs", "range-unobservable").map { name ->
            val requested = if (name == "range-matches") 0.1 else 12.5
            val args = json("ref" to "e7", "value" to requested)
            NodeRange.validate(args)
            val before = NodeRange.facts(97, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY, Float.NaN)
            val target =
                node("e7", "Current 0")
                    .put("rangeInfo", before)
                    .put("actions", JSONArray(listOf(NodeFacts.actionFacts(UiAction.RANGE.platformId, 0, JSONArray()) { "Set position" })))
            UiSemantics.project(listOf(target))
            NodeRange.requireWithin(target, NodeRange.platformValue(args))
            val run = contractRun("range", args)
            run.resolve("original", target)
            run.selectAction(UiAction.RANGE.platformId, target)
            val data =
                json(
                    "platformValue" to NodeRange.platformValue(args).toDouble(),
                    "beforeRange" to before,
                    "beforeName" to "Current 0",
                    "verificationTarget" to json("ref" to "e7"),
                    "verificationSource" to "fresh original target",
                )
            run.begin(outcome("range", Outcome.UNKNOWN, "Platform action result pending", data))
            val platform = ActionReceipt(ActionAcceptance.Accepted(true), true)
            val result = outcome("range", platform.classify(), data = copy(data).put("platform", platform.json()))
            val current =
                when (name) {
                    "range-matches" -> NodeRange.platformValue(args)
                    "range-differs" -> 12f
                    else -> Float.NaN
                }
            target.put("rangeInfo", NodeRange.facts(0, 0f, 20f, current))
            target.getJSONObject("view").put("name", "Current new value")
            UiVerification.requireOriginalIdentity(
                node("e7", "Current 0").also { UiSemantics.project(listOf(it)) },
                target,
                afterValueWrite = true,
            )
            run.remember(UiVerification.verifiedResult(result, NodeRange.evaluate(args, target)))
            json("name" to name, "request" to json("command" to "range", "args" to args), "response" to run.response())
        }

    private fun advertisedResults(): List<JSONObject> =
        listOf(
            "explicit-action-id",
            "explicit-action-label",
            "explicit-action-name",
            "explicit-custom-name",
            "reveal-offscreen",
        ).map { name ->
            val command = if (name == "reveal-offscreen") "reveal" else "action"
            val id =
                when (name) {
                    "reveal-offscreen" -> NodeActions.SHOW_ON_SCREEN
                    "explicit-action-name" -> android.R.id.accessibilityActionContextClick
                    else -> 268435456
                }
            val choice =
                when (name) {
                    "explicit-action-label" -> json("actionLabel" to "分享")
                    "explicit-action-name", "explicit-custom-name" -> json("actionName" to UiSemantics.actionName(id))
                    else -> json("actionId" to id)
                }
            val args = json("ref" to "e7")
            if (command == "action") for (field in choice.keys()) args.put(field, choice.get(field))
            val run = contractRun(command, args)
            val target = node("e7", "Original").put("actions", JSONArray(listOf(NodeFacts.actionFacts(id, 0, JSONArray()) { "分享" })))
            if (command == "reveal") target.put("visible", false).put("bounds", JSONArray(listOf(0, 100, 20, 100)))
            UiSemantics.project(listOf(target))
            NodeActions.validate(command, args)
            val selected = NodeActions.resolve(target, choice)
            NodeActions.requireReady(target, selected)
            run.resolve("original", target)
            run.selectAction(selected, target)
            run.begin(outcome(command, Outcome.UNKNOWN, "Platform action result pending"))
            val receipt = ActionReceipt(ActionAcceptance.Accepted(true), true)
            val result = outcome(command, receipt.classify(), data = json("platform" to receipt.json()))
            if (command == "reveal") {
                result.getJSONObject("data").put(
                    "reveal",
                    json(
                        "state" to "observed",
                        "visible" to false,
                        "bounds" to target.getJSONArray("bounds"),
                        "nonzeroBounds" to false,
                        "source" to "fresh original target",
                        "reads" to 1,
                    ),
                )
            }
            run.remember(result)
            json("name" to name, "request" to json("command" to command, "args" to args), "response" to run.response())
        }

    private fun inputResults(target: JSONObject): List<JSONObject> =
        listOf("node-touch", "coordinate-touch", "node-key-target-mismatch", "key-up-failure").map { name ->
            val command =
                when (name) {
                    "node-touch" -> "click"
                    "coordinate-touch" -> "tap"
                    else -> "key"
                }
            val args =
                when (command) {
                    "click" -> json("ref" to "e7", "touch" to true)
                    "key" -> json("ref" to "e7", "key" to "enter")
                    else -> json("point" to JSONArray(listOf(10, 20)))
                }
            val pointer = if (command != "key") PointerFixture(PointerPlan.tap(TouchPoint(10f, 20f)), command) else null
            val run = pointer?.run ?: contractRun(command, args)
            run.select(
                if (command == "click") "touch" else command,
                target.takeIf { args.has("ref") },
                args.text("key").takeIf { args.has("key") },
            )
            if (pointer != null) {
                pointer.target = coordinateTarget("controller.app", 0, 0) { emptyList() }
                pointer.execute { InputReceipt(attempted = true, returned = true) }
                return@map json("name" to name, "request" to json("command" to command, "args" to args), "response" to run.response())
            }
            val fixture = KeyFixture(KeyPlan.single(66))
            val result =
                fixture.execute(data = json("inputTarget" to InputTarget("pkg", 10089, "node", 0, 0).json())) { frame ->
                    if (name == "node-key-target-mismatch") {
                        InputReceipt(attempted = true, mismatch = true)
                    } else {
                        InputReceipt(attempted = true, returned = frame.stroke.action == 0)
                    }
                }
            run.begin(result)
            run.remember(result)
            json("name" to name, "request" to json("command" to command, "args" to args), "response" to run.response())
        }

    private fun coordinateAdmissionResults(): List<JSONObject> =
        listOf("coordinate-protected", "coordinate-inspection-failed", "node-touch-protected").map { name ->
            val command = if (name == "node-touch-protected") "click" else "tap"
            val args = if (command == "click") json("ref" to "e7", "touch" to true) else json("point" to JSONArray(listOf(10, 20)))
            val run = contractRun(command, args)
            run.select(if (command == "click") "touch" else command)
            val failure =
                try {
                    coordinateTarget("controller.app", 0, 0) {
                        if (name == "coordinate-inspection-failed") error("Task query failed")
                        listOf(
                            LiveTaskFact(
                                3,
                                0,
                                0,
                                true,
                                "controller.app/Management",
                                "settings.app/Accessibility",
                                null,
                                null,
                                null,
                                null,
                            ),
                        )
                    }
                    error("Self-protection must refuse this coordinate request")
                } catch (error: Exception) {
                    error
                }
            run.remember(run.failure(failure))
            json("name" to name, "request" to json("command" to command, "args" to args), "response" to run.response())
        }

    private fun scrollUntilResults(): List<JSONObject> {
        val names =
            listOf(
                "initial-found",
                "last-step-found",
                "next-step-not-sent",
                "route-unavailable",
                "platform-unknown",
                "callback-protocol",
                "final-check-unavailable",
                "initial-incomplete",
                "contains-multiple",
                "contains-partial-found",
            )
        return names.map { name ->
            val initial = scrollTree(found = name in listOf("initial-found", "contains-multiple"))
            val original = initial.getJSONArray("nodes").getJSONObject(1)
            val container = ScrollContainer(initial, original)
            val args =
                scrollArgs(
                    if (name ==
                        "last-step-found"
                    ) {
                        1
                    } else {
                        2
                    },
                ).put("scope", JSONObject()).put("timeoutMs", 5000).put("settleMs", 0).put("screenshot", false)
            if (name.startsWith("contains-")) {
                args.remove("selector")
                args.put("contains", "Needle")
            }
            if (name == "contains-multiple") {
                val second = node("second", "Needle too", "container").put("refAvailable", false).put("refReason", "incomplete")
                second.remove("sourceId")
                val nodes = initial.getJSONArray("nodes").objects() + second
                UiSemantics.project(nodes)
                initial.put("nodes", JSONArray(nodes))
            }
            val run = contractRun("scroll-until", args)
            run.resolve("original", original)
            val progress = ScrollProgress(container, args)
            if (name == "initial-incomplete") {
                initial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
                initial.put("partial", true)
                initial.getJSONArray("scope").getJSONObject(0).put("state", "partial")
                initial.getJSONArray("missing").put(json("ref" to "container", "unreadChildren" to 1))
            }
            progress.inspect(Result.success(initial))
            if (name == "initial-incomplete") progress.deadline()
            if (progress.needsScroll) {
                progress.nextStep(UiAction.SCROLL_FORWARD)
                run.remember(progress.result(1))
                run.select("scroll-forward", original)
                run.begin(progress.pending())
                progress.dispatched()
                val callback = if (name in listOf("platform-unknown", "callback-protocol")) null else true
                val callbackError =
                    if (name == "callback-protocol") {
                        actionCallbackProblem(Rejected("actionProtocol", "Action callback has 4 bytes of trailing data"))
                    } else {
                        null
                    }
                val receipt = ActionReceipt(ActionAcceptance.Accepted(true), callback, callbackError)
                progress.receipt(
                    outcome(
                        "scroll-forward",
                        receipt.classify(),
                        data =
                            json(
                                "platform" to receipt.json(),
                                "action" to "scroll-forward",
                            ),
                    ),
                )
                run.remember(progress.result(1))
                scrollUntilAfterReceipt(name, progress)
            }
            run.remember(
                progress.result(
                    if (name in
                        listOf("last-step-found", "next-step-not-sent", "route-unavailable", "contains-partial-found")
                    ) {
                        2
                    } else {
                        1
                    },
                ),
            )
            json(
                "name" to "scroll-until-$name",
                "request" to json("command" to run.command, "args" to copy(args)),
                "response" to run.response(),
            )
        }
    }

    private fun scrollUntilAfterReceipt(
        name: String,
        progress: ScrollProgress,
    ) {
        when (name) {
            "last-step-found" -> progress.inspect(Result.success(scrollTree(true, 2)))
            "contains-partial-found" -> {
                val partial = scrollTree(true, 2).put("partial", true)
                partial.getJSONArray("scope").getJSONObject(0).put("state", "partial")
                partial.getJSONArray("nodes").getJSONObject(1).put("childrenIncomplete", true)
                partial.getJSONArray("missing").put(json("ref" to "container", "unreadChildren" to 1))
                progress.inspect(Result.success(partial))
            }
            "next-step-not-sent", "route-unavailable" -> {
                progress.inspect(Result.success(scrollTree(false, 2)))
                progress.nextStep(UiAction.SCROLL_FORWARD)
                val error =
                    if (name == "route-unavailable") {
                        Rejected("routeUnavailable", "Original container has no advertised route")
                    } else {
                        Rejected("stale", "Original container refresh failed", subject = "ref")
                    }
                progress.failure(error)
            }
            "final-check-unavailable" -> progress.failure(Rejected("snapshotBudget", "No time for the post-scroll target check"))
        }
    }

    private fun permissionPromptResults(): List<JSONObject> =
        listOf(DisplayTarget.MAIN, DisplayTarget(DisplayKind.VIRTUAL, 7)).map { display ->
            val fixture = ActivityFixture(display)
            fixture.prepared = fixture.prepared.copy(resolvedType = null)
            fixture.run.args.put("package", fixture.handler.packageName)
            fixture.run.select("open")
            fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt))
            fixture.run.remember(fixture.execute())
            json(
                "name" to if (display.kind == DisplayKind.VIRTUAL) "open-permission-prompt-virtual" else "open-permission-prompt",
                "request" to json("command" to "open", "args" to fixture.run.args),
                "response" to fixture.run.response(),
            )
        }

    private fun permissionPromptFailureResults(): List<JSONObject> =
        listOf(
            Triple("open-permission-error-recovered", DisplayTarget.MAIN, false),
            Triple("open-permission-error-recovered-virtual", DisplayTarget(DisplayKind.VIRTUAL, 7), false),
            Triple("open-permission-error-unexpected-task-move", DisplayTarget(DisplayKind.VIRTUAL, 7), true),
        ).map { (name, display, moved) ->
            val fixture = ActivityFixture(display)
            fixture.prepared = fixture.prepared.copy(resolvedType = null)
            fixture.run.args.put("package", fixture.handler.packageName)
            fixture.run.select("open")
            fixture.promptError = IllegalStateException("Permission controller unavailable")
            fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = fixture.permissionPrompt))
            if (moved) {
                val external =
                    fixture.live(displayId = 0).copy(
                        taskId = 30,
                        baseActivity = "other.app/Other",
                        realActivity = null,
                        origActivity = null,
                        baseIntentComponent = null,
                        topActivity = "other.app/other.app.Other",
                        topActivityInfo = ActivityInfoFact("other.app", "other.app.Other", uid = 10030),
                    )
                fixture.beforeLive = listOf(external)
                fixture.afterLive = fixture.afterLive + external
                fixture.duringObservation = { fixture.afterLive = listOf(fixture.live(), external.copy(displayId = 7)) }
            } else {
                val cover = ActivityInfoFact("other.app", "other.app.Cover", uid = 10030)
                fixture.afterLive = listOf(fixture.live().copy(topActivityInfo = cover))
                fixture.duringObservation = { fixture.afterLive = listOf(fixture.live()) }
            }
            fixture.run.remember(fixture.execute())
            json(
                "name" to name,
                "request" to json("command" to "open", "args" to fixture.run.args),
                "response" to fixture.run.response(),
            )
        }

    private fun observedTargetResults(): List<JSONObject> {
        val input = FocusedInputFixture()
        input.before.getJSONArray("nodes").put(copy(input.current))
        assertNull(relocatedInput(input.before, input.after, input.original, input.args))
        val submitted = FocusedInputFixture()
        return listOf(
            Triple("fill-focused-input", copy(input.args).put("ref", "old"), input.result()),
            Triple("fill-relocated-submit", copy(submitted.args).put("ref", "old"), submitted.submitted()),
        ).map { (name, args, result) ->
            val run = contractRun(result.getString("command"), args)
            run.begin(result)
            run.remember(result)
            json("name" to name, "request" to json("command" to run.command, "args" to args), "response" to run.response())
        }
    }

    private fun resultContextSamples(): List<JSONObject> {
        fun field(
            text: String,
            ref: String = "field",
        ) = node(ref, text, "root").put("editable", true).put("hint", "Quantity")

        fun observed(
            text: String,
            sequence: Int,
        ): JSONObject {
            val nodes = listOf(node("root"), field(text))
            UiSemantics.project(nodes)
            return sampledTree(sequence, nodes).put("windows", JSONArray(listOf(observedWindow())))
        }
        val before = observed("Old", 17).put("finishedMs", 1000)
        val after = observed("New", 19).put("finishedMs", 1400)
        val original = before.getJSONArray("nodes").getJSONObject(1)
        val progress = FillProgress(original, false)
        val run = contractRun("fill", json("ref" to "field", "value" to "New"))
        run.resolve("original", original)
        run.begin(progress.pending(FillStep.FOCUS, "Focus result pending"))
        progress.started(FillStep.FOCUS)
        progress.record(FillStep.FOCUS, outcome("focus"))
        run.begin(progress.pending(FillStep.FILL, "Fill result pending"))
        progress.started(FillStep.FILL)
        progress.record(
            FillStep.FILL,
            UiVerification.verifiedResult(
                outcome("fill"),
                Verification(
                    VerificationState.MATCHES,
                    facts =
                        json(
                            "actualValue" to "New",
                        ),
                ),
            ),
        )
        run.beforeSequence = 777
        val settled = SettledSamples(before)
        settled.accept(after)
        val fill =
            PostActionObservation(
                settled.report(after, computedAtMs = 1500L),
            ).appliedTo(UiEffect.apply(progress.result(), before, after, original))
        run.remember(fill)
        val result =
            mutableListOf(
                json(
                    "name" to "fill-original-effect",
                    "request" to json("command" to "fill", "args" to json("ref" to "field", "value" to "New")),
                    "response" to run.response(),
                ),
            )
        val candidates = (1..7).map { field("Old", "candidate$it").put("refAvailable", true) }
        val root = node("root")
        UiSemantics.project(listOf(root) + candidates)
        val tree = sampledTree(nodes = listOf(root) + candidates)
        for (command in listOf("click", "fill")) {
            val error = assertThrows(Rejected::class.java) { UiRefRepair.select(original, tree) }
            val answer =
                if (command == "fill") {
                    val failure = FillProgress(null, false)
                    failure.fail(FillStep.FILL, error)
                    failure.result()
                } else {
                    contractRun(command, json("ref" to "field")).failure(error)
                }
            result.add(
                json(
                    "name" to "repair-ambiguous-$command",
                    "request" to json("command" to command, "args" to json("ref" to "field")),
                    "response" to answer,
                ),
            )
        }
        return result
    }

    private fun scrollResult(): JSONObject {
        val target =
            node("e30", "Results")
                .put("className", "androidx.recyclerview.widget.RecyclerView")
                .put("scrollable", true)
                .put("actions", testActions("page-down"))
        UiSemantics.project(listOf(target))
        assertTrue(UiAction.SCROLL_DOWN.ready(target))
        val route = requireNotNull(UiScroll.route(target, UiAction.SCROLL_DOWN))
        var now = 0L
        val run = contractRun("scroll", json("ref" to "e30", "direction" to "down"), UiBudget(5000) { now })
        run.resolve("original", target)
        run.select(UiSemantics.actionName(route), target)
        now = 5000L
        try {
            run.budget.check()
        } catch (error: Exception) {
            run.remember(run.failure(error))
        }
        return json(
            "name" to "scroll-page-not-sent",
            "request" to json("command" to run.command, "args" to copy(run.args)),
            "response" to run.response(),
        )
    }

    private fun rowResult(): JSONObject {
        val row =
            node("e20", "Option")
                .put("collectionItemInfo", json("rowIndex" to 0, "columnIndex" to 0))
                .put("refAvailable", true)
                .put("actions", testActions("click"))
        val label =
            node("e12", "Option", "e20")
                .put("refAvailable", true)
                .put("packageName", "example.options")
                .put("resourceId", "example.options:id/label")
                .put("bounds", JSONArray(listOf(0, 0, 100, 40)))
        val control = node("e13", parent = "e20").put("refAvailable", true).put("checkable", true)
        val nodes = listOf(row, label, control)
        UiSemantics.project(nodes)
        val tree = sampledTree(nodes = nodes)
        val source =
            copy(label)
                .put("ref", "e7")
                .put("sourceId", "old-label")
        val repaired = UiRefRepair.select(source, tree)
        val selection = UiAdvice.suggestedRow(tree, repaired, UiAction.CHECK)!!
        val selectedRow = selection.row
        val verifiedControl = selection.verificationControl
        val run = contractRun("check", json("ref" to "e7"))
        run.resolve("signature", repaired)
        run.select("click", selectedRow)
        val data = json("verificationTarget" to json("ref" to verifiedControl.getString("ref")))
        run.begin(outcome("check", Outcome.UNKNOWN, "Suggested row click pending", copy(data)))
        val result =
            UiVerification.verifiedResult(
                outcome("check", data = data),
                UiVerification.evaluate(UiAction.CHECK, run.args, copy(verifiedControl).put("checked", "true")),
            )
        run.remember(result)
        return json(
            "name" to "suggested-row-matches",
            "request" to json("command" to run.command, "args" to copy(run.args)),
            "response" to run.response(),
        )
    }

    private fun refRepairRefusedResult(): JSONObject {
        val snapshots = UiSnapshot()

        fun install(
            name: String,
            ref: String,
        ): JSONObject {
            val facts = node(ref, name).put("sourceId", "same-node").put("refAvailable", true).put("clickable", true)
            facts.put("actions", testActions("click"))
            UiSemantics.project(listOf(facts))
            val tree = sampledTree(sequence = if (ref == "e1") 1 else 2, nodes = listOf(facts))
            snapshots.install(SnapshotAssembly(tree, mapOf(ref to UiTarget(AccessibilityNodeInfo(), facts))), null)
            return tree
        }
        val original = install("Walking mode: ", "e1").getJSONArray("nodes").getJSONObject(0)
        val run = contractRun("click", json("ref" to original.getString("ref")))
        val error =
            assertThrows(Rejected::class.java) {
                UiRefRepair.perform(
                    snapshots,
                    run,
                    { install("Walking mode: 18 minutes", "e2").also(run::recordSample) },
                ) { target, method ->
                    run.resolve(method, target.facts)
                    throw Rejected("changed", "Original target name changed", subject = "selection")
                }
            }
        val result = run.failure(error)
        run.remember(result)
        val response = run.response()
        // The fixture checks rejection facts; normalize the measured wall-clock duration.
        response.getJSONObject("data").put("preWaitMs", 0)
        return json(
            "name" to "ref-repair-refused",
            "request" to json("command" to "click", "args" to copy(run.args)),
            "response" to response,
        )
    }

    private fun sessionManagementResults(): JSONArray {
        val owner = SessionOwner("pair", "task", "host")
        val sessions = Sessions({ 0L }) { }
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val backend = UiBackend(context, sessions, "contract-worker")
        val targets = TargetManagement(backend, sessions, java.util.concurrent.Executor { it.run() })

        fun sample(
            name: String,
            caller: SessionOwner,
            command: String,
            args: JSONObject,
        ): JSONObject =
            json(
                "name" to name,
                "request" to json("command" to command, "args" to args),
                "response" to targets.execute(caller, command, args, SystemClock.elapsedRealtime() + 5000),
            )
        return JSONArray(
            listOf(
                sample("main-created", owner, "session.open", json("replace" to false, "idleSeconds" to 600)),
                sample("main-reused", owner, "session.open", json("replace" to false, "idleSeconds" to 2)),
                sample("main-taken-over", owner.copy(name = "next"), "session.takeover", json("displayKind" to "main")),
                expiredCallerStatus(),
            ),
        )
    }

    private fun expiredCallerStatus(): JSONObject {
        var now = 0L
        val sessions = Sessions({ now }) { }
        val owner = SessionOwner("pair", "task", "host")
        sessions.openForTest(owner, idleMs = 10)
        now = 10L
        return json("name" to "caller-expired", "callerStatus" to sessions.callerStatus(owner))
    }

    private fun sessionResults(): JSONArray =
        JSONArray(
            listOf(
                json("name" to "session-closed", "response" to sessionCloseReceipt("task", UiCleanupStatus(true, null))),
                json(
                    "name" to "cleanup-unconfirmed",
                    "response" to sessionCloseReceipt("task", UiCleanupStatus(false, "UiAutomation registration release is unconfirmed")),
                ),
                json("name" to "cleanup-retried", "response" to sessionCloseReceipt(null, UiCleanupStatus(true, null))),
                json(
                    "name" to "cleanup-queued-timeout",
                    "response" to
                        sessionCloseReceipt(
                            "task",
                            UiCleanupStatus(false, null),
                            Rejected("timeout", "Request budget exhausted before session close execution finished"),
                        ),
                ),
                json(
                    "name" to "close-timeout-clean",
                    "response" to sessionCloseReceipt("task", UiCleanupStatus(true, null), Rejected("timeout", "Request budget exhausted")),
                ),
            ),
        )

    private fun outputChunks(): JSONObject {
        val store = OutputStore { 0L }
        val job = "jcontract"
        val stdout = ByteArray(Limits.CHUNK_BYTES + 7) { (it % 251).toByte() }
        val stderr = "diagnostic\n".toByteArray()
        store.add(job, CapturedStream(stdout, stdout.size.toLong(), false), CapturedStream(stderr, stderr.size.toLong(), false))
        val chunks = JSONObject()
        for ((stream, bytes) in listOf("stdout" to stdout, "stderr" to stderr)) {
            val responses = JSONArray()
            val received = ByteArrayOutputStream()
            do {
                val data = store.read(job, json("stream" to stream, "offset" to received.size()))
                assertEquals(job, data.getString("job"))
                assertEquals(received.size(), data.getInt("offset"))
                val block = Base64.getDecoder().decode(data.getString("bytes"))
                assertTrue(block.size in 1..Limits.CHUNK_BYTES)
                received.write(block)
                responses.put(outcome("job output", data = data))
            } while (received.size() < bytes.size)
            assertArrayEquals(bytes, received.toByteArray())
            chunks.put(stream, responses)
        }
        return json("job" to job, "metadata" to store.describe(job), "chunks" to chunks)
    }

    private fun fileFailures(): JSONArray {
        val beforeOpen = fileFailure("pull", "f1", false, false, false, Rejected("sessionChanged", "Lease changed"))
        val readFailed = fileFailure("pull", "f2", true, true, false, IOException("Read interrupted"))
        val publicationUnknown = fileFailure("push", "f3", true, true, true, IOException("Publication interrupted"))
        val rejected = fileFailure("push", "f4", true, true, true, Rejected("publishFailed", "Target exists"))
        return JSONArray(
            listOf(
                json("name" to "before-open", "expect" to Outcome.NOT_SENT, "response" to beforeOpen),
                json("name" to "read-failed", "expect" to Outcome.FAILED, "response" to readFailed),
                json("name" to "publication-unknown", "expect" to Outcome.UNKNOWN, "response" to publicationUnknown),
                json("name" to "publication-rejected", "expect" to Outcome.FAILED, "response" to rejected),
            ),
        )
    }

    private fun read(
        delivery: UiDelivery,
        owner: SessionOwner,
        capture: String,
        kind: String,
        multiple: Boolean,
    ): JSONObject {
        val chunks = JSONArray()
        var offset = 0
        do {
            val response =
                delivery.read(
                    owner,
                    json(
                        "capture" to capture,
                        "kind" to kind,
                        "offset" to offset,
                    ),
                )
            chunks.put(response)
            val data = response.getJSONObject("data")
            assertEquals(capture, data.getString("capture"))
            offset += Base64.getDecoder().decode(data.getString("bytes")).size
        } while (offset < data.getInt("size"))
        return json("kind" to kind, "multiple" to multiple, "chunks" to chunks).also(::decode)
    }

    private fun decode(capture: JSONObject): ByteArray {
        val chunks = capture.getJSONArray("chunks").objects()
        val first = chunks.first().getJSONObject("data")
        val multiple = capture.getBoolean("multiple")
        assertEquals(multiple, chunks.size > 1)
        val output = ByteArrayOutputStream()
        for (chunk in chunks) {
            assertEquals(setOf("command", "result", "reason", "data"), fields(chunk))
            assertEquals("ui.read", chunk.getString("command"))
            assertEquals("done", chunk.getString("result"))
            val data = chunk.getJSONObject("data")
            assertEquals("available", data.getString("state"))
            assertEquals(fields(first), fields(data))
            assertEquals(output.size(), data.getInt("offset"))
            for (field in listOf("capture", "state", "size", "sha256", "encoding", "decodedSize", "decodedSha256")) {
                assertEquals(first.get(field), data.get(field))
            }
            val bytes = Base64.getDecoder().decode(data.getString("bytes"))
            assertTrue(bytes.size in 1..Limits.UI_CHUNK_BYTES)
            if (multiple) {
                assertEquals(
                    if (chunk ===
                        chunks.last()
                    ) {
                        first.getInt("size") % Limits.UI_CHUNK_BYTES
                    } else {
                        Limits.UI_CHUNK_BYTES
                    },
                    bytes.size,
                )
            }
            output.write(bytes)
        }
        val encoded = output.toByteArray()
        assertEquals(first.getInt("size"), encoded.size)
        assertEquals(first.getString("sha256"), sha256(encoded))
        val encoding = first.getString("encoding")
        assertTrue(encoding in if (capture.getString("kind") == "image") setOf("raw") else setOf("raw", "zlib"))
        val decoded = if (encoding == "raw") encoded else InflaterInputStream(encoded.inputStream()).use { it.readBytes() }
        assertEquals(first.getInt("decodedSize"), decoded.size)
        assertEquals(first.getString("decodedSha256"), sha256(decoded))
        return decoded
    }
}
