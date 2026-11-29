package com.rainng.androidctl

import android.content.Intent
import org.json.JSONObject
import org.junit.Assert.assertSame

internal class ActivityFixture(
    target: DisplayTarget = DisplayTarget.MAIN,
    timeoutMs: Long = 5000,
) {
    val handler = ActivityInfoFact("contacts.app", "contacts.app.EditorAlias", "contacts.app.Editor", 10001, 0, 0)
    var now = 0L
    val run =
        UiRun(
            "open",
            Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS, target),
            JSONObject(),
            UiBudget(timeoutMs) { now },
        )

    var prepared = PreparedActivity(RecordingActivityIntent(), "video/mp4", handler, listOf(handler))
    var code = 0
    var preparations = 0
    var startPreparations = 0
    var starts = 0
    var pauses = 0
    var liveReads = 0
    var observations = 0
    var observationUntil = 0L
    var startError: Exception? = null
    var prepareError: Exception? = null
    var prepareStartError: Exception? = null
    var taskError: Exception? = null
    val permissionPrompt = ActivityInfoFact("permission.controller", "permission.controller.Grant", uid = 10020)
    var promptError: Exception? = null
    var promptReads = 0
    var afterStart: () -> Unit = {}
    var beforeDispatch: () -> Unit = {}
    var duringObservation: () -> Unit = {}
    var duringLandingRead: () -> Unit = {}
    var duringPause: () -> Unit = {}
    var beforeLive = emptyList<LiveTaskFact>()
    var afterTaskControllerCreated: (WorkTaskFixture) -> Unit = {}
    var afterLive = listOf(live())

    fun live(
        displayId: Int = run.lease.target.displayId,
        uid: Int = 10001,
    ): LiveTaskFact =
        LiveTaskFact(
            9,
            0,
            displayId,
            true,
            handler.component,
            handler.component,
            handler.actualComponent,
            handler.component,
            handler.component,
            handler.copy(uid = uid),
        )

    fun execute(ownPackage: String = "controller.app"): JSONObject {
        if (run.lease.target.kind == DisplayKind.VIRTUAL) {
            val tasks = WorkTaskFixture()
            tasks.tasks = beforeLive
            tasks.readTasks = { if (starts == 0) beforeLive else afterLive }
            tasks.afterMove = { beforeLive = tasks.tasks }
            tasks.afterRead = { taskError?.let { throw it } }
            run.lease.taskController = tasks.controller(now = { now })
            afterTaskControllerCreated(tasks)
        }
        return ActivityLaunch(
            run,
            ownPackage,
            object : ActivityPlatform {
                override fun prepare(): PreparedActivity {
                    preparations++
                    prepareError?.let { throw it }
                    return prepared
                }

                override fun readTasksAndProtectMain(): List<LiveTaskFact> {
                    liveReads++
                    taskError?.let { throw it }
                    if (starts == 0) return beforeLive
                    duringLandingRead()
                    return run.lease.taskController?.readTasksAndProtectMain(run) ?: afterLive
                }

                override fun permissionPrompts(): List<ActivityInfoFact> {
                    promptReads++
                    promptError?.let { throw it }
                    return listOf(permissionPrompt)
                }

                override fun prepareStart(
                    prepared: PreparedActivity,
                    handler: ActivityInfoFact,
                ): () -> Int {
                    startPreparations++
                    assertSame(this@ActivityFixture.prepared, prepared)
                    assertSame(prepared.resolved, handler)
                    prepareStartError?.let { throw it }
                    return {
                        starts++
                        startError?.let { throw it }
                        afterStart()
                        code
                    }
                }
            },
            pause = {
                pauses++
                duringPause()
                now += minOf(UiBudget.SAMPLE_MS, run.budget.remaining())
            },
        ) {
            beforeDispatch()
            run.begin(it)
        }.perform { result, until ->
            observations++
            observationUntil = until
            duringObservation()
            result
        }
    }
}

internal class RecordingActivityIntent : Intent() {
    private var appliedFlags = 0

    override fun addFlags(flags: Int): Intent {
        appliedFlags = appliedFlags or flags
        return this
    }

    override fun getFlags(): Int = appliedFlags
}
