package com.rainng.androidctl

import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

internal class PostActionObservation(
    val facts: JSONObject,
) {
    fun appliedTo(result: JSONObject): JSONObject {
        val answer = copy(result)
        val data = answer.getJSONObject("data")
        for (field in facts.keys()) data.put(field, facts.get(field))
        return answer
    }
}

internal enum class Settlement(
    val wire: String,
) {
    UNCHANGED("unchanged"),
    CHANGED("changed"),
    LOADING("loading"),
    UNSETTLED("unsettled"),
}

internal class PostActionWindow(
    start: Long,
    private val settleMs: Long,
    private val operationUntil: Long,
    private val firstTree: Boolean,
) {
    var until = observationDeadline(start, settleMs, operationUntil)
        private set
    private var firstAttempt = true
    var waitingForApp = false
        private set
    private var usable = false

    // Set from each inventory before roots are read; also bounds retries when no tree was retained.
    private var windowsUnchanged = false

    private val extendCollection: Boolean
        get() = firstTree && !windowsUnchanged && (waitingForApp || !usable)
    val collectionUntil: Long
        get() = if (extendCollection) operationUntil else until
    val retryUntil: Long get() = if (waitingForApp && !windowsUnchanged) operationUntil else until
    val estimateNextSample: Boolean get() = !extendCollection

    fun observeWindows(
        before: JSONObject?,
        directory: JSONObject,
        scope: JSONObject,
    ): Long {
        if (firstTree) windowsUnchanged = sameWindowIdentity(before, directory, scope)
        return collectionUntil
    }

    private fun sameWindowIdentity(
        before: JSONObject?,
        directory: JSONObject,
        scope: JSONObject,
    ): Boolean {
        if (before == null || ObservedChange.sourceProblem(before, directory) != null) return false
        val previousScope = before.optJSONObject("selectionScope") ?: return false
        if (!UiScope.same(previousScope, scope)) return false
        val previous = before.optJSONArray("windows")?.objects() ?: return false
        val current = directory.getJSONArray("windows").objects()
        if (previous.map { it.getInt("id") }.toSet() != current.map { it.getInt("id") }.toSet()) return false
        return scope.length() != 0 ||
            previous.filter(UiScope::operatingWindow).map { it.getInt("id") }.toSet() ==
            current.filter(UiScope::operatingWindow).map { it.getInt("id") }.toSet()
    }

    fun canStart(now: Long): Boolean =
        now < operationUntil && (now < until || firstTree && !windowsUnchanged && (firstAttempt || waitingForApp))

    fun observed(observation: JSONObject?) {
        firstAttempt = false
        if (!firstTree || observation == null || !observation.has("windows")) return
        val hasApp = hasAppWindow(observation)
        if (waitingForApp && hasApp) until = observationDeadline(observation.getLong("startedMs"), settleMs, operationUntil)
        waitingForApp = !hasApp
        usable = usable || usableTree(observation)
    }
}

internal class UiPostAction(
    private val ui: UiBackend,
) {
    // Keep the one sampling loop with its target, verification and operation cutoffs.
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "LongMethod")
    fun settle(
        run: UiRun,
        before: JSONObject?,
        start: Long = run.budget.currentTime(),
        checkedIdentityEnded: Boolean = false,
        inspect: ((Result<JSONObject>) -> Boolean)? = null,
        originalTarget: JSONObject? = null,
        operationUntil: Long = run.budget.deadline,
    ): PostActionObservation {
        val settleMs = run.args.optLong("settleMs", DEFAULT_WINDOW_MS).coerceAtLeast(0)
        val samples = SettledSamples(before)
        val firstTree = waitsForFirstTree(run)
        val window = PostActionWindow(start, settleMs, operationUntil, firstTree)
        var stoppedEarly = false
        if (run.absentWindow != null) ui.snapshots.tree?.let(samples::accept)
        while (window.canStart(run.budget.currentTime())) {
            if (run.absentWindow != null && !firstTree) break
            val (sampled, keepObserving) = postSample(run, before, window, samples, inspect)
            window.observed(sampled?.observation)
            if (!keepObserving) break
            val retryUntil = window.retryUntil
            if (run.requestedWindow == null && sampled?.scopeUnknown == true) {
                try {
                    ui.awaitNextCheck(run, sampled.check, until = retryUntil, afterSample = true)
                } catch (error: Exception) {
                    samples.missing(message(error))
                    inspect?.invoke(Result.failure(error))
                    break
                }
                continue
            }
            if (checkedIdentityEnded) {
                if (sampled != null) observeAfterRootLoss(run, window.until, samples)
                break
            }
            val finished =
                samples.stableWithoutBaseline() ||
                    samples.classification() == Settlement.CHANGED
            if (run.absentWindow != null && !firstTree) break
            if (samples.repeatedWithoutApp() || !window.waitingForApp && finished) break
            if (run.budget.remaining(retryUntil) == 0L) break
            val previousWork = if (window.estimateNextSample) run.budget.sampleWork() else 0L
            try {
                ui.awaitNextCheck(run, sampled?.check, previousWork, retryUntil, afterSample = true)
            } catch (error: Exception) {
                samples.missing(message(error))
                inspect?.invoke(Result.failure(error))
                break
            }
            if (!window.canStart(run.budget.currentTime())) break
            if (!run.budget.canSample(previousWork, retryUntil)) {
                stoppedEarly = true
                break
            }
        }
        val finalObservation =
            ui.snapshots.observation?.takeIf {
                before == null || it.optLong("sequence", -1) > before.optLong("sequence", Long.MAX_VALUE)
            }
        val computedAtMs = run.budget.currentTime()
        val data =
            samples
                .report(
                    finalObservation,
                    computedAtMs,
                    completeWindow = computedAtMs >= window.until,
                    navigation = navigation(run),
                    originalTarget = originalTarget,
                    submitted = run.command == "fill" && run.args.optBoolean("submit"),
                    systemAction = usesCurrentBaseline(run),
                ).put("settleMs", run.budget.currentTime() - start)
        if (stoppedEarly) data.put("samplingStopped", "Estimated next sample exceeds the observation deadline")
        reportAbsentWindow(run, data)
        return PostActionObservation(data)
    }

    private fun navigation(run: UiRun): Boolean =
        run.command in navigationCommands || run.command == "fill" && run.args.optBoolean("submit")

    private fun reportAbsentWindow(
        run: UiRun,
        data: JSONObject,
    ) {
        val window = run.absentWindow ?: return
        if (data.text("settle") != "loading") data.put("settle", "changed")
        data.put("absentWindow", window).put(
            "notice",
            if (ui.snapshots.tree == null) {
                "Window $window is absent from the target display inventory; default observation unavailable"
            } else {
                "Window $window is absent from the target display inventory; following observation uses the default operating scope"
            },
        )
    }

    private fun observeAfterRootLoss(
        run: UiRun,
        until: Long,
        samples: SettledSamples,
    ) {
        val scope = run.args.optJSONObject("scope")
        if (scope != null && scope.length() != 0) return
        val rootUnavailable =
            ui.snapshots.observation
                ?.optJSONObject("treeProblem")
                ?.text("code") == "rootUnavailable"
        if (!rootUnavailable || run.budget.currentTime() >= until) return
        // Do not reuse the failed root-read duration to admit this one observation attempt.
        samples.observe({ ui.capture(run, until) }, inspect = null)
    }

    private fun postSample(
        run: UiRun,
        before: JSONObject?,
        window: PostActionWindow,
        samples: SettledSamples,
        inspect: ((Result<JSONObject>) -> Boolean)?,
    ): Pair<UiSample?, Boolean> {
        // Ordinary scopeUnknown retries still need the actual sample/check when requireScope fails.
        var sampled: UiSample? = null
        val keepObserving =
            samples.observe(
                {
                    val current = ui.actionAccess.sample(run, window.collectionUntil, before, window)
                    sampled = current
                    if (run.requestedWindow == null) current.requireScope() else current.observation
                },
                inspect,
            )
        return sampled to keepObserving
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 1500L
        private val navigationCommands = setOf("click", "long-click", "action", "key", "back", "home", "recents", "open", "ime")

        fun waitsForFirstTree(run: UiRun): Boolean =
            run.command in setOf("open", "click", "long-click", "action") ||
                run.command == "key" &&
                run.args.has("ref") ||
                run.command == "fill" &&
                run.args.optBoolean("submit")

        fun usesCurrentBaseline(run: UiRun): Boolean =
            run.command in setOf("back", "home", "recents", "notifications", "open") ||
                run.command == "key" &&
                !run.args.has("ref") ||
                run.command == "type"
    }
}

internal class SettledSamples(
    private val before: JSONObject?,
) {
    private val baseline = before?.let(UiSnapshot::signature)
    private var previous: String? = null
    private var same = 0
    private var changed = false
    private var last: JSONObject? = null
    private var error: String? = null

    fun observe(
        read: () -> JSONObject,
        inspect: ((Result<JSONObject>) -> Boolean)?,
    ): Boolean {
        val observation =
            try {
                val tree = read()
                accept(tree)
                Result.success(tree)
            } catch (error: Exception) {
                missing(message(error))
                Result.failure(error)
            }
        val keepObserving = inspect?.invoke(observation) ?: true
        val failure = observation.exceptionOrNull()?.let(::rootCause) as? Rejected
        return failure?.code != "collectionProtocol" && keepObserving
    }

    fun accept(tree: JSONObject) {
        last = tree
        error = null
        val signature = UiSnapshot.signature(tree)
        val complete =
            completeTree(tree) &&
                (before != null || !hasAppWindow(tree) || !UiSemantics.loading(tree.getJSONArray("nodes").objects()))
        same =
            if (!complete) {
                0
            } else if (signature == previous) {
                same + 1
            } else {
                1
            }
        previous = if (complete) signature else null
        if (complete && baseline != null && signature != baseline) changed = true
    }

    fun missing(reason: String) {
        previous = null
        same = 0
        error = reason
    }

    fun classification(): Settlement {
        val tree = last ?: return Settlement.UNSETTLED
        if (error != null || !completeTree(tree)) return Settlement.UNSETTLED
        return when {
            UiSemantics.loading(tree.getJSONArray("nodes").objects()) -> Settlement.LOADING
            baseline == null || before?.let { !completeTree(it) } == true || same < 2 -> Settlement.UNSETTLED
            previous != baseline -> Settlement.CHANGED
            !changed -> Settlement.UNCHANGED
            else -> Settlement.UNSETTLED
        }
    }

    fun repeatedWithoutApp(): Boolean = same >= 2 && last?.let { !hasAppWindow(it) } == true

    fun stableWithoutBaseline(): Boolean = before == null && same >= 2

    fun report(
        finalObservation: JSONObject?,
        computedAtMs: Long,
        completeWindow: Boolean = true,
        navigation: Boolean = false,
        originalTarget: JSONObject? = null,
        submitted: Boolean = false,
        systemAction: Boolean = false,
    ): JSONObject {
        val classified = classification().takeUnless { !completeWindow && it == Settlement.UNCHANGED } ?: Settlement.UNSETTLED
        val change = ObservedChange.compare(before, finalObservation)
        val noChange = noChangeObserved(systemAction, change)
        val settlement =
            when {
                noChange -> Settlement.UNSETTLED
                navigation && finalObservation != null -> navigationSettlement(classified, finalObservation, originalTarget, submitted)
                else -> classified
            }
        if (before != null) {
            val timing = baselineTiming(before, computedAtMs)
            for (field in timing.keys()) change.put(field, timing.get(field))
        }
        val data = json("settle" to settlement.wire, "observedChange" to change)
        if (noChange) data.put("noChangeObserved", true)
        if (error != null || finalObservation == null) {
            data.put("snapshotError", error ?: "No post-action snapshot within the budget")
        }
        return data
    }

    private fun noChangeObserved(
        systemAction: Boolean,
        change: JSONObject,
    ): Boolean = systemAction && before != null && !changed && change.text("state") == "unchanged"

    private fun navigationSettlement(
        classified: Settlement,
        tree: JSONObject,
        originalTarget: JSONObject?,
        submitted: Boolean,
    ): Settlement {
        if (UiSemantics.loading(tree.optJSONArray("nodes")?.objects().orEmpty(), includeText = true)) return Settlement.LOADING
        if (classified != Settlement.CHANGED || before == null) return classified
        if (ObservedChange.sourceProblem(before, tree) != null ||
            !UiScope.same(before.getJSONObject("selectionScope"), tree.getJSONObject("selectionScope"))
        ) {
            return classified
        }
        return if (onlyGeometryChanged(before, tree) ||
            onlyNavigationChanges(before, tree, originalTarget, submitted) ||
            unchangedLinkTitle(before, tree, originalTarget)
        ) {
            Settlement.UNSETTLED
        } else {
            classified
        }
    }

    private fun unchangedLinkTitle(
        before: JSONObject,
        after: JSONObject,
        target: JSONObject?,
    ): Boolean {
        if (target == null || target.text("targetUrl").isEmpty()) return false
        val windowId = target.getInt("windowId")

        fun title(tree: JSONObject): String? =
            tree
                .optJSONArray("windows")
                ?.objects()
                ?.firstOrNull { it.getInt("id") == windowId }
                ?.takeUnless { it.optBoolean("titleTruncated") }
                ?.text("title")
                ?.takeIf { it.isNotEmpty() }

        val previous = title(before) ?: return false
        return previous == title(after)
    }

    private fun onlyNavigationChanges(
        before: JSONObject,
        after: JSONObject,
        target: JSONObject?,
        submitted: Boolean,
    ): Boolean {
        if (target == null) return false
        if (!ObservedChange.sameDirectoryIgnoringBounds(before, after)) return false

        val targetAddress = nodeAddress(target) ?: return false
        val previous = copy(before)
        val current = copy(after)
        val oldNodes = previous.getJSONArray("nodes").objects()
        val newNodes = current.getJSONArray("nodes").objects()
        val oldByAddress = oldNodes.associateBy { nodeAddress(it) ?: return false }
        val newByAddress = newNodes.associateBy { nodeAddress(it) ?: return false }
        if (oldByAddress.size != oldNodes.size || newByAddress.size != newNodes.size || oldByAddress.keys != newByAddress.keys) return false
        if (targetAddress !in oldByAddress) return false
        for ((key, old) in oldByAddress) {
            val next = newByAddress.getValue(key)
            if (!removeNavigationChanges(old, next, key == targetAddress, submitted)) return false
        }
        return UiSnapshot.contentSignature(previous) == UiSnapshot.contentSignature(current)
    }

    private fun nodeAddress(node: JSONObject): Pair<Int, String>? =
        node.text("sourceId").takeIf { it.isNotEmpty() }?.let { node.getInt("windowId") to it }

    private fun removeNavigationChanges(
        before: JSONObject,
        after: JSONObject,
        target: Boolean,
        submitted: Boolean,
    ): Boolean {
        if (before.getJSONArray("unavailable").length() != 0 || after.getJSONArray("unavailable").length() != 0) return false
        val fields =
            if (target) {
                if (UiSemantics.identity(before) == null || UiSemantics.identity(before) != UiSemantics.identity(after)) return false
                listOf("focused", "actions", "bounds") + if (submitted) listOf("text") else emptyList()
            } else if (lostFocus(before, after)) {
                listOf("focused", "actions")
            } else {
                emptyList()
            }
        for (field in fields) {
            before.remove(field)
            after.remove(field)
        }
        return NodeEncoding.node(before, includeRelations = false).toString() ==
            NodeEncoding.node(after, includeRelations = false).toString()
    }

    private fun lostFocus(
        before: JSONObject,
        after: JSONObject,
    ): Boolean {
        val old = NodeActions.ids(before)
        val next = NodeActions.ids(after)
        val input = before.optBoolean("focused") && !after.optBoolean("focused")
        val accessibility =
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS in old && AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS in next
        if (!input && (!accessibility || before.optBoolean("focused") != after.optBoolean("focused"))) return false
        val replacements =
            buildMap {
                if (input) put(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS, AccessibilityNodeInfo.ACTION_FOCUS)
                if (accessibility) {
                    put(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                }
            }

        fun actionFacts(
            node: JSONObject,
            replacements: Map<Int, Int>,
        ) = node
            .getJSONArray("actions")
            .objects()
            .map { action -> (replacements[action.getInt("id")] ?: action.getInt("id")) to action.opt("label") }
            .sortedBy { it.first }
        return actionFacts(before, replacements) == actionFacts(after, emptyMap())
    }

    private fun directoryWithoutBounds(tree: JSONObject): String? =
        ObservedChange.directory(tree)?.also { entries -> entries.objects().forEach { it.remove("bounds") } }?.toString()

    private fun onlyGeometryChanged(
        before: JSONObject,
        after: JSONObject,
    ): Boolean {
        // Geometry-only changes do not require the complete directory fields used by onlyNavigationChanges.
        val previousDirectory = directoryWithoutBounds(before) ?: return false
        return previousDirectory == directoryWithoutBounds(after) &&
            UiSnapshot.contentSignature(before, includeBounds = false) == UiSnapshot.contentSignature(after, includeBounds = false)
    }
}
