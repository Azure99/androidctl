from __future__ import annotations

import asyncio
import hashlib
import json
import math
import re
import shlex
import struct
import sys
import time
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Any, NamedTuple

from . import (
    activity_intents,
    history,
    input_keys,
    pointer_plan,
    ui_output,
    ui_view,
)
from .cli_options import (
    CliOptions,
    CommandFailure,
    call_context,
    load_workspace_options,
)
from .local_call import LocalCall, close_preserving_result
from .output import Output, omit_inline_data
from .protocol import (
    IMAGE_BYTES,
    READ_ONLY_COMMANDS,
    TREE_BYTES,
    UI_CHUNK_BYTES,
    Fault,
    Result,
    decode_chunk,
    request_failure,
)
from .user_files import create, require_new_file

DEFAULT_BODY_BYTES = 65_536


def requested_action(command: str, args: dict[str, Any]) -> dict[str, Any]:
    target = None
    if "ref" in args:
        target = {"ref": args["ref"]}
    elif "selector" in args:
        target = {"selector": dict(args["selector"])}
    requested: dict[str, Any] = {
        "target": target,
        "action": f"scroll-{args['direction']}" if command == "scroll" else command,
    }
    if command == "select":
        requested.update(start=args["start"], end=args["end"], unit="utf16")
    if command == "clipboard.set":
        requested["textLength"] = len(args["value"].encode("utf-16-le")) // 2
        requested["unit"] = "utf16"
    if command == "range":
        requested["value"] = args["value"]
    if command == "key":
        requested["key"] = args["key"]
    if command == "type":
        requested["textLength"] = len(args["value"].encode("utf-16-le")) // 2
    if command == "open":
        requested["intent"] = activity_intents.request_facts(args)
    if command == "action":
        requested.update(
            {
                field: args[field]
                for field in ("actionId", "actionLabel", "actionName")
                if field in args
            }
        )
    if args.get("touch"):
        requested["action"] = "touch"
    if command == "fill" and args.get("submit"):
        requested["submit"] = True
    if command == "scroll-until":
        requested.update(
            direction=args["direction"],
            maxSteps=args["maxSteps"],
        )
    return requested


@dataclass(frozen=True)
class View:
    all_nodes: bool = False
    boxes: bool = False
    raw: bool = False
    depth: int | None = None
    interactive: bool = False
    context: int = 0
    max_chars: int | None = None
    ref: str | None = None
    query: str | None = None
    marks: bool = False
    image_format: str | None = None
    image_out: Path | None = None
    out: Path | None = None
    print_body: bool | None = None


@dataclass(frozen=True)
class UiInvocation:
    command: str
    args: dict[str, Any]
    view: View


@dataclass(frozen=True)
class DeliveryPaths:
    snapshot: Path | None = None
    image: Path | None = None


@dataclass(frozen=True)
class PreparedUi:
    paths: DeliveryPaths
    wire_args: dict[str, Any]
    invocation: dict[str, Any]


@dataclass(frozen=True)
class RenderedObservation:
    body: str | None
    facts: dict[str, Any]
    summary: str | None = None


@dataclass(frozen=True)
class UiExecution:
    result: Result
    body: str | None
    observed: bool
    summary: str | None = None


class CaptureMetadata(NamedTuple):
    size: int
    sha256: str
    encoding: str
    decoded_size: int
    decoded_sha256: str


class UiClient:
    def __init__(self, context: CliOptions, deadline: float):
        self.deadline = deadline
        self.context = context
        self.local = LocalCall(context.device, context.session)

    async def call(self, command: str, args: dict[str, Any]) -> Result:
        return await self.local.call(command, args, deadline=self.deadline)

    async def request(self, command: str, args: dict[str, Any]) -> Result:
        requested = (
            requested_action(command, args)
            if command not in READ_ONLY_COMMANDS
            else None
        )
        try:
            wire_args = {**args, "find": True} if command == "find" else args
            result = await self.call(
                "snapshot" if command == "find" else command, wire_args
            )
        except Fault as error:
            result = request_failure(command, error)
        if requested is not None:
            result.data["requested"] = requested
        result.command = command
        if self.local.connect_ms is not None:
            result.data["localConnectMs"] = self.local.connect_ms
        result.data["context"] = call_context(self.context, self.local.binding)
        if (change := ui_output.change_state(result.data)) is not None:
            result.data["change"] = change
        return result

    async def execute(
        self, command: str, args: dict[str, Any]
    ) -> tuple[Result, dict[str, Any] | None, bytes | None]:
        result = await self.request(command, args)
        try:
            observation, image_bytes = await self.attachments(result, command, args)
        except (Exception, KeyboardInterrupt, asyncio.CancelledError) as error:
            result.delivery_failed(error)
            return result, None, None
        return result, observation, image_bytes

    async def attachments(
        self, result: Result, command: str, args: dict[str, Any]
    ) -> tuple[dict[str, Any] | None, bytes | None]:
        wants_image = command == "screenshot" or args.get("screenshot", False)
        wants_body = observation_body_needed(command, result)
        if not wants_body and not wants_image:
            return None, None
        observation, image_bytes = None, None
        capture = result.data.get("capture")
        if capture is not None:
            started = time.monotonic()
            states = result.data.get("artifacts", {})
            observation = {
                "windows": None,
                "tree": None,
                "image": None,
                "artifacts": states,
            }
            order = (
                (
                    ("image",)
                    if screenshot_region(command, args)
                    else ("image", "windows")
                )
                if command == "screenshot"
                else (
                    *(("tree", "windows") if wants_body else ()),
                    *(("image",) if wants_image else ()),
                )
            )
            errors = {
                "tree": "snapshotError",
                "windows": "windowsError",
                "image": "imageError",
            }
            for kind in order:
                if states.get(kind, {}).get("state") in {
                    "not requested",
                    "notApplicable",
                }:
                    continue
                try:
                    if time.monotonic() >= self.deadline:
                        raise Fault(
                            "timeout",
                            "Request budget exhausted before artifact delivery",
                        )
                    body, meta = await self.blob(capture, kind)
                    if kind == "image":
                        history.image_suffix(meta.get("mimeType"))
                        image_bytes = body
                        observation["image"] = meta
                        result.data["image"] = meta
                    else:
                        value = json.loads(body)
                        if not isinstance(value, dict):
                            raise Fault(
                                "captureMismatch",
                                "Observation artifact must be a JSON object",
                            )
                        observation[kind] = value
                except (Fault, OSError, ValueError, KeyError, TypeError) as error:
                    result.data[errors[kind]] = str(error)
                    states.setdefault(kind, {}).update(deliveryError=str(error))
                    if isinstance(error, Fault):
                        result.record_attachment_rejection(error.problem)
                        if result.session_released:
                            break
            result.data["deliveryMs"] = int((time.monotonic() - started) * 1000)
        elif wants_image:
            result.data.setdefault(
                "imageError",
                result.data.get("snapshotError") or "No capture was published",
            )
        return observation, image_bytes

    async def blob(self, capture: str, kind: str) -> tuple[bytes, dict[str, Any]]:
        data = bytearray()
        metadata: CaptureMetadata | None = None
        bound = IMAGE_BYTES if kind == "image" else TREE_BYTES
        while True:
            response = await self.call(
                "ui.read", {"capture": capture, "kind": kind, "offset": len(data)}
            )
            chunk = response.data
            if response.result != "done":
                if response.error is not None and response.session_released:
                    raise Fault.from_problem(response.error)
                raise Fault("captureUnavailable", response.reason or response.result)
            if chunk["state"] == "pending":
                await asyncio.sleep(
                    min(0.025, max(0, self.deadline - time.monotonic()))
                )
                continue
            if chunk["state"] != "available":
                issue = chunk.get("problem", {})
                raise Fault(
                    issue.get("code", chunk.get("code", "captureUnavailable")),
                    issue.get("message", chunk["state"]),
                )
            if chunk.get("capture") != capture or chunk.get("offset") != len(data):
                raise Fault(
                    "captureMismatch",
                    "Attachment does not match this capture and offset",
                )
            try:
                current = CaptureMetadata(
                    chunk["size"],
                    chunk["sha256"],
                    chunk["encoding"],
                    chunk["decodedSize"],
                    chunk["decodedSha256"],
                )
            except KeyError as error:
                raise Fault(
                    "captureMismatch",
                    f"Attachment metadata is missing required field {error.args[0]}",
                ) from error
            if metadata is None:
                metadata = current
            if (
                current != metadata
                or not 0 <= current.size <= bound
                or not 0 <= current.decoded_size <= bound
                or current.encoding
                not in ({"raw"} if kind == "image" else {"raw", "zlib"})
            ):
                raise Fault(
                    "captureMismatch",
                    "Attachment metadata changed or exceeds its bound",
                )
            data.extend(
                decode_chunk(
                    chunk["bytes"],
                    len(data),
                    current.size,
                    code="captureMismatch",
                    chunk_bytes=UI_CHUNK_BYTES,
                )
            )
            if len(data) == current.size:
                encoded_hash = hashlib.sha256(data).hexdigest()
                if encoded_hash != current.sha256:
                    raise Fault("captureMismatch", "Attachment hash mismatch")
                if current.encoding == "zlib":
                    decoder = zlib.decompressobj()
                    try:
                        body = decoder.decompress(data, current.decoded_size + 1)
                    except zlib.error as error:
                        raise Fault(
                            "captureMismatch", "Invalid compressed attachment"
                        ) from error
                    if (
                        not decoder.eof
                        or decoder.unused_data
                        or decoder.unconsumed_tail
                    ):
                        raise Fault(
                            "captureMismatch",
                            "Incomplete or trailing compressed attachment",
                        )
                else:
                    body = bytes(data)
                if (
                    len(body) != current.decoded_size
                    or (
                        encoded_hash
                        if current.encoding == "raw"
                        else hashlib.sha256(body).hexdigest()
                    )
                    != current.decoded_sha256
                ):
                    raise Fault(
                        "captureMismatch", "Decoded attachment length or hash mismatch"
                    )
                return body, chunk.get("image") or {}

    async def close(self) -> None:
        await self.local.close(deadline=self.deadline)


def delivery_paths(view: View) -> DeliveryPaths:
    snapshot = view.out.absolute() if view.out is not None else None
    image = view.image_out.absolute() if view.image_out is not None else None
    if snapshot is not None:
        require_new_file(
            snapshot,
            "Observation destination already exists",
            Fault(
                "fileParent",
                "Observation destination parent must be an existing directory",
            ),
        )
    if image is not None:
        require_new_file(
            image,
            "Image destination already exists",
            Fault(
                "fileParent", "Image destination parent must be an existing directory"
            ),
        )
    return DeliveryPaths(snapshot=snapshot, image=image)


def screenshot_region(command: str, args: dict[str, Any]) -> bool:
    return command == "screenshot" and ("ref" in args or "region" in args)


def normalized_ref(value: str) -> str:
    ref = value.removeprefix("@")
    if re.fullmatch(r"e[0-9]+", ref) is None:
        raise Fault(
            "arguments",
            "REF must be e followed by ASCII digits, optionally prefixed with @; "
            "for example: androidctl click e15",
        )
    return ref


def prepare_ui(request: UiInvocation, context: CliOptions) -> PreparedUi:
    """Prepare wire arguments and local destinations without connecting."""
    command, args, view = request.command, request.args, request.view
    if isinstance(args.get("ref"), str):
        args = {**args, "ref": normalized_ref(args["ref"])}
    example_ref = args.get("ref") or "e15"
    region_request = screenshot_region(command, args)
    if command == "screenshot" and view.marks:
        raise Fault(
            "arguments",
            "Standalone screenshot has no node tree to label; "
            "use androidctl snapshot --screenshot --marks",
        )
    if command == "screenshot" and "image" in args and not region_request:
        raise Fault(
            "arguments",
            "--image requires a screenshot REF or --region; "
            "for example, androidctl screenshot e15 --image i1",
        )
    if region_request:
        if "ref" in args and "region" in args:
            raise Fault(
                "arguments",
                "Screenshot accepts either REF or --region; "
                f"use androidctl screenshot {example_ref} or "
                "androidctl screenshot --region 0 0 100 100",
            )
        for field in ("ref", "image"):
            if field in args and (not isinstance(args[field], str) or not args[field]):
                raise Fault(
                    "arguments",
                    f"Screenshot {field} must be a nonempty string; "
                    f"for example, androidctl screenshot {example_ref} --image i1",
                )
        if "region" in args:
            region = args["region"]
            if (
                not isinstance(region, list)
                or len(region) != 4
                or any(
                    type(value) is not int or not 0 <= value < 2**31 for value in region
                )
                or region[2] <= region[0]
                or region[3] <= region[1]
            ):
                raise Fault(
                    "arguments",
                    "Region requires nonnegative integer left/top "
                    "and larger right/bottom; for example, --region 0 0 100 100",
                )
        if view.image_format is not None or view.marks:
            raise Fault(
                "arguments",
                "Screenshot region accepts only REF or region, image ID, timeout, "
                "image output and print; for example, "
                f"androidctl screenshot {example_ref}",
            )
    if command == "open":
        activity_intents.validate(args)
    input_keys.validate(command, args)
    if command in {"timeline", "drag", "pinch"}:
        pointer_plan.validate_pointers(args.get("pointers"), args["timeoutMs"])
    if command == "range":
        value = args.get("value")
        valid = False
        try:
            if isinstance(value, (int, float)) and not isinstance(value, bool):
                valid = math.isfinite(value) and math.isfinite(
                    struct.unpack("f", struct.pack("f", value))[0]
                )
        except (OverflowError, struct.error):
            valid = False
        if not valid:
            raise Fault(
                "arguments",
                "range value must convert to a finite Android Float; "
                f"for example, androidctl range {example_ref} 0.5",
            )
    if command in {"action", "reveal"}:
        if (
            not isinstance(args.get("ref"), str)
            or not args["ref"]
            or "selector" in args
        ):
            raise Fault(
                "arguments",
                f"{command} requires an explicit REF without selector flags; "
                f"for example, androidctl {command} e15"
                + (" --action-name click" if command == "action" else ""),
            )
        choices = args.keys() & {"actionId", "actionLabel", "actionName"}
        if command == "action":
            if len(choices) != 1:
                raise Fault(
                    "arguments",
                    "action requires exactly one of --action-id, --action-label "
                    "and --action-name; for example, "
                    f"androidctl action {example_ref} --action-name click",
                )
            if "actionId" in args and (
                type(args["actionId"]) is not int
                or not -(2**31) <= args["actionId"] < 2**31
            ):
                raise Fault(
                    "arguments",
                    "actionId must be a signed 32-bit integer; "
                    "for example, --action-id 16",
                )
            for field in ("actionLabel", "actionName"):
                if field in args and (
                    not isinstance(args[field], str) or args[field] == ""
                ):
                    example = (
                        "--action-label Click"
                        if field == "actionLabel"
                        else "--action-name click"
                    )
                    raise Fault(
                        "arguments",
                        f"{field} must be a nonempty exact string; "
                        f"for example, {example}",
                    )
    if "touch" in args and (
        command != "click"
        or not isinstance(args["touch"], bool)
        or (args["touch"] and ("ref" not in args or "selector" in args))
    ):
        raise Fault(
            "arguments",
            "--touch requires click REF without a selector; "
            "use androidctl click e15 --touch",
        )
    if view.print_body is True and context.as_json:
        raise Fault(
            "arguments",
            "--print and --json cannot be used together; "
            "use androidctl snapshot --print or androidctl snapshot --json",
        )
    if command not in {"snapshot", "screenshot"} and (
        view.image_format is not None or view.marks or view.image_out is not None
    ):
        raise Fault(
            "arguments",
            "--image-format, --marks and --image-out require snapshot or screenshot",
        )
    paths = delivery_paths(view)
    wire_args = dict(args)
    if paths.image is not None and command != "screenshot":
        wire_args["screenshot"] = True
    wants_image = command == "screenshot" or wire_args.get("screenshot", False)
    if view.image_format is not None and view.image_format not in {"jpeg", "png"}:
        raise Fault(
            "arguments",
            "Image format must be jpeg or png; for example, --image-format png",
        )
    if view.image_format is not None and not wants_image:
        raise Fault(
            "arguments",
            "--image-format requires --screenshot or --image-out; "
            "for example, androidctl snapshot --screenshot --image-format png",
        )
    if view.marks and not wants_image:
        raise Fault(
            "arguments",
            "--marks requires --screenshot or --image-out; "
            "use androidctl snapshot --screenshot --marks",
        )
    if view.marks:
        wire_args["marks"] = True
    if wants_image and command in {"snapshot", "screenshot"} and not region_request:
        wire_args["imageFormat"] = view.image_format or "jpeg"
    if view.ref is not None:
        wire_args["renderRef"] = normalized_ref(view.ref)
    invocation: dict[str, Any] = {
        "command": command,
        "args": {key: value for key, value in wire_args.items() if key != "value"},
    }
    if command == "open" and "intent" in args:
        invocation["args"]["intent"] = activity_intents.request_facts(args)
    if view.query is not None:
        invocation["args"]["query"] = view.query
    if view.all_nodes:
        invocation["args"]["all"] = True
    if view.boxes:
        invocation["args"]["boxes"] = True
    invocation["args"].update(
        ui_view.without_defaults(
            {
                "depth": view.depth,
                "interactive": view.interactive,
                "context": view.context,
                "maxChars": view.max_chars,
            },
            {"depth": None, "interactive": False, "context": 0, "maxChars": None},
        )
    )
    return PreparedUi(paths, wire_args, invocation)


def execute(request: UiInvocation, context: CliOptions) -> UiExecution:
    deadline = time.monotonic() + request.args["timeoutMs"] / 1000
    context = load_workspace_options(context)
    prepared = prepare_ui(request, context)
    client = UiClient(context, deadline)

    async def run_request() -> tuple[Result, dict[str, Any] | None, bytes | None]:
        try:
            received = await client.execute(request.command, prepared.wire_args)
            first, observation, _ = received
            refresh_args = None
            if (
                request.command == "find"
                and first.result == "done"
                and first.data.get("snapshotCached") is True
                and observation is not None
                and (tree := observation.get("tree")) is not None
            ):
                try:
                    if not ui_view.find(
                        ui_view.project(tree, search=True), request.view.query or ""
                    ):
                        refresh_args = {
                            **prepared.wire_args,
                            "cached": False,
                            "scope": tree["selectionScope"],
                        }
                except (Fault, KeyError, TypeError) as error:
                    first.result = "failed"
                    first.reason = str(error)
                    first.data["snapshotError"] = str(error)
            if refresh_args is not None:
                if first.session_released:
                    first.result = "failed"
                    first.reason = (
                        "Cached sample had zero matches. The user released the "
                        "session before a fresh search."
                    )
                    return received
                received = await client.execute("find", refresh_args)
                fresh, fresh_observation, _ = received
                fresh.data["findRefreshed"] = True
                if (
                    fresh.result != "done"
                    or fresh_observation is None
                    or fresh_observation.get("tree") is None
                ):
                    fresh.result = "failed"
                    fresh.reason = (
                        "Cached sample had zero matches; fresh collection failed: "
                        + (
                            fresh.reason
                            or fresh.data.get("snapshotError")
                            or "Node observation unavailable"
                        )
                    )
            return received
        finally:
            await close_preserving_result(
                client.close(), lambda: received[0], sys.exception()
            )

    result, observation, image_bytes = asyncio.run(run_request())
    return deliver(
        result,
        observation,
        image_bytes,
        request.view,
        deadline,
        command=request.command,
        invocation=prepared.invocation,
        context=context,
        paths=prepared.paths,
    )


def projection_options(view: View) -> dict[str, Any]:
    return {
        "all_nodes": view.all_nodes,
        "boxes": view.boxes,
        "ref": normalized_ref(view.ref) if view.ref is not None else None,
        "query": view.query,
        "depth": view.depth,
        "interactive": view.interactive,
        "context": view.context,
    }


def is_node_wait_success(command: str, result: Result) -> bool:
    return (
        command == "wait"
        and result.result == "done"
        and result.data.get("predicate", {}).get("condition") in {"selector", "text"}
    )


def observation_body_needed(command: str, result: Result) -> bool:
    if command == "wait" and result.result == "done":
        return is_node_wait_success(command, result)
    return (
        result.result != "not sent"
        or command in READ_ONLY_COMMANDS
        or result.data.get("freshRepair") is True
    )


def deliver(
    result: Result,
    observation: dict[str, Any] | None,
    image_bytes: bytes | None,
    view: View,
    deadline: float,
    *,
    command: str,
    invocation: dict[str, Any],
    context: CliOptions,
    paths: DeliveryPaths,
) -> UiExecution:
    started = time.monotonic()
    body = None
    summary = None
    tree_delivered = observation is not None and observation.get("tree") is not None
    predicate = result.data.get("predicate", {})
    node_wait = is_node_wait_success(command, result)
    windows_delivered = (
        observation is not None and observation.get("windows") is not None
    )
    try:
        if observation is not None and observation_body_needed(command, result):
            rendered = render_observation(
                observation,
                view,
                invocation,
                source={
                    key: result.data[key]
                    for key in (
                        "capture",
                        "freshRepair",
                        "snapshotBeforeAction",
                        "snapshotCached",
                        "snapshotAgeMs",
                    )
                    if key in result.data
                },
                image=result.data.get("image"),
                wait_predicate=predicate if node_wait else None,
                session_released=result.session_released,
            )
            for field, value in rendered.facts.items():
                if field == "snapshotError":
                    result.data.setdefault(field, value)
                else:
                    result.data[field] = value
            body = rendered.body
            if (
                not context.as_json
                and view.print_body is None
                and not view.raw
                and body is not None
                and len(body.encode("utf-8")) > DEFAULT_BODY_BYTES
            ):
                summary = rendered.summary
            tree_delivered = tree_delivered and "snapshotError" not in rendered.facts
        save_delivery(
            result,
            observation,
            image_bytes,
            body,
            paths,
            deadline,
            workspace_root=context.workspace_root,
            image_first=command == "screenshot",
            snapshot_suffix=".json" if view.raw else ".txt",
        )
    except (Exception, KeyboardInterrupt) as error:
        result.delivery_failed(error)
    finish_delivery_result(
        result,
        command=command,
        view=view,
        invocation=invocation,
        tree_delivered=tree_delivered,
        windows_delivered=windows_delivered,
        body=body,
        print_body=not context.as_json
        and view.print_body is not False
        and summary is None,
    )
    if (
        observation is not None
        or image_bytes is not None
        or "deliveryMs" in result.data
    ):
        result.data["deliveryMs"] = result.data.get("deliveryMs", 0) + int(
            (time.monotonic() - started) * 1000
        )
    return UiExecution(result, body, observation is not None, summary)


def render_observation(
    observation: dict[str, Any],
    view: View,
    invocation: dict[str, Any],
    *,
    source: dict[str, Any],
    image: dict[str, Any] | None,
    wait_predicate: dict[str, Any] | None = None,
    session_released: bool = False,
) -> RenderedObservation:
    facts: dict[str, Any] = {}
    summary = None
    body = ui_view.json_value(observation) + "\n" if view.raw else None
    try:
        tree = observation.get("tree")
        elements: list[ui_view.ProjectionNode] = []
        if tree is None:
            if wait_predicate is not None:
                raise Fault(
                    "captureUnavailable",
                    "The successful wait's matched node observation is unavailable",
                )
            if view.ref is not None or view.query is not None:
                facts["snapshotError"] = "Node observation is unavailable"
        elif wait_predicate is not None:
            sequence = wait_predicate.get("sequence")
            if type(sequence) is not int or sequence != tree["source"]["sequence"]:
                raise Fault(
                    "captureMismatch",
                    "Wait matches and the returned observation "
                    "come from different samples",
                )
            elements = ui_view.matched_nodes(tree, wait_predicate.get("refs") or [])
        elif not view.raw or view.query is not None or view.ref is not None:
            try:
                elements, match_count = ui_view.observation_nodes(
                    tree, **projection_options(view), max_chars=view.max_chars
                )
                if match_count is not None:
                    facts["matches"] = match_count
                    facts["offscreenMatches"] = elements[0].attributes["offscreen"]
            except (Fault, KeyError, TypeError) as error:
                facts["snapshotError"] = str(error)
        if tree is not None:
            for field, receipt in (
                ("connection", "snapshotConnection"),
                ("sequence", "snapshotSequence"),
                ("finishedMs", "snapshotSampleMs"),
            ):
                if field in tree["source"]:
                    facts[receipt] = tree["source"][field]
        unavailable = [
            {"ref": node.get("ref"), "unavailable": node["unavailable"]}
            for node in (tree or {}).get("nodes", [])
            if node.get("unavailable")
        ]
        snapshot_facts = {
            key: value
            for key, value in (tree or {}).items()
            if key not in {"nodes", "source"}
        }
        snapshot_facts.update((tree or {}).get("source", {}))
        snapshot_facts["nodeUnavailable"] = unavailable
        if tree is not None:
            incomplete = [
                node for node in tree["nodes"] if node.get("childrenIncomplete")
            ]
            gaps = {
                "incompleteParents": len(incomplete),
                "offscreenIncompleteParents": sum(
                    node.get("visible", True) is False for node in incomplete
                ),
            }
            snapshot_facts.update(gaps)
            facts["snapshotCompleteness"] = {
                "partial": tree["partial"],
                "missingRecords": len(tree["missing"]),
                "unavailableNodeCount": len(unavailable),
                **gaps,
            }
        if not view.raw:
            full_windows = (
                view.all_nodes
                or view.boxes
                or bool(invocation.get("args", {}).get("screenshot"))
                or invocation.get("command")
                in {"screenshot", "tap", "swipe", "drag", "pinch", "timeline"}
                or bool(invocation.get("args", {}).get("touch"))
            )
            screen = ui_view.screen(
                observation, elements, full_windows=full_windows, boxes=view.boxes
            )
            metadata = ui_view.metadata(
                source=source,
                snapshot_facts=snapshot_facts,
                image=image,
            )
            header = ui_view.header(metadata)
            body = header + ui_view.render(screen)
            summary_nodes = [
                node for node in screen if node.role in {"screen", "toast"}
            ]
            for node in screen:
                if node.role == "find":
                    summary_nodes.append(
                        ui_view.ProjectionNode(
                            None,
                            "find",
                            {
                                key: value
                                for key, value in node.attributes.items()
                                if key
                                in {"matches", "offscreen", "shown", "omittedMatches"}
                            },
                        )
                    )
            summary = header + ui_view.render(summary_nodes)
            body_bytes = len(body.encode("utf-8"))
            body_lines = body.count("\n")
            summary += (
                f"Observation exceeds {DEFAULT_BODY_BYTES} UTF-8 bytes "
                f"({body_bytes} bytes, {body_lines} lines); "
                "full text requires a saved file.\n"
            )
            if session_released:
                return RenderedObservation(body=body, facts=facts, summary=summary)
            if view.query is not None:
                quoted_query = (
                    "'" + view.query.replace("'", "''") + "'"
                    if sys.platform == "win32"
                    else shlex.quote(view.query)
                )
                summary += (
                    "Narrow this find: use a more specific query, reduce --context "
                    "and omit --all. A smaller preview is "
                    f"androidctl find {quoted_query} --context 0 "
                    f"--max-chars {DEFAULT_BODY_BYTES // 4}.\n"
                )
            elif view.ref is not None:
                summary += (
                    f"Narrow this REF: androidctl snapshot {normalized_ref(view.ref)} "
                    "--depth 1 can locate a child REF; then read that child with "
                    "androidctl snapshot CHILD_REF.\n"
                )
            else:
                summary += (
                    "Find a specific keyword with androidctl find KEYWORD, then read "
                    "a matching REF with androidctl snapshot REF. Search the saved "
                    "file for that keyword instead of reading the whole file.\n"
                )
    except (Fault, KeyError, TypeError) as error:
        facts.setdefault("snapshotError", str(error))
    return RenderedObservation(body=body, facts=facts, summary=summary)


def save_delivery(
    result: Result,
    observation: dict[str, Any] | None,
    image_bytes: bytes | None,
    body: str | None,
    paths: DeliveryPaths,
    deadline: float,
    *,
    workspace_root: Path,
    image_first: bool,
    snapshot_suffix: str,
) -> None:
    """Keep independent saved paths and errors for each requested artifact."""
    for kind in ("image", "snapshot") if image_first else ("snapshot", "image"):
        path = paths.image if kind == "image" else paths.snapshot
        payload = image_bytes if kind == "image" else body
        if path is None or payload is None:
            continue
        try:
            content = payload.encode("utf-8") if isinstance(payload, str) else payload
            if time.monotonic() >= deadline:
                raise Fault(
                    "timeout", f"Request budget exhausted before saving {kind} file"
                )
            create(path.parent, path.name, content)
            result.data[kind + "Path"] = str(path)
        except (Fault, OSError, ValueError) as error:
            result.data[kind + "Error"] = str(error)
    history_body = body if paths.snapshot is None else None
    history_image = image_bytes if paths.image is None else None
    explicit_paths = tuple(
        path for path in (paths.snapshot, paths.image) if path is not None
    )
    if history_body is not None or history_image is not None:

        def on_saved(kind: str, path: Path) -> None:
            result.data[kind + "Path"] = str(path)

        try:
            app, _ = (
                ui_view.app_title(observation, ui_view.window(observation))
                if observation is not None
                else ("", "")
            )
            saved = history.save(
                workspace_root,
                history_body,
                history_image,
                app=app,
                deadline=deadline,
                suffix=snapshot_suffix,
                image_first=image_first,
                image_mime=result.data["image"]["mimeType"]
                if history_image is not None
                else None,
                explicit_paths=explicit_paths,
                on_saved=on_saved,
            )
            if saved.image_error:
                result.data["imageError"] = saved.image_error
            if saved.snapshot_error:
                result.data["snapshotError"] = saved.snapshot_error
            if saved.warning:
                result.data["historyCleanupError"] = saved.warning
        except (Fault, OSError, ValueError, KeyError, TypeError) as error:
            unsaved = [
                kind
                for kind, payload in (
                    ("snapshot", history_body),
                    ("image", history_image),
                )
                if payload is not None and kind + "Path" not in result.data
            ]
            if unsaved:
                for kind in unsaved:
                    result.data.setdefault(kind + "Error", str(error))
            else:
                result.data["historyCleanupError"] = str(error)
    if "snapshotPath" not in result.data and body is not None:
        result.data.setdefault(
            "snapshotError",
            "Observation file was not saved",
        )
    if "imagePath" not in result.data and image_bytes is not None:
        result.data.setdefault(
            "imageError",
            "Image could not be saved; no image path was published",
        )


def should_print_observation(result: Result, *, print_body: bool | None) -> bool:
    if print_body is False:
        return False
    if print_body is True:
        return True
    old_tree = (
        result.data.get("snapshotBeforeAction") is True
        and result.data.get("dispatchStarted") is True
    )
    return not old_tree


def finish_delivery_result(
    result: Result,
    *,
    command: str,
    view: View,
    invocation: dict[str, Any],
    tree_delivered: bool,
    windows_delivered: bool,
    body: str | None,
    print_body: bool,
) -> None:
    image_command = command == "screenshot"
    tree_not_applicable = (
        result.data.get("artifacts", {}).get("tree", {}).get("state") == "notApplicable"
    )
    tree_satisfied = tree_delivered or tree_not_applicable
    observation_delivered = body is not None and (
        screenshot_region(command, invocation.get("args", {}))
        or command == "find"
        and tree_delivered
        or windows_delivered
        and (image_command or tree_satisfied)
    )
    image_delivered = "imagePath" in result.data and not result.data.get("imageError")
    observation_file_missing = "snapshotPath" not in result.data
    stdout_preserves_body = False
    if (
        print_body
        and body is not None
        and should_print_observation(result, print_body=view.print_body)
    ):
        stdout_preserves_body = omit_inline_data(body) == body
    body_file_required = view.out is not None or view.raw or not stdout_preserves_body
    missing_body_file = body is not None and observation_file_missing
    printed_body_fallback = (
        not body_file_required and observation_delivered and missing_body_file
    )
    if printed_body_fallback:
        result.data["snapshotError"] = (
            result.data.get("snapshotError", "Observation file was not saved")
            + "; automatic file unavailable; full observation follows in stdout"
        )
    if result.result == "done":
        if command in {"snapshot", "find"} and (
            not tree_delivered
            or not observation_delivered
            or observation_file_missing
            and not printed_body_fallback
        ):
            result.result = "failed"
            result.reason = (
                result.data.get("snapshotError")
                or result.data.get("windowsError")
                or "Observation file was not delivered"
            )
        elif image_command and not image_delivered:
            result.result = "failed"
            result.reason = result.data.get("imageError") or "Image was not delivered"
    node_wait = is_node_wait_success(command, result)
    observation_requested = view.out is not None or view.print_body is True or node_wait
    image_requested = (
        image_command
        or view.image_out is not None
        or invocation.get("args", {}).get("screenshot", False)
    )
    if (
        observation_requested
        and not observation_delivered
        and (not tree_satisfied or body is None)
    ):
        result.data.setdefault(
            "snapshotError",
            "Requested observation was not delivered",
        )
    if image_requested and not image_delivered:
        result.data.setdefault("imageError", "Requested image was not delivered")
    if (
        observation_requested
        and not observation_delivered
        or body_file_required
        and missing_body_file
        or image_requested
        and not image_delivered
    ) and result.exit_code() == 0:
        result.set_exit(1)


def print_delivery(
    execution: UiExecution,
    *,
    output: Output,
    command: str,
    as_json: bool,
    print_body: bool | None = None,
) -> None:
    result = execution.result
    body_printed = False
    observation_printed_bytes = 0
    try:
        try:
            if as_json:
                output.json(result_wire(result))
            else:
                printed_observation = None
                if should_print_observation(result, print_body=print_body):
                    printed_observation = execution.summary or execution.body
                observation_visible = bool(
                    printed_observation or result.data.get("snapshotPath")
                )
                ui_output.result_line(
                    result,
                    command,
                    output,
                    observed=execution.observed,
                    observation_visible=observation_visible,
                )
                if printed_observation is not None:
                    bytes_before_observation = output.body_printed_bytes
                    printed_fully = output.print_body(printed_observation)
                    observation_printed_bytes = (
                        output.body_printed_bytes - bytes_before_observation
                    )
                    body_printed = execution.summary is None and printed_fully
        finally:
            if (
                not body_printed
                and result.result == "done"
                and command in {"snapshot", "find"}
                and "snapshotPath" not in result.data
            ):
                result.result = "failed"
                result.reason = "Observation was neither saved nor fully printed"
        full_bytes = None
        snapshot_path = None
        if execution.body is not None:
            full_bytes = len(execution.body.encode("utf-8"))
            snapshot_path = result.data.get("snapshotPath")
        count_observation = ui_output.counts_observation_text(command)
        output.finish(
            result,
            printed_bytes=(
                observation_printed_bytes
                if count_observation
                else output.body_printed_bytes
            ),
            full_bytes=full_bytes,
            full_observation_printed=body_printed if count_observation else None,
            path=snapshot_path,
        )
    except (Exception, KeyboardInterrupt) as error:
        result.delivery_failed(error)
        output.attach(result)
        raise CommandFailure(result, as_json) from error


def result_wire(result: Result) -> dict[str, Any]:
    wire = result.wire()
    if isinstance(wire["data"].get("image"), dict):
        wire["data"]["image"] = {
            key: value for key, value in wire["data"]["image"].items() if key != "shape"
        }
    return wire
