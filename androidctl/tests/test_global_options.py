import json
import os
import subprocess
import sys

import pytest
from typer.main import get_command
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client, workspace
from androidctl.local_call import BoundDevice
from androidctl.protocol import VERSION, completed


@pytest.fixture(autouse=True)
def isolated_selection(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    for name in (
        "ANDROIDCTL_DEVICE",
        "ANDROIDCTL_SESSION",
        "ANDROIDCTL_WORKSPACE_ROOT",
    ):
        monkeypatch.delenv(name, raising=False)

    async def forbidden(*args, **kwargs):
        pytest.fail("Global option preflight unexpectedly connected")

    monkeypatch.setattr(local_call, "connect_local", forbidden)


@pytest.fixture
def calls(monkeypatch):
    received = []

    async def bind(client, deadline):
        client.binding = BoundDevice("device-uuid", "explicit")
        return client.binding

    async def call(client, method, args, **kwargs):
        received.append((client.identifier, client.session, method, args))
        return completed(
            method,
            {"identifier": client.identifier, "requestSession": client.session},
        )

    monkeypatch.setattr(local_call.LocalCall, "call", call)
    monkeypatch.setattr(local_call.LocalCall, "bind", bind)
    return received


@pytest.mark.parametrize(
    ("args", "device", "session"),
    [
        (
            ["--device", "root", "-s", "root-task", "status", "--json"],
            "root",
            "root-task",
        ),
        (
            ["--device", "root", "status", "--device", "leaf", "-sleaf-task", "--json"],
            "leaf",
            "leaf-task",
        ),
        (
            [
                "session",
                "--device",
                "group",
                "-sgroup-task",
                "open",
                "--display",
                "main",
                "--json",
            ],
            "group",
            "group-task",
        ),
        (
            [
                "--device",
                "root",
                "session",
                "--device",
                "group",
                "open",
                "--display",
                "main",
                "--device",
                "leaf",
                "--session=leaf-task",
                "--json",
            ],
            "leaf",
            "leaf-task",
        ),
        (
            [
                "status",
                "--device",
                "first",
                "--device=last",
                "-sfirst",
                "--session",
                "last-task",
                "--json",
            ],
            "last",
            "last-task",
        ),
        (
            ["--", "back", "--device", "leaf", "-s", "leaf-task", "--json"],
            "leaf",
            "leaf-task",
        ),
    ],
)
def test_real_commands_use_last_explicit_selection(args, device, session, calls):
    response = CliRunner().invoke(cli.app, args)
    assert response.exit_code == 0, response.output
    value = json.loads(response.stdout)
    assert calls[-1][:2] == (device, session)
    assert value["data"]["context"]["deviceSource"] == "args"
    assert value["data"]["context"]["sessionSource"] == "args"
    assert value["data"]["context"]["session"] == session


@pytest.mark.parametrize(
    "command", [["status"], ["session", "open", "--display", "main"], ["back"]]
)
def test_child_defaults_do_not_replace_environment_selection(
    monkeypatch, calls, command
):
    monkeypatch.setenv("ANDROIDCTL_DEVICE", "environment-device")
    monkeypatch.setenv("ANDROIDCTL_SESSION", "environment-task")
    response = CliRunner().invoke(cli.app, [*command, "--json"])
    assert response.exit_code == 0, response.output
    value = json.loads(response.stdout)
    assert calls[-1][:2] == ("environment-device", "environment-task")
    assert value["data"]["context"]["deviceSource"] == "env"
    assert value["data"]["context"]["sessionSource"] == "env"


def test_subcommand_environment_does_not_replace_explicit_parent(monkeypatch, calls):
    monkeypatch.setenv("ANDROIDCTL_DEVICE", "environment-device")
    monkeypatch.setenv("ANDROIDCTL_SESSION", "environment-task")
    response = CliRunner().invoke(
        cli.app,
        [
            "--device",
            "explicit",
            "-s",
            "explicit-task",
            "session",
            "open",
            "--display",
            "main",
            "--json",
        ],
    )
    assert response.exit_code == 0, response.output
    value = json.loads(response.stdout)
    assert calls[-1][:2] == ("explicit", "explicit-task")
    assert value["data"]["context"]["deviceSource"] == "args"
    assert value["data"]["context"]["sessionSource"] == "args"


def test_post_command_workspace_error_reports_its_absolute_path(
    tmp_path, monkeypatch, capsys
):
    monkeypatch.setattr(
        sys,
        "argv",
        ["androidctl", "apps", "--workspace-root", "missing", "--json"],
    )
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    value = json.loads(capsys.readouterr().out)
    assert value["result"] == "not sent"
    assert value["command"] == "apps"
    assert value["error"]["code"] == "workspace"
    assert str(tmp_path / "missing") in value["reason"]


@pytest.mark.parametrize("explicit_device", [False, True])
def test_only_final_workspace_supplies_unselected_defaults(
    tmp_path, monkeypatch, calls, explicit_device
):
    first, last = tmp_path / "first", tmp_path / "last"
    first.mkdir()
    last.mkdir()
    workspace.save(first, {"device": "first-config", "session": "first-task"})
    workspace.save(last, {"device": "last-config", "session": "last-task"})
    monkeypatch.setenv("ANDROIDCTL_WORKSPACE_ROOT", str(first))
    args = [
        "--workspace-root",
        "first",
        *(["--device", "explicit"] if explicit_device else []),
        "session",
        "--workspace-root",
        "last",
        "open",
        "--display",
        "main",
        "--json",
    ]
    response = CliRunner().invoke(cli.app, args)
    assert response.exit_code == 0, response.output
    value = json.loads(response.stdout)
    context = value["data"]["context"]
    assert calls[-1][:2] == (
        "explicit" if explicit_device else "last-config",
        "last-task",
    )
    assert context["workspaceRoot"] == str(last)
    assert context["deviceSource"] == ("args" if explicit_device else "config")
    assert context["sessionSource"] == "config"


def test_post_command_use_saves_only_explicit_fields(tmp_path, monkeypatch):
    monkeypatch.setenv("ANDROIDCTL_DEVICE", "environment-device")
    response = CliRunner().invoke(cli.app, ["use", "-s", "saved-task", "--json"])
    assert response.exit_code == 0, response.output
    assert json.loads(workspace.config_path(tmp_path).read_bytes()) == {
        "session": "saved-task"
    }


@pytest.mark.parametrize("operation", ["select", "forget", "address", "trust"])
def test_global_device_does_not_replace_management_positionals(
    tmp_path, monkeypatch, operation
):
    requests = []
    certificate = tmp_path / "certificate.pem"
    certificate.write_text("Fixture PEM", encoding="ascii")

    async def request(client, method, args, **kwargs):
        requests.append((method, args))
        return completed(method)

    monkeypatch.setattr(local_call.LocalCall, "request", request)
    suffix = (
        ["host:18843"]
        if operation == "address"
        else [str(certificate)]
        if operation == "trust"
        else []
    )
    response = CliRunner().invoke(
        cli.app,
        [
            "device",
            "--device",
            "group-default",
            operation,
            "position-target",
            *suffix,
            "--device",
            "leaf-default",
            "--json",
        ],
    )
    assert response.exit_code == 0, response.output
    assert requests[0][0] == "device." + operation
    assert requests[0][1]["device"] == "position-target"
    if operation == "trust":
        assert requests[0][1]["pem"] == "Fixture PEM"


def test_fill_separator_keeps_json_and_multiline_text_as_payload(calls):
    text = "--json\nsecond line\n--device literal"
    response = CliRunner().invoke(cli.app, ["fill", "e1", "--json", "--", text])
    assert response.exit_code == 0, response.output
    assert calls[-1][2] == "fill"
    assert calls[-1][3]["value"] == text


@pytest.mark.parametrize(
    "args",
    [
        ["snapshot", "--json", "--bad"],
        ["snapshot", "--bad", "--json"],
        ["session", "--json", "missing"],
        ["session", "open", "--display", "main", "--idle", "bad", "--json"],
        ["device", "trust", "--json"],
        ["snapshot", "--cached", "--window", "1", "--json"],
    ],
)
def test_main_errors_use_actual_group_or_leaf_json_without_execution(
    monkeypatch, capsys, args
):
    monkeypatch.setattr(sys, "argv", ["androidctl", *args])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    output = capsys.readouterr().out
    assert len(output.splitlines()) == 1
    value = json.loads(output)
    assert value["result"] == "not sent"
    assert value["error"]["code"] == "arguments"
    assert "before the command" not in value["reason"]


@pytest.mark.parametrize(
    ("args", "expected"),
    [
        (["device", "--json", "missing"], True),
        (["session", "open", "--display", "main", "--json", "--idle", "bad"], True),
        (["missing", "--json"], False),
        (["session", "missing", "--json"], False),
        (["snapshot", "--device", "--json", "--bad"], False),
        (["session", "-s--json", "missing"], False),
        (["device", "trust", "--session=--json"], False),
        (["fill", "e1", "--", "--json"], False),
        (["shell", "--", "--json"], False),
        (["--", "snapshot", "--json", "--bad"], True),
    ],
)
def test_format_probe_follows_real_values_commands_and_separators(args, expected):
    assert cli.error_json(args) is expected


def test_probe_disables_eager_callbacks_without_mutating_normal_help(
    monkeypatch, capsys, tmp_path
):
    def forbidden(*args, **kwargs):
        pytest.fail("Format probe executed a callback or loaded configuration")

    monkeypatch.setattr(workspace, "read", forbidden)
    monkeypatch.setattr(ui_client, "execute", forbidden)
    tree = get_command(cli.app)
    for command in (
        tree,
        tree.commands["session"],
        tree.commands["session"].commands["open"],
        tree.commands["snapshot"],
    ):
        command.callback = forbidden
    monkeypatch.setattr(cli, "get_command", lambda app: tree)
    for args in (
        ["--version", "--json", "snapshot", "--bad"],
        ["--help", "snapshot", "--json"],
        ["session", "--help", "--json", "open"],
        ["snapshot", "--help", "--json"],
    ):
        cli.error_json(args)
    assert capsys.readouterr().out == ""
    assert not workspace.config_path(tmp_path).exists()
    with pytest.raises(SystemExit) as stopped:
        tree.main(args=["--version"], prog_name="androidctl")
    assert stopped.value.code == 0
    assert capsys.readouterr().out.strip() == VERSION
    for args in (
        ["--help"],
        ["session", "open", "--display", "main", "--help"],
        ["--version"],
    ):
        response = CliRunner().invoke(cli.app, args)
        assert response.exit_code == 0, response.output
        if args == ["--version"]:
            assert VERSION in response.stdout
        elif args == ["--help"]:
            assert "--json" in response.stdout
        else:
            assert "Global options: androidctl --help" in response.stdout


def test_process_entrypoint_accepts_post_command_json_and_workspace(tmp_path):
    environment = dict(os.environ)
    for key in ("ANDROIDCTL_DEVICE", "ANDROIDCTL_SESSION", "ANDROIDCTL_WORKSPACE_ROOT"):
        environment.pop(key, None)
    response = subprocess.run(
        [
            sys.executable,
            "-m",
            "androidctl",
            "use",
            "--workspace-root",
            str(tmp_path),
            "-s",
            "process-task",
            "--json",
        ],
        cwd=tmp_path,
        env=environment,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=20,
    )
    assert response.returncode == 0, response.stderr
    value = json.loads(response.stdout)
    assert value["data"]["session"] == "process-task"
    assert value["data"]["path"] == str(workspace.config_path(tmp_path))
