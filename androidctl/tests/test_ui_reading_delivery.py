import asyncio
import json
import sys
import time
from pathlib import Path

import pytest
from typer.testing import CliRunner

from androidctl import app as cli
from androidctl import local_call, ui_client
from androidctl.cli_options import CliOptions
from androidctl.protocol import Fault, Result, completed
from connection_test_support import connections
from ui_test_support import (
    artifact_body,
    artifact_states,
    deliver_and_print,
    observation,
    parse_result_line,
    raw_read_data,
    tree,
)


@pytest.mark.parametrize(
    "command",
    ["snapshot", "find", "locate", "wait", "click", "scroll-until", "notifications"],
)
@pytest.mark.parametrize("save_fails", [False, True])
def test_large_observation_summary_keeps_full_file_and_main_result(
    tmp_path, monkeypatch, capsys, command, save_fails
):
    source = tree()
    source["nodes"][0]["view"]["name"] = "中文" * 20000
    source["partial"] = True
    view = ui_client.View(query="中文" if command == "find" else None)
    result = completed(
        command,
        {
            "capture": "worker:7",
            **({"snapshotCached": False} if command == "find" else {}),
        },
    )
    if command == "wait":
        result.data["predicate"] = {"condition": "text", "sequence": 7, "refs": ["e15"]}
    if save_fails:

        def fail_save(*args, **kwargs):
            raise OSError("Cannot save this observation")

        monkeypatch.setattr(ui_client.history, "save", fail_save)
    execution = deliver_and_print(
        result,
        observation(source),
        view=view,
        deadline=time.monotonic() + 5,
        command=command,
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
    )
    text = capsys.readouterr().out
    assert len(text.encode("utf-8")) < ui_client.DEFAULT_BODY_BYTES
    assert 'capture="worker:7"' in text
    assert '"partial":true' in text
    if command == "find":
        assert "androidctl find '中文' --context 0 --max-chars 16384" in text
        assert "use a more specific query, reduce --context and omit --all" in text
    else:
        assert "androidctl find KEYWORD" in text
        assert "androidctl snapshot REF" in text
        assert "Search the saved file for that keyword" in text
    assert f"{len(execution.body.encode('utf-8'))} bytes" in text
    assert f"{execution.body.count(chr(10))} lines" in text
    assert source["nodes"][0]["view"]["name"] not in text
    assert result.result == (
        "failed" if save_fails and command in {"snapshot", "find"} else "done"
    )
    assert result.exit_code() == (1 if save_fails else 0)
    if command == "find":
        assert parse_result_line(text)["fresh"] is True
        assert "find matches=1" in text
    if save_fails:
        assert "snapshotError" in result.data
        assert not {"historyError", "snapshotWarning"} & result.data.keys()
    else:
        assert (
            Path(result.data["snapshotPath"]).read_text(encoding="utf-8")
            == execution.body
        )
        assert source["nodes"][0]["view"]["name"] in execution.body


@pytest.mark.parametrize("excess", [0, 1])
@pytest.mark.parametrize("explicit_print", [False, True])
def test_default_limit_counts_utf8_bytes_and_explicit_print_overrides_it(
    tmp_path, capsys, excess, explicit_print
):
    source = tree()
    source["nodes"][0]["view"]["name"] = "x"
    view = ui_client.View(print_body=True if explicit_print else None)
    rendered = ui_client.render_observation(
        observation(source), view, {}, source={"capture": "w:7"}, image=None
    )
    remaining = (
        ui_client.DEFAULT_BODY_BYTES + excess - len(rendered.body.encode("utf-8")) + 1
    )
    source["nodes"][0]["view"]["name"] = "中" * (remaining // 3) + "x" * (remaining % 3)
    execution = deliver_and_print(
        completed("snapshot", {"capture": "w:7"}),
        observation(source),
        view=view,
        deadline=time.monotonic() + 5,
        command="snapshot",
        invocation={},
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
    )
    printed = capsys.readouterr().out
    assert len(execution.body.encode("utf-8")) == ui_client.DEFAULT_BODY_BYTES + excess
    assert ("Observation exceeds" in printed) is (excess == 1 and not explicit_print)


@pytest.mark.parametrize(
    "fresh_case",
    [
        "hit",
        "partial-zero",
        "failed",
        "unknown",
        "not-sent",
        "no-tree",
        "tree-download-failed",
        "already-fresh",
    ],
)
@pytest.mark.parametrize("as_json", [False, True])
async def test_find_refreshes_only_zero_cached_matches_in_the_same_scope(
    tmp_path, monkeypatch, fresh_case, as_json
):
    call_deadlines = []
    original_call = local_call.LocalCall.call

    async def record_call(self, command, args, *, deadline):
        call_deadlines.append(deadline)
        return await original_call(self, command, args, deadline=deadline)

    monkeypatch.setattr(local_call.LocalCall, "call", record_call)
    source = tree()
    source["selectionScope"] = {"window": 12}
    source["nodes"][0]["view"]["name"] = "old page"
    fresh = tree()
    fresh["selectionScope"] = source["selectionScope"]
    fresh["nodes"][0]["view"]["name"] = (
        "needle" if fresh_case == "hit" else "other page"
    )
    fresh["partial"] = fresh_case == "partial-zero"
    requests = []
    reads = []
    failures = {
        "failed": ("failed", "Collection deadline exhausted", None),
        "unknown": ("UNKNOWN", "Collection acknowledgement unavailable", 3),
        "not-sent": ("not sent", "Collection was not admitted", 2),
    }

    async def dispatch(method, args):
        if method == "ui.read":
            reads.append((args["capture"], args["kind"], args["offset"]))
            if (
                len(requests) == 2
                and fresh_case == "tree-download-failed"
                and args["kind"] == "tree"
            ):
                return Result(
                    command=method,
                    result="failed",
                    reason="Fresh tree capture unavailable",
                ).wire()
            sample = source if len(requests) == 1 else fresh
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body(args["kind"], sample)).encode(),
                    f"capture{len(requests)}",
                ),
            ).wire()
        assert method == "snapshot"
        requests.append(args)
        if len(requests) == 2:
            if fresh_case in failures:
                state, reason, exit_code = failures[fresh_case]
                return Result(
                    command=method, result=state, reason=reason, exit=exit_code
                ).wire()
            if fresh_case == "no-tree":
                return completed(method, {"snapshotCached": False}).wire()
        return completed(
            method,
            {
                "capture": f"capture{len(requests)}",
                "artifacts": artifact_states(),
                "snapshotCached": len(requests) == 1 and fresh_case != "already-fresh",
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--workspace-root",
                str(tmp_path),
                *(["--json"] if as_json else []),
                "find",
                "needle",
                "--timeout",
                "5s",
            ],
        )
    result = (
        json.loads(response.stdout) if as_json else parse_result_line(response.stdout)
    )
    data = result["data"] if as_json else None
    failed_fresh = fresh_case in {
        "failed",
        "unknown",
        "not-sent",
        "no-tree",
        "tree-download-failed",
    }
    assert result["result"] == ("failed" if failed_fresh else "done")
    assert all(request["find"] is True for request in requests)
    assert len(requests) == (1 if fresh_case == "already-fresh" else 2)
    expected_reads = [("capture1", "tree", 0), ("capture1", "windows", 0)]
    if fresh_case not in {*failures, "no-tree", "already-fresh"}:
        expected_reads += [("capture2", "tree", 0), ("capture2", "windows", 0)]
    assert reads == expected_reads
    assert len(call_deadlines) == len(requests) + len(reads)
    assert all(deadline == call_deadlines[0] for deadline in call_deadlines)
    assert all(0 < request["timeoutMs"] <= 5000 for request in requests)
    if len(requests) == 2:
        assert requests[1]["cached"] is False
        assert requests[1]["scope"] == {"window": 12}
        if as_json:
            assert data["findRefreshed"] is True
    elif as_json:
        assert "findRefreshed" not in data
    if not as_json:
        assert ("fresh" in result) is (not failed_fresh)
    assert response.exit_code == {
        "failed": 1,
        "unknown": 3,
        "not-sent": 2,
        "no-tree": 1,
        "tree-download-failed": 1,
    }.get(fresh_case, 0), response.output
    if as_json and fresh_case in {"unknown", "not-sent"}:
        assert result["exit"] == failures[fresh_case][2]
    if fresh_case == "partial-zero":
        assert (data if as_json else parse_result_line(response.stdout))["matches"] == 0
        assert "partial" in response.stdout
    if failed_fresh:
        if fresh_case in failures:
            detail = failures[fresh_case][1]
        elif fresh_case == "no-tree":
            detail = "Node observation unavailable"
        else:
            detail = "Fresh tree capture unavailable"
        reason = "Cached sample had zero matches; fresh collection failed: " + detail
        if as_json:
            assert data["findRefreshed"] is True
            assert "snapshotCompleteness" not in data
            assert result["reason"] == reason
        else:
            assert response.stdout.splitlines()[0].startswith("find: failed; " + reason)
        if fresh_case == "tree-download-failed":
            saved = list(tmp_path.glob(".androidctl/snapshots/*"))
            assert len(saved) == 1
            body = saved[0].read_text(encoding="utf-8")
            assert "other page" not in body
            assert "Fresh tree capture unavailable" in body
        else:
            assert not list(tmp_path.glob(".androidctl/snapshots/*"))
    else:
        assert len(list(tmp_path.glob(".androidctl/snapshots/*"))) == 1


@pytest.mark.parametrize("failure", ["windows", "tree", "render"])
async def test_find_preserves_delivered_matches_when_only_the_optional_directory_fails(
    tmp_path, monkeypatch, failure
):
    if failure == "render":

        def failed_projection(*args, **kwargs):
            raise Fault("snapshotInvalid", "Cannot render the collected tree")

        monkeypatch.setattr(ui_client.ui_view, "project", failed_projection)

    async def dispatch(method, args):
        if method == "ui.read":
            if args["kind"] == failure:
                return Result(
                    command=method,
                    result="failed",
                    reason=f"{failure} capture unavailable",
                ).wire()
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body(args["kind"], tree())).encode(), "capture"
                ),
            ).wire()
        return completed(
            method,
            {
                "capture": "capture",
                "artifacts": artifact_states(),
                "snapshotCached": False,
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            ["--workspace-root", str(tmp_path), "find", "Pay"],
        )
    receipt = parse_result_line(response.stdout)
    assert response.exit_code == (0 if failure == "windows" else 1), response.stdout
    assert receipt["result"] == ("done" if failure == "windows" else "failed")
    assert ("fresh" in receipt) is (failure != "tree")
    if failure == "windows":
        assert receipt["matches"] == 1
        details = parse_result_line(response.stdout, include_details=True)
        assert details["windowsError"] == "windows capture unavailable"
        saved = Path(receipt["snapshotPath"])
        assert "Pay & finish" in saved.read_text(encoding="utf-8")
        assert "snapshotBytes" not in receipt
        assert "snapshotLines" not in receipt
    elif failure == "tree":
        assert "tree capture unavailable" in response.stdout
        assert "Node observation is unavailable" not in response.stdout
        assert "observationWarning" not in receipt
    else:
        assert "Cannot render the collected tree" in response.stdout


@pytest.mark.parametrize(
    "failure", ["malformed-actions", "missing-scope", "projection"]
)
@pytest.mark.parametrize("as_json", [False, True])
async def test_cached_find_projection_failure_is_failed_without_a_fresh_request(
    tmp_path, monkeypatch, failure, as_json
):
    source = tree()
    if failure == "malformed-actions":
        source["nodes"][0]["actions"] = [{"id": 16}]
    elif failure == "missing-scope":
        del source["selectionScope"]
    else:

        def unavailable(*args, **kwargs):
            raise Fault("snapshotInvalid", "Cached tree projection failed")

        monkeypatch.setattr(ui_client.ui_view, "project", unavailable)
    requests = []

    async def dispatch(method, args):
        if method == "ui.read":
            return completed(
                method,
                raw_read_data(
                    json.dumps(artifact_body(args["kind"], source)).encode(), "cached"
                ),
            ).wire()
        requests.append(method)
        return completed(
            method,
            {
                "capture": "cached",
                "artifacts": artifact_states(),
                "snapshotCached": True,
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        response = await asyncio.to_thread(
            CliRunner().invoke,
            cli.app,
            [
                "--workspace-root",
                str(tmp_path),
                *(["--json"] if as_json else []),
                "find",
                "absent",
            ],
        )
    assert response.exit_code == 1, response.output
    receipt = (
        json.loads(response.stdout) if as_json else parse_result_line(response.stdout)
    )
    assert receipt["result"] == "failed"
    data = receipt["data"] if as_json else receipt
    message = {
        "malformed-actions": "unsupported format string",
        "missing-scope": "selectionScope",
        "projection": "Cached tree projection failed",
    }[failure]
    assert message in (
        data["snapshotError"] if as_json else "; ".join(receipt.get("notes", []))
    )
    assert "findRefreshed" not in data
    assert requests == ["snapshot"]


def test_large_ref_summary_uses_depth_to_locate_a_child_for_a_narrower_read(
    tmp_path, capsys
):
    source = tree()
    source["nodes"][0]["view"]["name"] = "Large REF content " * 5000
    result = completed("snapshot", {"capture": "w:7"})
    execution = deliver_and_print(
        result,
        observation(source),
        view=ui_client.View(ref="e15"),
        deadline=time.monotonic() + 5,
        command="snapshot",
        invocation={"command": "snapshot"},
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
    )
    text = capsys.readouterr().out
    assert "androidctl snapshot e15 --depth 1" in text
    assert "can locate a child REF; then read that child" in text
    assert "androidctl snapshot CHILD_REF" in text
    assert f"{len(execution.body.encode('utf-8'))} bytes" in text
    assert (
        Path(result.data["snapshotPath"]).read_text(encoding="utf-8") == execution.body
    )


@pytest.mark.parametrize(
    "arguments",
    [
        ["snapshot", "--raw", "--all"],
        ["snapshot", "--raw", "--depth", "0"],
        ["snapshot", "--raw", "--max-chars", "10"],
        ["snapshot", "--raw", "--interactive"],
        ["snapshot", "--raw", "--boxes"],
        ["snapshot", "e44", "--raw"],
        ["find", "needle", "--raw", "--context", "0"],
        ["screenshot", "--marks"],
    ],
)
def test_ineffective_raw_shapes_and_standalone_marks_reject_before_rpc(
    monkeypatch, capsys, arguments
):
    async def no_call(*args, **kwargs):
        pytest.fail("Invalid reading options reached RPC")

    monkeypatch.setattr(ui_client.UiClient, "call", no_call)
    monkeypatch.setattr(sys, "argv", ["androidctl", *arguments])
    with pytest.raises(SystemExit) as stopped:
        cli.main()
    assert stopped.value.code == 2
    assert "androidctl snapshot" in capsys.readouterr().out


@pytest.mark.parametrize("command", [["snapshot"], ["find", "Pay"]])
async def test_raw_defaults_to_file_and_explicit_print_returns_full_json(
    tmp_path, monkeypatch, command
):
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
            {
                "capture": "capture",
                "artifacts": artifact_states(),
                "snapshotCached": True,
            },
        ).wire()

    async with connections(tmp_path, dispatch) as (_, _, connect):
        monkeypatch.setattr(local_call, "connect_local", connect)
        for extra in ([], ["--print"]):
            response = await asyncio.to_thread(
                CliRunner().invoke,
                cli.app,
                ["--workspace-root", str(tmp_path), *command, "--raw", *extra],
            )
            assert response.exit_code == 0, response.output
            assert ('"nodes":' in response.stdout) is bool(extra)
    assert len(list(tmp_path.glob(".androidctl/snapshots/*.json"))) == 2


@pytest.mark.parametrize("file_kind", ["automatic", "raw", "explicit"])
def test_explicit_full_print_replaces_only_an_automatic_plain_file(
    tmp_path, monkeypatch, capsys, file_kind
):
    source = tree()
    source["nodes"][0]["view"]["name"] = "中文" * 20000

    def fail_save(*args, **kwargs):
        raise OSError("Saving failed")

    monkeypatch.setattr(ui_client.history, "save", fail_save)
    monkeypatch.setattr(ui_client, "create", fail_save)
    destination = tmp_path / "explicit.txt" if file_kind == "explicit" else None
    view = ui_client.View(raw=file_kind == "raw", out=destination, print_body=True)
    result = completed("snapshot", {"capture": "w:7"})
    deliver_and_print(
        result,
        observation(source),
        view=view,
        deadline=time.monotonic() + 5,
        command="snapshot",
        invocation={},
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
        paths=ui_client.DeliveryPaths(snapshot=destination),
    )
    text = capsys.readouterr().out
    assert source["nodes"][0]["view"]["name"] in text
    assert "Observation exceeds" not in text
    assert result.result == ("done" if file_kind == "automatic" else "failed")
    assert result.exit_code() == (0 if file_kind == "automatic" else 1)
    assert "snapshotError" in result.data
    assert not {"historyError", "snapshotWarning"} & result.data.keys()


def test_oversized_observation_summary_keeps_this_samples_toast_text(tmp_path, capsys):
    source = tree()
    source["nodes"][0]["view"]["name"] = "中文" * 20000
    source["recentEvents"] = {
        "events": [
            {"kind": "toast", "text": ["Saved this item"]},
            {"kind": "pane", "text": ["Old pane hint"]},
        ]
    }
    execution = deliver_and_print(
        completed("snapshot", {"capture": "w:7"}),
        observation(source),
        deadline=time.monotonic() + 5,
        command="snapshot",
        invocation={},
        context=CliOptions(None, "test", False, workspace_root=tmp_path),
    )
    text = capsys.readouterr().out
    assert "Observation exceeds" in text
    assert 'toast text=["Saved this item"]' in text
    assert "Old pane hint" not in text
    assert "Saved this item" in execution.body
