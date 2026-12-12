"""Render the worker's task projection; selection and identity stay on the device."""

from __future__ import annotations

import json
import re
import unicodedata
import xml.etree.ElementTree as ET
from collections.abc import Iterator
from dataclasses import dataclass, field
from typing import Any

from .node_facts import ACTION_NAMES, action_name, fact
from .protocol import Fault

ENTITY = re.compile(r"&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")


def query_forms(value: str) -> set[str]:
    def decode(match: re.Match[str]) -> str:
        try:
            return ET.fromstring('<v a="' + match[0] + '"/>').attrib["a"]
        except ET.ParseError:
            return match[0]

    return {value, ENTITY.sub(decode, value)}


@dataclass
class ProjectionNode:
    key: str | None
    role: str
    attributes: dict[str, Any]
    children: list[ProjectionNode] = field(default_factory=list)
    target: bool = False
    window_id: int | None = None


# Generic no-argument targets exclude standard actions with typed parameters.
PARAMETERIZED_ACTIONS = {
    131072,  # SET_SELECTION
    2097152,  # SET_TEXT
    16908383,  # SET_EXTENDED_SELECTION (36.1 public-final ID)
    256,  # NEXT_AT_MOVEMENT_GRANULARITY
    512,  # PREVIOUS_AT_MOVEMENT_GRANULARITY
    1024,  # NEXT_HTML_ELEMENT
    2048,  # PREVIOUS_HTML_ELEMENT
    16908343,  # SCROLL_TO_POSITION
    16908349,  # SET_PROGRESS
    16908354,  # MOVE_WINDOW
    16908362,  # PRESS_AND_HOLD
    16908382,  # SCROLL_IN_DIRECTION
}
ORDINARY_VIEW_ACTIONS = {1, 2, 4, 8, 64, 128, 16908342, 16908348}
DEFAULT_OMITTED_ACTIONS = {
    1,
    2,
    4,
    8,
    64,
    128,
    16908342,
    256,
    512,
    1024,
    2048,
    131072,
    16908383,
}
REDUNDANT_CHROME_ROLES = {
    "genericContainer",
    "sectionWithoutName",
    "staticText",
    "paragraph",
    "rootWebArea",
    "descriptionList",
}
SCROLL_ACTIONS = {
    4096: "forward",
    8192: "backward",
    16908344: "up",
    16908346: "down",
    16908345: "left",
    16908347: "right",
    16908358: "page-up",
    16908359: "page-down",
    16908360: "page-left",
    16908361: "page-right",
}
# These advertisements have dedicated CLI commands; other actions keep their ID.
NAMED_COMMAND_ACTIONS = {
    "click",
    "long-click",
    "focus",
    "fill",
    "expand",
    "collapse",
    "dismiss",
    "ime",
    "show-on-screen",
    "set-progress",
}
DEFAULT_FIND_MATCHES = 20


def compact_actions(node: dict[str, Any]) -> list[Any]:
    result: list[Any] = []
    unavailable_fields = {entry["field"] for entry in fact(node, "unavailable")}
    labels = node.get("actionLabels", {})
    labels_complete = not any(
        field == "actions" or field.startswith("actions[")
        for field in unavailable_fields
    )
    for index, identifier in enumerate(node["actions"]):
        name = action_name(identifier)
        label = labels.get(str(index))
        platform_action = (
            0 < identifier <= 1 << 21 and identifier & (identifier - 1) == 0
        ) or identifier & 0xFFFF0000 == 0x01020000
        if (
            identifier in DEFAULT_OMITTED_ACTIONS
            and not label
            or platform_action
            and identifier not in ACTION_NAMES
            and not label
        ):
            continue
        if identifier not in ACTION_NAMES:
            if (
                labels_complete
                and label
                and list(labels.values()).count(label) == 1
                and identifier not in PARAMETERIZED_ACTIONS
            ):
                result.append({"label": label})
            else:
                result.append({"name": name})
        elif label:
            result.append({"name": name, "label": label})
        elif f"actions[{index}].label" in unavailable_fields:
            result.append({"name": name})
        elif (
            identifier in DEFAULT_OMITTED_ACTIONS
            or (name == "click" and fact(node, "clickable"))
            or (name == "context-click" and fact(node, "chromeRole"))
        ):
            continue
        elif identifier in SCROLL_ACTIONS:
            # The exact advertised direction is already printed in scroll.
            continue
        elif name in NAMED_COMMAND_ACTIONS:
            result.append(name)
        else:
            result.append({"name": name})
    return result


def action_ids(node: dict[str, Any]) -> set[int]:
    return set(node.get("actions", []))


def is_target(node: dict[str, Any]) -> bool:
    return (
        any(
            fact(node, key)
            for key in (
                "clickable",
                "longClickable",
                "editable",
                "checkable",
                "scrollable",
            )
        )
        or 16908349 in action_ids(node)
        or fact(node, "visible") is False
        and 16908342 in action_ids(node)
        or bool(action_ids(node) - PARAMETERIZED_ACTIONS - ORDINARY_VIEW_ACTIONS)
    )


def walk(elements: list[ProjectionNode]) -> Iterator[tuple[ProjectionNode, int]]:
    pending = [(element, 0) for element in reversed(elements)]
    while pending:
        element, depth = pending.pop()
        yield element, depth
        pending.extend((child, depth + 1) for child in reversed(element.children))


def without_defaults(facts: dict[str, Any], defaults: dict[str, Any]) -> dict[str, Any]:
    return {
        key: value
        for key, value in facts.items()
        if key not in defaults
        or type(value) is not type(defaults[key])
        or value != defaults[key]
    }


def attributes(
    node: dict[str, Any], *, boxes: bool, search: bool = False
) -> dict[str, Any]:
    view = node["view"]
    target = is_target(node)
    attrs: dict[str, Any] = {}
    if target or search:
        if node["refAvailable"]:
            attrs["ref"] = node["ref"]
        else:
            attrs["ref-unavailable"] = node["refReason"]
    if view["name"] and (search or not view["nameConsumed"]):
        attrs["name"] = view["name"]
    if fact(node, "editable"):
        attrs["value"] = (
            "" if fact(node, "showingHintText") else fact(node, "text") or ""
        )
    if fact(node, "clickable"):
        attrs["clickable"] = True
    elif "clickable" in {entry["field"] for entry in fact(node, "unavailable")}:
        attrs["clickable"] = None
    if (
        target or search or any(node.get("actionLabels", {}).values())
    ) and "actions" in node:
        actions = compact_actions(node)
        if fact(node, "visible") is False and 16908342 in action_ids(node):
            actions.append("reveal")
        if actions:
            attrs["actions"] = actions
    if fact(node, "longClickable") and 32 not in action_ids(node):
        attrs["longClickable"] = True
    details: list[str] = []
    for value in (
        view.get("detail"),
        fact(node, "stateDescription") if not fact(node, "checkable") else None,
    ):
        for part in (value or "").split(" | "):
            if (
                part
                and part not in view["name"]
                and not any(part in prior for prior in details)
            ):
                details.append(part)
    if details:
        attrs["detail"] = " | ".join(details)
    if fact(node, "resourceId") and (search or target and not view["name"]):
        attrs["id"] = node["resourceId"].split(":id/", 1)[-1]
    for key in (
        "roleDescription",
        "paneTitle",
        "tooltipText",
        "chromeRole",
        "targetUrl",
    ):
        value = fact(node, key)
        if not value:
            continue
        if key == "tooltipText" and value == view["name"]:
            continue
        if key == "chromeRole" and (
            value in REDUNDANT_CHROME_ROLES
            or (value == "heading" and fact(node, "heading"))
            or (value == "link" and fact(node, "targetUrl"))
        ):
            continue
        attrs[key] = value
    for key in ("focused", "selected", "password", "heading", "dataSensitive"):
        if fact(node, key):
            attrs[key] = True
    if target and fact(node, "enabled") is False:
        attrs["disabled"] = True
    if fact(node, "visible") is False:
        attrs["offscreen"] = True
    unreadable = (
        not view["nameComplete"]
        or not view["detailComplete"]
        or not node["row"]["complete"]
        or bool(fact(node, "unavailable"))
    )
    if fact(node, "checkable"):
        if fact(node, "checkedModel") and node["checkedModel"] != "triState":
            attrs["checkedModel"] = node["checkedModel"]
        if fact(node, "stateDescription") is not None:
            attrs["stateDescription"] = node["stateDescription"]
        checked = fact(node, "checked")
        if checked not in ("false", "true", "mixed"):
            unreadable = True
        else:
            attrs["checked"] = checked
    ids = action_ids(node)
    directions = [name for action, name in SCROLL_ACTIONS.items() if action in ids]
    if directions:
        attrs["scroll"] = " ".join(directions)
    if fact(node, "covered"):
        attrs["covered"] = node["covered"]
    if fact(node, "error"):
        attrs["error"] = node["error"]
    if fact(node, "contentInvalid") is True:
        attrs["contentInvalid"] = True
    if range_info := fact(node, "rangeInfo"):
        for key in ("type", "current", "min", "max"):
            if range_info.get(key) is not None:
                attrs["range" + key.title()] = range_info[key]
    collection = fact(node, "collectionInfo") or {}
    if any(collection.get(key) is not None for key in ("rows", "columns")):
        collection = without_defaults(collection, {"selectionMode": 0})
    item = fact(node, "collectionItemInfo") or {}
    if any(item.get(key) is not None for key in ("rowIndex", "columnIndex")):
        item = without_defaults(item, {"rowSpan": 1, "columnSpan": 1})
    for info, keys in (
        (collection, ("rows", "columns", "selectionMode")),
        (item, ("rowIndex", "rowSpan", "columnIndex", "columnSpan")),
    ):
        for key in keys:
            if info.get(key) is not None:
                attrs[key] = info[key]
    if collection.get("hierarchical"):
        attrs["hierarchical"] = True
    if view.get("webEmpty"):
        attrs["empty"] = True
    if boxes:
        attrs["box"] = fact(node, "bounds")
    if unreadable:
        attrs["unreadable"] = True
    if node.get("childrenIncomplete"):
        attrs["childrenIncomplete"] = True
    if "missingChildIndex" in node:
        attrs["missingChildIndex"] = node["missingChildIndex"]
    return attrs


def project(
    tree: dict[str, Any],
    *,
    all_nodes: bool = False,
    boxes: bool = False,
    ref: str | None = None,
    search: bool = False,
) -> list[ProjectionNode]:
    children: dict[str | None, list[dict[str, Any]]] = {}
    for node in tree["nodes"]:
        children.setdefault(fact(node, "parent"), []).append(node)

    roots = (
        [node for node in tree["nodes"] if node["ref"] == ref]
        if ref
        else children.get(None, [])
    )
    if ref and not roots:
        raise Fault(
            "stale", "Ref is not in the current snapshot; run snapshot", subject="ref"
        )
    local_names: set[str] = set()
    if ref and not search:
        # Ancestors' displayed name/detail texts; " | " joins device text values.
        pending_names = [(node, frozenset[str]()) for node in roots]
        while pending_names:
            node, shown = pending_names.pop()
            name = node["view"]["name"]
            if not any(f" | {name} | " in f" | {text} | " for text in shown):
                local_names.add(node["ref"])
                node = {**node, "view": {**node["view"], "nameConsumed": False}}
            displayed = attributes(node, boxes=boxes)
            shown |= {displayed[k] for k in ("name", "detail") if k in displayed}
            pending_names.extend(
                (child, shown) for child in children.get(node["ref"], [])
            )
    elements: list[ProjectionNode] = []
    show_offscreen = (
        all_nodes or search or bool(ref and fact(roots[0], "visible") is False)
    )
    pending: list[
        tuple[dict[str, Any], list[ProjectionNode], list[ProjectionNode] | None]
    ] = [(node, elements, None) for node in reversed(roots)]
    while pending:
        node, destination, nested = pending.pop()
        # None schedules children; a list means all children have been projected.
        if nested is None:
            nested = []
            pending.append((node, destination, nested))
            pending.extend(
                (child, nested, None)
                for child in reversed(children.get(node["ref"], []))
            )
            continue
        if not show_offscreen and fact(node, "visible") is False:
            destination.extend(nested)
            continue
        if node["ref"] in local_names:
            node = {**node, "view": {**node["view"], "nameConsumed": False}}
        attrs = attributes(node, boxes=boxes, search=search)
        role = node["view"]["role"]
        if not attrs:
            destination.extend(nested)
            continue
        element = ProjectionNode(
            node["ref"], role, attrs, nested, is_target(node), fact(node, "windowId")
        )
        destination.append(element)
    return elements


def folded(value: str) -> str:
    return " ".join(
        "".join(
            " " if unicodedata.category(char) == "Pd" else char
            for char in unicodedata.normalize("NFKC", value).casefold()
        ).split()
    )


def matched_nodes(tree: dict[str, Any], refs: list[str]) -> list[ProjectionNode]:
    if (
        not isinstance(refs, list)
        or not refs
        or any(not isinstance(ref, str) for ref in refs)
    ):
        raise Fault(
            "captureMismatch", "A successful node wait requires its actual matched refs"
        )
    by_ref = {node["ref"]: node for node in tree["nodes"]}
    included: set[str] = set()
    pending = list(refs)
    while pending:
        ref = pending.pop()
        if ref in included:
            continue
        if ref not in by_ref:
            raise Fault(
                "captureMismatch",
                "Wait matched node or ancestor is absent "
                "from the returned observation: " + ref,
            )
        included.add(ref)
        if parent := fact(by_ref[ref], "parent"):
            pending.append(parent)
    return project(
        {**tree, "nodes": [node for node in tree["nodes"] if node["ref"] in included]},
        search=True,
    )


def find(elements: list[ProjectionNode], query: str) -> list[ProjectionNode]:
    needles = {folded(value) for value in query_forms(query)}
    found: list[ProjectionNode] = []

    deeper_matches: set[str | None] = set()
    for element, _ in reversed(list(walk(elements))):
        values = (
            folded(value)
            for key, value in element.attributes.items()
            if key in ("name", "value", "detail", "stateDescription", "id")
        )
        descendant_match = any(
            child.key in deeper_matches for child in element.children
        )
        own_match = any(needle in value for value in values for needle in needles)
        if own_match and not descendant_match:
            found.append(element)
        if own_match or descendant_match:
            deeper_matches.add(element.key)
    return list(reversed(found))


def window(observation: dict[str, Any]) -> dict[str, Any]:
    scope = (observation.get("tree") or {}).get("scope", [])
    if len(scope) != 1:
        return {}
    return next(
        (
            value
            for value in (observation.get("windows") or {}).get("windows", [])
            if value["id"] == scope[0]["window"]
        ),
        {},
    )


def app_title(observation: dict[str, Any], selected: dict[str, Any]) -> tuple[str, str]:
    scope = (observation.get("tree") or {}).get("scope", [])
    app = scope[0].get("package") if len(scope) == 1 else ""
    return app or "", selected.get("title") or ""


def screen(
    observation: dict[str, Any],
    elements: list[ProjectionNode],
    *,
    full_windows: bool = False,
    boxes: bool = False,
) -> list[ProjectionNode]:
    tree = observation.get("tree")
    directory = observation.get("windows")
    selected = window(observation)
    app, title = app_title(observation, selected)
    attrs: dict[str, Any] = {"app": app} if tree is not None else {}
    if selected.get("title") is not None:
        attrs["title"] = title
    if directory is not None:
        attrs["keyboard"] = directory["keyboard"]
        if len(directory.get("windows", [])) == 1 and not full_windows:
            content = directory["windows"][0].get("content", {}).get("state")
            if content is not None and content not in {"full", "notRead"}:
                attrs["content"] = content
    if selected.get("titleTruncated"):
        attrs["titleIncomplete"] = True
    display = (tree or {}).get("display") or {}
    if display.get("keyguardShowing") is True or display.get("deviceLocked") is True:
        attrs["mainLocked"] = True
    if display.get("interactive") is False:
        attrs["mainInteractive"] = False
    if display.get("displayState") == 1 and display.get("displayId") is not None:
        attrs["displayOff"] = f"display{display['displayId']}"
    if tree is None or tree.get("partial") or selected.get("titleTruncated"):
        attrs["unreadable"] = True
    records = [ProjectionNode(None, "screen", attrs)]
    scopes = {value["window"]: value for value in (tree or {}).get("scope", [])}
    windows = (directory or {}).get("windows", [])
    for value in windows:
        if len(windows) == 1 and not full_windows:
            continue
        if (
            not full_windows
            and value["id"] not in scopes
            and narrow_edge_window(value, tree)
        ):
            continue
        facts = {
            key: value[key]
            for key in ("id", "displayId", "type", "layer", "title")
            if value.get(key) is not None
        }
        if value.get("titleTruncated"):
            facts["titleIncomplete"] = True
        if value.get("id") == selected.get("id") and facts.get("title"):
            del facts["title"]
        for key in ("active", "focused"):
            if key in value and value[key] is not False:
                facts[key] = value[key]
        content = value["content"]
        facts["content"] = content["state"]
        if content.get("packageName") is not None:
            facts["packageName"] = content["packageName"]
        if value["id"] in scopes:
            facts["selected"] = True
        if boxes and value.get("bounds") is not None:
            facts["box"] = value["bounds"]
        if not full_windows:
            facts = without_defaults(
                facts,
                {
                    "displayId": (tree or {})
                    .get("source", {})
                    .get("target", {})
                    .get("displayId"),
                    "type": "application",
                    "layer": 0,
                    "packageName": app,
                },
            )
            facts.pop("box", None)
        records.append(ProjectionNode(None, "window", facts))
    listed = {value["id"] for value in (directory or {}).get("windows", [])}
    records.extend(
        ProjectionNode(None, "scope", scope)
        for window_id, scope in scopes.items()
        if window_id not in listed
    )
    recent = (directory or {}).get("recentEvents")
    for event in (recent or {}).get("events", []):
        if event.get("kind") != "toast":
            continue
        text = event.get("text") or [event.get("description")]
        if any(text):
            records.append(ProjectionNode(None, "toast", {"text": text}))
    for kind, artifact in observation["artifacts"].items():
        if kind == "image" and artifact["state"] == "not requested":
            continue
        if artifact["state"] != "available" or artifact.get("deliveryError"):
            records.append(ProjectionNode(None, "artifact", {"kind": kind, **artifact}))
    records.extend(content_sections(tree, elements))
    return records


def narrow_edge_window(window: dict[str, Any], tree: dict[str, Any] | None) -> bool:
    display = (tree or {}).get("display", {})
    width, height = display.get("width"), display.get("height")
    bounds = window.get("bounds")
    if (
        window.get("type") != "system"
        or window["content"]["state"] != "notRead"
        or not width
        or not height
        or bounds is None
    ):
        return False
    left, top, right, bottom = bounds
    return bool(
        0 < bottom - top <= height / 8
        and 0 <= left < right <= width
        and (top == 0 or bottom == height)
    )


def content_sections(
    tree: dict[str, Any] | None, elements: list[ProjectionNode]
) -> list[ProjectionNode]:
    scopes = {item["window"]: item for item in (tree or {}).get("scope", [])}
    if len(scopes) <= 1:
        return elements
    result = []
    previous = None
    for element in elements:
        if element.window_id is not None and element.window_id != previous:
            result.append(
                ProjectionNode(
                    None,
                    "content",
                    dict(scopes[element.window_id]),
                )
            )
            previous = element.window_id
        result.append(element)
    return result


def metadata(
    *,
    source: dict[str, Any],
    snapshot_facts: dict[str, Any],
    image: dict[str, Any] | None,
) -> dict[str, Any]:
    result = {
        "source": without_defaults(
            source, {"snapshotCached": False, "snapshotBeforeAction": False}
        ),
        "snapshotFacts": snapshot_facts,
    }
    if image is not None:
        result["image"] = image
    return result


MAX_INDENT_SPACES = 16


def json_value(value: Any) -> str:
    # Keep readable Unicode, escape unpaired surrogates for UTF-8, and keep
    # Unicode line separators inside their JSON string on the same record line.
    encoded = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    return "".join(
        f"\\u{ord(char):04x}"
        if 0xD800 <= ord(char) <= 0xDFFF or char in "\x85\u2028\u2029"
        else char
        for char in encoded
    )


def node_line(node: ProjectionNode, depth: int) -> str:
    indent = " " * min(depth, MAX_INDENT_SPACES)
    attributes = node.attributes
    if depth > MAX_INDENT_SPACES:
        attributes = {"depth": depth, **attributes}
    fields = [node.role]
    if node.key is not None and "ref" in attributes:
        fields.append(attributes["ref"])
    if node.key is not None and "name" in attributes:
        fields.append(json_value(attributes["name"]))
    for key, value in attributes.items():
        if node.key is not None and key in {"ref", "name"}:
            continue
        if key == "actions" and value:
            for action in value:
                if isinstance(action, str):
                    fields.append("+" + action)
                elif "name" in action and "label" in action:
                    fields.append(
                        "+" + action["name"] + "=" + json_value(action["label"])
                    )
                elif "label" in action:
                    fields.append("action-label=" + json_value(action["label"]))
                else:
                    fields.append("action-name=" + json_value(action["name"]))
        else:
            fields.append(key if value is True else key + "=" + json_value(value))
    return indent + " ".join(fields) + "\n"


def omission(
    nodes: int, reason: str, ref: str | None = None, window_id: int | None = None
) -> ProjectionNode:
    facts: dict[str, Any] = {
        "reason": reason,
        "nodes": nodes,
        "read": "snapshot --cached",
    }
    if ref is not None:
        facts["ref"] = ref
        facts["read"] = "snapshot " + ref
    return ProjectionNode(None, "omission", facts, window_id=window_id)


def reading_view(
    elements: list[ProjectionNode],
    *,
    matches: list[ProjectionNode] | None = None,
    context: int = 0,
    depth: int | None = None,
    interactive: bool = False,
    max_chars: int | None = None,
) -> list[ProjectionNode]:
    if matches is None and depth is None and not interactive and max_chars is None:
        return elements
    indexed = list(walk(elements))
    parents: dict[str | None, ProjectionNode | None] = {}
    siblings: dict[str | None, tuple[list[ProjectionNode], int]] = {}
    for parent in [None, *(element for element, _ in indexed)]:
        children = elements if parent is None else parent.children
        for position, child in enumerate(children):
            parents[child.key] = parent
            siblings[child.key] = children, position

    def include_ancestors(node: ProjectionNode, kept: set[str | None]) -> None:
        current: ProjectionNode | None = node
        while current is not None and current.key not in kept:
            kept.add(current.key)
            current = parents[current.key]

    selected = {element.key for element, _ in indexed}
    context_keys: set[str | None] = set()
    if matches is not None:
        selected = set()
        for match in matches:
            family, index = siblings[match.key]
            for neighbor in family[max(0, index - context) : index + context + 1]:
                if neighbor.window_id != match.window_id:
                    continue
                include_ancestors(neighbor, selected)
                if neighbor is not match:
                    nearby = {node.key for node, _ in walk([neighbor])}
                    selected.update(nearby)
                    context_keys.update(nearby)
    query_selected = selected
    if interactive:
        targets: set[str | None] = set()
        for element, _ in indexed:
            if element.key in selected and element.target:
                include_ancestors(element, targets)
        selected = selected & targets

    def merge_omissions(nodes: list[ProjectionNode]) -> list[ProjectionNode]:
        merged: list[ProjectionNode] = []
        for node in nodes:
            if (
                merged
                and node.role == "omission"
                and merged[-1].role == "omission"
                and node.attributes["reason"] == merged[-1].attributes["reason"]
                and node.window_id == merged[-1].window_id
            ):
                previous = merged.pop()
                merged.append(
                    omission(
                        previous.attributes["nodes"] + node.attributes["nodes"],
                        node.attributes["reason"],
                        ref=previous.attributes.get("ref")
                        or node.attributes.get("ref"),
                        window_id=node.window_id,
                    )
                )
            else:
                merged.append(node)
        return merged

    sizes: dict[str | None, int] = {}
    projected: dict[str | None, list[ProjectionNode]] = {}
    preserved_paths = context_keys | {node.key for node in matches or []}
    for element, level in reversed(indexed):
        sizes[element.key] = 1 + sum(sizes[child.key] for child in element.children)
        if depth is not None and level > depth:
            reason = "depth"
        elif matches is not None and element.key not in query_selected:
            reason = "find"
        elif element.key not in selected:
            reason = "interactive"
        else:
            reason = None
        if reason is not None:
            projected[element.key] = [
                omission(
                    sizes[element.key],
                    reason,
                    element.attributes.get("ref"),
                    element.window_id,
                )
            ]
        else:
            children = merge_omissions(
                [node for child in element.children for node in projected[child.key]]
            )
            shell = (
                matches is not None
                and element.role in {"item", "text"}
                and not element.target
                and element.key not in preserved_paths
                and element.attributes.keys() <= {"ref", "offscreen"}
            )
            projected[element.key] = (
                children
                if shell
                else [
                    ProjectionNode(
                        element.key,
                        element.role,
                        element.attributes,
                        children,
                        element.target,
                        element.window_id,
                    )
                ]
            )
    result = merge_omissions(
        [node for element in elements for node in projected[element.key]]
    )
    if interactive:
        omitted = sum(
            node.attributes["nodes"]
            for node, _ in walk(result)
            if node.role == "omission" and node.attributes["reason"] == "interactive"
        )

        def remove_interactive_omissions(nodes: list[ProjectionNode]) -> None:
            nodes[:] = [
                node
                for node in nodes
                if node.role != "omission" or node.attributes["reason"] != "interactive"
            ]
            for node in nodes:
                remove_interactive_omissions(node.children)

        remove_interactive_omissions(result)
        if omitted:
            result.append(ProjectionNode(None, "omission", {"nodes": omitted}))
    if max_chars is None:
        return result
    # The budget covers complete node lines. Metadata and omission records remain
    # readable even when a single attribute cannot fit.
    displayed = list(walk(result))
    used = 0
    cutoff = len(displayed)
    for index, (element, level) in enumerate(displayed):
        if element.role == "omission":
            continue
        used += len(node_line(element, level))
        if used > max_chars:
            cutoff = index
            break
    if cutoff == len(displayed):
        return result
    remaining = displayed[cutoff:]
    omitted = sum(
        element.attributes["nodes"] if element.role == "omission" else 1
        for element, _ in remaining
    )
    first, _ = remaining[0]
    tail = omission(omitted, "max-chars", first.attributes.get("ref"))
    roots: list[ProjectionNode] = []
    ancestors: list[ProjectionNode] = []
    for element, level in displayed[:cutoff]:
        copied = ProjectionNode(
            element.key,
            element.role,
            element.attributes,
            target=element.target,
            window_id=element.window_id,
        )
        del ancestors[level:]
        if ancestors:
            ancestors[-1].children.append(copied)
        else:
            roots.append(copied)
        ancestors.append(copied)
    # This record describes the remaining traversal, including later root paths.
    roots.append(tail)
    return roots


def render(elements: list[ProjectionNode]) -> str:
    return "".join(node_line(element, depth) for element, depth in walk(elements))


def observation_nodes(
    tree: dict[str, Any],
    *,
    all_nodes: bool = False,
    boxes: bool = False,
    ref: str | None = None,
    query: str | None = None,
    depth: int | None = None,
    interactive: bool = False,
    context: int = 0,
    max_chars: int | None = None,
) -> tuple[list[ProjectionNode], int | None]:
    # Search the complete collected reading fields, including consumed names and
    # IDs. Keep the deepest matches and their ancestor context.
    elements = project(
        tree, all_nodes=all_nodes, boxes=boxes, ref=ref, search=query is not None
    )
    matches = find(elements, query) if query is not None else None
    displayed_matches = matches
    if matches is not None and not all_nodes:
        displayed_matches = matches[:DEFAULT_FIND_MATCHES]
    displayed = reading_view(
        elements,
        matches=displayed_matches,
        context=context,
        depth=depth,
        interactive=interactive,
        max_chars=max_chars,
    )
    if matches is not None:
        displayed_keys = {node.key for node, _ in walk(displayed)}
        shown = sum(node.key in displayed_keys for node in matches)
        summary: dict[str, Any] = {
            "query": query,
            "matches": len(matches),
            "offscreen": sum(
                bool(node.attributes.get("offscreen")) for node in matches
            ),
            "shown": shown,
        }
        if shown < len(matches):
            summary["omittedMatches"] = len(matches) - shown
            summary["read"] = (
                "Repeat this find with --all"
                if not all_nodes and len(matches) > DEFAULT_FIND_MATCHES
                else "Repeat this find with fewer reading filters "
                "or a larger --max-chars"
            )
        if not matches and any(
            "scroll" in node.attributes for node, _ in walk(elements)
        ):
            summary["read"] = (
                "Use scroll-until CONTAINER_REF DIRECTION --max-steps N "
                "with a target selector for uncollected content"
            )
        displayed.insert(0, ProjectionNode(None, "find", summary))
    return displayed, len(matches) if matches is not None else None


def header(metadata: dict[str, Any]) -> str:
    source = metadata.get("source", {})
    facts = dict(metadata.get("snapshotFacts", {}))
    fields = ["androidctl"]
    if "capture" in source:
        fields.append("capture=" + json_value(source["capture"]))
    for key in ("freshRepair", "snapshotCached", "snapshotBeforeAction"):
        if key in source:
            fields.append(key + "=" + json_value(source[key]))
    lines = [" ".join(fields) + "\n"]
    gaps: dict[str, Any] = {}
    if facts.get("partial"):
        gaps["partial"] = True
    missing = len(facts.get("missing", []))
    if missing:
        gaps["missingRecords"] = missing
    for key in ("incompleteParents", "offscreenIncompleteParents"):
        if facts.get(key):
            gaps[key] = facts[key]
    if facts.get("nodeUnavailable"):
        gaps["unavailable"] = len(facts["nodeUnavailable"])
    for key in ("treeProblem", "collectionCutoff"):
        if facts.get(key):
            gaps[key] = facts[key]
    if gaps:
        lines.append("observation " + json_value(gaps) + "\n")
    if "image" in metadata:
        image = metadata["image"]
        lines.append(
            "image "
            + json_value({key: value for key, value in image.items() if key != "shape"})
            + "\n"
        )
    return "".join(lines)
