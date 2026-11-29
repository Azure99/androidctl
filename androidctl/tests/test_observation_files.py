import asyncio
import base64
import hashlib
import json
import sys
import threading
import time
import zlib
from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import history, ui_client, ui_output, ui_view
from androidctl.cli_options import CliOptions, call_context
from androidctl.local_call import BoundDevice
from androidctl.output import Output
from androidctl.private_files import private_directory
from androidctl.protocol import UI_CHUNK_BYTES, Fault, Result, completed
from androidctl.ui_client import View
from ui_test_support import (
    BrokenStream,
    artifact_body,
    body_lines,
    body_metadata,
    deliver_and_print,
    node,
    observation,
    one_line,
    parse_result_line,
    printed_body,
    read_body,
    tree,
)


@pytest.mark.parametrize("condition", ["selector", "text"])
def test_successful_wait_saves_only_actual_matches_and_their_ancestors(
    tmp_path, monkeypatch, capsys, condition
):
    raw = tree()
    raw["nodes"] = [
        node("e1", "item", "Account", clickable=False, actions=[]),
        node("e2", "item", "Container", parent="e1", clickable=False, actions=[]),
        node(
            "e3",
            "text",
            "Ready",
            parent="e2",
            text="Ready",
            clickable=False,
            actions=[],
        ),
        node("e4", "text", "Unrelated child", parent="e3", clickable=False, actions=[]),
        node(
            "e5",
            "text",
            "Ready",
            parent="e1",
            text="Ready",
            clickable=False,
            actions=[],
            refAvailable=False,
            refReason="incomplete",
        ),
        node(
            "e6", "text", "Unrelated sibling", parent="e1", clickable=False, actions=[]
        ),
    ]
    raw["nodes"][2]["view"]["nameConsumed"] = True
    original = deepcopy(raw)
    monkeypatch.setattr(
        ui_view,
        "find",
        lambda *args: pytest.fail("wait must use the device's actual matched refs"),
    )
    predicate = {
        "condition": condition,
        "refs": ["e3", "e5"],
        "sequence": 7,
    }
    result = completed("wait", {"capture": "worker:9", "predicate": predicate})
    execution = deliver_and_print(
        result,
        observation(raw),
        command="wait",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    body = execution.body
    assert body is not None
    assert printed_body(capsys.readouterr().out) == body
    assert read_body(Path(result.data["snapshotPath"])) == body
    assert [attrs["name"] for _, attrs in body_lines(body) if "name" in attrs] == [
        "Account",
        "Container",
        "Ready",
        "Ready",
    ]
    matches = [attrs for _, attrs in body_lines(body) if attrs.get("name") == "Ready"]
    assert matches[0]["ref"] == "e3"
    assert "clickable" not in matches[0]
    assert matches[1]["ref-unavailable"] == "incomplete"
    assert "ref" not in matches[1]
    assert "Unrelated" not in body
    assert body_metadata(body)["source"]["capture"] == "worker:9"
    assert result.data["snapshotSequence"] == predicate["sequence"]
    assert "sequence" not in body_metadata(body)["snapshotFacts"]
    assert result.result == "done"
    assert result.exit_code() == 0
    assert raw == original


def test_scroll_contains_partial_success_keeps_matches_and_the_rest_of_the_page(
    tmp_path, monkeypatch, capsys
):
    raw = tree()
    comment = "This regression is fixed in Python 3.12."
    raw["nodes"] = [
        node("e1", "scroll", "Comments", clickable=False, childrenIncomplete=True),
        node("e2", "text", "May 3", parent="e1", text="May 3", clickable=False),
        node("e3", "text", comment, parent="e1", text=comment, clickable=False),
    ]
    raw["partial"] = True
    raw["scope"][0]["state"] = "partial"
    raw["missing"] = [{"ref": "e1", "unreadChildren": 1}]
    original = deepcopy(raw)
    predicate = {
        "condition": "scroll-until",
        "refs": ["e2"],
        "sequence": 7,
        "complete": False,
        "matches": 1,
        "field": "text",
        "matchedText": "May 3",
    }
    result = completed(
        "scroll-until",
        {
            "contains": "May",
            "predicate": deepcopy(predicate),
            "completedSteps": 1,
            "stopReason": "found",
        },
    )
    monkeypatch.setattr(
        ui_view,
        "find",
        lambda *args: pytest.fail("The host must not recalculate the device match"),
    )
    execution = deliver_and_print(
        result,
        observation(raw),
        command="scroll-until",
        invocation={"command": "scroll-until", "args": {"contains": "May"}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    body = execution.body
    assert body is not None
    assert printed_body(capsys.readouterr().out) == "completedSteps=1\n" + body
    assert read_body(Path(result.data["snapshotPath"])) == body
    assert "May 3" in body
    assert comment in body
    assert result.data["predicate"] == predicate
    assert result.result == "done"
    assert result.exit_code() == 0
    assert raw == original


@pytest.mark.parametrize("condition", ["app", "gone", "screen-change"])
@pytest.mark.parametrize("as_json", [False, True])
def test_non_node_wait_success_has_only_status_and_no_observation_file(
    tmp_path, capsys, condition, as_json
):
    result = completed("wait", {"predicate": {"condition": condition}})
    execution = deliver_and_print(
        result,
        observation(tree()),
        command="wait",
        context=CliOptions(None, "task", as_json, workspace_root=tmp_path),
    )
    assert execution.body is None
    output = capsys.readouterr().out
    assert len(output.splitlines()) == (1 if as_json else 7)
    assert "Pay & finish" not in output
    assert "snapshotPath" not in result.data
    assert "snapshotError" not in result.data
    assert not (tmp_path / ".androidctl").exists()
    assert result.result == "done"
    assert result.exit_code() == 0


@pytest.mark.parametrize(
    ("state", "dispatch_started", "has_body"),
    [
        ("not sent", False, False),
        ("not sent", True, False),
        ("done", False, True),
        ("failed", False, True),
        ("UNKNOWN", True, True),
    ],
)
def test_only_a_rejected_action_suppresses_its_page(
    tmp_path, capsys, state, dispatch_started, has_body
):
    result = Result(
        command="click", result=state, data={"dispatchStarted": dispatch_started}
    )
    execution = deliver_and_print(
        result,
        observation(tree()),
        command="click",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert (execution.body is not None) is has_body
    assert ("Pay & finish" in capsys.readouterr().out) is has_body
    assert ("snapshotPath" in result.data) is has_body
    assert "snapshotError" not in result.data
    assert result.result == state


@pytest.mark.parametrize("refs", [None, [], ["absent"], "e15"])
def test_invalid_wait_matches_report_delivery_failure_without_guessing_a_page(
    tmp_path, capsys, refs
):
    result = completed(
        "wait", {"predicate": {"condition": "selector", "refs": refs, "sequence": 7}}
    )
    execution = deliver_and_print(
        result,
        observation(tree()),
        command="wait",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert result.result == "done"
    assert result.exit_code() == 1
    assert execution.body is None
    assert "snapshotError" in result.data
    assert "snapshotPath" not in result.data
    assert "Pay & finish" not in capsys.readouterr().out
    assert not (tmp_path / ".androidctl").exists()


def test_failed_wait_keeps_the_default_current_page(tmp_path, capsys):
    raw = tree()
    raw["nodes"].append(
        node("e16", "text", "Other current content", clickable=False, actions=[])
    )
    raw["partial"] = True
    raw["missing"] = [{"reason": "nodeLimit"}]
    result = Result(
        command="wait",
        result="failed",
        data={"predicate": {"condition": "gone", "refs": ["e15"], "complete": False}},
    )
    execution = deliver_and_print(
        result,
        observation(raw),
        command="wait",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert "Other current content" in execution.body
    assert "Pay & finish" in execution.body
    assert read_body(Path(result.data["snapshotPath"])) == execution.body
    assert "Other current content" in capsys.readouterr().out
    assert result.result == "failed"


@pytest.mark.parametrize("loading", [None, False, True])
def test_receipt_only_reports_positive_loading_facts(capsys, loading):
    result = completed("snapshot", {} if loading is None else {"loading": loading})
    ui_output.result_line(result, "snapshot", Output())
    output = capsys.readouterr().out
    receipt = parse_result_line(output)
    assert ("loading detected" in receipt["notes"]) is (loading is True)
    assert "loading" not in receipt
    assert "ready" not in output


@pytest.mark.parametrize(
    ("command", "args", "view"),
    [
        ("snapshot", {}, View()),
        ("snapshot", {}, View(all_nodes=True)),
        ("snapshot", {}, View(boxes=True)),
        ("snapshot", {"screenshot": True}, View()),
        ("tap", {"x": 1, "y": 1}, View()),
        ("click", {"ref": "e15", "touch": True}, View()),
    ],
)
def test_text_keeps_capture_and_shows_bounds_only_when_requested(command, args, view):
    raw = tree()
    raw.update(
        startedMs=90,
        display={"width": 1080, "height": 1920, "rotation": 0, "interactive": False},
    )
    raw["nodes"][0]["bounds"] = [10, 20, 30, 40]
    raw["windows"][0]["bounds"] = [0, 0, 1080, 1920]
    original = deepcopy(raw)
    rendered = ui_client.render_observation(
        observation(raw),
        view,
        {"command": command, "args": args},
        source={"capture": "worker:7"},
        image=None,
    )
    metadata = body_metadata(rendered.body)
    assert metadata["source"]["capture"] == "worker:7"
    assert "args" not in metadata
    assert "command" not in metadata
    facts = metadata["snapshotFacts"]
    assert "startedMs" not in facts
    assert "display" not in facts
    assert one_line(rendered.body, "button").get("box") == (
        [10, 20, 30, 40] if view.boxes else None
    )
    if view.boxes:
        assert one_line(rendered.body, "window")["box"] == [0, 0, 1080, 1920]
    raw_rendered = ui_client.render_observation(
        observation(raw),
        View(raw=True),
        {"command": command},
        source={"capture": "worker:7"},
        image=None,
    )
    assert json.loads(raw_rendered.body) == observation(original)
    assert raw == original


def deliver_snapshot(result, source, view, *, as_json=False, session="default"):
    deliver_and_print(
        result,
        observation(source),
        view=view,
        command="snapshot",
        context=CliOptions(None, session, as_json, workspace_root=Path.cwd()),
    )


@pytest.mark.parametrize("state", ["protected", "rootUnavailable", "sourceUnknown"])
def test_directory_only_text_reports_content_state_and_raw_preserves_source(
    tmp_path, capsys, state
):
    observed = observation(tree())
    directory_source = {
        "target": {"displayId": 0},
        "connection": 7,
        "sequence": 18,
        "startedMs": 200,
        "finishedMs": 220,
    }
    observed["windows"]["source"] = directory_source
    observed["windows"]["windows"][0]["content"] = {"state": state}
    observed["tree"] = None
    observed["artifacts"]["tree"] = {"state": "unavailable", "code": state}
    result = Result(
        command="snapshot",
        result="failed",
        reason=state,
        data={"capture": "c18", "artifacts": observed["artifacts"]},
    )
    deliver_and_print(
        result,
        observed,
        deadline=time.monotonic() + 5,
        command="snapshot",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    capsys.readouterr()
    body = read_body(Path(result.data["snapshotPath"]))
    metadata = body_metadata(body)
    assert metadata["source"]["capture"] == "c18"
    assert "windowsSource" not in metadata
    raw_rendered = ui_client.render_observation(
        observed,
        View(raw=True),
        {},
        source={"capture": "c18"},
        image=None,
    )
    assert json.loads(raw_rendered.body)["windows"]["source"] == directory_source
    assert (
        not {"connection", "sequence", "startedMs", "finishedMs", "target"}
        & metadata["snapshotFacts"].keys()
    )
    assert "image" not in metadata
    assert one_line(body, "screen").get("content") == state
    assert not any(kind == "window" for kind, _ in body_lines(body))
    assert result.result == "failed"


def test_tree_lines_omits_title_when_directory_delivery_fails(tmp_path, capsys):
    observed = observation(tree())
    observed["windows"] = None
    observed["artifacts"]["windows"] = {
        "state": "unavailable",
        "code": "captureMismatch",
    }
    result = completed(
        "snapshot", {"capture": "c7", "artifacts": observed["artifacts"]}
    )
    deliver_and_print(
        result,
        observed,
        deadline=time.monotonic() + 5,
        command="snapshot",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    capsys.readouterr()
    body = read_body(Path(result.data["snapshotPath"]))
    screen = body_lines(body)
    assert "title" not in one_line(screen, "screen")
    assert "windowsSource" not in body_metadata(body)
    assert one_line(screen, "scope").get("window") == 12
    assert one_line(screen, "button").get("ref") == "e15"
    assert body_metadata(body)["source"]["capture"] == "c7"
    assert result.data["snapshotConnection"] == observed["tree"]["source"]["connection"]
    assert result.result == "failed"
    assert result.exit_code() == 1


@pytest.mark.parametrize("as_json", [False, True])
def test_observation_files_preserve_body_source_and_missing_facts(
    monkeypatch, tmp_path, capsys, as_json
):
    monkeypatch.chdir(tmp_path)
    facts = {
        "capture": "worker:9",
        "snapshotSequence": 7,
        "snapshotSampleMs": 100,
        "snapshotBeforeAction": False,
        "snapshotCached": False,
        "snapshotAgeMs": 10,
    }
    result = completed("snapshot", dict(facts))
    view = ui_client.View()
    raw = tree()
    raw.update(partial=True, missing=[{"reason": "budget", "window": 12}], connection=3)
    raw["nodes"][0]["unavailable"] = [{"field": "description", "reason": "truncated"}]
    deliver_and_print(
        result,
        observation(raw),
        view=view,
        command="snapshot",
        invocation={"command": "snapshot", "args": {"window": 12}},
        context=CliOptions(None, "default", as_json, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert result.result == "done"
    path = tmp_path / result.data["snapshotPath"]
    saved = read_body(path)
    if as_json:
        assert "\nscreen " not in output
        assert "\nandroidctl {" not in output
        wire = json.loads(output)
        assert "snapshot" not in wire["data"]
        assert "snapshotFacts" not in wire["data"]
    else:
        assert printed_body(output) == saved
        assert (
            parse_result_line(output)["observationWarning"]
            == "partial; missingRecords=1; unavailable=1"
        )
    metadata = body_metadata(saved)
    assert one_line(saved, "button").get("ref") == "e15"
    assert path.suffix == ".txt"
    assert metadata["source"] == {"capture": "worker:9"}
    assert {key: result.data[key] for key in facts} == facts
    assert result.data["snapshotConnection"] == 3
    assert metadata["snapshotFacts"] == {
        "partial": True,
        "missingRecords": 1,
        "unavailable": 1,
    }
    raw_rendered = ui_client.render_observation(
        observation(raw),
        View(raw=True),
        {},
        source=facts,
        image=None,
    )
    assert json.loads(raw_rendered.body) == observation(raw)


def test_raw_observation_file_preserves_original_tree(monkeypatch, tmp_path, capsys):
    monkeypatch.chdir(tmp_path)
    raw = tree()
    raw.update(partial=True, missing=[{"reason": "budget", "window": 12}])
    result = completed("snapshot")
    deliver_snapshot(result, raw, View(raw=True), as_json=True)
    output = json.loads(capsys.readouterr().out)
    assert result.result == "done"
    assert "snapshot" not in output["data"]
    assert "snapshotFacts" not in output["data"]
    path = tmp_path / result.data["snapshotPath"]
    assert path.suffix == ".json"
    assert json.loads(path.read_bytes()) == observation(raw)


def test_detailed_lines_keep_raw_and_invocation_inputs_unchanged():
    raw = tree()
    raw.update(
        startedMs=90,
        selectionScope={},
        partial=False,
        missing=[],
        connection=3,
        display={
            "interactive": True,
            "deepIdle": False,
            "userId": 0,
            "displayId": 0,
            "displayState": 2,
            "keyguardShowing": False,
            "keyguardSecure": False,
            "deviceLocked": False,
            "sampleMs": 100,
            "width": 1080,
            "height": 2400,
            "rotation": 0,
        },
    )
    invocation = {
        "command": "snapshot",
        "args": {
            "timeoutMs": 5000,
            "settleMs": 1500,
            "screenshot": False,
            "scope": {},
            "cached": False,
            "query": "Pay",
            "renderRef": "e15",
            "all": True,
            "boxes": True,
        },
    }
    source = {
        "capture": "worker:9",
        "snapshotCached": False,
        "snapshotBeforeAction": False,
        "snapshotAgeMs": 0,
    }
    original = deepcopy((raw, invocation, source))
    rendered = ui_client.render_observation(
        observation(raw), View(all_nodes=True), invocation, source=source, image=None
    )
    metadata = body_metadata(rendered.body)
    assert metadata["source"] == {"capture": "worker:9"}
    assert metadata["snapshotFacts"] == {}
    assert rendered.facts["snapshotCompleteness"] == {
        "partial": False,
        "missingRecords": 0,
        "unavailableNodeCount": 0,
        "incompleteParents": 0,
        "offscreenIncompleteParents": 0,
    }
    raw_rendered = ui_client.render_observation(
        observation(raw), View(raw=True), invocation, source=source, image=None
    )
    assert json.loads(raw_rendered.body) == observation(original[0])
    assert (raw, invocation, source) == original
    no_args = ui_client.render_observation(
        observation(raw), View(), {"command": "snapshot"}, source=source, image=None
    )
    assert "args" not in body_metadata(no_args.body)


@pytest.mark.parametrize(
    ("display", "finished"),
    [
        ({"sampleMs": 99}, 100),
        ({"sampleMs": 100}, None),
        ({}, None),
        (
            {"sampleMs": None, "interactive": None, "interactiveError": "failed"},
            100,
        ),
        (
            {"displayId": 0, "displayState": 2, "displayError": "unavailable"},
            100,
        ),
        (
            {
                "interactive": False,
                "deepIdle": True,
                "userId": 10,
                "displayId": 2,
                "displayState": 1,
                "keyguardShowing": True,
                "keyguardSecure": True,
                "deviceLocked": True,
            },
            100,
        ),
    ],
)
def test_short_text_leaves_nondefault_unavailable_and_unreported_facts_in_raw(
    display, finished
):
    raw = tree()
    raw.update(display=display, selectionScope=None, partial=None)
    if finished is None:
        del raw["finishedMs"]
    else:
        raw["finishedMs"] = finished
    invocation = {
        "command": "snapshot",
        "args": {
            "timeoutMs": 5000.0,
            "settleMs": None,
            "screenshot": 0,
            "scope": {"window": 12},
        },
    }
    source = {"snapshotCached": None, "snapshotBeforeAction": True}
    rendered = ui_client.render_observation(
        observation(raw), View(all_nodes=True), invocation, source=source, image=None
    )
    metadata = body_metadata(rendered.body)
    assert metadata["source"] == source
    assert metadata["snapshotFacts"] == {}
    raw_rendered = ui_client.render_observation(
        observation(raw),
        View(raw=True),
        invocation,
        source=source,
        image=None,
    )
    assert json.loads(raw_rendered.body) == observation(raw)
    assert json.loads(raw_rendered.body)["tree"]["display"] == display


@pytest.mark.parametrize("all_nodes", [False, True])
@pytest.mark.parametrize(
    ("display", "expected"),
    [
        ({}, {}),
        (
            {
                "interactive": True,
                "keyguardSecure": True,
                "displayId": 0,
                "displayState": 2,
            },
            {},
        ),
        ({"keyguardShowing": True}, {"mainLocked": True}),
        (
            {
                "interactive": False,
                "deviceLocked": True,
                "displayId": 0,
                "displayState": 1,
            },
            {"mainLocked": True, "mainInteractive": False, "displayOff": "display0"},
        ),
        (
            {
                "interactive": False,
                "keyguardShowing": True,
                "displayId": 7,
                "displayState": 2,
            },
            {"mainLocked": True, "mainInteractive": False},
        ),
        (
            {"interactive": True, "displayId": 7, "displayState": 1},
            {"displayOff": "display7"},
        ),
        (
            {
                "interactive": None,
                "keyguardShowing": None,
                "displayId": None,
                "displayState": 1,
            },
            {},
        ),
    ],
)
def test_screen_marks_only_known_main_lock_and_target_power_facts(
    tmp_path, capsys, all_nodes, display, expected
):
    raw = tree()
    raw["display"] = display
    before = deepcopy(raw)
    result = completed("snapshot")
    execution = deliver_and_print(
        result,
        observation(raw),
        view=View(all_nodes=all_nodes),
        deadline=time.monotonic() + 5,
        command="snapshot",
        invocation={"command": "snapshot"},
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
    )
    screen = one_line(execution.body, "screen")
    assert {
        key: screen[key]
        for key in ("mainLocked", "mainInteractive", "displayOff")
        if key in screen
    } == expected
    assert "keyguardSecure" not in screen
    assert execution.body in capsys.readouterr().out
    assert read_body(Path(result.data["snapshotPath"])) == execution.body
    raw_rendered = ui_client.render_observation(
        observation(raw), View(raw=True), {}, source={}, image=None
    )
    assert json.loads(raw_rendered.body) == observation(before)
    assert raw == before


def test_text_omits_image_shape_and_raw_keeps_independent_geometry():
    identity = {
        "matrix": [1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0],
        "magnification": [1.0, 0.0, 0.0],
    }
    translated = {**identity, "matrix": [1, 0, 12, 0, 1, 34, 0, 0, 1]}
    windows = [
        {"id": 12, "active": False, "focused": False, "transformation": identity},
        {"id": 13, "active": True, "transformation": translated},
        {"id": 14, "transformation": {"matrix": identity["matrix"]}},
        {"id": 15, "transformation": {"magnification": identity["magnification"]}},
        {"id": 16, "transformation": None, "transformationError": "unavailable"},
    ]
    image = {
        "at": 101,
        "width": 720,
        "height": 1600,
        "mappingKnown": False,
        "mappingError": "geometry changed",
        "shape": {
            "displayId": 0,
            "userId": 0,
            "interactive": True,
            "keyguardShowing": False,
            "keyguardSecure": False,
            "deviceLocked": False,
            "width": 720,
            "height": 1600,
            "rotation": 1,
            "windows": windows,
            "magnification": {"mode": 2, "activated": False, "scale": 1.0},
        },
    }
    original = deepcopy(image)
    raw = tree()
    raw["display"] = {"width": 1080, "height": 2400, "rotation": 0}
    observed = observation(raw, image=image)
    rendered = ui_client.render_observation(
        observed, View(), {"command": "snapshot"}, source={}, image=image
    )
    metadata = body_metadata(rendered.body)
    assert metadata["image"] == {
        key: value for key, value in original.items() if key != "shape"
    }
    raw_rendered = ui_client.render_observation(
        observed,
        View(raw=True),
        {},
        source={},
        image=image,
    )
    saved = json.loads(raw_rendered.body)
    assert saved["image"] == original
    assert saved["tree"]["display"] == raw["display"]
    assert saved["image"]["shape"]["windows"][1]["transformation"] == translated
    assert image == original


@pytest.mark.parametrize(
    "shape",
    [
        None,
        {
            "displayId": None,
            "displayIdError": "unavailable",
            "userId": 10,
            "interactive": False,
            "keyguardShowing": True,
            "keyguardSecure": None,
            "deviceLocked": True,
        },
    ],
)
def test_text_omits_image_shape_without_changing_raw_null_and_error_facts(shape):
    image = {"shape": shape, "mappingKnown": False, "mappingError": "unavailable"}
    observed = observation(tree(), image=image)
    rendered = ui_client.render_observation(
        observed, View(), {"command": "snapshot"}, source={}, image=image
    )
    assert body_metadata(rendered.body)["image"] == {
        "mappingKnown": False,
        "mappingError": "unavailable",
    }
    raw_rendered = ui_client.render_observation(
        observed,
        View(raw=True),
        {},
        source={},
        image=image,
    )
    assert json.loads(raw_rendered.body)["image"] == image


@pytest.mark.parametrize(
    ("view", "refs", "matches"),
    [
        (
            View(),
            {"e15", "e16"},
            None,
        ),
        (
            View(ref="e16"),
            {"e16"},
            None,
        ),
        (
            View(query="Branch"),
            {"e15"},
            1,
        ),
        (
            View(query="absent"),
            set(),
            0,
        ),
        (
            View(all_nodes=True),
            {"e15", "e16", "e18"},
            None,
        ),
    ],
)
def test_short_gap_count_and_complete_raw_are_independent_of_reading_refs(
    view, refs, matches
):
    raw = tree()
    raw["nodes"] = [
        node("e15", name="Branch"),
        node("e16", name="Child", parent="e15"),
        node("e17", "text", "Plain", clickable=False),
        node("e18", name="Hidden", visible=False),
        node("e19", name="Unavailable", refAvailable=False, refReason="incomplete"),
    ]
    raw.update(
        partial=True,
        missing=[
            {"ref": "e15", "unreadChildren": 0, "unavailableChildren": 2},
            {"ref": "e16", "unreadChildren": 3, "unavailableChildren": 0},
            {"ref": "e17", "unreadChildren": 4, "reason": "repeatedSource"},
            {"ref": "e18", "unavailableChildren": 5, "reason": "repeatedSource"},
            {"ref": "e19", "unreadChildren": 6, "unavailableChildren": 0},
            {"reason": "collectionLimit", "unreadChildren": 0},
            {"reason": "collectionLimit"},
        ],
    )
    original = deepcopy(raw)
    rendered = ui_client.render_observation(
        observation(raw), view, {"command": "snapshot"}, source={}, image=None
    )
    metadata = body_metadata(rendered.body)
    screen = body_lines(rendered.body)
    assert refs == {
        attrs["ref"] for kind, attrs in screen if kind != "omission" and "ref" in attrs
    }
    facts = metadata["snapshotFacts"]
    assert facts == {"partial": True, "missingRecords": 7}
    assert rendered.facts["snapshotCompleteness"]["missingRecords"] == 7
    assert rendered.facts.get("matches") == matches
    assert one_line(screen, "screen").get("unreadable") is True
    raw_rendered = ui_client.render_observation(
        observation(raw),
        View(raw=True, query=view.query),
        {"command": "snapshot"},
        source={},
        image=None,
    )
    assert json.loads(raw_rendered.body) == observation(original)
    assert original == raw
    assert raw_rendered.facts.get("matches") == matches


def test_short_gap_count_keeps_zero_child_counts_in_raw():
    raw = tree()
    raw["missing"] = [{"ref": "e15", "unreadChildren": 0, "unavailableChildren": 0}]
    rendered = ui_client.render_observation(
        observation(raw), View(), {"command": "snapshot"}, source={}, image=None
    )
    facts = body_metadata(rendered.body)["snapshotFacts"]
    assert facts == {"missingRecords": 1}
    raw_rendered = ui_client.render_observation(
        observation(raw),
        View(raw=True),
        {},
        source={},
        image=None,
    )
    assert json.loads(raw_rendered.body)["tree"]["missing"] == [
        {"ref": "e15", "unreadChildren": 0, "unavailableChildren": 0}
    ]


def test_parent_gap_counts_use_the_complete_raw_tree_even_for_a_ref_view():
    raw = tree()
    raw["nodes"] = [
        node("e15", childrenIncomplete=True, missingChildIndex=0),
        node("e16", parent="e15"),
        node("e17", visible=False, childrenIncomplete=True, missingChildIndex=3),
    ]
    raw.update(
        partial=True, missing=[{"ref": "e15"}, {"ref": "e17"}, {"reason": "budget"}]
    )
    observed = observation(raw)
    original = deepcopy(observed)
    rendered = ui_client.render_observation(
        observed, View(ref="e15"), {"command": "snapshot"}, source={}, image=None
    )
    assert body_metadata(rendered.body)["snapshotFacts"] == {
        "partial": True,
        "missingRecords": 3,
        "incompleteParents": 2,
        "offscreenIncompleteParents": 1,
    }
    rows = [attrs for role, attrs in body_lines(rendered.body) if role == "button"]
    assert rows[0]["childrenIncomplete"] is True
    assert rows[0]["missingChildIndex"] == 0
    assert not any(attrs.get("ref") == "e17" for attrs in rows)
    saved_raw = ui_client.render_observation(
        observed, View(raw=True), {}, source={}, image=None
    )
    assert json.loads(saved_raw.body) == original
    assert observed == original


def test_large_observation_body_is_saved_without_stdout_dump(
    monkeypatch, tmp_path, capsys
):
    monkeypatch.chdir(tmp_path)
    raw = tree()
    name = "Long title " * 1000
    raw["nodes"][0]["view"]["name"] = name
    result = completed("snapshot")
    deliver_snapshot(result, raw, View(print_body=False))
    output = capsys.readouterr().out
    assert result.result == "done"
    assert "Long title " not in output
    saved = read_body(tmp_path / result.data["snapshotPath"])
    assert name in saved
    assert one_line(saved, "button").get("name") == name


@pytest.mark.parametrize("save_fails", [False, True])
def test_large_explicit_out_requires_its_file_when_stdout_is_a_summary(
    monkeypatch, tmp_path, capsys, save_fails
):
    raw = tree()
    raw["nodes"][0]["view"]["name"] = "显式输出正文" * 5000
    destination = tmp_path / "large.txt"
    if save_fails:

        def failed_write(directory, name, body):
            assert directory == destination.parent
            assert name == destination.name
            assert len(body) > ui_client.DEFAULT_BODY_BYTES
            raise OSError("Explicit observation write failed")

        monkeypatch.setattr(ui_client, "create", failed_write)
    result = completed("snapshot", {"capture": "explicit:7"})
    execution = deliver_and_print(
        result,
        observation(raw),
        view=View(out=destination),
        command="snapshot",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(snapshot=destination),
    )
    output = capsys.readouterr().out
    assert len(execution.body.encode("utf-8")) > ui_client.DEFAULT_BODY_BYTES
    assert execution.summary is not None
    assert printed_body(output) == execution.summary
    assert "Observation exceeds" in output
    assert raw["nodes"][0]["view"]["name"] not in output
    assert result.result == ("failed" if save_fails else "done")
    assert result.exit_code() == (1 if save_fails else 0)
    if save_fails:
        assert result.reason == "Explicit observation write failed"
        assert result.data["snapshotError"] == result.reason
        assert "snapshotPath" not in result.data
        assert not destination.exists()
    else:
        assert result.data["snapshotPath"] == str(destination)
        assert destination.read_bytes() == execution.body.encode("utf-8")
    assert not list(tmp_path.glob(".androidctl/snapshots/*"))


def test_history_warning_keeps_delivered_observation(monkeypatch, tmp_path, capsys):
    monkeypatch.chdir(tmp_path)
    save = history.save

    def warning(*args, **kwargs):
        return save(*args, **kwargs)._replace(warning="old history cleanup failed")

    monkeypatch.setattr(history, "save", warning)
    result = completed(
        "snapshot",
        {
            "snapshotSequence": 7,
            "capture": "worker:8",
            "context": {"deviceId": "phone", "session": "task"},
        },
    )
    source = tree()
    source.update(connection=5)
    result.data["context"] = call_context(
        CliOptions("phone", "task", False, tmp_path), BoundDevice("phone", "args")
    )
    deliver_snapshot(result, source, View(), session="task")
    assert result.result == "done"
    saved = read_body(tmp_path / result.data["snapshotPath"])
    metadata = body_metadata(saved)
    assert metadata["source"]["capture"] == "worker:8"
    assert result.data["snapshotSequence"] == 7
    assert one_line(saved, "button").get("ref") == "e15"
    assert (
        parse_result_line(capsys.readouterr().out, include_details=True)[
            "historyCleanupError"
        ]
        == "old history cleanup failed"
    )


def test_printed_observation_survives_a_blocked_automatic_file(
    monkeypatch, tmp_path, capsys
):
    monkeypatch.chdir(tmp_path)
    blocker = tmp_path / ".androidctl"
    blocker.write_text("owned blocker")
    result = completed("snapshot")
    deliver_snapshot(result, tree(), View())
    assert result.result == "done"
    assert result.exit_code() == 0
    assert "snapshotPath" not in result.data
    assert "snapshotError" in parse_result_line(
        capsys.readouterr().out, include_details=True
    )
    assert "Cache path is not a directory" in result.data["snapshotError"]
    assert read_body(blocker) == "owned blocker"


@pytest.mark.parametrize("explicit_print", [False, True])
def test_unsaved_old_tree_requires_explicit_print_for_stdout_delivery(
    tmp_path, monkeypatch, capsys, explicit_print
):
    monkeypatch.setattr(history, "MAX_FILES", 0)
    result = completed("click", {"dispatchStarted": True, "snapshotBeforeAction": True})
    execution = deliver_and_print(
        result,
        observation(tree()),
        view=View(print_body=True if explicit_print else None),
        command="click",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert result.result == "done"
    assert result.exit_code() == (0 if explicit_print else 1)
    assert "snapshotPath" not in result.data
    assert ("full observation follows in stdout" in output) is explicit_print
    diagnostic = "snapshotError=" + json.dumps(result.data["snapshotError"]) + "\n"
    assert printed_body(output) == diagnostic + (
        execution.body if explicit_print else ""
    )


@pytest.mark.parametrize("command", ["snapshot", "find"])
@pytest.mark.parametrize(
    ("label", "omitted"),
    [
        ("metadata:tag,release", False),
        ("data:text/plain;base64,aGVsbG8=", True),
        ("DATA:text/plain;base64,aGVsbG8=", True),
    ],
)
def test_unsaved_observation_requires_stdout_to_preserve_its_complete_body(
    tmp_path, monkeypatch, capsys, command, label, omitted
):
    monkeypatch.setattr(history, "MAX_FILES", 0)
    raw = tree()
    raw["nodes"][0]["view"]["name"] = label
    result = completed(command)
    execution = deliver_and_print(
        result,
        observation(raw),
        view=View(query=label if command == "find" else None),
        command=command,
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert "snapshotPath" not in result.data
    assert execution.body is not None
    assert label in execution.body
    if omitted:
        assert result.result == "failed"
        assert result.exit_code() == 1
        assert "full observation follows in stdout" not in output
        assert "aGVsbG8=" not in printed_body(output)
        assert label.partition(",")[0] + ",[omitted]" in printed_body(output)
    else:
        assert result.result == "done"
        assert result.exit_code() == 0
        assert "full observation follows in stdout" in output
        diagnostic = "snapshotError=" + json.dumps(result.data["snapshotError"]) + "\n"
        assert printed_body(output) == diagnostic + execution.body


@pytest.mark.parametrize("command", ["snapshot", "find", "click", "wait"])
@pytest.mark.parametrize("mode", ["text", "json", "no-print"])
@pytest.mark.parametrize("failure", ["permissions", "directory", "quota"])
def test_automatic_observation_save_failure_depends_only_on_delivery_mode(
    tmp_path, monkeypatch, capsys, command, mode, failure
):
    directory = tmp_path / ".androidctl"
    detail = f"Cannot tighten private directory {directory}: access denied"

    def denied(*args, **kwargs):
        raise Fault("privatePermissionsRepair", detail)

    if failure == "permissions":
        monkeypatch.setattr(history, "save", denied)
    elif failure == "directory":
        directory.write_text("owned blocker")
        detail = "Cache path is not a directory"
    else:
        monkeypatch.setattr(history, "MAX_FILES", 0)
        detail = "quota"
    result = completed(command)
    if command == "wait":
        result.data["predicate"] = {
            "condition": "selector",
            "refs": ["e15"],
            "sequence": 7,
        }
    deliver_and_print(
        result,
        observation(tree()),
        view=View(print_body=False if mode == "no-print" else None),
        command=command,
        context=CliOptions(None, "task", mode == "json", workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert "snapshotPath" not in result.data
    assert detail in result.data["snapshotError"]
    assert not {"historyError", "snapshotWarning"} & result.data.keys()
    if mode == "text":
        assert result.result == "done"
        assert result.exit_code() == 0
        assert "snapshotError" in parse_result_line(output, include_details=True)
        assert "full observation follows in stdout" in output
        assert one_line(printed_body(output), "button")["ref"] == "e15"
    else:
        assert result.result == (
            "failed" if command in {"snapshot", "find"} else "done"
        )
        assert result.exit_code() == 1
        assert "snapshotWarning" not in result.data
        assert "Pay & finish" not in output
        if mode == "json":
            assert Result.model_validate(json.loads(output)).exit_code() == 1


@pytest.mark.parametrize("command", ["snapshot", "screenshot", "click"])
def test_unrepairable_workspace_cannot_replace_requested_image_with_text(
    tmp_path, monkeypatch, capsys, command
):
    def denied(*args, **kwargs):
        raise Fault(
            "privatePermissionsRepair", "Cannot tighten private directory: denied"
        )

    monkeypatch.setattr(history, "save", denied)
    result = completed(command, {"image": {"mimeType": "image/png"}})
    deliver_and_print(
        result,
        observation(tree()),
        png=b"image bytes",
        command=command,
        invocation={"command": command, "args": {"screenshot": True}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert "Pay & finish" in capsys.readouterr().out
    assert result.exit_code() == 1
    assert "imagePath" not in result.data
    assert "Cannot tighten private directory" in result.data["imageError"]


def test_printed_body_does_not_replace_failed_explicit_out(tmp_path, capsys):
    blocker = tmp_path / "blocked"
    blocker.write_bytes(b"preserve")
    path = blocker / "observation.txt"
    result = completed("snapshot")
    deliver_and_print(
        result,
        observation(tree()),
        view=View(out=path),
        command="snapshot",
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(snapshot=path),
    )
    assert "Pay & finish" in capsys.readouterr().out
    assert result.result == "failed"
    assert result.exit_code() == 1
    assert "snapshotPath" not in result.data
    assert blocker.read_bytes() == b"preserve"


@pytest.mark.parametrize("command", ["snapshot", "find"])
def test_printed_raw_body_still_requires_its_file(tmp_path, monkeypatch, command):
    monkeypatch.setattr(history, "MAX_FILES", 0)
    result = completed(command)
    deliver_and_print(
        result,
        observation(tree()),
        view=View(raw=True),
        command=command,
        invocation={"command": command},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert result.result == "failed"
    assert result.exit_code() == 1
    assert "snapshotPath" not in result.data
    assert "snapshotWarning" not in result.data


def test_permission_warning_does_not_hide_failed_stdout(tmp_path, monkeypatch):
    def denied(*args, **kwargs):
        raise Fault(
            "privatePermissionsRepair", "Cannot tighten private directory: denied"
        )

    monkeypatch.setattr(history, "save", denied)
    result = completed("snapshot")
    execution = ui_client.deliver(
        result,
        observation(tree()),
        None,
        View(),
        time.monotonic() + 3,
        command="snapshot",
        invocation={"command": "snapshot", "args": {}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(),
    )
    assert result.exit_code() == 0
    with monkeypatch.context() as output:
        output.setattr(sys, "stdout", BrokenStream())
        ui_client.print_delivery(
            execution, output=Output(), command="snapshot", as_json=False
        )
    assert result.result == "failed"
    assert result.exit_code() == 1
    assert "stdout: broken output" in result.data["deliveryError"]


@pytest.mark.parametrize("cache_available", [False, True])
def test_rejected_before_action_timing_is_hidden_without_a_page(
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
    capsys: pytest.CaptureFixture[str],
    cache_available: bool,
) -> None:
    monkeypatch.chdir(tmp_path)
    if not cache_available:
        (tmp_path / ".androidctl").write_text("owned blocker")
    result = Result(
        command="click e1",
        result="not sent",
        data={"dispatchStarted": False, "snapshotBeforeAction": True},
    )
    deliver_and_print(
        result,
        observation(tree()),
        view=ui_client.View(print_body=False),
        command="click",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert len(output.splitlines()) == 7
    assert "timing" not in parse_result_line(output)
    assert "snapshotPath" not in result.data
    assert "historyError" not in result.data
    assert "snapshotError" not in result.data
    assert result.result == "not sent"
    assert result.exit_code() == 2


@pytest.mark.parametrize("cutoff", ["sampleLimit", "request", "observation"])
def test_collection_cutoff_is_visible_in_text_and_preserved_in_raw(cutoff):
    raw = tree()
    raw.update(partial=True, collectionCutoff=cutoff)
    raw["missing"] = [{"reason": "collectionLimit", "window": 12}]
    original = deepcopy(raw)
    observed = observation(raw)
    rendered = ui_client.render_observation(
        observed, View(), {"command": "snapshot"}, source={}, image=None
    )
    assert body_metadata(rendered.body)["snapshotFacts"]["collectionCutoff"] == cutoff
    raw_rendered = ui_client.render_observation(
        observed, View(raw=True), {"command": "snapshot"}, source={}, image=None
    )
    assert json.loads(raw_rendered.body) == observed
    assert json.loads(raw_rendered.body)["tree"]["collectionCutoff"] == cutoff
    assert raw == original


@pytest.mark.parametrize("mode", ["text", "raw", "no-print", "out", "large"])
def test_repair_refusal_delivers_its_current_tree_with_normal_file_and_body_rules(
    tmp_path, capsys, mode
):
    raw = tree()
    if mode == "large":
        raw["nodes"][0]["view"]["name"] = "修复后的当前样本" * 5000
    observed = observation(raw)
    result = Result(
        command="click",
        result="not sent",
        data={"freshRepair": True, "dispatchStarted": False, "capture": "repair:7"},
    )
    explicit = tmp_path / "repair.txt" if mode == "out" else None
    execution = deliver_and_print(
        result,
        observed,
        view=View(raw=mode == "raw", print_body=False if mode == "no-print" else None),
        command="click",
        invocation={"command": "click", "args": {"ref": "e1"}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(snapshot=explicit),
    )
    output = capsys.readouterr().out
    assert parse_result_line(output)["timing"] == "ref-repair"
    assert result.exit_code() == 2
    assert result.result == "not sent"
    saved = Path(result.data["snapshotPath"])
    assert read_body(saved) == execution.body
    if explicit is not None:
        assert saved == explicit
    if mode == "raw":
        assert json.loads(execution.body) == observed
    else:
        source = body_metadata(execution.body)["source"]
        assert source == {"capture": "repair:7", "freshRepair": True}
        assert "snapshotBeforeAction" not in source
    if mode == "large":
        assert len(execution.body.encode("utf-8")) > ui_client.DEFAULT_BODY_BYTES
        assert execution.summary is not None
        assert printed_body(output) == execution.summary
    elif mode == "no-print":
        assert len(output.splitlines()) == 7
    else:
        assert printed_body(output) == execution.body


@pytest.mark.parametrize("failure", ["save", "render", "stdout"])
def test_repair_refusal_keeps_not_sent_and_exit_two_when_delivery_fails(
    monkeypatch, tmp_path, capsys, failure
):
    if failure == "save":

        def fail_save(*args, **kwargs):
            raise OSError("repair tree save denied")

        monkeypatch.setattr(history, "save", fail_save)
    elif failure == "render":

        def fail_render(*args, **kwargs):
            raise Fault("snapshotInvalid", "repair tree render failed")

        monkeypatch.setattr(ui_view, "project", fail_render)
    result = Result(command="click", result="not sent", data={"freshRepair": True})
    execution = ui_client.deliver(
        result,
        observation(tree()),
        None,
        View(),
        time.monotonic() + 3,
        command="click",
        invocation={"command": "click", "args": {}},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(),
    )
    if failure == "stdout":
        monkeypatch.setattr(sys, "stdout", BrokenStream())
    ui_client.print_delivery(execution, output=Output(), command="click", as_json=False)
    assert result.result == "not sent"
    assert result.exit_code() == 2
    error_field = "deliveryError" if failure == "stdout" else "snapshotError"
    assert result.data[error_field]
    if failure != "stdout":
        assert error_field + "=" in capsys.readouterr().out


@pytest.mark.parametrize("saved", [False, True])
@pytest.mark.parametrize("state", ["done", "UNKNOWN", "not sent"])
@pytest.mark.parametrize("as_json", [False, True])
def test_only_undelivered_primary_snapshot_downgrades_done(
    monkeypatch, tmp_path, saved, state, as_json
):
    monkeypatch.chdir(tmp_path)
    if not saved:
        (tmp_path / ".androidctl").write_text("owned blocker")
    monkeypatch.setattr(sys, "stdout", BrokenStream())
    result = Result(command="snapshot", result=state)
    deliver_snapshot(result, tree(), ui_client.View(), as_json=as_json)
    expected = "failed" if state == "done" and not saved else state
    assert result.result == expected
    assert (
        result.exit_code()
        == {"done": 1, "failed": 1, "not sent": 2, "UNKNOWN": 3}[expected]
    )
    assert "deliveryError" in result.data
    assert bool(result.data.get("snapshotPath")) is saved


@pytest.mark.parametrize("operation", ["project", "screen", "header", "render"])
def test_presentation_program_error_preserves_the_known_action(
    monkeypatch, tmp_path, operation
):
    monkeypatch.chdir(tmp_path)

    def fail(*args, **kwargs):
        raise ValueError("program failure")

    monkeypatch.setattr(ui_view, operation, fail)
    result = completed("click", {"dispatchStarted": True, "capture": "known:1"})
    deliver_and_print(
        result,
        observation(tree()),
        deadline=time.monotonic() + 5,
        command="click",
        invocation={"command": "click"},
        context=CliOptions(None, "task", False, workspace_root=tmp_path),
    )
    assert result.result == "done"
    assert result.exit_code() == 1
    assert result.data["dispatchStarted"] is True
    assert result.data["capture"] == "known:1"
    assert "ValueError: program failure" in result.data["deliveryError"]


def test_malformed_observation_preserves_known_action_and_explicit_exit(
    monkeypatch, tmp_path, capsys
):
    monkeypatch.chdir(tmp_path)
    result = Result(
        command="click e1", result="done", exit=3, data={"dispatchStarted": True}
    )
    deliver_and_print(
        result,
        observation({"nodes": [], "windows": [], "scope": {}, "missing": None}),
        deadline=time.monotonic() + 1,
        command="click",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    receipt = parse_result_line(output, include_details=True)
    assert receipt["command"] == "click e1"
    assert receipt["result"] == "done"
    assert "dispatchStarted" not in receipt
    assert "snapshotError" in receipt
    assert "\nscreen " not in output
    assert "snapshotPath" not in result.data
    assert "snapshotCompleteness" not in result.data
    assert result.result == "done"
    assert result.exit_code() == 3


@pytest.mark.parametrize("selector", [False, True])
def test_fill_pi_omits_value_but_preserves_observed_body(
    tmp_path, monkeypatch, capsys, selector
):
    monkeypatch.chdir(tmp_path)
    value = "-5 secret value"
    tree = {
        "scope": [{"window": 1, "state": "full"}],
        "windows": [{"id": 1}],
        "keyboard": "hidden",
        "nodes": [
            {
                "ref": "e1",
                "refAvailable": True,
                "parent": None,
                "visible": True,
                "editable": True,
                "text": value,
                "view": {
                    "role": "textbox",
                    "name": "输入?>",
                    "nameConsumed": False,
                    "detail": "",
                    "nameComplete": True,
                    "detailComplete": True,
                },
                "row": {"complete": True},
            }
        ],
    }
    calls = []

    async def call(self, command, args):
        calls.append((command, args.copy()))
        return completed(command, {"capture": "test"})

    async def blob(self, capture, kind):
        return json.dumps(artifact_body(kind, tree)).encode(), {}

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    monkeypatch.setattr(ui_client.UiClient, "blob", blob)
    args = (
        ["fill", "--name", "输入?>", "--submit", "--", value]
        if selector
        else ["fill", "e1", "--", value]
    )
    result = CliRunner().invoke(cli.app, args)
    assert result.exit_code == 0, result.output
    assert calls[0][1]["value"] == value
    path = next((tmp_path / ".androidctl/snapshots").glob("*.txt"))
    saved = read_body(path)
    metadata_line = saved.splitlines()[0]
    assert value not in metadata_line
    assert '"value"' not in metadata_line
    assert printed_body(result.output) == "deviceSource=default\n" + saved
    assert one_line(saved, "textbox").get("value") == value


@pytest.mark.parametrize("command", ["snapshot", "screenshot"])
@pytest.mark.parametrize(
    ("original", "expected"),
    [("done", "failed"), ("not sent", "not sent"), ("UNKNOWN", "UNKNOWN")],
)
def test_missing_primary_artifact_does_not_rewrite_dispatch_facts(
    monkeypatch, command, original, expected
):
    async def call(self, method, args):
        return Result(
            command=method, result=original, data={"snapshotError": "controlled loss"}
        )

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    output = CliRunner().invoke(cli.app, [command])
    receipt = parse_result_line(output.output)
    assert receipt["command"] == command
    assert receipt["result"] == expected
    assert output.exit_code == {"failed": 1, "not sent": 2, "UNKNOWN": 3}[expected]
    assert "Do not repeat" not in output.output


def test_wait_matches_are_not_projected_from_a_different_cached_sample(
    capsys, tmp_path, monkeypatch
):
    monkeypatch.chdir(tmp_path)
    predicate = {
        "condition": "text",
        "field": "description",
        "matchedText": "Ready",
        "windowId": 20,
        "refs": ["e15"],
        "sequence": 8,
    }
    result = Result(
        command="wait",
        result="done",
        data={
            "predicate": predicate,
            "snapshotCached": True,
            "snapshotSequence": 7,
            "snapshotSampleMs": 100,
            "snapshotAgeMs": 50,
        },
    )
    deliver_and_print(
        result,
        observation(tree()),
        deadline=time.monotonic() + 1,
        command="wait",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    summary = parse_result_line(output)
    assert "cached" not in summary
    assert "sequence" not in summary
    assert "sample" not in summary
    assert summary["match"] == {
        "condition": "text",
        "field": "description",
        "matchedText": "Ready",
        "windowId": 20,
        "refs": ["e15"],
        "matches": 1,
    }
    assert result.data["predicate"] == predicate
    assert result.data["snapshotSequence"] == 7
    assert result.result == "done"
    assert result.exit_code() == 1
    assert "different samples" in result.data["snapshotError"]
    assert "snapshotPath" not in result.data
    assert "Pay & finish" not in output


def test_raw_json_does_not_require_reading_projection(monkeypatch, capsys, tmp_path):
    monkeypatch.chdir(tmp_path)

    def unavailable(*args, **kwargs):
        raise Fault("snapshotInvalid", "controlled projection failure")

    monkeypatch.setattr(ui_client.ui_view, "project", unavailable)
    result = Result(command="snapshot", result="done")
    deliver_and_print(
        result,
        observation(tree()),
        view=ui_client.View(raw=True),
        deadline=time.monotonic() + 1,
        command="snapshot",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    output = json.loads(capsys.readouterr().out)
    assert output["result"] == "done"
    assert "snapshot" not in output["data"]
    assert json.loads(
        (tmp_path / output["data"]["snapshotPath"]).read_bytes()
    ) == observation(tree())


@pytest.mark.parametrize(("all_nodes", "boxes"), [(False, False), (True, True)])
def test_lines_body_keeps_cached_source_with_json_stdout(
    tmp_path, monkeypatch, capsys, all_nodes, boxes
):
    monkeypatch.chdir(tmp_path)
    source = tree()
    source["nodes"] += [node("e16", "text", "Details", clickable=False, parent="e15")]
    source["nodes"].append(
        node(
            "e17",
            "textbox",
            "Search",
            editable=True,
            actions=[1, 2097152],
        )
    )
    source["nodes"][0]["bounds"] = [0, 1, 2, 3]
    facts = {
        "snapshotCached": True,
        "snapshotSequence": 7,
        "snapshotSampleMs": 100,
        "snapshotAgeMs": 30,
    }
    result = Result(command="snapshot", result="done", data=facts)
    deliver_snapshot(
        result,
        source,
        ui_client.View(all_nodes=all_nodes, boxes=boxes),
        as_json=True,
    )
    output = json.loads(capsys.readouterr().out)
    saved_body = tmp_path / output["data"]["snapshotPath"]
    saved = read_body(saved_body)
    metadata = body_metadata(saved)
    assert "sequence" not in metadata["snapshotFacts"]
    assert output["data"]["snapshotSequence"] == 7
    assert output["data"]["snapshotSampleMs"] == 100
    assert output["data"]["snapshotAgeMs"] == 30
    assert metadata["source"]["snapshotCached"] is True
    screen = body_lines(saved)
    assert one_line(screen, "textbox")["value"] == ""
    assert saved_body.suffix == ".txt"
    assert one_line(screen, "button").get("ref") == "e15"
    assert (one_line(screen, "button").get("box") is not None) is boxes


@pytest.mark.parametrize("format_name", ["lines", "raw-json"])
def test_depth_1024_preserves_complete_observation(
    capsys, tmp_path, monkeypatch, format_name
):
    monkeypatch.chdir(tmp_path)
    source = tree()
    source["nodes"] = [
        node(f"e{i}", "text", f"Node {i}", parent=f"e{i - 1}" if i else None)
        for i in range(1024)
    ]
    settings = threading.stack_size(), sys.getrecursionlimit()
    result = completed("snapshot")
    deliver_snapshot(
        result,
        source,
        ui_client.View(raw=format_name == "raw-json"),
        as_json=format_name != "lines",
    )
    capsys.readouterr()
    assert result.result == "done"
    body = (tmp_path / result.data["snapshotPath"]).read_bytes()
    if format_name == "raw-json":
        assert json.loads(body) == observation(source)
    else:
        records = body_lines(body)
        assert records[0][0] == "screen"
        assert not any(kind == "window" for kind, _ in records)
        assert not any(kind in {"events", "artifact"} for kind, _ in records)
        nodes = [(kind, attrs) for kind, attrs in records if kind == "text"]
        assert len(nodes) == 1024
        for index, (kind, attrs) in enumerate(nodes):
            assert kind == "text"
            assert attrs["ref"] == f"e{index}"
            assert attrs["name"] == f"Node {index}"
            if index > ui_view.MAX_INDENT_SPACES:
                assert attrs["depth"] == index
    assert (threading.stack_size(), sys.getrecursionlimit()) == settings


def test_required_observation_save_failure_keeps_cleanup_exit(
    monkeypatch, tmp_path, capsys
):
    monkeypatch.chdir(tmp_path)
    (tmp_path / ".androidctl").write_bytes(b"block directory")
    result = Result(
        command="snapshot",
        result="done",
        exit=3,
        data={"cleanupError": "prior cleanup"},
    )
    deliver_and_print(
        result,
        observation(tree()),
        command="snapshot",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    value = json.loads(capsys.readouterr().out)
    assert value["result"] == "failed"
    assert value["exit"] == 3
    assert value["data"]["cleanupError"] == "prior cleanup"
    assert "snapshotPath" not in value["data"]


@pytest.mark.parametrize("kind", ["fresh", "cached", "unavailable"])
def test_rejection_keeps_source_status_without_delivering_a_page(
    tmp_path, monkeypatch, capsys, kind
):
    monkeypatch.chdir(tmp_path)
    value = Result(
        command="click", result="not sent", data={"snapshotCached": kind == "cached"}
    )
    if kind == "cached":
        value.data.update(snapshotSequence=7, snapshotSampleMs=100, snapshotAgeMs=50)
    deliver_and_print(
        value,
        observation(None if kind == "unavailable" else tree()),
        deadline=time.monotonic() + 2,
        command="click",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert "snapshotPath" not in value.data
    assert "snapshotError" not in value.data
    assert value.data["snapshotCached"] is (kind == "cached")
    assert "Pay & finish" not in output
    assert "Observation: unavailable;" not in output
    if kind == "cached":
        receipt = parse_result_line(output)
        assert "cached" not in receipt
        assert "sequence" not in receipt
        assert value.data["snapshotSequence"] == 7
        assert value.data["snapshotSampleMs"] == 100
        assert value.data["snapshotAgeMs"] == 50
    assert value.result == "not sent"


@pytest.mark.parametrize(
    "error",
    [
        Fault("snapshotInvalid", "cannot render tree"),
        KeyError("cannot render tree"),
        TypeError("cannot render tree"),
    ],
)
def test_unknown_action_with_undeliverable_tree_keeps_known_observation_facts(
    tmp_path, monkeypatch, capsys, error
):
    monkeypatch.chdir(tmp_path)

    def fail(*args, **kwargs):
        raise error

    monkeypatch.setattr(ui_view, "render", fail)
    value = Result(command="click", result="UNKNOWN")
    source = tree()
    source.update(connection=5, partial=True, missing=[{"reason": "budget"}])
    deliver_and_print(
        value,
        observation(source),
        deadline=time.monotonic() + 2,
        command="click",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    assert parse_result_line(output, include_details=True)["snapshotError"] == str(
        error
    )
    assert "snapshotPath" not in value.data
    assert value.data["snapshotError"] == str(error)
    assert value.data["snapshotConnection"] == 5
    assert value.data["snapshotCompleteness"] == {
        "partial": True,
        "missingRecords": 1,
        "unavailableNodeCount": 0,
        "incompleteParents": 0,
        "offscreenIncompleteParents": 0,
    }
    assert value.result == "UNKNOWN"


def test_bad_history_keeps_action_done_and_prints_received_body(
    tmp_path, monkeypatch, capsys
):
    monkeypatch.chdir(tmp_path)
    root = tmp_path / ".androidctl"
    private_directory(root)
    blocker = root / "snapshots"
    blocker.write_bytes(b"directory blocker")
    tree = {
        "scope": [{"window": 12, "package": "example.shop", "state": "full"}],
        "windows": [{"id": 12, "title": "Cart"}],
        "keyboard": "hidden",
        "nodes": [node("e15")],
    }
    result = Result(command="click", result="done", data={"settle": "unchanged"})
    deliver_and_print(
        result,
        observation(tree),
        view=ui_client.View(print_body=True),
        deadline=time.monotonic() + 5,
        command="click",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    output = capsys.readouterr().out
    receipt = parse_result_line(output, include_details=True)
    assert receipt["command"] == "click"
    assert receipt["result"] == "done"
    assert receipt["change"] == "unchanged"
    body = printed_body(output)
    assert one_line(body, "button").get("ref") == "e15"
    assert str(blocker) in receipt["snapshotError"]
    assert "snapshotPath" not in receipt
    assert result.result == "done"
    assert result.exit_code() == 0
    assert blocker.read_bytes() == b"directory blocker"


def test_delivery_timing_counts_local_rendering_without_fabricating_other_stages(
    tmp_path, monkeypatch, capsys
):
    tree = {
        "nodes": [],
        "windows": [],
        "scope": [{"window": 1, "package": "app", "state": "full"}],
        "keyboard": "hidden",
    }
    render = ui_view.render
    clock = [time.monotonic()]

    def delayed_render(*args):
        value = render(*args)
        clock[0] += 0.125
        return value

    monkeypatch.chdir(tmp_path)
    monkeypatch.setattr(ui_client, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    monkeypatch.setattr(ui_view, "render", delayed_render)
    result = completed("snapshot", {"deliveryMs": 30})
    started = clock[0]
    deliver_and_print(
        result,
        observation(tree),
        deadline=time.monotonic() + 5,
        command="snapshot",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    wire = json.loads(capsys.readouterr().out)
    elapsed_ms = int((clock[0] - started) * 1000)
    assert elapsed_ms > 0
    assert wire["data"]["deliveryMs"] == 30 + elapsed_ms
    assert not any(
        name in wire["data"] for name in ("settleMs", "preWaitMs", "uiConnectMs")
    )
    untouched = completed("click")
    deliver_and_print(
        untouched,
        None,
        deadline=time.monotonic() + 5,
        command="click",
        context=CliOptions(None, "default", True, workspace_root=tmp_path),
    )
    assert json.loads(capsys.readouterr().out)["data"] == {}


def attachment_reader(monkeypatch, body, encoded, encoding):
    deadline = time.monotonic() + 2
    clock = [deadline - 2]
    monkeypatch.setattr(ui_client, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    client = ui_client.UiClient(CliOptions("phone", "test", False), deadline)
    chunks = {
        offset: {
            "state": "available",
            "capture": "c1",
            "offset": offset,
            "size": len(encoded),
            "sha256": hashlib.sha256(encoded).hexdigest(),
            "encoding": encoding,
            "decodedSize": len(body),
            "decodedSha256": hashlib.sha256(body).hexdigest(),
            "bytes": base64.b64encode(
                encoded[offset : offset + UI_CHUNK_BYTES]
            ).decode(),
        }
        for offset in range(0, len(encoded), UI_CHUNK_BYTES)
    }
    offsets = []

    async def request(command, parameters, **kwargs):
        assert kwargs["deadline"] == deadline
        if deadline <= clock[0]:
            raise Fault("timeout", "Request budget exhausted before send")
        offset = parameters["args"]["offset"]
        offsets.append(offset)
        return completed(command, chunks[offset])

    client.local.peer = SimpleNamespace(opened=True, request=request)
    client.local.binding = BoundDevice("phone", "explicit")
    return client, chunks, offsets, clock


@pytest.mark.parametrize("encoding", ["raw", "zlib"])
async def test_attachment_codec_returns_the_verified_body(monkeypatch, encoding):
    body = b"abcdefgh01234567" * 8000
    encoded = body if encoding == "raw" else zlib.compress(body, 1)
    client, _, offsets, _ = attachment_reader(monkeypatch, body, encoded, encoding)
    assert (await client.blob("c1", "tree"))[0] == body
    assert offsets == list(range(0, len(encoded), UI_CHUNK_BYTES))


@pytest.mark.parametrize("encoding", ["raw", "zlib"])
async def test_tree_attachment_accepts_more_than_four_mib_with_legal_text_fields(
    monkeypatch, encoding
):
    body = json.dumps(
        {"nodes": [{"stateDescription": "x" * 65536} for _ in range(80)]}
    ).encode()
    assert 4 * 1024 * 1024 < len(body) <= 8 * 1024 * 1024
    encoded = body if encoding == "raw" else zlib.compress(body, 1)
    client, _, offsets, _ = attachment_reader(monkeypatch, body, encoded, encoding)
    received, _ = await client.blob("c1", "tree")
    assert received == body
    assert offsets == list(range(0, len(encoded), UI_CHUNK_BYTES))


@pytest.mark.parametrize("oversized_field", ["size", "decodedSize"])
async def test_tree_attachment_rejects_more_than_eight_mib_before_reading_body(
    monkeypatch, oversized_field
):
    body = b"{}"
    client, chunks, offsets, _ = attachment_reader(monkeypatch, body, body, "raw")
    chunks[0][oversized_field] = 8 * 1024 * 1024 + 1
    with pytest.raises(Fault, match="Attachment metadata changed or exceeds its bound"):
        await client.blob("c1", "tree")
    assert offsets == [0]


@pytest.mark.parametrize("kind", ["windows", "tree", "image"])
async def test_ui_artifact_chunks_accept_full_size_and_a_tail(monkeypatch, kind):
    body = b"x" * (UI_CHUNK_BYTES + 1)
    client, _, offsets, _ = attachment_reader(monkeypatch, body, body, "raw")
    assert (await client.blob("c1", kind))[0] == body
    assert offsets == [0, UI_CHUNK_BYTES]


async def test_ui_artifact_rejects_a_single_block_over_its_bound(monkeypatch):
    body = b"x" * (UI_CHUNK_BYTES + 1)
    client, chunks, offsets, _ = attachment_reader(monkeypatch, body, body, "raw")
    chunks[0]["bytes"] = base64.b64encode(body).decode()
    with pytest.raises(Fault, match="Invalid chunk length"):
        await client.blob("c1", "image")
    assert offsets == [0]


@pytest.mark.parametrize(
    ("appended_bytes", "removed_bytes", "message"),
    [
        (b"extra", 0, "Incomplete or trailing compressed attachment"),
        (b"", 1, "Incomplete or trailing compressed attachment"),
    ],
)
async def test_attachment_codec_rejects_incomplete_or_trailing_compression(
    monkeypatch, appended_bytes, removed_bytes, message
):
    body = b"abcdefgh01234567" * 8000
    encoded = zlib.compress(body, 1)
    encoded = encoded[: len(encoded) - removed_bytes] + appended_bytes
    client, _, offsets, _ = attachment_reader(monkeypatch, body, encoded, "zlib")
    with pytest.raises(Fault, match=message) as caught:
        await client.blob("c1", "tree")
    assert caught.value.problem.code == "captureMismatch"
    assert offsets == [0]


@pytest.mark.parametrize(
    (
        "encoding",
        "metadata_changes",
        "omitted_fields",
        "change_offset",
        "message",
        "expected_offsets",
    ),
    [
        (
            "zlib",
            {"decodedSize": 3},
            (),
            0,
            "Incomplete or trailing compressed attachment",
            [0],
        ),
        (
            "zlib",
            {"decodedSha256": "0" * 64},
            (),
            0,
            "Decoded attachment length or hash mismatch",
            [0],
        ),
        ("zlib", {"sha256": "0" * 64}, (), 0, "Attachment hash mismatch", [0]),
        (
            "raw",
            {"decodedSize": 3},
            (),
            0,
            "Decoded attachment length or hash mismatch",
            [0, UI_CHUNK_BYTES],
        ),
        (
            "raw",
            {"decodedSha256": "0" * 64},
            (),
            0,
            "Decoded attachment length or hash mismatch",
            [0, UI_CHUNK_BYTES],
        ),
        (
            "raw",
            {"sha256": "0" * 64},
            (),
            0,
            "Attachment hash mismatch",
            [0, UI_CHUNK_BYTES],
        ),
        (
            "zlib",
            {},
            ("encoding",),
            0,
            "Attachment metadata is missing required field encoding",
            [0],
        ),
        (
            "raw",
            {"decodedSize": 128001},
            (),
            UI_CHUNK_BYTES,
            "Attachment metadata changed or exceeds its bound",
            [0, UI_CHUNK_BYTES],
        ),
    ],
)
async def test_attachment_codec_rejects_invalid_or_changed_metadata(
    monkeypatch,
    encoding,
    metadata_changes,
    omitted_fields,
    change_offset,
    message,
    expected_offsets,
):
    body = b"abcdefgh01234567" * 8000
    encoded = body if encoding == "raw" else zlib.compress(body, 1)
    client, chunks, offsets, _ = attachment_reader(monkeypatch, body, encoded, encoding)
    for offset, chunk in chunks.items():
        if offset >= change_offset:
            chunk.update(metadata_changes)
            for field in omitted_fields:
                del chunk[field]
    with pytest.raises(Fault, match=message) as caught:
        await client.blob("c1", "tree")
    assert caught.value.problem.code == "captureMismatch"
    assert offsets == expected_offsets


async def test_attachment_reads_keep_the_original_deadline(monkeypatch):
    body = b"abcdefgh01234567" * 8000
    client, _, offsets, clock = attachment_reader(monkeypatch, body, body, "raw")
    request = client.local.peer.request

    async def expire_after_first_chunk(*args, **kwargs):
        response = await request(*args, **kwargs)
        clock[0] = client.deadline + 1
        return response

    client.local.peer.request = expire_after_first_chunk
    with pytest.raises(Fault, match="Request budget exhausted before send") as caught:
        await client.blob("c1", "tree")
    assert caught.value.problem.code == "timeout"
    assert offsets == [0]


async def test_attachment_cancellation_propagates_without_another_read(monkeypatch):
    body = b"abcdefgh01234567" * 8000
    client, _, offsets, _ = attachment_reader(monkeypatch, body, body, "raw")

    async def cancelled(command, parameters, **kwargs):
        assert kwargs["deadline"] == client.deadline
        offsets.append(parameters["args"]["offset"])
        raise asyncio.CancelledError()

    client.local.peer.request = cancelled
    with pytest.raises(asyncio.CancelledError):
        await client.blob("c1", "tree")
    assert offsets == [0]


@pytest.mark.parametrize(
    "view",
    [
        View(depth=0, interactive=True, max_chars=1),
        View(ref="e15", depth=0, interactive=True, max_chars=1),
        View(query="Second", depth=0, interactive=True, max_chars=1),
        View(raw=True),
        View(raw=True, query="Second"),
    ],
)
def test_reading_budget_preserves_capture_gaps_sources_and_complete_raw(view):
    facts = tree()
    facts["nodes"].append(node("e16", name="Second", parent="e15"))
    facts.update(partial=True, missing=[{"ref": "e16", "reason": "budget"}])
    observed = observation(facts)
    rendered = ui_client.render_observation(
        observed,
        view,
        {"command": "snapshot"},
        source={"capture": "c7"},
        image=None,
    )
    assert rendered.facts["snapshotCompleteness"] == {
        "partial": True,
        "missingRecords": 1,
        "unavailableNodeCount": 0,
        "incompleteParents": 0,
        "offscreenIncompleteParents": 0,
    }
    if view.raw:
        assert json.loads(rendered.body) == observed
    else:
        metadata = body_metadata(rendered.body)
        assert "windowsSource" not in metadata
        assert metadata["snapshotFacts"] == {"partial": True, "missingRecords": 1}
        assert one_line(rendered.body, "omission")["nodes"] == 2
        assert "ref" not in one_line(rendered.body, "screen")


@pytest.mark.parametrize("as_json", [False, True])
@pytest.mark.parametrize("field", ["actualValue", "matchedText"])
def test_node_budget_does_not_truncate_normal_result_values(
    tmp_path, monkeypatch, capsys, as_json, field
):
    monkeypatch.chdir(tmp_path)
    value = "Complete receipt <&> " * 3000
    data = (
        {"actualValue": value, "verification": "matches"}
        if field == "actualValue"
        else {"predicate": {"condition": "text", "matchedText": value}}
    )
    result = completed("wait", data)
    deliver_snapshot(result, tree(), View(max_chars=1), as_json=as_json)
    output = capsys.readouterr().out
    if as_json:
        received = json.loads(output)["data"]
        assert (
            received["actualValue"]
            if field == "actualValue"
            else received["predicate"]["matchedText"]
        ) == value
    else:
        assert value in output
    assert (
        one_line(Path(result.data["snapshotPath"]).read_bytes(), "omission")["nodes"]
        == 1
    )
