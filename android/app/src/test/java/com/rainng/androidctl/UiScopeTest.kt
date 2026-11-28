package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScopeTest {
    @Test fun anAbsentRequestedWindowKeepsItsAbsenceCategoryWithScopeMismatch() {
        val scope = json("window" to 1)
        val failure = selectionFailure(scope, listOf(window(2)))
        assertEquals(UiScope.Failure.REQUESTED_WINDOW_ABSENT, failure)
        assertEquals("scopeMismatch", failure.code)
        val observation = json("selectionScope" to scope, "windows" to JSONArray(listOf(window(2))))
        failure.recordInObservation(observation)
        assertEquals(1, UiScope.absentWindow(observation))
        assertEquals("scopeMismatch", observation.getJSONObject("treeProblem").getString("code"))
        val run = WorkTaskFixture.run("snapshot", json("scope" to scope))
        run.recordSample(observation)
        run.remember(run.failure(failure.rejection(observation)))
        val response = run.response()
        assertEquals("scopeMismatch", response.getJSONObject("error").getString("code"))
        assertEquals("Requested window 1 is not in the target display's current window list.", response.getString("reason"))
        assertEquals(response.getString("reason"), observation.getJSONObject("treeProblem").getString("message"))
        assertFalse(response.toString().contains("scopeUnknown"))
    }

    @Test fun anExplicitPackageMismatchUsesTheSameFailureForWaitingAndTheFinalReceipt() {
        val selection = json("package" to "another.app")
        val directory = listOf(window(1).put("active", true))
        val failure = selectionFailure(selection, directory)
        assertEquals(UiScope.Failure.REQUESTED_SCOPE_MISMATCH, failure)
        val observation =
            json(
                "selectionScope" to selection,
                "scope" to JSONArray(),
                "windows" to JSONArray(directory),
                "treeRequested" to true,
            )
        failure.recordInObservation(observation)
        assertEquals(failure, UiScope.failure(copy(observation)))
        val run = WorkTaskFixture.run("snapshot", json("scope" to selection))
        run.recordSample(observation)
        run.remember(run.failure(failure.rejection(observation)))
        assertEquals("scopeMismatch", run.response().getJSONObject("error").getString("code"))
        assertEquals("scopeMismatch", observation.getJSONObject("treeProblem").getString("code"))
        assertEquals(
            "The requested window or package does not match exactly one App window on the target display.",
            failure.message,
        )
    }

    @Test fun aPackageWhoseWindowSourceIsUnknownStillReportsScopeUnknown() {
        val selection = json("package" to "another.app")
        val directory = listOf(window(1).put("content", json("state" to "rootUnavailable", "packageName" to null)))
        val failure = selectionFailure(selection, directory)
        assertEquals(UiScope.Failure.PACKAGE_SOURCE_UNKNOWN, failure)
        assertEquals("scopeUnknown", failure.code)
        assertEquals(
            "One complete task window is required; an App window's package on the target display is unavailable.",
            failure.message,
        )
    }

    @Test fun defaultScopeMessagesSayWhichWindowFactIsMissingWithoutGivingAnAction() {
        val noWindow = selectionFailure(json(), emptyList())
        assertEquals("One task window is required; no window on the target display is active or focused.", noWindow.message)
        val ambiguous = selectionFailure(json(), listOf(window(1).put("active", true), window(2).put("active", true)))
        assertEquals("One task window is required; more than one window on the target display is active or focused.", ambiguous.message)
    }

    @Test fun anEmptyWorkDisplayRequiresTaskEvidenceAndMayStillHaveAnImeWindow() {
        val ime = window(1, displayId = WORK_DISPLAY_ID).put("type", "inputMethod").put("focused", true)
        val mainTask = WorkTaskFixture.task(APP_TASK_ID, 0)
        for (directory in listOf(emptyList(), listOf(ime))) {
            val selection =
                UiScope.select(
                    json(),
                    directory,
                    workDisplayId = WORK_DISPLAY_ID,
                    workDisplayTasks = listOf(mainTask),
                )
            assertEquals(UiScope.Failure.WORK_DISPLAY_EMPTY, selection)
            assertEquals("workDisplayEmpty", UiScope.Failure.WORK_DISPLAY_EMPTY.code)
            assertEquals(
                "No app is open on the work display.",
                UiScope.Failure.WORK_DISPLAY_EMPTY.message,
            )
            assertEquals(
                UiScope.Failure.NO_OPERATING_WINDOW,
                UiScope.select(json(), directory, workDisplayId = WORK_DISPLAY_ID),
            )
            assertEquals(
                UiScope.Failure.NO_OPERATING_WINDOW,
                UiScope.select(
                    json(),
                    directory,
                    workDisplayId = WORK_DISPLAY_ID,
                    workDisplayTasks = listOf(mainTask.copy(displayId = WORK_DISPLAY_ID, topActivityInfo = null)),
                ),
            )
        }
        assertEquals(UiScope.Failure.NO_OPERATING_WINDOW, UiScope.select(json(), emptyList()))
    }

    @Test fun aWindowTypeDoesNotProveThatAnUnfocusedWindowIsNotAnApp() {
        val ime = window(1, displayId = WORK_DISPLAY_ID).put("type", "inputMethod").put("focused", true)
        for (type in listOf("application", "system", "accessibilityOverlay", "unknown")) {
            val unfocused = window(2, displayId = WORK_DISPLAY_ID).put("type", type)
            assertEquals(
                UiScope.Failure.NO_OPERATING_WINDOW,
                UiScope.select(
                    json(),
                    listOf(ime, unfocused),
                    workDisplayId = WORK_DISPLAY_ID,
                    workDisplayTasks = emptyList(),
                ),
            )
        }
    }

    @Test fun emptyWorkDisplayEvidenceDoesNotReplaceAnOperatingWindowOrExplicitScope() {
        val system = window(1, displayId = WORK_DISPLAY_ID).put("type", "system").put("focused", true)
        assertEquals(
            UiScope.Selected(listOf(1)),
            UiScope.select(json(), listOf(system), workDisplayId = WORK_DISPLAY_ID, workDisplayTasks = emptyList()),
        )
        assertEquals(
            UiScope.Failure.REQUESTED_WINDOW_ABSENT,
            UiScope.select(json("window" to 1), emptyList(), workDisplayId = WORK_DISPLAY_ID, workDisplayTasks = emptyList()),
        )
        assertEquals(
            UiScope.Failure.REQUESTED_SCOPE_MISMATCH,
            UiScope.select(json("package" to "app"), emptyList(), workDisplayId = WORK_DISPLAY_ID, workDisplayTasks = emptyList()),
        )
        val observation = json("selectionScope" to json("window" to 1))
        UiScope.Failure.WORK_DISPLAY_EMPTY.recordInObservation(observation)
        assertEquals(null, UiScope.absentWindow(observation))
    }

    @Test fun twoAppWindowsWithOnlyOneFocusedUseTheFocusedWindow() {
        val focused = window(1, displayId = 6).put("focused", true)
        val background = window(2, displayId = 6)
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(json(), listOf(focused, background)))
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(json("window" to 1), listOf(focused, background)))
    }

    @Test fun aFocusedSystemWindowWithoutAnAppWindowIsTheOperatingWindow() {
        val system = window(1, displayId = 6).put("type", "system").put("focused", true)
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(json(), listOf(system)))
    }

    @Test fun collectionScopesNormalizeAndRejectInvalidWireShapes() {
        val scope = UiScope.normalize(json("windows" to JSONArray(listOf(7, -2, 7, 1))))
        assertEquals(listOf(-2, 1, 7), UiScope.ids(scope))
        assertTrue(UiScope.contains(scope, 7))
        assertFalse(UiScope.contains(scope, 8))
        assertTrue(UiScope.explicit(scope))
        assertTrue(UiScope.contains(json("allWindows" to true), 8))
        for (bad in listOf(
            JSONArray(),
            JSONArray(listOf("1")),
            JSONArray(listOf(true)),
            JSONArray(listOf(1.5)),
            JSONArray(listOf(2147483648L)),
        )) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { UiScope.normalize(json("windows" to bad)) }.code)
        }
        for (bad in listOf(
            json("allWindows" to false),
            json("windows" to 1),
            json("window" to 1, "allWindows" to true),
            json(
                "package" to "app",
                "windows" to JSONArray(listOf(1)),
            ),
        )) {
            assertThrows(Rejected::class.java) { UiScope.normalize(bad) }
        }
    }

    @Test fun collectionSelectionKeepsMissingMembersAndUsesTheCurrentFullDirectory() {
        val directory = (1..25).map { window(it, it % 3) }
        val expected =
            directory
                .sortedWith(
                    compareByDescending<JSONObject> {
                        it.getInt("layer")
                    }.thenBy { it.getInt("id") },
                ).map { it.getInt("id") }
        assertEquals(UiScope.Selected(expected), UiScope.select(json("allWindows" to true), directory))
        assertEquals(UiScope.Selected(listOf(2, 1, 99)), UiScope.select(json("windows" to JSONArray(listOf(99, 1, 2))), directory))
        assertEquals(UiScope.Selected(listOf(26)), UiScope.select(json("allWindows" to true), listOf(window(26))))
        assertEquals(UiScope.Failure.REQUESTED_WINDOW_ABSENT, UiScope.select(json("window" to 99), directory))
    }

    @Test fun defaultAndPackageRemainUniqueAndPublishedScopesCompareTheWholeStrategy() {
        val first = window(1).put("active", true)
        val ime = window(2).put("active", true).put("type", "inputMethod")
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(JSONObject(), listOf(first, ime)))
        assertEquals(UiScope.Failure.MULTIPLE_OPERATING_WINDOWS, UiScope.select(JSONObject(), listOf(first, window(3).put("active", true))))
        val packageScope = json("package" to "app")
        assertEquals(UiScope.Failure.REQUESTED_SCOPE_MISMATCH, UiScope.select(packageScope, listOf(first, window(3))))
        val unknown = window(3).put("content", json("state" to "rootUnavailable", "packageName" to null))
        assertEquals(UiScope.Failure.PACKAGE_SOURCE_UNKNOWN, UiScope.select(packageScope, listOf(first, unknown)))
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(packageScope, listOf(first)))
        val selected = UiScope.normalize(json("windows" to JSONArray(listOf(2, 1))))
        val baseline = sampledTree().put("capture", "worker:1").put("selectionScope", selected)
        val condition = UiCondition(json("screenChange" to true))
        condition.published(baseline, UiScope.normalize(json("windows" to JSONArray(listOf(1, 2, 1)))), computedAtMs = 1500L)
        for (different in listOf(JSONObject(), json("window" to 1), json("allWindows" to true), json("windows" to JSONArray(listOf(1))))) {
            assertEquals(
                "scopeMismatch",
                assertThrows(Rejected::class.java) { condition.published(baseline, different, computedAtMs = 1500L) }.code,
            )
        }
    }

    @Test fun virtualDefaultUsesItsFocusedWindowAndPreservesExplicitSelection() {
        val active = window(1, displayId = 6).put("active", true)
        val focused = window(2, layer = 1, displayId = 6).put("focused", true)
        val directory = listOf(active, focused)
        assertEquals(UiScope.Selected(listOf(2)), UiScope.select(JSONObject(), directory))
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(json("window" to 1), directory))
        assertEquals(UiScope.Selected(listOf(2, 1)), UiScope.select(json("allWindows" to true), directory))

        focused.put("focused", false)
        assertEquals(UiScope.Failure.NO_OPERATING_WINDOW, UiScope.select(JSONObject(), directory))
        active.put("focused", true)
        focused.put("focused", true)
        assertEquals(UiScope.Failure.MULTIPLE_OPERATING_WINDOWS, UiScope.select(JSONObject(), directory))
    }

    @Test fun virtualDefaultKeepsFocusedSystemWindowsAndDoesNotFallThroughIme() {
        val application = window(1, displayId = 6).put("active", true)
        val system = window(2, displayId = 6).put("type", "system").put("focused", true)
        assertEquals(UiScope.Selected(listOf(2)), UiScope.select(JSONObject(), listOf(application, system)))

        val ime = window(3, displayId = 6).put("type", "inputMethod").put("focused", true)
        assertEquals(
            UiScope.Failure.NO_OPERATING_WINDOW,
            UiScope.select(JSONObject(), listOf(application, ime)),
        )
        assertEquals(UiScope.Selected(listOf(1)), UiScope.select(json("window" to 1), listOf(application, ime)))
    }

    @Test fun oneUnreadRootPreventsCompleteTreeAndGoneAcrossTheForest() {
        val tree = sampledTree(nodes = listOf(node("root", "Ready")))
        tree.getJSONArray("scope").put(
            json(
                "window" to 2,
                "state" to "failed",
                "package" to null,
                "problem" to json("code" to "windowUnavailable"),
            ),
        )
        assertFalse(completeTree(tree))
        val gone = UiCondition(json("gone" to true, "selector" to json("text" to "Saving")))
        assertFalse(gone.evaluate(tree, computedAtMs = 1500L).matched)
    }

    private fun selectionFailure(
        scope: JSONObject,
        directory: List<JSONObject>,
    ): UiScope.Failure =
        when (val selection = UiScope.select(scope, directory)) {
            is UiScope.Failure -> selection
            is UiScope.Selected -> error("Expected selection failure, selected ${selection.windowIds}")
        }

    private fun window(
        id: Int,
        layer: Int = 0,
        displayId: Int = 0,
    ): JSONObject =
        json(
            "id" to id,
            "displayId" to displayId,
            "layer" to layer,
            "active" to false,
            "focused" to false,
            "type" to "application",
            "content" to json("state" to "notRead", "packageName" to "app"),
        )

    private companion object {
        const val WORK_DISPLAY_ID = 7
        const val APP_TASK_ID = 12
    }
}
