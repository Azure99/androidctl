package com.rainng.androidctl

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiActionsTest {
    @Test fun anExistingObservationFinishesUnknownFillWithoutReadingThePlatformAgain() {
        val fixture = FocusedInputFixture()
        val run = UiRun("fill", null, fixture.args, UiBudget(5000) { 0L })
        run.observation = fixture.after
        val backend = UiBackend(TestContext(), Sessions({ 0L }) { }, "worker")
        val before = fixture.progress.result()
        val result =
            UiActions(backend).finishAction(
                run,
                fixture.before,
                before,
                fixture.original,
                fixture.original,
                args = fixture.args,
                observation = PostActionObservation(json("settle" to "unsettled")),
            )
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("unsettled", result.getJSONObject("data").getString("settle"))
        assertEquals(
            "new",
            result
                .getJSONObject("data")
                .getJSONObject("effect")
                .getJSONObject("focusedInput")
                .getString("ref"),
        )
        assertEquals(
            structure(before.getJSONObject("data").getJSONObject("fill")),
            structure(result.getJSONObject("data").getJSONObject("fill")),
        )
        val response = run.response()
        assertEquals("unsettled", response.getJSONObject("data").getString("settle"))
        assertEquals(
            structure(result.getJSONObject("data").getJSONObject("fill")),
            structure(response.getJSONObject("data").getJSONObject("fill")),
        )
    }

    @Test fun platformFalseHasAnActionReasonWhileUnknownEvidenceStaysUnknown() {
        for (receipt in listOf(
            ActionReceipt(ActionAcceptance.Accepted(false), null),
            ActionReceipt(ActionAcceptance.Accepted(true), false),
        )) {
            val response = JSONObject(encodeWorkerResult(platformActionResult("click", receipt))).getJSONObject("result")
            assertEquals(Outcome.FAILED, response.getString("result"))
            assertEquals("Platform returned false for the requested action", response.getString("reason"))
            assertEquals(structure(receipt.json()), structure(response.getJSONObject("data").getJSONObject("platform")))
        }
        for (receipt in listOf(
            ActionReceipt(ActionAcceptance.Accepted(false), true),
            ActionReceipt(ActionAcceptance.Accepted(true), null),
            ActionReceipt(ActionAcceptance.Failed(json("code" to "binder", "message" to "Unavailable")), null),
        )) {
            val result = platformActionResult("click", receipt)
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertTrue(result.isNull("reason"))
        }
    }

    @Test fun finalClickNotReadyDoesNotSuggestAnUnrelatedAncestorOrDispatch() {
        val backend = UiBackend(TestContext(), Sessions({ 0L }) { }, "worker")
        val row = node("e1").put("refAvailable", true).put("actions", testActions("click"))
        val label = node("e2", "Label", "e1").put("refAvailable", true)
        backend.snapshots.install(SnapshotAssembly(sampledTree(nodes = listOf(row, label)), emptyMap()), null)
        var now = 0L
        val run =
            UiRun(
                "click",
                Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                json("ref" to "e2"),
                UiBudget(5000) { now },
            )
        now = 5000L
        val rejected =
            assertThrows(Rejected::class.java) {
                UiActions(backend).awaitAction(run, AccessibilityNodeInfo(), label, UiAction.CLICK)
            }
        val response = run.failure(rejected)
        assertEquals(Outcome.NOT_SENT, response.getString("result"))
        assertEquals("notReady", response.getJSONObject("error").getString("code"))
        assertEquals("Original target is not ready within the request budget", response.getString("reason"))
        assertFalse(response.getJSONObject("data").optBoolean("dispatchStarted"))
        backend.snapshots.close(null)
    }

    @Test fun rangeRemainsOutsideTheWorkerLocateGrammar() {
        val backend = UiBackend(TestContext(), Sessions({ 0L }) { }, "worker")
        val run =
            UiRun(
                "locate",
                Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                json("action" to "range"),
                UiBudget(5000) { 0L },
            )
        val explicitRange = assertThrows(Rejected::class.java) { UiActions(backend).locate(run) }
        assertEquals("arguments", explicitRange.code)
        assertEquals("action", explicitRange.argument)
        assertEquals("locate does not support range; use its explicit REF command", explicitRange.message)
        run.args.put("action", "not-an-action")
        val unknown = assertThrows(Rejected::class.java) { UiActions(backend).locate(run) }
        assertEquals("arguments", unknown.code)
        assertEquals("action", unknown.argument)
        val allowed =
            unknown.message
                .orEmpty()
                .substringAfter("; use ")
                .split("|")
        assertFalse("range" in allowed)
        assertEquals(true, "click" in allowed)
    }

    private class TestContext : ContextWrapper(null) {
        override fun getPackageName(): String = "androidctl"

        override fun createPackageContext(
            packageName: String,
            flags: Int,
        ): Context = this

        override fun getPackageManager(): PackageManager? = null
    }

    @Test fun fillScopeRejectionKeepsAllRequestedStepResultsBeforeDispatch() {
        for (scope in listOf(json("package" to "other"), json("windows" to JSONArray(listOf(2, 3))))) {
            val budget = UiBudget(5000) { 0L }
            val backend = UiBackend(TestContext(), Sessions({ 0L }) { }, "worker")
            val field =
                node("e1")
                    .put("packageName", "pkg")
                    .put("editable", true)
                    .put("className", "android.widget.EditText")
                    .put("actions", testActions("focus", "fill"))
            UiSemantics.project(listOf(field))
            val tree = sampledTree(nodes = listOf(field))
            backend.snapshots.install(
                SnapshotAssembly(
                    tree,
                    mapOf("e1" to UiTarget(AccessibilityNodeInfo(), field)),
                ),
                null,
            )
            val run =
                UiRun(
                    "fill",
                    Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS),
                    json("ref" to "e1", "value" to "42", "submit" to true, "scope" to scope),
                    budget,
                )
            run.remember(UiActions(backend).act(run))
            val response = run.response()
            assertEquals(Outcome.NOT_SENT, response.getString("result"))
            assertEquals("scopeMismatch", response.getJSONObject("error").getString("code"))
            val data = response.getJSONObject("data")
            assertFalse(data.getBoolean("dispatchStarted"))
            for (step in listOf("focus", "fill", "submit")) {
                val result = data.getJSONObject(step)
                assertEquals(Outcome.NOT_SENT, result.getString("result"))
                assertFalse(result.getJSONObject("data").getBoolean("sent"))
            }
            assertEquals("scopeMismatch", data.getJSONObject("fill").getJSONObject("error").getString("code"))
            assertFalse(data.getJSONObject("focus").has("error"))
            assertFalse(data.getJSONObject("submit").has("error"))
            backend.snapshots.close(null)
        }
    }
}
