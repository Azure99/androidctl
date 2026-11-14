package com.rainng.androidctl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayTasksTest {
    private val owner = SessionOwner("pair", "task", "host")
    private val virtual = DisplayTarget(DisplayKind.VIRTUAL, 7)

    private fun lease(history: DisplayTaskHistory = DisplayTaskHistory(5)): Lease =
        Lease(1, owner, 0, Sessions.DEFAULT_IDLE_MS, virtual).apply { taskHistory = history }

    private fun task(
        taskId: Int,
        displayId: Int = virtual.displayId,
        userId: Int = 0,
    ): LiveTaskFact =
        LiveTaskFact(
            taskId,
            userId,
            displayId,
            true,
            "example.app/.Editor",
            "example.app/.Editor",
            "example.app/.Editor",
            null,
            "example.app/.Editor",
            null,
        )

    private fun taskIds(
        disposition: JSONObject,
        field: String,
    ): List<Int> {
        val values = disposition.getJSONArray(field)
        return (0 until values.length()).map { values.getJSONObject(it).getInt("taskId") }
    }

    @Test fun releaseDefaultsToReturnAndOnlyDiscardAcceptsABooleanOption() {
        assertEquals(TaskReleaseMode.RETURN, TaskReleaseMode.requested(JSONObject()))
        assertEquals(TaskReleaseMode.RETURN, TaskReleaseMode.requested(json("discardTasks" to false)))
        assertEquals(TaskReleaseMode.DISCARD, TaskReleaseMode.requested(json("discardTasks" to true)))
        for (value in listOf("true", 1, null)) {
            assertEquals(
                "arguments",
                assertThrows(Rejected::class.java) {
                    TaskReleaseMode.requested(json("discardTasks" to value))
                }.code,
            )
        }
    }

    @Test fun dispositionGroupsRescueSourcesAndKeepsOtherUsersDisposable() {
        val history = DisplayTaskHistory(5)
        history.moved.add(2)
        history.foreign.addAll(listOf(2, 8))
        val live = listOf(task(6), task(2), task(3), task(8), task(9), task(2, userId = 10), task(4, displayId = 0))
        val result =
            releaseDisplayTasks(
                "session.close",
                lease(history),
                TaskReleaseMode.DISCARD,
                { live },
                { error("Discard must not send a task return") },
                {},
            )
        assertEquals("discard", result.getString("state"))
        assertEquals(7, result.getInt("displayId"))
        assertFalse(result.getBoolean("destroyed"))
        assertEquals(listOf(2, 3, 8), taskIds(result, "rescueTasks"))
        assertEquals(listOf("moved", "foreign", "foreign"), result.getJSONArray("rescueTasks").objects().map { it.getString("source") })
        assertEquals(listOf(6, 9, 2), taskIds(result, "disposableTasks"))
        assertEquals(10, result.getJSONArray("disposableTasks").getJSONObject(2).getInt("userId"))
        assertTrue(result.getJSONArray("disposableTasks").objects().none { it.has("source") })
        assertTrue(taskIds(result, "returnedTasks").isEmpty())
    }

    @Test fun defaultReleaseLeavesDisposableTasksForDisplayCleanup() {
        val result =
            releaseDisplayTasks(
                "session.close",
                lease(),
                TaskReleaseMode.requested(json()),
                { listOf(task(6), task(9), task(2, userId = 10)) },
                { error("Disposable tasks must not be returned") },
                {},
            )
        assertEquals("clear", result.getString("state"))
        assertEquals(listOf(6, 9, 2), taskIds(result, "disposableTasks"))
        assertTrue(taskIds(result, "rescueTasks").isEmpty())
        assertTrue(taskIds(result, "returnedTasks").isEmpty())
    }

    @Test fun returnSendsEachExternalUserZeroTaskOnceAndConfirmsItsOriginalIdOnMain() {
        val history = DisplayTaskHistory(5)
        history.moved.add(2)
        var live = listOf(task(2), task(3), task(6), task(9), task(2, userId = 10))
        val sent = mutableListOf<Int>()
        val result =
            releaseDisplayTasks(
                "session.close",
                lease(history),
                TaskReleaseMode.requested(json()),
                { live },
                { returning ->
                    sent.add(returning.taskId)
                    live = live.map { if (it.taskId == returning.taskId && it.userId == returning.userId) it.copy(displayId = 0) else it }
                    0
                },
                {},
            )
        assertEquals("returned", result.getString("state"))
        assertEquals(listOf(2, 3), sent)

        assertEquals(listOf(2, 3), taskIds(result, "returnedTasks"))
        assertEquals(listOf("moved", "foreign"), result.getJSONArray("returnedTasks").objects().map { it.getString("source") })
        assertTrue(result.getJSONArray("rescueTasks").objects().all { it.getInt("displayId") == 7 })
        assertTrue(taskIds(result, "unreturnedTasks").isEmpty())
        val returned = result.getJSONArray("returnedTasks")
        for (index in 0 until returned.length()) {
            assertEquals(0, returned.getJSONObject(index).getInt("displayId"))
            assertEquals(0, returned.getJSONObject(index).getInt("userId"))
        }
        assertEquals(7, live.single { it.taskId == 2 && it.userId == 10 }.displayId)
    }

    @Test fun inspectionFailureRequiresDiscardAndIncludesTheInspectionError() {
        for (mode in TaskReleaseMode.entries) {
            val inspect = { throw Rejected("taskPreflightUnknown", "Live task query denied") }
            val release = {
                releaseDisplayTasks("session.close", lease(), mode, inspect, { error("Inspection failed before task return") }, {})
            }
            val disposition =
                if (mode == TaskReleaseMode.DISCARD) {
                    release().also { assertEquals("discard", it.getString("state")) }
                } else {
                    val error = assertThrows(TaskReleaseRefused::class.java) { release() }
                    assertEquals(Outcome.NOT_SENT, error.receipt.getString("result"))
                    error.receipt.getJSONObject("data").getJSONObject("taskDisposition").also {
                        assertEquals("inspectionFailed", it.getString("state"))
                    }
                }
            assertEquals("taskPreflightUnknown", disposition.getJSONObject("inspectionError").getString("code"))
            assertFalse(disposition.getBoolean("destroyed"))
        }
    }

    @Test fun partialReturnReportsTheConfirmedPrefixAndDoesNotAttemptTheRemainingSuffix() {
        for (queryFailure in listOf(false, true)) {
            var live = listOf(task(2), task(3), task(4))
            val sent = mutableListOf<Int>()
            val history = DisplayTaskHistory(5).apply { moved.add(2) }
            val error =
                assertThrows(TaskReleaseRefused::class.java) {
                    releaseDisplayTasks("session.close", lease(history), TaskReleaseMode.requested(json()), {
                        if (queryFailure && sent.lastOrNull() == 3) throw Rejected("taskPreflightUnknown", "Confirmation query failed")
                        live
                    }, { returning ->
                        sent.add(returning.taskId)
                        live =
                            if (returning.taskId == 2) {
                                live.map { if (it.taskId == 2) it.copy(displayId = 0) else it }
                            } else {
                                live + task(103, displayId = 0) + task(3, displayId = 0, userId = 10)
                            }
                        0
                    }, {})
                }
            assertEquals(Outcome.FAILED, error.receipt.getString("result"))
            assertEquals(listOf(2, 3), sent)
            val disposition = error.receipt.getJSONObject("data").getJSONObject("taskDisposition")
            assertEquals("partial", disposition.getString("state"))
            assertEquals(listOf(2), taskIds(disposition, "returnedTasks"))
            assertEquals("moved", disposition.getJSONArray("returnedTasks").getJSONObject(0).getString("source"))
            assertEquals(listOf(3, 4), taskIds(disposition, "unreturnedTasks"))
            val remaining = disposition.getJSONArray("unreturnedTasks")
            assertEquals(
                if (queryFailure) "taskPreflightUnknown" else "taskReturn",
                remaining.getJSONObject(0).getJSONObject("returnError").getString("code"),
            )
            assertFalse(remaining.getJSONObject(0).has("notAttempted"))
            assertTrue(remaining.getJSONObject(1).getBoolean("notAttempted"))
            assertTrue(remaining.objects().all { it.getString("source") == "foreign" })
            assertFalse(disposition.getBoolean("destroyed"))
        }
    }

    @Test fun rejectedOrIntentOnlyStartIsNotCountedAsAReturnAndIsNeverRetried() {
        for (code in listOf(-1, 1)) {
            var sends = 0
            val error =
                assertThrows(TaskReleaseRefused::class.java) {
                    releaseDisplayTasks(
                        "session.close",
                        lease(),
                        TaskReleaseMode.RETURN,
                        { listOf(task(2)) },
                        {
                            sends++
                            code
                        },
                        {},
                    )
                }
            assertEquals(1, sends)
            assertEquals(Outcome.FAILED, error.receipt.getString("result"))
            val disposition = error.receipt.getJSONObject("data").getJSONObject("taskDisposition")
            assertTrue(taskIds(disposition, "returnedTasks").isEmpty())
            assertEquals(listOf(2), taskIds(disposition, "unreturnedTasks"))
        }
    }

    @Test fun closeReplaceAndTakeoverReturnTasksBeforeInvalidatingTheCurrentLease() {
        for (command in listOf("session.close", "session.open", "session.takeover")) {
            for (failure in listOf(false, true)) {
                val cleared = mutableListOf<Lease>()
                val sessions = Sessions({ 0L }) { cleared.add(it) }
                val original = sessions.openForTest(owner, target = virtual).apply { taskHistory = DisplayTaskHistory(5) }
                var live = listOf(task(2))
                val guard: (Lease?) -> Unit = { held ->
                    assertSame(original, held)
                    assertTrue(sessions.isCurrent(original))
                    assertEquals(1, sessions.localStatus().getInt("ui"))
                    assertEquals("busy", assertThrows(Rejected::class.java) { sessions.acquireUi(owner, false) }.code)
                    releaseDisplayTasks(command, checkNotNull(held), TaskReleaseMode.requested(json()), { live }, {
                        assertTrue(sessions.isCurrent(original))
                        if (failure) throw Rejected("taskReturn", "Task return failed")
                        live = listOf(task(2, displayId = 0))
                        0
                    }, { sessions.requireCurrent(original) })
                }

                fun prepare(): Resource =
                    when (command) {
                        "session.close" -> sessions.prepareClose(owner, guard).resource
                        "session.open" ->
                            sessions
                                .prepareChange(
                                    owner,
                                    target = DisplayTarget.MAIN,
                                    mode = SessionChangeMode.REPLACE,
                                ) { held, _ -> guard(held) }
                                .resource
                        else ->
                            sessions
                                .prepareChange(
                                    owner.copy(name = "replacement"),
                                    target = virtual,
                                    mode = SessionChangeMode.TAKEOVER,
                                ) { held, _ -> guard(held) }
                                .resource
                    }
                if (failure) {
                    val error = assertThrows(TaskReleaseRefused::class.java) { prepare() }
                    assertEquals(command, error.receipt.getString("command"))
                    val receipt = taskReleaseFailureReceipt(error.receipt, original, sessions) { UiCleanupStatus(true, null) }
                    assertEquals(1800L, receipt.getJSONObject("data").getLong("idleRemainingSeconds"))
                    assertSame(original, sessions.acquire(owner))
                    assertTrue(cleared.isEmpty())
                } else {
                    val resource = prepare()
                    assertFalse(sessions.isCurrent(original))
                    assertEquals(listOf(original), cleared)
                    sessions.finished(resource)
                }
                assertEquals(0, sessions.localStatus().getInt("ui"))
            }
        }
    }

    @Test fun releaseOrRevokeDuringInspectionReportsTheEndedSessionAndActualCleanup() {
        val cleanupStates =
            listOf(UiCleanupStatus(true, null), UiCleanupStatus(false, null), UiCleanupStatus(false, "Display release failed"))
        for (revoke in listOf(false, true)) {
            for (cleanup in cleanupStates) {
                val sessions = Sessions({ 0L }) { }
                val original = sessions.openForTest(owner, target = virtual).apply { taskHistory = DisplayTaskHistory(5) }
                val failure =
                    assertThrows(TaskReleaseRefused::class.java) {
                        sessions.prepareClose(owner) {
                            releaseDisplayTasks("session close", original, TaskReleaseMode.RETURN, {
                                if (revoke) sessions.revoke(owner.pairing) else sessions.releaseLocal(original.id)
                                sessions.requireCurrent(original)
                                listOf(task(2))
                            }, { error("Inspection was interrupted before return") }, { sessions.requireCurrent(original) })
                        }
                    }
                val receipt = taskReleaseFailureReceipt(failure.receipt, original, sessions) { cleanup }
                assertTrue(receipt.getJSONObject("data").isNull("target"))
                assertFalse(receipt.getJSONObject("data").has("idleRemainingSeconds"))
                assertTrue(receipt.getString("reason").contains("original session ended"))
                assertFalse(receipt.getString("reason").contains("retained"))
                val disposition = receipt.getJSONObject("data").getJSONObject("taskDisposition")
                assertEquals("inspectionFailed", disposition.getString("state"))
                assertEquals(cleanup.complete, disposition.getBoolean("destroyed"))
                assertEquals(if (revoke) "revoked" else "sessionChanged", disposition.getJSONObject("inspectionError").getString("code"))
                assertEquals(cleanup.failure != null, receipt.getJSONObject("data").has("cleanupError"))
                assertEquals(0, sessions.localStatus().getInt("ui"))
            }
        }
    }

    @Test fun expiredVirtualTasksRecordBothGroupsAndExplicitQueryFailures() {
        for (unavailable in listOf(false, true)) {
            var now = 0L
            val sessions = Sessions({ now }) {}
            val held =
                sessions.openForTest(owner, idleMs = 1000, target = virtual).apply {
                    taskHistory = DisplayTaskHistory(20).apply { moved.add(1) }
                }
            now = 1000L
            sessions.expire()
            val pending = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
            assertTrue(pending.message.contains("Task record pending"))
            assertTrue(pending.message.contains("use --display virtual"))
            requireNotNull(held.expiry).recordTasks(held) {
                if (unavailable) error("task query failed")
                (1..10).map { task(it) } + (21..30).map { task(it) } + task(99, displayId = 0)
            }
            val recorded = assertThrows(Rejected::class.java) { sessions.acquire(owner) }
            if (unavailable) {
                assertTrue(recorded.message.contains("Task record unavailable: task query failed"))
            } else {
                val record = JSONObject(recorded.message.substringAfter("Task record: ").substringBefore("; To continue"))
                assertEquals(8, record.getJSONArray("rescueTasks").length())
                assertEquals(2, record.getInt("rescueTasksOmitted"))
                assertEquals(8, record.getJSONArray("disposableTasks").length())
                assertEquals(2, record.getInt("disposableTasksOmitted"))
                assertEquals("moved", record.getJSONArray("rescueTasks").getJSONObject(0).getString("source"))
                assertEquals("foreign", record.getJSONArray("rescueTasks").getJSONObject(1).getString("source"))
                assertTrue(record.getJSONArray("disposableTasks").objects().none { it.has("source") })
                assertFalse(recorded.message.contains("\"taskId\":99"))
            }
            assertTrue(recorded.message.contains("session open --display main|virtual"))
            assertTrue(recorded.message.contains("use --display virtual"))
            assertTrue(pending.message.contains("Task record pending"))
            assertFalse(pending.message.contains("task query failed"))
        }
    }

    @Test fun releaseOrRevokeDuringReturnPreservesTheConfirmedPrefixWithoutClaimingRetention() {
        for (revoke in listOf(false, true)) {
            val sessions = Sessions({ 0L }) { }
            val original = sessions.openForTest(owner, target = virtual).apply { taskHistory = DisplayTaskHistory(5) }
            var returnedFirst = false
            val failure =
                assertThrows(TaskReleaseRefused::class.java) {
                    sessions.prepareClose(owner) {
                        releaseDisplayTasks("session close", original, TaskReleaseMode.RETURN, {
                            listOf(task(2, displayId = if (returnedFirst) 0 else 7), task(3), task(4))
                        }, { returning ->
                            if (returning.taskId == 2) {
                                returnedFirst = true
                            } else if (revoke) {
                                sessions.revoke(owner.pairing)
                            } else {
                                sessions.releaseLocal(original.id)
                            }
                            0
                        }, { sessions.requireCurrent(original) })
                    }
                }
            val receipt = taskReleaseFailureReceipt(failure.receipt, original, sessions) { UiCleanupStatus(true, null) }
            assertEquals(Outcome.FAILED, receipt.getString("result"))
            assertTrue(receipt.getJSONObject("data").isNull("target"))
            assertFalse(receipt.getString("reason").contains("retained"))
            val disposition = receipt.getJSONObject("data").getJSONObject("taskDisposition")
            assertTrue(disposition.getBoolean("destroyed"))
            assertEquals(listOf(2), taskIds(disposition, "returnedTasks"))
            assertEquals(listOf(3, 4), taskIds(disposition, "unreturnedTasks"))
            assertTrue(disposition.getJSONArray("unreturnedTasks").getJSONObject(1).getBoolean("notAttempted"))
        }
    }
}
