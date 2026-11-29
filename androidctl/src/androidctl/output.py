from __future__ import annotations

import json
import os
import re
import sys
import unicodedata
from dataclasses import dataclass, field
from datetime import datetime
from enum import Enum, StrEnum
from importlib.resources import files
from typing import ClassVar, TextIO, cast

import typer
from pydantic import BaseModel, TypeAdapter

from .protocol import READ_ONLY_COMMANDS, Result


class DispatchState(StrEnum):
    SENT = "true"
    NOT_SENT = "false"
    UNKNOWN = "unknown"
    NOT_APPLICABLE = "-"


class ReasonChoice(StrEnum):
    USE_RESULT = "use_result"
    OMIT = "omit"


@dataclass(frozen=True)
class OverrideReason:
    text: str


HeadingReason = ReasonChoice | OverrideReason


@dataclass(frozen=True)
class WrittenFile:
    name: str
    path: str


@dataclass
class UiCommandFacts:
    dispatch: DispatchState
    read_only: bool
    expects_ui_tree: bool
    observation_available: bool
    input_arguments: list[str] = field(default_factory=list)
    dispatch_route: list[str] = field(default_factory=list)
    step_outcomes: list[str] = field(default_factory=list)
    action_callback: list[str] = field(default_factory=list)
    selected_objects: list[str] = field(default_factory=list)
    focused_text: str | None = None
    change: str | None = None
    observation_timing: list[str] = field(default_factory=list)
    value_verification: list[str] = field(default_factory=list)
    predicate: list[str] = field(default_factory=list)
    sample_completeness: list[str] = field(default_factory=list)
    clipboard_contents: list[str] = field(default_factory=list)
    notification_results: list[str] = field(default_factory=list)
    selection_result: list[str] = field(default_factory=list)
    launch_result: list[str] = field(default_factory=list)
    search_progress: list[str] = field(default_factory=list)
    image_properties: list[str] = field(default_factory=list)
    delivery_problems: list[str] = field(default_factory=list)
    error_diagnostic: list[str] = field(default_factory=list)
    focused_editor_ref: str | None = None


@dataclass
class JobCommandFacts:
    dispatch: DispatchState
    job_id: str | None = None
    output_queries: list[str] = field(default_factory=list)
    written_files: list[WrittenFile] = field(default_factory=list)
    uncertainty_guidance: str = "Do not repeat this action automatically."


@dataclass
class ManagementCommandFacts:
    dispatch: DispatchState = DispatchState.NOT_APPLICABLE
    previous_session: str | None = None
    selected_device: str | None = None
    selection_problem: str | None = None
    empty_result: str | None = None
    cleanup_confirmed: bool = False
    accepted_syntax: list[str] = field(default_factory=list)


@dataclass
class ExportCommandFacts:
    written_files: list[WrittenFile] = field(default_factory=list)


CommandFacts = (
    UiCommandFacts | JobCommandFacts | ManagementCommandFacts | ExportCommandFacts
)


class Slot(StrEnum):
    SENT = "sent"
    TARGET = "target"
    SCREEN = "screen"
    FILES = "files"
    NEXT = "next"
    BODY = "body"


class Fact(Enum):
    """Each named receipt fact has one destination in default text."""

    DISPATCH = Slot.SENT, "Dispatch state"
    INPUT_ARGUMENTS = Slot.SENT, "Input arguments"
    DISPATCH_ROUTE = Slot.SENT, "Dispatch route"
    STEP_OUTCOMES = Slot.SENT, "Fill steps"
    ACTION_CALLBACK = Slot.SENT, "Action callback"

    SELECTED_OBJECTS = Slot.TARGET, "UI targets"
    DISPLAY_TARGET = Slot.TARGET, "Display target"
    CONTEXT = Slot.TARGET, "Implicit device and session"
    SELECTED_DEVICE = Slot.TARGET, "Selected device"
    PREVIOUS_SESSION = Slot.TARGET, "Previous session"
    CLOSED_TASKS = Slot.TARGET, "Tasks at session close"
    JOB_ID = Slot.TARGET, "Job ID"

    CHANGE = Slot.SCREEN, "Page change"
    NO_CHANGE_OBSERVED = Slot.SCREEN, "No change observed"
    OBSERVATION_TIMING = Slot.SCREEN, "Observation and timing"
    VALUE_VERIFICATION = Slot.SCREEN, "Value verification"
    PREDICATE = Slot.SCREEN, "Condition match"
    SAMPLE_COMPLETENESS = Slot.SCREEN, "Sampling gaps"

    OBSERVATION_PATH = Slot.FILES, "Observation path"
    IMAGE_PATH = Slot.FILES, "Image path"
    WRITTEN_FILES = Slot.FILES, "Other written paths"

    FOCUSED_EDITOR = Slot.NEXT, "Focused editor"
    ADJUST_SCOPE = Slot.NEXT, "Adjust scope"
    OPEN_APP = Slot.NEXT, "Empty work display"
    MISSING_OBSERVATION = Slot.NEXT, "Missing observation"
    UNCERTAIN = Slot.NEXT, "Uncertain result"
    OUTPUT_QUERIES = Slot.NEXT, "Output queries"
    ACCEPTED_SYNTAX = Slot.NEXT, "Accepted syntax"
    TASK_GUIDANCE = Slot.NEXT, "Task instructions"
    CHECK_CONNECTION = Slot.NEXT, "Check local connection"
    USER_STOP = Slot.NEXT, "User intervention"

    FOCUSED_TEXT = Slot.BODY, "Focused text"
    CLIPBOARD_CONTENTS = Slot.BODY, "Clipboard"
    NOTIFICATION_RESULTS = Slot.BODY, "Notifications"
    SELECTION_RESULT = Slot.BODY, "Text selection"
    LAUNCH_RESULT = Slot.BODY, "Launch"
    SEARCH_PROGRESS = Slot.BODY, "Search progress"
    IMAGE_PROPERTIES = Slot.BODY, "Image properties"
    DELIVERY_PROBLEMS = Slot.BODY, "Delivery problems"
    ERROR_DIAGNOSTIC = Slot.BODY, "Error details"
    RESULT_DETAIL = Slot.BODY, "Result details"
    SELECTION_PROBLEM = Slot.BODY, "Device selection problem"
    EMPTY_RESULT = Slot.BODY, "Empty list"
    CLEANUP_CONFIRMED = Slot.BODY, "Session cleanup"
    LOCAL_CLOSE_ERROR = Slot.BODY, "Local cleanup failure"
    DEVICE_SOURCE = Slot.BODY, "Device source only"
    SESSION_DISPLAY = Slot.BODY, "Current session display"
    TASK_ACTION = Slot.BODY, "taskAction"
    TASK_MOVEMENT = Slot.BODY, "taskMovement"
    TASK_RESULTS = Slot.BODY, "taskResults outside session close"
    WORK_DISPLAYS = Slot.BODY, "workDisplays"
    FINAL_HANDLINGS = Slot.BODY, "finalHandlings"
    VISIBILITY_WARNING = Slot.BODY, "taskVisibilityWarning"
    MAIN_PROTECTION = Slot.BODY, "mainProtection"
    EXPOSED_TASK = Slot.BODY, "exposedTaskId"
    INVALIDATED_REFS = Slot.BODY, "uiRefsInvalidated"
    TASK_DETAILS = Slot.BODY, "Task details"
    TASK_STOP_CONTEXT = Slot.BODY, "Task instructions after a stop"

    def __init__(self, slot: Slot, label: str) -> None:
        self.slot = slot
        self.label = label


class OutputSlots:
    def __init__(self) -> None:
        self.lines: dict[Slot, list[str]] = {slot: [] for slot in Slot}

    def add(self, fact: Fact, *values: str) -> None:
        self.lines[fact.slot].extend(values)


class ReasonCode(BaseModel):
    code: str
    category: str


REASON_CODES = TypeAdapter(list[ReasonCode]).validate_json(
    files("androidctl.contract_data").joinpath("reason-codes.json").read_bytes()
)
REASON_CATEGORIES = {entry.code: entry.category for entry in REASON_CODES}


def display_name(value: str, *, quoted: bool = True) -> str:
    encoded = "".join(
        f"\\u{ord(char):04x}" if unicodedata.category(char) in ("Cc", "Cf") else char
        for char in json.dumps(value, ensure_ascii=False)
    )
    return encoded if quoted else encoded[1:-1]


def terminal_text(text: str) -> str:
    return "".join(
        (
            f"\\x{ord(char):02x}"
            if (ord(char) < 32 and char not in "\n\t") or 127 <= ord(char) <= 159
            else char
        )
        for char in text
    )


def omit_inline_data(text: str) -> str:
    """Keep a data URI's type visible without printing its embedded payload."""
    return re.sub(
        r"(?<![\w+.-])(data:[^\s,\"<>]*),[^\s\"<>]*",
        r"\1,[omitted]",
        text,
        flags=re.IGNORECASE,
    )


def display_path(value: str) -> str:
    try:
        return os.path.relpath(value)
    except ValueError:
        return value


class Output:
    """One command owns its delivery errors, independently of its remote result."""

    TASK_FIELDS: ClassVar[dict[str, Fact]] = {
        "taskAction": Fact.TASK_ACTION,
        "taskMovement": Fact.TASK_MOVEMENT,
        "taskResults": Fact.TASK_RESULTS,
        "workDisplays": Fact.WORK_DISPLAYS,
        "finalHandlings": Fact.FINAL_HANDLINGS,
        "taskVisibilityWarning": Fact.VISIBILITY_WARNING,
        "mainProtection": Fact.MAIN_PROTECTION,
        "exposedTaskId": Fact.EXPOSED_TASK,
        "uiRefsInvalidated": Fact.INVALIDATED_REFS,
    }
    OBSERVATION_FILE_FIELDS: ClassVar[dict[str, Fact]] = {
        "snapshotPath": Fact.OBSERVATION_PATH,
        "imagePath": Fact.IMAGE_PATH,
    }

    def __init__(self) -> None:
        self.errors: dict[str, str] = {}
        self.text_result = False
        self.body_printed_bytes = 0

    def heading(
        self,
        result: Result,
        *,
        facts: CommandFacts | None = None,
        reason: HeadingReason = ReasonChoice.USE_RESULT,
    ) -> None:
        category = None
        if result.result != "done" and result.error is not None:
            category = REASON_CATEGORIES.get(result.error.code)
        empty_work_display = category == "openApp"
        requires_user = category == "user" or result.session_released
        slots = self.classify_facts(
            result, facts, empty_work_display=empty_work_display
        )
        title = f"{display_name(result.command, quoted=False)}: {result.result}"
        title_reason: str | None
        if isinstance(reason, OverrideReason):
            title_reason = reason.text
        elif reason == ReasonChoice.USE_RESULT:
            title_reason = result.reason
        else:
            title_reason = None
        if title_reason and (result.result != "done" or result.exit_code() != 0):
            title += "; " + display_name(title_reason.partition("\n")[0], quoted=False)
            remainder = title_reason.partition("\n")[2]
            if remainder:
                slots.add(Fact.RESULT_DETAIL, display_name(remainder, quoted=False))
        elif title_reason:
            slots.add(Fact.RESULT_DETAIL, display_name(title_reason, quoted=False))
        elif (
            reason != ReasonChoice.OMIT
            and result.result != "done"
            and result.error is not None
        ):
            title += "; " + display_name(
                result.error.message.partition("\n")[0], quoted=False
            )
        if result.error is not None:
            title += "; code=" + result.error.code
            slots.add(Fact.ERROR_DIAGNOSTIC, *self.error_fields(result))
        default_exit = Result(command=result.command, result=result.result).exit_code()
        if result.exit_code() != default_exit:
            title += f"; exit={result.exit_code()}"
        self.echo(title)
        command_target = result.data.get("target")
        session = result.data.get("session")
        if command_target is not None:
            slots.add(Fact.DISPLAY_TARGET, "target=" + json.dumps(command_target))
        elif isinstance(session, dict) and session.get("target") is not None:
            slots.add(Fact.SESSION_DISPLAY, "target=" + json.dumps(session["target"]))
        self.add_context(result, slots)
        for field_name, fact in self.TASK_FIELDS.items():
            if field_name not in result.data:
                continue
            value = result.data[field_name]
            if fact in (Fact.FINAL_HANDLINGS, Fact.VISIBILITY_WARNING) and not value:
                continue
            if fact == Fact.TASK_RESULTS and result.command == "session close":
                fact = Fact.CLOSED_TASKS
            slots.add(fact, field_name + "=" + json.dumps(value, ensure_ascii=False))
        self.add_task_facts(
            result,
            slots,
            empty_work_display=empty_work_display,
            guidance=Fact.TASK_STOP_CONTEXT if requires_user else Fact.TASK_GUIDANCE,
        )
        if result.data.get("localCloseError"):
            slots.add(
                Fact.CHECK_CONNECTION,
                "Inspect the local connection with androidctl daemon status.",
            )
            slots.add(
                Fact.LOCAL_CLOSE_ERROR,
                "local connection cleanup unconfirmed; localCloseError="
                + display_name(result.data["localCloseError"]),
            )
        for fact_name, fact in self.OBSERVATION_FILE_FIELDS.items():
            if result.data.get(fact_name):
                slots.add(
                    fact,
                    fact_name
                    + "="
                    + display_name(display_path(str(result.data[fact_name]))),
                )
        if requires_user:
            slots.lines[Slot.NEXT].clear()
            if result.session_released:
                slots.add(
                    Fact.USER_STOP,
                    "The user released this session. If they have since asked to "
                    "resume the original task, continue without reconfirming. "
                    "Otherwise stop that task, briefly report progress, remaining "
                    "work and any jobs that may still be running, then end without "
                    "asking to continue. Other tasks are unaffected.",
                )
            else:
                slots.add(Fact.USER_STOP, "Stop and tell the user.")
        for slot, values in slots.lines.items():
            if slot == Slot.BODY:
                continue
            self.echo(slot + ": " + ("; ".join(values) if values else "-"))
            if (
                slot == Fact.NO_CHANGE_OBSERVED.slot
                and result.data.get("noChangeObserved") is True
            ):
                self.echo("  no change observed within the observation window")
        self.text_result = True
        for detail in slots.lines[Slot.BODY]:
            self.echo(detail)

    def classify_facts(
        self, result: Result, facts: CommandFacts | None, *, empty_work_display: bool
    ) -> OutputSlots:
        slots = OutputSlots()
        if isinstance(facts, UiCommandFacts | JobCommandFacts | ManagementCommandFacts):
            slots.add(Fact.DISPATCH, facts.dispatch.value)
        else:
            slots.add(Fact.DISPATCH, DispatchState.NOT_APPLICABLE.value)
        if isinstance(facts, UiCommandFacts):
            slots.add(Fact.INPUT_ARGUMENTS, *facts.input_arguments)
            slots.add(Fact.DISPATCH_ROUTE, *facts.dispatch_route)
            slots.add(Fact.STEP_OUTCOMES, *facts.step_outcomes)
            slots.add(Fact.ACTION_CALLBACK, *facts.action_callback)
            slots.add(Fact.SELECTED_OBJECTS, *facts.selected_objects)
            if facts.change:
                slots.add(Fact.CHANGE, facts.change)
            slots.add(Fact.OBSERVATION_TIMING, *facts.observation_timing)
            slots.add(Fact.VALUE_VERIFICATION, *facts.value_verification)
            slots.add(Fact.PREDICATE, *facts.predicate)
            slots.add(Fact.SAMPLE_COMPLETENESS, *facts.sample_completeness)
            if facts.focused_text:
                slots.add(Fact.FOCUSED_TEXT, facts.focused_text)
            slots.add(Fact.CLIPBOARD_CONTENTS, *facts.clipboard_contents)
            slots.add(Fact.NOTIFICATION_RESULTS, *facts.notification_results)
            slots.add(Fact.SELECTION_RESULT, *facts.selection_result)
            slots.add(Fact.LAUNCH_RESULT, *facts.launch_result)
            slots.add(Fact.SEARCH_PROGRESS, *facts.search_progress)
            slots.add(Fact.IMAGE_PROPERTIES, *facts.image_properties)
            slots.add(Fact.DELIVERY_PROBLEMS, *facts.delivery_problems)
            slots.add(Fact.ERROR_DIAGNOSTIC, *facts.error_diagnostic)
            if facts.focused_editor_ref is not None:
                slots.add(Fact.FOCUSED_EDITOR, "ime " + facts.focused_editor_ref)
            if empty_work_display:
                return slots
            if result.result in {"not sent", "failed", "UNKNOWN"}:
                if result.error is not None and result.error.code == "scopeMismatch":
                    slots.add(
                        Fact.ADJUST_SCOPE, "Adjust the requested window or package."
                    )
                elif (
                    facts.expects_ui_tree
                    and not facts.observation_available
                    and (result.result != "not sent" or facts.read_only)
                ):
                    slots.add(
                        Fact.MISSING_OBSERVATION,
                        "Observation unavailable; run snapshot",
                    )
            if result.result == "UNKNOWN":
                if facts.read_only:
                    message = "Read-only reply unavailable; query again"
                    if facts.expects_ui_tree:
                        message += ". For a new sample, run snapshot"
                else:
                    message = (
                        "Do not repeat automatically; first check the effect "
                        "with read-only observations"
                    )
                slots.add(Fact.UNCERTAIN, message)
        elif isinstance(facts, JobCommandFacts):
            if facts.job_id:
                slots.add(Fact.JOB_ID, "job=" + facts.job_id)
            slots.add(
                Fact.UNCERTAIN, *self.unknown_facts(result, facts.uncertainty_guidance)
            )
            slots.add(Fact.OUTPUT_QUERIES, *facts.output_queries)
        else:
            slots.add(Fact.UNCERTAIN, *self.unknown_facts(result))
            if isinstance(facts, ManagementCommandFacts):
                if facts.previous_session:
                    slots.add(
                        Fact.PREVIOUS_SESSION,
                        "previousSession=" + display_name(facts.previous_session),
                    )
                if facts.selected_device:
                    slots.add(
                        Fact.SELECTED_DEVICE,
                        "device=" + display_name(facts.selected_device),
                    )
                if facts.selection_problem:
                    slots.add(
                        Fact.SELECTION_PROBLEM, "Selection: " + facts.selection_problem
                    )
                if facts.empty_result:
                    slots.add(Fact.EMPTY_RESULT, facts.empty_result)
                if facts.cleanup_confirmed:
                    slots.add(Fact.CLEANUP_CONFIRMED, "UI cleanup confirmed")
                slots.add(Fact.ACCEPTED_SYNTAX, *facts.accepted_syntax)
        if isinstance(facts, JobCommandFacts | ExportCommandFacts):
            for written in facts.written_files:
                slots.add(
                    Fact.WRITTEN_FILES,
                    written.name + "=" + display_name(display_path(written.path)),
                )
        return slots

    def add_context(self, result: Result, slots: OutputSlots) -> None:
        parts: list[str] = []
        facts = result.data.get("context")
        if not facts:
            return
        if facts["deviceSource"] != "args":
            if "deviceId" in facts:
                parts.append(f"device={facts['deviceId']}({facts['deviceSource']})")
            else:
                slots.add(Fact.DEVICE_SOURCE, "deviceSource=" + facts["deviceSource"])
        if "session" in facts and facts["sessionSource"] != "args":
            parts.append(
                "session="
                + display_name(facts["session"])
                + f"({facts['sessionSource']})"
            )
        if parts:
            slots.add(Fact.CONTEXT, " ".join(parts))

    def error_fields(self, result: Result) -> list[str]:
        if result.error is None:
            return []
        parts: list[str] = []
        for fact_name in ("argument", "subject", "stage"):
            value = getattr(result.error, fact_name)
            if value:
                parts.append(f"{fact_name}={display_name(value, quoted=False)}")
        return parts

    def unknown_facts(
        self, result: Result, message: str = "Do not repeat this action automatically."
    ) -> list[str]:
        if result.result == "UNKNOWN":
            return [message]
        return []

    def echo(
        self, value: str | bytes = "", *, err: bool = False, nl: bool = True
    ) -> None:
        rendered: str | bytes = (
            omit_inline_data(value) if isinstance(value, str) else value
        )
        self.write(rendered, err=err, nl=nl)

    def write(self, value: str | bytes, *, err: bool = False, nl: bool = True) -> None:
        channel = "stderr" if err else "stdout"
        if channel in self.errors:
            return
        stream = cast(TextIO | None, sys.stderr if err else sys.stdout)
        if stream is None:
            self.errors[channel] = "Standard stream is unavailable"
            return
        try:
            typer.echo(value, err=err, nl=nl)
            if self.text_result and not err:
                encoded = value.encode("utf-8") if isinstance(value, str) else value
                self.body_printed_bytes += len(encoded) + int(nl)
        except (OSError, UnicodeError) as error:
            self.failed(channel, stream, error)
        except ValueError as error:
            if not stream.closed:
                raise
            self.failed(channel, stream, error)

    def json(self, value: object) -> None:
        self.write(json.dumps(value, ensure_ascii=False, separators=(",", ":")))

    def add_task_facts(
        self,
        result: Result,
        slots: OutputSlots,
        *,
        empty_work_display: bool,
        guidance: Fact,
    ) -> None:
        advice: list[str] = []
        details: list[str] = []

        movement = result.data.get("taskMovement") or {}
        departed_task_ids = set(movement.get("leftTaskIds") or [])
        if empty_work_display and not departed_task_ids:
            slots.add(Fact.OPEN_APP, "Open an app first.")
        returned_to_work_ids = {
            task["taskId"]
            for task in result.data.get("taskResults", [])
            if task.get("taskId") in departed_task_ids
            and task.get("destination") == "onWorkDisplay"
        }
        if returned_to_work_ids:
            advice.append(
                "This task left the work display unexpectedly and is back on it. "
                "Stop operating on it; it returns to the main screen when the "
                "session closes. Reopen it only if the user asks to continue."
            )
        if departed_task_ids - returned_to_work_ids:
            advice.append(
                "A task left the work display. Stop operating on it; "
                "an explicit open is required before continuing. "
                "Do not reopen it automatically."
            )

        protection = result.data.get("mainProtection") or {}
        work_displays = result.data.get("workDisplays") or []
        for work_display in work_displays:
            if (
                work_display.get("state") != "returned"
                and "finalHandlingAtElapsedMs" in work_display
            ):
                schedule = []
                if not work_display["initialAttemptCompleted"]:
                    schedule.append("task return is in progress")
                else:
                    sampled_elapsed = result.data["sampledAtElapsedMs"]
                    sampled_epoch = result.data["sampledAtEpochMs"]
                    next_retry = work_display.get("nextRetryAtElapsedMs")
                    if next_retry is not None:
                        retry_epoch = sampled_epoch + next_retry - sampled_elapsed
                        retry_time = datetime.fromtimestamp(
                            retry_epoch / 1000
                        ).astimezone()
                        schedule.append(
                            "next return attempt at about "
                            + retry_time.isoformat(sep=" ", timespec="seconds")
                        )
                    terminal_epoch = (
                        sampled_epoch
                        + work_display["finalHandlingAtElapsedMs"]
                        - sampled_elapsed
                    )
                    terminal_time = datetime.fromtimestamp(
                        terminal_epoch / 1000
                    ).astimezone()
                    schedule.append(
                        "final handling at about "
                        + terminal_time.isoformat(sep=" ", timespec="seconds")
                    )
                details.append(
                    f"Work display {work_display['displayId']}: "
                    + "; ".join(schedule)
                    + "."
                )
            mode = (work_display.get("mainProtection") or {}).get("mode")
            if mode == "commandOnly":
                details.append(
                    f"Work display {work_display['displayId']}: main-screen protection "
                    "is active only while a command is running."
                )
        if not work_displays and protection.get("mode") == "commandOnly":
            details.append(
                display_name(
                    protection.get("message")
                    or (
                        "Main-screen protection is active only while "
                        "a command is running."
                    ),
                    quoted=False,
                )
            )
        visibility_warning = result.data.get("taskVisibilityWarning")
        if visibility_warning:
            details.append(display_name(visibility_warning["message"], quoted=False))
        protected_returns = protection.get("returned") or []
        if protected_returns:
            details.append(
                "Protection records describe the outcomes at the time of each "
                "return attempt. Read taskResults for the current reported outcomes."
            )
            confirmed = all(
                task.get("returnEvidence")
                and task.get("returnConfirmed") is not False
                and not task.get("returnError")
                for task in protected_returns
            )
            if confirmed:
                details.append(
                    "Main-screen protection confirmed the reported tasks returned. "
                    "The user's page may have changed."
                )
                advice.append("Do not repeat the action; tell the user.")
            else:
                details.append(
                    "Main-screen protection could not confirm every reported return. "
                    "The user's page may have changed."
                )
                advice.append(
                    "Read each returnError, do not repeat the action and tell the user."
                )

        tasks = list(result.data.get("taskResults") or [])
        for work_display in work_displays:
            tasks.extend(work_display.get("taskResults") or [])
        for terminal in result.data.get("finalHandlings") or []:
            tasks.extend(terminal["taskResults"])
        if visibility_warning:
            tasks.extend(visibility_warning["taskResults"])
        for task in [*tasks, *protected_returns]:
            if task.get("returnEvidence") == "callReturned":
                details.append(
                    "returnEvidence=callReturned: the unhide call returned normally "
                    "and the task was then observed on main. The system does not "
                    "provide independent confirmation that hiding was cleared. "
                    "This return is complete."
                )
                break
        for task in [*tasks, *protected_returns]:
            if task.get("destination") == "onMain" and not task.get("returnEvidence"):
                details.append(
                    "onMain records the task's location; return is unconfirmed. "
                )
                advice.append("Read its returnError before deciding what to do.")
                break
        slots.add(Fact.TASK_DETAILS, *details)
        slots.add(guidance, *advice)

    def print_body(self, text: str | bytes) -> bool:
        """Report whether stdout received the complete body without omissions."""
        rendered = omit_inline_data(text) if isinstance(text, str) else text
        self.echo(text, nl=False)
        if isinstance(text, str):
            ends_with_newline = text.endswith("\n")
        else:
            ends_with_newline = text.endswith(b"\n")
        if text and not ends_with_newline:
            self.echo()
        return rendered == text and "stdout" not in self.errors

    def failed(self, channel: str, stream: TextIO, error: Exception) -> None:
        self.errors[channel] = str(error) or type(error).__name__
        # A failed buffered pipe must not replace the command's exit code at shutdown.
        try:
            descriptor = stream.fileno()
            with open(os.devnull, "wb") as sink:
                os.dup2(sink.fileno(), descriptor)
        except (OSError, ValueError):
            pass

    def attach(self, result: Result) -> None:
        if self.errors:
            detail = result.data.get("deliveryError", "")
            for channel, message in self.errors.items():
                error = f"{channel}: {message}"
                if error not in detail:
                    detail = "; ".join(filter(None, (detail, error)))
            result.data["deliveryError"] = detail

    def finish(
        self,
        result: Result,
        *,
        printed_bytes: int,
        full_bytes: int | None = None,
        full_observation_printed: bool | None = None,
        path: str | None = None,
    ) -> None:
        if self.text_result:
            self.text_result = False
            facts = [f"printedBytes={printed_bytes}"]
            if full_bytes is not None:
                facts.append(f"fullBytes={full_bytes}")
            if (
                full_observation_printed
                and result.command in READ_ONLY_COMMANDS
                and result.result in {"not sent", "failed"}
            ):
                facts.append("readSucceeded=false")
            if full_observation_printed is not None:
                facts.append(
                    "fullObservationPrinted=" + str(full_observation_printed).lower()
                )
            if path is not None:
                facts.append("path=" + display_name(display_path(path)))
            self.echo("end: " + "; ".join(facts))
        self.attach(result)
        if result.data.get("deliveryError"):
            self.echo(
                f"delivery: {result.result}; {result.data['deliveryError']}", err=True
            )
            # Reporting a stdout failure can also fail on stderr.
            self.attach(result)
