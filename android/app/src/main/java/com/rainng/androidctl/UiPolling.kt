package com.rainng.androidctl

import org.json.JSONObject

internal fun pollOriginal(
    budget: UiBudget,
    until: Long,
    read: (Long) -> Boolean,
    awaitNext: () -> Unit,
) {
    var first = true
    while (budget.remaining(if (first) budget.deadline else until) > 0) {
        if (read(if (first) budget.deadline else until)) return
        if (budget.remaining(until) == 0L) return
        first = false
        awaitNext()
    }
}

internal fun readWithLastNotReady(
    reason: String?,
    read: () -> JSONObject,
): JSONObject =
    try {
        read()
    } catch (error: Rejected) {
        if (error.code != "timeout" || reason == null) throw error
        throw Rejected("timeout", "${error.message}; last read: $reason", error.uncertain, error.argument, error.subject).apply {
            initCause(error)
        }
    }
