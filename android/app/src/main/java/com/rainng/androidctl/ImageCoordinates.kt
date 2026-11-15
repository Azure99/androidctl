package com.rainng.androidctl

import org.json.JSONObject
import kotlin.math.roundToInt

internal enum class ImageFormat(
    val wire: String,
    val mimeType: String,
) {
    JPEG("jpeg", "image/jpeg"),
    PNG("png", "image/png"),
    ;

    fun dimensions(
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        val longest = maxOf(width, height)
        if (this == PNG || longest <= PREVIEW_EDGE) return width to height
        return maxOf(1, (width.toDouble() * PREVIEW_EDGE / longest).roundToInt()) to
            maxOf(1, (height.toDouble() * PREVIEW_EDGE / longest).roundToInt())
    }

    companion object {
        private const val PREVIEW_EDGE = 1280

        fun validateRequest(
            command: String,
            args: JSONObject,
        ) {
            if (!args.has("imageFormat")) return
            if (command != "snapshot" && command != "screenshot") {
                throw Rejected("arguments", "Image format requires snapshot or screenshot")
            }
            from(args)
            if (command != "screenshot" && !args.optBoolean("screenshot")) {
                throw Rejected("arguments", "Image format requires a screenshot request")
            }
        }

        fun from(args: JSONObject): ImageFormat =
            when (args.opt("imageFormat")) {
                null, "jpeg" -> JPEG
                "png" -> PNG
                else -> throw Rejected("arguments", "Image format must be jpeg or png")
            }
    }
}

internal data class TouchPoint(
    val x: Float,
    val y: Float,
) {
    fun towards(
        to: TouchPoint,
        fraction: Float,
    ): TouchPoint = TouchPoint(x + (to.x - x) * fraction, y + (to.y - y) * fraction)
}
