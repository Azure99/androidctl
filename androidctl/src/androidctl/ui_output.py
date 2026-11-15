"""Human-readable UI results, independent of RPC and artifact delivery."""

from __future__ import annotations

import json
import os
import unicodedata
from typing import Any

from .output import Output, display_name
from .protocol import CLIPBOARD_COMMANDS, NOTIFICATION_READS, READ_ONLY_COMMANDS, Result

FILL_STEPS = (("focus", "focus"), ("fill", "fill"), ("submit", "ime"))


def predicate_summary(
    predicate: dict[str, Any], *, concise: bool = False
) -> dict[str, Any]:
    summary = dict(predicate)
    summary.pop("baselineAgeMs", None)
    if concise:
        for field in (
            "sequence",
            "sampleMs",
            "baselineSequence",
            "baselineFinishedMs",
            "baselineComputedAtMs",
            "observations",
        ):
            summary.pop(field, None)
    if isinstance(refs := predicate.get("refs"), list):
        summary["refs"] = refs[:20]
        summary.setdefault("matches", len(refs))
    return summary


# Fields keep their declared order. Successful receipts omit failure-only facts.
COMMAND_FIELDS: dict[str, tuple[tuple[str, ...], tuple[str, ...]]] = {
    **dict.fromkeys(
        CLIPBOARD_COMMANDS,
        (
            ("read", "clipboard", "write", "readback"),
            ("read", "clipboard", "write", "readback"),
        ),
    ),
    **dict.fromkeys(
        NOTIFICATION_READS,
        (
            ("supportedCount", "deliveredCount", "omittedCount", "partial", "omitted"),
            ("supportedCount", "deliveredCount", "omittedCount", "partial", "omitted"),
        ),
    ),
    "select": (
        ("beforeSelection", "afterSelection"),
        (
            "request",
            "focus",
            "focusIdentity",
            "selectionAttempted",
            "beforeSelection",
            "afterSelection",
        ),
    ),
    "open": (
        ("taskMovement",),
        (
            "launchCode",
            "launchCodeName",
            "resolvedType",
            "grantReadUriPermission",
            "handler",
            "handlerError",
            "candidateCount",
            "candidates",
            "candidatesOmitted",
            "preflight",
            "landing",
            "landingError",
            "permissionPromptError",
            "launchError",
            "taskMovement",
        ),
    ),
    "scroll-until": (
        ("completedSteps",),
        (
            "completedSteps",
            "containsSummary",
            "stopReason",
            "finalCheckUnavailable",
        ),
    ),
    "wait": (("cutoffStage",), ("cutoffStage",)),
}


def declared_field_facts(result: Result, command: str) -> list[str]:
    done_fields, other_fields = COMMAND_FIELDS[command]
    fields = done_fields if result.result == "done" else other_fields
    render = (
        structured_json
        if command in CLIPBOARD_COMMANDS | NOTIFICATION_READS
        else compact
    )
    return [
        ("stop" if field == "stopReason" else field)
        + "="
        + (
            str(result.data[field])
            if field == "stopReason"
            else render(result.data[field])
        )
        for field in fields
        if field in result.data
    ]


def result_line(
    result: Result,
    command: str,
    output: Output,
    *,
    observed: bool = True,
) -> None:
    compound = command == "fill"
    concise_success = result.result == "done" and command not in READ_ONLY_COMMANDS
    steps = (
        [
            (step, result.data[step], action)
            for step, action in FILL_STEPS
            if isinstance(result.data.get(step), dict)
        ]
        if compound
        else []
    )
    parts = [f"{display_name(result.command, quoted=False)}: {result.result}"]
    reasons, displayed_reason = reason_facts(result, command, steps, output)
    parts.extend(reasons)
    summary = change_summary(
        result.data,
        concise=result.result == "done",
        include_verification_note=result.result != "UNKNOWN",
    )
    if summary:
        parts.append(summary)
    if result.data.get("snapshotCached"):
        parts.append("cached")
    elif (
        command == "find"
        and result.data.get("snapshotCached") is False
        and "snapshotCompleteness" in result.data
    ):
        parts.append("fresh")
    parts.extend(dispatch_facts(result, command, compound=compound))
    parts.extend(observation_facts(result))
    parts.extend(
        value_facts(
            result.data,
            omit_error=displayed_reason if result.result == "UNKNOWN" else None,
        )
    )
    parts.extend(observed_target_facts(result.data))
    parts.extend(input_facts(result.data, concise_success=concise_success))
    parts.extend(action_callback_facts(result.data))
    if command == "clipboard.get":
        parts.extend(clipboard_get_facts(result))
    elif command in CLIPBOARD_COMMANDS:
        parts.extend(declared_field_facts(result, command))
    if command == "select":
        parts.extend(declared_field_facts(result, command))
    parts.extend(launch_facts(result, command))
    if command == "type" and result.result != "done" and "textLength" in result.data:
        parts.append("textLength=" + str(result.data["textLength"]))
    if result.data.get("selected", {}).get("action") == "touch":
        parts.append("channel=touch")
    for step, item, default_action in steps:
        if result.result == "done" and step == "focus" and item["result"] == "done":
            continue
        parts.append(step_facts(step, item, default_action, result.result))
    if result.data.get("predicate"):
        predicate = result.data["predicate"]
        if (
            command == "scroll-until"
            and result.result == "done"
            and result.data.get("stopReason") == "found"
        ):
            predicate = {
                field: predicate[field]
                for field in ("complete", "unknown")
                if field in predicate
            }
        parts.append(
            "match="
            + compact(predicate_summary(predicate, concise=result.result == "done"))
        )
    if command == "wait":
        parts.extend(declared_field_facts(result, command))
    parts.extend(scroll_search_facts(result, command))
    parts.extend(completeness_facts(result))
    if (
        command not in NOTIFICATION_READS | CLIPBOARD_COMMANDS | {"screenshot"}
        and not observed
        and (result.result != "not sent" or command in READ_ONLY_COMMANDS)
        and result.result in {"not sent", "failed", "UNKNOWN"}
    ):
        parts.append("Observation: unavailable; run snapshot")
    for field in ("snapshotPath", "imagePath"):
        if field in result.data:
            parts.append(field + "=" + compact(display_path(result.data[field])))
    parts.extend(image_facts(result))
    parts.extend(delivery_problem_facts(result, command))
    parts.extend(unknown_facts(result, command))
    if command in NOTIFICATION_READS:
        parts.extend(declared_field_facts(result, command))
        if result.error is not None and result.error.message != result.reason:
            parts.append("errorMessage=" + structured_json(result.error.message))
    output.echo("; ".join(parts) + output.context(result))
    if command in NOTIFICATION_READS:
        for item in result.data.get("notifications", []):
            output.echo("notification=" + structured_json(item))
    for line in selection_lines(result.data, compound=compound, steps=steps):
        output.echo(line)


def reason_facts(
    result: Result,
    command: str,
    steps: list[tuple[str, dict[str, Any], str]],
    output: Output,
) -> tuple[list[str], str | None]:
    parts = []
    displayed_reason = None
    reason = result.reason
    if reason and steps:
        step_summary = "; ".join(f"{step}={item['result']}" for step, item, _ in steps)
        if reason == step_summary:
            reason = None
        elif reason.endswith("; " + step_summary):
            reason = reason[: -len("; " + step_summary)]
    if (
        reason
        and (result.result != "done" or result.exit_code() != 0)
        and command != "clipboard.get"
        and (not steps or all(reason != item.get("reason") for _, item, _ in steps))
    ):
        parts.append(display_name(reason, quoted=False))
        displayed_reason = reason
    if result.error is not None:
        parts.extend(output.error_fields(result))
        if (
            steps
            and result.error.message not in (reason or "")
            and all(
                result.error.message not in (item.get("reason") or "")
                for _, item, _ in steps
            )
        ):
            parts.append("errorMessage=" + compact(result.error.message))
    return parts, displayed_reason


def dispatch_facts(result: Result, command: str, *, compound: bool) -> list[str]:
    parts = []
    if command not in READ_ONLY_COMMANDS:
        dispatch = result.data.get("dispatchStarted")
        if dispatch is False or (
            result.result != "done"
            and (result.result != "not sent" or isinstance(dispatch, bool))
        ):
            parts.append(
                "dispatchStarted="
                + (str(dispatch).lower() if isinstance(dispatch, bool) else "unknown")
            )
        if compound and "fill" not in result.data:
            parts.append("step results=unknown")
        if route := mapped_scroll_route(
            result.data.get("requested", {}), result.data.get("selected", {})
        ):
            parts.append("route=" + route)
        resolved = result.data.get("resolved", {})
        if resolved.get("method") == "selector" and (
            target := resolved.get("target", {})
        ).get("ref"):
            parts.append("ref=" + target["ref"])
    return parts


def observation_facts(result: Result) -> list[str]:
    parts = []
    if result.data.get("freshRepair") is True:
        parts.append("timing=ref-repair")
        parts.append("Rejected REF was not verified for this sample")
    elif result.data.get("snapshotBeforeAction"):
        parts.append("timing=before-action")
    if "matches" in result.data:
        parts.append(f"matches={result.data['matches']}")
        if "offscreenMatches" in result.data:
            parts.append(f"offscreenMatches={result.data['offscreenMatches']}")
    if result.data.get("notice"):
        parts.append(display_name(result.data["notice"], quoted=False))
    if result.data.get("loading") is True and result.data.get("settle") != "loading":
        parts.append("loading detected")
    if (
        result.result == "done"
        and result.data.get("reveal", {}).get("visible") is False
    ):
        parts.append("target still offscreen")
    return parts


def launch_facts(result: Result, command: str) -> list[str]:
    if command != "open":
        return []
    parts = []
    if result.result != "done" and "intent" in result.data.get("requested", {}):
        parts.append("requestedIntent=" + compact(result.data["requested"]["intent"]))
        if result.data["requested"].get("moveExisting"):
            parts.append("moveExisting=true")
    parts.extend(declared_field_facts(result, "open"))
    if result.result == "done":
        intent = result.data.get("requested", {}).get("intent", {})
        component = (result.data.get("handler") or {}).get("component")
        if (
            ("url" in intent or "urlSummary" in intent)
            and "package" not in intent
            and "packageSummary" not in intent
            and component
        ):
            parts.append("handler=" + compact(component.split("/", 1)[0]))
        landing = result.data.get("landing", {})
        if matching := landing.get("matchingTasks"):
            parts.append("display=" + str(matching[0]["displayId"]))
            covered = sorted(
                {
                    task["activity"]
                    for task in matching
                    if task.get("confirmation") == "permissionPrompt"
                }
            )
            if covered:
                parts.append("coveredBy=" + compact(covered))
    return parts


def observed_target_facts(data: dict[str, Any]) -> list[str]:
    effect = data.get("effect", {})
    parts = []
    if field := effect.get("focusedInput"):
        parts.append("requested text is in focused " + str(field["ref"]))
        if field.get("action") == "ime":
            parts.append("next=ime " + str(field["ref"]))
    submit = data.get("submit", {}).get("data", {})
    target = submit.get("selected", {}).get("target", {})
    written = data.get("fill", {}).get("data", {}).get("selected", {}).get("target", {})
    if (
        submit.get("sent") is True
        and target.get("ref")
        and written.get("ref")
        and target["ref"] != written["ref"]
    ):
        parts.append("submitTarget=" + str(target["ref"]))
    return parts


def scroll_search_facts(result: Result, command: str) -> list[str]:
    parts: list[str] = []
    if command == "scroll-until" and "completedSteps" in result.data:
        parts.extend(declared_field_facts(result, command))
        if result.error is not None and result.reason != result.error.message:
            parts.append("errorMessage=" + compact(result.error.message))
        if "step" in result.data and result.result != "done":
            parts.append("step=" + compact(result.data["step"]))
    return parts


def completeness_facts(result: Result) -> list[str]:
    parts = []
    completeness = result.data.get("snapshotCompleteness", {})
    gaps = ["partial"] if completeness.get("partial") else []
    for field, name in (
        ("missingRecords", "missingRecords"),
        ("unavailableNodeCount", "unavailable"),
        ("incompleteParents", "incompleteParents"),
        ("offscreenIncompleteParents", "offscreenIncompleteParents"),
    ):
        if completeness.get(field):
            gaps.append(f"{name}={completeness[field]}")
    if gaps:
        parts.append("observationWarning=" + compact("; ".join(gaps)))
    return parts


def image_facts(result: Result) -> list[str]:
    parts = []
    if "imagePath" in result.data:
        image = result.data["image"]
        parts.append(f"imageSize={image['width']} x {image['height']} px")
        parts.append("imageMime=" + image["mimeType"])
        parts.append(
            f"imageSourceSize={image['sourceWidth']} x {image['sourceHeight']} px"
        )
        parts.append("imageMappingKnown=" + str(image["mappingKnown"]).lower())
        if image.get("kind") == "crop":
            for field in (
                "kind",
                "coordinateImageId",
                "at",
                "finishedMs",
                "requestedRegion",
                "region",
            ):
                parts.append(field + "=" + compact(image[field]))
        if "marks" in image:
            parts.append("imageMarks=" + compact(image["marks"]))
    return parts


def delivery_problem_facts(result: Result, command: str) -> list[str]:
    parts = []
    for field in (
        "snapshotError",
        "snapshotProblem",
        "windowsError",
        "imageError",
        "historyCleanupError",
        "cleanupError",
    ):
        if result.data.get(field):
            if result.result != "done" and result.data[field] == result.reason:
                continue
            if (
                field == "snapshotError"
                and result.data.get("snapshotProblem", {}).get("message")
                == result.data[field]
            ):
                continue
            parts.append(
                field
                + "="
                + (
                    structured_json(result.data[field])
                    if command in NOTIFICATION_READS | CLIPBOARD_COMMANDS
                    else compact(result.data[field])
                )
            )
    return parts


def unknown_facts(result: Result, command: str) -> list[str]:
    parts = []
    if result.result == "UNKNOWN":
        parts.append(
            "The launch already happened. Do not repeat it; tell the user which "
            "apps were moved to the virtual display"
            if result.error is not None and result.error.code == "unexpectedTaskMove"
            else "Read-only reply unavailable; query again"
            if command in NOTIFICATION_READS | {"clipboard.get"}
            else "Read-only reply unavailable; query again. "
            "For a new sample, run snapshot"
            if command in READ_ONLY_COMMANDS
            else "Do not repeat automatically; first check the effect "
            "with read-only observations"
        )
    return parts


def compact(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def display_path(value: str) -> str:
    try:
        return os.path.relpath(value)
    except ValueError:
        # Windows paths on another drive have no relative spelling.
        return value


def initial_change_state(data: dict[str, Any]) -> str | None:
    state = (
        data.get("observedChange", {}).get("state")
        or data.get("effect", {}).get("state")
        or data.get("settle")
    )
    return str(state) if state else None


def final_verification(data: dict[str, Any]) -> str | None:
    verification: str | None = data.get("verification")
    for step, _ in FILL_STEPS:
        step_verification = data.get(step, {}).get("data", {}).get("verification")
        if step_verification is not None:
            verification = step_verification
    return verification


def change_state(data: dict[str, Any]) -> str | None:
    state = initial_change_state(data)
    if state is None:
        return None
    if data.get("effect", {}).get("state") == "changed":
        state = "changed"
    if final_verification(data) in {"differs", "unobservable"}:
        state = "unknown"
    if data.get("settle") in {"unsettled", "loading"}:
        state = data["settle"]
    return state


def change_summary(
    data: dict[str, Any],
    *,
    concise: bool = False,
    include_verification_note: bool = True,
) -> str | None:
    change = data.get("observedChange", {})
    effect = data.get("effect", {})
    settle = data.get("settle")
    initial_state = initial_change_state(data)
    state = data.get("change") or change_state(data)
    if not state:
        return (
            "page may still be transitioning" if data.get("loading") is True else None
        )
    notes = []
    no_baseline = change.get("reason") == "No before observation for change comparison"
    if data.get("noChangeObserved") is True:
        transition_note = "no change observed within the observation window"
    elif no_baseline and settle != "loading" and data.get("loading") is not True:
        transition_note = "no comparison baseline"
    else:
        transition_note = "page may still be transitioning"
    locations = [
        dimension
        for dimension in ("windows", "selection", "content")
        if change.get(dimension, {}).get("state") == "changed"
    ]
    if effect.get("state") == "changed":
        if initial_state == "unchanged":
            notes.append(
                "original target changed despite unchanged whole-page comparison"
            )
        target = effect.get("target", {}).get("ref", "target")
        locations.append(str(target) + ":" + ",".join(effect.get("fields", {})))
    verification = final_verification(data)
    if verification in {"differs", "unobservable"}:
        if include_verification_note and (
            effect.get("state") == "changed"
            or initial_state in {"changed", "unchanged"}
        ):
            notes.append(
                "local target verification="
                + verification
                + " takes precedence over whole-page comparison"
            )
    elif (
        verification == "matches"
        and effect.get("state") != "changed"
        and initial_state == "unknown"
    ):
        notes.append("local target verified")
    if settle in {"unsettled", "loading"} or data.get("loading") is True:
        notes.append(transition_note)
    elif no_baseline:
        notes.append("no comparison baseline")
    if not no_baseline and (
        change.get("state") == "unknown"
        or effect.get("state") == "unknown"
        or any(
            change.get(dimension, {}).get("state") == "unknown"
            for dimension in ("windows", "selection", "content")
        )
    ):
        notes.append("change comparison is incomplete")
    summary = "change=" + str(state)
    if locations:
        summary += " at " + ",".join(locations)
    if notes and not concise:
        summary += " (" + display_name("; ".join(notes), quoted=False) + ")"
    elif concise and (
        settle in {"unsettled", "loading"} or data.get("loading") is True or no_baseline
    ):
        summary += " (" + transition_note + ")"
    return summary


def structured_json(value: Any) -> str:
    return "".join(
        display_name(char, quoted=False)
        if unicodedata.category(char) in {"Cc", "Cf"}
        else char
        for char in compact(value)
    )


def clipboard_get_facts(result: Result) -> list[str]:
    read = result.data.get("read", {})
    basis = read.get("emptyBasis", {})
    clipboard = result.data.get("clipboard", {})
    if read.get("returnedClip") is True:
        state = "content"
        reason = result.reason or (
            "ClipData returned; structure is incomplete"
            if clipboard.get("complete") is False
            else "ClipData returned"
        )
    elif read.get("returnedClip") is False and basis.get("accepted") is True:
        state = "empty"
        reason = (
            result.reason or "Null treated as empty using this read's admission sample"
        )
    else:
        state = "unavailable"
        error = read.get("error") or basis.get("error") or {}
        reason = (
            error.get("message")
            or result.reason
            or (result.error.message if result.error else None)
            or (
                "Null clipboard state has no current empty-state admission"
                if read.get("returnedClip") is False
                else "Clipboard read did not return a state"
            )
        )
    facts = [f"clipboard={state}", "clipboardReason=" + structured_json(reason)]
    if clipboard:
        facts.append("content=" + structured_json(clipboard))
    return facts


def action_callback_facts(data: dict[str, Any]) -> list[str]:
    issue = data.get("platform", {}).get("callbackError")
    return ["callbackError=" + structured_json(issue)] if issue else []


def value_facts(data: dict[str, Any], *, omit_error: str | None = None) -> list[str]:
    return [
        f"{field}=" + compact(data[field])
        for field in (
            "verification",
            "platformValue",
            "beforeRange",
            "afterRange",
            "beforeName",
            "afterName",
            "verificationSource",
            "verificationCutoffMs",
            "actualValue",
            "actualValueSummary",
            "checkedModel",
            "stateDescription",
            "stateDescriptionSummary",
            "verificationError",
        )
        if field in data
        and not (
            field == "verificationError"
            and omit_error is not None
            and data[field] == omit_error
        )
    ]


def step_facts(
    step: str, item: dict[str, Any], default_action: str, result: str
) -> str:
    facts = [f"{step}={item['result']}"]
    data = item.get("data", {})
    reason = item.get("reason") if item["result"] != "done" else None
    unsent_submit = (
        result == "UNKNOWN"
        and step == "submit"
        and item["result"] == "not sent"
        and data.get("sent") is False
    )
    if unsent_submit and reason == "Submit has not been dispatched":
        reason = None
    if reason:
        facts.append("reason=" + compact(reason))
    keep_sent = result != "done" or item["result"] != "done"
    if keep_sent and isinstance(data.get("sent"), bool) and not unsent_submit:
        facts.append("sent=" + str(data["sent"]).lower())
    elif keep_sent and not isinstance(data.get("sent"), bool):
        facts.append("sent=unknown")
    facts.extend(value_facts(data, omit_error=reason if result == "UNKNOWN" else None))
    facts.extend(
        input_facts(data, concise_success=result == "done" and item["result"] == "done")
    )
    facts.extend(action_callback_facts(data))
    selected = data.get("selected", {})
    if selected.get("action") and selected["action"] != default_action:
        facts.append("action=" + selected["action"])
        if selected.get("key"):
            facts.append("key=" + selected["key"])
    return ", ".join(facts)


def input_facts(data: dict[str, Any], *, concise_success: bool = False) -> list[str]:
    return [
        field + "=" + compact(data[field])
        for field in (
            "inputTarget",
            "point",
            "gesture",
            "keys",
            "cancel",
            "reveal",
        )
        if field in data and not concise_success
    ]


def selection_lines(
    data: dict[str, Any],
    *,
    compound: bool,
    steps: list[tuple[str, dict[str, Any], str]],
) -> list[str]:
    requested = data.get("requested", {})
    resolved = data.get("resolved", {})
    requested_ref = (requested.get("target") or {}).get("ref")
    resolved_ref = (resolved.get("target") or {}).get("ref")
    choices = (
        [(step, item.get("data", {}), action) for step, item, action in steps]
        if compound
        else [("", data, requested.get("action"))]
    )
    changed = bool(requested_ref and resolved_ref and requested_ref != resolved_ref)
    changed = changed or any(
        field in requested for field in ("actionId", "actionLabel", "actionName")
    )
    for _, facts, expected_action in choices:
        selected = facts.get("selected", {})
        selected_ref = (selected.get("target") or {}).get("ref")
        baseline = resolved_ref or requested_ref
        if baseline and selected_ref and baseline != selected_ref:
            changed = True
        if (
            expected_action
            and selected.get("action")
            and expected_action != selected["action"]
            and not mapped_scroll_route(requested, selected)
        ):
            changed = True
        if (
            not compound
            and requested.get("key")
            and selected.get("key")
            and requested["key"] != selected["key"]
        ):
            changed = True
    if not changed:
        return []
    lines = ["Requested: " + compact(requested)]
    if resolved:
        lines.append("Resolved: " + compact(resolved))
    for step, facts, _ in choices:
        prefix = step + " " if step else ""
        for field, title in (
            ("selected", "Selected"),
            ("verificationTarget", "Verification target"),
        ):
            if field in facts:
                lines.append(prefix + title + ": " + compact(facts[field]))
    return lines


def mapped_scroll_route(
    requested: dict[str, Any], selected: dict[str, Any]
) -> str | None:
    routes = {
        "scroll-up": {"page-up", "scroll-backward"},
        "scroll-down": {"page-down", "scroll-forward"},
        "scroll-left": {"page-left", "scroll-backward"},
        "scroll-right": {"page-right", "scroll-forward"},
        "scroll-page-up": {"page-up"},
        "scroll-page-down": {"page-down"},
        "scroll-page-left": {"page-left"},
        "scroll-page-right": {"page-right"},
    }
    action = requested.get("action", "")
    route = selected.get("action")
    if route in routes.get(action, set()):
        return f"{action.removeprefix('scroll-')}→{route}"
    return None
