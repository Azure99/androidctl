package com.rainng.androidctl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class NotificationReadTest {
    @Test fun onlyReadMethodsAreAvailableAndGetRequiresAnExactNonemptyKey() {
        assertEquals(setOf("notifications.list", "notifications.get"), NotificationMethods.commands)
        assertTrue(RpcMethods.UI_READ_ONLY.containsAll(NotificationMethods.commands))
        for (command in NotificationMethods.commands) assertFalse(RpcMethods.publishesObservation(command, JSONObject()))
        for (command in listOf("notifications.open", "notifications.action", "notifications.reply", "notifications.dismiss")) {
            assertFalse(command in RpcMethods.UI_COMMANDS)
        }
        NotificationMethods.validate("notifications.list", JSONObject())
        NotificationMethods.validate("notifications.get", json("key" to "exact/key"))
        for (args in listOf(JSONObject(), json("key" to null), json("key" to ""), json("key" to 1))) {
            assertThrows(Rejected::class.java) { NotificationMethods.validate("notifications.get", args) }
        }
    }

    @Test fun oneAccessIsReusedAndOnlyRealLeaseEndsUnregister() {
        val reader = NotificationOperations()
        var prepares = 0
        var registers = 0
        var unregisters = 0
        val access = readAccess({ registers++ }, { emptyList() }, { unregisters++ })

        fun command(): JSONObject {
            val run = run()
            reader.execute(run, {}, { 0 }, {
                prepares++
                access
            }, { read -> readNotifications(run, {}, read) })
            return run.response()
        }
        val first = command()
        val second = command()
        assertEquals(1, prepares)
        assertEquals(1, registers)
        assertEquals(0, unregisters)
        assertTrue(first.getJSONObject("data").has("notificationRegisterMs"))
        assertFalse(second.getJSONObject("data").has("notificationRegisterMs"))
        for (result in listOf(first, second)) {
            assertEquals(Outcome.DONE, result.getString("result"))
            assertFalse(result.getJSONObject("data").has("cleanup"))
            assertFalse(result.getJSONObject("data").has("cleanupError"))
            assertFalse(result.getJSONObject("data").has("notificationCleanupMs"))
        }
        reader.endLease()
        assertEquals(1, unregisters)
        assertFalse(access.possibleRegistered)
        assertEquals(Outcome.DONE, command().getString("result"))
        assertEquals(1, prepares)
        assertEquals(2, registers)
        reader.endLease()
        reader.endLease() // No registration remains, so there is no additional remote call.
        assertEquals(2, unregisters)
    }

    @Test fun preparationAndUserFailuresCreateNoRegistration() {
        val reader = NotificationOperations()
        var prepares = 0
        val local = run()
        reader.execute(local, {}, { 0 }, {
            prepares++
            throw Rejected("prepare", "Local preparation failed")
        }, { _ -> error("No operation") })
        assertEquals("prepare", local.response().getJSONObject("error").getString("code"))
        val otherUser = run()
        reader.execute(otherUser, {}, { 10 }, {
            prepares++
            error("Must not prepare")
        }, { _ -> error("No operation") })
        assertEquals("userScope", otherUser.response().getJSONObject("error").getString("code"))
        assertEquals(1, prepares)
        reader.endLease()
    }

    @Test fun registerFailureRetainsTheSamePossiblyRegisteredObjectForTheNextRead() {
        val reader = NotificationOperations()
        var registers = 0
        var unregisters = 0
        val access =
            readAccess({
                registers++
                throw SecurityException("Registered then failed")
            }, { emptyList() }, { unregisters++ })
        val first = executeRead(reader, access)
        assertEquals(Outcome.NOT_SENT, first.getString("result"))
        assertTrue(access.possibleRegistered)
        assertEquals(0, unregisters)
        assertEquals(Outcome.DONE, executeRead(reader, access).getString("result"))
        assertEquals(1, registers)
        reader.endLease()
        assertEquals(1, unregisters)
    }

    @Test fun currentLeaseAndBudgetAreCheckedBeforeReadAndBeforeRepair() {
        for (afterUnknown in listOf(false, true)) {
            val reader = NotificationOperations()
            var registers = 0
            var reads = 0
            val access =
                readAccess({ registers++ }, {
                    reads++
                    throw unknown()
                }, {})
            val result =
                executeRead(reader, access, current = {
                    if (if (afterUnknown) reads > 0 else registers > 0) throw Rejected("timeout", "Work cutoff reached")
                })
            assertEquals("timeout", result.getJSONObject("error").getString("code"))
            assertEquals(1, registers)
            assertEquals(if (afterUnknown) 1 else 0, reads)
            assertEquals(!afterUnknown, access.possibleRegistered)
        }
    }

    @Test fun onlyTheExactSecurityRejectionRepairsAndASecondUnknownClearsTheBit() {
        val otherErrors =
            listOf(
                SecurityException("Permission denied for notification listener"),
                SecurityException("Disallowed call from unknown media controller: token"),
                IllegalStateException("Disallowed call from unknown notification listener: token"),
            )
        for (error in otherErrors) {
            val reader = NotificationOperations()
            var registers = 0
            var reads = 0
            val access =
                readAccess({ registers++ }, {
                    reads++
                    throw error
                }, {})
            assertEquals(Outcome.NOT_SENT, executeRead(reader, access).getString("result"))
            assertEquals(1, registers)
            assertEquals(1, reads)
            assertTrue(access.possibleRegistered)
        }
        val reader = NotificationOperations()
        var registers = 0
        var reads = 0
        val access =
            readAccess({ registers++ }, {
                reads++
                throw unknown()
            }, {})
        executeRead(reader, access)
        assertEquals(2, registers)
        assertEquals(2, reads)
        assertFalse(access.possibleRegistered)
        assertNull(reader.cleanupFailure)
    }

    @Test fun repairRegisterFailureKeepsThePossibleBitAndDoesNotReadAgain() {
        val reader = NotificationOperations()
        var registers = 0
        var reads = 0
        val access =
            readAccess({
                registers++
                if (registers == 2) error("Register reply unavailable")
            }, {
                reads++
                if (reads == 1) throw unknown()
                emptyList()
            }, {})
        val result = executeRead(reader, access)
        assertTrue(result.getString("reason").contains("Register reply unavailable"))
        assertEquals(2, registers)
        assertEquals(1, reads)
        assertTrue(access.possibleRegistered)
        assertEquals(Outcome.DONE, executeRead(reader, access).getString("result"))
        assertEquals(2, registers)
    }

    @Test fun failedEndIsDiagnosticOnlyAndConfirmedMissingRegistrationClearsIt() {
        val reader = NotificationOperations()
        var readsFail = false
        var unregisters = 0
        val access =
            readAccess({}, {
                if (readsFail) throw unknown()
                emptyList()
            }, {
                unregisters++
                error("Unregister failed" + "x".repeat(10000))
            })
        val primary = executeRead(reader, access)
        val saved = primary.toString()
        reader.endLease()
        assertTrue(requireNotNull(reader.cleanupFailure).contains("Unregister failed"))
        assertTrue(requireNotNull(reader.cleanupFailure).length <= 256)
        assertTrue(access.possibleRegistered)
        assertEquals(saved, primary.toString())
        assertEquals(Outcome.DONE, executeRead(reader, access).getString("result"))
        assertTrue(requireNotNull(reader.cleanupFailure).contains("Unregister failed"))
        readsFail = true
        executeRead(reader, access) // Both unknown reads prove no registration, even after the repair allowance is used.
        assertFalse(access.possibleRegistered)
        assertNull(reader.cleanupFailure)
        reader.endLease()
        assertEquals(1, unregisters)
    }

    @Test fun successfulEndOfTheSameObjectClearsItsPriorDiagnostic() {
        val reader = NotificationOperations()
        var fail = true
        val access = readAccess({}, { emptyList() }, { if (fail) error("Unregister failed") })
        executeRead(reader, access)
        reader.endLease()
        assertTrue(access.possibleRegistered)
        executeRead(reader, access)
        fail = false
        reader.endLease()
        assertFalse(access.possibleRegistered)
        assertNull(reader.cleanupFailure)
    }

    @Test fun readReturningAfterTheWorkCutoffDoesNotProjectOrUnregisterAtCommandEnd() {
        val reader = NotificationOperations()
        val run = run()
        var returned = false
        var projected = false
        var unregisters = 0
        val access =
            readAccess({}, {
                returned = true
                emptyList()
            }, { unregisters++ })
        val current = { if (returned) throw Rejected("timeout", "Request budget exhausted") }
        reader.execute(run, current, { 0 }, { access }, { read ->
            readNotifications(run, current, read) {
                projected = true
                outcome(run.command)
            }
        })
        assertFalse(projected)
        assertEquals(0, unregisters)
        assertEquals("timeout", run.response().getJSONObject("error").getString("code"))
        reader.endLease()
        assertEquals(1, unregisters)
    }

    private fun unknown(): Exception =
        InvocationTargetException(SecurityException("Disallowed call from unknown notification listener: Binder@123"))

    private fun executeRead(
        reader: NotificationOperations,
        access: NotificationAccess,
        current: () -> Unit = {},
    ): JSONObject {
        val run = run()
        reader.execute(run, current, { 0 }, { access }, { read -> readNotifications(run, current, read) })
        return run.response()
    }

    @Test fun getPreservesNullsExactKeysReadableTextAndActionTitles() {
        val source =
            record(
                texts = mapOf("text" to "Body", "bigText" to "Expanded body", "subText" to "Conversation"),
                textLines = listOf("第一行", null, "line\n2"),
                remoteInputHistory = listOf("已发送的回复", "Sent reply"),
            )
        val result = NotificationProjection.read("notifications.get", listOf(source), "exact/key")
        val data = result.getJSONObject("data")
        val item = data.getJSONArray("notifications").getJSONObject(0)
        assertEquals("exact/key", item.getString("key"))
        assertTrue(item.isNull("title"))
        assertEquals(-1, item.getInt("userId"))
        for (field in listOf("text", "bigText", "subText")) assertEquals(source.text(field), item.getString(field))
        assertEquals("第一行", item.getJSONArray("textLines").getString(0))
        assertTrue(item.getJSONArray("textLines").isNull(1))
        assertEquals("line\n2", item.getJSONArray("textLines").getString(2))
        assertEquals("已发送的回复", item.getJSONArray("remoteInputHistory").getString(0))
        assertEquals("Sent reply", item.getJSONArray("remoteInputHistory").getString(1))
        val action = item.getJSONArray("actions").getJSONObject(0)
        assertEquals("Reply", action.getString("title"))
        assertEquals(setOf("title", "partial", "omitted"), action.keys().asSequence().toSet())
        assertFalse(item.has("selection"))
        assertFalse(data.getBoolean("partial"))
        assertEquals(1, data.getInt("supportedCount"))
        val missing = NotificationProjection.read("notifications.get", listOf(record()), "different")
        assertEquals(Outcome.FAILED, missing.getString("result"))
    }

    @Test fun projectionCountsSupportedObjectsAndReportsTextArrayAndIdentityOmissions() {
        val longText = "中😀\"\n\u0000/".repeat(40000)
        val records = listOf(record(user = 10), record(texts = mapOf("text" to longText)), record(key = longText), record(key = "last"))
        val result = NotificationProjection.read("notifications.list", records)
        val data = result.getJSONObject("data")
        assertEquals(3, data.getInt("supportedCount"))
        assertEquals(2, data.getInt("deliveredCount"))
        assertEquals(1, data.getInt("omittedCount"))
        assertTrue(data.getBoolean("partial"))
        val omission =
            data
                .getJSONArray("notifications")
                .getJSONObject(0)
                .getJSONArray("omitted")
                .getJSONObject(0)
        assertEquals("text", omission.getString("field"))
        assertEquals(longText.length, omission.getInt("length"))
        val detail =
            NotificationProjection.read(
                "notifications.get",
                listOf(record(texts = mapOf("text" to longText), textLines = listOf("first", longText, "last"))),
                "exact/key",
            )
        val item =
            detail
                .getJSONObject("data")
                .getJSONArray("notifications")
                .getJSONObject(0)
        assertEquals(1, item.getJSONArray("textLines").length())
        val lineOmission = item.getJSONArray("omitted").getJSONObject(1)
        assertEquals("textLines", lineOmission.getString("field"))
        assertEquals(1, lineOmission.getInt("from"))
        assertEquals(2, lineOmission.getInt("count"))
    }

    @Test fun oversizedActionTitlesUseTheBodyTextBudget() {
        val longText = "\u0000中😀".repeat(50000)
        val detail = NotificationProjection.read("notifications.get", listOf(record(texts = mapOf("text" to longText))), "exact/key")
        val item = detail.getJSONObject("data").getJSONArray("notifications").getJSONObject(0)
        assertFalse(item.has("text"))
        assertFalse(item.has("selection"))
        assertEquals("Reply", item.getJSONArray("actions").getJSONObject(0).getString("title"))
        assertTrue(json("result" to detail).toString().toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val omitted =
            NotificationProjection
                .read("notifications.get", listOf(record(actionTitle = longText)), "exact/key")
                .getJSONObject("data")
                .getJSONArray("notifications")
                .getJSONObject(0)
        assertEquals(1, omitted.getJSONArray("actions").length())
        val action = omitted.getJSONArray("actions").getJSONObject(0)
        assertFalse(action.has("title"))
        assertTrue(action.getBoolean("partial"))
        val titleOmission = action.getJSONArray("omitted").getJSONObject(0)
        assertEquals("title", titleOmission.getString("field"))
        assertEquals(longText.length, titleOmission.getInt("length"))
        assertTrue(omitted.getBoolean("partial"))
    }

    @Test fun finalWrapperCatchAndActualTimingsFitTheJvmSerializer() {
        val records = (0..500).map { record(key = "key$it", texts = mapOf("text" to "中\u0000\"/😀".repeat(1000))) }
        val result = NotificationProjection.read("notifications.list", records)
        assertTrue(result.getJSONObject("data").getBoolean("partial"))
        val error = notificationProblem(Rejected("\u0000".repeat(1000), "\u0000".repeat(10000)))
        val primary = copy(result).put("reason", error.getString("message")).put("error", error)
        val run = run()
        for (field in listOf("notificationRegisterMs", "notificationReadMs")) run.measure(field) {}
        run.remember(primary)
        val response = run.response(expired = true)
        val encoded = json("result" to response).toString()
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        assertEquals(encoded, encodeWorkerResult(response))
        val tooLarge =
            NotificationProjection.read(
                "notifications.get",
                listOf(record(key = "x".repeat(Limits.REPLY_JSON_BYTES))),
                "x".repeat(Limits.REPLY_JSON_BYTES),
            )
        assertEquals(Outcome.FAILED, tooLarge.getString("result"))
    }

    private fun readAccess(
        register: () -> Unit,
        read: (Array<String>?) -> List<android.service.notification.StatusBarNotification>,
        unregister: () -> Unit,
    ): NotificationAccess = NotificationAccess(register, read, unregister)

    private fun run(): UiRun =
        UiRun(
            "notifications.list",
            Lease(1, SessionOwner("pair", "test", "Pair"), 0, 5000),
            JSONObject(),
            UiBudget(5000) {
                0
            },
        )

    private fun record(
        key: String = "exact/key",
        user: Int = -1,
        texts: Map<String, String?> = emptyMap(),
        textLines: List<String?>? = null,
        remoteInputHistory: List<String?>? = null,
        actionTitle: String? = "Reply",
    ): NotificationRecord =
        object : NotificationRecord {
            override val key = key
            override val userId = user
            override val actionCount = 1

            override fun identity(): JSONObject =
                json(
                    "key" to key,
                    "postTime" to 1234L,
                    "package" to "example.notify",
                    "uid" to 10123,
                    "userId" to user,
                    "tag" to null,
                    "isGroupSummary" to false,
                )

            override fun text(field: String): String? = texts[field]

            override fun lines(field: String): List<String?>? = if (field == "textLines") textLines else remoteInputHistory

            override fun actionTitle(index: Int): String? = actionTitle
        }
}
