package com.rainng.androidctl

import android.content.ContextWrapper
import android.view.KeyEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeySequenceTest {
    @Test fun finiteChordsAreFullyParsedAndReleaseInReverseWithCorrectMeta() {
        for (bad in listOf("ctrl++a", "CTRL+ctrl+a", "ctrl", "a+ctrl", "meta+a", "k", "ctrl+unknown")) {
            assertThrows(Rejected::class.java) { KeyPlan.chord(bad) }
        }
        val fixture = KeyFixture(KeyPlan.chord("CTRL+alt+V"))
        assertEquals(Outcome.DONE, fixture.execute().getString("result"))
        assertEquals(listOf(113, 57, 50, 50, 57, 113), fixture.events.map { it.stroke.code })
        assertEquals(listOf(12288, 12306, 12306, 12306, 12288, 0), fixture.events.map { it.stroke.meta })
        for (down in fixture.events.filter { it.stroke.action == KeyEvent.ACTION_DOWN }) {
            assertEquals(
                down.downTime,
                fixture.events.single { it.stroke.code == down.stroke.code && it.stroke.action == KeyEvent.ACTION_UP }.downTime,
            )
        }
    }

    @Test fun mixedCaseNamesKeepTheRequestedSpellingAndSendTheExpectedKeyEvents() {
        for (value in listOf("enter", "Enter", "ENTER", "Ctrl+A", "CTRL+A")) {
            val args = json("key" to value)
            KeyPlan.validate("key", args)
            assertEquals(value, args.getString("key"))
            val fixture = KeyFixture(KeyPlan.chord(args.getString("key")))
            assertEquals(Outcome.DONE, fixture.execute().getString("result"))
            if (value.lowercase() == "enter") {
                assertEquals(listOf(66, 66), fixture.events.map { it.stroke.code })
                assertEquals(listOf(0, 1), fixture.events.map { it.stroke.action })
                assertEquals(listOf(0, 0), fixture.events.map { it.stroke.meta })
            } else {
                assertEquals(listOf(113, 29, 29, 113), fixture.events.map { it.stroke.code })
                assertEquals(listOf(0, 0, 1, 1), fixture.events.map { it.stroke.action })
                assertEquals(listOf(12288, 12288, 12288, 0), fixture.events.map { it.stroke.meta })
            }
        }
    }

    @Test fun bareUppercaseLettersOfferBothExplicitEventChoices() {
        val error = assertThrows(Rejected::class.java) { KeyPlan.chord("A") }
        assertEquals("arguments", error.code)
        assertEquals("key", error.argument)
        assertTrue(error.message.contains("androidctl key a"))
        assertTrue(error.message.contains("androidctl key shift+a"))
        val plain = KeyFixture(KeyPlan.chord("a"))
        assertEquals(Outcome.DONE, plain.execute().getString("result"))
        assertEquals(listOf(29, 29), plain.events.map { it.stroke.code })
        assertTrue(plain.events.all { it.stroke.meta == 0 })
        val shifted = KeyFixture(KeyPlan.chord("shift+a"))
        assertEquals(Outcome.DONE, shifted.execute().getString("result"))
        assertEquals(listOf(59, 29, 29, 59), shifted.events.map { it.stroke.code })
        assertEquals(listOf(65, 65, 65, 0), shifted.events.map { it.stroke.meta })
    }

    @Test fun nullWholeMappingSendsNoPrefixAndEmptyMappingCompletesWithoutDispatch() {
        var maps = 0
        val plan =
            KeyPlan.text("A CTRL+A Enter 中文") { whole ->
                maps++
                assertEquals("A CTRL+A Enter 中文", String(whole))
                null
            }
        assertEquals(1, maps)
        val unmappable = KeyFixture(plan, "type")
        assertEquals(
            "unmappable",
            unmappable
                .execute()
                .getJSONObject("data")
                .getJSONObject("keys")
                .getString("stop"),
        )
        assertTrue(unmappable.events.isEmpty())
        assertFalse(unmappable.run.dispatchStarted)
        val empty = KeyFixture(emptyList(), "type")
        val result = empty.execute()
        assertEquals(Outcome.DONE, result.getString("result"))
        assertTrue(empty.events.isEmpty())
        assertFalse(empty.run.mayHaveDispatched(result))
    }

    @Test fun laterKnownUnsentDownDoesNotCreateAnUpButEarlierPrefixSurvives() {
        for (refused in listOf(InputReceipt(), InputReceipt(attempted = true, mismatch = true))) {
            val fixture = KeyFixture(KeyPlan.chord("ctrl+alt+v"))
            val result = fixture.execute { frame -> if (frame.index == 1) refused else InputReceipt(attempted = true, returned = true) }
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertTrue(fixture.run.mayHaveDispatched(result))
            assertEquals(listOf(113, 57, 113), fixture.events.map { it.stroke.code })
            val cleanup = fixture.events.last()
            assertEquals(InputSender.ASYNC, cleanup.mode)
            assertEquals(0, cleanup.stroke.meta)
            assertEquals(fixture.events.first().downTime, cleanup.downTime)
            assertEquals(
                1,
                result
                    .getJSONObject("data")
                    .getJSONObject("keys")
                    .getJSONArray("cleanup")
                    .length(),
            )
        }
    }

    @Test fun unknownDownReleasesEveryPossibleKeyDespiteOneFailedUp() {
        val fixture = KeyFixture(KeyPlan.chord("ctrl+alt+v"))
        val result =
            fixture.execute { frame ->
                val unknownDown = frame.index == 2 && frame.mode == InputSender.WAIT_FOR_RESULT
                val failedAltUp = frame.stroke.code == KeyEvent.KEYCODE_ALT_LEFT && frame.mode == InputSender.ASYNC
                if (unknownDown || failedAltUp) {
                    InputReceipt(attempted = true, error = json("message" to "unknown send"))
                } else {
                    InputReceipt(attempted = true, returned = true)
                }
            }
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(50, 57, 113), fixture.events.takeLast(3).map { it.stroke.code })
        assertEquals(listOf(12306, 12288, 18), fixture.events.takeLast(3).map { it.stroke.meta })
        val keys = result.getJSONObject("data").getJSONObject("keys")
        assertEquals(2, keys.getJSONObject("failure").getInt("index"))
        assertEquals("[113,57,50]", keys.getJSONObject("failure").getJSONArray("possibleDown").toString())
        assertEquals("[57]", keys.getJSONArray("possibleDown").toString())
        assertEquals(3, keys.getJSONArray("cleanup").length())
    }

    @Test fun kcmSymAndFunctionKeepTheirMetaUntilEachNecessaryUp() {
        val both = KeyEvent.META_SYM_ON or KeyEvent.META_FUNCTION_ON
        val plan =
            listOf(
                KeyStroke(KeyEvent.KEYCODE_SYM, KeyEvent.ACTION_DOWN, KeyEvent.META_SYM_ON),
                KeyStroke(KeyEvent.KEYCODE_FUNCTION, KeyEvent.ACTION_DOWN, both),
                KeyStroke(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN, both),
                KeyStroke(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP, both),
                KeyStroke(KeyEvent.KEYCODE_FUNCTION, KeyEvent.ACTION_UP, KeyEvent.META_SYM_ON),
                KeyStroke(KeyEvent.KEYCODE_SYM, KeyEvent.ACTION_UP),
            )
        val fixture = KeyFixture(plan, "type")
        val possibleAtCleanup = mutableListOf<String>()
        val result =
            fixture.execute(
                wrap = { value ->
                    val keys = value.getJSONObject("data").getJSONObject("keys")
                    val cleanup = keys.getJSONArray("cleanup")
                    val current = cleanup.optJSONObject(cleanup.length() - 1)
                    if (current?.optBoolean("pending") == true && current.optBoolean("attempted")) {
                        possibleAtCleanup.add(keys.getJSONArray("possibleDown").toString())
                    }
                    value
                },
            ) { frame ->
                if (frame.index == 2 && frame.mode == InputSender.WAIT_FOR_RESULT) {
                    InputReceipt(attempted = true, error = json("message" to "Business DOWN unknown"))
                } else {
                    InputReceipt(attempted = true, returned = true)
                }
            }
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(63, 119, 29, 29, 119, 63), fixture.events.map { it.stroke.code })
        assertEquals(listOf(0, 0, 0, 1, 1, 1), fixture.events.map { it.stroke.action })
        assertEquals(listOf(both, KeyEvent.META_SYM_ON, 0), fixture.events.takeLast(3).map { it.stroke.meta })
        assertTrue(fixture.events.takeLast(3).all { it.mode == InputSender.ASYNC })
        assertEquals(listOf("[63,119,29]", "[63,119]", "[63]"), possibleAtCleanup)
        for (up in fixture.events.takeLast(3)) {
            assertEquals(fixture.events.first { it.stroke.code == up.stroke.code }.downTime, up.downTime)
        }
        val keys = result.getJSONObject("data").getJSONObject("keys")
        assertEquals(3, keys.getInt("attempted"))
        assertEquals(2, keys.getInt("returned"))
        assertEquals("[0,1]", keys.getJSONArray("successfulPrefix").toString())
        assertEquals(2, keys.getJSONObject("failure").getInt("index"))
        assertEquals("[63,119,29]", keys.getJSONObject("failure").getJSONArray("possibleDown").toString())
        assertEquals("[]", keys.getJSONArray("possibleDown").toString())
        val cleanup = keys.getJSONArray("cleanup").objects()
        assertEquals(listOf(both, KeyEvent.META_SYM_ON, 0), cleanup.map { it.getInt("metaState") })
        assertTrue(cleanup.all { it.getBoolean("returned") })
    }

    @Test fun firstMismatchHasNoUpAndUpMismatchRetainsThePressedKey() {
        val first = KeyFixture(KeyPlan.single(67))
        val refused = first.execute { InputReceipt(attempted = true, mismatch = true) }
        assertEquals(Outcome.NOT_SENT, refused.getString("result"))
        assertFalse(first.run.mayHaveDispatched(refused))
        assertEquals(1, first.events.size)
        val up = KeyFixture(KeyPlan.single(67))
        val result =
            up.execute { frame ->
                InputReceipt(
                    attempted = true,
                    returned = (frame.stroke.action == 0).takeIf { it },
                    mismatch =
                        frame.stroke.action == 1,
                )
            }
        assertEquals(3, up.events.size)
        assertEquals(
            "[67]",
            result
                .getJSONObject("data")
                .getJSONObject("keys")
                .getJSONArray("possibleDown")
                .toString(),
        )
    }

    @Test fun responseDuringNormalCallFreezesThePrefixAndOnlyNecessaryUpsFollow() {
        val fixture = KeyFixture(KeyPlan.chord("ctrl+a"))
        var response: JSONObject? = null
        var snapshot = ""
        fixture.execute { frame ->
            if (frame.index == 1 && frame.mode == InputSender.WAIT_FOR_RESULT) {
                response = fixture.run.response(expired = true)
                assertTrue(fixture.run.mayHaveDispatched(requireNotNull(response)))
                snapshot = response.toString()
            }
            InputReceipt(attempted = true, returned = true)
        }
        assertEquals(snapshot, response.toString())
        val keys = requireNotNull(response).getJSONObject("data").getJSONObject("keys")
        assertEquals(1, keys.getInt("returned"))
        assertEquals(1, keys.getJSONObject("inFlight").getInt("index"))
        assertEquals(listOf(1, 1, 0, 0), fixture.events.map { it.mode })
        assertEquals(listOf(113, 29, 29, 113), fixture.events.map { it.stroke.code })
    }

    @Test fun preparationAndDeadlineFailureDoNotInventAttempts() {
        val fixture = KeyFixture(KeyPlan.single(67))
        val result =
            fixture.execute { frame ->
                if (frame.stroke.action == 0) fixture.time = 500001
                InputReceipt(attempted = true, returned = true)
            }
        val keys = result.getJSONObject("data").getJSONObject("keys")
        assertEquals(1, keys.getInt("attempted"))
        assertFalse(keys.getJSONObject("failure").getBoolean("attempted"))
        assertEquals(2, fixture.events.size)
        val local = KeyFixture(KeyPlan.single(67))
        val unsent =
            KeySequence(local.run, JSONObject(), local.plan, {
                throw IllegalStateException("prepare failed")
            }, { local.run.begin(it) }, now = { 0 }).perform()
        assertEquals(0, unsent.getJSONObject("data").getJSONObject("keys").getInt("attempted"))
        assertEquals(Outcome.NOT_SENT, unsent.getString("result"))
        assertFalse(local.run.mayHaveDispatched(unsent))
    }

    @Test fun actualLongTypeResultsStayBoundedThroughTheWorkerEnvelope() {
        val text = "a".repeat(32000)
        assertTrue(
            json("command" to "type", "args" to json("value" to text)).toString().toByteArray().size <
                Limits.REQUEST_JSON_BYTES,
        )
        val plan = List(text.length * 2) { KeyStroke(29, it % 2) }
        for (fail in listOf(false, true)) {
            val fixture = KeyFixture(plan, "type")
            val primary =
                fixture.execute(data = json("textLength" to text.length)) { frame ->
                    InputReceipt(attempted = true, returned = !fail || frame.index != 60001 || frame.mode == InputSender.ASYNC)
                }
            val backend =
                UiBackend(
                    object : ContextWrapper(null) {
                        override fun getPackageName(): String = "androidctl"
                    },
                    fixture.sessions,
                    "worker",
                )
            fixture.run.observation = sampledTree(nodes = listOf(node("e1", "Current")))
            UiPublication(backend, fixture.sessions, VisualInput(backend)).finish(fixture.run, primary, null)
            val result = fixture.run.response()
            val encoded = encodeWorkerResult(result)
            assertTrue(encoded.toByteArray().size < Limits.REPLY_JSON_BYTES)
            val progress = result.getJSONObject("data").getJSONObject("keys")
            assertEquals(if (fail) 60002 else 64000, progress.getInt("attempted"))
            assertFalse(progress.has("syncReturned"))
            assertEquals(if (fail) 1 else 0, progress.getJSONArray("cleanup").length())
            val name = if (fail) "keys-failed" else "keys-completed"
            export(name, result)
        }
    }

    @Test fun largePlatformDiagnosticsKeepTheKeyFactsInTheActualEnvelope() {
        val fixture = KeyFixture(KeyPlan.chord("ctrl+a"))
        val result =
            fixture.execute {
                InputReceipt(
                    attempted = true,
                    error =
                        json(
                            "code" to "workerFailure",
                            "message" to "问题".repeat(100000),
                        ),
                )
            }
        val encoded = encodeWorkerResult(result)
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val actual = JSONObject(encoded).getJSONObject("result")
        assertEquals(Outcome.UNKNOWN, actual.getString("result"))
        val keys = actual.getJSONObject("data").getJSONObject("keys")
        assertEquals(1, keys.getInt("attempted"))
        assertTrue(keys.getJSONObject("failure").getJSONObject("error").getBoolean("diagnosticTruncated"))
        assertEquals(1, keys.getJSONArray("cleanup").length())
    }

    private fun export(
        name: String,
        result: JSONObject,
    ) {
        System.getenv("ANDROIDCTL_KEYS_OUTPUT")?.let { directory ->
            File(directory).mkdirs()
            File(directory, "$name.json").writeText(result.toString())
        }
    }
}
