package com.rainng.androidctl

import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.json.JSONObject

internal data class KeyStroke(
    val code: Int,
    val action: Int,
    val meta: Int = 0,
    val repeat: Int = 0,
    val device: Int = KeyCharacterMap.VIRTUAL_KEYBOARD,
    val scan: Int = 0,
    val flags: Int = KeyEvent.FLAG_FROM_SYSTEM,
    val source: Int = android.view.InputDevice.SOURCE_KEYBOARD,
)

internal object KeyPlan {
    val keys =
        mapOf(
            "enter" to KeyEvent.KEYCODE_ENTER,
            "tab" to KeyEvent.KEYCODE_TAB,
            "del" to KeyEvent.KEYCODE_DEL,
            "escape" to KeyEvent.KEYCODE_ESCAPE,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "move-home" to KeyEvent.KEYCODE_MOVE_HOME,
            "move-end" to KeyEvent.KEYCODE_MOVE_END,
            "forward-del" to KeyEvent.KEYCODE_FORWARD_DEL,
            "a" to KeyEvent.KEYCODE_A,
            "c" to KeyEvent.KEYCODE_C,
            "v" to KeyEvent.KEYCODE_V,
            "x" to KeyEvent.KEYCODE_X,
            "y" to KeyEvent.KEYCODE_Y,
            "z" to KeyEvent.KEYCODE_Z,
        )
    val modifiers =
        mapOf(
            "ctrl" to KeyEvent.KEYCODE_CTRL_LEFT,
            "alt" to KeyEvent.KEYCODE_ALT_LEFT,
            "shift" to KeyEvent.KEYCODE_SHIFT_LEFT,
        )

    fun validate(
        command: String,
        args: JSONObject,
    ) {
        if (command !in setOf("key", "type")) return
        if (!args.has("ref") && (args.optJSONObject("scope")?.length() ?: 0) > 0) {
            throw Rejected("arguments", "Scoped key or type requires a REF; omit scope for global input", argument = "scope")
        }
        if (args.has("selector")) throw Rejected("arguments", "Key and type accept only an optional explicit REF")
        if (command == "key") chord(args.optString("key"))
        if (command == "type" && (args.opt("value") !is String)) {
            throw Rejected("arguments", "Use type [REF] TEXT")
        }
    }

    fun single(code: Int): List<KeyStroke> = listOf(KeyStroke(code, KeyEvent.ACTION_DOWN), KeyStroke(code, KeyEvent.ACTION_UP))

    fun chord(value: String): List<KeyStroke> {
        val normalized = value.lowercase()
        if (value.length == 1 && value != normalized && normalized in keys) {
            throw Rejected(
                "arguments",
                "$value is ambiguous; use androidctl key $normalized or androidctl key shift+$normalized",
                argument = "key",
            )
        }
        val tokens = normalized.split('+')
        val held = tokens.dropLast(1)
        val code = keys[tokens.last()]
        if (code == null || held.any { it !in modifiers } || held.distinct().size != held.size) {
            throw Rejected(
                "arguments",
                "Use one supported editing key with distinct ctrl/alt/shift modifiers; " +
                    "for example, androidctl key enter or androidctl key ctrl+a",
                argument = "key",
            )
        }
        val pressed = mutableListOf<Int>()
        val plan = mutableListOf<KeyStroke>()
        for (token in held) {
            val modifier = modifiers.getValue(token)
            pressed.add(modifier)
            plan.add(KeyStroke(modifier, KeyEvent.ACTION_DOWN, meta(pressed)))
        }
        plan.add(KeyStroke(code, KeyEvent.ACTION_DOWN, meta(pressed)))
        plan.add(KeyStroke(code, KeyEvent.ACTION_UP, meta(pressed)))
        for (modifier in pressed.toList().asReversed()) {
            pressed.remove(modifier)
            plan.add(KeyStroke(modifier, KeyEvent.ACTION_UP, meta(pressed)))
        }
        return plan
    }

    fun text(
        value: String,
        map: (CharArray) -> Array<KeyEvent>? = { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(it) },
    ): List<KeyStroke>? =
        map(value.toCharArray())?.map { event ->
            KeyStroke(
                event.keyCode,
                event.action,
                event.metaState,
                event.repeatCount,
                event.deviceId,
                event.scanCode,
                event.flags,
                event.source,
            )
        }

    fun meta(codes: Collection<Int>): Int =
        codes.fold(0) { value, code ->
            value or
                when (code) {
                    KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                    KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
                    KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                    KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
                    KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                    KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
                    KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
                    KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
                    KeyEvent.KEYCODE_SYM -> KeyEvent.META_SYM_ON
                    KeyEvent.KEYCODE_FUNCTION -> KeyEvent.META_FUNCTION_ON
                    else -> 0
                }
        }
}
