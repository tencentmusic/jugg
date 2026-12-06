#!/usr/bin/env python3
"""Shared helpers for Jugg agent hook scripts."""

from __future__ import annotations

import hashlib
import json
import os
import shlex
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path
from typing import Any


sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "jugg-android-dev-loop" / "scripts" / "py"))
from jugg_paths import global_root

STATE_DIR_NAME = ".state"
HOOK_BLOCK_DISABLED_FLAG_NAME = "DISABLE_BLOCK"
SESSION_WRITE_SEEN_KEY = "sessionWriteSeen"
LAST_WRITE_TIME_MS_KEY = "lastWriteTimeMs"
PROJECT_CWD_KEY = "projectCwd"
PROJECT_CWDS_KEY = "projectCwds"
WORKSPACE_ROOTS_KEY = "workspaceRoots"
AVAILABLE_PROJECTS_KEY = "availableProjects"
SESSION_WRITE_FILES_KEY = "sessionWriteFiles"
SESSION_WRITE_FILE_NAMES_KEY = "sessionWriteFileNames"
JUGG_TIME_FORMAT = "%Y-%m-%d %H:%M:%S"
DEBUG_LOG_ENV = "JUGG_HOOK_DEBUG_LOG"
DEBUG_PAYLOAD_ENV = "JUGG_HOOK_DEBUG_PAYLOAD"
DEFAULT_DEBUG_LOG_PATH = global_root() / "skills" / "hooks" / "jugg-hook-debug.log"
DEBUG_LOG_ROTATE_SIZE_BYTES = 1024 * 1024
DEBUG_LOG_BACKUP_SUFFIX = ".1"
ANDROID_SOURCE_SUFFIXES = (".java", ".kt", ".xml", ".gradle", ".gradle.kts")
ANDROID_SOURCE_NAMES = ("AndroidManifest.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
EXCLUDED_PATH_SEGMENTS = {"docs", "build", ".gradle", ".idea"}
SESSION_ID_KEYS = {
    "session_id",
    "sessionid",
    "conversation_id",
    "conversationid",
    "thread_id",
    "threadid",
    "run_id",
    "runid",
}
PROJECT_CWD_KEYS = {
    "cwd",
    "pwd",
    "workingdirectory",
    "currentworkingdirectory",
    "workspace",
    "workspaces",
    "workspacefolder",
    "workspacefolders",
    "workspaceroot",
    "workspaceroots",
    "workspacepaths",
    "projectdir",
    "projectdirectory",
    "rootdir",
    "rootpath",
}
FILE_PATH_KEYS = {
    "file",
    "filepath",
    "filename",
    "path",
    "uri",
}
PROJECT_ROOT_MARKERS = ("settings.gradle", "settings.gradle.kts", "gradlew")
COMPLETE_FLAG_RELATIVE_PATH = (
    "build", "jugg", "database", "compile_context.db", "complete_flag"
)


def _is_truthy(value: str) -> bool:
    return value.strip().lower() in {"1", "true", "yes", "on", "y"}


def should_log_payload() -> bool:
    return _is_truthy(os.environ.get(DEBUG_PAYLOAD_ENV, ""))


def payload_debug_text(payload: dict[str, Any]) -> str:
    try:
        return json.dumps(payload, ensure_ascii=False, sort_keys=True)
    except TypeError:
        return repr(payload)


def payload_debug_suffix(payload: dict[str, Any]) -> str:
    if not should_log_payload():
        return ""
    return f" payload={payload_debug_text(payload)}"


def rotate_debug_log_if_needed(log_path: Path) -> None:
    if not log_path.exists():
        return
    try:
        if log_path.stat().st_size < DEBUG_LOG_ROTATE_SIZE_BYTES:
            return
        backup_path = Path(f"{log_path}{DEBUG_LOG_BACKUP_SUFFIX}")
        if backup_path.exists():
            backup_path.unlink()
        log_path.rename(backup_path)
    except OSError:
        pass


def debug_log(prefix: str, message: str) -> None:
    log_path = Path(os.environ.get(DEBUG_LOG_ENV, str(DEFAULT_DEBUG_LOG_PATH))).expanduser()
    timestamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    try:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        rotate_debug_log_if_needed(log_path)
        with log_path.open("a", encoding="utf-8") as handle:
            handle.write(f"[{prefix}] {timestamp} {message}\n")
    except Exception:
        pass


def _debug_payload_read(message: str) -> None:
    env_keys = sorted(
        key
        for key in os.environ
        if "CURSOR" in key.upper() or "HOOK" in key.upper() or "WORKSPACE" in key.upper()
    )
    debug_log("JUGG-HOOK", f"{message} stdin_isatty={os.isatty(0)} envKeys={env_keys[:20]!r}")


def _read_stdin_bytes() -> bytes:
    if os.isatty(0):
        return b""
    chunks: list[bytes] = []
    try:
        while True:
            chunk = os.read(0, 65536)
            if not chunk:
                break
            chunks.append(chunk)
    except OSError as error:
        _debug_payload_read(f"payload read failed error={error!r}")
        return b""
    return b"".join(chunks)


def _payload_encodings() -> list[str]:
    encodings = ["utf-8-sig", "utf-16", "utf-16-le", "utf-16-be"]
    if os.name == "nt":
        encodings.append("mbcs")
    return encodings


def _parse_payload_bytes(raw_bytes: bytes) -> tuple[dict[str, Any], str] | None:
    errors: list[str] = []
    for encoding in _payload_encodings():
        try:
            raw = raw_bytes.decode(encoding)
        except UnicodeDecodeError as error:
            errors.append(f"{encoding}: decode {error!r}")
            continue
        if not raw.strip("\x00\r\n\t "):
            continue
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError as error:
            errors.append(f"{encoding}: json {error!r}")
            continue
        if isinstance(payload, dict):
            return payload, encoding
        errors.append(f"{encoding}: root {type(payload).__name__}")
    if errors:
        _debug_payload_read(
            f"payload parse failed byteLength={len(raw_bytes)} errors={errors!r} "
            f"hexPreview={raw_bytes[:160].hex()!r}"
        )
    return None


def read_json_payload() -> dict[str, Any]:
    raw_bytes = _read_stdin_bytes()
    if not raw_bytes.strip(b"\x00\r\n\t "):
        _debug_payload_read("payload read empty")
        return {}
    parsed = _parse_payload_bytes(raw_bytes)
    if parsed is None:
        return {}
    payload, encoding = parsed
    debug_log("JUGG-HOOK", f"payload read ok encoding={encoding} keys={sorted(payload.keys())!r}")
    return payload


def resolve_hook_client(client: str, payload: dict[str, Any], script: str) -> str | None:
    if client != "claude" or not payload.get("cursor_version"):
        return client
    events = {"start.py": "beforeSubmitPrompt", "edit.py": "afterFileEdit",
              "command.py": "beforeShellExecution", "stop.py": "stop"}
    config = Path.home() / ".cursor" / "hooks.json"
    try:
        hooks = json.loads(config.read_text(encoding="utf-8-sig")).get("hooks", {})
        entries = hooks.get(events[script], [])
        expected = str(resolve_hooks_dir() / script).replace("\\", "/")
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            matcher = entry.get("matcher", "*")
            if matcher not in ({"*", "", "Write"} if script == "edit.py" else {"*", ""}):
                continue
            command = entry.get("command", "")
            if not isinstance(command, str):
                continue
            tokens = shlex.split(command.replace("\\", "/"))
            if len(tokens) != 4 or tokens[1:] != [expected, "--client", "cursor"]:
                continue
            if not Path(expected).is_file():
                continue
            debug_log("JUGG-HOOK", f"skip imported Claude {script}: native Cursor hook owns this event")
            print("{}")
            return None
    except (OSError, ValueError, AttributeError, TypeError) as error:
        debug_log("JUGG-HOOK", f"cannot resolve native Cursor hook; using imported hook: {error!r}")
    # Imported Claude hooks receive tool_input rather than Cursor's flat edit payload.
    if script == "edit.py" and "file_path" not in payload:
        tool_input = payload.get("tool_input")
        if isinstance(tool_input, dict):
            payload["file_path"] = tool_input.get("file_path")
    return "cursor"


def hook_state_cwd(client: str, payload: dict[str, Any]) -> str:
    if client == "cursor" and payload.get("cursor_version"):
        return str((Path.home() / ".cursor").resolve())
    if client == "antigravity":
        # Prefer the workspace shared by all events over the current tool's Gradle project.
        fallback_cwd = str(Path.cwd())
        for value in collect_strings(payload.get("workspacePaths")):
            workspace = _directory_from_path_value(value, fallback_cwd)
            if workspace:
                return _find_project_root_from_path(workspace) or workspace
        workspace_payload = {
            key: value for key, value in payload.items() if _normalized_payload_key(key) in PROJECT_CWD_KEYS
        }
        return resolve_project_cwd({}, workspace_payload, fallback_cwd)
    return str(Path.cwd())


def collect_strings(value: Any) -> list[str]:
    values: list[str] = []
    if isinstance(value, str):
        values.append(value)
    elif isinstance(value, dict):
        for child in value.values():
            values.extend(collect_strings(child))
    elif isinstance(value, list):
        for child in value:
            values.extend(collect_strings(child))
    return values


def decode_json_string_argument(value: str) -> str:
    candidate = value.strip()
    if len(candidate) < 2 or candidate[0] != '"' or candidate[-1] != '"':
        return value
    try:
        decoded = json.loads(candidate)
    except (json.JSONDecodeError, TypeError):
        return value
    return decoded if isinstance(decoded, str) else value


def _normalized_payload_key(key: str) -> str:
    return "".join(char for char in key.strip().lower() if char.isalnum())


def _path_from_string(value: str, base_cwd: str | None = None) -> Path | None:
    candidate = value.strip()
    if not candidate or "\n" in candidate:
        return None
    if candidate.startswith("file://"):
        candidate = candidate[7:]
    path = Path(candidate).expanduser()
    if not path.is_absolute():
        if not base_cwd:
            return None
        path = Path(base_cwd).expanduser() / path
    try:
        return path.resolve(strict=False)
    except OSError:
        return None


def _directory_from_path_value(value: str, base_cwd: str | None = None) -> str | None:
    path = _path_from_string(value, base_cwd)
    if path is None:
        return None
    try:
        if path.is_dir():
            return str(path.resolve())
        if path.is_file():
            return str(path.parent.resolve())
    except OSError:
        return None
    return None


def _find_project_root_from_path(value: str, base_cwd: str | None = None) -> str | None:
    path = _path_from_string(value, base_cwd)
    if path is None:
        return None
    directory = path if path.is_dir() else path.parent
    if not directory.exists():
        return None
    for current in (directory, *directory.parents):
        if any((current / marker).exists() for marker in PROJECT_ROOT_MARKERS):
            return str(current.resolve())
    return None


def _collect_keyed_strings(value: Any, keys: set[str]) -> list[str]:
    values: list[str] = []
    if isinstance(value, dict):
        for key, child in value.items():
            normalized_key = _normalized_payload_key(key)
            if normalized_key in keys:
                values.extend(item for item in collect_strings(child) if item.strip())
                continue
            values.extend(_collect_keyed_strings(child, keys))
    elif isinstance(value, list):
        for child in value:
            values.extend(_collect_keyed_strings(child, keys))
    return values


def resolve_project_cwd(state: dict[str, Any], payload: dict[str, Any], fallback_cwd: str) -> str:
    stored_cwd = state.get(PROJECT_CWD_KEY)
    if isinstance(stored_cwd, str):
        resolved_stored = _directory_from_path_value(stored_cwd)
        if resolved_stored:
            return resolved_stored

    for value in _collect_keyed_strings(payload, PROJECT_CWD_KEYS):
        workspace_dir = _directory_from_path_value(value, fallback_cwd)
        if not workspace_dir:
            continue
        project_root = _find_project_root_from_path(workspace_dir)
        if project_root:
            return project_root

    for value in _collect_keyed_strings(payload, FILE_PATH_KEYS):
        project_root = _find_project_root_from_path(value, fallback_cwd)
        if project_root:
            return project_root

    for value in _collect_keyed_strings(payload, PROJECT_CWD_KEYS):
        resolved_cwd = _directory_from_path_value(value, fallback_cwd)
        if resolved_cwd:
            return resolved_cwd

    return str(Path(fallback_cwd).resolve())


def remember_project_cwd(
    state: dict[str, Any],
    payload: dict[str, Any],
    fallback_cwd: str,
) -> tuple[str, bool]:
    project_cwd = resolve_project_cwd(state, payload, fallback_cwd)
    if state.get(PROJECT_CWD_KEY) == project_cwd:
        return project_cwd, False
    state[PROJECT_CWD_KEY] = project_cwd
    return project_cwd, True


def canonical_path(value: str, base_cwd: str | None = None) -> str | None:
    path = _path_from_string(value, base_cwd)
    return str(path) if path is not None else None


def resolve_workspace_roots(
    state: dict[str, Any], payload: dict[str, Any], fallback_cwd: str
) -> list[str]:
    values: list[str] = []
    stored = state.get(WORKSPACE_ROOTS_KEY)
    if isinstance(stored, list):
        values.extend(value for value in stored if isinstance(value, str))
    values.extend(_collect_keyed_strings(payload, PROJECT_CWD_KEYS))
    values.append(fallback_cwd)
    roots: list[str] = []
    for value in values:
        directory = _directory_from_path_value(value, fallback_cwd)
        if not directory or directory in roots:
            continue
        roots.append(directory)
    return roots


def _has_complete_flag(directory: Path) -> bool:
    return (directory.joinpath(*COMPLETE_FLAG_RELATIVE_PATH)).is_file()


def discover_available_projects(workspace_roots: list[str]) -> list[str]:
    """Find Jugg projects in session workspaces without scanning unrelated paths."""
    projects: list[str] = []
    for root_value in workspace_roots:
        root = Path(root_value)
        if not root.is_dir():
            continue
        if _has_complete_flag(root):
            candidates = [root]
        else:
            candidates = []
            pending: list[tuple[Path, int]] = [(root, 0)]
            while pending:
                directory, depth = pending.pop(0)
                if depth >= 2:
                    continue
                try:
                    children = sorted(directory.iterdir(), key=lambda path: path.name)
                except OSError:
                    continue
                for child in children:
                    if not child.is_dir() or child.name.startswith("."):
                        continue
                    if _has_complete_flag(child):
                        candidates.append(child)
                        continue
                    pending.append((child, depth + 1))
        for candidate in candidates:
            resolved = str(candidate.resolve())
            if resolved not in projects:
                projects.append(resolved)
    return projects


def _normalize_base_cwds(base_cwds: list[str] | None) -> list[str]:
    if not base_cwds:
        return []
    normalized: list[str] = []
    for base in base_cwds:
        if not isinstance(base, str) or not base.strip():
            continue
        resolved = canonical_path(base, os.getcwd())
        if resolved and resolved not in normalized:
            normalized.append(resolved)
    return normalized


def _resolve_file_path(value: str, base_cwds: list[str] | None = None) -> str | None:
    if not isinstance(value, str):
        return None
    candidate = value.strip()
    if not candidate or "\n" in candidate:
        return None
    if candidate.startswith("file://"):
        candidate = candidate[7:]
    if Path(candidate).expanduser().is_absolute():
        return canonical_path(value)
    candidates = _normalize_base_cwds(base_cwds)
    if not candidates:
        return canonical_path(value, os.getcwd())
    for base in candidates:
        resolved = _path_from_string(value, base)
        if resolved is None:
            continue
        try:
            exists = resolved.exists()
        except OSError:
            exists = False
        if exists:
            return str(resolved)
    return canonical_path(value, candidates[0])


def project_cwds_for_files(
    file_paths: list[str],
    projects: list[str],
    base_cwds: list[str] | None = None,
) -> tuple[list[str], list[str]]:
    matched: list[str] = []
    unmatched: list[str] = []
    normalized_projects = sorted((str(Path(project).resolve()) for project in projects), key=len, reverse=True)
    for file_path in file_paths:
        resolved = _resolve_file_path(file_path, base_cwds)
        if not resolved:
            unmatched.append(file_path)
            continue
        project = next(
            (candidate for candidate in normalized_projects
             if resolved == candidate or resolved.startswith(candidate + os.sep)),
            None,
        )
        if project is None:
            unmatched.append(resolved)
        elif project not in matched:
            matched.append(project)
    return matched, unmatched


def is_android_source_path(value: str) -> bool:
    normalized = value.strip().replace("\\", "/")
    if not normalized or "\n" in normalized:
        return False
    if any(char.isspace() for char in normalized):
        return False
    parts = [part for part in normalized.split("/") if part]
    if any(part in EXCLUDED_PATH_SEGMENTS for part in parts):
        return False
    name = parts[-1] if parts else normalized
    if name in ANDROID_SOURCE_NAMES:
        return True
    return normalized.endswith(ANDROID_SOURCE_SUFFIXES)


def _extract_session_id_from_value(value: Any) -> str | None:
    if isinstance(value, dict):
        for key, child in value.items():
            lowered = key.strip().lower()
            if lowered in SESSION_ID_KEYS and isinstance(child, str) and child.strip():
                return child.strip()
            if lowered in {"session", "conversation", "thread", "run"} and isinstance(child, dict):
                nested_id = child.get("id")
                if isinstance(nested_id, str) and nested_id.strip():
                    return nested_id.strip()
            candidate = _extract_session_id_from_value(child)
            if candidate:
                return candidate
    elif isinstance(value, list):
        for child in value:
            candidate = _extract_session_id_from_value(child)
            if candidate:
                return candidate
    return None


def extract_session_id(payload: dict[str, Any]) -> str | None:
    return _extract_session_id_from_value(payload)


def extract_tool_call(payload: dict[str, Any]) -> tuple[str, dict[str, Any]]:
    tool_call = payload.get("toolCall")
    if isinstance(tool_call, dict):
        name = tool_call.get("name")
        args = tool_call.get("args")
        return (name if isinstance(name, str) else "", args if isinstance(args, dict) else {})
    name = payload.get("tool_name")
    tool_input = payload.get("tool_input")
    return (name if isinstance(name, str) else "", tool_input if isinstance(tool_input, dict) else {})


def resolve_hooks_dir(home: Path | None = None) -> Path:
    resolved_home = home if home is not None else Path.home()
    return global_root(resolved_home) / "skills" / "hooks"


def is_hook_block_disabled(home: Path | None = None) -> bool:
    return (resolve_hooks_dir(home) / HOOK_BLOCK_DISABLED_FLAG_NAME).is_file()


def state_file_path(home: Path, cwd: str, session_id: str | None = None) -> Path:
    state_dir = resolve_hooks_dir(home) / STATE_DIR_NAME
    scope = cwd if not session_id else f"{cwd}\n{session_id}"
    digest = hashlib.sha1(scope.encode("utf-8")).hexdigest()
    return state_dir / f"{digest}.json"


def read_hook_state(state_file: Path) -> dict[str, Any]:
    if not state_file.exists():
        return {}
    try:
        payload = json.loads(state_file.read_text(encoding="utf-8"))
    except json.JSONDecodeError:
        return {}
    return payload if isinstance(payload, dict) else {}


def write_hook_state(state_file: Path, state: dict[str, Any]) -> bool:
    try:
        state_file.parent.mkdir(parents=True, exist_ok=True)
        state_file.write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
        return True
    except OSError as error:
        debug_log("JUGG-HOOK", f"failed to persist state file={state_file} error={error}")
        return False


def is_codebuddy_ide_payload(payload: dict[str, Any]) -> bool:
    """True when CodeBuddy hook stdin identifies the IDE runtime (not CLI)."""
    client = payload.get("client")
    return isinstance(client, str) and client.strip().lower() == "codebuddyide"


def has_session_write_seen(state: dict[str, Any]) -> bool:
    return bool(
        state.get(SESSION_WRITE_SEEN_KEY)
        or state.get(SESSION_WRITE_FILES_KEY)
        or get_session_write_file_names(state)
    )


def _extract_file_name(value: str) -> str | None:
    normalized = value.strip().replace("\\", "/")
    if not normalized:
        return None
    name = Path(normalized).name.strip()
    return name or None


def get_session_write_file_names(state: dict[str, Any]) -> list[str]:
    """Read legacy basename write records from pre-upgrade hook state files."""
    raw = state.get(SESSION_WRITE_FILE_NAMES_KEY)
    if not isinstance(raw, list):
        return []
    names: list[str] = []
    for value in raw:
        if not isinstance(value, str):
            continue
        name = _extract_file_name(value)
        if not name or name in names:
            continue
        names.append(name)
    return names


def _state_base_cwds(state: dict[str, Any]) -> list[str]:
    candidates: list[str] = []
    project_cwd = state.get(PROJECT_CWD_KEY)
    if isinstance(project_cwd, str) and project_cwd.strip():
        candidates.append(project_cwd)
    for key in (PROJECT_CWDS_KEY, AVAILABLE_PROJECTS_KEY, WORKSPACE_ROOTS_KEY):
        values = state.get(key)
        if isinstance(values, list):
            candidates.extend(value for value in values if isinstance(value, str) and value.strip())
    return candidates


def mark_session_write_seen(
    state: dict[str, Any],
    file_paths: list[str] | None = None,
    base_cwds: list[str] | None = None,
) -> None:
    state[SESSION_WRITE_SEEN_KEY] = True
    state[LAST_WRITE_TIME_MS_KEY] = int(time.time() * 1000)
    if not file_paths:
        return
    resolved_bases = base_cwds if base_cwds is not None else _state_base_cwds(state)
    paths = state.get(SESSION_WRITE_FILES_KEY)
    if not isinstance(paths, list):
        paths = []
    for path in file_paths:
        resolved = _resolve_file_path(path, resolved_bases)
        if resolved and resolved not in paths:
            paths.append(resolved)
    state[SESSION_WRITE_FILES_KEY] = paths


def extract_status_file_names(structured: dict[str, Any]) -> list[str]:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return []
    files = data.get("files", [])
    if not isinstance(files, list):
        return []
    names: list[str] = []
    for value in files:
        if not isinstance(value, str):
            continue
        name = _extract_file_name(value)
        if not name or name in names:
            continue
        names.append(name)
    return names


def extract_status_file_paths(structured: dict[str, Any], project_dir: str) -> set[str]:
    data = structured.get("data", {})
    if not isinstance(data, dict) or not isinstance(data.get("files"), list):
        return set()
    root = Path(project_dir).resolve()
    paths: set[str] = set()
    for value in data["files"]:
        if not isinstance(value, str) or not value.strip():
            continue
        path = Path(value).expanduser()
        if not path.is_absolute():
            path = root / path
        try:
            paths.add(str(path.resolve(strict=False)))
        except OSError:
            continue
    return paths


def extract_last_compile_time_ms(structured: dict[str, Any]) -> int:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return 0
    last_compile_time = data.get("lastCompileTime")
    if not isinstance(last_compile_time, str) or not last_compile_time.strip():
        return 0
    try:
        parsed_time = datetime.strptime(last_compile_time.strip(), JUGG_TIME_FORMAT)
    except ValueError:
        return 0
    return int(parsed_time.timestamp() * 1000)


def _path_in_project(path: str, project_root: str) -> bool:
    norm_path = os.path.normcase(path)
    norm_root = os.path.normcase(project_root)
    prefix = norm_root if norm_root.endswith(os.sep) else norm_root + os.sep
    return norm_path == norm_root or norm_path.startswith(prefix)


def session_write_needs_verification(
    state: dict[str, Any], structured: dict[str, Any], project_dir: str | None = None
) -> bool:
    if not has_session_write_seen(state):
        return False
    session_files = state.get(SESSION_WRITE_FILES_KEY)
    recorded_files: list[str] = []
    if isinstance(session_files, list):
        for path in session_files:
            if not isinstance(path, str) or not path.strip():
                continue
            resolved = canonical_path(path, project_dir)
            if resolved and resolved not in recorded_files:
                recorded_files.append(resolved)
    if recorded_files:
        if project_dir:
            project_root = canonical_path(project_dir) or str(Path(project_dir).resolve())
            status_paths = {
                os.path.normcase(path)
                for path in extract_status_file_paths(structured, project_root)
            }
            relevant_files = [
                path for path in recorded_files if _path_in_project(path, project_root)
            ]
            if not relevant_files:
                # Out-of-project edits do not require verification for this project unless
                # status explicitly reports one of the recorded paths (e.g. subdirectory cwd).
                if not (
                    status_paths
                    and any(os.path.normcase(path) in status_paths for path in recorded_files)
                ):
                    return False
            elif status_paths:
                if not any(os.path.normcase(path) in status_paths for path in relevant_files):
                    return False
    else:
        legacy_file_names = get_session_write_file_names(state)
        if legacy_file_names:
            status_file_names = set(extract_status_file_names(structured))
            if status_file_names and not any(
                name in status_file_names for name in legacy_file_names
            ):
                return False
    last_write_time_ms = safe_int(state.get(LAST_WRITE_TIME_MS_KEY, 0))
    if last_write_time_ms <= 0:
        # Legacy states only recorded a boolean write marker; keep the old conservative behavior.
        return True
    last_compile_time_ms = extract_last_compile_time_ms(structured)
    if last_compile_time_ms <= 0:
        return True
    # Jugg status exposes second-level precision. Treat the whole compile second as verified.
    return last_write_time_ms > last_compile_time_ms + 999


def jugg_cli_path(home: Path) -> Path:
    return global_root(home) / "bin" / "jugg.py"


def jugg_cli_command(home: Path) -> list[str]:
    jugg_cli = jugg_cli_path(home)
    if os.name == "nt":
        return [sys.executable, str(jugg_cli)]
    return [str(jugg_cli)]


def match_project_info(cwd: str, projects: list[Any]) -> dict[str, Any] | None:
    normalized_cwd = cwd.replace("\\", "/")
    best: dict[str, Any] | None = None
    best_length = -1
    for project in projects:
        if not isinstance(project, dict):
            continue
        project_dir = project.get("projectDir")
        if not isinstance(project_dir, str) or not project_dir:
            continue
        normalized_project_dir = project_dir.replace("\\", "/")
        is_match = normalized_cwd == normalized_project_dir or normalized_cwd.startswith(normalized_project_dir + "/")
        if is_match and len(project_dir) > best_length:
            best = project
            best_length = len(project_dir)
    return best


def project_allows_hooks(project_info: dict[str, Any]) -> bool:
    return project_info.get("hasBeenFullCompiled") is not False


def safe_int(value: Any) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return 0


def extract_file_counts(structured: dict[str, Any]) -> dict[str, Any]:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return {}
    file_counts = data.get("pendingModifiedFiles", {})
    if not isinstance(file_counts, dict):
        return {}
    return file_counts


def _format_plain_value(value: Any) -> str:
    if isinstance(value, bool):
        return str(value).lower()
    if isinstance(value, dict):
        return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return str(value)


def format_pending_modified_file_names(data: dict[str, Any], limit: int | None = None) -> str:
    """Return comma-separated basenames from status data.files."""
    files = data.get("files", [])
    if not isinstance(files, list):
        return ""
    names: list[str] = []
    for value in files:
        if not isinstance(value, str) or not value.strip():
            continue
        name = Path(value).name.strip()
        if not name or name in names:
            continue
        names.append(name)
        if limit is not None and len(names) >= limit:
            break
    return ", ".join(names)


def format_status_summary(structured: dict[str, Any]) -> str:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return ""
    lines = ["Jugg status:"]
    for key in (
        "hasDevice",
        "needFallback",
        "executionType",
        "hasBeenFullCompiled",
        "enabledAndroidTest",
        "pendingModifiedFiles",
        "lastCompileTime",
    ):
        if key == "pendingModifiedFiles":
            if key in data or "files" in data:
                lines.append(f"  pendingModifiedFiles: {format_pending_modified_file_names(data)}")
            continue
        if key in data:
            lines.append(f"  {key}: {_format_plain_value(data[key])}")
    return "\n".join(lines)


def extract_modified_file_names(structured: dict[str, Any], limit: int = 10) -> list[str]:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return []
    names_text = format_pending_modified_file_names(data, limit=limit)
    if not names_text:
        return []
    return names_text.split(", ")


def has_pending_files(file_counts: dict[str, Any]) -> bool:
    if safe_int(file_counts.get("total", 0)) > 0:
        return True
    for value in file_counts.values():
        if safe_int(value) > 0:
            return True
    return False


def status_execution_type(structured: dict[str, Any]) -> str:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return ""
    execution_type = data.get("executionType")
    return execution_type.strip().lower() if isinstance(execution_type, str) else ""


def status_is_remote_compile(structured: dict[str, Any]) -> bool:
    data = structured.get("data", {})
    if not isinstance(data, dict):
        return False
    if status_execution_type(structured) == "remote":
        return True
    return data.get("isRemoteCompile") is True


def status_allows_hooks(structured: dict[str, Any]) -> bool:
    data = structured.get("data", {})
    return project_allows_hooks(data) if isinstance(data, dict) else True


def read_status_snapshot(
    home: Path,
    cwd: str,
    timeout_seconds: float | None = None,
) -> dict[str, Any] | None:
    jugg_cli = jugg_cli_path(home)
    if not jugg_cli.exists():
        debug_log("JUGG-HOOK", f"skip: jugg cli not found path={jugg_cli}")
        return None

    try:
        result = subprocess.run(
            [
                *jugg_cli_command(home),
                "--console=json",
                "status",
                "--refresh-changes",
                "true",
                "--full-info",
                "true",
            ],
            capture_output=True,
            text=True,
            cwd=cwd,
            env={**os.environ, "JUGG_CALLER": "hook"},
            check=False,
            timeout=timeout_seconds,
        )
    except subprocess.TimeoutExpired:
        debug_log("JUGG-HOOK", f"skip: jugg status timeout after {timeout_seconds}s")
        return None
    except OSError as error:
        debug_log("JUGG-HOOK", f"skip: jugg status failed to start error={error}")
        return None
    if result.returncode != 0:
        stderr_line = (result.stderr or "").strip().splitlines()
        stderr_hint = stderr_line[0] if stderr_line else ""
        debug_log("JUGG-HOOK", f"skip: jugg status failed code={result.returncode} stderr={stderr_hint!r}")
        return None
    try:
        structured = json.loads(result.stdout.strip() or "{}")
    except json.JSONDecodeError:
        debug_log("JUGG-HOOK", "skip: jugg status output is not valid json")
        return None
    if structured.get("status") != "OK":
        debug_log(
            "JUGG-HOOK",
            f"skip: jugg status not OK status={structured.get('status')!r} message={structured.get('message')!r}",
        )
        return None
    if not status_allows_hooks(structured):
        debug_log("JUGG-HOOK", "skip: project has not been full compiled by Jugg")
        return None
    return structured if isinstance(structured, dict) else None


def emit_cursor_empty_response(client: str) -> None:
    if client == "cursor":
        print("{}")


def emit_cursor_permission_response(permission: str, message: str = "") -> None:
    payload: dict[str, Any] = {"permission": permission}
    if message:
        payload["user_message"] = message
        payload["agent_message"] = message
    print(json.dumps(payload, ensure_ascii=False))


def emit_cursor_followup_response(message: str) -> None:
    print(json.dumps({"followup_message": message}, ensure_ascii=False))
