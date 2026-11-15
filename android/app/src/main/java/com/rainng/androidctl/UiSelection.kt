package com.rainng.androidctl

import org.json.JSONObject

internal fun requireInputFocusAddress(
    original: JSONObject,
    focused: JSONObject,
): JSONObject {
    if (!focused.getBoolean("focused") ||
        focused.opt("sourceId") != original.opt("sourceId") ||
        focused.opt("windowId") != original.opt("windowId")
    ) {
        throw Rejected("inputFocus", "Current input-focus address differs from the original target")
    }
    return json("sourceId" to focused.opt("sourceId"), "windowId" to focused.opt("windowId"))
}

