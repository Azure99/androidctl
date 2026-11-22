package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkTaskReadTest {
    @Test fun commandTaskEvidenceReusesItsSuccessfulReadAndDoesNotCrossCommands() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val first = WorkTaskFixture.run("snapshot")
        val second = WorkTaskFixture.run("snapshot")
        try {
            assertEquals(null, controller.currentCommandTasks(first))
            controller.beginCommand(first)
            val readsBeforeQueries = platform.fullReads
            assertEquals(emptyList<LiveTaskFact>(), controller.currentCommandTasks(first))
            assertEquals(null, controller.currentCommandTasks(second))
            assertEquals(readsBeforeQueries, platform.fullReads)
            controller.endCommand(first)
            assertEquals(null, controller.currentCommandTasks(first))

            val task = WorkTaskFixture.task(USER_TASK, WORK_DISPLAY)
            platform.tasks = listOf(task)
            controller.beginCommand(second)
            assertEquals(listOf(task), controller.currentCommandTasks(second))
        } finally {
            controller.close()
        }
    }

    @Test fun failedTaskReadsDoNotReuseAnEarlierEmptyListForEmptyDisplayEvidence() {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val first = WorkTaskFixture.run("snapshot")
        val second = WorkTaskFixture.run("snapshot")
        try {
            controller.beginCommand(first)
            assertEquals(emptyList<LiveTaskFact>(), controller.currentCommandTasks(first))
            platform.beforeRead = { error("Task inspection unavailable") }
            assertEquals("Task inspection unavailable", controller.readStatusAndProtectMain().disposition.inspectionError)
            assertEquals(null, controller.currentCommandTasks(first))
            assertThrows(IllegalStateException::class.java) { controller.beginCommand(second) }
            assertEquals(null, controller.currentCommandTasks(second))
        } finally {
            controller.close()
        }
    }

    @Test fun unlockedAndUnknownKeyguardDoNotReadPolicyAndEachLockedReadUsesItsOwnOcclusion() {
        var policyReads = 0
        var policy = "mKeyguardOccluded=true"
        val readPolicy = {
            policyReads++
            policy
        }
        assertEquals(MainDisplayLockState.Unlocked, readMainDisplayLockState(keyguardShowing = false, readWindowPolicy = readPolicy))
        assertEquals(
            MainDisplayLockState.Unknown(MainDisplayLockFailure.KEYGUARD_UNAVAILABLE),
            readMainDisplayLockState(keyguardShowing = null, readWindowPolicy = readPolicy),
        )
        assertEquals(0, policyReads)
        assertEquals(
            MainDisplayLockState.Locked(occluded = true),
            readMainDisplayLockState(keyguardShowing = true, readWindowPolicy = readPolicy),
        )
        policy = "mKeyguardOccluded=false"
        assertEquals(
            MainDisplayLockState.Locked(occluded = false),
            readMainDisplayLockState(keyguardShowing = true, readWindowPolicy = readPolicy),
        )
        policy = "occlusion unavailable"
        val unknownOcclusion = readMainDisplayLockState(keyguardShowing = true, readWindowPolicy = readPolicy)
        assertEquals(MainDisplayLockState.Unknown(MainDisplayLockFailure.OCCLUSION_UNAVAILABLE), unknownOcclusion)
        assertEquals(3, policyReads)
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(USER_TASK, 0, visible = true)
        platform.mainDisplayLockState = unknownOcclusion
        val snapshot = platform.read()
        val error = assertThrows(Rejected::class.java) { snapshot.watching(task) }
        assertEquals("taskPreflightUnknown", error.code)
        assertEquals("Keyguard occlusion state is unavailable", error.message)
    }

    @Test fun protectionKeepsItsConfirmationSnapshotWithoutAnAdditionalFullRead() {
        val platform = WorkTaskFixture()
        val first = WorkTaskFixture.task(USER_TASK, 0, visible = true)
        val second = WorkTaskFixture.task(SECOND_USER_TASK, 0, packageName = "second.app")
        platform.tasks = listOf(first, second)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(first.copy(displayId = WORK_DISPLAY), second)
            platform.afterMove = {
                platform.tasks = platform.tasks.map { if (it.taskId == SECOND_USER_TASK) it.copy(visible = true) else it }
            }
            controller.readStatusAndProtectMain()
            assertEquals(3, platform.fullReads)
            platform.tasks = platform.tasks.map { if (it.taskId == SECOND_USER_TASK) it.copy(displayId = WORK_DISPLAY) else it }
            controller.readStatusAndProtectMain()
            assertTrue(platform.operations.contains("move:$SECOND_USER_TASK:0"))
        } finally {
            controller.close()
        }
    }

    @Test fun aReturnAlreadyObservedOnMainKeepsTheLatestPreflightForLaterProtection() {
        val platform = WorkTaskFixture()
        val first = WorkTaskFixture.task(USER_TASK, 0, visible = true)
        val second = WorkTaskFixture.task(SECOND_USER_TASK, 0, packageName = "second.app")
        platform.tasks = listOf(first, second)
        val controller = platform.controller()
        try {
            platform.tasks = listOf(first.copy(displayId = WORK_DISPLAY), second)
            platform.afterRead = {
                platform.afterRead = {}
                platform.tasks = listOf(first, second.copy(visible = true))
            }
            val firstReturn =
                controller
                    .readStatusAndProtectMain()
                    .disposition.tasks
                    .single()
            assertTrue(firstReturn.returnConfirmed)
            assertEquals(TaskDestination.ON_MAIN, firstReturn.destination)
            assertTrue(platform.operations.isEmpty())

            platform.tasks = platform.tasks.map { if (it.taskId == SECOND_USER_TASK) it.copy(displayId = WORK_DISPLAY) else it }
            controller.readStatusAndProtectMain()
            assertTrue(platform.operations.contains("move:$SECOND_USER_TASK:0"))
        } finally {
            controller.close()
        }
    }

    @Test fun exitSharesTheNextPreflightWithConfirmationAndPublishesBeforeTheNextMove() {
        val platform = WorkTaskFixture()
        val first = WorkTaskFixture.task(USER_TASK, WORK_DISPLAY)
        val second = WorkTaskFixture.task(SECOND_USER_TASK, WORK_DISPLAY, packageName = "second.app")
        platform.tasks = listOf(first, second)
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            val readsBeforeExit = platform.fullReads
            platform.beforeMoveCommit = {
                if (platform.tasks.single { it.taskId == USER_TASK }.displayId == 0) {
                    assertTrue(controller.publishedTaskResults().single { it.fact.taskId == USER_TASK }.returnConfirmed)
                }
            }
            controller.requestExit(EXIT_BUDGET_MS)
            controller.returnBeforeExitPhase(TaskExitPhase.USER_TASKS, EXIT_BUDGET_MS) { true }
            assertEquals(3, platform.fullReads - readsBeforeExit)
            assertTrue(controller.publishedTaskResults().all { it.returnConfirmed })
        } finally {
            controller.stopTaskTrackingAndAwaitBeforeExit(EXIT_BUDGET_MS)
        }
    }

    @Test fun aFailedFinalExitReadPreservesTheEarlierPublishedConfirmation() {
        val platform = WorkTaskFixture()
        platform.tasks =
            listOf(
                WorkTaskFixture.task(USER_TASK, WORK_DISPLAY),
                WorkTaskFixture.task(SECOND_USER_TASK, WORK_DISPLAY, packageName = "second.app"),
            )
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            platform.beforeRead = {
                if (platform.tasks.all { it.displayId == 0 }) error("Final visibility read failed")
            }
            controller.requestExit(EXIT_BUDGET_MS)
            controller.returnBeforeExitPhase(TaskExitPhase.USER_TASKS, EXIT_BUDGET_MS) { true }
            val tasks = controller.publishedTaskResults()
            assertTrue(tasks.single { it.fact.taskId == USER_TASK }.returnConfirmed)
            assertFalse(tasks.single { it.fact.taskId == SECOND_USER_TASK }.returnConfirmed)
            assertEquals(
                "Final visibility read failed",
                tasks
                    .single { it.fact.taskId == SECOND_USER_TASK }
                    .returnError
                    ?.cause
                    ?.message,
            )
        } finally {
            controller.stopTaskTrackingAndAwaitBeforeExit(EXIT_BUDGET_MS)
        }
    }

    @Test fun aFailedFirstExitPreflightDoesNotMoveTheTaskWhenLocationReadingRecovers() {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(USER_TASK, WORK_DISPLAY))
        val controller = platform.controller()
        try {
            controller.readStatusAndProtectMain()
            platform.beforeRead = {
                platform.beforeRead = {}
                error("Exit preflight unavailable")
            }
            controller.requestExit(EXIT_BUDGET_MS)
            controller.returnBeforeExitPhase(TaskExitPhase.USER_TASKS, EXIT_BUDGET_MS) { true }

            assertTrue(platform.operations.isEmpty())
            assertEquals(WORK_DISPLAY, platform.tasks.single().displayId)
            val result = controller.publishedTaskResults().single()
            assertFalse(result.returnConfirmed)
            assertEquals(TaskDestination.ON_WORK_DISPLAY, result.destination)
            val failure = checkNotNull(result.returnError)
            assertEquals("Exit preflight unavailable", failure.cause.message)
            assertEquals(null, failure.locationError)
        } finally {
            controller.stopTaskTrackingAndAwaitBeforeExit(EXIT_BUDGET_MS)
        }
    }

    private companion object {
        const val USER_TASK = 12
        const val SECOND_USER_TASK = 13
        const val WORK_DISPLAY = 7
        const val EXIT_BUDGET_MS = 3000L
    }
}
