"""cmd_cache — copy, save, restore, list, and drop Jugg compilation cache baselines."""

from __future__ import annotations

import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib

_ACTIONS = ("copy", "save", "restore", "list", "drop")
_MUTATING_TIMEOUT_SECONDS = 300
_QUERY_TIMEOUT_SECONDS = 60


def _usage_error(message: str = "") -> None:
    if message:
        print(f"jugg cache: {message}", file=sys.stderr)
    print(
        "Usage: jugg cache copy --from <source-project-dir>\n"
        "       jugg cache save [--name <name>]\n"
        "       jugg cache restore [--name <name> | --id <id>]\n"
        "       jugg cache list [--all]\n"
        "       jugg cache drop <id>",
        file=sys.stderr,
    )
    sys.exit(2)


def _split_opt(arg: str) -> tuple[str, str | None]:
    if arg.startswith("--") and "=" in arg:
        idx = arg.index("=")
        return arg[:idx], arg[idx + 1:]
    return arg, None


_KNOWN_OPTION_FLAGS = frozenset({
    "--from",
    "--source-project-dir",
    "--sourceProjectDir",
    "--name",
    "--id",
    "--all",
})


def _take_value(args: list[str], index: int, inline_val: str | None, flag: str) -> tuple[str, int]:
    if inline_val is not None:
        if not inline_val.strip():
            _usage_error(f"{flag} requires a value")
        return inline_val, index + 1
    if index + 1 >= len(args):
        _usage_error(f"{flag} requires a value")
    val = args[index + 1]
    if not val.strip():
        _usage_error(f"{flag} requires a value")
    next_flag, _ = _split_opt(val)
    if next_flag in _KNOWN_OPTION_FLAGS:
        _usage_error(f"{flag} requires a value")
    return val, index + 2


def build_params(args: list[str]) -> dict:
    if not args:
        _usage_error("action is required (choose: copy, save, restore, list, drop)")
    action = args[0]
    if action not in _ACTIONS:
        _usage_error(f"unknown action '{action}' (choose: copy, save, restore, list, drop)")

    params: dict = {"action": action}
    rest = args[1:]

    if action == "copy":
        source_dir = ""
        i = 0
        while i < len(rest):
            flag, inline_val = _split_opt(rest[i])
            if flag in ("--from", "--source-project-dir", "--sourceProjectDir"):
                if source_dir:
                    _usage_error("--from may only be specified once")
                source_dir, i = _take_value(rest, i, inline_val, flag)
            else:
                _usage_error(f"unexpected argument for 'cache copy': {rest[i]}")
        if not source_dir:
            _usage_error("cache copy requires --from <source-project-dir>")
        params["sourceProjectDir"] = os.path.abspath(os.path.expanduser(source_dir))
        return params

    if action == "save":
        name = ""
        i = 0
        while i < len(rest):
            flag, inline_val = _split_opt(rest[i])
            if flag == "--name":
                if name:
                    _usage_error("--name may only be specified once")
                name, i = _take_value(rest, i, inline_val, flag)
            else:
                _usage_error(f"unexpected argument for 'cache save': {rest[i]}")
        if name:
            params["name"] = name
        return params

    if action == "restore":
        name = ""
        snap_id = ""
        i = 0
        while i < len(rest):
            flag, inline_val = _split_opt(rest[i])
            if flag == "--name":
                if name:
                    _usage_error("--name may only be specified once")
                name, i = _take_value(rest, i, inline_val, flag)
            elif flag == "--id":
                if snap_id:
                    _usage_error("--id may only be specified once")
                snap_id, i = _take_value(rest, i, inline_val, flag)
            else:
                _usage_error(f"unexpected argument for 'cache restore': {rest[i]}")
        if name and snap_id:
            _usage_error("specify either --name or --id for 'cache restore', not both")
        if name:
            params["name"] = name
        if snap_id:
            params["id"] = snap_id
        return params

    if action == "list":
        show_all = False
        i = 0
        while i < len(rest):
            flag, inline_val = _split_opt(rest[i])
            if flag == "--all":
                if inline_val is not None:
                    lowered = inline_val.strip().lower()
                    if lowered not in ("true", "false"):
                        _usage_error("--all accepts true or false")
                    show_all = lowered == "true"
                else:
                    show_all = True
                i += 1
            else:
                _usage_error(f"unexpected argument for 'cache list': {rest[i]}")
        if show_all:
            params["all"] = True
        return params

    # action == "drop"
    if len(rest) != 1 or rest[0].startswith("-"):
        _usage_error("cache drop requires exactly one immutable snapshot <id>")
    params["id"] = rest[0].strip()
    if not params["id"]:
        _usage_error("cache drop requires a non-empty snapshot <id>")
    return params


def _format_bytes(size_bytes: int) -> str:
    if size_bytes >= 1024 * 1024 * 1024:
        return f"{size_bytes / (1024 * 1024 * 1024):.2f} GiB"
    if size_bytes >= 1024 * 1024:
        return f"{size_bytes / (1024 * 1024):.1f} MiB"
    if size_bytes >= 1024:
        return f"{size_bytes / 1024:.1f} KiB"
    return f"{size_bytes} B"


def _format_timestamp(epoch_ms: int) -> str:
    if not epoch_ms:
        return "-"
    return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(epoch_ms / 1000.0))


def _print_list_result(data: dict) -> None:
    snapshots = data.get("snapshots", [])
    quotas = data.get("quotas", {})
    proj_count = quotas.get("projectSnapshotCount", 0)
    max_proj = quotas.get("maxSnapshotsPerProject", 5)
    global_bytes = int(quotas.get("globalTotalSizeBytes", 0))
    max_bytes = int(quotas.get("maxTotalSizeBytes", 10 * 1024 * 1024 * 1024))
    pending_bytes = int(quotas.get("pendingCleanupBytes", 0))

    print(
        f"Snapshots: project {proj_count}/{max_proj}, "
        f"global {_format_bytes(global_bytes)} / {_format_bytes(max_bytes)}"
        + (f" (pending cleanup: {_format_bytes(pending_bytes)})" if pending_bytes > 0 else "")
    )
    if not snapshots:
        print("(no saved snapshots)")
        return

    show_all = data.get("scope") == "all"
    for item in snapshots:
        snap_id = item.get("id", "")
        name = item.get("name")
        branch = item.get("branch") or "(detached)"
        label = f"name={name} (branch={branch})" if name else f"branch={branch}"
        slot_type = item.get("slotType") or ("named" if name else "default")
        module = item.get("module") or "-"
        variant = item.get("variant") or "-"
        target = item.get("buildTarget") or "APP"
        head = (item.get("headCommit") or "")[:8] or "-"
        size = _format_bytes(int(item.get("logicalSizeBytes", 0)))
        saved = _format_timestamp(int(item.get("savedAt", 0)))
        used = _format_timestamp(int(item.get("lastUsedAt", 0)))
        line = (
            f"  {snap_id}  [{slot_type}]  {label}  "
            f"{module}:{variant} ({target})  HEAD={head}  size={size}  "
            f"saved={saved}  used={used}"
        )
        if show_all:
            proj_dir = item.get("projectDir", "")
            missing_tag = "" if item.get("projectExists", True) else " [missing]"
            line += f"  project={proj_dir}{missing_tag}"
        print(line)


def cmd_cache(args: list[str]) -> None:
    params = build_params(args)
    action = params["action"]
    project_dir = jugglib.resolve_project_dir()
    port = jugglib.resolve_port()

    mcp_params = dict(params)
    mcp_params["projectDir"] = project_dir

    timeout = _MUTATING_TIMEOUT_SECONDS if action in ("copy", "save", "restore") else _QUERY_TIMEOUT_SECONDS
    try:
        response = jugglib.raw_call(port, "cache", mcp_params, timeout=timeout)
    except Exception as exc:
        hint = (
            " Inspect target state with `jugg status` or `jugg cache list` before retrying."
            if action in ("copy", "save", "restore")
            else ""
        )
        if jugglib.json_mode:
            print(json.dumps({
                "status": "ERROR",
                "errorCode": "INTERNAL_ERROR",
                "message": f"cache {action} transport failed: {exc}.{hint}",
            }, ensure_ascii=False))
        else:
            print(f"jugg cache {action}: transport failed: {exc}.{hint}", file=sys.stderr)
        sys.exit(1)

    structured = jugglib.extract_structured(response)
    if jugglib.json_mode:
        print(json.dumps(structured, ensure_ascii=False))
    elif structured.get("status") == "OK":
        data = structured.get("data", {})
        migration_summary = data.get("runConfigMigrationSummary")
        if action == "copy" and migration_summary:
            print(migration_summary)
        if action == "list":
            _print_list_result(data)
        else:
            print(structured.get("message", f"cache {action} succeeded."))
            if action == "save":
                replaced = data.get("replacedSnapshotId")
                evicted_items = data.get("evictedSnapshots") or []
                evicted = data.get("evictedSnapshotIds") or []
                if replaced:
                    print(f"  replaced: {replaced}")
                if evicted_items:
                    formatted = [
                        f"{item.get('id', '')} ({item['label']})" if item.get("label") else str(item.get("id", ""))
                        for item in evicted_items
                    ]
                    print(f"  evicted: {', '.join(formatted)}")
                elif evicted:
                    print(f"  evicted: {', '.join(evicted)}")
                rem_slots = data.get("remainingProjectSlots")
                rem_bytes = data.get("remainingTotalBytes")
                if rem_slots is not None and rem_bytes is not None:
                    print(f"  remaining quota: {rem_slots} project slot(s), {_format_bytes(int(rem_bytes))} global")
    else:
        data = structured.get("data", {})
        migration_summary = data.get("runConfigMigrationSummary")
        if action == "copy" and migration_summary:
            print(migration_summary)
        reason = data.get("reason")
        prefix = f"[{reason}] " if reason else ""
        print(f"jugg cache {action} failed: {prefix}{structured.get('message', 'Unknown error')}", file=sys.stderr)

    if structured.get("status") != "OK":
        sys.exit(1)
