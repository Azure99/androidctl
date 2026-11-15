package com.rainng.androidctl

import android.os.SystemClock

internal fun observationDeadline(
    start: Long,
    durationMs: Long,
    operationUntil: Long,
): Long = minOf(operationUntil, start + durationMs)

internal data class CollectionDeadline(
    val until: Long,
    val source: String,
)

internal class UiBudget(
    private val responseDeadline: Long,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private val started = now()
    private var lastSampleStartedAt: Long? = null

    @Volatile private var rootReadStartedAt: Long? = null

    init {
        if (responseDeadline <= started) throw Rejected("timeout", "Request budget exhausted before UI execution")
    }

    // All platform work uses this earlier cutoff; the response and host blocks keep their reserve.
    var deadline = responseDeadline - minOf(COLD_RESERVE_MS, (responseDeadline - started) / COLD_FRACTION)
        private set

    fun reserveDelivery(sizes: List<Int>?) {
        if (sizes == null) return
        // Known capture size replaces the cold estimate with finalization and per-block delivery time.
        deadline = responseDeadline - FINALIZE_MS - deliveryReserve(sizes)
    }

    fun checkDelivery(sizes: List<Int>) {
        // Encoding has finished; only host coordination and attachment blocks still need time.
        if (now() >= responseDeadline - deliveryReserve(sizes)) throw Rejected("timeout", "Request budget exhausted")
    }

    private fun deliveryReserve(sizes: List<Int>): Long {
        val blocks = sizes.sumOf { (it + Limits.UI_CHUNK_BYTES - 1) / Limits.UI_CHUNK_BYTES }
        return HOST_MS + blocks * BLOCK_MS
    }

    fun responseRemaining(): Long =
        (responseDeadline - minOf(HOST_MS, (responseDeadline - started) / COLD_FRACTION) - now()).coerceAtLeast(0)

    fun remaining(until: Long = deadline): Long = (minOf(until, deadline) - now()).coerceAtLeast(0)

    fun currentTime(): Long = now()

    fun <T> readWindowRoot(read: () -> T): T {
        rootReadStartedAt = now()
        return try {
            read()
        } finally {
            rootReadStartedAt = null
        }
    }

    fun pendingRootReadNotice(): String? {
        val startedAt = rootReadStartedAt ?: return null
        return "Window root accessibility read is still pending after ${now() - startedAt} ms; the app may be unresponsive"
    }

    fun beginSample(
        until: Long,
        sleep: (Long) -> Unit = SystemClock::sleep,
    ): CollectionDeadline {
        val wait = minOf(nextSampleStart(), until, deadline) - now()
        if (wait > 0) sleep(wait)
        val started = now()
        if (started >= minOf(until, deadline)) throw Rejected("snapshotBudget", "Snapshot budget exhausted")
        lastSampleStartedAt = started
        return sampleDeadline(until)
    }

    fun sampleDeadline(until: Long): CollectionDeadline {
        val started = checkNotNull(lastSampleStartedAt) { "No UI sample attempt has started" }
        val sampleLimit = started + COLLECT_MS
        val end = minOf(until, deadline, sampleLimit)
        val source =
            when {
                sampleLimit < minOf(until, deadline) -> "sampleLimit"
                deadline <= until -> "request"
                else -> "observation"
            }
        return CollectionDeadline(end, source)
    }

    // Read before awaiting another check so interval waiting is not estimated as collection work.
    fun sampleWork(): Long = now() - checkNotNull(lastSampleStartedAt) { "No UI sample attempt has started" }

    private fun nextSampleStart(): Long {
        val current = now()
        return lastSampleStartedAt?.let { maxOf(current, it + SAMPLE_MS) } ?: current
    }

    fun canSample(
        previousWork: Long,
        until: Long,
    ): Boolean = previousWork <= minOf(until, deadline) - nextSampleStart()

    fun nextCheckDeadline(
        previousWork: Long,
        until: Long,
        afterSample: Boolean = false,
    ): Long {
        val checkAt = if (afterSample) nextSampleStart() else now() + SAMPLE_MS
        return minOf(checkAt, minOf(until, deadline) - previousWork)
    }

    fun check(until: Long = deadline) {
        if (remaining(until) == 0L) {
            val reason = if (until < deadline) "Local UI read budget exhausted" else "Request budget exhausted"
            throw Rejected("timeout", reason)
        }
    }

    fun pause(until: Long = deadline) {
        val wait = minOf(SAMPLE_MS, until - now(), remaining())
        if (wait > 0) SystemClock.sleep(wait)
    }

    companion object {
        private const val COLD_RESERVE_MS = 500L
        private const val COLD_FRACTION = 5L
        private const val FINALIZE_MS = 100L
        private const val HOST_MS = 200L
        private const val BLOCK_MS = 50L
        private const val COLLECT_MS = 3000L
        const val SAMPLE_MS = 250L
        const val MAX_MS = 60000L
    }
}
