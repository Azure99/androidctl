package com.rainng.androidctl

import android.app.UiAutomation
import android.content.Context
import android.graphics.Matrix
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.util.SparseArray
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.util.size
import org.json.JSONArray
import org.json.JSONObject

internal class AccessibilityConnection(
    automation: UiAutomation,
    private val context: Context,
    generation: Int,
    private val displayId: Int,
) {
    private val connectionId = HiddenApi.automationConnectionId.invoke(automation) as Int
    private val connection =
        HiddenApi.clientConnection.invoke(null, connectionId)
            ?: throw Rejected("backendConnection", "The UI service connection is unavailable")
    val signals = UiSignals(generation, context.packageName)

    init {
        // App events and late prefetch callbacks must not supply a previous observation.
        val cache =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                HiddenApi.automationCache.invoke(automation)
            } else {
                HiddenApi.clientCache.invoke(null, connectionId)
            } ?: throw Rejected("backendCache", "The UI node cache cannot be configured")
        HiddenApi.method(cache.javaClass, "setEnabled", Boolean::class.javaPrimitiveType!!).invoke(cache, false)
        val connectedSignals = signals
        automation.setOnAccessibilityEventListener { event ->
            connectedSignals.receive(event)
        }
    }

    fun beginCheck(window: Int?): UiCheck = UiCheck(signals, signals.beforeCheck(window, displayId))

    fun collection(
        budget: UiBudget,
        until: Long,
    ): CollectionNodes = CollectionNodes(connection, connectionId, until, budget)

    @Suppress("DEPRECATION")
    fun windows(): List<AccessibilityWindowInfo> {
        val all =
            HiddenApi.windows.invoke(connection) as? SparseArray<*>
                ?: throw Rejected("windowsUnavailable", "Fresh window enumeration failed")
        var selected = emptyList<AccessibilityWindowInfo>()
        for (index in 0 until all.size) {
            val windows = (all.valueAt(index) as List<*>).map { it as AccessibilityWindowInfo }
            if (all.keyAt(index) == displayId) {
                selected = windows
            } else {
                windows.forEach { it.recycle() }
            }
        }
        return requireDisplayWindowsOrRecycle(selected, displayId)
    }

    fun magnification(): JSONObject {
        val config =
            HiddenApi.magnificationConfig.invoke(connection, displayId)
                ?: throw Rejected("mappingUnknown", "Magnification state is unavailable")
        val configType = config.javaClass
        return json(
            "mode" to HiddenApi.method(configType, "getMode").invoke(config),
            "activated" to HiddenApi.method(configType, "isActivated").invoke(config),
            "scale" to HiddenApi.method(configType, "getScale").invoke(config),
        )
    }

    @Suppress("UnreachableCode") // Release bytecode retains each malformed-field rejection and the valid mapping path.
    fun transformation(window: Int): JSONObject {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val spec =
            HiddenApi.windowTransformation.invoke(manager, window)
                ?: throw Rejected("mappingUnknown", "Window transformation is unavailable")
        val matrix =
            HiddenApi.field(spec.javaClass, "transformationMatrix").get(spec) as? FloatArray
                ?: throw Rejected("mappingUnknown", "Window transformation matrix is unavailable")
        if (matrix.size != MATRIX_SIZE ||
            matrix.any { !it.isFinite() }
        ) {
            throw Rejected("mappingUnknown", "Invalid window transformation matrix")
        }
        if (!Matrix().apply { setValues(matrix) }.invert(Matrix())) {
            throw Rejected("mappingUnknown", "Window transformation is not invertible")
        }
        val magnification =
            HiddenApi.field(spec.javaClass, "magnificationSpec").get(spec)
                ?: throw Rejected("mappingUnknown", "Window magnification is unavailable")
        val fields = listOf("scale", "offsetX", "offsetY").map { HiddenApi.field(magnification.javaClass, it).getFloat(magnification) }
        if (fields.any { !it.isFinite() }) throw Rejected("mappingUnknown", "Invalid window magnification")
        return json("matrix" to JSONArray(matrix.toList()), "magnification" to JSONArray(fields))
    }

    @Suppress("DEPRECATION") // Android's callback API uses the Java thread ID.
    fun action(
        target: AccessibilityNodeInfo,
        action: Int,
        arguments: Bundle?,
        budget: UiBudget,
        dispatching: () -> Unit,
    ): ActionReceipt {
        budget.check()
        val callback = ActionCallback(budget)
        val source = HiddenApi.sourceNodeId.invoke(target) as Long
        val proxy = HiddenApi.callbackInterface.invoke(null, callback)
        val method = HiddenApi.performAction
        return try {
            dispatching()
            val acceptance =
                try {
                    val accepted =
                        method.invoke(
                            connection,
                            target.windowId,
                            source,
                            action,
                            arguments,
                            ACTION_INTERACTION,
                            proxy,
                            Thread.currentThread().id,
                        ) as Boolean
                    ActionAcceptance.Accepted(accepted)
                } catch (error: Exception) {
                    ActionAcceptance.Failed(problem(error))
                }
            callback.awaitResult(acceptance)
        } finally {
            callback.finish()
        }
    }

    private companion object {
        const val MATRIX_SIZE = 9
    }
}

@Suppress("DEPRECATION")
internal fun requireDisplayWindowsOrRecycle(
    windows: List<AccessibilityWindowInfo>,
    displayId: Int,
): List<AccessibilityWindowInfo> {
    for (window in windows) {
        val actualDisplayId = window.displayId
        if (actualDisplayId != displayId) {
            windows.forEach { it.recycle() }
            throw Rejected(
                "windowsUnavailable",
                "Window enumeration for display $displayId contains a window from display $actualDisplayId",
            )
        }
    }
    return windows
}

private class ActionCallback(
    budget: UiBudget,
) : Binder() {
    private val transaction = HiddenApi.actionTransaction.getInt(null)
    private val response = ActionReply(budget.deadline, budget::currentTime)

    override fun onTransact(
        code: Int,
        data: Parcel,
        reply: Parcel?,
        flags: Int,
    ): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(HiddenApi.CALLBACK_DESCRIPTOR)
            return true
        }
        if (code != transaction) return super.onTransact(code, data, reply, flags)
        response.receive {
            data.enforceInterface(HiddenApi.CALLBACK_DESCRIPTOR)
            val performed = data.readInt() != 0
            checkActionCallbackLayout(data.readInt(), data.dataAvail())
            performed
        }
        return true
    }

    fun awaitResult(acceptance: ActionAcceptance): ActionReceipt = response.awaitResult(acceptance)

    fun finish() = response.finish()
}
