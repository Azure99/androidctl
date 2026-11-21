package com.rainng.androidctl

import android.annotation.SuppressLint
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
import android.os.Parcelable
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Owns the work display and draining Surface; VisualInput owns software captures. */
internal class WorkDisplay(
    private val shellContext: () -> Context,
) {
    private val context: Context get() = shellContext()
    private var reader: ImageReader? = null
    private var listenerAttached = false
    private var consumer: HandlerThread? = null
    private var virtual: VirtualDisplay? = null
    private val closeLock = ReentrantLock()

    @Volatile private var powerLock: DisplayPowerLock? = null

    @Volatile var powerGroupShared: Boolean? = null
        private set

    @Volatile private var displayGroupId: Int? = null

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
            "ADD_ALWAYS_UNLOCKED_DISPLAY",
            "WAKE_LOCK",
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
        requirePrimaryUser(deviceFacts(context))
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
                "TRUSTED",
                "OWN_FOCUS",
                "STEAL_TOP_FOCUS_DISABLED",
                "OWN_DISPLAY_GROUP",
                "ALWAYS_UNLOCKED",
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
        val mainFacts = deviceFacts(context)
        val targetFacts = deviceFacts(context, displayId)
        powerGroupShared = workDisplaySharesPowerGroup(mainFacts, targetFacts)
        displayGroupId = targetFacts.getInt("displayGroupId")
        knownPowerGroupShared = powerGroupShared
        requireAdmissionReady(mainFacts)
        actualFlags = created.display.flags
        val required =
            listOf("TRUSTED", "OWN_FOCUS", "STEAL_TOP_FOCUS_DISABLED")
                .fold(0) { flags, name -> flags or Display::class.java.getField("FLAG_$name").getInt(null) }
        if (actualFlags and required != required) {
            throw Rejected("displayUnsupported", "Work display did not retain trusted, own-focus and no-steal flags")
        }
        holdPower()
        var state = created.display.state
        while (state == Display.STATE_UNKNOWN) {
            run.checkActive()
            run.budget.pause()
            state = created.display.state
        }
        if (state != Display.STATE_ON) throw Rejected("displayUnavailable", "Created work display is not ON")
        requireInputReady(deviceFacts(context), deviceFacts(context, displayId))
    }

    fun requireAdmissionReady(main: JSONObject) {
        requirePrimaryUser(main)
        when (powerGroupShared) {
            true -> requireMainSessionReady(main, knownPowerGroupShared = true)
            false -> Unit
            null -> throw Rejected("displayUnsupported", "The work display power group has not been read")
        }
    }

    fun requireInputReady(
        main: JSONObject,
        target: JSONObject,
    ) {
        val shared = powerGroupShared ?: throw Rejected("displayUnsupported", "The work display power group has not been read")
        requireWorkDisplayReady(main, target, displayId, shared)
    }

    @Synchronized private fun holdPower() {
        val acquired = DisplayPowerLock(context, displayId)
        acquired.acquire()
        powerLock = acquired
    }

    @Synchronized fun releasePower() {
        powerLock?.release()
        powerLock = null
    }

    fun status(): JSONObject =
        json(
            "displayId" to displayId,
            "displayGroupId" to displayGroupId,
            "powerGroupShared" to powerGroupShared,
            "keepAwakeHeld" to (powerLock?.isHeld == true),
        )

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
        val arguments = HiddenApi.buildCaptureArguments.invoke(HiddenApi.newCaptureArgumentsBuilder.newInstance()) as Parcelable
        HiddenApi.captureDisplay.invoke(window, displayId, arguments, listener)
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
        val waitRemaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        if (!closeLock.tryLock(waitRemaining, TimeUnit.MILLISECONDS)) {
            throw Rejected("uiCleanup", "Work display cleanup is still running on another thread")
        }
        try {
            closeOwnedResources(deadline)
        } finally {
            closeLock.unlock()
        }
    }

    private fun closeOwnedResources(deadline: Long) {
        var failure: Exception? = null

        fun release(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        release(::releasePower)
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

    companion object {
        @Volatile var knownPowerGroupShared: Boolean? = null
            private set

        private const val MAX_IMAGES = 3
    }
}

/** A session holds one display's power group awake until its authorization ends. */
internal interface DisplayPowerHandle {
    fun release()
}

@Suppress("DEPRECATION")
internal class DisplayPowerLock(
    context: Context,
    displayId: Int,
) : DisplayPowerHandle {
    private val wakeLock =
        HiddenApi.displayWakeLock.invoke(
            context.getSystemService(PowerManager::class.java),
            PowerManager.SCREEN_DIM_WAKE_LOCK,
            "AndroidCtl:display:$displayId",
            displayId,
        ) as PowerManager.WakeLock

    val isHeld: Boolean get() = wakeLock.isHeld

    @SuppressLint("WakelockTimeout") // The session releases this running lock before authorization-end cleanup.
    fun acquire() = wakeLock.acquire()

    override fun release() = wakeLock.release()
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
