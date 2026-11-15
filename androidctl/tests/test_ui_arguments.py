import json
import os
import subprocess
import sys
from pathlib import Path

import pytest
import typer
from typer.main import get_command
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import ui_client
from androidctl.cli_options import CliOptions
from androidctl.protocol import Fault, Result, completed
from androidctl.ui_commands import DEFAULT_SETTLE_MS, DEFAULT_TIMEOUT_MS
from ui_test_support import (
    artifact_body,
    artifact_states,
    body_metadata,
    observation,
    one_line,
    parse_result_line,
    raw_read_data,
    read_body,
    tree,
)


@pytest.fixture
def captured_ui_calls(monkeypatch):
    calls = []

    async def call(self, command, payload):
        calls.append((command, payload))
        raise Fault("testRejected", "Stop at the client boundary")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    return calls


@pytest.mark.parametrize(
    ("arguments", "example", "corrected"),
    [
        (["click"], "e15", ["click", "e15"]),
        (
            ["snapshot", "--windows", "2147483648"],
            "--windows 1 --windows 2",
            ["snapshot", "--windows", "1", "--windows", "2"],
        ),
        (
            ["timeline", "invalid"],
            "androidctl timeline '[[[0,10,10],[100,20,20]]]'",
            ["timeline", "[[[0,10,10],[100,20,20]]]"],
        ),
        (
            ["range", "e15", "NaN"],
            "androidctl range e15 0.5",
            ["range", "e15", "0.5"],
        ),
        (
            ["screenshot", "--region", "-1", "0", "100", "100"],
            "--region 0 0 100 100",
            ["screenshot", "--region", "0", "0", "100", "100"],
        ),
        (
            ["action", "e15"],
            "androidctl action e15 --action-name click",
            ["action", "e15", "--action-name", "click"],
        ),
        (
            ["snapshot", "--cached", "--screenshot"],
            "androidctl snapshot --screenshot",
            ["snapshot", "--screenshot"],
        ),
        (
            ["notifications", "get", ""],
            "androidctl notifications get -- '0|com.example.app|1|null|10123'",
            ["notifications", "get", "--", "0|com.example.app|1|null|10123"],
        ),
    ],
)
def test_argument_rejections_offer_usable_cli_examples(
    captured_ui_calls, arguments, example, corrected
):
    response = subprocess.run(
        [sys.executable, "-m", "androidctl", "--json", *arguments],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=10,
        env={**os.environ, "ANDROIDCTL_DAEMON_PORT": "1"},
    )
    assert response.returncode == 2, response.stderr
    result = json.loads(response.stdout)
    assert result["command"] == (
        "notifications get" if arguments[0] == "notifications" else arguments[0]
    )
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"
    assert example in result["reason"]
    assert ".;" not in result["reason"]
    CliRunner().invoke(cli.app, corrected)
    assert len(captured_ui_calls) == 1


@pytest.mark.parametrize(
    "flags",
    [
        ["--contains", "Ready", "--app", "example.app"],
    ],
)
def test_wait_argument_errors_point_to_help_without_escaped_json(
    captured_ui_calls, flags, monkeypatch, capsys
):
    monkeypatch.setattr(sys, "argv", ["androidctl", "wait", *flags])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    text = capsys.readouterr().out
    assert stopped.value.code == 2
    assert "androidctl wait --help" in text
    assert '\\"' not in text
    assert captured_ui_calls == []


@pytest.mark.parametrize(
    ("arguments", "field", "unchanged"),
    [
        (["click", "@e15"], "ref", {}),
        (["fill", "@e15", "@text"], "ref", {"value": "@text"}),
        (["type", "@e15", "@text"], "ref", {"value": "@text"}),
        (["key", "enter", "@e15"], "ref", {"key": "enter"}),
        (["scroll", "@e15", "down"], "ref", {}),
        (
            ["scroll-until", "@e15", "forward", "--max-steps", "1", "--name", "@name"],
            "ref",
            {"selector": {"name": "@name"}},
        ),
        (["select", "@e15", "1", "2"], "ref", {}),
        (["range", "@e15", "0.5"], "ref", {}),
        (["reveal", "@e15"], "ref", {}),
        (
            ["action", "@e15", "--action-label", "@action"],
            "ref",
            {"actionLabel": "@action"},
        ),
        (["screenshot", "@e15", "--image", "@image"], "ref", {"image": "@image"}),
        (["snapshot", "@e15"], "renderRef", {}),
    ],
)
def test_only_reference_parameters_drop_the_at_prefix(
    captured_ui_calls, arguments, field, unchanged
):
    CliRunner().invoke(cli.app, arguments)
    assert len(captured_ui_calls) == 1
    wire = captured_ui_calls[0][1]
    assert wire[field] == "e15"
    assert {key: wire[key] for key in unchanged} == unchanged


@pytest.mark.parametrize(
    ("arguments", "field"),
    [
        (["notifications", "get", "@key"], "key"),
        (["tap", "1", "2", "--image", "@image"], "image"),
    ],
)
def test_non_reference_at_values_reach_the_wire_unchanged(
    captured_ui_calls, arguments, field
):
    CliRunner().invoke(cli.app, arguments)
    assert len(captured_ui_calls) == 1
    assert captured_ui_calls[0][1][field] == arguments[-1]


def test_reference_normalization_removes_one_prefix_without_changing_invocation(
    tmp_path,
):
    request = ui_client.UiInvocation("click", {"ref": "@e15"}, ui_client.View())
    prepared = ui_client.prepare_ui(
        request, CliOptions(None, "task", False, workspace_root=tmp_path)
    )
    assert prepared.wire_args["ref"] == "e15"
    assert request.args["ref"] == "@e15"


@pytest.mark.parametrize("ref", ["@@e15", "e", "e１２", "x15", "e15:legacy", "e1x"])
@pytest.mark.parametrize("command", ["click", "snapshot"])
def test_malformed_ref_is_rejected_before_connection(monkeypatch, capsys, command, ref):
    async def no_call(*args, **kwargs):
        pytest.fail("Malformed REF reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", no_call)
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", command, ref])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    result = json.loads(capsys.readouterr().out)
    assert result["result"] == "not sent"
    assert "REF must be e followed by ASCII digits" in result["reason"]


def test_cached_ref_rendering_normalizes_the_ref_without_normalizing_find_text():
    raw = observation(tree())
    raw["tree"]["nodes"][0]["view"]["name"] = "@Name"
    rendered = ui_client.render_observation(
        raw,
        ui_client.View(ref="@e15"),
        {"command": "snapshot"},
        source={},
        image=None,
    )
    assert rendered.facts.get("snapshotError") is None
    assert one_line(rendered.body, "button")["ref"] == "e15"
    found = ui_client.render_observation(
        raw,
        ui_client.View(query="@Name"),
        {"command": "find"},
        source={},
        image=None,
    )
    assert one_line(found.body, "find")["query"] == "@Name"
    assert one_line(found.body, "find")["matches"] == 1


IMAGE_COMMANDS = [
    ["snapshot"],
    *[
        [name, "e1"]
        for name in (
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
    *[[name] for name in ("back", "home", "recents", "notifications")],
    ["open", "example.app"],
    ["fill", "e1", "value"],
    ["scroll", "e1", "forward"],
    ["scroll-until", "e1", "forward", "--max-steps", "2", "--text", "Needle"],
    ["tap", "1", "2"],
    ["swipe", "1", "2", "3", "4"],
    ["screenshot"],
]


@pytest.mark.parametrize(
    ("arguments", "expected"),
    [
        (["click", "e1", "--touch"], {"touch": True, "ref": "e1"}),
        (["tap", "1", "2"], {"point": [1, 2]}),
        (["swipe", "1", "2", "3", "4"], {"from": [1, 2], "to": [3, 4]}),
    ],
)
def test_explicit_input_callbacks_reach_the_wire(
    captured_ui_calls, arguments, expected
):
    response = CliRunner().invoke(cli.app, ["--json", *arguments, "--screenshot"])
    assert response.exit_code == 2, response.output
    assert len(captured_ui_calls) == 1
    payload = captured_ui_calls[0][1]
    assert payload.items() >= expected.items()
    assert "expect" not in payload
    assert "expect" not in json.loads(response.output)["data"]["requested"]
    assert payload["screenshot"] is True
    assert "marks" not in payload
    assert "imageFormat" not in payload


@pytest.mark.parametrize(
    "arguments",
    [
        ["click", "--touch", "--text", "Tokyo"],
        ["click", "--touch"],
        ["focus", "e1", "--touch"],
    ],
)
def test_invalid_input_options_never_connect(captured_ui_calls, arguments, monkeypatch):
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", *arguments])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    assert captured_ui_calls == []


def test_node_touch_does_not_request_an_image(captured_ui_calls):
    CliRunner().invoke(cli.app, ["click", "e1", "--touch"])
    payload = captured_ui_calls[0][1]
    assert payload["touch"] is True
    assert not payload.get("screenshot")
    assert "image" not in payload
    assert "imageFormat" not in payload
    assert ui_client.requested_action("click", payload) == {
        "target": {"ref": "e1"},
        "action": "touch",
    }


@pytest.mark.parametrize(
    "arguments",
    [
        ["--settle", "0"],
        ["--screenshot"],
        ["--image-format", "png"],
        ["--marks"],
        ["--image-out", "image.png"],
        ["--print"],
        ["--no-print"],
        ["--interactive"],
        ["--depth", "0"],
        ["--window", "1"],
    ],
)
def test_device_wake_rejects_observation_options(captured_ui_calls, arguments):
    response = CliRunner().invoke(cli.app, ["wake", *arguments])
    assert response.exit_code == 2, response.output
    assert captured_ui_calls == []


def test_device_wake_sends_only_its_request_budget(captured_ui_calls):
    response = CliRunner().invoke(cli.app, ["wake", "--timeout", "2s"])
    assert response.exit_code == 2, response.output
    assert captured_ui_calls == [("wake", {"timeoutMs": 2000})]


@pytest.mark.parametrize(
    "command",
    [
        ["snapshot"],
        ["find", "Ready"],
        ["locate", "--text", "Ready"],
    ],
)
def test_node_reading_options_do_not_change_device_requests(captured_ui_calls, command):
    response = CliRunner().invoke(
        cli.app,
        [
            *command,
            "--all",
            "--boxes",
            "--depth",
            "2",
            "--interactive",
            "--max-chars",
            "100",
        ],
    )
    assert response.exit_code == 2, response.output
    assert len(captured_ui_calls) == 1, response.output
    assert not {
        "all",
        "boxes",
        "depth",
        "interactive",
        "maxChars",
        "renderRef",
    }.intersection(captured_ui_calls[0][1])


@pytest.mark.parametrize("command", IMAGE_COMMANDS)
def test_image_callbacks_keep_default_screenshots(captured_ui_calls, command):
    arguments = [*command]
    if command[0] != "screenshot":
        arguments.append("--screenshot")
    CliRunner().invoke(cli.app, arguments)
    assert len(captured_ui_calls) == 1
    payload = captured_ui_calls[0][1]
    if command[0] in {"snapshot", "screenshot"}:
        assert payload["imageFormat"] == "jpeg"
    else:
        assert "imageFormat" not in payload
        assert "marks" not in payload
    assert captured_ui_calls[0][1]["timeoutMs"] == (
        15000 if command[0] == "screenshot" else DEFAULT_TIMEOUT_MS
    )


@pytest.mark.parametrize("command", [["snapshot", "--screenshot"], ["screenshot"]])
@pytest.mark.parametrize("image_format", ["jpeg", "png"])
def test_image_reading_commands_select_the_requested_format(
    captured_ui_calls, command, image_format
):
    CliRunner().invoke(cli.app, [*command, "--image-format", image_format])
    assert captured_ui_calls[0][1]["imageFormat"] == image_format


@pytest.mark.parametrize("command", [["click", "e1"], ["wait", "--name", "Ready"]])
@pytest.mark.parametrize(
    "option",
    [
        ["--all"],
        ["--boxes"],
        ["--depth", "1"],
        ["--interactive"],
        ["--max-chars", "100"],
        ["--print"],
        ["--image-format", "png"],
        ["--marks"],
        ["--image-out", "image.png"],
    ],
)
def test_actions_and_wait_reject_removed_reading_options(
    captured_ui_calls, command, option
):
    response = CliRunner().invoke(cli.app, [*command, *option])
    assert response.exit_code == 2, response.output
    assert option[0] in response.output
    assert captured_ui_calls == []


@pytest.mark.parametrize(
    "view",
    [
        ui_client.View(image_format="png"),
        ui_client.View(marks=True),
        ui_client.View(image_out=Path("image.png")),
    ],
)
def test_action_image_configuration_is_rejected_without_creating_files(tmp_path, view):
    with pytest.raises(Fault, match="require snapshot or screenshot"):
        ui_client.prepare_ui(
            ui_client.UiInvocation("home", {"screenshot": True}, view),
            CliOptions(None, "task", False, workspace_root=tmp_path),
        )
    assert list(tmp_path.iterdir()) == []


@pytest.mark.parametrize(
    "arguments",
    [
        ["home", "--image-format", "png"],
        ["screenshot", "--image-format", "gif"],
        ["snapshot", "--cached", "--image-format", "png"],
        ["wait", "--name", "Ready", "--image-format", "png"],
        ["locate", "--text", "Ready", "--image-format", "png"],
        ["find", "Ready", "--image-format", "png"],
    ],
)
def test_image_format_cannot_create_an_image_request(
    captured_ui_calls, arguments, monkeypatch, capsys
):
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", *arguments])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    assert json.loads(capsys.readouterr().out)["result"] == "not sent"
    assert captured_ui_calls == []


@pytest.mark.parametrize(
    ("args", "field", "expected"),
    [
        (["snapshot", "--timeout", "1ms"], "timeoutMs", 1),
        (["snapshot", "--timeout", "1m"], "timeoutMs", 60000),
        (["click", "e1", "--settle", "0"], "settleMs", 0),
        (["click", "e1", "--settle", "60s"], "settleMs", 60000),
        (["swipe", "1", "2", "3", "4"], "durationMs", 400),
        (["swipe", "1", "2", "3", "4", "--duration", "50ms"], "durationMs", 50),
        (["swipe", "1", "2", "3", "4", "--duration", "5s"], "durationMs", 5000),
    ],
)
def test_duration_units_reach_ui_wire(captured_ui_calls, args, field, expected):
    result = CliRunner().invoke(cli.app, args)
    assert result.exit_code == 2, result.output
    assert len(captured_ui_calls) == 1
    assert captured_ui_calls[0][1][field] == expected


@pytest.mark.parametrize(
    ("args", "field"),
    [
        (["wait", "--contains", "Ready"], "text"),
        (["wait", "--gone", "--text", "Ready"], "selector"),
        (["locate", "--text", "Ready"], "selector"),
    ],
)
def test_wait_contains_preserves_selector_text(captured_ui_calls, args, field):
    CliRunner().invoke(cli.app, args)
    assert len(captured_ui_calls) == 1
    value = captured_ui_calls[0][1][field]
    assert value == ("Ready" if field == "text" else {"text": "Ready"})


@pytest.mark.parametrize(
    ("args", "expected"),
    [
        (["wait", "--screen-change"], {"screenChange": True}),
        (["wait", "--app", "example.shop"], {"app": "example.shop"}),
        (
            ["wait", "--gone", "--role", "text", "--name", "Saving", "--id", "status"],
            {
                "gone": True,
                "selector": {"role": "text", "name": "Saving", "id": "status"},
            },
        ),
    ],
)
def test_wait_conditions_reach_the_existing_ui_call(captured_ui_calls, args, expected):
    CliRunner().invoke(cli.app, args)
    assert captured_ui_calls == [
        ("wait", {**expected, "scope": {}, "timeoutMs": DEFAULT_TIMEOUT_MS})
    ]


@pytest.mark.parametrize(
    "args",
    [
        ["wait"],
        ["wait", "--gone"],
        ["wait", "--gone", "--text", "Saving", "--app", "example.app"],
        ["wait", "--app", "example.app", "--name", "Saving"],
        ["wait", "--contains", "Ready", "--text", "Saving"],
        ["wait", "--app", "example.shop", "--role", "text"],
        ["wait", "--app", "example.shop", "--contains", "Ready"],
        ["wait", "--contains", ""],
        ["wait", "--screen-change", "--contains", "Ready"],
        ["wait", "--screen-change", "--text", "Saving"],
    ],
)
def test_wait_conflicts_are_not_sent_before_any_connection(
    captured_ui_calls, args, monkeypatch, capsys
):
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", *args])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    result = json.loads(capsys.readouterr().out)
    assert result["command"] == "wait"
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"
    assert captured_ui_calls == []


def test_duration_error_in_real_cli_process():
    result = subprocess.run(
        [
            sys.executable,
            "-m",
            "androidctl",
            "--json",
            "session",
            "open",
            "--idle",
            "1500ms",
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=10,
    )
    assert result.returncode == 2, result.stderr
    value = json.loads(result.stdout)
    assert value["command"] == "session open"
    assert value["result"] == "not sent"
    assert value["error"]["code"] == "arguments"


@pytest.mark.parametrize("parent_file", [False, True])
@pytest.mark.parametrize("artifact", ["snapshot", "image"])
def test_missing_or_nondirectory_delivery_parent_rejects_before_rpc(
    monkeypatch, tmp_path, parent_file, artifact
):
    parent = tmp_path / "parent"
    if parent_file:
        parent.write_text("ordinary file")

    async def call(*args):
        pytest.fail("A destination without an existing parent reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    context = typer.Context(
        get_command(cli.app), obj=CliOptions(None, "default", False)
    )
    with pytest.raises(Fault) as rejected:
        ui_client.execute(
            ui_client.UiInvocation(
                "snapshot",
                {"screenshot": True, "timeoutMs": 5000},
                ui_client.View(
                    out=parent / "out.txt" if artifact == "snapshot" else None,
                    image_out=parent / "out.png" if artifact == "image" else None,
                ),
            ),
            context.obj,
        )
    assert rejected.value.problem.code == "fileParent"


def test_print_and_json_reject_before_rpc(monkeypatch, tmp_path, capsys):
    async def call(*args):
        pytest.fail("Conflicting stdout formats reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    destination = tmp_path / "out.png"
    args = [
        "androidctl",
        "--json",
        "snapshot",
        "--image-out",
        str(destination),
        "--print",
    ]
    monkeypatch.setattr(sys, "argv", args)
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    output = capsys.readouterr().out
    value = json.loads(output)
    assert value["command"] == "snapshot"
    assert value["result"] == "not sent"
    assert value["error"]["code"] == "arguments"
    assert "--print and --json cannot be used together" in value["reason"]
    assert "androidctl snapshot --print" in value["reason"]
    assert "androidctl snapshot --json" in value["reason"]
    assert "imageError" not in value["data"]
    assert not destination.exists()


@pytest.mark.parametrize(
    ("args", "cached"),
    [
        (["snapshot"], False),
        (["--json", "snapshot"], False),
        (["--json", "snapshot", "--all", "--boxes"], False),
        (["snapshot", "--window", "12"], False),
        (["snapshot", "--cached", "--all"], True),
        (["snapshot", "e15"], True),
        (["find", "Pay"], True),
        (["--json", "find", "Pay"], True),
        (["find", "Pay", "--all", "--boxes"], True),
        (["--json", "find", "Pay", "--all", "--boxes"], True),
    ],
)
def test_collection_is_explicit_and_cache_is_identified(
    tmp_path, monkeypatch, args, cached
):
    monkeypatch.chdir(tmp_path)
    calls = []

    async def call(self, command, parameters):
        calls.append((command, parameters))
        if command == "ui.read":
            return Result(
                command=command,
                result="done",
                data=raw_read_data(
                    json.dumps(artifact_body(parameters["kind"], tree())).encode(), "c7"
                ),
            )
        return Result(
            command=command,
            result="done",
            data={
                "capture": "c7",
                "artifacts": artifact_states(),
                "snapshotCached": parameters["cached"],
                "snapshotSequence": 7,
                "snapshotSampleMs": 100,
                "snapshotAgeMs": 10,
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    output = CliRunner().invoke(cli.app, args)
    assert output.exit_code == 0, output.output
    assert calls[0][1]["cached"] is cached
    assert calls[0][1].get("find", False) is ("find" in args)
    (saved,) = tmp_path.glob(".androidctl/snapshots/*")
    if cached and "--json" not in args:
        command = args[0]
        receipt = parse_result_line(output.output)
        assert receipt["command"] == command
        assert receipt["result"] == "done"
        assert receipt["cached"] is True
    if "--json" in args:
        wire = json.loads(output.output)
        assert "snapshot" not in wire["data"]
        assert "snapshotFacts" not in wire["data"]
        assert wire["data"]["snapshotSequence"] == 7
        assert wire["data"]["snapshotSampleMs"] == 100
        assert wire["data"]["snapshotAgeMs"] == 10
        if "find" in args:
            assert wire["data"]["matches"] == 1
    elif "find" in args:
        assert parse_result_line(output.output)["matches"] == 1
    contents = read_body(saved)
    metadata = body_metadata(contents)
    assert one_line(contents, "screen")["app"] == "example.shop"
    assert not {"query", "all", "boxes"} & calls[0][1].keys()
    if "--json" not in args:
        assert "Sample:" not in output.output
        assert "observationWarning" not in parse_result_line(output.output)
    assert metadata["source"] == {
        "capture": "c7",
        **({"snapshotCached": True} if cached else {}),
    }
    assert "sequence" not in metadata["snapshotFacts"]
    assert "finishedMs" not in metadata["snapshotFacts"]
    assert calls[0][1].get("scope", {}) == (
        {"window": 12} if "--window" in args else {}
    )


def test_find_uses_the_actual_fresh_source_returned_after_an_unsettled_action(
    tmp_path, monkeypatch
):
    monkeypatch.chdir(tmp_path)
    calls = []

    async def call(self, command, parameters):
        calls.append((command, parameters))
        if command == "ui.read":
            return completed(
                command,
                raw_read_data(
                    json.dumps(artifact_body(parameters["kind"], tree())).encode(), "c8"
                ),
            )
        return completed(
            command,
            {
                "capture": "c8",
                "artifacts": artifact_states(),
                "snapshotCached": False,
                "snapshotSequence": 7,
                "snapshotSampleMs": 100,
                "snapshotAgeMs": 10,
            },
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    result = CliRunner().invoke(cli.app, ["find", "Pay"])
    assert result.exit_code == 0, result.output
    assert calls[0][0] == "snapshot"
    assert calls[0][1] == {
        "cached": True,
        "find": True,
        "timeoutMs": DEFAULT_TIMEOUT_MS,
    }
    receipt = parse_result_line(result.output)
    assert receipt["command"] == "find"
    assert receipt["result"] == "done"
    assert receipt["fresh"] is True
    assert receipt["matches"] == 1
    assert "cached" not in receipt
    (saved,) = tmp_path.glob(".androidctl/snapshots/*")
    assert body_metadata(read_body(saved))["source"] == {
        "capture": "c8",
    }


@pytest.mark.skipif(sys.platform != "win32", reason="Windows alternate data streams")
@pytest.mark.parametrize(
    "args",
    [
        ["screenshot", "--image-out"],
        ["snapshot", "--out"],
        ["job", "output", "j1", "--out"],
    ],
)
def test_output_path_rejects_ads_before_request(tmp_path, args):
    original = tmp_path / "evidence.png"
    original.write_bytes(b"preserve")

    result = subprocess.run(
        [
            sys.executable,
            "-m",
            "androidctl",
            "--json",
            *args,
            str(original) + ":capture",
        ],
        env={**os.environ, "LOCALAPPDATA": str(tmp_path / "host")},
        capture_output=True,
        encoding="utf-8",
        timeout=10,
    )
    assert result.returncode == 2, result.stderr
    value = json.loads(result.stdout)
    assert value["command"] == ("job output" if args[0] == "job" else args[0])
    assert value["error"]["code"] == "arguments"
    assert value["error"]["argument"] == "filePath"
    assert original.read_bytes() == b"preserve"
    assert not (tmp_path / "host").exists()


@pytest.mark.parametrize(
    ("args", "timeout"),
    [
        (["screenshot"], 15000),
        (["screenshot", "--timeout", "5s"], 5000),
        (["screenshot", "--timeout=20s"], 20000),
        (["snapshot"], DEFAULT_TIMEOUT_MS),
        (["click", "e1"], DEFAULT_TIMEOUT_MS),
        (["click", "e1", "--screenshot"], DEFAULT_TIMEOUT_MS),
        (["fill", "e1", "value"], DEFAULT_TIMEOUT_MS),
        (["home", "--screenshot"], DEFAULT_TIMEOUT_MS),
        (["key", "enter"], DEFAULT_TIMEOUT_MS),
        (["tap", "1", "2", "--screenshot"], DEFAULT_TIMEOUT_MS),
        (["swipe", "1", "2", "3", "4"], DEFAULT_TIMEOUT_MS),
    ],
)
def test_ui_budget_reaches_client(captured_ui_calls, args, timeout):
    calls = captured_ui_calls
    result = CliRunner().invoke(cli.app, args)
    assert result.exit_code == 2, result.output
    assert len(calls) == 1
    command, payload = calls[0]
    assert command == args[0]
    assert payload["timeoutMs"] == timeout
    if "settleMs" in payload:
        assert payload["settleMs"] == DEFAULT_SETTLE_MS
    if "--screenshot" in args:
        assert payload["screenshot"] is True


@pytest.mark.parametrize("action", ["fill", "expand", "collapse", "dismiss"])
def test_locate_passes_selector_scope_action_and_budget(captured_ui_calls, action):
    calls = captured_ui_calls
    result = CliRunner().invoke(
        cli.app,
        [
            "locate",
            "--role",
            "textbox",
            "--name",
            "Search",
            "--in",
            "example.app",
            "--action",
            action,
            "--timeout",
            "900ms",
        ],
    )
    assert result.exit_code == 2, result.output
    assert len(calls) == 1
    command, payload = calls[0]
    assert command == "locate"
    assert payload["selector"] == {"role": "textbox", "name": "Search"}
    assert payload["scope"] == {"package": "example.app"}
    assert payload["action"] == action
    assert payload["timeoutMs"] == 900


@pytest.mark.parametrize("action", ["expand", "collapse", "dismiss"])
@pytest.mark.parametrize("by_ref", [False, True])
def test_named_action_uses_existing_target_and_observation_options(
    captured_ui_calls, action, by_ref
):
    calls = captured_ui_calls
    result = CliRunner().invoke(
        cli.app,
        [
            action,
            *(["e1"] if by_ref else ["--name", "Panel"]),
            "--in",
            "example.app",
            "--settle",
            "700ms",
        ],
    )
    assert result.exit_code == 2, result.output
    assert len(calls) == 1
    command, payload = calls[0]
    assert command == action
    assert payload["scope"] == {"package": "example.app"}
    assert payload["settleMs"] == 700
    if by_ref:
        assert payload["ref"] == "e1"
    else:
        assert payload["selector"] == {"name": "Panel"}


@pytest.mark.parametrize("key", ["enter", "tab", "del", "escape"])
@pytest.mark.parametrize("ref", [None, "e17"])
def test_key_preserves_requested_key_ref_and_ui_budget(monkeypatch, key, ref):
    calls = []

    async def call(self, command, args):
        calls.append((command, args))
        return completed(command, {"dispatchStarted": True})

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    args = ["--json", "-s", "task", "key", key]
    if ref is not None:
        args += [ref, "--window", "17"]
    result = CliRunner().invoke(cli.app, [*args, "--timeout", "900ms", "--settle", "0"])
    assert result.exit_code == 0, result.output
    wire = json.loads(result.output)
    assert wire["command"] == "key"
    assert wire["result"] == "done"
    assert wire["data"]["requested"] == {
        "action": "key",
        "key": key,
        "target": {"ref": ref} if ref else None,
    }
    command, payload = calls.pop()
    assert command == "key"
    assert payload["key"] == key
    assert payload.get("ref") == ref
    assert payload["scope"] == ({"window": 17} if ref else {})
    assert payload["timeoutMs"] == 900
    assert payload["settleMs"] == 0
    assert not calls


@pytest.mark.parametrize(
    "command",
    [
        ["snapshot"],
        ["wait", "--contains", "Ready"],
        ["locate", "--name", "Ready"],
        ["click", "e1"],
        ["key", "enter", "e1"],
        ["fill", "e1", "Value"],
        ["scroll", "e1", "down"],
        ["scroll-until", "e1", "down", "--max-steps", "2", "--text", "Ready"],
    ],
)
@pytest.mark.parametrize(
    ("options", "expected"),
    [
        (
            ["--windows", "17", "--windows", "2", "--windows", "17"],
            {"windows": [2, 17]},
        ),
        (["--all-windows"], {"allWindows": True}),
    ],
)
def test_collection_scope_uses_all_existing_node_commands(
    captured_ui_calls, command, options, expected
):
    response = CliRunner().invoke(cli.app, command + options)
    assert len(captured_ui_calls) == 1, response.output
    assert captured_ui_calls[0][1]["scope"] == expected


@pytest.mark.parametrize(
    "args",
    [
        ["snapshot", "--window", "1", "--windows", "2"],
        ["snapshot", "--in", "app", "--all-windows"],
        ["snapshot", "--windows", "1", "--all-windows"],
        ["snapshot", "--windows", "2147483648"],
        ["snapshot", "--windows", "1.5"],
        ["snapshot", "--cached", "--all-windows"],
        ["find", "Ready", "--windows", "1"],
        ["key", "enter", "--all-windows"],
        ["tap", "1", "2", "--all-windows"],
    ],
)
def test_collection_scope_errors_stop_before_rpc(captured_ui_calls, args):
    response = CliRunner().invoke(cli.app, args)
    assert response.exit_code != 0, response.output
    assert captured_ui_calls == []


@pytest.mark.parametrize(
    "options",
    [
        ["--windows", "1", "--all-windows"],
        ["--windows", "2147483648"],
    ],
)
def test_collection_scope_real_cli_reports_arguments_without_connecting(
    tmp_path, options
):
    response = subprocess.run(
        [sys.executable, "-m", "androidctl", "--json", "snapshot", *options],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    assert response.returncode == 2, response.stderr
    result = json.loads(response.stdout)
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"


@pytest.mark.parametrize(
    "fields",
    [
        ["--text", "Ready"],
        ["--name", ""],
        ["--role", "text", "--name", "Create new contact"],
    ],
)
def test_positive_selector_wait_uses_the_existing_wait_call(captured_ui_calls, fields):
    response = CliRunner().invoke(cli.app, ["wait", *fields, "--all-windows"])
    assert len(captured_ui_calls) == 1, response.output
    command, args = captured_ui_calls[0]
    assert command == "wait"
    assert args["scope"] == {"allWindows": True}
    assert args["selector"]
    assert "gone" not in args


@pytest.mark.parametrize("count", [1, 2**31 - 1])
def test_scroll_until_sends_one_bounded_request(captured_ui_calls, count):
    response = CliRunner().invoke(
        cli.app,
        [
            "scroll-until",
            "e30",
            "forward",
            "--max-steps",
            str(count),
            "--name",
            "Needle",
            "--settle",
            "0",
        ],
    )
    assert len(captured_ui_calls) == 1, response.output
    assert captured_ui_calls[0] == (
        "scroll-until",
        {
            "ref": "e30",
            "direction": "forward",
            "maxSteps": count,
            "selector": {"name": "Needle"},
            "scope": {},
            "timeoutMs": 5000,
            "settleMs": 0,
            "screenshot": False,
        },
    )


@pytest.mark.parametrize("command", ["scroll", "scroll-until"])
@pytest.mark.parametrize(
    "direction",
    [
        "forward",
        "backward",
        "up",
        "down",
        "left",
        "right",
        "page-up",
        "page-down",
        "page-left",
        "page-right",
    ],
)
def test_scroll_commands_share_directions_and_preserve_contains(
    captured_ui_calls, command, direction
):
    needle = " Ｓｔｒａße-ready  @Needle "
    arguments = [command, "@e30", direction]
    if command == "scroll-until":
        arguments += ["--max-steps", "2", "--contains", needle]
    response = CliRunner().invoke(cli.app, arguments)
    assert len(captured_ui_calls) == 1, response.output
    actual_command, payload = captured_ui_calls[0]
    assert actual_command == command
    assert payload["ref"] == "e30"
    assert payload["direction"] == direction
    if command == "scroll-until":
        assert payload["contains"] == needle
        assert payload["maxSteps"] == 2
        assert "selector" not in payload


@pytest.mark.parametrize(
    "direction", ["page-up", "page-down", "page-left", "page-right"]
)
def test_page_direction_without_a_container_never_connects(
    captured_ui_calls, direction, monkeypatch, capsys
):
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", "scroll", direction])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    result = json.loads(capsys.readouterr().out)
    assert result["result"] == "not sent"
    assert "androidctl scroll e15 down" in result["reason"]
    assert captured_ui_calls == []


@pytest.mark.parametrize(
    "suffix",
    [
        [],
        ["--max-steps", "0", "--text", "Needle"],
        ["--max-steps", "-1", "--text", "Needle"],
        ["--max-steps", str(2**31), "--text", "Needle"],
        ["--max-steps", "2"],
        ["--max-steps", "2", "--role", "unknown"],
        ["--max-steps", "2", "--contains", ""],
        ["--max-steps", "2", "--contains", "Needle", "--role", "text"],
        ["--max-steps", "2", "--contains", "Needle", "--name", "Needle"],
        ["--max-steps", "2", "--contains", "Needle", "--text", "Needle"],
        ["--max-steps", "2", "--contains", "Needle", "--id", "target"],
    ],
)
def test_scroll_until_invalid_requests_never_connect(
    captured_ui_calls, suffix, monkeypatch, capsys
):
    monkeypatch.setattr(
        sys,
        "argv",
        ["androidctl", "--json", "scroll-until", "e30", "forward", *suffix],
    )
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    result = json.loads(capsys.readouterr().out)
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"
    assert captured_ui_calls == []


@pytest.mark.parametrize(("ref", "direction"), [("", "forward"), ("e30", "next")])
def test_scroll_until_ref_and_direction_are_rejected_locally(
    captured_ui_calls, ref, direction, monkeypatch, capsys
):
    monkeypatch.setattr(
        sys,
        "argv",
        [
            "androidctl",
            "--json",
            "scroll-until",
            ref,
            direction,
            "--max-steps",
            "2",
            "--text",
            "Needle",
        ],
    )
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    assert json.loads(capsys.readouterr().out)["result"] == "not sent"
    assert captured_ui_calls == []


def test_marks_uses_snapshot_with_an_image(captured_ui_calls):
    CliRunner().invoke(cli.app, ["snapshot", "--screenshot", "--marks"])
    assert len(captured_ui_calls) == 1
    assert captured_ui_calls[0][1]["marks"] is True


@pytest.mark.parametrize(
    "args",
    [
        ["home", "--marks"],
        ["snapshot", "--cached", "--marks"],
        ["snapshot", "e1", "--marks"],
        ["wait", "--name", "Ready", "--marks"],
        ["find", "Ready", "--marks"],
        ["screenshot", "--marks"],
    ],
)
def test_marks_without_a_node_image_request_never_connects(
    captured_ui_calls, args, monkeypatch, capsys
):
    monkeypatch.setattr(sys, "argv", ["androidctl", "--json", *args])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    result = json.loads(capsys.readouterr().out)
    assert result["result"] == "not sent"
    if args[0] == "screenshot":
        assert "snapshot --screenshot --marks" in result["reason"]
    assert captured_ui_calls == []
