from __future__ import annotations

import asyncio
import hashlib
import json
import shlex
import sys
import time
from collections.abc import Awaitable, Callable, Iterable
from contextlib import ExitStack
from copy import copy
from importlib.resources import files
from io import BufferedWriter
from pathlib import Path
from traceback import format_exception_only
from typing import TYPE_CHECKING, Annotated, Any, Literal, NoReturn, cast

import typer
from typer._click.exceptions import MissingParameter, NoSuchOption, UsageError
from typer.core import TyperGroup
from typer.main import get_command

from . import paths, workspace
from .cli_options import (
    CliCommand,
    CliOptions,
    CommandFailure,
    GlobalOptionsGroup,
    call_context,
    command_name,
    device_context,
    idle_duration,
    load_workspace_options,
    options,
    parse_duration,
)
from .identity import device_endpoint, pairing_endpoint
from .job_commands import register as register_jobs
from .local_call import LocalCall, close_preserving_result, confirm_stop
from .output import Output, display_name
from .protocol import (
    VERSION,
    Fault,
    Result,
    completed,
    rejected,
    request_failure,
)
from .ui_commands import register as register_ui

if TYPE_CHECKING:
    from importlib.abc import Traversable

    from typer._click.core import Command, Context

LOCAL_REQUEST_SECONDS = 20
DiscardTasks = Annotated[
    bool,
    typer.Option(
        "--discard-tasks",
        help="Destroy the old virtual display together with its tasks without "
        "returning them, including when task inspection fails.",
    ),
]

app = typer.Typer(
    cls=GlobalOptionsGroup,
    add_completion=False,
    no_args_is_help=True,
    help="Control Android apps through Shizuku. "
    "Durations use integer ms/s/m/h; only 0 may omit the unit.",
)
session_app = typer.Typer(help="Own this device for a task.")
device_app = typer.Typer(help="Select, forget or update a local device pairing.")
daemon_app = typer.Typer(help="Inspect or stop the local daemon.")
app.add_typer(session_app, name="session")
app.add_typer(device_app, name="device")
app.add_typer(daemon_app, name="daemon")
register_ui(app)
register_jobs(app)


def version_callback(value: bool) -> None:
    if value:
        typer.echo(VERSION)
        raise typer.Exit()


@app.callback()
def global_options(
    ctx: typer.Context,
    device: Annotated[
        str | None,
        typer.Option(
            "--device",
            envvar="ANDROIDCTL_DEVICE",
            help="Default device for devices/status, sessions, UI, shell "
            "and file jobs. Saved by use only when explicit.",
        ),
    ] = None,
    session: Annotated[
        str,
        typer.Option(
            "-s",
            "--session",
            envvar="ANDROIDCTL_SESSION",
            help="Default session for status, session, UI, shell and file jobs. "
            "Saved by use only when explicit.",
        ),
    ] = "default",
    workspace_root: Annotated[
        Path | None,
        typer.Option(
            "--workspace-root",
            envvar="ANDROIDCTL_WORKSPACE_ROOT",
            readable=False,
            help=(
                "Existing root for workspace defaults and automatic artifacts; "
                "defaults to the working directory."
            ),
        ),
    ] = None,
    as_json: Annotated[
        bool, typer.Option("--json", help="Print detailed JSON.")
    ] = False,
    version: Annotated[
        bool, typer.Option("--version", callback=version_callback, is_eager=True)
    ] = False,
) -> None:
    del version
    root = workspace_root.absolute() if workspace_root is not None else Path.cwd()
    sources = {}
    for name in ("device", "session"):
        source = ctx.get_parameter_source(name)
        sources[name] = {"COMMANDLINE": "args", "ENVIRONMENT": "env"}.get(
            source.name if source is not None else "", "default"
        )
    ctx.obj = CliOptions(
        device, session, as_json, root, sources["device"], sources["session"]
    )


def emit_fields(values: dict[str, Any], output: Output) -> None:
    for key, value in values.items():
        if value is not None:
            text = (
                display_name(value)
                if key in ("name", "pairingName") and isinstance(value, str)
                else (
                    json.dumps(value, ensure_ascii=False)
                    if isinstance(value, (bool, dict, list))
                    else str(value)
                )
            )
            output.echo(f"{key}={text}")


def emit_status(facts: dict[str, Any], output: Output) -> None:
    held = facts["session"]
    output.echo(
        f"device={display_name(facts['device'], quoted=False)} "
        f"connected worker={facts['worker']}"
    )
    if held.get("name"):
        output.echo(
            f"session={display_name(held['name'])} "
            f"pairing={display_name(held['pairingName'])} idle={held['idleSeconds']}s "
            f"idleRemaining={held['idleRemainingSeconds']}s"
        )
    else:
        output.echo("session=none")
    if held.get("callerState"):
        output.echo("callerSession=" + held["callerState"])
    if held.get("target") is not None:
        emit_fields({"target": held["target"]}, output)
    output.echo(f"ui={held['ui']} shell={held['shell']} file={held['file']}")
    helpers = facts.get("helpers", {})
    if helpers.get("pids"):
        output.echo("helper pids=" + ",".join(map(str, helpers["pids"])))
    if helpers.get("active"):
        output.echo("jobs=" + ",".join(helpers["active"]))
    if helpers.get("error"):
        output.echo("Shell unavailable: " + helpers["error"])
    emit_fields(
        {
            key: value
            for key, value in facts.get("capabilities", {}).items()
            if key != "coordinates"
        },
        output,
    )
    emit_fields(
        {
            key: value
            for key, value in facts.get("diagnostics", {}).items()
            if key != "maintenance" or value
        },
        output,
    )


def emit_diagnostics(result: Result, output: Output) -> None:
    emit_fields({"cleanupError": result.data.get("cleanupError")}, output)
    output.unknown(result)


def render_summary(result: Result, output: Output) -> None:
    parts = [f"{result.command}: {result.result}"]
    if result.command in ("session open", "session takeover"):
        target = result.data.get("target")
        if target is not None:
            parts.append(f"target={target['kind']}/display{target['displayId']}")
        if previous := result.data.get("previousSession"):
            parts.append("previousSession=" + display_name(previous))
    if result.reason:
        parts.append(display_name(result.reason, quoted=False))
    parts.extend(output.error_fields(result))
    output.echo("; ".join(parts) + output.context(result))
    emit_fields(
        {
            "target": (
                result.data.get("target")
                if result.command not in ("session open", "session takeover")
                else None
            ),
            "taskDisposition": (
                task_disposition_summary(result.data["taskDisposition"])
                if result.command
                in {
                    "session close",
                    "session open",
                    "session takeover",
                }
                and result.result == "done"
                and result.data.get("taskDisposition", {}).get("state")
                in {"clear", "returned", "discard"}
                else result.data.get("taskDisposition")
            ),
            "cleanupError": result.data.get("cleanupError"),
            "idleRemainingSeconds": result.data.get("idleRemainingSeconds"),
        },
        output,
    )
    disposition = result.data.get("taskDisposition", {})
    state = disposition.get("state")
    target = result.data.get("target") or {}
    retained = (
        bool(target)
        and target.get("displayId") == disposition.get("displayId")
        and not disposition.get("destroyed")
    )
    if state == "partial" and retained:
        output.echo(
            "The virtual display was kept because some tasks were not returned. "
            "Use --discard-tasks to destroy it with the remaining tasks."
        )
    elif state == "inspectionFailed" and retained:
        output.echo(
            "The virtual display was kept because task inspection failed. "
            "Use --discard-tasks to destroy it without inspecting its tasks."
        )
    if disposition.get("disposableTasks"):
        output.echo(
            "Disposable tasks were destroyed with the virtual display."
            if disposition.get("destroyed") is True
            else "Disposable task destruction has not been confirmed."
        )
    output.unknown(result)


def task_disposition_summary(disposition: dict[str, Any]) -> str:
    parts = [
        f"state={disposition['state']}",
        f"displayId={disposition['displayId']}",
        "destroyed=" + json.dumps(disposition["destroyed"]),
    ]
    for category in ("rescue", "disposable", "returned", "unreturned"):
        tasks = disposition[category + "Tasks"]
        parts.append(f"{category}Tasks={len(tasks)}")
        if category not in {"rescue", "disposable"} or not tasks:
            continue
        names: list[str] = []
        for task in tasks:
            components = [
                task.get(field)
                for field in (
                    "baseActivity",
                    "realActivity",
                    "origActivity",
                    "baseIntentComponent",
                    "topActivity",
                )
            ]
            if info := task.get("topActivityInfo"):
                components.append(info.get("component"))
            for component in components:
                if component and "/" in component:
                    names.append(component.split("/", 1)[0])
        packages = list(dict.fromkeys(names))
        shown = packages[:5]
        parts.append(category + "Packages=" + json.dumps(shown, ensure_ascii=False))
        parts.append(f"{category}PackagesOmitted={len(packages) - len(shown)}")
    if disposition.get("inspectionError"):
        parts.append(
            "inspectionError="
            + json.dumps(disposition["inspectionError"], ensure_ascii=False)
        )
    return "; ".join(parts)


def render_fields(result: Result, output: Output) -> None:
    output.heading(result)
    emit_fields(
        {
            key: value
            for key, value in result.data.items()
            if key not in ("cleanupError", "context")
        },
        output,
    )
    emit_diagnostics(result, output)


def render_forget(result: Result, output: Output) -> None:
    output.heading(result)
    emit_fields(
        {
            key: value
            for key, value in result.data.items()
            if key not in ("cleanupError", "context", "selectionError")
        },
        output,
    )
    if result.data.get("selectionError"):
        output.echo("Selection: " + result.data["selectionError"]["message"])
    emit_diagnostics(result, output)


def render_devices(result: Result, output: Output) -> None:
    if result.result != "done":
        render_summary(result, output)
        return
    facts = result.data
    output.heading(
        result, after_reason="; no paired devices" if not facts["devices"] else ""
    )
    for device in facts["devices"]:
        selected = " selected" if device.get("selected") else ""
        confirmation = " unconfirmed" if device.get("confirmed") is False else ""
        pending = " pending confirmation" if device.get("pending") else ""
        pairing = f" pairingId={device['pairingId']}" if "pairingId" in device else ""
        if device.get("error"):
            output.echo(f"{device['path']}: unavailable; {device['error']['message']}")
        else:
            output.echo(
                f"{display_name(device['alias'])} [{device['deviceId']}] "
                f"{device['endpoint']}{pairing}{selected}{confirmation}{pending}"
            )
    if facts.get("selectionError"):
        output.echo("Selection: " + facts["selectionError"]["message"])


def render_apps(result: Result, output: Output) -> None:
    if result.result != "done":
        render_summary(result, output)
        return
    facts = result.data
    output.heading(
        result,
        after_reason="; no matching launchable applications"
        if not facts["apps"]
        else "",
    )
    for item in facts["apps"]:
        output.echo(f"{item['package']} {display_name(item['name'])}")


def render_status(result: Result, output: Output) -> None:
    output.heading(result)
    if result.result == "done":
        emit_status(result.data, output)
    for check in result.data.get("checks", []):
        detail = check.get("reason") or check.get("detail")
        output.echo(
            f"{check['check']}: {check['result']}" + (f"; {detail}" if detail else "")
        )

    emit_diagnostics(result, output)


def render_selection(result: Result, output: Output) -> None:
    render_summary(result, output)
    if result.result == "done" and result.error is not None:
        output.echo(result.error.message)


def emit(
    result: Result,
    *,
    as_json: bool = False,
    render: Callable[[Result, Output], None] = render_fields,
) -> NoReturn:
    output = Output()
    try:
        if as_json:
            output.json(result.wire())
        else:
            render(result, output)
        output.finish(result)
    except (Exception, KeyboardInterrupt) as error:
        result.delivery_failed(error)
        output.attach(result)
        raise CommandFailure(result, as_json) from error
    raise typer.Exit(result.exit_code())


def request_local(
    command: str,
    local: LocalCall,
    operation: Callable[[float], Awaitable[Result]],
    *,
    deadline: float | None = None,
) -> Result:
    if deadline is None:
        deadline = time.monotonic() + LOCAL_REQUEST_SECONDS

    async def request() -> Result:
        try:
            try:
                result = await operation(deadline)
            except Fault as error:
                result = request_failure(command, error)
        finally:
            await close_preserving_result(
                local.close(deadline=deadline), lambda: result, sys.exception()
            )
        return result

    result = asyncio.run(request())
    result.command = command
    return result


def device_call(
    ctx: typer.Context,
    name: str,
    args: dict[str, Any] | None = None,
    *,
    render: Callable[[Result, Output], None] = render_summary,
) -> NoReturn:
    command = command_name(ctx)
    context = load_workspace_options(options(ctx))
    local = LocalCall(context.device, context.session)
    result = request_local(
        command,
        local,
        lambda deadline: local.call(name, args or {}, deadline=deadline),
    )
    result.data["context"] = call_context(context, local.binding)
    emit(result, as_json=context.as_json, render=render)


@app.command(
    cls=CliCommand,
    help="Register and confirm a device using its current six-digit pairing code.",
)
def pair(
    ctx: typer.Context,
    address: Annotated[str, typer.Argument(metavar="HOST:PORT")],
    code: Annotated[str, typer.Argument(metavar="CODE")],
    name: Annotated[str, typer.Option("--name", help="Alias for this local pairing.")],
) -> None:
    address = pairing_endpoint(address, code, name)
    context = options(ctx)
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "pair", {"endpoint": address, "code": code, "name": name}, deadline=deadline
        ),
    )
    emit(result, as_json=context.as_json, render=render_fields)


@app.command(
    cls=CliCommand,
    help="List local pairing records, selection and pending confirmations.",
)
def devices(ctx: typer.Context) -> None:
    context = load_workspace_options(options(ctx))
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "devices", {"device": context.device}, deadline=deadline
        ),
    )
    selection = result.data["context"] if result.result == "done" else {}
    result.data["context"] = device_context(
        context, selection.get("deviceId"), selection.get("deviceSource")
    )
    emit(result, as_json=context.as_json, render=render_devices)


@app.command(
    cls=CliCommand,
    help="Show saved defaults, update explicit device/session fields, or clear them.",
)
def use(
    ctx: typer.Context,
    clear: Annotated[
        bool, typer.Option("--clear", help="Remove this workspace's configuration.")
    ] = False,
) -> None:
    context = options(ctx)
    workspace.require_root(context.workspace_root)
    if clear:
        result = workspace.clear(context.workspace_root)
    else:
        saved = workspace.read(context.workspace_root)
        if "args" not in (context.device_source, context.session_source):
            result = completed(
                "use",
                {
                    **saved,
                    "path": str(workspace.config_path(context.workspace_root)),
                    "saved": False,
                },
            )
        else:
            if context.session_source == "args":
                if not context.session:
                    raise Fault(
                        "arguments",
                        "Workspace session must be a nonempty string; "
                        "for example, androidctl --session task use",
                    )
                saved["session"] = context.session
            if context.device_source == "args":
                local = LocalCall(context.device)
                deadline = time.monotonic() + LOCAL_REQUEST_SECONDS

                async def bind() -> None:
                    try:
                        binding = await local.bind(deadline)
                        saved["device"] = binding.device_id
                    finally:
                        await local.close(deadline=deadline)

                asyncio.run(bind())
            result = workspace.save(context.workspace_root, saved)
    emit(result, as_json=context.as_json, render=render_fields)


@app.command(
    cls=CliCommand,
    help="Inspect the selected device, worker, session and active resources.",
)
def status(ctx: typer.Context) -> None:
    device_call(ctx, "status", render=render_status)


@app.command(
    cls=CliCommand,
    help="List launchable apps, optionally filtering name/package by substring.",
)
def apps(
    ctx: typer.Context, query: Annotated[str | None, typer.Argument()] = None
) -> None:
    device_call(ctx, "apps", {"query": query or ""}, render=render_apps)


@app.command(
    cls=CliCommand,
    help="Extract the matching APK from this host package to a new file.",
)
def apk(
    ctx: typer.Context,
    out: Annotated[
        Path,
        typer.Option(
            "--out", readable=False, help="New file in an existing parent directory."
        ),
    ],
) -> None:
    out = out.absolute()
    try:
        is_directory = paths.is_dir(out)
    except OSError as error:
        raise Fault("arguments", f"{out}: {error}") from error
    if is_directory:
        raise Fault(
            "arguments",
            f"Output must be a file, not a directory: {out}; "
            "for example, --out ./agent.apk",
        )
    resource = files("androidctl.resources").joinpath(
        f"androidctl-agent-{VERSION}-release.apk"
    )
    if not resource.is_file():
        emit(
            rejected(
                "apk",
                Fault(
                    "apkUnavailable",
                    "This source installation has no bundled APK; install the release "
                    "package or obtain its matching release APK",
                ),
            ),
            as_json=options(ctx).as_json,
        )
    emit(
        extract_resource("apk", resource, out),
        as_json=options(ctx).as_json,
    )


@app.command(
    cls=CliCommand,
    name="help",
    help="Read a bundled Markdown topic, or list available topics. Works offline.",
)
def topic_help(
    ctx: typer.Context,
    topic: Annotated[str | None, typer.Argument(metavar="TOPIC")] = None,
) -> None:
    try:
        entries = skill_markdown()
        names = [entry.name.removesuffix(".md") for entry in entries]
        if topic is None:
            payload = ("\n".join(names) + "\n").encode("utf-8")
        else:
            entry = next(
                (entry for entry in entries if entry.name == topic + ".md"), None
            )
            if entry is None:
                emit(
                    rejected(
                        "help",
                        Fault(
                            "arguments",
                            f"Unknown help topic {topic!r}. "
                            f"Available topics: {', '.join(names)}; "
                            "list them with androidctl help",
                        ),
                    ),
                    as_json=options(ctx).as_json,
                )
            payload = entry.read_bytes()
    except OSError as error:
        emit(
            Result(command="help", result="failed", reason=str(error)),
            as_json=options(ctx).as_json,
        )
    output = Output()
    output.echo(payload, nl=False)
    result = completed("help")
    if output.errors:
        result.result = "failed"
    output.finish(result)
    raise typer.Exit(result.exit_code())


def skill_markdown() -> list[Traversable]:
    return sorted(
        (
            entry
            for entry in files("androidctl.agent_skill").iterdir()
            if entry.is_file() and entry.name.endswith(".md")
        ),
        key=lambda entry: entry.name,
    )


@app.command(
    cls=CliCommand,
    help="Extract this package's top-level skill Markdown files to a new directory.",
)
def skill(
    ctx: typer.Context,
    out: Annotated[
        Path,
        typer.Option(
            "--out",
            metavar="NEW_DIRECTORY",
            readable=False,
            help="New directory in an existing parent directory.",
        ),
    ],
) -> None:
    out = out.absolute()
    created = False
    try:
        out.mkdir()
        created = True
        exported = []
        for entry in skill_markdown():
            name = entry.name
            payload = entry.read_bytes()
            path = out / name
            with path.open("xb") as target:
                digest = write_resource(target, (payload,))
            exported.append(
                {
                    "name": name,
                    "path": str(path),
                    "sha256": digest,
                }
            )
        result = completed(
            "skill",
            {"path": str(out), "version": VERSION, "files": exported},
        )
    except OSError as error:
        result = resource_failure("skill", out, error, created)
    emit(result, as_json=options(ctx).as_json)


def extract_resource(command: str, resource: Traversable, out: Path) -> Result:
    out = out.absolute()
    created = False
    try:
        with resource.open("rb") as source, out.open("xb") as target:
            created = True
            digest = write_resource(target, iter(lambda: source.read(1024 * 1024), b""))
        return completed(
            command,
            {
                "path": str(out),
                "sha256": digest,
                "version": VERSION,
            },
        )
    except OSError as error:
        return resource_failure(command, out, error, created)


def write_resource(target: BufferedWriter, chunks: Iterable[bytes]) -> str:
    digest = hashlib.sha256()
    for chunk in chunks:
        target.write(chunk)
        digest.update(chunk)
    return digest.hexdigest()


def resource_failure(command: str, out: Path, error: OSError, created: bool) -> Result:
    return Result(
        command=command,
        result="failed" if created else "not sent",
        reason=f"{out}: {error}" + ("; partial output retained" if created else ""),
    )


@device_app.command(
    "select", cls=CliCommand, help="Save DEVICE as the user-wide default device."
)
def device_select(
    ctx: typer.Context, device: Annotated[str, typer.Argument(metavar="DEVICE")]
) -> None:
    context = options(ctx)
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "device.select", {"device": device}, deadline=deadline
        ),
    )
    emit(result, as_json=context.as_json, render=render_selection)


@device_app.command(
    "forget",
    cls=CliCommand,
    help="Remove one local pairing; does not revoke or stop device work.",
)
def device_forget(
    ctx: typer.Context, device: Annotated[str, typer.Argument(metavar="DEVICE")]
) -> None:
    context = options(ctx)
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "device.forget", {"device": device}, deadline=deadline
        ),
    )
    emit(result, as_json=context.as_json, render=render_forget)


@device_app.command(
    "address",
    cls=CliCommand,
    help="Update DEVICE's local pairing address without changing certificate trust.",
)
def device_address(
    ctx: typer.Context,
    device: Annotated[str, typer.Argument(metavar="DEVICE")],
    address: Annotated[str, typer.Argument(metavar="HOST:PORT")],
) -> None:
    address = device_endpoint(address)
    context = options(ctx)
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "device.address", {"device": device, "endpoint": address}, deadline=deadline
        ),
    )
    emit(result, as_json=context.as_json, render=render_summary)


@device_app.command(
    "trust",
    cls=CliCommand,
    help="Import a certificate obtained through a trusted path.",
)
def device_trust(
    ctx: typer.Context,
    device: Annotated[str, typer.Argument(metavar="DEVICE")],
    file: Annotated[Path, typer.Argument(readable=False)],
) -> None:
    file = file.absolute()
    try:
        if not paths.exists(file) or paths.is_dir(file):
            raise Fault(
                "arguments",
                f"Certificate must be an existing file: {file}; "
                "export the device certificate first, then use, for example, "
                "androidctl device trust phone ./certificate.pem",
            )
        pem = file.read_text(encoding="ascii")
    except (OSError, ValueError) as error:
        raise Fault("certificate", f"{file}: {error}") from error
    context = options(ctx)
    local = LocalCall()
    result = request_local(
        command_name(ctx),
        local,
        lambda deadline: local.request(
            "device.trust", {"device": device, "pem": pem}, deadline=deadline
        ),
    )
    emit(result, as_json=context.as_json, render=render_summary)


@session_app.command(
    "open",
    cls=CliCommand,
    help="Open a session: follow its existing display, or use main for a new session. "
    "Use --display to choose main or virtual. Reusing the same kind "
    "preserves its target, refs, images and idle configuration.",
)
def session_open(
    ctx: typer.Context,
    display: Annotated[
        Literal["main", "virtual"] | None,
        typer.Option(
            "--display", help="Use the main screen or an owned virtual work display."
        ),
    ] = None,
    replace: Annotated[
        bool,
        typer.Option(
            "--replace", help="Explicitly replace a current target of another kind."
        ),
    ] = False,
    idle: Annotated[
        int,
        typer.Option(
            "--idle",
            parser=parse_duration,
            callback=idle_duration,
            metavar="DURATION",
            show_default="30m",
            help="Idle lease: whole seconds, 1s–24h.",
        ),
    ] = 1800000,
    discard_tasks: DiscardTasks = False,
) -> None:
    if replace and display is None:
        raise Fault(
            "arguments",
            "--replace requires --display. Use session open --display main --replace "
            "or session open --display virtual --replace",
            argument="display",
        )
    device_call(
        ctx,
        "session.open",
        {
            **({"displayKind": display} if display is not None else {}),
            "replace": replace,
            "idleSeconds": idle,
            **task_disposition_args(discard_tasks),
        },
    )


@session_app.command(
    "close",
    cls=CliCommand,
    help="Close the caller's target and clear its refs and images. "
    "With no current session, retry pending UI cleanup. "
    "By default, moved and foreign tasks return to main's front before the virtual "
    "display is destroyed. Other tasks and unsaved UI can be destroyed.",
)
def session_close(
    ctx: typer.Context,
    discard_tasks: DiscardTasks = False,
) -> None:
    device_call(ctx, "session.close", task_disposition_args(discard_tasks))


@session_app.command(
    "takeover",
    cls=CliCommand,
    help="Take over a session of the same pairing on the chosen display "
    "when it has no foreground resources.",
)
def session_takeover(
    ctx: typer.Context,
    display: Annotated[
        Literal["main", "virtual"] | None,
        typer.Option(
            "--display", help="Use the main screen or a virtual work display."
        ),
    ] = None,
    discard_tasks: DiscardTasks = False,
) -> None:
    if display is None:
        raise Fault(
            "arguments",
            "session takeover requires --display. Use session takeover --display main "
            "or session takeover --display virtual",
            argument="display",
        )
    device_call(
        ctx,
        "session.takeover",
        {
            "displayKind": display,
            **task_disposition_args(discard_tasks),
        },
    )


def task_disposition_args(discard_tasks: bool) -> dict[str, Any]:
    return {"discardTasks": True} if discard_tasks else {}


@daemon_app.command(
    "status", cls=CliCommand, help="Inspect the local daemon without starting it."
)
def daemon_status(ctx: typer.Context) -> None:
    context = options(ctx)
    command = command_name(ctx)
    local = LocalCall()
    result = request_local(
        command,
        local,
        lambda deadline: local.request("daemon.status", deadline=deadline, start=False),
    )
    if result.error is not None and result.error.code == "daemonStopped":
        result = completed(command, reason="stopped")
    emit(result, as_json=context.as_json, render=render_fields)


@daemon_app.command(
    "stop",
    cls=CliCommand,
    help="Request shutdown and confirm the local daemon instance has stopped.",
)
def daemon_stop(ctx: typer.Context) -> None:
    context = options(ctx)
    command = command_name(ctx)
    deadline = time.monotonic() + LOCAL_REQUEST_SECONDS
    local = LocalCall()
    result = request_local(
        command,
        local,
        lambda deadline: local.request("daemon.stop", deadline=deadline, start=False),
        deadline=deadline,
    )
    if result.error is not None and result.error.code == "daemonStopped":
        result = completed(command, reason="already stopped")
    elif result.result == "done":
        result = asyncio.run(confirm_stop(result, deadline))
    emit(result, as_json=context.as_json, render=render_summary)


def error_json(args: list[str]) -> bool:
    command: Command | None = get_command(app)
    remaining = list(args)
    parent: Context | None = None
    name: str | None = None
    as_json = False
    with ExitStack() as contexts:
        while command is not None:
            probe = copy(command)
            probe.callback = None
            probe.add_help_option = False
            probe.params = [copy(parameter) for parameter in command.params]
            for parameter in probe.params:
                parameter.callback = None
                parameter.is_eager = False
                if "--json" in parameter.opts:
                    parameter.expose_value = True
            context = contexts.enter_context(
                probe.make_context(
                    name,
                    remaining,
                    parent=parent,
                    resilient_parsing=True,
                    ignore_unknown_options=True,
                    allow_extra_args=True,
                )
            )
            for parameter in probe.params:
                if "--json" in parameter.opts:
                    parameter_name = cast(str, parameter.name)
                    source = context.get_parameter_source(parameter_name)
                    if source is not None and source.name == "COMMANDLINE":
                        as_json = as_json or context.params.get(parameter_name) is True
            if not isinstance(probe, TyperGroup):
                break
            remaining = [*context._protected_args, *context.args]
            if not remaining:
                break
            name, command, remaining = probe.resolve_command(context, remaining)
            parent = context
    return as_json


def main() -> None:
    try:
        for stream in (sys.stdout, sys.stderr):
            reconfigure = getattr(stream, "reconfigure", None)
            if reconfigure is not None:
                reconfigure(encoding="utf-8")
        if not sys.stdout.isatty():
            app.rich_markup_mode = None
        code = app(standalone_mode=False, windows_expand_args=False)
    except CommandFailure as error:
        result = error.result
        as_json = error.as_json
    except typer.TyperException as error:
        message = " ".join(error.format_message().split()).removesuffix(".")
        context = getattr(error, "ctx", None)
        command = command_name(context)
        if (
            isinstance(error, UsageError)
            and error.message == "Missing command."
            and context is not None
            and isinstance(context.command, TyperGroup)
        ):
            message = "Missing command; choose " + ", ".join(
                context.command.list_commands(context)
            )
        elif (
            isinstance(error, NoSuchOption)
            and command == "notifications get"
            and error.option_name.startswith("-")
            and error.option_name[1:].isdigit()
        ):
            message += (
                "; put -- before a notification KEY beginning with '-': "
                "androidctl notifications get -- KEY"
            )
        elif isinstance(error, MissingParameter) and error.param is not None:
            if command == "fill" and error.param.name == "values":
                message += "; for example, androidctl fill e15 hello"
            elif (
                command == "scroll-until"
                and error.param.name == "max_steps"
                and context is not None
            ):
                message += "; for example, " + shlex.join(
                    [
                        "androidctl",
                        "scroll-until",
                        context.params["container_ref"],
                        context.params["direction"],
                        "--max-steps",
                        "10",
                        "--contains",
                        "Ready",
                    ]
                )
        help_command = "androidctl" + (" " + command if command != "arguments" else "")
        result = rejected(
            command,
            Fault(
                "arguments",
                message + f"; inspect accepted syntax with: {help_command} --help",
            ),
        )
        as_json = error_json(sys.argv[1:])
    except (Exception, KeyboardInterrupt) as error:
        result = Result(
            command="androidctl",
            result="UNKNOWN",
            reason="".join(format_exception_only(error)).strip(),
        )
        as_json = error_json(sys.argv[1:])
    else:
        if code != 130:
            sys.exit(code if isinstance(code, int) else 0)
        result = Result(
            command="androidctl",
            result="UNKNOWN",
            reason="Command interrupted; execution outcome is unknown",
        )
        as_json = error_json(sys.argv[1:])
    try:
        emit(
            result,
            as_json=as_json,
            render=render_fields
            if result.data.get("deliveryError")
            else render_summary,
        )
    except typer.Exit as stopped:
        sys.exit(stopped.exit_code)
