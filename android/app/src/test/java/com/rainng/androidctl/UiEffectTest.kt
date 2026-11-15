package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiEffectTest {
    @Test fun migratedInputReportsTheFocusedFieldAndAnUnsentRequestedImeWithoutChangingTheSteps() {
        val fixture = FocusedInputFixture()
        val before = fixture.progress.result()
        val result = fixture.result()
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        val data = result.getJSONObject("data")
        for (step in listOf(
            "focus",
            "fill",
            "submit",
        )) {
            assertEquals(structure(before.getJSONObject("data").getJSONObject(step)), structure(data.getJSONObject(step)))
        }
        assertEquals("new", data.getJSONObject("effect").getJSONObject("focusedInput").getString("ref"))
        assertEquals("ime", data.getJSONObject("effect").getJSONObject("focusedInput").getString("action"))
    }

    @Test fun migratedInputDoesNotGuessAcrossPartialSamplesPasswordsAutocompleteOrUnsentFill() {
        for (variant in listOf(
            "partial",
            "password",
            "old-password",
            "autocomplete",
            "duplicate-focus",
            "other-window",
            "other-package",
            "fill-unsent",
        )) {
            val fixture = FocusedInputFixture()
            when (variant) {
                "partial" ->
                    fixture.after
                        .getJSONArray("scope")
                        .getJSONObject(0)
                        .put("state", "partial")
                "password" -> fixture.current.put("password", true)
                "old-password" -> fixture.original.put("password", true)
                "autocomplete" -> fixture.current.put("text", "https://example.org/completed")
                "duplicate-focus" ->
                    fixture.after
                        .getJSONArray(
                            "nodes",
                        ).put(copy(fixture.current).put("ref", "other").put("sourceId", "other").put("text", "different"))
                "other-window" -> fixture.current.put("windowId", 2)
                "other-package" -> fixture.current.put("packageName", "other")
                "fill-unsent" -> {
                    val unsent = FillProgress(fixture.original, true)
                    unsent.started(FillStep.FOCUS)
                    unsent.record(FillStep.FOCUS, outcome("focus", Outcome.UNKNOWN))
                    val result = UiEffect.apply(unsent.result(), fixture.before, fixture.after, fixture.original, fixture.args)
                    assertFalse(result.getJSONObject("data").getJSONObject("effect").has("focusedInput"))
                    continue
                }
            }
            assertFalse(
                variant,
                fixture
                    .result()
                    .getJSONObject("data")
                    .getJSONObject("effect")
                    .has("focusedInput"),
            )
        }
    }

    @Test fun inputLocationCanBeReportedWithoutSuggestingAnUnrequestedOrUnavailableIme() {
        for (variant in listOf("not-requested", "no-ime", "disabled", "submit-sent")) {
            val fixture = FocusedInputFixture()
            when (variant) {
                "not-requested" -> fixture.args.put("submit", false)
                "no-ime" -> fixture.current.put("actions", testActions("fill"))
                "disabled" -> fixture.current.put("enabled", false)
                "submit-sent" -> fixture.progress.started(FillStep.SUBMIT)
            }
            assertFalse(
                fixture
                    .result()
                    .getJSONObject("data")
                    .getJSONObject("effect")
                    .getJSONObject("focusedInput")
                    .has("action"),
            )
        }
    }

    @Test fun aCompleteOriginalInputWindowIsEnoughDespiteAnotherPartialWindow() {
        val fixture = FocusedInputFixture()
        fixture.after
            .put("partial", true)
            .getJSONArray("scope")
            .put(json("window" to 2, "package" to "other", "state" to "partial"))
        assertEquals(
            "new",
            fixture
                .result()
                .getJSONObject("data")
                .getJSONObject("effect")
                .getJSONObject("focusedInput")
                .getString("ref"),
        )
    }

    @Test fun inputUniquenessExcludesAKnownOtherPackageButKeepsAnUnreadablePackageCompetitor() {
        for (unreadable in listOf(false, true)) {
            val fixture = FocusedInputFixture()
            val other = copy(fixture.current).put("ref", "other").put("sourceId", "other").put("packageName", "other.package")
            if (unreadable) {
                other.put("packageName", JSONObject.NULL)
                other.getJSONArray("unavailable").put(json("field" to "packageName", "reason" to "unavailable"))
            }
            fixture.after.getJSONArray("nodes").put(other)
            val effect = fixture.result().getJSONObject("data").getJSONObject("effect")
            assertEquals(!unreadable, effect.has("focusedInput"))
        }
    }

    @Test fun aHiddenDerivedNameKeepsIdentityWhileVisibilityAndBoundsChange() {
        fun targetSample(visible: Boolean): JSONObject {
            val root = node("root")
            val target = node("target", parent = "root").put("clickable", true).put("visible", visible)
            val label = node("label", "Alpha", "target").put("visible", visible)
            if (visible) target.put("bounds", JSONArray(listOf(0, 10, 100, 110)))
            val nodes = listOf(root, target, label)
            UiSemantics.project(nodes)
            return sampledTree(nodes = nodes)
        }

        val before = targetSample(false)
        val original = before.getJSONArray("nodes").getJSONObject(1)
        val after = targetSample(true).put("sequence", 2)
        val effect = UiEffect.compare(before, after, original)
        assertEquals("changed", effect.getString("state"))
        val fields = effect.getJSONObject("fields")
        assertEquals(false, fields.getJSONObject("visible").getBoolean("before"))
        assertEquals(true, fields.getJSONObject("visible").getBoolean("after"))
        assertTrue(fields.has("bounds"))
    }

    @Test fun originalFieldDifferencesDoNotDependOnRefNumbersOrReplaceVerification() {
        val before = sample("Old")
        val original = before.getJSONArray("nodes").getJSONObject(1)
        val after = sample("New").put("sequence", 2)
        after.getJSONArray("nodes").getJSONObject(1).put("ref", "renumbered")
        val result =
            UiEffect.apply(
                outcome("fill", data = json("verification" to "matches", "actualValue" to "New")),
                before,
                after,
                original,
            )
        val data = result.getJSONObject("data")
        assertEquals("matches", data.getString("verification"))
        assertEquals("changed", data.getJSONObject("effect").getString("state"))
        val text = data.getJSONObject("effect").getJSONObject("fields").getJSONObject("text")
        assertEquals("Old", text.getString("before"))
        assertEquals("New", text.getString("after"))
        assertFalse(UiEffect.apply(outcome("fill"), before, before, original).getJSONObject("data").has("effect"))
        assertFalse(UiEffect.apply(outcome("fill"), before, null, original).getJSONObject("data").has("effect"))
    }

    @Test fun identityRootSourceAndUnavailableFieldsNeverBecomeGuessedDifferences() {
        val before = sample("Old")
        val original = before.getJSONArray("nodes").getJSONObject(1)
        for ((field, value) in listOf("sourceId" to "different", "windowId" to 2, "hint" to "Different name")) {
            val after = sample("New").put("sequence", 2)
            after.getJSONArray("nodes").getJSONObject(1).put(field, value)
            UiSemantics.project(after.getJSONArray("nodes").objects())
            assertEquals("unknown", UiEffect.compare(before, after, original).getString("state"))
        }
        val newRoot = sample("New").put("sequence", 2)
        newRoot.getJSONArray("nodes").getJSONObject(0).put("sourceId", "new-root")
        assertEquals("unknown", UiEffect.compare(before, newRoot, original).getString("state"))
        val movedRow = sample("New").put("sequence", 2)
        movedRow
            .getJSONArray("nodes")
            .getJSONObject(1)
            .getJSONObject("row")
            .put("label", "Different row")
        assertEquals("unknown", UiEffect.compare(before, movedRow, original).getString("state"))
        val unknown = sample("New").put("sequence", 2)
        unknown
            .getJSONArray("nodes")
            .getJSONObject(1)
            .getJSONArray("unavailable")
            .put(json("field" to "text", "reason" to "truncated"))
        assertFalse(UiEffect.compare(before, unknown, original).getJSONObject("fields").has("text"))
        val changedConnection = sample("New").put("connection", 2)
        assertEquals("unknown", UiEffect.compare(before, changedConnection, original).getString("state"))
    }

    @Test fun unchangedOnlyDescribesKnownComparableFields() {
        val before = sample("Same")
        val original = before.getJSONArray("nodes").getJSONObject(1)
        for (field in NodeFacts.observationFields) {
            if (!original.has(field)) original.put(field, JSONObject.NULL)
        }
        val after = copy(before).put("sequence", 2)
        val effect = UiEffect.compare(before, after, original)
        assertEquals("unchanged", effect.getString("state"))
        assertEquals(0, effect.getJSONObject("fields").length())
        assertFalse(effect.has("unknownFields"))
    }

    @Test fun passwordAndInvisibleTextDoNotLeakIntoOriginalTargetContext() {
        val before = sample("Old")
        val original = before.getJSONArray("nodes").getJSONObject(1)
        for ((field, value) in listOf("password" to true, "visible" to false)) {
            val secret = sample("private-value")
            secret.getJSONArray("nodes").getJSONObject(1).put(field, value)
            assertFalse(UiEffect.compare(before, secret, original).toString().contains("private-value"))
        }
    }

    private fun sample(text: String): JSONObject {
        val root = node("root").put("className", "android.widget.FrameLayout")
        val field = node("field", text, "root").put("editable", true).put("hint", "Quantity")
        UiSemantics.project(listOf(root, field))
        return sampledTree(nodes = listOf(root, field))
    }
}
