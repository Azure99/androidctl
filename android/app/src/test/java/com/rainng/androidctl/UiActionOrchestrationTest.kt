package com.rainng.androidctl

import android.content.ContextWrapper
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiActionOrchestrationTest {
    @Test fun clickOnALinkWithAnUnchangedWindowTitleRemainsUnsettled() {
        val link =
            node("old", "Link")
                .put("packageName", "fixture")
                .put("targetUrl", "https://example.org/")
                .put("actions", testActions("click"))
        val fixture = ActionFixture(command = "click", original = link)
        fixture.access.sampleNodes = { listOf(copy(link), node("other", "New page content")) }
        val result = fixture.perform()
        assertEquals(1, fixture.access.dispatches.size)
        assertEquals(
            UiAction.CLICK.platformId,
            fixture.access.dispatches
                .single()
                .action,
        )
        assertEquals("changed", result.getJSONObject("data").getJSONObject("observedChange").getString("state"))
        assertEquals("unsettled", result.getJSONObject("data").getString("settle"))
    }

    @Test fun actionReadTimeoutKeepsTheLastCompletedReason() = assertReadTimeout(TargetWait.ACTION_READY, completedRead = true)

    @Test fun firstActionReadTimeoutHasNoReadinessReason() = assertReadTimeout(TargetWait.ACTION_READY, completedRead = false)

    @Test fun rowSuggestionSampleTimeoutKeepsTheCompletedOriginalReadReason() = assertRowReadTimeout(confirmOriginal = false)

    @Test fun rowSuggestionConfirmationTimeoutKeepsTheCompletedOriginalReadReason() = assertRowReadTimeout(confirmOriginal = true)

    private fun assertRowReadTimeout(confirmOriginal: Boolean) {
        val row =
            node("row", "Option")
                .put("collectionItemInfo", json("rowIndex" to 0, "columnIndex" to 0))
                .put("actions", testActions("click"))
        val label = node("old", "Option", "row").put("packageName", "fixture")
        val control = node("control", parent = "row").put("checkable", true)
        val fixture = ActionFixture(command = "check", original = label, baselineExtra = listOf(row, control))
        fixture.access.sampleNodes = {
            if (!confirmOriginal) {
                fixture.now = fixture.run.budget.deadline
                fixture.run.budget.check()
            }
            listOf(row, label, control)
        }
        fixture.access.onRead = { read ->
            if (confirmOriginal && fixture.access.reads.size == 2) {
                fixture.now = fixture.run.budget.deadline
                fixture.run.budget.check(read.until)
            }
            fixture.access.current(read.original)
        }
        val result = fixture.perform()
        assertEquals("timeout", result.getJSONObject("error").getString("code"))
        val message = result.getJSONObject("error").getString("message")
        assertTrue(message, message.contains("last read: Original target is not ready for check: target does not expose the click action"))
        assertEquals(if (confirmOriginal) 2 else 1, fixture.access.reads.size)
        assertEquals(if (confirmOriginal) 1 else 0, fixture.run.samples)
        assertTrue(fixture.access.dispatches.isEmpty())
    }

    private fun assertReadTimeout(
        wait: TargetWait,
        completedRead: Boolean,
    ) {
        val fixture = timeoutFixture(wait, completedRead)
        val result = fixture.perform()
        assertEquals(wait.name, "timeout", result.getJSONObject("error").getString("code"))
        val message = result.getJSONObject("error").getString("message")
        if (completedRead) {
            assertTrue(wait.name + ": " + message, message.contains("last read: Original target is not ready"))
            assertTrue(wait.name, message.contains("target is disabled"))
        } else {
            assertEquals(wait.name, "Request budget exhausted", message)
        }
        if (wait == TargetWait.INPUT_FOCUS) {
            val data = result.getJSONObject("data")
            val focus = data.getJSONObject("focus")
            assertEquals("Focus confirmation timed out", Outcome.UNKNOWN, focus.getString("result"))
            assertTrue(focus.getJSONObject("data").getBoolean("sent"))
            assertEquals("timeout", focus.getJSONObject("error").getString("code"))
            val fill = data.getJSONObject("fill")
            assertEquals(Outcome.NOT_SENT, fill.getString("result"))
            assertFalse(fill.getJSONObject("data").getBoolean("sent"))
            assertFalse("Fill must not have started when focus confirmation times out", fill.has("error"))
        }
        assertTrue(fixture.access.dispatches.none { it.action == UiAction.FILL.platformId || it.action == UiAction.CLICK.platformId })
    }

    private fun timeoutFixture(
        wait: TargetWait,
        completedRead: Boolean,
    ): ActionFixture {
        val fixture =
            ActionFixture(
                command = if (wait == TargetWait.ACTION_READY) "click" else "fill",
                focused = wait != TargetWait.INPUT_FOCUS,
            )
        var waitingReads = 0
        fixture.access.onRead = { read ->
            val waiting =
                when (wait) {
                    TargetWait.ACTION_READY -> true
                    TargetWait.INPUT_FOCUS -> fixture.access.dispatches.any { it.action == UiAction.FOCUS.platformId }
                    TargetWait.PRE_FILL -> fixture.access.reads.size > 1
                }
            if (waiting) {
                waitingReads++
                if (!completedRead || waitingReads > 1) {
                    fixture.now = fixture.run.budget.deadline
                    fixture.run.budget.check(read.until)
                }
            }
            fixture.access.current(read.original).apply { if (waiting) put("enabled", false) }
        }
        return fixture
    }
}

private enum class TargetWait { ACTION_READY, INPUT_FOCUS, PRE_FILL }

private data class OriginalRead(
    val original: JSONObject,
    val requireInputFocus: Boolean,
    val afterValueWrite: Boolean,
    val at: Long,
    val until: Long,
)

private data class DispatchedAction(
    val action: Int,
    val ref: String,
    val at: Long,
)

private fun input(
    ref: String,
    text: String = "",
    focused: Boolean,
): JSONObject =
    node(ref, text)
        .put("packageName", "fixture")
        .put("className", "android.widget.EditText")
        .put("editable", true)
        .put("focused", focused)
        .put("actions", testActions("focus", "fill", "ime"))

private class ActionFixture(
    command: String = "fill",
    focused: Boolean = true,
    submit: Boolean = false,
    settleMs: Long = 1000,
    val original: JSONObject = input("old", focused = focused),
    baselineExtra: List<JSONObject> = emptyList(),
) {
    var now = 0L
    val access = ScriptedActionAccess(this)
    private val sessions = Sessions({ now }) { }
    private val owner = SessionOwner("pair", "task", "host")
    private val change = sessions.prepareChange(owner)
    private val lease = sessions.publish(change).also { sessions.finished(change.resource) }
    val backend = UiBackend(ActionContext(), sessions, "worker", actionAccess = access)
    val run =
        UiRun(
            command,
            lease,
            json("ref" to "old", "value" to "requested", "submit" to submit, "settleMs" to settleMs),
            UiBudget(10000) { now },
        )

    init {
        access.backend = backend
        UiSemantics.project(listOf(original))
        access.install(listOf(original) + baselineExtra, sequence = 1)
    }

    fun perform(): JSONObject =
        try {
            val result =
                try {
                    UiActions(backend).act(run)
                } catch (error: Exception) {
                    run.failure(error)
                }
            run.remember(result)
            result
        } finally {
            backend.snapshots.close(null)
        }
}

private class ScriptedActionAccess(
    private val fixture: ActionFixture,
) : UiActionAccess {
    lateinit var backend: UiBackend
    val reads = mutableListOf<OriginalRead>()
    val dispatches = mutableListOf<DispatchedAction>()
    var focusChecks = 0
    var onRead: ((OriginalRead) -> JSONObject)? = null
    var onDispatch: ((Int) -> Unit)? = null
    var sampleNodes: (() -> List<JSONObject>)? = null
    private val handles = mutableMapOf<AccessibilityNodeInfo, String>()
    private val signals = UiSignals(1, "androidctl")
    private var focused = fixture.original.optBoolean("focused")
    private var filled = false
    private var sequence = 1

    fun current(original: JSONObject): JSONObject =
        if (original.getString("ref") == "new") {
            copy(requireNotNull(relocated))
        } else if (filled && afterFill != null) {
            copy(requireNotNull(afterFill))
        } else {
            copy(fixture.original).put("focused", focused).apply { if (filled) put("text", "requested") }
        }

    override fun readOriginal(
        run: UiRun,
        node: AccessibilityNodeInfo,
        original: JSONObject,
        requireInputFocus: Boolean,
        afterValueWrite: Boolean,
        until: Long,
        expectedRoot: Pair<Int, String>?,
        checking: ((UiCheck) -> Unit)?,
    ): JSONObject {
        assertEquals("Original target ref must match the read node handle", original.getString("ref"), handles.getValue(node.source))
        checking?.invoke(check())
        run.budget.check(until)
        val read = OriginalRead(copy(original), requireInputFocus, afterValueWrite, fixture.now, until)
        reads.add(read)
        val fresh = onRead?.invoke(read) ?: current(original)
        UiSemantics.project(listOf(fresh))
        run.budget.check(until)
        return fresh
    }

    override fun dispatch(
        run: UiRun,
        node: AccessibilityNodeInfo,
        id: Int,
        arguments: () -> Bundle?,
        pending: JSONObject,
        started: (() -> Unit)?,
    ): ActionReceipt {
        run.budget.check()
        backend.beginDispatch(run, pending)
        started?.invoke()
        dispatches.add(DispatchedAction(id, handles.getValue(node.source), fixture.now))
        when (id) {
            UiAction.FOCUS.platformId -> focused = true
            UiAction.FILL.platformId -> filled = true
            UiAction.IME.platformId, UiAction.CLICK.platformId -> Unit
            else -> error("Unexpected platform action $id")
        }
        onDispatch?.invoke(id)
        return ActionReceipt(ActionAcceptance.Accepted(true), true)
    }

    override fun sample(
        run: UiRun,
        until: Long,
        before: JSONObject?,
        window: PostActionWindow?,
    ): UiSample {
        run.budget.beginSample(until) { fixture.now += it }
        val nodes = sampleNodes?.invoke() ?: listOf(current(fixture.original))
        val observation = install(nodes, ++sequence)
        window?.observeWindows(before, observation, observation.getJSONObject("selectionScope"))
        fixture.now += 10
        run.recordSample(observation)
        return UiSample(observation, check())
    }

    fun install(
        nodes: List<JSONObject>,
        sequence: Int,
    ): JSONObject {
        val projected = nodes.map(::copy)
        UiSemantics.project(projected)
        projected.forEach { it.put("refAvailable", true) }
        val observation =
            sampledTree(sequence, projected)
                .put("startedMs", fixture.now)
                .put("finishedMs", fixture.now + 10)
                .put("windows", JSONArray(listOf(observedWindow().put("title", "Same title"))))
        val targets =
            projected.associate { facts ->
                val handle = AccessibilityNodeInfo()
                handles[handle] = facts.getString("ref")
                facts.getString("ref") to UiTarget(handle, facts)
            }
        backend.snapshots.install(SnapshotAssembly(observation, targets), null)
        return observation
    }

    private fun check(): UiCheck {
        val previous = signals.beforeCheck(1)
        signals.receive(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, 0, 1)
        return UiCheck(signals, previous)
    }
}

private class ActionContext : ContextWrapper(null) {
    override fun getPackageName(): String = "androidctl"
}
