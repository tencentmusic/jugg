#!/usr/bin/env python3
"""jugg — Jugg CLI main entry point (cross-platform Python version).

Dispatches to subcommand handlers that wrap Jugg MCP tools.
"""

import sys
import os

MIN_PYTHON = (3, 7)


def _ensure_python_version() -> None:
    if sys.version_info >= MIN_PYTHON:
        return
    current = ".".join(str(part) for part in sys.version_info[:3])
    required = ".".join(str(part) for part in MIN_PYTHON)
    print(
        f"jugg: Python {required}+ is required, current Python is {current}. "
        "Please upgrade python3 or adjust PATH so `python3` points to a supported interpreter.",
        file=sys.stderr,
    )
    sys.exit(2)


_ensure_python_version()

# Ensure the py/ subdirectory is on the path so jugglib and cmd can be imported
# Use realpath to resolve symlinks so the py/ directory is found correctly
# when this script is invoked via the wrapper symlink (e.g. ~/.local/bin/jugg -> ~/.jugg/bin/jugg)
SCRIPT_DIR = os.path.dirname(os.path.realpath(__file__))
sys.path.insert(0, os.path.join(SCRIPT_DIR, "py"))

from help_registry import COMMAND_HELP, format_command_help

USAGE_HEAD = """\
Usage: jugg [global-options] <subcommand> [options]
       jugg help <subcommand>"""

GLOBAL_OPTIONS_HELP = """\
Global options:
  --project-dir PATH   Use this projectDir instead of resolving it from the current directory
  --serial SERIAL      Target one online adb device for device-related commands
  --if-compiling MODE  For compile/deploy/gradle-build/instrument: wait (default) until the
                       current compile finishes, or interrupt it and start immediately
  --runtime TYPE       Explicitly use the IDEA or standalone Runtime
  --console=MODE       Output mode: rich (spinner, default for shell wrapper),
                       plain (no spinner, default for python3), or json (structured output)"""

_IF_COMPILING_VALUES = ("wait", "interrupt")

_CONSOLE_VALUES = ("plain", "rich", "json")

_RUNTIME_VALUES = ("idea", "standalone")

# Lazy-import map: subcommand -> (module_name, function_name)
COMMANDS = {
    "deploy":          ("cmd_deploy",          "cmd_deploy"),
    "compile":         ("cmd_compile",         "cmd_compile"),
    "status":          ("cmd_status",          "cmd_status"),
    "cache":           ("cmd_cache",           "cmd_cache"),
    "export-apk":      ("cmd_export_apk",      "cmd_export_apk"),
    "restart":         ("cmd_restart",         "cmd_restart"),
    "gradle-build":    ("cmd_gradle_build",    "cmd_gradle_build"),
    "clean-reinstall": ("cmd_clean_reinstall", "cmd_clean_reinstall"),
    "instrument":      ("cmd_instrument",      "cmd_instrument"),
    "layout-dump":     ("cmd_layout_dump",     "cmd_layout_dump"),
    "view-locate":     ("cmd_view_locate",     "cmd_view_locate"),
    "view-inspect":    ("cmd_view_inspect",    "cmd_view_inspect"),
    "tap":             ("cmd_tap",             "cmd_tap"),
    "devices":         ("cmd_devices",         "cmd_devices"),
    "wait-logs":       ("cmd_wait_logs",       "cmd_wait_logs"),
    "activity-stack":  ("cmd_activity_stack",  "cmd_activity_stack"),
    "settings":        ("cmd_settings",        "cmd_settings"),
    "run-config":      ("cmd_run_config",      "cmd_run_config"),
    "install-skills":  ("cmd_install_skills",  "cmd_install_skills"),
    "version":         ("cmd_version",         "cmd_version"),
    "stop":            ("cmd_stop",            "cmd_stop"),
    "report":          ("cmd_report",          "cmd_report"),
    "remote-command":  ("cmd_remote_command",  "cmd_remote_command"),
}

# Top-level help groups ordered by everyday usage frequency.
COMMAND_GROUPS = (
    (
        "Build & Deploy",
        (
            "deploy",
            "compile",
            "status",
            "cache",
            "export-apk",
            "restart",
            "gradle-build",
            "clean-reinstall",
            "instrument",
        ),
    ),
    (
        "UI Inspection & Interaction",
        (
            "layout-dump",
            "view-locate",
            "view-inspect",
            "tap",
        ),
    ),
    (
        "Device & Runtime",
        (
            "devices",
            "wait-logs",
            "activity-stack",
        ),
    ),
    (
        "Setup & Utilities",
        (
            "settings",
            "run-config",
            "install-skills",
            "version",
            "stop",
            "report",
            "remote-command",
        ),
    ),
)


def top_usage() -> str:
    lines = [USAGE_HEAD, ""]
    for group_title, names in COMMAND_GROUPS:
        lines.append(f"{group_title}:")
        for name in names:
            lines.append(f"  {name:<18} {COMMAND_HELP[name].summary}")
        lines.append("")
    lines.extend([
        GLOBAL_OPTIONS_HELP,
        "",
        "Run 'jugg help <subcommand>' or 'jugg <subcommand> --help' for subcommand options.",
        "",
    ])
    return "\n".join(lines)


def main() -> None:
    args = sys.argv[1:]

    import jugglib
    # Extract global flags before subcommand dispatch.
    console = "plain"
    project_dir = ""
    device_serial = ""
    runtime_type = ""
    if_compiling = "wait"
    config_path = ""
    has_project_only_flag = False
    remaining = []
    i = 0
    while i < len(args):
        a = args[i]
        # Normalize camelCase global flags to kebab-case so both forms are accepted.
        if a.startswith("--projectDir"):
            a = a.replace("--projectDir", "--project-dir", 1)
        if a.startswith("--ifCompiling"):
            a = a.replace("--ifCompiling", "--if-compiling", 1)
        if a.startswith("--console="):
            val = a[len("--console="):]
            if val not in _CONSOLE_VALUES:
                print(f"jugg: invalid --console value '{val}' (choose: plain, rich, json)",
                      file=sys.stderr)
                sys.exit(1)
            console = val
        elif a == "--config":
            if i + 1 >= len(args):
                print("jugg: --config requires a path", file=sys.stderr)
                sys.exit(1)
            config_path = args[i + 1].strip()
            if not config_path:
                print("jugg: --config requires a path", file=sys.stderr)
                sys.exit(1)
            i += 1
        elif a.startswith("--config="):
            config_path = a[len("--config="):].strip()
            if not config_path:
                print("jugg: --config requires a path", file=sys.stderr)
                sys.exit(1)
        elif a == "--project-dir":
            if i + 1 >= len(args):
                print("jugg: --project-dir requires a path", file=sys.stderr)
                sys.exit(1)
            project_dir = args[i + 1]
            i += 1
        elif a.startswith("--project-dir="):
            project_dir = a[len("--project-dir="):]
            if not project_dir:
                print("jugg: --project-dir requires a path", file=sys.stderr)
                sys.exit(1)
        elif a == "--serial":
            has_project_only_flag = True
            if i + 1 >= len(args):
                print("jugg: --serial requires an adb device serial", file=sys.stderr)
                sys.exit(1)
            device_serial = args[i + 1].strip()
            if not device_serial:
                print("jugg: --serial requires an adb device serial", file=sys.stderr)
                sys.exit(1)
            i += 1
        elif a.startswith("--serial="):
            has_project_only_flag = True
            device_serial = a[len("--serial="):].strip()
            if not device_serial:
                print("jugg: --serial requires an adb device serial", file=sys.stderr)
                sys.exit(1)
        elif a == "--runtime":
            if i + 1 >= len(args):
                print("jugg: --runtime requires idea or standalone", file=sys.stderr)
                sys.exit(1)
            runtime_type = args[i + 1]
            i += 1
        elif a.startswith("--runtime="):
            runtime_type = a[len("--runtime="):]
            if not runtime_type:
                print("jugg: --runtime requires idea or standalone", file=sys.stderr)
                sys.exit(1)
        elif a == "--if-compiling":
            has_project_only_flag = True
            if i + 1 >= len(args):
                print("jugg: --if-compiling requires wait or interrupt", file=sys.stderr)
                sys.exit(1)
            if_compiling = args[i + 1]
            i += 1
        elif a.startswith("--if-compiling="):
            has_project_only_flag = True
            if_compiling = a[len("--if-compiling="):]
            if not if_compiling:
                print("jugg: --if-compiling requires wait or interrupt", file=sys.stderr)
                sys.exit(1)
        else:
            remaining.append(a)
        i += 1
    args = remaining

    if if_compiling not in _IF_COMPILING_VALUES:
        print(
            f"jugg: invalid --if-compiling value '{if_compiling}' (choose: wait, interrupt)",
            file=sys.stderr,
        )
        sys.exit(1)
    if runtime_type and runtime_type not in _RUNTIME_VALUES:
        print(
            f"jugg: invalid --runtime value '{runtime_type}' (choose: idea, standalone)",
            file=sys.stderr,
        )
        sys.exit(1)

    jugglib.spinner_enabled = (console == "rich")
    jugglib.json_mode = (console == "json")
    jugglib.set_project_dir_override(project_dir)
    jugglib.set_device_serial_override(device_serial)
    jugglib.set_runtime_type_override(runtime_type)
    jugglib.if_compiling = if_compiling

    if not args or args[0] in ("--help", "-h"):
        print(top_usage(), file=sys.stderr, end="")
        sys.exit(0)

    if args[0] == "help":
        if len(args) == 1:
            print(top_usage(), file=sys.stderr, end="")
            sys.exit(0)
        if len(args) > 2:
            print("jugg: help accepts at most one subcommand", file=sys.stderr)
            sys.exit(1)
        help_item = COMMAND_HELP.get(args[1])
        if help_item is None:
            print(f"jugg: unknown subcommand '{args[1]}'", file=sys.stderr)
            print("Run 'jugg help' for a list of available subcommands.", file=sys.stderr)
            sys.exit(1)
        print(format_command_help(help_item), file=sys.stderr, end="")
        sys.exit(0)

    subcmd = args[0]
    args = args[1:]

    if subcmd not in COMMANDS:
        print(f"jugg: unknown subcommand '{subcmd}'", file=sys.stderr)
        print("Run 'jugg' for a list of available subcommands.", file=sys.stderr)
        sys.exit(1)

    if "--help" in args or "-h" in args:
        print(format_command_help(COMMAND_HELP[subcmd]), file=sys.stderr, end="")
        sys.exit(0)

    if subcmd in ("settings", "run-config", "install-skills", "cache", "export-apk") and has_project_only_flag:
        print(f"jugg: {subcmd} does not accept --serial or --if-compiling", file=sys.stderr)
        sys.exit(2)

    jugglib.reset_config()
    effective_config_path = config_path or os.environ.get("JUGG_CONFIG", "").strip()
    if effective_config_path:
        try:
            loaded_config = jugglib.load_config(effective_config_path)
        except (OSError, ValueError) as exc:
            print(f"jugg: failed to load config '{effective_config_path}': {exc}", file=sys.stderr)
            sys.exit(1)
        if not runtime_type and loaded_config.runtime:
            jugglib.set_runtime_type_override(loaded_config.runtime)

    try:
        jugglib._port_range_bounds()
    except ValueError as exc:
        print(f"jugg: invalid JUGG_MCP_PORT_RANGE: {exc}", file=sys.stderr)
        sys.exit(1)

    module_name, func_name = COMMANDS[subcmd]

    # Import the subcommand module from the cmd/ package
    import importlib
    mod = importlib.import_module(f"cmd.{module_name}")
    func = getattr(mod, func_name)
    func(args)


if __name__ == "__main__":
    main()
