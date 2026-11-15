package com.rainng.androidctl

import org.json.JSONObject
import java.util.zip.Deflater

internal class UiDelivery(
    private val sessions: Sessions,
    private val workerId: String,
) {
    private class Blob(
        raw: ByteArray,
        val bytes: ByteArray = raw,
    ) {
        val hash = sha256(bytes)
        val encoding = if (bytes === raw) "raw" else "zlib"
        val decodedSize = raw.size
        val decodedHash = if (bytes === raw) hash else sha256(raw)
    }

    private sealed interface Artifact {
        data object NotRequested : Artifact

        data object Pending : Artifact

        data class NotApplicable(
            val window: Int,
        ) : Artifact

        data class Unavailable(
            val issue: JSONObject,
        ) : Artifact

        data class Available(
            val blob: Blob,
            val meta: JSONObject? = null,
        ) : Artifact
    }

    private data class Capture(
        val id: String,
        val lease: Lease,
        val sequence: Long?,
        val connection: Int?,
        var windows: Artifact,
        val tree: Artifact,
        var image: Artifact,
        var events: EventPublication?,
    ) {
        fun sizes(includeImage: Boolean = true): List<Int> =
            listOf(windows, tree, image.takeIf { includeImage }).filterIsInstance<Artifact.Available>().map { it.blob.bytes.size }
    }

    private class EventPublication(
        val candidate: String?,
        val freeze: Boolean,
    ) {
        var body: JSONObject? = null
    }

    private data class PublishedEvents(
        val lease: Lease,
        val connection: Int,
        val sequence: Long,
        val encoded: String?,
    )

    private data class PublishedTree(
        val lease: Lease,
        val capture: String,
        val sequence: Long,
    )

    private var next = 0L
    private var current: Capture? = null
    private var publishedEvents: PublishedEvents? = null
    private var publishedTree: PublishedTree? = null

    @Synchronized fun clear() {
        current = null
        publishedEvents = null
        publishedTree = null
    }

    @Synchronized fun sizes(
        lease: Lease,
        sequence: Long?,
    ): List<Int>? = current?.takeIf { it.lease === lease && it.sequence == sequence }?.sizes(includeImage = false)

    fun publishedBaseline(
        lease: Lease,
        observation: JSONObject?,
    ): JSONObject {
        val baseline =
            sessions.withCurrentLease(lease) {
                synchronized(this) {
                    val published =
                        publishedTree?.takeIf { it.lease === lease }
                            ?: throw Rejected("noSnapshot", "No current published node observation; run snapshot")
                    if (observation == null || published.sequence != observation.optLong("sequence")) {
                        throw Rejected("noSnapshot", "No current published node observation; run snapshot")
                    }
                    if (!completeTree(observation)) throw Rejected("partialBaseline", "Published screen-change baseline must be complete")
                    json(
                        "capture" to published.capture,
                        "sequence" to published.sequence,
                        "finishedMs" to observation.getLong("finishedMs"),
                        "connection" to observation.getInt("connection"),
                        "target" to observation.getJSONObject("target"),
                        "scope" to observation.getJSONArray("scope"),
                        "selectionScope" to observation.getJSONObject("selectionScope"),
                    ).let(::copy)
                }
            }
        val comparison = ObservedChange.facts(requireNotNull(observation))
        for (field in listOf("directory", "roots", "complete")) baseline.put(field, comparison.opt(field))
        baseline.put("contentSignature", UiSnapshot.contentSignature(observation))
        return baseline
    }

    fun cached(
        lease: Lease,
        observation: JSONObject,
        budget: UiBudget,
        treePublished: (() -> Unit)? = null,
    ): String {
        val sequence = observation.getLong("sequence")
        val existing: String? =
            sessions.withCurrentLease(lease) {
                synchronized(this) {
                    val capture = current
                    if (capture != null && capture.lease === lease && capture.sequence == sequence) {
                        budget.reserveDelivery(capture.sizes())
                        budget.checkDelivery(capture.sizes())
                        capture.id
                    } else {
                        null
                    }
                }
            }
        if (existing != null) return existing
        val frozen =
            synchronized(this) {
                publishedEvents
                    ?.takeIf {
                        it.lease === lease && it.connection == observation.getInt("connection") && it.sequence == sequence
                    }?.encoded
            }
        return publish(lease, observation, Artifact.NotRequested, budget, EventPublication(frozen, false), treePublished = treePublished)
    }

    fun createCapture(
        lease: Lease,
        observation: JSONObject,
        screenshot: Boolean,
        budget: UiBudget,
        events: String? = null,
        treePublished: (() -> Unit)? = null,
    ): String =
        publish(
            lease,
            observation,
            if (screenshot) Artifact.Pending else Artifact.NotRequested,
            budget,
            EventPublication(events, true),
            treePublished = treePublished,
        )

    fun screenshotCapture(
        lease: Lease,
        observation: JSONObject,
        image: Pair<ByteArray, JSONObject>?,
        imageIssue: JSONObject?,
        budget: UiBudget,
        imagePublished: (() -> Unit)? = null,
    ): String {
        val artifact = image?.let { Artifact.Available(Blob(it.first), it.second) } ?: Artifact.Unavailable(requireNotNull(imageIssue))
        return publish(lease, observation, artifact, budget, null, imagePublished)
    }

    fun imageCapture(
        lease: Lease,
        image: Pair<ByteArray, JSONObject>,
        budget: UiBudget,
    ): String =
        publish(
            lease,
            json("treeRequested" to false, "windowsRequested" to false),
            Artifact.Available(Blob(image.first), image.second),
            budget,
            null,
        )

    @Suppress("CyclomaticComplexMethod") // Admit each artifact and its image installation under the same lease.
    private fun publish(
        lease: Lease,
        observation: JSONObject,
        requestedImage: Artifact,
        budget: UiBudget,
        events: EventPublication?,
        imagePublished: (() -> Unit)? = null,
        treePublished: (() -> Unit)? = null,
    ): String {
        sessions.requireCurrent(lease)
        val imageFirst = requestedImage is Artifact.Available
        val sizes = mutableListOf<Int>()

        fun admit(artifact: Artifact): Artifact {
            if (artifact !is Artifact.Available) return artifact
            return try {
                budget.checkDelivery(sizes + artifact.blob.bytes.size)
                sizes.add(artifact.blob.bytes.size)
                budget.reserveDelivery(sizes)
                artifact
            } catch (error: Exception) {
                Artifact.Unavailable(problem(error))
            }
        }

        fun encoded(body: () -> JSONObject): Artifact =
            try {
                if (sizes.isNotEmpty()) budget.check()
                admit(Artifact.Available(prepareJson(body())))
            } catch (error: Exception) {
                Artifact.Unavailable(problem(error))
            }

        val image: Artifact = if (imageFirst) admit(requestedImage) else requestedImage
        val absentWindow = UiScope.absentWindow(observation)
        val tree =
            when {
                !observation.optBoolean("treeRequested", true) -> Artifact.NotRequested
                observation.has("nodes") -> encoded { NodeEncoding.tree(treePayload(observation)) }
                absentWindow != null -> Artifact.NotApplicable(absentWindow)
                else -> Artifact.Unavailable(observation.getJSONObject("treeProblem"))
            }
        val windowsBody = observation.takeIf { it.has("windows") }?.let { windowsPayload(it) }
        events?.body = windowsBody
        val windows =
            if (!observation.optBoolean("windowsRequested", true)) {
                Artifact.NotRequested
            } else if (windowsBody != null) {
                encoded { windowsBody }
            } else {
                Artifact.Unavailable(observation.getJSONObject("windowsProblem"))
            }
        budget.reserveDelivery(sizes)
        val capture =
            sessions.withCurrentLease(lease) {
                synchronized(this) {
                    budget.checkDelivery(sizes)
                    val capture =
                        Capture(
                            "$workerId:${++next}",
                            lease,
                            observation.takeIf { it.has("sequence") }?.getLong("sequence"),
                            observation.takeIf { it.has("connection") }?.getInt("connection"),
                            windows,
                            tree,
                            image,
                            events,
                        )
                    current = capture
                    if (capture.image is Artifact.Available) imagePublished?.invoke()
                    if (capture.tree is Artifact.Available && capture.sequence != null) {
                        publishedTree = PublishedTree(lease, capture.id, capture.sequence)
                        treePublished?.invoke()
                    }
                    capture
                }
            }
        if (capture.image != Artifact.Pending) completeEvents(capture, budget)
        return capture.id
    }

    private fun completeEvents(
        capture: Capture,
        budget: UiBudget,
    ) {
        val publication = capture.events ?: return
        val original = capture.windows
        var windows = original
        var delivered: String? = null
        val body = publication.body
        if (original is Artifact.Available && body != null && publication.candidate != null) {
            try {
                // This is optional new encoding after the actual primary blobs, including any image.
                budget.check()
                val propertyBytes = ("," + JSONObject.quote("recentEvents") + ":").toByteArray().size
                val room = Limits.TREE_BYTES - original.blob.decodedSize - propertyBytes
                val selected =
                    if (publication.freeze) {
                        fitRecentEvents(publication.candidate, room, "artifactByteLimit")
                    } else {
                        publication.candidate.takeIf { it.toByteArray().size <= room }
                    }
                if (selected != null) {
                    body.put("recentEvents", JSONObject(selected))
                    val replacement = prepareJson(body)
                    val sizes =
                        listOf(capture.tree, capture.image).filterIsInstance<Artifact.Available>().map { it.blob.bytes.size } +
                            replacement.bytes.size
                    budget.checkDelivery(sizes)
                    budget.reserveDelivery(sizes)
                    windows = Artifact.Available(replacement)
                    delivered = selected
                }
            } catch (_: Exception) {
                // The previously admitted directory, tree and actual image remain available.
            }
        }
        sessions.withCurrentLease(capture.lease) {
            synchronized(this) {
                if (current !== capture || capture.events !== publication) return@synchronized
                capture.windows = windows
                capture.events = null
                if (publication.freeze && capture.sequence != null && capture.connection != null) {
                    publishedEvents = PublishedEvents(capture.lease, capture.connection, capture.sequence, delivered)
                }
            }
        }
    }

    fun describe(
        lease: Lease,
        id: String,
    ): JSONObject =
        sessions.withCurrentLease(lease) {
            synchronized(this) {
                val capture = requireCapture(lease, id)
                json("windows" to descriptor(capture.windows), "tree" to descriptor(capture.tree), "image" to descriptor(capture.image))
            }
        }

    fun image(
        lease: Lease,
        id: String,
        bytes: ByteArray,
        meta: JSONObject,
        budget: UiBudget,
        imagePublished: (() -> Unit)? = null,
    ) {
        val artifact = Artifact.Available(Blob(bytes), meta)
        val completed: Pair<Capture, Exception?>? =
            sessions.withCurrentLease(lease) {
                synchronized(this) {
                    val capture = current?.takeIf { it.id == id && it.lease === lease } ?: return@synchronized null
                    var failure: Exception? = null
                    try {
                        val sizes = capture.sizes(includeImage = false) + bytes.size
                        budget.checkDelivery(sizes)
                        capture.image = artifact
                        budget.reserveDelivery(sizes)
                        imagePublished?.invoke()
                    } catch (error: Exception) {
                        capture.image = Artifact.Unavailable(problem(error))
                        failure = error
                    }
                    capture to failure
                }
            }
        if (completed != null) {
            completeEvents(completed.first, budget)
            completed.second?.let { throw it }
        }
    }

    fun imageFailed(
        lease: Lease,
        id: String,
        issue: JSONObject,
        budget: UiBudget,
    ) {
        val capture =
            sessions.withCurrentLease(lease) {
                synchronized(this) {
                    current?.takeIf { it.id == id && it.lease === lease }?.also { it.image = Artifact.Unavailable(issue) }
                }
            }
        if (capture != null) completeEvents(capture, budget)
    }

    fun read(
        owner: SessionOwner,
        request: JSONObject,
    ): JSONObject {
        val lease = sessions.acquire(owner)
        return sessions.withCurrentLease(lease) {
            synchronized(this) {
                val capture = requireCapture(lease, request.getString("capture"))
                val kind = request.getString("kind")
                val artifact =
                    when (kind) {
                        "windows" -> capture.windows
                        "tree" -> capture.tree
                        "image" -> capture.image
                        else -> throw Rejected("artifact", "Expected windows, tree or image")
                    }
                val data = descriptor(artifact).put("capture", capture.id)
                if (artifact is Artifact.Available) {
                    val blob = artifact.blob
                    val offset = request.getInt("offset")
                    data
                        .put("offset", offset)
                        .put("size", blob.bytes.size)
                        .put("sha256", blob.hash)
                        .put("encoding", blob.encoding)
                        .put("decodedSize", blob.decodedSize)
                        .put("decodedSha256", blob.decodedHash)
                        .put("bytes", encodeChunk(blob.bytes, offset, Limits.UI_CHUNK_BYTES))
                    if (kind == "image") data.put("image", artifact.meta)
                } else if (artifact is Artifact.Unavailable) {
                    data.put("problem", artifact.issue)
                }
                outcome("ui.read", data = data)
            }
        }
    }

    private fun requireCapture(
        lease: Lease,
        id: String,
    ): Capture =
        current?.takeIf { it.lease === lease && it.id == id } ?: throw Rejected("captureUnavailable", "Capture is no longer current")

    private companion object {
        fun descriptor(artifact: Artifact): JSONObject =
            when (artifact) {
                Artifact.NotRequested -> json("state" to "not requested")
                Artifact.Pending -> json("state" to "pending")
                is Artifact.NotApplicable ->
                    json(
                        "state" to "notApplicable",
                        "basis" to "windowAbsent",
                        "windowId" to artifact.window,
                        "reason" to "Window ${artifact.window} is absent from the current directory; it may be obscured",
                    )
                is Artifact.Unavailable ->
                    json("state" to "unavailable", "code" to artifact.issue.getString("code")).apply {
                        artifact.issue.opt("argument")?.let { put("argument", it) }
                        artifact.issue.opt("subject")?.let { put("subject", it) }
                    }
                is Artifact.Available -> json("state" to "available").apply { artifact.meta?.let { put("mimeType", it.opt("mimeType")) } }
            }

        fun prepareJson(body: JSONObject): Blob {
            val raw = body.toString().toByteArray()
            if (raw.size > Limits.TREE_BYTES) throw Rejected("treeByteLimit", "Observation artifact exceeds its transfer budget")
            val compressor = Deflater(1)
            val compressed = ByteArray(raw.size)
            val bytes =
                try {
                    compressor.setInput(raw)
                    compressor.finish()
                    var count = 0
                    while (!compressor.finished() &&
                        count < compressed.size
                    ) {
                        count += compressor.deflate(compressed, count, compressed.size - count)
                    }
                    if (compressor.finished() && count < raw.size) compressed.copyOf(count) else raw
                } finally {
                    compressor.end()
                }
            return Blob(raw, bytes)
        }
    }
}
