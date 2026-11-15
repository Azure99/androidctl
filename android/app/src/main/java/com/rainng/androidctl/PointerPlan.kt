package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject

internal data class PointerKeyframe(
    val time: Int,
    val point: TouchPoint,
)

internal data class PointerTrack(
    val keys: List<PointerKeyframe>,
) {
    val start: Int get() = keys.first().time
    val end: Int get() = keys.last().time

    fun point(time: Int): TouchPoint {
        if (time <= start) return keys.first().point
        if (time >= end) return keys.last().point
        val index = keys.indexOfLast { it.time <= time }
        val from = keys[index]
        val to = keys[index + 1]
        return from.point.towards(to.point, (time - from.time).toFloat() / (to.time - from.time))
    }

    fun moving(time: Int): Boolean = keys.zipWithNext().any { (from, to) -> time > from.time && time <= to.time && from.point != to.point }
}

internal data class PointerStep(
    val time: Int,
    val action: Int,
    val ids: List<Int>,
    val actionIndex: Int = 0,
)

internal class PointerPlan(
    val tracks: List<PointerTrack>,
) {
    val duration: Int = tracks.maxOf { it.end }

    fun mapped(image: JSONObject): PointerPlan =
        PointerPlan(
            tracks.map { track ->
                PointerTrack(
                    track.keys.map { key ->
                        val point = key.point
                        val width = image.getInt("width")
                        val height = image.getInt("height")
                        val insideX = point.x >= 0 && point.x < width
                        val insideY = point.y >= 0 && point.y < height
                        if (!insideX || !insideY) {
                            throw Rejected("point", "Every gesture point must be inside the delivered image")
                        }
                        key.copy(
                            point =
                                TouchPoint(
                                    point.x * image.getInt("sourceWidth") / width,
                                    point.y * image.getInt("sourceHeight") / height,
                                ),
                        )
                    },
                )
            },
        )

    fun steps(): List<PointerStep> {
        val times = (0..duration step FRAME_MS).toSet() + tracks.flatMap { track -> track.keys.map { it.time } }
        val active = mutableListOf<Int>()
        val result = mutableListOf<PointerStep>()
        for (time in times.sorted()) {
            val starting = tracks.indices.filter { tracks[it].start == time }
            val ending = tracks.indices.filter { tracks[it].end == time }.reversed()
            if (starting.isEmpty() &&
                ending.isEmpty() &&
                active.any { tracks[it].moving(time) }
            ) {
                result.add(PointerStep(time, MOVE, active.toList()))
            }
            for (id in starting) {
                active.add(id)
                result.add(PointerStep(time, if (active.size == 1) DOWN else POINTER_DOWN, active.toList(), active.lastIndex))
            }
            for (id in ending) {
                result.add(PointerStep(time, if (active.size == 1) UP else POINTER_UP, active.toList(), active.indexOf(id)))
                active.remove(id)
            }
        }
        return result
    }

    @Suppress("MagicNumber") // Keyframe tuple size and the established tap/swipe duration bounds.
    companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
        const val MAX_POINTERS = 2
        const val MAX_GESTURE_MS = 60000
        private const val FRAME_MS = 16
        val COMMANDS = setOf("tap", "swipe", "timeline", "drag", "pinch")

        fun tap(point: TouchPoint): PointerPlan =
            PointerPlan(listOf(PointerTrack(listOf(PointerKeyframe(0, point), PointerKeyframe(50, point)))))

        fun request(
            command: String,
            args: JSONObject,
        ): PointerPlan {
            if (command != "tap" && command != "swipe") return parse(args.opt("pointers"))
            if (command == "tap") return tap(point(args.opt("point")))
            val duration = integer(args.opt("durationMs"), "durationMs", 50, 5000)
            val frames = JSONArray(listOf(key(0, point(args.opt("from"))), key(duration, point(args.opt("to")))))
            return parse(JSONArray(listOf(frames)))
        }

        private fun key(
            time: Int,
            point: TouchPoint,
        ): JSONArray = JSONArray(listOf(time, point.x, point.y))

        fun parse(value: Any?): PointerPlan {
            val pointers = value as? JSONArray ?: throw Rejected("arguments", "Pointers must be an array of one or two keyframe arrays")
            if (pointers.length() !in 1..MAX_POINTERS) throw Rejected("arguments", "A gesture requires one or two pointers")
            val tracks =
                (0 until pointers.length()).map { id ->
                    val keys = pointers.optJSONArray(id) ?: throw Rejected("arguments", "Each pointer must contain keyframes")
                    if (keys.length() < 2) throw Rejected("arguments", "Each pointer requires at least two keyframes")
                    val frames =
                        (0 until keys.length()).map { index ->
                            val key = keys.optJSONArray(index) ?: throw Rejected("arguments", "A keyframe must be [timeMs,x,y]")
                            if (key.length() != 3) throw Rejected("arguments", "A keyframe must be [timeMs,x,y]")
                            PointerKeyframe(
                                integer(key.opt(0), "timeMs", 0, MAX_GESTURE_MS),
                                point(JSONArray(listOf(key.opt(1), key.opt(2)))),
                            )
                        }
                    if (frames.zipWithNext().any { (a, b) ->
                            a.time >= b.time
                        }
                    ) {
                        throw Rejected("arguments", "Pointer keyframe times must strictly increase")
                    }
                    PointerTrack(frames)
                }
            val startsAtZero = tracks.first().start == 0
            val continuous = tracks.size == 1 || tracks[1].start <= tracks[0].end
            if (!startsAtZero || !continuous) {
                throw Rejected("arguments", "The first pointer must start at zero and pointer lifetimes must form one continuous stream")
            }
            return PointerPlan(tracks)
        }

        private fun point(value: Any?): TouchPoint {
            val pair = value as? JSONArray ?: throw Rejected("arguments", "A point must be [x,y]")
            if (pair.length() != 2) throw Rejected("arguments", "A point must be [x,y]")

            fun coordinate(index: Int): Float {
                val number =
                    pair.opt(index) as? Number
                        ?: throw Rejected("arguments", "Point coordinates must be finite numbers", argument = "point")
                val coordinate = number.toDouble()
                if (!coordinate.isFinite() ||
                    !coordinate.toFloat().isFinite()
                ) {
                    throw Rejected(
                        "arguments",
                        "Point coordinates must be finite display numbers; use coordinates from the current screenshot, for example, 10 20",
                        argument = "point",
                    )
                }
                return coordinate.toFloat()
            }
            return TouchPoint(coordinate(0), coordinate(1))
        }

        private fun integer(
            value: Any?,
            name: String,
            min: Int,
            max: Int,
        ): Int {
            if (value !is Int && value !is Long) throw Rejected("arguments", "$name must be an integer in $min..$max ms")
            val time = (value as Number).toLong()
            if (time !in min.toLong()..max.toLong()) throw Rejected("arguments", "$name must be an integer in $min..$max ms")
            return time.toInt()
        }
    }
}
