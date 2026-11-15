import copy
import json

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import ui_client
from androidctl.cli_options import CommandFailure
from androidctl.local_call import BoundDevice, LocalCall
from androidctl.protocol import Result
from ui_test_support import load_wire_contract


def samples():
    return {case["name"]: case for case in load_wire_contract()["textResults"]}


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
    return response, json.loads(response.stdout) if response.stdout.startswith(
        "{"
    ) else None


@pytest.fixture
def bound_device(monkeypatch):
    async def bind(client, deadline):
        client.binding = BoundDevice("device-uuid", "explicit")
        return client.binding

    monkeypatch.setattr(LocalCall, "bind", bind)


@pytest.fixture
def calls(monkeypatch, bound_device):
    captured = []

    async def call(self, command, arguments):
        captured.append((command, copy.deepcopy(arguments)))
        return Result.model_validate(
            copy.deepcopy(samples()["select-matches"]["response"])
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    return captured


@pytest.mark.parametrize(
    "arguments",
    [
        ["select", "e7", "-1", "2"],
        ["select", "e7", "0", str(2**31)],
    ],
)
def test_invalid_text_input_is_rejected_before_connection(tmp_path, calls, arguments):
    response, _ = invoke(tmp_path, arguments)
    assert response.exit_code != 0
    assert calls == []


@pytest.mark.parametrize(
    ("arguments", "message"),
    [
        (["select"], "Missing argument 'REF'."),
        (
            ["select", "e7", "true", "1"],
            "Invalid value for 'start': 'true' is not a valid int range.",
        ),
    ],
)
def test_select_rejects_missing_ref_and_boolean_range_before_rpc(
    tmp_path, calls, arguments, message
):
    response, _ = invoke(tmp_path, arguments)
    assert response.exit_code == 2, response.output
    assert message in response.output
    assert calls == []


def test_ax_select_preserves_reversed_utf16_request(tmp_path, calls):
    response, _ = invoke(tmp_path, ["select", "e7", "6", "2"])
    assert response.exit_code == 0, response.output
    assert calls[0][0] == "select"
    assert calls[0][1]["start"] == 6
    assert calls[0][1]["end"] == 2
    assert calls[0][1]["ref"] == "e7"


@pytest.mark.parametrize(
    ("name", "expected_exit"),
    [
        ("select-matches", 0),
        ("select-unchanged", 3),
        ("select-differs", 1),
    ],
)
def test_select_preserves_selection_facts(
    tmp_path, monkeypatch, bound_device, name, expected_exit
):
    expected = samples()[name]["response"]

    async def call(self, command, arguments):
        return Result.model_validate(copy.deepcopy(expected))

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    arguments = ["select", "e7", "2", "1"]
    response, actual = invoke(tmp_path, arguments)
    assert response.exit_code == expected_exit
    assert actual["result"] == expected["result"]
    for field in (
        "request",
        "selectionAttempted",
        "beforeSelection",
        "afterSelection",
    ):
        assert actual["data"].get(field) == expected["data"].get(field)
