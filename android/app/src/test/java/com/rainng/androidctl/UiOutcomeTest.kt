package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class UiOutcomeTest {
    @Test fun navigationReportsLoadingAndGeometryOnlyChangesWithoutChangingTheSamplingClassification() {
        val target = node("e1", "List title")
        UiSemantics.project(listOf(target))
        val before = sampledTree(nodes = listOf(target)).put("windows", JSONArray(listOf(observedWindow().put("title", "List"))))
        val after = copy(before).put("sequence", 2)
        after.getJSONArray("nodes").getJSONObject(0).put("bounds", JSONArray(listOf(0, 1, 100, 100)))
        val samples = SettledSamples(before)
        repeat(2) { samples.accept(after) }
        assertEquals(Settlement.CHANGED, samples.classification())
        assertEquals("changed", samples.report(after, 1500).getString("settle"))
        assertEquals("unsettled", samples.report(after, 1500, navigation = true).getString("settle"))
        assertEquals(Settlement.CHANGED, samples.classification())
        after.getJSONArray("windows").getJSONObject(0).put("title", "New page")
        repeat(2) { samples.accept(after) }
        assertEquals("changed", samples.report(after, 1500, navigation = true).getString("settle"))
        for (text in listOf("正在加载", "Loading…")) {
            after.getJSONArray("nodes").getJSONObject(0).put("text", text)
            repeat(2) { samples.accept(after) }
            assertEquals(Settlement.CHANGED, samples.classification())
            assertEquals("loading", samples.report(after, 1500, navigation = true).getString("settle"))
        }
    }

    @Test fun recordingAndProjectingActionFactsOwnIndependentCopies() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("click", lease, JSONObject(), UiBudget(5000) { 0 })
        val observationError = IllegalStateException("Post-action observation failed")
        val target = node("e7", "Search")
        UiSemantics.project(listOf(target))
        run.resolve("original", target)
        run.select("click", target)
        val pending = outcome("click", Outcome.UNKNOWN, "Platform action result pending")
        val pendingBefore = pending.toString()
        run.begin(pending)
        assertEquals(pendingBefore, pending.toString())
        pending.put("reason", "Caller changed pending")
        assertEquals("Platform action result pending", run.failure(observationError).getString("reason"))

        val completed = outcome("click", reason = "Platform returned")
        val completedBefore = completed.toString()
        run.remember(completed)
        assertEquals(completedBefore, completed.toString())
        completed.put("reason", "Caller changed result")
        val known = run.failure(observationError)
        known.getJSONObject("data").put("dispatchStarted", false)
        known.put("reason", "Caller changed known")
        val fresh = node("e8", "Fresh target")
        UiSemantics.project(listOf(fresh))
        run.resolve("signature", fresh)
        run.select("long-click", fresh)
        val failed = run.failure(observationError)
        assertEquals(
            "e8",
            failed
                .getJSONObject("data")
                .getJSONObject("resolved")
                .getJSONObject("target")
                .getString("ref"),
        )
        assertEquals(
            "e8",
            failed
                .getJSONObject("data")
                .getJSONObject("selected")
                .getJSONObject("target")
                .getString("ref"),
        )
        val response = run.response()
        assertEquals("Platform returned", response.getString("reason"))
        assertTrue(response.getJSONObject("data").getBoolean("dispatchStarted"))
        assertFalse(response.getJSONObject("data").has("sent"))
        assertEquals("long-click", response.getJSONObject("data").getJSONObject("selected").getString("action"))
        assertEquals(
            "e8",
            response
                .getJSONObject("data")
                .getJSONObject("resolved")
                .getJSONObject("target")
                .getString("ref"),
        )
        assertEquals(
            "e7",
            known
                .getJSONObject("data")
                .getJSONObject("resolved")
                .getJSONObject("target")
                .getString("ref"),
        )
        assertEquals("click", known.getJSONObject("data").getJSONObject("selected").getString("action"))
        val frozen = response.toString()
        run.remember(outcome("click", Outcome.FAILED, "Late local record"))
        run.select("click", target)
        assertEquals(frozen, response.toString())
        response.getJSONObject("data").put("dispatchStarted", false)
        assertTrue(run.failure(observationError).getJSONObject("data").getBoolean("dispatchStarted"))
    }

    @Test fun publishedWaitKeepsKnownBaselineAtExpiryBeforeTheFirstSample() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val delivery = UiDelivery(sessions, "worker")
        val before = tree("Before").put("sequence", 1).put("selectionScope", JSONObject())
        val capture = delivery.createCapture(lease, before, false, UiBudget(5000) { 0L })
        val args = json("screenChange" to true)
        val wait = UiWait(args)
        val run = UiRun("wait", lease, args, UiBudget(5000) { 0 })
        run.remember(wait.start(delivery, lease, before, computedAtMs = 1500L))
        val response = run.response(expired = true)
        val data = response.getJSONObject("data")
        val predicate = data.getJSONObject("predicate")
        assertEquals(Outcome.FAILED, response.getString("result"))
        assertEquals(capture, predicate.getString("baselineCapture"))
        assertEquals(1L, predicate.getLong("baselineSequence"))
        for (field in listOf("sequence", "complete", "currentScope")) assertFalse(predicate.has(field))
        for (field in listOf("requested", "selected", "sent", "dispatchStarted")) assertFalse(data.has(field))
        assertTrue(data.has("snapshotError"))
    }

    @Test fun treePublicationFailurePreservesTheExecutedFillPrefix() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(SessionOwner("pair", "task", "host"))
        val budget = UiBudget(5000) { 0L }
        val run = UiRun("fill", lease, json("value" to "42", "submit" to true), budget)
        val progress = FillProgress(null, submitRequested = true)
        progress.started(FillStep.FOCUS)
        run.begin(progress.pending(FillStep.FOCUS, "Focus pending"))
        progress.record(FillStep.FOCUS, outcome("focus"))
        progress.started(FillStep.FILL)
        progress.record(FillStep.FILL, outcome("fill", Outcome.UNKNOWN, "Field write was not confirmed"))
        val known = progress.result()
        run.remember(known)
        val oversized = tree("x".repeat(Limits.TREE_BYTES + 1)).put("sequence", 1)
        val delivery = UiDelivery(sessions, "worker")
        val capture = delivery.createCapture(lease, oversized, false, budget)
        val artifacts = delivery.describe(lease, capture)
        assertEquals("treeByteLimit", artifacts.getJSONObject("tree").getString("code"))
        known.getJSONObject("data").put("capture", capture).put("artifacts", artifacts)
        run.remember(known)
        val preserved = run.response()
        assertEquals(known.getString("result"), preserved.getString("result"))
        val data = preserved.getJSONObject("data")
        assertTrue(data.getBoolean("dispatchStarted"))
        for (step in listOf("focus", "fill", "submit")) {
            assertEquals(structure(known.getJSONObject("data").getJSONObject(step)), structure(data.getJSONObject(step)))
        }
        assertFalse(data.getJSONObject("submit").getJSONObject("data").getBoolean("sent"))
    }

    @Test fun unsatisfiedWaitKeepsTheLastPredicateAtResponseExpiryWithoutActionFacts() {
        val wait = UiWait(json("gone" to true, "selector" to json("text" to "Saving")))
        val tree = tree("Saving").put("partial", true)
        val run =
            UiRun("wait", Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS), JSONObject(), UiBudget(5000) { 0 })
        run.remember(wait.observe(tree, run.budget))
        val result = run.response(expired = true)
        val data = result.getJSONObject("data")
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertEquals("gone", data.getJSONObject("predicate").getString("condition"))
        assertFalse(data.getJSONObject("predicate").getBoolean("complete"))
        assertEquals(1, data.getJSONObject("predicate").getInt("matches"))
        assertTrue(data.has("snapshotError"))
        for (field in listOf("selected", "sent", "dispatchStarted")) assertFalse(data.has(field))
    }

    @Test fun errorTextAndProblemPreserveOneWrapperAndEmptyMessages() {
        val samples =
            listOf(
                Rejected("arguments", "Invalid condition", argument = "condition") to ("arguments" to "Invalid condition"),
                IllegalStateException() to ("workerFailure" to "IllegalStateException"),
                IllegalStateException("") to ("workerFailure" to ""),
                InvocationTargetException(Rejected("arguments", "Invalid condition", argument = "condition")) to
                    ("arguments" to "Invalid condition"),
                InvocationTargetException(InvocationTargetException(Rejected("arguments", "Invalid condition", argument = "condition"))) to
                    ("workerFailure" to "InvocationTargetException"),
            )
        for ((error, expected) in samples) {
            assertEquals(expected.second, message(error))
            assertEquals(expected.first, problem(error).getString("code"))
            assertEquals(expected.second, problem(error).getString("message"))
            assertEquals(if (expected.first == "arguments") "condition" else "", problem(error).text("argument"))
        }
    }

    @Test fun missingWaitFactDistinguishesInvalidConditionAndDispatch() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        for ((error, expected) in listOf(
            Rejected("arguments", "Invalid condition", argument = "condition") to Outcome.NOT_SENT,
            Rejected("arguments", "Other invalid argument", argument = "scope") to Outcome.FAILED,
            Rejected("arguments", "Missing argument detail") to Outcome.FAILED,
            Rejected("timeout", "No wait fact") to Outcome.FAILED,
        )) {
            val run = UiRun("wait", lease, JSONObject(), UiBudget(5000) { 0 })
            assertEquals(expected, run.failure(error).getString("result"))
            run.begin(null)
            assertEquals(Outcome.UNKNOWN, run.failure(error).getString("result"))
        }
    }

    @Test fun productionFailurePreservesKnownFactsAndAddsOnlyUnsentErrors() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val error = Rejected("snapshotBudget", "Sampling ended")
        for ((command, expected) in listOf("click" to Outcome.NOT_SENT, "wait" to Outcome.FAILED)) {
            val run = UiRun(command, lease, JSONObject(), UiBudget(5000) { 0 })
            val failed = run.failure(error)
            assertEquals(expected, failed.getString("result"))
            assertEquals("snapshotBudget", failed.getJSONObject("error").getString("code"))
        }
        val invalid = UiRun("wait", lease, JSONObject(), UiBudget(5000) { 0 })
        assertEquals(
            Outcome.NOT_SENT,
            invalid.failure(Rejected("arguments", "Invalid condition", argument = "condition")).getString("result"),
        )
        for (state in listOf(Outcome.NOT_SENT, Outcome.DONE, Outcome.FAILED, Outcome.UNKNOWN)) {
            val run = UiRun("click", lease, JSONObject(), UiBudget(5000) { 0 })
            if (state != Outcome.NOT_SENT) run.begin(null)
            run.remember(outcome("click", state, "Known action", json("selected" to json("action" to "click"))))
            val failed = run.failure(error)
            assertEquals(state, failed.getString("result"))
            assertEquals(state != Outcome.NOT_SENT, failed.getJSONObject("data").getBoolean("dispatchStarted"))
            assertEquals("click", failed.getJSONObject("data").getJSONObject("selected").getString("action"))
            if (state == Outcome.NOT_SENT) {
                assertEquals("Sampling ended", failed.getString("reason"))
                assertEquals("snapshotBudget", failed.getJSONObject("error").getString("code"))
            } else {
                assertEquals("Known action", failed.getString("reason"))
                assertFalse(failed.has("error"))
            }
            failed.put("reason", "Caller changed failure")
            assertEquals("Known action", run.response().getString("reason"))
        }
    }

    @Test fun responseKeepsKnownFactsAndDistinguishesUnsentWaitFromInput() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        for ((command, expected) in listOf("wait" to "failed", "click" to "not sent", "fill" to "not sent")) {
            val run = UiRun(command, lease, JSONObject(), UiBudget(5000) { 0 })
            val response = run.response()
            assertEquals(expected, response.getString("result"))
            if (command == "fill") {
                for (step in listOf("focus", "fill", "submit")) assertFalse(response.getJSONObject("data").has(step))
            }
            assertEquals("requestEnded", assertThrows(Rejected::class.java) { run.begin(null) }.code)
        }
        val pending = UiRun("click", lease, JSONObject(), UiBudget(5000) { 0 })
        pending.begin(null)
        assertEquals("UNKNOWN", pending.response().getString("result"))
        for (state in listOf(Outcome.DONE, Outcome.FAILED)) {
            for (started in listOf(false, true)) {
                val known = UiRun("click", lease, json("screenshot" to true), UiBudget(5000) { 0 })
                if (started) known.begin(null)
                known.remember(outcome("click", state))
                val response = known.response(expired = true)
                assertEquals(state, response.getString("result"))
                val data = response.getJSONObject("data")
                assertEquals(started, data.getBoolean("dispatchStarted"))
                assertFalse(data.has("sent"))
                assertTrue(data.has("snapshotError"))
                assertTrue(data.has("imageError"))
            }
        }
    }

    @Test fun wakeExpiryPreservesDispatchAndKnownResultsWithoutSnapshotErrors() {
        for (started in listOf(false, true)) {
            val run = UiRun("wake", null, json(), UiBudget(5000) { 0 })
            if (started) run.begin(null)
            val response = run.response(expired = true)
            assertEquals(if (started) Outcome.UNKNOWN else Outcome.NOT_SENT, response.getString("result"))
            assertEquals("Request budget exhausted before the wake receipt", response.getString("reason"))
            val data = response.getJSONObject("data")
            assertEquals(started, data.getBoolean("dispatchStarted"))
            assertFalse(data.has("snapshotError"))
            assertFalse(data.has("imageError"))
        }
        for (state in listOf(Outcome.DONE, Outcome.FAILED)) {
            val known = UiRun("wake", null, json(), UiBudget(5000) { 0 })
            known.begin(null)
            known.remember(outcome("wake", state, "Known platform result", json("display" to json("interactive" to true))))
            val response = known.response(expired = true)
            assertEquals(state, response.getString("result"))
            assertEquals("Known platform result", response.getString("reason"))
            val data = response.getJSONObject("data")
            assertTrue(data.getBoolean("dispatchStarted"))
            assertTrue(data.getJSONObject("display").getBoolean("interactive"))
            assertFalse(data.has("snapshotError"))
            assertFalse(data.has("imageError"))
        }
    }

    @Test fun appsExpiryReturnsItsReadReceiptWithoutSnapshotErrors() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val missing = UiRun("apps", lease, json(), UiBudget(5000) { 0 }).response(expired = true)
        assertEquals(Outcome.NOT_SENT, missing.getString("result"))
        assertEquals("Request budget exhausted before the apps receipt", missing.getString("reason"))
        assertFalse(missing.getJSONObject("data").has("snapshotError"))
        val known = UiRun("apps", lease, json(), UiBudget(5000) { 0 })
        known.remember(outcome("apps", data = json("apps" to JSONArray())))
        val response = known.response(expired = true)
        assertEquals(Outcome.DONE, response.getString("result"))
        val data = response.getJSONObject("data")
        assertEquals(0, data.getJSONArray("apps").length())
        assertFalse(data.has("dispatchStarted"))
        assertFalse(data.has("snapshotError"))
        assertFalse(data.has("imageError"))
    }

    @Test fun expiryPreservesPublishedTreeAndKnownActionWhileImageIsPending() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val run = UiRun("click", lease, json("screenshot" to true), UiBudget(5000) { 0 })
        run.begin(null)
        run.remember(outcome("click", data = json("capture" to "worker:1", "platform" to json("accepted" to true))))

        val result = run.response(expired = true)
        val data = result.getJSONObject("data")
        assertEquals(Outcome.DONE, result.getString("result"))
        assertTrue(data.getBoolean("dispatchStarted"))
        assertTrue(data.getJSONObject("platform").getBoolean("accepted"))
        assertEquals("worker:1", data.getString("capture"))
        assertFalse(data.has("snapshotError"))
        assertTrue(data.has("imageError"))
    }

    @Test fun expiryPreservesSpecificSnapshotFailureWithOrWithoutPublishedTree() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        for (capture in listOf(null, "worker:1")) {
            val run = UiRun("click", lease, json(), UiBudget(5000) { 0 })
            val data = json("snapshotError" to "Window changed during observation")
            if (capture != null) data.put("capture", capture)
            run.remember(outcome("click", Outcome.FAILED, "Platform rejected the action", data))

            val result = run.response(expired = true)
            assertEquals(Outcome.FAILED, result.getString("result"))
            assertEquals("Platform rejected the action", result.getString("reason"))
            assertEquals("Window changed during observation", result.getJSONObject("data").getString("snapshotError"))
        }
    }

    @Test fun actionFactsKeepSelectionSeparateFromDispatchAcrossPendingAndExpiry() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val original = node("e7", "Search")
        UiSemantics.project(listOf(original))
        val unsent = UiRun("check", lease, json("ref" to "e7"), UiBudget(5000) { 0 })
        unsent.resolve("original", original)
        unsent.select("check", original)
        val blocked = unsent.response(expired = true).getJSONObject("data")
        assertFalse(blocked.has("requested"))
        assertEquals("original", blocked.getJSONObject("resolved").getString("method"))
        assertEquals("check", blocked.getJSONObject("selected").getString("action"))
        assertEquals("e7", blocked.getJSONObject("verificationTarget").getString("ref"))
        assertFalse(blocked.getBoolean("dispatchStarted"))
        assertFalse(blocked.has("sent"))

        val pending = UiRun("key", lease, json("ref" to "e7", "key" to "enter"), UiBudget(5000) { 0 })
        pending.resolve("original", original)
        pending.select("key", original, "enter")
        pending.begin(outcome("key", Outcome.UNKNOWN, "Platform key input pending"))
        val response = pending.response(expired = true)
        assertEquals("UNKNOWN", response.getString("result"))
        assertEquals("enter", response.getJSONObject("data").getJSONObject("selected").getString("key"))
        assertTrue(response.getJSONObject("data").getBoolean("dispatchStarted"))
        assertFalse(response.getJSONObject("data").has("sent"))
        assertTrue(response.getJSONObject("data").has("snapshotError"))
    }

    @Test fun rowVerificationKeepsItsOwnControlBeforeSelectionAndAcrossDispatchExpiry() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        val label = node("label", "Option")
        val row = node("row", "Option")
        UiSemantics.project(listOf(label, row))
        for (sent in listOf(false, true)) {
            val run = UiRun("check", lease, json("ref" to "label"), UiBudget(5000) { 0 })
            run.resolve("original", label)
            run.select("check", label)
            val blocked =
                outcome(
                    "check",
                    Outcome.NOT_SENT,
                    "Suggested row has not been dispatched",
                    json(
                        "verificationTarget" to json("ref" to "control"),
                    ),
                )
            run.remember(blocked)
            assertEquals(
                "control",
                run
                    .failure(Rejected("snapshotBudget", "Sampling ended"))
                    .getJSONObject("data")
                    .getJSONObject("verificationTarget")
                    .getString("ref"),
            )
            run.select("click", row)
            if (sent) run.begin(copy(blocked).put("result", Outcome.UNKNOWN).put("reason", "Suggested row click pending"))
            val response = run.response(expired = true)
            assertEquals(if (sent) Outcome.UNKNOWN else Outcome.NOT_SENT, response.getString("result"))
            val data = response.getJSONObject("data")
            assertEquals("label", data.getJSONObject("resolved").getJSONObject("target").getString("ref"))
            assertEquals("row", data.getJSONObject("selected").getJSONObject("target").getString("ref"))
            assertEquals("click", data.getJSONObject("selected").getString("action"))
            assertEquals("control", data.getJSONObject("verificationTarget").getString("ref"))
            assertFalse(data.has("sent"))
            assertEquals(sent, data.getBoolean("dispatchStarted"))
        }
    }

    @Test fun globalAndCoordinateActionsKeepNullNodeTargetsAndReadOnlyResultsOmitActionFacts() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        for (command in listOf("home", "tap", "swipe")) {
            val run = UiRun(command, lease, JSONObject(), UiBudget(5000) { 0 })
            run.select(command)
            run.begin(null)
            val data = run.response().getJSONObject("data")
            assertFalse(data.has("requested"))
            assertTrue(data.getJSONObject("selected").isNull("target"))
            assertFalse(data.has("sent"))
            assertTrue(data.getBoolean("dispatchStarted"))
            assertFalse(data.has("resolved"))
        }
        val read = UiRun("locate", lease, JSONObject(), UiBudget(5000) { 0 })
        read.remember(outcome("locate", data = json("ref" to "e7")))
        assertEquals(
            setOf("ref"),
            read
                .response()
                .getJSONObject("data")
                .keys()
                .asSequence()
                .toSet(),
        )
    }

    @Test fun compoundReplyKeepsBoundedTargetFactsAndDispatchThroughWireSerialization() {
        val lease = Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS)
        for (name in listOf("Search", "名".repeat(21_845), "\"\\\u0001\n".repeat(16_000))) {
            val target = node("e7").put("editable", true).put("hint", name)
            UiSemantics.project(listOf(target))
            val args = json("selector" to json("name" to "n".repeat(40 * 1024)), "value" to "hello", "submit" to true)
            assertTrue(args.toString().toByteArray(Charsets.UTF_8).size < Limits.REQUEST_JSON_BYTES)
            val run = UiRun("fill", lease, args, UiBudget(5000) { 0 })
            run.resolve("selector", target)
            run.begin(null)
            val progress = FillProgress(target, submitRequested = true)
            val stepsWithActions = listOf(FillStep.FOCUS to UiAction.FOCUS, FillStep.FILL to UiAction.FILL, FillStep.SUBMIT to UiAction.IME)
            for ((step, action) in stepsWithActions) {
                progress.started(step)
                val data = fillStepData(action, target)
                if (step == FillStep.FILL) data.put("verification", "matches")
                progress.record(step, outcome(step.command, data = data))
            }
            run.remember(progress.result())
            val bytes = json("result" to run.response()).toString().toByteArray(Charsets.UTF_8)
            assertTrue(bytes.size < Limits.REPLY_JSON_BYTES)
            val response = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONObject("result")
            assertEquals(Outcome.DONE, response.getString("result"))
            val data = response.getJSONObject("data")
            assertTrue(data.getBoolean("dispatchStarted"))
            assertFalse(data.has("requested"))
            assertFalse(data.has("sent"))
            val steps = listOf("focus", "fill", "submit").map { data.getJSONObject(it).getJSONObject("data") }
            for (step in steps) assertTrue(step.getBoolean("sent"))
            val fillData = data.getJSONObject("fill").getJSONObject("data")
            assertEquals("matches", fillData.getString("verification"))
            assertEquals("e7", fillData.getJSONObject("verificationTarget").getString("ref"))
            val targets =
                listOf(data.getJSONObject("resolved").getJSONObject("target")) +
                    steps.map { it.getJSONObject("selected").getJSONObject("target") }
            val expectedName = if (name.length > 256) name.take(256) + "... (${name.length - 256} chars omitted)" else name
            for (facts in targets) {
                assertEquals(setOf("ref", "role", "name", "windowId", "bounds"), facts.keys().asSequence().toSet())
                assertEquals("e7", facts.getString("ref"))
                assertEquals("textbox", facts.getString("role"))
                assertEquals(expectedName, facts.getString("name"))
                assertEquals(1, facts.getInt("windowId"))
                assertEquals("[0,0,100,100]", facts.getJSONArray("bounds").toString())
            }
        }
    }

    @Test fun settlementNeedsConsecutiveCompleteSamplesAndKeepsFinalChangeSeparate() {
        val before = tree("A")
        val stable = SettledSamples(before)
        assertEquals(Settlement.UNSETTLED, stable.classification())
        val unavailable = stable.report(null, computedAtMs = 1500L)
        assertEquals("No post-action snapshot within the budget", unavailable.getString("snapshotError"))
        assertEquals("unknown", unavailable.getJSONObject("observedChange").getString("state"))
        stable.accept(copy(before))
        assertEquals(Settlement.UNSETTLED, stable.classification())
        stable.accept(copy(before))
        assertEquals(Settlement.UNCHANGED, stable.classification())
        stable.accept(copy(before).put("partial", true))
        assertEquals(Settlement.UNSETTLED, stable.classification())
        stable.accept(copy(before))
        assertEquals(Settlement.UNSETTLED, stable.classification())
        stable.missing("Collection failed")
        var report = stable.report(before, computedAtMs = 1500L)
        assertEquals("Collection failed", report.getString("snapshotError"))
        assertEquals("unchanged", report.getJSONObject("observedChange").getString("state"))
        report = stable.report(null, computedAtMs = 1500L)
        assertEquals("Collection failed", report.getString("snapshotError"))
        stable.accept(copy(before))
        assertEquals(Settlement.UNSETTLED, stable.classification())
        stable.accept(copy(before))
        assertEquals(Settlement.UNCHANGED, stable.classification())
        report = stable.report(before, computedAtMs = 1500L)
        assertFalse(report.has("snapshotError"))
        assertEquals("unsettled", stable.report(before, computedAtMs = 1500L, completeWindow = false).getString("settle"))

        val changed = SettledSamples(before)
        changed.accept(tree("B"))
        changed.accept(tree("B"))
        assertEquals(Settlement.CHANGED, changed.classification())
        changed.accept(copy(before))
        changed.accept(copy(before))
        assertEquals(Settlement.UNSETTLED, changed.classification())
        report = changed.report(before, computedAtMs = 1500L)
        assertEquals("unchanged", report.getJSONObject("observedChange").getString("state"))
        val partialBaseline = SettledSamples(copy(before).put("partial", true))
        repeat(2) { partialBaseline.accept(copy(before)) }
        assertEquals(Settlement.UNSETTLED, partialBaseline.classification())
    }

    @Test fun actionBaselineTimingComesFromTheActualBeforeEvenWhenItCannotBeCompared() {
        val before = tree("Before").put("sequence", 17).put("finishedMs", 1000)
        val after = tree("After").put("sequence", 19).put("finishedMs", 1400)
        val run =
            UiRun("click", Lease(1, SessionOwner("pair", "task", "host"), 0, Sessions.DEFAULT_IDLE_MS), json(), UiBudget(5000) { 1500L })
        run.beforeSequence = 777
        run.observation = after
        for (actualBefore in listOf(before, copy(before).put("partial", true))) {
            val samples = SettledSamples(actualBefore)
            samples.accept(after)
            val observed = PostActionObservation(samples.report(after, computedAtMs = 1500L)).appliedTo(outcome("click"))
            run.remember(observed)
            val change = run.failure(Rejected("timeout", "Deadline reached")).getJSONObject("data").getJSONObject("observedChange")
            assertEquals(17L, change.getLong("baselineSequence"))
            assertEquals(1000L, change.getLong("baselineFinishedMs"))
            assertEquals(500L, change.getLong("baselineAgeMs"))
            assertEquals(1500L, change.getLong("baselineComputedAtMs"))
        }
        val withoutFinal = SettledSamples(before).report(null, computedAtMs = 1600L).getJSONObject("observedChange")
        assertEquals("unknown", withoutFinal.getString("state"))
        assertEquals(600L, withoutFinal.getLong("baselineAgeMs"))
        val withoutBefore = SettledSamples(null).report(after, computedAtMs = 1500L).getJSONObject("observedChange")
        for (field in listOf("baselineSequence", "baselineFinishedMs", "baselineAgeMs", "baselineComputedAtMs")) {
            assertFalse(withoutBefore.has(field))
        }
    }

    @Test fun missingObservationReasonsIdentifyWhichEndpointIsUnavailable() {
        val observed = tree("After")
        for ((before, after, reason) in listOf(
            Triple(null, observed, "No before observation for change comparison"),
            Triple(observed, null, "No post-action observation"),
            Triple(null, null, "No before or post-action observation"),
        )) {
            val change = ObservedChange.compare(before, after)
            assertEquals("unknown", change.getString("state"))
            assertEquals(reason, change.getString("reason"))
        }
    }

    @Test fun noBaselineStopsOnlyAfterTwoCompleteEqualNonLoadingSamples() {
        val samples = SettledSamples(null)
        val tree = tree("A")
        samples.accept(tree)
        assertFalse(samples.stableWithoutBaseline())
        samples.accept(tree)
        assertTrue(samples.stableWithoutBaseline())
        assertEquals(Settlement.UNSETTLED, samples.classification())
        val report = samples.report(tree, computedAtMs = 1500L)
        assertEquals("unknown", report.getJSONObject("observedChange").getString("state"))
        samples.missing("Collection failed")
        assertFalse(samples.stableWithoutBaseline())
        samples.accept(tree)
        assertFalse(samples.stableWithoutBaseline())
        samples.accept(tree)
        assertTrue(samples.stableWithoutBaseline())
        samples.accept(tree("B"))
        assertFalse(samples.stableWithoutBaseline())
        repeat(2) { samples.accept(copy(tree).put("partial", true)) }
        assertFalse(samples.stableWithoutBaseline())

        val loading = copy(tree)
        loading.getJSONArray("nodes").getJSONObject(0).put("className", "android.widget.ProgressBar")
        UiSemantics.project(loading.getJSONArray("nodes").objects())
        assertEquals(UiSnapshot.signature(tree), UiSnapshot.signature(loading))
        repeat(2) { samples.accept(loading) }
        assertFalse(samples.stableWithoutBaseline())
        assertEquals(Settlement.LOADING, samples.classification())
        samples.accept(tree)
        assertFalse(samples.stableWithoutBaseline())
        samples.accept(tree)
        assertTrue(samples.stableWithoutBaseline())

        val withBaseline = SettledSamples(tree)
        withBaseline.accept(loading)
        withBaseline.accept(tree)
        assertEquals(Settlement.UNCHANGED, withBaseline.classification())
        assertFalse(withBaseline.stableWithoutBaseline())
    }

    @Test fun appConditionRequiresOneActiveTaskWindowWithTheMatchingRootAndScope() {
        val condition = UiCondition(json("app" to "fixture"))
        val window =
            json(
                "id" to 1,
                "displayId" to 0,
                "type" to "application",
                "active" to true,
                "content" to json("state" to "full", "packageName" to "fixture"),
            )
        val ime = json("id" to 2, "displayId" to 0, "type" to "inputMethod", "active" to true)
        val tree =
            json(
                "sequence" to 1,
                "scope" to rootScope(),
                "finishedMs" to 20,
                "windows" to JSONArray(listOf(window, ime)),
                "partial" to true,
            )
        val evaluation = condition.evaluate(tree, computedAtMs = 1500L)
        assertTrue(evaluation.matched)
        val match = evaluation.predicate!!
        assertEquals("app", match.getString("condition"))
        assertEquals("fixture", match.getString("matchedText"))
        assertEquals(1, match.getInt("windowId"))
        assertFalse(match.has("sampleMs"))
        assertFalse(match.has("scope"))
        window.getJSONObject("content").put("state", "rootUnavailable")
        val missing = condition.evaluate(tree, computedAtMs = 1500L)
        assertFalse(missing.matched)
        assertEquals("fixture", missing.predicate!!.getString("expected"))
        window.getJSONObject("content").put("state", "full").put("packageName", "other")
        assertFalse(condition.evaluate(tree, computedAtMs = 1500L).matched)
        window.getJSONObject("content").put("packageName", "fixture")
        tree.getJSONArray("scope").getJSONObject(0).put("window", 2)
        assertFalse(condition.evaluate(tree, computedAtMs = 1500L).matched)
        tree.getJSONArray("scope").getJSONObject(0).put("window", 1)
        tree.getJSONArray("windows").put(copy(window).put("id", 3))
        assertFalse(condition.evaluate(tree, computedAtMs = 1500L).matched)
        assertEquals("arguments", assertThrows(Rejected::class.java) { UiCondition(JSONObject()) }.code)
        assertEquals("arguments", assertThrows(Rejected::class.java) { UiCondition(json("app" to "fixture", "text" to "value")) }.code)
        assertEquals("arguments", assertThrows(Rejected::class.java) { UiCondition(json("app" to "")) }.code)
    }

    private fun tree(text: String): JSONObject {
        val node =
            json(
                "ref" to "e1",
                "sourceId" to "1",
                "windowId" to 1,
                "text" to text,
                "className" to "android.widget.TextView",
                "visible" to true,
                "unavailable" to JSONArray(),
            )
        UiSemantics.project(listOf(node))
        return json(
            "sequence" to 1,
            "finishedMs" to 1000,
            "connection" to 1,
            "target" to json("displayId" to 0),
            "scope" to rootScope(),
            "partial" to false,
            "nodes" to JSONArray(listOf(node)),
            "windows" to JSONArray(listOf(observedWindow())),
            "selectionScope" to json(),
        )
    }
}
