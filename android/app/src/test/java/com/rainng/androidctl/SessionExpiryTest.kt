package com.rainng.androidctl

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionExpiryTest {
    @Test fun actualQueuedCleanupRecordsTasksOutsideTheSessionLockBeforeFinishing() {
        for (unavailable in listOf(false, true)) delayedCleanup(unavailable)
    }

    private fun delayedCleanup(unavailable: Boolean) {
        var now = 0L
        lateinit var backend: UiBackend
        val sessions = Sessions({ now }) { backend.clear(it) }
        val owner = SessionOwner("pair", "task", "host")
        val queryStarted = CountDownLatch(1)
        val queryReleased = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"

                override fun createPackageContext(
                    packageName: String,
                    flags: Int,
                ): Context = this
            }
        backend =
            UiBackend(context, sessions, "worker", executor) {
                assertFalse(Thread.holdsLock(sessions))
                queryStarted.countDown()
                check(queryReleased.await(5, TimeUnit.SECONDS))
                if (unavailable) error("task query failed")
                emptyList()
            }
        sessions.openForTest(owner, idleMs = 1000, target = DisplayTarget(DisplayKind.VIRTUAL, 7)).apply {
            taskHistory = DisplayTaskHistory(0)
        }
        try {
            now = 1000
            sessions.expire()
            assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
            assertTrue(sessions.callerStatus(owner).isNull("target"))
            val earlier = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
            assertTrue(earlier.message.contains("Task record pending"))
            assertFalse(backend.cleanupStatus().complete)
            queryReleased.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(backend.cleanupStatus().complete)
            val later = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
            assertTrue(later.message.contains(if (unavailable) "Task record unavailable: task query failed" else "Task record: {}"))
            assertTrue(earlier.message.contains("Task record pending"))
        } finally {
            queryReleased.countDown()
            executor.shutdownNow()
        }
    }
}
