import hashlib
import json
import os
from contextlib import contextmanager
from pathlib import Path

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl.protocol import (
    VERSION,
)
from ui_test_support import parse_result_line


def test_help_lists_real_topics_and_reads_exported_bytes_without_workspace(
    tmp_path, monkeypatch
):
    resource = tmp_path / "resources"
    resource.mkdir()
    payload = b"# Exact\r\n\xe4\xb8\xad\xe6\x96\x87\n\x1b[31mraw\x1b[0m\x00\xff"
    (resource / "topic.md").write_bytes(payload)
    (resource / "SKILL.md").write_bytes(b"workflow")
    (resource / "private.txt").write_bytes(b"not a topic")
    (resource / "nested").mkdir()
    (resource / "nested/hidden.md").write_bytes(b"not a topic")
    monkeypatch.setattr(cli, "files", lambda _: resource)
    monkeypatch.setattr(
        cli.LocalCall, "request", lambda *a, **k: pytest.fail("Help contacted daemon")
    )
    monkeypatch.setattr(
        cli.workspace, "read", lambda *a: pytest.fail("Help read workspace config")
    )
    workspace = tmp_path / "absent-workspace"
    arguments = ["--workspace-root", str(workspace)]
    listing = CliRunner().invoke(cli.app, [*arguments, "help"])
    assert listing.exit_code == 0, listing.output
    assert listing.stdout_bytes.split(b"\n", 6)[6].startswith(b"SKILL\ntopic\nend: ")
    for flags in ([], ["--json"]):
        response = CliRunner().invoke(cli.app, [*arguments, "help", "topic", *flags])
        assert response.exit_code == 0, response.output
        if flags:
            assert response.stdout_bytes == payload
        else:
            assert response.stdout_bytes.split(b"\n", 6)[6].startswith(
                payload + os.linesep.encode() + b"end: "
            )
        assert response.stderr_bytes == b""
    destination = tmp_path / "exported"
    exported = CliRunner().invoke(
        cli.app, [*arguments, "skill", "--out", str(destination)]
    )
    assert exported.exit_code == 0, exported.output
    assert (destination / "topic.md").read_bytes() == payload
    assert not workspace.exists()


@pytest.mark.parametrize("topic", ["missing", "nested/hidden", "../SKILL"])
def test_help_unknown_topic_is_an_argument_error_without_connection(
    tmp_path, monkeypatch, topic
):
    monkeypatch.setattr(
        cli.LocalCall, "request", lambda *a, **k: pytest.fail("Help contacted daemon")
    )
    workspace = tmp_path / "absent-workspace"
    response = CliRunner().invoke(
        cli.app, ["help", topic, "--json", "--workspace-root", str(workspace)]
    )
    assert response.exit_code == 2, response.output
    result = json.loads(response.stdout)
    assert result["command"] == "help"
    assert result["result"] == "not sent"
    assert result["error"]["code"] == "arguments"
    assert topic in result["reason"]
    assert "Available topics:" in result["reason"]
    assert not workspace.exists()


def test_help_reports_resource_read_and_binary_stdout_failures(tmp_path, monkeypatch):
    resource = tmp_path / "resources"
    resource.mkdir()
    topic = resource / "topic.md"
    topic.write_bytes(b"# Topic\n")
    monkeypatch.setattr(cli, "files", lambda _: resource)
    read_bytes = Path.read_bytes

    def denied(path):
        if path == topic:
            raise PermissionError("Topic cannot be read")
        return read_bytes(path)

    with monkeypatch.context() as scoped:
        scoped.setattr(Path, "read_bytes", denied)
        response = CliRunner().invoke(cli.app, ["--json", "help", "topic"])
    assert response.exit_code == 1, response.output
    assert json.loads(response.stdout)["result"] == "failed"
    assert "Topic cannot be read" in response.stdout

    echo = cli.typer.echo

    def broken(value=None, **kwargs):
        if isinstance(value, bytes):
            raise BrokenPipeError("Help pipe is closed")
        return echo(value, **kwargs)

    monkeypatch.setattr(cli.typer, "echo", broken)
    response = CliRunner().invoke(cli.app, ["help", "topic"])
    assert response.exit_code == 1, response.output
    assert response.stdout.splitlines()[0] == "help: done"
    assert "Help pipe is closed" in response.stderr


@pytest.mark.parametrize("command", ["apk", "skill"])
def test_bundled_resource_extracts_without_overwrite_or_daemon(
    tmp_path, monkeypatch, command
):
    monkeypatch.chdir(tmp_path)
    workspace = tmp_path / "workspace"
    workspace.mkdir()
    monkeypatch.setenv("ANDROIDCTL_WORKSPACE_ROOT", str(workspace))
    resource = tmp_path / "resources"
    resource.mkdir()
    names = (
        [f"androidctl-agent-{VERSION}-release.apk"]
        if command == "apk"
        else ["reference.md", "SKILL.md", "EXTRA.md"]
    )
    payloads = {name: name.encode() + b" fixture\x00" * 100 for name in names}
    for name, payload in payloads.items():
        (resource / name).write_bytes(payload)
    if command == "skill":
        (resource / "notes.txt").write_bytes(b"not public")
        nested = resource / "nested"
        nested.mkdir()
        (nested / "hidden.md").write_bytes(b"not top-level")
    monkeypatch.setattr(cli, "files", lambda _: resource)
    monkeypatch.setattr(
        cli.LocalCall,
        "request",
        lambda *a, **k: pytest.fail("Extraction contacted daemon"),
    )
    output = tmp_path / "exported"
    first = CliRunner().invoke(cli.app, ["--json", command, "--out", output.name])
    assert first.exit_code == 0, first.output
    assert json.loads(first.output)["command"] == command
    exported = json.loads(first.output)["data"]
    assert exported["path"] == str(output)
    assert exported["version"] == VERSION
    if command == "apk":
        assert exported["sha256"] == hashlib.sha256(payloads[names[0]]).hexdigest()
    else:
        assert "sha256" not in exported
        assert exported["files"] == [
            {
                "name": name,
                "path": str(output / name),
                "sha256": hashlib.sha256(payloads[name]).hexdigest(),
            }
            for name in ["EXTRA.md", "SKILL.md", "reference.md"]
        ]
        assert sorted(path.name for path in output.iterdir()) == sorted(names)
    text_output = tmp_path / "text-exported"
    text = CliRunner().invoke(cli.app, [command, "--out", text_output.name])
    assert text.exit_code == 0, text.output
    assert Path(parse_result_line(text.output)["path"]).resolve() == text_output
    assert text.output.count("path=") == 1
    assert VERSION in text.output
    assert not list(workspace.iterdir())
    second = CliRunner().invoke(cli.app, ["--json", command, "--out", str(output)])
    assert second.exit_code == 2
    assert json.loads(second.output)["command"] == command
    for name, payload in payloads.items():
        assert (output if command == "apk" else output / name).read_bytes() == payload
    absent = tmp_path / "missing-parent" / "file"
    missing_parent = CliRunner().invoke(
        cli.app, ["--json", command, "--out", str(absent)]
    )
    assert missing_parent.exit_code == 2
    assert json.loads(missing_parent.output)["command"] == command
    assert json.loads(missing_parent.output)["result"] == "not sent"
    assert not absent.parent.exists()
    if command == "apk":
        (resource / names[0]).unlink()
        missing = CliRunner().invoke(
            cli.app, ["--json", "apk", "--out", str(tmp_path / "new.apk")]
        )
        assert missing.exit_code == 2
        value = json.loads(missing.output)
        assert value["command"] == "apk"
        assert value["result"] == "not sent"
        assert value["error"]["code"] == "apkUnavailable"
    else:
        existing_file = tmp_path / "existing-file"
        existing_file.write_bytes(b"keep")
        refused = CliRunner().invoke(
            cli.app, ["--json", "skill", "--out", str(existing_file)]
        )
        assert refused.exit_code == 2
        assert json.loads(refused.output)["result"] == "not sent"
        assert existing_file.read_bytes() == b"keep"


@pytest.mark.parametrize("command", ["apk", "skill"])
def test_bundled_resource_retains_partial_write_failure(tmp_path, monkeypatch, command):
    monkeypatch.chdir(tmp_path)
    resource = tmp_path / "resources"
    resource.mkdir()
    name = (
        f"androidctl-agent-{VERSION}-release.apk"
        if command == "apk"
        else "reference.md"
    )
    (resource / name).write_bytes(b"complete resource")
    if command == "skill":
        (resource / "SKILL.md").write_bytes(b"complete instructions")
    monkeypatch.setattr(cli, "files", lambda _: resource)
    output = tmp_path / "partial"
    failing_path = output if command == "apk" else output / "reference.md"
    original_open = Path.open

    class FullDisk:
        def __init__(self, stream):
            self.stream = stream

        def write(self, chunk):
            self.stream.write(chunk[:4])
            raise OSError("disk full")

    @contextmanager
    def open_file(path, *args, **kwargs):
        with original_open(path, *args, **kwargs) as stream:
            yield FullDisk(stream) if path == failing_path else stream

    with monkeypatch.context() as scoped:
        scoped.setattr(Path, "open", open_file)
        result = CliRunner().invoke(cli.app, ["--json", command, "--out", output.name])
    assert result.exit_code == 1
    facts = json.loads(result.output)
    assert facts["result"] == "failed"
    assert facts["data"] == {}
    assert "partial output retained" in facts["reason"]
    assert str(output) in facts["reason"]
    assert failing_path.read_bytes() == b"comp"
    if command == "skill":
        assert (output / "SKILL.md").read_bytes() == b"complete instructions"
