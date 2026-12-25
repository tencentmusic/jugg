"""cmd_install_skills — install Jugg skills and hooks for supported AI agents."""

from __future__ import annotations

import json
import os
import subprocess
import sys
from typing import Any, Optional

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib

_JSON_PREFIX = "JUGG_INSTALL_SKILLS_JSON:"
_SUPPORTED_AGENTS = ("claude", "codex", "gemini", "codebuddy", "cursor", "agents")
_AGENT_ALIASES = {".agents": "agents"}


def _parse_args(args: list[str]) -> list[str]:
    launcher_args: list[str] = ["--install-skills"]
    selection_kind: Optional[str] = None
    explicit_agents: list[str] = []
    install_hooks = True
    disable_hook_block = False
    dry_run = False
    list_only = False
    user_home: Optional[str] = None

    def _add_agents(raw_value: str) -> None:
        nonlocal selection_kind
        if not raw_value.strip():
            _usage_error("--agents requires at least one agent name")
        for raw_token in raw_value.split(","):
            token = raw_token.strip().lower()
            token = _AGENT_ALIASES.get(token, token)
            if not token:
                _usage_error("empty agent name in --agents")
            if token in ("auto", "all"):
                if selection_kind is not None and selection_kind != token:
                    _usage_error(f"cannot combine '{token}' with other --agents values")
                selection_kind = token
            elif token in _SUPPORTED_AGENTS:
                if selection_kind in ("auto", "all"):
                    _usage_error(f"cannot combine '{selection_kind}' with explicit agent '{token}'")
                selection_kind = "explicit"
                if token not in explicit_agents:
                    explicit_agents.append(token)
            else:
                supported = ", ".join(_SUPPORTED_AGENTS)
                _usage_error(f"unknown agent '{raw_token}' (choose: {supported}, auto, all)")

    i = 0
    while i < len(args):
        arg = args[i]
        if arg in ("--agents", "--agent"):
            if i + 1 >= len(args):
                _usage_error(f"{arg} requires a value")
            _add_agents(args[i + 1])
            i += 1
        elif arg.startswith("--agents="):
            _add_agents(arg[len("--agents="):])
        elif arg.startswith("--agent="):
            _add_agents(arg[len("--agent="):])
        elif arg == "--hooks":
            install_hooks = True
        elif arg == "--no-hooks":
            install_hooks = False
        elif arg == "--disable-hook-block":
            disable_hook_block = True
        elif arg == "--dry-run":
            dry_run = True
        elif arg == "--list":
            list_only = True
        elif arg == "--user-home":
            if i + 1 >= len(args) or not args[i + 1].strip():
                _usage_error("--user-home requires a path")
            user_home = args[i + 1].strip()
            i += 1
        elif arg.startswith("--user-home="):
            val = arg[len("--user-home="):].strip()
            if not val:
                _usage_error("--user-home requires a path")
            user_home = val
        else:
            _usage_error(f"unknown option: {arg}")
        i += 1

    if selection_kind in ("auto", "all"):
        launcher_args.extend(["--agent", selection_kind])
    elif selection_kind == "explicit":
        for agent in explicit_agents:
            launcher_args.extend(["--agent", agent])

    if not install_hooks:
        launcher_args.append("--no-hooks")
    if disable_hook_block:
        launcher_args.append("--disable-hook-block")
    if dry_run:
        launcher_args.append("--dry-run")
    if list_only:
        launcher_args.append("--list")
    if user_home is not None:
        launcher_args.extend(["--user-home", user_home])

    return launcher_args


def _usage_error(message: str) -> None:
    print(f"jugg install-skills: {message}", file=sys.stderr)
    sys.exit(2)


def _extract_report(stdout: str) -> Optional[dict[str, Any]]:
    for line in reversed(stdout.splitlines()):
        stripped = line.strip()
        if stripped.startswith(_JSON_PREFIX):
            payload = stripped[len(_JSON_PREFIX):]
            try:
                data = json.loads(payload)
            except ValueError:
                return None
            if isinstance(data, dict):
                return data
    return None


def _render_human_output(report: dict[str, Any]) -> None:
    message = report.get("message") or ""
    if message:
        print(message)

    if report.get("listOnly"):
        clients = report.get("clients") or []
        if clients:
            print("")
            for item in clients:
                agent = item.get("agent", "unknown")
                detected = "detected" if item.get("detected") else "not detected"
                installed = "installed" if item.get("skillInstalled") else "not installed"
                print(f"  - {agent:<10} [{detected}, skill: {installed}]")
                for path in item.get("skillPaths") or []:
                    print(f"      skill: {path}")
                for hook_file in item.get("hookFiles") or []:
                    print(f"      hooks: {hook_file}")
        return

    results = report.get("results") or []
    if results:
        print("")
        for item in results:
            agent = item.get("agent", "unknown")
            skill_status = item.get("skillStatus", "unknown")
            hook_status = item.get("hookStatus", "skipped")
            print(f"  - {agent:<10} skill={skill_status}  hooks={hook_status}")
            for path in item.get("skillPaths") or []:
                print(f"      skill: {path}")
            for hook_file in item.get("hookFiles") or []:
                print(f"      hooks: {hook_file}")
            reasons = item.get("reasons") or []
            if reasons:
                print(f"      reasons: {', '.join(reasons)}")


def cmd_install_skills(args: list[str]) -> None:
    if jugglib.runtime_type_override == "idea":
        print("jugg install-skills is only available for the standalone Runtime.", file=sys.stderr)
        sys.exit(1)

    launcher_args = _parse_args(args)
    launcher = jugglib._standalone_launcher_path()
    if not launcher.is_file():
        err_msg = f"Jugg standalone launcher not found: {launcher}"
        if jugglib.json_mode:
            print(json.dumps({"status": "ERROR", "message": err_msg}))
        else:
            print(f"ERROR: {err_msg}", file=sys.stderr)
            print("       Install the standalone runtime or set JUGG_STANDALONE_LAUNCHER.", file=sys.stderr)
        sys.exit(1)

    command = jugglib._standalone_launcher_command(launcher, launcher_args)
    subprocess_env = jugglib._standalone_subprocess_env()
    run_kwargs: dict[str, Any] = {"capture_output": True, "text": True}
    if subprocess_env is not None:
        run_kwargs["env"] = subprocess_env
    result = subprocess.run(command, **run_kwargs)

    report = _extract_report(result.stdout or "")
    if report is None:
        err_msg = (
            (result.stderr or "").strip()
            or (result.stdout or "").strip()
            or "Failed to run Jugg standalone skill installer."
        )
        if jugglib.json_mode:
            print(json.dumps({"status": "ERROR", "message": err_msg}))
        else:
            print(f"ERROR: {err_msg}", file=sys.stderr)
        sys.exit(1)

    if jugglib.json_mode:
        print(json.dumps(report))
    else:
        _render_human_output(report)

    if result.returncode != 0 or report.get("status") != "OK":
        sys.exit(1)
