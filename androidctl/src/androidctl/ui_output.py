"""Human-readable UI results, independent of RPC and artifact delivery."""

from __future__ import annotations

import json
import os
import unicodedata
from typing import Any

from .output import Output, display_name
from .protocol import CLIPBOARD_COMMANDS, NOTIFICATION_READS, READ_ONLY_COMMANDS, Result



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
    concise_success = result.result == "done" and command not in READ_ONLY_COMMANDS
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
    parts.extend(input_facts(result.data, concise_success=concise_success))
    parts.extend(action_callback_facts(result.data))
    parts.extend(launch_facts(result, command))
    if command == "type" and result.result != "done" and "textLength" in result.data:
        parts.append("textLength=" + str(result.data["textLength"]))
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
        and not observed
        and (result.result != "not sent" or command in READ_ONLY_COMMANDS)
        and result.result in {"not sent", "failed", "UNKNOWN"}
    ):
        parts.append("Observation: unavailable; run snapshot")
    for field in ("snapshotPath", "imagePath"):
        if field in result.data:
            parts.append(field + "=" + compact(display_path(result.data[field])))
    parts.extend(delivery_problem_facts(result, command))
    parts.extend(unknown_facts(result, command))
    output.echo("; ".join(parts) + output.context(result))


def reason_facts(
    result: Result,
    command: str,
    steps: list[tuple[str, dict[str, Any], str]],
    output: Output,
) -> tuple[list[str], str | None]:
    parts = []
    displayed_reason = None
    reason = result.reason
    if (
        reason
        and (result.result != "done" or result.exit_code() != 0)
    ):
        parts.append(display_name(reason, quoted=False))
        displayed_reason = reason
    if result.error is not None:
        parts.extend(output.error_fields(result))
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




def delivery_problem_facts(result: Result, command: str) -> list[str]:
    parts = []
    for field in (
        "snapshotError",
        "snapshotProblem",
        "windowsError",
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




def input_facts(data: dict[str, Any], *, concise_success: bool = False) -> list[str]:
    return [
        field + "=" + compact(data[field])
        for field in (
            "inputTarget",
            "keys",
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
