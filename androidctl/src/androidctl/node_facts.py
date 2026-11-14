"""Defaults and action names checked against the shared device wire contract."""

from typing import Any

DEFAULTS: dict[str, Any] = {
    "packageName": None,
    "className": None,
    "resourceId": None,
    "text": None,
    "description": None,
    "hint": None,
    "roleDescription": None,
    "paneTitle": None,
    "tooltipText": None,
    "chromeRole": None,
    "targetUrl": None,
    "error": None,
    "stateDescription": None,
    "collectionInfo": None,
    "collectionItemInfo": None,
    "rangeInfo": None,
    "contentInvalid": False,
    "showingHintText": False,
    "editable": False,
    "isMultiLine": False,
    "clickable": False,
    "longClickable": False,
    "scrollable": False,
    "focused": False,
    "password": False,
    "checkable": False,
    "selected": False,
    "heading": False,
    "dataSensitive": False,
    "enabled": True,
    "visible": True,
    "checked": "false",
    "drawingOrder": 0,
    "unavailable": [],
}

ACTION_NAMES = {
    1: "focus",
    2: "clear-focus",
    4: "select",
    8: "clear-selection",
    16: "click",
    32: "long-click",
    4096: "scroll-forward",
    8192: "scroll-backward",
    16384: "copy",
    32768: "paste",
    65536: "cut",
    131072: "set-selection",
    262144: "expand",
    524288: "collapse",
    1048576: "dismiss",
    2097152: "fill",
    16908342: "show-on-screen",
    16908344: "scroll-up",
    16908345: "scroll-left",
    16908346: "scroll-down",
    16908347: "scroll-right",
    16908348: "context-click",
    16908349: "set-progress",
    16908358: "page-up",
    16908359: "page-down",
    16908360: "page-left",
    16908361: "page-right",
    16908372: "ime",
    16908383: "set-extended-selection",
}


def fact(node: dict[str, Any], field: str) -> Any:
    return node.get(field, DEFAULTS.get(field))


def action_name(identifier: int) -> str:
    return ACTION_NAMES.get(identifier, f"action-{identifier:x}")
