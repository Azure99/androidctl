import asyncio
import base64
import hashlib
import json
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Any, Literal

import pytest
from typer.core import TyperGroup
from typer.main import get_command
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import job_commands, local_call, ui_client
from androidctl.cli_options import CliOptions
from androidctl.output import (
    REASON_CODES,
    HeadingReason,
    Output,
    OverrideReason,
    ReasonChoice,
    ReasonCode,
)
from androidctl.private_files import LifetimeLock, private_directory, write_json
from androidctl.protocol import UI_CHUNK_BYTES, VERSION, Fault, Result, completed
from androidctl.transport import Peer
from connection_test_support import local_server
from ui_test_support import (
    artifact_body,
    artifact_states,
    deliver_and_print,
    observation,
    raw_read_data,
    tree,
)


def command_names(
    group: TyperGroup, prefix: tuple[str, ...] = ()
) -> list[tuple[str, ...]]:
    names: list[tuple[str, ...]] = []
    for name, command in group.commands.items():
        path = (*prefix, name)
        if isinstance(command, TyperGroup):
            if command.invoke_without_command:
                names.append(path)
            names.extend(command_names(command, path))
        else:
            names.append(path)
    return names


def assert_slots(text: str, command: str, state: str) -> None:
    lines = text.splitlines()
    assert lines[0].startswith(f"{command}: {state}")
    slots = [
        line.partition(":")[0]
        for line in lines
        if line.startswith(("sent:", "target:", "screen:", "files:", "next:"))
    ]
    assert slots == ["sent", "target", "screen", "files", "next"]
    assert lines[-1].startswith("end: printedBytes=")


@pytest.mark.parametrize("command", command_names(get_command(cli.app)))
def test_every_command_reports_argument_failure_in_a_real_cli_process(
    tmp_path: Path, command: tuple[str, ...]
) -> None:
    response = subprocess.run(
        [sys.executable, "-m", "androidctl", *command, "--invalid-output-test-option"],
        cwd=tmp_path,
        env={**os.environ, "LOCALAPPDATA": str(tmp_path / "state")},
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=20,
    )
    assert response.returncode == 2, response.stderr
    assert_slots(response.stdout, " ".join(command), "not sent")
    assert "; " in response.stdout.splitlines()[0]
    assert "code=arguments" in response.stdout
    next_slot = next(
        line for line in response.stdout.splitlines() if line.startswith("next: ")
    )
    assert "inspect accepted syntax" in next_slot
    assert "inspect accepted syntax" not in response.stdout.splitlines()[0]
    assert "exit=" not in response.stdout.splitlines()[0]
    assert not (tmp_path / "state").exists()


@pytest.mark.parametrize(
    ("arguments", "sent"),
    [
        (["click", "--invalid-output-test-option"], "false"),
        (["shell", "--invalid-output-test-option"], "false"),
        (["push", "--invalid-output-test-option"], "false"),
        (["pull", "--invalid-output-test-option"], "false"),
        (["clipboard", "set", "--invalid-output-test-option"], "false"),
        (["notifications", "--invalid-output-test-option"], "false"),
        (["snapshot", "--invalid-output-test-option"], "-"),
        (["clipboard", "get", "--invalid-output-test-option"], "-"),
        (["notifications", "list", "--invalid-output-test-option"], "-"),
        (["missing-command"], "-"),
        (["notifications", "missing-command"], "-"),
        (["clipboard", "missing-command"], "-"),
    ],
)
def test_parse_rejection_preserves_known_unsent_actions_without_guessing_commands(
    tmp_path: Path, arguments: list[str], sent: str
) -> None:
    response = subprocess.run(
        [sys.executable, "-m", "androidctl", *arguments],
        cwd=tmp_path,
        env={**os.environ, "LOCALAPPDATA": str(tmp_path / "state")},
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=20,
    )
    assert response.returncode == 2, response.stderr
    lines = response.stdout.splitlines()
    assert "; code=arguments" in lines[0]
    assert lines[1] == "sent: " + sent
    assert lines[5].startswith("next: inspect accepted syntax with:")
    assert not (tmp_path / "state").exists()


UI_ARGUMENTS = [
    ["snapshot"],
    ["find", "Pay"],
    ["locate", "--name", "Pay"],
    ["wait", "--contains", "Pay"],
    ["action", "e15", "--action-id", "16"],
    ["range", "e15", "0.5"],
    ["select", "e15", "0", "1"],
    *[
        [name, "e15"]
        for name in (
            "reveal",
            "click",
            "check",
            "uncheck",
            "focus",
            "long-click",
            "expand",
            "collapse",
            "dismiss",
            "ime",
        )
    ],
    ["key", "enter"],
    ["type", "hello"],
    *[[name] for name in ("back", "home", "recents", "wake")],
    ["open", "example.shop"],
    ["fill", "e15", "hello"],
    ["scroll", "e15", "down"],
    ["scroll-until", "e15", "down", "--max-steps", "1", "--contains", "Pay"],
    ["screenshot"],
    ["timeline", "[[[0,10,10],[100,20,20]]]"],
    ["drag", "10", "10", "20", "20"],
    ["pinch", "10", "10", "30", "30", "20", "20", "40", "40"],
    ["tap", "10", "10"],
    ["swipe", "10", "10", "20", "20"],
    ["clipboard", "get"],
    ["clipboard", "set", "hello"],
    ["clipboard", "clear"],
    ["notifications", "list"],
    ["notifications", "get", "fixture-key"],
    ["notifications"],
]

HOST_ARGUMENTS = [
    ["pair", "fixture.test:18843", "123456", "--name", "fixture"],
    ["devices"],
    ["use"],
    ["status"],
    ["apps"],
    ["session", "open"],
    ["session", "close"],
    ["session", "takeover", "--display", "main"],
    ["device", "select", "fixture"],
    ["device", "forget", "fixture"],
    ["device", "address", "fixture", "fixture.test:18843"],
    ["device", "trust", "fixture", "certificate.pem"],
    ["daemon", "status"],
    ["daemon", "stop"],
    ["shell", "--", "printf fixture"],
    ["push", "source.txt", "/data/local/tmp/fixture.txt"],
    ["pull", "/data/local/tmp/fixture.txt", "destination.txt"],
    ["job", "get", "fixture-job"],
    ["job", "cancel", "fixture-job"],
    ["job", "output", "fixture-job", "--out", "output.txt"],
    ["apk", "--out", "agent.apk"],
    ["skill", "--out", "exported-skill"],
    ["help"],
]


def test_success_examples_cover_every_registered_command() -> None:
    examples = UI_ARGUMENTS + HOST_ARGUMENTS
    names = {
        tuple(arguments[:2])
        if arguments[0]
        in {"session", "device", "daemon", "clipboard", "notifications", "job"}
        else (arguments[0],)
        for arguments in examples
    }
    assert names == set(command_names(get_command(cli.app)))


@pytest.mark.parametrize("arguments", [*UI_ARGUMENTS, *HOST_ARGUMENTS])
async def test_all_commands_render_normal_results_through_real_local_transport(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, arguments: list[str]
) -> None:
    monkeypatch.chdir(tmp_path)
    resources = tmp_path / "resources"
    resources.mkdir()
    (resources / "SKILL.md").write_bytes(b"# Fixture\n")
    (resources / f"androidctl-agent-{VERSION}-release.apk").write_bytes(b"APK fixture")
    (tmp_path / "certificate.pem").write_text("certificate fixture", encoding="ascii")
    (tmp_path / "source.txt").write_text("transfer fixture", encoding="utf-8")
    monkeypatch.setattr(cli, "files", lambda _: resources)

    async def dispatch(
        method: str, parameters: dict[str, Any], deadline: float
    ) -> dict[str, Any]:
        command = parameters["command"] if method == "call" else method
        args = parameters.get("args", {})
        if command == "daemon.stop":
            raise Fault("daemonStopped", "stopped")
        if command == "ui.read":
            if args["kind"] == "image":
                return completed(
                    command,
                    {
                        **raw_read_data(b"PNG fixture", "fixture:slots"),
                        "image": {
                            "id": "image:slots",
                            "width": 1,
                            "height": 1,
                            "format": "png",
                            "mimeType": "image/png",
                            "sourceWidth": 1,
                            "sourceHeight": 1,
                            "mappingKnown": False,
                        },
                    },
                ).wire()
            body = json.dumps(artifact_body(args["kind"], tree())).encode("utf-8")
            return completed(command, raw_read_data(body, "fixture:slots")).wire()
        return completed(
            command,
            {
                "devices": [],
                "context": {},
                "apps": [],
                "device": "fixture",
                "worker": "ready",
                "session": {"ui": 0, "shell": 0, "file": 0},
                "capture": "fixture:slots",
                "dispatchStarted": True,
                "artifacts": artifact_states(image=command == "screenshot"),
                "job": "fixture-job",
                "output": {
                    "state": "available",
                    "streams": [
                        {
                            "stream": stream,
                            "size": 0,
                            "sha256": hashlib.sha256(b"").hexdigest(),
                        }
                        for stream in ("stdout", "stderr")
                    ],
                },
            },
        ).wire()

    async with local_server(tmp_path / "identity", dispatch) as (material, _):

        async def connect(*, deadline: float, start: bool = True) -> Peer:
            return await Peer.open(material, deadline=deadline, source="local")

        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke, cli.app, ["--workspace-root", str(tmp_path), *arguments]
        )
    command = arguments[0]
    if arguments[0] in {"session", "device", "daemon", "job"}:
        command = " ".join(arguments[:2])
    elif arguments[0] in {"clipboard", "notifications"}:
        command = ".".join(arguments[:2])
    assert response.exit_code == 0, response.output
    assert_slots(response.stdout, command, "done")
    if arguments[:2] == ["job", "output"]:
        assert 'files: path="output.txt"' in response.stdout
        assert response.stdout.count("path=") == 1
        assert (tmp_path / "output.txt").read_bytes() == b""


@pytest.mark.parametrize(
    ("state", "exit_code"), [("done", 0), ("done", 3), ("failed", 1), ("failed", 3)]
)
def test_nondefault_exit_is_shown_once_and_failure_reason_stays_on_first_line(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, state: str, exit_code: int
) -> None:
    async def call(
        client: local_call.LocalCall,
        command: str,
        args: dict[str, Any],
        *,
        deadline: float,
    ) -> Result:
        return Result(
            command=command, result=state, reason="Controlled failure", exit=exit_code
        )

    monkeypatch.setattr(local_call.LocalCall, "call", call)
    response = CliRunner().invoke(
        cli.app, ["--workspace-root", str(tmp_path), "session", "close"]
    )
    assert response.exit_code == exit_code
    assert_slots(response.stdout, "session close", state)
    first_line = response.stdout.splitlines()[0]
    assert ("exit=" in first_line) is (exit_code != (0 if state == "done" else 1))
    assert ("Controlled failure" in first_line) is (state != "done" or exit_code != 0)


def test_truncated_unicode_observation_footer_counts_printed_body_and_actual_file(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = tree()
    sample["nodes"][0]["view"]["name"] = "完整内容😀" * 10000
    result = completed("snapshot", {"capture": "fixture:large"})
    execution = deliver_and_print(
        result,
        observation(sample),
        command="snapshot",
        context=CliOptions(None, "fixture", False, workspace_root=tmp_path),
        deadline=time.monotonic() + 5,
    )
    text = capsys.readouterr().out
    assert_slots(text, "snapshot", "done")
    body_and_footer = text.split("next: ", 1)[1].split("\n", 1)[1]
    printed_body, footer = body_and_footer.rsplit("end: ", 1)
    fields = dict(part.split("=", 1) for part in footer.strip().split("; "))
    full_file = Path(json.loads(fields["path"]))
    assert int(fields["printedBytes"]) == len(printed_body.encode("utf-8"))
    assert int(fields["printedBytes"]) <= ui_client.DEFAULT_BODY_BYTES
    assert int(fields["fullBytes"]) == len(full_file.read_bytes())
    assert "snapshotPath=" + fields["path"] in text.splitlines()[4]
    assert full_file.read_text(encoding="utf-8") == execution.body
    assert len(full_file.read_bytes()) > ui_client.DEFAULT_BODY_BYTES
    assert execution.summary is not None
    assert "Observation exceeds 65536 UTF-8 bytes" in printed_body
    assert fields["fullObservationPrinted"] == "false"


@pytest.mark.parametrize("large", [False, True])
async def test_real_cli_binary_capture_confirms_utf8_body_bytes_and_lf(
    tmp_path: Path, isolated_state: Path, large: bool
) -> None:
    sample = tree()
    repeats = 10000 if large else 1
    sample["nodes"][0]["view"]["name"] = (
        "完整内容😀" * repeats + " data:text/plain;base64,aGVsbG8="
    )

    async def dispatch(
        method: str, parameters: dict[str, Any], deadline: float
    ) -> dict[str, Any]:
        assert method == "call"
        command = parameters["command"]
        if command == "ui.read":
            args = parameters["args"]
            content = json.dumps(artifact_body(args["kind"], sample)).encode("utf-8")
            block = raw_read_data(content, "fixture:binary")
            offset = args["offset"]
            block["offset"] = offset
            block["bytes"] = base64.b64encode(
                content[offset : offset + UI_CHUNK_BYTES]
            ).decode("ascii")
            return completed(command, block).wire()
        assert command == "snapshot"
        return completed(
            command,
            {
                "capture": "fixture:binary",
                "artifacts": artifact_states(),
            },
        ).wire()

    private_directory(isolated_state)
    lock = LifetimeLock(isolated_state / "daemon.lock")
    assert lock.acquire()
    try:
        async with local_server(tmp_path / "identity", dispatch) as (material, _):
            write_json(isolated_state / "daemon.json", {**material, "version": VERSION})
            response = await asyncio.to_thread(
                subprocess.run,
                [sys.executable, "-m", "androidctl", "snapshot"],
                cwd=tmp_path,
                capture_output=True,
                timeout=20,
            )
    finally:
        lock.close()
    assert response.returncode == 0, response.stderr
    assert b"\r\n" not in response.stdout
    _, next_and_body = response.stdout.split(b"\nnext: ", maxsplit=1)
    _, body_and_footer = next_and_body.split(b"\n", maxsplit=1)
    body, footer = body_and_footer.rsplit(b"end: ", maxsplit=1)
    observation_start = body.index(b'androidctl capture="fixture:binary"\n')
    assert body[:observation_start] == b"deviceSource=default\n"
    printed_observation = body[observation_start:]
    fields = dict(
        part.split("=", 1) for part in footer.decode("utf-8").strip().split("; ")
    )
    assert int(fields["printedBytes"]) == len(printed_observation)
    assert fields["fullObservationPrinted"] == "false"
    full_file = tmp_path / json.loads(fields["path"])
    assert int(fields["fullBytes"]) == len(full_file.read_bytes())
    assert (len(full_file.read_bytes()) > ui_client.DEFAULT_BODY_BYTES) is large
    if not large:
        assert b"aGVsbG8=" not in body
        assert b"aGVsbG8=" in full_file.read_bytes()
    assert_slots(response.stdout.decode("utf-8"), "snapshot", "done")


@pytest.mark.parametrize("explicit_print", [False, True])
def test_dispatched_actions_hide_the_before_action_tree_by_default(
    tmp_path: Path, capsys: pytest.CaptureFixture[str], explicit_print: bool
) -> None:
    result = completed(
        "click",
        {
            "capture": "fixture:old",
            "dispatchStarted": True,
            "snapshotBeforeAction": True,
            "snapshotCached": True,
        },
    )
    deliver_and_print(
        result,
        observation(tree()),
        command="click",
        view=ui_client.View(print_body=True if explicit_print else None),
        context=CliOptions(None, "fixture", False, workspace_root=tmp_path),
    )
    text = capsys.readouterr().out
    assert_slots(text, "click", "done")
    assert "screen: cached; timing=before-action\n" in text
    assert ("Pay & finish" in text) is explicit_print
    footer = text.splitlines()[-1]
    assert f"fullObservationPrinted={str(explicit_print).lower()}" in footer
    if not explicit_print:
        assert "printedBytes=0;" in footer
    assert "Pay & finish" in Path(result.data["snapshotPath"]).read_text(
        encoding="utf-8"
    )


def test_refused_fill_does_not_advertise_an_undelivered_cached_page(
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = Result(
        command="fill",
        result="not sent",
        data={
            "snapshotCached": True,
            "snapshotBeforeAction": True,
            "dispatchStarted": False,
        },
    )
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=None, observed=False),
        output=Output(),
        command="fill",
        as_json=False,
    )
    text = capsys.readouterr().out
    assert "screen: -\nfiles: -\n" in text
    assert "end: printedBytes=0; fullObservationPrinted=false" in text
    assert result.data["snapshotCached"] is True
    assert result.data["snapshotBeforeAction"] is True


@pytest.mark.parametrize("command", ["open", "screenshot", "snapshot"])
@pytest.mark.parametrize("print_body", [None, False])
def test_observation_footer_excludes_supplementary_result_facts(
    tmp_path: Path,
    capsys: pytest.CaptureFixture[str],
    command: str,
    print_body: bool | None,
) -> None:
    body = 'androidctl capture="fixture:footer"\nscreen title="完整观察😀"\n'
    snapshot = tmp_path / "observation.txt"
    snapshot.write_text(body, encoding="utf-8", newline="\n")
    data: dict[str, Any] = {"snapshotPath": str(snapshot)}
    if command == "open":
        supplementary_fact = (
            "The target package is visible; App outcome is not verified"
        )
        result = completed(
            command,
            data,
            reason=supplementary_fact,
        )
    elif command == "screenshot":
        supplementary_fact = "imageSize=100 x 200 px"
        data.update(
            imagePath=str(tmp_path / "screen.png"),
            image={
                "width": 100,
                "height": 200,
                "mimeType": "image/png",
                "sourceWidth": 100,
                "sourceHeight": 200,
                "mappingKnown": False,
            },
        )
        result = completed(command, data)
    else:
        supplementary_fact = 'snapshotProblem={"code":"scopeMismatch"'
        problem = {"code": "scopeMismatch", "message": "Requested window is absent"}
        data["snapshotProblem"] = problem
        result = Result(
            command=command,
            result="not sent",
            reason=problem["message"],
            error=problem,
            data=data,
        )
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=body, observed=True),
        output=Output(),
        command=command,
        as_json=False,
        print_body=print_body,
    )
    text = capsys.readouterr().out
    footer = text.splitlines()[-1].removeprefix("end: ")
    fields = dict(part.split("=", 1) for part in footer.split("; "))
    expected_printed_bytes = 0 if print_body is False else len(body.encode("utf-8"))
    assert int(fields["printedBytes"]) == expected_printed_bytes
    assert int(fields["fullBytes"]) == len(snapshot.read_bytes())
    assert fields["fullObservationPrinted"] == str(print_body is not False).lower()
    if command == "snapshot" and print_body is not False:
        assert fields["readSucceeded"] == "false"
    else:
        assert "readSucceeded" not in fields
    assert supplementary_fact in text
    assert (body in text) is (print_body is not False)


def test_omitted_inline_data_can_leave_observation_byte_counts_equal(
    capsys: pytest.CaptureFixture[str],
) -> None:
    body = "text data:text/plain,ninebytes\n"
    result = completed("snapshot")
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=body, observed=True),
        output=Output(),
        command="snapshot",
        as_json=False,
    )
    text = capsys.readouterr().out
    assert "text data:text/plain,[omitted]\n" in text
    size = len(body.encode("utf-8"))
    assert text.splitlines()[-1] == (
        f"end: printedBytes={size}; fullBytes={size}; fullObservationPrinted=false"
    )


def test_failed_read_without_a_body_reports_no_complete_observation(
    capsys: pytest.CaptureFixture[str],
) -> None:
    problem = {"code": "scopeMismatch", "message": "Requested window is absent"}
    result = Result(
        command="snapshot",
        result="not sent",
        error=problem,
        data={"snapshotProblem": problem},
    )
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=None, observed=False),
        output=Output(),
        command="snapshot",
        as_json=False,
    )
    lines = capsys.readouterr().out.splitlines()
    assert any(line.startswith("snapshotProblem=") for line in lines)
    assert lines[-1] == "end: printedBytes=0; fullObservationPrinted=false"


@pytest.mark.parametrize("scheme", ["data", "DATA"])
def test_inline_data_is_omitted_only_from_human_output(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, scheme: str
) -> None:
    uri = scheme + ":text/plain;base64,aGVsbG8="

    async def call(
        client: ui_client.UiClient, command: str, args: dict[str, Any]
    ) -> Result:
        return completed(command, {"clipboard": {"items": [{"uri": uri}]}})

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    runner = CliRunner()
    arguments = ["--workspace-root", str(tmp_path), "clipboard", "get"]
    text = runner.invoke(cli.app, arguments)
    assert text.exit_code == 0, text.output
    assert scheme + ":text/plain;base64,[omitted]" in text.stdout
    assert "aGVsbG8=" not in text.stdout
    wire = runner.invoke(cli.app, [*arguments, "--json"])
    assert json.loads(wire.stdout)["data"]["clipboard"]["items"][0]["uri"] == uri


@pytest.mark.parametrize(
    "code", ["scopeUnknown", "windowsUnavailable", "taskNotBorrowable"]
)
@pytest.mark.parametrize("state", ["not sent", "failed", "UNKNOWN"])
def test_user_action_errors_stop_without_suggesting_another_observation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    code: str,
    state: str,
) -> None:
    calls: list[str] = []

    async def call(
        client: ui_client.UiClient, command: str, args: dict[str, Any]
    ) -> Result:
        calls.append(command)
        return Result(
            command=command,
            result=state,
            reason="Required task window is unavailable",
            error={"code": code, "message": "Required task window is unavailable"},
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    arguments = ["snapshot"]
    if code == "taskNotBorrowable":
        arguments = ["open", "fixture.app"]
    response = CliRunner().invoke(
        cli.app, ["--workspace-root", str(tmp_path), *arguments]
    )
    assert calls == [arguments[0]]
    assert_slots(response.stdout, arguments[0], state)
    next_slot = next(
        line for line in response.stdout.splitlines() if line.startswith("next: ")
    )
    assert "Stop and tell the user." in next_slot
    assert "query again" not in next_slot
    assert "run snapshot" not in next_slot


@pytest.mark.parametrize(
    "command", ["snapshot", "screenshot", "clipboard.get", "notifications.list"]
)
def test_missing_tree_guidance_is_independent_of_observation_byte_counts(
    command: str,
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = Result(
        command=command,
        result="UNKNOWN",
        error={"code": "timeout", "message": "Reply unavailable", "stage": "read"},
    )
    ui_client.print_delivery(
        ui_client.UiExecution(result, body=None, observed=False),
        output=Output(),
        command=command,
        as_json=False,
    )
    text = capsys.readouterr().out
    next_line = next(line for line in text.splitlines() if line.startswith("next: "))
    if command == "snapshot":
        assert "run snapshot" in next_line
    else:
        assert "run snapshot" not in next_line
    _, _, after_slots = text.partition(next_line + "\n")
    body, _, footer = after_slots.rpartition("end: ")
    assert "stage=read" in body
    if command in {"snapshot", "screenshot"}:
        assert footer == "printedBytes=0; fullObservationPrinted=false\n"
    else:
        assert footer == f"printedBytes={len(body.encode('utf-8'))}\n"


@pytest.mark.parametrize("departed_task_ids", [[], [10]])
def test_empty_work_display_keeps_departure_guidance_before_opening_an_app(
    capsys: pytest.CaptureFixture[str], departed_task_ids: list[int]
) -> None:
    message = "No app is open on the work display."
    problem = {"code": "workDisplayEmpty", "message": message}
    result = Result(
        command="snapshot",
        result="not sent",
        reason=message,
        error=problem,
        data={
            "snapshotProblem": problem,
            "snapshotError": message,
            "taskMovement": {"leftTaskIds": departed_task_ids},
        },
    )
    original = result.wire()
    ui_client.print_delivery(
        ui_client.UiExecution(
            result,
            body=f'artifact kind="tree" deliveryError="{message}"\n',
            observed=True,
        ),
        output=Output(),
        command="snapshot",
        as_json=False,
    )
    text = capsys.readouterr().out
    assert text.startswith(f"snapshot: not sent; {message}; code=workDisplayEmpty\n")
    next_slot = next(line for line in text.splitlines() if line.startswith("next: "))
    if departed_task_ids:
        assert "Stop operating on it" in next_slot
        assert "Do not reopen it automatically" in next_slot
        assert "Open an app first" not in text
    else:
        assert next_slot == "next: Open an app first."
        assert text.count("Open an app first") == 1
    assert "Stop and tell the user." not in text
    assert "run snapshot" not in text
    assert "query again" not in text
    assert result.wire() == original


def test_requested_scope_mismatch_can_be_corrected_without_dropping_the_scope(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    async def call(
        client: ui_client.UiClient, command: str, args: dict[str, Any]
    ) -> Result:
        assert args["scope"] == {"package": "missing.app"}
        return Result(
            command=command,
            result="not sent",
            reason="Requested package has no window",
            error={
                "code": "scopeMismatch",
                "message": "Requested package has no window",
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response = CliRunner().invoke(
        cli.app,
        [
            "--workspace-root",
            str(tmp_path),
            "snapshot",
            "--in",
            "missing.app",
        ],
    )
    assert response.exit_code == 2, response.output
    next_slot = next(
        line for line in response.stdout.splitlines() if line.startswith("next: ")
    )
    assert "Adjust the requested window or package." in next_slot
    assert "Stop and tell the user" not in next_slot
    assert "run snapshot" not in next_slot


@pytest.mark.parametrize(
    "entry",
    [entry for entry in REASON_CODES if entry.category == "user"],
    ids=lambda entry: entry.code,
)
@pytest.mark.parametrize("renderer", ["summary", "ui"])
def test_registered_user_failures_replace_recovery_with_stop_instructions(
    entry: ReasonCode, renderer: str, capsys: pytest.CaptureFixture[str]
) -> None:
    result = Result(
        command="snapshot",
        result="UNKNOWN",
        reason="A user decision is required",
        error={"code": entry.code, "message": "A user decision is required"},
        data={"effect": {"focusedInput": {"ref": "e12", "action": "ime"}}},
    )
    if renderer == "summary":
        cli.render_summary(result, Output())
    else:
        ui_client.ui_output.result_line(result, "snapshot", Output(), observed=False)
    lines = capsys.readouterr().out.splitlines()
    assert lines[0].endswith("code=" + entry.code)
    next_slot = next(line for line in lines if line.startswith("next: "))
    if entry.code == "sessionReleased":
        assert next_slot.startswith("next: The user released this session.")
        assert "run snapshot" not in next_slot
        assert "query again" not in next_slot
        assert "ime e12" not in next_slot
    else:
        assert next_slot == "next: Stop and tell the user."


def test_successful_receipt_does_not_stop_for_user_codes_in_its_data(
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = completed(
        "session close",
        {
            "previousSession": "task",
            "uiCleanup": {
                "code": "scopeUnknown",
                "message": "Recorded earlier failure",
            },
        },
        reason="Session ended; UI cleanup confirmed",
    )
    cli.render_summary(result, Output())
    lines = capsys.readouterr().out.splitlines()
    assert lines[5] == "next: -"
    assert "UI cleanup confirmed" in lines[6:]
    assert "Session ended" not in "\n".join(lines)


@pytest.mark.parametrize("previous_session", [None, "task"])
def test_successful_close_confirms_cleanup_even_without_an_active_session(
    previous_session: str | None, capsys: pytest.CaptureFixture[str]
) -> None:
    result = completed(
        "session close",
        {"previousSession": previous_session},
        reason="Session ended; UI cleanup confirmed",
    )
    output = Output()
    cli.render_summary(result, output)
    output.finish(result, printed_bytes=output.body_printed_bytes)
    lines = capsys.readouterr().out.splitlines()
    assert lines[6] == "UI cleanup confirmed"
    assert lines[-1] == "end: printedBytes=21"


@pytest.mark.parametrize(
    "result",
    [
        Result(command="session close", result="done", reason="A local summary"),
        Result(
            command="session close",
            result="done",
            data={"previousSession": "task"},
            exit=3,
            reason="UI cleanup execution has not finished",
        ),
        Result(
            command="session close",
            result="done",
            data={
                "previousSession": "task",
                "cleanupError": {"code": "uiCleanup", "message": "Pending"},
            },
            exit=3,
            reason="UI cleanup unconfirmed",
        ),
        Result(
            command="session close",
            result="done",
            data={"previousSession": "task"},
            exit=3,
            error={"code": "timeout", "message": "Deadline"},
            reason="Session ended; UI cleanup confirmed; Deadline",
        ),
    ],
)
def test_close_preserves_real_reasons_when_cleanup_cannot_be_inferred(
    result: Result, capsys: pytest.CaptureFixture[str]
) -> None:
    cli.render_summary(result, Output())
    text = capsys.readouterr().out
    assert result.reason in text
    assert "\nUI cleanup confirmed\n" not in text


@pytest.mark.parametrize(
    ("reason", "expected"),
    [
        (ReasonChoice.USE_RESULT, "Original reason"),
        (ReasonChoice.OMIT, None),
        (OverrideReason("Chosen reason"), "Chosen reason"),
    ],
)
def test_heading_reason_selection_is_explicit(
    reason: HeadingReason, expected: str | None, capsys: pytest.CaptureFixture[str]
) -> None:
    result = Result(
        command="snapshot",
        result="failed",
        reason="Original reason",
        error={"code": "timeout", "message": "Error fallback"},
    )
    output = Output()
    output.heading(result, reason=reason)
    output.finish(result, printed_bytes=output.body_printed_bytes)
    lines = capsys.readouterr().out.splitlines()
    assert (
        lines[0]
        == "snapshot: failed" + ("; " + expected if expected else "") + "; code=timeout"
    )
    assert lines[1:6] == ["sent: -", "target: -", "screen: -", "files: -", "next: -"]
    assert lines[-1] == "end: printedBytes=0"


def test_scope_mismatch_keeps_snapshot_problem_in_the_body(
    capsys: pytest.CaptureFixture[str],
) -> None:
    problem = {"code": "scopeMismatch", "message": "Requested package has no window"}
    result = Result(
        command="snapshot",
        result="not sent",
        reason=problem["message"],
        error=problem,
        data={"snapshotProblem": problem},
    )
    ui_client.ui_output.result_line(result, "snapshot", Output(), observed=False)
    lines = capsys.readouterr().out.splitlines()
    assert lines[0].endswith("code=scopeMismatch")
    assert lines[5] == "next: Adjust the requested window or package."
    assert lines[6].startswith('snapshotProblem={"code":"scopeMismatch"')
    assert "scopeUnknown" not in "\n".join(lines)


@pytest.mark.parametrize(
    ("command", "state", "data", "expected"),
    [
        ("snapshot", "done", {}, "-"),
        ("click", "UNKNOWN", {}, "unknown"),
        ("click", "not sent", {}, "false"),
        ("click", "done", {"dispatchStarted": True}, "true"),
        ("click", "done", {"dispatchStarted": False}, "false"),
    ],
)
def test_sent_status_distinguishes_evidence_and_read_commands(
    command: str,
    state: Literal["done", "UNKNOWN", "not sent"],
    data: dict[str, bool],
    expected: str,
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = Result(command=command, result=state, data=data)
    ui_client.ui_output.result_line(result, command, Output())
    sent_line = capsys.readouterr().out.splitlines()[1]
    assert sent_line.split(";", 1)[0] == "sent: " + expected
    assert "unspecified" not in sent_line


@pytest.mark.parametrize(
    ("target_data", "expected_target"),
    [
        ({"requested": {"target": {"ref": "e7"}}}, "requestedRef=e7"),
        (
            {
                "requested": {"target": {"ref": "e7"}},
                "resolved": {"method": "original", "target": {"ref": "e7"}},
            },
            "ref=e7",
        ),
        (
            {"resolved": {"method": "selector", "target": {"ref": "e8"}}},
            "ref=e8",
        ),
        (
            {
                "resolved": {"method": "original", "target": {"ref": "e7"}},
                "selected": {"target": {"ref": "e9"}},
            },
            "ref=e9",
        ),
    ],
)
def test_action_ref_identity_is_in_target_instead_of_dispatch(
    target_data: dict[str, Any],
    expected_target: str,
    capsys: pytest.CaptureFixture[str],
) -> None:
    result = completed("click", {"dispatchStarted": True, **target_data})
    original = result.wire()
    ui_client.ui_output.result_line(result, "click", Output())
    lines = capsys.readouterr().out.splitlines()
    assert lines[1] == "sent: true"
    assert lines[2] == "target: " + expected_target
    assert result.wire() == original


@pytest.mark.parametrize("command", ["notifications.list", "notifications.get"])
def test_notification_counts_and_omissions_are_result_body_facts(
    command: str, capsys: pytest.CaptureFixture[str]
) -> None:
    result = completed(
        command,
        {
            "supportedCount": 2,
            "deliveredCount": 1,
            "omittedCount": 1,
            "partial": True,
            "notifications": [{"key": "fixture-key", "package": "fixture.app"}],
        },
    )
    original = result.wire()
    output = Output()
    ui_client.ui_output.result_line(result, command, output)
    output.finish(result, printed_bytes=output.body_printed_bytes)
    text = capsys.readouterr().out
    lines = text.splitlines()
    assert lines[1] == "sent: -"
    assert lines[3] == "screen: -"
    assert lines[6:-1] == [
        "supportedCount=2",
        "deliveredCount=1",
        "omittedCount=1",
        "partial=true",
        'notification={"key":"fixture-key","package":"fixture.app"}',
    ]
    assert "fullObservationPrinted" not in lines[-1]
    assert result.wire() == original


@pytest.mark.parametrize(
    ("command", "state", "data", "expected"),
    [
        ("shell", "done", {"job": "remote-job"}, "true"),
        ("shell", "UNKNOWN", {}, "unknown"),
        ("push", "UNKNOWN", {"job": "tlocal-job"}, "unknown"),
        ("push", "done", {"job": "tlocal-job", "deviceJob": "remote-job"}, "true"),
        ("shell", "not sent", {}, "false"),
        ("job get", "done", {"job": "remote-job"}, "-"),
    ],
)
def test_job_dispatch_uses_remote_evidence_and_distinguishes_queries(
    command: str,
    state: Literal["done", "UNKNOWN", "not sent"],
    data: dict[str, str],
    expected: str,
) -> None:
    result = Result(command=command, result=state, data=data)
    assert job_commands.job_dispatch_state(result).value == expected


def test_image_properties_are_in_the_body_and_files_contains_only_paths(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.chdir(tmp_path)
    path = tmp_path / "screen.png"
    path.write_bytes(b"image fixture")
    result = completed(
        "screenshot",
        {
            "imagePath": str(path),
            "image": {
                "width": 100,
                "height": 200,
                "mimeType": "image/png",
                "sourceWidth": 100,
                "sourceHeight": 200,
                "mappingKnown": False,
            },
        },
    )
    ui_client.ui_output.result_line(result, "screenshot", Output())
    lines = capsys.readouterr().out.splitlines()
    assert lines[4] == 'files: imagePath="screen.png"'
    assert lines[5] == "next: -"
    assert "imageSize=100 x 200 px" in lines[6:]
    assert "imageMime=image/png" in lines[6:]
