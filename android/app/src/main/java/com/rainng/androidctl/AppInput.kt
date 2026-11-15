package com.rainng.androidctl

import android.content.Context
import android.os.Process
import android.view.InputEvent
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException

internal data class InputTarget(
    val packageName: String?,
    val uid: Int,
    val source: String,
    val displayId: Int,
    val userId: Int,
) {
    fun json(): JSONObject = json("package" to packageName, "uid" to uid, "source" to source, "displayId" to displayId, "userId" to userId)
}

internal object InputRequest {
    fun validate(
        command: String,
        args: JSONObject,
    ) {
        KeyPlan.validate(command, args)
    }
}

// The PM supplies full UIDs for the supported user, including shared-UID packages.
internal class AppInput(
    context: Context,
    private val ui: UiBackend,
) {
    private val ownPackage = context.packageName
    private val ownUid by lazy { context.applicationInfo.uid }

    fun target(
        packageName: String?,
        source: String,
        displayId: Int,
        userId: Int,
    ): InputTarget {
        if (userId != 0) throw Rejected("userScope", "App input requires user 0")
        val uid = externalUid(packageName)
        return InputTarget(requireNotNull(packageName), uid, source, displayId, userId)
    }

    fun requireExternalPackage(packageName: String?) {
        externalUid(packageName)
    }

    @Suppress("DEPRECATION")
    private fun externalUid(packageName: String?): Int =
        inputUid(packageName, ownPackage, ownUid) { ui.packages.getApplicationInfo(it, 0).uid }

    fun sender(targetUid: Int): InputSender {
        val binder = HiddenApi.serviceBinder.invoke(null, "input") ?: throw Rejected("inputUnavailable", "Input service is unavailable")
        val service =
            HiddenApi.inputInterface.invoke(null, binder) ?: throw Rejected("inputUnavailable", "Input service interface is unavailable")
        // Resolve the method before entering a dispatch boundary.
        return InputSender(service, targetUid, HiddenApi.targetedInput)
    }
}

internal fun coordinateTarget(
    ownPackage: String,
    displayId: Int,
    userId: Int,
    liveTasks: () -> List<LiveTaskFact>,
): InputTarget {
    val protected = liveTasks().any { it.displayId == displayId && it.visible && it.containsPackage(ownPackage) }
    if (protected) throw Rejected("protected", "Coordinate input is blocked while a visible target-display task identifies AndroidCtl")
    return InputTarget(null, Process.INVALID_UID, "coordinates", displayId, userId)
}

internal fun inputUid(
    packageName: String?,
    ownPackage: String,
    ownUid: Int,
    lookup: (String) -> Int,
): Int {
    requireExternalRoot(packageName, ownPackage)
    val uid = lookup(requireNotNull(packageName))
    if (uid == ownUid) throw Rejected("protected", "App input cannot target the AndroidCtl App UID")
    return uid
}

internal class InputSender(
    private val service: Any,
    private val targetUid: Int,
    private val method: java.lang.reflect.Method,
) {
    fun send(
        event: InputEvent,
        mode: Int,
    ): InputReceipt =
        try {
            InputReceipt(attempted = true, returned = method.invoke(service, event, mode, targetUid) as Boolean)
        } catch (error: InvocationTargetException) {
            val cause = error.targetException
            InputReceipt(attempted = true, mismatch = isTargetMismatch(cause, Process.myPid(), targetUid), error = problem(cause))
        } catch (error: IllegalAccessException) {
            InputReceipt(error = problem(error))
        } catch (error: IllegalArgumentException) {
            // Method.invoke rejected its local arguments before calling the Binder proxy.
            InputReceipt(error = problem(error))
        } catch (error: Exception) {
            InputReceipt(attempted = true, error = problem(error))
        }

    companion object {
        const val ASYNC = 0
        const val WAIT_FOR_RESULT = 1
    }
}

internal fun isTargetMismatch(
    error: Throwable,
    pid: Int,
    uid: Int,
): Boolean =
    uid != Process.INVALID_UID &&
        error is IllegalArgumentException &&
        error.message == "Targeted input event injection from pid $pid was not directed at a window owned by uid $uid."

internal data class InputReceipt(
    val attempted: Boolean = false,
    val returned: Boolean? = null,
    val mismatch: Boolean = false,
    val error: JSONObject? = null,
) {
    val mayHaveSent: Boolean get() = attempted && !mismatch

    fun json(
        action: Int,
        mode: Int,
    ): JSONObject =
        json("action" to action, "mode" to mode, "attempted" to attempted).apply {
            returned?.let { put("returned", it) }
            if (mismatch) put("targetMismatch", true)
            error?.let { put("error", copy(it)) }
        }
}
