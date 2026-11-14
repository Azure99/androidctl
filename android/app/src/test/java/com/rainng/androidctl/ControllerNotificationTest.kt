package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ControllerNotificationTest {
    @Test fun onlyChangedVisibleContentIsPublished() {
        val publisher = ControllerNotification()
        val delivered = mutableListOf<ControllerNotificationContent>()
        val idle = ControllerNotificationContent("AndroidCtl", "No current control lease\nUI: 0 / Shell: 0 / File: 0")
        val active = idle.copy(text = "Control lease: host / task\nTarget: main / display 0\nUI: 0 / Shell: 1 / File: 0")
        for (content in listOf(idle, idle.copy(), active, active.copy(), active.copy(title = "AndroidCtl localized"), idle)) {
            publisher.publish(content) { delivered.add(content) }
        }
        assertEquals(listOf(idle, active, active.copy(title = "AndroidCtl localized"), idle), delivered)
    }

    @Test fun failedPlatformPublicationLeavesTheSameContentAvailableForTheNextAttempt() {
        val publisher = ControllerNotification()
        val previous = ControllerNotificationContent("AndroidCtl", "Unavailable")
        val replacement = previous.copy(text = "Control lease: host / task")
        val delivered = mutableListOf<ControllerNotificationContent>()
        publisher.publish(previous) { delivered.add(previous) }
        assertThrows(IllegalStateException::class.java) {
            publisher.publish(replacement) { error("Notification update failed") }
        }
        publisher.publish(replacement) { delivered.add(replacement) }
        publisher.publish(replacement) { error("The same visible content was already published") }
        assertEquals(listOf(previous, replacement), delivered)
    }
}
