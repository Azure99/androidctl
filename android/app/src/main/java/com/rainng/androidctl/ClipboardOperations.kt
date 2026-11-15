package com.rainng.androidctl

import android.os.SystemClock
import org.json.JSONObject

internal object ClipboardMethods {
    val commands = setOf("clipboard.get", "clipboard.set", "clipboard.clear")

    fun validate(
        command: String,
        args: JSONObject,
    ) {
        if (command !in commands) return
        val fields = args.keys().asSequence().toSet()
        val allowed = if (command == "clipboard.set") setOf("value", "timeoutMs") else setOf("timeoutMs")
        if (fields.any { it !in allowed } || (command == "clipboard.set" && args.opt("value") !is String)) {
            throw Rejected("arguments", "Clipboard commands accept only timeoutMs and, for set, a text value")
        }
    }
}

internal class ClipboardOperations(
    private val run: UiRun,
    private val access: ClipboardAccess,
    private val current: () -> Unit,
    private val dispatch: (JSONObject) -> Unit,
) {
    private val result = outcome(run.command, Outcome.UNKNOWN, "Clipboard operation has not returned a receipt")
    private val data get() = result.getJSONObject("data")

    fun execute(user: () -> Int) {
        try {
            if (user() != 0) throw Rejected("userScope", "The current user must be user 0")
            current()
            if (run.command != "clipboard.get") write()
            val clip = read()
            if (run.command == "clipboard.get") {
                if (clip != null) {
                    result.put("result", Outcome.DONE).remove("reason")
                    ClipboardProjection.project(result, clip, current)
                } else {
                    classifyEmpty(data.getJSONObject("read"))
                }
            } else {
                verifyReadback(clip)
            }
            run.remember(result)
        } catch (error: Exception) {
            failed(error)
            run.remember(result)
        }
    }

    private fun verifyReadback(clip: ClipboardClip?) {
        val readback = data.getJSONObject("readback")
        val matches = if (clip == null) acceptedEmpty(readback) && run.command == "clipboard.clear" else matchesSet(clip)
        val known = clip != null || readback.optJSONObject("emptyBasis")?.optBoolean("accepted") == true
        val verification =
            when {
                !known -> "unobservable"
                matches -> "matches"
                else -> "differs"
            }
        readback.put("verification", verification)
        result.put(
            "result",
            when {
                !known -> Outcome.UNKNOWN
                matches -> Outcome.DONE
                else -> Outcome.FAILED
            },
        )
        when {
            !known -> result.put("reason", "Clipboard effect could not be verified")
            matches -> result.remove("reason")
            else -> result.put("reason", "Clipboard readback differs from the requested state")
        }
    }

    private fun failed(error: Exception) {
        val read = data.optJSONObject(if (run.command == "clipboard.get") "read" else "readback")
        val write = data.optJSONObject("write")
        val state =
            when {
                write?.optBoolean("attempted") == true -> Outcome.UNKNOWN
                read?.optBoolean("attempted") != true -> Outcome.NOT_SENT
                (error as? Rejected)?.code == "timeout" -> Outcome.UNKNOWN
                else -> Outcome.FAILED
            }
        result.put("result", state).put("reason", clipboardDiagnostic(message(error))).put("error", clipboardProblem(error))
        if (write != null && write.optBoolean("attempted") && !write.optBoolean("callReturned")) {
            write.put("error", clipboardProblem(error))
        } else {
            read?.put("error", clipboardProblem(error))
        }
    }

    private fun write() {
        val write = json("attempted" to false, "callReturned" to false)
        data.put("write", write)
        val invoke = access.prepareWrite(run.command, run.args.text("value").takeIf { run.command == "clipboard.set" })
        current()
        val pending = copy(result)
        pending.getJSONObject("data").getJSONObject("write").put("attempted", true)
        dispatch(pending)
        write.put("attempted", true)
        invoke()
        write.put("callReturned", true)
        run.remember(result)
    }

    private fun read(): ClipboardClip? {
        val field = if (run.command == "clipboard.get") "read" else "readback"
        val facts = json("attempted" to false, "callReturned" to false, "returnedClip" to null)
        data.put(field, facts)
        current()
        val invoke = access.prepareRead()
        current()
        val pending = copy(result)
        pending
            .getJSONObject("data")
            .getJSONObject(field)
            .put("attempted", true)
            .put("startedMs", SystemClock.elapsedRealtime())
        run.begin(pending)
        facts.put("attempted", true).put("startedMs", SystemClock.elapsedRealtime())
        val clip = invoke()
        facts.put("callReturned", true).put("returnedClip", clip != null).put("returnedMs", SystemClock.elapsedRealtime())
        run.remember(result)
        current()
        return clip
    }

    private fun acceptedEmpty(facts: JSONObject): Boolean {
        val basis =
            try {
                access.emptyBasis(current)
            } catch (error: Exception) {
                json("accepted" to false, "error" to clipboardProblem(error))
            }
        facts.put("emptyBasis", basis)
        return basis.getBoolean("accepted")
    }

    private fun classifyEmpty(facts: JSONObject) {
        val accepted = acceptedEmpty(facts)
        result.put("result", if (accepted) Outcome.DONE else Outcome.UNKNOWN)
        val reason =
            if (accepted) {
                "Null treated as empty using this read's admission sample"
            } else {
                "Null clipboard state has no current empty-state admission"
            }
        result.put("reason", reason)
    }

    private fun matchesSet(clip: ClipboardClip): Boolean {
        if (run.command != "clipboard.set") return false
        if (clip.itemCount != 1 || clip.mimeTypeCount != 1) return false
        if (clip.mimeType(0) != "text/plain") return false
        return clip.label() == null &&
            clip.field(0, "text") == run.args.getString("value") &&
            listOf("htmlText", "uri", "intent").all { clip.field(0, it) == null }
    }
}
