import json

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import ui_client, ui_output, ui_view
from androidctl.cli_options import CliOptions
from androidctl.output import Output
from androidctl.protocol import Fault, Result
from ui_test_support import load_wire_contract, node, parse_result_line


@pytest.mark.parametrize("value", ["0.1", "-1", "12500", "3.4028234663852886e38"])
def test_real_range_callback_preserves_number_and_delivery_options(monkeypatch, value):
    calls = []

    async def call(self, command, args):
        calls.append((command, args))
        raise Fault("testBoundary", "Stop at the existing client boundary")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response = CliRunner().invoke(
        cli.app, ["range", "e1", value, "--screenshot", "--settle", "0ms"]
    )
    assert response.exit_code == 2, response.output
    assert len(calls) == 1
    command, args = calls[0]
    assert command == "range"
    assert args["value"] == float(value)
    assert args["settleMs"] == 0
    assert args["screenshot"] is True
    assert "marks" not in args
    assert ui_client.requested_action(command, args)["value"] == float(value)


@pytest.mark.parametrize(
    "value", [True, "1", None, float("nan"), float("inf"), 1e40, 10**1000]
)
def test_range_request_boundary_rejects_coercion_and_float_overflow(tmp_path, value):
    request = ui_client.UiInvocation(
        "range", {"ref": "e1", "value": value}, ui_client.View()
    )
    with pytest.raises(Fault, match="range value"):
        ui_client.prepare_ui(
            request, CliOptions(None, "task", True, workspace_root=tmp_path)
        )


def test_writable_range_is_a_target_and_projection_preserves_special_values():
    value = node("e1", "text", "Current", clickable=False)
    value["rangeInfo"] = {
        "type": 97,
        "min": "-Infinity",
        "max": "Infinity",
        "current": "NaN",
    }
    value["actions"] = []
    assert not ui_view.is_target(value)
    value["actions"] = [16908349]
    before = ui_view.project({"nodes": [value]})
    assert before[0].attributes["rangeCurrent"] == "NaN"
    assert before[0].attributes["ref"] == "e1"
    after = {**value, "rangeInfo": {**value["rangeInfo"], "current": 0.1}}
    projected = ui_view.project({"nodes": [after]})
    assert projected[0].attributes["rangeCurrent"] == 0.1


@pytest.mark.parametrize(
    ("name", "state"),
    [
        ("range-matches", "done"),
        ("range-differs", "failed"),
        ("range-unobservable", "UNKNOWN"),
    ],
)
def test_shared_range_result_preserves_numeric_and_observation_facts(
    name, state, capsys
):
    sample = next(
        item for item in load_wire_contract()["actionResults"] if item["name"] == name
    )
    result = Result.model_validate(sample["response"])
    result.data["requested"] = ui_client.requested_action(
        "range", sample["request"]["args"]
    )
    assert result.result == state
    assert result.data["beforeRange"]["current"] == "NaN"
    assert result.data["selected"]["action"] == "set-progress"
    assert result.data["selected"]["actionId"] == 16908349
    ui_output.result_line(result, "range", Output())
    lines = capsys.readouterr().out
    receipt = parse_result_line(lines)
    assert "platformValue" in receipt
    assert "beforeRange" in receipt
    assert '"value":' in lines
    encoded = json.loads(json.dumps(ui_client.result_wire(result)))
    if state == "UNKNOWN":
        assert "actualValue" not in encoded["data"]
    else:
        assert type(encoded["data"]["actualValue"]) in (int, float)
