import json

import pytest

from androidctl import app, daemon, ui_client, ui_output
from androidctl.output import Output
from androidctl.protocol import Fault, Problem, Result
from ui_test_support import parse_result_line


def test_receipt_fields_keep_quoted_semicolons_and_separate_fresh_marker(capsys):
    result = Result(
        command="find",
        result="failed",
        reason="Cached sample had zero matches; fresh collection failed",
        data={"predicate": {"matchedText": "name; fresh; code=timeout"}},
    )
    ui_output.result_line(result, "find", Output())
    receipt = parse_result_line(capsys.readouterr().out, include_details=True)
    assert receipt["result"] == "failed"
    assert receipt["match"] == result.data["predicate"]
    assert "fresh" not in receipt
    assert "code" not in receipt


def test_repair_rejection_reports_its_sample_timing_without_resolving_a_target(capsys):
    result = Result(
        command="click",
        result="not sent",
        error=Problem(code="stale", subject="ref", message="REF could not be verified"),
        data={"freshRepair": True},
    )
    original = result.wire()
    ui_output.result_line(result, "click", Output(), observation_visible=True)
    text = capsys.readouterr().out
    assert parse_result_line(text, include_details=True)["timing"] == "ref-repair"
    assert "Rejected REF was not verified for this sample" in text
    assert "before-action" not in text
    assert "Resolved:" not in text
    assert result.wire() == original


@pytest.mark.parametrize(
    ("command", "condition"),
    [("wait", "selector"), ("scroll-until", "selector")],
)
def test_match_summary_prints_twenty_refs_and_total_without_changing_json(
    command, condition, capsys
):
    refs = [f"e{index}" for index in range(35)]
    result = Result(
        command=command,
        result="done",
        data={
            "predicate": {"condition": condition, "refs": refs, "matches": len(refs)}
        },
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    predicate = parse_result_line(capsys.readouterr().out, include_details=True)[
        "match"
    ]
    assert predicate["refs"] == refs[:20]
    assert predicate["matches"] == 35
    assert result.wire() == original


def test_found_scroll_preserves_the_devices_settle_fact():
    data = {"stopReason": "found", "predicate": {"matches": 1}}
    assert ui_output.change_summary(data) is None
    assert ui_output.change_summary({**data, "settle": "unsettled"}) == (
        "change=unsettled (page may still be transitioning)"
    )
    assert ui_output.change_summary(
        {**data, "observedChange": {"state": "changed"}}
    ) == ("change=changed")


@pytest.mark.parametrize(
    "issue",
    [
        {"code": "arguments", "argument": "key"},
        {"code": "stale", "subject": "image"},
        {"code": "changed", "subject": "container"},
    ],
)
def test_problem_qualifiers_survive_host_boundaries_and_default_text(issue, capsys):
    problem = Problem.model_validate(
        {**issue, "message": "diagnostic" * 500, "stage": "preflight"}
    )
    fault = Fault.from_problem(problem)
    assert fault.problem.wire() == problem.wire()
    received = Problem.model_validate(daemon.bounded_problem(fault.problem))
    assert received.diagnostic_truncated is True
    assert received.argument == problem.argument
    assert received.subject == problem.subject
    result = Result(command="key", result="not sent", error=received)
    original = result.wire()
    for render in (
        lambda: Output().heading(result),
        lambda: app.render_summary(result, Output()),
        lambda: ui_output.result_line(result, "key", Output()),
    ):
        render()
        text = capsys.readouterr().out
        receipt = parse_result_line(text, include_details=True)
        for field, value in issue.items():
            assert receipt[field] == value
            assert text.count(f"{field}=") == 1
        assert receipt["stage"] == "preflight"
        assert text.count("stage=") == 1
        assert result.wire() == original


@pytest.mark.parametrize("command", ["check", "fill", "wait", "scroll-until"])
def test_receipt_summaries_keep_known_facts_without_inventing_full_values(
    command, capsys
):
    summary = {
        "preview": "Observed prefix",
        "length": 65536,
        "omitted": 65521,
        "unit": "utf16",
    }
    if command == "check":
        data = {
            "verification": "matches",
            "actualValue": "true",
            "stateDescriptionSummary": summary,
        }
        field = "stateDescriptionSummary"
    elif command == "fill":
        data = {
            "dispatchStarted": True,
            "focus": {"result": "done", "data": {"sent": True}},
            "fill": {
                "result": "done",
                "data": {
                    "sent": True,
                    "verification": "matches",
                    "actualValueSummary": summary,
                },
            },
            "submit": {"result": "not sent", "data": {"sent": False}},
        }
        field = "actualValueSummary"
    elif command == "scroll-until":
        data = {
            "containsSummary": summary,
            "completedSteps": 1,
            "predicate": {"condition": "scroll-until", "refs": ["e1", "e2"]},
        }
        field = "containsSummary"
    else:
        data = {"predicate": {"condition": "text", "matchedTextSummary": summary}}
        field = "matchedTextSummary"
    result = Result(
        command=command,
        result="failed" if command in {"fill", "scroll-until"} else "done",
        data=data,
    )
    original = result.wire()
    ui_output.result_line(result, command, Output())
    text = capsys.readouterr().out
    receipt = parse_result_line(text, include_details=True)
    if command == "fill":
        assert (
            field + "=" + json.dumps(summary, separators=(",", ":")) in receipt["fill"]
        )
    elif command == "wait":
        assert receipt["match"][field] == summary
    else:
        assert receipt[field] == summary
    assert result.wire() == original
    if command == "fill":
        assert 'verification="matches"' in receipt["fill"]
        assert receipt["submit"].startswith("not sent")
        assert "actualValue=" not in receipt["fill"]
    elif command == "wait":
        assert "matchedText" not in receipt["match"]
    elif command == "scroll-until":
        assert "contains" not in receipt
        assert receipt["match"]["refs"] == ["e1", "e2"]
        ui_client.print_delivery(
            ui_client.UiExecution(result, None, True),
            output=Output(),
            command=command,
            as_json=True,
        )
        assert json.loads(capsys.readouterr().out) == original
