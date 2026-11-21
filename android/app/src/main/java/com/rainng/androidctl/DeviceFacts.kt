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
    field(state, "displayInteractive") { platform("power", HiddenApi.powerInterface, HiddenApi.displayInteractive, displayId) }
    field(state, "deepIdle") { power.isDeviceIdleMode }
    field(state, "userId") { HiddenApi.currentUser.invoke(null) }
    val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
    if (display != null) {
        val size = Point()
        display.getRealSize(size)
        state
            .put("displayId", display.displayId)
            .put("displayState", display.state)
            .put("displayFlags", display.flags)
            .put("width", size.x)
            .put("height", size.y)
            .put("rotation", display.rotation)
        field(state, "alwaysUnlocked") { display.flags and HiddenApi.alwaysUnlockedFlag != 0 }
        field(state, "displayGroupId") {
            val information = HiddenApi.displayInfoConstructor.newInstance()
            if (HiddenApi.getDisplayInfo.invoke(display, information) != true) {
                throw Rejected("displayUnavailable", "Display $displayId information is unavailable")
            }
            HiddenApi.displayGroupId.getInt(information)
        }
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

internal fun requireMainSessionReady(
    state: JSONObject,
    knownPowerGroupShared: Boolean?,
) {
    requirePrimaryUser(state)
    if (state.opt("keyguardShowing") != false || state.opt("deviceLocked") != false) {
        val guidance =
            if (knownPowerGroupShared == false) {
                "Unlock the phone or use session open --display virtual"
            } else {
                "Unlock the phone to continue"
            }
        throw Rejected("inputUnavailable", "Main display is locked or its lock state is unavailable; $guidance")
    }
    if (state.optInt("displayId", Display.INVALID_DISPLAY) != Display.DEFAULT_DISPLAY ||
        state.optInt("displayState", Display.STATE_UNKNOWN) != Display.STATE_ON ||
        state.opt("displayInteractive") != true
    ) {
        throw Rejected("inputUnavailable", "Main display must be ON and interactive before opening a main-display session")
    }
}

internal fun requirePrimaryUser(state: JSONObject) {
    if (state.optInt("userId", -1) != 0) {
        throw Rejected("userScope", "Display operations require the current user to be user 0")
    }
}

internal fun requireWorkDisplayReady(
    main: JSONObject,
    target: JSONObject,
    expectedDisplayId: Int,
    powerGroupShared: Boolean,
) {
    requirePrimaryUser(main)
    requirePrimaryUser(target)
    if (expectedDisplayId <= Display.DEFAULT_DISPLAY || target.optInt("displayId", Display.INVALID_DISPLAY) != expectedDisplayId) {
        throw Rejected("inputUnavailable", "Input facts do not identify the session work display")
    }
    val shared = workDisplaySharesPowerGroup(main, target)
    if (shared != powerGroupShared) {
        throw Rejected("displayUnsupported", "The work display power group changed")
    }
    if (shared) {
        requireMainSessionReady(main, knownPowerGroupShared = true)
    } else if (target.opt("alwaysUnlocked") != true) {
        throw Rejected("displayUnsupported", "The independent work display did not retain ALWAYS_UNLOCKED")
    }
    if (target.optInt("displayState", Display.STATE_UNKNOWN) != Display.STATE_ON || target.opt("displayInteractive") != true) {
        throw Rejected("inputUnavailable", "Work display must be ON and interactive before target input")
    }
}

internal fun workDisplaySharesPowerGroup(
    main: JSONObject,
    target: JSONObject,
): Boolean {
    val mainGroup = main.optInt("displayGroupId", -1)
    val targetGroup = target.optInt("displayGroupId", -1)
    if (mainGroup < 0 || targetGroup < 0) {
        throw Rejected("displayUnsupported", "The main or work display power group could not be read")
    }
    return mainGroup == targetGroup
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
