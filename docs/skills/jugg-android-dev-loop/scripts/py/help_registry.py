"""Shared help text for the Jugg CLI."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class OptionHelp:
    """Describes one CLI option and its direct MCP parameter mapping."""

    flags: tuple[str, ...]
    description: str
    value: str = ""
    mcp_param: str = ""
    required: bool = False


@dataclass(frozen=True)
class CommandHelp:
    """Describes user-facing help for one Jugg CLI subcommand."""

    name: str
    summary: str
    usage: str
    options: tuple[OptionHelp, ...] = ()
    examples: tuple[str, ...] = ()


COMMAND_HELP: dict[str, CommandHelp] = {
    "settings": CommandHelp(
        "settings", "List, read, set, or reset global Jugg settings.",
        "jugg settings list|get <key>|set <key> <value>|reset <key>",
        (OptionHelp(("--confirm",), "Accept the shared IDE confirmation; required for guarded settings.", "true|false", "confirm"),),
        ("jugg settings list", "jugg settings set maxCompileSourceModules 30",
         "jugg settings set isEmbeddedToApk true --confirm true"),
    ),
    "run-config": CommandHelp(
        "run-config",
        "List, inspect, select, create, update, or delete project run configurations (including remote compile).",
        "jugg run-config [list]|get|fields|select <target>|create <name> [options]|set <key> <value>|set [options]|delete <target>",
        (
            OptionHelp(("--target",), "Target run configuration name or UUID (get/set; defaults to current).", "<name|uuid>", "target"),
            OptionHelp(("--from",), "Existing configuration name or UUID to clone from (create).", "<name|uuid>", "from"),
            OptionHelp(("--select",), "Select the newly created configuration as current (create).", "", "select"),
            OptionHelp(("--set",), "Set one field as key=value; repeatable (create/set).", "<key=value>", "config"),
            OptionHelp(("--unset",), "Reset one editable field to its default value; repeatable (set).", "<key>", "unset"),
            OptionHelp(("--json",), "JSON object of fields to merge into config (create/set).", "<json>", "config"),
            OptionHelp(("--file",), "Read config fields from a local JSON file or '-' stdin (create/set).", "<path|->", "config"),
            OptionHelp(("--reset-remote", "--resetRemote"), "Reset all remote compile fields to defaults (set).", "", "resetRemote"),
            OptionHelp(("--from-default-remote", "--fromDefaultRemote"), "Apply global defaultCompileSettings remote fields first (set).", "", "fromDefaultRemote"),
            OptionHelp(("--save-as-default", "--saveAsDefault"), "Save resulting remote fields to global defaultCompileSettings (create/set).", "", "saveAsDefault"),
            OptionHelp(("--ssh-key", "--sshKey"), "Set SSH private key path into remoteSshPassword (create/set).", "<path>", "config.remoteSshPassword"),
            OptionHelp(("--password-env", "--passwordEnv"), "Read SSH password from a local environment variable without putting plaintext in CLI args (create/set).", "<ENV_VAR>", "config.remoteSshPassword"),
            OptionHelp(("--password-stdin", "--passwordStdin"), "Read one-line SSH password from stdin (create/set).", "", "config.remoteSshPassword"),
            OptionHelp(("--password-prompt", "--passwordPrompt"), "Prompt interactively for SSH password on a TTY (create/set; fails in non-TTY).", "", "config.remoteSshPassword"),
        ),
        (
            "jugg run-config",
            "jugg run-config get",
            "jugg run-config fields",
            "jugg run-config set isRemoteCompile false",
            "jugg run-config set --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev --password-env JUGG_REMOTE_PWD",
            "jugg run-config create \"app remote\" --from \"app debug\" --select --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev",
            "jugg run-config select \"app debug\"",
            "jugg run-config delete \"app remote\"",
        ),
    ),
    "version": CommandHelp(
        "version",
        "Show CLI version and plugin version from all initialized projects.",
        "jugg version",
    ),
    "install-skills": CommandHelp(
        "install-skills",
        "Install Jugg skill and agent hooks for detected or selected AI coding clients.",
        "jugg install-skills [--agents auto|all|<list>] [--hooks|--no-hooks] [--disable-hook-block] [--dry-run] [--list]",
        (
            OptionHelp(
                ("--agents", "--agent"),
                "Target AI clients: comma-separated list of claude, codex, gemini, codebuddy, cursor, agents (universal ~/.agents, skills only; alias .agents), or auto (default) / all.",
                "<list>",
            ),
            OptionHelp(
                ("--hooks", "--no-hooks"),
                "Install and configure agent hooks alongside the skill (default: --hooks).",
            ),
            OptionHelp(
                ("--disable-hook-block",),
                "Create ~/.jugg/skills/hooks/DISABLE_BLOCK to suppress hook stop/Gradle blocking.",
            ),
            OptionHelp(
                ("--dry-run",),
                "Preview target skill directories and hook files without writing changes.",
            ),
            OptionHelp(
                ("--list",),
                "List supported AI clients and their local detection/installation status.",
            ),
        ),
        (
            "jugg install-skills",
            "jugg install-skills --list",
            "jugg install-skills --agents claude,codex --no-hooks",
            "jugg install-skills --agents all --dry-run",
        ),
    ),
    "stop": CommandHelp(
        "stop",
        "Stop all standalone Runtimes and hosted projects.",
        "jugg stop",
    ),
    "report": CommandHelp(
        "report",
        "Prepare diagnostics, show the exact archive contents, and upload only after confirmation.",
        "jugg report",
    ),
    "compile": CommandHelp(
        "compile",
        "Compile modified sources without deploying.",
        "jugg [--if-compiling wait|interrupt] compile",
        (
            OptionHelp(
                ("--if-compiling", "--ifCompiling"),
                "When another compile is running: wait (default) or interrupt. CLI-only global flag.",
                "wait|interrupt",
            ),
        ),
        ("jugg compile",),
    ),
    "deploy": CommandHelp(
        "deploy",
        "Compile and deploy to device, then wait for completion.",
        "jugg [--if-compiling wait|interrupt] deploy [--always-restart-app <true|false>]",
        (
            OptionHelp(
                ("--if-compiling", "--ifCompiling"),
                "When another compile is running: wait (default) or interrupt. CLI-only global flag.",
                "wait|interrupt",
            ),
            OptionHelp(
                ("--always-restart-app", "--alwaysRestartApp"),
                "Restart the app after deploy; pass false to allow hot reload.",
                "<true|false>",
                "alwaysRestartApp",
            ),
        ),
        ("jugg deploy --always-restart-app false",),
    ),
    "gradle-build": CommandHelp(
        "gradle-build",
        "Force a Gradle build and wait for completion.",
        "jugg [--if-compiling wait|interrupt] gradle-build",
        (
            OptionHelp(
                ("--if-compiling", "--ifCompiling"),
                "When another compile is running: wait (default) or interrupt. CLI-only global flag.",
                "wait|interrupt",
            ),
        ),
    ),
    "clean-reinstall": CommandHelp(
        "clean-reinstall",
        "Clear app data and reinstall APK.",
        "jugg clean-reinstall",
    ),
    "restart": CommandHelp(
        "restart",
        "Restart the app.",
        "jugg restart",
    ),
    "instrument": CommandHelp(
        "instrument",
        "Run androidTest from a source file anchor.",
        "jugg [--if-compiling wait|interrupt] instrument --source-path <path> [--class <fqcn>] [--method <name>] "
        "[--runner <fqcn>] [--extras <k=v;k2=v2>]",
        (
            OptionHelp(
                ("--if-compiling", "--ifCompiling"),
                "When another compile is running: wait (default) or interrupt. CLI-only global flag.",
                "wait|interrupt",
            ),
            OptionHelp(
                ("--source-path", "--sourcePath"),
                "androidTest source file path.",
                "<path>",
                "sourcePath",
                True,
            ),
            OptionHelp(
                ("--class",),
                "Test class name when it cannot be inferred uniquely.",
                "<fqcn>",
                "class",
            ),
            OptionHelp(("--method",), "Test method name.", "<name>", "method"),
            OptionHelp(("--runner",), "Instrumentation runner override.", "<fqcn>", "runner"),
            OptionHelp(("--extras",), "Semicolon-separated instrumentation extras.", "<k=v;k2=v2>", "extras"),
        ),
        (
            "jugg instrument --source-path app/src/androidTest/java/com/example/FooTest.kt",
            "jugg instrument --source-path app/src/androidTest/java/com/example/FooTest.kt --method testLogin",
        ),
    ),
    "status": CommandHelp(
        "status",
        "Show current deploy state and uncompiled file summary.",
        "jugg status [--refresh-changes <true|false>] [--full-info <true|false>]",
        (
            OptionHelp(
                ("--refresh-changes", "--refreshChanges"),
                "Refresh git-tracked changed files before reading status. Default is true.",
                "<true|false>",
                "refreshChanges",
            ),
            OptionHelp(
                ("--full-info", "--fullInfo"),
                "Return full status information, including all pending file paths. Default is false.",
                "<true|false>",
                "fullInfo",
            ),
        ),
    ),
    "layout-dump": CommandHelp(
        "layout-dump",
        "Export node-separated JSON; files up to 16 KiB also return data.layout inline.",
        "jugg layout-dump [--mode <interaction|ui>] [--root-layout <id>] [--include-gone] [--all-windows]",
        (
            OptionHelp(
                ("--mode",),
                "interaction (default) prunes nodes for browsing; ui preserves captured hierarchy for UI validation.",
                "<interaction|ui>",
                "mode",
            ),
            OptionHelp(
                ("--root-layout", "--rootLayout"),
                "Only dump the subtree under this node.",
                "<id>",
                "rootLayout",
            ),
            OptionHelp(("--include-gone", "--includeGone"), "Include GONE nodes.", mcp_param="includeGone"),
            OptionHelp(("--all-windows", "--allWindows"), "Dump all windows.", mcp_param="allWindows"),
        ),
    ),
    "view-locate": CommandHelp(
        "view-locate",
        "Find live UI element positions, bounds, and source locations.",
        "jugg view-locate (--text <text> | --resource-id <id> | --content-desc <desc> | "
        "--class-name <class>) [--visible-only <true|false>] [--max-results <1..100>]",
        (
            OptionHelp(("--text",), "Exact visible-text selector.", "<text>", "target.text"),
            OptionHelp(("--resource-id", "--resourceId"), "Exact full or short resource ID.", "<id>", "target.resourceId"),
            OptionHelp(
                ("--content-desc", "--contentDesc"),
                "Exact content-description selector.",
                "<desc>",
                "target.contentDesc",
            ),
            OptionHelp(
                ("--class-name", "--className"),
                "Exact full or simple class name.",
                "<class>",
                "target.className",
            ),
            OptionHelp(
                ("--visible-only", "--visibleOnly"),
                "Only return visible nodes (default: true).",
                "<true|false>",
                "visibleOnly",
            ),
            OptionHelp(
                ("--max-results", "--maxResults"),
                "Maximum returned matches (default: 10).",
                "<1..100>",
                "maxResults",
            ),
        ),
    ),
    "view-inspect": CommandHelp(
        "view-inspect",
        "Evaluate read-only View expressions (getters, Kotlin properties, or public fields).",
        "jugg view-inspect (--text <text> | --resource-id <id> | --content-desc <desc>) "
        "[--class-name <class>] <expr1> [<expr2> ...]",
        (
            OptionHelp(("--text",), "Match by visible text.", "<text>", "target.text"),
            OptionHelp(("--resource-id", "--resourceId"), "Match by resource id.", "<id>", "target.resourceId"),
            OptionHelp(
                ("--content-desc", "--contentDesc"),
                "Match by content description.",
                "<desc>",
                "target.contentDesc",
            ),
            OptionHelp(("--class-name", "--className"), "Additional class-name filter.", "<class>", "target.className"),
        ),
    ),
    "tap": CommandHelp(
        "tap",
        "Perform tap, long-press, or swipe on device.",
        "jugg tap [--action tap|long-press|swipe] "
        "(--x <n> --y <n> --unit dp|px | --x-percent <n> --y-percent <n> | --text <text> | "
        "--resource-id <id> | --content-desc <desc>) [--duration <ms>]",
        (
            OptionHelp(("--action",), "Gesture action; default is tap.", "<action>", "action"),
            OptionHelp(("--unit",), "Required for absolute coordinates. Use layout-dump units.bounds.", "dp|px", "unit"),
            OptionHelp(("--x",), "Start x coordinate.", "<n>", "x"),
            OptionHelp(("--y",), "Start y coordinate.", "<n>", "y"),
            OptionHelp(("--end-x", "--endX"), "Swipe end x coordinate.", "<n>", "endX"),
            OptionHelp(("--end-y", "--endY"), "Swipe end y coordinate.", "<n>", "endY"),
            OptionHelp(("--x-percent", "--xPercent"), "Start x percent.", "<n>", "xPercent"),
            OptionHelp(("--y-percent", "--yPercent"), "Start y percent.", "<n>", "yPercent"),
            OptionHelp(("--end-x-percent", "--endXPercent"), "Swipe end x percent.", "<n>", "endXPercent"),
            OptionHelp(("--end-y-percent", "--endYPercent"), "Swipe end y percent.", "<n>", "endYPercent"),
            OptionHelp(("--text",), "Match target element by text.", "<text>", "text"),
            OptionHelp(("--resource-id", "--resourceId"), "Match target element by resource id.", "<id>", "resourceId"),
            OptionHelp(
                ("--content-desc", "--contentDesc"),
                "Match target element by content description.",
                "<desc>",
                "contentDesc",
            ),
            OptionHelp(("--class-name", "--className"), "Additional element class-name filter.", "<class>", "className"),
            OptionHelp(("--duration",), "Gesture duration in milliseconds.", "<ms>", "duration"),
        ),
    ),
    "devices": CommandHelp(
        "devices",
        "List connected devices.",
        "jugg devices",
    ),
    "activity-stack": CommandHelp(
        "activity-stack",
        "Show current Activity stack.",
        "jugg activity-stack",
    ),
    "remote-command": CommandHelp(
        "remote-command",
        "Run one non-interactive shell command in the configured remote project directory (requires explicit user authorization).",
        "jugg remote-command --command <cmd> --reason <reason> [--confirm true|false] [--timeout-seconds <5..600>]",
        (
            OptionHelp(
                ("--command", "--cmd"),
                "Non-interactive shell command to run in the configured remote project directory.",
                "<cmd>",
                "command",
                True,
            ),
            OptionHelp(
                ("--reason",),
                "Why this remote command is needed for troubleshooting.",
                "<reason>",
                "reason",
                True,
            ),
            OptionHelp(
                ("--confirm",),
                "Explicit confirmation that the user authorized execution. Never pass --confirm true automatically without prior user approval.",
                "true|false",
                "confirm",
            ),
            OptionHelp(
                ("--timeout-seconds", "--timeoutSeconds"),
                "Maximum execution time in seconds (5..600, default 120).",
                "<seconds>",
                "timeoutSeconds",
            ),
        ),
        (
            "jugg remote-command --command 'ls -la build/outputs' --reason 'Inspect remote build outputs'",
            "jugg remote-command --command 'ls -la build/outputs' --reason 'Inspect remote build outputs' --confirm true",
        ),
    ),
    "cache": CommandHelp(
        "cache",
        "Copy compilation cache from another worktree, or save, restore, list, and drop bounded cache snapshots.",
        "jugg cache copy --from <source-dir> | save [--name <name>] | restore [--name <name> | --id <id>] | list [--all] | drop <id>",
        (
            OptionHelp(
                ("--from", "--source-project-dir", "--sourceProjectDir"),
                "Source Gradle project root to copy the compilation cache from (required for copy).",
                "<path>",
                "sourceProjectDir",
            ),
            OptionHelp(
                ("--name",),
                "Named snapshot slot for save/restore. All snapshots (named or default) are evicted by LRU when quotas are exceeded.",
                "<name>",
                "name",
            ),
            OptionHelp(
                ("--id",),
                "Immutable snapshot ID reported by list for exact restore (restore only; mutually exclusive with --name).",
                "<id>",
                "id",
            ),
            OptionHelp(
                ("--all",),
                "List snapshots across all projects in the active global root, including removed directories (list only).",
                "",
                "all",
            ),
        ),
        (
            "jugg cache copy --from /projects/app-main",
            "jugg cache save",
            "jugg cache save --name before-rebase",
            "jugg cache restore",
            "jugg cache restore --name before-rebase",
            "jugg cache restore --id snap_20261217120000_a1b2c3d4",
            "jugg cache list",
            "jugg cache list --all",
            "jugg cache drop snap_20261217120000_a1b2c3d4",
        ),
    ),
    "wait-logs": CommandHelp(
        "wait-logs",
        "Block until app log marker, crash, or timeout.",
        "jugg wait-logs --marker <regex> [--tags <tag1,tag2>] [--timeout-ms <ms>]",
        (
            OptionHelp(("--marker",), "Java Pattern regex marker to wait for.", "<regex>", "marker", True),
            OptionHelp(("--tags",), "Comma-separated log tag allowlist.", "<tag1,tag2>", "tags"),
            OptionHelp(("--timeout-ms", "--timeoutMs"), "Hard timeout in milliseconds.", "<ms>", "timeoutMs"),
        ),
    ),
    "exec": CommandHelp(
        "exec",
        "Execute an isolated Kotlin/Java probe immediately or install/poll/list/clear JVMTI breakpoint probes.",
        "jugg exec (--code <snippet> | --file <path> | -) [options] | "
        "jugg exec --at <target> [--vars <a,b> | --code <snippet>] [--max-hits <1..200>] [--depth <1..5>] | "
        "jugg exec --poll <probeId> | --list | --clear [probeId]",
        (
            OptionHelp(("--code",), "Kotlin or Java snippet body with pre-bound `ctx: ProbeContext`.", "<snippet>", "code"),
            OptionHelp(("--file",), "Read snippet body from a file (or `-` for stdin).", "<path>", "code"),
            OptionHelp(("--lang",), "Snippet language: kotlin (default) or java.", "kotlin|java", "lang"),
            OptionHelp(("--import", "--imports"), "Extra import declaration(s), repeatable or comma-separated.", "<fqcn>", "imports"),
            OptionHelp(("--thread",), "Execution thread for immediate mode only: main (default) or background.", "main|background", "thread"),
            OptionHelp(("--allow-write", "--allowWrite"), "Opt in to state mutation (enables ctx.setField and marks processMutated=true; requires --code).", "true|false", "allowWrite"),
            OptionHelp(("--depth",), "Max serialization depth (1..5, default 2).", "<1..5>", "depth"),
            OptionHelp(("--timeout-ms", "--timeoutMs"), "App-side timeout in ms for immediate mode only (100..10000, default 5000).", "<ms>", "timeoutMs"),
            OptionHelp(("--at",), "Install JVMTI breakpoint probe at Class#method[(desc)] or File.kt:line (ARM only).", "<target>", "at"),
            OptionHelp(("--vars",), "Comma-separated/repeatable variable names to capture in breakpoint snapshot mode (without --code).", "<a,b>", "vars"),
            OptionHelp(("--max-hits", "--maxHits"), "Max hits before auto-disabling breakpoint probe (1..200, default 20).", "<1..200>", "maxHits"),
            OptionHelp(("--poll",), "Idempotently poll captured hits for a registered probeId (keeps hits until --clear).", "<probeId>", "poll"),
            OptionHelp(("--list",), "List all registered breakpoint probes.", "", "list"),
            OptionHelp(("--clear",), "Clear one probeId or all probes (default: all).", "[probeId]", "clear"),
        ),
        (
            "jugg exec --code 'ctx.topActivity?.javaClass?.name'",
            "jugg exec --at 'com.example.PayViewModel#submit' --vars 'amount,currency'",
            "jugg exec --at 'MainActivity.kt:42' --code 'mapOf(\"self\" to ctx.self, \"id\" to ctx.local(\"id\"))'",
            "jugg exec --poll p_12345_a1b2c3_1",
            "jugg exec --list",
            "jugg exec --clear all",
        ),
    ),
}

DEVICE_TARGET_COMMANDS = {
    "deploy",
    "gradle-build",
    "clean-reinstall",
    "restart",
    "instrument",
    "status",
    "devices",
    "layout-dump",
    "view-locate",
    "view-inspect",
    "tap",
    "activity-stack",
    "wait-logs",
    "exec",
}


def format_command_help(command: CommandHelp) -> str:
    lines = [
        f"{command.name}: {command.summary}",
        "",
        f"Usage: {command.usage}",
    ]
    if command.name in DEVICE_TARGET_COMMANDS:
        lines.extend([
            "",
            "Global device option:",
            "  --serial <adbSerial>                       Target one online adb device for this command.",
        ])
    if command.options:
        lines.extend(["", "Options:"])
        for option in command.options:
            required = " (required)" if option.required else ""
            value = f" {option.value}" if option.value else ""
            flags = ", ".join(f"{flag}{value}" for flag in option.flags)
            mapping = f" MCP: {option.mcp_param}." if option.mcp_param else ""
            lines.append(f"  {flags:<42} {option.description}{required}{mapping}")
    if command.examples:
        lines.extend(["", "Examples:"])
        lines.extend(f"  {example}" for example in command.examples)
    return "\n".join(lines) + "\n"
