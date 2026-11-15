package com.rainng.androidctl

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject

internal data class PointerFrame(
    val step: PointerStep,
    val points: List<TouchPoint>,
    val downTime: Long,
    val eventTime: Long,
    val sampledOffset: Int,
    val mode: Int,
    val keyIntervals: List<Int> = emptyList(),
) {
    fun json(): JSONObject =
        json(
            "offsetMs" to step.time,
            "sampledOffsetMs" to sampledOffset,
            "action" to step.action,
            "actionIndex" to step.actionIndex,
            "pointerIds" to JSONArray(step.ids),
            "points" to JSONArray(points.map { JSONArray(listOf(it.x, it.y)) }),
            "downTime" to downTime,
            "eventTime" to eventTime,
            "mode" to mode,
            "keyIntervals" to JSONArray(keyIntervals),
        )
}

internal interface PreparedPointer : AutoCloseable {
    fun send(): InputReceipt
}

internal fun preparePointer(
    frame: PointerFrame,
    target: InputTarget,
    sender: InputSender,
): PreparedPointer {
    val properties =
        frame.step.ids.map { id ->
            MotionEvent.PointerProperties().apply {
                this.id = id
                toolType =
                    MotionEvent.TOOL_TYPE_FINGER
            }
        }
    val coordinates =
        frame.points.map { point ->
            MotionEvent.PointerCoords().apply {
                x = point.x
                y = point.y
                pressure = 1f
                size = 1f
            }
        }
    val event =
        MotionEvent.obtain(
            frame.downTime,
            frame.eventTime,
            frame.step.action or (frame.step.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            properties.size,
            properties.toTypedArray(),
            coordinates.toTypedArray(),
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    try {
        HiddenApi.displayId.invoke(event, target.displayId)
    } catch (error: Exception) {
        event.recycle()
        throw error
    }
    return object : PreparedPointer {
        override fun send(): InputReceipt = sender.send(event, frame.mode)

        override fun close() {
            event.recycle()
        }
    }
}

// The same executor owns every touch stream; the platform adapter only prepares and sends one event.
internal class PointerGesture(
    private val run: UiRun,
    private val target: InputTarget,
    private val plan: PointerPlan,
    private val prepare: (PointerFrame) -> PreparedPointer,
    private val dispatch: (JSONObject) -> Unit,
    private val now: () -> Long = SystemClock::uptimeMillis,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    private val steps = plan.steps()
    private val possible = linkedMapOf<Int, TouchPoint>()
    private var attempted = 0
    private var returned = 0
    private var successful = 0
    private var synchronous = 0
    private var queued = 0
    private var skipped = 0
    private var lastSkipped: Int? = null
    private var last: JSONObject? = null
    private var inFlight: JSONObject? = null
    private var failure: JSONObject? = null
    private var cleanup: JSONObject? = null
    private var stop = "pending"
    private var state = Outcome.NOT_SENT
    private var down = 0L
    private var preparing: JSONObject? = null
    private var nextStep: PointerStep? = null

    @Suppress("LoopWithTooManyJumpStatements") // Skip obsolete MOVE positions and stop at the first unconfirmed event.
    fun perform(): JSONObject {
        try {
            requireTime()
            down = now()
            for ((index, step) in steps.withIndex()) {
                preparing = null
                nextStep = step
                if (superseded(index, step)) {
                    skipped++
                    lastSkipped = step.time
                    continue
                }
                val frame = awaitFrame(index, step)
                preparing = frame.json()
                if (!send(frame)) break
            }
        } catch (error: Exception) {
            stop = (error as? Rejected)?.code ?: "error"
            state = if (attempted > 0) Outcome.UNKNOWN else Outcome.NOT_SENT
            val unsent =
                nextStep?.let { json("offsetMs" to it.time, "action" to it.action, "pointerIds" to JSONArray(it.ids)) } ?: JSONObject()
            failure = (preparing?.let(::copy) ?: unsent).put("attempted", false).put("error", problem(error))
            inFlight = null
            remember()
        } finally {
            if (possible.isNotEmpty()) cancel()
        }
        return result()
    }

    private fun awaitFrame(
        index: Int,
        step: PointerStep,
    ): PointerFrame {
        val wait = down + step.time - now()
        if (wait > 0) sleep(minOf(wait, run.budget.remaining()))
        run.budget.check()
        val boundary = steps.drop(index + 1).firstOrNull { it.action != PointerPlan.MOVE }?.time ?: plan.duration
        val sample =
            if (step.action == PointerPlan.MOVE) {
                maxOf(step.time, (now() - down).toInt()).coerceAtMost(boundary)
            } else {
                step.time
            }
        return frame(step, sample)
    }

    private fun superseded(
        index: Int,
        step: PointerStep,
    ): Boolean {
        val next = steps.getOrNull(index + 1)
        return step.action == PointerPlan.MOVE && next?.action == PointerPlan.MOVE && next.time <= now() - down
    }

    private fun requireTime() {
        if (plan.duration > run.budget.remaining()) {
            throw Rejected("duration", "The whole gesture duration must fit the remaining UI work budget")
        }
    }

    private fun frame(
        step: PointerStep,
        sample: Int,
    ): PointerFrame {
        val points = step.ids.map { plan.tracks[it].point(sample) }
        val intervals =
            step.ids.map { id ->
                val keys = plan.tracks[id].keys
                keys.indexOfLast { it.time <= sample }.coerceAtMost(keys.lastIndex - 1)
            }
        val mode = if (step.action == PointerPlan.MOVE) InputSender.ASYNC else InputSender.WAIT_FOR_RESULT
        return PointerFrame(step, points, down, now(), sample, mode, intervals)
    }

    private fun send(frame: PointerFrame): Boolean {
        prepare(frame).use { event ->
            val pending = frame.json().put("number", attempted + 1).put("pending", true)
            inFlight = pending
            // begin may refuse this prepared event; only the following real call owns an attempt.
            dispatch(result(Outcome.UNKNOWN))
            if (attempted == 0) requireTime()
            attempted++
            state = Outcome.UNKNOWN
            val callTime = now()
            val receipt =
                try {
                    event.send()
                } catch (error: Exception) {
                    InputReceipt(attempted = true, error = problem(error))
                }
            record(frame, receipt, callTime)
            return receipt.returned == true
        }
    }

    private fun record(
        frame: PointerFrame,
        receipt: InputReceipt,
        callTime: Long,
    ) {
        inFlight = null
        if (receipt.mayHaveSent) {
            frame.step.ids
                .zip(frame.points)
                .forEach { (id, point) -> possible[id] = point }
        }
        if (!receipt.attempted) attempted--
        if (receipt.returned != null) returned++
        val completed =
            frame
                .json()
                .put(
                    "number",
                    if (receipt.attempted) attempted else JSONObject.NULL,
                ).put("callTime", callTime)
                .put("returnedAt", now())
        val facts = receipt.json(frame.step.action, frame.mode)
        for (field in facts.keys()) completed.put(field, facts.get(field))
        if (receipt.returned != null) last = completed
        if (receipt.returned == true) {
            confirmed(frame)
        } else {
            failure = copy(completed)
            stop = "inputUnconfirmed"
            if (!receipt.attempted && attempted == 0) {
                possible.clear()
                state = Outcome.NOT_SENT
            }
        }
        remember()
    }

    private fun confirmed(frame: PointerFrame) {
        successful++
        if (frame.mode == InputSender.ASYNC) queued++ else synchronous++
        if (frame.step.action == PointerPlan.UP ||
            frame.step.action == PointerPlan.POINTER_UP
        ) {
            possible.remove(frame.step.ids[frame.step.actionIndex])
        }
        if (frame.step.action == PointerPlan.UP) {
            stop = "completed"
            state = Outcome.DONE
        }
    }

    private fun cancel() {
        val ids = possible.keys.toList()
        val step = PointerStep((now() - down).toInt(), PointerPlan.CANCEL, ids)
        val frame = PointerFrame(step, possible.values.toList(), down, now(), step.time, InputSender.ASYNC)
        cleanup = frame.json().put("attempted", false).put("pending", true)
        remember()
        try {
            prepare(frame).use { event ->
                val callTime = now()
                cleanup =
                    frame
                        .json()
                        .put("attempted", true)
                        .put("pending", true)
                        .put("callTime", callTime)
                remember()
                val receipt = event.send()
                val completed = frame.json().put("callTime", callTime).put("returnedAt", now())
                cleanup = completed
                val facts = receipt.json(PointerPlan.CANCEL, InputSender.ASYNC)
                if (facts.has("returned")) facts.put("accepted", facts.remove("returned"))
                for (field in facts.keys()) completed.put(field, facts.get(field))
            }
        } catch (error: Exception) {
            cleanup = frame.json().put("error", problem(error)).put("attempted", cleanup?.optBoolean("attempted") == true)
        }
        remember()
    }

    private fun remember() {
        run.remember(result())
    }

    private fun result(resultState: String = state): JSONObject {
        val omitted = successful - if (last?.opt("returned") == true) 1 else 0
        val pendingIds = inFlight?.optJSONArray("pointerIds")?.let { ids -> (0 until ids.length()).map(ids::getInt) }.orEmpty()
        val possibleIds = (possible.keys + pendingIds).distinct()
        val progress =
            json(
                "durationMs" to plan.duration,
                "pointerCount" to plan.tracks.size,
                "plannedEvents" to steps.size,
                "attempted" to attempted,
                "returned" to returned,
                "successfulPrefix" to if (successful > 0) JSONArray(listOf(0, successful - 1)) else JSONObject.NULL,
                "syncReturned" to synchronous,
                "asyncQueued" to queued,
                "skippedMoves" to skipped,
                "lastSkippedOffsetMs" to lastSkipped,
                "lastReturned" to last?.let(::copy),
                "inFlight" to inFlight?.let(::copy),
                "failure" to failure?.let(::copy),
                "stop" to stop,
                "possibleDown" to JSONArray(possibleIds),
                "omitted" to
                    json("count" to omitted, "from" to if (omitted > 0) 0 else null, "through" to if (omitted > 0) omitted - 1 else null),
            )
        val data = json("inputTarget" to target.json(), "gesture" to progress)
        if (run.command == "click") {
            val point =
                plan.tracks
                    .first()
                    .keys
                    .first()
                    .point
            data.put("point", JSONArray(listOf(point.x, point.y)))
        }
        cleanup?.let { data.put("cancel", copy(it)) }
        return outcome(
            run.command,
            resultState,
            if (resultState == Outcome.DONE) {
                "Platform gesture dispatch returned; App outcome is not verified"
            } else {
                "Gesture $stop"
            },
            data,
        )
    }
}
