"""Static syntax for explicit keys; character mapping belongs to Android."""

from typing import Any

from .protocol import Fault

KEYS = {
    "enter",
    "tab",
    "del",
    "escape",
    "left",
    "right",
    "up",
    "down",
    "move-home",
    "move-end",
    "forward-del",
    "a",
    "c",
    "v",
    "x",
    "y",
    "z",
}
MODIFIERS = {"ctrl", "alt", "shift"}


def validate_chord(value: str) -> None:
    normalized = value.lower()
    if len(value) == 1 and value != normalized and normalized in KEYS:
        raise Fault(
            "arguments",
            f"{value} is ambiguous; use androidctl key {normalized} or "
            f"androidctl key shift+{normalized}",
            argument="key",
        )
    tokens = normalized.split("+")
    modifiers = tokens[:-1]
    if (
        tokens[-1] not in KEYS
        or any(token not in MODIFIERS for token in modifiers)
        or len(set(modifiers)) != len(modifiers)
    ):
        raise Fault(
            "arguments",
            "Use one supported editing key with distinct ctrl/alt/shift modifiers; "
            "for example, androidctl key enter or androidctl key ctrl+a",
            argument="key",
        )


def validate(command: str, args: dict[str, Any]) -> None:
    if command not in {"key", "type"}:
        return
    if "selector" in args:
        raise Fault("arguments", "Key and type accept only an optional explicit REF")
    if "ref" not in args and args.get("scope"):
        raise Fault(
            "arguments",
            "Scoped key or type requires a REF; add e15 before TEXT for type "
            "or after KEY for key, or omit scope: androidctl type hello",
            argument="scope",
        )
    if command == "key":
        validate_chord(args["key"])
    elif not isinstance(args.get("value"), str):
        raise Fault(
            "arguments",
            "Use type [REF] TEXT; for example, "
            "androidctl type hello or androidctl type e15 hello",
        )
