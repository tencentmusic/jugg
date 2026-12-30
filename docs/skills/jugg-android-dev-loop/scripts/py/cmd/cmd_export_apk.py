"""cmd_export_apk — export compiled incremental results into installable re-signed APK file(s)."""

from __future__ import annotations

import json
import os
import sys
from typing import Dict, List, Optional, Tuple

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib

_EXPORT_TIMEOUT_SECONDS = 300
_OUTPUT_DIR_FLAGS = ("--output-dir", "--outputDir")


def _usage_error(message: str = "") -> None:
    if message:
        print(f"jugg export-apk: {message}", file=sys.stderr)
    print(
        "Usage: jugg export-apk [--output-dir <path>]",
        file=sys.stderr,
    )
    sys.exit(2)


def _split_opt(arg: str) -> Tuple[str, Optional[str]]:
    if arg.startswith("--") and "=" in arg:
        idx = arg.index("=")
        return arg[:idx], arg[idx + 1:]
    return arg, None


def build_params(args: List[str]) -> Dict[str, str]:
    output_dir = ""
    i = 0
    while i < len(args):
        flag, inline_val = _split_opt(args[i])
        if flag in _OUTPUT_DIR_FLAGS:
            if output_dir:
                _usage_error("--output-dir may only be specified once")
            if inline_val is not None:
                val = inline_val
                i += 1
            else:
                if i + 1 >= len(args):
                    _usage_error(f"{flag} requires a value")
                val = args[i + 1]
                i += 2
            if not val.strip():
                _usage_error(f"{flag} requires a value")
            output_dir = os.path.abspath(os.path.expanduser(val))
        else:
            _usage_error(f"unexpected argument: {args[i]}")

    params: Dict[str, str] = {}
    if output_dir:
        params["outputDir"] = output_dir
    return params


def cmd_export_apk(args: List[str]) -> None:
    params = build_params(args)
    project_dir = jugglib.resolve_project_dir()
    port = jugglib.resolve_port()

    mcp_params = dict(params)
    mcp_params["projectDir"] = project_dir

    try:
        response = jugglib.raw_call(port, "export-apk", mcp_params, timeout=_EXPORT_TIMEOUT_SECONDS)
    except Exception as exc:
        if jugglib.json_mode:
            print(json.dumps({
                "status": "ERROR",
                "errorCode": "INTERNAL_ERROR",
                "message": f"export-apk transport failed: {exc}",
            }, ensure_ascii=False))
        else:
            print(f"jugg export-apk: transport failed: {exc}", file=sys.stderr)
        sys.exit(1)

    structured = jugglib.extract_structured(response)
    if jugglib.json_mode:
        print(json.dumps(structured, ensure_ascii=False))
    elif structured.get("status") == "OK":
        data = structured.get("data", {})
        print(structured.get("message", "export-apk succeeded."))
        out_dir = data.get("outputDir")
        if out_dir:
            print(f"outputDir: {out_dir}")
        for apk_path in data.get("apkFiles") or []:
            print(f"apk: {apk_path}")
    else:
        data = structured.get("data", {})
        reason = data.get("reason")
        prefix = f"[{reason}] " if reason else ""
        print(f"jugg export-apk failed: {prefix}{structured.get('message', 'Unknown error')}", file=sys.stderr)

    if structured.get("status") != "OK":
        sys.exit(1)
