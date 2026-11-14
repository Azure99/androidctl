import asyncio
import base64
import json
import time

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


@pytest.mark.parametrize("task_option", [None, "discard"])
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
            ["open", "--display", "virtual", "--replace", "--idle", "2s"],
            "session.open",
            {"displayKind": "virtual", "replace": True, "idleSeconds": 2},
        ),
        (
            ["takeover", "--display", "virtual"],
            "session.takeover",
            {"displayKind": "virtual"},
        ),
        (["close"], "session.close", {}),
    ],
)
async def test_management_routes_explicit_kind_without_reading_old_host_state(
    tmp_path, monkeypatch, arguments, method, expected, task_option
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
        task_args = [f"--{task_option}-tasks"] if task_option is not None else []
        response, result = await invoke(tmp_path, "session", *arguments, *task_args)
    if task_option is not None:
        expected = {**expected, f"{task_option}Tasks": True}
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
@pytest.mark.parametrize(
    ("state", "result", "destroyed", "guidance"),
    [
        ("partial", "failed", False, "some tasks were not returned"),
        ("inspectionFailed", "not sent", False, "task inspection failed"),
        ("returned", "done", True, "Disposable tasks were destroyed"),
        ("discard", "done", True, "Disposable tasks were destroyed"),
        ("discard", "UNKNOWN", False, "destruction has not been confirmed"),
    ],
)
def test_session_output_keeps_disposition_tasks_and_destroyed_status(
    capsys, command, state, result, destroyed, guidance
):
    disposition = {
        "state": state,
        "displayId": 7,
        "destroyed": destroyed,
        "rescueTasks": [
            {
                "taskId": 10,
                "baseActivity": "moved.app/.Main",
                "displayId": 7,
                "source": "moved",
            },
            {
                "taskId": 11,
                "baseActivity": "foreign.app/.Main",
                "displayId": 7,
                "source": "foreign",
            },
        ],
        "disposableTasks": [
            {"taskId": 12, "baseActivity": "unknown.app/.Main", "displayId": 7}
        ],
        "returnedTasks": [
            {"taskId": 10, "package": "moved.app", "displayId": 0, "source": "moved"}
        ],
        "unreturnedTasks": [
            {
                "taskId": 11,
                "package": "foreign.app",
                "displayId": 7,
                "source": "foreign",
                "returnError": {"code": "launch", "message": "Entry is not exported"},
            }
        ],
    }
    if state == "inspectionFailed":
        disposition["inspectionError"] = {"code": "tasks", "message": "Query failed"}
    receipt = Result(
        command=command,
        result=result,
        data={
            "target": None if destroyed else {"kind": "virtual", "displayId": 7},
            "taskDisposition": disposition,
        },
    )
    original = receipt.wire()
    cli.render_summary(receipt, Output())
    text = capsys.readouterr().out
    line = next(
        line for line in text.splitlines() if line.startswith("taskDisposition=")
    )
    if result == "done":
        for fact in (
            f"state={state}",
            "displayId=7",
            "destroyed=true",
            "rescueTasks=2",
            'rescuePackages=["moved.app", "foreign.app"]',
            "rescuePackagesOmitted=0",
            'disposablePackages=["unknown.app"]',
        ):
            assert fact in line
    else:
        assert json.loads(line.partition("=")[2]) == disposition
    if guidance:
        assert guidance in text
    if state in {"partial", "inspectionFailed"}:
        assert "--discard-tasks" in text
    if not destroyed:
        assert "Disposable tasks were destroyed" not in text
    assert receipt.wire() == original
    with pytest.raises(typer.Exit):
        cli.emit(receipt, as_json=True, render=cli.render_summary)
    assert json.loads(capsys.readouterr().out) == original


@pytest.mark.parametrize("exit_code", [0, 3])
def test_successful_close_keeps_package_omissions_and_cleanup_facts(capsys, exit_code):
    rescue = [
        {
            "taskId": number,
            "baseActivity": f"foreign{number}.app/.Main",
            "source": "foreign",
        }
        for number in range(6)
    ]
    rescue[0]["topActivity"] = "overlay.app/.Dialog"
    rescue[-1] = {
        "taskId": 5,
        "source": "foreign",
        "topActivityInfo": {
            "component": "foreign5.app/.Main",
            "source": "live.topActivityInfo",
        },
    }
    result = Result(
        command="session close",
        result="done",
        exit=exit_code,
        data={
            "taskDisposition": {
                "state": "discard",
                "displayId": 7,
                "destroyed": exit_code == 0,
                "rescueTasks": rescue,
                "disposableTasks": [
                    {
                        "taskId": 12,
                        "topActivityInfo": {
                            "component": "unknown.app/.Alias",
                            "targetActivity": "other.namespace.RealActivity",
                            "uid": 10042,
                            "source": "live.topActivityInfo",
                        },
                    }
                ],
                "returnedTasks": [],
                "unreturnedTasks": [],
                "inspectionError": {
                    "code": "tasks",
                    "message": "Inspection incomplete",
                },
            },
            **({"cleanupError": "Unregister failed"} if exit_code else {}),
        },
    )
    before = result.wire()
    cli.render_summary(result, Output())
    text = capsys.readouterr().out
    for fact in (
        "state=discard",
        "rescueTasks=6",
        "disposableTasks=1",
        "returnedTasks=0",
        "unreturnedTasks=0",
        "rescuePackagesOmitted=2",
        'disposablePackages=["unknown.app"]',
        "disposablePackagesOmitted=0",
        "Inspection incomplete",
    ):
        assert fact in text
    assert "foreign0.app" in text
    assert "overlay.app" in text
    assert "foreign5.app" not in text
    assert "other.namespace" not in text
    assert ("destroyed=true" in text) is (exit_code == 0)
    assert ("Unregister failed" in text) is (exit_code != 0)
    assert result.wire() == before


@pytest.mark.parametrize("state", ["partial", "inspectionFailed"])
@pytest.mark.parametrize("destroyed", [False, True])
def test_session_output_does_not_claim_a_released_target_was_kept(
    capsys, state, destroyed
):
    disposition = {
        "state": state,
        "displayId": 7,
        "destroyed": destroyed,
        "returnedTasks": [{"taskId": 2, "displayId": 0}],
        "unreturnedTasks": [{"taskId": 3, "displayId": 7}],
        "disposableTasks": [{"taskId": 4, "displayId": 7}],
    }
    receipt = Result(
        command="session close",
        result="failed",
        reason="The original session ended during task processing",
        data={"target": None, "taskDisposition": disposition},
    )
    cli.render_summary(receipt, Output())
    text = capsys.readouterr().out
    assert "was kept" not in text
    assert "--discard-tasks" not in text
    assert "--return-tasks" not in text
    line = next(
        line for line in text.splitlines() if line.startswith("taskDisposition=")
    )
    assert json.loads(line.partition("=")[2]) == disposition
    assert ("Disposable tasks were destroyed" in text) is destroyed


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
    first_line = parse_result_line(capsys.readouterr().out)
    assert first_line["target"] == f"{kind}/display7"
    assert any("use --display virtual" in note for note in first_line["notes"])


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
