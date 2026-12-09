"""cmd_remote_command — run one non-interactive command in the configured remote project directory."""

from __future__ import annotations

import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib


def build_params(args: list[str]) -> dict:
    """Parse remote-command flags."""
    params: dict = {}
    i = 0
    while i < len(args):
        arg = args[i]
        if arg in ("--command", "--cmd"):
            if i + 1 >= len(args):
                print(f"{arg} requires a value", file=sys.stderr)
                sys.exit(1)
            params["command"] = args[i + 1]
            i += 2
        elif arg == "--reason":
            if i + 1 >= len(args):
                print("--reason requires a value", file=sys.stderr)
                sys.exit(1)
            params["reason"] = args[i + 1]
            i += 2
        elif arg == "--confirm":
            if i + 1 >= len(args):
                print("--confirm requires true or false", file=sys.stderr)
                sys.exit(1)
            val = args[i + 1].lower()
            if val not in ("true", "false"):
                print("--confirm must be true or false", file=sys.stderr)
                sys.exit(1)
            params["confirm"] = val == "true"
            i += 2
        elif arg == "--timeoutSeconds":
            if i + 1 >= len(args):
                print("--timeout-seconds requires an integer value", file=sys.stderr)
                sys.exit(1)
            try:
                params["timeoutSeconds"] = int(args[i + 1])
            except ValueError:
                print("--timeout-seconds must be an integer", file=sys.stderr)
                sys.exit(1)
            i += 2
        else:
            print(f"Unknown option: {arg}", file=sys.stderr)
            sys.exit(1)

    if not params.get("command") or not str(params["command"]).strip():
        print("remote-command requires --command <cmd>", file=sys.stderr)
        sys.exit(1)
    if not params.get("reason") or not str(params["reason"]).strip():
        print("remote-command requires --reason <reason>", file=sys.stderr)
        sys.exit(1)

    return params


def cmd_remote_command(args: list[str]) -> None:
    remaining = jugglib.normalize_args(args)
    extra = build_params(remaining)
    project_dir = jugglib.resolve_project_dir()
    port = jugglib.resolve_port()
    params = {"projectDir": project_dir}
    params.update(extra)

    http_timeout = int(params.get("timeoutSeconds", 120)) + 60
    response = jugglib.raw_call(port, "remote-command", params, timeout=http_timeout)
    structured = jugglib.extract_structured(response)

    if jugglib.json_mode:
        print(json.dumps(structured, ensure_ascii=False))
        if structured.get("status") != "OK":
            sys.exit(1)
        return

    status = structured.get("status", "")
    data = structured.get("data", {})
    if not isinstance(data, dict):
        data = {}

    if status != "OK":
        confirmation = data.get("confirmation")
        if structured.get("errorCode") == "CONFIRMATION_REQUIRED" or isinstance(confirmation, dict):
            title = (
                confirmation.get("title", "Confirm remote command execution")
                if isinstance(confirmation, dict)
                else "Confirm remote command execution"
            )
            lines = [title]
            if data.get("target"):
                lines.append(f"target: {data['target']}")
            if data.get("remoteProjectPath"):
                lines.append(f"remoteProjectPath: {data['remoteProjectPath']}")
            if data.get("command"):
                lines.append(f"command: {data['command']}")
            if data.get("reason"):
                lines.append(f"reason: {data['reason']}")
            lines.append("Ask the user for explicit approval before re-running with --confirm true.")
            print("\n".join(lines), file=sys.stderr)
            sys.exit(1)

        msg = structured.get("message", "Remote command failed.")
        lines = ["status: ERROR", f"message: {msg}"]
        for key in ("exitCode", "timedOut", "target", "remoteProjectPath", "detailLength", "detailTruncated"):
            if key in data and data[key] is not None:
                lines.append(f"{key}: {data[key]}")
        if data.get("detail"):
            lines.append(f"detail:\n{data['detail']}")
        for art in structured.get("artifacts", []):
            if isinstance(art, dict) and art.get("path"):
                lines.append(f"artifact ({art.get('type', 'file')}): {art['path']}")
        print("\n".join(lines), file=sys.stderr)
        sys.exit(1)

    jugglib.print_kv(structured)
