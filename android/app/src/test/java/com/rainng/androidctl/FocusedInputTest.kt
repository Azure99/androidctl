package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class FocusedInputTest {
    @Test fun anExhaustedRequestDoesNotStartThePlatformFocusQuery() {
        var now = 0L
        val budget = UiBudget(5000) { now }
        now = budget.deadline
        val error =
            assertThrows(Rejected::class.java) {
                requireCurrentInputFocus(AccessibilityNodeInfo(), FocusedInputFixture().current, budget)
            }
        assertEquals("timeout", error.code)
    }

    @Test fun relocatedRefComesFromTheInstalledSampleAndCanBecomeHistoricalAfterSubmit() {
        val fixture = FocusedInputFixture()
        val snapshots = UiSnapshot()
        val previous = snapshots.assemble(collectedTree(listOf(fixture.original)))
        snapshots.install(previous, null)
        val collector = collectedTree(listOf(fixture.current))
        val handle = collector.targets.getValue("new")
        val next = snapshots.assemble(collector)
        snapshots.install(next, null)
        val candidate = requireNotNull(relocatedInput(previous.tree, next.tree, fixture.original, fixture.args))
        val ref = candidate.getString("ref")
        assertSame(handle, snapshots.target(ref).handle)
        val submitted = fixture.submitted()
        snapshots.install(snapshots.assemble(collectedTree(listOf(fixture.original))), null)
        assertNull(snapshots.targetOrNull(ref))
        assertEquals(
            ref,
            submitted
                .getJSONObject("data")
                .getJSONObject("submit")
                .getJSONObject("data")
                .getJSONObject("selected")
                .getJSONObject("target")
                .getString("ref"),
        )
    }

    @Test fun relocationAcceptsSampleAbsenceOrKnownDifferentTextWithoutRequiringOtherCoverage() {
        val absent = FocusedInputFixture()
        assertEquals("new", relocatedInput(absent.before, absent.after, absent.original, absent.args)?.getString("ref"))
        val different = FocusedInputFixture()
        different.before.getJSONArray("nodes").put(copy(different.current).put("text", "Previous value"))
        different.before
            .getJSONArray("scope")
            .getJSONObject(0)
            .put("state", "partial")
        different.before.put("partial", true)
        assertNotNull(relocatedInput(different.before, different.after, different.original, different.args))
    }

    @Test fun missingOrUnreadableBeforeEvidenceDoesNotAuthorizeRelocation() {
        for (variant in listOf(
            "partial-absence",
            "unknown-address",
            "same-value",
            "unreadable-value",
            "password",
            "duplicate-address",
            "source",
        )) {
            val fixture = FocusedInputFixture()
            when (variant) {
                "partial-absence" ->
                    fixture.before
                        .getJSONArray("scope")
                        .getJSONObject(0)
                        .put("state", "partial")
                "unknown-address" -> fixture.before.getJSONArray("nodes").put(node("unknown").put("sourceId", JSONObject.NULL))
                "source" -> fixture.after.put("connection", 2)
                else -> {
                    val old = copy(fixture.current)
                    if (variant != "same-value") old.put("text", "Previous value")
                    if (variant == "unreadable-value") old.getJSONArray("unavailable").put(json("field" to "text", "reason" to "truncated"))
                    if (variant == "password") old.put("password", true)
                    fixture.before.getJSONArray("nodes").put(old)
                    if (variant == "duplicate-address") fixture.before.getJSONArray("nodes").put(copy(old).put("ref", "duplicate"))
                }
            }
            assertNull(variant, relocatedInput(fixture.before, fixture.after, fixture.original, fixture.args))
        }
    }

    @Test fun relocationAddsNonemptyAndImeGatesWithoutFilteringFocusCompetitors() {
        for (variant in listOf("empty", "no-ime", "disabled", "password", "old-password", "other-focus", "unknown-package-focus", "ref")) {
            val fixture = FocusedInputFixture()
            when (variant) {
                "empty" -> {
                    fixture.args.put("value", "")
                    fixture.current.put("text", "")
                }
                "no-ime" -> fixture.current.put("actions", testActions("fill"))
                "disabled" -> fixture.current.put("enabled", false)
                "password" -> fixture.current.put("password", true)
                "old-password" -> fixture.original.put("password", true)
                "ref" -> fixture.current.put("refAvailable", false)
                else -> {
                    val other = copy(fixture.current).put("ref", "other").put("sourceId", "other").put("text", "different")
                    if (variant == "unknown-package-focus") other.put("packageName", JSONObject.NULL)
                    fixture.after.getJSONArray("nodes").put(other)
                }
            }
            assertNull(variant, relocatedInput(fixture.before, fixture.after, fixture.original, fixture.args))
        }
    }

    @Test fun finalFreshFactsMustStillQualifyForTheSamePackageWindowAndIme() {
        for (variant in listOf("package", "window", "password", "focused", "enabled", "editable", "visible", "value", "ime")) {
            val fixture = FocusedInputFixture()
            assertNotNull(relocatedInputVerification(fixture.original, fixture.current, fixture.args))
            when (variant) {
                "package" -> fixture.current.put("packageName", "other")
                "window" -> fixture.current.put("windowId", 2)
                "password" -> fixture.current.put("password", true)
                "value" -> fixture.current.put("text", "different")
                "ime" -> fixture.current.put("actions", testActions("fill"))
                else -> fixture.current.put(variant, false)
            }
            assertNull(variant, relocatedInputVerification(fixture.original, fixture.current, fixture.args))
        }
    }
}
