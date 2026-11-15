package com.rainng.androidctl

import org.json.JSONObject

internal object RpcMethods {
    // Short-latency scheduling includes cancellation; this is not read-only authorization.
    val QUERY_METHODS =
        setOf(
            "status",
            "job.get",
            "job.cancel",
            "file.get",
            "file.cancel",
            "output.read",
            "ui.read",
            "pair.register",
        )
    val ALLOWED_WHILE_STOPPING = setOf("job.get", "job.cancel", "output.read", "file.get", "file.cancel", "file.chunk", "file.finish")

    // UI mutation policy differs from query scheduling: wait still occupies the UI executor.
    val UI_READ_ONLY = setOf("snapshot", "locate", "wait", "screenshot", "apps", "clipboard.get") + NotificationMethods.commands
    val DEVICE_UI_COMMANDS = setOf("wake")
    val SYSTEM_ACTIONS = setOf("open", "back", "home", "recents", "notifications", "key")
    val SESSION_COMMANDS = setOf("session.open", "session.close", "session.takeover")
    val UI_COMMANDS =
        UI_READ_ONLY + DEVICE_UI_COMMANDS + SYSTEM_ACTIONS +
            ClipboardMethods.commands +
            setOf(
                "click",
                "fill",
                "check",
                "uncheck",
                "focus",
                "scroll",
                "scroll-until",
                "tap",
                "swipe",
                "timeline",
                "drag",
                "pinch",
                "type",
                "select",
                "long-click",
                "expand",
                "collapse",
                "dismiss",
                "ime",
                "action",
                "reveal",
                "range",
            )

    fun publishesObservation(
        command: String,
        args: JSONObject,
    ): Boolean =
        if (command in NotificationMethods.commands) {
            false
        } else {
            command in UI_COMMANDS &&
                !ImageRegion.requested(command, args) &&
                command != "wake" &&
                command != "apps" &&
                command !in ClipboardMethods.commands
        }
}
