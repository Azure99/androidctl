package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor

internal data class ImageLayout(
    val facts: JSONObject?,
    val problem: JSONObject?,
)

internal data class ImageRegion(
    val requested: JSONObject,
    val native: List<Int>,
) {
    val left: Int get() = native[0]
    val top: Int get() = native[1]
    val width: Int get() = native[RIGHT] - left
    val height: Int get() = native[BOTTOM] - top

    fun metadata(
        original: JSONObject,
        id: String,
        at: Long,
        finishedMs: Long,
    ): JSONObject =
        json(
            "id" to id,
            "kind" to "crop",
            "coordinateImageId" to original.getString("id"),
            "format" to "png",
            "mimeType" to "image/png",
            "width" to width,
            "height" to height,
            "sourceWidth" to original.getInt("sourceWidth"),
            "sourceHeight" to original.getInt("sourceHeight"),
            "connection" to original.getInt("connection"),
            "target" to original.getJSONObject("target"),
            "requestedRegion" to requested,
            "region" to JSONArray(native),
            "at" to at,
            "finishedMs" to finishedMs,
            "mappingKnown" to false,
        )

    companion object {
        private val layoutFields = listOf("displayId", "width", "height", "rotation")
        private const val RIGHT = 2
        private const val BOTTOM = 3
        private const val BOUNDARIES = 4

        fun validateRequest(
            command: String,
            args: JSONObject,
        ) {
            if (command != "screenshot") return
            if (args.has("ref") && args.has("region")) throw Rejected("arguments", "Screenshot accepts either REF or region")
            if (!requested(command, args)) {
                if (args.has("image")) throw Rejected("arguments", "Image ID requires a screenshot region")
                return
            }
            if (args.has("ref") && (args.opt("ref") !is String || args.getString("ref").isEmpty())) {
                throw Rejected("arguments", "Screenshot REF must be a nonempty string")
            }
            if (args.has("image") && (args.opt("image") !is String || args.getString("image").isEmpty())) {
                throw Rejected("arguments", "Image ID must be a nonempty string")
            }
            if (args.has("region")) rectangle(args.optJSONArray("region"))
            val unsupported =
                args
                    .keys()
                    .asSequence()
                    .filter { it !in setOf("ref", "region", "image", "timeoutMs") }
                    .toList()
            if (unsupported.isNotEmpty()) throw Rejected("arguments", "Screenshot region does not accept ${unsupported.joinToString()}")
        }

        fun requested(
            command: String,
            args: JSONObject,
        ): Boolean = command == "screenshot" && (args.has("ref") || args.has("region"))

        fun layoutFacts(facts: JSONObject): JSONObject =
            JSONObject().apply {
                for (field in layoutFields) if (!facts.isNull(field)) put(field, facts.get(field))
            }

        fun capturedLayout(
            before: JSONObject,
            after: JSONObject,
            target: JSONObject,
            width: Int,
            height: Int,
        ): ImageLayout {
            val missing =
                listOf("before" to before, "after" to after).flatMap { (side, facts) ->
                    layoutFields.filter(facts::isNull).map { "$side.$it" }
                }
            val changed = layoutFields.filter { !before.isNull(it) && !after.isNull(it) && before.get(it) != after.get(it) }
            val changes = changed.joinToString { field -> "$field=${before.get(field)} to ${after.get(field)}" }
            val dimensionsMatch = before.optInt("width") == width && before.optInt("height") == height
            val reason =
                when {
                    missing.isNotEmpty() -> "Capture layout is incomplete: ${missing.joinToString()}"
                    changed.isNotEmpty() -> "Capture layout changed: $changes"
                    before.getInt("displayId") != target.getInt("displayId") -> "Capture layout does not match the source target"
                    !dimensionsMatch -> "Capture layout does not match the native image dimensions"
                    else -> null
                }
            return if (reason == null) {
                ImageLayout(layoutFacts(before), null)
            } else {
                ImageLayout(
                    null,
                    json(
                        "message" to reason,
                        "before" to before,
                        "after" to after,
                        "sourceWidth" to width,
                        "sourceHeight" to height,
                    ),
                )
            }
        }

        fun requireLayout(
            layout: ImageLayout,
            current: JSONObject,
        ) {
            val original =
                layout.facts
                    ?: throw Rejected(
                        "sourceUnknown",
                        (layout.problem?.text("message") ?: "Capture layout is unavailable") + "; take a new screenshot",
                    )
            if (layoutFields.any { current.isNull(it) || current.get(it) != original.get(it) }) {
                throw Rejected("stale", "Display layout changed or is unavailable; take a new screenshot", subject = "image")
            }
        }

        fun fromCoordinates(
            args: JSONObject,
            image: JSONObject,
        ): ImageRegion {
            val region = rectangle(args.optJSONArray("region"))
            within(region, image.getInt("width"), image.getInt("height"))
            return ImageRegion(
                json("region" to JSONArray(region)),
                scaled(region, image.getInt("width"), image.getInt("height"), image),
            )
        }

        @Suppress("ComplexCondition") // These six inequalities describe one nonempty rectangle wholly inside the native display.
        fun fromRef(
            ref: String,
            fresh: JSONObject,
            layout: JSONObject,
        ): ImageRegion {
            if (!fresh.getBoolean("visible")) {
                throw Rejected(
                    "notReady",
                    "Screenshot REF requires a visible target" + UiAdvice.visibilityAdvice(copy(fresh).put("ref", ref)),
                )
            }
            val bounds = (0 until BOUNDARIES).map(fresh.getJSONArray("bounds")::getInt)
            if (bounds[0] < 0 ||
                bounds[1] < 0 ||
                bounds[RIGHT] <= bounds[0] ||
                bounds[BOTTOM] <= bounds[1] ||
                bounds[RIGHT] > layout.getInt("width") ||
                bounds[BOTTOM] > layout.getInt("height")
            ) {
                throw Rejected(
                    "notReady",
                    "Screenshot target bounds are empty or outside the display; run snapshot or take a full screenshot",
                )
            }
            return ImageRegion(
                json("ref" to ref, "bounds" to JSONArray(bounds)),
                bounds,
            )
        }

        private fun rectangle(value: JSONArray?): List<Int> {
            if (value == null || value.length() != BOUNDARIES) {
                throw Rejected("arguments", "Region must contain four boundaries: left top right bottom", argument = "region")
            }
            if ((0 until value.length()).any { value.opt(it) !is Int }) {
                throw Rejected("arguments", "Region must contain four integer boundaries: left top right bottom", argument = "region")
            }
            val region = (0 until value.length()).map(value::getInt)
            if (region[0] < 0 || region[1] < 0) {
                throw Rejected("arguments", "Region left and top must be nonnegative", argument = "region")
            }
            if (region[RIGHT] <= region[0] || region[BOTTOM] <= region[1]) {
                throw Rejected("arguments", "Region right and bottom must exceed left and top", argument = "region")
            }
            return region
        }

        private fun within(
            region: List<Int>,
            width: Int,
            height: Int,
        ) {
            if (region[RIGHT] > width || region[BOTTOM] > height) throw Rejected("region", "Region exceeds the complete image boundaries")
        }

        private fun scaled(
            region: List<Int>,
            width: Int,
            height: Int,
            image: JSONObject,
        ): List<Int> {
            val sourceWidth = image.getInt("sourceWidth")
            val sourceHeight = image.getInt("sourceHeight")
            return listOf(
                floor(region[0].toDouble() * sourceWidth / width).toInt(),
                floor(region[1].toDouble() * sourceHeight / height).toInt(),
                ceil(region[RIGHT].toDouble() * sourceWidth / width).toInt().coerceAtMost(sourceWidth),
                ceil(region[BOTTOM].toDouble() * sourceHeight / height).toInt().coerceAtMost(sourceHeight),
            )
        }
    }
}
