import asyncio
import hashlib
import io
import json
import sys
import time
from urllib.parse import urlsplit

import pytest
import typer
from cryptography.hazmat.primitives.asymmetric import ec
from typer.main import get_command
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import job_commands, local_call, ui_client, ui_output
from androidctl.cli_options import CliOptions
from androidctl.coordinator import Coordinator
from androidctl.output import Output, display_name, display_path
from androidctl.private_files import private_directory, write_json
from androidctl.protocol import (
    Fault,
    Result,
    completed,
)
from androidctl.state import HostState
from certificate_test_support import certificate
from connection_test_support import connections
from pairing_test_support import Gateway, new_device_identity, paired, save_active
from ui_test_support import BrokenStream, parse_result_line, printed_body


@pytest.mark.parametrize("sent", [False, True])
def test_relocated_submit_target_is_a_dispatch_fact_and_rendering_keeps_json(
    sent, capsys
):
    result = completed(
        "fill",
        {
            "fill": {
                "result": "done",
                "data": {
                    "selected": {"target": {"ref": "old"}},
                    "verification": "matches",
                    "verificationTarget": {"ref": "new"},
                },
            },
            "submit": {
                "result": "done" if sent else "not sent",
                "data": {"sent": sent, "selected": {"target": {"ref": "new"}}},
            },
        },
    )
    before = result.wire()
    ui_output.result_line(result, "fill", Output())
    text = capsys.readouterr().out
    assert ("submitTarget=new" in text) is sent
    assert result.wire() == before


def test_open_reports_multiple_permission_covers_in_one_field(
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = completed(
        "open",
        {
            "landing": {
                "state": "observed",
                "matchingTasks": [
                    {
                        "displayId": 7,
                        "activity": activity,
                        "confirmation": "permissionPrompt",
                    }
                    for activity in ("controller/Grant", "controller/OtherGrant")
                ],
            }
        },
    )
    before = result.wire()
    ui_output.result_line(result, "open", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["display"] == 7
    assert text.splitlines()[2] == "target: display=7"
    assert not any(line.startswith("display=") for line in text.splitlines()[6:])
    assert receipt["coveredBy"] == ["controller/Grant", "controller/OtherGrant"]
    assert result.wire() == before


@pytest.mark.parametrize(
    ("args", "state", "show_handler"),
    [
        ({"url": "https://example.test"}, "done", True),
        ({"url": "https://example.test/" + "a" * 300}, "done", True),
        (
            {"url": "https://example.test", "intent": {"package": "browser"}},
            "done",
            False,
        ),
        (
            {"url": "https://example.test", "intent": {"package": "b" * 300}},
            "done",
            False,
        ),
        ({"intent": {"action": "android.intent.action.VIEW"}}, "done", False),
        ({"intent": {"data": "https://example.test"}}, "done", False),
        ({"url": "https://example.test"}, "UNKNOWN", False),
    ],
)
def test_done_open_reports_only_the_implicit_url_handlers_package(
    args, state, show_handler, capsys
):
    handler = {"component": "browser/.Main", "exported": True}
    result = Result(
        command="open",
        result=state,
        data={
            "handler": handler,
            "requested": ui_client.requested_action("open", args),
        },
    )
    original = result.wire()
    ui_output.result_line(result, "open", Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    if show_handler:
        assert receipt["handler"] == "browser"
    elif state == "done":
        assert "handler" not in receipt
    else:
        assert receipt["handler"] == handler
    assert result.wire() == original


def test_done_open_with_null_handler_omits_handler_and_preserves_json(capsys):
    result = completed(
        "open",
        {
            "handler": None,
            "requested": ui_client.requested_action(
                "open", {"url": "https://example.test"}
            ),
        },
    )
    original = result.wire()
    ui_output.result_line(result, "open", Output())
    assert "handler" not in parse_result_line(
        capsys.readouterr().out, include_details=True
    )
    assert result.wire() == original


def test_non_open_receipts_do_not_render_launch_fields(capsys):
    result = Result(
        command="click",
        result="UNKNOWN",
        data={"handler": {"component": "browser/.Main"}, "launchCode": 0},
    )
    ui_output.result_line(result, "click", Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert "handler" not in receipt
    assert "launchCode" not in receipt


@pytest.mark.parametrize("command", ["check", "fill"])
@pytest.mark.parametrize("different_error", [False, True])
def test_unknown_verification_omits_only_an_exactly_repeated_reason(
    command, different_error, capsys
):
    reason = "Original value unavailable"
    verification = {
        "verification": "unobservable",
        "verificationError": "Backend timed out" if different_error else reason,
    }
    data = {"observedChange": {"state": "changed"}, "settle": "changed"}
    if command == "fill":
        data.update(
            fill={"result": "UNKNOWN", "reason": reason, "data": verification},
            submit={
                "result": "not sent",
                "reason": "Submit has not been dispatched",
                "data": {"sent": False},
            },
            effect={"focusedInput": {"ref": "new", "action": "ime"}},
        )
    else:
        data.update(verification)
    result = Result(command=command, result="UNKNOWN", reason=reason, data=data)
    original = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    assert text.count(reason) == (2 if command == "fill" else 1)
    assert ("verificationError=" in text) is different_error
    assert 'verification="unobservable"' in text
    assert "takes precedence over whole-page comparison" not in text
    if command == "fill":
        assert 'fill=UNKNOWN, reason="Original value unavailable"' in text
        assert parse_result_line(text, include_details=True)["submit"] == "not sent"
        assert "ime new" in text.split("next: ", 1)[1]
    assert result.wire() == original


def test_fill_without_reported_ime_action_does_not_suggest_ime(capsys):
    result = Result(
        command="fill",
        result="UNKNOWN",
        data={
            "effect": {"focusedInput": {"ref": "new"}},
            "fill": {
                "result": "UNKNOWN",
                "data": {"sent": True, "verification": "unobservable"},
            },
            "submit": {
                "result": "not sent",
                "error": {"code": "changed", "message": "Input field changed"},
                "data": {"sent": False},
            },
        },
    )
    original = result.wire()
    ui_output.result_line(result, "fill", Output())
    text = capsys.readouterr().out
    assert "requested text is in focused new" in text
    assert "ime new" not in text.split("next: ", 1)[1]
    assert result.wire() == original


@pytest.mark.parametrize(
    ("reason", "sent", "expected"),
    [
        ("Submit has not been dispatched", False, "not sent"),
        ("Input focus changed", False, 'not sent, reason="Input focus changed"'),
        (
            "Submit has not been dispatched",
            True,
            'not sent, reason="Submit has not been dispatched", sent=true',
        ),
        (
            "Input focus changed",
            None,
            'not sent, reason="Input focus changed", sent=unknown',
        ),
    ],
)
def test_unknown_fill_compacts_only_known_unsent_submit(reason, sent, expected, capsys):
    result = Result(
        command="fill",
        result="UNKNOWN",
        data={
            "submit": {
                "result": "not sent",
                "reason": reason,
                "data": {"sent": sent} if sent is not None else {},
            }
        },
    )
    original = result.wire()
    ui_output.result_line(result, "fill", Output())
    assert (
        parse_result_line(capsys.readouterr().out, include_details=True)["submit"]
        == expected
    )
    assert result.wire() == original


@pytest.mark.parametrize(
    ("data", "expected", "note"),
    [
        (
            {"observedChange": {"state": "unchanged"}, "effect": {"state": "changed"}},
            "changed",
            "original target changed despite unchanged whole-page comparison",
        ),
        (
            {
                "observedChange": {"state": "unknown"},
                "verification": "matches",
                "settle": "unsettled",
            },
            "unsettled",
            "local target verified",
        ),
        (
            {
                "observedChange": {"state": "changed"},
                "verification": "differs",
                "settle": "loading",
            },
            "loading",
            "local target verification=differs takes precedence over "
            "whole-page comparison",
        ),
        (
            {
                "settle": "changed",
                "fill": {"data": {"verification": "matches"}},
                "submit": {"data": {"verification": "unobservable"}},
            },
            "unknown",
            "local target verification=unobservable takes precedence over "
            "whole-page comparison",
        ),
        (
            {"verification": "differs", "loading": True},
            None,
            "page may still be transitioning",
        ),
    ],
)
def test_prepared_change_preserves_notes_from_before_each_override(
    data, expected, note
):
    assert ui_output.change_state(data) == expected
    if expected is not None:
        data["change"] = expected
    original = dict(data)
    summary = ui_output.change_summary(data)
    assert note in summary
    if expected is None:
        assert "change=" not in summary
    else:
        assert summary.startswith("change=" + expected)
    assert data == original


@pytest.mark.parametrize(
    "line",
    [
        "fill: done; fill=done; fill=done",
        "snapshot: done; fresh; fresh",
        "snapshot: done; fresh=true; fresh",
        "snapshot: done; fresh; fresh=true",
        "snapshot: done; deviceSource=active; device=phone(active)",
    ],
)
def test_result_line_parser_rejects_duplicate_fields(line):
    with pytest.raises(ValueError, match="Duplicate result field"):
        parse_result_line(line)


@pytest.mark.parametrize("cleanup", [False, True])
def test_done_fill_with_nonzero_exit_renders_each_step_once(capsys, cleanup):
    summary = "focus=done; fill=done; submit=done"
    guidance = "UI cleanup unconfirmed; ask the user to use Refresh status"
    result = Result(
        command="fill",
        result="done",
        reason=guidance + "; " + summary if cleanup else summary,
        exit=3,
        error={"code": "uiCleanup", "message": "Cleanup incomplete"}
        if cleanup
        else None,
        data={
            step: {"result": "done", "data": {}} for step in ("focus", "fill", "submit")
        },
    )
    original = result.wire()
    ui_output.result_line(result, "fill", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["fill"] == "done"
    assert receipt["submit"] == "done"
    assert text.count("fill=done") == 1
    assert text.count("submit=done") == 1
    assert (guidance in text) is cleanup
    assert (receipt.get("code") == "uiCleanup") is cleanup
    assert (receipt.get("errorMessage") == "Cleanup incomplete") is cleanup
    assert result.exit_code() == 3
    assert result.wire() == original


def test_done_fill_with_nonzero_exit_keeps_its_top_level_cleanup_guidance(capsys):
    reason = (
        "UI cleanup unconfirmed; ask the user to use Stop idle executor, "
        "then Refresh status on the device"
    )
    result = Result(
        command="fill",
        result="done",
        reason=reason,
        exit=3,
        data={"fill": {"result": "done", "data": {"verification": "matches"}}},
    )
    ui_output.result_line(result, "fill", Output())
    text = capsys.readouterr().out
    assert reason in text
    assert parse_result_line(text, include_details=True)["result"] == "done"
    assert result.exit_code() == 3


def test_found_scroll_keeps_steps_and_match_completeness_without_expanding_text(
    capsys,
):
    needle = "Needle"
    matched_text = needle + "x" * (64 * 1024 - len(needle))
    result = completed(
        "scroll-until",
        {
            "contains": needle,
            "completedSteps": 1,
            "direction": "down",
            "container": {
                "ref": "e1",
                "windowId": 4,
                "root": {"windowId": 4, "sourceId": "opaque"},
            },
            "stopReason": "found",
            "predicate": {
                "condition": "scroll-until",
                "matches": 1,
                "refs": ["e2"],
                "complete": False,
                "unknown": 1,
                "field": "text",
                "matchedText": matched_text,
                "windowId": 4,
            },
        },
    )
    original = result.wire()
    ui_output.result_line(result, "scroll-until", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["completedSteps"] == 1
    assert all(field not in receipt for field in ("direction", "container", "stop"))
    assert receipt["match"] == {
        "complete": False,
        "unknown": 1,
    }
    assert "matchedText" not in text
    assert matched_text not in text
    assert result.data["predicate"]["matchedText"] == matched_text
    assert result.wire() == original


@pytest.mark.parametrize("boundary", ["ui", "local", "job", "export", "notification"])
@pytest.mark.parametrize(
    "close_error",
    [
        OSError("Close failed"),
        Fault("protocol", "Close failed"),
        RuntimeError("Close failed"),
    ],
)
async def test_local_close_failure_keeps_the_actual_command_result(
    tmp_path, monkeypatch, boundary, close_error
):
    empty = {"size": 0, "sha256": hashlib.sha256(b"").hexdigest()}
    calls = []

    async def dispatch(method, args):
        calls.append(method)
        return completed(
            method,
            {
                "confirmed": True,
                **(
                    {
                        "cleanup": "unconfirmed",
                        "cleanupError": {
                            "code": "listener",
                            "message": "Unregister failed",
                        },
                    }
                    if method == "notifications.list"
                    else {}
                ),
                "job": "j1",
                "output": {
                    "state": "available",
                    "streams": [
                        {"stream": stream, **empty} for stream in ("stdout", "stderr")
                    ],
                },
            },
        ).wire()

    original = local_call.LocalCall.close

    async def failed_close(client, **kwargs):
        await original(client, **kwargs)
        raise close_error

    destination = tmp_path / "export.bin"
    arguments = {
        "ui": ["click", "e15"],
        "local": ["session", "open", "--display", "main"],
        "job": ["job", "get", "j1"],
        "export": ["job", "output", "j1", "--out", str(destination)],
        "notification": ["notifications", "list"],
    }[boundary]
    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        monkeypatch.setattr(local_call.LocalCall, "close", failed_close)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--json", "--workspace-root", str(tmp_path), *arguments],
        )

    assert response.exit_code == 3, response.output
    value = json.loads(response.stdout)
    assert value["result"] == "done"
    assert value["data"]["localCloseError"] == "Close failed"
    assert value["exit"] == 3
    if boundary == "export":
        assert destination.read_bytes() == b""
    else:
        assert value["data"]["confirmed"] is True
    if boundary == "notification":
        assert value["data"]["cleanupError"]["message"] == "Unregister failed"
    assert calls == [
        {
            "ui": "click",
            "local": "session.open",
            "job": "job.get",
            "export": "job.get",
            "notification": "notifications.list",
        }[boundary]
    ]


def test_local_close_keeps_the_instruction_in_next_and_diagnostic_in_body(capsys):
    result = completed("click", {"localCloseError": "Close failed"})
    result.exit = 3
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    assert text.startswith("click: done; exit=3\n")
    assert (
        "next: Inspect the local connection with androidctl daemon status.\n"
        'local connection cleanup unconfirmed; localCloseError="Close failed"'
    ) in text


@pytest.mark.parametrize("exit_code", [0, 1, 3])
def test_done_reason_is_visible_when_the_result_has_a_nonzero_exit(capsys, exit_code):
    result = Result(
        command="click",
        result="done",
        reason="Post-action cleanup unavailable",
        exit=exit_code,
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    expected = "click: done"
    if exit_code:
        expected += "; Post-action cleanup unavailable"
        expected += f"; exit={exit_code}"
    assert capsys.readouterr().out.splitlines()[0] == expected
    assert result.wire() == original
    assert result.exit_code() == exit_code


@pytest.mark.parametrize(
    ("command", "state"),
    [("snapshot", "failed"), ("click", "done"), ("click", "UNKNOWN")],
)
def test_collection_protocol_code_is_visible_without_replacing_the_primary(
    capsys, command, state
):
    problem = {"code": "collectionProtocol", "message": "Unexpected callback layout"}
    result = Result(
        command=command,
        result=state,
        data={"snapshotError": problem["message"], "snapshotProblem": problem},
    )
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["command"] == command
    assert receipt["result"] == state
    assert receipt["snapshotProblem"]["code"] == "collectionProtocol"
    assert result.result == state
    assert result.data["snapshotProblem"] == problem


async def test_unexpected_failure_after_dispatch_is_not_replaced_by_close_fault(
    tmp_path, monkeypatch
):
    calls = []

    async def dispatch(method, args):
        calls.append(method)
        return completed(method, {"dispatchStarted": True}).wire()

    original_call = local_call.LocalCall.call
    original_close = local_call.LocalCall.close

    async def failed_call(client, *args, **kwargs):
        await original_call(client, *args, **kwargs)
        raise RuntimeError("Failure after the action receipt")

    async def failed_close(client, **kwargs):
        await original_close(client, **kwargs)
        raise Fault("protocol", "Close failed")

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        monkeypatch.setattr(local_call.LocalCall, "call", failed_call)
        monkeypatch.setattr(local_call.LocalCall, "close", failed_close)
        response = await asyncio.to_thread(
            CliRunner().invoke, cli.app, ["--json", "click", "e15"]
        )

    assert isinstance(response.exception, RuntimeError)
    assert str(response.exception) == "Failure after the action receipt"
    assert any(
        "Local connection close failed" in note and "Close failed" in note
        for note in response.exception.__notes__
    )
    assert calls == ["click"]
    assert "not sent" not in response.output


def test_display_names_keep_unicode_without_terminal_or_bidi_controls():
    assert (
        display_name("\u7535\u8bdd\n\u202e\u2066\x7f\x9b")
        == '"\u7535\u8bdd\\n\\u202e\\u2066\\u007f\\u009b"'
    )


def test_fill_without_device_step_results_keeps_compound_unknown_output(capsys):
    result = Result(
        command="fill",
        result="UNKNOWN",
        reason="Reply unavailable",
        data={
            "requested": ui_client.requested_action(
                "fill", {"ref": "e7", "value": "New value", "submit": True}
            )
        },
    )
    original = result.wire()
    ui_output.result_line(result, "fill", Output(), observed=False)
    text = capsys.readouterr().out
    assert text.startswith("fill: UNKNOWN; Reply unavailable\n")
    assert "sent: unknown; dispatchStarted=unknown; step results=unknown\n" in text
    assert "next: Observation unavailable; run snapshot; Do not repeat" in text
    assert result.wire() == original


@pytest.mark.parametrize(
    ("command", "error_code", "guidance"),
    [
        ("click", None, "with read-only observations"),
        ("wait", None, "For a new sample, run snapshot"),
        ("clipboard.get", None, "Read-only reply unavailable; query again"),
        ("open", "taskReturn", "with read-only observations"),
        (
            "notifications.list",
            "notifications",
            "Read-only reply unavailable; query again",
        ),
    ],
)
def test_unknown_guidance_has_no_period_before_appended_facts(
    capsys, command, error_code, guidance
):
    notifications = command == "notifications.list"
    result = Result(
        command=command,
        result="UNKNOWN",
        reason="Reply unavailable",
        error=Fault(error_code, "Different message").problem if error_code else None,
        data={}
        if notifications
        else {
            "context": {
                "deviceSource": "sole",
                "deviceId": "phone",
                "sessionSource": "env",
                "session": "task",
            }
        },
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    assert guidance in text
    if notifications:
        assert 'errorMessage="Different message"' in text
    else:
        assert 'target: device=phone(sole) session="task"(env)' in text
    assert result.wire() == original


@pytest.mark.parametrize(
    "top_level_reason",
    [None, "focus=not sent; fill=not sent; submit=not sent"],
)
def test_fill_preselection_failure_renders_known_unsent_steps(
    capsys: pytest.CaptureFixture[str], top_level_reason: str | None
) -> None:
    data = {
        "requested": ui_client.requested_action(
            "fill", {"ref": "e7", "value": "New value", "submit": True}
        ),
        "dispatchStarted": False,
        **{
            step: {
                "command": step,
                "result": "not sent",
                "reason": reason,
                "data": {"sent": False},
            }
            for step, reason in (
                ("focus", "Ref belongs to a different window"),
                ("fill", "Fill has not been dispatched"),
                ("submit", "Submit has not been dispatched"),
            )
        },
    }
    result = Result(
        command="fill",
        result="not sent",
        reason=top_level_reason,
        error={"code": "scopeMismatch", "message": "Ref belongs to a different window"},
        data=data,
    )
    original = result.wire()
    ui_output.result_line(result, "fill", Output(), observed=False)
    text = capsys.readouterr().out
    assert text.startswith(
        "fill: not sent; Ref belongs to a different window; code=scopeMismatch\n"
    )
    assert (
        "sent: false; dispatchStarted=false; "
        'focus=not sent, reason="Ref belongs to a different window", sent=false; '
        'fill=not sent, reason="Fill has not been dispatched", sent=false; '
        'submit=not sent, reason="Submit has not been dispatched", sent=false\n'
    ) in text
    assert "next: Adjust the requested window or package.\n" in text
    assert result.wire() == original


def test_device_listing_preserves_complete_ids_and_record_facts(capsys):
    ids = [
        "01234567-1111-4111-8111-111111111111",
        "01234567-2222-4222-8222-222222222222",
    ]
    devices = [
        {
            "deviceId": identifier,
            "alias": "phone\nnext",
            "endpoint": f"wss://phone-{index}:18843/androidctl",
            "selected": index == 0,
            "confirmed": index == 0,
            "pending": index == 1,
        }
        for index, identifier in enumerate(ids)
    ]
    devices.append({"path": "bad-record", "error": {"message": "unreadable"}})
    result = completed(
        "devices",
        {"devices": devices, "selectionError": {"message": "choose a device"}},
    )
    original = result.wire()
    with pytest.raises(typer.Exit) as stopped:
        cli.emit(result, render=cli.render_devices)
    assert stopped.value.exit_code == 0
    text = capsys.readouterr().out
    lines = text.splitlines()
    assert lines[0] == "devices: done"
    assert f'"phone\\nnext" [{ids[0]}] wss://phone-0:18843/androidctl selected' in lines
    assert (
        f'"phone\\nnext" [{ids[1]}] wss://phone-1:18843/androidctl '
        "unconfirmed pending confirmation" in lines
    )
    assert "bad-record: unavailable; unreadable\n" in text
    assert "Selection: choose a device\n" in text
    assert result.wire() == original
    with pytest.raises(typer.Exit):
        cli.emit(result, as_json=True)
    assert json.loads(capsys.readouterr().out) == original


@pytest.mark.parametrize(
    ("command", "message", "render"),
    [
        ("devices", "no paired devices", cli.render_devices),
        ("apps", "no matching launchable applications", cli.render_apps),
    ],
)
def test_empty_lists_keep_one_heading_and_selection_error(
    capsys, command, message, render
):
    facts = {command: [], "context": {"deviceSource": "config"}}
    if command == "devices":
        facts["selectionError"] = {"message": "choose a device"}
    result = completed(command, facts)
    original = result.wire()
    with pytest.raises(typer.Exit) as stopped:
        cli.emit(result, render=render)
    assert stopped.value.exit_code == 0
    text = capsys.readouterr().out
    lines = text.splitlines()
    body = printed_body(text).splitlines()
    assert text.startswith(f"{command}: done\n")
    assert "target: -" in lines
    assert "next: -" in lines
    assert "deviceSource=config" in body
    assert message in body
    if command == "devices":
        assert "Selection: choose a device" in body
    assert result.wire() == original


def test_prior_delivery_error_reaches_json_even_when_stderr_is_broken(
    monkeypatch, capsys
):
    monkeypatch.setattr(sys, "stderr", BrokenStream())
    result = completed(
        "click",
        {"dispatchStarted": True, "deliveryError": "stdout: broken output"},
    )
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=None, observed=False),
        output=Output(),
        command="click",
        as_json=True,
    )
    value = json.loads(capsys.readouterr().out)
    assert value["result"] == "done"
    assert value["data"]["dispatchStarted"] is True
    assert value["data"]["deliveryError"] == "stdout: broken output"
    assert result.exit_code() == 1


def test_session_names_are_escaped_only_in_human_output(capsys):
    facts = {"name": "task\u202e", "pairingName": "desk\u2066", "idleSeconds": 0}
    with pytest.raises(cli.typer.Exit) as result:
        cli.emit(Result(command="session open", result="done", data=facts))
    assert result.value.exit_code == 0
    assert 'name="task\\u202e"' in capsys.readouterr().out
    session = {**facts, "ui": 0, "shell": 0, "file": 0, "idleRemainingSeconds": 1800}
    value = Result(
        command="status",
        result="done",
        data={"device": "device", "worker": "worker", "session": session},
    )
    with pytest.raises(cli.typer.Exit):
        cli.emit(value, render=cli.render_status)
    assert 'pairing="desk\\u2066"' in capsys.readouterr().out
    with pytest.raises(cli.typer.Exit):
        cli.emit(value, as_json=True)
    assert json.loads(capsys.readouterr().out)["data"]["session"] == session


@pytest.mark.parametrize("command", ["status", "device select"])
@pytest.mark.parametrize(
    ("alias", "display"),
    [
        ("phone", "phone"),
        ("\u7535\u8bdd\u202e\u009b", "\u7535\u8bdd\\u202e\\u009b"),
        ('desk"\\name', 'desk\\"\\\\name'),
    ],
)
def test_device_alias_is_escaped_only_in_text(capsys, command, alias, display):
    value = Result(
        command=command,
        result="done",
        reason=alias if command == "device select" else None,
        data={
            "device": alias,
            "worker": "ready",
            "session": {"ui": 0, "shell": 0, "file": 0},
        },
    )
    original = value.wire()
    with pytest.raises(cli.typer.Exit) as stopped:
        cli.emit(
            value,
            render={
                "status": cli.render_status,
                "device select": cli.render_selection,
            }[command],
        )
    assert stopped.value.exit_code == 0
    text = capsys.readouterr().out
    if command == "device select":
        assert text.startswith("device select: done\n")
        assert display in text
    else:
        assert f"device={display} connected worker=ready\n" in text
    assert value.wire() == original
    with pytest.raises(cli.typer.Exit):
        cli.emit(value, as_json=True)
    assert json.loads(capsys.readouterr().out) == original


@pytest.mark.parametrize("kind", ["broken", "closed", "missing"])
def test_expected_write_errors_keep_known_result(monkeypatch, kind):
    stream = {"broken": BrokenStream(), "closed": io.StringIO(), "missing": None}[kind]
    if kind == "closed":
        stream.close()
    monkeypatch.setattr(sys, "stdout", stream)
    result = Result(command="push", result="done", exit=3)
    with pytest.raises(typer.Exit) as stopped:
        cli.emit(result)
    assert stopped.value.exit_code == 3
    assert result.result == "done"
    assert "stdout:" in result.data["deliveryError"]


def test_early_job_output_error_follows_real_wait_to_new_result(monkeypatch, capsys):
    first = Result(command="shell", result="still running", data={"job": "j1"})
    final = completed("shell", {"job": "j1", "output": {"state": "expired"}})
    assert first is not final
    calls = []

    async def call(self, command, args, timeout=10):
        calls.append(command)
        return first if command == "shell.start" else final

    monkeypatch.setattr(job_commands.JobClient, "call", call)
    monkeypatch.setattr(sys, "stderr", BrokenStream())
    context = typer.Context(
        get_command(cli.app).commands["shell"],
        info_name="shell",
        parent=typer.Context(get_command(cli.app)),
        obj=CliOptions(None, "default", True),
    )
    with pytest.raises(typer.Exit) as stopped:
        job_commands.run(context, "shell.start", {}, wait_ms=1000)
    value = json.loads(capsys.readouterr().out)
    assert stopped.value.exit_code == 1
    assert value["command"] == "shell"
    assert value["result"] == "done"
    assert "stderr:" in value["data"]["deliveryError"]
    assert "deliveryError" not in first.data
    assert calls == ["shell.start", "job.get"]


def test_output_does_not_swallow_program_value_error(monkeypatch):
    def fail(*args, **kwargs):
        raise ValueError("not a closed stream")

    monkeypatch.setattr(typer, "echo", fail)
    with pytest.raises(ValueError, match="not a closed stream"):
        Output().echo("prepared text")


def test_output_failure_keeps_an_earlier_local_delivery_diagnostic(monkeypatch):
    result = completed("fill", {"fill": {"result": "done"}})
    result.delivery_failed(RuntimeError("attachment interrupted"))
    output = Output()
    monkeypatch.setattr(sys, "stdout", BrokenStream())
    output.echo("received result")
    output.finish(result, printed_bytes=output.body_printed_bytes)
    assert "RuntimeError: attachment interrupted" in result.data["deliveryError"]
    assert result.data["deliveryError"].count("stdout: broken output") == 1
    assert result.data["fill"]["result"] == "done"
    assert result.exit_code() == 1


@pytest.mark.parametrize("state", ["done", "UNKNOWN"])
def test_output_failure_cannot_reclassify_confirmed_action_as_not_sent(
    monkeypatch, capsys, state
):
    original = cli.typer.echo

    def unavailable(message, **kwargs):
        if kwargs.get("err"):
            return original(message, **kwargs)
        raise OSError("stdout unavailable")

    monkeypatch.setattr(cli.typer, "echo", unavailable)
    result = Result(command="click", result=state)
    with pytest.raises(cli.typer.Exit) as caught:
        cli.emit(result)
    assert caught.value.exit_code == (1 if state == "done" else 3)
    assert result.result == state
    assert result.data["deliveryError"] == "stdout: stdout unavailable"
    output = capsys.readouterr()
    assert "not sent" not in output.out + output.err
    assert "delivery: " + state in output.err


def test_terminal_fields_escape_controls_without_changing_json_or_bytes(capsys):
    label = "\u7535\u8bdd\nnext\r\x1b]0;title\x07\x9b\t\u202e"
    apps = completed(
        "apps",
        {
            "apps": [
                {"package": "fixture.normal", "name": "\u8bbe\u7f6e"},
                {"package": "fixture.controls", "name": label},
            ]
        },
    )
    with pytest.raises(typer.Exit):
        cli.emit(apps, render=cli.render_apps)
    lines = capsys.readouterr().out.splitlines()
    assert lines[6:-1] == [
        'fixture.normal "\u8bbe\u7f6e"',
        'fixture.controls "\u7535\u8bdd\\nnext\\r'
        '\\u001b]0;title\\u0007\\u009b\\t\\u202e"',
    ]
    with pytest.raises(typer.Exit):
        cli.emit(apps, as_json=True)
    assert json.loads(capsys.readouterr().out)["data"]["apps"][1]["name"] == label
    job = Result(
        command="job cancel",
        result="failed",
        exit=3,
        data={"signalErrors": [{"pid": 42, "uid": 2000, "errno": 1, "command": label}]},
    )
    with pytest.raises(typer.Exit) as stopped:
        job_commands.show(job, {}, False, Output(), device=None, session=None)
    assert stopped.value.exit_code == 3
    signal = next(
        line for line in capsys.readouterr().out.splitlines() if line.startswith("pid=")
    )
    assert signal == (
        'pid=42 uid=2000 errno=1 "\u7535\u8bdd\\nnext\\r'
        '\\u001b]0;title\\u0007\\u009b\\t\\u202e"'
    )
    with pytest.raises(typer.Exit):
        job_commands.show(
            job, {"stdout": b"\0\x1b\xff"}, True, Output(), device=None, session=None
        )
    facts = json.loads(capsys.readouterr().out)["data"]
    assert facts["signalErrors"][0]["command"] == label
    assert facts["outputBytes"] == {"stdout": "ABv/"}


@pytest.mark.parametrize("reply_command", ["device select", "apps"])
def test_command_renderer_uses_leaf_command_and_ignores_unrelated_data_keys(
    monkeypatch, reply_command
):
    collision = completed(
        reply_command,
        {"apps": [], "devices": [], "session": {}, "pid": 4, "checks": [], "apk": {}},
    )

    async def request(self, method, args, **kwargs):
        assert method == "device.select"
        assert args == {"device": "phone"}
        return collision

    monkeypatch.setattr(cli.LocalCall, "request", request)
    selected = CliRunner().invoke(cli.app, ["device", "select", "phone"])
    assert selected.exit_code == 0
    assert len(selected.stdout.splitlines()) == 7
    assert selected.stdout.startswith("device select: done\n")
    assert not any(
        key in selected.stdout
        for key in ("apps=", "devices=", "pid=", "checks=", "apk=")
    )


async def test_forget_renderer_keeps_failed_facts(tmp_path, monkeypatch):
    private_directory(tmp_path / "state")
    state = HostState(tmp_path / "state")
    saved = paired(state, new_device_identity(), "phone")
    write_json(state.selection, {})
    coordinator = Coordinator(state, instance="forget-renderer")
    try:
        forgotten = await coordinator.forget("phone")
    finally:
        await coordinator.close()

    async def forget(self, method, args, **kwargs):
        assert method == "device.forget"
        assert args == {"device": "phone"}
        return forgotten

    monkeypatch.setattr(cli.LocalCall, "request", forget)
    stopped = await asyncio.to_thread(
        CliRunner().invoke, cli.app, ["device", "forget", "phone"]
    )
    assert stopped.exit_code == 1
    output = stopped.stdout
    receipt = parse_result_line(output)
    assert receipt["command"] == "device forget"
    assert receipt["result"] == "failed"
    assert "Local pairing removed" in receipt["notes"]
    assert "workspace=" not in output
    assert "session=" not in output
    assert f"forgotten={saved['deviceId']}\n" in output
    assert "selectionCleared=false\n" in output
    assert "discardedJobFacts=0\n" in output
    assert "Selection: " + forgotten.data["selectionError"]["message"] + "\n" in output
    assert "selectionError=" not in output
    assert forgotten.data["selectionError"]["code"] == "selectionInvalid"
    assert forgotten.data["selectionError"]["stage"] == "local.configuration"
    assert str(state.selection) in forgotten.data["selectionError"]["message"]
    response = await asyncio.to_thread(
        CliRunner().invoke, cli.app, ["--json", "device", "forget", "phone"]
    )
    assert response.exit_code == 1
    assert json.loads(response.stdout) == forgotten.wire()


def test_use_renders_saved_and_cleared_booleans(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    runner = CliRunner()
    for arguments, fact in (
        (["use"], "saved=false"),
        (["-s", "task", "use"], "saved=true"),
        (["use", "--clear"], "cleared=true"),
    ):
        response = runner.invoke(cli.app, arguments)
        assert response.exit_code == 0, response.output
        assert fact + "\n" in response.stdout
        assert response.stdout.count("path=") == 1
        assert any(
            line.startswith("files: path=") for line in response.stdout.splitlines()
        )


@pytest.mark.parametrize("command", ["pair", "address", "trust"])
async def test_connection_cleanup_renderer_uses_the_producer_string(
    tmp_path, monkeypatch, command
):
    gateway = Gateway(tmp_path / "tls")
    private_directory(tmp_path / "state")
    state = HostState(tmp_path / "state")
    async with gateway.listening():
        save_active(
            state,
            {**gateway.identity, "alias": "phone", "credential": "old"},
        )
        coordinator = Coordinator(state, instance="cleanup-renderer")
        device, _ = await coordinator.device(gateway.identity["deviceId"])

        async def failed_close(**kwargs):
            raise OSError("old connection cleanup failed")

        close = device.close
        monkeypatch.setattr(device, "close", failed_close)
        try:
            if command == "pair":
                result = await coordinator.pair(
                    gateway.args(), deadline=time.monotonic() + 20
                )
                arguments = [
                    "pair",
                    urlsplit(gateway.identity["endpoint"]).netloc,
                    "000042",
                    "--name",
                    "phone",
                ]
            elif command == "address":
                result = await coordinator.address(
                    {
                        "device": "phone",
                        "endpoint": "wss://updated.example:443/androidctl",
                    }
                )
                arguments = ["device", "address", "phone", "updated.example:443"]
            else:
                pem, _ = certificate(
                    ec.generate_private_key(ec.SECP256R1()), device.record.name
                )
                path = tmp_path / "certificate.pem"
                path.write_text(pem, encoding="ascii")
                result = await coordinator.trust({"device": "phone", "pem": pem})
                arguments = ["device", "trust", "phone", str(path)]
        finally:
            monkeypatch.setattr(device, "close", close)
            await coordinator.close()

    async def request(self, method, args, **kwargs):
        assert method == ("pair" if command == "pair" else f"device.{command}")
        return result

    monkeypatch.setattr(cli.LocalCall, "request", request)
    response = await asyncio.to_thread(CliRunner().invoke, cli.app, arguments)
    assert response.exit_code == 3, response.output
    receipt = parse_result_line(response.stdout)
    assert receipt["command"] == result.command
    assert receipt["result"] == "done"
    assert "cleanupError=old connection cleanup failed\n" in response.stdout
    if command == "pair":
        for fact in ("registered", "confirmed", "activated"):
            assert f"{fact}=true\n" in response.stdout
    response = await asyncio.to_thread(
        CliRunner().invoke, cli.app, ["--json", *arguments]
    )
    assert response.exit_code == 3, response.output
    assert json.loads(response.stdout) == result.wire()
    assert json.loads(response.stdout)["data"]["cleanupError"] == (
        "old connection cleanup failed"
    )


@pytest.mark.parametrize("done", [False, True])
def test_status_renders_failure_checks_or_successful_state(capsys, done):
    checks = [{"check": "workerStatus", "result": "done" if done else "failed"}]
    facts = {
        "context": {
            "workspaceRoot": "D:/Tasks/workspace",
            "deviceId": "device-1",
            "deviceSource": "config",
            "session": "requested-task",
            "sessionSource": "args",
        }
    }
    if done:
        facts.update(
            device="phone",
            worker="ready",
            workerId="worker-1",
            session={
                "name": "held-task",
                "pairingName": "another-host",
                "idleSeconds": 12,
                "idleRemainingSeconds": 1788,
                "callerState": "none",
                "ui": 0,
                "shell": 0,
                "file": 0,
            },
            helpers={"pids": [42], "active": ["j1"]},
            capabilities={
                "androidApi": 36,
                "coordinates": {"apiSupported": True, "image": "not checked"},
            },
            diagnostics={"uiCleanup": None, "maintenance": {}},
            gateway={"state": "listening"},
        )
    else:
        facts["checks"] = checks
    with pytest.raises(typer.Exit):
        cli.emit(
            Result(command="status", result="done" if done else "failed", data=facts),
            render=cli.render_status,
        )
    output = capsys.readouterr().out
    assert ("workerStatus:" in output) is not done
    receipt = parse_result_line(output)
    assert receipt["command"] == "status"
    assert receipt["result"] == ("done" if done else "failed")
    assert receipt["device"] == "device-1"
    assert receipt["deviceSource"] == "config"
    assert ("device=phone connected worker=ready\n" in output) is done
    if done:
        assert (
            'session="held-task" pairing="another-host" idle=12s idleRemaining=1788s\n'
            in output
        )
        assert "callerSession=none\n" in output
        assert "workerId=" not in output
        assert "gateway=" not in output
        assert "maintenance=" not in output
        assert "ui=0 shell=0 file=0\n" in output
        assert "helper pids=42\njobs=j1\nandroidApi=36\n" in output
        assert "coordinates=" not in output


@pytest.mark.parametrize("caller_state", ["expired", "released"])
def test_status_distinguishes_user_release_from_expiry_and_keeps_diagnostics(
    capsys, caller_state
):
    result = completed(
        "status",
        {
            "device": "phone",
            "worker": "ready",
            "session": {"ui": 0, "shell": 0, "file": 0, "callerState": caller_state},
            "capabilities": {"androidApi": 36},
            "diagnostics": {
                "uiCleanup": "Unregister failed",
                "notificationCleanup": "Listener cleanup failed",
                "maintenance": {"sessionExpiry": "Timer failed"},
            },
        },
    )
    before = result.wire()
    cli.render_status(result, Output())
    text = capsys.readouterr().out
    for fact in (
        f"callerSession={caller_state}",
        "androidApi=36",
        "uiCleanup=Unregister failed",
        "notificationCleanup=Listener cleanup failed",
        'maintenance={"sessionExpiry": "Timer failed"}',
    ):
        assert fact in text
    if caller_state == "released":
        assert "next: The user released this session." in text
        assert "continue without reconfirming" in text
        assert "end without asking to continue" in text
        assert "Other tasks are unaffected" in text
    else:
        assert "next: -" in text
    assert result.wire() == before


@pytest.mark.parametrize("command", ["session open", "session takeover"])
@pytest.mark.parametrize("previous", [None, "prior session"])
def test_session_change_identifies_the_previous_session(capsys, command, previous):
    result = completed(
        command,
        {"target": {"kind": "main", "displayId": 0}, "previousSession": previous},
    )
    before = result.wire()
    cli.render_summary(result, Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    if previous is None:
        assert "previousSession" not in receipt
    else:
        assert receipt["previousSession"] == previous
    assert result.wire() == before


@pytest.mark.parametrize("boundary", ["fields", "forget", "status", "summary", "job"])
def test_non_ui_problem_fields_are_in_the_next_slot_once(capsys, boundary):
    result = Result(
        command="job get" if boundary == "job" else "status",
        result="failed",
        reason="Controlled failure",
        error=Fault(
            "arguments",
            "Controlled failure",
            "device.read",
            argument="path",
            subject="ref",
        ).problem,
        data={"cleanupError": "Cleanup detail"},
    )
    before = result.wire()
    output = Output()
    if boundary == "job":
        with pytest.raises(typer.Exit) as stopped:
            job_commands.show(
                result,
                {"stdout": b"visible\n", "stderr": b"warning\n"},
                False,
                output,
                device=None,
                session=None,
            )
        assert stopped.value.exit_code == 1
    else:
        render = {
            "fields": cli.render_fields,
            "forget": cli.render_forget,
            "status": cli.render_status,
            "summary": cli.render_summary,
        }[boundary]
        render(result, output)
    text = capsys.readouterr().out
    for field in (
        "code=arguments",
        "argument=path",
        "subject=ref",
        "stage=device.read",
    ):
        expected_lines = (
            text.splitlines()[:1]
            if field.startswith("code=")
            else text.splitlines()[6:]
        )
        assert any(field in line for line in expected_lines)
        assert text.count(field) == 1
    assert "Cleanup detail" in text
    if boundary == "job":
        assert "stdout:\nvisible\n" in text
        assert "stderr:\nwarning\n" in text
    assert result.wire() == before


@pytest.mark.parametrize(
    ("device_source", "session_source", "device_id", "session", "suffix"),
    [
        ("args", "args", "device-1", "task", ""),
        ("config", "args", "device-1", "task", "; device=device-1(config)"),
        ("args", "env", "device-1", "task", '; session="task"(env)'),
        (
            "sole",
            "default",
            "device-1",
            "default",
            '; device=device-1(sole) session="default"(default)',
        ),
        (
            "sole",
            "env",
            "device-1",
            'work " session=inside; task',
            '; device=device-1(sole) session="work \\" session=inside; task"(env)',
        ),
        ("config", "args", None, "task", ""),
    ],
)
def test_ui_text_shows_only_implicit_context(
    capsys, device_source, session_source, device_id, session, suffix
):
    context = {
        "workspaceRoot": "D:/Tasks/workspace",
        "deviceSource": device_source,
        "session": session,
        "sessionSource": session_source,
    }
    if device_id is not None:
        context["deviceId"] = device_id
    result = completed("click", {"context": context})
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    assert text.startswith("click: done\n")
    assert text.splitlines()[2] == "target: " + (suffix.removeprefix("; ") or "-")
    receipt = parse_result_line(text, include_details=True)
    if device_source == "args":
        assert "device" not in receipt
        assert "deviceSource" not in receipt
    else:
        assert receipt["deviceSource"] == device_source
        if device_id is not None:
            assert receipt["device"] == device_id
    if session_source == "args":
        assert "session" not in receipt
    else:
        assert receipt["session"] == session
        assert receipt["sessionSource"] == session_source
    assert result.wire() == original
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=None, observed=False),
        output=Output(),
        command="click",
        as_json=True,
    )
    assert json.loads(capsys.readouterr().out) == original


def test_wait_lost_reply_allows_read_only_query(monkeypatch):
    async def call(self, command, args):
        assert command == "wait"
        assert args["text"] == "Ready"
        return Result(command=command, result="UNKNOWN")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    output = CliRunner().invoke(cli.app, ["wait", "--contains", "Ready"])
    assert output.exit_code == 3
    assert "query again" in output.output
    assert "Do not repeat" not in output.output


@pytest.mark.parametrize("verification", ["differs", "unobservable"])
def test_submit_verification_overrides_prior_fill_and_whole_page_change(
    capsys, verification
):
    value = Result(
        command="fill",
        result="failed",
        data={
            "requested": {"target": {"ref": "e7"}, "action": "fill", "submit": True},
            "dispatchStarted": True,
            "settle": "changed",
            "observedChange": {"state": "changed", "content": {"state": "changed"}},
            "effect": {
                "state": "changed",
                "target": {"ref": "e7"},
                "fields": {"focused": {"before": False, "after": True}},
            },
            "samplingStopped": "Estimated next sample exceeds the observation deadline",
            "focus": {
                "result": "done",
                "reason": "Input focus confirmed for the original target",
                "data": {"sent": True},
            },
            "fill": {
                "result": "done",
                "data": {
                    "sent": True,
                    "verification": "matches",
                    "actualValue": "Line A\nnext",
                    "verificationTarget": {"ref": "e7"},
                },
            },
            "submit": {
                "result": "not sent",
                "data": {
                    "sent": False,
                    "verification": verification,
                    "verificationTarget": {"ref": "e7"},
                    **(
                        {"actualValue": "Line B\tnext"}
                        if verification == "differs"
                        else {"verificationError": "Text unavailable\nfor verification"}
                    ),
                },
            },
        },
    )
    original = value.wire()
    ui_output.result_line(value, "fill", Output())
    text = capsys.readouterr().out
    assert text.count("change=") == 1
    receipt = parse_result_line(text, include_details=True)
    assert receipt["change"].startswith("unknown")
    assert " at content" not in text
    assert (
        f"local target verification={verification} takes precedence over "
        "whole-page comparison" in text
    )
    assert receipt["fill"] == (
        'done, sent=true, verification="matches", actualValue="Line A\\nnext"'
    )
    assert receipt["submit"].startswith(
        f'not sent, sent=false, verification="{verification}",'
    )
    assert len(text.splitlines()) == 6
    if verification == "differs":
        assert 'actualValue="Line B\\tnext"' in receipt["submit"]
    else:
        assert (
            'verificationError="Text unavailable\\nfor verification"'
            in receipt["submit"]
        )
    assert value.data["requested"]["submit"] is True
    assert receipt["focus"] == "done, sent=true"
    assert "Estimated next sample exceeds the observation deadline" not in text
    assert not any(
        "sent=unknown" in receipt[step] for step in ("focus", "fill", "submit")
    )
    assert value.data["fill"]["data"]["actualValue"] == "Line A\nnext"
    assert value.wire() == original


@pytest.mark.parametrize(
    ("state", "data", "expected"),
    [
        ("done", {"settle": "changed"}, None),
        ("done", {"dispatchStarted": True}, None),
        ("done", {"dispatchStarted": False}, False),
        ("UNKNOWN", {"dispatchStarted": True}, True),
        ("failed", {"dispatchStarted": True}, True),
        ("failed", {"dispatchStarted": False}, False),
        ("not sent", {"dispatchStarted": False}, False),
        ("not sent", {}, None),
        ("UNKNOWN", {}, "unknown"),
    ],
)
def test_ui_text_omits_only_redundant_known_dispatch(capsys, state, data, expected):
    result = Result(
        command="click",
        result=state,
        reason="Candidates:\ne1 Save\ne2 Save",
        data=data,
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    assert len(text.splitlines()) == 7
    receipt = parse_result_line(text, include_details=True)
    assert receipt["command"] == "click"
    assert receipt["result"] == state
    assert "Candidates:" in text
    assert "e1 Save\\ne2 Save" in text
    assert ("dispatchStarted" in receipt) is (expected is not None)
    assert "sent" not in receipt
    if expected is not None:
        if expected == "unknown":
            assert receipt["dispatchStarted"] == expected
        else:
            assert receipt["dispatchStarted"] is expected
    assert "observedChange" not in receipt
    if data.get("settle"):
        assert receipt["change"] == data["settle"]
        assert "changed" not in receipt
    assert result.wire() == original


def test_action_roles_expand_only_existing_ref_or_action_differences(capsys):
    data = {
        "requested": {"target": {"ref": "e7"}, "action": "check"},
        "resolved": {
            "method": "original",
            "target": {"ref": "e7", "name": "Updated", "bounds": [1, 2, 3, 4]},
        },
        "selected": {"target": {"ref": "e7"}, "action": "check"},
        "verificationTarget": {"ref": "e7"},
        "dispatchStarted": True,
    }
    ui_output.result_line(completed("check", data), "check", Output())
    assert capsys.readouterr().out.startswith("check: done\n")
    data["requested"] = {"target": {"ref": "e7"}, "action": "fill", "submit": True}
    data.pop("selected")
    data["focus"] = {
        "result": "done",
        "data": {
            "selected": {"target": {"ref": "e7"}, "action": "focus"},
            "sent": True,
        },
    }
    data["fill"] = {
        "result": "done",
        "data": {
            "selected": {"target": {"ref": "e7"}, "action": "fill"},
            "sent": False,
        },
    }
    data["submit"] = {
        "result": "done",
        "data": {"selected": {"target": {"ref": "e8"}, "action": "ime"}, "sent": True},
    }
    ui_output.result_line(completed("fill", data), "fill", Output())
    lines = capsys.readouterr().out.splitlines()
    receipt = parse_result_line("\n".join(lines))
    assert receipt["command"] == "fill"
    assert receipt["result"] == "done"
    assert receipt["fill"] == "done"
    assert receipt["submit"] == "done"
    assert lines[6].startswith("Requested: ")
    assert lines[7].startswith("Resolved: ")
    assert any(
        line.startswith("submit Selected: ") and '"ref":"e8"' in line for line in lines
    )
    data["submit"]["data"]["selected"] = {
        "target": {"ref": "e7"},
        "action": "key",
        "key": "enter",
    }
    ui_output.result_line(completed("fill", data), "fill", Output())
    lines = capsys.readouterr().out.splitlines()
    assert (
        parse_result_line("\n".join(lines))["submit"] == "done, action=key, key=enter"
    )
    assert any(
        line.startswith("submit Selected: ") and '"key":"enter"' in line
        for line in lines
    )


@pytest.mark.parametrize("state", ["changed", "unchanged", "unknown"])
def test_ui_change_text_uses_the_observed_state_without_copying_metadata(capsys, state):
    result = completed(
        "click",
        {
            "settle": state if state != "unknown" else "unsettled",
            "observedChange": {
                "state": state,
                "reason": "No baseline\ncomparison unavailable",
            },
        },
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["command"] == "click"
    assert receipt["result"] == "done"
    assert receipt["change"] == (
        state if state != "unknown" else "unsettled (page may still be transitioning)"
    )
    assert result.wire() == original


@pytest.mark.parametrize(
    "data",
    [
        {
            "settle": "unsettled",
            "observedChange": {
                "state": "unknown",
                "reason": "No before observation for change comparison",
            },
        },
        {
            "settle": "unsettled",
            "snapshotCached": True,
            "snapshotSequence": 7,
            "snapshotSampleMs": 100,
            "snapshotAgeMs": 10,
            "snapshotBeforeAction": True,
            "snapshotError": "No post-action snapshot within the budget",
        },
        {"settle": "loading"},
        {"settle": "changed", "absentWindow": 1, "loading": True},
        {"loading": True},
    ],
)
def test_unsettled_action_warns_on_the_first_line_without_changing_observation_facts(
    capsys, data
):
    result = completed("back", data)
    original = result.wire()
    ui_output.result_line(result, "back", Output(), observation_visible=True)
    line = parse_result_line(capsys.readouterr().out, include_details=True)
    no_baseline = data.get("observedChange", {}).get("reason") == (
        "No before observation for change comparison"
    )
    expected_note = (
        "no comparison baseline" if no_baseline else "page may still be transitioning"
    )
    assert any(
        expected_note in fact for fact in [line.get("change", ""), *line["notes"]]
    )
    if no_baseline:
        assert "page may still be transitioning" not in line["change"]
    if data.get("snapshotCached"):
        assert line["cached"] is True
        assert "sequence" not in line
        assert "age" not in line
        assert line["timing"] == "before-action"
        assert line["snapshotError"] == "No post-action snapshot within the budget"
    if data.get("settle") == "changed":
        assert line["change"].startswith("changed")
    assert result.wire() == original


@pytest.mark.parametrize("state", ["done", "UNKNOWN"])
@pytest.mark.parametrize("loading", [False, True])
def test_missing_baseline_does_not_claim_change_or_hide_loading(capsys, state, loading):
    result = Result(
        command="click",
        result=state,
        data={
            "settle": "loading" if loading else "unsettled",
            "observedChange": {
                "state": "unknown",
                "reason": "No before observation for change comparison",
            },
        },
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    assert ("page may still be transitioning" in text) is loading
    assert ("no comparison baseline" in text) is not loading
    assert "stable" not in text
    assert result.wire() == original


def test_unknown_comparison_has_one_explanation_and_keeps_verification_and_cleanup(
    capsys,
):
    result = Result(
        command="check",
        result="UNKNOWN",
        data={
            "dispatchStarted": True,
            "verification": "unobservable",
            "observedChange": {
                "state": "unknown",
                **{
                    part: {"state": "unknown", "reason": "Incomplete"}
                    for part in ("windows", "selection", "content")
                },
            },
            "effect": {
                "state": "unknown",
                "reason": "Original control is absent",
            },
            "cleanupError": {"code": "uiCleanup", "message": "Cleanup incomplete"},
        },
    )
    original = result.wire()
    ui_output.result_line(result, "check", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert text.count("change comparison is incomplete") == 1
    assert not any(
        part + " unknown" in text
        for part in ("windows", "selection", "content", "target")
    )
    assert receipt["verification"] == "unobservable"
    assert receipt["dispatchStarted"] is True
    assert receipt["cleanupError"] == result.data["cleanupError"]
    assert result.wire() == original


def test_one_change_conclusion_preserves_local_verification_and_json(capsys):
    result = completed(
        "check",
        {
            "settle": "unchanged",
            "verification": "differs",
            "actualValue": "false",
            "observedChange": {
                "state": "changed",
                "windows": {"state": "changed", "appeared": 1},
                "content": {
                    "state": "unknown",
                    "reason": "Node observation incomplete",
                },
                "baselineSequence": 8,
            },
            "effect": {
                "state": "changed",
                "target": {"ref": "e7"},
                "fields": {"checked": {"before": "true", "after": "false"}},
            },
        },
    )
    original = result.wire()
    ui_output.result_line(result, "check", Output())
    text = capsys.readouterr().out
    assert text.count("change=") == 1
    receipt = parse_result_line(text, include_details=True)
    assert receipt["change"].startswith("unknown")
    assert " at windows" not in text
    assert receipt["verification"] == "differs"
    assert "content unknown: Node observation incomplete" not in text
    assert receipt["actualValue"] == "false"
    assert "effect" not in receipt
    assert "baselineSequence" not in receipt
    assert result.wire() == original


@pytest.mark.parametrize(
    ("state", "baseline_age"),
    [("changed", 12500), ("unknown", 72500), ("unchanged", 0)],
)
def test_action_change_text_reports_the_actual_baseline_age(
    capsys, state, baseline_age
):
    result = completed(
        "click",
        {
            "observedChange": {
                "state": state,
                "baselineSequence": 8,
                "baselineFinishedMs": 100,
                "baselineAgeMs": baseline_age,
                "baselineComputedAtMs": 100 + baseline_age,
            },
            "snapshotSequence": 12,
            "snapshotAgeMs": 23,
        },
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["change"] == state
    assert "baselineAgeMs" not in receipt
    assert "baselineAgeMs=" not in receipt["change"]
    assert result.wire() == original


def test_action_change_without_a_baseline_does_not_use_the_snapshot_age(capsys):
    result = completed(
        "click",
        {
            "observedChange": {"state": "unknown", "reason": "No baseline"},
            "snapshotAgeMs": 23,
        },
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert "baselineAgeMs" not in receipt
    assert "baselineAgeMs" not in receipt["change"]
    assert result.wire() == original


@pytest.mark.parametrize(
    ("command", "requested", "extra"),
    [
        ("back", {}, {}),
        ("home", {}, {}),
        ("recents", {}, {}),
        ("notifications", {}, {}),
        ("open", {}, {}),
        ("key", {"target": None}, {}),
        ("key", {"target": {"ref": "e15"}}, {}),
        ("type", {}, {"textLength": 1}),
        ("click", {}, {}),
    ],
)
def test_action_baseline_age_stays_in_json_even_when_change_is_concise(
    capsys, command, requested, extra
):
    result = completed(
        command,
        {
            "requested": requested,
            "observedChange": {"state": "changed", "baselineAgeMs": 72500},
            **extra,
        },
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert "baselineAgeMs" not in receipt["change"]
    assert result.wire() == original


@pytest.mark.parametrize("command", ["back", "click"])
@pytest.mark.parametrize("no_change", [None, False, True])
def test_no_change_observed_wording_uses_only_the_device_fact(
    capsys, command, no_change
):
    result = completed(
        command,
        {
            "settle": "unsettled",
            "observedChange": {"state": "unchanged", "baselineAgeMs": 500},
            **({"noChangeObserved": no_change} if no_change is not None else {}),
        },
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    assert ("no change observed within the observation window" in text) is (
        no_change is True
    )
    assert "page may still be transitioning" in text
    if no_change:
        assert "  no change observed within the observation window" in text.splitlines()
    assert result.wire() == original


@pytest.mark.parametrize("cutoff_stage", ["observation", "evaluation"])
def test_wait_request_cutoff_stage_is_visible_without_altering_json(
    capsys, cutoff_stage
):
    result = Result(
        command="wait",
        result="failed",
        reason="Condition was not observed within the request budget",
        data={"cutoffStage": cutoff_stage},
    )
    original = result.wire()
    ui_output.result_line(result, "wait", Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert receipt["cutoffStage"] == cutoff_stage
    assert result.wire() == original


@pytest.mark.parametrize(
    "consumer", ["click", "fill", "select", "select-focus", "scroll-until"]
)
def test_action_callback_protocol_problem_is_visible_and_preserves_json(
    capsys, consumer
):
    issue = {"code": "actionProtocol", "message": "Callback has 4 trailing bytes\n"}
    platform = {"accepted": True, "callback": None, "callbackError": issue}
    command = "select" if consumer == "select-focus" else consumer
    data = {"dispatchStarted": True}
    step = {
        "command": "focus" if consumer == "select-focus" else command,
        "result": "UNKNOWN",
        "data": {"platform": platform, "sent": True},
    }
    if consumer == "fill":
        data["fill"] = step
    elif consumer == "select-focus":
        data["focus"] = step
    elif consumer == "scroll-until":
        data.update(completedSteps=0, stopReason="platformUnknown", step=step)
    else:
        data["platform"] = platform
    result = Result(
        command=command, result="done" if consumer == "select" else "UNKNOWN", data=data
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    assert "actionProtocol" in text
    assert "Callback has 4 trailing bytes\\n" in text
    assert len(text.splitlines()) >= 6
    assert result.wire() == original


@pytest.mark.parametrize(
    ("state", "override", "expected"),
    [
        ("done", None, 0),
        ("failed", None, 1),
        ("not sent", None, 2),
        ("UNKNOWN", None, 3),
        ("still running", None, 4),
        ("failed", 3, 3),
    ],
)
def test_visible_result_exit(state, override, expected):
    assert (
        Result(command="fixture", result=state, exit=override).exit_code() == expected
    )


def test_sampling_stop_stays_in_json(capsys):
    reason = "Estimated next sample exceeds the observation deadline"
    result = completed("click", {"samplingStopped": reason})
    ui_output.result_line(result, "click", Output())
    assert reason not in capsys.readouterr().out
    assert result.data["samplingStopped"] == reason


@pytest.mark.parametrize("state", ["done", "failed"])
@pytest.mark.parametrize("sampling_problem", [False, True])
def test_sampling_stop_text_is_omitted_even_with_observation_problems(
    capsys, state, sampling_problem
):
    reason = "Estimated next sample exceeds the observation deadline"
    result = Result(
        command="click",
        result=state,
        data={
            "samplingStopped": reason,
            "settle": "unsettled" if sampling_problem else "changed",
        },
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output())
    assert reason not in capsys.readouterr().out
    assert result.wire() == original


@pytest.mark.parametrize("visible", [False, True])
def test_successful_reveal_reports_when_the_target_remains_offscreen(capsys, visible):
    result = completed("reveal", {"reveal": {"visible": visible, "checkedAtMs": 100}})
    original = result.wire()
    ui_output.result_line(result, "reveal", Output())
    text = capsys.readouterr().out
    assert ("target still offscreen" in text) is (visible is False)
    assert "checkedAtMs" not in text
    assert result.wire() == original


@pytest.mark.parametrize("selected_ref", ["e1", "e2"])
@pytest.mark.parametrize(
    ("action", "selected_action", "expected_route"),
    [
        *[
            (f"scroll-{direction}", f"scroll-{direction}", None)
            for direction in ("forward", "backward", "up", "down", "left", "right")
        ],
        ("scroll-down", "page-down", "down→page-down"),
        ("scroll-down", "scroll-forward", "down→scroll-forward"),
        ("scroll-page-down", "page-down", "page-down→page-down"),
    ],
)
def test_fixed_scroll_mapping_does_not_expand_selection_unless_the_ref_changes(
    capsys, selected_ref, action, selected_action, expected_route
):
    result = completed(
        "scroll",
        {
            "requested": {"target": {"ref": "e1"}, "action": action},
            "resolved": {"method": "original", "target": {"ref": "e1"}},
            "selected": {"target": {"ref": selected_ref}, "action": selected_action},
            "dispatchStarted": True,
        },
    )
    original = result.wire()
    ui_output.result_line(result, "scroll", Output())
    text = capsys.readouterr().out
    fields = parse_result_line(text, include_details=True)
    if expected_route is None:
        assert "route" not in fields
    else:
        assert fields["route"] == expected_route
    assert ("Selected:" in text) is (selected_ref != "e1")
    assert result.wire() == original


def test_snapshot_delivery_error_is_printed_once_when_it_is_already_the_reason(capsys):
    reason = "Saving the received observation was denied"
    result = Result(
        command="snapshot",
        result="failed",
        reason=reason,
        data={"snapshotError": reason},
    )
    original = result.wire()
    ui_output.result_line(result, "snapshot", Output())
    assert capsys.readouterr().out.count(reason) == 1
    assert result.wire() == original


@pytest.mark.parametrize("state", ["done", "failed", "not sent", "UNKNOWN"])
def test_gesture_success_omits_progress_but_unfinished_results_and_json_keep_it(
    capsys, state
):
    result = Result(
        command="pinch",
        result=state,
        data={
            "dispatchStarted": state != "not sent",
            "gesture": {"plannedEvents": 12, "returned": 2, "inFlight": {"index": 2}},
            "point": [10, 20],
            "inputTarget": {"displayId": 0, "targetUid": -1},
        },
    )
    before = result.wire()
    ui_output.result_line(result, "pinch", Output())
    output = capsys.readouterr().out
    assert output.count("\n") == 6
    receipt = parse_result_line(output)
    assert ("gesture" in receipt) is (state != "done")
    assert ("inputTarget" in receipt) is (state != "done")
    assert result.wire() == before


@pytest.mark.parametrize(
    "command", ["back", "key", "type", "click", "reveal", "scroll-until", "fill"]
)
@pytest.mark.parametrize("state", ["done", "failed"])
def test_all_action_successes_omit_process_facts_while_json_keeps_them(
    capsys, command, state
):
    process = {"plannedEvents": 2, "returned": 2}
    data = dict.fromkeys(("inputTarget", "point", "gesture", "keys", "reveal"), process)
    if command == "fill":
        data["fill"] = {
            "result": state,
            "data": {"keys": process, "verification": "matches"},
        }
    result = Result(command=command, result=state, data=data)
    before = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    assert ("plannedEvents" in text) is (state != "done")
    assert result.wire() == before


def test_ui_paths_are_relative_only_in_text_output(tmp_path, monkeypatch, capsys):
    monkeypatch.chdir(tmp_path)
    saved = tmp_path / "page.txt"
    saved.write_text("received observation", encoding="utf-8")
    result = completed("snapshot", {"snapshotPath": str(saved)})
    before = result.wire()
    ui_output.result_line(result, "snapshot", Output())
    output = capsys.readouterr().out
    assert parse_result_line(output)["snapshotPath"] == "page.txt"
    assert str(tmp_path) not in output
    assert ui_client.result_wire(result) == before
    assert saved.read_text(encoding="utf-8") == "received observation"


@pytest.mark.skipif(sys.platform != "win32", reason="Windows drive-relative paths")
def test_ui_path_on_another_drive_keeps_its_usable_absolute_spelling(tmp_path):
    drive = "Z:" if tmp_path.drive.upper() != "Z:" else "Y:"
    target = drive + r"\pictures\preview.jpg"
    assert display_path(target) == target
