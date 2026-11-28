package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random
import java.util.zip.InflaterInputStream

class UiDeliveryTest {
    @Test fun anUnavailablePackageSelectionUsesOneCodeAcrossTheReceiptAndArtifacts() {
        val request = Request()
        val observation =
            sampledTree().apply {
                remove("nodes")
                put("selectionScope", json("package" to "another.app"))
                put("scope", JSONArray())
                UiScope.Failure.REQUESTED_SCOPE_MISMATCH.recordInObservation(this)
                getJSONArray("windows").getJSONObject(0).getJSONObject("content").put("packageName", "app")
            }
        val capture = request.delivery.createCapture(request.lease, observation, false, request.budget)
        assertEquals("scopeMismatch", request.read(capture).getString("code"))
        val run = WorkTaskFixture.run("snapshot", json("scope" to observation.getJSONObject("selectionScope")))
        run.recordSample(observation)
        val result = run.failure(UiScope.Failure.REQUESTED_SCOPE_MISMATCH.rejection(observation))
        val data = result.getJSONObject("data")
        UiPublication.attachSnapshotProblem(run, data)
        data.put("artifacts", request.delivery.describe(request.lease, capture))
        run.remember(result)
        val response = run.response()
        assertEquals("scopeMismatch", response.getJSONObject("error").getString("code"))
        assertEquals("scopeMismatch", data.getJSONObject("snapshotProblem").getString("code"))
        assertEquals("scopeMismatch", data.getJSONObject("artifacts").getJSONObject("tree").getString("code"))
        assertEquals("scopeMismatch", observation.getJSONObject("treeProblem").getString("code"))
        assertFalse(decoded(request.read(capture, "windows")).has("selectionFailure"))
    }

    @Test fun aMissingExplicitWindowKeepsTheExistingNotApplicablePublication() {
        val request = Request()
        val observation = absentWindowObservation()
        val capture = request.delivery.createCapture(request.lease, observation, false, request.budget)
        assertEquals("notApplicable", request.read(capture).getString("state"))
        assertEquals("scopeMismatch", observation.getJSONObject("treeProblem").getString("code"))
    }

    @Test fun nodePublicationNotifiesOnlyForAnAvailableTreeIncludingPartialAndCachedPublication() {
        for (kind in listOf("full", "partial", "budget", "absent")) {
            val request = Request()
            val sample = if (kind == "absent") absentWindowObservation() else sampledTree()
            if (kind == "partial") sample.put("partial", true)
            if (kind == "budget") request.now = 4750
            var publications = 0
            val capture = request.delivery.createCapture(request.lease, sample, false, request.budget) { publications++ }
            val available =
                request.delivery
                    .describe(request.lease, capture)
                    .getJSONObject("tree")
                    .getString("state") == "available"
            assertEquals(kind in listOf("full", "partial"), available)
            assertEquals(if (available) 1 else 0, publications)
            if (available) {
                assertEquals(capture, request.delivery.cached(request.lease, sample, request.budget) { publications++ })
                assertEquals(1, publications)
                request.delivery.imageCapture(request.lease, byteArrayOf(1) to json("id" to "image"), request.budget)
                request.delivery.cached(request.lease, sample, request.budget) { publications++ }
                assertEquals(2, publications)
            }
        }
    }

    @Test fun anExpiredBudgetOrEndedLeaseDoesNotNotifyNodePublication() {
        for (endedLease in listOf(false, true)) {
            val request = Request()
            if (endedLease) request.sessions.releaseLocal(request.lease.id) else request.now = 5000
            var published = false
            assertThrows(Rejected::class.java) {
                request.delivery.createCapture(request.lease, sampledTree(), false, request.budget) { published = true }
            }
            assertFalse(published)
        }
    }

    @Test fun completeImagePublicationNotifiesOnlyAfterAvailableAdmissionOnBothPaths() {
        for ((attached, accepted) in listOf(false to false, false to true, true to false, true to true)) {
            val request = Request()
            val capture = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
            val bytes = byteArrayOf(1)
            val meta = json("id" to "i1")
            var installed = false
            request.now = if (accepted) 0 else 4750
            if (attached) {
                val publish = {
                    request.delivery.image(request.lease, capture, bytes, meta, request.budget) { installed = true }
                }
                if (accepted) publish() else assertThrows(Rejected::class.java) { publish() }
            } else {
                request.delivery.screenshotCapture(
                    request.lease,
                    json("treeRequested" to false, "windowsRequested" to false),
                    bytes to meta,
                    null,
                    request.budget,
                ) { installed = true }
            }
            assertEquals(accepted, installed)
        }
    }

    @Test fun anImageForAReplacedCaptureDoesNotInstallCompleteImageMetadata() {
        val request = Request()
        val old = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
        request.delivery.createCapture(request.lease, sampledTree(2), false, request.budget)
        var installed = false
        request.delivery.image(request.lease, old, byteArrayOf(1), json("id" to "i1"), request.budget) { installed = true }
        assertFalse(installed)
    }

    @Test fun partialCollectionProblemsSurviveAttachmentEncodingAndReading() {
        val request = Request()
        val issue = json("code" to "collectionProtocol", "message" to "Unexpected callback layout")
        val sample = sampledTree(nodes = listOf(node("prefix", "Read prefix"))).put("partial", true)
        val root = sample.getJSONArray("scope").getJSONObject(0)
        root.put("state", "partial").put("problem", issue)
        sample.put("missing", JSONArray(listOf(json("ref" to "prefix", "reason" to "collectionProtocol", "problem" to issue))))
        val capture = request.delivery.createCapture(request.lease, sample, false, request.budget)
        val retained = decoded(request.read(capture))
        assertTrue(retained.getBoolean("partial"))
        assertEquals("Read prefix", retained.getJSONArray("nodes").getJSONObject(0).getString("text"))
        val gap = retained.getJSONArray("missing").getJSONObject(0)
        assertEquals(issue.toString(), gap.getJSONObject("problem").toString())
        val retainedRoot = retained.getJSONArray("scope").getJSONObject(0)
        assertEquals(issue.toString(), retainedRoot.getJSONObject("problem").toString())
    }

    @Test fun anObservationCutoffKeepsThePartialPrefixAndItsSourceInTheDeliveredAttachments() {
        val request = Request()
        request.budget.beginSample(4500)
        request.now = 700
        val cutoff = request.budget.sampleDeadline(1500)
        val sample = sampledTree(nodes = listOf(node("prefix", "Read prefix"))).put("partial", true)
        sample.put("collectionCutoff", cutoff.source).put("missing", JSONArray(listOf(json("reason" to "collectionLimit"))))
        sample.getJSONArray("scope").getJSONObject(0).put("state", "partial")
        val capture = request.delivery.createCapture(request.lease, sample, false, request.budget)
        val tree = decoded(request.read(capture))
        val windows = decoded(request.read(capture, "windows"))
        assertEquals("observation", tree.getString("collectionCutoff"))
        assertTrue(tree.getBoolean("partial"))
        assertEquals("Read prefix", tree.getJSONArray("nodes").getJSONObject(0).getString("text"))
        assertEquals("collectionLimit", tree.getJSONArray("missing").getJSONObject(0).getString("reason"))
        assertEquals(structure(tree.getJSONObject("source")), structure(windows.getJSONObject("source")))
    }

    @Test fun publishedAttachmentsAndPendingImagesRemainReadableDuringSameLeaseUiWork() {
        val request = Request()
        val capture = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
        val inFlight = request.sessions.reserve(request.lease, ResourceKind.UI, false)
        request.now = 100L
        assertEquals("available", request.read(capture).getString("state"))
        assertEquals("pending", request.read(capture, "image").getString("state"))
        assertEquals(1, request.sessions.localStatus().getInt("ui"))
        assertEquals(100L, request.lease.touched)
        request.sessions.finished(inFlight)
        request.sessions.releaseLocal(request.lease.id)
        assertEquals("sessionReleased", assertThrows(Rejected::class.java) { request.read(capture) }.code)
    }

    @Test fun cropReplacesOnlyTheAttachmentCaptureAndKeepsThePublishedTreeBaseline() {
        val request = Request()
        val sample = sampledTree()
        val old = request.delivery.createCapture(request.lease, sample, false, request.budget)
        val meta = json("id" to "r2", "coordinateImageId" to "i1", "kind" to "crop", "mimeType" to "image/png", "at" to 1)
        val crop = request.delivery.imageCapture(request.lease, byteArrayOf(1, 2) to meta, request.budget)
        assertEquals("captureUnavailable", assertThrows(Rejected::class.java) { request.read(old) }.code)
        assertEquals("not requested", request.read(crop).getString("state"))
        assertEquals("not requested", request.read(crop, "windows").getString("state"))
        assertEquals(structure(meta), structure(request.read(crop, "image").getJSONObject("image")))
        assertEquals(old, request.delivery.publishedBaseline(request.lease, sample).getString("capture"))
        assertNotEquals(crop, request.delivery.cached(request.lease, sample, request.budget))
        assertEquals("captureUnavailable", assertThrows(Rejected::class.java) { request.read(crop) }.code)
        val closed = request.sessions.prepareClose(request.owner)
        request.sessions.finished(closed.resource)
        assertEquals(
            "sessionChanged",
            assertThrows(Rejected::class.java) {
                request.delivery.imageCapture(
                    request.lease,
                    byteArrayOf(1) to meta,
                    request.budget,
                )
            }.code,
        )
    }

    private class Request {
        var now = 0L
        val owner = SessionOwner("pair", "task", "host")
        val sessions: Sessions = Sessions({ now }) { delivery.clear() }
        val lease = sessions.openForTest(owner)
        val delivery = UiDelivery(sessions, "worker")
        val budget = UiBudget(5000) { now }

        fun read(
            capture: String,
            kind: String = "tree",
        ): JSONObject =
            delivery
                .read(
                    owner,
                    json("capture" to capture, "kind" to kind, "offset" to 0),
                ).getJSONObject("data")
    }

    @Test fun independentNodeAndDirectoryBodiesHaveTheirOwnHashesAndCachedBytes() {
        val request = Request()
        val sample = sampledTree(nodes = listOf(node("e1", "Original")))
        val capture = request.delivery.cached(request.lease, sample, request.budget)
        val tree = request.read(capture)
        val windows = request.read(capture, "windows")
        assertEquals(structure(NodeEncoding.tree(treePayload(sample))), structure(decoded(tree)))
        assertEquals(structure(windowsPayload(sample)), structure(decoded(windows)))
        assertEquals(listOf(windows.getInt("size"), tree.getInt("size")), request.delivery.sizes(request.lease, 1))
        sample.getJSONArray("nodes").getJSONObject(0).put("text", "Changed caller object")
        assertEquals(capture, request.delivery.cached(request.lease, sample, request.budget))
        assertEquals(structure(tree), structure(request.read(capture)))
        request.delivery.clear()
        assertEquals("captureUnavailable", assertThrows(Rejected::class.java) { request.read(capture) }.code)
        assertNotEquals(capture, request.delivery.cached(request.lease, sample, request.budget))
    }

    @Test fun cachedImageRetainsActualFormatMetadataAndBytes() {
        for (format in ImageFormat.entries) {
            val request = Request()
            val sample = sampledTree()
            val capture = request.delivery.createCapture(request.lease, sample, true, request.budget)
            val (width, height) = format.dimensions(1921, 1079)
            val meta =
                json(
                    "id" to "i1",
                    "format" to format.wire,
                    "mimeType" to format.mimeType,
                    "sourceWidth" to 1921,
                    "sourceHeight" to 1079,
                    "width" to width,
                    "height" to height,
                    "mappingKnown" to false,
                )
            val bytes = byteArrayOf(1, 2, 3)
            request.delivery.image(request.lease, capture, bytes, meta, request.budget)
            assertEquals(
                format.mimeType,
                request.delivery
                    .describe(request.lease, capture)
                    .getJSONObject("image")
                    .getString("mimeType"),
            )
            assertEquals(capture, request.delivery.cached(request.lease, sample, request.budget))
            val received = request.read(capture, "image")
            assertEquals("raw", received.getString("encoding"))
            assertEquals(format.mimeType, received.getString("mimeType"))
            assertEquals(structure(meta), structure(received.getJSONObject("image")))
            assertArrayEquals(bytes, Base64.getDecoder().decode(received.getString("bytes")))
        }
    }

    @Test fun screenshotKeepsThePublishedTreeEvenWhenItsDirectoryCannotBeEncoded() {
        for (directoryFails in listOf(false, true)) {
            val request = Request()
            val root = node("root", "Before")
            UiSemantics.project(listOf(root))
            val sample = sampledTree(nodes = listOf(root)).put("finishedMs", 1000).put("windows", JSONArray(listOf(observedWindow())))
            val treeCapture = request.delivery.createCapture(request.lease, sample, false, request.budget)
            val screenshot = copy(sample).put("treeRequested", false)
            if (directoryFails) screenshot.getJSONArray("windows").getJSONObject(0).put("title", "x".repeat(Limits.TREE_BYTES))
            val imageCapture =
                request.delivery.screenshotCapture(
                    request.lease,
                    screenshot,
                    byteArrayOf(1) to json("id" to "image"),
                    null,
                    request.budget,
                )
            assertEquals("available", request.read(imageCapture, "image").getString("state"))
            assertEquals(if (directoryFails) "unavailable" else "available", request.read(imageCapture, "windows").getString("state"))
            assertEquals(treeCapture, request.delivery.publishedBaseline(request.lease, sample).getString("capture"))
            val wait = UiWait(json("screenChange" to true))
            wait.start(request.delivery, request.lease, sample, computedAtMs = 1500L)
            val changedSample = copy(sample).put("sequence", 2)
            changedSample.getJSONArray("nodes").getJSONObject(0).put("text", "After")
            UiSemantics.project(changedSample.getJSONArray("nodes").objects())
            val change = wait.observe(changedSample, UiBudget(5000) { 1500L })
            assertEquals(Outcome.DONE, change.getString("result"))
            val predicate = change.getJSONObject("data").getJSONObject("predicate")
            assertEquals(treeCapture, predicate.getString("baselineCapture"))
            assertEquals(500L, predicate.getLong("baselineAgeMs"))
            assertEquals(
                "noSnapshot",
                assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, changedSample) }.code,
            )
            request.delivery.clear()
            assertEquals(
                "noSnapshot",
                assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, sample) }.code,
            )
        }
    }

    @Test fun anImageWithoutAPreviouslyPublishedTreeCannotSupplyABaseline() {
        val request = Request()
        request.delivery.imageCapture(request.lease, byteArrayOf(1) to json("id" to "image"), request.budget)
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, sampledTree()) }.code,
        )
    }

    @Test fun sameKindExplicitOpenKeepsTheOriginalCaptureAndImage() {
        val request = Request()
        val sample = sampledTree()
        val capture = request.delivery.createCapture(request.lease, sample, true, request.budget)
        request.delivery.image(request.lease, capture, byteArrayOf(1), json("id" to "i1"), request.budget)
        val reopened = request.sessions.openForTest(request.owner, idleMs = 2000)
        assertTrue(reopened === request.lease)
        assertEquals(capture, request.delivery.publishedBaseline(reopened, sample).getString("capture"))
        assertEquals("available", request.read(capture).getString("state"))
        assertEquals("i1", request.read(capture, "image").getJSONObject("image").getString("id"))
    }

    @Test fun aNewLeaseCannotReuseThePreviousLeasesPublishedTree() {
        val request = Request()
        val sample = sampledTree()
        request.delivery.createCapture(request.lease, sample, false, request.budget)
        val close = request.sessions.prepareClose(request.owner)
        request.sessions.finished(close.resource)
        val replacement = request.sessions.openForTest(request.owner)
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(replacement, sample) }.code,
        )
    }

    @Test fun historicalImageIsExcludedOnlyFromTheNextObservationEstimate() {
        val request = Request()
        val sample = sampledTree()
        val capture = request.delivery.createCapture(request.lease, sample, true, request.budget)
        val sizes = request.delivery.sizes(request.lease, 1)
        val bytes = ByteArray(4 * Limits.UI_CHUNK_BYTES)
        request.delivery.image(request.lease, capture, bytes, json("id" to "image"), request.budget)
        assertEquals(sizes, request.delivery.sizes(request.lease, 1))
        val next = UiBudget(5000) { request.now }
        next.reserveDelivery(request.delivery.sizes(request.lease, 1))
        assertEquals(4600L, next.deadline)
        assertEquals(4400L, request.budget.deadline)
        assertEquals(capture, request.delivery.cached(request.lease, sample, next))
        assertEquals(4400L, next.deadline)
    }

    @Test fun readsWithoutALeaseRequireAnExplicitSessionWithoutCreatingOne() {
        val owner = SessionOwner("pair", "task", "host")
        val sessions = Sessions({ 0L }) { }
        val delivery = UiDelivery(sessions, "worker")
        val request = json("capture" to "old", "kind" to "tree", "offset" to 0)
        assertEquals("sessionRequired", assertThrows(Rejected::class.java) { delivery.read(owner, request) }.code)
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals("none", sessions.callerStatus(owner).getString("callerState"))
    }

    @Test fun treeEncodingFailureDoesNotRemoveAssociatedMarksOrTheirSource() {
        val request = Request()
        val nodes =
            (0 until 70).map { index ->
                node("e$index", "Target $index")
                    .put("stateDescription", "y".repeat(Limits.TEXT_BYTES))
                    .put("tooltipText", "x".repeat(Limits.TEXT_BYTES))
                    .put("clickable", index == 0)
            }
        UiSemantics.project(nodes)
        val observation = sampledTree(7, nodes)
        UiRefs(1).replace(observation)
        val capture = request.delivery.createCapture(request.lease, observation, true, request.budget)
        assertEquals("treeByteLimit", request.read(capture).getString("code"))
        val marks = ImageMarks.from(observation, 100, 100, 100, 100)
        val meta = json("id" to "i1", "mimeType" to "image/jpeg", "marks" to marks.metadata())
        request.delivery.image(request.lease, capture, byteArrayOf(1), meta, request.budget)
        val delivered = request.read(capture, "image").getJSONObject("image").getJSONObject("marks")
        assertEquals(1, delivered.getInt("count"))
        assertEquals(structure(observationSource(observation)), structure(delivered.getJSONObject("source")))
        assertEquals("treeByteLimit", request.read(capture).getString("code"))
    }

    @Test fun protectedObservationPublishesDirectoryWithoutACompleteEmptyTreeOrBaseline() {
        val request = Request()
        request.delivery.createCapture(request.lease, sampledTree(), false, request.budget)
        val protected =
            sampledTree(2).apply {
                remove("nodes")
                put("treeProblem", json("code" to "protected", "message" to "Management UI"))
                getJSONArray("scope").getJSONObject(0).put("state", "protected")
                getJSONArray("windows").getJSONObject(0).getJSONObject("content").put("state", "protected")
            }
        val capture = request.delivery.createCapture(request.lease, protected, false, request.budget)
        assertEquals("available", request.read(capture, "windows").getString("state"))
        assertEquals("protected", request.read(capture).getString("code"))
        assertFalse(request.read(capture).has("bytes"))
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) {
                request.delivery.publishedBaseline(request.lease, protected)
            }.code,
        )
    }

    @Test fun screenshotKeepsImageWhenDirectoryEncodingFailsAndCannotBecomeBaseline() {
        val request = Request()
        val observation =
            sampledTree().put("treeRequested", false).apply {
                getJSONArray("windows").getJSONObject(0).put("title", "x".repeat(Limits.TREE_BYTES))
            }
        val meta = json("id" to "i1", "connection" to 7, "target" to json("displayId" to 0), "mappingKnown" to false)
        val capture = request.delivery.screenshotCapture(request.lease, observation, byteArrayOf(1, 2) to meta, null, request.budget)
        assertArrayEquals(byteArrayOf(1, 2), Base64.getDecoder().decode(request.read(capture, "image").getString("bytes")))
        assertEquals(structure(meta), structure(request.read(capture, "image").getJSONObject("image")))
        assertEquals("treeByteLimit", request.read(capture, "windows").getString("code"))
        assertEquals("not requested", request.read(capture).getString("state"))
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) {
                request.delivery.publishedBaseline(request.lease, observation)
            }.code,
        )
    }

    @Test fun oversizedDirectoryDoesNotLoseTreeAndOversizedTreeDoesNotLoseDirectory() {
        val request = Request()
        val observation = sampledTree().apply { getJSONArray("windows").getJSONObject(0).put("title", "x".repeat(Limits.TREE_BYTES)) }
        var capture = request.delivery.createCapture(request.lease, observation, false, request.budget)
        assertEquals("available", request.read(capture).getString("state"))
        assertEquals("treeByteLimit", request.read(capture, "windows").getString("code"))
        val oversizedTree = sampledTree(2, listOf(node("e1", "x".repeat(Limits.TREE_BYTES))))
        capture = request.delivery.createCapture(request.lease, oversizedTree, false, request.budget)
        assertEquals("treeByteLimit", request.read(capture).getString("code"))
        assertEquals("available", request.read(capture, "windows").getString("state"))
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) {
                request.delivery.publishedBaseline(request.lease, oversizedTree)
            }.code,
        )
    }

    @Test fun legalTextFieldsCanPublishATreeLargerThanThePreviousFourMiBLimit() {
        val request = Request()
        val nodes =
            (0 until 80).map { index ->
                node("e$index", "Item $index")
                    .put("sourceId", index.toString())
                    .put("stateDescription", "x".repeat(Limits.TEXT_BYTES))
            }
        val sample = sampledTree(nodes = nodes)
        val capture = request.delivery.createCapture(request.lease, sample, false, request.budget)
        val tree = request.read(capture)
        assertEquals("available", tree.getString("state"))
        assertTrue(tree.getInt("decodedSize") > 4 * 1024 * 1024)
        assertTrue(tree.getInt("decodedSize") <= Limits.TREE_BYTES)
        assertEquals(80, decoded(tree).getJSONArray("nodes").length())
        assertEquals("available", request.read(capture, "windows").getString("state"))
    }

    @Test fun publishedBaselineIsCurrentCompleteTreeWithoutReadAcknowledgement() {
        val request = Request()
        val sample = sampledTree()
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, sample) }.code,
        )
        val capture = request.delivery.createCapture(request.lease, sample, false, request.budget)
        val baseline = request.delivery.publishedBaseline(request.lease, sample)
        assertEquals(capture, baseline.getString("capture"))
        assertEquals(UiSnapshot.contentSignature(sample), baseline.getString("contentSignature"))
        assertFalse(baseline.has("nodes"))
        sample.getJSONArray("scope").getJSONObject(0).put("window", 2)
        assertEquals(1, baseline.getJSONArray("scope").getJSONObject(0).getInt("window"))
        val partial = sampledTree(2).put("partial", true)
        request.delivery.createCapture(request.lease, partial, false, request.budget)
        assertEquals(
            "partialBaseline",
            assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, partial) }.code,
        )
        assertEquals(
            "noSnapshot",
            assertThrows(Rejected::class.java) { request.delivery.publishedBaseline(request.lease, sample) }.code,
        )
    }

    @Test fun warmFinalizationUsesReservedTimeAndCountsSeparateBlobBlocks() {
        val request = Request()
        request.delivery.createCapture(request.lease, sampledTree(), false, request.budget)
        assertEquals(4600L, request.budget.deadline)
        request.now = 4590L
        val sample = sampledTree(2)
        val capture = request.delivery.createCapture(request.lease, sample, false, request.budget)
        assertEquals("available", request.read(capture).getString("state"))
        assertEquals(capture, request.delivery.publishedBaseline(request.lease, sample).getString("capture"))
        request.now = 4650L
        val later = request.delivery.createCapture(request.lease, sampledTree(3), false, request.budget)
        assertEquals("available", request.read(later).getString("state"))
        assertEquals("timeout", request.read(later, "windows").getString("code"))
    }

    @Test fun actualLargeTreeReserveCannotBorrowTheEarlierSmallCaptureReserve() {
        val request = Request()
        request.delivery.createCapture(request.lease, sampledTree(), false, request.budget)
        val noise = ByteArray(4 * Limits.UI_CHUNK_BYTES).also { Random(17).nextBytes(it) }
        val large = sampledTree(2, listOf(node("e1", Base64.getEncoder().encodeToString(noise))))
        request.now = 4650L
        val capture = request.delivery.createCapture(request.lease, large, false, request.budget)
        assertEquals("timeout", request.read(capture).getString("code"))
        assertEquals("available", request.read(capture, "windows").getString("state"))
    }

    @Test fun pendingImageFailureKeepsPublishedNodeBytesAndItsOwnReason() {
        val request = Request()
        val capture = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
        val tree = request.read(capture)
        assertEquals("pending", request.read(capture, "image").getString("state"))
        request.delivery.image(request.lease, capture, byteArrayOf(1), json("id" to "i1"), request.budget)
        assertEquals("AQ==", request.read(capture, "image").getString("bytes"))
        request.delivery.imageFailed(request.lease, capture, json("code" to "image", "message" to "PNG encoding failed"), request.budget)
        val image = request.read(capture, "image")
        assertEquals("unavailable", image.getString("state"))
        assertEquals("PNG encoding failed", image.getJSONObject("problem").getString("message"))
        assertFalse(image.has("bytes"))
        assertEquals(structure(tree), structure(request.read(capture)))
    }

    @Test fun unavailableArtifactDescriptorsKeepArgumentAndSubject() {
        for (error in listOf(
            Rejected("arguments", "Invalid region", argument = "region"),
            Rejected("stale", "Take a new screenshot", subject = "image"),
        )) {
            val request = Request()
            val capture = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
            request.delivery.imageFailed(request.lease, capture, problem(error), request.budget)
            val descriptor = request.delivery.describe(request.lease, capture).getJSONObject("image")
            assertEquals("unavailable", descriptor.getString("state"))
            assertEquals(error.code, descriptor.getString("code"))
            assertEquals(error.argument.orEmpty(), descriptor.text("argument"))
            assertEquals(error.subject.orEmpty(), descriptor.text("subject"))
            assertEquals(structure(problem(error)), structure(request.read(capture, "image").getJSONObject("problem")))
        }
    }

    @Test fun fullUiChunkFitsWorkerAndNetworkEnvelopes() {
        val request = Request()
        val bytes = ByteArray(Limits.UI_CHUNK_BYTES + 1) { 0xff.toByte() }
        val capture = request.delivery.createCapture(request.lease, sampledTree(), true, request.budget)
        val meta =
            json(
                "id" to "i1",
                "width" to 1,
                "height" to 1,
                "at" to 0,
                "finishedMs" to 1,
                "connection" to 1,
                "target" to json("displayId" to 0),
                "mappingKnown" to false,
                "mappingError" to "Synthetic transport sample",
                "shape" to null,
            )
        request.delivery.image(request.lease, capture, bytes, meta, request.budget)
        val response =
            request.delivery.read(
                request.owner,
                json(
                    "capture" to capture,
                    "kind" to "image",
                    "offset" to 0,
                ),
            )
        val encoded = encodeWorkerResult(response)
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val received = decodeWorkerReply(encoded)
        assertArrayEquals(
            bytes.copyOfRange(0, Limits.UI_CHUNK_BYTES),
            Base64.getDecoder().decode(received.getJSONObject("data").getString("bytes")),
        )
        val network = json("id" to "r".repeat(100), "blockId" to "00000000-0000-0000-0000-000000000000", "result" to received).toString()
        assertTrue(network.toByteArray().size <= Limits.MESSAGE_BYTES)
        val tail =
            request.delivery.read(
                request.owner,
                json(
                    "capture" to capture,
                    "kind" to "image",
                    "offset" to Limits.UI_CHUNK_BYTES,
                ),
            )
        assertArrayEquals(byteArrayOf(0xff.toByte()), Base64.getDecoder().decode(tail.getJSONObject("data").getString("bytes")))
    }

    @Test fun oldCaptureLeaseAndExpiredOwnershipCannotOverwriteOrReadCurrentCapture() {
        val request = Request()
        val first = request.delivery.createCapture(request.lease, sampledTree(), false, request.budget)
        val sample = sampledTree(2)
        val second = request.delivery.createCapture(request.lease, sample, false, request.budget)
        request.delivery.imageFailed(request.lease, first, json("code" to "late"), request.budget)
        assertEquals("captureUnavailable", assertThrows(Rejected::class.java) { request.read(first) }.code)
        assertEquals(second, request.delivery.cached(request.lease, sample, request.budget))
        assertNull(request.delivery.sizes(request.lease, 1))
        request.now += Sessions.DEFAULT_IDLE_MS
        assertEquals("sessionRequired", assertThrows(Rejected::class.java) { request.read(second) }.code)
        assertTrue(request.sessions.localStatus().isNull("leaseId"))
        assertEquals("expired", request.sessions.callerStatus(request.owner).getString("callerState"))
        assertEquals(
            "sessionChanged",
            assertThrows(Rejected::class.java) {
                request.delivery.imageFailed(
                    request.lease,
                    second,
                    json(
                        "code" to "late",
                    ),
                    request.budget,
                )
            }.code,
        )
    }

    @Test fun sampleEventsFreezeOnlyAfterTheActualImageAndSurviveIndependentImages() {
        for (imageSucceeds in listOf(true, false)) {
            val request = Request()
            val sample = sampledTree()
            val first = recent("First", 1)
            val second = recent("Second", 2)
            var capture = request.delivery.createCapture(request.lease, sample, false, request.budget, first)
            assertEquals(structure(JSONObject(first)), structure(decoded(request.read(capture, "windows")).getJSONObject("recentEvents")))
            independentImage(request, sample)
            capture = request.delivery.cached(request.lease, sample, request.budget)
            assertEquals(structure(JSONObject(first)), structure(decoded(request.read(capture, "windows")).getJSONObject("recentEvents")))

            capture = request.delivery.createCapture(request.lease, sample, true, request.budget, second)
            assertFalse(decoded(request.read(capture, "windows")).has("recentEvents"))
            if (imageSucceeds) {
                request.delivery.image(request.lease, capture, byteArrayOf(1), json("id" to "actual"), request.budget)
                assertEquals("available", request.read(capture, "image").getString("state"))
            } else {
                request.delivery.imageFailed(
                    request.lease,
                    capture,
                    json("code" to "image", "message" to "Actual image failure"),
                    request.budget,
                )
                assertEquals("Actual image failure", request.read(capture, "image").getJSONObject("problem").getString("message"))
            }
            val published = decoded(request.read(capture, "windows")).getJSONObject("recentEvents")
            assertEquals(structure(JSONObject(second)), structure(published))
            independentImage(request, sample)
            capture = request.delivery.cached(request.lease, sample, request.budget)
            assertEquals(structure(published), structure(decoded(request.read(capture, "windows")).getJSONObject("recentEvents")))
            request.delivery.clear()
            capture = request.delivery.cached(request.lease, sampledTree(2), request.budget)
            assertFalse(decoded(request.read(capture, "windows")).has("recentEvents"))
        }
    }

    @Test fun actualImageAndDirectoryKeepPriorityWhenOptionalEventsDoNotFit() {
        val request = Request()
        val sample = sampledTree()
        val events = recent("Hint", 1)
        request.delivery.createCapture(request.lease, sample, false, request.budget, events)
        val pending = request.delivery.createCapture(request.lease, sample, true, request.budget, recent("Later", 2))
        // The real image has two blocks in addition to the tree and directory blocks.
        request.now = 4500L
        request.delivery.image(request.lease, pending, ByteArray(Limits.UI_CHUNK_BYTES + 1), json("id" to "large"), request.budget)
        assertEquals("available", request.read(pending, "image").getString("state"))
        assertEquals("available", request.read(pending).getString("state"))
        assertFalse(decoded(request.read(pending, "windows")).has("recentEvents"))
        independentImage(request, sample)
        val cached = request.delivery.cached(request.lease, sample, request.budget)
        assertFalse(decoded(request.read(cached, "windows")).has("recentEvents"))

        val nearLimit = Request()
        val large = sampledTree().also { it.getJSONArray("windows").getJSONObject(0).put("title", "") }
        val titleBytes = Limits.TREE_BYTES - windowsPayload(large).toString().toByteArray().size - 8
        large.getJSONArray("windows").getJSONObject(0).put("title", "x".repeat(titleBytes))
        val capture = nearLimit.delivery.createCapture(nearLimit.lease, large, false, nearLimit.budget, events)
        val directory = nearLimit.read(capture, "windows")
        assertEquals(Limits.TREE_BYTES - 8, directory.getInt("decodedSize"))
        assertFalse(decoded(directory).has("recentEvents"))
        assertEquals("available", nearLimit.read(capture).getString("state"))
    }

    @Test fun aNewLeaseCannotRebuildThePreviousLeasesEventFacts() {
        val request = Request()
        val sample = sampledTree()
        request.delivery.createCapture(request.lease, sample, false, request.budget, recent("Previous", 1))
        independentImage(request, sample)
        request.now += Sessions.DEFAULT_IDLE_MS
        val nextLease = request.sessions.openForTest(request.owner)
        val budget = UiBudget(request.now + 5000) { request.now }
        val capture = request.delivery.cached(nextLease, sample, budget)
        assertFalse(decoded(request.read(capture, "windows")).has("recentEvents"))
    }

    @Test fun eventArtifactsLeaveTheRealCompoundPrefixAndWorkerEnvelopeIntact() {
        val request = Request()
        val root = node("root")
        val original = node("field", "Old", "root").put("editable", true).put("hint", "Quantity")
        UiSemantics.project(listOf(root, original))
        val before = sampledTree(nodes = listOf(root, original))
        val longValue = "\u0001".repeat(65536)
        val after = copy(before).put("sequence", 2)
        after.getJSONArray("nodes").getJSONObject(1).put("text", longValue)
        UiSemantics.project(after.getJSONArray("nodes").objects())
        val run = UiRun("fill", request.lease, json("ref" to "field", "value" to longValue), request.budget)
        val progress = FillProgress(original, true)
        for (step in listOf(FillStep.FOCUS, FillStep.FILL)) {
            run.begin(progress.pending(step, "Platform input in progress"))
            progress.started(step)
            val stepResult = outcome(step.command)
            val result =
                if (step == FillStep.FILL) {
                    UiVerification.verifiedResult(
                        stepResult,
                        Verification(VerificationState.MATCHES, facts = json("actualValue" to longValue)),
                    )
                } else {
                    stepResult
                }
            progress.record(step, result)
        }
        progress.fail(FillStep.SUBMIT, Rejected("notReady", "Submit was not dispatched"))
        val primary = progress.result()
        run.remember(primary)
        val result = UiEffect.apply(PostActionObservation(json()).appliedTo(primary), before, after, original)
        val capture =
            request.delivery.createCapture(
                request.lease,
                after,
                false,
                request.budget,
                recent("\u0001".repeat(100000), 1),
            )
        result.getJSONObject("data").put("capture", capture).put("artifacts", request.delivery.describe(request.lease, capture))
        run.remember(result)
        val encoded = encodeWorkerResult(run.response())
        assertTrue(encoded.toByteArray().size <= Limits.REPLY_JSON_BYTES)
        val delivered = decodeWorkerReply(encoded)
        val data = delivered.getJSONObject("data")
        assertEquals(Outcome.FAILED, delivered.getString("result"))
        assertEquals(Outcome.DONE, data.getJSONObject("focus").getString("result"))
        assertEquals(Outcome.DONE, data.getJSONObject("fill").getString("result"))
        assertEquals(Outcome.NOT_SENT, data.getJSONObject("submit").getString("result"))
        assertTrue(data.getBoolean("dispatchStarted"))
        assertTrue(data.getJSONObject("focus").getJSONObject("data").getBoolean("sent"))
        val fill = data.getJSONObject("fill").getJSONObject("data")
        assertTrue(fill.getBoolean("sent"))
        assertEquals("matches", fill.getString("verification"))
        assertTrue(fill.has("actualValueSummary"))
        assertFalse(data.getJSONObject("submit").getJSONObject("data").getBoolean("sent"))
        val effect = data.getJSONObject("effect")
        assertEquals("changed", effect.getString("state"))
        val value = effect.getJSONObject("fields").getJSONObject("text").getJSONObject("after")
        assertEquals(longValue.length, value.getInt("length"))
        assertEquals("utf16", value.getString("unit"))
        assertTrue(value.getInt("omitted") > 0)
        assertEquals(capture, data.getString("capture"))
        assertEquals(structure(request.delivery.describe(request.lease, capture)), structure(data.getJSONObject("artifacts")))
        assertFalse(data.has("recentEvents"))
        assertFalse(decoded(request.read(capture)).has("recentEvents"))
        assertTrue(decoded(request.read(capture, "windows")).has("recentEvents"))
    }

    private fun recent(
        text: String,
        sequence: Long,
    ): String {
        val events = UiRecentEvents(1)
        events.append(json("seq" to sequence, "kind" to "notification-state", "contentState" to "available"), listOf(text))
        return events.read(EventCursor(1, sequence - 1), sequence, true)
    }

    private fun independentImage(
        request: Request,
        sample: JSONObject,
    ): String =
        request.delivery.screenshotCapture(
            request.lease,
            json(
                "connection" to 1,
                "target" to json("displayId" to 0),
                "windows" to sample.getJSONArray("windows"),
                "keyboard" to "hidden",
                "treeRequested" to false,
            ),
            byteArrayOf(2) to json("id" to "independent"),
            null,
            request.budget,
        )

    private fun decoded(data: JSONObject): JSONObject {
        val bytes = Base64.getDecoder().decode(data.getString("bytes"))
        val raw = if (data.getString("encoding") == "zlib") InflaterInputStream(bytes.inputStream()).use { it.readBytes() } else bytes
        assertEquals(sha256(bytes), data.getString("sha256"))
        assertEquals(sha256(raw), data.getString("decodedSha256"))
        return JSONObject(String(raw))
    }
}
