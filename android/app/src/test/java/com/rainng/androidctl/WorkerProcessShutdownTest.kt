package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkerProcessShutdownTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun launcherSystemExitReturnsTasksAndHaltsBeforeTheExitDeadline() {
        val events = runChild("cleanup")
        val received = events.single { it.getString("event") == "exitReceived" }.getJSONObject("data")
        assertEquals("VM_SHUTDOWN", received.getString("reason"))
        val result = events.single { it.getString("event") == "exitCleanupEnded" }.getJSONObject("data")
        val taskResults = result.getJSONArray("taskResults")
        assertEquals(1, taskResults.length())
        for (task in taskResults.objects()) {
            assertEquals(12, task.getInt("taskId"))
            assertTrue(task.getBoolean("returnConfirmed"))
            assertEquals(0, task.getInt("lastDisplayId"))
        }
        assertTrue(events.any { it.getString("event") == "exitCleanupEnded" })
        assertFalse(events.any { it.getString("event") == "exitDeadlineReached" })
        val haltedAt = events.single { it.getString("event") == "fixtureHalt" }.getLong("elapsedMs")
        assertTrue(haltedAt < received.getLong("deadlineElapsedMs"))
    }

    @Test fun blockedCleanupStillHaltsWhileRuntimeExitIsWaitingForShutdownHooks() {
        val events = runChild("blocked")
        val received = events.single { it.getString("event") == "exitReceived" }.getJSONObject("data")
        assertEquals("VM_SHUTDOWN", received.getString("reason"))
        assertTrue(events.any { it.getString("event") == "fixtureCleanupEntered" })
        assertFalse(events.any { it.getString("event") == "exitCleanupEnded" })
        assertEquals(received.getLong("receivedAtElapsedMs") + 3000, received.getLong("deadlineElapsedMs"))
        val task = exitTaskResult(events)
        assertUnprocessedTaskIsRecorded(task)
        val haltedAt = events.single { it.getString("event") == "fixtureHalt" }.getLong("elapsedMs")
        val processEndLimit = received.getLong("deadlineElapsedMs") + 300
        assertTrue("Child halt at $haltedAt exceeded the process end limit $processEndLimit", haltedAt <= processEndLimit)
        assertEquals(1, events.count { it.getString("event") == "fixtureHalt" })
    }

    @Test fun forceStopServerDeathAndLauncherExitShareTheFirstDeadlineAndCleanup() {
        val events = runChild("force-first")
        val received = events.single { it.getString("event") == "exitReceived" }.getJSONObject("data")
        assertEquals("FORCE", received.getString("reason"))
        assertEquals(1, events.count { it.getString("event") == "fixtureCleanupEntered" })
        val repeated = events.filter { it.getString("event") == "fixtureExitRequest" }
        val reasons = repeated.map { it.getJSONObject("data").getString("reason") }.toSet()
        assertTrue(reasons.containsAll(setOf("STOP_IDLE", "SHIZUKU_DIED", "VM_SHUTDOWN")))
        for (request in repeated) {
            assertEquals(received.getLong("deadlineElapsedMs"), request.getJSONObject("data").getLong("deadlineElapsedMs"))
        }
        assertEquals(received.getLong("receivedAtElapsedMs") + 3000, received.getLong("deadlineElapsedMs"))
        val task = exitTaskResult(events)
        assertUnprocessedTaskIsRecorded(task)
    }

    private fun exitTaskResult(events: List<JSONObject>): JSONObject {
        val result =
            events.single {
                it.getString("event") == "exitCleanupEnded" || it.getString("event") == "exitDeadlineReached"
            }
        val taskResults = result.getJSONObject("data").getJSONArray("taskResults")
        assertEquals(1, taskResults.length())
        return taskResults.getJSONObject(0)
    }

    private fun assertUnprocessedTaskIsRecorded(task: JSONObject) {
        assertEquals(12, task.getInt("taskId"))
        assertEquals(7, task.getInt("lastDisplayId"))
        assertFalse(task.getBoolean("returnConfirmed"))
        assertEquals("onWorkDisplay", task.getString("destination"))
        assertEquals("timeout", task.getJSONObject("returnError").getString("code"))
    }

    private fun runChild(mode: String): List<JSONObject> {
        val journal = temporary.newFile("$mode.jsonl")
        val output = temporary.newFile("$mode-output.txt")
        val operatingSystem = requireNotNull(System.getProperty("os.name"))
        val javaName = if (operatingSystem.startsWith("Windows")) "java.exe" else "java"
        val executable = File(System.getProperty("java.home"), "bin/$javaName")
        val process =
            ProcessBuilder(
                executable.absolutePath,
                "-classpath",
                childClasspath(),
                WorkerProcessShutdownChild::class.java.name,
                mode,
                journal.absolutePath,
            ).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Child did not halt:\n${output.readText()}", process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, process.exitValue())
            return journal.readLines().map(::JSONObject)
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                assertTrue("Timed out destroying the child JVM", process.waitFor(5, TimeUnit.SECONDS))
            }
        }
    }

    private fun childClasspath(): String {
        val entries = linkedSetOf<String>()
        val runtimeClasspath = requireNotNull(System.getProperty("java.class.path"))
        entries.addAll(runtimeClasspath.split(File.pathSeparator))
        var loader: ClassLoader? = javaClass.classLoader
        while (loader != null) {
            val urls = (loader as? URLClassLoader)?.urLs.orEmpty()
            for (url in urls.filter { it.protocol == "file" }) {
                entries.add(File(url.toURI()).absolutePath)
            }
            loader = loader.parent
        }
        return entries.joinToString(File.pathSeparator)
    }
}

/** Only run by the child JVM above; never invoke process termination in the JUnit JVM. */
internal object WorkerProcessShutdownChild {
    @JvmStatic fun main(arguments: Array<String>) {
        val mode = arguments[0]
        val journal = File(arguments[1])
        val record: (String, JSONObject) -> Unit = { name, data ->
            synchronized(journal) {
                journal.appendText(json("event" to name, "elapsedMs" to SystemClock.elapsedRealtime(), "data" to data).toString() + "\n")
            }
        }
        val sessions = Sessions(SystemClock::elapsedRealtime) {}
        val context =
            object : ContextWrapper(null) {
                override fun getPackageName(): String = "androidctl"
            }
        val platform = WorkTaskFixture()
        val user = WorkTaskFixture.task(12, 0)
        platform.tasks = listOf(user)
        val controller =
            WorkTaskController(
                displayId = 7,
                platform = platform,
                initial = platform.read(),
                withCurrentLease = { _, action -> action() },
                originatingLeaseId = 1L,
                event = record,
            )
        val handler = checkNotNull(user.topActivityInfo)
        val lease = sessions.openForTest(WorkTaskFixture.owner, target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        controller.prepareOpen(
            UiRun("open", lease, json("package" to handler.packageName), UiBudget(SystemClock.elapsedRealtime() + 5000)),
            handler,
        )
        lease.taskController = controller
        val returns = TaskReturnCoordinator({ TaskReturnPowerFixture() }, { _, _ -> })
        val ui = UiBackend(context, sessions, "worker", returnCoordinator = returns)
        val cleanupEntered = CountDownLatch(1)
        val exit =
            WorkerExit(
                ui = ui,
                event = record,
                terminate = { status ->
                    record("fixtureHalt", json())
                    Runtime.getRuntime().halt(status)
                },
                invalidateSessionForExit = { reason ->
                    record("fixtureCleanupEntered", json())
                    cleanupEntered.countDown()
                    if (mode != "cleanup") CountDownLatch(1).await()
                    sessions.invalidateSessionAndStopForExit(reason)
                },
            )
        val requestExit: (WorkerExitReason, Long) -> Long = { reason, receivedAt ->
            val deadline = exit.request(reason, receivedAt)
            sessions.rejectFurtherWorkForExit()
            record("fixtureExitRequest", json("reason" to reason.name, "deadlineElapsedMs" to deadline))
            deadline
        }
        val lifetime = WorkerProcessLifetime(requestExit)
        val server = ShizukuServerFixture()
        lifetime.observeShizukuServer(server.binder)
        lifetime.installShutdownHook()
        if (mode == "force-first") {
            requestExit(WorkerExitReason.FORCE, SystemClock.elapsedRealtime())
            check(cleanupEntered.await(5, TimeUnit.SECONDS)) { "Cleanup never started" }
            Thread { requestExit(WorkerExitReason.STOP_IDLE, SystemClock.elapsedRealtime()) }.start()
            Thread { server.die() }.start()
        }
        System.exit(0)
    }
}
