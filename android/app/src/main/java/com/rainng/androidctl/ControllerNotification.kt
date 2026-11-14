package com.rainng.androidctl

internal data class ControllerNotificationContent(
    val title: String,
    val text: String,
)

// Used only on the service's main thread; a failed platform call does not publish the content.
internal class ControllerNotification {
    private var published: ControllerNotificationContent? = null

    fun publish(
        content: ControllerNotificationContent,
        send: () -> Unit,
    ) {
        if (content == published) return
        send()
        published = content
    }
}
