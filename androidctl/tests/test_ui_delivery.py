import asyncio
import base64
import io
import json
import os
import sys
import threading
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
from pathlib import Path

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client, ui_commands
from androidctl.output import Output
from androidctl.protocol import UI_CHUNK_BYTES, Fault, Result, completed
from connection_test_support import connections
from ui_test_support import (
    artifact_body,
    artifact_states,
    body_lines,
    body_metadata,
    load_wire_contract,
    node,
    observation,
    one_line,
    parse_result_line,
    raw_read_data,
    read_body,
    tree,
)


@pytest.mark.parametrize(
    ("command", "arguments", "expected_result", "expected_exit"),
    [
        ("click", ["e15"], "done", 0),
        ("snapshot", [], "done", 0),
    ],
)
async def test_history_save_failure_still_prints_received_body(
    tmp_path, monkeypatch, command, arguments, expected_result, expected_exit
):
    def failed_history(*args, **kwargs):
        raise OSError("History save failed")

    async def dispatch(method, args):
        if method == "ui.read":
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body(args["kind"], tree())).encode(), "capture"
                ),
            ).wire()
        return completed(
            method,
            {"capture": "capture", "artifacts": artifact_states()},
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        monkeypatch.setattr(ui_client.history, "save", failed_history)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--workspace-root", str(tmp_path), command, *arguments],
        )

    assert response.exit_code == expected_exit, response.output
    receipt = parse_result_line(response.stdout)
    assert receipt["command"] == command
    assert receipt["result"] == expected_result
    assert "History save failed" in response.stdout
    assert "androidctl " in response.stdout
    assert "Pay & finish" in response.stdout
    assert not list(tmp_path.glob(".androidctl/snapshots/*"))


@pytest.mark.parametrize("command", ["snapshot", "click", "find"])
async def test_user_release_during_admission_or_delivery_stops_recovery(
    tmp_path, monkeypatch, command
):
    calls = []

    async def dispatch(method, args):
        calls.append(method)
        if command != "snapshot" and method != "ui.read":
            return completed(
                method,
                {
                    "capture": "page",
                    "artifacts": artifact_states(),
                    "snapshotCached": command == "find",
                },
            ).wire()
        if command == "find" and args["kind"] == "tree":
            body = json.dumps(artifact_body("tree", tree())).encode()
            return completed(method, raw_read_data(body, "page")).wire()
        raise Fault(
            "sessionReleased",
            "Session released on device; run session open --display main|virtual "
            "explicitly",
        )

    arguments = {
        "snapshot": ["snapshot"],
        "click": ["click", "e15"],
        "find": ["find", "absent"],
    }
    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--workspace-root", str(tmp_path), *arguments[command]],
        )
    text = response.stdout
    assert "next: The user released this session." in text
    assert "briefly report progress, remaining work" in text
    assert "jobs that may still be running" in text
    assert "session open" not in text
    assert "run snapshot" not in text
    if command == "snapshot":
        assert text.startswith("snapshot: not sent")
        assert "code=sessionReleased" in text
        assert calls == ["snapshot"]
    elif command == "click":
        assert text.startswith("click: done")
        assert "snapshotError=" in text
        assert calls == ["click", "ui.read"]
    else:
        assert text.startswith("find: failed")
        assert "windowsError=" in text
        assert calls == ["snapshot", "ui.read", "ui.read"]


async def test_large_page_summary_omits_new_reads_after_user_release(
    tmp_path, monkeypatch
):
    page = tree()
    label = "x" * ui_client.DEFAULT_BODY_BYTES
    page["nodes"][0]["view"]["name"] = label
    body = json.dumps(artifact_body("tree", page)).encode()

    async def dispatch(method, args):
        if method == "click":
            return completed(
                method,
                {"capture": "page", "artifacts": artifact_states()},
            ).wire()
        assert method == "ui.read"
        if args["kind"] == "windows":
            raise Fault("sessionReleased", "The user released this session")
        offset = args["offset"]
        chunk = raw_read_data(body, "page")
        chunk["offset"] = offset
        chunk["bytes"] = base64.b64encode(
            body[offset : offset + UI_CHUNK_BYTES]
        ).decode()
        return completed(method, chunk).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--workspace-root", str(tmp_path), "click", "e15"],
        )
    text = response.stdout
    assert text.startswith("click: done")
    assert "next: The user released this session." in text
    assert "Observation exceeds" in text
    assert "androidctl find" not in text
    assert "androidctl snapshot" not in text
    (saved,) = tmp_path.glob(".androidctl/snapshots/*")
    assert label in read_body(saved)


@pytest.mark.parametrize(
    ("fresh_repair", "tree_fails"),
    [(None, False), (False, False), (True, False), (True, True)],
)
async def test_only_explicit_fresh_repair_downloads_a_rejected_actions_tree(
    tmp_path, monkeypatch, fresh_repair, tree_fails
):
    received = []

    async def dispatch(method, args):
        received.append((method, args.get("kind")))
        if method == "ui.read":
            if args["kind"] == "tree" and tree_fails:
                return Result(
                    command=method, result="failed", reason="repair capture unavailable"
                ).wire()
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body(args["kind"], tree())).encode(), "repair"
                ),
            ).wire()
        assert method == "click"
        return Result(
            command=method,
            result="not sent",
            reason="REF could not be verified",
            data={
                "capture": "repair",
                "artifacts": artifact_states(),
                "dispatchStarted": False,
                **({"freshRepair": fresh_repair} if fresh_repair is not None else {}),
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--workspace-root", str(tmp_path), "--json", "click", "e15"],
        )
    result = json.loads(response.stdout)
    assert response.exit_code == 2, response.stdout
    assert result["result"] == "not sent"
    assert result["data"]["dispatchStarted"] is False
    assert received == [
        ("click", None),
        *([("ui.read", "tree"), ("ui.read", "windows")] if fresh_repair else []),
    ]
    if fresh_repair and not tree_fails:
        saved = read_body(Path(result["data"]["snapshotPath"]))
        assert body_metadata(saved)["source"]["freshRepair"] is True
        assert "Pay & finish" in saved
    elif tree_fails:
        assert "repair capture unavailable" in result["data"]["snapshotError"]
    else:
        assert "snapshotPath" not in result["data"]


@pytest.mark.parametrize("raw", [False, True])
async def test_metadata_delivery_keeps_long_text_raw_defaults_and_independent_image(
    tmp_path, monkeypatch, raw
):
    source = tree()
    tooltip = '"\\\n😀' * 8000
    assert len(tooltip.encode("utf-8")) <= 65536
    metadata = {
        "roleDescription": None,
        "paneTitle": "",
        "tooltipText": tooltip,
        "heading": True,
        "dataSensitive": False,
        "chromeRole": "link",
        "targetUrl": "https://example.test/details",
    }
    source["nodes"][0].update(metadata, collectionItemInfo={"heading": False})
    source["recentEvents"] = {
        "state": "available",
        "range": {"startExclusive": 0, "endInclusive": 1},
        "events": [{"seq": 1, "kind": "pane", "text": ["Options opened"]}],
    }
    image = {
        "id": "i1",
        "width": 1,
        "height": 1,
        "format": "png",
        "mimeType": "image/png",
        "sourceWidth": 1,
        "sourceHeight": 1,
        "mappingKnown": False,
    }

    async def dispatch(method, args):
        if method == "snapshot":
            return completed(
                method,
                {"capture": "worker:7", "artifacts": artifact_states(image=True)},
            ).wire()
        assert method == "ui.read"
        if args["kind"] == "image":
            return completed(
                method,
                {**raw_read_data(b"PNG fixture", "worker:7"), "image": image},
            ).wire()
        body = json.dumps(artifact_body(args["kind"], source)).encode()
        data = raw_read_data(body, "worker:7")
        offset = args["offset"]
        data["offset"] = offset
        data["bytes"] = base64.b64encode(
            body[offset : offset + UI_CHUNK_BYTES]
        ).decode()
        return completed(method, data).wire()

    destination = tmp_path / "body.json" if raw else tmp_path / "body.txt"
    image_path = tmp_path / "image.png"
    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--workspace-root",
                str(tmp_path),
                "--json",
                "snapshot",
                "--out",
                str(destination),
                "--image-out",
                str(image_path),
                *(["--raw"] if raw else []),
            ],
        )
    assert response.exit_code == 0, response.output
    result = json.loads(response.stdout)
    assert result["result"] == "done"
    assert result["data"]["snapshotPath"] == str(destination)
    assert result["data"]["imagePath"] == str(image_path)
    assert "tooltipText" not in json.dumps(result["data"])
    assert "Options opened" not in json.dumps(result["data"])
    assert image_path.read_bytes() == b"PNG fixture"
    body = read_body(destination)
    if raw:
        saved = json.loads(body)
        assert saved["windows"]["recentEvents"] == source["recentEvents"]
        target = saved["tree"]["nodes"][0]
        assert {key: target[key] for key in metadata} == metadata
        assert target["collectionItemInfo"]["heading"] is False
        assert saved["windows"] == artifact_body("windows", source)
        assert saved["image"] == image
    else:
        assert "Options opened" not in body
        target = one_line(body, "button")
        assert target["tooltipText"] == tooltip
        assert target["heading"] is True
        assert "chromeRole" not in target
        assert "dataSensitive" not in target
        assert "roleDescription" not in target
        assert "paneTitle" not in target
        assert "windowsSource" not in body_metadata(body)


@pytest.mark.parametrize("directory_fails", [False, True])
async def test_screenshot_print_reads_image_first_and_never_requests_nodes(
    tmp_path, monkeypatch, directory_fails
):
    monkeypatch.chdir(tmp_path)
    kinds = []
    facts = tree()
    facts.pop("sequence")
    facts.update(connection=9, startedMs=120, finishedMs=140)
    facts["windows"][0]["content"] = {"state": "notRead"}
    image = {
        "id": "i1",
        "width": 1,
        "height": 1,
        "connection": 9,
        "at": 100,
        "finishedMs": 110,
        "target": {"displayId": 0},
        "mappingKnown": False,
        "format": "png",
        "mimeType": "image/png",
        "sourceWidth": 1,
        "sourceHeight": 1,
    }

    async def dispatch(method, args):
        if method == "screenshot":
            assert 5000 < args["timeoutMs"] <= 15000
            states = artifact_states(image=True)
            states["tree"] = {"state": "not requested"}
            return completed(
                method, {"capture": "capture", "samples": 0, "artifacts": states}
            ).wire()
        assert method == "ui.read"
        kinds.append(args["kind"])
        assert args["kind"] in {"image", "windows"}
        if args["kind"] == "image":
            return completed(
                method, {**raw_read_data(b"PNG fixture", "capture"), "image": image}
            ).wire()
        if directory_fails:
            return completed(
                method,
                {
                    "capture": "capture",
                    "state": "unavailable",
                    "code": "directory",
                    "problem": {"code": "directory", "message": "Directory failed"},
                },
            ).wire()
        return completed(
            method,
            raw_read_data(
                json.dumps(artifact_body("windows", facts)).encode(), "capture"
            ),
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        result = await asyncio.to_thread(
            CliRunner().invoke, cli.app, ["screenshot", "--print"]
        )
    assert result.exit_code == (1 if directory_fails else 0), result.output
    assert kinds == ["image", "windows"]
    assert next(tmp_path.glob(".androidctl/shots/*.png")).read_bytes() == b"PNG fixture"
    body = read_body(next(tmp_path.glob(".androidctl/snapshots/*")))
    assert body_metadata(body)["image"] == image
    assert one_line(body, "artifact", kind="tree")["state"] == "not requested"
    assert not any(kind == "button" for kind, _ in body_lines(body))
    if directory_fails:
        assert "windowsSource" not in body_metadata(body)
        assert not any(kind == "window" for kind, _ in body_lines(body))
        assert (
            one_line(body, "artifact", kind="windows")["deliveryError"]
            == "Directory failed"
        )
    else:
        assert "windowsSource" not in body_metadata(body)
        assert "connection" not in body_metadata(body)["snapshotFacts"]
        assert one_line(body, "window")["content"] == "notRead"
    assert body in result.stdout
    assert result.stdout.splitlines()[-1].startswith("end: ")


@pytest.mark.parametrize("command", ["snapshot", "click"])
async def test_bad_tree_hash_preserves_received_main_result(
    tmp_path, monkeypatch, command
):
    calls = []
    main_facts = {
        "capture": "worker:8",
        "snapshotCached": False,
        "artifacts": artifact_states(),
    }
    if command == "click":
        target = {"ref": "e15", "role": "button", "name": "Pay & finish"}
        main_facts.update(
            {
                "dispatchStarted": True,
                "resolved": {"method": "original", "target": target},
                "selected": {"action": "click", "target": target},
                "platform": {"accepted": True, "callback": True},
                "samples": 2,
                "snapshotSequence": 8,
                "settle": "changed",
                "observedChange": {"state": "changed"},
            }
        )

    async def dispatch(method, args):
        calls.append((method, args))
        if method == command:
            return completed(method, main_facts).wire()
        assert method == "ui.read"
        if args["kind"] == "windows":
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body("windows", tree())).encode(), "worker:8"
                ),
            ).wire()
        assert {key: args[key] for key in ("capture", "kind", "offset")} == {
            "capture": "worker:8",
            "kind": "tree",
            "offset": 0,
        }
        attachment = raw_read_data(json.dumps(tree()).encode(), "worker:8")
        attachment["sha256"] = "0" * 64
        return completed(method, attachment).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        output = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--json",
                "--workspace-root",
                str(tmp_path),
                command,
                *(["e15"] if command == "click" else []),
            ],
        )

    assert output.exit_code == (1 if command == "snapshot" else 0), output.output
    result = json.loads(output.stdout)
    assert result["command"] == command
    assert result["result"] == ("failed" if command == "snapshot" else "done")
    data = result["data"]
    assert {key: data[key] for key in main_facts if key != "artifacts"} == {
        key: value for key, value in main_facts.items() if key != "artifacts"
    }
    if command == "click":
        assert data["change"] == "changed"
    assert data["artifacts"]["tree"]["deliveryError"] == "Attachment hash mismatch"
    assert data["snapshotError"] == "Attachment hash mismatch"
    assert "snapshotCompleteness" not in data
    assert Path(data["snapshotPath"]).is_file()
    assert [method for method, _ in calls] == [command, "ui.read", "ui.read"]


async def test_wait_producer_result_survives_both_tls_hops(tmp_path, monkeypatch):
    fixture = load_wire_contract()
    case = next(
        item
        for item in fixture["waitResults"]
        if item["name"] == "screen-change-cross-window"
    )
    received = []

    async def dispatch(method, payload):
        received.append(method)
        assert method == "wait"
        assert all(
            payload[key] == value for key, value in case["request"]["args"].items()
        )
        return case["response"]

    monkeypatch.chdir(tmp_path)
    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--json", "--device", "phone", "wait", "--screen-change"],
        )
    assert received == ["wait"]
    assert response.exit_code == Result.model_validate(case["response"]).exit_code(), (
        response.output
    )
    result = json.loads(response.output)
    assert result["command"] == "wait"
    assert result["data"]["predicate"] == case["response"]["data"]["predicate"]
    assert (
        not {"requested", "selected", "sent", "dispatchStarted"} & result["data"].keys()
    )


@pytest.mark.parametrize("command", ["wait", "click", "snapshot"])
@pytest.mark.parametrize("bad_hash", [False, True])
async def test_not_applicable_tree_delivers_directory_without_a_command_exception(
    tmp_path, monkeypatch, command, bad_hash
):
    calls = []
    case = next(
        item
        for item in load_wire_contract()["waitResults"]
        if item["name"] == "gone-window-absent"
    )
    facts = deepcopy(case["response"]["data"])
    facts["capture"] = "capture"
    if command != "wait":
        facts.pop("predicate")
    directory = artifact_body("windows", tree())
    directory["windows"][0].update(id=2, content={"state": "notRead"})

    async def dispatch(method, args):
        calls.append((method, args))
        if method == command:
            return completed(command, facts).wire()
        assert method == "ui.read"
        assert args["kind"] == "windows"
        data = raw_read_data(json.dumps(directory).encode(), "capture")
        if bad_hash:
            data["sha256"] = "0" * 64
        return completed(method, data).wire()

    destination = tmp_path / "directory.txt"
    arguments = (
        ["--gone", "--text", "Saving", "--window", "1"]
        if command == "wait"
        else (["e15"] if command == "click" else [])
    )
    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--workspace-root",
                str(tmp_path),
                command,
                *arguments,
                *(["--print"] if command == "snapshot" else []),
                *(["--out", str(destination)] if command == "snapshot" else []),
            ],
        )
    assert response.exit_code == (1 if command == "snapshot" else 0), response.output
    if command == "wait":
        assert [method for method, _ in calls] == ["wait"]
        assert len(response.stdout.splitlines()) == 7
        assert not list(tmp_path.glob(".androidctl/snapshots/*"))
        assert "windowsError" not in parse_result_line(response.stdout)
    else:
        assert [method for method, _ in calls] == [command, "ui.read"]
        if command != "snapshot":
            (destination,) = tmp_path.glob(".androidctl/snapshots/*")
        body = read_body(destination)
        assert one_line(body, "artifact", kind="tree")["state"] == "notApplicable"
        assert body in response.stdout
        receipt = parse_result_line(response.stdout, include_details=True)
        if bad_hash and command == "snapshot":
            assert receipt["notes"].count("Attachment hash mismatch") == 1
            assert "windowsError" not in receipt
        else:
            assert ("windowsError" in receipt) == bad_hash
    assert "snapshotError" not in parse_result_line(response.stdout)
    raw = ui_client.render_observation(
        {"tree": None, "windows": directory, "artifacts": facts["artifacts"]},
        ui_client.View(raw=True),
        {},
        source={},
        image=None,
    )
    assert json.loads(raw.body)["tree"] is None
    assert json.loads(raw.body)["artifacts"]["tree"]["state"] == "notApplicable"


async def test_workspace_roots_keep_explicit_paths_at_caller_cwd(tmp_path, monkeypatch):
    execute = ui_commands.execute
    inputs = []

    def execute_and_check_inputs(request, context, **kwargs):
        args, view = request.args, request.view
        original_args = deepcopy(args)
        original_view = deepcopy(view)
        try:
            return execute(request, context, **kwargs)
        finally:
            assert args == original_args
            assert view == original_view
            inputs.append((args, view))

    monkeypatch.setattr(ui_commands, "execute", execute_and_check_inputs)
    caller = tmp_path / "caller"
    environment_root = tmp_path / "environment"
    argument_root = tmp_path / "argument"
    for directory in (caller, environment_root, argument_root):
        directory.mkdir()
    (tmp_path / ".androidctl").mkdir()
    monkeypatch.chdir(caller)
    received = []

    async def dispatch(method, args):
        received.append(method)
        if method == "ui.read":
            body = (
                json.dumps(artifact_body(args["kind"], tree())).encode()
                if args["kind"] != "image"
                else b"PNG"
            )
            data = raw_read_data(body, "capture")
            if args["kind"] == "image":
                data["image"] = {
                    "width": 1,
                    "height": 1,
                    "format": "png",
                    "mimeType": "image/png",
                    "sourceWidth": 1,
                    "sourceHeight": 1,
                    "mappingKnown": False,
                }
            return completed(method, data).wire()
        return completed(
            method,
            {
                "capture": "capture",
                "artifacts": artifact_states(image=args.get("screenshot", False)),
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        for index, (environment, argument, expected) in enumerate(
            [
                (None, None, caller),
                (environment_root, None, environment_root),
                (environment_root, "../argument", argument_root),
            ]
        ):
            if environment is None:
                monkeypatch.delenv("ANDROIDCTL_WORKSPACE_ROOT", raising=False)
            else:
                monkeypatch.setenv("ANDROIDCTL_WORKSPACE_ROOT", str(environment))
            response = await asyncio.to_thread(
                CliRunner().invoke,
                cli.app,
                [
                    "--json",
                    "--device",
                    "phone",
                    *(["--workspace-root", argument] if argument else []),
                    "snapshot",
                    "--out",
                    f"body-{index}.xml",
                    "--screenshot",
                ],
            )
            assert response.exit_code == 0, response.output
            data = json.loads(response.output)["data"]
            assert data["snapshotPath"] == str(caller / f"body-{index}.xml")
            image = Path(data["imagePath"])
            assert image.is_absolute()
            assert image.parent.resolve() == expected / ".androidctl/shots"
            assert image.read_bytes() == b"PNG"
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--json", "--device", "phone", "snapshot", "--image-out", "image.png"],
        )
        assert response.exit_code == 0, response.output
        data = json.loads(response.output)["data"]
        assert (
            Path(data["snapshotPath"]).parent
            == environment_root / ".androidctl/snapshots"
        )
        assert data["imagePath"] == str(caller / "image.png")
        assert (caller / "image.png").read_bytes() == b"PNG"
    assert received == ["snapshot", "ui.read", "ui.read", "ui.read"] * 4
    assert len(inputs) == 4
    args, view = inputs[-1]
    assert args["screenshot"] is False
    assert view.image_out == Path("image.png")
    assert not list((tmp_path / ".androidctl").iterdir())


async def test_cli_body_formats_and_images_follow_observation_freshness(
    tmp_path, monkeypatch
):
    monkeypatch.chdir(tmp_path)
    source = tree()
    source["nodes"].append(node("e16", "text", "Other row", clickable=False))
    received = []
    image = {
        "id": "current-image",
        "width": 1,
        "height": 1,
        "format": "png",
        "mimeType": "image/png",
        "sourceWidth": 1,
        "sourceHeight": 1,
        "mappingKnown": False,
    }

    async def dispatch(method, args):
        received.append((method, args))
        if method == "ui.read":
            data = raw_read_data(
                json.dumps(artifact_body(args["kind"], source)).encode()
                if args["kind"] != "image"
                else b"PNG fixture",
                "capture",
            )
            if args["kind"] == "image":
                data["image"] = image
            return completed(method, data).wire()
        return completed(
            method,
            {
                "capture": "capture",
                "artifacts": artifact_states(image=args.get("screenshot", False)),
                "snapshotCached": args["cached"],
                "snapshotAgeMs": 30,
                "snapshotSequence": 7,
                "snapshotSampleMs": 100,
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        cases = [
            (["snapshot"], False, False, False),
            (["snapshot"], True, True, False),
            (["snapshot", "--cached"], False, False, True),
            (["snapshot", "--cached"], True, False, True),
            (["find", "Pay"], False, True, True),
            (["find", "Pay"], True, True, True),
        ]
        for index, (command, raw, as_json, cached) in enumerate(cases):
            destination = tmp_path / (
                f"body-{index}.json" if raw else f"body-{index}.xml"
            )
            before = len(received)
            output = await asyncio.to_thread(
                CliRunner().invoke,
                cli.app,
                [
                    *(["--json"] if as_json else []),
                    "--device",
                    "phone",
                    "-s",
                    "formats",
                    *command,
                    "--out",
                    str(destination),
                    *([] if cached else ["--screenshot"]),
                    *(["--raw"] if raw else []),
                    *([] if as_json else ["--print"]),
                ],
            )
            assert output.exit_code == 0, output.output
            calls = received[before:]
            kinds = ["tree", "windows"] if cached else ["tree", "windows", "image"]
            assert [method for method, _ in calls] == [
                "snapshot",
                *(["ui.read"] * len(kinds)),
            ]
            assert calls[0][1]["cached"] is cached
            assert calls[0][1].get("screenshot", False) is (not cached)
            assert [args["kind"] for _, args in calls[1:]] == kinds
            saved = read_body(destination)
            if raw:
                assert json.loads(saved) == observation(
                    source, image=None if cached else image
                )
            else:
                metadata = body_metadata(saved)
                if cached:
                    assert metadata["source"]["snapshotCached"] is True
                else:
                    assert "snapshotCached" not in metadata["source"]
                assert "snapshotAgeMs" not in metadata["source"]
                assert "sequence" not in metadata["snapshotFacts"]
                assert metadata.get("image") == (None if cached else image)
            if as_json:
                value = json.loads(output.stdout)
                assert value["command"] == command[0]
                assert value["data"]["snapshotPath"] == str(destination)
                assert value["data"]["snapshotCached"] is cached
                assert value["data"]["snapshotAgeMs"] == 30
                if command[0] == "find":
                    assert value["data"]["matches"] == 1
                if cached:
                    assert "image" not in value["data"]
                    assert "imagePath" not in value["data"]
                else:
                    assert value["data"]["image"]["width"] == 1
                    assert value["data"]["image"]["height"] == 1
                    assert (
                        Path(value["data"]["imagePath"]).read_bytes() == b"PNG fixture"
                    )
                assert "snapshot" not in value["data"]
            else:
                assert saved in output.stdout
                assert output.stdout.splitlines()[-1].startswith("end: ")
                receipt = parse_result_line(output.stdout, include_details=True)
                assert receipt["snapshotPath"] == str(destination.relative_to(tmp_path))
                if cached:
                    assert "age" not in receipt
                    assert "imagePath" not in receipt
                else:
                    assert receipt["imageSize"] == "1 x 1 px"
            assert not list(tmp_path.glob(".androidctl/snapshots/*"))
        assert [
            path.read_bytes() for path in tmp_path.glob(".androidctl/shots/*.png")
        ] == [b"PNG fixture"] * 2


@pytest.mark.parametrize("case", ["body", "image", "unknown-image"])
async def test_create_new_races_keep_independent_delivery_facts(
    tmp_path, monkeypatch, case
):
    monkeypatch.chdir(tmp_path)
    destination = tmp_path / "raced-output"
    received = []

    async def dispatch(method, args):
        received.append(method)
        if method == "ui.read":
            data = raw_read_data(
                json.dumps(artifact_body(args["kind"], tree())).encode()
                if args["kind"] != "image"
                else b"PNG fixture",
                "capture",
            )
            if args["kind"] == "image":
                data["image"] = {
                    "width": 1,
                    "height": 1,
                    "format": "png",
                    "mimeType": "image/png",
                    "sourceWidth": 1,
                    "sourceHeight": 1,
                    "mappingKnown": False,
                }
            return completed(method, data).wire()
        destination.write_bytes(b"other writer")
        data = {
            "capture": "capture",
            "artifacts": artifact_states(image=args.get("screenshot", False)),
        }
        return Result(
            command=method,
            result="UNKNOWN" if case == "unknown-image" else "done",
            exit=3 if case == "unknown-image" else None,
            data=data,
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        command = (
            ["snapshot", "--out"] if case == "body" else ["snapshot", "--image-out"]
        )
        output = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--json",
                "--device",
                "phone",
                *command,
                str(destination),
                *(["--screenshot"] if case == "body" else []),
            ],
        )
        value = json.loads(output.stdout)
        assert value["command"] == command[0]
        assert received == [
            "snapshot",
            "ui.read",
            "ui.read",
            "ui.read",
        ]
        assert destination.read_bytes() == b"other writer"
        if case == "body":
            assert output.exit_code == 1
            assert value["result"] == "failed"
            assert value["data"]["snapshotError"]
            assert "snapshotPath" not in value["data"]
            assert not list(tmp_path.glob(".androidctl/snapshots/*"))
            assert (
                tmp_path / value["data"]["imagePath"]
            ).read_bytes() == b"PNG fixture"
        else:
            assert value["result"] == ("UNKNOWN" if case == "unknown-image" else "done")
            assert output.exit_code == (3 if case == "unknown-image" else 1)
            assert "dispatchStarted" not in value["data"]
            assert value["data"]["imageError"]
            assert "imagePath" not in value["data"]
            assert (tmp_path / value["data"]["snapshotPath"]).is_file()


def test_cli_delivery_preflight_rejects_without_rpc(tmp_path, monkeypatch, capsys):
    destination = tmp_path / "existing"
    destination.write_bytes(b"keep")

    async def unexpected_connect(**kwargs):
        pytest.fail("Preflight rejection opened local TLS")

    monkeypatch.setattr(local_call, "connect_local", unexpected_connect)
    for command in (
        ["snapshot", "--out", str(destination)],
        ["snapshot", "--out", str(tmp_path / "missing/body.xml")],
        ["screenshot", "--image-out", str(destination)],
        ["snapshot", "--print"],
    ):
        monkeypatch.setattr(sys, "argv", ["androidctl", "--json", *command])
        with pytest.raises(SystemExit) as stopped:
            cli.main()
        assert stopped.value.code == 2
        value = json.loads(capsys.readouterr().out)
        assert value["result"] == "not sent"
        assert "imageError" not in value["data"]
    assert destination.read_bytes() == b"keep"


async def test_print_broken_os_pipe_preserves_action_and_saved_body(
    tmp_path, monkeypatch
):
    monkeypatch.chdir(tmp_path)
    source = tree()
    source["nodes"][0]["view"]["name"] = "large body " * 5000
    received = []
    reader_closed = threading.Event()
    original_echo = Output.echo

    def echo_after_reader_closes(self, value="", *, err=False, nl=True):
        if isinstance(value, str) and value.startswith("androidctl "):
            header, _, body = value.partition("\n")
            original_echo(self, header, err=err)
            # Make the next real pipe write happen after the read end is closed.
            assert reader_closed.wait(5), "Pipe reader did not close after the header"
            original_echo(self, body, err=err, nl=nl)
        else:
            original_echo(self, value, err=err, nl=nl)

    monkeypatch.setattr(Output, "echo", echo_after_reader_closes)

    async def dispatch(method, args):
        received.append(method)
        if method == "ui.read":
            body = json.dumps(artifact_body(args["kind"], source)).encode()
            data = raw_read_data(body, "capture")
            offset = args["offset"]
            data["offset"] = offset
            data["bytes"] = base64.b64encode(
                body[offset : offset + UI_CHUNK_BYTES]
            ).decode()
            return completed(method, data).wire()
        return completed(
            method,
            {
                "capture": "capture",
                "dispatchStarted": True,
                "artifacts": artifact_states(),
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        monkeypatch.setattr(
            sys, "argv", ["androidctl", "--device", "phone", "click", "e15"]
        )
        reader, writer = os.pipe()

        def close_after_body_header():
            with os.fdopen(reader, "rb", buffering=0) as stream:
                prefix = bytearray()
                while line := stream.readline():
                    prefix.extend(line)
                    if line.startswith(b"androidctl "):
                        assert prefix.startswith(b"click: done"), prefix
                        break
                else:
                    pytest.fail("Saved body was not echoed to the OS pipe")
            reader_closed.set()
            return bytes(prefix)

        def invoke():
            errors = io.StringIO()
            with (
                os.fdopen(writer, "w", encoding="utf-8", buffering=1) as stream,
                redirect_stdout(stream),
                redirect_stderr(errors),
                pytest.raises(SystemExit) as stopped,
            ):
                cli.main()
            return stopped.value.code, errors.getvalue()

        _, (exit_code, errors) = await asyncio.wait_for(
            asyncio.gather(
                asyncio.to_thread(close_after_body_header), asyncio.to_thread(invoke)
            ),
            15,
        )
        assert exit_code == 1
        assert "delivery: done; stdout:" in errors
        assert received.count("click") == 1
        (saved,) = tmp_path.glob(".androidctl/snapshots/*")
        assert source["nodes"][0]["view"]["name"] in read_body(saved)
