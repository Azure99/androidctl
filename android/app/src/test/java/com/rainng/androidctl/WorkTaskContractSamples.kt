package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executor

internal object WorkTaskContractSamples {
    fun results(): List<JSONObject> =
        listOf(
            closeResult("session-close-returned", hiddenReadback = false),
            closeResult("session-close-call-returned", hiddenReadback = null),
            closeResult("session-close-partial", hiddenReadback = true),
            borrowedResult(),
            protectionResult(),
            departureResult(),
            initialReturnStatusResult(),
            pendingStatusResult(),
            pendingOpenResult(),
            terminalStatusResult(),
            visibilityWarningOpenResult(),
            unknownOriginCloseResult(),
            separatePackageStartResult(),
            sessionProtectionResult(listenerFailure = null),
            sessionProtectionResult(SecurityException("Fixture listener registration refused")),
        )

    private fun initialReturnStatusResult(): JSONObject {
        val fixture = ControllerNotificationTest.InitialReturnFixture()
        try {
            fixture.stop()
            return sample("task-return-initial-status", "status", json(), outcome("status", data = fixture.statusData()))
        } finally {
            fixture.finishInitialAttempt()
            fixture.close()
        }
    }

    private fun sessionProtectionResult(listenerFailure: Exception?): JSONObject =
        sample(
            if (listenerFailure == null) "session-open-event-protection" else "session-open-command-protection",
            "session.open",
            json("displayKind" to "virtual", "idleSeconds" to 600),
            SessionMainProtectionReceiptTest.workSessionReceipt(listenerFailure),
        )

    private fun separatePackageStartResult(): JSONObject {
        val fixture = ActivityFixture(target = DisplayTarget(DisplayKind.VIRTUAL, 7))
        val handler = fixture.handler
        fixture.run.args.put("package", handler.packageName)
        val userPage = "${handler.packageName}/${handler.packageName}.ExistingUserPage"
        fixture.beforeLive =
            listOf(
                WorkTaskFixture.task(20, 0, packageName = handler.packageName).copy(
                    realActivity = userPage,
                    affinityIntentComponent = userPage,
                    rootAffinity = "10001:user-page",
                ),
            )
        try {
            return sample("open-created-multiple-task", "open", fixture.run.args, fixture.execute())
        } finally {
            fixture.run.lease.taskController
                ?.close()
        }
    }

    private fun taskStatus(fixture: TaskReturnCoordinatorTest.RetainedReturn): JSONObject {
        val data =
            json(
                "sampledAtElapsedMs" to fixture.clock.now,
                "sampledAtEpochMs" to java.time.Instant
                    .parse("2026-12-13T00:00:00Z")
                    .toEpochMilli() + fixture.clock.now,
                "finalHandlings" to fixture.coordinator.terminalStatus(),
                "taskVisibilityWarning" to fixture.coordinator.visibilityWarning(),
            )
        val displays = org.json.JSONArray()
        if (!fixture.controller.isTaskTrackingStopped) {
            val display =
                fixture.controller
                    .readStatusAndProtectMain()
                    .toJson(authorizationEnded = true)
            fixture.coordinator.timing(7)?.let { timing -> for (key in timing.keys()) display.put(key, timing.get(key)) }
            displays.put(display)
        }
        return data.put("workDisplays", displays)
    }

    private fun unknownOriginCloseResult(): JSONObject {
        val platform = WorkTaskFixture()
        platform.listenerError = SecurityException("Fixture task listener registration refused")
        platform.appName = "Fixture Notes"
        val controller = platform.controller()
        platform.tasks = listOf(WorkTaskFixture.task(12, 7))
        try {
            val lease = WorkTaskFixture.run("session.close").lease.apply { taskController = controller }
            val disposition = releaseDisplayTasks("session close", lease, handoffToMain = false) {}
            val response = attachTaskDisposition(sessionCloseReceipt("task", UiCleanupStatus(true, null)), disposition)
            return sample("task-return-listener-unknown-close", "session.close", json(), response)
        } finally {
            controller.close()
        }
    }

    private fun pendingStatusResult(): JSONObject {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        try {
            fixture.start()
            return sample("task-return-pending-status", "status", json(), outcome("status", data = taskStatus(fixture)))
        } finally {
            fixture.close()
        }
    }

    private fun pendingOpenResult(): JSONObject {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        try {
            fixture.start()
            val args = json("displayKind" to "main", "idleSeconds" to 600)
            val rejected =
                try {
                    fixture.coordinator.retryReturnsAndRecoverTerminalVisibilityBeforeAdmission(10000)
                    error("The retained task must refuse admission")
                } catch (error: Rejected) {
                    error
                }
            val run = WorkTaskFixture.run("session.open", args)
            return sample("task-return-pending-open", "session.open", args, run.failure(rejected))
        } finally {
            fixture.close()
        }
    }

    private fun terminalStatusResult(): JSONObject {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(300000)
            return sample("task-return-terminal-status", "status", json(), outcome("status", data = taskStatus(fixture)))
        } finally {
            fixture.close()
        }
    }

    private fun visibilityWarningOpenResult(): JSONObject {
        val fixture = TaskReturnCoordinatorTest.RetainedReturn()
        try {
            fixture.start()
            fixture.clock.advanceTo(300000)
            val sessions = Sessions({ SystemClock.elapsedRealtime() }) {}
            val context =
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                }
            val executor = Executor { it.run() }
            val ui =
                UiBackend(
                    context,
                    sessions,
                    "worker",
                    executor,
                    returnCoordinator = fixture.coordinator,
                    readDeviceFacts = {
                        json(
                            "userId" to 0,
                            "displayId" to 0,
                            "displayState" to android.view.Display.STATE_ON,
                            "displayInteractive" to true,
                            "keyguardShowing" to false,
                            "deviceLocked" to false,
                        )
                    },
                    acquireMainPower = {},
                )
            val args = json("displayKind" to "main", "idleSeconds" to 600)
            val response = ui.targets.execute(WorkTaskFixture.owner, "session.open", args, SystemClock.elapsedRealtime() + 5000)
            return sample("task-visibility-warning-open", "session.open", args, response)
        } finally {
            fixture.close()
        }
    }

    private fun closeResult(
        name: String,
        hiddenReadback: Boolean?,
    ): JSONObject {
        val platform = WorkTaskFixture()
        platform.tasks = listOf(WorkTaskFixture.task(12, 0))
        platform.hiddenReadback = hiddenReadback
        val controller = platform.controller()
        try {
            controller.prepareOpen(
                WorkTaskFixture.run("open", json("package" to "example.app")),
                checkNotNull(platform.tasks.single().topActivityInfo),
            )
            val lease = WorkTaskFixture.run("session.close").lease.apply { taskController = controller }
            val response =
                try {
                    val disposition = releaseDisplayTasks("session close", lease, handoffToMain = false) {}
                    attachTaskDisposition(sessionCloseReceipt("task", UiCleanupStatus(true, null)), disposition)
                } catch (error: TaskReleaseRefused) {
                    error.receipt
                }
            return sample(name, "session.close", json(), response)
        } finally {
            controller.close()
        }
    }

    private fun borrowedResult(): JSONObject {
        val fixture = ActivityFixture(DisplayTarget(DisplayKind.VIRTUAL, 7))
        fixture.run.args.put("package", "contacts.app")
        fixture.beforeLive = listOf(fixture.live(displayId = 0).copy(visible = false))
        return try {
            val result = fixture.execute()
            sample("open-borrowed", "open", fixture.run.args, result)
        } finally {
            fixture.run.lease.taskController
                ?.close()
        }
    }

    private fun protectionResult(): JSONObject {
        val platform = WorkTaskFixture()
        val task = WorkTaskFixture.task(12, 0, visible = true)
        platform.tasks = listOf(task)
        val controller = platform.controller()
        val run = WorkTaskFixture.run("snapshot")
        try {
            controller.beginCommand(run)
            platform.tasks = listOf(task.copy(displayId = 7))
            controller.readTasksAndProtectMain(run)
            controller.endCommand(run)
            run.remember(outcome("snapshot"))
            return sample("snapshot-main-protection", "snapshot", run.args, run.response())
        } finally {
            controller.close()
        }
    }

    private fun departureResult(): JSONObject {
        val platform = WorkTaskFixture()
        val controller = platform.controller()
        val opening = WorkTaskFixture.run("open")
        val task = WorkTaskFixture.task(20, 7, visible = true)
        platform.tasks = listOf(task)
        controller.readTasksAndProtectMain(opening)
        platform.tasks = listOf(task.copy(displayId = 0))
        val run = WorkTaskFixture.run("click", json("ref" to "e7"))
        try {
            try {
                controller.beginCommand(run)
                error("Departure must refuse a mutating command")
            } catch (error: Rejected) {
                run.remember(run.failure(error))
            }
            controller.endCommand(run)
            return sample("click-task-left-work-display", "click", run.args, run.response())
        } finally {
            controller.close()
        }
    }

    private fun sample(
        name: String,
        command: String,
        args: JSONObject,
        response: JSONObject,
    ): JSONObject = json("name" to name, "request" to json("command" to command, "args" to args), "response" to response)
}
