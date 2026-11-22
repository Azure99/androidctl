package com.rainng.androidctl

import org.json.JSONObject
import java.util.concurrent.CountDownLatch

internal class UiRun(
    val command: String,
    lease: Lease?,
    val args: JSONObject,
    val budget: UiBudget,
) {
    private val sessionLease = lease
    val lease: Lease get() = checkNotNull(sessionLease) { "Target operations require a session lease" }

    val requestedWindow: Int? get() = args.optJSONObject("scope")?.takeIf { it.has("window") }?.getInt("window")
    val finished = CountDownLatch(1)

    @Volatile var dispatchStarted = false
        private set
    var beforeSequence: Long? = null
    var beforeWindowIdentity: JSONObject? = null
    var samples = 0
    var snapshotError: String? = null
    var absentWindow: Int? = null
    var observation: JSONObject? = null
    var eventStart: EventCursor? = null
    var listenedBeforeStart = false
    var taskReports: JSONObject? = null
    var taskDeparturesBeforeOpen: Map<Int, Int> = emptyMap()

    private var fact: String? = null
    private var responded = false
    private val timings = JSONObject()
    private var resolved: JSONObject? = null
    private var selected: JSONObject? = null
    private var repairSequence: Long? = null

    @Synchronized fun repairedFrom(tree: JSONObject) {
        if (usableTree(tree)) repairSequence = tree.getLong("sequence")
    }

    @Synchronized fun hasFreshRepair(result: JSONObject): Boolean {
        val repaired = repairSequence ?: return false
        val sampled = observation ?: return false
        return result.getString("result") == Outcome.NOT_SENT && sampled.getLong("sequence") >= repaired
    }

    fun recordSample(tree: JSONObject) {
        samples++
        observation = tree
        val issue = tree.optJSONObject("treeProblem")
        snapshotError = issue?.takeUnless { UiScope.absentWindow(tree) != null }?.text("message")
        if (issue?.text("code") == "collectionProtocol") throw Rejected("collectionProtocol", issue.getString("message"))
    }

    @Synchronized fun resolve(
        method: String,
        target: JSONObject,
    ) {
        resolved = json("method" to method, "target" to targetFacts(target))
    }

    @Synchronized fun select(
        action: String,
        target: JSONObject? = null,
        key: String? = null,
    ) {
        selected = selection(action, target, key)
    }

    @Synchronized fun selectAction(
        id: Int,
        target: JSONObject,
    ) {
        selected = selection(UiSemantics.actionName(id), target).put("actionId", id)
    }

    private fun withActionFacts(value: JSONObject): JSONObject {
        val data = value.getJSONObject("data")
        taskReports?.let { reports ->
            for (field in reports.keys()) data.put(field, reports.get(field))
        }
        if (command in RpcMethods.UI_READ_ONLY || command in RpcMethods.SESSION_COMMANDS) return value
        if (hasFreshRepair(value)) data.put("freshRepair", true)
        data.put("dispatchStarted", dispatchStarted)
        resolved?.let { data.put("resolved", copy(it)) }
        if (command == "fill") return value
        val choice = selected
        if (choice != null) {
            data.put("selected", copy(choice))
            val target = choice.optJSONObject("target")
            if (target != null && !data.has("verificationTarget") && choice.getString("action") in listOf("fill", "check", "uncheck")) {
                data.put("verificationTarget", json("ref" to target.getString("ref")))
            }
        }
        return value
    }

    fun <T> measure(
        field: String,
        action: () -> T,
    ): T {
        val started = budget.currentTime()
        return try {
            action()
        } finally {
            synchronized(this) {
                timings.put(field, timings.optLong(field) + budget.currentTime() - started)
            }
        }
    }

    @Synchronized fun begin(pending: JSONObject?) {
        checkActive()
        dispatchStarted = true
        fact = pending?.toString()
    }

    // A begun call can still prove that the whole operation sent nothing.
    fun mayHaveDispatched(result: JSONObject): Boolean = dispatchStarted && result.getString("result") != Outcome.NOT_SENT

    fun publishesObservation(): Boolean = RpcMethods.publishesObservation(command, args)

    @Synchronized fun checkActive() {
        budget.check()
        if (responded) throw Rejected("requestEnded", "Request has already returned")
    }

    // Keep the execution fact before fallible observation and attachment delivery.
    @Synchronized fun remember(value: JSONObject) {
        fact = value.toString()
    }

    // A selected replacement starts a new attempt within this request.
    @Synchronized fun clearUnsentAttempt() {
        fact = null
        resolved = null
        selected = null
    }

    private fun missingFactOutcome(error: Exception? = null): String =
        when {
            dispatchStarted -> Outcome.UNKNOWN
            command == "snapshot" && (error as? Rejected)?.code == "collectionProtocol" -> Outcome.FAILED
            command == "wait" && (error !is Rejected || error.code != "arguments" || error.argument != "condition") -> Outcome.FAILED
            else -> Outcome.NOT_SENT
        }

    @Synchronized fun failure(error: Exception): JSONObject {
        val result =
            fact?.let(::JSONObject)
                ?: outcome(command, missingFactOutcome(error), message(error)).put("error", problem(error))
        if (result.getString("result") == Outcome.NOT_SENT) {
            result.put("reason", message(error)).put("error", problem(error))
        }
        return withActionFacts(result)
    }

    @Synchronized fun recordCleanup(detail: String) {
        val value =
            fact?.let(::JSONObject)
                ?: outcome(command, missingFactOutcome(), missingFactReason())
        remember(withUiCleanup(value, detail))
    }

    @Synchronized fun response(expired: Boolean = false): JSONObject {
        responded = true
        val value =
            fact?.let(::JSONObject)
                ?: outcome(
                    command,
                    missingFactOutcome(),
                    missingFactReason(),
                )
        val data = value.getJSONObject("data")
        for (field in timings.keys()) data.put(field, timings.getLong(field))
        if (expired) {
            if (command == "scroll-until" && data.text("stopReason") == "observationPending") {
                data.put("stopReason", "observationIncomplete")
                val steps = data.getInt("completedSteps")
                value.put(
                    "reason",
                    "After scrolling $steps steps, the container observation remained incomplete at the request cutoff",
                )
            }
            if (publishesObservation() &&
                !data.has("capture") &&
                !data.has("snapshotError")
            ) {
                data.put("snapshotError", budget.pendingRootReadNotice() ?: "Request budget exhausted before snapshot delivery")
            }
            if (command == "screenshot" || args.optBoolean("screenshot")) {
                data.put("imageError", "Request budget exhausted before image delivery")
            }
        }
        return withActionFacts(value)
    }

    private fun missingFactReason(): String =
        when (command) {
            "wake", "apps" -> "Request budget exhausted before the $command receipt"
            in ClipboardMethods.commands -> "Request budget exhausted before a clipboard receipt"
            in NotificationMethods.commands -> "Request budget exhausted before a notification receipt"
            "screenshot" -> "Request budget exhausted before image production"
            else -> "Request budget exhausted; snapshot unavailable"
        }

    companion object {
        fun selection(
            action: String,
            target: JSONObject? = null,
            key: String? = null,
        ): JSONObject =
            json("target" to target?.let(::targetFacts), "action" to action).apply {
                if (key != null) put("key", key)
            }

        fun targetFacts(node: JSONObject): JSONObject =
            json(
                "ref" to node.getString("ref"),
                "role" to UiSemantics.role(node).wire,
                "name" to UiSelector.summaryText(node.getJSONObject("view").getString("name")),
                "windowId" to node.getInt("windowId"),
                "bounds" to node.get("bounds"),
            )
    }
}
