package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ClipboardTest {
    @Test fun getPreservesStructureAndDoesNotSamplePermissionForAnObject() {
        val access = TestClipboard(htmlClipboard())
        val result = performClipboard("clipboard.get", access)
        assertEquals(Outcome.DONE, result.getString("result"))
        val clip = result.getJSONObject("data").getJSONObject("clipboard")
        assertTrue(clip.getBoolean("complete"))
        assertEquals("[\"text/html\",\"text/plain\"]", clip.getJSONArray("mimeTypes").toString())
        assertEquals(2, clip.getInt("itemCount"))
        assertEquals("<b>first</b>", clip.getJSONArray("items").getJSONObject(0).getString("htmlText"))
        assertEquals("content://example/item", clip.getJSONArray("items").getJSONObject(1).getString("uri"))
        assertEquals(0, access.samples)
    }

    @Test fun eachNullNeedsItsOwnCurrentAdmissionAndRejectsMissingEvidence() {
        val access = TestClipboard(null)
        access.allowed = true
        val empty = performClipboard("clipboard.get", access)
        assertEquals(Outcome.DONE, empty.getString("result"))
        access.allowed = false
        val hidden = performClipboard("clipboard.get", access)
        assertEquals(Outcome.UNKNOWN, hidden.getString("result"))
        assertFalse(hidden.getJSONObject("data").getJSONObject("read").getBoolean("returnedClip"))
        assertEquals(2, access.samples)
        access.sampleFailure = true
        val unavailable = performClipboard("clipboard.get", access)
        assertEquals(Outcome.UNKNOWN, unavailable.getString("result"))
        assertEquals(
            "missing",
            unavailable
                .getJSONObject("data")
                .getJSONObject("read")
                .getJSONObject("emptyBasis")
                .getJSONObject("error")
                .getString("code"),
        )
    }

    @Test fun explicitWritesRunBeforeAnyReadAndVoidNeverFillsThePostcondition() {
        val access = TestClipboard(null)
        access.allowed = false
        val result = performClipboard("clipboard.clear", access)
        assertEquals(listOf("write", "read", "admission"), access.calls)
        assertTrue(result.getJSONObject("data").getJSONObject("write").getBoolean("callReturned"))
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        access.calls.clear()
        access.readUnavailable = true
        val set = performClipboard("clipboard.set", access, "written")
        assertEquals(listOf("write"), access.calls)
        assertEquals("written", access.written)
        assertEquals(Outcome.UNKNOWN, set.getString("result"))
        assertFalse(set.getJSONObject("data").getJSONObject("readback").getBoolean("attempted"))
    }

    @Test fun setMatchesItsPlainStructureAndClearUsesANewAdmission() {
        val access = TestClipboard(plainClipboard("text"))
        assertEquals(Outcome.DONE, performClipboard("clipboard.set", access, "text").getString("result"))
        access.clip = plainClipboard("other")
        assertEquals(Outcome.FAILED, performClipboard("clipboard.set", access, "text").getString("result"))
        access.clip = null
        access.allowed = true
        assertEquals(Outcome.DONE, performClipboard("clipboard.clear", access).getString("result"))
        access.allowed = false
        assertEquals(Outcome.UNKNOWN, performClipboard("clipboard.clear", access).getString("result"))
        assertEquals(2, access.samples)
    }

    @Test fun preparationFailureIsUnsentAndAWriteInFlightKeepsItsActualReceipt() {
        val access = TestClipboard(null)
        access.writeUnavailable = true
        val unsent = performClipboard("clipboard.clear", access)
        assertEquals(Outcome.NOT_SENT, unsent.getString("result"))
        assertFalse(unsent.getJSONObject("data").getJSONObject("write").getBoolean("attempted"))
        access.writeUnavailable = false
        val run = clipboardRun("clipboard.clear")
        var early: JSONObject? = null
        access.writing = { early = run.response(expired = true) }
        ClipboardOperations(run, access, {}, { run.begin(it) }).execute { 0 }
        val response = requireNotNull(early)
        assertEquals(Outcome.UNKNOWN, response.getString("result"))
        assertTrue(response.getJSONObject("data").getJSONObject("write").getBoolean("attempted"))
        assertFalse(response.getJSONObject("data").getJSONObject("write").getBoolean("callReturned"))
        assertFalse(response.getJSONObject("data").has("snapshotError"))
        assertFalse(access.calls.contains("read"))
    }

    @Test fun completeTextInsideTheReplyBudgetIsDeliveredWithoutPhantomFieldErrors() {
        val text = "a".repeat(180000)
        val result = performClipboard("clipboard.get", TestClipboard(plainClipboard(text)))
        val clip = result.getJSONObject("data").getJSONObject("clipboard")
        assertEquals(Outcome.DONE, result.getString("result"))
        assertTrue(clip.getBoolean("complete"))
        assertEquals(text, clip.getJSONArray("items").getJSONObject(0).getString("text"))
        assertTrue(encodeWorkerResult(result).toByteArray().size <= Limits.REPLY_JSON_BYTES)
    }

    @Test fun oversizedFieldsAndTheRemainingItemRangeAreExplicitAndBounded() {
        val large = "中😀\u0000/\"".repeat(40000)
        val clip = TestClip(null, listOf("text/plain"), listOf(mapOf("text" to large)), count = Int.MAX_VALUE)
        val result = performClipboard("clipboard.get", TestClipboard(clip))
        assertEquals(Outcome.FAILED, result.getString("result"))
        val value = result.getJSONObject("data").getJSONObject("clipboard")
        assertFalse(value.getBoolean("complete"))
        assertEquals(Int.MAX_VALUE, value.getInt("itemCount"))
        val first = value.getJSONArray("items").getJSONObject(0)
        assertFalse(first.has("text"))
        assertEquals(large.length, first.getJSONArray("omissions").getJSONObject(0).getInt("length"))
        assertTrue(value.getJSONArray("omissions").getJSONObject(0).getInt("count") > 0)
        assertTrue(encodeWorkerResult(result).toByteArray().size <= Limits.REPLY_JSON_BYTES)
    }

    @Test fun readExceptionIsNotEmptyAndUnsupportedArgumentsAreRejected() {
        val access = TestClipboard(null)
        access.readFailure = true
        val result = performClipboard("clipboard.get", access)
        assertEquals(Outcome.FAILED, result.getString("result"))
        assertTrue(result.getJSONObject("data").getJSONObject("read").isNull("returnedClip"))
        assertEquals(0, access.samples)
        for (command in ClipboardMethods.commands) {
            val args = json("ref" to "r1", "value" to "text")
            try {
                ClipboardMethods.validate(command, args)
                throw AssertionError("Clipboard requests must not accept REF/scope fields")
            } catch (error: Rejected) {
                assertEquals("arguments", error.code)
            }
        }
    }
}

internal class TestClipboard(
    var clip: ClipboardClip?,
) : ClipboardAccess {
    var allowed = false
    var sampleFailure = false
    var samples = 0
    var readUnavailable = false
    var writeUnavailable = false
    var readFailure = false
    var written: String? = null
    var writing: () -> Unit = {}
    val calls = mutableListOf<String>()

    override fun prepareRead(): () -> ClipboardClip? {
        if (readUnavailable) throw Rejected("missing", "Reader method unavailable")
        return {
            calls.add("read")
            if (readFailure) throw Rejected("read", "Read failed")
            clip
        }
    }

    override fun prepareWrite(
        command: String,
        value: String?,
    ): () -> Unit {
        if (writeUnavailable) throw Rejected("missing", "Writer method unavailable")
        return {
            calls.add("write")
            written = value
            writing()
        }
    }

    override fun emptyBasis(current: () -> Unit): JSONObject {
        current()
        calls.add("admission")
        samples++
        if (sampleFailure) throw Rejected("missing", "Synchronous admission unavailable")
        return json(
            "accepted" to allowed,
            "callerUid" to 2000,
            "packageName" to "com.android.shell",
            "userId" to 0,
            "clipboardDeviceId" to 0,
            "backgroundReadGranted" to true,
            "keyguardShowing" to false,
            "deviceLocked" to false,
            "sampleMs" to 100L,
            "noteStartedMs" to 101L,
            "noteReturnedMs" to 102L,
            "readMode" to if (allowed) 0 else 1,
        )
    }
}

internal class TestClip(
    private val label: String?,
    private val mimes: List<String>,
    private val items: List<Map<String, String?>>,
    private val count: Int = items.size,
) : ClipboardClip {
    override val itemCount = count
    override val mimeTypeCount = mimes.size

    override fun label(): String? = label

    override fun mimeType(index: Int): String = mimes[index]

    override fun field(
        index: Int,
        name: String,
    ): String? = items.getOrNull(index)?.get(name)
}

internal fun plainClipboard(value: String): ClipboardClip = TestClip(null, listOf("text/plain"), listOf(mapOf("text" to value)))

internal fun htmlClipboard(): ClipboardClip =
    TestClip(
        "example",
        listOf("text/html", "text/plain"),
        listOf(
            mapOf(
                "text" to "first",
                "htmlText" to "<b>first</b>",
            ),
            mapOf(
                "text" to "second",
                "uri" to "content://example/item",
                "intent" to "intent:#Intent;action=example;end",
            ),
        ),
    )

internal fun clipboardRun(
    command: String,
    value: String? = null,
): UiRun =
    UiRun(
        command,
        Lease(1, SessionOwner("pair", "test", "Pair"), 0, 5000),
        if (value ==
            null
        ) {
            JSONObject()
        } else {
            json("value" to value)
        },
        UiBudget(5000) { 0 },
    )

internal fun performClipboard(
    command: String,
    access: ClipboardAccess,
    value: String? = null,
): JSONObject {
    val run = clipboardRun(command, value)
    ClipboardOperations(run, access, {}, { run.begin(it) }).execute { 0 }
    return run.response()
}

internal fun clipboardContractSamples(): JSONArray {
    val samples = JSONArray()

    fun sample(
        name: String,
        command: String,
        access: ClipboardAccess,
        text: String? = null,
    ) {
        val response = performClipboard(command, access, text)
        for (field in listOf("read", "readback")) {
            response.getJSONObject("data").optJSONObject(field)?.apply {
                put("startedMs", 100L)
                put("returnedMs", 101L)
            }
        }
        val args = json("timeoutMs" to 5000)
        if (text != null) args.put("value", text)
        samples.put(json("name" to name, "request" to json("command" to command, "args" to args), "response" to response))
    }
    sample("structured", "clipboard.get", TestClipboard(htmlClipboard()))
    sample("empty-admitted", "clipboard.get", TestClipboard(null).apply { allowed = true })
    sample("empty-unknown", "clipboard.get", TestClipboard(null))
    sample("set-matches", "clipboard.set", TestClipboard(plainClipboard("text")), "text")
    sample("clear-unknown", "clipboard.clear", TestClipboard(null))
    return samples
}
