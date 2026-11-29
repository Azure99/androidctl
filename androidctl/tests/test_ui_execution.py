import asyncio
import json
import subprocess
import sys
import time
from copy import deepcopy
from pathlib import Path
from textwrap import dedent
from types import SimpleNamespace

import pytest
import typer
from typer.main import get_command

from androidctl import app as cli
from androidctl import history, local_call, ui_client, ui_output
from androidctl.cli_options import CliOptions, CommandFailure
from androidctl.output import Output
from androidctl.protocol import Fault, Result, completed
from androidctl.transport import Peer
from androidctl.ui_client import UiInvocation, View
from connection_test_support import local_server
from ui_test_support import (
    BrokenStream,
    artifact_body,
    artifact_states,
    load_wire_contract,
    observation,
    parse_result_line,
    raw_read_data,
    read_body,
    tree,
)


def construct(argv, context):
    group = get_command(cli.app)
    parent = typer.Context(group, obj=context)
    command = group.get_command(parent, argv[0])
    with command.make_context(argv[0], argv[1:], parent=parent) as leaf:
        return leaf.invoke(command.callback, **leaf.params)


@pytest.mark.parametrize(
    "argv",
    [
        ["snapshot", "--out", "body with spaces.xml", "--timeout", "2s"],
        ["snapshot", "e1", "--all", "--boxes"],
        ["wait", "--contains", "Ready"],
        ["find", "Pay"],
        ["locate", "--text", "Pay"],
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
        ["key", "enter", "e1"],
        *[[name] for name in ("back", "home", "recents", "notifications", "wake")],
        ["open", "--url", "https://example.test/a"],
        ["fill", "e1", "--", "--json\nvalue"],
        ["scroll", "e1", "down"],
        ["screenshot"],
        ["tap", "12", "34"],
        ["swipe", "0", "1", "2", "3", "--duration", "500ms"],
    ],
)
def test_real_ui_callbacks_construct_requests_without_execution(
    argv, tmp_path, monkeypatch
):
    async def no_rpc(*args):
        pytest.fail("Constructing a UI invocation reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", no_rpc)
    request = construct(argv, CliOptions(None, "task", False, workspace_root=tmp_path))
    assert isinstance(request, UiInvocation)
    assert request.command == argv[0]
    if argv[0] == "snapshot" and "--out" in argv:
        assert request.view.out == Path("body with spaces.xml")
        assert request.args["timeoutMs"] == 2000
    elif argv[0] == "fill":
        assert request.args["value"] == "--json\nvalue"
    elif argv[0] == "swipe":
        assert request.args["durationMs"] == 500
    elif argv[0] == "screenshot":
        assert request.args["timeoutMs"] == 15000
    assert not list(tmp_path.iterdir())


@pytest.mark.parametrize(
    "argv",
    [
        ["snapshot", "--cached", "--window", "1"],
        ["fill", "e1"],
        ["click", "e1", "--name", "Pay"],
        ["wait", "--contains", "Ready", "--app", "example.app"],
        ["open"],
    ],
)
def test_construction_keeps_existing_command_rules(argv, tmp_path):
    with pytest.raises(Fault) as rejected:
        construct(argv, CliOptions(None, "task", False, workspace_root=tmp_path))
    assert rejected.value.problem.code == "arguments"
    assert not list(tmp_path.iterdir())


@pytest.mark.parametrize("rejected_call", [False, True])
async def test_execution_returns_actual_delivery_without_output_and_closes_connection(
    tmp_path, monkeypatch, capsys, rejected_call
):
    case = next(
        item
        for item in load_wire_contract()["compoundResults"]
        if item["name"] == "enter-done"
    )
    received = []
    receipt = Result.model_validate(case["response"])
    receipt.exit = 3
    receipt.data.update(capture="c1", artifacts=artifact_states(image=True))
    original = deepcopy(receipt.data)
    image = b"received PNG bytes"
    peers = []

    async def dispatch(method, payload, deadline):
        if method == "devices":
            return completed(
                method,
                {"context": {"deviceId": "device-uuid", "deviceSource": "args"}},
            ).wire()
        assert method == "call"
        command, args = payload["command"], payload["args"]
        received.append((command, args))
        if command == "fill":
            if rejected_call:
                raise Fault("refused", "Main request was rejected")
            return receipt.wire()
        assert command == "ui.read"
        body = (
            image
            if args["kind"] == "image"
            else json.dumps(artifact_body(args["kind"], tree())).encode()
        )
        data = raw_read_data(body, "c1")
        if args["kind"] == "image":
            data["image"] = {
                "id": "i1",
                "width": 1,
                "height": 1,
                "format": "png",
                "mimeType": "image/png",
                "sourceWidth": 1,
                "sourceHeight": 1,
                "mappingKnown": False,
            }
        return completed("ui.read", data).wire()

    async with local_server(tmp_path / "ipc", dispatch) as (material, _):

        async def connect(*, deadline, start=True):
            peer = await Peer.open(material, deadline=deadline, source="local")
            peers.append(peer)
            return peer

        monkeypatch.setattr(local_call, "connect_local", connect)
        args = {**case["request"]["args"], "timeoutMs": 5000, "screenshot": True}
        request = UiInvocation("fill", args, View(print_body=True))
        execution = await asyncio.to_thread(
            ui_client.execute,
            request,
            CliOptions(None, "task", False, workspace_root=tmp_path),
        )
        assert all(not peer.opened for peer in peers)
    assert capsys.readouterr().out == ""
    assert execution.result.command == "fill"
    assert request.args == args
    if rejected_call:
        assert execution.result.result == "not sent"
        assert execution.result.error.code == "refused"
        assert "change" not in execution.result.data
        assert not execution.observed
        assert execution.body is None
    else:
        assert execution.result.exit_code() == 3
        assert "change" not in execution.result.data
        for field in ("focus", "fill", "submit", "dispatchStarted", "resolved"):
            if field in original:
                assert execution.result.data[field] == original[field]
        assert execution.observed
        assert execution.body == read_body(Path(execution.result.data["snapshotPath"]))
        assert Path(execution.result.data["imagePath"]).read_bytes() == image
        assert [args["kind"] for command, args in received if command == "ui.read"] == [
            "tree",
            "windows",
            "image",
        ]


async def test_execution_closes_real_connection_when_main_consumer_raises(
    tmp_path, monkeypatch, capsys
):
    peers = []

    async def dispatch(method, payload, deadline):
        if method == "devices":
            return completed(
                method,
                {"context": {"deviceId": "device-uuid", "deviceSource": "args"}},
            ).wire()
        return completed("home").wire()

    call = ui_client.UiClient.call

    async def failing_consumer(self, command, args):
        await call(self, command, args)
        raise RuntimeError("Main reply processing failed")

    monkeypatch.setattr(ui_client.UiClient, "call", failing_consumer)
    async with local_server(tmp_path / "ipc", dispatch) as (material, _):

        async def connect(*, deadline, start=True):
            peer = await Peer.open(material, deadline=deadline, source="local")
            peers.append(peer)
            return peer

        monkeypatch.setattr(local_call, "connect_local", connect)
        with pytest.raises(RuntimeError, match="Main reply processing failed"):
            await asyncio.to_thread(
                ui_client.execute,
                UiInvocation("home", {"timeoutMs": 5000}, View()),
                CliOptions(None, "task", False, workspace_root=tmp_path),
            )
        assert peers
        assert all(not peer.opened for peer in peers)
    assert capsys.readouterr().out == ""


@pytest.mark.parametrize("failure", [None, "attachment", "file", "print"])
async def test_main_ui_json_keeps_prepared_change_through_delivery_failures(
    tmp_path, monkeypatch, capsys, failure
):
    destination = tmp_path / "observation.txt"
    main_command = "snapshot" if failure == "file" else "click"
    calls = []
    data = {
        "dispatchStarted": main_command == "click",
        "observedChange": {"state": "unchanged"},
        "effect": {"state": "changed"},
        "verification": "differs",
        "settle": "unsettled",
        "capture": "c1",
        "artifacts": artifact_states(),
    }

    async def dispatch(method, payload, deadline):
        if method == "devices":
            return completed(
                method,
                {"context": {"deviceId": "device-uuid", "deviceSource": "args"}},
            ).wire()
        assert method == "call"
        command, args = payload["command"], payload["args"]
        calls.append(command)
        if command == main_command:
            if failure == "file":
                destination.write_text(
                    "Another writer owns this file", encoding="utf-8"
                )
            return completed(command, data).wire()
        assert command == "ui.read"
        if failure == "attachment":
            raise Fault("captureUnavailable", "Attachment could not be read")
        body = json.dumps(artifact_body(args["kind"], tree())).encode()
        return completed(command, raw_read_data(body, "c1")).wire()

    print_json = Output.json
    print_calls = 0

    def print_result(self, value):
        nonlocal print_calls
        print_calls += 1
        if failure == "print" and print_calls == 1:
            raise OSError("First JSON print failed")
        return print_json(self, value)

    monkeypatch.setattr(Output, "json", print_result)
    monkeypatch.setattr(
        sys,
        "argv",
        [
            "androidctl",
            "--json",
            "--workspace-root",
            str(tmp_path),
            "--session",
            "task",
            main_command,
            *(["--out", str(destination)] if failure == "file" else ["e1"]),
        ],
    )
    async with local_server(tmp_path / "ipc", dispatch) as (material, _):

        async def connect(*, deadline, start=True):
            return await Peer.open(material, deadline=deadline, source="local")

        monkeypatch.setattr(local_call, "connect_local", connect)
        with pytest.raises(SystemExit) as stopped:
            await asyncio.to_thread(cli.main)
    received = json.loads(capsys.readouterr().out)
    assert stopped.value.code == (1 if failure in {"file", "print"} else 0), received
    assert received["result"] == ("failed" if failure == "file" else "done")
    assert received["data"]["change"] == "unsettled"
    for field in (
        "observedChange",
        "effect",
        "verification",
        "settle",
        "dispatchStarted",
    ):
        assert received["data"][field] == data[field]
    assert calls.count(main_command) == 1
    if failure == "attachment":
        assert "Attachment could not be read" in received["data"]["snapshotError"]
    elif failure == "file":
        assert (
            destination.read_text(encoding="utf-8") == "Another writer owns this file"
        )
        assert "snapshotPath" not in received["data"]
    elif failure == "print":
        assert print_calls == 2
        assert "First JSON print failed" in received["data"]["deliveryError"]


def test_deliver_returns_the_same_result_and_only_output_owner_records_pipe_error(
    tmp_path, monkeypatch
):
    result = completed("snapshot")
    observed = observation(tree())
    execution = ui_client.deliver(
        result,
        observed,
        None,
        View(),
        time.monotonic() + 5,
        command="snapshot",
        invocation={"command": "snapshot"},
        context=CliOptions(None, "task", True, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(),
    )
    assert execution.result is result
    assert execution.observed
    assert "deliveryError" not in result.data
    result.exit = 3
    output = Output()
    monkeypatch.setattr(sys, "stdout", BrokenStream())
    ui_client.print_delivery(execution, output=output, command="snapshot", as_json=True)
    assert "stdout" in output.errors
    assert output.errors["stdout"] in result.data["deliveryError"]
    assert result.result == "done"
    assert result.exit_code() == 3


def test_delivery_observed_fact_does_not_depend_on_rendered_or_saved_body(tmp_path):
    observed = observation(tree())
    observed["tree"]["missing"] = None
    execution = ui_client.deliver(
        completed("click", {"dispatchStarted": True}),
        observed,
        None,
        View(),
        time.monotonic() + 5,
        command="click",
        invocation={"command": "click"},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(),
    )
    assert execution.observed
    assert execution.body is None
    assert "snapshotPath" not in execution.result.data
    assert execution.result.data["snapshotError"]
    assert execution.result.result == "done"
    assert execution.result.data["dispatchStarted"] is True


@pytest.mark.parametrize("phase", ["request", "attachment"])
@pytest.mark.parametrize("command", ["fill", "scroll-until"])
def test_real_sigint_preserves_only_an_already_received_compound_result(
    tmp_path, phase, command
):
    events_path = tmp_path / "events.json"
    script = dedent("""
        import asyncio
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.protocol import completed

        phase, command, events_path = sys.argv[1:]
        events = []

        async def interrupt():
            asyncio.get_running_loop().call_soon(signal.raise_signal, signal.SIGINT)
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                events.append("CancelledError")
                raise

        async def call(self, method, args, *, deadline):
            events.append(method)
            if phase == "request" or method == "ui.read":
                await interrupt()
            data = {
                "capture": "known:1",
                "artifacts": {"tree": {"state": "available"}},
                "dispatchStarted": True,
            }
            if command == "fill":
                data.update(
                    focus={"result": "done", "data": {"sent": False}},
                    fill={
                        "result": "done",
                        "data": {"sent": True, "verification": "matches"},
                    },
                )
            else:
                data.update(
                    completedSteps=2,
                    step={
                        "result": "done", "index": 2,
                        "data": {"dispatchStarted": True},
                    },
                )
            return completed(command, data)

        local_call.LocalCall.call = call
        arguments = ["fill", "e15", "known value"] if command == "fill" else [
            "scroll-until", "e15", "forward", "--max-steps", "3", "--name", "Needle"
        ]
        sys.argv = ["androidctl", "--json", *arguments]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
    """)
    process = subprocess.run(
        [sys.executable, "-c", script, phase, command, str(events_path)],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=15,
    )
    events = json.loads(events_path.read_text(encoding="utf-8"))
    assert events == [
        command,
        *(["ui.read"] if phase == "attachment" else []),
        "CancelledError",
    ]
    result = Result.model_validate_json(process.stdout)
    if phase == "request":
        assert process.returncode == 3
        assert result.command == "androidctl"
        assert result.result == "UNKNOWN"
        assert "capture" not in result.data
    else:
        assert process.returncode == 1
        assert result.command == command
        assert result.result == "done"
        assert result.data["capture"] == "known:1"
        assert result.data["dispatchStarted"] is True
        assert "CancelledError" in result.data["deliveryError"]
        if command == "fill":
            assert result.data["focus"]["result"] == "done"
            assert result.data["fill"]["data"]["verification"] == "matches"
        else:
            assert result.data["completedSteps"] == 2
            assert result.data["step"]["index"] == 2
    assert "Traceback" not in process.stderr


@pytest.mark.parametrize("boundary", ["close", "print"])
def test_real_cli_retains_known_result_after_close_or_print_failure(tmp_path, boundary):
    script = dedent("""
        import asyncio
        import sys
        from androidctl import app, local_call
        from androidctl.output import Output
        from androidctl.protocol import completed

        boundary = sys.argv[1]

        async def call(self, command, args, *, deadline):
            return completed("fill", {
                "dispatchStarted": True,
                "focus": {"result": "done", "data": {"sent": False}},
                "fill": {"result": "done", "data": {"sent": True}},
            })

        async def close(self, *, deadline):
            raise asyncio.CancelledError("close interrupted")

        original_json = Output.json
        printed = False

        def json_output(self, value):
            global printed
            if not printed:
                printed = True
                raise RuntimeError("local print interrupted")
            return original_json(self, value)

        local_call.LocalCall.call = call
        if boundary == "close":
            local_call.LocalCall.close = close
        else:
            Output.json = json_output
        sys.argv = ["androidctl", "--json", "fill", "e15", "known value"]
        app.main()
    """)
    process = subprocess.run(
        [sys.executable, "-c", script, boundary],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=15,
    )
    result = Result.model_validate_json(process.stdout)
    assert result.command == "fill"
    assert result.result == "done"
    assert result.data["focus"]["result"] == "done"
    assert result.data["fill"]["data"]["sent"] is True
    assert result.data["dispatchStarted"] is True
    if boundary == "close":
        assert process.returncode == 3
        assert result.data["localCloseError"] == "close interrupted"
    else:
        assert process.returncode == 1
        assert "RuntimeError: local print interrupted" in result.data["deliveryError"]
    assert "Traceback" not in process.stderr


@pytest.mark.parametrize("command", ["fill", "scroll-until"])
def test_real_text_cli_print_failure_exposes_known_prefix_and_saved_files(
    tmp_path, command
):
    events_path = tmp_path / "events.json"
    script = dedent("""
        import json
        import sys
        from pathlib import Path
        from androidctl import app, local_call, ui_output
        from androidctl.protocol import completed

        command, events_path, tests_path = sys.argv[1:]
        sys.path.insert(0, tests_path)
        from ui_test_support import artifact_body, artifact_states, raw_read_data, tree

        events = []

        async def call(self, method, args, *, deadline):
            events.append(method)
            if method == "ui.read":
                kind = args["kind"]
                body = b"delivered image" if kind == "image" else json.dumps(
                    artifact_body(kind, tree())
                ).encode()
                data = raw_read_data(body, "known:1")
                if kind == "image":
                    data["image"] = {
                        "width": 1, "height": 1, "format": "png",
                        "mimeType": "image/png", "sourceWidth": 1,
                        "sourceHeight": 1, "mappingKnown": False,
                    }
                return completed(method, data)
            data = {
                "capture": "known:1", "artifacts": artifact_states(image=True),
                "dispatchStarted": True,
            }
            if command == "fill":
                data.update(
                    focus={"result": "done", "data": {"sent": False}},
                    fill={"result": "done", "data": {"sent": True}},
                    submit={"result": "done", "data": {"sent": True}},
                )
            else:
                data.update(
                    completedSteps=2,
                    step={
                        "result": "done", "index": 2,
                        "data": {"dispatchStarted": True},
                    },
                )
            return completed(command, data)

        def fail_text(*args, **kwargs):
            events.append("formatter")
            raise RuntimeError("text renderer interrupted")

        local_call.LocalCall.call = call
        ui_output.result_line = fail_text
        if command == "fill":
            arguments = ["fill", "e15", "known value", "--submit"]
        else:
            arguments = [
                "scroll-until", "e15", "forward", "--max-steps", "3", "--name", "Needle"
            ]
        sys.argv = ["androidctl", *arguments, "--screenshot"]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
    """)
    process = subprocess.run(
        [
            sys.executable,
            "-c",
            script,
            command,
            str(events_path),
            str(Path(__file__).parent),
        ],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=15,
    )
    assert process.returncode == 1
    assert process.stdout.startswith(command + ": done;")
    fields = dict(
        line.split("=", 1) for line in process.stdout.splitlines() if "=" in line
    )
    assert json.loads(fields["dispatchStarted"]) is True
    assert fields["deliveryError"] == "RuntimeError: text renderer interrupted"
    if command == "fill":
        for step in ("focus", "fill", "submit"):
            assert json.loads(fields[step])["result"] == "done"
    else:
        assert json.loads(fields["completedSteps"]) == 2
        assert json.loads(fields["step"])["index"] == 2
        assert json.loads(fields["step"])["data"]["dispatchStarted"] is True
    receipt = parse_result_line(process.stdout)
    snapshot_path = tmp_path / receipt["snapshotPath"]
    image_path = tmp_path / receipt["imagePath"]
    assert "button e15" in snapshot_path.read_text(encoding="utf-8")
    assert image_path.read_bytes() == b"delivered image"
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        command,
        "ui.read",
        "ui.read",
        "ui.read",
        "formatter",
    ]
    assert "RuntimeError: text renderer interrupted" in process.stderr
    assert "Traceback" not in process.stderr


@pytest.mark.parametrize(
    "error", [RuntimeError("second artifact failed"), KeyboardInterrupt()]
)
@pytest.mark.parametrize("automatic", [False, True])
def test_second_artifact_interruption_keeps_the_first_saved_path(
    tmp_path, monkeypatch, error, automatic
):
    owner = history if automatic else ui_client
    create = owner.create

    def interrupted(directory, name, data):
        if directory.name == "shots":
            raise error
        return create(directory, name, data)

    monkeypatch.setattr(owner, "create", interrupted)
    snapshots, shots = tmp_path / "snapshots", tmp_path / "shots"
    snapshots.mkdir()
    shots.mkdir()
    paths = (
        ui_client.DeliveryPaths()
        if automatic
        else ui_client.DeliveryPaths(
            snapshot=snapshots / "page.txt", image=shots / "image.png"
        )
    )
    result = completed(
        "fill",
        {
            "dispatchStarted": True,
            "fill": {"result": "done"},
            "image": {"mimeType": "image/png"},
        },
    )
    execution = ui_client.deliver(
        result,
        observation(tree()),
        b"image",
        View(),
        time.monotonic() + 5,
        command="fill",
        invocation={"args": {"screenshot": True}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=paths,
    )
    assert execution.result is result
    assert result.result == "done"
    assert result.exit_code() == 1
    assert result.data["fill"]["result"] == "done"
    assert (
        Path(result.data["snapshotPath"]).read_text(encoding="utf-8") == execution.body
    )
    assert "imagePath" not in result.data
    assert type(error).__name__ in result.data["deliveryError"]


@pytest.mark.parametrize("image_first", [False, True])
def test_explicit_artifacts_do_not_start_a_second_write_after_the_budget(
    tmp_path, monkeypatch, image_first
):
    started = time.monotonic()
    clock = [started]
    writes = []
    create = ui_client.create

    def slow_create(directory, name, body):
        writes.append(name)
        create(directory, name, body)
        clock[0] = started + 1

    monkeypatch.setattr(ui_client, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    monkeypatch.setattr(ui_client, "create", slow_create)
    result = completed(
        "screenshot" if image_first else "fill", {"image": {"mimeType": "image/png"}}
    )
    paths = ui_client.DeliveryPaths(
        snapshot=tmp_path / "page.txt", image=tmp_path / "image.png"
    )
    execution = ui_client.deliver(
        result,
        observation(tree()),
        b"image",
        View(out=paths.snapshot, image_out=paths.image),
        started + 1,
        command=result.command,
        invocation={"args": {"screenshot": True}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=paths,
    )
    first, second = ("image", "snapshot") if image_first else ("snapshot", "image")
    assert writes == ["image.png" if image_first else "page.txt"]
    assert Path(result.data[first + "Path"]).exists()
    assert second + "Path" not in result.data
    assert (
        result.data[second + "Error"]
        == f"Request budget exhausted before saving {second} file"
    )
    assert execution.result is result
    assert result.result == "done"
    assert result.exit_code() == 1


def test_result_line_failure_reaches_the_existing_command_failure_boundary(
    tmp_path, monkeypatch
):
    result = completed(
        "fill",
        {"fill": {"result": "done"}, "snapshotPath": str(tmp_path / "known.txt")},
    )

    def fail(*args, **kwargs):
        raise RuntimeError("text rendering failed")

    monkeypatch.setattr(ui_output, "result_line", fail)
    with pytest.raises(CommandFailure) as caught:
        ui_client.print_delivery(
            ui_client.UiExecution(result, None, True),
            output=Output(),
            command="fill",
            as_json=False,
        )
    assert caught.value.result is result
    assert result.data["fill"]["result"] == "done"
    assert result.data["snapshotPath"] == str(tmp_path / "known.txt")
    assert "RuntimeError: text rendering failed" in result.data["deliveryError"]
    assert result.exit_code() == 1


@pytest.mark.parametrize("command", ["fill", "snapshot"])
def test_interrupted_stdout_cannot_replace_a_missing_automatic_file(
    tmp_path, monkeypatch, command
):
    monkeypatch.setattr(history, "MAX_FILES", 0)
    result = completed(command, {"dispatchStarted": True, "fill": {"result": "done"}})
    execution = ui_client.deliver(
        result,
        observation(tree()),
        None,
        View(),
        time.monotonic() + 5,
        command=command,
        invocation={"command": command},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(),
    )
    echo = Output.echo

    def interrupt_body(output, value="", **kwargs):
        if value == execution.body:
            raise KeyboardInterrupt()
        return echo(output, value, **kwargs)

    monkeypatch.setattr(Output, "echo", interrupt_body)
    with pytest.raises(CommandFailure) as caught:
        ui_client.print_delivery(
            execution, output=Output(), command=command, as_json=False
        )
    assert caught.value.result is result
    assert result.result == ("failed" if command == "snapshot" else "done")
    assert result.data["fill"]["result"] == "done"
    assert "KeyboardInterrupt" in result.data["deliveryError"]
    assert result.exit_code() == 1


@pytest.mark.parametrize(
    ("command", "options"),
    [
        ("snapshot", ["--depth", "0", "--interactive", "--max-chars", "20"]),
        ("find", ["Pay", "--context", "2", "--depth", "1", "--max-chars", "20"]),
    ],
)
def test_reading_options_are_built_by_the_real_callback(command, options):
    leaf = get_command(cli.app).commands[command]
    with leaf.make_context(command, options) as context:
        request = context.invoke(leaf.callback, **context.params)
    assert request.view.depth == (0 if command == "snapshot" else 1)
    assert request.view.max_chars == 20
    assert request.view.interactive is (command == "snapshot")
    assert request.view.context == (2 if command == "find" else 0)
    assert not {"depth", "interactive", "context", "maxChars"} & request.args.keys()


@pytest.mark.parametrize("state", ["changed", "unchanged", "unknown"])
def test_action_without_a_page_keeps_cache_and_baseline_facts_in_json(
    capsys: pytest.CaptureFixture[str], state: str
) -> None:
    baseline = {
        "baselineSequence": 2,
        "baselineFinishedMs": 1000,
        "baselineAgeMs": 500,
        "baselineComputedAtMs": 1500,
    }
    result = completed(
        "click",
        {
            "observedChange": {"state": state, **baseline},
            "snapshotCached": True,
            "snapshotSequence": 7,
            "snapshotSampleMs": 1400,
            "snapshotAgeMs": 100,
        },
    )
    original = deepcopy(result.wire())
    execution = ui_client.UiExecution(result, body=None, observed=True)
    ui_client.print_delivery(execution, output=Output(), command="click", as_json=False)
    facts = parse_result_line(capsys.readouterr().out)
    hidden_baseline = baseline.keys()
    assert not hidden_baseline & facts.keys()
    assert not any(field in facts["change"] for field in hidden_baseline)
    assert facts["change"] == state
    assert "cached" not in facts
    assert not any(
        "AgeMs" in field or field in {"sequence", "sample"} for field in facts
    )
    ui_client.print_delivery(execution, output=Output(), command="click", as_json=True)
    assert json.loads(capsys.readouterr().out) == original
    assert result.wire() == original


def test_wait_timeout_output_preserves_last_comparison_baseline(capsys):
    predicate = {
        "condition": "screen-change",
        "sequence": 7,
        "complete": True,
        "baselineSequence": 2,
        "baselineFinishedMs": 1000,
        "baselineAgeMs": 500,
        "baselineComputedAtMs": 1500,
    }
    result = Result(
        command="wait",
        result="failed",
        reason="Timed out",
        data={"predicate": predicate},
    )
    original = deepcopy(result.wire())
    execution = ui_client.UiExecution(result, body=None, observed=True)
    ui_client.print_delivery(execution, output=Output(), command="wait", as_json=False)
    assert parse_result_line(capsys.readouterr().out)["match"] == {
        key: value for key, value in predicate.items() if key != "baselineAgeMs"
    }
    ui_client.print_delivery(execution, output=Output(), command="wait", as_json=True)
    assert json.loads(capsys.readouterr().out) == original
    assert result.wire() == original


def test_action_output_without_before_sample_adds_no_baseline_numbers(capsys):
    result = completed(
        "home",
        {"observedChange": {"state": "unknown", "reason": "No before sample"}},
    )
    original = deepcopy(result.wire())
    execution = ui_client.UiExecution(result, body=None, observed=True)
    ui_client.print_delivery(execution, output=Output(), command="home", as_json=False)
    receipt = parse_result_line(capsys.readouterr().out)
    assert not any(field.startswith("baseline") for field in receipt)
    assert "baseline" not in receipt["change"]
    ui_client.print_delivery(execution, output=Output(), command="home", as_json=True)
    assert json.loads(capsys.readouterr().out) == original
    assert result.wire() == original
