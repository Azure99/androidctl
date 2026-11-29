package com.rainng.androidctl

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.graphics.scale
import org.json.JSONArray
import org.json.JSONObject

internal data class CompleteImage(
    val bytes: ByteArray,
    val meta: JSONObject,
    val layout: ImageLayout,
)

// Preserve input facts across platform, Binder, and image encoding failures.
internal class VisualInput(
    private val backend: UiBackend,
    initial: Long = 1L,
) {
    private data class ImageState(
        val lease: Lease,
        val meta: JSONObject,
        val layout: ImageLayout,
        @Volatile var inputQualified: Boolean,
    )

    private data class CaptureGeometry(
        val shape: JSONObject?,
        val layout: JSONObject,
        val error: String?,
    )

    @Volatile private var image: ImageState? = null
    private var next = initial

    fun invalidateInput() {
        image?.inputQualified = false
    }

    fun clear() {
        image = null
    }

    fun published(
        run: UiRun,
        captured: CompleteImage,
    ) {
        image = ImageState(run.lease, captured.meta, captured.layout, captured.meta.optBoolean("mappingKnown"))
    }

    fun observed(
        previous: JSONObject?,
        current: JSONObject,
    ) {
        if (image != null && previous != null && UiSnapshot.signature(previous) != UiSnapshot.signature(current)) invalidateInput()
    }

    fun status(owned: Boolean): JSONObject {
        val current = if (owned) image?.takeIf { it.inputQualified }?.meta else null
        return json(
            "apiSupported" to true,
            "image" to
                when {
                    current == null -> "not checked"
                    SystemClock.elapsedRealtime() - current.getLong("at") > IMAGE_TTL_MS -> "expired"
                    else -> "qualified at capture"
                },
        )
    }

    @Suppress("LongMethod") // Keep source transfer and derived Bitmap cleanup in one ownership scope.
    fun screenshot(
        run: UiRun,
        observation: JSONObject?,
    ): CompleteImage {
        invalidateInput()
        backend.checkCurrentAndInvalidateReferences(run)
        val before = captureGeometry(run)
        backend.checkCurrentAndInvalidateReferences(run)
        val started = SystemClock.elapsedRealtime()
        val bitmap = captureBitmap(run)
        var deliveredBitmap: Bitmap? = null
        try {
            val format = ImageFormat.from(run.args)
            val (width, height) = format.dimensions(bitmap.width, bitmap.height)
            val delivered = bitmap.scale(width, height, true)
            deliveredBitmap = delivered
            val marks = if (run.args.optBoolean("marks")) ImageMarks.from(observation, bitmap.width, bitmap.height, width, height) else null
            val bytes = encode(delivered, format, marks)
            val after = captureGeometry(run)
            val known = matchesSource(before.shape, after.shape, bitmap)
            val meta =
                json(
                    "id" to "i${next++}",
                    "format" to format.wire,
                    "mimeType" to format.mimeType,
                    "width" to delivered.width,
                    "height" to delivered.height,
                    "sourceWidth" to bitmap.width,
                    "sourceHeight" to bitmap.height,
                    "at" to started,
                    "finishedMs" to SystemClock.elapsedRealtime(),
                    "connection" to backend.connectionGeneration,
                    "target" to json("displayId" to run.lease.target.displayId),
                    "mappingKnown" to known,
                    "mappingError" to (after.error ?: before.error),
                    "shape" to after.shape,
                )
            marks?.let { meta.put("marks", it.metadata()) }
            val layout = ImageRegion.capturedLayout(before.layout, after.layout, meta.getJSONObject("target"), bitmap.width, bitmap.height)
            return CompleteImage(bytes, meta, layout)
        } finally {
            deliveredBitmap?.takeIf { it !== bitmap }?.recycle()
            bitmap.recycle()
        }
    }

    private fun softwareSource(bitmap: Bitmap): Bitmap {
        if (bitmap.config != Bitmap.Config.HARDWARE) return bitmap
        try {
            return bitmap.hardwareBuffer.use {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw Rejected("screenshotUnavailable", "Software screenshot copy failed")
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun region(run: UiRun): Pair<ByteArray, JSONObject> {
        backend.checkCurrentAndInvalidateReferences(run)
        backend.platform(run)
        val source = image?.takeIf { it.lease === run.lease } ?: throw Rejected("stale", "Take a new screenshot first", subject = "image")
        val original = source.meta
        if (run.args.has("image") && run.args.getString("image") != original.getString("id")) {
            throw Rejected("stale", "Image is no longer current; take a new screenshot", subject = "image")
        }
        if (original.getInt("connection") != backend.connectionGeneration) {
            invalidateInput()
            throw Rejected("stale", "Image connection changed; take a new screenshot", subject = "image")
        }
        val before = regionLayout(run)
        try {
            ImageRegion.requireLayout(source.layout, before)
        } catch (error: Exception) {
            invalidateInput()
            throw error
        }
        val region =
            if (run.args.has("ref")) {
                val ref = run.args.getString("ref")
                ImageRegion.fromRef(ref, freshRegionTarget(run, ref), before)
            } else {
                ImageRegion.fromCoordinates(run.args, original)
            }
        backend.checkCurrentAndInvalidateReferences(run)
        val started = SystemClock.elapsedRealtime()
        val bitmap = captureBitmap(run)
        var crop: Bitmap? = null
        try {
            val after = regionLayout(run)
            val captured = ImageRegion.capturedLayout(before, after, original.getJSONObject("target"), bitmap.width, bitmap.height)
            try {
                ImageRegion.requireLayout(captured, before)
            } catch (error: Exception) {
                invalidateInput()
                throw error
            }
            backend.checkCurrentAndInvalidateReferences(run)
            crop = Bitmap.createBitmap(bitmap, region.left, region.top, region.width, region.height)
            val bytes = encode(crop, ImageFormat.PNG, null)
            val meta = region.metadata(original, "r${next++}", started, SystemClock.elapsedRealtime())
            return bytes to meta
        } finally {
            crop?.takeIf { it !== bitmap }?.recycle()
            bitmap.recycle()
        }
    }

    private fun captureBitmap(run: UiRun): Bitmap =
        run.lease.target.stream
            ?.screenshot()
            ?: softwareSource(
                backend.automation(run).takeScreenshot()
                    ?: throw Rejected("screenshotUnavailable", "Platform returned no screenshot"),
            )

    private fun regionLayout(run: UiRun): JSONObject =
        try {
            ImageRegion.layoutFacts(backend.targetFacts(run))
        } catch (error: Exception) {
            invalidateInput()
            throw error
        }

    @Suppress("DEPRECATION")
    private fun freshRegionTarget(
        run: UiRun,
        ref: String,
    ): JSONObject {
        backend.checkCurrentAndInvalidateReferences(run)
        val target = backend.snapshots.target(ref)
        val tree = backend.snapshots.cached()
        if (tree.getInt("connection") != backend.connectionGeneration ||
            tree.getJSONObject("target").getInt("displayId") != run.lease.target.displayId
        ) {
            throw Rejected("sourceUnknown", "REF source does not match the current image target; run snapshot")
        }
        val root =
            nodeRootAddress(tree.getJSONArray("nodes").objects(), target.facts)
                ?: throw Rejected("identityUnknown", "Original window root address is unavailable; run snapshot")
        val windows = backend.platform(run).windows()
        try {
            val window =
                windows.singleOrNull { it.id == target.facts.getInt("windowId") }
                    ?: throw Rejected("changed", "Original target window is no longer available; run snapshot", subject = "selection")
            val fresh = FreshNodes(run.budget, backend.ownPackage, run.budget.deadline).read(target.handle, window, root)
            UiVerification.requireOriginalIdentity(target.facts, fresh)
            return fresh
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    private fun captureGeometry(run: UiRun): CaptureGeometry {
        var layout = JSONObject()
        return try {
            backend.checkCurrentAndInvalidateReferences(run)
            val facts = backend.targetFacts(run)
            layout = ImageRegion.layoutFacts(facts)
            CaptureGeometry(geometry(run, facts), layout, null)
        } catch (error: Exception) {
            if (layout.length() == 0) layout.put("problem", problem(error))
            CaptureGeometry(null, layout, message(error))
        }
    }

    private fun matchesSource(
        before: JSONObject?,
        after: JSONObject?,
        bitmap: Bitmap,
    ): Boolean =
        before != null &&
            after != null &&
            before.toString() == after.toString() &&
            after.getInt("width") == bitmap.width &&
            after.getInt("height") == bitmap.height

    private fun encode(
        bitmap: Bitmap,
        format: ImageFormat,
        marks: ImageMarks?,
    ): ByteArray {
        val writable = marks != null && marks.boxes.isNotEmpty() && !bitmap.isMutable
        val frame =
            if (writable) {
                bitmap.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw Rejected("screenshotUnavailable", "Writable image copy failed")
            } else {
                bitmap
            }
        try {
            if (marks != null && marks.boxes.isNotEmpty()) marks.draw(frame)
            val out = BoundedBytes(Limits.IMAGE_BYTES)
            if (!frame.compress(
                    if (format == ImageFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                    if (format == ImageFormat.PNG) PNG_QUALITY else JPEG_QUALITY,
                    out,
                )
            ) {
                throw Rejected("screenshotUnavailable", "${format.wire} encoding failed")
            }
            return out.toByteArray()
        } finally {
            if (frame !== bitmap) frame.recycle()
        }
    }

    @Suppress("CyclomaticComplexMethod") // Each image admission failure has a distinct actionable diagnosis.
    fun perform(run: UiRun): JSONObject {
        run.select(run.command)
        val before = backend.snapshots.tree
        backend.checkCurrentAndInvalidateReferences(run)
        val current = image ?: throw Rejected("stale", "Take a new screenshot first", subject = "image")
        if (current.lease !== run.lease || !current.inputQualified) {
            throw Rejected("stale", "Take a new screenshot first", subject = "image")
        }
        val original = current.meta
        if ((run.args.has("image") && original.getString("id") != run.args.getString("image")) ||
            SystemClock.elapsedRealtime() - original.getLong("at") > IMAGE_TTL_MS
        ) {
            throw Rejected("stale", "Image is no longer current; take a new screenshot", subject = "image")
        }
        val shape =
            try {
                geometry(run)
            } catch (error: Exception) {
                invalidateInput()
                throw error
            }
        if (original.getInt("connection") != backend.connectionGeneration ||
            shape.toString() != original.getJSONObject("shape").toString()
        ) {
            invalidateInput()
            throw Rejected("stale", "Image connection, display, window, lock or magnification changed", subject = "image")
        }
        val simpleLockSwipe =
            run.command == "swipe" &&
                shape.getBoolean("keyguardShowing") &&
                !shape.getBoolean("keyguardSecure") &&
                !shape.getBoolean("deviceLocked")
        backend.targetInputReady(run, allowSimpleLockSwipe = simpleLockSwipe)
        val plan = PointerPlan.request(run.command, run.args).mapped(original)
        var result = inject(run, plan, shape)
        run.remember(result)
        if (run.mayHaveDispatched(result)) {
            val observed = backend.postAction.settle(run, before)
            result = observed.appliedTo(result)
            run.remember(result)
        }
        return result
    }

    fun touch(
        run: UiRun,
        node: JSONObject,
    ): JSONObject {
        val shape = geometry(run)
        backend.targetInputReady(run)
        val point = nodeTouchPoint(node, shape)
        backend.appInput.requireExternalPackage(node.text("packageName"))
        return inject(run, PointerPlan.tap(point), shape)
    }

    private fun inject(
        run: UiRun,
        plan: PointerPlan,
        shape: JSONObject,
    ): JSONObject {
        val target =
            coordinateTarget(backend.ownPackage, shape.getInt("displayId"), shape.getInt("userId")) {
                liveActivityTasks(backend.shellContext) { backend.checkCurrentAndInvalidateReferences(run) }
            }
        val sender = backend.appInput.sender(target.uid)
        return PointerGesture(
            run,
            target,
            plan,
            { frame -> preparePointer(frame, target, sender) },
            { pending ->
                backend.targetInputReady(run, allowSimpleLockSwipe = run.command == "swipe")
                backend.beginDispatch(run, pending)
            },
        ).perform()
    }

    private fun geometry(
        run: UiRun,
        facts: JSONObject? = null,
    ): JSONObject {
        backend.checkCurrentAndInvalidateReferences(run)
        val shape = displayShape(facts ?: backend.targetFacts(run))
        val platform = backend.platform(run)
        val mag = platform.magnification()
        if (mag.getBoolean("activated") || mag.getDouble("scale") != 1.0) {
            throw Rejected("magnificationActive", "Coordinate input requires inactive magnification")
        }
        return shape.put("windows", windowShapes(run, platform)).put("magnification", mag)
    }

    private fun displayShape(facts: JSONObject): JSONObject {
        val shape = JSONObject()
        for (field in listOf(
            "displayId",
            "width",
            "height",
            "rotation",
            "userId",
            "interactive",
            "keyguardShowing",
            "keyguardSecure",
            "deviceLocked",
        )) {
            if (facts.isNull(field)) throw Rejected("mappingUnknown", "Required $field is unavailable")
            shape.put(field, facts.get(field))
        }
        if (shape.getInt("userId") != 0) {
            throw Rejected("userScope", "Coordinate input requires user 0")
        }
        return shape
    }

    @Suppress("DEPRECATION")
    private fun windowShapes(
        run: UiRun,
        platform: AccessibilityConnection,
    ): JSONArray {
        val windows = platform.windows()
        try {
            if (windows.isEmpty()) throw Rejected("mappingUnknown", "Window mapping is incomplete")
            val mapped =
                windows.sortedBy { it.id }.map { window ->
                    backend.checkCurrentAndInvalidateReferences(run)
                    if (window.type == AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY) {
                        throw Rejected("magnificationOverlay", "Magnification overlay is still present")
                    }
                    val transform = platform.transformation(window.id)
                    val m = transform.getJSONArray("magnification")
                    if (m.getDouble(0) != 1.0 || m.getDouble(1) != 0.0 || m.getDouble(2) != 0.0) {
                        throw Rejected("magnificationActive", "Window magnification is active")
                    }
                    NodeFacts.window(window).apply {
                        remove("title")
                        remove("titleTruncated")
                        put("transformation", transform)
                    }
                }
            return JSONArray(mapped)
        } finally {
            windows.forEach { it.recycle() }
        }
    }

    companion object {
        private const val IMAGE_TTL_MS = 120000L
        private const val PNG_QUALITY = 100
        private const val JPEG_QUALITY = 80
    }
}
