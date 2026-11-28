package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowAbsenceTest {
    @Test fun goneUsesTwoActualDirectoriesRatherThanAnEmptyNodeTree() {
        val wait = UiWait(goneArgs())
        val budget = UiBudget(5000) { 0 }
        val firstObservation = absentWindowObservation(10)
        assertEquals("scopeMismatch", firstObservation.getJSONObject("treeProblem").getString("code"))
        val first = wait.observe(sample(firstObservation), budget)
        assertEquals(Outcome.FAILED, first.getString("result"))
        assertTrue(first.getString("reason").contains("may be obscured"))
        val second = wait.observe(sample(absentWindowObservation(11)), budget)
        assertEquals(Outcome.DONE, second.getString("result"))
        val predicate = second.getJSONObject("data").getJSONObject("predicate")
        assertEquals("windowAbsent", predicate.getString("basis"))
        assertEquals(1, predicate.getInt("windowId"))
        assertFalse(predicate.getBoolean("complete"))
        assertFalse(predicate.has("matches"))
        val observations = predicate.getJSONArray("observations").objects()
        assertEquals(listOf(10L, 11L), observations.map { it.getLong("sequence") })
        assertTrue(observations.all { it.getInt("connection") == 1 && it.getJSONObject("target").getInt("displayId") == 0 })
        assertTrue(observations.all { it.getJSONArray("windowIds").getInt(0) == 2 })
    }

    @Test fun aReturnedWindowOrFailedObservationBreaksConsecutiveAbsence() {
        for (returned in listOf(false, true)) {
            val wait = UiWait(goneArgs())
            val budget = UiBudget(5000) { 0 }
            wait.observe(sample(absentWindowObservation(1)), budget)
            if (returned) {
                assertEquals(Outcome.FAILED, wait.observe(sample(readyTree(2)), budget).getString("result"))
            } else {
                assertTrue(wait.observationFailed(Rejected("timeout", "Directory read failed")).retryable)
            }
            assertEquals(Outcome.FAILED, wait.observe(sample(absentWindowObservation(3)), budget).getString("result"))
            val result = wait.observe(sample(absentWindowObservation(4)), budget)
            assertEquals(Outcome.DONE, result.getString("result"))
            assertEquals(
                3L,
                result
                    .getJSONObject("data")
                    .getJSONObject("predicate")
                    .getJSONArray("observations")
                    .getJSONObject(0)
                    .getLong("sequence"),
            )
        }
    }

    @Test fun otherNodeConditionsKeepWaitingAndCanUseTheSameWindowWhenItReturns() {
        val conditions =
            listOf(
                json("app" to "fixture"),
                json("selector" to json("text" to "Ready")),
            )
        for (condition in conditions) {
            val wait = UiWait(copy(condition).put("scope", json("window" to 1)))
            val budget = UiBudget(5000) { 0 }
            for (sequence in 1..3) {
                val missing = wait.observe(sample(absentWindowObservation(sequence)), budget)
                assertEquals(Outcome.FAILED, missing.getString("result"))
                assertTrue(missing.getString("reason").contains("Window 1 is absent; it may be obscured"))
            }
            val result = wait.observe(sample(readyTree(4)), budget)
            assertEquals(Outcome.DONE, result.getString("result"))
        }
    }

    @Test fun missingScopeOrUnreadRootsDoNotProveGone() {
        val withoutSelection = absentWindowObservation().put("selectionScope", JSONObject())
        val directoryFailure = absentWindowObservation().put("windowsProblem", json("code" to "timeout", "message" to "Directory failed"))
        val wrongRequest = UiWait(goneArgs().put("scope", json("window" to 99)))
        assertThrows(Rejected::class.java) { wrongRequest.observe(sample(absentWindowObservation()), UiBudget(5000) { 0 }) }
        for (observation in listOf(withoutSelection, directoryFailure)) {
            assertEquals(null, UiScope.absentWindow(observation))
            assertThrows(Rejected::class.java) { UiWait(goneArgs()).observe(sample(observation), UiBudget(5000) { 0 }) }
        }
        for (observation in listOf(
            absentWindowObservation().apply { remove("selectionFailure") }.put("windows", JSONArray(listOf(observedWindow()))).put(
                "treeProblem",
                json(
                    "code" to "rootUnavailable",
                ),
            ),
            absentWindowObservation()
                .apply { remove("selectionFailure") }
                .put("selectionScope", json("windows" to JSONArray(listOf(1, 2))))
                .put("scope", JSONArray(listOf(json("window" to 1, "state" to "failed"))))
                .put("treeProblem", json("code" to "windowUnavailable")),
        )) {
            assertEquals(null, UiScope.absentWindow(observation))
            val wait = UiWait(goneArgs())
            val budget = UiBudget(5000) { 0 }
            repeat(2) {
                try {
                    assertEquals(Outcome.FAILED, wait.observe(sample(observation), budget).getString("result"))
                } catch (error: Rejected) {
                    assertTrue(wait.observationFailed(error).retryable)
                }
            }
        }
    }

    @Test fun aLateSecondAbsenceCannotCompleteTheWait() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        val wait = UiWait(goneArgs())
        wait.observe(sample(absentWindowObservation(1)), budget)
        now = budget.deadline
        val late = wait.observe(sample(absentWindowObservation(2)), budget)
        assertEquals(Outcome.FAILED, late.getString("result"))
        assertTrue(late.getString("reason").contains("within the request budget"))
        assertEquals(
            1,
            late
                .getJSONObject("data")
                .getJSONObject("predicate")
                .getJSONArray("observations")
                .length(),
        )
    }

    @Test fun absencePublishesGenericNotApplicableWithAReadableDirectory() {
        val sessions = Sessions({ 0 }) {}
        val owner = SessionOwner("pair", "task", "host")
        val lease = sessions.openForTest(owner)
        val delivery = UiDelivery(sessions, "worker")
        val observation = absentWindowObservation(2)
        val budget = UiBudget(5000) { 0 }
        for (command in listOf("wait", "focus")) {
            val run = UiRun(command, lease, json(), budget)
            run.recordSample(observation)
            val capture = delivery.createCapture(lease, observation, false, budget)
            val artifacts = delivery.describe(lease, capture)
            val tree = artifacts.getJSONObject("tree")
            assertEquals("notApplicable", tree.getString("state"))
            assertEquals("windowAbsent", tree.getString("basis"))
            val read =
                delivery
                    .read(
                        owner,
                        json("capture" to capture, "kind" to "tree", "offset" to 0),
                    ).getJSONObject("data")
            assertEquals("notApplicable", read.getString("state"))
            assertFalse(read.has("bytes"))
            assertEquals(
                "available",
                delivery
                    .read(
                        owner,
                        json("capture" to capture, "kind" to "windows", "offset" to 0),
                    ).getJSONObject("data")
                    .getString("state"),
            )
            val answer = outcome(command).apply { getJSONObject("data").put("artifacts", artifacts) }
            UiPublication.attachSnapshotProblem(run, answer.getJSONObject("data"))
            UiPublication.reportSnapshotDelivery(run, answer, observation, false, null)
            assertFalse(answer.getJSONObject("data").has("snapshotError"))
            assertFalse(answer.getJSONObject("data").has("snapshotProblem"))
            run.snapshotError = "Capture encoding failed"
            UiPublication.attachSnapshotProblem(run, answer.getJSONObject("data"))
            assertEquals("Capture encoding failed", answer.getJSONObject("data").getString("snapshotError"))
        }
        assertEquals("noSnapshot", assertThrows(Rejected::class.java) { delivery.publishedBaseline(lease, observation) }.code)
    }

    private fun goneCondition(): JSONObject = json("gone" to true, "selector" to json("text" to "Ready"))

    private fun goneArgs(): JSONObject = goneCondition().put("scope", json("window" to 1))

    private fun sample(observation: JSONObject): UiSample {
        val signals = UiSignals(1, "androidctl")
        return UiSample(observation, UiCheck(signals, signals.beforeCheck(1)))
    }

    private fun readyTree(sequence: Int): JSONObject {
        val target = node("ready", "Ready").put("refAvailable", true)
        UiSemantics.project(listOf(target))
        return sampledTree(
            sequence,
            listOf(target),
        ).put("selectionScope", json("window" to 1)).put("windows", JSONArray(listOf(observedWindow())))
    }
}
