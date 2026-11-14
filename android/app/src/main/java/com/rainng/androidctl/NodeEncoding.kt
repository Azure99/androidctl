package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal object NodeEncoding {
    val defaults =
        json(
            "packageName" to null,
            "className" to null,
            "resourceId" to null,
            "text" to null,
            "description" to null,
            "hint" to null,
            "roleDescription" to null,
            "paneTitle" to null,
            "tooltipText" to null,
            "chromeRole" to null,
            "targetUrl" to null,
            "error" to null,
            "stateDescription" to null,
            "collectionInfo" to null,
            "collectionItemInfo" to null,
            "rangeInfo" to null,
            "contentInvalid" to false,
            "showingHintText" to false,
            "editable" to false,
            "isMultiLine" to false,
            "clickable" to false,
            "longClickable" to false,
            "scrollable" to false,
            "focused" to false,
            "password" to false,
            "checkable" to false,
            "selected" to false,
            "heading" to false,
            "dataSensitive" to false,
            "enabled" to true,
            "visible" to true,
            "checked" to "false",
            "drawingOrder" to 0,
            "unavailable" to JSONArray(),
        )

    fun node(
        facts: JSONObject,
        includeRelations: Boolean = true,
    ): JSONObject {
        val encoded = JSONObject()
        for (field in facts.keys()) {
            val value = facts.get(field)
            val replacedRelation = !includeRelations && (field == "ref" || field == "parent")
            val isDefaultValue = defaults.has(field) && isDefault(value, defaults.get(field))
            if (replacedRelation || isDefaultValue) continue
            if (field == "actions" && value is JSONArray) {
                putActions(encoded, value)
            } else {
                encoded.put(field, value)
            }
        }
        return encoded
    }

    private fun putActions(
        encoded: JSONObject,
        actions: JSONArray,
    ) {
        val ids = JSONArray()
        val labels = JSONObject()
        for ((index, action) in actions.objects().withIndex()) {
            ids.put(action.getInt("id"))
            val label = action.get("label")
            if (label != JSONObject.NULL) labels.put(index.toString(), label)
        }
        encoded.put("actions", ids)
        if (labels.length() > 0) encoded.put("actionLabels", labels)
    }

    fun tree(payload: JSONObject): JSONObject =
        JSONObject().apply {
            for (field in payload.keys()) {
                val value =
                    if (field == "nodes") {
                        JSONArray(payload.getJSONArray(field).objects().map { node(it) })
                    } else {
                        payload.get(field)
                    }
                put(field, value)
            }
        }

    private fun isDefault(
        value: Any,
        default: Any,
    ): Boolean =
        if (value is JSONArray && default is JSONArray) {
            value.length() == 0 && default.length() == 0
        } else {
            value == default
        }
}
