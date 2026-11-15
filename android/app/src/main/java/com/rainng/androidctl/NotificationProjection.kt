package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

// Native fields remain lazy so a list never materializes the full notification table as JSON.
internal interface NotificationRecord {
    val key: String
    val userId: Int
    val actionCount: Int

    fun identity(): JSONObject

    fun text(field: String): String?

    fun lines(field: String): List<String?>?

    fun actionTitle(index: Int): String?
}

internal object NotificationProjection {
    fun read(
        command: String,
        records: List<NotificationRecord>,
        key: String? = null,
    ): JSONObject {
        val supported = records.filter { it.userId == 0 || it.userId == -1 }
        val result = outcome(command)
        val data = result.getJSONObject("data")
        data
            .put("supportedCount", supported.size)
            .put("deliveredCount", 0)
            .put("omittedCount", 0)
            .put("partial", false)
        val items = JSONArray()
        data.put("notifications", items).put("omitted", JSONArray())
        // Reserve the real final wrapper and every bounded diagnostic/timing outlet.
        val budget = NotificationBytes(Limits.REPLY_JSON_BYTES - notificationEnvelopeBytes(result))
        val selected = if (key == null) supported else supported.filter { it.key == key }
        if (key != null && selected.isEmpty()) {
            return outcome(command, Outcome.FAILED, "The exact notification key was not present in this read", data)
        }
        for (record in selected) {
            val checkpoint = budget.used
            val item = projectRecord(record, command == "notifications.get", budget)
            if (item == null) {
                budget.used = checkpoint
                if (key != null) {
                    return outcome(command, Outcome.FAILED, "The exact notification identity exceeds the JSON budget", data)
                        .also {
                            data.put("partial", true).put("omittedCount", 1)
                            data.getJSONArray("omitted").put(notificationObjectOmission(1))
                        }
                }
                data.put("omittedCount", data.getInt("omittedCount") + 1)
                continue
            }
            items.put(item)
            if (item.getBoolean("partial")) data.put("partial", true)
        }
        data.put("deliveredCount", items.length())
        if (data.getInt("omittedCount") > 0) {
            data.put("partial", true)
            data.getJSONArray("omitted").put(notificationObjectOmission(data.getInt("omittedCount")))
        }
        return result
    }

    private fun projectRecord(
        record: NotificationRecord,
        detail: Boolean,
        budget: NotificationBytes,
    ): JSONObject? {
        val fields =
            if (detail) {
                listOf(
                    "title",
                    "text",
                    "bigText",
                    "subText",
                    "textLines",
                    "remoteInputHistory",
                    "actions",
                )
            } else {
                listOf("title", "text")
            }
        val identity = record.identity().put("actionCount", record.actionCount)
        val item = NotificationObject.create(identity, fields, budget) ?: return null
        for (field in if (detail) listOf("title", "text", "bigText", "subText") else listOf("title", "text")) {
            item.text(field, record.text(field))
        }
        if (detail) {
            for (field in listOf("textLines", "remoteInputHistory")) item.strings(field, record.lines(field))
            item.objects("actions", record.actionCount) { index -> projectAction(record.actionTitle(index), budget) }
        }
        return item.finish()
    }

    private fun projectAction(
        title: String?,
        budget: NotificationBytes,
    ): JSONObject? {
        val item = NotificationObject.create(JSONObject(), listOf("title"), budget) ?: return null
        item.text("title", title)
        return item.finish()
    }
}

private class NotificationBytes(
    val limit: Int,
) {
    var used = 0

    fun take(bytes: Int): Boolean {
        if (bytes > limit - used) return false
        used += bytes
        return true
    }
}

private class NotificationObject private constructor(
    private val value: JSONObject,
    private val budget: NotificationBytes,
) {
    private val omitted = JSONArray()

    fun value(
        field: String,
        content: Any?,
    ): Boolean {
        val previous = if (value.has(field)) json(field to value.get(field)).toString().toByteArray().size - 1 else 0
        val bytes = json(field to content).toString().toByteArray().size - 1 - previous
        if (!budget.take(bytes)) {
            value.remove(field)
            return false
        }
        value.put(field, content ?: JSONObject.NULL)
        return true
    }

    fun text(
        field: String,
        text: String?,
    ) {
        if (!value(field, text)) omitted.put(json("field" to field, "length" to text?.length, "unit" to "utf16", "reason" to "jsonBudget"))
    }

    fun strings(
        field: String,
        strings: List<String?>?,
    ) {
        if (strings == null) {
            text(field, null)
            return
        }
        val array = JSONArray()
        if (!value(field, array)) {
            omitArray(field, 0, strings.size)
            return
        }
        for ((index, text) in strings.withIndex()) {
            val bytes =
                JSONArray()
                    .put(text ?: JSONObject.NULL)
                    .toString()
                    .toByteArray()
                    .size - 1
            if (!budget.take(bytes)) {
                omitArray(field, index, strings.size - index)
                break
            }
            array.put(text ?: JSONObject.NULL)
        }
    }

    fun objects(
        field: String,
        count: Int,
        project: (Int) -> JSONObject?,
    ) {
        val array = JSONArray()
        if (!value(field, array)) {
            omitArray(field, 0, count)
            return
        }
        for (index in 0 until count) {
            val checkpoint = budget.used
            val item = project(index)
            if (item == null || !budget.take(1)) {
                budget.used = checkpoint
                omitArray(field, index, count - index)
                break
            }
            array.put(item)
            if (item.optBoolean("partial")) value.put("partial", true)
        }
    }

    private fun omitArray(
        field: String,
        from: Int,
        count: Int,
    ) {
        omitted.put(json("field" to field, "from" to from, "count" to count, "reason" to "jsonBudget"))
    }

    fun finish(): JSONObject = value.put("omitted", omitted).put("partial", value.optBoolean("partial") || omitted.length() > 0)

    companion object {
        fun create(
            identity: JSONObject,
            fields: List<String>,
            budget: NotificationBytes,
        ): NotificationObject? {
            // Null facts are cheap and stay exact even when a preceding text fills the budget.
            for (field in fields) identity.put(field, JSONObject.NULL)
            val omissionSpace = JSONArray()
            for (field in fields) {
                // Either omission form is smaller than this real serializer reservation.
                omissionSpace.put(
                    json(
                        "field" to field,
                        "length" to Int.MAX_VALUE,
                        "unit" to "utf16",
                        "from" to Int.MAX_VALUE,
                        "count" to Int.MAX_VALUE,
                        "reason" to "jsonBudget",
                    ),
                )
            }
            val size =
                identity.toString().toByteArray().size + json("partial" to false, "omitted" to omissionSpace).toString().toByteArray().size
            return if (budget.take(size)) NotificationObject(identity, budget) else null
        }
    }
}

internal fun notificationDiagnostic(value: String): String {
    val end = minOf(value.length, NOTIFICATION_DIAGNOSTIC_UNITS)
    val safeEnd = if (end < value.length && end > 0 && value[end - 1].isHighSurrogate()) end - 1 else end
    return value.substring(0, safeEnd)
}

internal fun notificationProblem(error: Exception): JSONObject = boundedNotificationProblem(problem(error))

private fun boundedNotificationProblem(value: JSONObject): JSONObject =
    value.apply {
        val original = getString("message")
        val originalCode = getString("code")
        put("code", notificationDiagnostic(getString("code")))
        put("message", notificationDiagnostic(original))
        if (original.length > NOTIFICATION_DIAGNOSTIC_UNITS || originalCode.length > NOTIFICATION_DIAGNOSTIC_UNITS) {
            put("diagnosticTruncated", true)
        }
    }

// Both the projection and the final receipt use the same actual serializer reservation.
internal fun notificationEnvelopeBytes(result: JSONObject): Int {
    val reserve = copy(result)
    val worstText = "\u0000".repeat(NOTIFICATION_DIAGNOSTIC_UNITS)
    reserve.put("result", Outcome.NOT_SENT).put("reason", worstText).setExit(UNCERTAIN_EXIT)
    reserve.put("error", json("code" to worstText, "message" to worstText, "diagnosticTruncated" to true))
    val data = reserve.getJSONObject("data")
    val command = result.getString("command")
    if (command in NotificationMethods.commands) {
        data.put("supportedCount", Int.MAX_VALUE).put("deliveredCount", Int.MAX_VALUE).put("omittedCount", Int.MAX_VALUE)
        data.put("omitted", JSONArray().put(notificationObjectOmission(Int.MAX_VALUE)))
    }
    val timings = mutableListOf("notificationRegisterMs", "notificationReadMs")
    for (field in timings) data.put(field, Long.MAX_VALUE)
    return json("result" to reserve).toString().toByteArray().size
}

private const val NOTIFICATION_DIAGNOSTIC_UNITS = 256

internal fun notificationObjectOmission(count: Int): JSONObject =
    json("field" to "notifications", "count" to count, "reason" to "jsonBudget")
