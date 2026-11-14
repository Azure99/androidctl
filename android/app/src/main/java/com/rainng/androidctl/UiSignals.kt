package com.rainng.androidctl

import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.Closeable

/** The single UI executor selects one current interest before checking; callbacks only wake it. */
internal class UiSignals(
    val connection: Int,
    private val ownPackage: String,
) : Closeable {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // Java monitor wait/notify are not exposed by Any.
    private val gate = Object()
    private var protectedWindows = emptySet<Pair<Int, Int>>()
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

            val contentProblem = contentProblem(event.packageName, event.displayId, event.windowId)
            protectedWindows = emptySet()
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
