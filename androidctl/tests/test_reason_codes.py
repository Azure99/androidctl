import ast
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

PYTHON_FORWARDED = {
    "app.py": {"code"},  # Pairing input, rather than an error.
    "identity.py": {"error.problem.code"},
    "protocol.py": {"code"},
    "transport.py": {"code"},
    "ui_client.py": {
        "issue.get('code', chunk.get('code', 'captureUnavailable'))",
    },
}

# Forwarded problems and serialization-budget placeholders do not mint codes.
KOTLIN_FORWARDED = {
    "ClipboardProjection.kt": {"worst"},
    "NetworkGateway.kt": {"client.rejection"},
    "NotificationProjection.kt": {
        "worstText",
        'notificationDiagnostic(getString("code"))',
    },
    "TreeCollector.kt": {"it"},
    "UiActions.kt": {"limits.first()"},
    "UiCondition.kt": {"code", "limits.first()"},
    "UiDelivery.kt": {'artifact.issue.getString("code")).apply {'},
    "WorkerConnection.kt": {"error.code", 'error.getString("code")'},
}


def python_code_literals(value, path=None):
    if isinstance(value, ast.Constant) and isinstance(value.value, str):
        return {value.value}
    if isinstance(value, ast.IfExp):
        return python_code_literals(value.body, path) | python_code_literals(
            value.orelse, path
        )
    if (
        isinstance(value, ast.Call)
        and isinstance(value.func, ast.Attribute)
        and value.func.attr == "get"
        and len(value.args) == 2
        and isinstance(value.args[0], ast.Constant)
        and value.args[0].value == "code"
        and (
            path is None
            or isinstance(value.func.value, ast.Name)
            and value.func.value.id == "welcome"
        )
    ):
        return python_code_literals(value.args[1], path)
    if path is not None:
        raise AssertionError(
            f"Review dynamic reason code: {path}:{value.lineno}: {ast.unparse(value)}"
        )
    return set()


def python_reason_codes():
    codes = set()
    for path in (ROOT / "androidctl/src/androidctl").rglob("*.py"):
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            value = None
            if isinstance(node, ast.Call):
                name = (
                    node.func.id
                    if isinstance(node.func, ast.Name)
                    else getattr(node.func, "attr", None)
                )
                if name in {"Fault", "TransportFailure"} and node.args:
                    value = node.args[0]
                elif name in {"Fault", "TransportFailure", "Problem", "decode_chunk"}:
                    value = next(
                        (item.value for item in node.keywords if item.arg == "code"),
                        None,
                    )
            elif isinstance(node, ast.Dict):
                value = next(
                    (
                        item
                        for key, item in zip(node.keys, node.values, strict=True)
                        if isinstance(key, ast.Constant) and key.value == "code"
                    ),
                    None,
                )
            if value is not None:
                if not isinstance(value, ast.Constant):
                    forwarded = PYTHON_FORWARDED.get(path.name, set())
                    assert ast.unparse(value) in forwarded, (
                        f"Review dynamic reason code: {path}:{value.lineno}"
                    )
                codes.update(python_code_literals(value))
            # connection_fault selects its code before constructing Fault(code, ...).
            if (
                path.name == "transport.py"
                and isinstance(node, ast.Assign)
                and any(
                    isinstance(item, ast.Name) and item.id == "code"
                    for item in node.targets
                )
            ):
                codes.update(python_code_literals(node.value, path))
    return codes


def kotlin_reason_codes():
    codes = set()
    constructors = re.compile(
        r'(?<!class )\bRejected\(\s*([^,]+)|"code"\s+to\s*([^,\n]+)'
        r'|\bput\("code",\s*([^,\n]+)'
    )
    finite_expressions = (
        r'if \([^)]*\) "([A-Za-z][A-Za-z0-9]*)" else "([A-Za-z][A-Za-z0-9]*)"',
        r'\(rejected\?\.code \?: "([A-Za-z][A-Za-z0-9]*)"\)',
        r'issue\?\.text\("code"\) \?: "([A-Za-z][A-Za-z0-9]*)"',
        # The root-state expression also has a literal fallback.
        r'\(failed\?\.entry\?\.text\("state"\) \?: "([A-Za-z][A-Za-z0-9]*)"\)',
    )
    directory = ROOT / "android/app/src/main/java/com/rainng/androidctl"
    for path in directory.rglob("*.kt"):
        source = path.read_text(encoding="utf-8")
        for match in constructors.finditer(source):
            value = (match[1] or match[2] or match[3]).strip()
            if match[3] is not None:
                value = value.removesuffix(")").rstrip()
            while value.endswith(")") and value.count(")") > value.count("("):
                value = value[:-1].rstrip()
            # A line ending alone does not terminate a Kotlin expression.
            complete = (
                match[1] is not None
                or match[3] is not None
                and match[3].rstrip().endswith(")")
                or source[match.end() : match.end() + 1] == ","
            )
            literal = (
                re.fullmatch(r'"([A-Za-z][A-Za-z0-9]*)"', value) if complete else None
            )
            if literal:
                codes.add(literal[1])
                continue
            for pattern in finite_expressions:
                finite = re.fullmatch(pattern, value) if complete else None
                if finite:
                    codes.update(finite.groups())
                    break
            else:
                assert value in KOTLIN_FORWARDED.get(path.name, set()), (
                    f"Review dynamic reason-code construction: {path}: {value}"
                )
        if path.name == "NetworkGateway.kt":
            rejection = re.search(
                r"val rejection\s*=\s*when\s*\{(.*?)\n\s*}", source, re.S
            )
            assert rejection, "Locate the Gateway handshake rejection producer"
            for line in rejection[1].splitlines():
                if not line.strip():
                    continue
                branch = re.fullmatch(
                    r'\s*.+?\s*->\s*(?:"([A-Za-z][A-Za-z0-9]*)"|null)\s*', line
                )
                assert branch, f"Review dynamic reason code: {path}: {line.strip()}"
                if branch[1] is not None:
                    codes.add(branch[1])
    return codes


def test_source_reason_codes_are_registered_bidirectionally():
    rows = json.loads((ROOT / "contract/reason-codes.json").read_text(encoding="utf-8"))
    registered = {row["code"] for row in rows}
    assert len(registered) == len(rows), "Register each reason code only once"
    categories = {
        "done",
        "adjust",
        "observe",
        "alternative",
        "retry",
        "prepare",
        "user",
        "verify",
        "report",
        "internal",
    }
    for row in rows:
        assert row["category"] in categories, f"Unknown next-action category: {row}"
    constructed = python_reason_codes() | kotlin_reason_codes()
    assert constructed == registered, (
        f"Unregistered source codes: {sorted(constructed - registered)}; "
        f"codes without a source producer: {sorted(registered - constructed)}"
    )
