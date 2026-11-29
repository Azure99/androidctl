import base64
import hashlib
import io
import json
import re
import time
from pathlib import Path

from pydantic import JsonValue

from androidctl import ui_client
from androidctl.output import Output


def parse_result_line(
    text: str, *, include_details: bool = False
) -> dict[str, JsonValue]:
    """Read receipt fields without splitting semicolons inside JSON or quotes."""
    lines = text.splitlines()
    line = lines[0]
    for slot_line in lines[1:]:
        slot, separator, facts = slot_line.partition(": ")
        if not separator or slot not in {"sent", "target", "screen", "files", "next"}:
            continue
        if facts not in {"-", "unspecified", "true", "false", "unknown"}:
            line += "; " + facts
        if slot == "next":
            break
    if include_details:
        for detail in lines[6:]:
            if re.match(r"[A-Za-z][\w-]*=", detail):
                line += "; " + detail
    command, _, remainder = line.partition(": ")
    status, _, remainder = remainder.partition("; ")
    notes: list[JsonValue] = []
    parsed: dict[str, JsonValue] = {
        "command": command,
        "result": status,
        "notes": notes,
    }
    parts = []
    start = 0
    quoted = False
    escaped = False
    for index, char in enumerate(remainder):
        if escaped:
            escaped = False
        elif char == "\\":
            escaped = True
        elif char == '"':
            quoted = not quoted
        elif char == ";" and not quoted and remainder[index : index + 2] == "; ":
            parts.append(remainder[start:index])
            start = index + 2
        elif (
            char == " "
            and not quoted
            and remainder.startswith(
                ("device=", "deviceSource=", "session="), index + 1
            )
        ):
            parts.append(remainder[start:index])
            start = index + 1
    parts.append(remainder[start:])
    for part in parts:
        if part in {"true", "false", "unspecified", "unknown"}:
            continue
        key, separator, value = part.partition("=")
        if separator and re.fullmatch(r"[A-Za-z][\w-]*", key):
            if key in parsed:
                raise ValueError(f"Duplicate result field: {key}")
            if key in {"device", "session"} and value.endswith(")"):
                identity, _, source = value.rpartition("(")
                parsed[key] = json.loads(identity) if key == "session" else identity
                if key + "Source" in parsed:
                    raise ValueError(f"Duplicate result field: {key}Source")
                parsed[key + "Source"] = source.removesuffix(")")
            else:
                try:
                    parsed[key] = json.loads(value)
                except json.JSONDecodeError:
                    parsed[key] = value
        elif re.fullmatch(r"[A-Za-z][\w-]*", part):
            if part in parsed:
                raise ValueError(f"Duplicate result field: {part}")
            parsed[part] = True
        elif part:
            notes.append(part)
    return parsed


def printed_body(text):
    lines = text.splitlines(keepends=True)
    next_slot = next(
        index for index, line in enumerate(lines) if line.startswith("next: ")
    )
    assert lines[-1].startswith("end: ")
    return "".join(lines[next_slot + 1 : -1])


def deliver_and_print(
    result,
    observation,
    png=None,
    view=None,
    deadline=None,
    *,
    command,
    context,
    invocation=None,
    paths=None,
):
    view = ui_client.View() if view is None else view
    deadline = time.monotonic() + 3 if deadline is None else deadline
    invocation = {"command": command, "args": {}} if invocation is None else invocation
    paths = ui_client.DeliveryPaths() if paths is None else paths
    execution = ui_client.deliver(
        result,
        observation,
        png,
        view,
        deadline,
        command=command,
        context=context,
        invocation=invocation,
        paths=paths,
    )
    ui_client.print_delivery(
        execution,
        output=Output(),
        command=command,
        as_json=context.as_json,
        print_body=view.print_body,
    )
    return execution


def load_wire_contract():
    path = Path(__file__).resolve().parents[2] / "contract/wire-contract.json"
    return json.loads(path.read_text(encoding="utf-8"))


class BrokenStream(io.StringIO):
    def write(self, value):
        raise OSError("broken output")


def read_body(path):
    return path.read_text(encoding="utf-8")


def body_metadata(text):
    metadata = {"source": {}, "snapshotFacts": {}}
    decoder = json.JSONDecoder()
    for line in text.splitlines():
        role, _, value = line.partition(" ")
        if role == "androidctl":
            while value:
                key, _, remainder = value.partition("=")
                decoded, end = decoder.raw_decode(remainder)
                holder = (
                    metadata["snapshotFacts"]
                    if key in {"connection", "sequence", "finishedMs"}
                    else metadata["source"]
                )
                holder[key] = decoded
                value = remainder[end:].lstrip()
        elif role == "observation":
            metadata["snapshotFacts"].update(json.loads(value))
        elif role == "image" and value.startswith("{"):
            metadata["image"] = json.loads(value)
    return metadata


def body_lines(text):
    if isinstance(text, bytes):
        text = text.decode("utf-8")
    records = []
    decoder = json.JSONDecoder()
    for line in text.splitlines():
        role, _, value = line.lstrip().partition(" ")
        if role in {"androidctl", "observation"} or (
            role == "image" and value.startswith("{")
        ):
            continue
        attrs = {}
        token = value.partition(" ")[0]
        if (
            role
            not in {
                "screen",
                "window",
                "scope",
                "content",
                "omission",
                "find",
                "edge-windows",
                "toast",
                "artifact",
            }
            and token
            and not token.startswith(('"', "+"))
            and "=" not in token
        ):
            attrs["ref"], _, value = value.partition(" ")
        while value:
            if value.startswith("+"):
                action = value.split("=", 1)[0].split(" ", 1)[0][1:]
                value = value[len(action) + 1 :]
                if value.startswith("="):
                    label, end = decoder.raw_decode(value[1:])
                    attrs.setdefault("actions", []).append(
                        {"name": action, "label": label}
                    )
                    value = value[end + 1 :]
                else:
                    attrs.setdefault("actions", []).append(action)
            elif value.startswith('"'):
                attrs["name"], end = decoder.raw_decode(value)
                value = value[end:]
            else:
                key = value.split("=", 1)[0].split(" ", 1)[0]
                value = value[len(key) :]
                if value.startswith("="):
                    decoded, end = decoder.raw_decode(value[1:])
                    if key in {"action-label", "action-name"}:
                        attrs.setdefault("actions", []).append(
                            {key.removeprefix("action-"): decoded}
                        )
                    else:
                        attrs[key] = decoded
                    value = value[end + 1 :]
                else:
                    attrs[key] = True
            value = value.lstrip()
        records.append((role, attrs))
    return records


def one_line(body, role, **fields):
    records = body_lines(body) if isinstance(body, (str, bytes)) else body
    matches = [
        attrs
        for kind, attrs in records
        if kind == role
        and all(attrs.get(key) == value for key, value in fields.items())
    ]
    assert len(matches) == 1, matches
    return matches[0]


def raw_read_data(body, capture):
    digest = hashlib.sha256(body).hexdigest()
    return {
        "state": "available",
        "capture": capture,
        "offset": 0,
        "size": len(body),
        "sha256": digest,
        "encoding": "raw",
        "decodedSize": len(body),
        "decodedSha256": digest,
        "bytes": base64.b64encode(body).decode(),
    }


def node(ref, role="button", name="Pay & finish", **fields):
    return {
        "ref": ref,
        "refAvailable": True,
        "parent": None,
        "view": {
            "role": role,
            "name": name,
            "detail": "",
            "nameComplete": True,
            "detailComplete": True,
            "nameConsumed": False,
            "selectionTarget": None,
        },
        "row": {"complete": True},
        "clickable": True,
        "visible": True,
        "enabled": True,
        "actions": [16] if fields.get("clickable", True) else [],
        "unavailable": [],
        **fields,
    }


def tree():
    return {
        "sequence": 7,
        "keyboard": "hidden",
        "finishedMs": 100,
        "connection": 3,
        "target": {"displayId": 0},
        "scope": [{"window": 12, "package": "example.shop", "state": "full"}],
        "windows": [
            {
                "id": 12,
                "title": "Cart",
                "active": True,
                "content": {"state": "full", "packageName": "example.shop"},
            }
        ],
        "nodes": [node("e15")],
        "selectionScope": {},
        "partial": False,
        "missing": [],
    }


def artifact_body(kind, facts):
    source = {
        key: facts[key]
        for key in ("target", "connection", "sequence", "startedMs", "finishedMs")
        if key in facts
    }
    fields = (
        ("windows", "keyboard", "recentEvents")
        if kind == "windows"
        else (
            "selectionScope",
            "scope",
            "display",
            "nodes",
            "missing",
            "partial",
            "collectionCutoff",
        )
    )
    body = {"source": source, **{key: facts[key] for key in fields if key in facts}}
    if kind == "windows":
        body.setdefault("keyboard", "hidden")
        body["windows"] = [
            {"content": {"state": "notRead"}, **window}
            for window in facts.get("windows", [])
        ]
    else:
        body = {"partial": False, "missing": [], **body}
    return body


def observation(facts, *, image=None):
    if facts is None:
        return None
    return {
        "windows": artifact_body("windows", facts),
        "tree": artifact_body("tree", facts),
        "image": image,
        "artifacts": artifact_states(image=image is not None),
    }


def artifact_states(*, image=False):
    return {
        "windows": {"state": "available"},
        "tree": {"state": "available"},
        "image": {"state": "available" if image else "not requested"},
    }
