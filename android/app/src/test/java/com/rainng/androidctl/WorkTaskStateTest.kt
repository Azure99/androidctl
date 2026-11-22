package com.rainng.androidctl

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkTaskStateTest {
    @Test fun newestLeaseOwnsTheTaskRegardlessOfWhereTheCandidatesWereCollected() {
        val identity = TaskIdentity(userId = 0, taskId = 12)
        val oldPlatform = WorkTaskFixture()
        val newPlatform = WorkTaskFixture()
        val oldController = oldPlatform.controller(displayId = 7, originatingLeaseId = 1L)
        val newController = newPlatform.controller(displayId = 8, originatingLeaseId = 2L)
        try {
            oldPlatform.tasks = listOf(WorkTaskFixture.task(identity.taskId, 7))
            newPlatform.tasks = listOf(WorkTaskFixture.task(identity.taskId, 8))
            oldController.readStatusAndProtectMain()
            newController.readStatusAndProtectMain()
            for (candidates in listOf(listOf(oldController, newController), listOf(newController, oldController))) {
                val ownership = TaskFactOwnership(candidates)
                assertTrue(ownership.ownsTask(newController, identity))
                assertFalse(ownership.ownsTask(oldController, identity))
                assertEquals(listOf(oldController), ownership.olderControllers(newController))
            }
        } finally {
            oldController.close()
            newController.close()
        }
    }

    @Test fun completeAffinityLinesExposeTheRootAndHiddenStateIndependently() {
        val dump =
            """
            * Recent #0: Task{665c6f4 #490 type=standard A=1000:com.android.settings}
              userId=0 effectiveUid=1000
              affinity=1000:com.android.settings
              isTrimmable=true isForceHidden=false
            * Recent #1: Task{35c724 #676 type=standard A=10341:fixture.current}
              userId=0 effectiveUid=10341
              affinity=10341:fixture.current root=10341:fixture.root
            * Recent #2: Task{abc #677 type=standard A=10341:fixture.current}
              affinity=10341:fixture.current root=null
              isForceHidden=true
            """.trimIndent()
        val tasks = parseTaskMetadata(dump)
        assertEquals("1000:com.android.settings", tasks.getValue(490).affinity)
        assertEquals(false, tasks.getValue(490).hidden)
        assertEquals("10341:fixture.root", tasks.getValue(676).affinity)
        assertEquals(null, tasks.getValue(676).hidden)
        assertTrue(tasks.getValue(677).affinityKnown)
        assertEquals(null, tasks.getValue(677).affinity)
        assertEquals(true, tasks.getValue(677).hidden)
    }

    @Test fun visibleMainTaskIsWatchedOnlyWithTheDisplayOnAndNoUnoccludedKeyguard() {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        assertTrue(platform.read().watching(task))
        platform.mainDisplayState = Display.STATE_OFF
        assertFalse(platform.read().watching(task))
        platform.mainDisplayState = Display.STATE_DOZE
        assertFalse(platform.read().watching(task))
        platform.mainDisplayState = Display.STATE_ON
        platform.mainDisplayLockState = MainDisplayLockState.Locked(occluded = false)
        assertFalse(platform.read().watching(task))
        platform.mainDisplayLockState = MainDisplayLockState.Locked(occluded = true)
        assertTrue(platform.read().watching(task))
        assertFalse(platform.read().watching(task.copy(displayId = 7)))
    }
}
