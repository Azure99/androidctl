package com.rainng.androidctl

import org.json.JSONObject
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal data class TaskReturnEventRecord(
    val name: String,
    val data: JSONObject,
)

/** Executes production scheduling against a caller-controlled monotonic clock. */
internal class TaskReturnFixture(
    private val runImmediateTasks: Boolean = true,
) : AbstractExecutorService(),
    ScheduledExecutorService {
    @Volatile var now = 0L
    private val callingThread = Thread.currentThread()
    private var stopped = false
    private val waiting = PriorityBlockingQueue<ScheduledCall<*>>()

    fun advanceTo(instant: Long) {
        now = instant
        while (waiting.peek()?.at?.let { it <= now } == true) waiting.remove().run()
    }

    override fun execute(command: Runnable) {
        check(!stopped)
        if (runImmediateTasks && Thread.currentThread() === callingThread) {
            command.run()
        } else {
            waiting.add(ScheduledCall(now, Callable { command.run() }))
        }
    }

    override fun schedule(
        command: Runnable,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = schedule(Callable { command.run() }, delay, unit)

    override fun <V> schedule(
        callable: Callable<V>,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<V> {
        val call = ScheduledCall(now + unit.toMillis(delay), callable)
        waiting.add(call)
        return call
    }

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = error("The task return implementation uses absolute one-shot attempts")

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = error("The task return implementation uses absolute one-shot attempts")

    override fun shutdown() {
        stopped = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        stopped = true
        waiting.clear()
        return mutableListOf()
    }

    override fun isShutdown(): Boolean = stopped

    override fun isTerminated(): Boolean = stopped

    override fun awaitTermination(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean = stopped

    private inner class ScheduledCall<V>(
        val at: Long,
        callable: Callable<V>,
    ) : FutureTask<V>(callable),
        ScheduledFuture<V> {
        override fun getDelay(unit: TimeUnit): Long = unit.convert(at - now, TimeUnit.MILLISECONDS)

        override fun compareTo(other: Delayed): Int = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
    }
}

internal class TaskReturnPowerFixture : TaskReturnPower {
    var releases = 0
        private set

    override fun release() {
        releases++
    }
}
