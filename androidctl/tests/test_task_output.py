from datetime import UTC, datetime, timedelta

import pytest

from androidctl import app as cli
from androidctl import ui_output
from androidctl.output import Output
from androidctl.protocol import Result, completed
from ui_test_support import parse_result_line


@pytest.mark.parametrize("confirmed", [True, False])
def test_protection_output_distinguishes_confirmed_and_partial_returns(
    capsys: pytest.CaptureFixture[str], confirmed: bool
) -> None:
    returned = {
        "taskId": 10,
        "package": "user.app",
        "destination": "mainBottom" if confirmed else "onMain",
        "timing": "duringCommand",
    }
    if confirmed:
        returned["returnEvidence"] = "callReturned"
    else:
        returned["returnError"] = {
            "code": "taskReturn",
            "message": "Unhide could not be confirmed",
        }
    receipt = Result(
        command="tap",
        result="failed" if confirmed else "UNKNOWN",
        data={"mainProtection": {"returned": [returned]}},
    )
    original = receipt.wire()
    ui_output.result_line(receipt, "tap", Output())
    text = capsys.readouterr().out
    assert (
        parse_result_line(text, include_details=True)["mainProtection"]
        == receipt.data["mainProtection"]
    )
    assert ("confirmed the reported tasks returned" in text) is confirmed
    assert ("could not confirm every reported return" in text) is not confirmed
    assert ("This return is complete" in text) is confirmed
    assert ("return is unconfirmed" in text) is not confirmed
    assert "Do not repeat the action" in text or "do not repeat the action" in text
    assert "tell the user" in text
    assert receipt.wire() == original


@pytest.mark.parametrize("command", ["snapshot", "tap"])
def test_departure_output_requires_explicit_open_without_automatic_reopening(
    capsys: pytest.CaptureFixture[str], command: str
) -> None:
    receipt = Result(
        command=command,
        result="done" if command == "snapshot" else "not sent",
        data={
            "taskMovement": {
                "leftTaskIds": [10],
            },
            "uiRefsInvalidated": True,
            "exposedTaskId": 11,
            "dispatchStarted": False,
        },
    )
    ui_output.result_line(receipt, command, Output())
    text = capsys.readouterr().out
    assert "A task left the work display" in text
    assert "an explicit open is required" in text
    assert "Do not reopen it automatically" in text
    assert "uiRefsInvalidated=true" in text
    assert "exposedTaskId=11" in text
    assert "user took" not in text


@pytest.mark.parametrize("destination", ["onWorkDisplay", "onMain", None])
@pytest.mark.parametrize("command", ["snapshot", "click"])
def test_departure_guidance_uses_current_task_facts_instead_of_reason_text(
    destination: str | None, command: str, capsys: pytest.CaptureFixture[str]
) -> None:
    task_id = 10
    tasks = []
    if destination is not None:
        tasks.append({"taskId": task_id, "destination": destination})
    receipt = Result(
        command=command,
        result="not sent",
        reason="The reason alone does not establish the current display",
        error={"code": "taskLeftWorkDisplay", "message": "Task left the work display"},
        data={
            "taskMovement": {"leftTaskIds": [task_id]},
            "taskResults": tasks,
        },
    )
    original = receipt.wire()
    ui_output.result_line(receipt, command, Output())
    _, stop_instruction, guidance = capsys.readouterr().out.partition(
        "\nnext: Stop and tell the user.\n"
    )
    assert stop_instruction
    if destination == "onWorkDisplay":
        assert (
            "This task left the work display unexpectedly and is back on it. "
            "Stop operating on it; it returns to the main screen when the "
            "session closes. Reopen it only if the user asks to continue."
        ) in guidance.splitlines()
        assert "user took" not in guidance
        assert "application brought" not in guidance
    else:
        assert "A task left the work display. Stop operating on it;" in guidance
        assert "Do not reopen it automatically." in guidance
        assert "is back on it" not in guidance
    assert receipt.wire() == original


def test_another_tasks_work_display_location_does_not_explain_the_departure(
    capsys: pytest.CaptureFixture[str],
) -> None:
    receipt = Result(
        command="snapshot",
        result="not sent",
        reason="Task left the work display unexpectedly and is on it again",
        data={
            "taskMovement": {"leftTaskIds": [10]},
            "taskResults": [{"taskId": 11, "destination": "onWorkDisplay"}],
        },
    )
    ui_output.result_line(receipt, "snapshot", Output())
    lines = capsys.readouterr().out.splitlines()
    assert "A task left the work display" in lines[5]
    assert "This task left" not in "\n".join(lines[5:])


def test_open_output_keeps_borrowing_separate_from_launch_confirmation(
    capsys: pytest.CaptureFixture[str],
) -> None:
    receipt = Result(
        command="open",
        result="UNKNOWN",
        data={
            "taskAction": {
                "kind": "borrow",
                "taskId": 10,
                "origin": "borrowed",
                "handledAs": "user",
                "reborrowed": True,
            },
            "landing": {"state": "unknown"},
            "dispatchStarted": True,
        },
    )
    ui_output.result_line(receipt, "open", Output())
    text = capsys.readouterr().out
    assert (
        parse_result_line(text, include_details=True)["taskAction"]
        == receipt.data["taskAction"]
    )
    assert 'landing={"state":"unknown"}' in text
    assert text.splitlines()[0].startswith("open: UNKNOWN")


def test_status_shows_locks_worker_build_and_unfinished_returns(
    capsys: pytest.CaptureFixture[str],
) -> None:
    receipt = completed(
        "status",
        {
            "device": "phone",
            "worker": "ready",
            "buildIdentity": "test-build",
            "mainDisplay": {
                "keyguardShowing": True,
                "deviceLocked": True,
                "displayState": 1,
            },
            "session": {"ui": 0, "shell": 0, "file": 0},
            "mainProtection": {"mode": "commandOnly", "returned": []},
            "workDisplays": [
                {
                    "displayId": 7,
                    "taskResults": [
                        {
                            "taskId": 10,
                            "destination": "onMain",
                            "returnConfirmed": False,
                            "returnError": {"code": "taskReturn", "message": "Pending"},
                        }
                    ],
                    "mainProtection": {"mode": "commandOnly", "returned": []},
                }
            ],
        },
    )
    original = receipt.wire()
    cli.render_status(receipt, Output())
    text = capsys.readouterr().out
    assert '"keyguardShowing": true' in text
    assert '"deviceLocked": true' in text
    assert "buildIdentity=test-build" in text
    fields = parse_result_line(text, include_details=True)
    assert fields["workDisplays"] == receipt.data["workDisplays"]
    assert "onMain records the task's location; return is unconfirmed" in text
    assert "protection is active only while a command is running" in text
    assert receipt.wire() == original


@pytest.mark.parametrize("retry_scheduled", [True, False])
@pytest.mark.parametrize("initial_attempt_completed", [True, False])
def test_status_shows_return_schedule_using_the_devices_sampled_clock(
    capsys: pytest.CaptureFixture[str],
    retry_scheduled: bool,
    initial_attempt_completed: bool,
) -> None:
    sampled_time = datetime(2026, 12, 13, tzinfo=UTC)
    sampled_elapsed = 1_000_000
    next_retry_delay = timedelta(seconds=10)
    terminal_delay = timedelta(minutes=5)
    receipt = completed(
        "status",
        {
            "device": "phone",
            "worker": "ready",
            "session": {"ui": 0, "shell": 0, "file": 0},
            "sampledAtElapsedMs": sampled_elapsed,
            "sampledAtEpochMs": int(sampled_time.timestamp() * 1000),
            "workDisplays": [
                {
                    "displayId": 7,
                    "authorizationEnded": True,
                    "initialAttemptCompleted": initial_attempt_completed,
                    "nextRetryAtElapsedMs": (
                        sampled_elapsed + int(next_retry_delay.total_seconds() * 1000)
                        if retry_scheduled
                        else None
                    ),
                    "finalHandlingAtElapsedMs": sampled_elapsed
                    + int(terminal_delay.total_seconds() * 1000),
                }
            ],
        },
    )
    original = receipt.wire()
    cli.render_status(receipt, Output())
    text = capsys.readouterr().out
    if not initial_attempt_completed:
        assert "Work display 7: task return is in progress." in text
        assert "next return attempt" not in text
        assert "final handling" not in text
        assert receipt.wire() == original
        return
    terminal_time = (sampled_time + terminal_delay).astimezone()
    assert (
        "final handling at about "
        + terminal_time.isoformat(sep=" ", timespec="seconds")
    ) in text
    if retry_scheduled:
        retry_time = (sampled_time + next_retry_delay).astimezone()
        assert (
            "next return attempt at about "
            + retry_time.isoformat(sep=" ", timespec="seconds")
        ) in text
    else:
        assert "next return attempt" not in text
    assert receipt.wire() == original


@pytest.mark.parametrize("initial_attempt_completed", [False, True])
def test_returned_status_omits_return_progress_but_preserves_protection_warning(
    capsys: pytest.CaptureFixture[str], initial_attempt_completed: bool
) -> None:
    receipt = completed(
        "status",
        {
            "device": "phone",
            "worker": "ready",
            "session": {"ui": 0, "shell": 0, "file": 0},
            "sampledAtElapsedMs": 0,
            "sampledAtEpochMs": 0,
            "workDisplays": [
                {
                    "displayId": 7,
                    "state": "returned",
                    "authorizationEnded": True,
                    "initialAttemptCompleted": initial_attempt_completed,
                    "nextRetryAtElapsedMs": 10_000,
                    "finalHandlingAtElapsedMs": 300_000,
                    "mainProtection": {"mode": "commandOnly", "returned": []},
                }
            ],
        },
    )
    original = receipt.wire()
    cli.render_status(receipt, Output())
    text = capsys.readouterr().out
    assert "task return is in progress" not in text
    assert "next return attempt at about" not in text
    assert "final handling at about" not in text
    assert "main-screen protection is active only while a command is running" in text
    assert receipt.wire() == original


@pytest.mark.parametrize("command", ["status", "session open"])
def test_terminal_visibility_warning_survives_default_output_without_a_countdown(
    capsys: pytest.CaptureFixture[str], command: str
) -> None:
    task = {
        "taskId": 10,
        "package": "user.app",
        "appName": "User app",
        "origin": "unknown",
        "handledAs": "user",
        "destination": "onMain",
        "returnConfirmed": False,
        "returnError": {
            "code": "taskReturn",
            "message": "Unhide could not be confirmed",
        },
    }
    warning = {
        "message": (
            "AndroidCtl could not confirm that these apps from an earlier session "
            "are visible again: User app."
        ),
        "taskResults": [task],
    }
    terminal = {
        "id": 1,
        "displayId": 7,
        "acknowledgedAtElapsedMs": None,
        "taskResults": [{**task, "displayIdBeforeFinalHandling": 0}],
    }
    receipt = completed(
        command,
        {
            "device": "phone",
            "worker": "ready",
            "session": {"ui": 0, "shell": 0, "file": 0},
            "workDisplays": [],
            "finalHandlings": [terminal],
            "taskVisibilityWarning": warning,
        },
    )
    original = receipt.wire()
    render = cli.render_status if command == "status" else cli.render_summary
    render(receipt, Output())
    text = capsys.readouterr().out
    for field in ("finalHandlings", "taskVisibilityWarning"):
        assert (
            parse_result_line(text, include_details=True)[field] == receipt.data[field]
        )
    assert warning["message"] in text
    assert "onMain records the task's location; return is unconfirmed" in text
    assert "final handling at about" not in text
    assert "next return attempt" not in text
    assert "Try again in" not in text
    assert receipt.exit_code() == 0
    assert receipt.wire() == original
