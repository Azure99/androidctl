package com.rainng.androidctl

import org.json.JSONObject

internal class KeyFixture(
    val plan: List<KeyStroke>?,
    command: String = "key",
) {
    var time = 100L
    val sessions = Sessions({ time }) { }
    val run = UiRun(command, sessions.openForTest(SessionOwner("pair", "task", "host")), JSONObject(), UiBudget(500000) { time })
    val events = mutableListOf<KeyFrame>()

    fun execute(
        data: JSONObject = JSONObject(),
        wrap: (JSONObject) -> JSONObject = { it },
        started: () -> Unit = {},
        receipt: (KeyFrame) -> InputReceipt = { InputReceipt(attempted = true, returned = true) },
    ): JSONObject =
        KeySequence(
            run,
            data,
            plan,
            { frame ->
                val send = {
                    events.add(frame)
                    receipt(frame)
                }
                send
            },
            { run.begin(it) },
            wrap,
            started,
            { time++ },
        ).perform()
}
