package com.rainng.androidctl

import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerGestureTest {
    @Test fun aFirstKnownRefusalKeepsTheCachedSampleAndItsAttemptWithoutPostActionFacts() {
        val receipt = InputReceipt(error = json("message" to "local rejection"))
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)), "tap")
        val backend =
            UiBackend(
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                },
                fixture.sessions,
                "worker",
            )
        val previous = sampledTree(7)
        backend.snapshots.install(SnapshotAssembly(previous, emptyMap()), null)
        val resource = fixture.sessions.reserve(fixture.run.lease, ResourceKind.UI, changing = true)
        val result =
            fixture.execute(dispatch = { pending ->
                backend.beginDispatch(fixture.run, pending)
                assertEquals(7L, fixture.run.beforeSequence)
                val inFlight = fixture.run.failure(IllegalStateException("No receipt yet"))
                assertEquals(Outcome.UNKNOWN, inFlight.getString("result"))
                assertTrue(fixture.run.mayHaveDispatched(inFlight))
                assertFalse(fixture.sessions.ownsIdleUi(fixture.run.lease.owner))
                assertEquals(
                    "busy",
                    assertThrows(Rejected::class.java) {
                        fixture.sessions.acquireUi(fixture.run.lease.owner, true)
                    }.code,
                )
            }) { receipt }
        assertFalse(fixture.run.mayHaveDispatched(result))
        UiPublication(backend, fixture.sessions, VisualInput(backend)).finish(fixture.run, result, null)
        val response = fixture.run.response()
        val data = response.getJSONObject("data")
        assertEquals(Outcome.NOT_SENT, response.getString("result"))
        assertTrue(data.getBoolean("dispatchStarted"))
        assertEquals(0, data.getJSONObject("gesture").getInt("attempted"))
        assertEquals(1, fixture.events.size)
        assertEquals(0, data.getInt("samples"))
        assertTrue(data.getBoolean("snapshotCached"))
        assertTrue(data.getBoolean("snapshotBeforeAction"))
        assertEquals(7, data.getInt("snapshotSequence"))
        assertFalse(data.has("settle"))
        assertFalse(data.has("observedChange"))
        assertFalse(data.has("cancel"))
        fixture.sessions.finished(resource)
        backend.snapshots.close(null)
    }

    @Test fun validatesTheEntireInputAndMapsEveryKeyframeOnce() {
        for (value in listOf(
            "[]",
            "[[[0,1,2]]]",
            "[[[0,1,2],[0,3,4]]]",
            "[[[0,1,2],[1,3,4]],[[2,3,4],[3,4,5]]]",
            "[[[0,1,2],[1,true,4]]]",
        )) {
            assertThrows(Rejected::class.java) { PointerPlan.parse(JSONArray(value)) }
        }
        val plan = PointerPlan.parse(JSONArray("[[[0,1.5,2],[33,9,8],[50,9,8]]]"))
        val mapped = plan.mapped(json("width" to 10, "height" to 10, "sourceWidth" to 30, "sourceHeight" to 20))
        assertEquals(TouchPoint(4.5f, 4f), mapped.tracks.first().point(0))
        assertEquals(TouchPoint(27f, 16f), mapped.tracks.first().point(50))
        assertThrows(Rejected::class.java) { plan.mapped(json("width" to 8, "height" to 10, "sourceWidth" to 30, "sourceHeight" to 20)) }
    }

    @Test fun oversizedTapCoordinatesOfferAnOrdinaryDeliveredImagePair() {
        val error = assertThrows(Rejected::class.java) { PointerPlan.request("tap", json("point" to JSONArray(listOf(1e39, 1)))) }
        assertEquals("arguments", error.code)
        assertEquals("point", error.argument)
        assertTrue(error.message.contains("10 20"))
        val plan = PointerPlan.request("tap", json("point" to JSONArray(listOf(10, 20))))
        assertEquals(TouchPoint(10f, 20f), plan.tracks.single().point(0))
    }

    @Test fun holdsAndTurnsAtNonGridTimesAndKeepsPointerIdsSeparateFromIndices() {
        val fixture = PointerFixture(PointerPlan.parse(JSONArray("[[[0,0,0],[33,0,0],[65,32,0]],[[33,10,10],[97,20,20]]]")))
        assertEquals(Outcome.DONE, fixture.execute().getString("result"))
        assertTrue(fixture.events.filter { it.eventTime <= 33 }.all { it.points.first() == TouchPoint(0f, 0f) })
        val joining = fixture.events.single { it.step.action == PointerPlan.POINTER_DOWN }
        assertEquals(1, joining.step.actionIndex)
        val leaving = fixture.events.single { it.step.action == PointerPlan.POINTER_UP }
        assertEquals(listOf(0, 1), leaving.step.ids)
        assertEquals(0, leaving.step.actionIndex)
        assertEquals(
            listOf(1),
            fixture.events
                .last()
                .step.ids,
        )
        assertEquals(
            0,
            fixture.events
                .last()
                .step.actionIndex,
        )
        assertTrue(fixture.events.all { it.downTime == 0L })
        assertTrue(fixture.events.filter { it.step.action == PointerPlan.MOVE }.all { it.mode == InputSender.ASYNC })
    }

    @Test fun simultaneousLifecycleAndReplacementKeepOneContinuousStream() {
        for (input in listOf("[[[0,0,0],[64,1,1]],[[0,2,2],[64,3,3]]]", "[[[0,0,0],[32,1,1]],[[32,2,2],[64,3,3]]]")) {
            val fixture = PointerFixture(PointerPlan.parse(JSONArray(input)))
            fixture.execute()
            assertEquals(listOf(0, 5, 6, 1), fixture.events.filter { it.step.action != PointerPlan.MOVE }.map { it.step.action })
        }
    }

    @Test fun unknownPointerDownAndUpKeepBothPointersForCancel() {
        val plan = PointerPlan.parse(JSONArray("[[[0,0,0],[64,10,10]],[[16,1,1],[48,9,9]]]"))
        for (action in listOf(PointerPlan.POINTER_DOWN, PointerPlan.POINTER_UP)) {
            val fixture = PointerFixture(plan)
            val result = fixture.execute { frame -> InputReceipt(attempted = true, returned = frame.step.action != action) }
            assertEquals(Outcome.UNKNOWN, result.getString("result"))
            assertTrue(fixture.run.mayHaveDispatched(result))
            assertEquals(
                listOf(0, 1),
                fixture.events
                    .last()
                    .step.ids,
            )
            assertEquals(
                PointerPlan.CANCEL,
                fixture.events
                    .last()
                    .step.action,
            )
            assertTrue(result.getJSONObject("data").getJSONObject("cancel").getBoolean("accepted"))
            assertFalse(fixture.events.any { it.step.action == PointerPlan.UP })
        }
    }

    @Test fun knownUnsentSecondPointerKeepsOnlyThePreviousRealPrefixForCancel() {
        val plan = PointerPlan.parse(JSONArray("[[[0,0,0],[64,64,0]],[[32,2,2],[48,10,10]]]"))
        val failure = InputReceipt(error = json("message" to "local reflection rejected"))
        val fixture = PointerFixture(plan)
        val result =
            fixture.execute { frame ->
                if (frame.step.action == PointerPlan.POINTER_DOWN) failure else InputReceipt(attempted = true, returned = true)
            }
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertTrue(fixture.run.mayHaveDispatched(result))
        assertEquals(
            listOf(PointerPlan.DOWN, PointerPlan.MOVE, PointerPlan.POINTER_DOWN, PointerPlan.CANCEL),
            fixture.events.map {
                it.step.action
            },
        )
        val cancel = fixture.events.last()
        assertEquals(listOf(0), cancel.step.ids)
        assertEquals(listOf(TouchPoint(16f, 0f)), cancel.points)
        val progress = result.getJSONObject("data").getJSONObject("gesture")
        assertEquals(listOf(0), progress.getJSONArray("possibleDown").let { ids -> (0 until ids.length()).map(ids::getInt) })
        assertEquals(2, progress.getInt("attempted"))
        assertEquals(2, progress.getInt("returned"))
        assertEquals("[0,1]", progress.getJSONArray("successfulPrefix").toString())
        assertEquals(32, progress.getJSONObject("failure").getInt("offsetMs"))
        assertEquals(16, progress.getJSONObject("lastReturned").getInt("offsetMs"))
    }

    @Test fun localUnsentMovePreservesTheLastActuallyAttemptedCleanupPoint() {
        val fixture = PointerFixture(PointerPlan.parse(JSONArray("[[[0,0,0],[64,64,0]]]")))
        val result =
            fixture.execute { frame ->
                if (frame.step.action == PointerPlan.MOVE) {
                    InputReceipt(error = json("message" to "local reflection rejected"))
                } else {
                    InputReceipt(attempted = true, returned = true)
                }
            }
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(PointerPlan.DOWN, PointerPlan.MOVE, PointerPlan.CANCEL), fixture.events.map { it.step.action })
        assertEquals(
            listOf(0),
            fixture.events
                .last()
                .step.ids,
        )
        assertEquals(listOf(TouchPoint(0f, 0f)), fixture.events.last().points)
        val progress = result.getJSONObject("data").getJSONObject("gesture")
        assertEquals(1, progress.getInt("attempted"))
        assertEquals(1, progress.getInt("returned"))
        assertEquals("[0,0]", progress.getJSONArray("successfulPrefix").toString())
        assertFalse(progress.getJSONObject("failure").getBoolean("attempted"))
    }

    @Test fun unknownMoveKeepsItsAttemptedPointForCleanup() {
        val fixture = PointerFixture(PointerPlan.parse(JSONArray("[[[0,0,0],[64,64,0]]]")))
        val result =
            fixture.execute { frame ->
                if (frame.step.action == PointerPlan.MOVE) {
                    InputReceipt(attempted = true, error = json("message" to "unknown dispatch result"))
                } else {
                    InputReceipt(attempted = true, returned = true)
                }
            }
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals(listOf(TouchPoint(16f, 0f)), fixture.events.last().points)
        assertEquals(2, result.getJSONObject("data").getJSONObject("gesture").getInt("attempted"))
    }

    @Test fun responseFreezesTheInFlightEventAndOnlyCleanupFollows() {
        val fixture = PointerFixture(PointerPlan.parse(JSONArray("[[[0,0,0],[100,10,10]]]")))
        lateinit var response: JSONObject
        var frozen = ""
        fixture.execute { frame ->
            if (frame.step.action == PointerPlan.MOVE) {
                response = fixture.run.response(expired = true)
                assertTrue(fixture.run.mayHaveDispatched(response))
                frozen = response.toString()
            }
            InputReceipt(attempted = true, returned = true)
        }
        assertEquals(frozen, response.toString())
        assertEquals(
            2,
            response
                .getJSONObject("data")
                .getJSONObject("gesture")
                .getJSONObject("inFlight")
                .getInt("number"),
        )
        assertEquals(listOf(0, 2, 3), fixture.events.map { it.step.action })
    }

    @Test fun expiryStopsNormalEventsAndRetainsCleanupFailureSeparately() {
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)))
        val result =
            fixture.execute { frame ->
                fixture.time = 100000
                InputReceipt(attempted = true, returned = frame.step.action != PointerPlan.CANCEL)
            }
        assertEquals(listOf(PointerPlan.DOWN, PointerPlan.CANCEL), fixture.events.map { it.step.action })
        val data = result.getJSONObject("data")
        assertEquals(Outcome.UNKNOWN, result.getString("result"))
        assertEquals("timeout", data.getJSONObject("gesture").getString("stop"))
        assertFalse(data.getJSONObject("cancel").getBoolean("accepted"))
        assertEquals(1, data.getJSONObject("gesture").getInt("attempted"))
    }

    @Test fun firstLocalRejectionDoesNotCountAnAttemptOrInventCleanup() {
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)))
        val result = fixture.execute { InputReceipt(error = json("message" to "local reflection access rejected")) }
        assertEquals(Outcome.NOT_SENT, result.getString("result"))
        assertEquals(0, result.getJSONObject("data").getJSONObject("gesture").getInt("attempted"))
        assertFalse(result.getJSONObject("data").has("cancel"))
        assertFalse(fixture.run.mayHaveDispatched(result))
    }

    @Test fun finalConfirmedUpMayReturnAfterTheWorkCutoffWithoutBeingRewritten() {
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)))
        val result =
            fixture.execute { frame ->
                if (frame.step.action == PointerPlan.UP) fixture.time = 100000
                InputReceipt(attempted = true, returned = true)
            }
        assertEquals(Outcome.DONE, result.getString("result"))
        assertEquals(listOf(PointerPlan.DOWN, PointerPlan.UP), fixture.events.map { it.step.action })
    }

    @Test fun preparationCostMustLeaveTheWholeDurationBeforeTheFirstCall() {
        val fixture = PointerFixture(PointerPlan.tap(TouchPoint(1f, 2f)))
        var calls = 0
        val result =
            PointerGesture(fixture.run, fixture.target, fixture.plan, {
                fixture.time = fixture.run.budget.deadline - 10
                object : PreparedPointer {
                    override fun send(): InputReceipt {
                        calls++
                        return InputReceipt(attempted = true, returned = true)
                    }

                    override fun close() = Unit
                }
            }, { fixture.run.begin(it) }, { fixture.time }, { fixture.time += it }).perform()
        assertEquals(0, calls)
        assertEquals(Outcome.NOT_SENT, result.getString("result"))
        assertEquals("duration", result.getJSONObject("data").getJSONObject("gesture").getString("stop"))
        assertTrue(fixture.run.dispatchStarted)
        assertFalse(fixture.run.mayHaveDispatched(result))
    }

    @Test fun realLongPrefixAndCleanupStayBoundedThroughPublicationAndWorkerEncoding() {
        val fixture = PointerFixture(PointerPlan.parse(JSONArray("[[[0,0,0],[60000,1000,1000]]]")))
        fixture.run.select("timeline")
        val primary =
            fixture.execute { frame ->
                if (fixture.events.size == 2) fixture.time += 80
                InputReceipt(attempted = true, returned = frame.step.action == PointerPlan.CANCEL || fixture.events.size < 3000)
            }
        val backend =
            UiBackend(
                object : ContextWrapper(null) {
                    override fun getPackageName(): String = "androidctl"
                },
                fixture.sessions,
                "worker",
            )
        val assembled = backend.snapshots.assemble(collectedTree(listOf(node("e1", "Current"))))
        backend.snapshots.install(assembled, null)
        fixture.run.observation = assembled.tree
        UiPublication(backend, fixture.sessions, VisualInput(backend)).finish(fixture.run, primary, null)
        val encoded = encodeWorkerResult(fixture.run.response())
        println("Pointer envelope UTF-8 bytes=${encoded.toByteArray().size}; attempted=3000; successfulPrefix=[0,2998]")
        assertTrue(encoded.toByteArray().size < Limits.REPLY_JSON_BYTES)
        val data = JSONObject(encoded).getJSONObject("result").getJSONObject("data")
        val progress = data.getJSONObject("gesture")
        assertEquals(3000, progress.getInt("attempted"))
        assertEquals("[0,2998]", progress.getJSONArray("successfulPrefix").toString())
        assertTrue(progress.getInt("skippedMoves") > 0)
        assertEquals(2999, progress.getJSONObject("omitted").getInt("count"))
        assertEquals(0, progress.getJSONObject("omitted").getInt("from"))
        assertEquals(2998, progress.getJSONObject("omitted").getInt("through"))
        assertEquals(3000, progress.getJSONObject("failure").getInt("number"))
        assertTrue(data.has("artifacts"))
        assertTrue(data.has("selected"))
        assertTrue(data.getJSONObject("cancel").getBoolean("accepted"))
        backend.snapshots.close(null)
    }
}
