@file:Suppress("MatchingDeclarationName") // Shared live task facts and inspection belong together.

package com.rainng.androidctl

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

@Suppress("LongParameterList") // These are the distinct current leaf identity sources supplied by TaskInfo.
internal data class LiveTaskFact(
    val taskId: Int,
    val userId: Int,
    val displayId: Int,
    val visible: Boolean,
    val baseActivity: String?,
    val topActivity: String?,
    val realActivity: String?,
    val origActivity: String?,
    val baseIntentComponent: String?,
    val topActivityInfo: ActivityInfoFact?,
    val rootAffinity: String? = null,
    val windowingMode: Int = 1,
    val activityType: Int = 1,
    val forcedHidden: Boolean? = null,
    val rootAffinitySource: String? = null,
    val affinityIntentComponent: String? = null,
    val documentTask: Boolean = false,
    val focused: Boolean = false,
) {
    val rootAffinityKnown: Boolean get() = rootAffinitySource != null

    fun json(): JSONObject =
        json(
            "taskId" to taskId,
            "userId" to userId,
            "displayId" to displayId,
            "visible" to visible,
            "baseActivity" to baseActivity?.let(::activityText),
            "topActivity" to topActivity?.let(::activityText),
            "realActivity" to realActivity?.let(::activityText),
            "origActivity" to origActivity?.let(::activityText),
            "baseIntentComponent" to baseIntentComponent?.let(::activityText),
            "topActivityInfo" to topActivityInfo?.json("live.topActivityInfo"),
        )

    fun containsPackage(name: String): Boolean =
        listOf(baseActivity, topActivity, realActivity, origActivity, baseIntentComponent).any { componentPackage(it) == name } ||
            topActivityInfo?.packageName == name

    fun hasTaskIdentity(name: String): Boolean = taskIdentityComponent(name) != null

    fun taskIdentityComponent(name: String): String? =
        listOf(baseActivity, realActivity, origActivity, baseIntentComponent).firstOrNull { componentPackage(it) == name }
}

internal fun liveActivityTasks(
    context: Context,
    current: () -> Unit,
): List<LiveTaskFact> {
    current()
    if (context.checkSelfPermission("android.permission.REAL_GET_TASKS") != PackageManager.PERMISSION_GRANTED) {
        throw Rejected("taskPreflightUnknown", "Complete live task inspection requires REAL_GET_TASKS for the shell worker")
    }
    val service = HiddenApi.activityService.invoke(null)
    val values = HiddenApi.liveTasks.invoke(service, Int.MAX_VALUE, false, false, android.view.Display.INVALID_DISPLAY) as List<*>
    val facts =
        values.map { raw ->
            val task = requireNotNull(raw)

            fun field(name: String): Any? = HiddenApi.field(task.javaClass, name).get(task)
            val info = field("topActivityInfo") as ActivityInfo?
            LiveTaskFact(
                field("taskId") as Int,
                field("userId") as Int,
                field("displayId") as Int,
                field("isVisible") as Boolean,
                (field("baseActivity") as ComponentName?)?.flattenToString(),
                (field("topActivity") as ComponentName?)?.flattenToString(),
                (field("realActivity") as ComponentName?)?.flattenToString(),
                (field("origActivity") as ComponentName?)?.flattenToString(),
                (field("baseIntent") as android.content.Intent).component?.flattenToString(),
                info?.let { ActivityInfoFact(it.packageName, it.name, it.targetActivity, it.applicationInfo?.uid) },
                windowingMode = task.javaClass.getMethod("getWindowingMode").invoke(task) as Int,
                activityType = task.javaClass.getMethod("getActivityType").invoke(task) as Int,
                focused = field("isFocused") as Boolean,
                documentTask =
                    (field("baseIntent") as android.content.Intent).flags and android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT != 0,
            )
        }
    current()
    return facts
}

internal fun componentPackage(component: String?): String? = component?.takeIf { '/' in it }?.substringBefore('/')

internal fun virtualActivityPreflight(
    live: List<LiveTaskFact>,
    name: String,
    displayId: Int,
): JSONObject {
    val conflicts = activityTaskConflicts(live, name, displayId)
    val shown = boundedActivityFacts(conflicts.map(LiveTaskFact::json))
    return json(
        "state" to if (conflicts.isEmpty()) "clear" else "conflict",
        "source" to "getTasks",
        "liveCount" to live.size,
        "conflicts" to shown,
        "conflictsOmitted" to conflicts.size - shown.length(),
    )
}

internal fun activityTaskConflicts(
    live: List<LiveTaskFact>,
    name: String,
    displayId: Int,
): List<LiveTaskFact> = live.filter { it.userId == 0 && it.displayId != displayId && it.hasTaskIdentity(name) }

internal fun activityLanding(
    live: List<LiveTaskFact>,
    packageName: String,
    uid: Int?,
    displayId: Int,
    permissionPrompts: () -> List<ActivityInfoFact>,
): JSONObject {
    val visible = live.filter { it.userId == 0 && it.visible }
    val matching =
        visible.filter {
            it.topActivityInfo?.packageName == packageName &&
                uid != null &&
                it.topActivityInfo.uid == uid
        }
    val direct = matching.filter { it.displayId == displayId }
    val covered =
        if (direct.isEmpty()) {
            permissionCoveredTasks(visible, packageName, displayId, permissionPrompts)
        } else {
            emptyList()
        }
    val onTarget = direct + covered
    val otherVisible = visible - onTarget.toSet()
    val shown = boundedActivityFacts(otherVisible.map(::visibleTaskFact))
    return json(
        "state" to
            when {
                onTarget.isNotEmpty() -> "observed"
                matching.isNotEmpty() -> "elsewhere"
                else -> "unknown"
            },
        "source" to "getTasks",
        "matchingTaskCount" to onTarget.size,
        "matchingTasks" to
            JSONArray(
                onTarget.map { task ->
                    visibleTaskFact(task).apply {
                        if (task in covered) {
                            put("confirmation", "permissionPrompt")
                            put("taskIdentityComponent", activityText(requireNotNull(task.taskIdentityComponent(packageName))))
                        }
                    }
                },
            ),
        "visibleTasks" to shown,
        "visibleTasksOmitted" to otherVisible.size - shown.length(),
    )
}

private fun permissionCoveredTasks(
    visible: List<LiveTaskFact>,
    packageName: String,
    displayId: Int,
    permissionPrompts: () -> List<ActivityInfoFact>,
): List<LiveTaskFact> {
    val candidates =
        visible.filter {
            it.displayId == displayId &&
                it.hasTaskIdentity(packageName) &&
                it.topActivityInfo != null &&
                it.topActivityInfo.packageName != packageName
        }
    if (candidates.isEmpty()) return emptyList()
    val prompts = permissionPrompts()
    return candidates.filter { task ->
        prompts.any { prompt ->
            prompt.uid != null && task.topActivityInfo?.uid == prompt.uid && task.topActivityInfo.actualComponent == prompt.actualComponent
        }
    }
}

internal fun visibleTaskFact(task: LiveTaskFact): JSONObject =
    json(
        "taskId" to task.taskId,
        "userId" to task.userId,
        "displayId" to task.displayId,
        "package" to task.topActivityInfo?.packageName?.let(::activityText),
        "uid" to task.topActivityInfo?.uid,
        "activity" to task.topActivityInfo?.actualComponent?.let(::activityText),
    )

internal const val ACTIVITY_FACT_COUNT = 8
private const val ACTIVITY_FACT_BYTES = 8192

internal fun boundedActivityFacts(values: List<JSONObject>): JSONArray {
    val result = JSONArray()
    for (value in values.take(ACTIVITY_FACT_COUNT)) {
        val next = JSONArray(result.toString()).put(value)
        if (next.toString().toByteArray().size > ACTIVITY_FACT_BYTES) break
        result.put(value)
    }
    return result
}
