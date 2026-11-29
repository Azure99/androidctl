import asyncio
import base64
import json
import time
from typing import Literal

import pytest
import typer
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client
from androidctl.cli_options import CliOptions, CommandFailure
from androidctl.output import Output
from androidctl.private_files import state_directory
from androidctl.protocol import UI_CHUNK_BYTES, Result, completed
from connection_test_support import connections
from ui_test_support import parse_result_line, raw_read_data

pytestmark = pytest.mark.usefixtures("isolated_state")


async def invoke(root, *arguments):
    response = await asyncio.to_thread(
        CliRunner().invoke,
        cli.app,
        [
            "--json",
            "--workspace-root",
            str(root),
            "--device",
            "phone",
            "-s",
            "task",
            *arguments,
        ],
    )
    if isinstance(response.exception, CommandFailure):
        return response, response.exception.result.wire()
    if response.exception and not isinstance(response.exception, SystemExit):
        raise response.exception
    return response, json.loads(response.stdout)


@pytest.mark.parametrize("command", ["open", "takeover"])
@pytest.mark.parametrize("display", ["Main", "automatic"])
def test_session_management_requires_an_exact_display(command, display):
    args = ["session", command]
    args += ["--display", display]
    response = CliRunner().invoke(cli.app, args)
    assert response.exit_code == 2


@pytest.mark.parametrize(
    ("arguments", "example"),
    [
        (["session", "open", "--replace"], "session open --display main --replace"),
        (["session", "takeover"], "session takeover --display main"),
    ],
)
def test_explicit_target_changes_reject_missing_display_before_dispatch(
    monkeypatch, arguments, example
):
    calls = []
    monkeypatch.setattr(cli, "device_call", lambda *args: calls.append(args))
    response = CliRunner().invoke(cli.app, arguments)
    assert isinstance(response.exception, CommandFailure)
    assert response.exception.result.exit_code() == 2
    assert example in str(response.exception)
    assert calls == []


@pytest.mark.parametrize(
    ("arguments", "method", "expected"),
    [
        (
            ["open"],
            "session.open",
            {"replace": False, "idleSeconds": 1800},
        ),
        (
            ["open", "--display", "main"],
            "session.open",
            {"displayKind": "main", "replace": False, "idleSeconds": 1800},
        ),
        (
            ["open", "--display", "main", "--replace"],
            "session.open",
            {"displayKind": "main", "replace": True, "idleSeconds": 1800},
        ),
        (
            ["open", "--display", "virtual", "--replace", "--idle", "2s"],
            "session.open",
            {"displayKind": "virtual", "replace": True, "idleSeconds": 2},
        ),
        (
            ["takeover", "--display", "virtual"],
            "session.takeover",
            {"displayKind": "virtual"},
        ),
        (
            ["takeover", "--display", "main"],
            "session.takeover",
            {"displayKind": "main"},
        ),
        (["close"], "session.close", {}),
    ],
)
async def test_management_routes_explicit_kind_without_reading_old_host_state(
    tmp_path, monkeypatch, arguments, method, expected
):
    path = state_directory() / "display.json"
    path.parent.mkdir(parents=True)
    path.write_text("{", encoding="utf-8")
    received = []

    async def dispatch(command, args):
        received.append((command, args))
        return completed(command).wire()

    async with connections(tmp_path, dispatch) as (_, material, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response, result = await invoke(tmp_path, "session", *arguments)
    assert response.exit_code == 0, response.output
    assert received[0][0] == method
    assert {
        key: value for key, value in received[0][1].items() if key != "timeoutMs"
    } == expected
    assert result["data"]["context"]["deviceId"] == material["deviceId"]
    assert result["data"]["context"]["session"] == "task"
    assert path.read_text(encoding="utf-8") == "{"


@pytest.mark.parametrize(
    "arguments",
    [
        ["open", "--display", "main"],
        ["open", "--display", "virtual"],
        ["takeover", "--display", "main"],
        ["takeover", "--display", "virtual"],
        ["close"],
    ],
)
def test_removed_return_tasks_option_is_rejected_before_dispatch(
    monkeypatch, arguments
):
    calls = []
    monkeypatch.setattr(cli, "device_call", lambda *args, **kwargs: calls.append(args))
    response = CliRunner().invoke(cli.app, ["session", *arguments, "--return-tasks"])
    assert response.exit_code == 2
    assert "No such option" in response.output
    assert calls == []


@pytest.mark.parametrize(
    "command", ["session close", "session open", "session takeover"]
)
@pytest.mark.parametrize("outcome", ["done", "failed", "UNKNOWN"])
def test_session_output_preserves_each_task_outcome(
    capsys: pytest.CaptureFixture[str],
    command: str,
    outcome: Literal["done", "failed", "UNKNOWN"],
) -> None:
    tasks = [
        {
            "taskId": 10,
            "userId": 0,
            "package": "borrowed.app",
            "origin": "borrowed",
            "handledAs": "user",
            "destination": "mainBottom",
            "returnConfirmed": True,
            "returnEvidence": "observed",
        },
        {
            "taskId": 11,
            "userId": 0,
            "package": "pulled.app",
            "origin": "pulledIn",
            "handledAs": "user",
            "destination": "onMain",
            "returnConfirmed": False,
            "returnError": {"code": "taskReturn", "message": "Unhide not confirmed"},
        },
        {
            "taskId": 12,
            "userId": 0,
            "package": "created.app",
            "origin": "created",
            "handledAs": "agent",
            "destination": "removed",
            "returnConfirmed": True,
            "returnEvidence": "removed",
        },
    ]
    receipt = Result(
        command=command,
        result=outcome,
        data={"target": {"kind": "virtual", "displayId": 7}, "taskResults": tasks},
    )
    original = receipt.wire()
    cli.render_summary(receipt, Output())
    text = capsys.readouterr().out
    assert parse_result_line(text, include_details=True)["taskResults"] == tasks
    target = next(line for line in text.splitlines() if line.startswith("target: "))
    assert ("taskResults=" in target) is (command == "session close")
    assert "onMain records the task's location; return is unconfirmed" in text
    assert receipt.wire() == original
    with pytest.raises(typer.Exit):
        cli.emit(receipt, as_json=True, render=cli.render_summary)
    assert json.loads(capsys.readouterr().out) == original


@pytest.mark.parametrize(
    "evidence", ["observed", "callReturned", "movedOutsideProduct"]
)
def test_completed_return_output_identifies_confirmation_source(
    capsys: pytest.CaptureFixture[str], evidence: str
) -> None:
    receipt = completed(
        "session close",
        {
            "target": None,
            "taskResults": [
                {
                    "taskId": 10,
                    "origin": "created",
                    "handledAs": "user",
                    "destination": "onMain",
                    "returnConfirmed": True,
                    "returnEvidence": evidence,
                }
            ],
        },
    )
    cli.render_summary(receipt, Output())
    text = capsys.readouterr().out
    assert "return is unconfirmed" not in text
    assert ("does not provide independent confirmation" in text) is (
        evidence == "callReturned"
    )
    assert ("This return is complete" in text) is (evidence == "callReturned")


@pytest.mark.parametrize("kind", ["main", "virtual"])
def test_session_open_first_line_identifies_the_actual_display(capsys, kind):
    receipt = Result(
        command="session open",
        result="done",
        reason=(
            "Target established; To continue on the work display, use --display virtual"
        ),
        data={"target": {"kind": kind, "displayId": 7}},
    )
    cli.render_summary(receipt, Output())
    text = capsys.readouterr().out
    first_line = parse_result_line(text)
    assert first_line["target"] == {"kind": kind, "displayId": 7}
    assert receipt.reason in text.splitlines()[6:]


def test_session_close_refusal_prints_remaining_idle_seconds(capsys):
    cli.render_summary(
        Result(
            command="session close",
            result="not sent",
            data={
                "target": {"kind": "virtual", "displayId": 7},
                "idleRemainingSeconds": 1800,
            },
        ),
        Output(),
    )
    assert "idleRemainingSeconds=1800" in capsys.readouterr().out


@pytest.mark.parametrize(
    "command",
    [
        "snapshot",
        "open",
        "notifications",
        "screenshot",
        "apps",
        "wake",
        "clipboard.get",
        "notifications.list",
    ],
)
async def test_business_requests_follow_the_device_lease_and_ignore_old_preferences(
    tmp_path, monkeypatch, command
):
    path = state_directory() / "display.json"
    path.parent.mkdir(parents=True)
    path.write_text("{", encoding="utf-8")
    received = []

    async def dispatch(method, args):
        received.append((method, args))
        return completed(method, {"apps": []} if method == "apps" else {}).wire()

    async with connections(tmp_path, dispatch) as (_, material, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        client = ui_client.UiClient(
            CliOptions("phone", "task", False, tmp_path), time.monotonic() + 5
        )
        try:
            result = await client.request(command, {"timeoutMs": 5000})
        finally:
            await client.close()
    assert result.result == "done"
    assert received[0][0] == command
    assert set(received[0][1]) == {"timeoutMs"}
    assert 0 < received[0][1]["timeoutMs"] <= 5000
    assert result.data["context"]["deviceId"] == material["deviceId"]
    assert path.read_text(encoding="utf-8") == "{"


async def test_find_and_attachment_chunks_keep_binding_without_a_kind_assertion(
    tmp_path, monkeypatch
):
    received = []
    body = json.dumps({"text": "x" * UI_CHUNK_BYTES}).encode()
    pending = True

    async def dispatch(method, args):
        nonlocal pending
        received.append((method, dict(args)))
        if method == "snapshot":
            return completed(
                method,
                {
                    "capture": "worker:1",
                    "artifacts": {"windows": {"state": "not requested"}},
                },
            ).wire()
        if pending:
            pending = False
            return completed(method, {"state": "pending"}).wire()
        data = raw_read_data(body, "worker:1")
        offset = args["offset"]
        data.update(
            offset=offset,
            bytes=base64.b64encode(body[offset : offset + UI_CHUNK_BYTES]).decode(),
        )
        return completed(method, data).wire()

    async with connections(tmp_path, dispatch) as (_, material, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        client = ui_client.UiClient(
            CliOptions("phone", "task", False, tmp_path), time.monotonic() + 5
        )
        try:
            result, observation, _ = await client.execute("find", {})
        finally:
            await client.close()
    assert result.result == "done"
    assert observation["tree"] == json.loads(body)
    assert received[0][0] == "snapshot"
    assert len(received) > 3
    assert all("expectedDisplayKind" not in args for _, args in received)
    assert result.data["context"]["deviceId"] == material["deviceId"]
