package com.rainng.androidctl

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface

/** Owns the work display and draining Surface; VisualInput owns software captures. */
internal class WorkDisplay(
    private val shellContext: () -> Context,
) {
    private val context: Context get() = shellContext()
    private var reader: ImageReader? = null
    private var listenerAttached = false
    private var consumer: HandlerThread? = null
    private var virtual: VirtualDisplay? = null

    @Volatile private var consumerError: Exception? = null

    var displayId: Int = Display.INVALID_DISPLAY
        private set
    var requestedFlags: Int = 0
        private set
    var actualFlags: Int = 0
        private set

    fun preflight() {
        for (permission in listOf(
            "ADD_TRUSTED_DISPLAY",
            "INTERNAL_SYSTEM_WINDOW",
            "READ_FRAME_BUFFER",
            "INJECT_EVENTS",
            "REAL_GET_TASKS",
        )) {
            if (context.checkSelfPermission("android.permission.$permission") != PackageManager.PERMISSION_GRANTED) {
                throw Rejected("displayUnsupported", "Work display requires $permission for the shell worker")
            }
        }
        val secondary = context.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        val supported = secondary && (HiddenApi.supportsMultiWindow.invoke(null, context) as Boolean)
        if (!supported) {
            throw Rejected(
                "displayUnsupported",
                "The platform does not support activities on secondary displays with its current multi-window configuration",
            )
        }
        val manager = context.getSystemService(DisplayManager::class.java)
        if (manager.getDisplay(Display.DEFAULT_DISPLAY) == null) throw Rejected("displayUnavailable", "Main display is unavailable")
        mainReadyForWorkDisplay(deviceFacts(context))
    }

    @Suppress("DEPRECATION")
    fun create(run: UiRun) {
        val manager = context.getSystemService(DisplayManager::class.java)
        val main = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: throw Rejected("displayUnavailable", "Main display is unavailable")
        val metrics = DisplayMetrics().also(main::getRealMetrics)
        requestedFlags =
            listOf(
                "PUBLIC",
                "OWN_CONTENT_ONLY",
                "SUPPORTS_TOUCH",
                "DESTROY_CONTENT_ON_REMOVAL",
                "TRUSTED",
                "OWN_FOCUS",
                "STEAL_TOP_FOCUS_DISABLED",
            ).fold(0) { flags, name -> flags or DisplayManager::class.java.getField("VIRTUAL_DISPLAY_FLAG_$name").getInt(null) }
        val callbacks = HandlerThread("androidctl-display-images").apply { start() }
        consumer = callbacks
        val source = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, MAX_IMAGES)
        reader = source
        source.setOnImageAvailableListener({ receive(it) }, Handler(callbacks.looper))
        listenerAttached = true
        val created = createPlatformDisplay(manager, metrics, source.surface)
        virtual = created
        displayId = created.display.displayId
        actualFlags = created.display.flags
        val required =
            listOf("TRUSTED", "OWN_FOCUS", "STEAL_TOP_FOCUS_DISABLED")
                .fold(0) { flags, name -> flags or Display::class.java.getField("FLAG_$name").getInt(null) }
        if (actualFlags and required != required) {
            throw Rejected("displayUnsupported", "Work display did not retain trusted, own-focus and no-steal flags")
        }
        var state = created.display.state
        while (state == Display.STATE_UNKNOWN) {
            run.checkActive()
            run.budget.pause()
            state = created.display.state
        }
        if (state != Display.STATE_ON) throw Rejected("displayUnavailable", "Created work display is not ON")
    }

    private fun createPlatformDisplay(
        manager: DisplayManager,
        metrics: DisplayMetrics,
        surface: Surface,
    ): VirtualDisplay =
        try {
            manager.createVirtualDisplay(
                "AndroidCtl work display",
                metrics.widthPixels,
                metrics.heightPixels,
                metrics.densityDpi,
                surface,
                requestedFlags,
            ) ?: throw Rejected("displayUnsupported", "The platform did not create a work display")
        } catch (error: SecurityException) {
            throw Rejected("displayUnsupported", "Work display creation is not permitted: ${message(error)}")
        }

    private fun receive(available: ImageReader) {
        if (consumerError != null) return
        try {
            available.acquireLatestImage()?.close()
        } catch (error: Exception) {
            consumerError = error
        }
    }

    fun screenshot(): Bitmap {
        consumerError?.let {
            throw Rejected("imageUnavailable", "Work display image consumer failed: ${message(it)}; close and reopen the virtual session")
        }
        val window = HiddenApi.windowInterface.invoke(null, HiddenApi.serviceBinder.invoke(null, "window"))
        val listener = HiddenApi.createSyncCaptureListener.invoke(null)
        HiddenApi.captureDisplay.invoke(window, displayId, null, listener)
        val result =
            HiddenApi.captureBuffer.invoke(listener)
                ?: throw Rejected("screenshotUnavailable", "Work display capture was not confirmed")
        val buffer =
            HiddenApi.captureHardwareBuffer.invoke(result) as HardwareBuffer?
                ?: throw Rejected("screenshotUnavailable", "Work display capture returned no HardwareBuffer")
        return buffer.use {
            val bitmap =
                HiddenApi.captureBitmap.invoke(result) as Bitmap?
                    ?: throw Rejected("screenshotUnavailable", "Work display capture returned no Bitmap")
            try {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    ?: throw Rejected("screenshotUnavailable", "Work display software copy failed")
            } finally {
                bitmap.recycle()
            }
        }
    }

    fun close(deadline: Long) {
        var failure: Exception? = null

        fun release(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        if (listenerAttached) {
            release {
                reader?.setOnImageAvailableListener(null, null)
                listenerAttached = false
            }
        }
        release {
            if (virtual != null) {
                val manager = context.getSystemService(DisplayManager::class.java)
                confirmWorkDisplayRemoval(displayId, { manager.getDisplay(displayId) != null }) { virtual?.release() }
                virtual = null
            }
        }
        val callbacks = consumer
        callbacks?.takeIf { it.isAlive }?.quitSafely()
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining > 0L) callbacks?.join(remaining)
        if (callbacks?.isAlive == true) {
            val error = Rejected("uiCleanup", "Work display image consumer did not stop; reader remains owned")
            failure?.let(error::addSuppressed)
            throw error
        }
        consumer = null
        if (virtual == null) {
            release {
                reader?.close()
                reader = null
            }
        }
        failure?.let { error ->
            throw Rejected("uiCleanup", (listOf(error) + error.suppressed.toList()).joinToString("; ") { message(it) })
        }
    }

    private companion object {
        const val MAX_IMAGES = 3
    }
}

internal fun confirmWorkDisplayRemoval(
    displayId: Int,
    present: () -> Boolean,
    release: () -> Unit,
) {
    if (!present()) return
    release()
    if (present()) {
        throw Rejected("uiCleanup", "Work display $displayId is still present in DisplayManager")
    }
}
