package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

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

