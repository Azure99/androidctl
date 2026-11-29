package com.rainng.androidctl

internal class SessionExpiry(
    private val kind: DisplayKind,
    private val displayId: Int,
) {
    @Volatile private var taskReturn = "Task record pending"

    val virtualGuidance: String?
        get() = if (kind == DisplayKind.VIRTUAL) "To continue on the work display, use --display virtual" else null

    fun description(): String =
        if (kind == DisplayKind.VIRTUAL) {
            "Session expired after its idle timeout; work display $displayId expired; $taskReturn; $virtualGuidance"
        } else {
            "Session expired after its idle timeout"
        }

    fun recordTaskReturn(completion: Result<TaskDisposition>) {
        if (kind != DisplayKind.VIRTUAL) return
        taskReturn =
            completion.fold(
                onSuccess = { disposition ->
                    if (disposition.complete) {
                        "Task return completed"
                    } else {
                        "Task return incomplete; the work display is retained; inspect status"
                    }
                },
                onFailure = { error -> "Task return failed: ${message(error)}; inspect status" },
            )
    }
}
