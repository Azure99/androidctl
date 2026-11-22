package com.rainng.androidctl

import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

internal data class ActivityInfoFact(
    val packageName: String,
    val activity: String,
    val targetActivity: String? = null,
    val uid: Int? = null,
    val launchMode: Int? = null,
    val documentLaunchMode: Int? = null,
    val taskAffinity: String? = null,
) {
    val component: String get() = "$packageName/$activity"
    val actualComponent: String get() = "$packageName/${targetActivity ?: activity}"

    fun json(source: String = "IPackageManager.resolveIntent"): JSONObject =
        json(
            "component" to activityText(component),
            "targetActivity" to targetActivity?.let(::activityText),
            "uid" to uid,
            "source" to source,
        ).apply {
            launchMode?.let { put("launchMode", it) }
            documentLaunchMode?.let { put("documentLaunchMode", it) }
        }
}

internal data class PreparedActivity(
    val intent: Intent,
    val resolvedType: String?,
    val resolved: ActivityInfoFact?,
    val candidates: List<ActivityInfoFact>,
    val explicitComponent: String? = null,
)

internal interface ActivityPlatform {
    fun prepare(): PreparedActivity

    fun liveTasks(): List<LiveTaskFact>

    fun permissionPrompts(): List<ActivityInfoFact>

    fun prepareStart(
        prepared: PreparedActivity,
        handler: ActivityInfoFact,
    ): () -> Int
}

internal class AndroidActivities(
    private val ui: UiBackend,
    private val run: UiRun,
) : ActivityPlatform {
    @Suppress("DEPRECATION")
    override fun prepare(): PreparedActivity {
        val args = run.args
        val typed = ActivityIntent.request(args)
        if (args.has("url") &&
            args
                .getString("url")
                .toUri()
                .scheme
                .isNullOrBlank()
        ) {
            throw Rejected(
                "arguments",
                "URL requires an explicit scheme; for example, androidctl open --url https://example.com",
                argument = "url",
            )
        }
        val intent =
            if (typed != null) {
                typed.build()
            } else {
                val name = args.getString("package")
                if (!name.matches(
                        Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+"),
                    )
                ) {
                    throw Rejected(
                        "arguments",
                        "Invalid package name; for example, androidctl open com.android.settings",
                        argument = "package",
                    )
                }
                ui.packages.getLaunchIntentForPackage(name) ?: throw Rejected("appNotLaunchable", "No launcher activity for $name")
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolvedType = intent.resolveType(ui.shellContext.contentResolver)
        val service = HiddenApi.packageService.invoke(null)
        val resolved = queryActivityService(service, HiddenApi.resolveIntent, intent, resolvedType) as ResolveInfo?
        val slice = queryActivityService(service, HiddenApi.queryActivities, intent, resolvedType)
        val candidates =
            if (slice == null) {
                emptyList()
            } else {
                @Suppress("UNCHECKED_CAST")
                (HiddenApi.parceledListContents.invoke(slice) as List<ResolveInfo>).map(::handler)
            }
        return PreparedActivity(intent, resolvedType, resolved?.let(::handler), candidates, intent.component?.flattenToString())
    }

    override fun liveTasks(): List<LiveTaskFact> = liveActivityTasks(ui.shellContext) { ui.current(run) }

    override fun permissionPrompts(): List<ActivityInfoFact> {
        ui.current(run)
        val packageName =
            HiddenApi.method(PackageManager::class.java, "getPermissionControllerPackageName").invoke(ui.packages) as String
        val service = HiddenApi.packageService.invoke(null)
        val actions = listOf("android.content.pm.action.REQUEST_PERMISSIONS", "android.content.pm.action.REQUEST_PERMISSIONS_FOR_OTHER")
        val prompts =
            actions.mapNotNull { action ->
                val intent = Intent(action).setPackage(packageName)
                val resolved = queryActivityService(service, HiddenApi.resolveIntent, intent, null) as ResolveInfo?
                resolved?.let(::handler)?.takeIf { it.packageName == packageName }
            }
        if (prompts.isEmpty()) throw Rejected("activityUnavailable", "The system permission request activity could not be resolved")
        ui.current(run)
        return prompts.distinctBy { it.actualComponent }
    }

    override fun prepareStart(
        prepared: PreparedActivity,
        handler: ActivityInfoFact,
    ): () -> Int =
        prepareActivityStart(
            HiddenApi.activityService.invoke(null),
            HiddenApi.startActivity,
            prepared,
            ComponentName(handler.packageName, handler.activity),
            if (run.lease.target.kind ==
                DisplayKind.VIRTUAL
            ) {
                ActivityOptions.makeBasic().setLaunchDisplayId(run.lease.target.displayId).toBundle()
            } else {
                null
            },
        )

    private fun handler(info: ResolveInfo): ActivityInfoFact =
        info.activityInfo.let {
            ActivityInfoFact(
                it.packageName,
                it.name,
                it.targetActivity,
                it.applicationInfo?.uid,
                it.launchMode,
                it.documentLaunchMode,
                it.taskAffinity,
            )
        }
}

internal fun queryActivityService(
    service: Any?,
    method: Method,
    intent: Intent,
    resolvedType: String?,
): Any? = method.invoke(service, intent, resolvedType, PackageManager.MATCH_DEFAULT_ONLY.toLong(), 0)

internal fun prepareActivityStart(
    service: Any?,
    method: Method,
    prepared: PreparedActivity,
    component: ComponentName,
    options: android.os.Bundle? = null,
): () -> Int {
    val activityService = service ?: throw Rejected("activityUnavailable", "ActivityTaskManager service is unavailable")
    prepared.intent.component = component
    return {
        method.invoke(
            activityService,
            null,
            "com.android.shell",
            null,
            prepared.intent,
            prepared.resolvedType,
            null,
            null,
            0,
            0,
            null,
            options,
            0,
        ) as Int
    }
}

internal class ActivityLaunch(
    private val run: UiRun,
    private val ownPackage: String,
    private val platform: ActivityPlatform,
    private val pause: () -> Unit = { run.budget.pause() },
    private val dispatch: (JSONObject) -> Unit,
) {
    private var beforeTasks = emptyList<LiveTaskFact>()
    private var authorizedMoves = emptySet<Int>()

    fun perform(observe: (JSONObject, Long) -> JSONObject): JSONObject {
        val prepared =
            try {
                platform.prepare()
            } catch (error: Exception) {
                val issue = activityProblem(error)
                return outcome("open", Outcome.NOT_SENT, issue.getString("message")).put("error", issue)
            }
        val data =
            json(
                "resolvedType" to prepared.resolvedType?.let(::activityText),
                "grantReadUriPermission" to (run.args.optJSONObject("intent")?.optBoolean("grantReadUriPermission", false) ?: false),
                "handler" to prepared.resolved?.json(),
            )
        val handler =
            concreteActivity(prepared.resolved, prepared.explicitComponent, prepared.candidates)
                ?: return unresolved(prepared, data)
        if (handler.packageName == ownPackage) {
            val error = Rejected("protected", "AndroidCtl management UI cannot be launched through the UI controller")
            return outcome("open", Outcome.NOT_SENT, error.message, data).put("error", problem(error))
        }
        // Bind the resolved alias and prepare reflection before entering dispatch.
        val start =
            try {
                platform.prepareStart(prepared, handler)
            } catch (error: Exception) {
                return outcome("open", Outcome.NOT_SENT, "Activity launch preparation failed", data).put("error", activityProblem(error))
            }
        val result = launch(data, start, handler)
        run.remember(result)
        if (!run.mayHaveDispatched(result)) return result
        val pending = result.getJSONObject("data").optJSONObject("landing")?.optString("state") == "pending"
        val observationMs = maxOf(run.args.optLong("settleMs", UiPostAction.DEFAULT_WINDOW_MS), UiPostAction.DEFAULT_WINDOW_MS)
        val firstCutoff = run.budget.deadline - observationMs - UiBudget.SAMPLE_MS
        val landed =
            if (pending || run.lease.target.kind == DisplayKind.VIRTUAL) {
                confirmLanding(result, handler, pending, firstCutoff).also(run::remember)
            } else {
                result
            }
        return observeLanding(landed, handler, observe)
    }

    private fun observeLanding(
        landed: JSONObject,
        handler: ActivityInfoFact,
        observe: (JSONObject, Long) -> JSONObject,
    ): JSONObject {
        val confirmed = landed.getString("result") == Outcome.DONE
        val virtual = run.lease.target.kind == DisplayKind.VIRTUAL
        val observationCutoff = if (confirmed && !virtual) run.budget.deadline else run.budget.deadline - UiBudget.SAMPLE_MS
        val observed = observe(landed, observationCutoff)
        if (landed.optJSONObject("error")?.text("code") == "unexpectedTaskMove") return observed
        val landingData = landed.getJSONObject("data")
        if (landingData.has("landingError") || landingData.optJSONObject("landing")?.text("state") == "elsewhere") return observed
        if (confirmed && !virtual) return observed
        if (run.budget.remaining() == 0L) return observed
        return if (confirmed) {
            inspectConfirmedLanding(observed, handler).also(run::remember)
        } else {
            val code = landingData.optInt("launchCode", -1)
            val pending = activityStartSuccessful(code) && code != START_RETURN_INTENT_TO_CALLER
            confirmLanding(observed, handler, pending).also(run::remember)
        }
    }

    private fun inspectConfirmedLanding(
        result: JSONObject,
        handler: ActivityInfoFact,
    ): JSONObject {
        try {
            val live = inspectLandingTasks(result) ?: return result
            recordMovement(live, result)?.let { return it }
            val landing = inspectTargetLanding(live, handler, result.getJSONObject("data"))
            if (landing.text("state") == "elsewhere") {
                result.getJSONObject("data").put("landing", landing)
                result.put("result", Outcome.UNKNOWN).put("reason", "Activity launch was sent; the target is visible on another display")
            } else if (landing.text("state") == "observed") {
                recordConfirmedLanding(result, landing)
            }
        } catch (error: Exception) {
            result.getJSONObject("data").put("landingError", activityProblem(error))
        }
        return result
    }

    private fun unresolved(
        prepared: PreparedActivity,
        data: JSONObject,
    ): JSONObject {
        val candidates = boundedActivityFacts(prepared.candidates.map { it.json("IPackageManager.queryIntentActivities") })
        data
            .put("candidateCount", prepared.candidates.size)
            .put("candidates", candidates)
            .put("candidatesOmitted", prepared.candidates.size - candidates.length())
            .put("handlerError", "No concrete platform handler")
        val absent = prepared.resolved == null && prepared.candidates.isEmpty()
        return outcome(
            "open",
            if (absent) Outcome.FAILED else Outcome.NOT_SENT,
            if (absent) "No activity handles this intent" else "No concrete handler resolved; specify --component or --package",
            data,
        )
    }

    private fun launch(
        data: JSONObject,
        start: () -> Int,
        handler: ActivityInfoFact,
    ): JSONObject {
        checkVirtualTasks(handler, data)?.let { return it }
        data.put("landing", json("state" to "pending", "reason" to "Launch landing awaits post-action observation"))
        dispatch(outcome("open", Outcome.UNKNOWN, "Activity launch pending", copy(data)))
        val code =
            try {
                start()
            } catch (error: InvocationTargetException) {
                val cause = rootCause(error)
                val state = if (cause is SecurityException || cause is ActivityNotFoundException) Outcome.FAILED else Outcome.UNKNOWN
                return launchFailure(data, cause, state)
            } catch (error: Exception) {
                return launchFailure(data, error, Outcome.UNKNOWN)
            }
        data.put("launchCode", code)
        activityCodeName(code)?.let { data.put("launchCodeName", it) }
        if (!activityStartSuccessful(code)) {
            data.put("landing", json("state" to "unknown", "reason" to "Platform rejected the activity start"))
            return outcome("open", Outcome.FAILED, "Platform rejected activity launch", data)
        }
        if (code == START_RETURN_INTENT_TO_CALLER) {
            data.put(
                "landing",
                json(
                    "state" to "unknown",
                    "reason" to "Platform returned the intent to its caller without executing a start",
                ),
            )
        }
        return outcome("open", Outcome.UNKNOWN, "Activity launch returned; target visibility has not been confirmed", data)
    }

    private fun checkVirtualTasks(
        handler: ActivityInfoFact,
        data: JSONObject,
    ): JSONObject? {
        if (run.lease.target.kind != DisplayKind.VIRTUAL) return null
        return try {
            beforeTasks = platform.liveTasks()
            val checked = virtualActivityPreflight(beforeTasks, handler.packageName, run.lease.target.displayId)
            data.put("preflight", checked)
            if (checked.getString("state") == "clear") {
                null
            } else if (activityMoveExisting(run.args)) {
                authorizedMoves =
                    activityTaskConflicts(beforeTasks, handler.packageName, run.lease.target.displayId).map { it.taskId }.toSet()
                checked.put("bypassedWithMoveExisting", true)
                null
            } else {
                val issue =
                    Rejected(
                        "taskOnOtherDisplay",
                        "The package has a live task on another display; ask the user, then use --move-existing or close that task",
                    )
                outcome("open", Outcome.NOT_SENT, issue.message, data).put("error", problem(issue))
            }
        } catch (error: Exception) {
            data.put("preflight", json("state" to "unknown", "error" to activityProblem(error)))
            outcome(
                "open",
                Outcome.NOT_SENT,
                "Work-display task preflight could not be completed",
                data,
            ).put("error", activityProblem(error))
        }
    }

    private fun confirmLanding(
        result: JSONObject,
        handler: ActivityInfoFact,
        pending: Boolean,
        until: Long = run.budget.deadline,
    ): JSONObject {
        val data = result.getJSONObject("data")
        if (run.budget.remaining() == 0L) return result
        try {
            do {
                val live = inspectLandingTasks(result) ?: return result
                recordMovement(live, result)?.let { return it }
                if (!pending) return result
                val landing = inspectTargetLanding(live, handler, data)
                data.put("landing", landing)
                if (landing.getString("state") == "observed") {
                    return recordConfirmedLanding(result, landing)
                }
                if (landing.getString("state") == "elsewhere") {
                    return result
                        .put(
                            "result",
                            Outcome.UNKNOWN,
                        ).put("reason", "Activity launch was sent; the target is visible on another display")
                }
                result.put("result", Outcome.UNKNOWN).put("reason", "Activity launch was sent; target visibility was not confirmed")
                run.remember(result)
                if (run.budget.remaining(until) == 0L) break
                pause()
            } while (run.budget.remaining(until) > 0)
        } catch (error: Exception) {
            data.put("landing", json("state" to "unknown", "reason" to "Live task inspection could not confirm target visibility"))
            data.put("landingError", activityProblem(error))
        }
        return result
    }

    private fun inspectLandingTasks(result: JSONObject): List<LiveTaskFact>? {
        try {
            run.checkActive()
        } catch (error: Exception) {
            if (result.getString("result") == Outcome.DONE) return null
            throw error
        }
        return platform.liveTasks()
    }

    private fun inspectTargetLanding(
        live: List<LiveTaskFact>,
        handler: ActivityInfoFact,
        data: JSONObject,
    ): JSONObject =
        activityLanding(live, handler.packageName, handler.uid, run.lease.target.displayId) {
            if (data.has("permissionPromptError")) {
                emptyList()
            } else {
                try {
                    platform.permissionPrompts()
                } catch (error: Exception) {
                    data.put("permissionPromptError", activityProblem(error))
                    emptyList()
                }
            }
        }

    private fun recordConfirmedLanding(
        result: JSONObject,
        landing: JSONObject,
    ): JSONObject {
        result.getJSONObject("data").put("landing", landing)
        val covered = landing.getJSONArray("matchingTasks").objects().any { it.text("confirmation") == "permissionPrompt" }
        return result.put("result", Outcome.DONE).put(
            "reason",
            if (covered) {
                "The target task is visible on the target display under a system permission prompt; App outcome is not verified"
            } else {
                "The target package and UID are visible on the target display; App outcome is not verified"
            },
        )
    }

    private fun recordMovement(
        live: List<LiveTaskFact>,
        result: JSONObject,
    ): JSONObject? {
        if (run.lease.target.kind != DisplayKind.VIRTUAL) return null
        val previous = beforeTasks.filter { it.userId == 0 }.associateBy { it.taskId }
        val incoming =
            live.filter {
                it.userId == 0 &&
                    it.displayId == run.lease.target.displayId &&
                    previous[it.taskId]?.let { old -> old.displayId != run.lease.target.displayId } == true
            }
        val moved = incoming.filter { it.taskId in authorizedMoves }
        val unexpected = incoming - moved.toSet()
        run.lease.taskHistory?.let { history ->
            moved.forEach {
                history.moved.add(it.taskId)
            }
            unexpected.forEach {
                history.foreign.add(it.taskId)
            }
        }
        if (incoming.isNotEmpty()) {
            result.getJSONObject("data").put(
                "taskMovement",
                json(
                    "movedTasks" to JSONArray(moved.map(LiveTaskFact::json)),
                    "unexpectedTasks" to JSONArray(unexpected.map(LiveTaskFact::json)),
                ),
            )
        }
        if (unexpected.isEmpty()) return null
        result.getJSONObject("data").put(
            "landing",
            json(
                "state" to "unknown",
                "reason" to "External task movement takes priority over landing confirmation",
            ),
        )
        return result
            .put("result", Outcome.UNKNOWN)
            .put(
                "reason",
                "Activity launch already happened and moved external tasks to the work display; do not repeat it; tell the user which Apps moved",
            ).put(
                "error",
                problem(Rejected("unexpectedTaskMove", "External tasks moved during this open; the launch must not be repeated")),
            )
    }

    private fun launchFailure(
        data: JSONObject,
        error: Throwable,
        state: String,
    ): JSONObject =
        outcome(
            "open",
            state,
            if (state == Outcome.FAILED) "Platform rejected activity launch" else "Platform activity launch was not confirmed",
            data.put("launchError", activityProblem(error)).put("landing", json("state" to "unknown")),
        )
}

private const val LAST_SUCCESSFUL_ACTIVITY_START = 99
internal const val START_RETURN_INTENT_TO_CALLER = 1

internal fun activityStartSuccessful(code: Int): Boolean = code in 0..LAST_SUCCESSFUL_ACTIVITY_START

@Suppress("MagicNumber") // Fixed ActivityManager start-result integers; unknown values remain unnamed.
private val activityStartNames =
    mapOf(
        0 to "START_SUCCESS",
        START_RETURN_INTENT_TO_CALLER to "START_RETURN_INTENT_TO_CALLER",
        2 to "START_TASK_TO_FRONT",
        3 to "START_DELIVERED_TO_TOP",
        -91 to "START_INTENT_NOT_RESOLVED",
        -92 to "START_CLASS_NOT_FOUND",
        -93 to "START_FORWARD_AND_REQUEST_CONFLICT",
        -94 to "START_PERMISSION_DENIED",
        -95 to "START_NOT_ACTIVITY",
        -96 to "START_CANCELED",
        -97 to "START_NOT_VOICE_COMPATIBLE",
        -98 to "START_NOT_CURRENT_USER_ACTIVITY",
        -99 to "START_VOICE_NOT_ACTIVE_SESSION",
        -100 to "START_VOICE_HIDDEN_SESSION",
        -90 to "START_ASSISTANT_HIDDEN_SESSION",
        -89 to "START_ASSISTANT_NOT_ACTIVE_SESSION",
        100 to "START_SWITCHES_CANCELED",
        101 to "START_RETURN_LOCK_TASK_MODE_VIOLATION",
        102 to "START_ABORTED",
    )

internal fun activityCodeName(code: Int): String? = activityStartNames[code]

internal fun concreteActivity(
    resolved: ActivityInfoFact?,
    explicitComponent: String?,
    candidates: List<ActivityInfoFact>,
): ActivityInfoFact? {
    if (resolved == null || resolved.component == "android/com.android.internal.app.ResolverActivity") return null
    val matches =
        if (explicitComponent !=
            null
        ) {
            resolved.component == explicitComponent
        } else {
            candidates.any { it.component == resolved.component }
        }
    return resolved.takeIf { matches }
}

internal fun activityMoveExisting(args: JSONObject): Boolean {
    if (args.has("moveExisting") && args.opt("moveExisting") !is Boolean) {
        throw Rejected("arguments", "moveExisting must be a boolean")
    }
    return args.optBoolean("moveExisting")
}
