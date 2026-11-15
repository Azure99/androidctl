import json
import os
import subprocess
import sys

import pytest
from typer.main import get_command
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import ui_client, ui_output
from androidctl.cli_options import CliOptions
from androidctl.output import Output
from androidctl.protocol import Fault
from androidctl.ui_commands import UiCommand
from ui_test_support import parse_result_line


@pytest.mark.parametrize("ref", [None, "e7"])
@pytest.mark.parametrize(
    "text",
    [
        "",
        "line1\nline2😀",
        "A CTRL+A Enter",
        "--json",
        "--device",
        "--",
        "literal 中文 😀",
    ],
)
def test_type_callback_preserves_the_complete_rpc_text_and_omits_invocation_text(
    monkeypatch, tmp_path, ref, text
):
    calls = []

    async def call(self, command, args):
        calls.append((command, args))
        raise Fault("stop", "Stop at RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    argv = ["--json", "-s", "task", "type"]
    if ref:
        argv.append(ref)
    argv.extend(["--", text])
    response = CliRunner().invoke(cli.app, argv)
    assert response.exit_code == 2, response.output
    assert len(calls) == 1
    assert calls[0][0] == "type"
    assert calls[0][1]["value"] == text
    assert calls[0][1].get("ref") == ref
    result = json.loads(response.stdout)
    assert "value" not in result["data"]["requested"]
    context = CliOptions(
        device=None, session="task", as_json=False, workspace_root=tmp_path
    )
    group = get_command(cli.app)
    command = group.commands["type"]
    assert isinstance(command, UiCommand)
    with (
        group.make_context(
            "androidctl", [], resilient_parsing=True, obj=context
        ) as parent,
        command.make_context(
            "type", [*([ref] if ref else []), "--", text], parent=parent
        ) as leaf,
    ):
        request = leaf.invoke(command.callback, **leaf.params)
    prepared = ui_client.prepare_ui(request, context)
    assert prepared.wire_args["value"] == text
    assert "value" not in prepared.invocation["args"]


@pytest.mark.parametrize(
    "argv",
    [
        ["key", "ctrl++a"],
        ["key", "CTRL+ctrl+a"],
        ["key", "a+ctrl"],
        ["key", "ctrl"],
        ["key", "k"],
        ["key", "ctrl+unknown"],
        ["type", "TEXT", "--in", "example.app"],
    ],
)
def test_invalid_key_syntax_fails_in_a_real_cli_process_without_a_connection(argv):
    result = subprocess.run(
        [sys.executable, "-m", "androidctl", "--json", *argv],
        capture_output=True,
        text=True,
        env={**os.environ, "ANDROIDCTL_DAEMON_PORT": "1"},
    )
    assert result.returncode == 2
    assert "connect" not in result.stdout.lower()


@pytest.mark.parametrize(
    "chord",
    [
        "enter",
        "Enter",
        "ENTER",
        "ctrl+a",
        "Ctrl+A",
        "CTRL+A",
        "aLt+SHIFT+left",
        "ctrl+alt+v",
    ],
)
def test_chords_reach_the_same_rpc_with_the_requested_spelling(monkeypatch, chord):
    calls = []

    async def call(self, command, args):
        calls.append((command, args))
        raise Fault("stop", "Stop at RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response = CliRunner().invoke(cli.app, ["--json", "key", chord, "e7"])
    assert response.exit_code == 2
    assert calls[0][1]["key"] == chord
    assert json.loads(response.output)["data"]["requested"]["key"] == chord


def test_bare_uppercase_key_rejects_and_both_suggested_commands_are_accepted(
    monkeypatch,
):
    response = subprocess.run(
        [sys.executable, "-m", "androidctl", "--json", "key", "A"],
        capture_output=True,
        text=True,
        env={**os.environ, "ANDROIDCTL_DAEMON_PORT": "1"},
    )
    assert response.returncode == 2, response.stderr
    result = json.loads(response.stdout)
    assert result["command"] == "key"
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"
    assert result["error"]["argument"] == "key"
    assert "androidctl key a" in result["reason"]
    assert "androidctl key shift+a" in result["reason"]

    calls = []

    async def call(self, command, args):
        calls.append((command, args["key"]))
        raise Fault("stop", "Stop at RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    for chord in ("a", "shift+a"):
        CliRunner().invoke(cli.app, ["key", chord])
    assert calls == [("key", "a"), ("key", "shift+a")]


def test_key_progress_is_readable_in_the_parent_submit_without_mutating_json(capsys):
    from androidctl.protocol import Result

    progress = {
        "plannedEvents": 6,
        "returned": 2,
        "inFlight": {"index": 2},
        "cleanup": [],
        "stop": "pending",
    }
    result = Result(
        command="fill",
        result="UNKNOWN",
        data={
            "focus": {"result": "done", "data": {"sent": False}},
            "fill": {
                "result": "done",
                "data": {"sent": True, "verification": "matches"},
            },
            "submit": {"result": "UNKNOWN", "data": {"sent": True, "keys": progress}},
        },
    )
    before = result.wire()
    ui_output.result_line(result, "fill", Output())
    receipt = parse_result_line(capsys.readouterr().out)
    assert '"inFlight":{"index":2}' in receipt["submit"]
    assert result.wire() == before
