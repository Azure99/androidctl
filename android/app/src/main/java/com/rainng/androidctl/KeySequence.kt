package com.rainng.androidctl

import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject

internal data class KeyFrame(
    val index: Int,
    val stroke: KeyStroke,
    val downTime: Long,
    val eventTime: Long,
    val mode: Int = InputSender.WAIT_FOR_RESULT,
) {
    fun json(): JSONObject =
        json(
            "index" to index,
            "keyCode" to stroke.code,
            "action" to stroke.action,
            "metaState" to stroke.meta,
            "downTime" to downTime,
            "eventTime" to eventTime,
            "mode" to mode,
        )
}

internal fun prepareKey(
    frame: KeyFrame,
    display: Int,
): KeyEvent =
    frame.stroke.let { stroke ->
        KeyEvent(
            frame.downTime,
            frame.eventTime,
            stroke.action,
            stroke.code,
            stroke.repeat,
            stroke.meta,
            stroke.device,
            stroke.scan,
            stroke.flags,
            stroke.source,
        ).also { HiddenApi.displayId.invoke(it, display) }
    }

// One key executor owns normal segments, the possible-down set and necessary UPs.
internal class KeySequence(
    private val run: UiRun,
    private val data: JSONObject,
    private val plan: List<KeyStroke>?,
    private val prepare: (KeyFrame) -> (() -> InputReceipt),
    private val dispatch: (JSONObject) -> Unit,
    private val wrap: (JSONObject) -> JSONObject = { it },
    private val started: () -> Unit = {},
    private val now: () -> Long = SystemClock::uptimeMillis,
) {
    private val possible = linkedMapOf<Int, KeyFrame>()
    private val cleanup = JSONArray()
    private var attempted = 0
    private var returned = 0
    private var successful = 0
    private var mayHaveSent = false
    private var last: JSONObject? = null
    private var inFlight: JSONObject? = null
    private var failure: JSONObject? = null
    private var stop = "pending"
    private var state = Outcome.NOT_SENT

    fun perform(): JSONObject {
        if (plan == null) {
            stop = "unmappable"
            return result()
        }
        for ((index, stroke) in plan.withIndex()) {
            val time = now()
            val frame = KeyFrame(index, stroke, possible[stroke.code]?.downTime ?: time, time)
            if (!send(frame)) break
        }
        if (stop == "pending") {
            stop = "completed"
            state = Outcome.DONE
        }
        release()
        return result()
    }

    private fun send(frame: KeyFrame): Boolean {
        try {
            val send = prepare(frame)
            inFlight = frame.json().put("attempted", false).put("pending", true)
            dispatch(wrap(result(Outcome.UNKNOWN)))
            started()
            val previous = possible[frame.stroke.code]
            if (frame.stroke.action == KeyEvent.ACTION_DOWN) possible[frame.stroke.code] = frame
            attempted++
            state = Outcome.UNKNOWN
            inFlight =
                frame
                    .json()
                    .put("attempted", true)
                    .put("pending", true)
                    .put("callTime", now())
            remember()
            val receipt =
                try {
                    send()
                } catch (error: Exception) {
                    InputReceipt(attempted = true, error = problem(error))
                }
            record(frame, receipt, previous)
            return receipt.returned == true
        } catch (error: Exception) {
            inFlight = null
            failure =
                frame
                    .json()
                    .put("attempted", false)
                    .put("error", problem(error))
                    .put("possibleDown", JSONArray(possible.keys))
            stop = (error as? Rejected)?.code ?: "error"
            state = if (mayHaveSent) Outcome.UNKNOWN else Outcome.NOT_SENT
            remember()
            return false
        }
    }

    private fun record(
        frame: KeyFrame,
        receipt: InputReceipt,
        previous: KeyFrame?,
    ) {
        if (!receipt.attempted) attempted--
        if (!receipt.mayHaveSent && frame.stroke.action == KeyEvent.ACTION_DOWN) {
            if (previous == null) possible.remove(frame.stroke.code) else possible[frame.stroke.code] = previous
        }
        mayHaveSent = mayHaveSent || receipt.mayHaveSent
        if (receipt.returned != null) returned++
        val completed = requireNotNull(inFlight).put("pending", false).put("returnedAt", now())
        val facts = receipt.json(frame.stroke.action, frame.mode)
        for (field in facts.keys()) completed.put(field, facts.get(field))
        inFlight = null
        if (receipt.returned != null) last = copy(completed)
        if (receipt.returned == true) {
            successful++
            if (frame.stroke.action == KeyEvent.ACTION_UP) possible.remove(frame.stroke.code)
        } else {
            failure = copy(completed).put("possibleDown", JSONArray(possible.keys))
            stop = if (receipt.mismatch) "targetMismatch" else "inputUnconfirmed"
        }
        state = if (mayHaveSent) Outcome.UNKNOWN else Outcome.NOT_SENT
        remember()
    }

    private fun release() {
        for (pressed in possible.values.toList().asReversed()) {
            val stroke =
                pressed.stroke.copy(
                    action = KeyEvent.ACTION_UP,
                    meta = KeyPlan.meta(possible.keys - pressed.stroke.code),
                    repeat = 0,
                )
            val frame = KeyFrame(pressed.index, stroke, pressed.downTime, now(), InputSender.ASYNC)
            val item = frame.json().put("attempted", false).put("pending", true)
            cleanup.put(item)
            remember()
            try {
                val send = prepare(frame)
                item.put("attempted", true).put("callTime", now())
                remember()
                val receipt = send()
                val facts = receipt.json(KeyEvent.ACTION_UP, frame.mode)
                for (field in facts.keys()) item.put(field, facts.get(field))
                if (receipt.returned == true) possible.remove(stroke.code)
            } catch (error: Exception) {
                item.put("error", problem(error))
            }
            item.put("pending", false).put("returnedAt", now())
            remember()
        }
    }

    private fun remember() {
        run.remember(wrap(result()))
    }

    private fun result(resultState: String = state): JSONObject {
        val omitted = successful - if (last?.opt("returned") == true) 1 else 0
        val progress =
            json(
                "plannedEvents" to plan?.size,
                "attempted" to attempted,
                "returned" to returned,
                "successfulPrefix" to if (successful > 0) JSONArray(listOf(0, successful - 1)) else JSONObject.NULL,
                "lastReturned" to last?.let(::copy),
                "inFlight" to inFlight?.let(::copy),
                "failure" to failure?.let(::copy),
                "stop" to stop,
                "possibleDown" to JSONArray(possible.keys),
                "cleanup" to JSONArray(cleanup.toString()),
                "omitted" to
                    json("count" to omitted, "from" to if (omitted > 0) 0 else null, "through" to if (omitted > 0) omitted - 1 else null),
            )
        return outcome(
            run.command,
            resultState,
            if (resultState == Outcome.DONE) "Platform key dispatch returned; App outcome is not verified" else "Keys $stop",
            copy(data).put("keys", progress),
        )
    }
}
