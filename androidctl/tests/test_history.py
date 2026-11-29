import ctypes
import json
import multiprocessing
import os
import re
import subprocess
import sys
import time
from concurrent.futures import ProcessPoolExecutor
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace

import pytest

from androidctl import history, private_files, ui_view, user_files
from androidctl.cli_options import CliOptions
from androidctl.private_files import LifetimeLock, check_private, private_directory
from androidctl.protocol import Fault, Problem, Result
from ui_test_support import deliver_and_print, observation, parse_result_line, tree


def test_automatic_history_names_use_app_without_screen_title(tmp_path):
    saved = history.save(
        tmp_path,
        'screen {"title":"Cart"}\n',
        b"PNG",
        app="shop /账单",
        deadline=time.monotonic() + 5,
        image_mime="image/png",
    )
    assert saved.snapshot_error is None
    assert saved.image_error is None
    assert saved.warning is None
    assert re.fullmatch(
        r"000001-[0-9]{8}T[0-9]{12}Z-shop__账单", saved.snapshot_path.stem
    )
    assert saved.image_path.stem == saved.snapshot_path.stem


def test_body_write_failure_does_not_prevent_independent_image_save(
    tmp_path, monkeypatch
):
    original = history.create

    def failing_body(directory, name, content):
        if name.endswith(".txt"):
            raise OSError("Body storage failed")
        return original(directory, name, content)

    monkeypatch.setattr(history, "create", failing_body)
    saved = history.save(
        tmp_path,
        "<screen/>",
        b"PNG",
        app="app",
        deadline=time.monotonic() + 5,
        image_mime="image/png",
    )
    assert saved.snapshot_path is None
    assert saved.snapshot_error == "Body storage failed"
    assert saved.image_path.read_bytes() == b"PNG"
    assert saved.image_error is None


@pytest.mark.parametrize("image_first", [False, True])
def test_history_quota_keeps_this_delivery_primary_artifact(
    tmp_path, monkeypatch, image_first
):
    monkeypatch.setattr(history, "MAX_BYTES", 10)
    old = history.save(
        tmp_path,
        "xy",
        None,
        app="app",
        deadline=time.monotonic() + 5,
    )
    saved = history.save(
        tmp_path,
        "body!!",
        b"PNG!!!",
        app="app",
        deadline=time.monotonic() + 5,
        image_first=image_first,
        image_mime="image/png",
    )
    if image_first:
        assert saved.image_path.read_bytes() == b"PNG!!!"
        assert saved.snapshot_path is None
        assert "this delivery's retained files exceed" in saved.snapshot_error
        assert "Close handles" not in saved.snapshot_error
    else:
        assert saved.snapshot_path.read_bytes() == b"body!!"
        assert saved.image_path is None
        assert "this delivery's retained files exceed" in saved.image_error
        assert "Close handles" not in saved.image_error
    assert old.snapshot_path.read_bytes() == b"xy"


def test_unstorable_body_does_not_reclaim_history_or_prevent_image(
    tmp_path, monkeypatch
):
    monkeypatch.setattr(history, "MAX_BYTES", 10)
    old = history.save(
        tmp_path,
        "old",
        None,
        app="app",
        deadline=time.monotonic() + 5,
    )
    saved = history.save(
        tmp_path,
        "x" * 11,
        b"PNG",
        app="app",
        deadline=time.monotonic() + 5,
        image_mime="image/png",
    )
    assert old.snapshot_path.read_bytes() == b"old"
    assert saved.snapshot_path is None
    assert saved.snapshot_error == "Artifact exceeds the history size limit"
    assert saved.image_path.read_bytes() == b"PNG"


def test_failed_reclamation_can_still_leave_room_for_secondary_artifact(
    tmp_path, monkeypatch
):
    monkeypatch.setattr(history, "MAX_BYTES", 10)
    old = history.save(
        tmp_path,
        "oldbody",
        None,
        app="app",
        deadline=time.monotonic() + 5,
    )
    unlink = Path.unlink

    def locked(path, **kwargs):
        if path == old.snapshot_path:
            raise PermissionError("Retained body is open")
        return unlink(path, **kwargs)

    monkeypatch.setattr(Path, "unlink", locked)
    saved = history.save(
        tmp_path,
        "newbody",
        b"PNG",
        app="app",
        deadline=time.monotonic() + 5,
        image_mime="image/png",
    )
    assert saved.snapshot_path is None
    assert "quota remains occupied" in saved.snapshot_error
    assert "Retained body is open" not in saved.snapshot_error
    assert "Retained body is open" in saved.warning
    assert saved.image_path.read_bytes() == b"PNG"
    assert old.snapshot_path.read_bytes() == b"oldbody"


@pytest.mark.parametrize("folder", [".androidctl", ".androidctl/snapshots"])
def test_cache_nondirectory_reports_type_before_permissions_and_preserves_file(
    tmp_path, folder
):
    if folder.endswith("snapshots"):
        private_directory(tmp_path / ".androidctl")
    blocker = tmp_path / folder
    blocker.write_bytes(b"keep original")
    with pytest.raises(Fault) as caught:
        history.save(
            tmp_path,
            "body",
            None,
            app="",
            deadline=time.monotonic() + 2,
        )
    assert caught.value.problem.code == "history"
    assert "not a directory" in str(caught.value)
    assert str(blocker) in str(caught.value)
    assert "--workspace-root" in str(caught.value)
    assert blocker.read_bytes() == b"keep original"


@pytest.mark.parametrize("os_error", [False, True])
def test_cache_directory_diagnostic_keeps_os_or_problem_facts(
    tmp_path, monkeypatch, os_error
):
    problem = Problem(
        code="privatePermissions",
        message="permission detail",
        stage="local.test",
        diagnostic_truncated=True,
    )
    error = (
        PermissionError(13, "controlled permission failure")
        if os_error
        else Fault.from_problem(problem)
    )

    def denied(path, **kwargs):
        raise error

    monkeypatch.setattr(history, "private_directory", denied)
    with pytest.raises(Fault) as caught:
        history.save(
            tmp_path,
            "body",
            None,
            app="",
            deadline=time.monotonic() + 2,
        )
    message = str(caught.value)
    assert str(error) in message
    assert "--workspace-root" in message
    if os_error:
        assert str(tmp_path / ".androidctl") in message
        assert caught.value.problem.code == "history"
    else:
        assert caught.value.problem.code == problem.code
        assert caught.value.problem.stage == problem.stage
        assert caught.value.problem.diagnostic_truncated is True
        assert problem.message == "permission detail"
    assert not list(tmp_path.iterdir())


@pytest.mark.skipif(sys.platform != "win32", reason="Windows DACL repair")
@pytest.mark.parametrize(
    "folder", [".androidctl", ".androidctl/snapshots", ".androidctl/shots"]
)
def test_cache_repairs_broad_dacl_without_relaxing_strict_directories(tmp_path, folder):
    root = tmp_path / ".androidctl"
    private_directory(root)
    directory = tmp_path / folder
    private_directory(directory)
    owned = root / "keep.bin"
    owned.write_bytes(b"preserve")
    subprocess.run(
        ["icacls", str(directory), "/grant", "*S-1-1-0:(RX)"],
        check=True,
        capture_output=True,
    )
    before = subprocess.check_output(["icacls", str(directory)])
    with pytest.raises(Fault) as caught:
        private_directory(directory)
    assert caught.value.problem.code == "privatePermissions"
    assert "Windows DACL" in str(caught.value)
    assert "chmod" not in str(caught.value)
    assert subprocess.check_output(["icacls", str(directory)]) == before
    # Compare the repair's effects, excluding ACL changes made by icacls setup.
    owned_acl = subprocess.check_output(["icacls", str(owned)])
    saved = history.save(tmp_path, "body", None, app="", deadline=time.monotonic() + 2)
    check_private(directory)
    assert saved.snapshot_path.read_text(encoding="utf-8") == "body"
    assert saved.warning is None
    assert owned.read_bytes() == b"preserve"
    assert subprocess.check_output(["icacls", str(owned)]) == owned_acl


@pytest.mark.skipif(sys.platform != "win32", reason="Windows DACL repair failure")
def test_cache_dacl_repair_denied_reports_actual_error_once(tmp_path, monkeypatch):
    root = tmp_path / ".androidctl"
    private_directory(root)
    subprocess.run(
        ["icacls", str(root), "/grant", "*S-1-1-0:(RX)"],
        check=True,
        capture_output=True,
    )
    before = subprocess.check_output(["icacls", str(root)])
    advapi, _ = private_files._windows_libraries()
    attempts = []

    def denied(path, security, descriptor):
        attempts.append(path)
        ctypes.set_last_error(5)
        return False

    monkeypatch.setattr(advapi, "SetFileSecurityW", denied)
    with pytest.raises(Fault) as caught:
        history.save(tmp_path, "body", None, app="", deadline=time.monotonic() + 2)
    assert attempts == [str(root)]
    assert caught.value.problem.code == "privatePermissionsRepair"
    assert str(root) in str(caught.value)
    assert "WinError 5" in str(caught.value)
    assert "--workspace-root" in str(caught.value)
    assert subprocess.check_output(["icacls", str(root)]) == before


@pytest.mark.skipif(sys.platform == "win32", reason="POSIX mode repair")
@pytest.mark.parametrize(
    "folder", [".androidctl", ".androidctl/snapshots", ".androidctl/shots"]
)
def test_cache_repairs_posix_0755_and_saves_without_warning(tmp_path, folder):
    directory = tmp_path / folder
    directory.mkdir(parents=True)
    directory.chmod(0o755)
    owned = directory / "keep.bin"
    owned.write_bytes(b"preserve")
    with pytest.raises(Fault):
        private_directory(directory)
    saved = history.save(tmp_path, "body", None, app="", deadline=time.monotonic() + 2)
    assert directory.stat().st_mode & 0o777 == 0o700
    assert saved.snapshot_path.read_text(encoding="utf-8") == "body"
    assert saved.warning is None
    assert owned.read_bytes() == b"preserve"


@pytest.mark.parametrize(("uid", "mode"), [(2000, 0o700), (1000, 0o755)])
def test_posix_private_diagnostic_reports_observed_owner_and_mode(
    tmp_path, monkeypatch, uid, mode
):
    info = SimpleNamespace(st_uid=uid, st_mode=mode)
    with monkeypatch.context() as boundary:
        boundary.setattr(private_files, "sys", SimpleNamespace(platform="linux"))
        boundary.setattr(private_files, "os", SimpleNamespace(getuid=lambda: 1000))
        boundary.setattr(type(tmp_path), "stat", lambda self: info)
        with pytest.raises(Fault) as caught:
            private_files.check_private(tmp_path)
    assert caught.value.problem.code == "privatePermissions"
    message = str(caught.value)
    assert "POSIX" in message
    assert f"owner UID={uid}" in message
    assert "expected UID=1000" in message
    assert f"mode={oct(mode)}" in message
    assert "Windows" not in message


def test_failed_reclamation_remains_counted_and_can_be_retried(tmp_path, monkeypatch):
    monkeypatch.setattr(history, "MAX_FILES", 1)

    def save():
        return history.save(
            tmp_path,
            "<screen/>",
            None,
            app="fixture",
            deadline=time.monotonic() + 2,
        )

    first = save().snapshot_path
    unlink = Path.unlink

    def denied(path, **kwargs):
        if path == first:
            raise PermissionError("controlled deletion failure")
        return unlink(path, **kwargs)

    monkeypatch.setattr(Path, "unlink", denied)
    blocked = save()
    assert "quota remains occupied" in blocked.snapshot_error
    assert str(first) not in blocked.snapshot_error
    assert str(first) in blocked.warning
    assert list(first.parent.iterdir()) == [first]
    assert first.read_bytes() == b"<screen/>"
    monkeypatch.setattr(Path, "unlink", unlink)
    recovered = save()
    assert recovered.snapshot_path.read_bytes() == b"<screen/>"
    assert recovered.warning is None
    assert not first.exists()
    assert recovered.snapshot_path.name.startswith("000002-")
    assert list(first.parent.iterdir()) == [recovered.snapshot_path]


def test_failed_reclamation_reports_total_and_bounded_examples_once(
    tmp_path, monkeypatch
):
    retained = [
        history.save(
            tmp_path, "old", None, app="fixture", deadline=time.monotonic() + 2
        ).snapshot_path
        for _ in range(5)
    ]
    monkeypatch.setattr(history, "MAX_FILES", 1)
    attempts = []
    unlink = Path.unlink

    def denied(path, **kwargs):
        if path in retained:
            attempts.append(path)
            raise PermissionError("controlled deletion failure")
        return unlink(path, **kwargs)

    monkeypatch.setattr(Path, "unlink", denied)
    blocked = history.save(
        tmp_path,
        "new",
        b"PNG",
        app="fixture",
        image_mime="image/png",
        deadline=time.monotonic() + 2,
    )
    assert blocked.snapshot_path is None
    assert blocked.image_path is None
    assert "quota remains occupied" in blocked.snapshot_error
    assert "quota remains occupied" in blocked.image_error
    assert "retained=5" in blocked.warning
    assert "omitted=2" in blocked.warning
    assert "controlled deletion failure" in blocked.warning
    for path in retained[:3]:
        assert blocked.warning.count(str(path)) == 1
    for path in retained[3:]:
        assert str(path) not in blocked.warning
    assert all(str(path) not in blocked.snapshot_error for path in retained)
    assert all(str(path) not in blocked.image_error for path in retained)
    assert attempts == retained
    assert all(path.read_text(encoding="utf-8") == "old" for path in retained)


@pytest.mark.parametrize("replace", [False, True])
def test_history_reclaims_edited_or_replaced_groups_and_preserves_unmatched_files(
    tmp_path, monkeypatch, replace
):
    monkeypatch.setattr(history, "MAX_FILES", 3)
    deadline = time.monotonic() + 10
    body = ui_view.header({"command": "snapshot"}) + 'screen {"title":"Cart"}\n'
    first = history.save(
        tmp_path,
        body,
        b"first",
        app="shop",
        deadline=deadline,
        image_mime="image/png",
    )
    first_body, first_png = first.snapshot_path, first.image_path
    assert first.image_error is None
    assert first.warning is None
    assert first_body.stem == first_png.stem
    assert first_body.read_text(encoding="utf-8") == body
    if replace:
        first_png.unlink()
    first_png.write_bytes(b"user changed this file")
    foreign = first_body.parent / "000000-user.xml"
    foreign.write_bytes(b"user file")
    second = history.save(
        tmp_path,
        '{"screen":"Cart"}',
        b"second",
        app="shop",
        deadline=deadline,
        suffix=".json",
        image_mime="image/png",
    )
    second_body, second_png = second.snapshot_path, second.image_path
    assert second.image_error is None
    assert second.warning is None
    assert not first_body.exists()
    assert not first_png.exists()
    assert foreign.read_bytes() == b"user file"
    assert second_body.stem == second_png.stem
    assert second_body.suffix == ".json"
    assert json.loads(second_body.read_bytes()) == {"screen": "Cart"}
    assert second_body.name.startswith("000002-")


def test_history_scans_old_files_by_actual_size_and_numeric_sequence(
    tmp_path, monkeypatch
):
    root = tmp_path / ".androidctl"
    snapshots = root / "snapshots"
    shots = root / "shots"
    private_directory(root)
    private_directory(snapshots)
    private_directory(shots)
    foreign_file = root / "foreign.json"
    foreign_file.write_bytes(b"unrelated file")
    older = snapshots / "999999-20261006T120000000000Z-fixture-Edited.xml"
    older_image = shots / (older.stem + ".png")
    newer = snapshots / "1000000-20261006T120001000000Z-fixture-View.xml"
    older.write_bytes(b"12345678")
    older_image.write_bytes(b"PNG")
    newer.write_bytes(b"x")
    monkeypatch.setattr(history, "MAX_BYTES", 10)
    saved = history.save(
        tmp_path,
        "new",
        None,
        app="fixture",
        deadline=time.monotonic() + 5,
    ).snapshot_path
    assert not older.exists()
    assert not older_image.exists()
    assert newer.read_bytes() == b"x"
    assert saved.read_bytes() == b"new"
    assert saved.name.startswith("1000001-")
    assert foreign_file.read_bytes() == b"unrelated file"
    newer.unlink()
    saved.unlink()
    restarted = history.save(
        tmp_path,
        "new",
        None,
        app="fixture",
        deadline=time.monotonic() + 5,
    ).snapshot_path
    assert restarted.name.startswith("000001-")


def test_explicit_image_in_matching_cache_path_is_reclaimable(tmp_path, monkeypatch):
    root = tmp_path / ".androidctl"
    private_directory(root)
    private_directory(root / "shots")
    name = "000001-20261006T120000000000Z-fixture-View.png"
    cached = root / "shots" / name
    outside = tmp_path / name
    deadline = time.monotonic() + 5
    for path in (cached, outside):
        user_files.create(path.parent, path.name, b"PNG")
    monkeypatch.setattr(history, "MAX_FILES", 1)
    saved = history.save(
        tmp_path,
        "body",
        None,
        app="fixture",
        deadline=deadline,
    )
    assert saved.snapshot_path.read_bytes() == b"body"
    assert not cached.exists()
    assert outside.read_bytes() == b"PNG"


def test_history_rejects_capture_over_limit_without_creating_files(
    tmp_path, monkeypatch
):
    monkeypatch.setattr(history, "MAX_BYTES", 2)
    saved = history.save(
        tmp_path,
        "<screen />",
        None,
        app="",
        deadline=time.monotonic() + 5,
    )
    assert "size limit" in saved.snapshot_error
    assert not list(tmp_path.iterdir())


def save_history_group(args):
    directory, number, barrier = args
    barrier.wait(timeout=10)
    paths = history.save(
        directory,
        f'screen {{"title":"{number}"}}\n',
        str(number).encode(),
        app="fixture",
        deadline=time.monotonic() + 10,
        image_mime="image/png",
    )
    return os.getpid(), paths


def test_history_concurrent_writers_use_distinct_complete_groups(tmp_path):
    context = multiprocessing.get_context("spawn")
    with (
        context.Manager() as manager,
        ProcessPoolExecutor(max_workers=4, mp_context=context) as pool,
    ):
        barrier = manager.Barrier(4)
        saved = list(
            pool.map(save_history_group, [(tmp_path, n, barrier) for n in range(4)])
        )
    assert len({pid for pid, _ in saved}) == 4
    groups = [paths for _, paths in saved]
    assert len({group.snapshot_path.name for group in groups}) == 4
    for group in groups:
        body_path, png = group.snapshot_path, group.image_path
        assert group.image_error is None
        assert group.snapshot_error is None
        assert group.warning is None
        assert body_path.stem == png.stem
        title = json.loads(body_path.read_text().partition(" ")[2])["title"]
        assert title.encode() == png.read_bytes()
    assert {int(group.snapshot_path.name.split("-", 1)[0]) for group in groups} == {
        1,
        2,
        3,
        4,
    }


@pytest.mark.skipif(sys.platform != "win32", reason="Windows real open-handle gate")
def test_blocked_history_counts_owned_file_and_tries_other_groups(
    tmp_path, monkeypatch, capsys
):
    monkeypatch.setattr(history, "MAX_FILES", 1)

    def save():
        return history.save(
            tmp_path,
            '<screen title="\u8d26\u5355"/>',
            None,
            app="shop-\u8d26\u5355",
            deadline=time.monotonic() + 5,
        )[0]

    first = save()
    assert "\u8d26\u5355" in first.name
    with first.open("rb"):
        assert save() is None
        assert list(first.parent.glob("*.txt")) == [first]
        monkeypatch.setattr(history, "MAX_FILES", 2)
        second = save()
        third = save()
        assert first.exists()
        assert not second.exists()
        assert third.exists()
        assert set(first.parent.glob("*.txt")) == {first, third}
        monkeypatch.chdir(tmp_path)
        for as_json in (False, True):
            result = Result(command="snapshot", result="done")
            deliver_and_print(
                result,
                observation(tree()),
                deadline=time.monotonic() + 5,
                command="snapshot",
                context=CliOptions(None, "default", as_json, workspace_root=tmp_path),
            )
            output = capsys.readouterr().out
            assert result.result == "done"
            assert str(first) in result.data["historyCleanupError"]
            assert (tmp_path / result.data["snapshotPath"]).exists()
            if as_json:
                assert (
                    json.loads(output)["data"]["historyCleanupError"]
                    == result.data["historyCleanupError"]
                )
            else:
                assert "historyCleanupError" in parse_result_line(
                    output, include_details=True
                )


def test_history_close_failure_reports_cleanup_without_losing_saved_body(
    tmp_path, monkeypatch, capsys
):
    close = LifetimeLock.close

    def fail_after_close(lock):
        close(lock)
        raise OSError("History lock close failed")

    monkeypatch.setattr(LifetimeLock, "close", fail_after_close)
    result = Result(command="snapshot", result="done")
    execution = deliver_and_print(
        result,
        observation(tree()),
        deadline=time.monotonic() + 5,
        command="snapshot",
        context=CliOptions(None, "default", False, workspace_root=tmp_path),
    )
    assert result.result == "done"
    assert result.exit_code() == 0
    assert result.data["historyCleanupError"] == "History lock close failed"
    assert "snapshotError" not in result.data
    assert (
        Path(result.data["snapshotPath"]).read_text(encoding="utf-8") == execution.body
    )
    assert "historyCleanupError=" in capsys.readouterr().out


@pytest.mark.skipif(sys.platform != "win32", reason="Windows real open-handle gate")
@pytest.mark.parametrize("failure", ["write", "close"])
@pytest.mark.parametrize("cleanup_fails", [False, True])
def test_failed_history_creation_cleans_or_retains_file_and_releases_lock(
    tmp_path, monkeypatch, failure, cleanup_fails
):
    original = user_files.Directory.create
    handles = []

    def failing_create(parent, name):
        stream, owned = original(parent, name)
        if parent.path.name != "snapshots":
            return stream, owned

        @contextmanager
        def failing_stream():
            try:
                with stream:

                    def write(data):
                        count = stream.write(data)
                        stream.flush()
                        if failure == "write":
                            raise OSError("injected write failure")
                        return count

                    yield SimpleNamespace(fileno=stream.fileno, write=write)
                    raise OSError("injected close failure")
            finally:
                if cleanup_fails:
                    handles.append((parent.path / name).open("rb"))

        return failing_stream(), owned

    monkeypatch.setattr(user_files.Directory, "create", failing_create)
    body = '<screen title="retained"/>'
    try:
        saved = history.save(
            tmp_path,
            body,
            None,
            app="fixture",
            deadline=time.monotonic() + 5,
        )
        assert saved.snapshot_path is None
        assert (
            "cleanup failed" if cleanup_fails else f"injected {failure} failure"
        ) in saved.snapshot_error
        retained = list(tmp_path.glob(".androidctl/snapshots/*.txt"))
        assert len(retained) == int(cleanup_fails)
        if cleanup_fails:
            assert str(retained[0]) in saved.snapshot_error
            assert retained[0].read_bytes() == body.encode()
    finally:
        for handle in handles:
            handle.close()
    monkeypatch.setattr(user_files.Directory, "create", original)
    monkeypatch.setattr(history, "MAX_FILES", 1)
    saved = history.save(
        tmp_path,
        body,
        None,
        app="fixture",
        deadline=time.monotonic() + 5,
    )
    assert saved.snapshot_path.exists()
    assert all(not path.exists() for path in retained)
    assert saved.warning is None


def test_expired_budget_does_not_start_history_reclamation_or_saving(
    tmp_path, monkeypatch
):
    previous = history.save(
        tmp_path,
        "old",
        None,
        app="fixture",
        deadline=time.monotonic() + 5,
    )
    monkeypatch.setattr(history, "MAX_FILES", 1)
    saved = history.save(
        tmp_path,
        "new",
        None,
        app="fixture",
        deadline=time.monotonic() - 1,
    )
    assert saved.snapshot_path is None
    assert "Request budget exhausted" in saved.snapshot_error
    assert previous.snapshot_path.read_bytes() == b"old"
    assert saved.warning is None


def test_history_rechecks_the_budget_after_acquiring_an_uncontended_lock(
    tmp_path, monkeypatch
):
    started = time.monotonic()
    clock = [started]
    acquire = LifetimeLock.acquire

    def late_acquire(lock):
        accepted = acquire(lock)
        if accepted:
            clock[0] = started + 1
        return accepted

    monkeypatch.setattr(history, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    monkeypatch.setattr(LifetimeLock, "acquire", late_acquire)
    with pytest.raises(Fault, match="Request budget exhausted before history saving"):
        history.save(tmp_path, "body", None, app="app", deadline=started + 1)
    assert not list(tmp_path.glob(".androidctl/snapshots/*"))


@pytest.mark.parametrize("image_first", [False, True])
def test_each_history_file_has_its_own_budget_admission_and_saved_notification(
    tmp_path, monkeypatch, image_first
):
    started = time.monotonic()
    clock = [started]
    create = history.create
    published = []

    def slow_create(directory, name, body):
        create(directory, name, body)
        if directory.name in {"snapshots", "shots"}:
            clock[0] = started + 1

    def on_saved(kind, path):
        published.append((kind, path, path.read_bytes()))

    monkeypatch.setattr(history, "time", SimpleNamespace(monotonic=lambda: clock[0]))
    monkeypatch.setattr(history, "create", slow_create)
    saved = history.save(
        tmp_path,
        "body",
        b"image",
        app="app",
        deadline=started + 1,
        image_first=image_first,
        image_mime="image/png",
        on_saved=on_saved,
    )
    first, second = ("image", "snapshot") if image_first else ("snapshot", "image")
    assert published == [
        (first, getattr(saved, first + "_path"), b"image" if image_first else b"body")
    ]
    assert getattr(saved, second + "_path") is None
    assert (
        getattr(saved, second + "_error")
        == f"Request budget exhausted before saving {second} file"
    )


def test_png_only_history_counts_quota_and_reclaims_group(tmp_path, monkeypatch):
    saved = history.save(
        tmp_path,
        None,
        b"PNG",
        app="fixture",
        deadline=time.monotonic() + 5,
        image_mime="image/png",
    )
    assert saved.snapshot_path is None
    assert saved.image_path.read_bytes() == b"PNG"
    assert not list(tmp_path.glob(".androidctl/snapshots/*"))
    monkeypatch.setattr(history, "MAX_FILES", 1)
    next_group = history.save(
        tmp_path,
        "new",
        None,
        app="fixture",
        deadline=time.monotonic() + 5,
    )
    assert not saved.image_path.exists()
    assert next_group.snapshot_path.read_bytes() == b"new"
    assert next_group.snapshot_path.name.startswith("000002-")


def test_occupied_history_lock_uses_original_budget(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    root = tmp_path / ".androidctl"
    private_directory(root)
    lock = LifetimeLock(root / "history.lock")
    assert lock.acquire()
    started = time.monotonic()
    clock = [started]

    def sleep(seconds):
        clock[0] += seconds

    monkeypatch.setattr(
        history, "time", SimpleNamespace(monotonic=lambda: clock[0], sleep=sleep)
    )
    try:
        with pytest.raises(Fault, match="History is busy"):
            history.save(
                tmp_path,
                "<screen/>",
                b"PNG",
                app="",
                deadline=started + 0.04,
                image_mime="image/png",
            )
    finally:
        lock.close()
    assert not list(tmp_path.glob(".androidctl/shots/*.png"))


def test_jpeg_png_and_legacy_png_share_the_history_quota(tmp_path, monkeypatch):
    monkeypatch.setattr(history, "MAX_FILES", 2)
    saved = []
    for mime, suffix in (
        ("image/png", ".png"),
        ("image/jpeg", ".jpg"),
        ("image/jpeg", ".jpg"),
    ):
        current = history.save(
            tmp_path,
            None,
            b"synthetic transport bytes",
            app="fixture",
            deadline=time.monotonic() + 5,
            image_mime=mime,
        )
        assert current.image_path.suffix == suffix
        assert current.image_path.is_file()
        saved.append(current.image_path)
    assert not saved[0].exists()
    assert all(path.exists() for path in saved[1:])
    groups = history.scan(tmp_path / ".androidctl")
    assert {path for group in groups.values() for path in group} == set(saved[1:])
