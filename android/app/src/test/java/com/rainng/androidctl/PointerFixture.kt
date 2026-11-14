package com.rainng.androidctl

import android.os.Process
import org.json.JSONObject

internal class PointerFixture(
    val plan: PointerPlan,
    command: String = "timeline",
) {
    var time = 0L
    val sessions = Sessions({ time }) { }
    val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
    val run = UiRun(command, lease, json("settleMs" to 0), UiBudget(100000) { time })
    var target = InputTarget(null, Process.INVALID_UID, "coordinates", 0, 0)
    val events = mutableListOf<PointerFrame>()

    fun execute(
        dispatch: (JSONObject) -> Unit = { run.begin(it) },
        receipt: (PointerFrame) -> InputReceipt = { InputReceipt(attempted = true, returned = true) },
    ): JSONObject =
        PointerGesture(
            run,
            target,
            plan,
            { frame ->
                object : PreparedPointer {
                    override fun send(): InputReceipt {
                        events.add(frame)
                        return receipt(frame)
                    }

                    override fun close() = Unit
                }
            },
            dispatch,
            { time },
            { time += it },
        ).perform()
}
