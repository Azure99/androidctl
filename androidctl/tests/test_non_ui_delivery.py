import base64
import json
import subprocess
import sys
from pathlib import Path
from textwrap import dedent

import pytest

from androidctl.output import display_name
from androidctl.protocol import Result


def run_cli(tmp_path, script, *arguments):
    process = subprocess.run(
        [sys.executable, "-c", dedent(script), *arguments],
        cwd=tmp_path,
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=15,
    )
    assert "Traceback" not in process.stderr, process.stderr
    return process


def test_real_sigint_during_stop_confirmation_keeps_the_accepted_request(tmp_path):
    events_path = tmp_path / "events.json"
    process = run_cli(
        tmp_path,
        """
        import asyncio
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.protocol import completed

        events_path = sys.argv[1]
        events = []

        async def request(self, method, args=None, *, deadline, start=True):
            events.append(method)
            return completed("daemon stop", {"instance": "accepted-stop"})

        class HeldLock:
            def __init__(self, path):
                pass

            def acquire(self):
                events.append("confirm")
                return False

            def close(self):
                events.append("unlock")

        async def interrupt(seconds):
            asyncio.get_running_loop().call_soon(signal.raise_signal, signal.SIGINT)
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                events.append("CancelledError")
                raise

        local_call.LocalCall.request = request
        local_call.LifetimeLock = HeldLock
        local_call.descriptor = lambda root: {"instance": "accepted-stop"}
        local_call.asyncio.sleep = interrupt
        sys.argv = ["androidctl", "--json", "daemon", "stop"]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
        """,
        str(events_path),
    )
    result = Result.model_validate_json(process.stdout)
    assert process.returncode == 3, process.stdout
    assert result.command == "daemon stop"
    assert result.result == "UNKNOWN"
    assert result.reason == "Stop requested; daemon shutdown has not been confirmed"
    assert result.data["instance"] == "accepted-stop"
    assert "CancelledError" in result.data["deliveryError"]
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        "daemon.stop",
        "confirm",
        "CancelledError",
        "unlock",
    ]


@pytest.mark.parametrize("boundary", ["local", "job", "export"])
@pytest.mark.parametrize("phase", ["request", "close"])
def test_real_sigint_during_non_ui_close_keeps_only_received_results(
    tmp_path, boundary, phase
):
    events_path = tmp_path / "events.json"
    process = run_cli(
        tmp_path,
        """
        import asyncio
        import hashlib
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.protocol import completed

        boundary, phase, events_path = sys.argv[1:]
        events = []
        empty = {"size": 0, "sha256": hashlib.sha256(b"").hexdigest()}

        async def interrupt():
            asyncio.get_running_loop().call_soon(signal.raise_signal, signal.SIGINT)
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                events.append("CancelledError")
                raise

        async def call(self, command, args, *, deadline):
            events.append(command)
            if phase == "request":
                await interrupt()
            return completed(command, {
                "confirmed": True,
                "target": {"displayId": 7},
                "job": "j1",
                "execution": {"exitCode": 0},
                "output": {
                    "state": "available",
                    "streams": [{"stream": name, **empty}
                                for name in ("stdout", "stderr")],
                },
            })

        async def close(self, *, deadline=None):
            if phase == "close":
                await interrupt()

        local_call.LocalCall.call = call
        local_call.LocalCall.close = close
        arguments = {
            "local": ["session", "open", "--display", "main"],
            "job": ["job", "get", "j1"],
            "export": ["job", "output", "j1", "--out", "output.bin"],
        }[boundary]
        sys.argv = ["androidctl", "--json", *arguments]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
        """,
        boundary,
        phase,
        str(events_path),
    )
    result = Result.model_validate_json(process.stdout)
    assert process.returncode == 3, process.stdout
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        "session.open" if boundary == "local" else "job.get",
        "CancelledError",
    ]
    if phase == "request":
        assert result.result == "UNKNOWN"
        assert result.data == {}
        assert not (tmp_path / "output.bin").exists()
        return
    assert (
        result.command
        == {
            "local": "session open",
            "job": "job get",
            "export": "job output",
        }[boundary]
    )
    assert result.result == "done"
    assert "CancelledError" in result.data["localCloseError"]
    if boundary == "export":
        assert result.reason == str(tmp_path / "output.bin")
        assert Path(result.reason).read_bytes() == b""
        assert "execution" not in result.data
    else:
        assert result.data["confirmed"] is True
        assert result.data["target"] == {"displayId": 7}


@pytest.mark.parametrize(
    ("state", "explicit_exit", "expected_exit"),
    [("done", None, 1), ("done", 3, 3), ("still running", None, 4)],
)
def test_real_sigint_keeps_the_latest_wait_receipt(
    tmp_path, state, explicit_exit, expected_exit
):
    events_path = tmp_path / "events.json"
    process = run_cli(
        tmp_path,
        """
        import asyncio
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.protocol import Result

        state, explicit_exit, events_path = sys.argv[1:]
        events = []

        async def call(self, command, args, *, deadline):
            events.append(command)
            if len(events) == 3:
                asyncio.get_running_loop().call_soon(signal.raise_signal, signal.SIGINT)
                try:
                    await asyncio.Future()
                except asyncio.CancelledError:
                    events.append("CancelledError")
                    raise
            return Result(
                command="shell", result="still running" if len(events) == 1 else state,
                exit=None if len(events) == 1 else json.loads(explicit_exit),
                data={
                    "job": "j1", "resourcesActive": True,
                    "execution": {"exitCode": 0} if len(events) == 2 else {},
                    "output": {"state": "available", "streams": [
                        {"stream": "stdout", "size": 1, "sha256": "0" * 64}
                    ]},
                },
            )

        local_call.LocalCall.call = call
        sys.argv = ["androidctl", "--json", "job", "get", "j1", "--wait", "5s"]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
        """,
        state,
        json.dumps(explicit_exit),
        str(events_path),
    )
    result = Result.model_validate_json(process.stdout)
    assert result.command == "job get"
    assert result.result == state
    assert result.exit == explicit_exit
    assert result.data["job"] == "j1"
    assert result.data["execution"] == {"exitCode": 0}
    assert result.data["resourcesActive"] is True
    assert "CancelledError" in result.data["deliveryError"]
    assert process.returncode == expected_exit
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        "job.get",
        "job.get",
        "job.get",
        "CancelledError",
    ]


@pytest.mark.parametrize("export", [False, True])
def test_real_sigint_reading_output_preserves_only_the_completed_operation(
    tmp_path, export
):
    events_path = tmp_path / "events.json"
    process = run_cli(
        tmp_path,
        """
        import asyncio
        import base64
        import hashlib
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.protocol import completed

        export, events_path = sys.argv[1:]
        export = json.loads(export)
        events = []
        body = b"received stdout" + bytes((0, 255))
        metadata = {"stream": "stdout", "size": len(body),
                    "sha256": hashlib.sha256(body).hexdigest()}

        async def call(self, command, args, *, deadline):
            events.append(command + ":" + args.get("stream", ""))
            if command == "job.get":
                return completed("shell", {
                    "job": "j1", "execution": {"exitCode": 0},
                    "cleanupError": "known cleanup failure",
                    "output": {"state": "available", "streams": [
                        metadata, {"stream": "stderr", "size": 1, "sha256": "0" * 64}
                    ]},
                })
            if export or args["stream"] == "stderr":
                asyncio.get_running_loop().call_soon(signal.raise_signal, signal.SIGINT)
                try:
                    await asyncio.Future()
                except asyncio.CancelledError:
                    events.append("CancelledError")
                    raise
            return completed(command, {
                "job": "j1", "offset": 0, **metadata,
                "bytes": base64.b64encode(body).decode(),
            })

        local_call.LocalCall.call = call
        arguments = ["output", "j1", "--out", "output.bin"] if export else ["get", "j1"]
        sys.argv = ["androidctl", "--json", "job", *arguments]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
        """,
        json.dumps(export),
        str(events_path),
    )
    result = Result.model_validate_json(process.stdout)
    if export:
        assert process.returncode == 3, process.stdout
        assert result.result == "UNKNOWN"
        assert not (tmp_path / "output.bin").exists()
        assert json.loads(events_path.read_text(encoding="utf-8")) == [
            "job.get:",
            "output.read:stdout",
            "CancelledError",
        ]
        return
    assert process.returncode == 1, process.stdout
    assert result.command == "job get"
    assert result.result == "done"
    assert result.data["job"] == "j1"
    assert result.data["execution"] == {"exitCode": 0}
    assert result.data["cleanupError"] == "known cleanup failure"
    assert result.data["outputBytes"] == {
        "stdout": base64.b64encode(b"received stdout\x00\xff").decode()
    }
    assert "CancelledError" in result.data["deliveryError"]
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        "job.get:",
        "output.read:stdout",
        "output.read:stderr",
        "CancelledError",
    ]


@pytest.mark.parametrize(
    ("boundary", "as_json", "failure"),
    [
        ("local", False, "exception"),
        ("local", True, "sigint"),
        ("job", False, "sigint"),
        ("job", True, "exception"),
        ("export", False, "exception"),
        ("export", True, "sigint"),
    ],
)
def test_real_non_ui_print_failure_returns_known_facts(
    tmp_path, boundary, as_json, failure
):
    events_path = tmp_path / "events.json"
    process = run_cli(
        tmp_path,
        """
        import hashlib
        import json
        import signal
        import sys
        from pathlib import Path
        from androidctl import app, local_call
        from androidctl.output import Output
        from androidctl.protocol import completed

        boundary, as_json, failure, events_path = sys.argv[1:]
        as_json = json.loads(as_json)
        events = []
        empty = {"size": 0, "sha256": hashlib.sha256(b"").hexdigest()}

        async def call(self, command, args, *, deadline):
            events.append(command)
            return completed(command, {
                "job": "j1", "confirmed": True,
                "cleanupError": "known cleanup failure",
                "output": {"state": "available", "streams": [
                    {"stream": name, **empty} for name in ("stdout", "stderr")
                ]},
            })

        original = Output.json if as_json else Output.echo
        interrupted = False

        def print_result(self, *args, **kwargs):
            global interrupted
            if not interrupted:
                interrupted = True
                events.append("print failure")
                if failure == "sigint":
                    signal.raise_signal(signal.SIGINT)
                raise RuntimeError("local print failed")
            return original(self, *args, **kwargs)

        local_call.LocalCall.call = call
        if as_json:
            Output.json = print_result
        else:
            Output.echo = print_result
        arguments = {
            "local": ["session", "open", "--display", "main"],
            "job": ["job", "get", "j1"],
            "export": ["job", "output", "j1", "--out", "output.bin"],
        }[boundary]
        sys.argv = ["androidctl", *(["--json"] if as_json else []), *arguments]
        try:
            app.main()
        finally:
            Path(events_path).write_text(json.dumps(events), encoding="utf-8")
        """,
        boundary,
        json.dumps(as_json),
        failure,
        str(events_path),
    )
    command = {"local": "session open", "job": "job get", "export": "job output"}[
        boundary
    ]
    diagnostic = "KeyboardInterrupt" if failure == "sigint" else "local print failed"
    assert process.returncode == 1, process.stdout
    if as_json:
        result = Result.model_validate_json(process.stdout)
        assert result.command == command
        assert result.result == "done"
        assert result.data["job"] == "j1"
        assert diagnostic in result.data["deliveryError"]
        if boundary != "export":
            assert result.data["confirmed"] is True
            assert result.data["cleanupError"] == "known cleanup failure"
        else:
            assert result.reason == str(tmp_path / "output.bin")
    else:
        assert process.stdout.startswith(command + ": done")
        assert diagnostic in process.stdout
        if boundary != "export":
            assert "confirmed=true" in process.stdout
            assert "known cleanup failure" in process.stdout
        else:
            assert (
                display_name(str(tmp_path / "output.bin"), quoted=False)
                in process.stdout
            )
    if boundary == "export":
        assert (tmp_path / "output.bin").read_bytes() == b""
    assert json.loads(events_path.read_text(encoding="utf-8")) == [
        "session.open" if boundary == "local" else "job.get",
        "print failure",
    ]
