package com.rainng.androidctl

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject
import java.lang.reflect.Method

internal interface ClipboardClip {
    val itemCount: Int
    val mimeTypeCount: Int

    fun label(): String?

    fun mimeType(index: Int): String

    fun field(
        index: Int,
        name: String,
    ): String?
}

internal interface ClipboardAccess {
    fun prepareRead(): () -> ClipboardClip?

    fun prepareWrite(
        command: String,
        value: String?,
    ): () -> Unit

    fun emptyBasis(current: () -> Unit): JSONObject
}

// Resolve each requested method independently: a missing reader must not block an explicit write.
@SuppressLint("PrivateApi") // The shell worker uses the platform clipboard and synchronous AppOps Binder interfaces.
internal class AndroidClipboardAccess(
    private val context: Context,
) : ClipboardAccess {
    private val type: Class<*> by lazy { Class.forName("android.content.IClipboard") }
    private val service: Any by lazy { clipboardService("clipboard", "android.content.IClipboard") }

    override fun prepareRead(): () -> ClipboardClip? {
        val method =
            type.getMethod(
                "getPrimaryClip",
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        val remote = service
        return { (method.invoke(remote, SHELL_PACKAGE, null, 0, 0) as ClipData?)?.let(::NativeClipboardClip) }
    }

    override fun prepareWrite(
        command: String,
        value: String?,
    ): () -> Unit {
        val remote = service
        return if (command == "clipboard.set") {
            val clip = ClipData.newPlainText(null, requireNotNull(value))
            prepareSet(clip, remote)
        } else {
            val method =
                type.getMethod(
                    "clearPrimaryClip",
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            val invoke: () -> Unit = {
                method.invoke(remote, SHELL_PACKAGE, null, 0, 0)
                Unit
            }
            invoke
        }
    }

    private fun prepareSet(
        clip: ClipData,
        remote: Any,
    ): () -> Unit {
        val method =
            type.getMethod(
                "setPrimaryClip",
                ClipData::class.java,
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        val extras = clip.description.extras?.let(::PersistableBundle) ?: PersistableBundle()
        extras.putBoolean(SUPPRESS_CLIPBOARD_OVERLAY, true)
        clip.description.extras = extras
        return {
            method.invoke(remote, clip, SHELL_PACKAGE, null, 0, 0)
            Unit
        }
    }

    override fun emptyBasis(current: () -> Unit): JSONObject {
        current()
        val uid = Process.myUid()
        val facts = clipboardLockFacts(current)
        facts
            .put("callerUid", uid)
            .put("packageName", SHELL_PACKAGE)
            .put("clipboardDeviceId", 0)
            .put(
                "backgroundReadGranted",
                context.checkSelfPermission("android.permission.READ_CLIPBOARD_IN_BACKGROUND") == PackageManager.PERMISSION_GRANTED,
            )
        val supported = uid == SHELL_UID && facts.getInt("userId") == 0
        val unlocked = !facts.getBoolean("keyguardShowing") && !facts.getBoolean("deviceLocked")
        if (!supported || !unlocked || !facts.getBoolean("backgroundReadGranted")) {
            return facts.put("accepted", false)
        }
        val appOps = Class.forName("com.android.internal.app.IAppOpsService")
        val note =
            appOps.getMethod(
                "noteOperation",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                Boolean::class.javaPrimitiveType,
            )
        val mode: Method = note.returnType.getMethod("getOpMode")
        val remote = clipboardService("appops", appOps.name)
        val code = AppOpsManager::class.java.getField("OP_READ_CLIPBOARD").getInt(null)
        current()
        facts.put("noteStartedMs", SystemClock.elapsedRealtime())
        val receipt = note.invoke(remote, code, uid, SHELL_PACKAGE, null, false, null, false)
        val returned = mode.invoke(receipt) as Int
        current()
        return facts
            .put("noteReturnedMs", SystemClock.elapsedRealtime())
            .put("readMode", returned)
            .put("accepted", returned == AppOpsManager.MODE_ALLOWED)
    }
}

private class NativeClipboardClip(
    val clip: ClipData,
) : ClipboardClip {
    override val itemCount: Int get() = clip.itemCount
    override val mimeTypeCount: Int get() = clip.description.mimeTypeCount

    override fun label(): String? = clip.description.label?.toString()

    override fun mimeType(index: Int): String = clip.description.getMimeType(index)

    override fun field(
        index: Int,
        name: String,
    ): String? {
        val item = clip.getItemAt(index)
        return when (name) {
            "text" -> item.text?.toString()
            "htmlText" -> item.htmlText
            "uri" -> item.uri?.toString()
            "intent" -> item.intent?.toUri(Intent.URI_INTENT_SCHEME)
            else -> error("Unknown clipboard item field: $name")
        }
    }
}

internal fun clipboardService(
    name: String,
    descriptor: String,
): Any {
    val binder =
        HiddenApi.serviceBinder.invoke(null, name) as? IBinder ?: throw Rejected("clipboardUnavailable", "$name service is unavailable")
    return requireNotNull(Class.forName("$descriptor\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder))
}

private const val SHELL_UID = 2000
private const val SHELL_PACKAGE = "com.android.shell"
private const val SUPPRESS_CLIPBOARD_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY"
