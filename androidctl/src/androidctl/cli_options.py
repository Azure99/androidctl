import re
from collections.abc import Iterator
from contextlib import contextmanager
from copy import copy
from dataclasses import dataclass, field, replace
from pathlib import Path
from typing import Any, cast

import typer
from typer._click.core import Context, augment_usage_errors
from typer.core import TyperCommand, TyperGroup, TyperOption

from . import workspace
from .local_call import BoundDevice
from .protocol import MAX_RUN_MS, Fault, Result, rejected


@dataclass(frozen=True)
class CliOptions:
    device: str | None
    session: str
    as_json: bool
    workspace_root: Path = field(default_factory=Path.cwd)
    device_source: str = "default"
    session_source: str = "default"


def device_context(
    context: CliOptions, device_id: str | None, source: str | None
) -> dict[str, Any]:
    facts: dict[str, Any] = {
        "workspaceRoot": str(context.workspace_root),
        "deviceSource": (
            context.device_source
            if context.device_source != "default"
            else source or "default"
        ),
    }
    if device_id is not None:
        facts["deviceId"] = device_id
    return facts


def call_context(context: CliOptions, binding: BoundDevice | None) -> dict[str, Any]:
    return {
        **device_context(
            context,
            binding.device_id if binding is not None else None,
            binding.source if binding is not None else None,
        ),
        "session": context.session,
        "sessionSource": context.session_source,
    }


def options(ctx: Context) -> CliOptions:
    return cast(CliOptions, ctx.obj)


def load_workspace_options(context: CliOptions) -> CliOptions:
    root = context.workspace_root
    workspace.require_root(root)
    saved = workspace.read(root)
    if context.device_source == "default" and "device" in saved:
        context = replace(context, device=saved["device"], device_source="config")
    if context.session_source == "default" and "session" in saved:
        context = replace(context, session=saved["session"], session_source="config")
    return context


def merge_global_option(ctx: Context, parameter: Any, value: Any) -> Any:
    source = ctx.get_parameter_source(parameter.name)
    if source is not None and source.name == "COMMANDLINE":
        name = parameter.name.removeprefix("_global_")
        updates = {name: Path(value).absolute() if name == "workspace_root" else value}
        if name in ("device", "session"):
            updates[name + "_source"] = "args"
        ctx.obj = replace(options(ctx), **updates)
    return value


class CliContext(Context):
    """Keep the actual context on syntax errors raised before parameter handling."""

    @contextmanager
    def scope(self, cleanup: bool = True) -> Iterator[Context]:
        with super().scope(cleanup=cleanup), augment_usage_errors(self):
            yield self


class GlobalOptionsGroup(TyperGroup):
    """Share the root's four configuration options with its actual command tree."""

    context_class = CliContext

    def __init__(self, **kwargs: Any) -> None:
        super().__init__(**kwargs)
        parameters = [
            parameter
            for parameter in self.params
            if parameter.name in ("device", "session", "workspace_root", "as_json")
        ]

        def share(command: Any) -> None:
            command.context_class = CliContext
            command.epilog = "Global options: androidctl --help"
            for parameter in parameters:
                shared = cast(TyperOption, copy(parameter))
                shared.name = f"_global_{parameter.name}"
                shared.expose_value = False
                shared.hidden = True
                shared.callback = merge_global_option
                command.params.append(shared)
            if isinstance(command, TyperGroup):
                for child in command.commands.values():
                    share(child)

        for command in self.commands.values():
            share(command)


def command_name(ctx: Any) -> str:
    names = []
    while ctx is not None and ctx.parent is not None:
        if ctx.info_name:
            names.append(ctx.info_name)
        ctx = ctx.parent
    return " ".join(reversed(names)) or "arguments"


class CommandFailure(Exception):
    def __init__(self, result: Result, as_json: bool):
        super().__init__(result.reason)
        self.result = result
        self.as_json = as_json


class CliCommand(TyperCommand):
    def invoke(self, ctx: Any) -> Any:
        try:
            return self.invoke_command(ctx)
        except Fault as error:
            result = rejected(command_name(ctx), error)
            raise CommandFailure(result, options(ctx).as_json) from error

    def invoke_command(self, ctx: Any) -> Any:
        return super().invoke(ctx)


def parse_duration(value: str | int) -> int:
    """Parse CLI durations; integer values are framework-provided defaults."""
    if isinstance(value, int):
        return value
    if value == "0":
        return 0
    match = re.fullmatch(r"([0-9]+)(ms|s|m|h)", value)
    if match is None:
        raise typer.BadParameter(
            "Use an integer with ms, s, m or h; add a unit, for example 1s. "
            "Only 0 may omit the unit"
        )
    return int(match[1]) * {"ms": 1, "s": 1000, "m": 60000, "h": 3600000}[match[2]]


def timeout_duration(value: int) -> int:
    if not 1 <= value <= 60000:
        raise typer.BadParameter(
            "Duration must be between 1ms and 60s; for example, 5s"
        )
    return value


def wait_duration(value: int | None) -> int | None:
    if value is not None and not 0 <= value <= 60000:
        raise typer.BadParameter("Duration must be between 0 and 60s; for example, 1s")
    return value


def swipe_duration(value: int) -> int:
    if not 50 <= value <= 5000:
        raise typer.BadParameter(
            "Duration must be between 50ms and 5s; for example, 400ms"
        )
    return value


def run_duration(value: int | None) -> int | None:
    if value is not None and not 1 <= value <= MAX_RUN_MS:
        raise typer.BadParameter(
            "Duration must be between 1ms and 10m; for example, 10s"
        )
    return value


def idle_duration(value: int) -> int:
    if value % 1000 or not 1000 <= value <= 86400000:
        raise typer.BadParameter(
            "Idle duration must be whole seconds between 1s and 24h; for example, 30m"
        )
    return value // 1000
