package com.rainng.androidctl

import org.json.JSONObject

internal enum class DisplayKind(
    val wire: String,
) {
    MAIN("main"),
    VIRTUAL("virtual"),
    ;

    companion object {
        fun requested(
            args: JSONObject,
            allowOmitted: Boolean = false,
        ): DisplayKind? {
            if (allowOmitted && !args.has("displayKind")) return null
            return entries.firstOrNull { it.wire == args.opt("displayKind") }
                ?: throw Rejected("arguments", "Specify --display main|virtual; displayKind must be main or virtual", argument = "display")
        }
    }
}

internal class DisplayTarget(
    val kind: DisplayKind,
    private val initialDisplayId: Int,
    val stream: WorkDisplay? = null,
) {
    val displayId: Int get() = stream?.displayId ?: initialDisplayId

    fun json(): JSONObject = json("kind" to kind.wire, "displayId" to displayId)

    companion object {
        val MAIN = DisplayTarget(DisplayKind.MAIN, 0)
    }
}
