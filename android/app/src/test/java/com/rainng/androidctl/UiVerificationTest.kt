package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class UiVerificationTest {
    @Test fun submitPrefersImeAndOnlyUsesEnterForAKnownSingleLineField() {
        val target = node("e7").put("editable", true).put("focused", true).put("isMultiLine", true)
        UiSemantics.project(listOf(target))
        target.put("actions", testActions("ime"))
        assertEquals("ime", fillSubmitSelection(target).getString("action"))
        target.put("actions", JSONArray())
        assertThrows(Rejected::class.java) { fillSubmitSelection(target) }
        target.remove("isMultiLine")
        assertThrows(Rejected::class.java) { fillSubmitSelection(target) }
        target.put("isMultiLine", false)
        val enter = fillSubmitSelection(target)
        assertEquals("key", enter.getString("action"))
        assertEquals("enter", enter.getString("key"))
        assertEquals("e7", enter.getJSONObject("target").getString("ref"))
        target.put("focused", false)
        assertThrows(Rejected::class.java) { fillSubmitSelection(target) }
    }

    @Test fun valueFactsDistinguishFormattingHintsAndPrivateValues() {
        val args = json("value" to "1234")
        val node = json("password" to false, "showingHintText" to false, "text" to "1,234", "unavailable" to JSONArray())
        assertEquals("differs", UiVerification.evaluate(UiAction.FILL, args, node).json().getString("verification"))
        node.put("text", "1234")
        assertEquals("matches", UiVerification.evaluate(UiAction.FILL, args, node).json().getString("verification"))
        node.put("showingHintText", true)
        val cleared = UiVerification.evaluate(UiAction.FILL, json("value" to ""), node).json()
        assertEquals("matches", cleared.getString("verification"))
        assertEquals("1234", cleared.getString("actualValue"))
        node.put("showingHintText", false).put("text", "Enter text").put("hint", "Enter text")
        val hint = UiVerification.evaluate(UiAction.FILL, json("value" to ""), node, afterAcceptedTextWrite = true).json()
        assertEquals("matches", hint.getString("verification"))
        assertEquals("Enter text", hint.getString("actualValue"))
        val requestedHint = UiVerification.evaluate(UiAction.FILL, json("value" to "Enter text"), node).json()
        assertEquals("matches", requestedHint.getString("verification"))
        node.getJSONArray("unavailable").put(json("field" to "hint", "reason" to "truncated"))
        val unavailableHint = UiVerification.evaluate(UiAction.FILL, json("value" to ""), node, afterAcceptedTextWrite = true).json()
        assertEquals("differs", unavailableHint.getString("verification"))
        node.put("password", true)
        val private = UiVerification.evaluate(UiAction.FILL, args, node).json()
        assertEquals("unobservable", private.getString("verification"))
        assertFalse(private.has("actualValue"))
        node.put("password", false).getJSONArray("unavailable").put(json("field" to "text", "reason" to "truncated"))
        assertEquals("unobservable", UiVerification.evaluate(UiAction.FILL, args, node).json().getString("verification"))
    }

    @Test fun literalTextEqualToTheHintDoesNotSkipClearingBeforeAnAcceptedWrite() {
        val field =
            node("field", "Enter text")
                .put("editable", true)
                .put("hint", "Enter text")
                .put("showingHintText", false)
        val args = json("value" to "")
        val beforeWrite = UiVerification.evaluate(UiAction.FILL, args, field).json()
        assertEquals("differs", beforeWrite.getString("verification"))
        assertEquals("Enter text", beforeWrite.getString("actualValue"))
        assertFalse(UiAction.FILL.alreadySatisfied(args, field))
        val afterWrite = UiVerification.evaluate(UiAction.FILL, args, field, afterAcceptedTextWrite = true).json()
        assertEquals("matches", afterWrite.getString("verification"))
        assertEquals("Enter text", afterWrite.getString("actualValue"))
        field.put("showingHintText", true)
        assertEquals("matches", UiVerification.evaluate(UiAction.FILL, args, field).json().getString("verification"))
        assertEquals(true, UiAction.FILL.alreadySatisfied(args, field))
    }

    @Test fun multilineFillIgnoresOnlyTheKnownNewlineDecorationAndKeepsRawActualValue() {
        val raw = "first↵\nsecond↵\n"
        val field = node("field", raw)
        val verification = UiVerification.evaluate(UiAction.FILL, json("value" to "first\nsecond\n"), field).json()
        assertEquals("matches", verification.getString("verification"))
        assertEquals(raw, verification.getString("actualValue"))
        for (different in listOf("first\nsecond", "first\n second\n", "first second", "first↵second\n")) {
            val differentValue = UiVerification.evaluate(UiAction.FILL, json("value" to different), field).json()
            assertEquals("differs", differentValue.getString("verification"))
        }
    }

    @Test fun anAccessibleLabelAlongsideTheRequestedValueLeavesAcceptedFillUnknown() {
        val field = node("field", "Requested, Label").put("editable", true)
        val verification = UiVerification.evaluate(UiAction.FILL, json("value" to "Requested"), field)
        val result = UiVerification.verifiedResult(outcome("fill", data = json("sent" to true)), verification)
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("Accessible text did not exactly match the requested value", result.getString("reason"))
        assertEquals("differs", result.getJSONObject("data").getString("verification"))
        assertEquals("Requested, Label", result.getJSONObject("data").getString("actualValue"))
        assertEquals(true, result.getJSONObject("data").getBoolean("sent"))
    }

    @Test fun differingCheckedAndRangeValuesRemainFailed() {
        for (command in listOf("check", "uncheck", "range")) {
            val result =
                UiVerification.verifiedResult(
                    outcome(command, data = json("sent" to true)),
                    Verification(VerificationState.DIFFERS, json("actualValue" to "different")),
                )
            assertEquals(Outcome.FAILED, result.getString("result"))
            assertEquals("differs", result.getJSONObject("data").getString("verification"))
        }
    }

    @Test fun mixedAndUnknownCheckedFactsRemainDistinct() {
        val node = json("checked" to "mixed", "checkedModel" to "triState", "unavailable" to JSONArray())
        assertEquals("differs", UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json().getString("verification"))
        assertEquals("differs", UiVerification.evaluate(UiAction.UNCHECK, JSONObject(), node).json().getString("verification"))
        assertEquals("mixed", UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json().getString("actualValue"))
        node.put("checked", "true")
        assertEquals("matches", UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json().getString("verification"))
        assertEquals("true", UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json().getString("actualValue"))
        node.put("checked", "false")
        assertEquals("matches", UiVerification.evaluate(UiAction.UNCHECK, JSONObject(), node).json().getString("verification"))
        node.put("checked", "97")
        val facts = UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json()
        assertEquals("unobservable", facts.getString("verification"))
        assertFalse(facts.has("actualValue"))
    }

    @Test fun laterUnavailableValueCheckRemovesEarlierValueWithoutErasingDispatch() {
        val original =
            outcome(
                "fill",
                reason = "Earlier value matched",
                data =
                    json(
                        "sent" to true,
                        "verification" to "matches",
                        "actualValue" to "old",
                        "checkedModel" to "binary",
                        "stateDescription" to "Checked",
                        "selected" to json("action" to "fill"),
                        "verificationTarget" to json("ref" to "e7"),
                    ),
            )
        val before = original.toString()
        val result =
            UiVerification.verifiedResult(original, Verification(facts = json("verificationError" to "Target no longer readable")))
        assertEquals(before, original.toString())
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("Target no longer readable", result.getString("reason"))
        assertFalse(result.getJSONObject("data").has("actualValue"))
        assertFalse(result.getJSONObject("data").has("checkedModel"))
        assertFalse(result.getJSONObject("data").has("stateDescription"))
        assertEquals("fill", result.getJSONObject("data").getJSONObject("selected").getString("action"))
        assertEquals("e7", result.getJSONObject("data").getJSONObject("verificationTarget").getString("ref"))
        assertEquals(true, result.getJSONObject("data").getBoolean("sent"))
    }

    @Test fun postObservationWithoutVerificationPreservesPlatformResultAndFacts() {
        val result =
            outcome(
                "click",
                Outcome.UNKNOWN,
                "Platform did not confirm action",
                json("sent" to true, "selected" to json("action" to "click"), "settle" to "unchanged"),
            )
        val observed = PostActionObservation(json("settle" to "changed", "settleMs" to 42))
        val answer = observed.appliedTo(result)
        assertEquals("click", answer.getString("command"))
        assertEquals(Outcome.UNKNOWN, answer.getString("result"))
        assertEquals("Platform did not confirm action", answer.getString("reason"))
        val data = answer.getJSONObject("data")
        assertEquals(true, data.getBoolean("sent"))
        assertEquals("click", data.getJSONObject("selected").getString("action"))
        assertEquals("changed", data.getString("settle"))
        assertEquals(42, data.getInt("settleMs"))
    }

    @Test fun localVerificationSurvivesAFailedFinalObservation() {
        val result =
            outcome(
                "check",
                Outcome.UNKNOWN,
                data =
                    json(
                        "sent" to true,
                        "selected" to json("action" to "click"),
                        "verificationTarget" to json("ref" to "e7"),
                        "verification" to "unobservable",
                        "verificationError" to "Earlier value unavailable",
                    ),
            )
        val verified =
            UiVerification.verifiedResult(
                result,
                Verification(VerificationState.MATCHES, json("actualValue" to "true", "checkedModel" to "binary")),
            )
        val before = verified.toString()
        val observed = PostActionObservation(json("settle" to "unsettled", "snapshotError" to "Final tree unavailable"))
        val answer = observed.appliedTo(verified)
        assertEquals(before, verified.toString())
        assertEquals(Outcome.DONE, answer.getString("result"))
        val data = answer.getJSONObject("data")
        assertEquals("matches", data.getString("verification"))
        assertEquals("true", data.getString("actualValue"))
        assertEquals("binary", data.getString("checkedModel"))
        assertFalse(data.has("verificationError"))
        assertEquals(true, data.getBoolean("sent"))
        assertEquals("click", data.getJSONObject("selected").getString("action"))
        assertEquals("e7", data.getJSONObject("verificationTarget").getString("ref"))
        assertEquals("unsettled", data.getString("settle"))
        assertEquals("Final tree unavailable", data.getString("snapshotError"))
    }

    @Test fun onlyThisWritesVerificationCanAcceptAChangedName() {
        val original = node("e7", "Old value")
        UiSemantics.project(listOf(original))
        val written = copy(original)
        written.getJSONObject("view").put("name", "New value")
        assertEquals(
            "changed",
            assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(original, written) }.code,
        )
        UiVerification.requireOriginalIdentity(original, written, afterValueWrite = true)
        val confirmed = copy(written)
        UiVerification.requireOriginalIdentity(confirmed, written)
        written.getJSONObject("view").put("name", "Changed again before submit")
        assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(confirmed, written) }
    }

    @Test fun filledNameExceptionPreservesTheCompleteOriginalIdentity() {
        val original = node("e7", "Old value")
        UiSemantics.project(listOf(original))
        val changed =
            listOf<(JSONObject) -> Unit>(
                { it.put("sourceId", "other") },
                { it.put("windowId", 2) },
                { it.getJSONObject("view").put("role", "button") },
                { it.getJSONObject("row").put("label", "Other row") },
                { it.getJSONObject("row").put("chain", JSONArray(listOf(json("row" to 1, "column" to 2)))) },
                { it.getJSONObject("row").put("complete", false) },
                { it.getJSONObject("view").put("nameComplete", false) },
            )
        for (change in changed) {
            val current = copy(original)
            current.getJSONObject("view").put("name", "New value")
            change(current)
            assertThrows(Rejected::class.java) { UiVerification.requireOriginalIdentity(original, current, afterValueWrite = true) }
        }
    }

    @Test fun checkedMetadataKeepsPlatformModelAndNullableDescription() {
        val node = json("checked" to "true", "checkedModel" to "binary", "stateDescription" to null, "unavailable" to JSONArray())
        val known = UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json()
        assertEquals("binary", known.get("checkedModel"))
        assertEquals(JSONObject.NULL, known.get("stateDescription"))
        node.getJSONArray("unavailable").put(json("field" to "stateDescription"))
        val unavailable = UiVerification.evaluate(UiAction.CHECK, JSONObject(), node).json()
        assertFalse(unavailable.has("stateDescription"))
        assertEquals("matches", unavailable.getString("verification"))
    }
}
