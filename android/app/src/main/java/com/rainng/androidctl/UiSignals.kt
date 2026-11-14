package com.rainng.androidctl

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.Closeable

internal class UiSample(
    val observation: JSONObject,
    val check: UiCheck,
) {
    val scopeUnknown: Boolean get() = observation.optJSONObject("treeProblem")?.text("code") == "scopeUnknown"

    fun requireScope(): JSONObject {
        val issue = observation.optJSONObject("treeProblem")
        if (scopeUnknown) throw Rejected("scopeUnknown", requireNotNull(issue).getString("message"))
        return observation
    }
}

/** The single UI executor selects one current interest before checking; callbacks only wake it. */
internal class UiSignals(
    val connection: Int,
    private val ownPackage: String,
) : Closeable {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // Java monitor wait/notify are not exposed by Any.
    private val gate = Object()
    private var receiptSequence = 0L
    private var protectedWindows = emptySet<Pair<Int, Int>>()
    private val recent = UiRecentEvents(connection)

    fun sampleChanged(
        windows: Set<Pair<Int, Int>>,
        change: () -> Unit,
    ) = synchronized(gate) {
        change()
        protectedWindows = windows
    }

    fun contentProblem(
        packageName: CharSequence?,
        displayId: Int,
        windowId: Int,
    ): String? =
        synchronized(gate) {
            eventContentProblem(packageName, ownPackage, displayId, windowId, protectedWindows)
        }

    fun cursor(): EventCursor =
        synchronized(gate) {
            requireOpen()
            EventCursor(connection, receiptSequence)
        }

    fun recentEvents(
        start: EventCursor?,
        listenedBeforeStart: Boolean,
    ): String =
        synchronized(gate) {
            requireOpen()
            if (start != null && start.connection != connection) {
                json("state" to "unavailable", "reason" to "connectionChanged").toString()
            } else {
                recent.read(start, receiptSequence, listenedBeforeStart)
            }
        }

    fun receive(event: AccessibilityEvent) {
        synchronized(gate) {
            if (!open) return
            receiptSequence++
            val contentProblem = contentProblem(event.packageName, event.displayId, event.windowId)
            recent.project(event, receiptSequence, SystemClock.elapsedRealtime(), contentProblem)
            receive(event.eventType, event.displayId, event.windowId)
        }
    }

            protectedWindows = emptySet()
            recent.clear()
}

internal fun eventContentProblem(
    packageName: CharSequence?,
    ownPackage: String,
    displayId: Int,
    windowId: Int,
    protectedWindows: Set<Pair<Int, Int>>,
): String? =
    when {
        (displayId to windowId) in protectedWindows -> "protected"
        packageName.isNullOrEmpty() -> "sourceUnknown"
        ownPackage.contentEquals(packageName) -> "protected"
        else -> null
    }
