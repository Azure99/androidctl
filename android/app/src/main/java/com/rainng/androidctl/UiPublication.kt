package com.rainng.androidctl

import org.json.JSONObject

internal class UiPublication(
    private val ui: UiBackend,
    private val sessions: Sessions,
) {
    fun finish(
        run: UiRun,
        result: JSONObject,
        events: String?,
    ) {
        if (run.hasFreshRepair(answer)) answer.getJSONObject("data").put("freshRepair", true)
        val observation = run.observation ?: ui.snapshots.observation
        val capture = attachObservation(run, answer, observation, screenshot, events)
        settleFoundScroll(answer)
        run.remember(answer)
    }
    private fun attachObservation(
        run: UiRun,
        answer: JSONObject,
        observation: JSONObject?,
        screenshot: Boolean,
        events: String?,
    ): String? {
        val data = answer.getJSONObject("data")
        data.put("samples", run.samples)
        attachSnapshotProblem(run, data)
        addSamplingFacts(run, data, observation)
        var captureProblem: JSONObject? = null
        val capture =
            try {
                prepareCapture(run, observation, screenshot, events)
            } catch (error: Exception) {
                val issue = problem(error)
                captureProblem = issue
                data.put("snapshotError", issue.getString("message"))
                if (!data.has("snapshotProblem")) data.put("snapshotProblem", issue)
                null
            }
        if (capture != null) {
            data.put("capture", capture)
            data.put("artifacts", ui.delivery.describe(run.lease, capture))
        } else if (!data.has("snapshotError")) {
            data.put("snapshotError", "No current snapshot")
        }
        val treeAvailable = capture != null && data.getJSONObject("artifacts").getJSONObject("tree").getString("state") == "available"
        reportSnapshotDelivery(run, answer, observation, treeAvailable, captureProblem)
        return capture
    }

    private fun addSamplingFacts(
        run: UiRun,
        data: JSONObject,
        observation: JSONObject?,
    ) {
        observation?.takeIf { it.has("nodes") }?.let { tree ->
            if (UiSemantics.loading(tree.getJSONArray("nodes").objects())) data.put("loading", true)
            data
                .put("snapshotCached", run.samples == 0)
                .put("snapshotSequence", tree.getLong("sequence"))
                .put("snapshotSampleMs", tree.getLong("finishedMs"))
                .put("snapshotAgeMs", (run.budget.currentTime() - tree.getLong("finishedMs")).coerceAtLeast(0))
            if (!data.optBoolean("freshRepair")) {
                data.put(
                    "snapshotBeforeAction",
                    run.command !in RpcMethods.UI_READ_ONLY && (!run.dispatchStarted || tree.getLong("sequence") == run.beforeSequence),
                )
            }
        }
    }

    private fun prepareCapture(
        run: UiRun,
        observation: JSONObject?,
        screenshot: Boolean,
        events: String?,
    ): String? {
        val tree = observation ?: return null
        if (!sessions.isCurrent(run.lease)) return null
        return if (run.args.optBoolean("cached")) {
            ui.delivery.cached(run.lease, tree, run.budget) { ui.snapshots.published(tree) }
        } else {
            ui.delivery.createCapture(run.lease, tree, screenshot, run.budget, events) { ui.snapshots.published(tree) }
        }
    }

    companion object {
        fun settleFoundScroll(answer: JSONObject) {
            if (answer.text("command") != "scroll-until") return
            val data = answer.getJSONObject("data")
            if (data.text("settle") != "unsettled" || data.optBoolean("loading")) return
            if (data.text("stopReason") == "found" &&
                (data.optJSONObject("predicate")?.optInt("matches") ?: 0) > 0
            ) {
                data.remove("settle")
            }
        }

        fun attachSnapshotProblem(
            run: UiRun,
            data: JSONObject,
        ) {
            run.snapshotError?.let { data.put("snapshotError", it) }
            run.observation
                ?.optJSONArray("missing")
                ?.objects()
                ?.firstOrNull {
                    it.text("reason") == "collectionLimit" && it.optJSONObject("problem")?.text("code") == "collectionLimit"
                }?.getJSONObject("problem")
                ?.text("message")
                ?.let { notice ->
                    data.put("notice", listOf(data.text("notice"), notice).filter(String::isNotEmpty).joinToString("; "))
                }
            run.observation?.takeUnless { UiScope.absentWindow(it) != null }?.optJSONObject("treeProblem")?.let {
                data.put("snapshotProblem", copy(it))
            }
        }

        fun reportSnapshotDelivery(
            run: UiRun,
            answer: JSONObject,
            observation: JSONObject?,
            treeAvailable: Boolean,
            captureProblem: JSONObject?,
        ) {
            val data = answer.getJSONObject("data")
            val treeNotApplicable = data.optJSONObject("artifacts")?.optJSONObject("tree")?.text("state") == "notApplicable"
            if (!treeAvailable && !treeNotApplicable && !data.has("snapshotError")) {
                val code = data.optJSONObject("artifacts")?.optJSONObject("tree")?.text("code")
                val description = observation?.optJSONObject("treeProblem")?.text("message") ?: code ?: "No current node observation"
                data.put("snapshotError", description)
            }
            val missing = !treeAvailable || run.snapshotError != null
            if (run.command == "snapshot" && missing && answer.getString("result") == Outcome.DONE) {
                answer.put("result", Outcome.FAILED).put("reason", data.optString("snapshotError", "Snapshot unavailable"))
                (captureProblem ?: data.optJSONObject("snapshotProblem"))?.let { answer.put("error", it) }
            }
        }
    }
}
