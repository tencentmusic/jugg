"""jugglib — Jugg CLI shared library (cross-platform Python replacement for _lib.sh).

Provides: port detection, projectDir resolution, record session management,
          HTTP dispatch, JSON parsing utilities, async compile polling.
"""

from __future__ import annotations

from jugg_paths import global_root, set_global_root_override, standalone_project_log_dir

import contextlib
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import urllib.error
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterable, Optional, Union


# ─── CLI config isolation ────────────────────────────────────────────────────

_DEFAULT_PORT_START = 12320
_DEFAULT_PORT_END = 12329
_ALLOWED_CONFIG_KEYS = frozenset({
    "juggRootDir",
    "portRange",
    "cacheDir",
    "launcher",
    "runtime",
    "processLeaseDir",
})


@dataclass(frozen=True)
class CliConfig:
    """Optional isolated runtime/CLI configuration loaded via --config or JUGG_CONFIG."""
    jugg_root_dir: Optional[Path] = None
    port_range: Optional[tuple[int, int]] = None
    cache_dir: Optional[Path] = None
    launcher: Optional[Path] = None
    runtime: Optional[str] = None
    process_lease_dir: Optional[Path] = None


_cli_config: Optional[CliConfig] = None


def _is_ascii_digits(text: str) -> bool:
    return bool(text) and all("0" <= ch <= "9" for ch in text)


def _parse_port_range_str(raw: str) -> tuple[int, int]:
    trimmed = raw.strip()
    if not trimmed:
        raise ValueError("portRange must not be empty")
    if "-" in trimmed:
        parts = trimmed.split("-")
        if len(parts) != 2:
            raise ValueError(f"Invalid portRange '{raw}': expected '<port>' or '<start>-<end>'")
        start_s, end_s = parts[0].strip(), parts[1].strip()
        if not _is_ascii_digits(start_s) or not _is_ascii_digits(end_s):
            raise ValueError(f"Invalid portRange '{raw}': ports must be integers")
        start, end = int(start_s), int(end_s)
    else:
        if not _is_ascii_digits(trimmed):
            raise ValueError(f"Invalid portRange '{raw}': port must be an integer")
        start = end = int(trimmed)
    if start < 1 or end > 65535 or start > end:
        raise ValueError(f"Invalid portRange '{raw}': must satisfy 1 <= start <= end <= 65535")
    return (start, end)


def _parse_port_range(value: Any) -> tuple[int, int]:
    if isinstance(value, bool):
        raise ValueError("Invalid 'portRange': boolean is not a valid port")
    if isinstance(value, int):
        if value < 1 or value > 65535:
            raise ValueError(f"Invalid 'portRange': port {value} must be in 1..65535")
        return (value, value)
    if isinstance(value, list):
        if len(value) != 2 or any(isinstance(item, bool) or not isinstance(item, int) for item in value):
            raise ValueError("Invalid 'portRange': list must contain exactly two integers [start, end]")
        start, end = value[0], value[1]
        if start < 1 or end > 65535 or start > end:
            raise ValueError("Invalid 'portRange': must satisfy 1 <= start <= end <= 65535")
        return (start, end)
    if isinstance(value, str):
        return _parse_port_range_str(value)
    raise ValueError("Invalid 'portRange': expected [start, end], int, or 'start-end' string")


def _parse_config_path(value: Any, field: str, config_dir: Path) -> Path:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"Invalid '{field}': must be a non-empty string path")
    expanded = Path(os.path.expanduser(value.strip()))
    if not expanded.is_absolute():
        return (config_dir / expanded).resolve()
    return expanded


def load_config(path: Union[str, Path]) -> CliConfig:
    """Load and validate an isolated CLI config JSON file and apply it to jugglib."""
    global _cli_config
    config_path = Path(os.path.expanduser(str(path)))
    if not config_path.is_file():
        raise FileNotFoundError(f"Config file not found: {config_path}")
    raw_text = config_path.read_text(encoding="utf-8")
    try:
        data = json.loads(raw_text)
    except ValueError as exc:
        raise ValueError(f"Invalid JSON: {exc}") from exc
    if not isinstance(data, dict):
        raise ValueError("Config file root must be a JSON object")
    unknown_keys = sorted(key for key in data if key not in _ALLOWED_CONFIG_KEYS)
    if unknown_keys:
        raise ValueError(f"Unknown config key(s): {', '.join(unknown_keys)}")

    config_dir = config_path.resolve().parent
    jugg_root_dir: Optional[Path] = None
    if data.get("juggRootDir") is not None:
        jugg_root_dir = _parse_config_path(data["juggRootDir"], "juggRootDir", config_dir)

    port_range: Optional[tuple[int, int]] = None
    if data.get("portRange") is not None:
        port_range = _parse_port_range(data["portRange"])

    cache_dir: Optional[Path] = None
    if data.get("cacheDir") is not None:
        cache_dir = _parse_config_path(data["cacheDir"], "cacheDir", config_dir)
    elif jugg_root_dir is not None:
        cache_dir = jugg_root_dir / "cache"

    launcher: Optional[Path] = None
    if data.get("launcher") is not None:
        launcher = _parse_config_path(data["launcher"], "launcher", config_dir)

    runtime: Optional[str] = None
    if data.get("runtime") is not None:
        raw_runtime = data["runtime"]
        if not isinstance(raw_runtime, str) or raw_runtime not in ("idea", "standalone"):
            raise ValueError("Invalid 'runtime': expected 'idea' or 'standalone'")
        runtime = raw_runtime

    process_lease_dir: Optional[Path] = None
    if data.get("processLeaseDir") is not None:
        process_lease_dir = _parse_config_path(data["processLeaseDir"], "processLeaseDir", config_dir)
    elif jugg_root_dir is not None:
        process_lease_dir = jugg_root_dir / "instances"

    config = CliConfig(
        jugg_root_dir=jugg_root_dir,
        port_range=port_range,
        cache_dir=cache_dir,
        launcher=launcher,
        runtime=runtime,
        process_lease_dir=process_lease_dir,
    )
    _cli_config = config
    set_global_root_override(config.jugg_root_dir)
    return config


def reset_config() -> None:
    """Clear any loaded CLI config and restore default path/port resolution."""
    global _cli_config
    _cli_config = None
    set_global_root_override(None)


def get_config() -> Optional[CliConfig]:
    """Return the active loaded CLI config, or None when using default settings."""
    return _cli_config


def _port_range_bounds() -> tuple[int, int]:
    if _cli_config is not None and _cli_config.port_range is not None:
        return _cli_config.port_range
    env_range = os.environ.get("JUGG_MCP_PORT_RANGE", "").strip()
    if env_range:
        return _parse_port_range_str(env_range)
    return (_DEFAULT_PORT_START, _DEFAULT_PORT_END)


def _port_range() -> range:
    start, end = _port_range_bounds()
    return range(start, end + 1)


def _port_range_label() -> str:
    start, end = _port_range_bounds()
    return str(start) if start == end else f"{start}-{end}"


def _standalone_subprocess_env() -> Optional[dict[str, str]]:
    """Build subprocess env overrides from loaded CLI config without mutating os.environ."""
    if _cli_config is None:
        return None
    overrides: dict[str, str] = {}
    if _cli_config.jugg_root_dir is not None:
        overrides["JUGG_ROOT_DIR"] = str(_cli_config.jugg_root_dir)
    if _cli_config.port_range is not None:
        start, end = _cli_config.port_range
        overrides["JUGG_MCP_PORT_RANGE"] = f"{start}-{end}"
    if _cli_config.process_lease_dir is not None:
        overrides["JUGG_PROCESS_LEASE_DIR"] = str(_cli_config.process_lease_dir)
    if not overrides:
        return None
    env = os.environ.copy()
    env.update(overrides)
    return env


# ─── cache paths (overridable via config/env) ────────────────────────────────

def _cache_dir() -> Path:
    if _cli_config is not None and _cli_config.cache_dir is not None:
        return _cli_config.cache_dir
    d = os.environ.get("JUGG_CACHE_DIR")
    if d:
        return Path(d)
    if sys.platform == "win32":
        base = Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData" / "Local"))
    else:
        base = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache"))
    return base / "jugg"


def _port_cache_path() -> Path:
    if _cli_config is not None and _cli_config.cache_dir is not None:
        return _cli_config.cache_dir / "port"
    p = os.environ.get("JUGG_PORT_CACHE")
    return Path(p) if p else _cache_dir() / "port"


def _record_session_path() -> Path:
    p = os.environ.get("JUGG_RECORD_SESSION")
    return Path(p) if p else _cache_dir() / "record_session"


def _ensure_cache_dir() -> None:
    _port_cache_path().parent.mkdir(parents=True, exist_ok=True)


# ─── port cache ──────────────────────────────────────────────────────────────

def read_port_cache() -> str:
    path = _port_cache_path()
    if path.is_file():
        return path.read_text().strip()
    return ""


def write_port_cache(port: int) -> None:
    _ensure_cache_dir()
    _port_cache_path().write_text(str(port))


# ─── port detection ──────────────────────────────────────────────────────────


@dataclass
class PortProbeResult:
    """Result of probing one local Jugg MCP port."""
    ok: bool
    summary: str
    retryable: bool


@dataclass
class RuntimeEndpoint:
    """One discovered IDEA or standalone MCP runtime."""
    port: int
    runtime_type: str
    projects: list[str]
    projects_known: bool = True
    discovery_errors: tuple[str, ...] = ()
    capabilities: tuple[str, ...] = ()


@dataclass
class StandaloneLaunch:
    """Detached standalone process and the file receiving its startup output."""
    process: subprocess.Popen
    log_path: Path


_selected_runtime_port: Optional[int] = None
_selected_project_dir: str = ""
_selected_project_registered: bool = True
runtime_type_override: str = ""
device_serial_override: str = ""
_STANDALONE_STARTUP_TIMEOUT_SECONDS = 60
_STANDALONE_STARTUP_HEARTBEAT_SECONDS = 10
_STANDALONE_STARTUP_POLL_INTERVAL_SECONDS = 0.2
_RUNTIME_DISCOVERY_PROGRESS_DELAY_SECONDS = 1.0
_STANDALONE_LAUNCH_LOCK_TIMEOUT_SECONDS = _STANDALONE_STARTUP_TIMEOUT_SECONDS + 15
_STANDALONE_RUNTIME_LOG_READ_BYTES = 1024 * 1024
_STANDALONE_RUNTIME_LOG_LINE_MAX_CHARS = 500
_WINDOWS_CREATE_NEW_PROCESS_GROUP = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x00000200)
_WINDOWS_CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
_JUGG_RUNTIME_LOG_PATTERN = re.compile(
    r"^\[[^]]+\]\s+\[[^]]+\]\s+\[([^]]+)\]\s+(.*)$"
)


def _file_sha256(path: Path) -> str:
    try:
        digest = hashlib.sha256()
        with path.open("rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(chunk)
        return digest.hexdigest()
    except OSError:
        return "unavailable"

DEVICE_TARGET_TOOLS = {
    "restart",
    "deploy",
    "instrument",
    "clean-reinstall",
    "gradle-build",
    "devices",
    "layout-dump",
    "view-locate",
    "view-inspect",
    "activity-stack",
    "tap",
    "status",
    "wait-logs",
    "exec",
    "report-prepare",
}
PROJECT_REGISTRATION_REJECTED_ERRORS = {
    "INVALID_JSON_RPC",
    "METHOD_NOT_SUPPORTED",
    "TOOL_NOT_FOUND",
    "INVALID_PARAMS",
    "PROJECT_NOT_INITIALIZED",
}


def _is_connection_refused(reason: Any) -> bool:
    if isinstance(reason, ConnectionRefusedError):
        return True
    return isinstance(reason, OSError) and getattr(reason, "errno", None) in (61, 111)


def _is_timeout(reason: Any) -> bool:
    return isinstance(reason, (TimeoutError, socket.timeout))


def _summarize_probe_exception(exc: Exception) -> PortProbeResult:
    if isinstance(exc, urllib.error.HTTPError):
        return PortProbeResult(False, f"http {exc.code}", exc.code >= 500)
    if isinstance(exc, urllib.error.URLError):
        reason = exc.reason
        if _is_connection_refused(reason):
            return PortProbeResult(False, "connection refused", False)
        if _is_timeout(reason):
            return PortProbeResult(False, "timed out", True)
        return PortProbeResult(False, f"url error: {reason}", True)
    if _is_timeout(exc):
        return PortProbeResult(False, "timed out", True)
    return PortProbeResult(False, f"{type(exc).__name__}: {exc}", True)


def _probe_port(port: int) -> PortProbeResult:
    """Ping a port and keep the failure reason for diagnostics."""
    try:
        body = json.dumps({
            "jsonrpc": "2.0", "id": 1, "method": "ping", "params": {}
        }).encode()
        req = urllib.request.Request(
            f"http://localhost:{port}/jugg-mcp",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=1) as resp:
            data = resp.read().decode()
            if '"jsonrpc"' in data:
                return PortProbeResult(True, "ok", False)
            return PortProbeResult(False, "unexpected response", False)
    except Exception as exc:
        return _summarize_probe_exception(exc)


def ping_port(port: int) -> bool:
    """Ping a port; return True if the Jugg MCP endpoint responds."""
    return _probe_port(port).ok


def _scan_ports(ports: Iterable[int]) -> dict[int, PortProbeResult]:
    port_list = list(ports)
    if not port_list:
        return {}
    with ThreadPoolExecutor(max_workers=min(len(port_list), 32)) as executor:
        results = executor.map(_probe_port, port_list)
    return dict(zip(port_list, results))


def _print_port_probe_failure(results: dict[int, PortProbeResult]) -> None:
    print(f"ERROR: No Jugg IDEA or standalone runtime found on ports {_port_range_label()}.", file=sys.stderr)
    print("Port probe summary:", file=sys.stderr)
    for port in _port_range():
        result = results.get(port)
        summary = result.summary if result else "not checked"
        print(f"  {port}: {summary}", file=sys.stderr)


def _print_runtime_discovery_failure(endpoints: Iterable[RuntimeEndpoint]) -> None:
    failed = [endpoint for endpoint in endpoints if endpoint.discovery_errors]
    if not failed:
        return
    print("Runtime discovery summary:", file=sys.stderr)
    for endpoint in failed:
        details = "; ".join(endpoint.discovery_errors)
        print(f"  {endpoint.port}: ping ok; {details}", file=sys.stderr)


def _discovery_call(port: int, tool: str) -> dict:
    body = json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {"name": tool, "arguments": {}},
    }).encode()
    request = urllib.request.Request(
        f"http://localhost:{port}/jugg-mcp",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=2) as response:
        return json.loads(response.read().decode())


def _read_runtime_endpoint(port: int) -> RuntimeEndpoint:
    runtime_type = "unknown"
    capabilities: tuple[str, ...] = ()
    projects: list[str] = []
    projects_known = False
    discovery_errors: list[str] = []
    try:
        version = extract_structured(_discovery_call(port, "version"))
        if version.get("status") == "OK":
            version_data = version.get("data", {})
            runtime_type = version_data.get("runtimeType", "unknown")
            capabilities = tuple(version_data.get("capabilities", []))
            if "runtimeType" not in version_data:
                discovery_errors.append("version response missing runtimeType")
        else:
            discovery_errors.append(f"version returned status {version.get('status', 'unknown')}")
    except Exception as error:
        discovery_errors.append(f"version {_summarize_probe_exception(error).summary}")
    try:
        project_result = extract_structured(_discovery_call(port, "list-projects"))
        project_items = project_result.get("data", {}).get("projects")
        if project_result.get("status") == "OK" and isinstance(project_items, list):
            projects = [
                item.get("projectDir", "")
                for item in project_items
                if isinstance(item, dict) and item.get("projectDir")
            ]
            projects_known = True
        elif project_result.get("status") == "OK":
            discovery_errors.append("list-projects response missing projects")
        else:
            discovery_errors.append(
                f"list-projects returned status {project_result.get('status', 'unknown')}"
            )
    except Exception as error:
        discovery_errors.append(f"list-projects {_summarize_probe_exception(error).summary}")
    return RuntimeEndpoint(port, runtime_type, projects, projects_known, tuple(discovery_errors), capabilities)


def discover_runtime_endpoints() -> list[RuntimeEndpoint]:
    """Probe all MCP ports and return their runtime/project ownership."""
    results: dict[int, PortProbeResult] = {}
    cached = read_port_cache()
    scan_results = _scan_ports(_port_range())
    results.update(scan_results)
    retry_ports = [
        port for port, result in results.items()
        if not result.ok and result.retryable
    ]
    if retry_ports:
        time.sleep(0.2)
        results.update(_scan_ports(retry_ports))
    ports = [port for port, result in results.items() if result.ok]
    if cached and cached.isdigit() and int(cached) in ports:
        ports.remove(int(cached))
        ports.insert(0, int(cached))
    return [_read_runtime_endpoint(port) for port in ports]


def reset_runtime_selection() -> None:
    """Forget the in-process runtime selection."""
    global _selected_runtime_port, _selected_project_dir, _selected_project_registered
    _selected_runtime_port = None
    _selected_project_dir = ""
    _selected_project_registered = True


def _has_gradle_settings(directory: Path) -> bool:
    return (directory / "settings.gradle").is_file() or (directory / "settings.gradle.kts").is_file()


def _discover_child_gradle_projects(root_dir: Path, max_depth: int = 2) -> list[Path]:
    if not root_dir.is_dir():
        return []
    candidates: list[Path] = []
    pending: list[tuple[Path, int]] = [(root_dir, 0)]
    while pending:
        directory, depth = pending.pop(0)
        if depth >= max_depth:
            continue
        try:
            children = sorted(directory.iterdir(), key=lambda path: path.name)
        except OSError:
            continue
        for child in children:
            if not child.is_dir() or child.name.startswith(".") or child.name == "build":
                continue
            if _has_gradle_settings(child):
                candidates.append(child)
                continue
            pending.append((child, depth + 1))
    return candidates


def _child_projects_in_endpoints(parent_dir: str, endpoints: list[RuntimeEndpoint]) -> list[str]:
    parent_key = _project_dir_key(parent_dir).rstrip("/")
    prefix = "/" if not parent_key else parent_key + "/"
    idea_children: dict[str, str] = {}
    all_children: dict[str, str] = {}
    for endpoint in endpoints:
        if not _matches_runtime_override(endpoint):
            continue
        for project in endpoint.projects:
            if not project:
                continue
            key = _project_dir_key(project)
            if not key.startswith(prefix):
                continue
            all_children.setdefault(key, project)
            if endpoint.runtime_type == "idea":
                idea_children.setdefault(key, project)
    if idea_children:
        return list(idea_children.values())
    return list(all_children.values())


def _fail_ambiguous_child_projects(parent_dir: str, candidates: list[str]) -> None:
    print(
        f"ERROR: Multiple Android/Gradle projects found under '{parent_dir}':",
        file=sys.stderr,
    )
    for candidate in candidates:
        print(f"       - {candidate}", file=sys.stderr)
    print(
        "       Run this command inside the target project or pass --project-dir <path>.",
        file=sys.stderr,
    )
    sys.exit(1)


def _resolve_child_project_for_parent_dir(
    display_project_dir: str,
    endpoints: list[RuntimeEndpoint],
) -> Optional[str]:
    if _has_gradle_settings(Path(display_project_dir)):
        return None
    endpoint_children = _child_projects_in_endpoints(display_project_dir, endpoints)
    if len(endpoint_children) == 1:
        return endpoint_children[0]
    if len(endpoint_children) > 1:
        _fail_ambiguous_child_projects(display_project_dir, endpoint_children)

    disk_children = _discover_child_gradle_projects(Path(display_project_dir))
    if len(disk_children) == 1:
        return str(disk_children[0])
    if len(disk_children) > 1:
        _fail_ambiguous_child_projects(display_project_dir, [str(path) for path in disk_children])
    return None


def candidate_project_dir() -> str:
    """Resolve the project a standalone daemon should initialize."""
    if project_dir_override:
        trimmed = project_dir_override.strip()
        if not trimmed:
            return trimmed
        return _resolve_to_absolute_path(_convert_posix_style_windows_path(trimmed))
    current = Path.cwd().resolve()
    for directory in (current, *current.parents):
        if _has_gradle_settings(directory):
            return str(directory)
    return str(current)


def _is_project_lock_held(project_dir: str) -> bool:
    lock_file = Path(project_dir) / "build" / "jugg" / "runtime.lock"
    if not lock_file.is_file():
        return False
    try:
        with lock_file.open("a+b") as handle:
            if sys.platform == "win32":
                import msvcrt
                handle.seek(0)
                try:
                    msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
                except OSError:
                    return True
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
                return False
            import fcntl
            try:
                fcntl.lockf(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB, 1)
            except OSError:
                return True
            fcntl.lockf(handle.fileno(), fcntl.LOCK_UN, 1)
            return False
    except (ImportError, OSError):
        return False


def _read_runtime_owner_type(owner_file: Path) -> str:
    try:
        if owner_file.is_file():
            return json.loads(owner_file.read_text()).get("runtimeType", "")
    except (OSError, ValueError, TypeError):
        pass
    return ""


def _preferred_runtime_type(project_dir: str) -> str:
    jugg_dir = Path(project_dir) / "build" / "jugg"
    current_owner = _read_runtime_owner_type(jugg_dir / "runtime.lock.owner.json")
    if current_owner and _is_project_lock_held(project_dir):
        return current_owner
    return _read_runtime_owner_type(jugg_dir / "runtime.owner.json")


def set_runtime_type_override(runtime_type: str) -> None:
    """Set an explicit IDEA or standalone Runtime selection."""
    global runtime_type_override
    runtime_type_override = runtime_type


def set_device_serial_override(device_serial: str) -> None:
    """Set the request-scoped adb serial injected into device-targeting tools."""
    global device_serial_override
    device_serial_override = device_serial.strip()


def _matches_runtime_override(endpoint: RuntimeEndpoint) -> bool:
    if not runtime_type_override:
        return True
    if endpoint.runtime_type == runtime_type_override:
        return True
    return runtime_type_override == "idea" and endpoint.runtime_type == "unknown"


def _select_runtime(
    endpoints: list[RuntimeEndpoint],
    project_dir: str,
    allow_parent_project: bool = True,
) -> Optional[RuntimeEndpoint]:
    matching = [
        endpoint for endpoint in endpoints
        if _runtime_owns_project(endpoint, project_dir, allow_parent_project)
        and _matches_runtime_override(endpoint)
    ]
    if matching:
        if runtime_type_override:
            return matching[0]
        idea = next((endpoint for endpoint in matching if endpoint.runtime_type == "idea"), None)
        if idea:
            return idea
        preferred_type = _preferred_runtime_type(project_dir)
        if preferred_type:
            preferred = next((endpoint for endpoint in matching if endpoint.runtime_type == preferred_type), None)
            if preferred:
                return preferred
        return matching[0]
    return next(
        (
            endpoint for endpoint in endpoints
            if endpoint.runtime_type == "unknown" and not endpoint.projects_known and _matches_runtime_override(endpoint)
        ),
        None,
    )


def _select_runtime_or_standalone(
    endpoints: list[RuntimeEndpoint],
    project_dir: str,
    allow_parent_project: bool = True,
) -> tuple[Optional[RuntimeEndpoint], bool]:
    selected = _select_runtime(endpoints, project_dir, allow_parent_project)
    if selected is not None:
        return selected, True
    if runtime_type_override == "idea":
        return None, False
    standalone = next(
        (
            endpoint for endpoint in endpoints
            if endpoint.runtime_type == "standalone" and _matches_runtime_override(endpoint)
        ),
        None,
    )
    return standalone, False


def _runtime_owns_project(
    endpoint: RuntimeEndpoint,
    project_dir: str,
    allow_parent_project: bool,
) -> bool:
    matched = match_project_dir(project_dir, endpoint.projects)
    if not matched:
        return False
    return allow_parent_project or _project_dir_key(matched) == _project_dir_key(project_dir)


def _standalone_launcher_path() -> Path:
    if _cli_config is not None and _cli_config.launcher is not None:
        return _cli_config.launcher
    configured = os.environ.get("JUGG_STANDALONE_LAUNCHER")
    if configured:
        return Path(configured)
    executable = "jugg-standalone.bat" if sys.platform == "win32" else "jugg-standalone"
    return global_root() / "standalone" / "bin" / executable


def _standalone_java_command() -> str:
    java_home = os.environ.get("JAVA_HOME", "")
    if java_home:
        executable = "java.exe" if sys.platform == "win32" else "java"
        java = Path(java_home) / "bin" / executable
        if java.is_file():
            return str(java)
    return shutil.which("java") or "java"


_WINDOWS_CMD_QUOTE_CHARS = frozenset(' \t&<>()@^|,;=!')


def _quote_windows_cmd_arg(arg: str) -> str:
    """Quote one argument for cmd.exe while preserving MSVC backslash escaping."""
    if arg and not any(ch in _WINDOWS_CMD_QUOTE_CHARS for ch in arg) and '"' not in arg:
        return arg
    quoted = subprocess.list2cmdline([arg])
    if quoted.startswith('"') and quoted.endswith('"'):
        return quoted
    # subprocess.list2cmdline only wraps spaces, tabs, or empty strings; add quotes
    # for cmd metacharacters while keeping trailing backslashes escaped before `"`.
    trailing_backslashes = len(arg) - len(arg.rstrip("\\"))
    return '"' + quoted + ("\\" * trailing_backslashes) + '"'


def _standalone_launcher_command(launcher: Path, args: list[str]) -> Union[list[str], str]:
    """Build the subprocess command for invoking the standalone launcher.

    On Windows, batch files (.bat/.cmd) must be passed to subprocess as a single
    `cmd /d /s /c "..."` string so CreateProcess forwards the outer quotes verbatim,
    `/d` disables AutoRun interference, and `/s` strips only the outer quote pair.
    """
    command = [str(launcher), *args]
    if sys.platform == "win32" and launcher.suffix.lower() in (".bat", ".cmd"):
        inner = " ".join(_quote_windows_cmd_arg(arg) for arg in command)
        return f'cmd /d /s /c "{inner}"'
    return command


def launch_standalone(project_dir: str) -> StandaloneLaunch:
    """Start the installed standalone daemon, optionally with its first project."""
    launcher = _standalone_launcher_path()
    if not launcher.is_file():
        print(f"ERROR: Jugg standalone launcher not found: {launcher}", file=sys.stderr)
        print("       Install the standalone runtime or set JUGG_STANDALONE_LAUNCHER.", file=sys.stderr)
        sys.exit(1)
    launcher_args = ["--project-dir", project_dir] if project_dir else []
    command = _standalone_launcher_command(launcher, launcher_args)
    # Write directly to the global log dir so launch never pre-creates the legacy project log symlink path.
    startup_log = (
        standalone_project_log_dir(project_dir, root=global_root()) / "standalone_startup.0.log"
        if project_dir else _cache_dir() / "standalone_startup.0.log"
    )
    startup_log.parent.mkdir(parents=True, exist_ok=True)
    popen_args: dict[str, Any] = {"stdin": subprocess.DEVNULL, "close_fds": True}
    subprocess_env = _standalone_subprocess_env()
    if subprocess_env is not None:
        popen_args["env"] = subprocess_env
    creation_flags = 0
    if sys.platform == "win32":
        creation_flags = (
            _WINDOWS_CREATE_NEW_PROCESS_GROUP | _WINDOWS_CREATE_NO_WINDOW
        )
        popen_args["creationflags"] = creation_flags
    else:
        popen_args["start_new_session"] = True
    # Truncate before opening in append mode so inherited stdout/stderr never overwrites FileLogger appends.
    startup_log.write_text("", encoding="utf-8")
    with startup_log.open("a", encoding="utf-8") as output:
        output.write(f"=== Starting Jugg standalone for {project_dir} ===\n")
        output.write(
            "launcher_diagnostics="
            f"caller={os.environ.get('JUGG_CALLER', 'cli')} "
            f"python={sys.executable} "
            f"script={Path(__file__).resolve()} "
            f"scriptSha256={_file_sha256(Path(__file__))} "
            f"launcher={launcher.resolve()} "
            f"launcherSha256={_file_sha256(launcher)} "
            f"creationFlags=0x{creation_flags:08x}\n"
        )
        output.flush()
        process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT, **popen_args)
    return StandaloneLaunch(process, startup_log)


def _startup_log_tail(log_path: Path, line_count: int = 20) -> str:
    try:
        return "\n".join(log_path.read_text(errors="replace").splitlines()[-line_count:])
    except OSError:
        return ""


def _print_standalone_startup_failure(launch: StandaloneLaunch, reason: str) -> None:
    print(f"ERROR: Jugg standalone {reason}.", file=sys.stderr)
    tail = _startup_log_tail(launch.log_path)
    if tail:
        print("Startup error:", file=sys.stderr)
        print(tail, file=sys.stderr)
    print(f"Full startup log: {launch.log_path}", file=sys.stderr)


def _standalone_runtime_log_path(project_dir: str) -> Path:
    return standalone_project_log_dir(project_dir, root=global_root()) / "compile_latest.log"


def _latest_standalone_runtime_log_line(project_dir: str) -> str:
    candidates = (
        _standalone_runtime_log_path(project_dir),
        Path(project_dir) / "build" / "jugg" / "log" / "standlone_cli" / "compile_latest.log",
    )
    content = ""
    for log_path in candidates:
        try:
            with log_path.open("rb") as log_file:
                log_file.seek(0, os.SEEK_END)
                size = log_file.tell()
                log_file.seek(max(0, size - _STANDALONE_RUNTIME_LOG_READ_BYTES))
                content = log_file.read().decode("utf-8", errors="replace")
            break
        except OSError:
            continue
    if not content:
        return ""

    for line in reversed(content.splitlines()):
        match = _JUGG_RUNTIME_LOG_PATTERN.match(line.strip())
        if not match:
            continue
        latest = f"[{match.group(1)}] {match.group(2)}"
        if len(latest) <= _STANDALONE_RUNTIME_LOG_LINE_MAX_CHARS:
            return latest
        return latest[:_STANDALONE_RUNTIME_LOG_LINE_MAX_CHARS - 3] + "..."
    return ""


def _print_standalone_startup_heartbeat(project_dir: str, elapsed_seconds: int) -> None:
    latest_log = _latest_standalone_runtime_log_line(project_dir)
    if latest_log:
        _print_progress_heartbeat(
            f"Waiting for standalone project initialization, elapsed {elapsed_seconds}s. "
            f"Latest runtime log: {latest_log}"
        )
        return
    _print_progress_heartbeat(
        f"Waiting for standalone project initialization, elapsed {elapsed_seconds}s. "
        f"Runtime log is not available yet: {_standalone_runtime_log_path(project_dir)}"
    )


@contextlib.contextmanager
def _standalone_launch_lock(project_dir: str):
    lock_file = _standalone_launch_lock_path(project_dir)
    lock_file.parent.mkdir(parents=True, exist_ok=True)
    with lock_file.open("a+b") as handle:
        if lock_file.stat().st_size == 0:
            handle.write(b"\0")
            handle.flush()
        deadline = time.monotonic() + _STANDALONE_LAUNCH_LOCK_TIMEOUT_SECONDS
        while not _try_lock_file(handle):
            if time.monotonic() >= deadline:
                raise TimeoutError(f"Timed out waiting for standalone launch lock: {lock_file}")
            time.sleep(0.1)
        try:
            yield
        finally:
            _unlock_file(handle)


def _standalone_launch_lock_path(project_dir: str) -> Path:
    del project_dir
    if _cli_config is not None and _cli_config.jugg_root_dir is not None:
        return _cli_config.jugg_root_dir / "locks" / "standalone.launch.lock"
    configured = os.environ.get("JUGG_STANDALONE_LAUNCH_LOCK")
    return Path(configured) if configured else global_root() / "locks" / "standalone.launch.lock"


def _try_lock_file(handle) -> bool:
    handle.seek(0)
    if sys.platform == "win32":
        import msvcrt
        try:
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            return True
        except OSError:
            return False
    import fcntl
    try:
        fcntl.lockf(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        return True
    except OSError:
        return False


def _unlock_file(handle) -> None:
    handle.seek(0)
    if sys.platform == "win32":
        import msvcrt
        msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
        return
    import fcntl
    fcntl.lockf(handle.fileno(), fcntl.LOCK_UN)


def _hook_can_launch(project_dir: str) -> bool:
    if os.environ.get("JUGG_CALLER") != "hook":
        return True
    complete_flag = Path(project_dir) / "build" / "jugg" / "database" / "compile_context.db" / "complete_flag"
    return complete_flag.is_file()


@contextlib.contextmanager
def _runtime_discovery_progress(project_dir: str):
    """Show transient TTY progress or delayed plain output for runtime discovery."""
    progress_reported = threading.Event()
    if json_mode:
        yield progress_reported
        return

    stop_event = threading.Event()
    label = f"Checking Jugg runtime for {project_dir}" if project_dir else "Checking Jugg runtime"
    if spinner_enabled and sys.stderr.isatty():
        thread = threading.Thread(target=_run_spinner, args=(stop_event, label), daemon=True)
    else:
        def report_if_slow() -> None:
            if stop_event.wait(_RUNTIME_DISCOVERY_PROGRESS_DELAY_SECONDS):
                return
            progress_reported.set()
            _print_progress_heartbeat(f"{label}...")

        thread = threading.Thread(target=report_if_slow, daemon=True)
    thread.start()
    try:
        yield progress_reported
    finally:
        stop_event.set()
        thread.join()


def _select_global_runtime(endpoints: list[RuntimeEndpoint]) -> Optional[RuntimeEndpoint]:
    eligible = [endpoint for endpoint in endpoints if _matches_runtime_override(endpoint)]
    supported = [endpoint for endpoint in eligible if "settings" in endpoint.capabilities]
    eligible = supported or eligible
    display_project = candidate_project_dir()
    project = normalize_project_dir(display_project)
    if not project_dir_override.strip() and not _has_gradle_settings(Path(display_project)):
        endpoint_children = _child_projects_in_endpoints(display_project, eligible)
        if len(endpoint_children) == 1:
            project = normalize_project_dir(endpoint_children[0])
    selected = _select_runtime(eligible, project, bool(project_dir_override.strip()))
    return selected or next((endpoint for endpoint in eligible if endpoint.runtime_type == "idea"),
                            next(iter(eligible), None))


def resolve_global_port() -> int:
    """Select an executor without initializing the working directory as a project."""
    selected = _select_global_runtime(discover_runtime_endpoints())
    if selected is None:
        if runtime_type_override == "idea":
            print("ERROR: No IDEA Runtime is available for global settings.", file=sys.stderr)
            sys.exit(1)
        try:
            with _standalone_launch_lock(""):
                selected = _select_global_runtime(discover_runtime_endpoints())
                if selected is None:
                    launch = launch_standalone("")
                    deadline = time.monotonic() + _STANDALONE_STARTUP_TIMEOUT_SECONDS
                    while selected is None and time.monotonic() < deadline:
                        if launch.process.poll() is not None:
                            _print_standalone_startup_failure(launch, "failed to start")
                            sys.exit(1)
                        selected = _select_global_runtime(discover_runtime_endpoints())
                        if selected is None:
                            time.sleep(_STANDALONE_STARTUP_POLL_INTERVAL_SECONDS)
                    if selected is None:
                        _print_standalone_startup_failure(launch, "startup timed out")
                        sys.exit(1)
        except (OSError, TimeoutError) as error:
            print(f"ERROR: Failed to start standalone runtime: {error}", file=sys.stderr)
            sys.exit(1)
    version = extract_structured(raw_call(selected.port, "version", {}))
    if "settings" not in version.get("data", {}).get("capabilities", []):
        print("ERROR: Selected Runtime does not support settings. Update Jugg or select another --runtime.", file=sys.stderr)
        sys.exit(1)
    return selected.port


def _resolve_version_target_project(
    display_project_dir: str,
    endpoints: list[RuntimeEndpoint],
    allow_parent_project: bool,
) -> Optional[str]:
    """Return the resolved project dir for `jugg version`, or None outside a single project."""
    if not display_project_dir:
        return None
    if allow_parent_project:
        return display_project_dir
    if _has_gradle_settings(Path(display_project_dir)):
        return display_project_dir
    runtime_project_dir = normalize_project_dir(display_project_dir)
    if any(_runtime_owns_project(endpoint, runtime_project_dir, False) for endpoint in endpoints):
        return display_project_dir
    endpoint_children = _child_projects_in_endpoints(display_project_dir, endpoints)
    if len(endpoint_children) == 1:
        return endpoint_children[0]
    if len(endpoint_children) > 1:
        return None
    disk_children = _discover_child_gradle_projects(Path(display_project_dir))
    if len(disk_children) == 1:
        return str(disk_children[0])
    return None


def _select_any_matching_runtime(endpoints: list[RuntimeEndpoint]) -> Optional[RuntimeEndpoint]:
    """Select any running runtime matching --runtime, preferring IDEA."""
    eligible = [endpoint for endpoint in endpoints if _matches_runtime_override(endpoint)]
    if not eligible:
        return None
    if runtime_type_override:
        return eligible[0]
    return next((endpoint for endpoint in eligible if endpoint.runtime_type == "idea"), eligible[0])


def _select_version_runtime(
    endpoints: list[RuntimeEndpoint],
    display_project_dir: str,
    allow_parent_project: bool,
) -> tuple[Optional[RuntimeEndpoint], Optional[str]]:
    """Select the runtime for `jugg version` and return (endpoint, target_project_dir)."""
    target_project = _resolve_version_target_project(
        display_project_dir,
        endpoints,
        allow_parent_project,
    )
    if target_project is not None:
        selected, _ = _select_runtime_or_standalone(
            endpoints,
            normalize_project_dir(target_project),
            allow_parent_project,
        )
        return selected, target_project
    return _select_any_matching_runtime(endpoints), None


def resolve_version_port() -> int:
    """Resolve the runtime for `jugg version` without initializing non-project directories."""
    display_project_dir = candidate_project_dir()
    allow_parent_project = bool(project_dir_override.strip())
    progress_target = (
        display_project_dir
        if allow_parent_project or (display_project_dir and _has_gradle_settings(Path(display_project_dir)))
        else ""
    )
    with _runtime_discovery_progress(progress_target) as discovery_reported:
        endpoints = discover_runtime_endpoints()
    selected, target_project = _select_version_runtime(
        endpoints,
        display_project_dir,
        allow_parent_project,
    )
    if selected is not None and discovery_reported.is_set():
        _print_progress_heartbeat(f"Using {selected.runtime_type} runtime on port {selected.port}.")

    launch: Optional[StandaloneLaunch] = None
    if selected is None:
        if runtime_type_override == "idea":
            if target_project is not None:
                print(f"ERROR: No IDEA Runtime owns project '{target_project}'.", file=sys.stderr)
            else:
                print("ERROR: No IDEA Runtime is available.", file=sys.stderr)
            sys.exit(1)
        try:
            with _standalone_launch_lock(""):
                endpoints = discover_runtime_endpoints()
                selected, _ = _select_version_runtime(
                    endpoints,
                    display_project_dir,
                    allow_parent_project,
                )
                if selected is None:
                    _print_progress_heartbeat(
                        f"Starting Jugg standalone runtime with {_standalone_java_command()}..."
                    )
                    launched = launch_standalone("")
                    if isinstance(launched, StandaloneLaunch):
                        launch = launched
                        _print_progress_heartbeat(
                            f"Waiting for standalone runtime startup; startup log: {launch.log_path}"
                        )
                wait_started_at = time.monotonic()
                wait_deadline = wait_started_at + _STANDALONE_STARTUP_TIMEOUT_SECONDS
                while selected is None:
                    if launch is not None:
                        exit_code = launch.process.poll()
                        if exit_code is not None:
                            _print_standalone_startup_failure(launch, f"failed to start (exit code {exit_code})")
                            sys.exit(1)
                    endpoints = discover_runtime_endpoints()
                    selected, _ = _select_version_runtime(
                        endpoints,
                        display_project_dir,
                        allow_parent_project,
                    )
                    if selected is not None:
                        break
                    now = time.monotonic()
                    if now >= wait_deadline:
                        break
                    time.sleep(min(_STANDALONE_STARTUP_POLL_INTERVAL_SECONDS, wait_deadline - now))
        except (OSError, TimeoutError) as error:
            print(f"ERROR: Failed to coordinate standalone launch: {error}", file=sys.stderr)
            sys.exit(1)

    if selected is None and launch is not None and launch.process.poll() is None:
        endpoints = discover_runtime_endpoints()
        selected, _ = _select_version_runtime(
            endpoints,
            display_project_dir,
            allow_parent_project,
        )

    if selected is None:
        if launch is not None:
            _print_standalone_startup_failure(launch, "startup timed out")
        _print_runtime_discovery_failure(endpoints)
        results = _scan_ports(_port_range())
        _print_port_probe_failure(results)
        sys.exit(1)

    write_port_cache(selected.port)
    if launch is not None:
        _print_progress_heartbeat(f"Standalone runtime ready on port {selected.port}.")
    return selected.port


def resolve_port() -> int:
    """Resolve the runtime owning the target project, starting standalone when needed."""
    global _selected_runtime_port, _selected_project_dir, _selected_project_registered
    if _selected_runtime_port is not None and ping_port(_selected_runtime_port):
        return _selected_runtime_port

    display_project_dir = candidate_project_dir()
    runtime_project_dir = normalize_project_dir(display_project_dir)
    allow_parent_project = bool(project_dir_override.strip())
    with _runtime_discovery_progress(display_project_dir) as discovery_reported:
        endpoints = discover_runtime_endpoints()
    selected, project_registered = _select_runtime_or_standalone(
        endpoints,
        runtime_project_dir,
        allow_parent_project,
    )
    if not allow_parent_project and (selected is None or not project_registered):
        child_project = _resolve_child_project_for_parent_dir(display_project_dir, endpoints)
        if child_project:
            display_project_dir = child_project
            runtime_project_dir = normalize_project_dir(child_project)
            selected, project_registered = _select_runtime_or_standalone(
                endpoints,
                runtime_project_dir,
                allow_parent_project,
            )
    if selected is not None and project_registered and discovery_reported.is_set():
        _print_progress_heartbeat(f"Using {selected.runtime_type} runtime on port {selected.port}.")
    launch: Optional[StandaloneLaunch] = None
    if selected is None or not project_registered:
        if runtime_type_override == "idea":
            print(f"ERROR: No IDEA Runtime owns project '{display_project_dir}'.", file=sys.stderr)
            sys.exit(1)
        if not _hook_can_launch(display_project_dir):
            sys.exit(0)
    if selected is not None and not project_registered:
        _print_progress_heartbeat(
            f"Registering project with standalone runtime on port {selected.port}..."
        )
    if selected is None:
        try:
            with _standalone_launch_lock(display_project_dir):
                endpoints = discover_runtime_endpoints()
                selected, project_registered = _select_runtime_or_standalone(
                    endpoints,
                    runtime_project_dir,
                    allow_parent_project,
                )
                if selected is None:
                    _print_progress_heartbeat(
                        f"Starting Jugg standalone runtime for {display_project_dir} with {_standalone_java_command()}..."
                    )
                    launched = launch_standalone(display_project_dir)
                    if isinstance(launched, StandaloneLaunch):
                        launch = launched
                        _print_progress_heartbeat(f"Waiting for standalone project initialization; startup log: {launch.log_path}")
                wait_started_at = time.monotonic()
                wait_deadline = wait_started_at + _STANDALONE_STARTUP_TIMEOUT_SECONDS
                next_heartbeat_at = wait_started_at + _STANDALONE_STARTUP_HEARTBEAT_SECONDS
                while selected is None:
                    if launch is not None:
                        exit_code = launch.process.poll()
                        if exit_code is not None:
                            _print_standalone_startup_failure(launch, f"failed to start (exit code {exit_code})")
                            sys.exit(1)
                    endpoints = discover_runtime_endpoints()
                    selected, project_registered = _select_runtime_or_standalone(
                        endpoints,
                        runtime_project_dir,
                        allow_parent_project,
                    )
                    if selected is not None:
                        break
                    now = time.monotonic()
                    if launch is not None and now >= next_heartbeat_at:
                        _print_standalone_startup_heartbeat(display_project_dir, int(now - wait_started_at))
                        while next_heartbeat_at <= now:
                            next_heartbeat_at += _STANDALONE_STARTUP_HEARTBEAT_SECONDS
                    if now >= wait_deadline:
                        break
                    time.sleep(min(_STANDALONE_STARTUP_POLL_INTERVAL_SECONDS, wait_deadline - now))
        except OSError as error:
            print(f"ERROR: Failed to coordinate standalone launch: {error}", file=sys.stderr)
            sys.exit(1)

    if selected is None and launch is not None and launch.process.poll() is None:
        endpoints = discover_runtime_endpoints()
        selected, project_registered = _select_runtime_or_standalone(
            endpoints,
            runtime_project_dir,
            allow_parent_project,
        )

    if selected is None:
        if launch is not None:
            _print_standalone_startup_failure(launch, "startup timed out")
        _print_runtime_discovery_failure(endpoints)
        results = _scan_ports(_port_range())
        _print_port_probe_failure(results)
        sys.exit(1)

    _selected_runtime_port = selected.port
    _selected_project_registered = project_registered
    _selected_project_dir = (
        normalize_project_dir(match_project_dir(runtime_project_dir, selected.projects))
        if project_registered else runtime_project_dir
    ) or runtime_project_dir
    write_port_cache(selected.port)
    if launch is not None:
        _print_progress_heartbeat(f"Standalone runtime ready on port {selected.port}.")
    return selected.port


# ─── HTTP dispatch ───────────────────────────────────────────────────────────

def http_post(port: int, body: str, timeout: int = 120) -> dict:
    """Low-level HTTP call; returns parsed JSON response."""
    req = urllib.request.Request(
        f"http://localhost:{port}/jugg-mcp",
        data=body.encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode())
    except Exception as e:
        print(f"ERROR: HTTP request failed: {e}", file=sys.stderr)
        sys.exit(1)


def raw_call(port: int, tool: str, params: dict, timeout: Optional[int] = None) -> dict:
    """Assemble JSON-RPC 2.0 tools/call body and POST it."""
    global _selected_project_registered
    request_params = dict(params)
    if device_serial_override and tool in DEVICE_TARGET_TOOLS:
        request_params.setdefault("serial", device_serial_override)
    rpc_params: dict[str, Any] = {"name": tool, "arguments": request_params}
    if tool in COMPILE_TRIGGER_TOOLS:
        rpc_params["_meta"] = {"softTimeoutMs": COMPILE_TRIGGER_SOFT_TIMEOUT_MS}
    body = json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": rpc_params,
    })
    project_dir = request_params.get("projectDir")
    if (
        not _selected_project_registered
        and isinstance(project_dir, str)
        and _project_dir_key(project_dir) == _project_dir_key(_selected_project_dir)
    ):
        effective_timeout = (
            max(_STANDALONE_STARTUP_TIMEOUT_SECONDS, timeout)
            if timeout is not None
            else _STANDALONE_STARTUP_TIMEOUT_SECONDS
        )
        response = _http_post_with_registration_heartbeat(
            port, body, project_dir, timeout=effective_timeout
        )
        if extract_structured(response).get("errorCode") not in PROJECT_REGISTRATION_REJECTED_ERRORS:
            _selected_project_registered = True
        return response
    effective_timeout = max(120, timeout) if timeout is not None else 120
    return http_post(port, body, timeout=effective_timeout)


def _http_post_with_registration_heartbeat(
    port: int,
    body: str,
    project_dir: str,
    timeout: int = _STANDALONE_STARTUP_TIMEOUT_SECONDS,
) -> dict:
    result: dict[str, Any] = {}
    completed = threading.Event()

    def post() -> None:
        try:
            result["response"] = http_post(port, body, timeout=timeout)
        except BaseException as error:
            result["error"] = error
        finally:
            completed.set()

    threading.Thread(target=post, name="jugg-project-registration", daemon=True).start()
    started_at = time.monotonic()
    next_heartbeat_at = started_at + _STANDALONE_STARTUP_HEARTBEAT_SECONDS
    while not completed.wait(max(0.0, next_heartbeat_at - time.monotonic())):
        now = time.monotonic()
        _print_standalone_startup_heartbeat(project_dir, int(now - started_at))
        while next_heartbeat_at <= now:
            next_heartbeat_at += _STANDALONE_STARTUP_HEARTBEAT_SECONDS
    if "error" in result:
        raise result["error"]
    return result["response"]


def extract_structured(response: dict) -> dict:
    """Extract structuredContent from a JSON-RPC response."""
    return response.get("result", {}).get("structuredContent", {})


# ─── high-level call ─────────────────────────────────────────────────────────

def jugg_call(tool: str, params: dict, *, json_mode: bool = False) -> dict:
    """High-level call: resolve port, POST, check status, return or print result."""
    port = resolve_port()
    response = raw_call(port, tool, params)
    structured = extract_structured(response)

    if json_mode:
        print(json.dumps(structured))
        return structured

    status = structured.get("status", "")
    if status != "OK":
        msg = structured.get("message", "Unknown error")
        detail = structured.get("data", {}).get("detail", "")
        error_output = f"status: ERROR\nmessage: {msg}"
        if detail:
            error_output += f"\ndetail: {detail}"
        print(error_output, file=sys.stderr)
        sys.exit(1)

    print_kv(structured)
    return structured


# ─── projectDir resolution ───────────────────────────────────────────────────

project_dir_override: str = ""

_WSL_DRIVE_RE = re.compile(r"^/mnt/([a-zA-Z])(?:/(.*))?$")
_CYGWIN_DRIVE_RE = re.compile(r"^/cygdrive/([a-zA-Z])(?:/(.*))?$", re.IGNORECASE)
_MSYS_DRIVE_RE = re.compile(r"^/([a-zA-Z])(?:/(.*))?$")


def _is_msys_like_environment() -> bool:
    if os.environ.get("MSYSTEM"):
        return True
    ostype = os.environ.get("OSTYPE", "").lower()
    return "msys" in ostype or "cygwin" in ostype


def _convert_posix_style_windows_path(path: str, *, msys_drive_enabled: bool | None = None) -> str:
    normalized = path.replace("\\", "/")
    for pattern in (_WSL_DRIVE_RE, _CYGWIN_DRIVE_RE):
        match = pattern.match(normalized)
        if match:
            drive = match.group(1).upper()
            rest = match.group(2) or ""
            normalized = f"{drive}:/{rest}" if rest else f"{drive}:/"
            break
    if msys_drive_enabled if msys_drive_enabled is not None else _is_msys_like_environment():
        match = _MSYS_DRIVE_RE.match(normalized)
        if match:
            drive = match.group(1).upper()
            rest = match.group(2) or ""
            normalized = f"{drive}:/{rest}" if rest else f"{drive}:/"
    return normalized


def _is_windows_drive_path(path: str) -> bool:
    return len(path) >= 2 and path[0].isalpha() and path[1] == ":"


def _resolve_to_absolute_path(converted: str) -> str:
    slash_path = converted.replace("\\", "/")
    if sys.platform != "win32" or _is_windows_drive_path(slash_path) or not slash_path.startswith("/"):
        return str(Path(converted).resolve()).replace("\\", "/")
    return slash_path


def _finalize_project_dir(path: str) -> str:
    if not path:
        return path
    result = path.replace("\\", "/")
    if _is_windows_drive_path(result):
        result = result[0].upper() + result[1:]
        if sys.platform == "win32":
            result = result.lower()
    elif sys.platform == "darwin":
        result = result.lower()
    return result


def normalize_project_dir(path: str) -> str:
    """Canonicalize projectDir for MCP calls (Windows, MSYS/MINGW, Cygwin, WSL)."""
    trimmed = path.strip()
    if not trimmed:
        return trimmed
    converted = _convert_posix_style_windows_path(trimmed)
    resolved = _resolve_to_absolute_path(converted)
    return _finalize_project_dir(resolved)


def _project_dir_key(path: str) -> str:
    return normalize_project_dir(path).lower()


def match_project_dir(work_dir: str, projects: list[str]) -> str:
    """Given a working directory and a list of projectDirs,
    return the longest prefix match (slash-boundary-aware)."""
    norm_wd = _project_dir_key(work_dir)
    best = ""
    best_len = -1
    for project_dir in projects:
        if not project_dir:
            continue
        norm_d = _project_dir_key(project_dir)
        if norm_wd == norm_d or norm_wd.startswith(norm_d + "/"):
            if len(norm_d) > best_len:
                best = project_dir
                best_len = len(norm_d)
    return best


def set_project_dir_override(project_dir: str) -> None:
    """Set an explicit projectDir passed by the CLI global option."""
    global project_dir_override
    project_dir_override = project_dir


def resolve_project_dir() -> str:
    """Call list_projects and resolve projectDir from $PWD."""
    if project_dir_override:
        resolve_port()
        return _selected_project_dir or normalize_project_dir(project_dir_override)

    port = resolve_port()
    if _selected_project_dir and not _selected_project_registered:
        return _selected_project_dir
    response = raw_call(port, "list-projects", {})
    structured = extract_structured(response)
    projects_list = structured.get("data", {}).get("projects", [])
    project_dirs = [p.get("projectDir", "") for p in projects_list]

    cwd = os.getcwd()
    matched = match_project_dir(cwd, project_dirs)
    if not matched and _selected_project_dir:
        matched = match_project_dir(_selected_project_dir, project_dirs)
    if not matched:
        print(f"ERROR: Current directory '{cwd}' is not under any Jugg project.",
              file=sys.stderr)
        print("       Run this command from within a project directory.",
              file=sys.stderr)
        sys.exit(1)
    return matched



# ─── record session cache ────────────────────────────────────────────────────

def record_session_exists() -> bool:
    return _record_session_path().is_file()


def record_session_save(session_id: str) -> None:
    _ensure_cache_dir()
    _record_session_path().write_text(session_id)


def record_session_read() -> str:
    return _record_session_path().read_text().strip()


def record_session_clear() -> None:
    path = _record_session_path()
    if path.exists():
        path.unlink()


# ─── JSON output utilities ───────────────────────────────────────────────────

def print_kv(structured: dict) -> None:
    """Print status + all data fields as 'key: value' lines."""
    status = structured.get("status", "")
    if status:
        print(f"status: {status}")
    message = structured.get("message", "")
    if message:
        print(f"message: {message}")

    data = structured.get("data", {})
    if isinstance(data, dict):
        for k, v in data.items():
            if isinstance(v, (dict, list)):
                separators = (",", ":") if k == "layout" else None
                print(f"{k}: {json.dumps(v, ensure_ascii=False, separators=separators)}")
            else:
                print(f"{k}: {v}")
    elif data:
        print(f"data: {data}")

    for art in structured.get("artifacts", []):
        if isinstance(art, dict):
            for k, v in art.items():
                print(f"{k}: {v}")


# ─── terminal spinner ───────────────────────────────────────────────────────

_SPINNER_FRAMES = ["⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"]
_SPINNER_TRAILING_TIME_RE = re.compile(r"(?:\.\.\.|…)\(run \d+min\)$")
COMPILE_TRIGGER_TOOLS = frozenset({
    "compile",
    "deploy",
    "gradle-build",
    "clean-reinstall",
    "instrument",
})
COMPILE_TRIGGER_SOFT_TIMEOUT_MS = 1000
COMPILE_STATUS_WAIT_TIMEOUT_MS = 5000
COMPILE_IDLE_POLL_INTERVAL_SEC = 5.0
COMPILE_IDLE_HEARTBEAT_INTERVAL_SEC = 30.0
COMPILE_RUNNING_HEARTBEAT_INTERVAL_SEC = 30.0
IF_COMPILING_WAIT = "wait"
IF_COMPILING_INTERRUPT = "interrupt"


# Controlled by --console global flag (parsed in jugg.py).
# spinner_enabled: True only for --console=rich (human terminal use).
# json_mode: True only for --console=json (structured output for agents/scripts).
spinner_enabled: bool = False
json_mode: bool = False
# Controlled by --if-compiling global flag (parsed in jugg.py). CLI-only; not sent to MCP.
if_compiling: str = IF_COMPILING_WAIT


def _run_spinner(stop_event: threading.Event, label: str | list[str]) -> None:
    """Animate a braille spinner written to stderr.

    Disabled by default; only runs when jugglib.spinner_enabled is True.
    This prevents captured output (e.g. agent `2>&1`) from producing
    hundreds of spinner lines in logs.
    The jugg shell/cmd wrappers pass --spinner so human users still
    see the spinner; direct python3 calls and agent calls do not.

    When label is a single-element list, the spinner reads label[0] each frame
    so callers can update progress text without restarting the thread.
    """
    if not spinner_enabled or not sys.stderr.isatty():
        return

    def current_label() -> str:
        return label[0] if isinstance(label, list) else label

    i = 0
    max_line_len = 0
    while not stop_event.is_set():
        text = current_label()
        frame = _SPINNER_FRAMES[i % len(_SPINNER_FRAMES)]
        suffix = "" if text.endswith(("...", "…")) or _SPINNER_TRAILING_TIME_RE.search(text) else "..."
        line = f"{frame} {text}{suffix}"
        padding = " " * max(0, max_line_len - len(line))
        max_line_len = max(max_line_len, len(line))
        sys.stderr.write(f"\r{line}{padding}")
        sys.stderr.flush()
        time.sleep(0.08)
        i += 1
    # Clear spinner line
    sys.stderr.write(f"\r{' ' * max_line_len}\r")
    sys.stderr.flush()


# ─── async compile polling ───────────────────────────────────────────────────

def _print_progress_heartbeat(text: str) -> None:
    """Print non-result progress to stderr for human-readable modes."""
    if json_mode:
        return
    normalized = text.strip()
    if not normalized:
        return
    print(normalized, file=sys.stderr)


def _extract_indicator_text(structured: dict) -> str:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return ""
    indicator = data.get("indicator", {})
    if not isinstance(indicator, dict):
        return ""
    text = indicator.get("text", "")
    return text if isinstance(text, str) else ""


def _handle_running_indicator(
    text: str,
    next_heartbeat_at: Optional[float],
    progress_label: Optional[list[str]],
) -> Optional[float]:
    if not text.strip():
        return next_heartbeat_at
    if spinner_enabled and progress_label is not None:
        progress_label[0] = text.strip()
        return next_heartbeat_at
    now = time.monotonic()
    if next_heartbeat_at is None or now >= next_heartbeat_at:
        _print_progress_heartbeat(text)
        return now + COMPILE_RUNNING_HEARTBEAT_INTERVAL_SEC
    return next_heartbeat_at


def poll_compile(
    port: int,
    project_dir: str,
    structured: dict,
    progress_label: Optional[list[str]] = None,
) -> dict:
    """Poll get_compile_status until status is no longer 'running'.

    The initial structured dict (from compile/deploy/gradle-build) contains isFinal + status.
    Subsequent dicts (from get-compile-status) contain only status, no isFinal.
    Use data.status != 'running' as the universal termination condition.
    """
    # Save logPath from initial response — get-compile-status does not return it.
    initial_log_path = structured.get("data", {}).get("logPath", "")
    next_indicator_heartbeat_at: Optional[float] = None

    if structured.get("data", {}).get("status") == "running":
        initial_indicator = _extract_indicator_text(structured)
        next_indicator_heartbeat_at = _handle_running_indicator(
            initial_indicator,
            next_indicator_heartbeat_at,
            progress_label,
        )

    while True:
        status = structured.get("data", {}).get("status", "")
        if status != "running":
            break

        job_id = structured.get("data", {}).get("jobId", "")
        if not job_id:
            print("ERROR: compile job has no jobId, cannot poll", file=sys.stderr)
            sys.exit(1)

        response = raw_call(
            port,
            "get-compile-status",
            {
                "projectDir": project_dir,
                "jobId": job_id,
                "waitTimeoutMs": COMPILE_STATUS_WAIT_TIMEOUT_MS,
            },
        )
        structured = extract_structured(response)
        if structured.get("data", {}).get("status") == "running":
            indicator_text = _extract_indicator_text(structured)
            next_indicator_heartbeat_at = _handle_running_indicator(
                indicator_text,
                next_indicator_heartbeat_at,
                progress_label,
            )

    # Restore logPath if missing from the polling response.
    if initial_log_path:
        data = structured.get("data")
        if isinstance(data, dict) and not data.get("logPath"):
            data["logPath"] = initial_log_path

    return structured


def _fetch_is_compiling(port: int, project_dir: str) -> bool:
    """Return whether a compile/deploy task is currently running on the IDE side."""
    response = raw_call(
        port,
        "status",
        {
            "projectDir": project_dir,
            "refreshChanges": False,
        },
    )
    structured = extract_structured(response)
    if structured.get("status") != "OK":
        msg = structured.get("message", "Unknown error")
        print(f"status: ERROR\nmessage: {msg}", file=sys.stderr)
        sys.exit(1)
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return False
    return bool(data.get("isCompiling", False))


def wait_for_compile_idle(
    port: int,
    project_dir: str,
    *,
    on_waiting: Optional[Callable[[], None]] = None,
) -> None:
    """Poll status until no compile/deploy task is running."""
    if not _fetch_is_compiling(port, project_dir):
        return
    if on_waiting is not None:
        on_waiting()
    next_heartbeat_at = time.monotonic() + COMPILE_IDLE_HEARTBEAT_INTERVAL_SEC
    while _fetch_is_compiling(port, project_dir):
        now = time.monotonic()
        if now >= next_heartbeat_at and not spinner_enabled:
            _print_progress_heartbeat("waiting for previous compile...")
            next_heartbeat_at = now + COMPILE_IDLE_HEARTBEAT_INTERVAL_SEC
        time.sleep(COMPILE_IDLE_POLL_INTERVAL_SEC)


# ─── standard subcommand helpers ─────────────────────────────────────────────

def simple_call(tool: str, *, json_mode: Optional[bool] = None,
                extra_params: Optional[dict] = None) -> dict:
    """Standard pattern: resolve project + port, call tool, handle output."""
    _json_mode = json_mode if json_mode is not None else globals()["json_mode"]
    project_dir = resolve_project_dir()
    port = resolve_port()
    params = {"projectDir": project_dir}
    if extra_params:
        params.update(extra_params)

    response = raw_call(port, tool, params)
    structured = extract_structured(response)

    if _json_mode:
        separators = (",", ":") if tool == "layout-dump" else None
        print(json.dumps(structured, ensure_ascii=False, separators=separators))
        return structured

    status = structured.get("status", "")
    if status != "OK":
        msg = structured.get("message", "Unknown error")
        error_output = f"status: ERROR\nmessage: {msg}"
        target_devices = structured.get("data", {}).get("targetDevices")
        if target_devices:
            error_output += f"\ntargetDevices: {json.dumps(target_devices, ensure_ascii=False)}"
        print(error_output, file=sys.stderr)
        sys.exit(1)

    print_kv(structured)
    return structured


def compile_call(tool: str, *, json_mode: Optional[bool] = None,
                 progress_msg: str = "",
                 extra_params: Optional[dict] = None) -> dict:
    """Standard pattern for compile-like commands that need polling."""
    _json_mode = json_mode if json_mode is not None else globals()["json_mode"]
    project_dir = resolve_project_dir()
    port = resolve_port()
    params = {"projectDir": project_dir}
    if extra_params:
        params.update(extra_params)

    label = progress_msg or "Compiling"
    spinner_label = [label]
    stop_event = threading.Event()
    spinner_thread = threading.Thread(
        target=_run_spinner, args=(stop_event, spinner_label), daemon=True
    )
    spinner_thread.start()
    interrupted = False
    try:
        if not spinner_enabled and not _json_mode:
            _print_progress_heartbeat(f"{label}...")
        if if_compiling == IF_COMPILING_WAIT:
            wait_for_compile_idle(
                port,
                project_dir,
                on_waiting=lambda: spinner_label.__setitem__(
                    0, "Waiting for previous compile"
                ),
            )
        response = raw_call(port, tool, params)
        structured = extract_structured(response)
        structured = poll_compile(port, project_dir, structured, progress_label=spinner_label)
    except KeyboardInterrupt:
        interrupted = True
    finally:
        stop_event.set()
        spinner_thread.join()

    if interrupted:
        if not _json_mode:
            print("Interrupted by user.", file=sys.stderr)
        sys.exit(130)

    if _json_mode:
        print(json.dumps(structured))
        return structured

    mcp_status = structured.get("status", "")
    data_status = structured.get("data", {}).get("status", "")
    # Compile failure: top-level MCP status may be OK (from get-compile-status polling),
    # but data.status will be "failed" or "canceled".
    is_compile_failed = data_status in ("failed", "canceled", "unknown")
    if mcp_status != "OK" or is_compile_failed:
        # Prefer data.message (actual compile error) over top-level message (always "executed successfully")
        msg = structured.get("data", {}).get("message") or structured.get("message", "Unknown error")
        detail = structured.get("data", {}).get("detail", "")
        log_path = structured.get("data", {}).get("logPath", "")
        is_compile_success = structured.get("data", {}).get("isCompileSuccess")
        is_deploy_success = structured.get("data", {}).get("isDeploySuccess")
        target_devices = structured.get("data", {}).get("targetDevices")
        error_output = "status: ERROR"
        if tool != "compile" and is_compile_success is not None:
            error_output += f"\nisCompileSuccess: {str(is_compile_success).lower()}"
        if tool != "compile" and is_deploy_success is not None:
            error_output += f"\nisDeploySuccess: {str(is_deploy_success).lower()}"
        if tool != "compile" and target_devices:
            error_output += f"\ntargetDevices: {json.dumps(target_devices, ensure_ascii=False)}"
        error_output += f"\nmessage: {msg}"
        if log_path:
            error_output += f"\nfull log: {log_path}"
        if detail:
            error_output += f"\ndetail:\n{detail}"
        print(error_output, file=sys.stderr)
        sys.exit(1)

    # Print consistently: status, isCompileSuccess, isDeploySuccess, message, full log, detail.
    # isCompileSuccess and isDeploySuccess are hidden for the "compile" command.
    status = structured.get("status", "")
    if status:
        print(f"status: {status}")
    data = structured.get("data", {})
    if tool != "compile":
        is_compile_success = data.get("isCompileSuccess")
        if is_compile_success is not None:
            print(f"isCompileSuccess: {str(is_compile_success).lower()}")
        is_deploy_success = data.get("isDeploySuccess")
        if is_deploy_success is not None:
            print(f"isDeploySuccess: {str(is_deploy_success).lower()}")
        target_devices = data.get("targetDevices")
        if target_devices:
            print(f"targetDevices: {json.dumps(target_devices, ensure_ascii=False)}")
    # Prefer data.message (compile job result) over top-level message.
    message = data.get("message") or structured.get("message", "")
    if message:
        print(f"message: {message}")
    log_path = data.get("logPath", "")
    if log_path:
        print(f"full log: {log_path}")
    detail = data.get("detail", "")
    if detail:
        print(f"detail:\n{detail}")
    return structured


def normalize_args(args: list[str]) -> list[str]:
    """Normalize CLI flags: accept both --kebab-case and --camelCase.

    Converts any --kebab-case flag to --camelCase so that subcommand parsers
    only need to match camelCase names (which equal the MCP parameter names).

    Design note: Jugg CLI accepts both kebab-case (POSIX convention for humans)
    and camelCase (MCP parameter names for AI agents). Internally everything is
    camelCase to achieve zero-mapping between CLI and MCP.
    """
    import re
    result: list[str] = []
    for token in args:
        if token.startswith("--") and "-" in token[2:]:
            name = token[2:]
            camel = re.sub(r"-([a-z])", lambda m: m.group(1).upper(), name)
            result.append(f"--{camel}")
        else:
            result.append(token)
    return result
