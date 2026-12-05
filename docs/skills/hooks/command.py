#!/usr/bin/env python3
"""Command hook: prevent raw Gradle verification after session writes."""

from __future__ import annotations

import hashlib
import json
import re
import sys
from argparse import ArgumentParser
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent))

from hook_common import (
    resolve_hook_client,
    hook_state_cwd,
    collect_strings,
    decode_json_string_argument,
    debug_log,
    is_hook_block_disabled,
    emit_cursor_empty_response,
    emit_cursor_permission_response,
    extract_file_counts,
    extract_session_id,
    format_status_summary,
    has_session_write_seen,
    has_pending_files,
    payload_debug_suffix,
    COMPLETE_FLAG_RELATIVE_PATH,
    PROJECT_CWDS_KEY,
    PROJECT_ROOT_MARKERS,
    read_hook_state,
    read_json_payload,
    read_status_snapshot,
    remember_project_cwd,
    resolve_project_cwd,
    session_write_needs_verification,
    state_file_path,
    status_execution_type,
    status_is_remote_compile,
    write_hook_state,
)


GRADLE_BLOCK_MESSAGE = (
    "COMMAND GATE: Handle `jugg-android-dev-loop` instead of raw Gradle verification. "
    "Pending Android/Jugg changes were detected; use the Jugg CLI compile/deploy path unless this command "
    "is intentionally outside verification or blocked by missing env/device. "
    "If skipped, say `Jugg CLI verification skipped: <reason>`. "
    "Do not silently replace the Jugg dev loop with raw Gradle."
)
GRADLE_RETRY_WARNING = (
    "Warning: raw Gradle verification is still not the Jugg dev loop. "
    "Allowing this repeated command attempt."
)
SYSTEM_MESSAGE_CLIENTS = {"codex", "claude"}
RAW_GRADLE_PATTERN = re.compile(r"(^|[\s;&|()])(?:\.[\\/])?gradlew(?:\.(?:bat|cmd))?(?:\s|$)")
SHELL_COMMAND_KEYS = {"command", "cmd", "script"}


def is_raw_gradle_command(command: str) -> bool:
    if "jugg.py" in command or "jugg gradle-build" in command:
        return False
    return RAW_GRADLE_PATTERN.search(command) is not None


def collect_command_strings(payload: dict[str, Any], decode_json_strings: bool = False) -> list[str]:
    commands: list[str] = []
    for value in collect_strings(payload):
        if decode_json_strings:
            value = decode_json_string_argument(value)
        if is_raw_gradle_command(value) and value not in commands:
            commands.append(value)
    return commands


def _collect_shell_command_texts(value: Any) -> list[str]:
    commands: list[str] = []
    if isinstance(value, dict):
        for key, child in value.items():
            if key.strip().lower() in SHELL_COMMAND_KEYS and isinstance(child, str) and child.strip():
                if child not in commands:
                    commands.append(child)
                continue
            for command in _collect_shell_command_texts(child):
                if command not in commands:
                    commands.append(command)
    elif isinstance(value, list):
        for child in value:
            for command in _collect_shell_command_texts(child):
                if command not in commands:
                    commands.append(command)
    return commands


def _single_line_command(command: str) -> str:
    return command.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")


def _command_mentions_project(commands: list[str], project_dir: str, base_cwd: str) -> bool:
    """Return True when a command references project_dir by absolute or relative path."""
    try:
        resolved_project = Path(project_dir).resolve()
        resolved_base = Path(base_cwd).resolve()
    except OSError:
        return False
    tokens = [str(resolved_project).replace("\\", "/")]
    try:
        rel = resolved_project.relative_to(resolved_base)
        rel_text = str(rel).replace("\\", "/")
        if rel_text and rel_text != ".":
            tokens.append(rel_text)
    except ValueError:
        pass
    for command in commands:
        normalized = command.replace("\\", "/")
        for token in tokens:
            pattern = rf"(?<![A-Za-z0-9_.-]){re.escape(token)}(?![A-Za-z0-9_.-])"
            if re.search(pattern, normalized):
                return True
    return False


def _canonical_dir(path: str) -> str:
    try:
        return str(Path(path).resolve())
    except OSError:
        return path


def _is_direct_project_cwd(project_cwd: str) -> bool:
    """Return True when project_cwd itself has Gradle or Jugg baseline markers."""
    try:
        directory = Path(project_cwd).resolve()
    except OSError:
        return False
    if directory.joinpath(*COMPLETE_FLAG_RELATIVE_PATH).is_file():
        return True
    return any((directory / marker).exists() for marker in PROJECT_ROOT_MARKERS)


def _project_cwd_in_recorded_projects(state: dict[str, Any], project_cwd: str) -> bool:
    project_cwds = state.get(PROJECT_CWDS_KEY)
    if not isinstance(project_cwds, list) or not project_cwds:
        return False
    resolved_project_cwd = _canonical_dir(project_cwd)
    return any(
        isinstance(candidate, str) and candidate and _canonical_dir(candidate) == resolved_project_cwd
        for candidate in project_cwds
    )


def _candidate_project_cwds(
    state: dict[str, Any],
    project_cwd: str,
    cwd: str,
    commands: list[str],
) -> list[str]:
    """Select recorded session projects to check when cwd is not itself a Jugg project."""
    project_cwds = state.get(PROJECT_CWDS_KEY)
    if not isinstance(project_cwds, list) or not project_cwds:
        return []
    resolved_project_cwd = _canonical_dir(project_cwd)
    candidates: list[str] = []
    for candidate in project_cwds:
        if (
            isinstance(candidate, str)
            and candidate
            and _canonical_dir(candidate) != resolved_project_cwd
            and candidate not in candidates
        ):
            candidates.append(candidate)
    if len(candidates) <= 1:
        return candidates
    matched = [candidate for candidate in candidates if _command_mentions_project(commands, candidate, cwd)]
    return matched if matched else candidates


def _resolve_status_targets(
    home: Path,
    state: dict[str, Any],
    project_cwd: str,
    cwd: str,
    commands: list[str],
) -> list[tuple[str, dict[str, Any], bool]]:
    candidates = _candidate_project_cwds(state, project_cwd, cwd, commands)
    # When project_cwd is a parent/non-project workspace and session writes already identified
    # nested project roots, query those roots first so CLI unique-child auto-resolution does not
    # attribute the nested project's status to the parent workspace path.
    if (
        candidates
        and not _project_cwd_in_recorded_projects(state, project_cwd)
        and not _is_direct_project_cwd(project_cwd)
    ):
        targets: list[tuple[str, dict[str, Any], bool]] = []
        for candidate in candidates:
            candidate_structured = read_status_snapshot(home, candidate)
            if candidate_structured is not None:
                targets.append((candidate, candidate_structured, True))
        if targets:
            return targets
        structured = read_status_snapshot(home, project_cwd)
        return [(project_cwd, structured, False)] if structured is not None else []

    structured = read_status_snapshot(home, project_cwd)
    if structured is not None:
        return [(project_cwd, structured, False)]
    targets = []
    for candidate in candidates:
        candidate_structured = read_status_snapshot(home, candidate)
        if candidate_structured is not None:
            targets.append((candidate, candidate_structured, True))
    return targets


def _evaluate_gradle_target(
    client: str,
    state: dict[str, Any],
    target_project_cwd: str,
    structured: dict[str, Any],
    used_fallback: bool,
) -> tuple[bool, bool, str]:
    """Evaluate whether a raw Gradle command should be blocked for target_project_cwd."""
    is_remote_compile = status_is_remote_compile(structured)
    session_write_seen = has_session_write_seen(state)
    project_cwds = state.get(PROJECT_CWDS_KEY)
    if client == "antigravity" and isinstance(project_cwds, list) and project_cwds:
        session_write_seen = session_write_seen and _project_cwd_in_recorded_projects(state, target_project_cwd)
    if not is_remote_compile and not session_write_seen:
        return False, False, "exit: allow raw gradle command because no session write was recorded"

    has_pending = has_pending_files(extract_file_counts(structured))
    if not is_remote_compile and not has_pending:
        return False, True, "exit: allow raw gradle command because pendingModifiedFiles show no pending changes"

    verification_project = target_project_cwd if (client == "antigravity" or used_fallback) else None
    if not is_remote_compile and not session_write_needs_verification(state, structured, verification_project):
        return (
            False,
            True,
            "exit: allow raw gradle command because session writes were already covered by Jugg verification",
        )
    return True, False, ""


def pending_fingerprint(structured: dict[str, Any]) -> str:
    data = structured.get("data", {})
    files: list[str] = []
    if isinstance(data, dict):
        raw_files = data.get("files", [])
        if isinstance(raw_files, list):
            files = sorted({str(file).replace("\\", "/") for file in raw_files if str(file).strip()})
    payload = {
        "pendingModifiedFiles": extract_file_counts(structured),
        "files": files,
        "executionType": status_execution_type(structured),
    }
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha1(encoded.encode("utf-8")).hexdigest()


def emit_codex_deny(message: str) -> None:
    print(
        json.dumps(
            {
                "hookSpecificOutput": {
                    "hookEventName": "PreToolUse",
                    "permissionDecision": "deny",
                    "permissionDecisionReason": message,
                }
            },
            ensure_ascii=False,
        )
    )


def emit_system_message(message: str) -> None:
    print(json.dumps({"systemMessage": message}, ensure_ascii=False))


def emit_antigravity_decision(decision: str, reason: str = "") -> None:
    response = {"decision": decision}
    if reason:
        response["reason"] = reason
    print(json.dumps(response, ensure_ascii=False))


def emit_allow(client: str, reason: str = "") -> None:
    if client == "antigravity":
        emit_antigravity_decision("allow", reason)
    else:
        emit_cursor_empty_response(client)


def uses_system_message(client: str) -> bool:
    return client in SYSTEM_MESSAGE_CLIENTS


def _parse_args() -> Any:
    parser = ArgumentParser(description="Jugg command hook.")
    parser.add_argument("--client", default="", help="Agent client name passed by hook installer.")
    return parser.parse_args()


def main() -> int:
    args = _parse_args()
    payload = read_json_payload()
    args.client = resolve_hook_client(args.client, payload, "command.py")
    if args.client is None:
        return 0
    payload_suffix = payload_debug_suffix(payload)
    home = Path.home()
    cwd = hook_state_cwd(args.client, payload)
    session_id = extract_session_id(payload)
    state_file = state_file_path(home, cwd, session_id)
    state = read_hook_state(state_file)
    project_cwd = cwd
    project_cwd_changed = False
    if args.client == "cursor":
        project_cwd, project_cwd_changed = remember_project_cwd(state, payload, cwd)
    if args.client == "antigravity":
        project_cwd = resolve_project_cwd({}, payload, cwd)
    shell_commands = _collect_shell_command_texts(payload)
    commands = collect_command_strings(payload, decode_json_strings=args.client == "antigravity")
    debug_log(
        "JUGG-COMMAND",
        f"hook triggered cwd={cwd} projectCwd={project_cwd} client={args.client}{payload_suffix} "
        f"commands={commands!r}",
    )
    for shell_command in shell_commands:
        debug_log("JUGG-COMMAND", f"shellCommand={_single_line_command(shell_command)!r}")
    state_dirty = project_cwd_changed and bool(shell_commands or commands or has_session_write_seen(state))
    if state_dirty:
        write_hook_state(state_file, state)

    if not commands:
        emit_allow(args.client)
        return 0

    targets = _resolve_status_targets(home, state, project_cwd, cwd, commands)
    if not targets:
        debug_log("JUGG-COMMAND", "exit: project is not available to jugg")
        emit_allow(args.client)
        return 0

    try:
        block_count = int(state.get("gradleBlockCount", 0) or 0)
    except (TypeError, ValueError):
        block_count = 0

    blocked_structured: dict[str, Any] | None = None
    should_clear_block = False
    allow_reason = ""
    for target_project_cwd, target_structured, used_fallback in targets:
        should_block, clear_block, reason = _evaluate_gradle_target(
            args.client,
            state,
            target_project_cwd,
            target_structured,
            used_fallback,
        )
        if should_block:
            blocked_structured = target_structured
            break
        should_clear_block = should_clear_block or clear_block
        allow_reason = reason

    if blocked_structured is None:
        if should_clear_block and block_count > 0:
            state["gradleBlockCount"] = 0
            state.pop("gradleBlockedFingerprint", None)
            write_hook_state(state_file, state)
        debug_log("JUGG-COMMAND", allow_reason)
        emit_allow(args.client)
        return 0
    structured = blocked_structured

    if is_hook_block_disabled(home):
        debug_log("JUGG-COMMAND", "exit: allow raw gradle command because DISABLE_BLOCK flag is set")
        emit_allow(args.client)
        return 0

    fingerprint = pending_fingerprint(structured)
    blocked_fingerprint = state.get("gradleBlockedFingerprint")

    if block_count == 0 or blocked_fingerprint != fingerprint:
        state["gradleBlockCount"] = 1
        state["gradleBlockedFingerprint"] = fingerprint
        write_hook_state(state_file, state)
        status_summary = format_status_summary(structured)
        block_message = f"{GRADLE_BLOCK_MESSAGE}\n{status_summary}" if status_summary else GRADLE_BLOCK_MESSAGE
        if args.client == "codex":
            emit_codex_deny(block_message)
            debug_log("JUGG-COMMAND", "exit: blocked raw gradle command with codex deny")
            return 0
        if args.client == "cursor":
            emit_cursor_permission_response("deny", block_message)
            debug_log("JUGG-COMMAND", "exit: blocked raw gradle command with cursor deny")
            return 0
        if args.client == "antigravity":
            emit_antigravity_decision("deny", block_message)
            debug_log("JUGG-COMMAND", "exit: blocked raw gradle command with antigravity deny")
            return 0
        sys.stderr.write(f"{block_message}\n")
        debug_log("JUGG-COMMAND", "exit: blocked raw gradle command")
        return 2

    if uses_system_message(args.client):
        emit_system_message(GRADLE_RETRY_WARNING)
        debug_log("JUGG-COMMAND", f"exit: allow repeated raw gradle command with {args.client} systemMessage")
        return 0
    if args.client == "cursor":
        emit_cursor_permission_response("allow", GRADLE_RETRY_WARNING)
        debug_log("JUGG-COMMAND", "exit: allow repeated raw gradle command with cursor warning")
        return 0
    if args.client == "antigravity":
        emit_antigravity_decision("allow", GRADLE_RETRY_WARNING)
        debug_log("JUGG-COMMAND", "exit: allow repeated raw gradle command with antigravity warning")
        return 0
    sys.stderr.write(f"{GRADLE_RETRY_WARNING}\n")
    debug_log("JUGG-COMMAND", "exit: allow repeated raw gradle command")
    emit_cursor_empty_response(args.client)
    return 0


if __name__ == "__main__":
    sys.exit(main())
