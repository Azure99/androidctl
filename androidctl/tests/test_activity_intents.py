import json

import pytest
from typer.testing import CliRunner

from androidctl import activity_intents, local_call, ui_client, ui_output
from androidctl import app as cli
from androidctl.cli_options import CliOptions, CommandFailure
from androidctl.local_call import BoundDevice
from androidctl.output import Output
from androidctl.protocol import Result, completed
from androidctl.ui_client import UiInvocation, View
from ui_test_support import parse_result_line


@pytest.fixture
def calls(monkeypatch):
    received = []

    async def bind(client, deadline):
        client.binding = BoundDevice("device-uuid", "explicit")
        return client.binding

    async def call(client, command, args, **kwargs):
        received.append((client.identifier, client.session, command, args))
        return completed(
            command,
            {
                "launchCode": 2,
                "launchCodeName": "START_TASK_TO_FRONT",
                "handler": {"component": "contacts.app/contacts.app.EditorAlias"},
                "landing": {
                    "state": "observed",
                    "matchingTasks": [
                        {
                            "taskId": 9,
                            "displayId": 0,
                            "package": "contacts.app",
                            "uid": 10001,
                        }
                    ],
                },
            },
        )

    monkeypatch.setattr(local_call.LocalCall, "call", call)
    monkeypatch.setattr(local_call.LocalCall, "bind", bind)
    return received


def test_typed_callback_preserves_activity_fields(calls):
    response = CliRunner().invoke(
        cli.app,
        [
            "open",
            "--action",
            "android.intent.action.INSERT",
            "--data",
            "content://contacts/task",
            "--mime-type",
            "vnd.android.cursor.dir/contact",
            "--category",
            "category.first",
            "--category",
            "category.second",
            "--package",
            "contacts.app",
            "--component",
            "contacts.app/.EditorAlias",
            "--grant-read-uri-permission",
            "--device",
            "chosen",
            "-s",
            "intent-task",
            "--json",
        ],
    )
    assert response.exit_code == 0, response.output
    device, session, command, args = calls[0]
    assert (device, session, command) == ("chosen", "intent-task", "open")
    intent = args["intent"]
    assert intent["data"] == "content://contacts/task"
    assert intent["mimeType"] == "vnd.android.cursor.dir/contact"
    assert intent["categories"] == ["category.first", "category.second"]
    assert intent["component"] == "contacts.app/.EditorAlias"
    assert intent["grantReadUriPermission"] is True
    requested = json.loads(response.stdout)["data"]["requested"]["intent"]
    assert requested["component"] == "contacts.app/.EditorAlias"


@pytest.mark.parametrize(
    "arguments",
    [
        ["open"],
        ["open", "example.app", "--url", "https://example.org"],
        ["open", "example.app", "--action", "action.test"],
        ["open", "--url", "https://example.org", "--action", "action.test"],
        ["open", "--url", "https://example.org", "--data", "content://other"],
        ["open", "--package", "first.app", "--component", "other.app/.Editor"],
        ["open", "--component", "missing-slash"],
    ],
)
def test_invalid_typed_arguments_never_call(calls, arguments):
    response = CliRunner().invoke(cli.app, arguments)
    assert isinstance(response.exception, CommandFailure)
    assert response.exception.result.exit_code() == 2
    assert calls == []


@pytest.mark.parametrize(
    ("invalid", "example", "corrected"),
    [
        (
            ["open", "--url", "https://example.com", "--action", "view"],
            "androidctl open --action android.intent.action.VIEW --data https://example.com",
            [
                "open",
                "--action",
                "android.intent.action.VIEW",
                "--data",
                "https://example.com",
            ],
        ),
        (
            ["open", "--component", "missing-slash"],
            "--component com.android.settings/.Settings",
            ["open", "--component", "com.android.settings/.Settings"],
        ),
    ],
)
def test_intent_error_examples_pass_the_real_callback(
    calls, invalid, example, corrected
):
    response = CliRunner().invoke(cli.app, invalid)
    assert isinstance(response.exception, CommandFailure)
    assert example in response.exception.result.reason
    assert calls == []
    accepted = CliRunner().invoke(cli.app, corrected)
    assert accepted.exit_code == 0, accepted.output
    assert len(calls) == 1


def test_default_read_flag_is_closed_for_data_uri(calls):
    response = CliRunner().invoke(
        cli.app,
        ["open", "--action", "action.test", "--data", "content://task/one"],
    )
    assert response.exit_code == 0
    assert "grantReadUriPermission" not in calls[0][3]["intent"]
    assert (
        activity_intents.request_facts(calls[0][3])["grantReadUriPermission"] is False
    )


def test_url_modifiers_keep_the_original_url_and_real_callback_h5_values(calls):
    response = CliRunner().invoke(
        cli.app,
        [
            "open",
            "--url",
            "content://task/video/1",
            "--package",
            "video.app",
            "--component",
            "video.app/.Player",
            "--mime-type",
            "video/mp4",
            "--category",
            "category.extra",
            "--grant-read-uri-permission",
            "--device",
            "chosen",
            "--json",
        ],
    )
    assert response.exit_code == 0, response.output
    assert calls[0][0] == "chosen"
    args = calls[0][3]
    assert args["url"] == "content://task/video/1"
    assert args["intent"]["component"] == "video.app/.Player"
    assert args["intent"]["mimeType"] == "video/mp4"
    assert args["intent"]["grantReadUriPermission"] is True
    requested = json.loads(response.stdout)["data"]["requested"]["intent"]
    assert requested["url"] == args["url"]


def test_category_previews_report_item_and_value_omissions_without_changing_request():
    category = "😀" * 300
    categories = [category, *[f"category.{index}" for index in range(10)]]
    request = UiInvocation("open", {"intent": {"categories": categories}}, View())
    prepared = ui_client.prepare_ui(request, CliOptions(None, "task", False))
    facts = prepared.invocation["args"]["intent"]
    assert facts["categoryCount"] == 11
    assert facts["categoriesOmitted"] == 3
    assert facts["categories"][0] == {
        "preview": "😀" * 256,
        "length": 300,
        "omitted": 44,
        "unit": "codepoints",
    }
    assert prepared.wire_args["intent"]["categories"] == categories
    assert categories[0] == category


def test_successful_open_keeps_display_and_saves_launch_details_for_json(calls):
    response = CliRunner().invoke(cli.app, ["open", "example.app"])
    assert response.exit_code == 0, response.output
    receipt = parse_result_line(response.stdout, include_details=True)
    assert receipt["command"] == "open"
    assert receipt["result"] == "done"
    assert receipt["display"] == 0
    assert not {"launchCode", "launchCodeName", "handler", "landing"} & receipt.keys()
    response = CliRunner().invoke(cli.app, ["--json", "open", "example.app"])
    assert response.exit_code == 0, response.output
    data = json.loads(response.stdout)["data"]
    assert data["launchCode"] == 2
    assert data["launchCodeName"] == "START_TASK_TO_FRONT"
    assert data["handler"]["component"] == "contacts.app/contacts.app.EditorAlias"
    assert data["landing"]["state"] == "observed"
    assert data["landing"]["matchingTasks"][0]["displayId"] == 0


def test_package_option_alone_uses_the_launcher_request(calls):
    positional = CliRunner().invoke(cli.app, ["open", "example.app"])
    option = CliRunner().invoke(cli.app, ["open", "--package", "example.app"])
    assert positional.exit_code == option.exit_code == 0
    assert calls[0][3] == calls[1][3]
    assert calls[1][3]["package"] == "example.app"
    assert "intent" not in calls[1][3]


@pytest.mark.parametrize("confirmed", [False, True])
def test_open_output_reports_incoming_tasks_without_changing_the_receipt(
    capsys: pytest.CaptureFixture[str], confirmed: bool
) -> None:
    tasks = [{"taskId": 9, "package": "browser.app", "displayId": 7}]
    movement = {"incomingTasks": tasks}
    result = Result(
        command="open",
        result="done" if confirmed else "UNKNOWN",
        data={"taskMovement": movement, "dispatchStarted": True},
    )
    original = result.wire()
    ui_output.result_line(result, "open", Output())
    text = capsys.readouterr().out
    heading_and_slots = parse_result_line(text)
    assert "taskMovement" not in heading_and_slots
    with_body = parse_result_line(text, include_details=True)
    assert with_body["taskMovement"] == movement
    assert ("Do not repeat automatically" in text) is not confirmed
    assert result.wire() == original
