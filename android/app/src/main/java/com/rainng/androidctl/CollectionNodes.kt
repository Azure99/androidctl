package com.rainng.androidctl

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable

/** One collection owns its callbacks; only the collector thread finalizes or consumes nodes. */
internal class CollectionNodes(
    private val connection: Any,
    private val connectionId: Int,
    private val until: Long,
    private val budget: UiBudget,
) : Closeable {
    private val replies = CollectionReplies<AccessibilityNodeInfo>(until, budget::currentTime)
    private val transactions by lazy {
        replies.transactions { HiddenApi.nodeTransaction.getInt(null) to HiddenApi.prefetchTransaction.getInt(null) }
    }
    private val nodes = mutableMapOf<Pair<Int, Long>, AccessibilityNodeInfo>()

    @Suppress("DEPRECATION") // The platform query uses the Java thread ID.
    fun child(
        parent: AccessibilityNodeInfo,
        index: Int,
    ): AccessibilityNodeInfo? {
        drainPrefetch()
        if (budget.currentTime() >= until) throw LocalCollectionDeadline()
        val source = HiddenApi.childId.invoke(parent, index) as Long
        if (source == HiddenApi.leashedNodeId.getLong(null)) {
            val child = parent.getChild(index)
            if (budget.currentTime() >= until) throw LocalCollectionDeadline()
            return child
        }
        nodes[parent.windowId to source]?.let { return it }
        val (primaryCode, prefetchCode) = transactions
        val query = replies.query()
        val callback = Query(query, primaryCode, prefetchCode)
        val packages =
            try {
                HiddenApi.findNode.invoke(
                    connection,
                    parent.windowId,
                    source,
                    COLLECTION_INTERACTION,
                    HiddenApi.callbackInterface.invoke(null, callback),
                    AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST,
                    Thread.currentThread().id,
                    null,
                ) as? Array<*>
            } catch (error: Exception) {
                query.reject()
                replies.checkFailure()
                throw error
            }
        if (packages == null) {
            query.reject()
            replies.checkFailure()
            return null
        }
        query.packages(packages)
        val value = query.awaitPrimary() ?: return null
        finalizeNode(value, packages)
        // A direct reply supersedes an opportunity received while this query was pending.
        nodes[address(value)] = value
        return value
    }

    private fun drainPrefetch() {
        val pending = replies.drain()
        for (batch in pending) {
            for (node in batch.nodes) {
                replies.checkFailure()
                if (budget.currentTime() >= until) throw LocalCollectionDeadline()
                finalizeNode(node, batch.packages)
                nodes.putIfAbsent(address(node), node)
            }
        }
    }

    private fun finalizeNode(
        node: AccessibilityNodeInfo,
        packages: Array<*>,
    ) {
        HiddenApi.setNodeConnection.invoke(node, connectionId)
        if (packages.isNotEmpty() && packages.none { it == node.packageName?.toString() }) {
            node.packageName = packages[0] as String
        }
        HiddenApi.setNodeSealed.invoke(node, true)
    }

    private fun address(node: AccessibilityNodeInfo): Pair<Int, Long> = node.windowId to (HiddenApi.sourceNodeId.invoke(node) as Long)

    fun checkFailure() = replies.checkFailure()

    fun finish(): Rejected? =
        replies.finish().also {
            // Current sample targets retain their references after callback collection has ended.
            nodes.clear()
        }

    override fun close() {
        finish()
    }

    private class Query(
        private val query: CollectionReplies<AccessibilityNodeInfo>.Query,
        private val primaryCode: Int,
        private val prefetchCode: Int,
    ) : Binder() {
        override fun onTransact(
            code: Int,
            data: Parcel,
            reply: Parcel?,
            flags: Int,
        ): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(HiddenApi.CALLBACK_DESCRIPTOR)
                return true
            }
            val single = code == primaryCode
            if (!single && code != prefetchCode && code !in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
                return super.onTransact(code, data, reply, flags)
            }
            query.receive {
                check(single || code == prefetchCode) { "Unknown node callback transaction $code" }
                data.enforceInterface(HiddenApi.CALLBACK_DESCRIPTOR)
                val result =
                    if (single) {
                        CollectionReply.Primary(data.readTypedObject(AccessibilityNodeInfo.CREATOR))
                    } else {
                        CollectionReply.Prefetch(data.createTypedArrayList(AccessibilityNodeInfo.CREATOR).orEmpty().filterNotNull())
                    }
                checkCollectionInteraction(data.readInt())
                result
            }
            return true
        }
    }
}
