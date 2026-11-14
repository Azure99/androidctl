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
    receipt = parse_result_line(capsys.readouterr().out)
    assert receipt["result"] == "failed"
    assert receipt["match"] == result.data["predicate"]
    assert "fresh" not in receipt
    assert "code" not in receipt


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
        receipt = parse_result_line(text)
        for field, value in issue.items():
            assert receipt[field] == value
            assert text.splitlines()[0].count(f"{field}=") == 1
        assert receipt["stage"] == "preflight"
        assert text.splitlines()[0].count("stage=") == 1
        assert result.wire() == original
