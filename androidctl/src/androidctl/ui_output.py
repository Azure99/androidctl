"""Human-readable UI results, independent of RPC and artifact delivery."""

from __future__ import annotations

import json
from typing import Any

from .output import Output, display_name
from .protocol import CLIPBOARD_COMMANDS, NOTIFICATION_READS, READ_ONLY_COMMANDS, Result





# Fields keep their declared order. Successful receipts omit failure-only facts.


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
    if (
        and not observed
        and (result.result != "not sent" or command in READ_ONLY_COMMANDS)
        and result.result in {"not sent", "failed", "UNKNOWN"}
    ):
        parts.append("Observation: unavailable; run snapshot")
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
            else "Read-only reply unavailable; query again. "
            "For a new sample, run snapshot"
            if command in READ_ONLY_COMMANDS
            else "Do not repeat automatically; first check the effect "
            "with read-only observations"
        )
    return parts


def compact(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))






