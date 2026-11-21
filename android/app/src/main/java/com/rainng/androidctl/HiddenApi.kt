package com.rainng.androidctl

import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.InputEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/*
 * Reflected platform interfaces. Versions below identify inspected declarations, not device,
 * permission or OEM guarantees. Java public does not imply an ordinary SDK API.
 * A14/15/16 observation sources: AOSP 6e47c707/cc8bb195/99b01a65; SDK36: base API36 rev1.
 * Other AOSP versions are stated per group; implementations outside this object stay with callers.
 * IASC = android.accessibilityservice.IAccessibilityServiceConnection;
 * Callback = android.view.accessibility.IAccessibilityInteractionConnectionCallback.
 *
 * Non-SDK members (static members are marked):
 * - android.app.ActivityTaskManager: static supportsMultiWindow(Context): boolean and
 *   getService(): IActivityTaskManager. WorkDisplay preflight; ActivityLaunch/ActivityTasks/
 *   DisplayTasks inspect, launch and return tasks. [AOSP14 r1]
 * - android.app.UiAutomationConnection(); UiAutomation(Looper,IUiAutomationConnection);
 *   UiAutomation.getConnectionId(): int, connectWithTimeout(int,long): void, disconnect(): void,
 *   private mRemoteCallbackThread: HandlerThread. UiBackend/AccessibilityConnection lifecycle.
 *   [AOSP14/15/16] UiAutomation.getCache(): AccessibilityCache is present only in inspected
 *   A15/16; the API34 branch uses the client cache instead.
 * - android.view.accessibility.AccessibilityInteractionClient: static getConnection(int): IASC,
 *   getCache(int): AccessibilityCache; AccessibilityCache.setEnabled(boolean): void.
 *   AccessibilityConnection connects and disables the node cache. [AOSP14/15/16]
 * - AccessibilityNodeInfo.getSourceNodeId(): long, getChildId(int): long,
 *   setConnectionId(int): void, setSealed(boolean): void; static final LEASHED_NODE_ID: long.
 *   NodeFacts/CollectionNodes/AccessibilityConnection/FocusedInput use node identity and reads.
 *   [android.view.accessibility, AOSP14/15/16]
 * - IASC.getWindows(): AccessibilityWindowInfo.WindowListSparseArray,
 *   getMagnificationConfig(int): android.accessibilityservice.MagnificationConfig,
 *   findAccessibilityNodeInfoByAccessibilityId(int,long,int,Callback,int,long,Bundle): String[],
 *   performAccessibilityAction(int,long,int,Bundle,int,Callback,long): boolean.
 *   AccessibilityConnection/CollectionNodes enumerate, collect and act. [AOSP14/15/16 AIDL]
 * - Callback.Stub: static asInterface(IBinder): Callback; static final int TRANSACTION_ members for
 *   setFindAccessibilityNodeInfoResult(AccessibilityNodeInfo,int),
 *   setPrefetchAccessibilityNodeInfoResult(List<AccessibilityNodeInfo>,int),
 *   setPerformAccessibilityActionResult(boolean,int). AccessibilityConnection/CollectionNodes
 *   use generated AIDL members, not fixed transaction numbers. [AOSP14/15/16 AIDL]
 * - android.view.accessibility.AccessibilityManager.getWindowTransformationSpec(int):
 *   IAccessibilityManager.WindowTransformationSpec. AccessibilityConnection coordinates. [SDK36]
 *   WindowTransformationSpec.transformationMatrix: float[], magnificationSpec: MagnificationSpec
 *   are declared in IAccessibilityManager AIDL [AOSP14/15/16 revisions above, A17 r1].
 *   android.view.MagnificationSpec.scale/offsetX/offsetY: float. [SDK36]
 * - android.view.InputEvent.setDisplayId(int): void [SDK36];
 *   android.hardware.input.IInputManager.Stub: static asInterface(IBinder): IInputManager;
 *   IInputManager.injectInputEventToTarget(InputEvent,int,int): boolean [AOSP14 service override].
 *   AppInput/KeySequence/PointerGesture/SystemActions/UiBackend send input and wake.
 * - android.app.IActivityTaskManager.getTasks(int,boolean,boolean,int): List<ActivityManager.RunningTaskInfo>;
 *   startActivityAsUser(IApplicationThread,String,String,Intent,String,IBinder,String,int,int,
 *   ProfilerInfo,Bundle,int): int. ActivityTasks/ActivityLaunch. [AOSP14 r1;
 *   startActivityAsUser also inspected in A17]
 * - android.app.TaskInfo.userId/displayId: int, isVisible/isFocused: boolean, realActivity: ComponentName,
 *   topActivityInfo: ActivityInfo. ActivityTasks reads these; WorkTaskPlatform reads recent userId.
 *   [SDK36; public fields separately below]
 * - IActivityTaskManager.getAllRootTaskInfos(), moveRootTaskToDisplay(int,int), removeTask(int),
 *   registerTaskStackListener(ITaskStackListener), unregisterTaskStackListener(ITaskStackListener).
 *   ITaskStackListener.Stub supplies onTaskRemoved/onTaskDisplayChanged/onTaskMovedToFront transaction metadata.
 *   WorkTaskPlatform reads callback facts and moves user-0 tasks as the shell worker. [AOSP14–16]
 * - WindowContainerTransaction.setHidden(WindowContainerToken,boolean), reorder(token,boolean),
 *   WindowOrganizer.applyTransaction(WindowContainerTransaction). WorkTaskPlatform hides, orders
 *   and unhides the original task token; it never relaunches a task for return. [AOSP14–16]
 * - android.app.AppGlobals: static getPackageManager(): IPackageManager [SDK36];
 *   android.content.pm.IPackageManager.resolveIntent(Intent,String,long,int): ResolveInfo,
 *   queryIntentActivities(Intent,String,long,int): ParceledListSlice [AOSP14 AIDL];
 *   PackageManager.getPermissionControllerPackageName(): String [SDK36 SystemApi/TestApi].
 *   ActivityLaunch resolves handlers and permission prompts.
 * - android.content.pm.BaseParceledListSlice.getList(): List<T>, inherited by ParceledListSlice.
 *   ActivityLaunch candidates and NotificationAccess notifications share this metadata. [SDK36]
 * - android.os.ServiceManager: static getService(String): IBinder [SDK36]; IWindowManager.Stub
 *   and android.app.trust.ITrustManager.Stub: static asInterface(IBinder) returns their interface.
 *   Services for input/clipboard/notifications/capture; WorkerService monitors activity.
 *   android.app.ActivityManager: static getCurrentUser(): int. DeviceFacts/UiBackend. [AOSP14, SDK36]
 * - android.view.IWindowManager.isKeyguardLocked(): boolean, isKeyguardSecure(int): boolean
 *   [AOSP14 r1]; ITrustManager.isDeviceLocked(int,int): boolean [AOSP14/15/16; second argument
 *   changes from displayId to deviceId, callers pass 0]. DeviceFacts/ClipboardAccess read lock state.
 * - IWindowManager.captureDisplay(int,CaptureArgs,ScreenCaptureListener): void;
 *   capture owner: static createSyncCaptureListener(): SynchronousScreenCaptureListener;
 *   listener.getBuffer(): ScreenshotHardwareBuffer; buffer.getHardwareBuffer(): HardwareBuffer,
 *   asBitmap(): Bitmap. WorkDisplay capture. [AOSP14/15/16 android.window.ScreenCapture;
 *   A17 r1 ScreenCaptureInternal; CaptureArgs.declaringClass selects the actual owner]
 * - android.app.INotificationManager.Stub / android.service.notification.INotificationListener.Stub:
 *   static asInterface(IBinder) returns their interface; manager.registerListener(INotificationListener,
 *   ComponentName,int): void, unregisterListener(INotificationListener,int): void,
 *   getActiveNotificationsFromListener(INotificationListener,String[],int): ParceledListSlice.
 *   NotificationAccess registration/read/cleanup. [manager AOSP14/15/16, listener A16 AIDL]
 *   NotificationListenerService: static final TRIM_FULL: int [AOSP16 hidden/removed SystemApi];
 *   android.os.UserHandle.getIdentifier(): int [SDK36 SystemApi]. NotificationAccess requests TRIM_FULL;
 *   NotificationOperations filters users.
 * - android.content.IClipboard.Stub: static asInterface(IBinder): IClipboard;
 *   getPrimaryClip(String,String,int,int): ClipData, setPrimaryClip(ClipData,String,String,int,int):
 *   void, clearPrimaryClip(String,String,int,int): void. ClipboardAccess explicit read/write. [AOSP14]
 * - com.android.internal.app.IAppOpsService.Stub: static asInterface(IBinder): IAppOpsService;
 *   noteOperation(int,int,String,String,boolean,String,boolean): SyncNotedAppOp [AOSP14/15/16/17];
 *   android.app.SyncNotedAppOp.getOpMode(): int [SDK36]; AppOpsManager: static final
 *   OP_READ_CLIPBOARD: int [AOSP14/16/17]. ClipboardAccess classifies a null read, not a nonempty set.
 * - android.hardware.display.DisplayManager: static final int VIRTUAL_DISPLAY_FLAG_ prefixes
 *   SUPPORTS_TOUCH/TRUSTED/OWN_FOCUS/STEAL_TOP_FOCUS_DISABLED/OWN_DISPLAY_GROUP/ALWAYS_UNLOCKED
 *   [AOSP14 r1, SDK36]; android.view.Display: static final int FLAG_ prefixes
 *   TRUSTED/OWN_FOCUS/STEAL_TOP_FOCUS_DISABLED [AOSP14/15, SDK36]. WorkDisplay requests/checks flags.
 * - android.os.IPowerManager.Stub.asInterface(IBinder): IPowerManager;
 *   IPowerManager.isDisplayInteractive(int): boolean; PowerManager.newWakeLock(int,String,int):
 *   WakeLock. DeviceFacts and WorkDisplay address one display group. [AOSP14, SDK36]
 * - android.view.DisplayInfo(), Display.getDisplayInfo(DisplayInfo): boolean,
 *   DisplayInfo.displayGroupId: int; Display.FLAG_ALWAYS_UNLOCKED: int. DeviceFacts reads actual
 *   grouping and lock policy after display creation. [AOSP14, SDK36]
 *
 * Ordinary public SDK members accessed reflectively [SDK36 source and public android.jar]:
 * - MagnificationConfig.getMode(): int, isActivated(): boolean, getScale(): float.
 *   AccessibilityConnection; obtaining the config through IASC remains non-SDK.
 * - TaskInfo.taskId: int, baseActivity/topActivity/origActivity: ComponentName, baseIntent: Intent.
 *   ActivityTasks; the separate public isVisible() method does not expose the isVisible field.
 * - DisplayManager: static final int VIRTUAL_DISPLAY_FLAG_PUBLIC and _OWN_CONTENT_ONLY. WorkDisplay.
 */

// Resolve metadata on demand; callers still acquire thread-bound clients and live services.
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
internal object HiddenApi {
    val powerInterface: Method by lazy {
        Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", IBinder::class.java)
    }
    val displayInteractive: Method by lazy {
        Class.forName("android.os.IPowerManager").getMethod("isDisplayInteractive", Int::class.javaPrimitiveType)
    }
    val displayWakeLock: Method by lazy {
        PowerManager::class.java.getMethod("newWakeLock", Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType)
    }
    private val displayInfo: Class<*> by lazy { Class.forName("android.view.DisplayInfo") }
    val displayInfoConstructor: Constructor<*> by lazy { displayInfo.getConstructor() }
    val getDisplayInfo: Method by lazy { Display::class.java.getMethod("getDisplayInfo", displayInfo) }
    val displayGroupId: Field by lazy { displayInfo.getField("displayGroupId") }
    val alwaysUnlockedFlag: Int by lazy { Display::class.java.getField("FLAG_ALWAYS_UNLOCKED").getInt(null) }

    val supportsMultiWindow: Method by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("supportsMultiWindow", Context::class.java)
    }
    const val NOTIFICATION_LISTENER_DESCRIPTOR = "android.service.notification.INotificationListener"
    private val notificationManager: Class<*> by lazy { Class.forName("android.app.INotificationManager") }
    private val notificationListener: Class<*> by lazy { Class.forName(NOTIFICATION_LISTENER_DESCRIPTOR) }
    val notificationInterface: Method by lazy {
        Class.forName("android.app.INotificationManager\$Stub").getMethod("asInterface", IBinder::class.java)
    }
    val notificationListenerInterface: Method by lazy {
        Class.forName("$NOTIFICATION_LISTENER_DESCRIPTOR\$Stub").getMethod("asInterface", IBinder::class.java)
    }
    val registerNotificationListener: Method by lazy {
        notificationManager.getMethod("registerListener", notificationListener, ComponentName::class.java, Int::class.javaPrimitiveType)
    }
    val unregisterNotificationListener: Method by lazy {
        notificationManager.getMethod("unregisterListener", notificationListener, Int::class.javaPrimitiveType)
    }
    val activeNotifications: Method by lazy {
        notificationManager.getMethod(
            "getActiveNotificationsFromListener",
            notificationListener,
            Array<String>::class.java,
            Int::class.javaPrimitiveType,
        )
    }
    val parceledListContents: Method by lazy { Class.forName("android.content.pm.ParceledListSlice").getMethod("getList") }
    val notificationTrimFull: Int by lazy {
        Class.forName("android.service.notification.NotificationListenerService").getField("TRIM_FULL").getInt(null)
    }
    const val CALLBACK_DESCRIPTOR = "android.view.accessibility.IAccessibilityInteractionConnectionCallback"

    private val node = AccessibilityNodeInfo::class.java
    private val client: Class<*> by lazy { Class.forName("android.view.accessibility.AccessibilityInteractionClient") }
    private val service: Class<*> by lazy { Class.forName("android.accessibilityservice.IAccessibilityServiceConnection") }
    private val callback: Class<*> by lazy { Class.forName(CALLBACK_DESCRIPTOR) }
    private val callbackStub: Class<*> by lazy { Class.forName("$CALLBACK_DESCRIPTOR\$Stub") }
    private val automationConnection: Class<*> by lazy { Class.forName("android.app.UiAutomationConnection") }
    private val windowManager: Class<*> by lazy { Class.forName("android.view.IWindowManager") }
    private val trustManager: Class<*> by lazy { Class.forName("android.app.trust.ITrustManager") }

    val sourceNodeId: Method by lazy { node.getMethod("getSourceNodeId") }
    val childId: Method by lazy { node.getMethod("getChildId", Int::class.javaPrimitiveType) }
    val leashedNodeId: Field by lazy { node.getDeclaredField("LEASHED_NODE_ID").apply { isAccessible = true } }
    val setNodeConnection: Method by lazy { node.getMethod("setConnectionId", Int::class.javaPrimitiveType) }
    val setNodeSealed: Method by lazy { node.getMethod("setSealed", Boolean::class.javaPrimitiveType) }
    val clientConnection: Method by lazy { client.getMethod("getConnection", Int::class.javaPrimitiveType) }
    val clientCache: Method by lazy { client.getMethod("getCache", Int::class.javaPrimitiveType) }

    val newAutomationConnection: Constructor<*> by lazy { automationConnection.getConstructor() }
    val newAutomation: Constructor<UiAutomation> by lazy {
        UiAutomation::class.java.getConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
    }
    val automationConnectionId: Method by lazy { UiAutomation::class.java.getMethod("getConnectionId") }
    val automationCache: Method by lazy { UiAutomation::class.java.getMethod("getCache") }
    val connectWithTimeout: Method by lazy {
        UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
    }
    val disconnect: Method by lazy { UiAutomation::class.java.getMethod("disconnect") }
    val remoteCallbackThread: Field by lazy {
        UiAutomation::class.java
            .getDeclaredField(
                "mRemoteCallbackThread",
            ).apply { isAccessible = true }
    }
    val windows: Method by lazy { service.getMethod("getWindows") }
    val magnificationConfig: Method by lazy { service.getMethod("getMagnificationConfig", Int::class.javaPrimitiveType) }
    val windowTransformation: Method by lazy {
        AccessibilityManager::class.java.getMethod(
            "getWindowTransformationSpec",
            Int::class.javaPrimitiveType,
        )
    }
    val callbackInterface: Method by lazy { callbackStub.getMethod("asInterface", IBinder::class.java) }
    val nodeTransaction: Field by lazy {
        callbackStub.getDeclaredField("TRANSACTION_setFindAccessibilityNodeInfoResult").apply { isAccessible = true }
    }
    val prefetchTransaction: Field by lazy {
        callbackStub.getDeclaredField("TRANSACTION_setPrefetchAccessibilityNodeInfoResult").apply { isAccessible = true }
    }
    val findNode: Method by lazy {
        service.getMethod(
            "findAccessibilityNodeInfoByAccessibilityId",
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            callback,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Bundle::class.java,
        )
    }
    val actionTransaction: Field by lazy {
        callbackStub.getDeclaredField("TRANSACTION_setPerformAccessibilityActionResult").apply { isAccessible = true }
    }
    val performAction: Method by lazy {
        service.getMethod(
            "performAccessibilityAction",
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Bundle::class.java,
            Int::class.javaPrimitiveType,
            callback,
            Long::class.javaPrimitiveType,
        )
    }

    val displayId: Method by lazy { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }
    val inputInterface: Method by lazy {
        Class.forName("android.hardware.input.IInputManager\$Stub").getMethod("asInterface", IBinder::class.java)
    }
    val targetedInput: Method by lazy {
        Class.forName("android.hardware.input.IInputManager").getMethod(
            "injectInputEventToTarget",
            InputEvent::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    val activityService: Method by lazy { Class.forName("android.app.ActivityTaskManager").getMethod("getService") }
    val liveTasks: Method by lazy {
        Class.forName("android.app.IActivityTaskManager").getMethod(
            "getTasks",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    private val activityTasks: Class<*> by lazy { Class.forName("android.app.IActivityTaskManager") }
    const val TASK_STACK_LISTENER_DESCRIPTOR = "android.app.ITaskStackListener"
    private val taskListener: Class<*> by lazy { Class.forName(TASK_STACK_LISTENER_DESCRIPTOR) }
    private val taskListenerStub: Class<*> by lazy { Class.forName("$TASK_STACK_LISTENER_DESCRIPTOR\$Stub") }
    val taskListenerInterface: Method by lazy { taskListenerStub.getMethod("asInterface", IBinder::class.java) }
    val taskRemovedTransaction: Int by lazy {
        taskListenerStub.getDeclaredField("TRANSACTION_onTaskRemoved").apply { isAccessible = true }.getInt(null)
    }
    val taskDisplayChangedTransaction: Int by lazy {
        taskListenerStub.getDeclaredField("TRANSACTION_onTaskDisplayChanged").apply { isAccessible = true }.getInt(null)
    }
    val taskMovedToFrontTransaction: Int by lazy {
        taskListenerStub.getDeclaredField("TRANSACTION_onTaskMovedToFront").apply { isAccessible = true }.getInt(null)
    }
    val registerTaskListener: Method by lazy { activityTasks.getMethod("registerTaskStackListener", taskListener) }
    val unregisterTaskListener: Method by lazy { activityTasks.getMethod("unregisterTaskStackListener", taskListener) }
    val rootTaskInfos: Method by lazy { activityTasks.getMethod("getAllRootTaskInfos") }
    val moveRootTask: Method by lazy {
        activityTasks.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
    }
    val removeTask: Method by lazy { activityTasks.getMethod("removeTask", Int::class.javaPrimitiveType) }
    private val taskToken: Class<*> by lazy { Class.forName("android.window.WindowContainerToken") }
    private val windowTransaction: Class<*> by lazy { Class.forName("android.window.WindowContainerTransaction") }
    private val windowOrganizer: Class<*> by lazy { Class.forName("android.window.WindowOrganizer") }
    val newWindowTransaction: Constructor<*> by lazy { windowTransaction.getConstructor() }
    val newWindowOrganizer: Constructor<*> by lazy { windowOrganizer.getConstructor() }
    val applyWindowTransaction: Method by lazy { windowOrganizer.getMethod("applyTransaction", windowTransaction) }
    val hideTask: Method by lazy { windowTransaction.getMethod("setHidden", taskToken, Boolean::class.javaPrimitiveType) }
    val reorderTask: Method by lazy { windowTransaction.getMethod("reorder", taskToken, Boolean::class.javaPrimitiveType) }
    val packageService: Method by lazy { Class.forName("android.app.AppGlobals").getMethod("getPackageManager") }
    private val packageManager: Class<*> by lazy { Class.forName("android.content.pm.IPackageManager") }
    val resolveIntent: Method by lazy {
        packageManager.getMethod(
            "resolveIntent",
            Intent::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    val queryActivities: Method by lazy {
        packageManager.getMethod(
            "queryIntentActivities",
            Intent::class.java,
            String::class.java,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }
    val startActivity: Method by lazy {
        Class.forName("android.app.IActivityTaskManager").getMethod(
            "startActivityAsUser",
            Class.forName("android.app.IApplicationThread"),
            String::class.java,
            String::class.java,
            Intent::class.java,
            String::class.java,
            IBinder::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Class.forName("android.app.ProfilerInfo"),
            Bundle::class.java,
            Int::class.javaPrimitiveType,
        )
    }
    val currentUser: Method by lazy { Class.forName("android.app.ActivityManager").getMethod("getCurrentUser") }
    val serviceBinder: Method by lazy { Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java) }
    val windowInterface: Method by lazy { Class.forName("android.view.IWindowManager\$Stub").getMethod("asInterface", IBinder::class.java) }
    val captureDisplay: Method by lazy { windowManager.methods.single { it.name == "captureDisplay" } }
    private val captureArgumentsBuilder: Class<*> by lazy {
        captureDisplay.parameterTypes[1].declaredClasses.single { it.simpleName == "Builder" }
    }
    val newCaptureArgumentsBuilder: Constructor<*> by lazy { captureArgumentsBuilder.getConstructor() }
    val buildCaptureArguments: Method by lazy { captureArgumentsBuilder.getMethod("build") }

    // CaptureArgs remains nested in the platform capture owner across Android 14–17.
    val createSyncCaptureListener: Method by lazy {
        captureDisplay.parameterTypes[1].declaringClass.getMethod("createSyncCaptureListener")
    }

    val captureBuffer: Method by lazy { createSyncCaptureListener.returnType.getMethod("getBuffer") }
    val captureHardwareBuffer: Method by lazy { captureBuffer.returnType.getMethod("getHardwareBuffer") }
    val captureBitmap: Method by lazy { captureBuffer.returnType.getMethod("asBitmap") }
    val trustInterface: Method by lazy {
        Class
            .forName(
                "android.app.trust.ITrustManager\$Stub",
            ).getMethod("asInterface", IBinder::class.java)
    }
    val keyguardLocked: Method by lazy { windowManager.getMethod("isKeyguardLocked") }
    val keyguardSecure: Method by lazy { windowManager.getMethod("isKeyguardSecure", Int::class.javaPrimitiveType) }
    val deviceLocked: Method by lazy {
        trustManager.getMethod(
            "isDeviceLocked",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
    }

    private val methods = ConcurrentHashMap<MethodKey, Method>()
    private val fields = ConcurrentHashMap<Pair<Class<*>, String>, Field>()

    private data class MethodKey(
        val type: Class<*>,
        val name: String,
        val parameters: List<Class<*>>,
    )

    @Suppress("SpreadOperator") // Reflection takes the member signature as varargs.
    fun method(
        type: Class<*>,
        name: String,
        vararg parameters: Class<*>,
    ): Method = methods.computeIfAbsent(MethodKey(type, name, parameters.toList())) { type.getMethod(name, *parameters) }

    fun field(
        type: Class<*>,
        name: String,
    ): Field = fields.computeIfAbsent(type to name) { type.getField(name) }
}
