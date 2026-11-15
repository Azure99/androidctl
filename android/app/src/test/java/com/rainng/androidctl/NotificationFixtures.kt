package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal fun notificationContractSamples(): JSONArray {
    val samples = JSONArray()

    fun sample(
        name: String,
        command: String,
        args: JSONObject = JSONObject(),
        primary: JSONObject,
    ) {
        val run = UiRun(command, Lease(1, SessionOwner("pair", "task", "Pair"), 0, 5000), args, UiBudget(5000) { 0 })
        run.remember(primary)
        samples.put(
            json(
                "name" to name,
                "request" to json("command" to command, "args" to copy(args).put("timeoutMs", 5000)),
                "response" to run.response(),
            ),
        )
    }

    fun record(
        body: String? = null,
        key: String = "0|example.notify|7|null|10123",
    ): NotificationRecord =
        object : NotificationRecord {
            override val key = key
            override val userId = 0
            override val actionCount = 1

            override fun identity(): JSONObject =
                json(
                    "key" to key,
                    "postTime" to 1770000000123L,
                    "package" to "example.notify",
                    "uid" to 10123,
                    "userId" to 0,
                    "id" to 7,
                    "tag" to null,
                    "category" to null,
                    "channel" to "messages",
                    "flags" to 0,
                    "group" to "thread",
                    "groupKey" to "0|example.notify|g:thread",
                    "overrideGroupKey" to null,
                    "isGroupSummary" to false,
                )

            override fun text(field: String): String? = if (field == "text") body else null

            override fun lines(field: String): List<String?>? = if (field == "textLines") listOf("第一行", null, "line\n2") else null

            override fun actionTitle(index: Int): String = "回复"
        }
    val source = record("正文\n第二行")
    val key = source.key
    val args = json("key" to key)
    sample("list-current", "notifications.list", primary = NotificationProjection.read("notifications.list", listOf(source)))
    sample("get-current", "notifications.get", args, NotificationProjection.read("notifications.get", listOf(source), key))
    sample("get-custom-null", "notifications.get", args, NotificationProjection.read("notifications.get", listOf(record()), key))
    sample(
        "get-text-omitted",
        "notifications.get",
        args,
        NotificationProjection.read("notifications.get", listOf(record("\u0000中😀".repeat(50000))), key),
    )
    sample("get-not-present", "notifications.get", args, NotificationProjection.read("notifications.get", emptyList(), key))
    return samples
}
