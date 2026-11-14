"""Construction and static checks for the open command's activity request."""

import re
from typing import Any

from .protocol import Fault

INTENT_FIELDS = {
    "action",
    "data",
    "mimeType",
    "categories",
    "component",
    "package",
    "grantReadUriPermission",
}
PACKAGE = re.compile(r"[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)*")


def validate(args: dict[str, Any]) -> None:
    if "moveExisting" in args and type(args["moveExisting"]) is not bool:
        raise Fault("arguments", "moveExisting must be a boolean")
    forms = args.keys() & {"package", "url", "intent"}
    if not forms or ("package" in forms and len(forms) != 1):
        raise Fault(
            "arguments",
            "Use a launcher package alone, --url URL or typed intent; "
            "for example, androidctl open com.android.settings or "
            "androidctl open --url https://example.com",
        )
    if "intent" not in args:
        return
    intent = args["intent"]
    if not isinstance(intent, dict) or not intent or intent.keys() - INTENT_FIELDS:
        raise Fault("arguments", "Intent must contain supported activity fields")
    if "url" in args and intent.keys() & {"action", "data"}:
        raise Fault(
            "arguments",
            "--url supplies VIEW data; use --data with an explicit action: "
            "androidctl open --action android.intent.action.VIEW --data https://example.com",
        )
    for field in ("action", "data", "mimeType", "component", "package"):
        if field in intent and (
            not isinstance(intent[field], str) or not intent[field]
        ):
            example = {
                "action": "--action android.intent.action.VIEW",
                "data": "--data https://example.com",
                "mimeType": "--mime-type text/plain",
                "component": "--component com.android.settings/.Settings",
                "package": "--package com.android.settings",
            }[field]
            raise Fault(
                "arguments",
                f"Intent {field} must be a nonempty string; for example, {example}",
            )
    if "package" in intent and PACKAGE.fullmatch(intent["package"]) is None:
        raise Fault(
            "arguments",
            "Intent package must be a valid package name; "
            "for example, --package com.android.settings",
        )
    if "component" in intent:
        package, slash, activity = intent["component"].partition("/")
        if (
            not slash
            or not activity
            or "/" in activity
            or PACKAGE.fullmatch(package) is None
        ):
            raise Fault(
                "arguments",
                "Intent component must be PACKAGE/ACTIVITY; "
                "for example, --component com.android.settings/.Settings",
            )
        if "package" in intent and package != intent["package"]:
            raise Fault(
                "arguments",
                "Intent component must belong to the restricted package; "
                "for example, --package com.android.settings "
                "--component com.android.settings/.Settings",
            )
    categories = intent.get("categories", [])
    if not isinstance(categories, list) or any(
        not isinstance(item, str) or not item for item in categories
    ):
        raise Fault(
            "arguments",
            "Intent categories must be nonempty strings; "
            "for example, --category android.intent.category.DEFAULT",
        )
    if (
        "grantReadUriPermission" in intent
        and type(intent["grantReadUriPermission"]) is not bool
    ):
        raise Fault("arguments", "grantReadUriPermission must be a boolean")


def request_facts(args: dict[str, Any]) -> dict[str, Any]:
    """Keep the caller's intent distinct from resolution without echoing payloads."""
    fields = {key: args[key] for key in ("package", "url") if key in args}
    fields.update(args.get("intent", {}))
    facts: dict[str, Any] = {}
    for key, value in fields.items():
        if isinstance(value, str):
            if len(value) <= 256:
                facts[key] = value
            else:
                facts[key + "Summary"] = _text_summary(value)
    if "intent" in args:
        facts["categoryCount"] = len(fields.get("categories", []))
        if fields.get("categories"):
            facts["categories"] = [
                item if len(item) <= 256 else _text_summary(item)
                for item in fields["categories"][:8]
            ]
            facts["categoriesOmitted"] = max(0, facts["categoryCount"] - 8)
        facts["grantReadUriPermission"] = fields.get("grantReadUriPermission", False)
    return facts


def _text_summary(value: str) -> dict[str, Any]:
    return {
        "preview": value[:256],
        "length": len(value),
        "omitted": len(value) - 256,
        "unit": "codepoints",
    }
