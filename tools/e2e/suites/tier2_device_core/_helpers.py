"""Shared device, probe, and assertion helpers for Tier 2 device-core E2E suites."""

from __future__ import annotations

from pathlib import Path
import re
import time
from typing import Dict, List, Optional, Sequence, Tuple
import uuid

from tools.e2e.harness import (
    AdbDevice,
    CliResult,
    DeviceManager,
    E2eRuntimeContext,
    E2eTestCase,
    IsolatedWorker,
    ProjectWorkspace,
    get_runtime_context,
)

APP_PACKAGE = "com.example.myapplication"
MAIN_ACTIVITY = "com.example.myapplication/.MainActivity"
PROBE_ACTIVITY = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.e2e.E2eProbeActivity"
)
MCP_TEST_ACTIVITY = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.mcp.McpTestActivity"
)
PROBE_LOG_TAG = "JUGG_E2E_PROBE"

_SNAPSHOT_KEY_RE = re.compile(r"(?:^|\s)([a-zA-Z_][a-zA-Z0-9_]*)=")
_CONSTREF_FULL_SCAN_MARKER = "ConstRefEngine full scan progress, final=true"


def resolve_tier2_device(
    ctx: Optional[E2eRuntimeContext] = None,
) -> Tuple[AdbDevice, DeviceManager]:
    """Resolve the target Android device and its owning ``DeviceManager`` for Tier 2 suites.

    Uses ``runtime_ctx.serial_for_worker()`` when serials are explicitly configured via
    ``--serial``; otherwise ensures an emulator is online (preferring ``Pixel_6``, then any
    running emulator, then booting an available AVD) without implicitly targeting physical phones.
    Callers must invoke ``device_manager.stop_started_emulators()`` during cleanup.
    """
    runtime_ctx = ctx if ctx is not None else get_runtime_context()
    manager = DeviceManager()
    serial = runtime_ctx.serial_for_worker()
    if serial is not None:
        device = manager.ensure_online_device(preferred_serial=serial)
    else:
        device = manager.ensure_online_device(allow_physical=False)
    device.wake_and_unlock()
    return device, manager


def parse_probe_snapshot(log_line: str) -> Dict[str, str]:
    """Parse a ``PROBE_SNAPSHOT key=value ...`` logcat line into a string dictionary."""
    marker = "PROBE_SNAPSHOT"
    idx = log_line.find(marker)
    if idx < 0:
        raise ValueError(f"Log line does not contain {marker!r}: {log_line!r}")

    payload = log_line[idx + len(marker):].strip()
    matches = list(_SNAPSHOT_KEY_RE.finditer(payload))
    if not matches:
        raise ValueError(f"No key=value pairs found in PROBE_SNAPSHOT payload: {payload!r}")

    parsed: Dict[str, str] = {}
    for pos, match in enumerate(matches):
        key = match.group(1)
        val_start = match.end()
        val_end = matches[pos + 1].start() if pos + 1 < len(matches) else len(payload)
        parsed[key] = payload[val_start:val_end].strip()
    return parsed


def launch_probe_and_read_snapshot(
    device: AdbDevice,
    timeout: float = 20.0,
) -> Dict[str, str]:
    """Launch ``E2eProbeActivity`` with a unique nonce and parse its matching ``PROBE_SNAPSHOT``."""
    device.wake_and_unlock()
    nonce = uuid.uuid4().hex[:8]
    device.start_activity(
        PROBE_ACTIVITY,
        extras={"e2e_nonce": nonce},
        wait=True,
        single_top=True,
        check=True,
    )
    pattern = re.compile(rf"PROBE_SNAPSHOT\b.*\bnonce={re.escape(nonce)}\b")
    line = device.wait_for_log(pattern, tag=PROBE_LOG_TAG, timeout=timeout)
    return parse_probe_snapshot(line)


def read_next_probe_snapshot(
    device: AdbDevice,
    timeout: float = 15.0,
    *,
    min_seq: Optional[int] = None,
    prev_snapshot: Optional[Dict[str, str]] = None,
) -> Dict[str, str]:
    """Wait for a ``PROBE_SNAPSHOT`` logcat line without launching a new Activity.

    When ``min_seq`` or ``prev_snapshot`` is provided, ignores older buffered snapshots
    and waits until a snapshot with ``int(seq) >= required_min_seq`` is observed.
    """
    required_min_seq = min_seq
    if required_min_seq is None and prev_snapshot is not None:
        raw_prev = prev_snapshot.get("seq", "")
        if raw_prev.isdigit():
            required_min_seq = int(raw_prev) + 1

    if required_min_seq is None:
        line = device.wait_for_log("PROBE_SNAPSHOT", tag=PROBE_LOG_TAG, timeout=timeout)
        return parse_probe_snapshot(line)

    deadline = time.monotonic() + float(timeout)
    last_dump = ""
    while time.monotonic() < deadline:
        last_dump = device.logcat_dump(tag=PROBE_LOG_TAG, lines=500)
        latest_match: Optional[Dict[str, str]] = None
        for line in last_dump.splitlines():
            if "PROBE_SNAPSHOT" not in line:
                continue
            try:
                snap = parse_probe_snapshot(line)
            except ValueError:
                continue
            raw_seq = snap.get("seq", "")
            if raw_seq.isdigit() and int(raw_seq) >= required_min_seq:
                latest_match = snap
        if latest_match is not None:
            return latest_match
        time.sleep(0.3)

    tail = "\n".join(last_dump.splitlines()[-20:])
    raise TimeoutError(
        f"Timed out after {timeout:.1f}s waiting for PROBE_SNAPSHOT with seq >= {required_min_seq} "
        f"on {device.serial}.\nRecent logcat:\n{tail}"
    )


def wait_device_clock_past(
    device: AdbDevice,
    min_epoch_s: float,
    timeout_s: float = 15.0,
) -> None:
    """Wait until the device wall clock exceeds ``min_epoch_s``.

    ``LastDeployTimestampRegistry`` records host wall-clock time as the
    ``logcat -T`` baseline for ``wait-logs``. When an emulator clock lags the
    host by a few seconds, waiting ensures subsequent device logs carry
    timestamps at or after the recorded baseline.
    """
    deadline = time.monotonic() + float(timeout_s)
    target = int(min_epoch_s) + 1
    while time.monotonic() < deadline:
        proc = device.shell("date +%s", timeout=10, check=False)
        raw = proc.stdout.strip()
        if proc.returncode == 0 and raw.isdigit() and int(raw) >= target:
            return
        time.sleep(0.5)


def dump_uiautomator_xml(device: AdbDevice, remote_path: str = "/sdcard/jugg_e2e_ui.xml") -> str:
    """Capture the Android accessibility hierarchy XML via ``uiautomator dump``."""
    dump_proc = device.shell(["uiautomator", "dump", remote_path], timeout=20, check=False)
    if dump_proc.returncode != 0:
        raise RuntimeError(
            f"uiautomator dump failed (rc={dump_proc.returncode}): "
            f"{dump_proc.stderr or dump_proc.stdout}"
        )
    cat_proc = device.shell(["cat", remote_path], timeout=15, check=False)
    if cat_proc.returncode != 0:
        raise RuntimeError(
            f"Failed to read {remote_path} (rc={cat_proc.returncode}): "
            f"{cat_proc.stderr or cat_proc.stdout}"
        )
    return cat_proc.stdout


def wait_for_constref_full_scan(
    worker: IsolatedWorker,
    workspace: ProjectWorkspace,
    timeout_s: float = 60.0,
) -> None:
    """Wait until ``ConstRefEngine`` finishes its deferred initial full scan."""
    deadline = time.monotonic() + float(timeout_s)
    while True:
        log_candidates: List[Path] = []
        logs_root = worker.jugg_root_dir / "log"
        if logs_root.is_dir():
            log_candidates.extend(logs_root.rglob("compile_latest.log"))
        project_log = workspace.project_dir / "build" / "jugg" / "log" / "compile_latest.log"
        if project_log.is_file():
            log_candidates.append(project_log)
        for log_path in log_candidates:
            try:
                content = log_path.read_text(encoding="utf-8", errors="replace")
                if _CONSTREF_FULL_SCAN_MARKER in content:
                    return
            except OSError:
                continue
        if time.monotonic() >= deadline:
            raise TimeoutError(
                f"Timed out after {timeout_s:.0f}s waiting for ConstRefEngine initial full scan "
                f"({_CONSTREF_FULL_SCAN_MARKER!r}) in {[str(p) for p in log_candidates]}"
            )
        time.sleep(0.5)


def assert_incremental_deploy_ok(
    testcase: E2eTestCase,
    result: CliResult,
    expected_filenames: Sequence[str] = (),
    context: str = "",
    allow_noop: bool = False,
) -> None:
    """Assert that a ``jugg deploy`` succeeded incrementally without falling back to Gradle."""
    label = context or "incremental deploy"
    testcase.assert_cli_ok(result, label)
    testcase.assertIs(
        result.is_compile_success,
        True,
        f"{label}: expected isCompileSuccess=True, got {result.json_data}",
    )
    testcase.assertIs(
        result.is_deploy_success,
        True,
        f"{label}: expected isDeploySuccess=True, got {result.json_data}",
    )
    testcase.assertNotIn(
        "Gradle build completed",
        result.message,
        f"{label}: unexpected fallback to full Gradle build: {result.json_data}",
    )
    testcase.assertNotIn(
        "compiled files are not enumerated",
        result.message,
        f"{label}: unexpected full Gradle summary message: {result.json_data}",
    )
    run_result = result.data.get("runResult")
    testcase.assertIsInstance(
        run_result,
        dict,
        f"{label}: expected dict runResult in deploy response: {result.json_data}",
    )
    assert isinstance(run_result, dict)
    testcase.assertIs(
        run_result.get("isGradleCompile"),
        False,
        f"{label}: expected incremental deploy (isGradleCompile=False): {result.json_data}",
    )
    testcase.assertIn(
        "Deployed files (total:",
        result.message,
        f"{label}: expected incremental deploy file summary in message: {result.message!r}",
    )
    if not allow_noop:
        testcase.assertNotIn(
            "Deployed files (total: 0)",
            result.message,
            f"{label}: expected non-empty incremental deploy, got 0 deployed files: {result.message!r}",
        )
        testcase.assertNotIn(
            "No pending file changes",
            result.message,
            f"{label}: expected incremental deploy of pending changes, got no-op: {result.message!r}",
        )
    for fname in expected_filenames:
        testcase.assertIn(
            fname,
            result.message,
            f"{label}: expected {fname!r} in deploy message {result.message!r}",
        )


def assert_incremental_compile_ok(
    testcase: E2eTestCase,
    result: CliResult,
    expected_filenames: Sequence[str] = (),
    context: str = "",
) -> None:
    """Assert that a ``jugg compile`` succeeded incrementally without falling back to Gradle."""
    label = context or "incremental compile"
    testcase.assert_cli_ok(result, label)
    testcase.assertIs(
        result.is_compile_success,
        True,
        f"{label}: expected isCompileSuccess=True, got {result.json_data}",
    )
    testcase.assertNotIn(
        "Gradle build completed",
        result.message,
        f"{label}: unexpected fallback to full Gradle build: {result.json_data}",
    )
    run_result = result.data.get("runResult")
    testcase.assertIsInstance(
        run_result,
        dict,
        f"{label}: expected dict runResult in compile response: {result.json_data}",
    )
    assert isinstance(run_result, dict)
    testcase.assertIs(
        run_result.get("isGradleCompile"),
        False,
        f"{label}: expected incremental compile (isGradleCompile=False): {result.json_data}",
    )
    if expected_filenames:
        testcase.assertIn(
            "Compiled files (total:",
            result.message,
            f"{label}: expected incremental compile file summary in message: {result.message!r}",
        )
        testcase.assertNotIn(
            "No pending file changes",
            result.message,
            f"{label}: expected incremental compile of pending changes, got no-op: {result.message!r}",
        )
    for fname in expected_filenames:
        testcase.assertIn(
            fname,
            result.message,
            f"{label}: expected {fname!r} in compile message {result.message!r}",
        )
