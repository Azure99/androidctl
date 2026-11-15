import copy
import json

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client
from androidctl.cli_options import CommandFailure
from androidctl.local_call import BoundDevice
from androidctl.protocol import Result


def invoke(tmp_path, args, *, as_json=True):
    response = CliRunner().invoke(
        cli.app,
        [
            "--workspace-root",
            str(tmp_path),
            "--device",
            "phone",
            *(["--json"] if as_json else []),
            *args,
        ],
    )
    if isinstance(response.exception, CommandFailure):
        return response, response.exception.result.wire()
    if response.exception and not isinstance(response.exception, SystemExit):
        raise response.exception
    return response, json.loads(
        response.stdout
    ) if as_json and response.stdout.startswith("{") else None


@pytest.fixture
def calls(monkeypatch):
    captured = []

    async def bind(client, deadline):
        client.binding = BoundDevice("device-uuid", "explicit")
        return client.binding

    async def call(self, command, args):
        captured.append((command, copy.deepcopy(args), self.context))
        return Result(
            command=command,
            result="done",
            data={
                "supportedCount": 1,
                "deliveredCount": 1,
                "omittedCount": 0,
                "partial": True,
                "notifications": [
                    {
                        "key": "exact/key",
                        "postTime": 1234,
                        "text": "正文\n\u001b[31m",
                        "partial": True,
                        "omitted": [
                            {"field": "bigText", "length": 200000, "unit": "utf16"}
                        ],
                    }
                ],
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    monkeypatch.setattr(local_call.LocalCall, "bind", bind)
    return captured


@pytest.mark.parametrize(
    ("args", "command", "wire"),
    [
        (
            ["notifications"],
            "notifications",
            {"timeoutMs": 5000, "settleMs": 1500, "screenshot": False},
        ),
        (
            ["notifications", "list", "--timeout", "2s"],
            "notifications.list",
            {"timeoutMs": 2000},
        ),
        (
            ["notifications", "get", "--timeout", "3s", "--", "--json"],
            "notifications.get",
            {"key": "--json", "timeoutMs": 3000},
        ),
        (
            ["notifications", "get", "--", "-1|com.example.app|1|null|10123"],
            "notifications.get",
            {"key": "-1|com.example.app|1|null|10123", "timeoutMs": 5000},
        ),
    ],
)
def test_real_constructor_preserves_arguments_without_capture(
    tmp_path, calls, args, command, wire
):
    response, result = invoke(tmp_path, args)
    assert response.exit_code == 0, response.output
    assert calls[0][:2] == (command, wire)
    assert not (tmp_path / ".androidctl" / "snapshots").exists()


def test_get_help_shows_the_separator_for_a_negative_notification_key():
    response = CliRunner().invoke(
        cli.app, ["notifications", "get", "--help"], terminal_width=160
    )
    assert response.exit_code == 0, response.output
    assert "androidctl notifications get -- '-1|com.example.app|1|null|10123'" in (
        " ".join(response.output.split())
    )


def test_bare_options_are_preserved_and_not_consumed_by_subcommands(tmp_path, calls):
    response, _ = invoke(tmp_path, ["notifications", "--help"], as_json=False)
    for option in (
        "--timeout",
        "--settle",
        "--screenshot",
        "--no-print",
    ):
        assert option in response.stdout
    for option in ("--image-format", "--marks", "--image-out", "--print", "--all"):
        assert option not in response.stdout
    assert calls == []
    _, result = invoke(tmp_path, ["notifications", "--settle", "0", "list"])
    assert result["result"] == "not sent"
    assert calls == []
    response, _ = invoke(
        tmp_path,
        [
            "notifications",
            "--device",
            "group",
            "get",
            "--device",
            "leaf",
            "key",
            "--timeout",
            "1s",
        ],
    )
    assert response.exit_code == 0
    assert calls[0][0] == "notifications.get"
    assert calls[0][2].device == "leaf"


def test_default_notification_rows_show_body_identity_and_omissions(tmp_path, calls):
    response, _ = invoke(tmp_path, ["notifications", "list"], as_json=False)
    assert response.exit_code == 0
    for fact in (
        "exact/key",
        "postTime",
        "正文",
        "bigText",
        "partial=true",
    ):
        assert fact in response.stdout
    assert "\u001b" not in response.stdout
    assert "run snapshot" not in response.stdout
    assert "cleanup=" not in response.stdout


def test_bare_image_request_preserves_options_and_reports_missing_capture(
    tmp_path, calls
):
    args = [
        "notifications",
        "--timeout",
        "2s",
        "--settle",
        "0",
        "--screenshot",
    ]
    response, result = invoke(tmp_path, args)
    assert calls[0][:2] == (
        "notifications",
        {
            "timeoutMs": 2000,
            "settleMs": 0,
            "screenshot": True,
        },
    )
    assert result["data"]["imageError"] == "No capture was published"


@pytest.mark.parametrize(("state", "exit_code"), [("done", 1), ("UNKNOWN", 3)])
def test_nonzero_notification_result_keeps_read_facts(
    tmp_path, calls, monkeypatch, state, exit_code
):
    async def call(self, command, args):
        calls.append(command)
        return Result(
            command=command,
            result=state,
            exit=exit_code,
            reason="Read delivery failed",
            data={
                "notifications": [{"key": "key", "text": "read fact"}],
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response, result = invoke(tmp_path, ["notifications", "list"])
    assert response.exit_code == exit_code
    assert len(calls) == 1
    assert result["result"] == state
    response, _ = invoke(tmp_path, ["notifications", "list"], as_json=False)
    assert "Read delivery failed" in response.stdout
    assert "read fact" in response.stdout
    assert "run snapshot" not in response.stdout
    assert "cleanup=" not in response.stdout
