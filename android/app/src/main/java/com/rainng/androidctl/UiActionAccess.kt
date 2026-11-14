package com.rainng.androidctl

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

internal interface UiActionAccess {
    fun sample(
        run: UiRun,
        until: Long,
        before: JSONObject?,
        window: PostActionWindow?,
    ): UiSample
}

internal class AndroidUiActionAccess(
    private val ui: UiBackend,
) : UiActionAccess {
    override fun sample(
        run: UiRun,
        until: Long,
        before: JSONObject?,
        window: PostActionWindow?,
    ): UiSample = ui.sample(run, until, before, window)
}
