package com.rainng.androidctl

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class ActionReply(
    private val deadline: Long,
    private val now: () -> Long,
) {
    private val gate = Any()
    private val delivered = CountDownLatch(1)
    private var open = true
    private var value: Result<Boolean>? = null

    fun receive(read: () -> Boolean) {
        synchronized(gate) {
            if (!open || value != null || now() > deadline) return
            val decoded =
                try {
                    Result.success(read())
                } catch (error: Exception) {
                    Result.failure(error)
                }
            if (now() <= deadline) {
                value = decoded
                delivered.countDown()
            }
        }
    }

    fun awaitResult(acceptance: ActionAcceptance): ActionReceipt {
        if (acceptance !is ActionAcceptance.Accepted || acceptance.value) {
            delivered.await(maxOf(0, deadline - now()), TimeUnit.MILLISECONDS)
        }
        return synchronized(gate) {
            open = false
            val reply = value
            ActionReceipt(acceptance, reply?.getOrNull(), reply?.exceptionOrNull()?.let(::actionCallbackProblem))
        }
    }

    fun finish() = synchronized(gate) { open = false }
}

internal const val ACTION_INTERACTION = 1

internal fun checkActionCallbackLayout(
    interaction: Int,
    remaining: Int,
) {
    if (interaction != ACTION_INTERACTION) throw Rejected("actionProtocol", "Action callback has unexpected interaction ID $interaction")
    if (remaining != 0) throw Rejected("actionProtocol", "Action callback has $remaining bytes of trailing data")
}

internal fun actionCallbackProblem(error: Throwable): JSONObject {
    val text = "Accessibility action callback could not be decoded: ${message(error)}"
    val end = text.offsetByCodePoints(0, minOf(CALLBACK_DIAGNOSTIC_POINTS, text.codePointCount(0, text.length)))
    return json("code" to "actionProtocol", "message" to text.substring(0, end)).apply {
        if (end != text.length) put("diagnosticTruncated", true)
    }
}

private const val CALLBACK_DIAGNOSTIC_POINTS = 256
