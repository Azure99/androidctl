package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectedChildrenTest {
    @Test fun returnedNullIsUnavailableWhileOtherChildrenRemainCollected() {
        val children = CollectedChildren(3)
        val accepted = mutableListOf<Pair<String, Int>>()
        children.read({ true }, { index -> if (index == 1) null else "child$index" }) { value, index -> accepted.add(value to index) }
        val facts = node("parent")
        val gap = requireNotNull(children.gap(facts, null, null))
        assertEquals(listOf("child0" to 0, "child2" to 2), accepted)
        assertEquals("nodeUnavailable", gap.getString("reason"))
        assertEquals(1, gap.getInt("unavailableChildren"))
        assertEquals(0, gap.getInt("unreadChildren"))
        assertTrue(facts.getBoolean("childrenIncomplete"))
        assertEquals(1, facts.getInt("missingChildIndex"))
    }

    @Test fun aDeadlineKeepsTheCurrentChildUnreadAndRetainsEarlierNullFacts() {
        val children = CollectedChildren(3)
        assertThrows(LocalCollectionDeadline::class.java) {
            children.read<String>({ true }, { index -> if (index == 0) null else throw LocalCollectionDeadline() }) { _, _ -> }
        }
        val facts = node("parent")
        val gap = requireNotNull(children.gap(facts, "collectionLimit", null))
        assertEquals("collectionLimit", gap.getString("reason"))
        assertEquals(1, gap.getInt("unavailableChildren"))
        assertEquals(2, gap.getInt("unreadChildren"))
        assertEquals(0, facts.getInt("missingChildIndex"))
    }

    @Test fun aProtocolFailureKeepsTheCollectedPrefixAndTheUnqueriedSuffix() {
        val children = CollectedChildren(4)
        val accepted = mutableListOf<String>()
        val error =
            assertThrows(Rejected::class.java) {
                children.read(
                    { true },
                    { index ->
                        when (index) {
                            0 -> "collected"
                            1 -> null
                            else -> throw Rejected("collectionProtocol", "Unexpected callback layout")
                        }
                    },
                ) { value, _ -> accepted.add(value) }
            }
        val facts = node("parent")
        val gap = requireNotNull(children.gap(facts, error.code, problem(error)))
        assertEquals(listOf("collected"), accepted)
        assertEquals("collectionProtocol", gap.getJSONObject("problem").getString("code"))
        assertEquals(1, gap.getInt("unavailableChildren"))
        assertEquals(2, gap.getInt("unreadChildren"))
        assertEquals(1, facts.getInt("missingChildIndex"))
    }

    @Test fun discoveryExhaustionReportsANodeLimitEvenWhenFewNodesWereReturned() {
        val children = CollectedChildren(3)
        var discovered = Limits.NODES - 1
        var reason: String? = null
        children.read<String>(
            {
                reason = nodeCollectionLimit(discovered, true)
                if (reason == null) discovered++
                reason == null
            },
            { null },
        ) { _, _ -> }
        val gap = requireNotNull(children.gap(node("parent"), reason, null))
        assertEquals("nodeLimit", gap.getString("reason"))
        assertEquals(1, gap.getInt("unavailableChildren"))
        assertEquals(2, gap.getInt("unreadChildren"))
        assertEquals("nodeLimit", nodeCollectionLimit(Limits.NODES, false))
        assertEquals("collectionLimit", nodeCollectionLimit(Limits.NODES - 1, false))
        assertNull(nodeCollectionLimit(Limits.NODES - 1, true))
    }

    @Test fun completingTheLastChildDoesNotInventALimitGap() {
        val children = CollectedChildren(1)
        var calls = 0
        children.read({ calls++ == 0 }, { "last" }) { _, _ -> }
        val facts = node("parent")
        assertNull(children.gap(facts, null, null))
        assertFalse(facts.getBoolean("childrenIncomplete"))
        assertFalse(facts.has("missingChildIndex"))
        assertEquals(1, calls)
    }
}
