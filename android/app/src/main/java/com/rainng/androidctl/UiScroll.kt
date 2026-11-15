package com.rainng.androidctl

import org.json.JSONObject

internal object UiScroll {
    val directions = listOf("forward", "backward", "up", "down", "left", "right", "page-up", "page-down", "page-left", "page-right")

    private val directionalIds =
        setOf(
            android.R.id.accessibilityActionScrollUp,
            android.R.id.accessibilityActionScrollDown,
            android.R.id.accessibilityActionScrollLeft,
            android.R.id.accessibilityActionScrollRight,
            android.R.id.accessibilityActionPageUp,
            android.R.id.accessibilityActionPageDown,
            android.R.id.accessibilityActionPageLeft,
            android.R.id.accessibilityActionPageRight,
        )

    fun route(
        node: JSONObject,
        requested: UiAction,
    ): Int? {
        val actions = NodeActions.ids(node)
        if (requested.platformId in actions) return requested.platformId
        val pageId =
            when (requested) {
                UiAction.SCROLL_UP -> android.R.id.accessibilityActionPageUp
                UiAction.SCROLL_DOWN -> android.R.id.accessibilityActionPageDown
                UiAction.SCROLL_LEFT -> android.R.id.accessibilityActionPageLeft
                UiAction.SCROLL_RIGHT -> android.R.id.accessibilityActionPageRight
                else -> return null
            }
        if (pageId in actions) return pageId
        if (actions.any { it in directionalIds }) return null
        val generic = genericAction(node, requested)
        return generic?.takeIf { it.platformId in actions }?.platformId
    }

    private fun genericAction(
        node: JSONObject,
        requested: UiAction,
    ): UiAction? {
        val type = node.text("className")
        return when {
            type == "androidx.viewpager.widget.ViewPager" ->
                when (requested) {
                    UiAction.SCROLL_LEFT -> UiAction.SCROLL_BACKWARD
                    UiAction.SCROLL_RIGHT -> UiAction.SCROLL_FORWARD
                    else -> null
                }
            verticalGeneric(node) ->
                when (requested) {
                    UiAction.SCROLL_UP -> UiAction.SCROLL_BACKWARD
                    UiAction.SCROLL_DOWN -> UiAction.SCROLL_FORWARD
                    else -> null
                }
            else -> null
        }
    }

    private fun verticalGeneric(node: JSONObject): Boolean {
        val type = node.text("className")
        val collection = node.optJSONObject("collectionInfo")
        if (type == "android.widget.ScrollView" || type == "android.widget.GridView" || collection?.optInt("columns") == 1) return true
        val singleRowMultiColumn = collection != null && collection.optInt("rows") == 1 && collection.optInt("columns") > 1
        return verticalBounds(node) && !singleRowMultiColumn
    }

    @Suppress("MagicNumber") // Accessibility bounds are left/top/right/bottom coordinates.
    private fun verticalBounds(node: JSONObject): Boolean {
        val bounds = node.getJSONArray("bounds")
        val width = bounds.getLong(2) - bounds.getLong(0)
        val height = bounds.getLong(3) - bounds.getLong(1)
        return width > 0 && height > width
    }
}
