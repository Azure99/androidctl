"""Human-readable UI results, independent of RPC and artifact delivery."""

from __future__ import annotations

import json
import os
from typing import Any

from .output import Output, display_name
from .protocol import CLIPBOARD_COMMANDS, NOTIFICATION_READS, READ_ONLY_COMMANDS, Result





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
}


def declared_field_facts(result: Result, command: str) -> list[str]:
    done_fields, other_fields = COMMAND_FIELDS[command]
    fields = done_fields if result.result == "done" else other_fields
        else compact
    )
    return [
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
    if result.data.get("snapshotCached"):
        parts.append("cached")
    elif (
        command == "find"
        and result.data.get("snapshotCached") is False
        and "snapshotCompleteness" in result.data
    ):
        parts.append("fresh")
    parts.extend(launch_facts(result, command))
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




    if "matches" in result.data:
        parts.append(f"matches={result.data['matches']}")
        if "offscreenMatches" in result.data:
            parts.append(f"offscreenMatches={result.data['offscreenMatches']}")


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






