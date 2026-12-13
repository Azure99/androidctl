from collections.abc import Callable
from dataclasses import dataclass
from importlib.resources import files

import pytest
import typer

from androidctl import app as cli
from androidctl import job_commands, ui_output
from androidctl.output import Fact, Output, Slot, WrittenFile
from androidctl.protocol import Result, completed
from ui_test_support import load_wire_contract


def render_ui(result: Result, output: Output) -> None:
    ui_output.result_line(result, result.command, output, observed=False)


def render_ui_with_observation(result: Result, output: Output) -> None:
    ui_output.result_line(
        result, result.command, output, observed=True, observation_visible=True
    )


def render_output_query(result: Result, output: Output) -> None:
    with pytest.raises(typer.Exit):
        job_commands.show(
            result,
            streams={},
            as_json=False,
            delivery=output,
            device=None,
            session=None,
            files=[WrittenFile(name="path", path="build.log")],
        )


def render_syntax_error(result: Result, output: Output) -> None:
    cli.render_summary(
        result,
        output,
        next_steps=["inspect accepted syntax with: androidctl open --help"],
    )


@dataclass(frozen=True)
class Example:
    result: Result
    markers: dict[Fact, str]
    render: Callable[[Result, Output], None] = render_ui


def load_output_examples() -> list[Example]:
    actions = {
        sample["name"]: Result.model_validate(sample["response"])
        for sample in load_wire_contract()["actionResults"]
    }
    return [
        Example(
            actions["node-key-target-mismatch"],
            {
                Fact.DISPATCH: "sent: true",
                Fact.INPUT_ARGUMENTS: "inputTarget=",
                Fact.DISPATCH_ROUTE: "dispatchStarted=true",
                Fact.SELECTED_OBJECTS: "ref=e7",
            },
        ),
        Example(
            actions["fill-focused-input"],
            {
                Fact.STEP_OUTCOMES: "fill=UNKNOWN",
                Fact.CHANGE: "change=unknown",
                Fact.FOCUSED_EDITOR: "ime new",
                Fact.FOCUSED_TEXT: "requested text is in focused new",
                Fact.UNCERTAIN: "Do not repeat automatically",
            },
        ),
        Example(
            actions["fill-relocated-submit"],
            {Fact.SELECTED_OBJECTS: "submitTarget=new"},
        ),
        Example(
            Result(
                command="click",
                result="not sent",
                data={"requested": {"target": {"ref": "e7"}}},
            ),
            {Fact.SELECTED_OBJECTS: "requestedRef=e7"},
        ),
        Example(
            actions["scroll-until-platform-unknown"],
            {Fact.PREDICATE: "match=", Fact.SEARCH_PROGRESS: "completedSteps="},
        ),
        Example(actions["range-differs"], {Fact.VALUE_VERIFICATION: "verification="}),
        Example(actions["open-landing-error"], {Fact.LAUNCH_RESULT: "landingError="}),
        Example(
            actions["open-borrowed"],
            {
                Fact.TASK_ACTION: "taskAction=",
                Fact.RESULT_DETAIL: "App outcome is not verified",
                Fact.SELECTED_OBJECTS: "display=7",
            },
        ),
        Example(
            actions["snapshot-main-protection"],
            {
                Fact.MAIN_PROTECTION: "mainProtection=",
                Fact.TASK_DETAILS: "returnEvidence=callReturned",
                Fact.TASK_GUIDANCE: "Do not repeat the action; tell the user.",
            },
        ),
        Example(
            actions["click-task-left-work-display"],
            {
                Fact.TASK_MOVEMENT: "taskMovement=",
                Fact.TASK_RESULTS: "taskResults=",
                Fact.INVALIDATED_REFS: "uiRefsInvalidated=true",
                Fact.USER_STOP: "Stop and tell the user.",
                Fact.TASK_STOP_CONTEXT: "Do not reopen it automatically.",
            },
        ),
        Example(
            actions["snapshot-empty-work-display"],
            {
                Fact.OPEN_APP: "Open an app first.",
                Fact.DELIVERY_PROBLEMS: "snapshotProblem=",
            },
        ),
        Example(
            actions["snapshot-absent-window"],
            {Fact.ADJUST_SCOPE: "Adjust the requested window or package."},
        ),
        Example(
            actions["session-close-returned"],
            {
                Fact.PREVIOUS_SESSION: "previousSession=",
                Fact.CLOSED_TASKS: "taskResults=",
                Fact.CLEANUP_CONFIRMED: "UI cleanup confirmed",
            },
            render=cli.render_summary,
        ),
        Example(
            actions["task-visibility-warning-open"],
            {
                Fact.VISIBILITY_WARNING: "taskVisibilityWarning=",
                Fact.DISPLAY_TARGET: "target=",
            },
            render=cli.render_summary,
        ),
        Example(
            completed(
                "status",
                {
                    **actions["task-return-terminal-status"].data,
                    "device": "phone",
                    "worker": "ready",
                    "session": {"ui": 0, "shell": 0, "file": 0},
                },
            ),
            {
                Fact.WORK_DISPLAYS: "workDisplays=",
                Fact.FINAL_HANDLINGS: "finalHandlings=",
            },
            render=cli.render_status,
        ),
        Example(
            completed(
                "status",
                {
                    "device": "phone",
                    "worker": "ready",
                    "session": {
                        "name": "default",
                        "pairingName": "desk",
                        "target": {"kind": "virtual", "displayId": 7},
                        "idleSeconds": 0,
                        "idleRemainingSeconds": 600,
                        "ui": 0,
                        "shell": 0,
                        "file": 0,
                    },
                },
            ),
            {Fact.SESSION_DISPLAY: "target="},
            render=cli.render_status,
        ),
        Example(
            completed(
                "snapshot",
                {
                    "exposedTaskId": 12,
                    "taskMovement": {"leftTaskIds": [20]},
                    "snapshotPath": "page.txt",
                    "snapshotCompleteness": {"partial": True},
                    "context": {"deviceId": "phone", "deviceSource": "sole"},
                },
            ),
            {
                Fact.CONTEXT: "device=phone(sole)",
                Fact.EXPOSED_TASK: "exposedTaskId=12",
                Fact.OBSERVATION_PATH: "snapshotPath=",
                Fact.SAMPLE_COMPLETENESS: "observationWarning=",
            },
            render=render_ui_with_observation,
        ),
        Example(
            completed(
                "find",
                {
                    "snapshotCached": True,
                    "snapshotPath": "matches.txt",
                    "matches": 1,
                    "offscreenMatches": 0,
                },
            ),
            {Fact.OBSERVATION_TIMING: "cached; matches=1"},
            render=render_ui_with_observation,
        ),
        Example(
            completed(
                "screenshot",
                {
                    "imagePath": "screen.png",
                    "image": {
                        "width": 100,
                        "height": 200,
                        "sourceWidth": 100,
                        "sourceHeight": 200,
                        "mappingKnown": True,
                        "mimeType": "image/png",
                    },
                },
            ),
            {Fact.IMAGE_PATH: "imagePath=", Fact.IMAGE_PROPERTIES: "imageSize="},
        ),
        Example(
            completed(
                "back",
                {
                    **actions["global-back"].data,
                    "observedChange": {"state": "unchanged"},
                    "settle": "unsettled",
                    "noChangeObserved": True,
                },
            ),
            {Fact.NO_CHANGE_OBSERVED: "  no change observed"},
            render=render_ui_with_observation,
        ),
        Example(
            Result(
                command="click",
                result="UNKNOWN",
                data={
                    "dispatchStarted": True,
                    "platform": {
                        "accepted": True,
                        "callback": None,
                        "callbackError": {
                            "code": "actionProtocol",
                            "message": "Invalid callback",
                        },
                    },
                    "localCloseError": "Close failed",
                },
            ),
            {
                Fact.ACTION_CALLBACK: "callbackError=",
                Fact.MISSING_OBSERVATION: "Observation unavailable",
                Fact.CHECK_CONNECTION: "Inspect the local connection",
                Fact.LOCAL_CLOSE_ERROR: "localCloseError=",
            },
        ),
        Example(
            completed("clipboard.get", {"read": {"returnedClip": True}}),
            {Fact.CLIPBOARD_CONTENTS: "clipboard=content"},
        ),
        Example(
            completed("notifications.list", {"deliveredCount": 0}),
            {Fact.NOTIFICATION_RESULTS: "deliveredCount=0"},
        ),
        Example(
            completed("select", {"afterSelection": {"start": 0, "end": 1}}),
            {Fact.SELECTION_RESULT: "afterSelection="},
        ),
        Example(
            completed(
                "devices",
                {
                    "devices": [],
                    "context": {"deviceSource": "config"},
                    "selectionError": {"message": "Choose a device"},
                },
            ),
            {
                Fact.SELECTION_PROBLEM: "Selection: Choose a device",
                Fact.DEVICE_SOURCE: "deviceSource=config",
                Fact.EMPTY_RESULT: "no paired devices",
            },
            render=cli.render_devices,
        ),
        Example(
            completed("device select", reason="phone"),
            {Fact.SELECTED_DEVICE: 'device="phone"'},
            render=cli.render_selection,
        ),
        Example(
            Result(
                command="open",
                result="not sent",
                error={"code": "arguments", "message": "Bad URL", "argument": "url"},
            ),
            {
                Fact.ACCEPTED_SYNTAX: "inspect accepted syntax",
                Fact.ERROR_DIAGNOSTIC: "argument=url",
            },
            render=render_syntax_error,
        ),
        Example(
            completed("job output", {"job": "build", "output": {"state": "pending"}}),
            {
                Fact.JOB_ID: "job=build",
                Fact.OUTPUT_QUERIES: "build-stdout.bin",
                Fact.WRITTEN_FILES: 'path="build.log"',
            },
            render=render_output_query,
        ),
    ]


EXAMPLES = load_output_examples()


def test_every_receipt_fact_has_a_skill_row_and_an_output_example() -> None:
    guide = (
        files("androidctl.agent_skill")
        .joinpath("reference.md")
        .read_text(encoding="utf-8")
    )
    _, header, after_header = guide.partition("| Slot | Fact | What it tells you |")
    assert header
    table, _, _ = after_header.strip().partition("\n\n")
    _, _, table_rows = table.partition("\n")
    rows = []
    for row in table_rows.splitlines():
        slot, label, explanation = row.strip("|").split("|")
        assert explanation.strip()
        rows.append((slot.strip(), label.strip()))
    expected = [
        ("Body" if fact.slot == Slot.BODY else f"`{fact.slot}:`", fact.label)
        for fact in Fact
    ]
    assert sorted(rows) == sorted(expected)
    covered: set[Fact] = set()
    for example in EXAMPLES:
        covered.update(example.markers)
    assert covered == set(Fact)


@pytest.mark.parametrize(
    "example", EXAMPLES, ids=lambda example: example.result.command
)
def test_guide_facts_match_their_rendered_slots(
    example: Example, capsys: pytest.CaptureFixture[str]
) -> None:
    example.render(example.result, Output())
    _, _, receipt = capsys.readouterr().out.partition("\n")
    sections: dict[Slot, str] = {}
    current_slot = None
    for line in receipt.splitlines():
        if not line.startswith("  "):
            if Slot.NEXT in sections:
                current_slot = Slot.BODY
            else:
                name, _, _ = line.partition(": ")
                current_slot = Slot(name)
        assert current_slot is not None
        sections[current_slot] = sections.get(current_slot, "") + line + "\n"
    for fact, marker in example.markers.items():
        matches = [slot for slot, content in sections.items() if marker in content]
        assert matches == [fact.slot], (fact, marker, receipt)
