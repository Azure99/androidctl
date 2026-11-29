package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayTasksTest {
    @Test fun aSelectedTaskThatMovesToAnotherDisplayBeforeTheSecondReadIsRefusedWithoutMoving() {
        val task = WorkTaskFixture.task(12, 0)
        assertChangedTaskRefusedBeforeBorrow(task, task.copy(displayId = 8))
    }

    @Test fun aSelectedFullscreenTaskThatBecomesPictureInPictureBeforeTheSecondReadIsRefusedWithoutMoving() {
        val task = WorkTaskFixture.task(12, 0)
        val pinnedWindowingMode = 2
        assertChangedTaskRefusedBeforeBorrow(task, task.copy(windowingMode = pinnedWindowingMode))
    }

    @Test fun aVisibleCrossPackageAffinityMatchIsNotBorrowed() {
        val platform = WorkTaskFixture()
        val handler = ActivityInfoFact("launcher.app", "launcher.app.Main", uid = 10001, taskAffinity = "launcher.app")
        val otherPackageTask =
            WorkTaskFixture.task(12, 0, packageName = "foreign.app").copy(
                affinityIntentComponent = handler.actualComponent,
                rootAffinity = "10001:launcher.app",
            )
        platform.tasks = listOf(otherPackageTask)
        val controller = platform.controller()
        try {
            platform.afterRead = { platform.tasks = listOf(otherPackageTask.copy(visible = true)) }
            val error =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(WorkTaskFixture.run("open", json("package" to handler.packageName)), handler)
                }
            assertEquals("taskVisibleConflict", error.code)
            assertTrue(platform.operations.isEmpty())
            assertEquals(0, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    @Test fun aTaskThatBecameUserOwnedDuringAnotherAgentsRemovalWaitIsReturnedInsteadOfRemoved() {
        val platform = WorkTaskFixture()
        val firstAgent = WorkTaskFixture.task(20, 7, packageName = "first.app")
        val nextAgent = WorkTaskFixture.task(21, 7, packageName = "next.app")
        val controller =
            platform.controller(pause = {
                platform.taskEvents.add(TaskDisplayChange(nextAgent.taskId, 0))
                platform.taskEvents.add(TaskDisplayChange(nextAgent.taskId, 7))
                platform.removed.add(firstAgent.taskId)
                platform.tasks = platform.tasks.filter { it.taskId != firstAgent.taskId }
            })
        platform.tasks = listOf(firstAgent, nextAgent)
        platform.onRemove = {}
        try {
            val disposition = controller.release(handoffToMain = false) {}.toJson()
            assertTrue(disposition.getJSONArray("taskResults").objects().all { it.getBoolean("returnConfirmed") })
            assertTrue(platform.operations.contains("remove:${firstAgent.taskId}"))
            assertFalse(platform.operations.contains("remove:${nextAgent.taskId}"))
            val returned = disposition.getJSONArray("taskResults").objects().single { it.getInt("taskId") == nextAgent.taskId }
            assertEquals("user", returned.getString("handledAs"))
            assertEquals("mainBottom", returned.getString("destination"))
            assertTrue(returned.getBoolean("returnConfirmed"))
        } finally {
            controller.close()
        }
    }

    @Test fun aLauncherTaskThatBecomesVisibleBeforeBorrowingIsRefusedWithoutMoving() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.afterRead = { platform.tasks = listOf(task.copy(visible = true)) }
            val error =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(task.topActivityInfo),
                    )
                }
            assertEquals("taskVisibleConflict", error.code)
            assertEquals(0, platform.tasks.single().displayId)
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun aFailedReturnWithUnreadableLocationReportsUnknownInsteadOfItsOldWorkDisplay() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            platform.afterMove = {
                platform.afterRead = { error("Task inspection unavailable") }
                error("Task move reply lost")
            }
            val disposition = controller.release(handoffToMain = false) {}.toJson()
            val unknown = disposition.getJSONArray("taskResults").getJSONObject(0)
            assertEquals("unknown", unknown.getString("destination"))
            assertFalse(unknown.getBoolean("returnConfirmed"))
            assertFalse(unknown.has("returnEvidence"))
            assertTrue(disposition.getJSONArray("taskResults").objects().any { !it.getBoolean("returnConfirmed") })
        } finally {
            controller.close()
        }
    }

    @Test fun packageOpenBorrowsTheLauncherTaskAndUrlOpenOnlyChecksVisibility() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            val url = WorkTaskFixture.run("open", json("url" to "https://example.test"))
            assertEquals(null, controller.prepareOpen(url, checkNotNull(task.topActivityInfo)))
            assertTrue(platform.operations.isEmpty())
            val open = WorkTaskFixture.run("open", json("package" to "example.app"))
            val borrowed = checkNotNull(controller.prepareOpen(open, checkNotNull(task.topActivityInfo)))
            assertTrue(borrowed.borrowed)
            assertEquals(listOf("move:12:7"), platform.operations)
            val disposition = controller.release(handoffToMain = false) {}.toJson()
            val returned = disposition.getJSONArray("taskResults").getJSONObject(0)
            assertEquals("borrowed", returned.getString("origin"))
            assertEquals("user", returned.getString("handledAs"))
            assertEquals("mainBottom", returned.getString("destination"))
            assertEquals("callReturned", returned.getString("returnEvidence"))
        } finally {
            controller.close()
        }
    }

    @Test fun aFullscreenTaskTheUserIsWatchingRefusesWithoutMovingAnotherTask() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(watched, WorkTaskFixture.task(11, 0))
        val controller = platform.controller()
        try {
            val error =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(watched.topActivityInfo),
                    )
                }
            assertEquals("taskVisibleConflict", error.code)
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun anInvisiblePictureInPictureLauncherMatchRefusesWithoutMovingAnotherTask() {
        val platform = WorkTaskFixture()
        val pinnedWindowingMode = 2
        val pinned = WorkTaskFixture.task(12, 0).copy(windowingMode = pinnedWindowingMode)
        platform.tasks = listOf(pinned, WorkTaskFixture.task(11, 0))
        val controller = platform.controller()
        try {
            val error =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(pinned.topActivityInfo),
                    )
                }
            assertEquals("taskNotBorrowable", error.code)
            assertTrue(error.message.contains("picture-in-picture"))
            assertTrue(error.message.contains("returns it to full screen"))
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test fun returnUsesEachTasksHiddenStateAndRetainsUnconfirmedTasks() {
        for (hidden in listOf(false, true, null)) {
            val platform = WorkTaskFixture()
            platform.tasks = listOf(WorkTaskFixture.task(12, 0))
            platform.hiddenReadback = hidden
            val controller = platform.controller()
            try {
                controller.prepareOpen(
                    WorkTaskFixture.run("open", json("package" to "example.app")),
                    checkNotNull(platform.tasks.single().topActivityInfo),
                )
                val disposition = controller.release(handoffToMain = false) {}.toJson()
                val returned = disposition.getJSONArray("taskResults").getJSONObject(0)
                assertEquals(hidden != true, returned.getBoolean("returnConfirmed"))
                if (hidden == true) {
                    assertEquals("mainStillHidden", returned.getString("destination"))
                    assertTrue(disposition.getJSONArray("taskResults").objects().any { !it.getBoolean("returnConfirmed") })
                } else {
                    assertEquals(if (hidden == false) "observed" else "callReturned", returned.getString("returnEvidence"))
                }
            } finally {
                controller.close()
            }
        }
    }

    @Test fun closeReturnsUserTasksBeforeRemovingAgentsAndHandoffKeepsTheTopTask() {
        for (handoff in listOf(false, true)) {
            val platform = WorkTaskFixture()
            platform.tasks = listOf(WorkTaskFixture.task(12, 0))
            val controller = platform.controller()
            try {
                controller.prepareOpen(
                    WorkTaskFixture.run("open", json("package" to "example.app")),
                    checkNotNull(platform.tasks.single().topActivityInfo),
                )
                platform.tasks = listOf(WorkTaskFixture.task(20, 7, packageName = "other.app")) + platform.tasks
                platform.liveReadError = IllegalStateException("Only protection may need live placement")
                val disposition = controller.release(handoffToMain = handoff) {}.toJson()
                assertTrue(disposition.getJSONArray("taskResults").objects().all { it.getBoolean("returnConfirmed") })
                val results = disposition.getJSONArray("taskResults").objects().associateBy { it.getInt("taskId") }
                assertEquals(if (handoff) "mainTop" else "removed", results.getValue(20).getString("destination"))
                assertEquals(if (handoff) "user" else "agent", results.getValue(20).getString("handledAs"))
                assertEquals("created", results.getValue(20).getString("origin"))
                if (!handoff) {
                    val userReturn = platform.operations.indexOf("unhide:12:BOTTOM")
                    val agentRemoval = platform.operations.indexOf("remove:20")
                    assertTrue(userReturn >= 0)
                    assertTrue(agentRemoval > userReturn)
                }
            } finally {
                controller.close()
            }
        }
    }

    @Test fun taskMissingFromOneReadIsNotTreatedAsRemoved() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 0))
        val controller = platform.controller()
        try {
            controller.prepareOpen(
                WorkTaskFixture.run("open", json("package" to "example.app")),
                checkNotNull(platform.tasks.single().topActivityInfo),
            )
            platform.tasks = emptyList()
            val disposition = controller.release(handoffToMain = false) {}.toJson()
            assertFalse(disposition.getJSONArray("taskResults").getJSONObject(0).getBoolean("returnConfirmed"))
        } finally {
            controller.close()
        }
    }

    @Test fun removalWaitUsesTheListenerFactAndStopsAtItsFiniteBudget() {
        val platform = WorkTaskFixture()
        var instant = 0L
        val controller = platform.controller(now = { instant }, pause = { instant += 100 })
        platform.tasks = listOf(WorkTaskFixture.task(20, 7))
        platform.onRemove = {}
        try {
            val disposition =
                controller
                    .release(handoffToMain = false) {
                        if (instant >= 1000) throw Rejected("timeout", "Request budget exhausted")
                    }.toJson()
            assertTrue(disposition.getJSONArray("taskResults").objects().any { !it.getBoolean("returnConfirmed") })
            assertEquals(1000, instant)
        } finally {
            controller.close()
        }
    }

    @Test fun expiredOpenDoesNotRegisterOrMoveAndALaterValidOpenCanBorrow() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 0))
        val controller = platform.controller()
        var instant = 0L
        try {
            val run = WorkTaskFixture.run("open", json("package" to "example.app"), now = { instant })
            platform.afterRead = { instant = 5000 }
            assertEquals(
                "timeout",
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(run, checkNotNull(platform.tasks.single().topActivityInfo))
                }.code,
            )
            assertTrue(platform.operations.isEmpty())
            platform.afterRead = {}
            val valid = WorkTaskFixture.run("open", json("package" to "example.app"))
            assertTrue(
                checkNotNull(controller.prepareOpen(valid, checkNotNull(platform.tasks.single().topActivityInfo))).borrowed,
            )
        } finally {
            controller.close()
        }
    }

    private fun assertChangedTaskRefusedBeforeBorrow(
        selected: LiveTaskFact,
        current: LiveTaskFact,
    ) {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(selected)
        val controller = platform.controller()
        platform.afterRead = {
            platform.afterRead = {}
            platform.tasks = listOf(current)
        }
        try {
            val error =
                assertThrows(Rejected::class.java) {
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(selected.topActivityInfo),
                    )
                }
            assertEquals("taskPreflightUnknown", error.code)
            assertEquals(current.displayId, platform.tasks.single().displayId)
            assertTrue(platform.operations.isEmpty())
        } finally {
            controller.close()
        }
    }
}
