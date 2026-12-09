"""Runtime context and process-safe port-range allocation for Jugg E2E tests."""

from __future__ import annotations

from dataclasses import dataclass, field
import json
import os
from pathlib import Path
import socket
import sys
import tempfile
import threading
from typing import Optional

DEFAULT_REPO_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_JUGG_PORT_MIN = 12320
DEFAULT_JUGG_PORT_MAX = 12329
DEFAULT_ALLOCATOR_MIN_PORT = 15000
DEFAULT_ALLOCATOR_MAX_PORT = 29000


def _launcher_name() -> str:
    return "jugg-standalone.bat" if sys.platform == "win32" else "jugg-standalone"


def default_dist_launcher(repo_root: Path = DEFAULT_REPO_ROOT) -> Path:
    """Return the default :cmd_line:installDist standalone launcher path."""
    return repo_root / "cmd_line" / "build" / "install" / "cmd_line" / "bin" / _launcher_name()


def find_latest_bundle_zip(repo_root: Path = DEFAULT_REPO_ROOT) -> Optional[Path]:
    """Return the newest built jugg-standalone-*.zip under cmd_line/build/distributions."""
    dist_dir = repo_root / "cmd_line" / "build" / "distributions"
    if not dist_dir.is_dir():
        return None
    candidates = [
        p for p in dist_dir.glob("jugg-standalone-*.zip")
        if p.is_file()
    ]
    if not candidates:
        return None
    candidates.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return candidates[0]


@dataclass
class E2eRuntimeContext:
    """Global runtime configuration shared by the E2E runner and test suites."""

    repo_root: Path = DEFAULT_REPO_ROOT
    mode: str = "dist"
    dist_launcher: Path = field(default_factory=lambda: default_dist_launcher(DEFAULT_REPO_ROOT))
    bundle_zip: Optional[Path] = None
    serials: list[str] = field(default_factory=list)
    artifacts_dir: Path = field(
        default_factory=lambda: Path(tempfile.gettempdir()) / "jugg-e2e-artifacts"
    )
    keep_artifacts: bool = False
    verbose: bool = False
    worker_id: int = 0

    def __post_init__(self) -> None:
        self.repo_root = Path(self.repo_root).resolve()
        self.dist_launcher = Path(self.dist_launcher)
        if self.bundle_zip is not None:
            self.bundle_zip = Path(self.bundle_zip)
        self.artifacts_dir = Path(self.artifacts_dir)
        if self.mode not in ("dist", "bundle"):
            raise ValueError(f"Unsupported E2E mode '{self.mode}': expected 'dist' or 'bundle'")

    @property
    def cli_script(self) -> Path:
        """Path to the repository's jugg.py CLI entrypoint."""
        return self.repo_root / "docs" / "skills" / "jugg-android-dev-loop" / "scripts" / "jugg.py"

    def resolve_bundle_zip(self) -> Path:
        """Resolve the standalone bundle zip or raise FileNotFoundError with build instructions."""
        if self.bundle_zip is not None:
            if not self.bundle_zip.is_file():
                raise FileNotFoundError(
                    f"Configured standalone bundle zip not found: {self.bundle_zip}"
                )
            return self.bundle_zip
        found = find_latest_bundle_zip(self.repo_root)
        if found is None:
            raise FileNotFoundError(
                "Standalone bundle zip not found under cmd_line/build/distributions/. "
                "Build it with `./gradlew :cmd_line:standaloneBundle` or pass --rebuild."
            )
        return found

    def serial_for_worker(self, worker_index: Optional[int] = None) -> Optional[str]:
        """Return the assigned adb serial for the given worker index, if any."""
        if not self.serials:
            return None
        idx = self.worker_id if worker_index is None else worker_index
        return self.serials[idx % len(self.serials)]


_runtime_context: Optional[E2eRuntimeContext] = None
_context_lock = threading.Lock()


def default_runtime_context(repo_root: Optional[Path] = None) -> E2eRuntimeContext:
    """Construct a default E2eRuntimeContext anchored at the repository root."""
    root = DEFAULT_REPO_ROOT if repo_root is None else Path(repo_root).resolve()
    return E2eRuntimeContext(
        repo_root=root,
        mode="dist",
        dist_launcher=default_dist_launcher(root),
        bundle_zip=find_latest_bundle_zip(root),
    )


def get_runtime_context() -> E2eRuntimeContext:
    """Return the active global E2eRuntimeContext, initializing defaults lazily."""
    global _runtime_context
    with _context_lock:
        if _runtime_context is None:
            _runtime_context = default_runtime_context()
        return _runtime_context


def set_runtime_context(context: Optional[E2eRuntimeContext]) -> None:
    """Set or reset (when None) the global E2eRuntimeContext."""
    global _runtime_context
    with _context_lock:
        _runtime_context = context


def _is_pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if sys.platform == "win32":
        import ctypes
        process_query_limited_info = 0x1000
        handle = ctypes.windll.kernel32.OpenProcess(process_query_limited_info, False, pid)
        if not handle:
            return False
        ctypes.windll.kernel32.CloseHandle(handle)
        return True
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    except OSError:
        return False


def _ranges_overlap(a: tuple[int, int], b: tuple[int, int]) -> bool:
    return a[0] <= b[1] and b[0] <= a[1]


def _is_port_free(port: int) -> bool:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.bind(("127.0.0.1", port))
        return True
    except OSError:
        return False
    finally:
        sock.close()


class _FileLock:
    """Cross-platform advisory file lock for inter-process coordination."""

    def __init__(self, lock_path: Path) -> None:
        self._lock_path = lock_path
        self._fp = None

    def __enter__(self) -> _FileLock:
        self._lock_path.parent.mkdir(parents=True, exist_ok=True)
        self._fp = self._lock_path.open("a+b")
        if sys.platform == "win32":
            import msvcrt
            self._fp.seek(0)
            msvcrt.locking(self._fp.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(self._fp.fileno(), fcntl.LOCK_EX)
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        if self._fp is None:
            return
        try:
            if sys.platform == "win32":
                import msvcrt
                self._fp.seek(0)
                msvcrt.locking(self._fp.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl
                fcntl.flock(self._fp.fileno(), fcntl.LOCK_UN)
        finally:
            self._fp.close()
            self._fp = None


class PortRangeAllocator:
    """Thread-safe and process-safe allocator for disjoint loopback port blocks.

    All allocated blocks stay outside the default Jugg MCP port range (12320..12329)
    and are verified to be bindable on 127.0.0.1 before being returned.
    """

    def __init__(
        self,
        min_port: int = DEFAULT_ALLOCATOR_MIN_PORT,
        max_port: int = DEFAULT_ALLOCATOR_MAX_PORT,
        state_dir: Optional[Path] = None,
        forbidden_ranges: tuple[tuple[int, int], ...] = (
            (DEFAULT_JUGG_PORT_MIN, DEFAULT_JUGG_PORT_MAX),
        ),
    ) -> None:
        if min_port < 1024 or max_port > 65535 or min_port > max_port:
            raise ValueError(f"Invalid port bounds: {min_port}..{max_port}")
        self.min_port = min_port
        self.max_port = max_port
        self.forbidden_ranges = tuple(forbidden_ranges)
        if state_dir is None:
            dir_name = (
                f"jugg-e2e-ports-{os.getuid()}" if hasattr(os, "getuid") else "jugg-e2e-ports"
            )
            base_dir = Path(tempfile.gettempdir()) / dir_name
        else:
            base_dir = Path(state_dir)
        self._lock_path = base_dir / "allocator.lock"
        self._state_path = base_dir / "reservations.json"
        self._thread_lock = threading.Lock()
        self._cursor = min_port

    def allocate(self, width: int = 10) -> tuple[int, int]:
        """Allocate a free contiguous block of ``width`` loopback ports."""
        if width < 1:
            raise ValueError(f"width must be >= 1, got {width}")
        total_span = self.max_port - self.min_port + 1
        if width > total_span:
            raise ValueError(f"Requested width {width} exceeds available span {total_span}")

        with self._thread_lock:
            with _FileLock(self._lock_path):
                reservations = self._load_active_reservations()
                reserved_ranges = [(item["start"], item["end"]) for item in reservations]
                candidate_starts = self._candidate_starts(width)

                for start in candidate_starts:
                    end = start + width - 1
                    candidate = (start, end)
                    if any(_ranges_overlap(candidate, fb) for fb in self.forbidden_ranges):
                        continue
                    if any(_ranges_overlap(candidate, rv) for rv in reserved_ranges):
                        continue
                    if all(_is_port_free(port) for port in range(start, end + 1)):
                        reservations.append({
                            "pid": os.getpid(),
                            "start": start,
                            "end": end,
                        })
                        self._save_reservations(reservations)
                        next_start = end + 1
                        self._cursor = next_start if next_start + width - 1 <= self.max_port else self.min_port
                        return candidate

        raise RuntimeError(
            f"Unable to allocate a free contiguous block of {width} ports "
            f"within {self.min_port}..{self.max_port}"
        )

    def release(self, port_range: tuple[int, int]) -> None:
        """Release a previously allocated port range."""
        start, end = port_range
        pid = os.getpid()
        with self._thread_lock:
            with _FileLock(self._lock_path):
                reservations = self._load_active_reservations()
                updated = [
                    item for item in reservations
                    if not (item["pid"] == pid and item["start"] == start and item["end"] == end)
                ]
                self._save_reservations(updated)

    def _candidate_starts(self, width: int) -> list[int]:
        last_start = self.max_port - width + 1
        first_part = list(range(self._cursor, last_start + 1, width))
        second_part = list(range(self.min_port, min(self._cursor, last_start + 1), width))
        # Fall back to step=1 scan if aligned blocks are exhausted.
        aligned = first_part + second_part
        aligned_set = set(aligned)
        unaligned = [p for p in range(self.min_port, last_start + 1) if p not in aligned_set]
        return aligned + unaligned

    def _load_active_reservations(self) -> list[dict[str, int]]:
        if not self._state_path.is_file():
            return []
        try:
            raw = json.loads(self._state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return []
        if not isinstance(raw, list):
            return []
        active: list[dict[str, int]] = []
        for item in raw:
            if not isinstance(item, dict):
                continue
            pid = item.get("pid")
            start = item.get("start")
            end = item.get("end")
            if isinstance(pid, int) and isinstance(start, int) and isinstance(end, int):
                if _is_pid_alive(pid):
                    active.append({"pid": pid, "start": start, "end": end})
        return active

    def _save_reservations(self, reservations: list[dict[str, int]]) -> None:
        self._state_path.parent.mkdir(parents=True, exist_ok=True)
        tmp_path = self._state_path.with_suffix(".tmp")
        tmp_path.write_text(json.dumps(reservations), encoding="utf-8")
        os.replace(str(tmp_path), str(self._state_path))


_default_port_allocator: Optional[PortRangeAllocator] = None
_allocator_lock = threading.Lock()


def get_port_allocator() -> PortRangeAllocator:
    """Return the process-wide default PortRangeAllocator."""
    global _default_port_allocator
    with _allocator_lock:
        if _default_port_allocator is None:
            _default_port_allocator = PortRangeAllocator()
        return _default_port_allocator
