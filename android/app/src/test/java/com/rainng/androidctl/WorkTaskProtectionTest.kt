package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkTaskProtectionTest {
    @Test fun eventReadObservesLeavingAnApplicationAfterTheFullSnapshotStarted() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.afterRead = { platform.tasks = listOf(task.copy(visible = false)) }
            platform.signal()
            controller.checkCommandTarget(WorkTaskFixture.run("snapshot"))
            platform.afterRead = {}
            platform.tasks = listOf(task.copy(displayId = 7, visible = false))
            controller.readStatusAndProtectMain()
            assertFalse(platform.operations.contains("move:12:0"))
            assertEquals(7, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    @Test fun eventReadObservesReturningToAnApplicationAfterTheFullSnapshotStarted() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = false)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.afterRead = { platform.tasks = listOf(task.copy(visible = true)) }
            platform.signal()
            controller.checkCommandTarget(WorkTaskFixture.run("snapshot"))
            platform.afterRead = {}
            platform.tasks = listOf(task.copy(displayId = 7, visible = false))
            controller.readStatusAndProtectMain()
            assertTrue(platform.operations.contains("move:12:0"))
            assertEquals(0, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    @Test fun aPostCrossingVisibilityReadCannotEraseTheEarlierWatchedSample() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.afterRead = { platform.tasks = listOf(task.copy(displayId = 7, visible = false)) }
            platform.signal()
            controller.checkCommandTarget(WorkTaskFixture.run("snapshot"))
            platform.afterRead = {}
            controller.readStatusAndProtectMain()
            assertTrue(platform.operations.contains("move:12:0"))
            assertEquals(0, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    @Test fun protectionSelectsTheExposedWorkTaskForTheSameReadCommand() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val exposed = WorkTaskFixture.task(20, 7, packageName = "exposed.app")
        platform.tasks = listOf(watched, exposed)
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            platform.tasks = listOf(watched.copy(displayId = 7), exposed)
            val read = WorkTaskFixture.run("snapshot")
            assertFalse(controller.beginCommand(read))
            assertEquals(0, platform.tasks.single { it.taskId == watched.taskId }.displayId)
            assertEquals(7, platform.tasks.single { it.taskId == exposed.taskId }.displayId)
            assertTrue(platform.operations.contains("move:${watched.taskId}:0"))
            controller.checkCommandTarget(read)
        } finally {
            controller.close()
        }
    }

    @Test fun anotherProfilesTopTaskIsIncludedWhenChoosingProtectionPlacement() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val homeActivityType = 2
        val home = WorkTaskFixture.task(20, 0, packageName = "home.app").copy(activityType = homeActivityType)
        val otherProfile = WorkTaskFixture.task(30, 0, packageName = "profile.app").copy(userId = 10)
        platform.tasks = listOf(watched, home)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7), home)
            platform.afterMove = { platform.tasks = listOf(platform.tasks.first(), otherProfile, home) }
            controller.readStatusAndProtectMain().toJson()
            assertTrue(platform.operations.contains("unhide:${watched.taskId}:BOTTOM"))
            assertFalse(platform.operations.contains("unhide:${watched.taskId}:TOP"))
            assertEquals(0, platform.tasks.single { it.taskId == otherProfile.taskId }.displayId)
            assertFalse(platform.operations.any { it.startsWith("move:${otherProfile.taskId}:") })
        } finally {
            controller.close()
        }
    }

    @Test fun movingAConfirmedReturnToAnotherDisplayUpdatesItsLocationButPreservesTheProtectionReport() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(watched)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7))
            val protected =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .getJSONObject(0)
            platform.tasks = platform.tasks.map { it.copy(displayId = 9) }
            val status = controller.readStatusAndProtectMain().toJson()
            val current = status.getJSONArray("taskResults").getJSONObject(0)
            assertEquals(9, current.getInt("lastDisplayId"))
            assertEquals("otherDisplay", current.getString("destination"))
            assertFalse(current.getBoolean("returnConfirmed"))
            assertFalse(current.has("returnEvidence"))
            assertEquals(
                protected.toString(),
                status
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .getJSONObject(0)
                    .toString(),
            )
            assertEquals(1, platform.operations.count { it == "move:12:0" })
            val failedClose = controller.release(handoffToMain = false) {}.toJson()
            val failed = failedClose.getJSONArray("taskResults").getJSONObject(0)
            assertTrue(failed.getJSONObject("returnError").getString("message").contains("display 9"))
            val afterFailedClose =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONArray("taskResults")
                    .getJSONObject(0)
            assertEquals(failed.getJSONObject("returnError").toString(), afterFailedClose.getJSONObject("returnError").toString())
            assertEquals("otherDisplay", afterFailedClose.getString("destination"))
        } finally {
            controller.close()
        }
    }

    @Test fun protectionLeavesTheNewMainTopTaskAboveTheReturnedTask() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val homeActivityType = 2
        val home = WorkTaskFixture.task(20, 0, packageName = "home.app").copy(activityType = homeActivityType)
        val anotherApplication = WorkTaskFixture.task(30, 0, visible = false, packageName = "other.app")
        platform.tasks = listOf(watched, home, anotherApplication)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7), home, anotherApplication)
            platform.afterMove = {
                val returning = platform.tasks.single { it.taskId == watched.taskId }
                platform.tasks = listOf(returning.copy(forcedHidden = true), anotherApplication, home)
            }
            val status = controller.readStatusAndProtectMain().toJson()
            assertEquals(0, platform.tasks.single { it.taskId == watched.taskId }.displayId)
            assertTrue(platform.operations.contains("unhide:${watched.taskId}:BOTTOM"))
            assertFalse(platform.operations.contains("unhide:${watched.taskId}:TOP"))
            assertEquals(1, status.getJSONObject("mainProtection").getJSONArray("returned").length())
        } finally {
            controller.close()
        }
    }

    @Test fun protectionReturnsAboveHomeWhileIgnoringTheReturningAndPinnedTasks() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val homeActivityType = 2
        val pinnedWindowingMode = 2
        val home = WorkTaskFixture.task(20, 0, packageName = "home.app").copy(activityType = homeActivityType)
        val pinned = WorkTaskFixture.task(30, 0, packageName = "pinned.app").copy(windowingMode = pinnedWindowingMode)
        platform.tasks = listOf(watched, home)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7), home)
            platform.afterMove = {
                val returning = platform.tasks.single { it.taskId == watched.taskId }
                platform.tasks = listOf(pinned, returning.copy(forcedHidden = true), home)
            }
            controller.readStatusAndProtectMain().toJson()
            assertTrue(platform.operations.contains("unhide:${watched.taskId}:TOP"))
        } finally {
            controller.close()
        }
    }

    @Test fun protectionRestoresTheTaskAboveItsOriginalUnderneathApplication() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val underneath = WorkTaskFixture.task(20, 0, packageName = "underneath.app")
        platform.tasks = listOf(watched, underneath)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7), underneath)
            controller.readStatusAndProtectMain().toJson()
            assertTrue(platform.operations.contains("unhide:${watched.taskId}:TOP"))
        } finally {
            controller.close()
        }
    }

    @Test fun aFailedPlacementReadReportsMainWithoutUnhideConfirmationAndKeepsItPending() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(12, 0, visible = true)
        val nextWatched = WorkTaskFixture.task(13, 0, packageName = "next.app")
        platform.tasks = listOf(watched, nextWatched)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(watched.copy(displayId = 7), nextWatched)
            platform.afterMove = {
                platform.tasks =
                    platform.tasks.map { task ->
                        if (task.taskId == nextWatched.taskId) task.copy(visible = true) else task
                    }
                platform.liveReadError = IllegalStateException("Live task order unavailable")
            }
            val status = controller.readStatusAndProtectMain().toJson()
            val returned = status.getJSONArray("taskResults").getJSONObject(0)
            assertEquals(0, returned.getInt("lastDisplayId"))
            assertEquals("onMain", returned.getString("destination"))
            assertFalse(returned.getBoolean("returnConfirmed"))
            assertFalse(returned.has("returnEvidence"))
            assertTrue(returned.getJSONObject("returnError").getString("message").contains("Live task order unavailable"))
            assertFalse(platform.operations.any { it.startsWith("unhide:") })

            platform.afterMove = {}
            platform.liveReadError = null
            platform.tasks =
                platform.tasks.map { task ->
                    if (task.taskId == nextWatched.taskId) task.copy(displayId = 7) else task
                }
            controller.readStatusAndProtectMain()
            assertTrue(platform.operations.contains("move:${nextWatched.taskId}:0"))
        } finally {
            controller.close()
        }
    }

    @Test fun ordinaryCloseReportsOnlyThePlacementsMadeByThatClose() {
        val platform = WorkTaskFixture()
        val protectedTask = WorkTaskFixture.task(30, 0, visible = true, packageName = "watched.app")
        val firstBorrowed = WorkTaskFixture.task(12, 0, packageName = "example.first")
        val secondBorrowed = WorkTaskFixture.task(13, 0, packageName = "example.second")
        platform.tasks = listOf(protectedTask, firstBorrowed, secondBorrowed)
        val controller = platform.controller()
        try {
            for (task in listOf(firstBorrowed, secondBorrowed)) {
                val handler = checkNotNull(task.topActivityInfo)
                controller.prepareOpen(
                    WorkTaskFixture.run("open", json("package" to handler.packageName)),
                    handler,
                )
            }
            platform.tasks = platform.tasks.map { if (it.taskId == protectedTask.taskId) it.copy(displayId = 7) else it }
            val protectedStatus = controller.readStatusAndProtectMain().toJson()
            val protectedRow =
                protectedStatus
                    .getJSONArray("taskResults")
                    .objects()
                    .single { it.getInt("taskId") == protectedTask.taskId }
            assertEquals("onMain", protectedRow.getString("destination"))
            assertEquals("callReturned", protectedRow.getString("returnEvidence"))

            val closed = controller.release(handoffToMain = false) {}.toJson()
            val results = closed.getJSONArray("taskResults").objects().associateBy { it.getInt("taskId") }
            assertEquals("onMain", results.getValue(protectedTask.taskId).getString("destination"))
            assertEquals("callReturned", results.getValue(protectedTask.taskId).getString("returnEvidence"))
            assertEquals("mainBottom", results.getValue(firstBorrowed.taskId).getString("destination"))
            assertEquals("mainBottom", results.getValue(secondBorrowed.taskId).getString("destination"))
            assertEquals(1, platform.operations.count { it == "move:${protectedTask.taskId}:0" })
            assertEquals(1, platform.operations.count { it.startsWith("unhide:${protectedTask.taskId}:") })
        } finally {
            controller.close()
        }
    }

    @Test fun anOrdinaryPageIsNotReturnedWhenTheMainDisplayHasSinceLocked() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.mainDisplayLockState = MainDisplayLockState.Locked(occluded = false)
            platform.tasks = listOf(task.copy(displayId = 7))
            val status = controller.readStatusAndProtectMain().toJson()
            assertEquals(7, platform.tasks.single().displayId)
            assertTrue(platform.operations.isEmpty())
            assertEquals(0, status.getJSONObject("mainProtection").getJSONArray("returned").length())
        } finally {
            controller.close()
        }
    }

    @Test fun aPageShownAboveTheKeyguardIsReturnedWhenMovingItExposesTheKeyguard() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        platform.mainDisplayLockState = MainDisplayLockState.Locked(occluded = true)
        val controller = platform.controller()
        try {
            platform.mainDisplayLockState = MainDisplayLockState.Locked(occluded = false)
            platform.tasks = listOf(task.copy(displayId = 7))
            val status = controller.readStatusAndProtectMain().toJson()
            assertEquals(0, platform.tasks.single().displayId)
            assertEquals(1, status.getJSONObject("mainProtection").getJSONArray("returned").length())
            assertEquals(1, platform.operations.count { it == "move:12:0" })
        } finally {
            controller.close()
        }
    }

    @Test fun aVisibleMainSampleDoesNotChangeTheProductsConfirmedReturnEvidence() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(task.copy(displayId = 7))
            val protection =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .getJSONObject(0)
            assertEquals("callReturned", protection.getString("returnEvidence"))
            platform.tasks = listOf(platform.tasks.single().copy(visible = true))
            val afterVisibleSample = controller.readStatusAndProtectMain().toJson()
            val returned = afterVisibleSample.getJSONArray("taskResults").getJSONObject(0)
            assertTrue(returned.getBoolean("returnConfirmed"))
            assertEquals("callReturned", returned.getString("returnEvidence"))
            assertEquals(1, platform.operations.count { it == "move:12:0" })
        } finally {
            controller.close()
        }
    }

    @Test fun aConfirmedProductReturnStaysSettledWhenItsDisplayEventArrives() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            platform.taskEvents.add(TaskDisplayChange(12, 7))
            controller.readStatusAndProtectMain().toJson()
            val first = controller.release(handoffToMain = false) {}.toJson()
            assertTrue(first.getJSONArray("taskResults").getJSONObject(0).getBoolean("returnConfirmed"))
            assertEquals("mainBottom", first.getJSONArray("taskResults").getJSONObject(0).getString("destination"))
            platform.taskEvents.add(TaskDisplayChange(12, 0))
            val afterEvent = controller.readStatusAndProtectMain().toJson()
            val confirmed = afterEvent.getJSONArray("taskResults").getJSONObject(0)
            assertTrue(confirmed.getBoolean("returnConfirmed"))
            assertEquals("mainBottom", confirmed.getString("destination"))
            val laterClose = controller.release(handoffToMain = false) {}.toJson()
            assertTrue(laterClose.getJSONArray("taskResults").getJSONObject(0).getBoolean("returnConfirmed"))
            assertEquals("onMain", laterClose.getJSONArray("taskResults").getJSONObject(0).getString("destination"))
            assertEquals(1, platform.operations.count { it == "move:12:0" })
        } finally {
            controller.close()
        }
    }

    @Test fun anInvalidDisplayDuringRemovalIsNotAVisitToAnotherScreen() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            platform.tasks = listOf(WorkTaskFixture.task(20, 7))
            controller.readTasksAndProtectMain(WorkTaskFixture.run("snapshot"))
            platform.taskEvents.add(TaskDisplayChange(20, -1))
            platform.tasks = emptyList()
            platform.removed.add(20)
            val removed =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONArray("taskResults")
                    .getJSONObject(0)
            assertEquals("agent", removed.getString("handledAs"))
            assertEquals("created", removed.getString("origin"))
            assertEquals("removed", removed.getString("destination"))
        } finally {
            controller.close()
        }
    }

    @Test fun lateProductDisplayEventsAreAcknowledgedInTheirOriginalMoveOrder() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(task.copy(displayId = 7))
            controller.readStatusAndProtectMain().toJson()
            assertEquals(0, platform.tasks.single().displayId)
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(task.topActivityInfo))
            platform.taskEvents.add(TaskDisplayChange(12, 0))
            platform.taskEvents.add(TaskDisplayChange(12, 7))
            controller.readStatusAndProtectMain().toJson()
            controller.beginCommand(WorkTaskFixture.run("click"))
            assertEquals(7, platform.tasks.single().displayId)
        } finally {
            controller.close()
        }
    }

    @Test fun displayEventsPreserveALeaveAndReturnThatSnapshotsNeverObserved() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val task = WorkTaskFixture.task(20, 7, visible = true)
        platform.tasks = listOf(task)
        try {
            controller.readTasksAndProtectMain(WorkTaskFixture.run("snapshot"))
            platform.taskEvents.add(TaskDisplayChange(20, 0))
            platform.taskEvents.add(TaskDisplayChange(20, 7))
            val click = WorkTaskFixture.run("click")
            assertEquals("taskLeftWorkDisplay", assertThrows(Rejected::class.java) { controller.beginCommand(click) }.code)
            click.remember(click.failure(Rejected("taskLeftWorkDisplay", "Task left the work display")))
            val data = click.response().getJSONObject("data")
            assertTrue(data.getBoolean("uiRefsInvalidated"))
            val record = data.getJSONArray("taskResults").getJSONObject(0)
            assertEquals("created", record.getString("origin"))
            assertEquals("user", record.getString("handledAs"))
            assertTrue(platform.operations.isEmpty())
            assertEquals(
                "taskLeftWorkDisplay",
                assertThrows(Rejected::class.java) {
                    controller.beginCommand(WorkTaskFixture.run("snapshot"))
                }.code,
            )
            val reopened =
                checkNotNull(
                    controller.prepareOpen(
                        WorkTaskFixture.run("open", json("package" to "example.app")),
                        checkNotNull(task.topActivityInfo),
                    ),
                )
            assertTrue(reopened.reborrowed)
            controller.beginCommand(WorkTaskFixture.run("click"))
        } finally {
            controller.close()
        }
    }

    @Test fun aTaskBornOnAnotherDisplayAndPulledBetweenSnapshotsIsOwnedByTheUser() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        try {
            platform.tasks = listOf(WorkTaskFixture.task(20, 7))
            platform.taskEvents.add(TaskDisplayChange(20, 0))
            platform.taskEvents.add(TaskDisplayChange(20, 7))
            val record =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONArray("taskResults")
                    .getJSONObject(0)
            assertEquals("pulledIn", record.getString("origin"))
            assertEquals("user", record.getString("handledAs"))
            val closed = controller.release(handoffToMain = false) {}.toJson()
            assertEquals("mainBottom", closed.getJSONArray("taskResults").getJSONObject(0).getString("destination"))
        } finally {
            controller.close()
        }
    }

    @Test fun anOpenDispatchedBeforeTheTaskLeftCannotAuthorizeItsLaterReturn() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val task = WorkTaskFixture.task(20, 7, visible = true)
        platform.tasks = listOf(task)
        val handler = checkNotNull(task.topActivityInfo)
        try {
            controller.readTasksAndProtectMain(WorkTaskFixture.run("snapshot"))
            val opening = WorkTaskFixture.run("open", json("package" to "example.app"))
            controller.prepareOpen(opening, handler)
            platform.taskEvents.add(TaskDisplayChange(20, 0))
            platform.taskEvents.add(TaskDisplayChange(20, 7))
            controller.recordLaunch(opening, handler)
            assertEquals(
                "taskLeftWorkDisplay",
                assertThrows(Rejected::class.java) {
                    controller.beginCommand(WorkTaskFixture.run("click"))
                }.code,
            )
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), handler)
            controller.beginCommand(WorkTaskFixture.run("click"))
        } finally {
            controller.close()
        }
    }

    @Test fun betweenCommandProtectionIsReportedOnceAndExpiredCommandsDoNotConsumeIt() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(task.copy(displayId = 7))
            val pending =
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
            assertEquals(1, pending.length())
            assertEquals("betweenCommands", pending.getJSONObject(0).getString("timing"))
            var instant = 0L
            val expired = WorkTaskFixture.run("snapshot", now = { instant })
            instant = 5000
            assertThrows(Rejected::class.java) { controller.beginCommand(expired) }
            assertEquals(
                1,
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .length(),
            )
            val valid = WorkTaskFixture.run("snapshot")
            controller.beginCommand(valid)
            controller.endCommand(valid)
            valid.remember(outcome("snapshot"))
            assertEquals(
                1,
                valid
                    .response()
                    .getJSONObject("data")
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .length(),
            )
            assertEquals(
                0,
                controller
                    .readStatusAndProtectMain()
                    .toJson()
                    .getJSONObject("mainProtection")
                    .getJSONArray("returned")
                    .length(),
            )
        } finally {
            controller.close()
        }
    }

    @Test fun removalWaitProtectsAnIncomingWatchedTaskBeforeAdoptingTheRemovalNotification() {
        val platform = WorkTaskFixture()
        val watched = WorkTaskFixture.task(30, 0, visible = true, packageName = "watched.app")
        val borrowed = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(watched, borrowed)
        var pauses = 0
        val controller =
            platform.controller(pause = {
                pauses++
                if (pauses == 1) {
                    platform.tasks = platform.tasks.map { if (it.taskId == watched.taskId) it.copy(displayId = 7) else it }
                } else {
                    assertEquals(0, platform.tasks.single { it.taskId == watched.taskId }.displayId)
                    assertTrue("move:30:0" in platform.operations)
                    platform.removed.add(20)
                    platform.tasks = platform.tasks.filter { it.taskId != 20 }
                }
            })
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), checkNotNull(borrowed.topActivityInfo))
            platform.tasks = listOf(WorkTaskFixture.task(20, 7, packageName = "agent.app")) + platform.tasks
            platform.onRemove = {}
            val disposition = controller.release(handoffToMain = false) {}.toJson()
            assertTrue(disposition.getJSONArray("taskResults").objects().all { it.getBoolean("returnConfirmed") })
            val tasks = disposition.getJSONArray("taskResults").objects().associateBy { it.getInt("taskId") }
            assertEquals("removed", tasks.getValue(20).getString("destination"))
            assertEquals("mainBottom", tasks.getValue(12).getString("destination"))
            assertEquals("pulledIn", tasks.getValue(30).getString("origin"))
            assertEquals("user", tasks.getValue(30).getString("handledAs"))
            assertTrue(tasks.getValue(30).getBoolean("returnConfirmed"))
        } finally {
            controller.close()
        }
    }

    @Test fun repeatedProtectionStillReturnsTheTaskAndRejectsTheNextManagedCommand() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        try {
            repeat(4) {
                platform.tasks = listOf(task)
                controller.readStatusAndProtectMain().toJson()
                platform.tasks = listOf(task.copy(displayId = 7))
                controller.readStatusAndProtectMain().toJson()
            }
            assertEquals(0, platform.tasks.single().displayId)
            val error = assertThrows(Rejected::class.java) { controller.beginCommand(WorkTaskFixture.run("snapshot")) }
            assertEquals("mainProtectionLimit", error.code)
            assertEquals(4, platform.operations.count { it == "move:12:0" })
        } finally {
            controller.close()
        }
    }

    @Test fun aTaskTakenAwayAndReturnedByTheApplicationStillNeedsAnExplicitOpen() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 0))
        val controller = platform.controller()
        val handler = checkNotNull(platform.tasks.single().topActivityInfo)
        try {
            controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), handler)
            val task = platform.tasks.single()
            platform.tasks = listOf(task.copy(displayId = 0))
            controller.readStatusAndProtectMain().toJson()
            platform.tasks = listOf(task)
            controller.readStatusAndProtectMain().toJson()
            assertEquals(
                "taskLeftWorkDisplay",
                assertThrows(Rejected::class.java) {
                    controller.beginCommand(WorkTaskFixture.run("click"))
                }.code,
            )
            assertEquals(listOf("move:12:7"), platform.operations)
            val action = checkNotNull(controller.prepareOpen(WorkTaskFixture.run("open", json("package" to "example.app")), handler))
            assertTrue(action.reborrowed)
            assertFalse(action.borrowed)
            controller.beginCommand(WorkTaskFixture.run("click"))
        } finally {
            controller.close()
        }
    }
}
