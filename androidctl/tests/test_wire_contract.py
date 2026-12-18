import asyncio
import json
import math
import re
import time
from pathlib import Path

import pytest
import typer

from androidctl import app as cli
from androidctl import (
    input_keys,
    job_commands,
    node_facts,
    pointer_plan,
    protocol,
    ui_client,
    ui_output,
    ui_view,
)
from androidctl.cli_options import CliOptions
from androidctl.coordinator import QUERY_METHODS
from androidctl.output import Output
from androidctl.protocol import CHUNK_BYTES, Problem, Result
from androidctl.ui_client import UiClient
from androidctl.ui_commands import LOCATE_ACTIONS, ROLES
from ui_test_support import (
    artifact_body,
    body_lines,
    load_wire_contract,
    observation,
    one_line,
    parse_result_line,
)

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "android/app/src/main/c"
WIRE_CONTRACT = load_wire_contract()


def test_session_kinds_and_public_requests_have_one_device_target_authority():
    assert WIRE_CONTRACT["sessionKinds"] == ["main", "virtual"]
    assert "displayRouting" not in WIRE_CONTRACT
    for section in WIRE_CONTRACT.values():
        if not isinstance(section, list):
            continue
        for sample in section:
            request = sample.get("request") if isinstance(sample, dict) else None
            if request:
                assert "expectedDisplayKind" not in request["args"]


@pytest.mark.parametrize(
    "sample", WIRE_CONTRACT["sessionResults"], ids=lambda item: item["name"]
)
def test_session_cleanup_contract_separates_owner_failure_and_request_deadline(sample):
    result = Result.model_validate(sample["response"])
    assert result.command == "session close"
    assert result.result == "done"
    assert result.data["target"] is None
    if sample["name"] == "cleanup-unconfirmed":
        assert result.exit_code() == 3
        assert result.data["previousSession"] == "task"
        assert result.data["cleanupError"]["code"] == "uiCleanup"
        assert "ask the user to use Stop idle executor" in result.reason
        assert "Force executor exit" not in result.reason
    elif sample["name"] in {"cleanup-queued-timeout", "close-timeout-clean"}:
        assert result.exit_code() == 3
        assert result.error.code == "timeout"
        assert "cleanupError" not in result.data
        assert ("UI cleanup confirmed" in result.reason) == (
            sample["name"] == "close-timeout-clean"
        )
    else:
        assert result.exit_code() == 0
        assert "cleanupError" not in result.data


@pytest.mark.parametrize(
    "sample", WIRE_CONTRACT["wakeResults"], ids=lambda item: item["name"]
)
def test_device_wake_contract_preserves_state_and_dispatch_prefix(sample):
    result = Result.model_validate(sample["response"])
    assert result.command == "wake"
    assert sample["request"]["args"] == {"timeoutMs": 1000}
    assert "capture" not in result.data
    assert "target" not in result.data
    if sample["name"] == "already-interactive":
        assert result.result == "done"
        assert result.exit_code() == 0
        assert not result.data["dispatchStarted"]
        assert result.data["display"]["interactive"]
        assert result.data["display"]["displayInteractive"] is True
        assert result.data["display"]["displayState"] == 2
        assert result.data["display"]["keyguardShowing"]
        assert "user unlock required" in result.reason
        assert "keys" not in result.data
    elif sample["name"] == "interactive-off":
        assert result.result == "UNKNOWN"
        assert result.exit_code() == 3
        assert not result.data["dispatchStarted"]
        assert result.data["display"]["interactive"]
        assert result.data["display"]["displayInteractive"] is True
        assert result.data["display"]["displayState"] == 1
        assert "keys" not in result.data
    else:
        assert result.result == "UNKNOWN"
        assert result.exit_code() == 3
        assert result.data["dispatchStarted"]
        assert not result.data["display"]["interactive"]
        assert result.data["display"]["displayInteractive"] is False
        assert result.data["keys"]["successfulPrefix"] == [0, 1]
        assert result.data["keys"]["possibleDown"] == []


@pytest.mark.parametrize(
    "sample", WIRE_CONTRACT["sessionManagementResults"], ids=lambda item: item["name"]
)
def test_explicit_session_management_contract_has_actual_target_and_reuse_fact(sample):
    if sample["name"] == "caller-expired":
        assert sample["callerStatus"]["callerState"] == "expired"
        assert sample["callerStatus"]["target"] is None
        return
    request = sample["request"]
    if sample["name"] == "main-taken-over":
        assert request["args"]["displayKind"] == "main"
    else:
        assert "displayKind" not in request["args"]
    assert "expectedDisplayKind" not in request["args"]
    result = Result.model_validate(sample["response"])
    assert result.result == "done"
    assert result.exit_code() == 0
    assert result.data["target"] == {"kind": "main", "displayId": 0}
    assert result.data["previousSession"] == (
        None if sample["name"] == "main-created" else "task"
    )
    if sample["name"] == "main-reused":
        assert "idle configuration unchanged" in result.reason


def index_samples(section, samples, key="name"):
    names = set()
    for sample in samples:
        name = sample[key]
        assert name not in names, f"{section} contains duplicate {key}: {name}"
        names.add(name)
    return {sample[key]: sample for sample in samples}


CAPTURES = index_samples("captures", WIRE_CONTRACT["captures"])
CLIPBOARD_RESULTS = index_samples("clipboardResults", WIRE_CONTRACT["clipboardResults"])
COMPOUND_RESULTS = index_samples("compoundResults", WIRE_CONTRACT["compoundResults"])
ACTION_RESULTS = index_samples("actionResults", WIRE_CONTRACT["actionResults"])
WAIT_RESULTS = index_samples("waitResults", WIRE_CONTRACT["waitResults"])
FILE_FAILURES = index_samples("fileFailures", WIRE_CONTRACT["fileFailures"])
ENTITY_FORMS = index_samples("entityForms", WIRE_CONTRACT["entityForms"], "input")
TEXT_FOLDING = index_samples("textFolding", WIRE_CONTRACT["textFolding"])
OPEN_ACTIONS = {
    "open-alias",
    "open-video",
    "open-resolver",
    "open-delivered",
    "open-landing-error",
    "open-virtual",
    "open-multiple-match",
    "open-unmatched",
    "open-pending",
    "open-permission-prompt",
    "open-permission-prompt-virtual",
    "open-permission-error-recovered",
    "open-permission-error-recovered-virtual",
}
SESSION_CLOSE_ACTIONS = {
    "session-close-returned": "done",
    "session-close-call-returned": "done",
    "session-close-partial": "failed",
    "task-return-listener-unknown-close": "done",
}
WORK_TASK_ACTIONS = {
    "open-borrowed",
    "open-created-multiple-task",
    "snapshot-main-protection",
    "click-task-left-work-display",
}
TASK_RETURN_STATUS_ACTIONS = {
    "task-return-initial-status",
    "task-return-pending-status",
    "task-return-terminal-status",
}
TASK_RETURN_SESSION_ACTIONS = {
    "task-return-pending-open",
    "task-visibility-warning-open",
}
SESSION_PROTECTION_ACTIONS = {
    "session-open-event-protection",
    "session-open-command-protection",
}

COMPOUND_EXPECTED = {
    "ordinary-write": (
        "done",
        0,
        ['fill: done; ref=e7; fill=done, verification="matches"'],
    ),
    "no-op-fill-submit-not-sent": (
        "not sent",
        2,
        [
            "fill: not sent; Original field is stale; code=stale; "
            "subject=ref; ref=e7; "
            "dispatchStarted=false; "
            "focus=done, sent=false; "
            'fill=done, sent=false, verification="matches"; '
            'submit=not sent, reason="Original field is stale", sent=false',
            "subject=ref",
        ],
    ),
    "ime-done": (
        "done",
        0,
        ['fill: done; ref=e7; fill=done, verification="matches"; submit=done'],
    ),
    "enter-done": (
        "done",
        0,
        [
            'fill: done; ref=e7; fill=done, verification="matches"; '
            "submit=done, action=key, key=enter",
            'Requested: {"target":{"ref":"e7"},"action":"fill","submit":true}',
            'Resolved: {"method":"original","target":{"ref":"e7","role":"textbox",'
            '"name":"","bounds":[0,0,100,100],"windowId":1}}',
            'focus Selected: {"action":"focus","target":{"ref":"e7","role":"textbox",'
            '"name":"","bounds":[0,0,100,100],"windowId":1}}',
            'fill Selected: {"action":"fill","target":{"ref":"e7","role":"textbox",'
            '"name":"","bounds":[0,0,100,100],"windowId":1}}',
            'fill Verification target: {"ref":"e7"}',
            'submit Selected: {"action":"key","key":"enter","target":{"ref":"e7",'
            '"role":"textbox","name":"","bounds":[0,0,100,100],"windowId":1}}',
        ],
    ),
}

ACTION_EXPECTED = {
    "snapshot-empty-work-display": (
        "not sent",
        2,
        [
            "snapshot: not sent; No app is open on the work display.; "
            "code=workDisplayEmpty; Open an app first.; "
            'snapshotProblem={"code":"workDisplayEmpty","message":"No app is '
            'open on the work display."}',
            'snapshotProblem={"code":"workDisplayEmpty","message":"No app is '
            'open on the work display."}',
        ],
    ),
    "snapshot-absent-window": (
        "not sent",
        2,
        [
            "snapshot: not sent; Requested window 1 is not in the target display's "
            "current window list.; code=scopeMismatch; Adjust the requested window "
            "or package."
        ],
    ),
    "plain-click": ("done", 0, ["click: done; ref=e7"]),
    "platform-false": (
        "failed",
        1,
        [
            "click: failed; Platform returned false for the requested action; "
            "dispatchStarted=true; ref=e7"
        ],
    ),
    "selector-click": ("done", 0, ["click: done; ref=e7"]),
    "coordinate-pending-at-expiry": (
        "UNKNOWN",
        3,
        [
            "tap: UNKNOWN; Request budget exhausted; snapshot unavailable; "
            "dispatchStarted=true; "
            'snapshotError="Request budget exhausted before snapshot delivery"; '
            "Do not repeat automatically; "
            "first check the effect with read-only observations",
            'snapshotError="Request budget exhausted before snapshot delivery"',
        ],
    ),
    "suggested-row-matches": (
        "done",
        0,
        [
            'check: done; ref=e20; verification="matches"; '
            'actualValue="true"; checkedModel="binary"',
            'Requested: {"target":{"ref":"e7"},"action":"check"}',
            'Resolved: {"method":"signature","target":{"ref":"e12","role":"text",'
            '"name":"Option","bounds":[0,0,100,40],"windowId":1}}',
            'Selected: {"action":"click","target":{"ref":"e20","role":"item",'
            '"name":"Option","bounds":[0,0,100,100],"windowId":1}}',
            'Verification target: {"ref":"e13"}',
        ],
    ),
    "scroll-page-not-sent": (
        "not sent",
        2,
        [
            "scroll: not sent; Request budget exhausted; code=timeout; "
            "dispatchStarted=false; route=down→page-down; ref=e30",
        ],
    ),
}

CONTEXT_ACTIONS = {
    "ref-repair-refused",
    "fill-original-effect",
    "repair-ambiguous-click",
    "repair-ambiguous-fill",
    "fill-focused-input",
    "fill-relocated-submit",
}
CONTEXT_WAITS = {
    "gone-window-absent",
    "screen-change-directory-without-scope",
}
INPUT_ACTIONS = {
    "node-touch": "done",
    "coordinate-touch": "done",
    "node-key-target-mismatch": "not sent",
    "key-up-failure": "UNKNOWN",
    "global-back": "done",
    "timeline-dual": "done",
    "timeline-failure": "UNKNOWN",
    "timeline-pending": "UNKNOWN",
}
COORDINATE_ADMISSION_ACTIONS = {
    "coordinate-protected": "protected",
    "coordinate-inspection-failed": "workerFailure",
    "node-touch-protected": "protected",
}
KEY_ACTIONS = {"chord-done", "type-done", "type-pending", "type-unmappable"}
INPUT_COMPOUNDS = {"enter-first-mismatch": "not sent", "enter-up-failure": "UNKNOWN"}
SCROLL_ACTIONS = {
    "scroll-until-initial-found": ("done", 0, False),
    "scroll-until-last-step-found": ("done", 1, True),
    "scroll-until-route-unavailable": ("failed", 1, True),
    "scroll-until-next-step-not-sent": ("failed", 1, True),
    "scroll-until-platform-unknown": ("UNKNOWN", 0, True),
    "scroll-until-callback-protocol": ("UNKNOWN", 0, True),
    "scroll-until-final-check-unavailable": ("failed", 1, True),
    "scroll-until-initial-incomplete": ("not sent", 0, False),
    "scroll-until-contains-multiple": ("done", 0, False),
    "scroll-until-contains-partial-found": ("done", 1, True),
}

WAIT_EXPECTED = {
    "gone-absent": (
        "done",
        0,
        [],
    ),
    "screen-change-cross-window": (
        "done",
        0,
        [],
    ),
    "screen-change-scope-mismatch": (
        "not sent",
        2,
        [
            "wait: not sent; Screen change requires the published observation "
            "selection scope; "
            "code=scopeMismatch; Adjust the requested window or package."
        ],
    ),
}

WAIT_EXPECTED.update(
    {
        "invalid-condition": (
            "not sent",
            2,
            [
                "wait: not sent; Wait condition must not be empty; "
                "for example, --contains Ready; "
                "code=arguments; argument=condition",
                "argument=condition",
            ],
        ),
        "selector-static": (
            "done",
            0,
            [],
        ),
        "selector-multiple-partial": ("done", 0, []),
        "gone-repeated-node-limit": ("failed", 1, []),
    }
)

FILE_FAILURE_EXPECTED = {
    "before-open": (
        "not sent",
        2,
        [
            "pull: not sent; job=f1; Session released before transfer began; "
            "file open was not attempted; code=sessionChanged",
        ],
    ),
    "read-failed": (
        "failed",
        1,
        ["pull: failed; job=f2; Read interrupted; code=workerFailure"],
    ),
    "publication-unknown": (
        "UNKNOWN",
        3,
        [
            "push: UNKNOWN; job=f3; Publication interrupted; code=workerFailure; "
            "Do not repeat automatically; inspect the current job or device. "
            "The original job can be queried only while the same Worker is running.",
        ],
    ),
    "publication-rejected": (
        "failed",
        1,
        ["push: failed; job=f4; Target exists; code=publishFailed"],
    ),
}


@pytest.mark.parametrize(
    ("samples", "names"),
    [
        (
            CAPTURES,
            {
                "window-directory",
                "projected-tree",
                "raw-image",
                "marked-image",
                "fresh-region-image",
                "large-tree",
                "minimal-tree",
                "recent-event-directory",
                "complete-forest-tree",
                "complete-forest-directory",
                "mixed-forest-tree",
                "mixed-forest-directory",
            },
        ),
        (COMPOUND_RESULTS, COMPOUND_EXPECTED.keys() | INPUT_COMPOUNDS.keys()),
        (
            ACTION_RESULTS,
            ACTION_EXPECTED.keys()
            | COORDINATE_ADMISSION_ACTIONS.keys()
            | CONTEXT_ACTIONS
            | SCROLL_ACTIONS.keys()
            | INPUT_ACTIONS.keys()
            | KEY_ACTIONS
            | OPEN_ACTIONS
            | SESSION_CLOSE_ACTIONS.keys()
            | WORK_TASK_ACTIONS
            | TASK_RETURN_STATUS_ACTIONS
            | TASK_RETURN_SESSION_ACTIONS
            | SESSION_PROTECTION_ACTIONS
            | {
                "explicit-action-id",
                "explicit-action-label",
                "explicit-action-name",
                "explicit-custom-name",
                "reveal-offscreen",
                "range-matches",
                "range-differs",
                "range-unobservable",
            },
        ),
        (WAIT_RESULTS, WAIT_EXPECTED.keys() | CONTEXT_WAITS),
        (FILE_FAILURES, FILE_FAILURE_EXPECTED.keys()),
        (TEXT_FOLDING, {"compatibility", "case-fold", "dash-space", "punctuation"}),
    ],
    ids=[
        "captures",
        "compoundResults",
        "actionResults",
        "waitResults",
        "fileFailures",
        "textFolding",
    ],
)
def test_named_sample_coverage_is_exact(samples, names):
    assert samples.keys() == names


@pytest.mark.parametrize("name", sorted(TEXT_FOLDING))
def test_host_and_device_text_folding_match_the_shared_samples(name):
    sample = TEXT_FOLDING[name]
    assert ui_view.folded(sample["input"]) == sample["folded"]


@pytest.mark.parametrize("key", ["name", "input"])
def test_sample_index_rejects_duplicate_names_before_building_the_mapping(key):
    with pytest.raises(
        AssertionError, match=f"samples contains duplicate {key}: first"
    ):
        index_samples("samples", [{key: "first"}, {key: "first"}], key)


def assert_json(expected, actual):
    if isinstance(expected, dict):
        assert isinstance(actual, dict)
        assert expected.keys() == actual.keys()
        for key in expected:
            assert_json(expected[key], actual[key])
    elif isinstance(expected, list):
        assert isinstance(actual, list)
        assert len(expected) == len(actual)
        for left, right in zip(expected, actual, strict=False):
            assert_json(left, right)
    else:
        assert isinstance(expected, bool) == isinstance(actual, bool)
        assert expected == actual


@pytest.mark.parametrize(("boolean", "number"), [(True, 1), (False, 0)])
def test_json_comparison_distinguishes_boolean_from_number(boolean, number):
    with pytest.raises(AssertionError):
        assert_json({"nested": [boolean]}, {"nested": [number]})
    assert_json({"nested": [number]}, {"nested": [float(number)]})


def test_json_comparison_preserves_array_order():
    with pytest.raises(AssertionError):
        assert_json({"nodes": [1, 2]}, {"nodes": [2, 1]})


def constant(source, name):
    match = re.search(rf"\b{name}\s*(?:=\s*)?\(?([0-9][0-9uL *]*)", source)
    assert match, f"Production constant {name} was not found"
    return math.prod(int(part.strip().rstrip("uL")) for part in match[1].split("*"))


def test_wire_limits_agree_across_boundaries():
    limits = {
        "MESSAGE_BYTES": protocol.MAX_MESSAGE,
        "REQUEST_JSON_BYTES": protocol.REQUEST_JSON_BYTES,
        "REPLY_JSON_BYTES": protocol.REPLY_JSON_BYTES,
        "CHUNK_BYTES": protocol.CHUNK_BYTES,
        "UI_CHUNK_BYTES": protocol.UI_CHUNK_BYTES,
        "TREE_BYTES": protocol.TREE_BYTES,
        "IMAGE_BYTES": protocol.IMAGE_BYTES,
        "OUTPUT_BYTES": protocol.OUTPUT_BYTES,
        "MAX_RUN_MS": protocol.MAX_RUN_MS,
        "PAIRING_NAME_UNITS": protocol.PAIRING_NAME_UNITS,
        "MAX_POINTERS": pointer_plan.MAX_POINTERS,
        "MAX_GESTURE_MS": pointer_plan.MAX_GESTURE_MS,
    }
    assert WIRE_CONTRACT["limits"].keys() == limits.keys() | {"HELPER_PAYLOAD_BYTES"}
    for device, host in limits.items():
        assert WIRE_CONTRACT["limits"][device] == host, device
    helper = (NATIVE / "execute.c").read_text(encoding="utf-8")
    assert constant(helper, "OUTPUT_CAP") == protocol.OUTPUT_BYTES
    assert (
        constant(helper, "FRAME_CAP") - constant(helper, "FRAME_HEADER_BYTES")
        == WIRE_CONTRACT["limits"]["HELPER_PAYLOAD_BYTES"]
    )


def test_device_shell_cleanup_overrides_the_public_exit_without_losing_execution():
    result = Result.model_validate(WIRE_CONTRACT["shellCleanupFailure"])
    assert result.result == "failed"
    assert result.exit == 3
    assert result.exit_code() == 3
    assert result.data["execution"]["exitCode"] == 7
    assert result.data["cleanup"] == "unknown"


def test_offline_selector_choices_match_device_classification_and_actions():
    assert sorted(ROLES) == WIRE_CONTRACT["vocabulary"]["roles"]
    assert sorted(LOCATE_ACTIONS) == WIRE_CONTRACT["vocabulary"]["actions"]
    assert sorted(input_keys.KEYS) == WIRE_CONTRACT["vocabulary"]["keys"]
    assert sorted(input_keys.MODIFIERS) == WIRE_CONTRACT["vocabulary"]["modifiers"]


def test_sparse_defaults_and_action_names_match_the_device_contract():
    encoding = WIRE_CONTRACT["nodeEncoding"]
    assert_json(encoding["defaults"], node_facts.DEFAULTS)
    assert encoding["actionNames"] == {
        str(identifier): name for identifier, name in node_facts.ACTION_NAMES.items()
    }
    assert encoding["parameterizedActions"] == sorted(ui_view.PARAMETERIZED_ACTIONS)
    assert encoding["ordinaryViewActions"] == sorted(ui_view.ORDINARY_VIEW_ACTIONS)
    defaults, unknown = encoding["cases"]
    assert defaults["encoded"] == {}
    facts = unknown["encoded"]
    assert "heading" in facts
    assert facts["heading"] is None
    assert "text" not in facts
    assert facts["description"] == ""
    assert facts["actions"] == [32, 16, 16, 268435456]
    assert facts["actionLabels"] == {"1": "", "3": "分享"}
    assert ui_view.compact_actions(facts) == [
        {"name": "long-click"},
        "click",
        "click",
        {"name": "action-10000000"},
    ]
    assert node_facts.fact(facts, "checked") == "false"
    assert node_facts.fact(facts, "heading") is None


@pytest.mark.parametrize(
    "sample", WIRE_CONTRACT["nodeTargets"], ids=lambda sample: sample["name"]
)
def test_host_target_and_reading_classification_matches_the_device(sample):
    target = sample["node"]
    original = json.dumps(target)
    host_target = sample.get("hostTarget", sample["target"])
    assert ui_view.is_target(target) is host_target
    default = ui_view.attributes(target, boxes=False)
    assert ("ref" in default) is host_target
    assert ("actions" in default) is host_target
    visible = node_facts.fact(target, "visible")
    rendered = ui_view.render(ui_view.project({"nodes": [target]}))
    all_rendered = ui_view.render(ui_view.project({"nodes": [target]}, all_nodes=True))
    if visible:
        assert rendered == all_rendered
    else:
        assert not sample["target"]
        assert host_target
        assert default["ref"] == target["ref"]
        assert default["offscreen"] is True
        assert default["actions"] == ["reveal"]
        assert rendered == ""
        assert (
            ui_view.render(ui_view.project({"nodes": [target]}, ref=target["ref"]))
            == all_rendered
        )
        shown = one_line(all_rendered, target["view"]["role"], ref=target["ref"])
        assert shown["offscreen"] is True
        assert shown["actions"] == ["reveal"]
    interactive, _ = ui_view.observation_nodes({"nodes": [target]}, interactive=True)
    assert any(node.target for node, _ in ui_view.walk(interactive)) is (
        host_target and visible
    )
    assert json.dumps(target) == original


def test_query_pools_share_the_expected_control_methods():
    assert WIRE_CONTRACT["queryMethods"] == sorted(QUERY_METHODS | {"pair.register"})


@pytest.mark.parametrize("sample", ENTITY_FORMS.values(), ids=ENTITY_FORMS)
def test_entity_candidates_match_device_forms(sample):
    assert ui_view.query_forms(sample["input"]) == set(sample["forms"])


@pytest.mark.parametrize("capture", CAPTURES.values(), ids=CAPTURES)
def test_host_consumes_device_produced_chunks_without_reencoding(capture, monkeypatch):
    chunks = capture["chunks"]
    identifier = chunks[0]["data"]["capture"]
    responses = {chunk["data"]["offset"]: chunk for chunk in chunks}
    requested = []

    async def read(command, args):
        assert command == "ui.read"
        assert args["capture"] == identifier
        assert args["kind"] == capture["kind"]
        requested.append(args["offset"])
        return Result.model_validate(responses[args["offset"]])

    client = UiClient(CliOptions(None, "default", False), time.monotonic() + 10)
    monkeypatch.setattr(client, "call", read)
    body, metadata = asyncio.run(client.blob(identifier, capture["kind"]))
    assert requested == list(responses)
    assert (len(chunks) > 1) == capture["multiple"]
    expected = capture["expect"]
    assert chunks[0]["data"]["encoding"] == expected["encoding"]
    if capture["kind"] == "image":
        assert len(body) == expected["bytes"]
        assert_json(chunks[0]["data"]["image"], metadata)
        crop = capture["name"] == "fresh-region-image"
        assert metadata["format"] == ("png" if crop else "jpeg")
        assert metadata["mimeType"] == ("image/png" if crop else "image/jpeg")
        assert (metadata["width"], metadata["height"]) == (
            (16, 16) if crop else (1280, 719)
        )
        assert (metadata["sourceWidth"], metadata["sourceHeight"]) == (1921, 1079)
        assert metadata["mappingKnown"] is False
        if crop:
            assert metadata["coordinateImageId"] == "i1"
            assert metadata["id"] == "r2"
            assert metadata["at"] == 200000
            assert metadata["finishedMs"] == 200001
            assert metadata["requestedRegion"] == {"region": [1, 2, 11, 12]}
            assert metadata["region"] == [1, 3, 17, 19]
            assert "shape" not in metadata
        if capture["name"] == "marked-image":
            marks = metadata["marks"]
            assert marks["count"] == 1
            assert marks["omitted"] == 0
            assert marks["source"]["connection"] == 1
            assert marks["source"]["sequence"] == 23
            assert "nodes" not in marks
        else:
            assert "marks" not in metadata
        assert all(
            chunk["data"]["mimeType"] == metadata["mimeType"] for chunk in chunks
        )
        return
    tree = json.loads(body)
    if expected.get("tree", expected.get("body")) in {
        "complete-forest",
        "mixed-forest",
    }:
        mixed = expected.get("tree", expected.get("body")) == "mixed-forest"
        if capture["kind"] == "windows":
            assert [item["id"] for item in tree["windows"]] == (
                [1, 2, 3] if mixed else [1, 2]
            )
            assert tree["keyboard"] == "shown"
            assert tree["recentEvents"]["range"]["endInclusive"] == 4
            if mixed:
                assert tree["windows"][-1]["content"]["state"] == "protected"
            return
        assert tree["selectionScope"] == (
            {"windows": [1, 2, 3, 99]} if mixed else {"allWindows": True}
        )
        assert tree["partial"] is mixed
        roots = [item for item in tree["nodes"] if item["parent"] is None]
        assert [item["windowId"] for item in roots] == [1, 2]
        assert [item["sourceId"] for item in roots] == ["same", "same"]
        assert tree["nodes"][1]["parent"] == roots[0]["ref"]
        assert all(item["refAvailable"] for item in tree["nodes"])
        if mixed:
            absent = tree["scope"][-1]
            assert absent["window"] == 99
            assert absent["state"] == "failed"
            assert absent["problem"]["code"] == "windowUnavailable"
        assert "recentEvents" not in tree
        elements, _ = ui_view.observation_nodes(tree)
        sections = ui_view.content_sections(tree, elements)
        assert [
            item.attributes["window"] for item in sections if item.role == "content"
        ] == [1, 2]
        return
    if capture["kind"] == "windows":
        if expected["body"] == "windows-with-recent":
            recent = tree.pop("recentEvents")
            assert recent["range"]["endInclusive"] == 4
            assert recent["range"]["listenedBeforeStart"] is False
            assert recent["retained"]["evictedThrough"] == 1
            assert recent["incomplete"] is True
            assert [event["seq"] for event in recent["events"]] == [3, 4]
            assert recent["events"][0]["contentState"] == "protected"
            assert recent["events"][0]["receivedMs"] == 30
            assert recent["events"][0]["eventTime"] == 27
            assert recent["events"][0]["windowChanges"] != 0
            assert recent["events"][1]["contentChangeTypes"] != 0
            assert recent["events"][1]["type"] == 32
            assert "text" not in recent["events"][0]
            combined = {
                "tree": None,
                "windows": {**tree, "recentEvents": recent},
                "artifacts": {},
            }
            lines = body_lines(ui_view.render(ui_view.screen(combined, [])))
            assert not any(role in {"event", "toast"} for role, _ in lines)
        assert_json(artifact_body("windows", WIRE_CONTRACT["projected"]), tree)
        return
    if expected["tree"] == "minimal":
        assert tree["source"]["sequence"] == 9
        assert tree["nodes"] == []
        assert tree["scope"] == [{"window": 1, "package": "fixture", "state": "full"}]
        return
    if expected["tree"] == "projected-with-noise":
        for node in tree["nodes"][:2]:
            assert protocol.CHUNK_BYTES < len(node.pop("stateDescription")) <= 65536
    assert_json(artifact_body("tree", WIRE_CONTRACT["projected"]), tree)
    combined = observation(WIRE_CONTRACT["projected"])
    combined["tree"] = tree
    projected = ui_view.project(tree)
    records = body_lines(ui_view.render(ui_view.screen(combined, projected)))
    assert one_line(records, "screen")["unreadable"] is True
    button = one_line(records, "button", name="Pay & finish")
    assert button["ref"] == "e1"
    for field in (
        "roleDescription",
        "paneTitle",
        "tooltipText",
        "chromeRole",
        "targetUrl",
        "heading",
    ):
        assert button[field] == tree["nodes"][0][field]
    assert "dataSensitive" not in tree["nodes"][0]
    assert "dataSensitive" not in button
    assert "roleDescription" not in tree["nodes"][1]
    assert tree["nodes"][1]["paneTitle"] == ""
    assert not any(
        kind == "text" and attrs.get("name") == "Pay & finish"
        for kind, attrs in records
    )
    checkbox = one_line(records, "checkbox")
    assert checkbox["checked"] == "mixed"
    assert "ref" not in checkbox
    assert checkbox["ref-unavailable"] == "Original identity unavailable"
    indexed = one_line(records, "button", name="Delete")
    assert indexed["ref"] == "e4"
    assert "unreadable" not in indexed
    prefix = one_line(records, "text", name="Readable prefix")
    assert prefix["unreadable"] is True


@pytest.mark.parametrize("name", COMPOUND_EXPECTED)
def test_host_renders_device_compound_results_without_losing_steps(name, capsys):
    case = COMPOUND_RESULTS[name]
    expected_result, expected_exit, expected_lines = COMPOUND_EXPECTED[name]
    result = Result.model_validate(case["response"])
    assert_json(
        case["response"],
        result.model_dump(mode="json", by_alias=True, exclude_unset=True),
    )
    request = case["request"]
    result.data["requested"] = ui_client.requested_action(
        request["command"], request["args"]
    )
    original = result.wire()
    assert result.result == expected_result
    assert result.exit_code() == expected_exit
    ui_output.result_line(result, "fill", Output())
    lines = capsys.readouterr().out.splitlines()
    assert_json(
        parse_result_line(expected_lines[0]),
        parse_result_line("\n".join(lines), include_details=True),
    )
    assert lines[6:] == expected_lines[1:]
    assert_json(original, result.wire())


@pytest.mark.parametrize("name", ACTION_EXPECTED)
def test_host_consumes_device_action_facts_including_pending_responses(name, capsys):
    case = ACTION_RESULTS[name]
    expected_result, expected_exit, expected_lines = ACTION_EXPECTED[name]
    result = Result.model_validate(case["response"])
    assert_json(
        case["response"],
        result.model_dump(mode="json", by_alias=True, exclude_unset=True),
    )
    request = case["request"]
    result.data["requested"] = ui_client.requested_action(
        request["command"], request["args"]
    )
    original = result.wire()
    assert result.result == expected_result
    assert result.exit_code() == expected_exit
    ui_output.result_line(result, result.command, Output())
    lines = capsys.readouterr().out.splitlines()
    assert_json(
        parse_result_line(expected_lines[0]),
        parse_result_line("\n".join(lines), include_details=True),
    )
    assert lines[6:] == expected_lines[1:]
    assert_json(original, result.wire())


@pytest.mark.parametrize(("name", "state"), INPUT_COMPOUNDS.items())
def test_targeted_submit_keeps_the_fill_prefix_and_attempt_after_host_delivery(
    name, state, capsys
):
    sample = COMPOUND_RESULTS[name]
    result = Result.model_validate(sample["response"])
    assert result.result == state
    data = result.data
    assert data["dispatchStarted"] is True
    assert data["fill"]["data"]["verification"] == "matches"
    assert data["fill"]["data"]["actualValue"] == "hello"
    assert data["fill"]["data"]["sent"] is (name == "enter-up-failure")
    assert data["submit"]["data"]["sent"] is True
    assert data["submit"]["result"] == state
    original = result.wire()
    ui_output.result_line(result, "fill", Output())
    line = capsys.readouterr().out
    receipt = parse_result_line(line)
    assert receipt["submit"].startswith(state)
    assert "inputTarget=" in receipt["submit"]
    assert "keys=" in receipt["submit"]
    assert ("targetMismatch" in line) == (name == "enter-first-mismatch")
    assert ('"cleanup":[{' in line) == (name == "enter-up-failure")
    assert_json(original, result.wire())


@pytest.mark.parametrize(("name", "state"), INPUT_ACTIONS.items())
def test_host_preserves_input_conditions_in_text_json_and_requested_action(
    name, state, capsys
):
    sample = ACTION_RESULTS[name]
    request = sample["request"]
    result = Result.model_validate(sample["response"])
    result.data["requested"] = ui_client.requested_action(
        request["command"], request["args"]
    )
    original = result.wire()
    assert result.result == state
    assert result.data["dispatchStarted"] is True
    assert "expect" not in request["args"]
    assert "expect" not in result.data["requested"]
    if name == "global-back":
        assert "inputTarget" not in result.data
        assert result.data["selected"] == {"action": "back", "target": None}
        assert result.data["keys"]["returned"] == 2
        assert result.data["keys"]["successfulPrefix"] == [0, 1]
    elif name in {"node-key-target-mismatch", "key-up-failure"}:
        assert result.data["inputTarget"]["uid"] == 10089
        assert result.data["inputTarget"]["source"] == "node"
    else:
        assert result.data["inputTarget"] == {
            "package": None,
            "uid": -1,
            "source": "coordinates",
            "displayId": 0,
            "userId": 0,
        }
    if name == "node-touch":
        assert result.data["requested"]["action"] == "touch"
        assert "image" not in result.data
    if name == "node-key-target-mismatch":
        assert result.data["keys"]["failure"]["targetMismatch"] is True
        assert "gesture" not in result.data
    if name == "key-up-failure":
        assert result.data["keys"]["successfulPrefix"] == [0, 0]
        assert result.data["keys"]["failure"]["returned"] is False
        assert result.data["keys"]["cleanup"][0]["returned"] is False
    ui_output.result_line(result, result.command, Output())
    lines = capsys.readouterr().out
    receipt = parse_result_line(lines)
    concise_gesture = state == "done"
    assert ("inputTarget" in receipt) == (name != "global-back" and not concise_gesture)
    assert ("keys" in receipt) == (
        name in {"global-back", "node-key-target-mismatch", "key-up-failure"}
        and not concise_gesture
    )
    assert ("gesture" in receipt) == (
        name not in {"global-back", "node-key-target-mismatch", "key-up-failure"}
        and not concise_gesture
    )
    assert (receipt.get("channel") == "touch") == (name == "node-touch")
    assert ('"cleanup":[{' in lines) == (name == "key-up-failure")
    assert_json(original, result.wire())


@pytest.mark.parametrize(("name", "code"), COORDINATE_ADMISSION_ACTIONS.items())
def test_host_preserves_coordinate_admission_failure_before_dispatch(
    name, code, capsys
):
    sample = ACTION_RESULTS[name]
    result = Result.model_validate(sample["response"])
    result.data["requested"] = ui_client.requested_action(
        sample["request"]["command"], sample["request"]["args"]
    )
    original = result.wire()
    assert result.result == "not sent"
    assert result.exit_code() == 2
    assert result.error.code == code
    assert result.data["dispatchStarted"] is False
    assert result.data["selected"]["action"] == (
        "touch" if name == "node-touch-protected" else "tap"
    )
    assert "expect" not in result.data["requested"]
    assert "inputTarget" not in result.data
    assert "gesture" not in result.data
    ui_output.result_line(result, result.command, Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert receipt["code"] == code
    assert receipt["dispatchStarted"] is False
    assert "inputTarget" not in receipt
    assert "gesture" not in receipt
    assert_json(original, result.wire())


@pytest.mark.parametrize("name", WAIT_EXPECTED)
def test_host_consumes_device_wait_predicates_without_action_facts(name, capsys):
    case = WAIT_RESULTS[name]
    expected_result, expected_exit, expected_lines = WAIT_EXPECTED[name]
    result = Result.model_validate(case["response"])
    assert_json(
        case["response"],
        result.model_dump(mode="json", by_alias=True, exclude_unset=True),
    )
    original = result.wire()
    assert result.command == "wait"
    assert result.result == expected_result
    assert result.exit_code() == expected_exit
    assert not {"requested", "selected", "sent", "dispatchStarted"} & result.data.keys()
    ui_output.result_line(result, "wait", Output())
    lines = capsys.readouterr().out.splitlines()
    if expected_lines:
        assert_json(
            parse_result_line(expected_lines[0]),
            parse_result_line("\n".join(lines), include_details=True),
        )
        assert lines[6:] == expected_lines[1:]
    else:
        receipt = parse_result_line("\n".join(lines), include_details=True)
        assert receipt["command"] == "wait"
        assert receipt["result"] == expected_result
        printed = receipt["match"]
        predicate = result.data["predicate"]
        assert printed["condition"] == predicate["condition"]
        assert all(predicate[key] == value for key, value in printed.items())
        if "refs" in predicate:
            assert printed["refs"] == predicate["refs"]
        if expected_result == "done":
            assert "sequence" not in printed
    if name == "selector-static":
        assert result.data["predicate"]["refs"] == ["e300"]
    elif name in {
        "selector-multiple-partial",
        "gone-repeated-node-limit",
    }:
        assert result.data["predicate"]["refs"] == ["e401", "e402"]
    if name == "screen-change-cross-window":
        predicate = result.data["predicate"]
        assert predicate["change"]["windows"]["state"] == "changed"
        assert predicate["change"]["selection"]["state"] == "changed"
        assert predicate["change"]["content"]["state"] == "unknown"
        assert predicate["baselineSequence"] == 1
        assert predicate["baselineFinishedMs"] == 1000
        assert predicate["baselineAgeMs"] == 500
        assert predicate["baselineComputedAtMs"] == 1500
        assert (
            parse_result_line("\n".join(lines), include_details=True)["match"]["change"]
            == predicate["change"]
        )
    assert_json(original, result.wire())


@pytest.mark.parametrize("stream", ["stdout", "stderr"])
def test_host_consumes_device_output_chunks(stream, monkeypatch):
    fixture = WIRE_CONTRACT["output"]
    chunks = fixture["chunks"][stream]
    responses = {chunk["data"]["offset"]: chunk for chunk in chunks}
    requested = []

    async def read(command, args, timeout):
        assert command == "output.read"
        assert args["job"] == fixture["job"]
        assert args["stream"] == stream
        requested.append(args["offset"])
        return Result.model_validate(responses[args["offset"]])

    client = job_commands.JobClient(CliOptions(None, "default", False))
    monkeypatch.setattr(client, "call", read)
    meta = next(
        item for item in fixture["metadata"]["streams"] if item["stream"] == stream
    )
    body = asyncio.run(client.output(fixture["job"], stream, meta))
    expected = (
        bytes(index % 251 for index in range(CHUNK_BYTES + 7))
        if stream == "stdout"
        else b"diagnostic\n"
    )
    assert body == expected
    assert requested == list(responses)
    assert len(chunks) == (2 if stream == "stdout" else 1)
    assert meta["read"] == len(expected)
    assert meta["truncated"] is False


@pytest.mark.parametrize("name", FILE_FAILURE_EXPECTED)
def test_host_renders_device_file_failure_facts(name, capsys):
    case = FILE_FAILURES[name]
    expected_result, expected_exit, expected_lines = FILE_FAILURE_EXPECTED[name]
    result = Result.model_validate(case["response"])
    assert_json(
        case["response"],
        result.model_dump(mode="json", by_alias=True, exclude_unset=True),
    )
    original = result.wire()
    assert result.result == expected_result
    assert result.exit_code() == expected_exit
    with pytest.raises(typer.Exit) as stopped:
        job_commands.show(result, {}, False, Output(), device=None, session=None)
    assert stopped.value.exit_code == expected_exit
    text = capsys.readouterr().out
    assert_json(
        parse_result_line(expected_lines[0]),
        parse_result_line(text, include_details=True),
    )
    assert text.splitlines()[6:-1] == expected_lines[1:]
    assert_json(original, result.wire())


@pytest.mark.parametrize("name", sorted(CONTEXT_ACTIONS))
def test_host_consumes_production_context_without_replacing_execution_facts(
    name, capsys
):
    result = Result.model_validate(ACTION_RESULTS[name]["response"])
    original = result.wire()
    ui_output.result_line(result, result.command, Output(), observation_visible=True)
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    if name == "fill-original-effect":
        assert result.result == "done"
        assert result.data["fill"]["data"]["verification"] == "matches"
        assert result.data["effect"]["fields"]["text"] == {
            "before": "Old",
            "after": "New",
        }
        assert result.data["observedChange"]["windows"]["state"] == "unchanged"
        assert result.data["observedChange"]["content"]["state"] == "changed"
        for field, expected in {
            "baselineSequence": 17,
            "baselineFinishedMs": 1000,
            "baselineAgeMs": 500,
            "baselineComputedAtMs": 1500,
        }.items():
            assert result.data["observedChange"][field] == expected
            assert field not in receipt
        assert receipt["change"].startswith("unsettled")
        assert " at content" not in receipt["change"]
        assert 'actualValue="New"' in receipt["fill"]
        assert "effect" not in receipt
    elif name == "fill-relocated-submit":
        assert result.result == "done"
        fill = result.data["fill"]["data"]
        submit = result.data["submit"]["data"]
        assert fill["selected"]["target"]["ref"] == "old"
        assert fill["verificationTarget"]["ref"] == "new"
        assert fill["verification"] == "matches"
        assert (
            result.data["fill"]["reason"]
            == "Requested value matches the relocated input"
        )
        assert fill["platform"] == {"accepted": True, "callback": True}
        assert "verificationError" not in fill
        assert submit["selected"]["target"]["ref"] == "new"
        assert submit["sent"] is True
        assert receipt["submitTarget"] == "new"
    elif name == "fill-focused-input":
        assert result.result == "UNKNOWN"
        assert result.exit_code() == 3
        assert result.data["dispatchStarted"] is True
        assert result.data["fill"]["data"]["verification"] == "unobservable"
        assert result.data["fill"]["data"]["sent"] is True
        assert result.data["submit"]["result"] == "not sent"
        assert result.data["submit"]["data"]["sent"] is False
        assert "requested text is in focused new" in text
        next_slot = next(
            line for line in text.splitlines() if line.startswith("next: ")
        )
        assert "ime new" in next_slot
    elif name == "ref-repair-refused":
        assert result.result == "not sent"
        assert result.data["freshRepair"] is True
        assert receipt["timing"] == "ref-repair"
        assert ui_client.observation_body_needed(result.command, result)
        assert not result.data.get("snapshotBeforeAction")
        assert result.data["resolved"]["method"] == "original"
        assert (
            result.data["resolved"]["target"]["ref"]
            == (ACTION_RESULTS[name]["request"]["args"]["ref"])
        )
        assert result.data["dispatchStarted"] is False
    else:
        assert result.result == "not sent"
        assert result.error.code == "ambiguous"
        if result.command == "fill":
            assert 'fill=not sent, reason="Original ref signature' in text
        assert "candidate ref=candidate1" in text
        assert text.count("candidate ref=candidate1") == 1
        assert "candidates omitted" in text
    assert result.wire() == original


def test_host_consumes_directory_only_screen_change_as_a_current_predicate(capsys):
    result = Result.model_validate(
        WAIT_RESULTS["screen-change-directory-without-scope"]["response"]
    )
    assert result.result == "done"
    predicate = result.data["predicate"]
    assert predicate["complete"] is False
    assert predicate["observationProblem"]["code"] == "scopeUnknown"
    assert predicate["change"]["windows"]["state"] == "changed"
    assert predicate["change"]["content"]["state"] == "unknown"
    assert predicate["baselineSequence"] == 1
    assert predicate["baselineFinishedMs"] == 1000
    assert predicate["baselineAgeMs"] == 500
    assert predicate["baselineComputedAtMs"] == 1500
    ui_output.result_line(result, "wait", Output())
    text = capsys.readouterr().out
    printed = parse_result_line(text, include_details=True)["match"]
    assert printed["change"] == predicate["change"]
    assert "sequence" not in printed


def test_host_consumes_window_absence_and_generic_not_applicable_tree(capsys):
    case = WAIT_RESULTS["gone-window-absent"]
    result = Result.model_validate(case["response"])
    assert result.result == "done"
    assert result.exit_code() == 0
    predicate = result.data["predicate"]
    assert predicate["basis"] == "windowAbsent"
    assert predicate["windowId"] == 1
    assert predicate["complete"] is False
    assert [source["sequence"] for source in predicate["observations"]] == [1, 2]
    assert all(source["windowIds"] == [2] for source in predicate["observations"])
    tree_read = Result.model_validate(case["treeRead"])
    assert tree_read.data["state"] == "notApplicable"
    assert "bytes" not in tree_read.data
    assert result.data["artifacts"]["tree"] == {
        key: value for key, value in tree_read.data.items() if key != "capture"
    }
    assert "snapshotError" not in result.data
    ui_output.result_line(result, "wait", Output())
    printed = parse_result_line(capsys.readouterr().out, include_details=True)["match"]
    assert printed["basis"] == predicate["basis"]
    assert printed["windowId"] == predicate["windowId"]
    assert "sequence" not in printed


@pytest.mark.parametrize("name", sorted(SCROLL_ACTIONS))
def test_scroll_until_real_wire_keeps_search_and_step_facts(name, capsys):
    sample = ACTION_RESULTS[name]
    result = Result.model_validate(sample["response"])
    expected, count, dispatched = SCROLL_ACTIONS[name]
    assert result.result == expected
    assert result.data["completedSteps"] == count
    assert result.data["dispatchStarted"] is dispatched
    target = "contains" if "contains" in sample["request"]["args"] else "selector"
    assert result.data[target] == sample["request"]["args"][target]
    result.data["requested"] = ui_client.requested_action(
        result.command, sample["request"]["args"]
    )
    original = result.wire()
    ui_output.result_line(result, result.command, Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert receipt["completedSteps"] == count
    if expected == "done" and result.data["stopReason"] == "found":
        assert all(field not in receipt for field in ("direction", "container", "stop"))
        assert set(receipt["match"]) == {"complete", "unknown"}
        for field in ("complete", "unknown"):
            assert receipt["match"][field] == result.data["predicate"][field]
    else:
        assert receipt["stop"] == result.data["stopReason"]
    if name == "scroll-until-route-unavailable":
        assert result.reason == (
            "After scrolling 1 steps, the container is at its end; no target matched"
        )
        assert result.data["step"]["result"] == "not sent"
        assert result.data["step"]["command"] == "scroll-forward"
        assert result.data["step"]["error"]["message"] == result.reason
        assert result.data["stopReason"] == "routeUnavailable"
    elif target == "contains":
        predicate = result.data["predicate"]
        refs = ["inside", "second"] if count == 0 else ["inside"]
        assert predicate["refs"] == refs
        assert predicate["matches"] == len(refs)
        assert predicate["complete"] is (count == 0)
        assert predicate["matchedText"] == "Needle"
        assert "ref" not in predicate
        assert "candidates" not in predicate
        if expected != "done":
            assert receipt["match"]["refs"] == refs
        if count and name != "scroll-until-route-unavailable":
            assert result.data["step"]["result"] == "done"
            assert result.data["step"]["data"]["platform"]["callback"] is True
    elif expected == "done":
        assert result.data["predicate"]["refs"] == ["inside"]
    if name == "scroll-until-next-step-not-sent":
        assert result.data["step"]["index"] == 2
        assert result.data["step"]["result"] == "not sent"
        assert result.data["step"]["data"]["dispatchStarted"] is False
    if name == "scroll-until-final-check-unavailable":
        assert result.data["step"]["result"] == "done"
        assert result.data["finalCheckUnavailable"]["code"] == "snapshotBudget"
        assert receipt["finalCheckUnavailable"]["code"] == "snapshotBudget"
    if name == "scroll-until-callback-protocol":
        issue = result.data["step"]["data"]["platform"]["callbackError"]
        assert Problem.model_validate(issue).code == "actionProtocol"
        assert "4 bytes of trailing data" in issue["message"]
        assert receipt["step"]["data"]["platform"]["callbackError"]["code"] == (
            "actionProtocol"
        )
    if not dispatched:
        assert "step" not in result.data
    assert_json(original, result.wire())


@pytest.mark.parametrize(
    "name", ["chord-done", "type-done", "type-pending", "type-unmappable"]
)
def test_text_key_wire_keeps_actual_progress(name, capsys):
    sample = ACTION_RESULTS[name]
    result = Result.model_validate(sample["response"])
    request = sample["request"]
    result.data["requested"] = ui_client.requested_action(
        request["command"], request["args"]
    )
    before = result.wire()
    ui_output.result_line(result, request["command"], Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert ("keys" in receipt) is (result.result != "done")
    if name.startswith("type"):
        assert "Aa" not in text
    assert result.wire() == before
    if name == "type-pending":
        assert result.data["keys"]["inFlight"]["index"] == 1
    if name == "type-unmappable":
        assert result.data["keys"]["attempted"] == 0
        assert result.data["dispatchStarted"] is False


@pytest.mark.parametrize(
    "sample", WIRE_CONTRACT["notificationResults"], ids=lambda sample: sample["name"]
)
def test_notification_wire_preserves_objects_omissions_and_exit(sample, capsys):
    result = Result.model_validate(sample["response"])
    before = result.wire()
    ui_output.result_line(result, result.command, Output(), observed=False)
    text = capsys.readouterr().out
    assert "run snapshot" not in text
    assert "requested" not in result.data
    assert "capture" not in result.data
    assert "snapshotError" not in result.data
    assert "cleanup=" not in text
    assert "cleanup" not in result.data
    if result.data.get("notifications"):
        assert result.data["notifications"][0]["key"] in text
        item = result.data["notifications"][0]
        assert "selection" not in item
    if sample["name"] == "get-text-omitted":
        assert result.data["notifications"][0]["omitted"][0]["field"] == "text"
        assert '"length":200000' in text
        assert result.data["partial"] is True
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(CLIPBOARD_RESULTS))
def test_clipboard_wire_preserves_structure_current_admission_and_write_receipts(
    name, capsys
):
    sample = CLIPBOARD_RESULTS[name]
    result = Result.model_validate(sample["response"])
    before = result.wire()
    ui_output.result_line(result, result.command, Output(), observed=False)
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    assert "snapshot" not in text
    assert "capture" not in result.data
    assert "snapshotError" not in result.data
    if name == "structured":
        assert receipt["clipboard"] == "content"
        assert "ClipData returned" in text
        clip = result.data["clipboard"]
        assert clip["itemCount"] == 2
        assert clip["items"][0]["htmlText"] == "<b>first</b>"
        assert clip["items"][1]["uri"] == "content://example/item"
        assert "intent:#Intent" in text
    elif name.startswith("empty-"):
        assert result.data["read"]["returnedClip"] is False
        basis = result.data["read"]["emptyBasis"]
        assert basis["accepted"] is (name == "empty-admitted")
        assert basis["backgroundReadGranted"] is True
        assert basis["keyguardShowing"] is False
        assert basis["deviceLocked"] is False
        assert result.result == ("done" if name == "empty-admitted" else "UNKNOWN")
        assert receipt["clipboard"] == (
            "empty" if name == "empty-admitted" else "unavailable"
        )
        assert "clipboardReason" in receipt
        assert "emptyBasis" not in text
    else:
        assert result.data["write"] == {"attempted": True, "callReturned": True}
        assert result.data["readback"]["verification"] == (
            "matches" if name == "set-matches" else "unobservable"
        )
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(OPEN_ACTIONS))
def test_open_wire_keeps_requested_resolution_launch_and_landing_separate(name, capsys):
    sample = ACTION_RESULTS[name]
    result = Result.model_validate(sample["response"])
    request = sample["request"]
    result.data["requested"] = ui_client.requested_action("open", request["args"])
    before = result.wire()
    ui_output.result_line(result, "open", Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    data = result.data
    assert ("handler" in receipt) is (result.result != "done")
    if name == "open-resolver":
        assert result.result == "not sent"
        assert data["dispatchStarted"] is False
        assert "launchCode" not in data
        assert "ResolverActivity" in text
        assert "candidates" in receipt
        assert data["requested"]["intent"]["url"] == "https://example.org"
    else:
        unknown = name in {
            "open-landing-error",
            "open-unmatched",
            "open-pending",
        }
        assert result.result == ("UNKNOWN" if unknown else "done")
        assert result.exit_code() == (3 if unknown else 0)
        assert data["dispatchStarted"] is True
        assert ("launchCode" in receipt) is unknown
        assert ("launchCodeName" in receipt) is unknown
        if unknown:
            assert receipt["launchCode"] == data["launchCode"]
            assert receipt["launchCodeName"] == data["launchCodeName"]
        if (
            request["args"].get("intent", {}).get("action")
            == "android.intent.action.INSERT"
        ):
            assert (
                data["requested"]["intent"]["data"] == "content://contacts/Task 😀中文"
            )
            if unknown:
                assert (
                    receipt["requestedIntent"]["data"]
                    == data["requested"]["intent"]["data"]
                )
            else:
                assert "Task 😀中文" not in text
        assert ("landing" in receipt) is unknown
        if name == "open-video":
            assert data["resolvedType"] == "video/mp4"
            assert data["grantReadUriPermission"] is True
        if name.startswith("open-permission-error-"):
            assert (
                data["permissionPromptError"]["message"]
                == "Permission controller unavailable"
            )
            if unknown:
                assert receipt["permissionPromptError"] == data["permissionPromptError"]
            else:
                assert "permissionPromptError" not in receipt
            assert "landingError" not in data
        if name == "open-pending":
            assert data["landing"]["state"] == "pending"
        elif name == "open-landing-error":
            assert data["landing"]["state"] == "unknown"
            assert "landingError" in receipt
        elif name == "open-unmatched":
            assert data["landing"]["matchingTasks"] == []
            assert data["landing"]["visibleTasks"][0]["package"] == "other.app"
        else:
            assert data["landing"]["state"] == "observed"
            tasks = data["landing"]["matchingTasks"]
            assert len(tasks) == (3 if name == "open-multiple-match" else 1)
            if name in {"open-permission-prompt", "open-permission-prompt-virtual"}:
                assert tasks[0]["confirmation"] == "permissionPrompt"
                assert tasks[0]["uid"] == 10020
                assert tasks[0]["uid"] != data["handler"]["uid"]
                assert tasks[0]["taskIdentityComponent"] == data["handler"]["component"]
                assert receipt["coveredBy"] == [tasks[0]["activity"]]
            else:
                assert all(task["uid"] == data["handler"]["uid"] for task in tasks)
            assert all(
                task["displayId"]
                == (
                    7
                    if name
                    in {
                        "open-virtual",
                        "open-permission-prompt-virtual",
                        "open-permission-error-recovered-virtual",
                    }
                    else 0
                )
                for task in tasks
            )
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(SESSION_CLOSE_ACTIONS))
def test_session_close_wire_keeps_each_task_outcome(
    name: str, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = ACTION_RESULTS[name]
    assert sample["request"] == {"command": "session.close", "args": {}}
    result = Result.model_validate(sample["response"])
    assert result.command == "session close"
    assert result.result == SESSION_CLOSE_ACTIONS[name]
    assert result.exit_code() == (1 if name == "session-close-partial" else 0)
    before = result.wire()
    cli.render_summary(result, Output())
    text = capsys.readouterr().out
    tasks = result.data["taskResults"]
    assert parse_result_line(text, include_details=True)["taskResults"] == tasks
    for task in tasks:
        assert task["origin"] in {"created", "borrowed", "pulledIn", "unknown"}
        assert task["handledAs"] in {"agent", "user"}
        assert task["appName"] is None or isinstance(task["appName"], str)
        if task["returnConfirmed"]:
            assert task["returnEvidence"] in {
                "observed",
                "callReturned",
                "movedOutsideProduct",
                "removed",
            }
            assert "returnError" not in task
        else:
            assert "returnEvidence" not in task
            assert task["returnError"]["message"]
    if name == "task-return-listener-unknown-close":
        assert tasks
        for task in tasks:
            assert task["origin"] == "unknown"
            assert task["handledAs"] == "user"
            assert task["destination"] == "mainBottom"
            assert task["returnConfirmed"] is True
            assert task["appName"] == "Fixture Notes"
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(WORK_TASK_ACTIONS))
def test_work_task_wire_reports_borrowing_protection_and_departure(
    name: str, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = ACTION_RESULTS[name]
    result = Result.model_validate(sample["response"])
    before = result.wire()
    ui_output.result_line(result, sample["request"]["command"], Output())
    text = capsys.readouterr().out
    if name == "open-borrowed":
        assert result.data["taskAction"]["kind"] == "borrow"
        assert result.data["taskAction"]["origin"] == "borrowed"
        assert result.data["taskAction"]["handledAs"] == "user"
        assert "taskAction=" in text
    elif name == "open-created-multiple-task":
        assert result.result == "done"
        assert result.exit_code() == 0
        assert result.data["taskAction"]["kind"] == "start"
        assert (
            parse_result_line(text, include_details=True)["taskAction"]
            == result.data["taskAction"]
        )
    elif name == "snapshot-main-protection":
        returned = result.data["mainProtection"]["returned"]
        assert returned
        assert all(task["returnEvidence"] for task in returned)
        assert "confirmed the reported tasks returned" in text
    else:
        assert result.result == "not sent"
        assert result.error is not None
        assert result.error.code == "taskLeftWorkDisplay"
        assert result.data["taskMovement"]["leftTaskIds"]
        assert result.data["uiRefsInvalidated"] is True
        assert "Do not reopen it automatically" in text
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(SESSION_PROTECTION_ACTIONS))
def test_session_open_wire_reports_registered_protection_before_work_continues(
    name: str, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = ACTION_RESULTS[name]
    assert sample["request"]["command"] == "session.open"
    assert sample["request"]["args"]["displayKind"] == "virtual"
    result = Result.model_validate(sample["response"])
    assert result.result == "done"
    assert result.exit_code() == 0
    before = result.wire()
    cli.render_summary(result, Output())
    text = capsys.readouterr().out
    protection = result.data["mainProtection"]
    assert parse_result_line(text, include_details=True)["mainProtection"] == protection
    if name == "session-open-command-protection":
        assert protection["mode"] == "commandOnly"
        assert protection["listenerError"]
        assert protection["message"] == (
            "Main-screen protection is active only while a command is running."
        )
        assert protection["message"] in text
    else:
        assert protection["mode"] == "eventDriven"
        assert protection["listenerError"] is None
        assert "message" not in protection
        assert "active only while a command is running" not in text
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(TASK_RETURN_STATUS_ACTIONS))
def test_task_return_status_wire_preserves_schedule_terminal_and_visibility_facts(
    name: str, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = ACTION_RESULTS[name]
    assert sample["request"] == {"command": "status", "args": {}}
    result = Result.model_validate(sample["response"])
    assert result.result == "done"
    assert result.exit_code() == 0
    before = result.wire()
    Output().heading(result)
    text = capsys.readouterr().out
    data = result.data
    for field in ("workDisplays", "finalHandlings", "taskVisibilityWarning"):
        if not data[field] and field != "workDisplays":
            assert field + "=" not in text
            continue
        assert parse_result_line(text, include_details=True)[field] == data[field]
    assert isinstance(data["sampledAtElapsedMs"], int)
    assert isinstance(data["sampledAtEpochMs"], int)
    if name == "task-return-initial-status":
        assert data["finalHandlings"] == []
        display = data["workDisplays"][0]
        assert display["initialAttemptCompleted"] is False
        assert display["taskResults"][0]["returnConfirmed"] is False
        assert "task return is in progress" in text
        assert "next return attempt at about" not in text
        assert "final handling at about" not in text
    elif name == "task-return-pending-status":
        assert data["finalHandlings"] == []
        display = data["workDisplays"][0]
        assert display["initialAttemptCompleted"] is True
        # The fixture samples this schedule at authorization end.
        ended_at = data["sampledAtElapsedMs"]
        assert display["nextRetryAtElapsedMs"] == ended_at + 10_000
        assert display["finalHandlingAtElapsedMs"] == ended_at + 300_000
        assert display["taskResults"][0]["appName"] == "Fixture Notes"
        assert display["taskResults"][0]["returnConfirmed"] is False
        assert "next return attempt at about" in text
        assert "final handling at about" in text
    else:
        assert data["workDisplays"] == []
        terminal = data["finalHandlings"][0]
        assert terminal["acknowledgedAtElapsedMs"] is None
        task = terminal["taskResults"][0]
        assert task["appName"] == "Fixture Notes"
        assert task["returnConfirmed"] is False
        assert "displayIdBeforeFinalHandling" in task
        assert task["handledAsBeforeFinalHandling"] == "user"
        assert task["returnError"]["message"]
        assert "onMain records the task's location; return is unconfirmed" in text
        assert "next return attempt" not in text
        assert "final handling at about" not in text
    assert data["taskVisibilityWarning"] is None
    assert result.wire() == before


@pytest.mark.parametrize("name", sorted(TASK_RETURN_SESSION_ACTIONS))
def test_task_return_session_wire_keeps_refusal_separate_from_residual_warning(
    name: str, capsys: pytest.CaptureFixture[str]
) -> None:
    sample = ACTION_RESULTS[name]
    assert sample["request"]["command"] == "session.open"
    assert sample["request"]["args"]["displayKind"] == "main"
    result = Result.model_validate(sample["response"])
    before = result.wire()
    cli.render_summary(result, Output())
    text = capsys.readouterr().out
    if name == "task-return-pending-open":
        assert result.result == "not sent"
        assert result.exit_code() == 2
        assert result.error is not None
        assert result.error.code == "taskReturnPending"
        assert "code=taskReturnPending" in text
        assert result.error.message in text
        assert "Try again in about" in text
    else:
        assert result.result == "done"
        assert result.exit_code() == 0
        assert result.data["target"] == {"kind": "main", "displayId": 0}
        warning = result.data["taskVisibilityWarning"]
        assert warning["message"] in text
        tasks = warning["taskResults"]
        assert tasks
        assert tasks[0]["appName"] == "Fixture Notes"
        assert tasks[0]["returnConfirmed"] is False
        assert (
            parse_result_line(text, include_details=True)["taskVisibilityWarning"]
            == warning
        )
        assert "Try again in" not in text
    assert result.wire() == before
