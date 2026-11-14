package com.rainng.androidctl

import android.app.Notification
import android.view.accessibility.AccessibilityEvent
import org.json.JSONArray
import org.json.JSONObject

internal data class EventCursor(
    val connection: Int,
    val sequence: Long,
)

internal enum class EventProjection(
    val kind: String,
    val canProjectText: Boolean,
) {
    PANE("pane", true),
    WINDOW("window", false),
    NOTIFICATION_STATE("notification-state", true),
}

internal fun eventProjection(
    type: Int,
    changes: Int,
): EventProjection? {
    val paneType = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    return when {
        paneType && changes and PANE_CHANGES != 0 -> EventProjection.PANE
        type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED -> EventProjection.WINDOW
        type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> EventProjection.NOTIFICATION_STATE
        else -> null
    }
}

private const val PANE_CHANGES =
    AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE or AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED or
        AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED

/** Accessed only under its connection's UiSignals gate; retained records are immutable JSON. */
internal class UiRecentEvents(
    private val connection: Int,
) {
    private data class Record(
        val sequence: Long,
        val encoded: String,
    )

    private val records = ArrayDeque<Record>()
    private var evictedThrough = 0L

    fun project(
        event: AccessibilityEvent,
        sequence: Long,
        receivedMs: Long,
        contentProblem: String?,
    ) {
        val type = event.eventType
        val projection = eventProjection(type, event.contentChangeTypes) ?: return
        val metadata =
            json(
                "seq" to sequence,
                "receivedMs" to receivedMs,
                "eventTime" to event.eventTime,
                "type" to type,
                "displayId" to event.displayId,
                "windowId" to event.windowId,
                "contentChangeTypes" to event.contentChangeTypes,
                "windowChanges" to event.windowChanges,
                "kind" to projection.kind,
                "contentState" to (contentProblem ?: "available"),
            )
        if (contentProblem != null) {
            append(metadata)
            return
        }
        val limit = recordBudget(sequence)
        putText(metadata, "packageName", event.packageName, limit)
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val parcelable = event.parcelableData
            if (parcelable is Notification) {
                metadata.put("kind", "notification")
                metadata.put(
                    "notification",
                    json("flags" to parcelable.flags, "visibility" to parcelable.visibility, "when" to parcelable.`when`),
                )
                // Notification content and actions belong to the explicit notification channel.
                putText(metadata, "category", parcelable.category, limit)
                append(metadata)
                return
            }
            val reportedClass = event.className
            if (reportedClass != null && "android.widget.Toast".contentEquals(reportedClass)) metadata.put("kind", "toast")
        }
        if (projection.canProjectText) {
            append(metadata, event.text, event.contentDescription)
        } else {
            append(metadata)
        }
    }

    fun append(
        metadata: JSONObject,
        text: List<CharSequence?>? = null,
        description: CharSequence? = null,
    ) {
        val record = copy(metadata)
        val sequence = record.getLong("seq")
        val limit = recordBudget(sequence)
        if (description != null) putText(record, "description", description, limit)
        if (text != null) putTexts(record, text, limit)
        // Optional strings are fitted using real JSON; these small omission facts also count.
        if (jsonBytes(record) > limit) {
            record.remove("description")
            record.remove("text")
            record.remove("packageName")
            record.remove("category")
            record.put("contentOmitted", true)
        }
        records.addLast(Record(sequence, record.toString()))
        while (jsonBytes(payload(null, sequence, true)) > LIMIT) {
            evictedThrough = records.removeFirst().sequence
        }
    }

    private fun putTexts(
        record: JSONObject,
        text: List<CharSequence?>,
        limit: Int,
    ) {
        val values = JSONArray()
        record.put("text", values)
        var index = 0
        var complete = true
        while (index < text.size && complete) {
            val value = text[index]
            if (value == null) {
                values.put(JSONObject.NULL)
                complete = jsonBytes(record) <= limit
                if (!complete) {
                    values.remove(index)
                    record.put("textItemsOmitted", text.size - index)
                }
            } else {
                val prefix =
                    fitPrefix(value, limit) { candidate ->
                        values.put(index, candidate)
                        jsonBytes(record) <= limit
                    }
                val fitted = jsonBytes(record) <= limit
                complete = fitted && prefix.length == value.length
                if (!fitted) {
                    values.remove(index)
                    record.put("textItemsOmitted", text.size - index)
                } else if (!complete) {
                    record.put("textTruncated", json("index" to index, "length" to value.length))
                    record.put("textItemsOmitted", text.size - index - 1)
                    fitPrefix(value, limit) { candidate ->
                        values.put(index, candidate)
                        jsonBytes(record) <= limit
                    }
                }
            }
            index++
        }
    }

    fun read(
        start: EventCursor?,
        end: Long,
        listenedBeforeStart: Boolean,
    ): String = requireNotNull(fitRecentEvents(payload(start, end, listenedBeforeStart).toString(), LIMIT, "projectionByteLimit"))

    private fun payload(
        start: EventCursor?,
        end: Long,
        listenedBeforeStart: Boolean,
    ): JSONObject {
        val selected = records.filter { it.sequence > (start?.sequence ?: 0) && it.sequence <= end }
        return json(
            "state" to "available",
            "source" to
                json(
                    "connection" to connection,
                    "sequence" to "receipt",
                    "receivedClock" to "elapsedRealtime",
                    "eventClock" to "uptimeMillis",
                    "types" to JSONArray(listOf("notification-state", "window", "pane")),
                ),
            "range" to
                json(
                    "mode" to
                        if (start ==
                            null
                        ) {
                            "recent"
                        } else {
                            "operation"
                        },
                    "startExclusive" to (start?.sequence ?: 0),
                    "endInclusive" to end,
                    "listenedBeforeStart" to listenedBeforeStart,
                ),
            "retained" to
                json(
                    "firstSeq" to selected.firstOrNull()?.sequence,
                    "lastSeq" to selected.lastOrNull()?.sequence,
                    "evictedThrough" to evictedThrough,
                ),
            "incomplete" to (!listenedBeforeStart || (start?.sequence ?: 0) < evictedThrough),
            "events" to JSONArray(selected.map { JSONObject(it.encoded) }),
        )
    }

    private fun recordBudget(sequence: Long): Int {
        val empty = payload(null, sequence, true).put("events", JSONArray())
        // All retained sequence values are at most this receipt; account for their actual digit width.
        empty.put("retained", json("firstSeq" to sequence, "lastSeq" to sequence, "evictedThrough" to sequence))
        return LIMIT - jsonBytes(empty)
    }

    fun clear() {
        records.clear()
        evictedThrough = 0
    }

    private fun jsonBytes(value: JSONObject): Int = value.toString().toByteArray().size

    /** Fits one known text field without copying an unbounded source string. */
    private fun putText(
        target: JSONObject,
        field: String,
        source: CharSequence?,
        limit: Int,
    ): Boolean {
        if (source == null) return true
        val prefix =
            fitPrefix(source, limit) { candidate ->
                target.put(field, candidate)
                jsonBytes(target) <= limit
            }
        if (prefix.length == source.length) return true
        target.put("${field}Omitted", json("length" to source.length, "unit" to "utf16"))
        fitPrefix(source, limit) { candidate ->
            target.put(field, candidate)
            jsonBytes(target) <= limit
        }
        if (jsonBytes(target) > limit) target.remove(field)
        return false
    }

    private fun fitPrefix(
        source: CharSequence,
        limit: Int,
        fits: (String) -> Boolean,
    ): String {
        val boundaries = mutableListOf(0)
        var index = 0
        var utf8 = 0
        while (index < source.length) {
            val point = Character.codePointAt(source, index)
            val characters = Character.toChars(point)
            val bytes = String(characters).toByteArray().size
            if (utf8 + bytes > limit) break
            utf8 += bytes
            index += characters.size
            boundaries.add(index)
        }
        val candidate = source.subSequence(0, index).toString()
        if (fits(candidate)) return candidate
        var low = 0
        var high = boundaries.lastIndex
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (fits(source.subSequence(0, boundaries[middle]).toString())) low = middle else high = middle - 1
        }
        return source.subSequence(0, boundaries[low]).toString().also { fits(it) }
    }

    companion object {
        const val LIMIT = 16 * 1024
    }
}

/** Reduces only the optional event field; the directory and node/image blobs are untouched. */
internal fun fitRecentEvents(
    encoded: String,
    bytes: Int,
    reason: String,
): String? {
    if (encoded.toByteArray().size <= bytes) return encoded
    val value = JSONObject(encoded)
    val reported = value.optJSONArray("events") ?: return null
    val events =
        reported
            .objects()
            .map(::copy)
            .toMutableList()
    var contentOmitted = false
    for (event in events) {
        for (field in listOf("text", "description", "packageName", "category")) {
            if (event.has(field)) {
                event.remove(field)
                contentOmitted = true
            }
        }
    }
    val omission = json("reason" to reason, "content" to contentOmitted, "records" to 0)
    value.put("deliveryOmitted", omission)
    value.put("incomplete", true)
    value.put("events", JSONArray(events))
    var removed = 0
    while (value.toString().toByteArray().size > bytes && events.isNotEmpty()) {
        events.removeAt(0)
        removed++
        omission.put("records", removed)
        value.put("events", JSONArray(events))
    }
    val result = value.toString()
    return result.takeIf { it.toByteArray().size <= bytes }
}
