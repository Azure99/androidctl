package com.rainng.androidctl

import org.json.JSONObject
import java.util.concurrent.TimeoutException

/** Owns one registration attempt and its callbacks after the connection stops being usable. */
internal class AutomationCleanup(
    private val disconnect: () -> Unit,
    private val stopCallbacks: (Long) -> Unit,
) {
    private var disconnectAttempted = false

    @Volatile private var registrationPending = false

    @Volatile private var callbacksPending = true

    @Volatile private var disconnectError: String? = null

    @Volatile private var callbackError: String? = null

    val complete: Boolean get() = !registrationPending && !callbacksPending
    val failure: String?
        get() =
            listOfNotNull(
                if (registrationPending) disconnectError else null,
                if (callbacksPending) callbackError else null,
            ).joinToString("; ").takeIf { it.isNotEmpty() }

    fun register(connect: () -> Unit) {
        registrationPending = true
        try {
            connect()
        } catch (error: Exception) {
            val cause = rootCause(error)
            if (cause !is TimeoutException) registrationPending = false
            if (cause is IllegalStateException && cause.message?.contains("already registered") == true) {
                throw Rejected(
                    "busy",
                    "Another automation tool holds the UiAutomation registration; takeover has no effect; wait for it to exit; " +
                        "if it does not exit, ask the user to stop the other automation tool",
                    subject = "automation",
                )
            }
            throw error
        }
    }

    @Synchronized fun close(deadline: Long) {
        if (registrationPending && !disconnectAttempted) {
            disconnectAttempted = true
            try {
                disconnect()
                registrationPending = false
            } catch (error: Exception) {
                disconnectError = "UiAutomation registration release is unconfirmed: ${message(error)}"
            }
        }
        if (callbacksPending) {
            try {
                stopCallbacks(deadline)
                callbacksPending = false
            } catch (error: Exception) {
                callbackError = message(error)
            }
        }
    }
}

internal data class UiCleanupStatus(
    val complete: Boolean,
    val failure: String?,
)

internal fun withUiCleanup(
    value: JSONObject,
    detail: String,
): JSONObject {
    value.getJSONObject("data").put("cleanupError", json("code" to "uiCleanup", "message" to detail))
    value.setExit(UNCERTAIN_EXIT)
    value.put("reason", cleanupGuidance(detail) + "; " + value.getString("reason"))
    return value
}
