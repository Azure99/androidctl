package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal object NodeActions {
    // Android 36.1 public-final.xml; compileSdk 36 does not expose this flagged symbol.
    const val SET_EXTENDED_SELECTION = 16908383
    const val SHOW_ON_SCREEN = android.R.id.accessibilityActionShowOnScreen

    val parameterized =
        setOf(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            SET_EXTENDED_SELECTION,
            AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY,
            AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY,
            AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT,
            AccessibilityNodeInfo.ACTION_PREVIOUS_HTML_ELEMENT,
            android.R.id.accessibilityActionScrollToPosition,
            android.R.id.accessibilityActionSetProgress,
            android.R.id.accessibilityActionMoveWindow,
            android.R.id.accessibilityActionPressAndHold,
            android.R.id.accessibilityActionScrollInDirection,
        )
    val ordinaryViewActions =
        setOf(
            AccessibilityNodeInfo.ACTION_FOCUS,
            AccessibilityNodeInfo.ACTION_CLEAR_FOCUS,
            AccessibilityNodeInfo.ACTION_SELECT,
            AccessibilityNodeInfo.ACTION_CLEAR_SELECTION,
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS,
            SHOW_ON_SCREEN,
            android.R.id.accessibilityActionContextClick,
        )

    fun ids(node: JSONObject): Set<Int> =
        node
            .getJSONArray("actions")
            .objects()
            .map { it.getInt("id") }
            .toSet()

    fun independent(node: JSONObject): Boolean = ids(node).any { it !in parameterized && it !in ordinaryViewActions }

    fun validate(
        command: String,
        args: JSONObject,
    ) {
        if (command !in setOf("action", "reveal")) return
        if ((args.opt("ref") as? String).isNullOrEmpty() || args.has("selector")) {
            throw Rejected("arguments", "$command requires an explicit REF without selector flags")
        }
        val choices = listOf("actionId", "actionLabel", "actionName").count(args::has)
        if (command == "reveal") {
            if (choices != 0) throw Rejected("arguments", "reveal does not accept an action choice")
            return
        }
        if (choices != 1) {
            throw Rejected("arguments", "action requires exactly one of actionId, actionLabel and actionName")
        }
        if (args.has("actionId") && args.opt("actionId") !is Int) {
            throw Rejected("arguments", "actionId must be a signed 32-bit integer")
        }
        for (field in listOf("actionLabel", "actionName")) {
            if (args.has(field) && (args.opt(field) as? String).isNullOrEmpty()) {
                throw Rejected("arguments", "$field must be a nonempty exact string")
            }
        }
    }

    fun resolve(
        node: JSONObject,
        args: JSONObject,
    ): Int {
        val advertised = node.getJSONArray("actions").objects()
        val id =
            when {
                args.has("actionId") -> args.getInt("actionId")
                args.has("actionName") ->
                    advertised.singleOrNull { it.getString("name") == args.getString("actionName") }?.getInt("id")
                        ?: throw Rejected("actionName", "Action name must match exactly one current advertisement; select an action ID")
                else -> {
                    val incomplete =
                        node.getJSONArray("unavailable").objects().any {
                            it.text("field") == "actions" || it.text("field").startsWith("actions[")
                        }
                    if (incomplete) throw Rejected("actionLabel", "Action labels are incomplete; select an advertised action ID")
                    advertised.singleOrNull { it.opt("label") == args.getString("actionLabel") }?.getInt("id")
                        ?: throw Rejected("actionLabel", "Action label must match exactly one current advertisement; select an action ID")
                }
            }
        if (advertised.none { it.getInt("id") == id }) {
            throw Rejected("actionUnavailable", "Requested action ID is not currently advertised")
        }
        if (id in parameterized) {
            throw Rejected("actionUnsupported", "This standard action requires typed arguments and cannot use a null Bundle")
        }
        return id
    }

    fun requireReady(
        node: JSONObject,
        id: Int,
    ) {
        val reason =
            when {
                !node.getBoolean("enabled") -> "target is disabled"
                id != SHOW_ON_SCREEN && !node.getBoolean("visible") -> "target is not visible"
                id == UiAction.IME.platformId && !node.getBoolean("focused") -> "target is not input-focused"
                else -> return
            }
        throw Rejected("notReady", "Requested action is not ready: $reason")
    }
}
