package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CollectionRepliesTest {
    @Test fun acceptedNullSurvivesPackagesReturningAfterTheDeadlineButAValidNodeDoesNot() {
        for (value in listOf(null, "node")) {
            var now = 0L
            val replies = CollectionReplies<String>(100) { now }
            val query = replies.query()
            query.receive { CollectionReply.Primary(value) }
            now = 100
            query.packages(arrayOf("app"))
            if (value == null) {
                assertNull(query.awaitPrimary())
            } else {
                val error = assertThrows(LocalCollectionDeadline::class.java) { query.awaitPrimary() }
                assertNull(error.replyNotice)
            }
            assertNull(replies.finish())
        }
    }

    @Test fun noPrimaryAtTheDeadlineIsALocalCutoff() {
        var now = 0L
        val replies = CollectionReplies<String>(100) { now }
        val query = replies.query()
        query.packages(arrayOf("app"))
        now = 100
        val error = assertThrows(LocalCollectionDeadline::class.java) { query.awaitPrimary() }
        val notice = requireNotNull(error.replyNotice)
        assertTrue(notice.contains("No primary accessibility node reply was available"))
        assertTrue(notice.contains("before the collection cutoff"))
        assertNull(replies.finish())
    }

    @Test fun aDeliveredNodeProcessedAtTheDeadlineDoesNotImplyAnUnresponsiveApp() {
        var now = 0L
        val replies = CollectionReplies<String>(100) { now }
        val query = replies.query()
        query.packages(arrayOf("app"))
        query.receive { CollectionReply.Primary("node") }
        now = 100
        val error = assertThrows(LocalCollectionDeadline::class.java) { query.awaitPrimary() }
        assertNull(error.replyNotice)
        assertNull(replies.finish())
    }

    @Test fun earlyPrefetchWaitsForPackagesAndDoesNotDelayThePrimary() {
        val replies = CollectionReplies<String>(100) { 0 }
        val query = replies.query()
        query.receive {
            checkCollectionInteraction(1)
            CollectionReply.Prefetch(listOf("early"))
        }
        assertTrue(replies.drain().isEmpty())
        query.receive {
            checkCollectionInteraction(1)
            CollectionReply.Primary("primary")
        }
        query.packages(arrayOf("app"))
        assertEquals("primary", query.awaitPrimary())
        val batch = replies.drain().single()
        assertEquals(listOf("early"), batch.nodes)
        assertEquals(listOf("app"), batch.packages.toList())
        query.receive { CollectionReply.Prefetch(listOf("later")) }
        assertEquals(listOf("later"), replies.drain().single().nodes)
        replies.finish()
    }

    @Test fun incorrectPrimaryAndPrefetchInteractionsAndParsingErrorsReportTheProtocolCode() {
        for (primary in listOf(true, false)) {
            val replies = CollectionReplies<String>(60000) { 0 }
            val query = replies.query()
            query.receive {
                checkCollectionInteraction(2)
                if (primary) CollectionReply.Primary(null) else CollectionReply.Prefetch(emptyList())
            }
            val error = assertThrows(Rejected::class.java) { query.awaitPrimary() }
            assertEquals("collectionProtocol", error.code)
            assertTrue(error.message.contains("interaction ID"))
            assertSame(error, replies.finish())
        }
        val replies = CollectionReplies<String>(60000) { 0 }
        val query = replies.query()
        query.receive { throw IllegalStateException("ANI parser failed") }
        val error = assertThrows(Rejected::class.java) { query.awaitPrimary() }
        assertEquals("collectionProtocol", error.code)
        assertTrue(error.message.contains("ANI parser failed"))
        assertSame(error, replies.finish())
    }

    @Test fun anOldPrefetchFailureWakesTheCurrentPrimaryWaiter() {
        val replies = CollectionReplies<String>(60000) { 0 }
        val old = replies.query()
        old.receive { CollectionReply.Primary("old") }
        old.packages(arrayOf("app"))
        assertEquals("old", old.awaitPrimary())
        val current = replies.query()
        current.packages(arrayOf("app"))
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val waiter =
            Thread {
                started.countDown()
                try {
                    current.awaitPrimary()
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    finished.countDown()
                }
            }.apply { isDaemon = true }
        waiter.start()
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            old.receive {
                checkCollectionInteraction(2)
                CollectionReply.Prefetch(emptyList())
            }
            assertTrue("The waiter must wake on the callback failure before its 60-second cutoff", finished.await(1, TimeUnit.SECONDS))
            assertEquals("collectionProtocol", (failure.get() as Rejected).code)
        } finally {
            replies.finish()
            waiter.join(1000)
        }
        assertFalse(waiter.isAlive)
    }

    @Test fun missingTransactionsFailImmediatelyAndTheFirstFailureIsRetained() {
        val replies = CollectionReplies<String>(60000) { 0 }
        val first = assertThrows(Rejected::class.java) { replies.transactions { throw NoSuchFieldException("primary transaction") } }
        assertEquals("collectionProtocol", first.code)
        assertTrue(first.message.contains("primary transaction"))
        val second = assertThrows(Rejected::class.java) { replies.transactions { throw NoSuchFieldException("prefetch transaction") } }
        assertSame(first, second)
        assertSame(first, replies.finish())
    }

    @Test fun rejectedQueriesAndFinishedCollectionsIgnoreLateCallbacks() {
        for (finish in listOf(false, true)) {
            val replies = CollectionReplies<String>(100) { 0 }
            val query = replies.query()
            if (finish) replies.finish() else query.reject()
            var decoded = false
            query.receive {
                decoded = true
                error("late callback")
            }
            assertFalse(decoded)
            assertTrue(replies.drain().isEmpty())
            assertNull(replies.finish())
        }
    }
}
