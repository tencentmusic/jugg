"""cmd_exec — execute isolated Kotlin/Java probes or manage JVMTI breakpoint probes."""

from __future__ import annotations

import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib


def _require_value(args: list[str], index: int) -> str:
    if index + 1 >= len(args):
        print(f"{args[index]} requires a value", file=sys.stderr)
        sys.exit(1)
    return args[index + 1]


def _require_non_flag_value(args: list[str], index: int) -> str:
    val = _require_value(args, index)
    if val.startswith("--"):
        print(f"{args[index]} requires a value (got option {val})", file=sys.stderr)
        sys.exit(1)
    return val


def _parse_bool(raw: str, flag: str) -> bool:
    lowered = raw.strip().lower()
    if lowered == "true":
        return True
    if lowered == "false":
        return False
    print(f"{flag} must be true or false, got: {raw}", file=sys.stderr)
    sys.exit(1)


def _parse_int(raw: str, flag: str) -> int:
    try:
        return int(raw)
    except ValueError:
        print(f"{flag} must be an integer, got: {raw}", file=sys.stderr)
        sys.exit(1)


def _split_flag(token: str):
    if token.startswith("--") and "=" in token:
        flag, val = token.split("=", 1)
        return flag, val
    return token, None


def build_params(args: list[str]) -> dict:
    """Parse exec arguments without mangling snippet source code."""
    code = None
    code_file = None
    read_stdin = False
    lang = None
    has_imports_flag = False
    imports: list[str] = []
    thread = None
    allow_write = None
    depth = None
    timeout_ms = None
    at_target = None
    has_vars_flag = False
    vars_list: list[str] = []
    max_hits = None
    poll_id = None
    list_probes = None
    clear_target = None

    i = 0
    while i < len(args):
        token = args[i]
        flag, inline_val = _split_flag(token)

        if flag == "--code":
            code = inline_val if inline_val is not None else _require_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "--file":
            code_file = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "-":
            read_stdin = True
            i += 1
        elif flag == "--lang":
            lang = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag in ("--import", "--imports"):
            has_imports_flag = True
            val = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            added = 0
            for item in val.split(","):
                stripped = item.strip()
                if stripped:
                    imports.append(stripped)
                    added += 1
            if added == 0:
                print(f"{flag} requires at least one non-empty import", file=sys.stderr)
                sys.exit(1)
            i += 1 if inline_val is not None else 2
        elif flag == "--thread":
            thread = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag in ("--allow-write", "--allowWrite"):
            if inline_val is not None:
                allow_write = _parse_bool(inline_val, flag)
                i += 1
            elif i + 1 < len(args) and args[i + 1].lower() in ("true", "false"):
                allow_write = _parse_bool(args[i + 1], flag)
                i += 2
            else:
                allow_write = True
                i += 1
        elif flag == "--depth":
            raw = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            depth = _parse_int(raw, flag)
            i += 1 if inline_val is not None else 2
        elif flag in ("--timeout-ms", "--timeoutMs"):
            raw = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            timeout_ms = _parse_int(raw, flag)
            i += 1 if inline_val is not None else 2
        elif flag == "--at":
            at_target = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "--vars":
            has_vars_flag = True
            val = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            added = 0
            for item in val.split(","):
                stripped = item.strip()
                if stripped:
                    vars_list.append(stripped)
                    added += 1
            if added == 0:
                print("--vars requires at least one non-empty variable name", file=sys.stderr)
                sys.exit(1)
            i += 1 if inline_val is not None else 2
        elif flag in ("--max-hits", "--maxHits"):
            raw = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            max_hits = _parse_int(raw, flag)
            i += 1 if inline_val is not None else 2
        elif flag == "--poll":
            poll_id = inline_val if inline_val is not None else _require_non_flag_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "--list":
            if inline_val is not None:
                list_probes = _parse_bool(inline_val, flag)
                i += 1
            elif i + 1 < len(args) and args[i + 1].lower() in ("true", "false"):
                list_probes = _parse_bool(args[i + 1], flag)
                i += 2
            else:
                list_probes = True
                i += 1
        elif flag == "--clear":
            if inline_val is not None:
                stripped = inline_val.strip()
                if not stripped:
                    print("--clear requires a non-empty probeId or omit value to clear all", file=sys.stderr)
                    sys.exit(1)
                clear_target = stripped
                i += 1
            elif i + 1 < len(args) and not args[i + 1].startswith("-"):
                stripped = args[i + 1].strip()
                if not stripped:
                    print("--clear requires a non-empty probeId or omit value to clear all", file=sys.stderr)
                    sys.exit(1)
                clear_target = stripped
                i += 2
            else:
                clear_target = "all"
                i += 1
        elif flag.startswith("--"):
            print(f"Unknown option: {flag}", file=sys.stderr)
            sys.exit(1)
        else:
            if (
                code is None
                and code_file is None
                and not read_stdin
                and at_target is None
                and poll_id is None
                and not list_probes
                and clear_target is None
            ):
                code = token
                i += 1
            else:
                print(f"Unexpected positional argument: {token}", file=sys.stderr)
                sys.exit(1)

    source_count = int(code is not None) + int(code_file is not None) + int(read_stdin)
    if source_count > 1:
        print("exec accepts only one code source: --code, --file, or - (stdin)", file=sys.stderr)
        sys.exit(1)

    has_at = at_target is not None
    has_poll = poll_id is not None
    has_list = bool(list_probes)
    has_clear = clear_target is not None
    mode_count = int(has_at) + int(has_poll) + int(has_list) + int(has_clear)
    if mode_count > 1:
        print("exec options --at, --poll, --list, and --clear are mutually exclusive", file=sys.stderr)
        sys.exit(1)

    if has_poll or has_list or has_clear:
        if (
            source_count > 0
            or has_vars_flag
            or thread is not None
            or timeout_ms is not None
            or max_hits is not None
            or lang is not None
            or has_imports_flag
            or allow_write is not None
            or depth is not None
        ):
            print(
                "--poll, --list, and --clear cannot be combined with code, --vars, --thread, "
                "--timeout-ms, --max-hits, --lang, --import, --allow-write, or --depth",
                file=sys.stderr,
            )
            sys.exit(1)
        if has_poll:
            if not poll_id.strip():
                print("--poll requires a non-empty probeId", file=sys.stderr)
                sys.exit(1)
            return {"poll": poll_id.strip()}
        if has_list:
            return {"list": True}
        return {"clear": clear_target}

    if code_file is not None:
        if code_file == "-":
            code = sys.stdin.read()
        else:
            try:
                with open(code_file, "r", encoding="utf-8") as fh:
                    code = fh.read()
            except OSError as exc:
                print(f"Failed to read probe file {code_file}: {exc}", file=sys.stderr)
                sys.exit(1)
    elif read_stdin:
        code = sys.stdin.read()

    if has_at:
        if not at_target.strip():
            print("--at requires a non-empty breakpoint target", file=sys.stderr)
            sys.exit(1)
        if thread is not None:
            print("--thread cannot be used with --at", file=sys.stderr)
            sys.exit(1)
        if timeout_ms is not None:
            print("--timeout-ms cannot be used with --at", file=sys.stderr)
            sys.exit(1)
        has_code = code is not None
        if has_code and not code.strip():
            print("--code must not be empty", file=sys.stderr)
            sys.exit(1)
        if has_code and has_vars_flag:
            print("--vars cannot be combined with --code", file=sys.stderr)
            sys.exit(1)
        if not has_code and (lang is not None or has_imports_flag or allow_write is not None):
            print("--lang, --import, and --allow-write require --code", file=sys.stderr)
            sys.exit(1)
        params: dict = {"at": at_target.strip()}
        if has_code:
            params["code"] = code
            if lang is not None:
                params["lang"] = lang
            if imports:
                params["imports"] = imports
            if allow_write is not None:
                params["allowWrite"] = allow_write
        elif vars_list:
            params["vars"] = vars_list
        if max_hits is not None:
            params["maxHits"] = max_hits
        if depth is not None:
            params["depth"] = depth
        return params

    if has_vars_flag:
        print("--vars can only be used with --at", file=sys.stderr)
        sys.exit(1)
    if max_hits is not None:
        print("--max-hits can only be used with --at", file=sys.stderr)
        sys.exit(1)

    if code is None or not code.strip():
        print(
            "exec requires --code/--file/-, --at <target>, --poll <probeId>, --list, or --clear [probeId]",
            file=sys.stderr,
        )
        sys.exit(1)

    params = {"code": code}
    if lang is not None:
        params["lang"] = lang
    if imports:
        params["imports"] = imports
    if thread is not None:
        params["thread"] = thread
    if allow_write is not None:
        params["allowWrite"] = allow_write
    if depth is not None:
        params["depth"] = depth
    if timeout_ms is not None:
        params["timeoutMs"] = timeout_ms
    return params


def cmd_exec(args: list[str]) -> None:
    extra = build_params(args)
    project_dir = jugglib.resolve_project_dir()
    port = jugglib.resolve_port()
    params = {"projectDir": project_dir}
    params.update(extra)
    response = jugglib.raw_call(port, "exec", params)
    structured = jugglib.extract_structured(response)

    if jugglib.json_mode:
        print(json.dumps(structured, ensure_ascii=False))
        if structured.get("status") != "OK":
            sys.exit(1)
        return

    status = structured.get("status", "")
    message = structured.get("message", "")
    data = structured.get("data") if isinstance(structured.get("data"), dict) else {}
    target_devices = data.get("targetDevices")

    if status == "OK":
        print(f"status: {status}")
        if message:
            print(f"message: {message}")
        if data.get("probeId"):
            print(f"probeId: {data['probeId']}")
        if data.get("status"):
            print(f"probeStatus: {data['status']}")
        if data.get("at"):
            print(f"at: {data['at']}")
        if data.get("mode"):
            print(f"mode: {data['mode']}")
        if "resolvedLocations" in data:
            print(f"resolvedLocations: {json.dumps(data['resolvedLocations'], ensure_ascii=False)}")
        if "hitCount" in data and "maxHits" in data:
            print(f"hitsCount: {data['hitCount']}/{data['maxHits']}")
        if data.get("error"):
            print(f"error: {data['error']}")
        if data.get("memoryBudgetExceeded"):
            print("memoryBudgetExceeded: true")
        if "hits" in data:
            print(f"hits: {json.dumps(data['hits'], ensure_ascii=False)}")
        if "probes" in data:
            print(f"probes: {json.dumps(data['probes'], ensure_ascii=False)}")
        if "cleared" in data:
            print(f"cleared: {data['cleared']} (remaining={data.get('remainingProbes', 0)})")
        if "result" in data:
            print(f"result: {json.dumps(data['result'], ensure_ascii=False)}")
        if data.get("file"):
            print(f"file: {data['file']}")
        if data.get("processMutated"):
            print("processMutated: true")
        if target_devices:
            print(f"targetDevices: {json.dumps(target_devices, ensure_ascii=False)}")
        return

    print(f"status: {status or 'ERROR'}", file=sys.stderr)
    if message:
        print(f"message: {message}", file=sys.stderr)
    if data.get("stage"):
        print(f"stage: {data['stage']}", file=sys.stderr)
    diagnostics = data.get("diagnostics")
    if isinstance(diagnostics, list) and diagnostics:
        print("diagnostics:", file=sys.stderr)
        for item in diagnostics:
            print(f"  {item}", file=sys.stderr)
    if data.get("errorType"):
        print(f"errorType: {data['errorType']}", file=sys.stderr)
    if data.get("stackTrace"):
        print(f"stackTrace:\n{data['stackTrace']}", file=sys.stderr)
    if data.get("processMutated"):
        print("processMutated: true", file=sys.stderr)
    if target_devices:
        print(f"targetDevices: {json.dumps(target_devices, ensure_ascii=False)}", file=sys.stderr)
    sys.exit(1)
