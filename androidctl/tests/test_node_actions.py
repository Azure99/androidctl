import json

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import node_facts, ui_client, ui_output, ui_view
from androidctl.cli_options import CliOptions
from androidctl.output import Output
from androidctl.protocol import Fault, Result
from ui_test_support import load_wire_contract, node, parse_result_line


@pytest.mark.parametrize(
    ("arguments", "choice"),
    [
        (["action", "e1", "--action-id", "268435456"], {"actionId": 268435456}),
        (["action", "e1", "--action-label", " 分享 "], {"actionLabel": " 分享 "}),
        (
            ["action", "e1", "--action-name", "context-click"],
            {"actionName": "context-click"},
        ),
        (["reveal", "e1"], {}),
    ],
)
def test_explicit_action_callbacks_keep_the_choice_and_default_screenshot(
    monkeypatch, arguments, choice
):
    calls = []

    async def call(self, command, args):
        calls.append((command, args))
        raise Fault("testBoundary", "Stop at the existing client boundary")

    monkeypatch.setattr(ui_client.UiClient, "call", call)
    response = CliRunner().invoke(cli.app, [*arguments, "--screenshot"])
    assert response.exit_code == 2, response.output
    assert len(calls) == 1
    command, args = calls[0]
    assert command == arguments[0]
    assert args.items() >= {"ref": "e1", **choice}.items()
    assert args["screenshot"] is True
    assert "imageFormat" not in args
    assert "marks" not in args
    assert ui_client.requested_action(command, args) == {
        "action": command,
        "target": {"ref": "e1"},
        **choice,
    }


@pytest.mark.parametrize(
    "choice",
    [
        {},
        {"actionId": 16, "actionLabel": "click"},
        {"actionId": 16, "actionName": "click"},
        {"actionLabel": "click", "actionName": "click"},
        {"actionName": ""},
        {"actionName": True},
        {"actionId": True},
        {"actionId": 16.0},
        {"actionId": "16"},
        {"actionId": 2**31},
        {"actionId": -(2**31) - 1},
        {"actionLabel": ""},
    ],
)
def test_invalid_action_choices_are_rejected_before_any_connection(tmp_path, choice):
    request = ui_client.UiInvocation(
        "action", {"ref": "e1", **choice}, ui_client.View()
    )
    context = CliOptions(None, "task", True, workspace_root=tmp_path)
    with pytest.raises(Fault, match="action"):
        ui_client.prepare_ui(request, context)


def test_action_label_is_an_observable_attribute_without_becoming_find_text():
    before = node("e1", "text", "Target", clickable=False)
    before["actions"] = [268435456]
    before["actionLabels"] = {"0": "Old"}
    after = {**before, "actionLabels": {"0": "New"}}
    projected = ui_view.project({"nodes": [after]})
    assert projected[0].target
    assert projected[0].attributes["ref"] == "e1"
    assert projected[0].attributes["actions"] == [{"label": "New"}]
    assert ui_view.find(projected, "New") == []
    assert ui_view.find(projected, "Target") == projected


@pytest.mark.parametrize(
    "choice",
    [
        ["--action-id", "16"],
        ["--action-label", "click"],
        ["--action-name", "context-click"],
    ],
)
def test_reveal_rejects_every_explicit_action_choice_before_connection(
    tmp_path, monkeypatch, choice
):
    async def no_call(*args, **kwargs):
        pytest.fail("Invalid reveal options reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", no_call)
    response = CliRunner().invoke(
        cli.app, ["--workspace-root", str(tmp_path), "reveal", "e1", *choice]
    )
    assert response.exit_code == 2, response.output
    assert f"No such option: {choice[0]}" in response.output


@pytest.mark.parametrize("id", [1, 2, 4, 8, 64, 128, 16908342, 16908348, 16908383])
def test_default_and_parameterized_advertisements_do_not_expand_passive_targets(id):
    value = node("e1", "text", "Body", clickable=False)
    value["actions"] = [id]
    value["actionLabels"] = {"0": "Custom label"}
    assert not ui_view.is_target(value)
    assert "ref" not in ui_view.attributes(value, boxes=False)
    rendered = ui_view.render(ui_view.project({"nodes": [value]}, all_nodes=True))
    if id in node_facts.ACTION_NAMES:
        assert f'+{node_facts.action_name(id)}="Custom label"' in rendered
    else:
        assert 'action-label="Custom label"' in rendered


@pytest.mark.parametrize(
    "name",
    [
        "explicit-action-id",
        "explicit-action-label",
        "explicit-action-name",
        "explicit-custom-name",
        "reveal-offscreen",
    ],
)
def test_shared_action_receipts_keep_the_actual_choice_in_lines_and_json(name, capsys):
    sample = next(
        item for item in load_wire_contract()["actionResults"] if item["name"] == name
    )
    result = Result.model_validate(sample["response"])
    result.data["requested"] = ui_client.requested_action(
        sample["request"]["command"], sample["request"]["args"]
    )
    original = result.wire()
    ui_output.result_line(result, result.command, Output())
    lines = capsys.readouterr().out
    assert "Selected:" in lines
    assert '"actionId":' in lines
    assert "Requested:" in lines
    assert result.wire() == original
    encoded = json.loads(result.model_dump_json(by_alias=True))
    assert encoded["data"]["selected"]["actionId"] in {268435456, 16908342, 16908348}
    if "actionName" in sample["request"]["args"]:
        expected = sample["request"]["args"]["actionName"]
        assert result.data["requested"]["actionName"] == expected
        assert result.data["selected"]["action"] == expected
    if name == "reveal-offscreen":
        assert result.result == "done"
        assert result.data["reveal"]["visible"] is False
        assert "reveal" not in parse_result_line(lines)
        assert encoded["data"]["reveal"]["visible"] is False
