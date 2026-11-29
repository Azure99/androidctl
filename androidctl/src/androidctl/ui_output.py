"""Human-readable UI results, independent of RPC and artifact delivery."""

from __future__ import annotations

import json
import unicodedata
from typing import Any

from .output import (
    DispatchState,
    HeadingReason,
    Output,
    OverrideReason,
    ReasonChoice,
    UiCommandFacts,
    display_name,
)
from .protocol import CLIPBOARD_COMMANDS, NOTIFICATION_READS, READ_ONLY_COMMANDS, Result

FILL_STEPS = (("focus", "focus"), ("fill", "fill"), ("submit", "ime"))


def counts_observation_text(command: str) -> bool:
    """Count observation bytes in the footer, including screenshot window text."""
    return command not in NOTIFICATION_READS | CLIPBOARD_COMMANDS


def expects_ui_tree(command: str) -> bool:
    """Suggest snapshot for a missing tree. A screenshot does not request one."""
    return counts_observation_text(command) and command != "screenshot"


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
        (),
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
    observation_visible: bool = False,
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
    reasons, displayed_reason = reason_facts(result, steps)
    dispatch = result.data.get("dispatchStarted")
    if command in READ_ONLY_COMMANDS:
        dispatch_state = DispatchState.NOT_APPLICABLE
    elif isinstance(dispatch, bool):
        dispatch_state = DispatchState.SENT if dispatch else DispatchState.NOT_SENT
    elif result.result == "not sent":
        dispatch_state = DispatchState.NOT_SENT
    else:
        dispatch_state = DispatchState.UNKNOWN
    facts = UiCommandFacts(
        dispatch=dispatch_state,
        read_only=command in READ_ONLY_COMMANDS,
        expects_ui_tree=expects_ui_tree(command),
        observation_available=observed,
        error_diagnostic=reasons,
    )
    focused_input = result.data.get("effect", {}).get("focusedInput", {})
    if focused_input:
        facts.focused_text = "requested text is in focused " + str(focused_input["ref"])
        if focused_input.get("action") == "ime":
            facts.focused_editor_ref = str(focused_input["ref"])
    summary = change_summary(
        result.data,
        concise=result.result == "done",
        include_verification_note=result.result != "UNKNOWN",
    )
    if summary:
        facts.change = summary
    facts.dispatch_route.extend(dispatch_facts(result, command, compound=compound))
    facts.observation_timing.extend(
        observation_facts(result, command, observation_visible=observation_visible)
    )
    facts.value_verification.extend(
        value_facts(
            result.data,
            omit_error=displayed_reason if result.result == "UNKNOWN" else None,
        )
    )
    facts.selected_objects.extend(target_facts(result, command))
    facts.input_arguments.extend(
        input_facts(result.data, concise_success=concise_success)
    )
    facts.action_callback.extend(action_callback_facts(result.data))
    if command == "clipboard.get":
        facts.clipboard_contents.extend(clipboard_get_facts(result))
    elif command in CLIPBOARD_COMMANDS:
        facts.clipboard_contents.extend(declared_field_facts(result, command))
    if command == "select":
        facts.selection_result.extend(declared_field_facts(result, command))
    facts.launch_result.extend(launch_facts(result, command))
    if command == "type" and result.result != "done" and "textLength" in result.data:
        facts.input_arguments.append("textLength=" + str(result.data["textLength"]))
    if result.data.get("selected", {}).get("action") == "touch":
        facts.dispatch_route.append("channel=touch")
    for step, item, default_action in steps:
        if result.result == "done" and step == "focus" and item["result"] == "done":
            continue
        facts.step_outcomes.append(
            step_facts(
                step,
                item,
                default_action,
                result.result,
                heading_reason=displayed_reason,
            )
        )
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
        facts.predicate.append(
            "match="
            + compact(predicate_summary(predicate, concise=result.result == "done"))
        )
    if command == "wait":
        facts.search_progress.extend(declared_field_facts(result, command))
    facts.search_progress.extend(scroll_search_facts(result, command))
    facts.sample_completeness.extend(completeness_facts(result))
    facts.image_properties.extend(image_facts(result))
    facts.delivery_problems.extend(delivery_problem_facts(result, command))
    if command in NOTIFICATION_READS:
        facts.notification_results.extend(declared_field_facts(result, command))
        if result.error is not None and result.error.message != result.reason:
            facts.error_diagnostic.append(
                "errorMessage=" + structured_json(result.error.message)
            )
    heading_reason: HeadingReason = ReasonChoice.USE_RESULT
    if displayed_reason is not None:
        heading_reason = OverrideReason(displayed_reason)
    elif steps:
        heading_reason = ReasonChoice.OMIT
    output.heading(
        result,
        facts=facts,
        reason=heading_reason,
    )
    if command in NOTIFICATION_READS:
        for item in result.data.get("notifications", []):
            output.echo("notification=" + structured_json(item))
    for line in selection_lines(result.data, compound=compound, steps=steps):
        output.echo(line)


def reason_facts(
    result: Result,
    steps: list[tuple[str, dict[str, Any], str]],
) -> tuple[list[str], str | None]:
    parts: list[str] = []
    displayed_reason = None
    reason = result.reason
    if reason and steps:
        step_summary = "; ".join(f"{step}={item['result']}" for step, item, _ in steps)
        if reason == step_summary:
            reason = None
        elif reason.endswith("; " + step_summary):
            reason = reason[: -len("; " + step_summary)]
    if result.result != "done" or result.exit_code() != 0:
        if not reason and result.error is not None:
            reason = result.error.message
        displayed_reason = reason
    if result.error is None or not steps:
        return parts, displayed_reason
    if result.error.message not in (reason or "") and all(
        result.error.message not in (item.get("reason") or "") for _, item, _ in steps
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
    return parts


def observation_facts(
    result: Result, command: str, *, observation_visible: bool
) -> list[str]:
    parts = []
    if observation_visible:
        if result.data.get("snapshotCached"):
            parts.append("cached")
        elif (
            command == "find"
            and result.data.get("snapshotCached") is False
            and "snapshotCompleteness" in result.data
        ):
            parts.append("fresh")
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


def target_facts(result: Result, command: str) -> list[str]:
    data = result.data
    parts: list[str] = []
    selected = data.get("selected", {})
    if not selected:
        selected = data.get("fill", {}).get("data", {}).get("selected", {})
    selected_ref = (selected.get("target") or {}).get("ref")
    resolved_ref = (data.get("resolved", {}).get("target") or {}).get("ref")
    requested_ref = (data.get("requested", {}).get("target") or {}).get("ref")
    if selected_ref:
        parts.append("ref=" + str(selected_ref))
    elif resolved_ref:
        parts.append("ref=" + str(resolved_ref))
    elif requested_ref:
        parts.append("requestedRef=" + str(requested_ref))
    if command == "open" and result.result == "done":
        matching = data.get("landing", {}).get("matchingTasks")
        if matching:
            parts.append("display=" + str(matching[0]["displayId"]))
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


def compact(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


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
    if no_baseline and settle != "loading" and data.get("loading") is not True:
        transition_note = "no comparison baseline"
    else:
        transition_note = "page may still be transitioning"
    if effect.get("state") == "changed" and initial_state == "unchanged":
        notes.append("original target changed despite unchanged whole-page comparison")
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
    step: str,
    item: dict[str, Any],
    default_action: str,
    result: str,
    *,
    heading_reason: str | None = None,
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
        step_reason = reason
        if reason == heading_reason:
            # The heading already sends any following lines to the body.
            step_reason, _, _ = reason.partition("\n")
        facts.append("reason=" + compact(step_reason))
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
