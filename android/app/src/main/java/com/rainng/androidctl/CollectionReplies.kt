package com.rainng.androidctl

import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val COLLECTION_INTERACTION = 1

internal class LocalCollectionDeadline(
    val replyNotice: String? = null,
) : RuntimeException(replyNotice ?: "Local node collection deadline exhausted")

internal sealed interface CollectionReply<out T> {
    data class Primary<T>(
        val node: T?,
    ) : CollectionReply<T>

    data class Prefetch<T>(
        val nodes: List<T>,
    ) : CollectionReply<T>
}

internal fun checkCollectionInteraction(interaction: Int) {
    require(interaction == COLLECTION_INTERACTION) { "Node callback interaction ID does not match the query" }
}

/** The collection and every query share one gate; only the collector consumes prefetched nodes. */
internal class CollectionReplies<T>(
    private val until: Long,
    private val now: () -> Long,
) {
    data class Prefetch<T>(
        val nodes: List<T>,
        val packages: Array<*>,
    )

    private val gate = Any()
    private var open = true
    private var failure: Rejected? = null
    private var waiting: Query? = null
    private val incoming = ArrayDeque<Prefetch<T>>()

    fun transactions(read: () -> Pair<Int, Int>): Pair<Int, Int> =
        try {
            read()
        } catch (error: Exception) {
            throw fail("Node callback transaction constants are unavailable: ${message(error)}")
        }

    fun checkFailure() {
        synchronized(gate) { failure?.let { throw it } }
    }

    fun query(): Query =
        synchronized(gate) {
            checkFailure()
            Query().also { waiting = it }
        }

    fun drain(): List<Prefetch<T>> =
        synchronized(gate) {
            checkFailure()
            incoming.toList().also { incoming.clear() }
        }

    fun finish(): Rejected? =
        synchronized(gate) {
            open = false
            incoming.clear()
            waiting?.reject()
            failure
        }

    internal fun fail(description: String): Rejected =
        synchronized(gate) {
            val issue = failure ?: Rejected("collectionProtocol", description)
            if (open) {
                failure = issue
                waiting?.wake()
            }
            issue
        }

    inner class Query {
        private val ready = CountDownLatch(1)
        private var accepting = true
        private var primaryOpen = true
        private var primary: CollectionReply.Primary<T>? = null
        private var validPackages: Array<*>? = null
        private val earlyPrefetch = mutableListOf<List<T>>()

        private fun canReceive() = open && accepting && failure == null && now() < until

        fun receive(read: () -> CollectionReply<T>) {
            synchronized(gate) {
                if (!canReceive()) return
            }
            val result =
                try {
                    read()
                } catch (error: Exception) {
                    fail("Node callback could not be decoded: ${message(error)}")
                    return
                }
            synchronized(gate) {
                if (!canReceive()) return
                when (result) {
                    is CollectionReply.Primary ->
                        if (primaryOpen) {
                            primary = result
                            primaryOpen = false
                            ready.countDown()
                        }
                    is CollectionReply.Prefetch -> {
                        val packages = validPackages
                        if (packages == null) earlyPrefetch.add(result.nodes) else incoming.addLast(Prefetch(result.nodes, packages))
                    }
                }
            }
        }

        fun packages(value: Array<*>) {
            synchronized(gate) {
                checkFailure()
                if (!open || !accepting) {
                    reject()
                    return
                }
                if (now() >= until) {
                    reject(preserveDeliveredNull = true)
                    return
                }
                validPackages = value
                earlyPrefetch.forEach { incoming.addLast(Prefetch(it, value)) }
                earlyPrefetch.clear()
            }
        }

        fun awaitPrimary(): T? {
            try {
                val replied = ready.await(maxOf(0, until - now()), TimeUnit.MILLISECONDS)
                return synchronized(gate) {
                    checkFailure()
                    val result = primary
                    if (result != null && result.node == null) return@synchronized null
                    if (result == null || now() >= until) {
                        throw LocalCollectionDeadline(
                            if (!replied) {
                                "No primary accessibility node reply was available before the collection cutoff"
                            } else {
                                null
                            },
                        )
                    }
                    result.node
                }
            } finally {
                synchronized(gate) {
                    primaryOpen = false
                    primary = null
                    if (waiting === this) waiting = null
                }
            }
        }

        fun reject(preserveDeliveredNull: Boolean = false) {
            synchronized(gate) {
                accepting = false
                primaryOpen = false
                primary = primary?.takeIf { preserveDeliveredNull && it.node == null }
                earlyPrefetch.clear()
                ready.countDown()
                if (waiting === this) waiting = null
            }
        }

        fun wake() = ready.countDown()
    }
}
