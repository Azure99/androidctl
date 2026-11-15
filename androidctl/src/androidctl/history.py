from __future__ import annotations

import re
import stat
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import UTC, datetime
from pathlib import Path
from typing import NamedTuple

from . import paths
from .private_files import LifetimeLock, private_directory
from .protocol import Fault
from .user_files import create

MAX_FILES = 150
MAX_BYTES = 20 * 1024 * 1024
FILE_STEM = re.compile(
    r"([0-9]{6,})-[0-9]{8}T[0-9]{12}Z-[\w.-]{1,50}(?:-[\w.-]{1,50})?"
)


class SavedHistory(NamedTuple):
    snapshot_path: Path | None
    image_path: Path | None
    image_error: str | None
    warning: str | None
    snapshot_error: str | None


def scan(root: Path) -> dict[tuple[int, str], dict[Path, int]]:
    groups: dict[tuple[int, str], dict[Path, int]] = {}
    # Include old provenance files so history cleanup can reclaim their space.
    for folder, suffixes in (
        ("snapshots", {".txt", ".xml", ".json", ".source"}),
        ("shots", {".jpg", ".png"}),
    ):
        for path in (root / folder).iterdir():
            match = FILE_STEM.fullmatch(path.stem)
            if match is None or path.suffix not in suffixes:
                continue
            info = path.lstat()
            if stat.S_ISREG(info.st_mode):
                groups.setdefault((int(match[1]), path.stem), {})[path] = info.st_size
    return groups


def within_quota(
    groups: dict[tuple[int, str], dict[Path, int]], files: int, size: int
) -> bool:
    return (
        sum(len(group) for group in groups.values()) + files <= MAX_FILES
        and sum(sum(group.values()) for group in groups.values()) + size <= MAX_BYTES
    )


def safe(value: str) -> str:
    return "".join(
        char if char.isalnum() or char in "_.-" else "_"
        for char in (value or "untitled")
    )[:50]


@contextmanager
def locked(workspace_root: Path, deadline: float) -> Iterator[History]:
    root = workspace_root / ".androidctl"
    hint = "Choose a writable --workspace-root for automatic artifacts."
    for directory in (root, root / "snapshots", root / "shots"):
        try:
            if paths.exists(directory) and not paths.is_dir(directory):
                raise Fault("history", f"Cache path is not a directory: {directory}")
            private_directory(directory, repair_existing=True)
        except Fault as error:
            raise Fault.from_problem(
                error.problem.model_copy(update={"message": f"{error}. {hint}"})
            ) from error
        except OSError as error:
            raise Fault(
                "history",
                f"Cannot prepare cache directory {directory}: {error}. {hint}",
            ) from error
    lock = LifetimeLock(root / "history.lock")
    while not lock.acquire():
        if time.monotonic() >= deadline:
            raise Fault("history", "History is busy within this request budget")
        time.sleep(min(0.02, max(0, deadline - time.monotonic())))
    try:
        if time.monotonic() >= deadline:
            raise Fault("history", "Request budget exhausted before history saving")
        ignore = root / ".gitignore"
        if not paths.exists(ignore):
            create(root, ignore.name, b"*\n")
        yield History(root)
    finally:
        lock.close()


class History:
    """One save owns this store while holding history.lock."""

    def __init__(self, root: Path):
        self.root = root
        self.saved: set[Path] = set()
        self.failures: list[str] = []
        self.attempted: set[Path] = set()

    def make_room(self, files: int, size: int) -> bool:
        groups = scan(self.root)
        retained = {
            key: group
            for key, group in groups.items()
            if self.saved.intersection(group)
        }
        if not within_quota(retained, files, size):
            return False
        for key in sorted(groups):
            if within_quota(groups, files, size):
                break
            if key in retained:
                continue
            group = groups[key]
            for path in list(group):
                if path in self.attempted:
                    continue
                self.attempted.add(path)
                try:
                    path.unlink(missing_ok=True)
                    del group[path]
                except OSError as error:
                    self.failures.append(f"{path}: {error}")
            if not group:
                del groups[key]
        return within_quota(groups, files, size)

    def quota_error(self) -> str:
        if self.failures:
            return "History quota remains occupied. Close handles to retained files."
        return "Artifact and this delivery's retained files exceed the history quota"

    def warning(self) -> str | None:
        if not self.failures:
            return None
        examples = self.failures[:3]
        detail = "; ".join(examples)
        omitted = len(self.failures) - len(examples)
        return (
            f"History cleanup incomplete; retained={len(self.failures)}; {detail}"
            + (f"; omitted={omitted}" if omitted else "")
        )

    def save(
        self,
        payloads: dict[str, bytes | None],
        errors: dict[str, str],
        *,
        app: str,
        suffix: str,
        image_first: bool,
        image_mime: str | None,
        explicit_paths: tuple[Path, ...],
        deadline: float,
        on_saved: Callable[[str, Path], None] | None,
    ) -> SavedHistory:
        groups = scan(self.root)
        # Explicit writes, including failed retained files, precede automatic saves.
        self.saved.update(
            path
            for group in groups.values()
            for path in group
            if any(
                Path(path.name) == Path(explicit.name)
                and path.parent.samefile(explicit.parent)
                for explicit in explicit_paths
            )
        )
        sequence = max((key[0] for key in groups), default=0) + 1
        stamp = datetime.now(UTC).strftime("%Y%m%dT%H%M%S%fZ")
        name = f"{sequence:06d}-{stamp}-{safe(app)}"
        saved: dict[str, Path] = {}
        order = ("image", "snapshot") if image_first else ("snapshot", "image")
        for kind in order:
            payload = payloads[kind]
            if payload is None or kind in errors:
                continue
            if time.monotonic() >= deadline:
                errors[kind] = f"Request budget exhausted before saving {kind} file"
                continue
            if not self.make_room(1, len(payload)):
                errors[kind] = self.quota_error()
                continue
            path = (
                self.root
                / ("snapshots" if kind == "snapshot" else "shots")
                / (name + (suffix if kind == "snapshot" else image_suffix(image_mime)))
            )
            if time.monotonic() >= deadline:
                errors[kind] = f"Request budget exhausted before saving {kind} file"
                continue
            try:
                create(path.parent, path.name, payload)
                saved[kind] = path
                if on_saved is not None:
                    on_saved(kind, path)
            except (Fault, OSError) as error:
                errors[kind] = str(error)
            # A failed write may retain a file; it belongs to this delivery too.
            group = scan(self.root).get((sequence, name), {})
            self.saved.update(group)
        return SavedHistory(
            saved.get("snapshot"),
            saved.get("image"),
            errors.get("image"),
            self.warning(),
            errors.get("snapshot"),
        )


def image_suffix(mime: str | None) -> str:
    if mime == "image/jpeg":
        return ".jpg"
    if mime == "image/png":
        return ".png"
    raise Fault("imageFormat", "Image MIME type must be image/jpeg or image/png")


def save(
    workspace_root: Path,
    body: str | None,
    image_bytes: bytes | None,
    *,
    app: str,
    deadline: float,
    suffix: str = ".txt",
    image_first: bool = False,
    image_mime: str | None = None,
    explicit_paths: tuple[Path, ...] = (),
    on_saved: Callable[[str, Path], None] | None = None,
) -> SavedHistory:
    content = body.encode("utf-8") if body is not None else b""
    payloads = {"snapshot": content if body is not None else None, "image": image_bytes}
    errors: dict[str, str] = {}
    for kind, payload in payloads.items():
        if payload is not None:
            if time.monotonic() >= deadline:
                errors[kind] = f"Request budget exhausted before saving {kind} file"
            elif len(payload) > MAX_BYTES:
                errors[kind] = "Artifact exceeds the history size limit"
    if not explicit_paths and all(
        payload is None or kind in errors for kind, payload in payloads.items()
    ):
        return SavedHistory(
            None, None, errors.get("image"), None, errors.get("snapshot")
        )
    with locked(workspace_root, deadline) as current:
        return current.save(
            payloads,
            errors,
            app=app,
            suffix=suffix,
            image_first=image_first,
            image_mime=image_mime,
            explicit_paths=explicit_paths,
            deadline=deadline,
            on_saved=on_saved,
        )
