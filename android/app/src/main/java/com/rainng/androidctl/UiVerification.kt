package com.rainng.androidctl

import org.json.JSONObject

internal enum class VerificationState(
    val wire: String,
) {
    MATCHES("matches"),
    DIFFERS("differs"),
    UNOBSERVABLE("unobservable"),
}

internal class Verification(
    val state: VerificationState = VerificationState.UNOBSERVABLE,
    val facts: JSONObject = JSONObject(),
    val terminal: Boolean = false,
) {
    fun json(): JSONObject = copy(facts).put("verification", state.wire)
}

internal object UiVerification {
    fun requireOriginalIdentity(
        original: JSONObject,
        current: JSONObject,
        afterValueWrite: Boolean = false,
    ) {
        val identity =
            UiSemantics.identity(current)
                ?: throw Rejected("identityUnknown", "Complete current selection identity is unavailable")
        val expected = UiSemantics.identity(original)
        val matches = if (afterValueWrite) expected?.copy(name = identity.name) == identity else expected == identity
        if (!matches) throw Rejected("changed", "Original identity, name or row changed; run snapshot", subject = "selection")
    }

    private fun state(
        action: UiAction,
        args: JSONObject,
        node: JSONObject,
        afterAcceptedTextWrite: Boolean,
    ): VerificationState =
        when {
            action == UiAction.FILL -> textState(node, args.getString("value"), afterAcceptedTextWrite)
            node.text("checked") !in listOf("false", "true", "mixed") -> VerificationState.UNOBSERVABLE
            node.getString("checked") == if (action == UiAction.CHECK) "true" else "false" -> VerificationState.MATCHES
            else -> VerificationState.DIFFERS
        }

    private fun textState(
        node: JSONObject,
        value: String,
        afterAcceptedTextWrite: Boolean,
    ): VerificationState =
        when {
            node.getBoolean("password") -> VerificationState.UNOBSERVABLE
            node.unavailable("text") -> VerificationState.UNOBSERVABLE
            textMatches(
                inputText(
                    node.text("text"),
                    node.optBoolean("showingHintText"),
                    node.text("hint").takeIf { afterAcceptedTextWrite && value.isEmpty() && !node.unavailable("hint") },
                ),
                value,
            ) -> VerificationState.MATCHES
            else -> VerificationState.DIFFERS
        }

    fun inputText(
        text: String?,
        showingHintText: Boolean,
        hint: String?,
    ): String? = if (showingHintText || (text != null && text == hint)) "" else text

    fun textMatches(
        actual: String?,
        expected: String,
    ): Boolean = actual != null && actual.replace("↵\n", "\n") == expected.replace("↵\n", "\n")

    fun knownPassword(node: JSONObject): Boolean = node.getBoolean("password")

    fun evaluate(
        action: UiAction,
        args: JSONObject,
        node: JSONObject,
        afterAcceptedTextWrite: Boolean = false,
    ): Verification {
        if (action == UiAction.RANGE) return NodeRange.evaluate(args, node)
        val verified = state(action, args, node, afterAcceptedTextWrite)
        val facts = JSONObject()
        if (verified == VerificationState.UNOBSERVABLE) {
            facts.put(
                "verificationError",
                when {
                    action != UiAction.FILL -> "Checked-state value is not false, true, or mixed"
                    node.optBoolean("password") -> "Password-field value cannot be verified"
                    else -> "Text metadata is unavailable for exact value verification"
                },
            )
        }
        if (verified != VerificationState.UNOBSERVABLE) {
            facts.put(
                "actualValue",
                if (action == UiAction.FILL) {
                    node.opt("text") ?: JSONObject.NULL
                } else {
                    node.getString("checked")
                },
            )
        }
        if (action != UiAction.FILL) {
            facts.put("checkedModel", node.opt("checkedModel"))
            if (!node.unavailable("stateDescription")) facts.put("stateDescription", node.opt("stateDescription"))
        }
        return Verification(verified, facts)
    }

    fun verifiedResult(
        result: JSONObject,
        verified: Verification,
    ): JSONObject {
        val answer = copy(result)
        val facts = verified.json()
        val data = answer.getJSONObject("data")
        for (field in listOf(
            "verification",
            "actualValue",
            "checkedModel",
            "stateDescription",
            "verificationError",
            "afterRange",
            "afterName",
        )) {
            data.remove(field)
            if (facts.has(field)) data.put(field, facts.get(field))
        }
        answer.put(
            "result",
            when (verified.state) {
                VerificationState.MATCHES -> Outcome.DONE
                VerificationState.DIFFERS -> if (result.optString("command") == "fill") Outcome.UNKNOWN else Outcome.FAILED
                VerificationState.UNOBSERVABLE -> Outcome.UNKNOWN
            },
        )
        if (verified.state != VerificationState.MATCHES) {
            answer.put(
                "reason",
                if (verified.state == VerificationState.DIFFERS) {
                    if (result.optString("command") == "fill") {
                        "Accessible text did not exactly match the requested value"
                    } else {
                        "Requested value did not match within the budget"
                    }
                } else {
                    facts.optString("verificationError", "Requested value could not be verified")
                },
            )
        }
        return answer
    }
}
