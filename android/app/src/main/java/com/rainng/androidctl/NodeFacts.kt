package com.rainng.androidctl

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

internal object NodeFacts {
    val observationFields =
        listOf(
            "text",
            "description",
            "showingHintText",
            "focused",
            "selected",
            "checked",
            "enabled",
            "visible",
            "bounds",
            "actions",
            "stateDescription",
            "roleDescription",
            "paneTitle",
            "tooltipText",
            "heading",
            "dataSensitive",
            "chromeRole",
            "targetUrl",
            "error",
            "contentInvalid",
            "rangeInfo",
            "collectionInfo",
            "collectionItemInfo",
        )

    fun bounds(rect: Rect): JSONArray = JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom))

    fun window(window: AccessibilityWindowInfo): JSONObject {
        val rect = Rect().also(window::getBoundsInScreen)
        val title = window.title?.let(::limitedText)
        return json(
            "id" to window.id,
            "displayId" to window.displayId,
            "type" to
                when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "inputMethod"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibilityOverlay"
                    AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "splitScreenDivider"
                    AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY -> "magnificationOverlay"
                    else -> window.type.toString()
                },
            "layer" to window.layer,
            "active" to window.isActive,
            "focused" to window.isFocused,
            "bounds" to bounds(rect),
            "title" to title?.first,
            "titleTruncated" to (title?.second == true),
        )
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // Keep node facts in one flat, auditable projection.
    fun read(
        node: AccessibilityNodeInfo,
        ref: String,
        parent: String?,
        windowBounds: Rect,
    ): JSONObject {
        val out = json("ref" to ref, "parent" to parent)
        val nodeBounds = Rect().also(node::getBoundsInScreen)
        val unavailable = JSONArray()

        // Text conversion and source-ID reflection can fail independently of local node facts.
        fun field(
            name: String,
            read: () -> Any?,
        ) {
            readField(out, unavailable, name, read)
        }

        fun text(
            name: String,
            value: () -> CharSequence?,
        ) = readText(out, unavailable, name, value)
        out.put("windowId", node.windowId)
        text("packageName") { node.packageName }
        text("className") { node.className }
        text("resourceId") { node.viewIdResourceName }
        text("text") { node.text }
        text("description") { node.contentDescription }
        text("hint") { node.hintText }
        text("roleDescription") { AccessibilityNodeInfoCompat.wrap(node).roleDescription }
        text("paneTitle") { node.paneTitle }
        text("tooltipText") { node.tooltipText }
        text("chromeRole") { node.extras.getCharSequence("AccessibilityNodeInfo.chromeRole") }
        text("targetUrl") { node.extras.getCharSequence("AccessibilityNodeInfo.targetUrl") }
        text("error") { node.error }
        out.put("contentInvalid", node.isContentInvalid)
        out.put("showingHintText", node.isShowingHintText)
        out.put("enabled", node.isEnabled)
        out.put("editable", node.isEditable)
        out.put("isMultiLine", node.isMultiLine)
        out.put("clickable", node.isClickable)
        out.put("longClickable", node.isLongClickable)
        out.put("scrollable", node.isScrollable)
        out.put("visible", visible(node.isVisibleToUser, nodeBounds, windowBounds))
        out.put("focused", node.isFocused)
        out.put("password", node.isPassword)
        out.put("checkable", node.isCheckable)
        @Suppress("DEPRECATION")
        val checked =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                node.checked
            } else if (node.isChecked) {
                1
            } else {
                0
            }
        out.put(
            "checked",
            when (checked) {
                0 -> "false"
                1 -> "true"
                2 -> "mixed"
                else -> checked.toString()
            },
        )
        out.put(
            "checkedModel",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) "triState" else "binary",
        )
        out.put("selected", node.isSelected)
        field("heading") { node.isHeading }
        field("dataSensitive") { node.isAccessibilityDataSensitive }
        text("stateDescription") { node.stateDescription }
        out.put("bounds", bounds(nodeBounds))
        out.put("actions", readActions(node.actionList, unavailable, { it.id }, { it.label }))
        out.put("drawingOrder", node.drawingOrder)
        out.put(
            "collectionInfo",
            node.collectionInfo?.let {
                json(
                    "rows" to it.rowCount,
                    "columns" to it.columnCount,
                    "hierarchical" to it.isHierarchical,
                    "selectionMode" to it.selectionMode,
                )
            } ?: JSONObject.NULL,
        )
        out.put(
            "collectionItemInfo",
            node.collectionItemInfo?.let {
                @Suppress("DEPRECATION")
                json(
                    "rowIndex" to it.rowIndex,
                    "rowSpan" to it.rowSpan,
                    "columnIndex" to it.columnIndex,
                    "columnSpan" to it.columnSpan,
                    "heading" to it.isHeading,
                    "selected" to it.isSelected,
                )
            } ?: JSONObject.NULL,
        )
        out.put(
            "rangeInfo",
            node.rangeInfo?.let { json("type" to it.type, "min" to it.min, "max" to it.max, "current" to it.current) }
                ?: JSONObject.NULL,
        )
        field("sourceId") {
            HiddenApi.sourceNodeId
                .invoke(node)
                ?.toString()
        }
        out.put("unavailable", unavailable)
        return out
    }

    fun visible(
        platformVisible: Boolean,
        nodeBounds: Rect,
        windowBounds: Rect,
    ): Boolean =
        platformVisible &&
            maxOf(nodeBounds.left, windowBounds.left) < minOf(nodeBounds.right, windowBounds.right) &&
            maxOf(nodeBounds.top, windowBounds.top) < minOf(nodeBounds.bottom, windowBounds.bottom)

    // Read labels after sorting so their unavailable paths have stable action indices.
    fun <T> readActions(
        actions: List<T>,
        unavailable: JSONArray,
        id: (T) -> Int,
        label: (T) -> CharSequence?,
    ): JSONArray =
        JSONArray(
            actions.sortedBy(id).mapIndexed { index, action ->
                actionFacts(id(action), index, unavailable) { label(action) }
            },
        )

    fun actionFacts(
        id: Int,
        index: Int,
        unavailable: JSONArray,
        label: () -> CharSequence?,
    ): JSONObject =
        json("id" to id, "name" to UiSemantics.actionName(id)).also {
            readText(it, unavailable, "actions[$index].label", label)
        }

    private fun readField(
        out: JSONObject,
        unavailable: JSONArray,
        path: String,
        read: () -> Any?,
    ) {
        try {
            out.put(path.substringAfterLast('.'), read() ?: JSONObject.NULL)
        } catch (error: Exception) {
            out.put(path.substringAfterLast('.'), JSONObject.NULL)
            unavailable.put(json("field" to path, "reason" to error.javaClass.simpleName))
        }
    }

    private fun readText(
        out: JSONObject,
        unavailable: JSONArray,
        path: String,
        value: () -> CharSequence?,
    ) = readField(out, unavailable, path) {
        val original = value()
        val limited = original?.let(::limitedText)
        if (limited?.second == true) {
            unavailable.put(json("field" to path, "reason" to "truncated", "length" to original.length))
        }
        limited?.first
    }

    fun limitedText(value: CharSequence): Pair<String, Boolean> {
        val encoder =
            Charsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val chars = CharBuffer.wrap(value)
        val bytes =
            ByteBuffer.allocate(
                minOf(
                    Limits.TEXT_BYTES,
                    value.length
                        .toLong()
                        .times(MAX_UTF8_BYTES_PER_CHAR)
                        .coerceAtMost(Int.MAX_VALUE.toLong())
                        .toInt(),
                ),
            )
        val result = encoder.encode(chars, bytes, true)
        bytes.flip()
        // Android's encoder can consume a code point while buffering bytes beyond the limit.
        // Drop that incomplete UTF-8 tail; malformed UTF-16 was already handled by the encoder.
        val prefix =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.IGNORE)
                .decode(bytes)
                .toString()
        return prefix to (result.isOverflow || chars.hasRemaining())
    }

    private const val MAX_UTF8_BYTES_PER_CHAR = 3
}
