from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import os
import shlex
import sys
import time
from pathlib import Path
from typing import Annotated, Any, NoReturn

import typer

from .cli_options import (
    CliCommand,
    CliOptions,
    CommandFailure,
    call_context,
    command_name,
    load_workspace_options,
    options,
    parse_duration,
    run_duration,
    wait_duration,
)
from .local_call import LocalCall, close_preserving_result
from .output import (
    DispatchState,
    JobCommandFacts,
    Output,
    WrittenFile,
    display_name,
    terminal_text,
)
from .protocol import (
    MAX_RUN_MS,
    OUTPUT_BYTES,
    RPC_SECONDS,
    UNCERTAIN_EXIT,
    Fault,
    Problem,
    Result,
    completed,
    decode_chunk,
    is_local_transfer,
    request_failure,
)
from .user_files import create, require_new_file

DISPLAY_BYTES = 4096
SCRIPT_BYTES = 64 * 1024
QUERY_UNAVAILABLE_MESSAGE = (
    "Query result unavailable; previously received job details are retained"
)
TransferRun = Annotated[
    int,
    typer.Option(
        "--run",
        parser=parse_duration,
        callback=run_duration,
        metavar="DURATION",
        show_default="10m",
        help="Transfer limit: 1ms–10m.",
    ),
]
TransferWait = Annotated[
    int,
    typer.Option(
        "--wait",
        parser=parse_duration,
        callback=wait_duration,
        metavar="DURATION",
        show_default="10s",
        help="Wait (0–60s) without cancelling the transfer.",
    ),
]


def script_from_file(path: Path) -> str:
    path = path.absolute()
    try:
        with path.open("rb") as stream:
            body = stream.read(SCRIPT_BYTES + 1)
    except OSError as error:
        raise Fault("scriptFile", f"Cannot read script file {path}: {error}") from error
    if len(body) > SCRIPT_BYTES:
        raise Fault(
            "arguments",
            "Script file exceeds 64 KiB; supply a shorter script, "
            "for example, androidctl shell -- 'echo hello'",
            argument="scriptFile",
        )
    try:
        script = body.decode("utf-8")
    except UnicodeDecodeError as error:
        raise Fault(
            "arguments",
            "Script file must be valid UTF-8; save it as UTF-8 or use "
            "androidctl shell -- 'echo hello'",
            argument="scriptFile",
        ) from error
    if "\0" in script:
        raise Fault(
            "arguments",
            "Script file must not contain NUL; remove NUL bytes or use "
            "androidctl shell -- 'echo hello'",
            argument="scriptFile",
        )
    return script


class JobClient:
    def __init__(self, context: CliOptions):
        self.local = LocalCall(context.device, context.session)

    async def call(
        self, command: str, args: dict[str, Any], timeout: float = RPC_SECONDS
    ) -> Result:
        deadline = time.monotonic() + timeout
        return await self.local.call(command, args, deadline=deadline)

    async def wait(self, result: Result, milliseconds: int) -> Result:
        identifier = result.data["job"]
        until = time.monotonic() + milliseconds / 1000

        def pending(value: Result) -> bool:
            return (
                value.result == "still running"
                or value.data.get("output", {}).get("state") == "pending"
                or value.data.get("resourcesActive", False)
            )

        try:
            while pending(result):
                remaining = until - time.monotonic()
                if remaining < (0.02 if is_local_transfer(identifier) else 0.1):
                    return result
                try:
                    current = await self.call("job.get", {"job": identifier}, remaining)
                except Fault as error:
                    return query_failed(result, error.problem)
                if current.result in ("not sent", "UNKNOWN") and not current.data.get(
                    "job"
                ):
                    return query_failed(
                        result,
                        current.error
                        or Problem(
                            code="query", message=current.reason or current.result
                        ),
                    )
                result = current
                if pending(result):
                    await asyncio.sleep(min(0.2, max(0, until - time.monotonic())))
        except (Exception, KeyboardInterrupt, asyncio.CancelledError) as error:
            result.delivery_failed(error)
        return result

    async def output(self, job: str, stream: str, meta: dict[str, Any]) -> bytes:
        expected_size = meta["size"]
        expected_sha256 = meta["sha256"]
        if not 0 <= expected_size <= OUTPUT_BYTES:
            raise Fault("output", "Output size exceeds its bound")
        if expected_size == 0:
            if expected_sha256 != hashlib.sha256(b"").hexdigest():
                raise Fault("output", "Empty output hash mismatch")
            return b""
        data = bytearray()
        until = time.monotonic() + 5
        while True:
            remaining = until - time.monotonic()
            if remaining <= 0:
                raise Fault("output", "Output retrieval budget exhausted")
            result = await self.call(
                "output.read",
                {"job": job, "stream": stream, "offset": len(data)},
                remaining,
            )
            if result.result != "done":
                if result.error is not None:
                    raise Fault.from_problem(result.error)
                raise Fault("output", result.reason or result.result)
            block = result.data
            if (
                block["job"] != job
                or block["offset"] != len(data)
                or block["size"] != expected_size
                or block["sha256"] != expected_sha256
            ):
                raise Fault("output", "Output identity or metadata changed")
            data.extend(
                decode_chunk(block["bytes"], len(data), expected_size, code="output")
            )
            if len(data) == expected_size:
                if hashlib.sha256(data).hexdigest() != expected_sha256:
                    raise Fault("output", "Output hash mismatch")
                return bytes(data)

    async def close(self) -> None:
        await self.local.close()


def query_failed(previous: Result, problem: Problem) -> Result:
    value = previous.model_copy(deep=True)
    value.data["queryError"] = problem.wire()
    if value.result == "still running":
        value.result = "UNKNOWN"
        value.reason = "Query result unavailable; the job may still be running"
        value.error = problem
    return value


def show(
    result: Result,
    streams: dict[str, bytes],
    as_json: bool,
    delivery: Output,
    *,
    device: str | None,
    session: str | None,
    files: list[WrittenFile] | None = None,
) -> NoReturn:
    try:
        delivery.attach(result)
        if as_json:
            if streams:
                result.data["outputBytes"] = {
                    name: base64.b64encode(body).decode()
                    for name, body in streams.items()
                }
            delivery.json(result.wire())
        else:
            guidance = "Do not repeat automatically; inspect the current job or device."
            identifier = result.data.get("job")
            if result.data.get("queryError") and identifier is not None:
                guidance += " Query the original ID."
            if identifier is not None and not is_local_transfer(identifier):
                guidance += (
                    " The original job can be queried only while "
                    "the same Worker is running."
                )
            queries: list[str] = []
            decoded_streams: dict[str, str | None] = {}
            for stream, body in streams.items():
                try:
                    text = body.decode("utf-8")
                except UnicodeError:
                    text = None
                if text is not None and "\0" in text:
                    text = None
                decoded_streams[stream] = text
                if text is None or len(body) > DISPLAY_BYTES:
                    queries.append(output_command(result, stream, device, session))
            output = result.data.get("output", {})
            if output.get("state") == "pending":
                queries.append(output_command(result, "stdout", device, session))
            delivery.heading(
                result,
                facts=JobCommandFacts(
                    dispatch=job_dispatch_state(result),
                    job_id=identifier,
                    output_queries=queries,
                    written_files=files or [],
                    uncertainty_guidance=guidance,
                ),
            )
            if result.data.get("stopRequested"):
                delivery.echo(
                    "Stop requested"
                    if result.data.get("resourcesActive")
                    else "Local work stopped"
                )
            if "resourcesActive" in result.data:
                delivery.echo(
                    f"resourcesActive={str(result.data['resourcesActive']).lower()}"
                )
            if result.data.get("helperAlive") is True or result.data.get("cleanup") in (
                "pending",
                "unknown",
            ):
                facts = [
                    f"{key}={json.dumps(result.data[key])}"
                    for key in ("helperAlive", "cleanup")
                    if key in result.data
                ]
                delivery.echo("; ".join(facts))
            if result.data.get("cleanupError"):
                delivery.echo(f"cleanupError: {result.data['cleanupError']}")
            for stream, body in streams.items():
                if not body:
                    continue
                text = decoded_streams[stream]
                if text is None:
                    delivery.echo(f"{stream}: {len(body)} binary bytes")
                    continue
                delivery.echo(f"{stream}:")
                delivery.echo(
                    terminal_text(
                        text.encode()[:DISPLAY_BYTES].decode("utf-8", errors="ignore")
                    ),
                    nl=False,
                )
                if not text.endswith("\n") or len(body) > DISPLAY_BYTES:
                    delivery.echo()
                    delivery.echo(
                        "[display truncated]"
                        if len(body) > DISPLAY_BYTES
                        else "[no final newline]"
                    )
            for entry in output.get("streams", []):
                shown = (
                    streams.get(entry["stream"])
                    or result.data.get("stream") == entry["stream"]
                )
                if shown and "size" in entry and "sha256" in entry:
                    delivery.echo(
                        f"{entry['stream']}: cached size={entry['size']}; "
                        f"sha256={entry['sha256']}"
                    )
                if entry.get("truncated"):
                    delivery.echo(f"{entry['stream']}: cached output truncated")
            if result.data.get("outputError"):
                delivery.echo(
                    f"Output unavailable: {result.data['outputError']['message']}"
                )
            elif output.get("state") in ("expired", "unavailable"):
                delivery.echo(
                    f"Output {output['state']}; the command was not repeated."
                )
            elif output.get("state") == "pending":
                delivery.echo("Output pending")
            if result.data.get("queryError"):
                delivery.echo(
                    QUERY_UNAVAILABLE_MESSAGE
                    + ": "
                    + result.data["queryError"]["message"]
                )
            for error in result.data.get("signalErrors", []):
                delivery.echo(
                    f"pid={error['pid']} uid={error['uid']} errno={error['errno']} "
                    + display_name(error.get("command", ""))
                )
            if result.exit == UNCERTAIN_EXIT and result.data.get("signalErrors"):
                delivery.echo(
                    "Signal submission failed; those processes "
                    "may still modify app data."
                )
        delivery.finish(result, printed_bytes=delivery.body_printed_bytes)
    except (Exception, KeyboardInterrupt) as error:
        result.delivery_failed(error)
        delivery.attach(result)
        raise CommandFailure(result, as_json) from error
    raise typer.Exit(result.exit_code())


def output_command(
    result: Result, stream: str, device: str | None, session: str | None
) -> str:
    args: list[str] = []
    if device:
        args += ["--device", device]
    if session:
        args += ["-s", session]
    args += [
        "job",
        "output",
        result.data["job"],
        "--stream",
        stream,
        "--out",
        f"{result.data['job']}-{stream}.bin",
    ]
    return "androidctl " + " ".join(
        "'" + arg.replace("'", "''") + "'" if os.name == "nt" else shlex.quote(arg)
        for arg in args
    )


def job_dispatch_state(result: Result) -> DispatchState:
    if result.command not in {"shell", "push", "pull"}:
        return DispatchState.NOT_APPLICABLE
    identifier = result.data.get("job")
    if result.data.get("deviceJob"):
        return DispatchState.SENT
    if identifier is not None and not is_local_transfer(identifier):
        return DispatchState.SENT
    if result.result == "not sent":
        return DispatchState.NOT_SENT
    return DispatchState.UNKNOWN


def output_problem(error: Exception) -> Problem:
    return (
        error.problem
        if isinstance(error, Fault)
        else Problem(code="output", message=str(error))
    )


def run(
    ctx: typer.Context,
    method: str,
    args: dict[str, Any],
    *,
    wait_ms: int = 0,
) -> NoReturn:
    command = command_name(ctx)
    context = load_workspace_options(options(ctx))
    as_json = context.as_json
    delivery = Output()
    client = JobClient(context)

    async def request() -> tuple[Result, dict[str, bytes]]:
        content: dict[str, bytes] = {}
        try:
            try:
                result = await client.call(method, args)
            except Fault as error:
                result = request_failure(command, error)
            try:
                if (
                    as_json
                    and method in ("shell.start", "file.start")
                    and result.data.get("job")
                ):
                    job = result.data["job"]
                    delivery.echo(f"Job: {job}", err=True)
                if result.data.get("job") and wait_ms:
                    result = await client.wait(result, wait_ms)
            except (Exception, KeyboardInterrupt, asyncio.CancelledError) as error:
                result.delivery_failed(error)
            if args.get("job"):
                result.data.setdefault("job", args["job"])
            output = result.data.get("output", {})
            if output.get("state") == "available" and not result.data.get(
                "deliveryError"
            ):
                try:
                    metadata = {entry["stream"]: entry for entry in output["streams"]}
                    for name in ("stdout", "stderr"):
                        content[name] = await client.output(
                            result.data["job"], name, metadata[name]
                        )
                except (Fault, OSError, KeyError, TypeError, ValueError) as error:
                    result.data["outputError"] = output_problem(error).wire()
                except (Exception, KeyboardInterrupt, asyncio.CancelledError) as error:
                    result.delivery_failed(error)
            return result, content
        finally:
            await close_preserving_result(
                client.close(), lambda: result, sys.exception()
            )

    result, streams = asyncio.run(request())
    result.command = command
    result.data["context"] = call_context(context, client.local.binding)
    show(
        result,
        streams,
        as_json,
        delivery,
        device=client.local.device_id,
        session=client.local.session,
    )


def export_output(ctx: typer.Context, job: str, out: Path, stream: str) -> NoReturn:
    command = command_name(ctx)
    out = out.absolute()
    context = load_workspace_options(options(ctx))
    delivery = Output()
    require_new_file(
        out,
        "Output destination already exists",
        Fault("fileParent", f"An existing parent directory is required: {out.parent}"),
    )
    client = JobClient(context)

    async def request() -> Result:
        try:
            try:
                result = await client.call("job.get", {"job": job})
            except Fault as error:
                result = request_failure(command, error)
            if result.result in ("not sent", "UNKNOWN") and not result.data.get("job"):
                result = Result(
                    command=command,
                    result=result.result,
                    reason=result.reason,
                    error=result.error,
                    data={"job": job},
                )
                return result
            output = result.data.get("output", {})
            if output.get("state") != "available":
                result = Result(
                    command=command,
                    result="failed",
                    reason="Output is " + output.get("state", "unavailable"),
                    data={"job": job},
                )
                return result
            try:
                metadata_by_stream = {
                    entry["stream"]: entry for entry in output["streams"]
                }
                metadata = metadata_by_stream[stream]
                body = await client.output(
                    result.data.get("job", job), stream, metadata
                )
            except (Fault, OSError, KeyError, TypeError, ValueError) as error:
                problem = output_problem(error)
                result = Result(
                    command=command,
                    result="failed",
                    reason=problem.message,
                    error=problem,
                    data={"job": job},
                )
                return result
            result = write_output(job, stream, body, metadata, out)
            return result
        finally:
            await close_preserving_result(
                client.close(), lambda: result, sys.exception()
            )

    result = asyncio.run(request())
    result.command = command
    result.data["context"] = call_context(context, client.local.binding)
    saved_files = []
    if result.result == "done":
        saved_files.append(WrittenFile(name="path", path=str(out)))
    show(
        result,
        {},
        context.as_json,
        delivery,
        device=client.local.device_id,
        session=client.local.session,
        files=saved_files,
    )


def write_output(
    job: str, stream: str, body: bytes, metadata: dict[str, Any], out: Path
) -> Result:
    out = out.absolute()
    try:
        create(out.parent, out.name, body)
        return completed(
            "job output",
            {
                "job": job,
                "stream": stream,
                "size": metadata["size"],
                "sha256": metadata["sha256"],
                "output": {"state": "available", "streams": [metadata]},
            },
            reason=str(out),
        )
    except (Fault, OSError, ValueError) as error:
        return Result(
            command="job output",
            result="failed",
            reason=str(error),
            error=output_problem(error),
            data={"job": job},
        )


def register(app: typer.Typer) -> None:
    job = typer.Typer(help="Query or cancel an in-memory shell or file job.")
    app.add_typer(job, name="job")

    @app.command(
        "shell",
        cls=CliCommand,
        help="Run one non-interactive script; no ADB executable is used. "
        "The complete JSON request must fit 96 KiB; file size alone is not sufficient.",
    )
    def shell(
        ctx: typer.Context,
        script: Annotated[
            str | None,
            typer.Argument(
                help="One complete script, normally after --; omit with --script-file."
            ),
        ] = None,
        script_file: Annotated[
            Path | None,
            typer.Option(
                "--script-file",
                readable=False,
                help="Read a UTF-8 file without NUL, at most 64 KiB. Use LF, not CRLF.",
            ),
        ] = None,
        run_ms: Annotated[
            int | None,
            typer.Option(
                "--run",
                parser=parse_duration,
                callback=run_duration,
                metavar="DURATION",
                help="Execution limit: 1ms–10m; default 10s, or 10m with --background.",
            ),
        ] = None,
        wait_ms: Annotated[
            int | None,
            typer.Option(
                "--wait",
                parser=parse_duration,
                callback=wait_duration,
                metavar="DURATION",
                help="Wait (0–60s) without cancelling the job; "
                "default 10s, or 0 with --background.",
            ),
        ] = None,
        background: Annotated[
            bool,
            typer.Option(
                "--background",
                help="Release this shell's session foreground resource after "
                "permission to execute. "
                "The job remains managed by its helper.",
            ),
        ] = False,
    ) -> None:
        if script is None and script_file is not None:
            script = script_from_file(script_file)
        elif script is None or script_file is not None:
            raise Fault(
                "arguments",
                "Provide exactly one of SCRIPT or --script-file; "
                "for example, androidctl shell -- 'echo hello'",
            )
        if "\r\n" in script:
            raise Fault(
                "arguments",
                "Script contains CRLF; convert line endings to LF or use "
                "androidctl shell -- 'echo hello'",
                argument="script",
            )
        run(
            ctx,
            "shell.start",
            {
                "script": script,
                "background": background,
                **({"runMs": run_ms} if run_ms is not None else {}),
            },
            wait_ms=wait_ms if wait_ms is not None else (0 if background else 10000),
        )

    @job.command(
        "get",
        cls=CliCommand,
        help="Query the original job, optionally waiting with --wait.",
    )
    def get(
        ctx: typer.Context,
        identifier: str,
        wait_ms: Annotated[
            int,
            typer.Option(
                "--wait",
                parser=parse_duration,
                callback=wait_duration,
                metavar="DURATION",
                help="Wait (0–60s) without cancelling the job.",
            ),
        ] = 0,
    ) -> None:
        run(ctx, "job.get", {"job": identifier}, wait_ms=wait_ms)

    @job.command(
        "cancel",
        cls=CliCommand,
        help="Request cancellation and report the job's facts.",
    )
    def cancel(ctx: typer.Context, identifier: str) -> None:
        run(ctx, "job.cancel", {"job": identifier}, wait_ms=3000)

    @job.command(
        "output",
        cls=CliCommand,
        help=(
            "Retrieve retained original bytes without executing the command again. "
            "Its result describes export, not the original execution."
        ),
    )
    def output(
        ctx: typer.Context,
        identifier: str,
        out: Annotated[
            Path,
            typer.Option(
                "--out",
                readable=False,
                help="New file in an existing parent directory; no overwrite.",
            ),
        ],
        stream: Annotated[
            str,
            typer.Option(
                "--stream", help="Retained stream to export: stdout or stderr."
            ),
        ] = "stdout",
    ) -> None:
        if stream not in ("stdout", "stderr"):
            raise Fault(
                "arguments",
                "Choose stdout or stderr; for example, --stream stdout",
                argument="stream",
            )
        export_output(ctx, identifier, out, stream)

    @app.command(
        "push", cls=CliCommand, help="Atomically publish one local file on the device."
    )
    def push(
        ctx: typer.Context,
        local: Annotated[Path, typer.Argument(readable=False)],
        remote: str,
        replace: Annotated[
            bool,
            typer.Option("--replace", help="Allow replacing the device destination."),
        ] = False,
        run_ms: TransferRun = MAX_RUN_MS,
        wait_ms: TransferWait = 10000,
    ) -> None:
        transfer(ctx, "push", local, remote, replace, run_ms, wait_ms)

    @app.command(
        "pull", cls=CliCommand, help="Atomically publish one device file on the host."
    )
    def pull(
        ctx: typer.Context,
        remote: str,
        local: Annotated[Path, typer.Argument(readable=False)],
        replace: Annotated[
            bool,
            typer.Option("--replace", help="Allow replacing the local destination."),
        ] = False,
        run_ms: TransferRun = MAX_RUN_MS,
        wait_ms: TransferWait = 10000,
    ) -> None:
        transfer(ctx, "pull", local, remote, replace, run_ms, wait_ms)


def transfer(
    ctx: typer.Context,
    direction: str,
    local: Path,
    remote: str,
    replace: bool,
    run_ms: int,
    wait_ms: int,
) -> None:
    run(
        ctx,
        "file.start",
        {
            "direction": direction,
            "local": str(local.absolute()),
            "remote": remote,
            "replace": replace,
            "runMs": run_ms,
        },
        wait_ms=wait_ms,
    )
