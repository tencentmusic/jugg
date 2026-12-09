"""Isolated standalone worker lifecycle management for Jugg E2E tests."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time
from typing import Any, Optional, Sequence
import uuid
import zipfile

from .context import (
    DEFAULT_JUGG_PORT_MAX,
    DEFAULT_JUGG_PORT_MIN,
    E2eRuntimeContext,
    PortRangeAllocator,
    get_port_allocator,
    get_runtime_context,
)

_AMBIENT_JUGG_ENV_KEYS = (
    "JUGG_CONFIG",
    "JUGG_ROOT_DIR",
    "JUGG_MCP_PORT_RANGE",
    "JUGG_CACHE_DIR",
    "JUGG_PORT_CACHE",
    "JUGG_STANDALONE_LAUNCHER",
    "JUGG_STANDALONE_LAUNCH_LOCK",
    "JUGG_PROCESS_LEASE_DIR",
    "JUGG_STANDALONE_OPTS",
    "JUGG_DAEMON_IDLE_TIMEOUT_MS",
    "JUGG_DAEMON_IDLE_RECHECK_MS",
)


def _sanitize_name(name: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "_", name).strip("_")
    return cleaned or "worker"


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


def _probe_lease_file(lock_file: Path) -> Optional[dict[str, Any]]:
    """Inspect one JuggProcessLease .lock file without disturbing its owner.

    JuggProcessLease locks byte 0 exclusively via FileChannel.lock(0, 1, false)
    and writes UTF-8 metadata starting at byte 1: ``<type>\\n<pid>\\n<rootPath>``.
    """
    if not lock_file.is_file():
        return None
    locked = False
    raw_bytes = b""
    try:
        if sys.platform == "win32":
            import msvcrt
            with lock_file.open("r+b") as fp:
                try:
                    fp.seek(0)
                    msvcrt.locking(fp.fileno(), msvcrt.LK_NBLCK, 1)
                except OSError:
                    locked = True
                else:
                    fp.seek(0)
                    msvcrt.locking(fp.fileno(), msvcrt.LK_UNLCK, 1)
                    locked = False
                fp.seek(1)
                raw_bytes = fp.read(64 * 1024)
        else:
            import fcntl
            with lock_file.open("r+b") as fp:
                try:
                    fcntl.lockf(fp.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB, 1, 0)
                except OSError:
                    locked = True
                else:
                    fcntl.lockf(fp.fileno(), fcntl.LOCK_UN, 1, 0)
                    locked = False
                fp.seek(1)
                raw_bytes = fp.read(64 * 1024)
    except OSError:
        # On Windows or race conditions, fall back to read-only inspection.
        try:
            with lock_file.open("rb") as fp:
                fp.seek(1)
                raw_bytes = fp.read(64 * 1024)
            locked = True
        except OSError:
            return None

    lines = raw_bytes.decode("utf-8", errors="replace").splitlines()
    lease_type = lines[0].strip() if len(lines) >= 1 else ""
    pid: Optional[int] = None
    if len(lines) >= 2:
        try:
            pid = int(lines[1].strip())
        except ValueError:
            pid = None
    if pid is None:
        prefix = lock_file.stem.split("-", 1)[0]
        if prefix.isdigit():
            pid = int(prefix)
    lease_root = lines[2].strip() if len(lines) >= 3 else ""
    alive = _is_pid_alive(pid) if pid is not None else False
    return {
        "file": str(lock_file),
        "type": lease_type,
        "pid": pid,
        "root": lease_root,
        "locked": locked,
        "alive": alive,
    }


def _extract_bundle_zip(zip_path: Path, dest_dir: Path) -> Path:
    """Extract a standalone bundle zip while restoring POSIX executable bits."""
    dest_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(str(zip_path), "r") as zf:
        zf.extractall(str(dest_dir))
        if sys.platform != "win32":
            for info in zf.infolist():
                unix_mode = info.external_attr >> 16
                if unix_mode & 0o111:
                    target = dest_dir / info.filename
                    if target.is_file():
                        current = target.stat().st_mode
                        target.chmod(current | (unix_mode & 0o777))
    if sys.platform != "win32":
        for script_name in ("install.sh", "install.command"):
            script = dest_dir / script_name
            if script.is_file():
                script.chmod(script.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
    return dest_dir


class IsolatedWorker:
    """Context manager providing a fully isolated Jugg standalone runtime environment.

    Creates a dedicated temporary directory containing ``juggRootDir``, ``cacheDir``,
    ``processLeaseDir``, and a ``worker.json`` CLI config file bound to a disjoint
    loopback port range. Never touches ``~/.jugg``, ``~/.jugg-instances``, or ports
    ``12320..12329``.
    """

    def __init__(
        self,
        *,
        ctx: Optional[E2eRuntimeContext] = None,
        mode: Optional[str] = None,
        port_range: Optional[tuple[int, int]] = None,
        port_width: int = 10,
        port_allocator: Optional[PortRangeAllocator] = None,
        base_dir: Optional[Path] = None,
        launcher: Optional[Path] = None,
        runtime: str = "standalone",
        keep_dir: Optional[bool] = None,
        name: str = "worker",
        extra_env: Optional[dict[str, Optional[str]]] = None,
    ) -> None:
        self.ctx = ctx if ctx is not None else get_runtime_context()
        self.mode = mode if mode is not None else self.ctx.mode
        if self.mode not in ("dist", "bundle"):
            raise ValueError(f"Unsupported worker mode '{self.mode}': expected 'dist' or 'bundle'")
        self.runtime = runtime
        self.keep_dir = self.ctx.keep_artifacts if keep_dir is None else keep_dir
        self._extra_env: dict[str, Optional[str]] = dict(extra_env) if extra_env else {}
        self._allocator = port_allocator if port_allocator is not None else get_port_allocator()
        self._owns_port_range = port_range is None
        self._owns_base_dir = base_dir is None
        self._closed = False

        if port_range is None:
            self.port_range = self._allocator.allocate(width=port_width)
        else:
            start, end = port_range
            if start <= DEFAULT_JUGG_PORT_MAX and DEFAULT_JUGG_PORT_MIN <= end:
                raise ValueError(
                    f"Isolated worker port_range {start}-{end} must not overlap "
                    f"default Jugg ports {DEFAULT_JUGG_PORT_MIN}-{DEFAULT_JUGG_PORT_MAX}"
                )
            self.port_range = (start, end)

        try:
            if base_dir is None:
                raw_dir = tempfile.mkdtemp(prefix=f"jugg-e2e-{_sanitize_name(name)}-")
                self.base_dir = Path(raw_dir).resolve()
            else:
                self.base_dir = Path(base_dir).resolve()
                self.base_dir.mkdir(parents=True, exist_ok=True)

            self.jugg_root_dir = self.base_dir / "jugg_root"
            self.cache_dir = self.base_dir / "cache"
            self.process_lease_dir = self.base_dir / "instances"
            self.config_path = self.base_dir / "worker.json"

            self.jugg_root_dir.mkdir(parents=True, exist_ok=True)
            self.cache_dir.mkdir(parents=True, exist_ok=True)
            self.process_lease_dir.mkdir(parents=True, exist_ok=True)

            self.launcher: Optional[Path] = None
            if launcher is not None:
                self.launcher = Path(launcher).resolve()
            elif self.mode == "dist":
                candidate = self.ctx.dist_launcher.resolve()
                if not candidate.is_file():
                    raise FileNotFoundError(
                        f"Standalone dist launcher not found: {candidate}. "
                        "Build it with `./gradlew :cmd_line:installDist` or pass --rebuild."
                    )
                self.launcher = candidate
            else:
                result = self.install_bundle(check=False)
                if result.returncode != 0:
                    raise RuntimeError(
                        f"Failed to install standalone bundle (exit={result.returncode}):\n"
                        f"STDOUT:\n{result.stdout}\nSTDERR:\n{result.stderr}"
                    )
                installed = self.installed_launcher_path
                if not installed.is_file():
                    raise FileNotFoundError(
                        f"Expected installed bundle launcher not found after install: {installed}"
                    )

            self.write_config()
        except Exception:
            self.close()
            raise

    @property
    def installed_launcher_path(self) -> Path:
        """Expected launcher path when installed via standalone bundle."""
        exe = "jugg-standalone.bat" if sys.platform == "win32" else "jugg-standalone"
        return self.jugg_root_dir / "standalone" / "bin" / exe

    @property
    def effective_launcher_path(self) -> Path:
        """Return the launcher path used by jugg.py for this worker."""
        return self.launcher if self.launcher is not None else self.installed_launcher_path

    @property
    def settings_file(self) -> Path:
        """Path to the isolated global settings.json file."""
        return self.jugg_root_dir / "settings.json"

    @property
    def port_range_str(self) -> str:
        """Port range formatted as ``start-end``."""
        return f"{self.port_range[0]}-{self.port_range[1]}"

    def write_config(self, overrides: Optional[dict[str, Any]] = None) -> Path:
        """Write or rewrite ``worker.json`` for ``jugg --config``."""
        payload: dict[str, Any] = {
            "juggRootDir": str(self.jugg_root_dir),
            "portRange": self.port_range_str,
            "cacheDir": str(self.cache_dir),
            "processLeaseDir": str(self.process_lease_dir),
            "runtime": self.runtime,
        }
        if self.launcher is not None:
            payload["launcher"] = str(self.launcher)
        if overrides:
            payload.update(overrides)
        self.config_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
        return self.config_path

    def build_isolated_env(
        self,
        env_overrides: Optional[dict[str, Optional[str]]] = None,
        *,
        include_worker_vars: bool = False,
    ) -> dict[str, str]:
        """Return a sanitized copy of os.environ without ambient JUGG_* overrides."""
        env = os.environ.copy()
        for key in _AMBIENT_JUGG_ENV_KEYS:
            env.pop(key, None)
        if include_worker_vars:
            env["JUGG_ROOT_DIR"] = str(self.jugg_root_dir)
            env["JUGG_PROCESS_LEASE_DIR"] = str(self.process_lease_dir)
            env["JUGG_MCP_PORT_RANGE"] = self.port_range_str
        if self._extra_env:
            for key, value in self._extra_env.items():
                if value is None:
                    env.pop(key, None)
                else:
                    env[key] = value
        if env_overrides:
            for key, value in env_overrides.items():
                if value is None:
                    env.pop(key, None)
                else:
                    env[key] = value
        return env

    def unpack_bundle(self, zip_path: Optional[Path] = None, dest_dir: Optional[Path] = None) -> Path:
        """Unpack a standalone bundle zip into a temporary stage dir and return it."""
        source_zip = self.ctx.resolve_bundle_zip() if zip_path is None else Path(zip_path)
        if not source_zip.is_file():
            raise FileNotFoundError(f"Standalone bundle zip not found: {source_zip}")
        if dest_dir is None:
            dest_dir = self.base_dir / "bundle_stages" / f"stage-{uuid.uuid4().hex[:8]}"
        return _extract_bundle_zip(source_zip, dest_dir)

    def install_bundle(
        self,
        zip_path: Optional[Path] = None,
        env_overrides: Optional[dict[str, str]] = None,
        *,
        bundle_dir: Optional[Path] = None,
        extra_args: Optional[Sequence[str]] = None,
        timeout: int = 120,
        check: bool = False,
    ) -> subprocess.CompletedProcess:
        """Install a standalone bundle zip (or extracted dir) into this worker's juggRootDir."""
        if bundle_dir is not None:
            stage_dir = Path(bundle_dir).resolve()
        else:
            stage_dir = self.unpack_bundle(zip_path=zip_path)

        env = self.build_isolated_env(env_overrides, include_worker_vars=True)
        args = list(extra_args) if extra_args else []
        if sys.platform == "win32":
            installer = stage_dir / "install.cmd"
            cmd: Any = ["cmd", "/d", "/s", "/c", str(installer), *args]
        else:
            installer = stage_dir / "install.sh"
            if installer.is_file():
                installer.chmod(installer.stat().st_mode | stat.S_IXUSR)
            cmd = ["/bin/sh", str(installer), *args]

        result = subprocess.run(
            cmd,
            cwd=str(stage_dir),
            env=env,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=check,
        )
        return result

    def read_lease_entries(self) -> list[dict[str, Any]]:
        """Read all lease files in this worker's processLeaseDir with live status."""
        if not self.process_lease_dir.is_dir():
            return []
        entries: list[dict[str, Any]] = []
        for lock_file in sorted(self.process_lease_dir.glob("*.lock")):
            info = _probe_lease_file(lock_file)
            if info is not None:
                entries.append(info)
        return entries

    def list_active_lease_pids(self) -> list[int]:
        """Return sorted PIDs with an active, alive process lease in processLeaseDir."""
        pids: set[int] = set()
        for entry in self.read_lease_entries():
            pid = entry.get("pid")
            if isinstance(pid, int) and entry.get("locked") and entry.get("alive"):
                pids.add(pid)
        return sorted(pids)

    def stop(self, timeout: int = 30) -> subprocess.CompletedProcess:
        """Stop all standalone daemons belonging to this worker via ``jugg stop``."""
        cli_script = self.ctx.cli_script
        cmd = [
            sys.executable,
            str(cli_script),
            "--config",
            str(self.config_path),
            "--console=json",
            "stop",
        ]
        env = self.build_isolated_env()
        result = subprocess.run(
            cmd,
            env=env,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        deadline = time.monotonic() + min(5.0, float(timeout))
        while self.list_active_lease_pids() and time.monotonic() < deadline:
            time.sleep(0.1)
        return result

    def force_kill_stray_leases(self) -> list[int]:
        """Force-terminate any stray PIDs still holding leases in this worker's lease dir."""
        pids = self.list_active_lease_pids()
        if not pids:
            return []
        for pid in pids:
            self._terminate_pid(pid, force=False)
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if not any(_is_pid_alive(pid) for pid in pids):
                return pids
            time.sleep(0.1)
        for pid in pids:
            if _is_pid_alive(pid):
                self._terminate_pid(pid, force=True)
        deadline = time.monotonic() + 2.0
        while time.monotonic() < deadline:
            if not any(_is_pid_alive(pid) for pid in pids):
                break
            time.sleep(0.1)
        return pids

    @staticmethod
    def _terminate_pid(pid: int, *, force: bool) -> None:
        if pid <= 0 or pid == os.getpid():
            return
        if sys.platform == "win32":
            args = ["taskkill", "/PID", str(pid), "/T"]
            if force:
                args.append("/F")
            subprocess.run(args, capture_output=True, text=True)
            return
        sig = signal.SIGKILL if force else signal.SIGTERM
        try:
            os.kill(pid, sig)
        except OSError:
            pass

    def close(self) -> None:
        """Stop daemons, clean up stray processes, release ports, and remove temp dirs."""
        if self._closed:
            return
        self._closed = True
        try:
            if hasattr(self, "config_path") and self.config_path.is_file():
                launcher = self.effective_launcher_path
                has_daemon_state = (
                    bool(self.list_active_lease_pids())
                    or (hasattr(self, "jugg_root_dir") and (self.jugg_root_dir / "locks").is_dir())
                    or (hasattr(self, "cache_dir") and (self.cache_dir / "port").is_file())
                )
                if launcher.is_file() and has_daemon_state:
                    try:
                        self.stop(timeout=30)
                    except Exception:
                        pass
            if hasattr(self, "process_lease_dir") and self.process_lease_dir.is_dir():
                self.force_kill_stray_leases()
        finally:
            if self._owns_port_range and hasattr(self, "port_range"):
                self._allocator.release(self.port_range)
            if self._owns_base_dir and not self.keep_dir and hasattr(self, "base_dir"):
                shutil.rmtree(str(self.base_dir), ignore_errors=True)

    def __enter__(self) -> IsolatedWorker:
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.close()
