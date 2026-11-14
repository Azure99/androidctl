package com.rainng.androidctl

import android.content.Context
import android.os.Process
import android.view.InputEvent
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException

// The PM supplies full UIDs for the supported user, including shared-UID packages.
internal class AppInput(
    context: Context,
    private val ui: UiBackend,
) {
    private val ownPackage = context.packageName
    private val ownUid by lazy { context.applicationInfo.uid }
    fun requireExternalPackage(packageName: String?) {
        externalUid(packageName)
    }

    @Suppress("DEPRECATION")
    private fun externalUid(packageName: String?): Int =
        inputUid(packageName, ownPackage, ownUid) { ui.packages.getApplicationInfo(it, 0).uid }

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
