"""ADB device wrapper and headless Android emulator management for Jugg E2E tests."""

from __future__ import annotations

import atexit
from dataclasses import dataclass
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from typing import Any, Optional, Pattern, Sequence, Union

_VERSION_CODE_RE = re.compile(r"\bversionCode=(\d+)\b")
_EMULATOR_PORT_RE = re.compile(r"^emulator-(\d+)$")
_DEFAULT_EMULATOR_MIN_PORT = 5554
_DEFAULT_EMULATOR_MAX_PORT = 5682
_PREFERRED_DEFAULT_AVD = "Pixel_6"


def _sdk_root_candidates() -> list[Path]:
    """Return candidate Android SDK root directories ordered by priority."""
    candidates: list[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        env_val = os.environ.get(env_key, "").strip()
        if env_val:
            candidates.append(Path(env_val))

    home = Path.home()
    candidates.append(home / "Library" / "Android" / "sdk")
    candidates.append(home / "Android" / "Sdk")
    local_app_data = os.environ.get("LOCALAPPDATA", "").strip()
    if local_app_data:
        candidates.append(Path(local_app_data) / "Android" / "Sdk")

    deduped: list[Path] = []
    seen: set[str] = set()
    for path in candidates:
        key = str(path)
        if key not in seen:
            seen.add(key)
            deduped.append(path)
    return deduped


def find_adb() -> str:
    """Locate the ``adb`` binary from PATH or standard Android SDK locations."""
    found = shutil.which("adb")
    if found:
        return found

    exe = "adb.exe" if sys.platform == "win32" else "adb"
    for sdk_root in _sdk_root_candidates():
        candidate = sdk_root / "platform-tools" / exe
        if candidate.is_file():
            return str(candidate)

    raise FileNotFoundError(
        "Unable to locate adb binary. Add platform-tools to PATH or set ANDROID_HOME."
    )


def find_emulator() -> str:
    """Locate the Android ``emulator`` binary from PATH or standard Android SDK locations."""
    found = shutil.which("emulator")
    if found:
        return found

    exe = "emulator.exe" if sys.platform == "win32" else "emulator"
    for sdk_root in _sdk_root_candidates():
        candidate = sdk_root / "emulator" / exe
        if candidate.is_file():
            return str(candidate)

    raise FileNotFoundError(
        "Unable to locate Android emulator binary. Add emulator to PATH or set ANDROID_HOME."
    )


def parse_avd_list(output: str) -> list[str]:
    """Parse stdout from ``emulator -list-avds`` into a list of AVD names."""
    avds: list[str] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        upper = line.upper()
        if (
            upper.startswith("INFO")
            or upper.startswith("WARNING")
            or upper.startswith("ERROR")
            or " | " in line
        ):
            continue
        avds.append(line)
    return avds


def list_avds(emulator_path: Optional[str] = None) -> list[str]:
    """Return available Android Virtual Device names via ``emulator -list-avds``."""
    emulator = emulator_path or find_emulator()
    proc = subprocess.run(
        [emulator, "-list-avds"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"emulator -list-avds failed (rc={proc.returncode}): {proc.stderr.strip() or proc.stdout.strip()}"
        )
    return parse_avd_list(proc.stdout)


def parse_adb_devices(output: str) -> list[tuple[str, str]]:
    """Parse output of ``adb devices`` (with or without ``-l``) into ``(serial, state)`` pairs."""
    devices: list[tuple[str, str]] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith("*"):
            continue
        if line.lower().startswith("list of devices"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        devices.append((serial, state))
    return devices


def parse_version_code(dumpsys_output: str) -> Optional[int]:
    """Extract the first integer ``versionCode`` from ``dumpsys package <pkg>`` output."""
    match = _VERSION_CODE_RE.search(dumpsys_output)
    if match is None:
        return None
    return int(match.group(1))


def parse_pidof(output: str) -> Optional[int]:
    """Parse ``pidof`` stdout into the first positive integer PID, or None."""
    for token in output.strip().split():
        if token.isdigit():
            pid = int(token)
            if pid > 0:
                return pid
    return None


def list_devices(adb_path: Optional[str] = None) -> list[tuple[str, str]]:
    """List connected ADB devices as ``(serial, state)`` tuples."""
    adb = adb_path or find_adb()
    proc = subprocess.run(
        [adb, "devices"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=30,
        check=True,
    )
    return parse_adb_devices(proc.stdout)


def list_online_devices(adb_path: Optional[str] = None) -> list[str]:
    """Return serials of all currently online (``state == 'device'``) ADB targets."""
    return [serial for serial, state in list_devices(adb_path) if state == "device"]


def _is_loopback_port_free(port: int) -> bool:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        sock.bind(("127.0.0.1", port))
        return True
    except OSError:
        return False
    finally:
        sock.close()


class AdbDevice:
    """High-level wrapper around ``adb -s <serial>`` operations."""

    def __init__(self, serial: str, adb_path: Optional[str] = None) -> None:
        self.serial = serial
        self.adb_path = adb_path or find_adb()

    def __repr__(self) -> str:
        return f"AdbDevice(serial={self.serial!r})"

    def adb(
        self,
        *args: str,
        timeout: int = 30,
        check: bool = False,
    ) -> subprocess.CompletedProcess:
        """Execute ``adb -s <serial> <args...>`` and return the CompletedProcess."""
        cmd = [self.adb_path, "-s", self.serial, *[str(a) for a in args]]
        return subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
            check=check,
        )

    def shell(
        self,
        cmd: Union[str, Sequence[str]],
        timeout: int = 30,
        check: bool = False,
    ) -> subprocess.CompletedProcess:
        """Execute a command via ``adb -s <serial> shell``."""
        if isinstance(cmd, str):
            return self.adb("shell", cmd, timeout=timeout, check=check)
        return self.adb("shell", *[str(part) for part in cmd], timeout=timeout, check=check)

    def is_online(self) -> bool:
        """Return True when this device is currently in the ADB ``device`` state."""
        try:
            proc = self.adb("get-state", timeout=10, check=False)
        except (OSError, subprocess.SubprocessError):
            return False
        return proc.returncode == 0 and proc.stdout.strip() == "device"

    def get_avd_name(self) -> Optional[str]:
        """Return the AVD name if this serial is a running Android emulator, else None."""
        if not self.serial.startswith("emulator-"):
            return None
        try:
            proc = self.adb("emu", "avd", "name", timeout=10, check=False)
        except (OSError, subprocess.SubprocessError):
            return None
        if proc.returncode != 0:
            return None
        for raw_line in proc.stdout.splitlines():
            line = raw_line.strip()
            if line and line != "OK":
                return line
        return None

    def wake_and_unlock(self) -> None:
        """Wake the screen and dismiss any lockscreen/keyguard."""
        for command in (
            "input keyevent KEYCODE_WAKEUP",
            "wm dismiss-keyguard",
        ):
            try:
                self.shell(command, timeout=10, check=False)
            except (OSError, subprocess.SubprocessError):
                pass

    def capture_diagnostics(self, *, logcat_lines: int = 250) -> str:
        """Capture lightweight device-side failure diagnostics (focus, top activity, logcat)."""
        sections: list[str] = [f"serial: {self.serial}"]

        def _capture_filtered(
            title: str,
            cmd: Sequence[str],
            keywords: tuple[str, ...],
            max_lines: int = 40,
        ) -> None:
            try:
                proc = self.shell(cmd, timeout=10, check=False)
                raw = proc.stdout or ""
                matched = [
                    line.strip()
                    for line in raw.splitlines()
                    if any(key in line for key in keywords)
                ]
                if not matched and proc.stderr:
                    matched = [f"stderr: {proc.stderr.strip()}"]
                sections.append(f"=== {title} (rc={proc.returncode}) ===")
                sections.append("\n".join(matched[:max_lines]) if matched else "(no matching lines)")
            except (OSError, subprocess.SubprocessError) as exc:
                sections.append(f"=== {title} ===\nerror: {exc}")

        _capture_filtered(
            "dumpsys window focus",
            ["dumpsys", "window", "windows"],
            (
                "mCurrentFocus",
                "mFocusedApp",
                "mHoldScreenWindow",
                "mObscuringWindow",
                "isStatusBarKeyguard",
            ),
        )
        _capture_filtered(
            "dumpsys activity top",
            ["dumpsys", "activity", "activities"],
            ("topResumedActivity", "mResumedActivity", "mFocusedActivity"),
        )
        try:
            logcat_text = self.logcat_dump(lines=logcat_lines, timeout=10)
            sections.append(f"=== logcat tail ({logcat_lines} lines) ===")
            sections.append(logcat_text.rstrip() if logcat_text else "(empty)")
        except (OSError, subprocess.SubprocessError) as exc:
            sections.append(f"=== logcat tail ===\nerror: {exc}")

        return "\n".join(sections) + "\n"

    def wait_boot_completed(
        self,
        timeout: int = 180,
        poll_interval: float = 1.5,
        abort_check: Optional[Any] = None,
    ) -> None:
        """Wait until Android reports ``sys.boot_completed=1`` and package manager is ready."""
        deadline = time.monotonic() + float(timeout)
        last_status = "waiting for device"

        while time.monotonic() < deadline:
            if abort_check is not None:
                abort_check()

            if not self.is_online():
                last_status = "device not online"
                time.sleep(poll_interval)
                continue

            try:
                boot_proc = self.shell("getprop sys.boot_completed", timeout=10, check=False)
                boot_val = boot_proc.stdout.strip()
            except (OSError, subprocess.SubprocessError) as exc:
                last_status = f"getprop error: {exc}"
                time.sleep(poll_interval)
                continue

            if boot_val != "1":
                last_status = f"sys.boot_completed={boot_val!r}"
                time.sleep(poll_interval)
                continue

            try:
                pm_proc = self.shell("pm path android", timeout=15, check=False)
                pm_out = pm_proc.stdout.strip()
            except (OSError, subprocess.SubprocessError) as exc:
                last_status = f"pm path error: {exc}"
                time.sleep(poll_interval)
                continue

            if pm_proc.returncode == 0 and "package:" in pm_out:
                self.wake_and_unlock()
                return

            last_status = f"pm path android rc={pm_proc.returncode} out={pm_out!r}"
            time.sleep(poll_interval)

        raise TimeoutError(
            f"Timed out after {timeout}s waiting for {self.serial} to finish booting "
            f"(last status: {last_status})"
        )

    def pidof(self, package_name: str) -> Optional[int]:
        """Return the current process ID of ``package_name`` on the device, or None."""
        proc = self.shell(["pidof", "-s", package_name], timeout=10, check=False)
        pid = parse_pidof(proc.stdout) if proc.returncode == 0 else None
        if pid is not None:
            return pid
        proc = self.shell(["pidof", package_name], timeout=10, check=False)
        if proc.returncode != 0:
            return None
        return parse_pidof(proc.stdout)

    def is_installed(self, package_name: str) -> bool:
        """Return True if ``package_name`` is installed on the device."""
        proc = self.shell(["pm", "path", package_name], timeout=15, check=False)
        return proc.returncode == 0 and "package:" in proc.stdout

    def get_version_code(self, package_name: str) -> Optional[int]:
        """Return the installed ``versionCode`` for ``package_name``, or None if unavailable."""
        proc = self.shell(["dumpsys", "package", package_name], timeout=15, check=False)
        if proc.returncode != 0:
            return None
        return parse_version_code(proc.stdout)

    def install(
        self,
        apk_path: Union[str, Path],
        *,
        replace: bool = True,
        grant_permissions: bool = True,
        downgrade: bool = False,
        timeout: int = 120,
        check: bool = True,
    ) -> subprocess.CompletedProcess:
        """Install an APK file onto this device."""
        args: list[str] = ["install"]
        if replace:
            args.append("-r")
        if grant_permissions:
            args.append("-g")
        if downgrade:
            args.append("-d")
        args.append(str(apk_path))
        return self.adb(*args, timeout=timeout, check=check)

    def uninstall(
        self,
        package_name: str,
        *,
        keep_data: bool = False,
        timeout: int = 30,
    ) -> subprocess.CompletedProcess:
        """Uninstall ``package_name`` from the device (best-effort if absent)."""
        args = ["uninstall", "-k", package_name] if keep_data else ["uninstall", package_name]
        return self.adb(*args, timeout=timeout, check=False)

    def clear_data(self, package_name: str, timeout: int = 30) -> subprocess.CompletedProcess:
        """Clear app storage via ``pm clear <package_name>``."""
        return self.shell(["pm", "clear", package_name], timeout=timeout, check=False)

    def force_stop(self, package_name: str, timeout: int = 30) -> subprocess.CompletedProcess:
        """Force-stop ``package_name`` via ``am force-stop``."""
        return self.shell(["am", "force-stop", package_name], timeout=timeout, check=False)

    def start_activity(
        self,
        component: str,
        extras: Optional[dict[str, Any]] = None,
        wait: bool = True,
        *,
        single_top: bool = False,
        timeout: int = 30,
        check: bool = True,
    ) -> subprocess.CompletedProcess:
        """Launch an Activity component via ``am start``."""
        args: list[str] = ["am", "start"]
        if wait:
            args.append("-W")
        if single_top:
            args.append("--activity-single-top")
        args.extend(["-n", component])
        if extras:
            for key, value in extras.items():
                quoted_key = shlex.quote(str(key))
                if isinstance(value, bool):
                    args.extend(["--ez", quoted_key, "true" if value else "false"])
                elif isinstance(value, int):
                    args.extend(["--ei", quoted_key, str(value)])
                elif isinstance(value, float):
                    args.extend(["--ef", quoted_key, str(value)])
                else:
                    args.extend(["--es", quoted_key, shlex.quote(str(value))])
        proc = self.shell(args, timeout=timeout, check=check)
        if check:
            combined = f"{proc.stdout}\n{proc.stderr}"
            for raw_line in combined.splitlines():
                stripped = raw_line.strip()
                if stripped.startswith("Error:") or stripped.startswith("Error type "):
                    raise RuntimeError(
                        f"am start failed for {component}: {stripped}\n"
                        f"STDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}"
                    )
        return proc

    def logcat_clear(self, timeout: int = 15) -> subprocess.CompletedProcess:
        """Clear the device logcat ring buffer."""
        return self.adb("logcat", "-c", timeout=timeout, check=False)

    def logcat_dump(
        self,
        tag: Optional[str] = None,
        lines: int = 200,
        timeout: int = 15,
    ) -> str:
        """Dump recent logcat lines, optionally filtered to a single ``tag``."""
        if tag:
            # Do not pass -t to logcat alongside -s: Android logcat applies -t
            # to the unfiltered ring buffer before tag filtering, which drops
            # target tag lines on busy emulators. Slice the filtered output instead.
            args = ["logcat", "-d", "-v", "threadtime", "-s", f"{tag}:V"]
            proc = self.adb(*args, timeout=timeout, check=False)
            if lines > 0 and proc.stdout:
                output_lines = proc.stdout.splitlines()
                if len(output_lines) > lines:
                    return "\n".join(output_lines[-lines:]) + "\n"
            return proc.stdout
        args = ["logcat", "-d", "-v", "threadtime", "-t", str(lines)]
        proc = self.adb(*args, timeout=timeout, check=False)
        return proc.stdout

    def wait_for_log(
        self,
        pattern: Union[str, Pattern[str]],
        tag: Optional[str] = None,
        timeout: float = 15.0,
        *,
        poll_interval: float = 0.3,
        lines: int = 500,
    ) -> str:
        """Poll logcat until a line matches ``pattern`` and return the matching line."""
        regex = re.compile(pattern) if isinstance(pattern, str) else pattern
        deadline = time.monotonic() + float(timeout)
        last_dump = ""
        while time.monotonic() < deadline:
            last_dump = self.logcat_dump(tag=tag, lines=lines)
            for line in last_dump.splitlines():
                if regex.search(line):
                    return line
            time.sleep(poll_interval)
        tail = "\n".join(last_dump.splitlines()[-20:])
        raise TimeoutError(
            f"Timed out after {timeout:.1f}s waiting for log pattern {regex.pattern!r} "
            f"(tag={tag!r}) on {self.serial}.\nRecent logcat:\n{tail}"
        )


@dataclass
class EmulatorHandle:
    """Handle for an Android emulator process started by DeviceManager."""

    avd_name: str
    port: int
    serial: str
    process: subprocess.Popen
    log_file: Optional[Path] = None

    def is_running(self) -> bool:
        """Return True if the emulator subprocess has not exited."""
        return self.process.poll() is None


class DeviceManager:
    """Manages device discovery and lifecycle for emulators started by E2E tests."""

    def __init__(
        self,
        adb_path: Optional[str] = None,
        emulator_path: Optional[str] = None,
        log_dir: Optional[Path] = None,
    ) -> None:
        self._adb_path = adb_path
        self._emulator_path = emulator_path
        self._log_dir = Path(log_dir) if log_dir is not None else None
        self._started_emulators: list[EmulatorHandle] = []
        atexit.register(self.stop_started_emulators)

    @property
    def adb_path(self) -> str:
        if self._adb_path is None:
            self._adb_path = find_adb()
        return self._adb_path

    @property
    def emulator_path(self) -> str:
        if self._emulator_path is None:
            self._emulator_path = find_emulator()
        return self._emulator_path

    @property
    def started_emulators(self) -> list[EmulatorHandle]:
        """Return a shallow copy of emulator handles started by this manager."""
        return list(self._started_emulators)

    def _active_emulator_ports(self) -> set[int]:
        ports: set[int] = set()
        for serial, _ in list_devices(self.adb_path):
            match = _EMULATOR_PORT_RE.match(serial)
            if match:
                ports.add(int(match.group(1)))
        for handle in self._started_emulators:
            if handle.is_running():
                ports.add(handle.port)
        return ports

    def _pick_free_console_port(self, exclude_ports: Optional[set[int]] = None) -> int:
        used = self._active_emulator_ports()
        if exclude_ports:
            used.update(exclude_ports)
        for port in range(_DEFAULT_EMULATOR_MIN_PORT, _DEFAULT_EMULATOR_MAX_PORT + 1, 2):
            if port in used:
                continue
            if _is_loopback_port_free(port) and _is_loopback_port_free(port + 1):
                return port
        raise RuntimeError(
            f"No free Android emulator console port available in "
            f"{_DEFAULT_EMULATOR_MIN_PORT}..{_DEFAULT_EMULATOR_MAX_PORT}"
        )

    def _select_avd(
        self,
        avd_name: Optional[str] = None,
        *,
        exclude_avds: Optional[set[str]] = None,
    ) -> tuple[str, bool]:
        """Select an AVD name and whether ``-read-only`` is needed because it is already in use."""
        available = list_avds(self.emulator_path)
        if not available:
            raise RuntimeError("No Android Virtual Devices found via `emulator -list-avds`.")

        excluded = exclude_avds or set()
        if avd_name is not None:
            if avd_name not in available:
                raise RuntimeError(
                    f"Requested AVD '{avd_name}' not found. Available AVDs: {available}"
                )
            return avd_name, avd_name in excluded

        candidates = [name for name in available if name not in excluded]
        if _PREFERRED_DEFAULT_AVD in candidates:
            return _PREFERRED_DEFAULT_AVD, False
        if candidates:
            return candidates[0], False

        # All AVDs are already running; reuse one in read-only mode on a new port.
        if _PREFERRED_DEFAULT_AVD in available:
            return _PREFERRED_DEFAULT_AVD, True
        return available[0], True

    def _find_running_avd_device(self, avd_name: str) -> Optional[AdbDevice]:
        for serial in list_online_devices(self.adb_path):
            if not serial.startswith("emulator-"):
                continue
            dev = AdbDevice(serial, self.adb_path)
            if dev.get_avd_name() == avd_name:
                return dev
        return None

    def _running_avd_names(self) -> set[str]:
        """Return AVD names of all currently running emulators."""
        running: set[str] = set()
        for serial in list_online_devices(self.adb_path):
            if not serial.startswith("emulator-"):
                continue
            avd = AdbDevice(serial, self.adb_path).get_avd_name()
            if avd:
                running.add(avd)
        for handle in self._started_emulators:
            if handle.is_running():
                running.add(handle.avd_name)
        return running

    def start_emulator(
        self,
        avd_name: Optional[str] = None,
        *,
        boot_timeout: int = 180,
        headless: bool = True,
        port: Optional[int] = None,
        read_only: bool = False,
        extra_args: Optional[Sequence[str]] = None,
    ) -> tuple[AdbDevice, EmulatorHandle]:
        """Start an Android emulator on an explicit console port and wait for boot."""
        running_avds = self._running_avd_names()
        resolved_avd, auto_read_only = self._select_avd(avd_name, exclude_avds=running_avds)
        use_read_only = read_only or auto_read_only
        console_port = port if port is not None else self._pick_free_console_port()
        serial = f"emulator-{console_port}"

        cmd: list[str] = [
            self.emulator_path,
            "-avd",
            resolved_avd,
            "-port",
            str(console_port),
        ]
        if headless:
            cmd.extend(["-no-window", "-no-audio", "-no-boot-anim"])
        else:
            cmd.append("-no-audio")
        if use_read_only:
            cmd.append("-read-only")
        if extra_args:
            cmd.extend(str(arg) for arg in extra_args)

        log_dir = self._log_dir or Path(tempfile.gettempdir()) / "jugg-e2e-emulators"
        log_dir.mkdir(parents=True, exist_ok=True)
        log_path = log_dir / f"{resolved_avd}-{console_port}-{int(time.time())}.log"
        log_fp = log_path.open("w", encoding="utf-8")

        popen_kwargs: dict[str, Any] = {
            "stdin": subprocess.DEVNULL,
            "stdout": log_fp,
            "stderr": subprocess.STDOUT,
        }
        if sys.platform != "win32":
            popen_kwargs["start_new_session"] = True

        try:
            proc = subprocess.Popen(cmd, **popen_kwargs)
        finally:
            log_fp.close()

        handle = EmulatorHandle(
            avd_name=resolved_avd,
            port=console_port,
            serial=serial,
            process=proc,
            log_file=log_path,
        )
        self._started_emulators.append(handle)
        device = AdbDevice(serial, self.adb_path)

        def _check_alive() -> None:
            rc = proc.poll()
            if rc is not None:
                log_tail = ""
                if log_path.is_file():
                    lines = log_path.read_text(encoding="utf-8", errors="replace").splitlines()
                    log_tail = "\n".join(lines[-30:])
                raise RuntimeError(
                    f"Emulator '{resolved_avd}' ({serial}) exited prematurely with code {rc}.\n"
                    f"Log ({log_path}):\n{log_tail}"
                )

        try:
            device.wait_boot_completed(timeout=boot_timeout, abort_check=_check_alive)
        except BaseException:
            self.stop_emulator(handle)
            raise

        return device, handle

    def ensure_online_device(
        self,
        preferred_serial: Optional[str] = None,
        avd_name: Optional[str] = None,
        boot_timeout: int = 180,
        headless: bool = True,
        *,
        allow_physical: bool = False,
    ) -> AdbDevice:
        """Return an online AdbDevice, reusing a matching target or booting an AVD.

        Unless ``preferred_serial`` is explicitly provided or ``allow_physical=True``,
        physical devices are ignored so tests never target a developer's phone by mistake.
        """
        online = list_online_devices(self.adb_path)

        if preferred_serial is not None:
            if preferred_serial not in online:
                raise RuntimeError(
                    f"Preferred device '{preferred_serial}' is not online. "
                    f"Online devices: {online}"
                )
            device = AdbDevice(preferred_serial, self.adb_path)
            device.wait_boot_completed(timeout=min(boot_timeout, 60))
            return device

        if avd_name is not None:
            existing = self._find_running_avd_device(avd_name)
            if existing is not None:
                existing.wait_boot_completed(timeout=min(boot_timeout, 60))
                return existing
            device, _ = self.start_emulator(
                avd_name=avd_name,
                boot_timeout=boot_timeout,
                headless=headless,
            )
            return device

        emulators = [s for s in online if s.startswith("emulator-")]
        if emulators:
            preferred_emu = self._find_running_avd_device(_PREFERRED_DEFAULT_AVD)
            if preferred_emu is not None:
                preferred_emu.wait_boot_completed(timeout=min(boot_timeout, 60))
                return preferred_emu
            device = AdbDevice(emulators[0], self.adb_path)
            device.wait_boot_completed(timeout=min(boot_timeout, 60))
            return device

        if allow_physical and online:
            device = AdbDevice(online[0], self.adb_path)
            device.wait_boot_completed(timeout=min(boot_timeout, 60))
            return device

        device, _ = self.start_emulator(
            avd_name=None,
            boot_timeout=boot_timeout,
            headless=headless,
        )
        return device

    def ensure_multiple_devices(
        self,
        count: int = 2,
        *,
        preferred_serials: Optional[Sequence[str]] = None,
        avd_names: Optional[Sequence[str]] = None,
        boot_timeout: int = 180,
        headless: bool = True,
        allow_physical: bool = False,
    ) -> list[AdbDevice]:
        """Ensure at least ``count`` online devices are available, booting extra AVDs if needed."""
        if count < 1:
            raise ValueError(f"count must be >= 1, got {count}")

        devices: list[AdbDevice] = []
        seen_serials: set[str] = set()
        running_avds = self._running_avd_names()

        online = list_online_devices(self.adb_path)
        if preferred_serials:
            for serial in preferred_serials:
                if serial in online and serial not in seen_serials:
                    dev = AdbDevice(serial, self.adb_path)
                    dev.wait_boot_completed(timeout=min(boot_timeout, 60))
                    devices.append(dev)
                    seen_serials.add(serial)
                    avd = dev.get_avd_name()
                    if avd:
                        running_avds.add(avd)
        else:
            emulators = [s for s in online if s.startswith("emulator-")]
            if allow_physical:
                ordered = emulators + [s for s in online if not s.startswith("emulator-")]
            else:
                ordered = emulators
            for serial in ordered:
                if len(devices) >= count:
                    break
                dev = AdbDevice(serial, self.adb_path)
                dev.wait_boot_completed(timeout=min(boot_timeout, 60))
                devices.append(dev)
                seen_serials.add(serial)
                avd = dev.get_avd_name()
                if avd:
                    running_avds.add(avd)

        requested_avds = list(avd_names) if avd_names else []
        avd_cursor = 0
        while len(devices) < count:
            target_avd: Optional[str] = None
            if avd_cursor < len(requested_avds):
                target_avd = requested_avds[avd_cursor]
                avd_cursor += 1
            resolved_avd, needs_ro = self._select_avd(target_avd, exclude_avds=running_avds)
            dev, _ = self.start_emulator(
                avd_name=resolved_avd,
                boot_timeout=boot_timeout,
                headless=headless,
                read_only=needs_ro,
            )
            devices.append(dev)
            seen_serials.add(dev.serial)
            running_avds.add(resolved_avd)

        return devices[:count]

    def stop_emulator(self, handle: EmulatorHandle, timeout: int = 30) -> None:
        """Stop a single emulator handle cleanly via ``adb emu kill`` with process-group fallback."""
        dev = AdbDevice(handle.serial, self.adb_path)
        try:
            dev.adb("emu", "kill", timeout=10, check=False)
        except (OSError, subprocess.SubprocessError):
            pass

        if handle.is_running():
            try:
                handle.process.wait(timeout=min(timeout, 15))
            except subprocess.TimeoutExpired:
                try:
                    if sys.platform != "win32":
                        try:
                            os.killpg(handle.process.pid, signal.SIGTERM)
                        except OSError:
                            handle.process.terminate()
                    else:
                        handle.process.terminate()
                    handle.process.wait(timeout=5)
                except (OSError, subprocess.TimeoutExpired):
                    try:
                        if sys.platform != "win32":
                            try:
                                os.killpg(handle.process.pid, signal.SIGKILL)
                            except OSError:
                                handle.process.kill()
                        else:
                            handle.process.kill()
                        handle.process.wait(timeout=5)
                    except (OSError, subprocess.TimeoutExpired):
                        pass

        if handle in self._started_emulators:
            self._started_emulators.remove(handle)

    def stop_started_emulators(self, timeout: int = 30) -> None:
        """Stop only the emulators started by this DeviceManager instance."""
        for handle in list(self._started_emulators):
            self.stop_emulator(handle, timeout=timeout)
