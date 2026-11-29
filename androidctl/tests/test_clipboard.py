import copy
import json
import time

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client
from androidctl.cli_options import CliOptions, CommandFailure
from androidctl.protocol import Result
from connection_test_support import connections
from ui_test_support import parse_result_line


def invoke(tmp_path, arguments, *, as_json=True):
    response = CliRunner().invoke(
        cli.app,
        [
            "--workspace-root",
            str(tmp_path),
            "--device",
            "phone",
            *(["--json"] if as_json else []),
            *arguments,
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

    async def call(self, command, args):
        captured.append((command, copy.deepcopy(args)))
        return Result(
            command=command,
            result="done",
            data={"read": {"returnedClip": False, "emptyBasis": {"accepted": True}}},
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    return captured


@pytest.mark.parametrize(
    ("arguments", "command", "args"),
    [
        (["clipboard", "get", "--timeout", "2s"], "clipboard.get", {"timeoutMs": 2000}),
        (
            ["clipboard", "set", "--", "--json\n正文😀"],
            "clipboard.set",
            {"value": "--json\n正文😀", "timeoutMs": 5000},
        ),
        (["clipboard", "clear"], "clipboard.clear", {"timeoutMs": 5000}),
    ],
)
def test_leaf_constructor_preserves_arguments_without_capture(
    tmp_path, calls, arguments, command, args
):
    response, result = invoke(tmp_path, arguments)
    assert response.exit_code == 0, response.output
    assert calls[0] == (command, args)
    assert not (tmp_path / ".androidctl" / "snapshots").exists()
    if command == "clipboard.set":
        assert result["data"]["requested"]["textLength"] == 11
        assert "value" not in result["data"]["requested"]


def test_unknown_clear_displays_call_and_empty_basis(tmp_path, monkeypatch):
    captured = []

    async def call(self, command, args):
        captured.append(command)
        return Result(
            command=command,
            result="UNKNOWN",
            data={
                "write": {"attempted": True, "callReturned": True},
                "readback": {
                    "returnedClip": False,
                    "verification": "unobservable",
                    "emptyBasis": {"accepted": False},
                },
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response, result = invoke(tmp_path, ["clipboard", "clear"])
    assert response.exit_code == 3
    assert captured == ["clipboard.clear"]
    assert result["result"] == "UNKNOWN"
    response, _ = invoke(tmp_path, ["clipboard", "clear"], as_json=False)
    receipt = parse_result_line(response.stdout, include_details=True)
    assert receipt["write"]["callReturned"] is True
    assert receipt["readback"]["verification"] == "unobservable"
    assert "emptyBasis" in receipt["readback"]
    assert "snapshot" not in response.stdout


def test_get_default_displays_structure_omissions_and_safe_text(tmp_path, monkeypatch):
    async def call(self, command, args):
        return Result(
            command=command,
            result="failed",
            data={
                "read": {"returnedClip": True},
                "clipboard": {
                    "label": "label\u202e",
                    "mimeTypes": ["text/html", "text/plain"],
                    "itemCount": 2,
                    "items": [{"text": "正文\n", "htmlText": "<b>正文</b>"}],
                    "complete": False,
                    "omissions": [{"field": "items", "from": 1, "count": 1}],
                },
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response, _ = invoke(tmp_path, ["clipboard", "get"], as_json=False)
    receipt = parse_result_line(response.stdout, include_details=True)
    assert receipt["clipboard"] == "content"
    assert "structure is incomplete" in receipt["clipboardReason"]
    for text in (
        "itemCount",
        "text/html",
        "<b>正文</b>",
        "omissions",
        "\\u202e",
    ):
        assert text in response.stdout
    assert "\u202e" not in response.stdout
    assert "read" not in receipt
    assert "snapshot" not in response.stdout


@pytest.mark.parametrize(
    ("state", "read", "reason", "expected_reason"),
    [
        (
            "failed",
            {"returnedClip": None, "error": {"message": "Read failed"}},
            None,
            "Read failed",
        ),
        (
            "UNKNOWN",
            {
                "returnedClip": False,
                "emptyBasis": {
                    "accepted": False,
                    "error": {"message": "Admission failed"},
                },
            },
            "Null clipboard state has no current empty-state admission",
            "Admission failed",
        ),
        (
            "UNKNOWN",
            {"attempted": True, "callReturned": False, "returnedClip": None},
            "Read is still pending",
            "Read is still pending",
        ),
        ("not sent", {}, "Current user is unsupported", "Current user is unsupported"),
    ],
)
def test_get_unavailable_keeps_its_reason_without_sampling_objects(
    tmp_path, monkeypatch, state, read, reason, expected_reason
):
    async def call(self, command, args):
        return Result(command=command, result=state, reason=reason, data={"read": read})

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response, _ = invoke(tmp_path, ["clipboard", "get"], as_json=False)
    receipt = parse_result_line(response.stdout, include_details=True)
    assert receipt["clipboard"] == "unavailable"
    assert receipt["clipboardReason"] == expected_reason
    assert "read" not in receipt
    assert "emptyBasis" not in response.stdout


@pytest.mark.parametrize("oversize", [False, True])
def test_set_uses_actual_complete_request_budget(tmp_path, monkeypatch, oversize):
    import asyncio

    value = "\0/" * 20000 if oversize else "正文😀"

    async def run():
        received = []

        async def dispatch(command, args):
            received.append((command, args["value"]))
            return Result(command=command, result="done").wire()

        async with connections(tmp_path, dispatch) as (_, _, connect_local):
            monkeypatch.setattr(local_call, "connect_local", connect_local)
            client = ui_client.UiClient(
                CliOptions("phone", "task", False, tmp_path), time.monotonic() + 5
            )
            try:
                result = await client.request(
                    "clipboard.set", {"value": value, "timeoutMs": 5000}
                )
                assert result.result == ("not sent" if oversize else "done")
                assert received == ([] if oversize else [("clipboard.set", value)])
            finally:
                await client.close()

    asyncio.run(run())
