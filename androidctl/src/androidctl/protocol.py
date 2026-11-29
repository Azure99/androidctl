from __future__ import annotations

import base64
from importlib.metadata import version
from traceback import format_exception_only
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel

VERSION = version("androidctl")
MAX_MESSAGE = 256 * 1024
REQUEST_JSON_BYTES = 96 * 1024
REPLY_JSON_BYTES = 192 * 1024
CHUNK_BYTES = 32 * 1024
UI_CHUNK_BYTES = 64 * 1024
MAX_CONNECTIONS = 16
PAIRING_NAME_UNITS = 100
TREE_BYTES = 8 * 1024 * 1024
IMAGE_BYTES = 8 * 1024 * 1024
OUTPUT_BYTES = 128 * 1024
MAX_RUN_MS = 600000
RECENT_JOBS = 64
CONNECT_SECONDS = 5.0
RPC_SECONDS = 10.0
LOCAL_JOB_PREFIX = "t"
UNCERTAIN_EXIT = 3
NOTIFICATION_READS = {"notifications.list", "notifications.get"}
CLIPBOARD_COMMANDS = {"clipboard.get", "clipboard.set", "clipboard.clear"}
READ_ONLY_COMMANDS = {
    "clipboard.get",
    "snapshot",
    "find",
    "locate",
    "wait",
    "screenshot",
} | NOTIFICATION_READS


class WireModel(BaseModel):
    model_config = ConfigDict(
        alias_generator=to_camel, populate_by_name=True, extra="forbid"
    )

    def wire(self) -> dict[str, Any]:
        return self.model_dump(mode="json", by_alias=True, exclude_none=True)


class Problem(WireModel):
    code: str
    message: str
    argument: str | None = None
    subject: str | None = None
    stage: str | None = None
    diagnostic_truncated: bool | None = None


class Result(WireModel):
    command: str
    result: Literal["done", "failed", "not sent", "UNKNOWN", "still running"]
    reason: str | None = None
    data: dict[str, Any] = Field(default_factory=dict)
    error: Problem | None = None
    exit: int | None = None

    # ui.read can fail after a successful action. Keep that rejection local to
    # the receipt without replacing the action's own result or error.
    _attachment_release: Problem | None = None

    def record_attachment_rejection(self, problem: Problem) -> None:
        if problem.code == "sessionReleased":
            self._attachment_release = problem

    @property
    def session_released(self) -> bool:
        if self._attachment_release is not None:
            return True
        if self.result != "done":
            return self.error is not None and self.error.code == "sessionReleased"
        if self.command != "status":
            return False
        session = self.data.get("session")
        return isinstance(session, dict) and session.get("callerState") == "released"

    def set_exit(self, code: int) -> None:
        self.exit = code

    def exit_code(self) -> int:
        code = (
            self.exit
            if self.exit is not None
            else {
                "done": 0,
                "failed": 1,
                "not sent": 2,
                "UNKNOWN": UNCERTAIN_EXIT,
                "still running": 4,
            }[self.result]
        )
        return 1 if code == 0 and self.data.get("deliveryError") else code

    def local_close_failed(self, error: BaseException) -> None:
        self.data["localCloseError"] = str(error) or type(error).__name__
        self.set_exit(UNCERTAIN_EXIT)

    def delivery_failed(self, error: BaseException) -> None:
        detail = "".join(format_exception_only(error)).strip()
        self.data["deliveryError"] = "; ".join(
            filter(None, (self.data.get("deliveryError"), detail))
        )


class Fault(Exception):
    def __init__(
        self,
        code: str,
        message: str,
        stage: str | None = None,
        *,
        argument: str | None = None,
        subject: str | None = None,
    ):
        super().__init__(message)
        self.problem = Problem(
            code=code, message=message, stage=stage, argument=argument, subject=subject
        )

    @classmethod
    def from_problem(cls, problem: Problem) -> Fault:
        failure = cls(problem.code, problem.message, problem.stage)
        failure.problem = problem
        return failure


class TransportFailure(Fault):
    """The request may have arrived; a missing reply never permits resending it."""


def is_local_transfer(identifier: str) -> bool:
    return identifier.startswith(LOCAL_JOB_PREFIX)


def decode_chunk(
    encoded: str,
    offset: int,
    size: int,
    *,
    code: str,
    chunk_bytes: int = CHUNK_BYTES,
) -> bytes:
    try:
        chunk = base64.b64decode(encoded, validate=True)
    except ValueError as error:
        raise Fault(code, "Invalid base64 chunk") from error
    if (
        len(chunk) > chunk_bytes
        or offset + len(chunk) > size
        or not chunk
        and offset < size
    ):
        raise Fault(code, "Invalid chunk length")
    return chunk


def completed(
    command: str, data: dict[str, Any] | None = None, reason: str | None = None
) -> Result:
    return Result(command=command, result="done", data=data or {}, reason=reason)


def rejected(command: str, fault: Fault) -> Result:
    return Result(
        command=command, result="not sent", reason=str(fault), error=fault.problem
    )


def uncertain(command: str, fault: Fault, data: dict[str, Any] | None = None) -> Result:
    return Result(
        command=command,
        result="UNKNOWN",
        reason=str(fault),
        data=data or {},
        error=fault.problem,
    )


def request_failure(
    command: str, fault: Fault, data: dict[str, Any] | None = None
) -> Result:
    result = (
        uncertain(command, fault)
        if isinstance(fault, TransportFailure)
        else rejected(command, fault)
    )
    if data is not None:
        result.data.update(data)
    return result
