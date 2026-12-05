package com.rainng.androidctl

import org.json.JSONObject
import org.json.JSONString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TaskReturnEventsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aJournalWriteFailureDoesNotInterruptTheCaller() {
        val directoryOccupiedByFile = temporary.newFile("occupied")
        val events = TaskReturnEvents(File(directoryOccupiedByFile, "task-return.log"), "fixture-worker")
        events.record("exitCleanupEnded", json("taskResults" to emptyList<JSONObject>()))
    }

    @Test fun releaseBuildsWriteExitResultsAndFilterLifecycleEvents() {
        val output = temporary.newFile("task-return.log")
        val events = TaskReturnEvents(output, "fixture-worker")
        events.record("taskReturnStarted", json("displayId" to 7))
        events.record("exitCleanupEnded", json("taskResults" to listOf(json("taskId" to 12))))
        val records = output.readLines().map(::JSONObject)
        assertEquals(if (BuildConfig.DEBUG) 2 else 1, records.size)
        val result = records.single { it.getString("event") == "exitCleanupEnded" }
        val returnedTask = result.getJSONObject("data").getJSONArray("taskResults").getJSONObject(0)
        assertEquals(12, returnedTask.getInt("taskId"))
    }

    @Test fun logSizeIsBoundedAndRetainsTheLatestCompleteRecord() {
        val output = temporary.newFile("bounded.log")
        val events = TaskReturnEvents(output, "fixture-worker")
        val taskData = "应用".repeat(TaskReturnEvents.MAX_LOG_BYTES / 12)
        repeat(3) { index ->
            events.record("exitCleanupEnded", json("batch" to index, "taskResults" to taskData))
            assertTrue(output.length() <= TaskReturnEvents.MAX_LOG_BYTES)
        }
        assertEquals(2, JSONObject(output.readLines().last()).getJSONObject("data").getInt("batch"))
    }

    @Test fun anOversizedRecordDoesNotExceedTheBoundOrInterruptTheCaller() {
        val output = temporary.newFile("oversized.log")
        val events = TaskReturnEvents(output, "fixture-worker")
        events.record("exitCleanupEnded", json("taskResults" to "x".repeat(TaskReturnEvents.MAX_LOG_BYTES)))
        assertEquals(0L, output.length())
    }

    @Test fun aNonIoFailureDuringLoggingDoesNotInterruptTheCaller() {
        val output =
            object : File(temporary.root, "denied.log") {
                override fun length(): Long = throw SecurityException("Fixture denies file metadata")
            }
        TaskReturnEvents(output, "fixture-worker").record("exitCleanupEnded", json("taskResults" to emptyList<JSONObject>()))
        assertFalse(output.exists())
    }

    @Test fun aFormattingErrorDoesNotInterruptTheCaller() {
        val output = temporary.newFile("formatting.log")
        val invalidValue = JSONString { throw AssertionError("Fixture cannot serialize task results") }
        TaskReturnEvents(output, "fixture-worker").record("exitCleanupEnded", json("taskResults" to invalidValue))
        assertEquals(0L, output.length())
    }
}
