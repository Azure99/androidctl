package com.rainng.androidctl

import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

internal fun windowDirectory(
    windows: List<AccessibilityWindowInfo>,
    displayId: Int,
    budget: UiBudget,
): JSONObject {
    val started = budget.currentTime()
    val visible = windows
    val directory = JSONArray(visible.map { NodeFacts.window(it).put("content", json("state" to "notRead")) })
    return json(
        "startedMs" to started,
        "finishedMs" to budget.currentTime(),
        "target" to json("displayId" to displayId),
        "windows" to directory,
        "keyboard" to if (visible.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) "shown" else "hidden",
        "treeRequested" to false,
    )
}

internal fun observationSource(observation: JSONObject): JSONObject =
    JSONObject().apply {
        for (field in listOf("target", "connection", "sequence", "startedMs", "finishedMs")) {
            if (observation.has(field)) put(field, observation.get(field))
        }
    }

internal fun observationScope(observation: JSONObject): List<JSONObject> = observation.optJSONArray("scope")?.objects().orEmpty()

internal fun hasAppWindow(observation: JSONObject): Boolean =
    observation
        .optJSONArray("windows")
        ?.objects()
        .orEmpty()
        .any { it.text("type") == "application" }

internal fun baselineTiming(
    source: JSONObject,
    computedAtMs: Long,
): JSONObject =
    json(
        "baselineSequence" to source.getLong("sequence"),
        "baselineFinishedMs" to source.getLong("finishedMs"),
        "baselineAgeMs" to computedAtMs - source.getLong("finishedMs"),
        "baselineComputedAtMs" to computedAtMs,
    )

internal fun completeTree(observation: JSONObject): Boolean =
    observation.has("nodes") &&
        !observation.optBoolean("partial", true) &&
        observationScope(observation).isNotEmpty() &&
        observationScope(observation).all { it.text("state") == "full" }

internal fun usableTree(observation: JSONObject): Boolean {
    val nodes = observation.optJSONArray("nodes")?.objects().orEmpty()
    return observationScope(observation).any { root ->
        root.text("state") in listOf("full", "partial") &&
            nodes.any { it.opt("windowId") == root.opt("window") && it.isNull("parent") }
    }
}

internal fun collectionTimeTruncated(observation: JSONObject): Boolean =
    observation
        .optJSONArray("missing")
        ?.objects()
        .orEmpty()
        .any { it.text("reason") == "collectionLimit" } ||
        observation.optJSONObject("treeProblem")?.text("code") in listOf("collectionLimit", "snapshotBudget") ||
        observationScope(observation).any { it.optJSONObject("problem")?.text("code") in listOf("collectionLimit", "snapshotBudget") }

internal fun treeLimits(observation: JSONObject): Set<String> {
    val reasons =
        observation
            .optJSONArray("missing")
            ?.objects()
            .orEmpty()
            .map { it.text("reason") }
            .toMutableSet()
    observation.optJSONObject("treeProblem")?.let { reasons.add(it.text("code")) }
    for (root in observationScope(observation)) {
        root.optJSONObject("problem")?.let { reasons.add(it.text("code")) }
    }
    return setOf("nodeLimit", "treeByteLimit").filterTo(linkedSetOf()) { it in reasons }
}

internal fun treePayload(observation: JSONObject): JSONObject =
    json("source" to observationSource(observation)).apply {
        for (field in listOf("selectionScope", "scope", "display", "nodes", "missing", "partial", "collectionCutoff")) {
            if (observation.has(field)) put(field, observation.get(field))
        }
    }

internal fun windowsPayload(observation: JSONObject): JSONObject =
    json(
        "source" to observationSource(observation),
        "windows" to observation.getJSONArray("windows"),
        "keyboard" to observation.opt("keyboard"),
    )

internal fun protectedWindows(
    observation: JSONObject,
    connection: Int,
): Set<Pair<Int, Int>> =
    if (observation.optInt("connection", -1) != connection) {
        emptySet()
    } else {
        observation
            .optJSONArray("windows")
            ?.objects()
            .orEmpty()
            .filter { it.getJSONObject("content").text("state") == "protected" }
            .map { it.getInt("displayId") to it.getInt("id") }
            .toSet()
    }

internal fun requireExternalRoot(
    rootPackage: CharSequence?,
    ownPackage: String,
) {
    if (rootPackage.isNullOrEmpty()) throw Rejected("sourceUnknown", "Current window root package is unavailable")
    if (rootPackage.toString() == ownPackage) throw Rejected("protected", "AndroidCtl management UI content is protected")
}
