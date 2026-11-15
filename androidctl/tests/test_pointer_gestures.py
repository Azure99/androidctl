import json

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import ui_client
from androidctl.cli_options import CliOptions
from androidctl.protocol import Fault


@pytest.mark.parametrize(
    ("arguments", "command", "tracks"),
    [
        (
            ["timeline", "[[[0,1.5,2],[80,3,4]]]"],
            "timeline",
            [[[0, 1.5, 2], [80, 3, 4]]],
        ),
        (
            ["drag", "1", "2", "3", "4"],
            "drag",
            [[[0, 1, 2], [700, 1, 2], [1100, 3, 4]]],
        ),
        (
            ["pinch", "1", "2", "3", "4", "5", "6", "7", "8"],
            "pinch",
            [[[0, 1, 2], [400, 5, 6]], [[0, 3, 4], [400, 7, 8]]],
        ),
    ],
)
def test_real_callbacks_preserve_keyframes_and_default_screenshot(
    monkeypatch, arguments, command, tracks
):
    calls = []

    async def call(self, method, args):
        calls.append((method, args))
        raise Fault("testBoundary", "Stop before transport")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response = CliRunner().invoke(
        cli.app,
        [
            "--json",
            *arguments,
            "--image",
            "i7",
            "--screenshot",
        ],
    )
    assert response.exit_code == 2, response.output
    method, args = calls.pop()
    assert method == command
    assert args["pointers"] == tracks
    assert "expect" not in args
    assert json.loads(response.output)["data"]["requested"] == {
        "target": None,
        "action": command,
    }
    assert args["image"] == "i7"
    assert args["screenshot"] is True
    assert "marks" not in args
    assert "imageFormat" not in args


@pytest.mark.parametrize(
    "tracks",
    [
        [],
        [[[0, 1, 2]]],
        [[[0, 1, 2], [0, 3, 4]]],
        [[[0, 1, 2], [1, 3, 4]], [[2, 1, 2], [3, 3, 4]]],
        [[[0, 1, 2], [6000, 3, 4]]],
        [[[0, 1, 2], [1, True, 4]]],
        [[[0, 1, 2], [1, float("inf"), 4]]],
        [[[0, 1, 2], [1, 10**1000, 4]]],
    ],
)
def test_invalid_suffix_is_rejected_without_connecting(tmp_path, tracks):
    request = ui_client.UiInvocation(
        "timeline", {"pointers": tracks, "timeoutMs": 5000}, ui_client.View()
    )
    with pytest.raises(Fault):
        ui_client.prepare_ui(
            request, CliOptions(None, "task", False, workspace_root=tmp_path)
        )
