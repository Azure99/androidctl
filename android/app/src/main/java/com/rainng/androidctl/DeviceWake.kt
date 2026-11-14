package com.rainng.androidctl

import android.view.Display
import android.view.KeyEvent
import org.json.JSONObject

internal class DeviceWake(
    private val run: UiRun,
    private val deviceFacts: () -> JSONObject,
    private val prepareInput: () -> ((KeyFrame) -> (() -> InputReceipt)),
    private val check: () -> Unit,
    private val pause: () -> Unit = { run.budget.pause() },
) {
    fun perform(): JSONObject {
        check()
        val state = deviceFacts()
        requireUser(state)
        if (state.isNull("interactive")) throw Rejected("stateUnknown", "Display state is unavailable")
        if (isAwake(state)) return awake(state)
        val interactive = state.getBoolean("interactive")
        val sent =
            if (interactive) {
                outcome("wake", data = json("display" to state))
            } else {
                val prepare = prepareInput()
                KeySequence(
                    run,
                    json("display" to state),
                    KeyPlan.single(KeyEvent.KEYCODE_WAKEUP),
                    prepare,
                    { pending ->
                        check()
                        requireUser(deviceFacts())
                        run.begin(pending)
                    },
                ).perform()
            }
        if (sent.getString("result") != Outcome.DONE) return sent
        val pending =
            copy(sent)
                .put("result", Outcome.UNKNOWN)
                .put(
                    "reason",
                    if (interactive) "Main display ON state was not confirmed" else "Wake input returned; display state was not confirmed",
                )
        run.remember(pending)
        while (run.budget.remaining() > 0) {
            check()
            val current = deviceFacts()
            if (isAwake(current)) return awake(current, sent)
            pending.getJSONObject("data").put("display", current)
            run.remember(pending)
            pause()
        }
        return pending
    }

    private fun isAwake(state: JSONObject): Boolean =
        state.optBoolean("interactive") && state.optInt("displayState", -1) == Display.STATE_ON

    private fun requireUser(state: JSONObject) {
        if (state.optInt("userId", -1) != 0) throw Rejected("userScope", "The current user must be user 0")
    }

    private fun awake(
        state: JSONObject,
        sent: JSONObject = outcome("wake"),
    ): JSONObject {
        val reason =
            if (state.optBoolean("keyguardShowing") || state.optBoolean("deviceLocked")) {
                "Main display is interactive and ON; user unlock required"
            } else {
                "Main display is interactive and ON"
            }
        return copy(sent).put("reason", reason).apply { getJSONObject("data").put("display", state) }
    }
}
