package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

// Supply collected facts and distinct handles without invoking Android's collector or refresh stubs.
internal fun collectedTree(nodes: List<JSONObject>): TreeCollector {
    val budget = UiBudget(5000) { 0L }
    val collector =
        TreeCollector(
            emptyList(),
            JSONObject(),
            budget,
            "androidctl",
            CollectionDeadline(5000, "request"),
            CollectionNodes(Any(), 1, 5000, budget),
            JSONObject(),
        )
    val observation = sampledTree(nodes = nodes)
    observation.keys().forEach { collector.observation.put(it, observation.get(it)) }
    nodes.forEach { collector.targets[it.getString("ref")] = AccessibilityNodeInfo() }
    return collector
}

internal fun rootScope(
    window: Int = 1,
    packageName: String = "fixture",
): JSONArray = JSONArray(listOf(json("window" to window, "package" to packageName, "state" to "full")))

internal fun sampledTree(
    sequence: Int = 1,
    nodes: List<JSONObject> = emptyList(),
): JSONObject =
    json(
        "target" to json("displayId" to 0),
        "connection" to 1,
        "sequence" to sequence,
        "startedMs" to 10,
        "finishedMs" to 20,
        "selectionScope" to JSONObject(),
        "scope" to rootScope(),
        "partial" to false,
        "nodes" to JSONArray(nodes),
        "missing" to JSONArray(),
        "windows" to JSONArray(listOf(json("id" to 1, "content" to json("state" to "full", "packageName" to "fixture")))),
        "keyboard" to "hidden",
    )

internal fun absentWindowObservation(sequence: Int = 1): JSONObject =
    sampledTree(sequence).apply {
        for (field in listOf("nodes", "scope", "partial", "missing")) remove(field)
        put("treeRequested", true)
        put("selectionScope", json("window" to 1))
        put("windows", JSONArray(listOf(observedWindow(2).put("content", json("state" to "notRead")))))
        put("treeProblem", json("code" to "scopeUnknown", "message" to "Requested window is absent"))
    }

internal fun node(
    ref: String,
    text: String = "",
    parent: String? = null,
): JSONObject =
    json(
        "ref" to ref,
        "parent" to parent,
        "sourceId" to ref,
        "windowId" to 1,
        "bounds" to JSONArray(listOf(0, 0, 100, 100)),
        "className" to "android.widget.TextView",
        "text" to text,
        "description" to null,
        "hint" to null,
        "visible" to true,
        "enabled" to true,
        "editable" to false,
        "clickable" to false,
        "longClickable" to false,
        "checkable" to false,
        "scrollable" to false,
        "focused" to false,
        "password" to false,
        "showingHintText" to false,
        "checked" to "false",
        "checkedModel" to "binary",
        "actions" to JSONArray(),
        "collectionInfo" to null,
        "collectionItemInfo" to null,
        "unavailable" to JSONArray(),
    )

internal fun observedWindow(id: Int = 1): JSONObject =
    json(
        "id" to id,
        "displayId" to 0,
        "layer" to id,
        "type" to "application",
        "active" to true,
        "focused" to false,
        "bounds" to JSONArray(listOf(0, 0, 100, 100)),
        "title" to "",
        "titleTruncated" to false,
        "content" to json("state" to "full", "packageName" to "fixture"),
    )

internal fun scrollTree(
    found: Boolean = false,
    sequence: Int = 1,
): JSONObject {
    val nodes =
        listOf(
            node("root"),
            node("container", "Results", "root").put("scrollable", true).put("actions", testActions("scroll-forward")),
            node("inside", if (found) "Needle" else "Other", "container"),
            node("outside", "Needle", "root"),
        )
    UiSemantics.project(nodes)
    nodes.forEach { it.put("refAvailable", true) }
    return sampledTree(sequence, nodes).put("windows", JSONArray(listOf(observedWindow())))
}

internal fun scrollArgs(maxSteps: Int = 2): JSONObject =
    json("ref" to "container", "direction" to "forward", "maxSteps" to maxSteps, "selector" to json("text" to "Needle"))

private val testActionIds =
    UiAction.entries.associate { it.platformName to it.platformId } +
        mapOf(
            "clear-focus" to 2,
            "select" to 4,
            "clear-selection" to 8,
            "copy" to 16384,
            "paste" to 32768,
            "cut" to 65536,
            "set-selection" to 131072,
            "show-on-screen" to 16908342,
            "context-click" to 16908348,
            "page-up" to 16908358,
            "page-down" to 16908359,
            "page-left" to 16908360,
            "page-right" to 16908361,
        )

internal fun testActions(vararg names: String): JSONArray =
    JSONArray(
        names.mapIndexed { index, name ->
            val id = testActionIds[name] ?: name.removePrefix("action-").toInt(16)
            NodeFacts.actionFacts(id, index, JSONArray()) { null }
        },
    )
