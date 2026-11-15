package com.rainng.androidctl

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import org.json.JSONObject
import java.lang.reflect.Method

@Suppress("DEPRECATION")
internal fun deviceFacts(
    context: Context,
    displayId: Int = Display.DEFAULT_DISPLAY,
): JSONObject {
    val state = json("sampleMs" to SystemClock.elapsedRealtime())
    val power = context.getSystemService(PowerManager::class.java)
    field(state, "interactive") { power.isInteractive }
    field(state, "deepIdle") { power.isDeviceIdleMode }
    field(state, "userId") { HiddenApi.currentUser.invoke(null) }
    val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
    if (display != null) {
        val size = Point()
        display.getRealSize(size)
        state
            .put("displayId", display.displayId)
            .put("displayState", display.state)
            .put("width", size.x)
            .put("height", size.y)
            .put("rotation", display.rotation)
    } else {
        state.put("displayError", "Requested display $displayId is unavailable")
    }
    field(state, "keyguardShowing") { platform("window", HiddenApi.windowInterface, HiddenApi.keyguardLocked) }
    field(state, "keyguardSecure") { platform("window", HiddenApi.windowInterface, HiddenApi.keyguardSecure, 0) }
    field(state, "deviceLocked") {
        val user = state.getInt("userId")
        platform("trust", HiddenApi.trustInterface, HiddenApi.deviceLocked, user, Context.DEVICE_ID_DEFAULT)
    }
    return state
}

// Unavailable platform facts are explicit nulls with a cause.
private fun field(
    state: JSONObject,
    name: String,
    read: () -> Any?,
) {
    try {
        state.put(name, read() ?: JSONObject.NULL)
    } catch (error: Exception) {
        state.put(name, JSONObject.NULL).put("${name}Error", rootCause(error).toString())
    }
}

@Suppress("SpreadOperator") // Reflection requires varargs; each call has at most two integer arguments.
private fun platform(
    service: String,
    asInterface: Method,
    method: Method,
    vararg args: Int,
): Any? {
    val binder = HiddenApi.serviceBinder.invoke(null, service)
    val remote = asInterface.invoke(null, binder)
    return method.invoke(remote, *args.toTypedArray())
}

internal fun inputReady(state: JSONObject) {
    val unlocked = listOf("keyguardShowing", "deviceLocked").all { !state.isNull(it) && !state.getBoolean(it) }
    if (state.optInt("userId", -1) != 0 || !state.optBoolean("interactive") || !unlocked) {
        throw Rejected("inputUnavailable", "Display must be interactive and unlocked for the current user")
    }
}

internal fun mainReadyForWorkDisplay(state: JSONObject) {
    inputReady(state)
    if (state.optInt("displayState", -1) != Display.STATE_ON) {
        throw Rejected("inputUnavailable", "Main display must be ON for work display creation or input")
    }
}

internal fun clipboardLockFacts(current: () -> Unit): JSONObject {
    current()
    val user = HiddenApi.currentUser.invoke(null) as Int
    current()
    val keyguard = platform("window", HiddenApi.windowInterface, HiddenApi.keyguardLocked) as Boolean
    current()
    val locked = platform("trust", HiddenApi.trustInterface, HiddenApi.deviceLocked, user, Context.DEVICE_ID_DEFAULT) as Boolean
    return json("sampleMs" to SystemClock.elapsedRealtime(), "userId" to user, "keyguardShowing" to keyguard, "deviceLocked" to locked)
}
