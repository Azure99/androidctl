package com.rainng.androidctl

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject

@SuppressLint("QueryPermissionsNeeded") // Package queries run under Shizuku shell UID 2000, not the App UID.
internal class SystemActions(
    private val ui: UiBackend,
) {
    private val packages get() = ui.packages

    @Suppress("DEPRECATION")
    fun apps(): JSONObject {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val entries = packages.queryIntentActivities(intent, 0).map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }
        return outcome(
            "apps",
            data =
                json(
                    "apps" to
                        JSONArray(
                            entries.sortedBy { it.packageName }.map {
                                json("package" to it.packageName, "name" to packages.getApplicationLabel(it).toString())
                            },
                        ),
                ),
        )
    }

    fun perform(run: UiRun): JSONObject {
        if (run.lease.target.kind == DisplayKind.VIRTUAL && run.command in setOf("home", "recents", "notifications")) {
            throw Rejected("displayUnsupported", "${run.command} supports only the main display")
        }
        run.select(run.command, key = run.args.optString("key").takeIf { run.command == "key" })
        val before = ui.snapshots.defaultBaseline(ui.connectionGeneration, run.lease.target.displayId)
        var result =
            when (run.command) {
                "open" -> return open(run)
                "notifications" -> notifications(run)
                "key", "type" -> keys(run, requestPlan(run))
                "back" -> keys(run, KeyPlan.single(KeyEvent.KEYCODE_BACK))
                "home" -> policyKey(run, KeyEvent.KEYCODE_HOME)
                "recents" -> policyKey(run, KeyEvent.KEYCODE_APP_SWITCH)
                else -> error("Unexpected system action: ${run.command}")
            }
        run.remember(result)
        if (run.mayHaveDispatched(result)) {
            val observed = ui.postAction.settle(run, before)
            result = observed.appliedTo(result)
            run.remember(result)
        }
        return result
    }

    fun requestPlan(run: UiRun): List<KeyStroke>? =
        if (run.command == "type") KeyPlan.text(run.args.getString("value")) else KeyPlan.chord(run.args.getString("key"))

    private fun notifications(run: UiRun): JSONObject {
        val automation = ui.automation(run)
        ready(run)
        ui.dispatch(run)
        val returned = automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        return outcome(
            run.command,
            if (returned) Outcome.DONE else Outcome.UNKNOWN,
            if (returned) "Platform dispatch completed" else "Platform did not confirm dispatch",
            json("platformReturned" to returned),
        )
    }

    private fun ready(run: UiRun): JSONObject {
        val state = ui.targetFacts(run)
        if (state.optInt("userId", -1) != 0) throw Rejected("userScope", "The current user must be user 0")
        ui.targetInputReady(run)
        ui.checkCurrentAndInvalidateReferences(run)
        return state
    }

    fun keys(
        run: UiRun,
        plan: List<KeyStroke>?,
        target: JSONObject? = null,
        data: JSONObject = JSONObject(),
        wrap: (JSONObject) -> JSONObject = { it },
        started: () -> Unit = {},
    ): JSONObject {
        val state = ready(run)
        val inputTarget = keyInputTarget(run, target, state)
        val sender = ui.appInput.sender(inputTarget?.uid ?: Process.INVALID_UID)
        val facts =
            copy(data).apply {
                inputTarget?.let { put("inputTarget", it.json()) }
                if (run.command == "type") put("textLength", run.args.getString("value").length)
            }
        return KeySequence(
            run,
            facts,
            plan,
            { frame ->
                val event = prepareKey(frame, state.getInt("displayId"))
                val send = { sender.send(event, frame.mode) }
                send
            },
            { pending ->
                ui.targetInputReady(run)
                ui.beginDispatch(run, pending)
            },
            wrap,
            started,
        ).perform()
    }

    private fun keyInputTarget(
        run: UiRun,
        target: JSONObject?,
        state: JSONObject,
    ): InputTarget? {
        if (target == null) {
            requireExternalInputWindow(run)
            return null
        }
        return ui.appInput.target(target.text("packageName"), "node", state.getInt("displayId"), state.getInt("userId"))
    }

    private fun policyKey(
        run: UiRun,
        code: Int,
    ): JSONObject {
        val automation = ui.automation(run)
        val display = HiddenApi.displayId
        ready(run)
        val down = SystemClock.uptimeMillis()

        fun event(action: Int): KeyEvent =
            KeyEvent(
                down,
                SystemClock.uptimeMillis(),
                action,
                code,
                0,
                0,
                -1,
                0,
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD,
            ).also { display.invoke(it, 0) }
        val pressed = event(KeyEvent.ACTION_DOWN)
        val released = event(KeyEvent.ACTION_UP)
        ui.dispatch(run, outcome(run.command, Outcome.UNKNOWN, "System policy key input pending"))
        var up = false
        val accepted =
            try {
                automation.injectInputEvent(pressed, true)
            } finally {
                up = automation.injectInputEvent(released, true)
            }
        if (!accepted || !up) {
            return outcome(run.command, Outcome.UNKNOWN, "Platform did not confirm system policy key input")
        }
        return outcome(run.command, reason = "System policy key input completed; App outcome is not verified")
    }

    @Suppress("DEPRECATION")
    private fun requireExternalInputWindow(run: UiRun) {
        val sampled = ui.platform(run).windows()
        try {
            val focused: AccessibilityWindowInfo =
                sampled.singleOrNull { it.isFocused }
                    ?: throw Rejected("sourceUnknown", "One current input-focus window is required before sending an App key")
            val root: AccessibilityNodeInfo =
                focused.root ?: throw Rejected("rootUnavailable", "Current input-focus window root is unavailable")
            requireExternalRoot(root.packageName?.toString(), ui.ownPackage)
        } finally {
            sampled.forEach { it.recycle() }
        }
    }

    private fun open(run: UiRun): JSONObject {
        ui.rememberDispatchBaseline(run)
        val before = ui.snapshots.defaultBaseline(ui.connectionGeneration, run.lease.target.displayId)
        return ActivityLaunch(run, ui.ownPackage, AndroidActivities(ui, run)) { pending ->
            ready(run)
            ui.dispatchInput(run, pending)
        }.perform { result, until ->
            ui.postAction
                .settle(run, before, operationUntil = until)
                .appliedTo(result)
                .also(run::remember)
        }
    }
}
