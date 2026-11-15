from __future__ import annotations

import json
import shlex
from pathlib import Path
from typing import Annotated, Any, NoReturn

import typer
from typer.core import TyperGroup

from . import activity_intents, input_keys
from .cli_options import (
    CliCommand,
    CommandFailure,
    command_name,
    options,
    parse_duration,
    swipe_duration,
    timeout_duration,
    wait_duration,
)
from .output import Output
from .protocol import Fault, rejected
from .ui_client import UiInvocation, View, execute, print_delivery


class UiCommand(CliCommand):
    def invoke_command(self, ctx: Any) -> NoReturn:
        if ctx.params.get("raw"):
            conflicts = [
                "--all" if name == "all_nodes" else "--" + name.replace("_", "-")
                for name in (
                    "all_nodes",
                    "depth",
                    "max_chars",
                    "interactive",
                    "boxes",
                    "context",
                )
                if (source := ctx.get_parameter_source(name)) is not None
                and source.name == "COMMANDLINE"
            ]
            if ctx.params.get("ref") is not None:
                conflicts.insert(0, "REF")
            if conflicts:
                raw_command = "androidctl snapshot"
                if ctx.params.get("cached") or ctx.params.get("ref") is not None:
                    raw_command += " --cached"
                raise Fault(
                    "arguments",
                    "--raw reads the whole observation and cannot combine with "
                    + ", ".join(conflicts)
                    + f"; use {raw_command} --raw, or omit --raw for a projected view",
                )
        invocation: UiInvocation = super().invoke_command(ctx)
        deliver_invocation(invocation, ctx)


def deliver_invocation(invocation: UiInvocation, ctx: Any) -> NoReturn:
    output = Output()
    execution = execute(invocation, options(ctx))
    print_delivery(
        execution,
        output=output,
        command=invocation.command,
        as_json=options(ctx).as_json,
        print_body=invocation.view.print_body,
    )
    raise typer.Exit(execution.result.exit_code())


class NotificationsGroup(TyperGroup):
    """Keep the original panel command as a pure, executable group default."""

    def validate_bare_options(self, ctx: Any, subcommand: bool) -> None:
        if not subcommand:
            return
        for parameter in self.params:
            if parameter.name is not None and parameter.name.startswith("_global_"):
                continue
            source = ctx.get_parameter_source(parameter.name)
            if source is not None and source.name == "COMMANDLINE":
                raise Fault(
                    "arguments",
                    f"{parameter.opts[0]} before a subcommand is a bare "
                    "notifications option; put subcommand options after its name, "
                    "for example: androidctl notifications list --timeout 5s",
                )

    def invoke(self, ctx: Any) -> Any:
        try:
            self.validate_bare_options(ctx, bool(ctx._protected_args or ctx.args))
            result = super().invoke(ctx)
            if isinstance(result, UiInvocation):
                deliver_invocation(result, ctx)
            return result
        except Fault as error:
            raise CommandFailure(
                rejected(command_name(ctx), error), options(ctx).as_json
            ) from error


DEFAULT_TIMEOUT_MS = 5000
DEFAULT_SETTLE_MS = 1500
SCROLL_DIRECTIONS = (
    "forward",
    "backward",
    "up",
    "down",
    "left",
    "right",
    "page-up",
    "page-down",
    "page-left",
    "page-right",
)

ROLES = (
    "button",
    "textbox",
    "checkbox",
    "radio",
    "switch",
    "list",
    "item",
    "scroll",
    "image",
    "text",
)
LOCATE_ACTIONS = (
    "click",
    "fill",
    "check",
    "uncheck",
    "focus",
    "long-click",
    "expand",
    "collapse",
    "dismiss",
    "ime",
    "scroll-forward",
    "scroll-backward",
    "scroll-up",
    "scroll-down",
    "scroll-left",
    "scroll-right",
    "scroll-page-up",
    "scroll-page-down",
    "scroll-page-left",
    "scroll-page-right",
)
Role = Annotated[
    str | None, typer.Option("--role", help="Exact role: " + ", ".join(ROLES))
]
Name = Annotated[str | None, typer.Option("--name", help="Exact accessible name.")]
Text = Annotated[str | None, typer.Option("--text", help="Exact node text.")]
Identifier = Annotated[
    str | None, typer.Option("--id", help="Full resource ID or :id/ suffix.")
]
Package = Annotated[str | None, typer.Option("--in", help="Task package.")]
Window = Annotated[int | None, typer.Option("--window", help="Task window ID.")]
Windows = Annotated[
    list[int] | None,
    typer.Option("--windows", help="Select a window ID; repeat for a collection."),
]
AllWindows = Annotated[
    bool, typer.Option("--all-windows", help="Read all current target-display windows.")
]
Timeout = Annotated[
    int,
    typer.Option(
        "--timeout",
        parser=parse_duration,
        callback=timeout_duration,
        metavar="DURATION",
        show_default="5s",
        help="Total request budget: 1ms–60s.",
    ),
]
Settle = Annotated[
    int,
    typer.Option(
        "--settle",
        parser=parse_duration,
        callback=wait_duration,
        metavar="DURATION",
        show_default="1500ms",
        help="Ordinary observation cap (0–60s) within --timeout.",
    ),
]
Screenshot = Annotated[
    bool,
    typer.Option("--screenshot", help="Attach an image within the remaining budget."),
]
ImageFormat = Annotated[
    str | None,
    typer.Option(
        "--image-format",
        metavar="FORMAT",
        help=(
            "jpeg (default): preview up to 1280 px; png: original size. "
            "Requires an image request."
        ),
    ),
]
Marks = Annotated[
    bool,
    typer.Option(
        "--marks",
        help="Label public REF targets with snapshot --screenshot --marks. "
        "Standalone screenshot has no node tree to label.",
    ),
]

ImageOut = Annotated[
    Path | None,
    typer.Option(
        "--image-out",
        readable=False,
        help=(
            "Write the image to a new file in an existing directory; "
            "implies --screenshot."
        ),
    ),
]
Print = Annotated[
    bool | None,
    typer.Option(
        "--print/--no-print",
        help="Print the received observation body in text mode; oversized bodies "
        "print a summary by default. Explicit --print prints the full body "
        "and is incompatible with --json.",
    ),
]
NoPrint = Annotated[
    bool,
    typer.Option("--no-print", help="Suppress the received observation body."),
]
Out = Annotated[
    Path | None,
    typer.Option(
        "--out",
        readable=False,
        help="Write the observation body to a new file in an existing directory.",
    ),
]
Depth = Annotated[
    int | None,
    typer.Option("--depth", min=0, help="Maximum projected depth; roots are depth 0."),
]
AllNodes = Annotated[
    bool,
    typer.Option(
        "--all",
        help="Include reported hidden and offscreen nodes.",
    ),
]
Boxes = Annotated[bool, typer.Option("--boxes", help="Include node bounds.")]
Interactive = Annotated[
    bool,
    typer.Option("--interactive", help="Keep action targets and their ancestor paths."),
]
MaxChars = Annotated[
    int | None,
    typer.Option(
        "--max-chars",
        min=1,
        help="Node-line character budget; metadata and omission records are retained.",
    ),
]
Context = Annotated[
    int,
    typer.Option(
        "--context",
        min=0,
        help="Previous/next sibling subtrees per match; ancestor paths are retained.",
    ),
]
Ref = Annotated[
    str | None,
    typer.Argument(help="Current node REF, such as e15; accepts one leading @."),
]


def scope(
    package: str | None,
    window: int | None,
    windows: list[int] | None = None,
    all_windows: bool = False,
) -> dict[str, Any]:
    if (
        sum((package is not None, window is not None, windows is not None, all_windows))
        > 1
    ):
        raise Fault(
            "arguments",
            "Use only one of --in, --window, --windows or --all-windows; "
            "for example, --window 1",
        )
    if windows is not None:
        if not windows or any(not -(2**31) <= value < 2**31 for value in windows):
            raise Fault(
                "arguments",
                "--windows requires platform integer IDs; "
                "for example, --windows 1 --windows 2",
            )
        return {"windows": sorted(set(windows))}
    if all_windows:
        return {"allWindows": True}
    if package is not None:
        return {"package": package}
    return {"window": window} if window is not None else {}


def selector(
    role: str | None, name: str | None, text: str | None, identifier: str | None
) -> dict[str, str]:
    if role is not None and role not in ROLES:
        raise Fault(
            "arguments",
            "Use --role " + "|".join(ROLES) + "; for example, --role button",
        )
    return {
        key: value
        for key, value in (
            ("role", role),
            ("name", name),
            ("text", text),
            ("id", identifier),
        )
        if value is not None
    }


def target(
    ref: str | None, fields: dict[str, str], selected: dict[str, Any]
) -> dict[str, Any]:
    if ref is not None and fields:
        raise Fault(
            "arguments",
            f"Use a ref or selector flags, not both; for example, {ref} or --name Save",
        )
    if ref is None and not fields:
        raise Fault(
            "arguments",
            "Provide a ref or at least one selector flag; "
            "for example, e15 or --name Save",
        )
    return (
        {"ref": ref, "scope": selected}
        if ref is not None
        else {"selector": fields, "scope": selected}
    )


def run_action(
    command: str,
    args: dict[str, Any],
    timeout: int,
    settle_ms: int,
    screenshot: bool,
    no_print: bool,
) -> UiInvocation:
    return UiInvocation(
        command,
        {**args, "timeoutMs": timeout, "settleMs": settle_ms, "screenshot": screenshot},
        View(print_body=False if no_print else None),
    )


def register(app: typer.Typer) -> None:
    clipboard = typer.Typer(help="Read or explicitly replace the device clipboard.")
    app.add_typer(clipboard, name="clipboard")

    @clipboard.command(
        "get", cls=UiCommand, help="Read clipboard structure without UI capture."
    )
    def clipboard_get(timeout: Timeout = DEFAULT_TIMEOUT_MS) -> UiInvocation:
        return UiInvocation("clipboard.get", {"timeoutMs": timeout}, View())

    @clipboard.command(
        "set",
        cls=UiCommand,
        help="Replace the clipboard with plain text and check readback.",
    )
    def clipboard_set(
        text: Annotated[str, typer.Argument(metavar="TEXT")],
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
    ) -> UiInvocation:
        return UiInvocation(
            "clipboard.set", {"value": text, "timeoutMs": timeout}, View()
        )

    @clipboard.command(
        "clear",
        cls=UiCommand,
        help="Request clipboard clearing and check the resulting state.",
    )
    def clipboard_clear(timeout: Timeout = DEFAULT_TIMEOUT_MS) -> UiInvocation:
        return UiInvocation("clipboard.clear", {"timeoutMs": timeout}, View())

    notifications = typer.Typer(
        cls=NotificationsGroup,
        invoke_without_command=True,
        no_args_is_help=False,
        help="Read current notification objects; without a subcommand, "
        "request panel expansion (panel state is not verified).",
    )
    app.add_typer(notifications, name="notifications")

    @notifications.callback()
    def notification_panel(
        ctx: typer.Context,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation | None:
        if ctx.invoked_subcommand is not None:
            return None
        return run_action(
            "notifications",
            {},
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @notifications.command(
        "list",
        cls=UiCommand,
        help="Read current user 0 and USER_ALL notification summaries "
        "without UI capture.",
    )
    def notification_list(timeout: Timeout = DEFAULT_TIMEOUT_MS) -> UiInvocation:
        return UiInvocation("notifications.list", {"timeoutMs": timeout}, View())

    @notifications.command(
        "get",
        cls=UiCommand,
        help="Read the current notification with this exact KEY, "
        "including its text, messages, people and action titles. "
        "For a KEY starting with -, use: "
        "androidctl notifications get -- '-1|com.example.app|1|null|10123'",
    )
    def notification_get(
        key: Annotated[str, typer.Argument(metavar="KEY")],
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
    ) -> UiInvocation:
        if not key:
            raise Fault(
                "arguments",
                "Notification KEY must not be empty; copy a key from "
                "androidctl notifications list, then use, for example: "
                "androidctl notifications get -- '0|com.example.app|1|null|10123'",
            )
        return UiInvocation(
            "notifications.get", {"key": key, "timeoutMs": timeout}, View()
        )

    @app.command(
        "snapshot",
        cls=UiCommand,
        help=(
            "Save the collected task screen to a file; "
            "--cached or REF reads the last observation "
            "without scope or image options. "
            "Resolve relative paths from the CLI working directory."
        ),
    )
    def snapshot(
        ref: Ref = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        all_nodes: AllNodes = False,
        boxes: Boxes = False,
        depth: Depth = None,
        interactive: Interactive = False,
        max_chars: MaxChars = None,
        raw: Annotated[
            bool,
            typer.Option(
                "--raw",
                help="Save the whole received observation as JSON; "
                "only --print prints it.",
            ),
        ] = False,
        cached: Annotated[
            bool,
            typer.Option("--cached", help="Read the last observation; no new scope."),
        ] = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        screenshot: Screenshot = False,
        image_format: ImageFormat = None,
        marks: Marks = False,
        image_out: ImageOut = None,
        out: Out = None,
        print_body: Print = None,
    ) -> UiInvocation:
        selected = scope(package, window, windows, all_windows)
        cached = cached or ref is not None
        if cached and selected:
            if package is not None:
                scope_args = ["--in", package]
            elif window is not None:
                scope_args = ["--window", str(window)]
            elif windows is not None:
                scope_args = [
                    part for value in windows for part in ("--windows", str(value))
                ]
            else:
                scope_args = ["--all-windows"]
            raise Fault(
                "arguments",
                "Take a scoped snapshot first, then render its cache: "
                + shlex.join(["androidctl", "snapshot", *scope_args])
                + "; then androidctl snapshot --cached",
            )
        if cached and (
            screenshot or image_out is not None or image_format is not None or marks
        ):
            raise Fault(
                "arguments",
                "Cached observations cannot request a new screenshot; "
                "use androidctl snapshot --screenshot",
            )
        return UiInvocation(
            "snapshot",
            {
                "cached": cached,
                "scope": selected,
                "timeoutMs": timeout,
                "screenshot": screenshot,
            },
            View(
                ref=ref,
                all_nodes=all_nodes,
                boxes=boxes,
                raw=raw,
                depth=depth,
                interactive=interactive,
                max_chars=max_chars,
                out=out,
                image_out=image_out,
                image_format=image_format,
                marks=marks,
                print_body=False if raw and print_body is None else print_body,
            ),
        )

    @app.command(
        "wait",
        cls=UiCommand,
        help="Wait read-only for one condition.",
    )
    def wait(
        contains: Annotated[
            str | None, typer.Option("--contains", help="Visible text substring.")
        ] = None,
        package_name: Annotated[
            str | None, typer.Option("--app", help="Active app package.")
        ] = None,
        gone: Annotated[
            bool,
            typer.Option(
                "--gone",
                help="No matches in a complete tree, or two explicit-window absences.",
            ),
        ] = False,
        screen_change: Annotated[
            bool,
            typer.Option(
                "--screen-change", help="Change from the current published observation."
            ),
        ] = False,
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        fields = selector(role, name, text, identifier)
        count = sum(
            (
                contains is not None,
                package_name is not None,
                gone,
                screen_change,
                bool(fields) and not gone,
            )
        )
        if gone and not fields:
            raise Fault(
                "arguments",
                "--gone requires at least one selector field; "
                "for example, androidctl wait --gone --name Loading",
            )
        if count > 1:
            raise Fault(
                "arguments",
                "Provide only one wait condition; "
                "inspect examples with androidctl wait --help",
            )
        if count != 1 or contains == "" or package_name == "":
            raise Fault(
                "arguments",
                "Provide one nonempty wait condition; "
                "for example, androidctl wait --contains Ready",
            )
        condition: dict[str, Any] = (
            {"text": contains}
            if contains is not None
            else {"app": package_name}
            if package_name is not None
            else {"gone": True, "selector": fields}
            if gone
            else {"screenChange": True}
            if screen_change
            else {"selector": fields}
        )

        return UiInvocation(
            "wait",
            {
                **condition,
                "scope": scope(package, window, windows, all_windows),
                "timeoutMs": timeout,
            },
            View(print_body=False if no_print else None),
        )

    @app.command(
        "find",
        cls=UiCommand,
        help="Search collected nodes, including offscreen text. "
        "Collect once in the same scope after an unsettled "
        "action or zero cached matches. Show up to 20 deepest matches and "
        "their ancestors; --all removes this limit.",
    )
    def find(
        query: str,
        context: Context = 0,
        all_nodes: AllNodes = False,
        boxes: Boxes = False,
        depth: Depth = None,
        interactive: Interactive = False,
        max_chars: MaxChars = None,
        raw: Annotated[
            bool,
            typer.Option(
                "--raw",
                help="Save the whole received observation as JSON; "
                "only --print prints it.",
            ),
        ] = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        out: Out = None,
        print_body: Print = None,
    ) -> UiInvocation:
        return UiInvocation(
            "find",
            {"cached": True, "timeoutMs": timeout},
            View(
                query=query,
                context=context,
                all_nodes=all_nodes,
                boxes=boxes,
                raw=raw,
                depth=depth,
                interactive=interactive,
                max_chars=max_chars,
                out=out,
                print_body=False if raw and print_body is None else print_body,
            ),
        )

    @app.command(
        "locate",
        cls=UiCommand,
        help="Wait for a unique, visible, enabled target supporting the action.",
    )
    def locate(
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        action: Annotated[
            str,
            typer.Option(
                "--action", help="Required action:\n\n\b\n" + "\n".join(LOCATE_ACTIONS)
            ),
        ] = "click",
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        all_nodes: AllNodes = False,
        boxes: Boxes = False,
        depth: Depth = None,
        interactive: Interactive = False,
        max_chars: MaxChars = None,
        print_body: Print = None,
    ) -> UiInvocation:
        if action not in LOCATE_ACTIONS:
            raise Fault(
                "arguments",
                "Use --action "
                + "|".join(LOCATE_ACTIONS)
                + "; for example, --action click",
            )
        args = target(
            None,
            selector(role, name, text, identifier),
            scope(package, window, windows, all_windows),
        )
        return UiInvocation(
            "locate",
            {**args, "action": action, "timeoutMs": timeout},
            View(
                all_nodes=all_nodes,
                boxes=boxes,
                depth=depth,
                interactive=interactive,
                max_chars=max_chars,
                print_body=print_body,
            ),
        )

    def add_action(command: str, help_text: str) -> None:
        @app.command(command, cls=UiCommand, help=help_text)
        def action(
            ref: Ref = None,
            role: Role = None,
            name: Name = None,
            text: Text = None,
            identifier: Identifier = None,
            package: Package = None,
            window: Window = None,
            windows: Windows = None,
            all_windows: AllWindows = False,
            timeout: Timeout = DEFAULT_TIMEOUT_MS,
            settle_ms: Settle = DEFAULT_SETTLE_MS,
            screenshot: Screenshot = False,
            no_print: NoPrint = False,
        ) -> UiInvocation:
            args = target(
                ref,
                selector(role, name, text, identifier),
                scope(package, window, windows, all_windows),
            )
            return run_action(
                command,
                args,
                timeout,
                settle_ms,
                screenshot,
                no_print,
            )

    @app.command(
        "action",
        cls=UiCommand,
        help=(
            "Invoke one currently advertised no-argument action by exact ID, "
            "name or label."
        ),
    )
    def advertised_action(
        ref: Ref = None,
        action_id: Annotated[
            int | None, typer.Option("--action-id", min=-(2**31), max=2**31 - 1)
        ] = None,
        action_name: Annotated[
            str | None,
            typer.Option(
                "--action-name", help="Exact current tool action name; must be unique."
            ),
        ] = None,
        action_label: Annotated[
            str | None,
            typer.Option(
                "--action-label", help="Exact complete current label; must be unique."
            ),
        ] = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        args: dict[str, Any] = {
            "ref": ref,
            "scope": scope(package, window, windows, all_windows),
        }
        if action_id is not None:
            args["actionId"] = action_id
        if action_name is not None:
            args["actionName"] = action_name
        if action_label is not None:
            args["actionLabel"] = action_label
        return run_action(
            "action",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "range",
        cls=UiCommand,
        context_settings={"ignore_unknown_options": True},
        help="Set a current advertised range value once and verify the original node.",
    )
    def range_value(
        ref: Annotated[str, typer.Argument(metavar="REF")],
        value: Annotated[float, typer.Argument(metavar="VALUE")],
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        return run_action(
            "range",
            {
                "ref": ref,
                "value": value,
                "scope": scope(package, window, windows, all_windows),
            },
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "select",
        cls=UiCommand,
        help="Select a UTF-16 interval in the original AX node text; may focus it.",
    )
    def select_text(
        ref: Annotated[str, typer.Argument(metavar="REF")],
        start: Annotated[int, typer.Argument(min=0, max=2**31 - 1)],
        end: Annotated[int, typer.Argument(min=0, max=2**31 - 1)],
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        return run_action(
            "select",
            {
                "ref": ref,
                "start": start,
                "end": end,
                "scope": scope(package, window, windows, all_windows),
            },
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "reveal",
        cls=UiCommand,
        help="Request SHOW_ON_SCREEN once on the original REF; never click or touch.",
    )
    def reveal(
        ref: Ref = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        args = {"ref": ref, "scope": scope(package, window, windows, all_windows)}
        return run_action(
            "reveal",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "click",
        cls=UiCommand,
        help="Request the default action, or explicitly touch a fresh REF center.",
    )
    def click(
        ref: Ref = None,
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        touch: Annotated[
            bool,
            typer.Option(
                "--touch",
                help="Touch the fresh REF center; no image or CLICK action required.",
            ),
        ] = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        args = target(
            ref,
            selector(role, name, text, identifier),
            scope(package, window, windows, all_windows),
        )
        if touch:
            args["touch"] = True
        return run_action(
            "click",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    add_action(
        "check",
        "Check a checkable target and verify its exposed state. "
        "Verification can continue beyond --settle within the request budget.",
    )
    add_action(
        "uncheck",
        "Uncheck a checkable target and verify its exposed state. "
        "Verification can continue beyond --settle within the request budget.",
    )
    add_action("focus", "Request focus on the target once.")
    add_action("long-click", "Request the target's long-click action once.")
    add_action("expand", "Request the target's exposed expand action once.")
    add_action("collapse", "Request the target's exposed collapse action once.")
    add_action("dismiss", "Request the target's exposed dismiss action once.")
    add_action("ime", "Request the focused target's exposed IME action once.")

    @app.command(
        "key",
        cls=UiCommand,
        help=(
            "Send one editing key or ctrl/alt/shift chord, "
            "e.g. enter or ctrl+a; "
            "a REF must already be focused "
            "in the input-focus window. App results are not verified."
        ),
    )
    def key(
        name: Annotated[str, typer.Argument(metavar="KEY")],
        ref: Ref = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        input_keys.validate_chord(name)
        args: dict[str, Any] = {
            "key": name,
            "scope": scope(package, window, windows, all_windows),
        }
        if ref is None and args["scope"]:
            raise Fault(
                "arguments",
                "A scoped key requires a REF; use androidctl key enter e15 "
                "--window 1, or omit scope: androidctl key enter",
            )
        if ref is not None:
            args["ref"] = ref
        return run_action(
            "key",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "type",
        cls=UiCommand,
        help="Insert text through keys.",
    )
    def type_text(
        values: Annotated[list[str], typer.Argument(metavar="[REF] TEXT")],
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        if len(values) not in (1, 2):
            raise Fault(
                "arguments",
                "Use type [REF] TEXT; for example, "
                "androidctl type hello or "
                "androidctl type e15 hello",
            )
        args: dict[str, Any] = {
            "value": values[-1],
            "scope": scope(package, window, windows, all_windows),
        }
        if len(values) == 2:
            args["ref"] = values[0]
        input_keys.validate("type", args)
        return run_action(
            "type",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    def add_global(command: str, help_text: str) -> None:
        @app.command(command, cls=UiCommand, help=help_text)
        def global_action(
            timeout: Timeout = DEFAULT_TIMEOUT_MS,
            settle_ms: Settle = DEFAULT_SETTLE_MS,
            screenshot: Screenshot = False,
            no_print: NoPrint = False,
        ) -> UiInvocation:
            return run_action(
                command,
                {},
                timeout,
                settle_ms,
                screenshot,
                no_print,
            )

    for command in ("back", "home", "recents"):
        add_global(command, f"Request {command} once; app results are not verified.")

    @app.command(
        "wake",
        cls=UiCommand,
        help="Wake the device without opening a session. "
        "Also available during a virtual session. "
        "Does not unlock or keep the screen on.",
    )
    def wake(timeout: Timeout = DEFAULT_TIMEOUT_MS) -> UiInvocation:
        return UiInvocation("wake", {"timeoutMs": timeout}, View())

    @app.command(
        "open", cls=UiCommand, help="Launch a package, URL or typed activity intent."
    )
    def open_app(
        launcher_package: Annotated[
            str | None, typer.Argument(metavar="PACKAGE")
        ] = None,
        url: Annotated[
            str | None,
            typer.Option("--url", help="Open this URL instead of a package argument."),
        ] = None,
        action: Annotated[
            str | None,
            typer.Option(
                "--action", help="Intent action, such as android.intent.action.VIEW."
            ),
        ] = None,
        data: Annotated[
            str | None, typer.Option("--data", help="Intent data URI.")
        ] = None,
        mime_type: Annotated[
            str | None,
            typer.Option(
                "--mime-type", help="MIME type used for resolution and launch."
            ),
        ] = None,
        categories: Annotated[
            list[str] | None,
            typer.Option("--category", help="Intent category; may be repeated."),
        ] = None,
        component: Annotated[
            str | None,
            typer.Option(
                "--component",
                metavar="PACKAGE/ACTIVITY",
                help="Explicit activity component.",
            ),
        ] = None,
        package: Annotated[
            str | None,
            typer.Option(
                "--package",
                help="Open this package, or restrict other intent fields to it.",
            ),
        ] = None,
        move_existing: Annotated[
            bool,
            typer.Option(
                "--move-existing",
                help="Allow existing tasks on other displays to move to this session.",
            ),
        ] = False,
        grant_read_uri_permission: Annotated[
            bool,
            typer.Option(
                "--grant-read-uri-permission",
                help="Explicitly request temporary read access to the data URI.",
            ),
        ] = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        intent: dict[str, Any] = {
            key: value
            for key, value in {
                "action": action,
                "data": data,
                "mimeType": mime_type,
                "categories": categories,
                "component": component,
                "package": package,
                "grantReadUriPermission": True if grant_read_uri_permission else None,
            }.items()
            if value is not None
        }
        args: dict[str, Any] = {}
        if move_existing:
            args["moveExisting"] = True
        if launcher_package is None and url is None and intent.keys() == {"package"}:
            launcher_package = intent.pop("package")
        if launcher_package is not None:
            args["package"] = launcher_package
        if url is not None:
            args["url"] = url
        if intent:
            args["intent"] = intent
        activity_intents.validate(args)
        return run_action(
            "open",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "fill",
        cls=UiCommand,
        help="Set text once; verify exposed text or report a password write receipt.",
    )
    def fill(
        values: Annotated[list[str], typer.Argument(metavar="[REF] TEXT")],
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
        submit: Annotated[
            bool,
            typer.Option(
                "--submit",
                help="Submit once after text verification or a positive password "
                "write receipt.",
            ),
        ] = False,
    ) -> UiInvocation:
        fields = selector(role, name, text, identifier)
        if len(values) != (1 if fields else 2):
            example = "androidctl fill e15 hello"
            if not fields and len(values) == 1:
                example = shlex.join(["androidctl", "fill", values[0], "hello"])
            raise Fault(
                "arguments",
                "Use fill REF TEXT or fill TEXT with selector flags; "
                f"for example, {example} or "
                "androidctl fill hello --role textbox",
            )
        args = target(
            None if fields else values[0],
            fields,
            scope(package, window, windows, all_windows),
        )
        return run_action(
            "fill",
            {**args, "value": values[-1], "submit": submit},
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "scroll",
        cls=UiCommand,
        help="Scroll a REF or selector once: " + "/".join(SCROLL_DIRECTIONS) + ".",
    )
    def scroll(
        values: Annotated[
            list[str] | None, typer.Argument(metavar="[REF] [DIRECTION]")
        ] = None,
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        fields = selector(role, name, text, identifier)
        parts = list(values or [])
        if not fields and parts and parts[0] in SCROLL_DIRECTIONS:
            raise Fault(
                "arguments",
                "Provide a scroll ref or selector before the direction: "
                "androidctl scroll e15 down",
            )
        ref = parts.pop(0) if not fields and parts else None
        if len(parts) > 1:
            raise Fault(
                "arguments",
                f"Use androidctl scroll {ref or 'e15'} down or "
                "androidctl scroll down --role scroll",
            )
        direction = parts[0] if parts else "forward"
        if direction not in SCROLL_DIRECTIONS:
            choices = "|".join(SCROLL_DIRECTIONS)
            raise Fault(
                "arguments",
                f"Direction must be {choices}; "
                f"use androidctl scroll {ref or 'e15'} down",
            )
        args = target(ref, fields, scope(package, window, windows, all_windows))
        return run_action(
            "scroll",
            {**args, "direction": direction},
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "scroll-until",
        cls=UiCommand,
        help="Observe reliable visible text or exact selector matches strictly "
        "inside the original container using bounded scrolls; matches need not "
        "be unique or actionable, and are never clicked.",
    )
    def scroll_until(
        container_ref: Annotated[str, typer.Argument(metavar="CONTAINER_REF")],
        direction: Annotated[str, typer.Argument(metavar="DIRECTION")],
        max_steps: Annotated[
            int,
            typer.Option(
                "--max-steps",
                min=1,
                max=2**31 - 1,
                help="Maximum platform scroll attempts; required.",
            ),
        ],
        contains: Annotated[
            str | None,
            typer.Option(
                "--contains",
                help="Complete on any reliable visible text substring match, including "
                "in partial samples, as in wait --contains; "
                "use without selector flags.",
            ),
        ] = None,
        role: Role = None,
        name: Name = None,
        text: Text = None,
        identifier: Identifier = None,
        package: Package = None,
        window: Window = None,
        windows: Windows = None,
        all_windows: AllWindows = False,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        fields = selector(role, name, text, identifier)
        if not container_ref or (not fields and contains is None):
            raise Fault(
                "arguments",
                "Provide a container REF and --contains or selector flags: "
                f"androidctl scroll-until {container_ref or 'e15'} down "
                "--max-steps 10 --contains Settings",
            )
        if contains == "" or (contains is not None and fields):
            raise Fault(
                "arguments",
                "Use a nonempty --contains without selector flags: "
                f"androidctl scroll-until {container_ref} down "
                "--max-steps 10 --contains Settings",
            )
        if direction not in SCROLL_DIRECTIONS:
            choices = "|".join(SCROLL_DIRECTIONS)
            raise Fault(
                "arguments",
                f"Direction must be {choices}; "
                f"use androidctl scroll-until {container_ref} down "
                "--max-steps 10 --contains Settings",
            )
        condition: dict[str, Any] = (
            {"contains": contains} if contains is not None else {"selector": fields}
        )
        return run_action(
            "scroll-until",
            {
                "ref": container_ref,
                "direction": direction,
                "maxSteps": max_steps,
                **condition,
                "scope": scope(package, window, windows, all_windows),
            },
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "screenshot",
        cls=UiCommand,
        help=(
            "Capture a JPEG preview (or original PNG) and the window directory, "
            "or freshly capture one native PNG region without collecting nodes."
        ),
    )
    def screenshot(
        ref: Ref = None,
        region: Annotated[
            tuple[int, int, int, int] | None,
            typer.Option(
                "--region",
                metavar="LEFT TOP RIGHT BOTTOM",
                help="Half-open boundaries in complete delivered-image pixels.",
            ),
        ] = None,
        image: Annotated[
            str | None,
            typer.Option(
                "--image",
                help="Require this complete coordinate image ID for a region.",
            ),
        ] = None,
        timeout: Annotated[
            int,
            typer.Option(
                "--timeout",
                parser=parse_duration,
                callback=timeout_duration,
                metavar="DURATION",
                show_default="15s",
                help="Total request budget: 1ms–60s.",
            ),
        ] = 15000,
        image_format: ImageFormat = None,
        marks: Marks = False,
        image_out: Annotated[
            Path | None,
            typer.Option(
                "--image-out",
                readable=False,
                help="Write the image to a new file in an existing directory.",
            ),
        ] = None,
        print_body: Print = None,
    ) -> UiInvocation:
        args: dict[str, Any] = {"timeoutMs": timeout}
        if ref is not None:
            args["ref"] = ref
        if region is not None:
            args["region"] = list(region)
        if image is not None:
            args["image"] = image
        return UiInvocation(
            "screenshot",
            args,
            View(
                image_out=image_out,
                image_format=image_format,
                marks=marks,
                print_body=print_body,
            ),
        )

    @app.command(
        "timeline",
        cls=UiCommand,
        help="Send one or two pointer tracks in delivered image pixels.",
    )
    def timeline(
        pointers: Annotated[
            str,
            typer.Argument(
                metavar="POINTERS_JSON",
                help="Array of tracks containing [timeMs,x,y] keyframes.",
            ),
        ],
        image: Annotated[
            str | None, typer.Option("--image", help="Require the current image ID.")
        ] = None,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        try:
            tracks = json.loads(pointers)
        except ValueError as error:
            raise Fault(
                "arguments",
                "Pointers must be valid JSON; for example, "
                "androidctl timeline '[[[0,10,10],[100,20,20]]]'",
            ) from error
        args: dict[str, Any] = {"pointers": tracks}
        if image is not None:
            args["image"] = image
        return run_action(
            "timeline",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "drag",
        cls=UiCommand,
        help="Hold at a point, then move in the same pointer stream.",
    )
    def drag(
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        hold: Annotated[
            int,
            typer.Option(
                "--hold",
                parser=parse_duration,
                callback=timeout_duration,
                show_default="700ms",
            ),
        ] = 700,
        duration: Annotated[
            int,
            typer.Option(
                "--duration",
                parser=parse_duration,
                callback=timeout_duration,
                show_default="400ms",
            ),
        ] = 400,
        image: Annotated[
            str | None, typer.Option("--image", help="Require the current image ID.")
        ] = None,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        tracks = [[[0, x1, y1], [hold, x1, y1], [hold + duration, x2, y2]]]
        args: dict[str, Any] = {"pointers": tracks}
        if image is not None:
            args["image"] = image
        return run_action(
            "drag",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "pinch", cls=UiCommand, help="Move two pointers between delivered-image points."
    )
    def pinch(
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        to_x1: int,
        to_y1: int,
        to_x2: int,
        to_y2: int,
        duration: Annotated[
            int,
            typer.Option(
                "--duration",
                parser=parse_duration,
                callback=timeout_duration,
                show_default="400ms",
            ),
        ] = 400,
        image: Annotated[
            str | None, typer.Option("--image", help="Require the current image ID.")
        ] = None,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        tracks = [
            [[0, x1, y1], [duration, to_x1, to_y1]],
            [[0, x2, y2], [duration, to_x2, to_y2]],
        ]
        args: dict[str, Any] = {"pointers": tracks}
        if image is not None:
            args["image"] = image
        return run_action(
            "pinch",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "tap",
        cls=UiCommand,
        help="Tap in delivered pixels of the session's latest qualified screenshot.",
    )
    def tap(
        x: int,
        y: int,
        image: Annotated[
            str | None,
            typer.Option(
                "--image", help="Require this ID to match the session's latest image."
            ),
        ] = None,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        args: dict[str, Any] = {"point": [x, y]}
        if image is not None:
            args["image"] = image
        return run_action(
            "tap",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )

    @app.command(
        "swipe",
        cls=UiCommand,
        help="Swipe in delivered pixels of the session's latest qualified screenshot.",
    )
    def swipe(
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        image: Annotated[
            str | None,
            typer.Option(
                "--image", help="Require this ID to match the session's latest image."
            ),
        ] = None,
        duration: Annotated[
            int,
            typer.Option(
                "--duration",
                parser=parse_duration,
                callback=swipe_duration,
                metavar="DURATION",
                show_default="400ms",
                help="Swipe duration: 50ms–5s.",
            ),
        ] = 400,
        timeout: Timeout = DEFAULT_TIMEOUT_MS,
        settle_ms: Settle = DEFAULT_SETTLE_MS,
        screenshot: Screenshot = False,
        no_print: NoPrint = False,
    ) -> UiInvocation:
        args: dict[str, Any] = {
            "from": [x1, y1],
            "to": [x2, y2],
            "durationMs": duration,
        }
        if image is not None:
            args["image"] = image
        return run_action(
            "swipe",
            args,
            timeout,
            settle_ms,
            screenshot,
            no_print,
        )
