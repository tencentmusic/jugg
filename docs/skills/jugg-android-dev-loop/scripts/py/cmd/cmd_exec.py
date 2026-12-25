"""cmd_exec — compile and execute an isolated Kotlin/Java probe inside the running app."""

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
    imports: list[str] = []
    thread = None
    allow_write = None
    depth = None
    timeout_ms = None

    i = 0
    while i < len(args):
        token = args[i]
        flag, inline_val = _split_flag(token)

        if flag == "--code":
            code = inline_val if inline_val is not None else _require_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "--file":
            code_file = inline_val if inline_val is not None else _require_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag == "-":
            read_stdin = True
            i += 1
        elif flag == "--lang":
            lang = inline_val if inline_val is not None else _require_value(args, i)
            i += 1 if inline_val is not None else 2
        elif flag in ("--import", "--imports"):
            val = inline_val if inline_val is not None else _require_value(args, i)
            for item in val.split(","):
                stripped = item.strip()
                if stripped:
                    imports.append(stripped)
            i += 1 if inline_val is not None else 2
        elif flag == "--thread":
            thread = inline_val if inline_val is not None else _require_value(args, i)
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
            raw = inline_val if inline_val is not None else _require_value(args, i)
            depth = _parse_int(raw, flag)
            i += 1 if inline_val is not None else 2
        elif flag in ("--timeout-ms", "--timeoutMs"):
            raw = inline_val if inline_val is not None else _require_value(args, i)
            timeout_ms = _parse_int(raw, flag)
            i += 1 if inline_val is not None else 2
        elif flag.startswith("--"):
            print(f"Unknown option: {flag}", file=sys.stderr)
            sys.exit(1)
        else:
            if code is None and code_file is None and not read_stdin:
                code = token
                i += 1
            else:
                print(f"Unexpected positional argument: {token}", file=sys.stderr)
                sys.exit(1)

    source_count = int(code is not None) + int(code_file is not None) + int(read_stdin)
    if source_count > 1:
        print("exec accepts only one code source: --code, --file, or - (stdin)", file=sys.stderr)
        sys.exit(1)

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

    if code is None or not code.strip():
        print("exec requires non-empty code via --code <snippet>, --file <path>, or - (stdin)", file=sys.stderr)
        sys.exit(1)

    params: dict = {"code": code}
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
