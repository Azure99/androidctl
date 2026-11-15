package com.rainng.androidctl

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.Closeable

internal class UiCheck(
    val signals: UiSignals,
    val sequence: Long,
)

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
    private var open = true
    private var sequence = 0L
    private var window: Int? = null
    private var displayId = 0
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

    fun beforeCheck(
        windowId: Int?,
        displayId: Int = 0,
    ): Long =
        synchronized(gate) {
            requireOpen()
            window = windowId
            this.displayId = displayId
            sequence
        }

    fun receive(
        type: Int,
        displayId: Int,
        windowId: Int,
    ) {
        synchronized(gate) {
            if (!open || type and RELEVANT == 0) return
            if (displayId >= 0 && displayId != this.displayId) return
            val changesContext = type and CONTEXT_CHANGE != 0
            val unknownSource = displayId < 0 || windowId < 0
            if (!changesContext && !unknownSource) {
                if (window != null && windowId != window) return
            }
            sequence++
            gate.notifyAll()
        }
    }

    fun await(
        previous: Long,
        budget: UiBudget,
        until: Long,
    ) {
        synchronized(gate) {
            while (open && sequence == previous) {
                val remaining = budget.remaining(until)
                if (remaining == 0L) break
                gate.wait(remaining)
            }
            requireOpen()
        }
    }

    private fun requireOpen() {
        if (!open) throw Rejected("backendConnection", "The UI event connection has ended")
    }

    override fun close() {
        synchronized(gate) {
            open = false
            protectedWindows = emptySet()
            recent.clear()
            gate.notifyAll()
        }
    }

    private companion object {
        const val WINDOW_CHANGE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
        const val CONTEXT_CHANGE =
            WINDOW_CHANGE or AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED
        const val RELEVANT =
            CONTEXT_CHANGE or AccessibilityEvent.TYPE_VIEW_CLICKED or AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
                AccessibilityEvent.TYPE_VIEW_SELECTED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
    }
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
