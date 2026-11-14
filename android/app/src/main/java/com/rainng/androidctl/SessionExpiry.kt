package com.rainng.androidctl

internal class SessionExpiry(
    private val kind: DisplayKind,
    private val displayId: Int,
) {
    @Volatile private var taskRecord = "Task record pending"

    val virtualGuidance: String?
        get() = if (kind == DisplayKind.VIRTUAL) "To continue on the work display, use --display virtual" else null

    fun description(): String =
        if (kind == DisplayKind.VIRTUAL) {
            "Session expired after its idle timeout; work display $displayId expired; $taskRecord; $virtualGuidance"
        } else {
            "Session expired after its idle timeout"
        }

    fun recordTasks(
        lease: Lease,
        liveTasks: () -> List<LiveTaskFact>,
    ) {
        if (kind != DisplayKind.VIRTUAL) return
        taskRecord =
            try {
                val history = checkNotNull(lease.taskHistory)
                val groups = liveTasks().filter { it.displayId == displayId }.groupBy { displayTaskCategory(it, history) }
                val recorded = json()
                for ((category, tasks) in groups) {
                    val shown = boundedActivityFacts(tasks.map { displayTaskFact(it, history) })
                    recorded.put(category, shown).put(category + "Omitted", tasks.size - shown.length())
                }
                "Task record: $recorded"
            } catch (error: Exception) {
                "Task record unavailable: ${message(error)}"
            }
    }
}
