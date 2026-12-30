"""Structured CLI client wrapper for invoking Jugg against an IsolatedWorker."""

from __future__ import annotations

from dataclasses import dataclass
import json
from pathlib import Path
import subprocess
import sys
import time
from typing import Any, Optional, Sequence, Union

from .worker import IsolatedWorker

_UNSET: Any = object()

_GLOBAL_ONLY_SUBCOMMANDS = frozenset({
    "version",
    "settings",
    "stop",
})

_DEVICE_SUBCOMMANDS = frozenset({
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
})


def _bool_str(value: bool) -> str:
    return "true" if value else "false"


def _parse_json_stdout(stdout: str) -> Optional[dict[str, Any]]:
    text = stdout.strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


@dataclass
class CliResult:
    """Result of one ``jugg.py`` CLI invocation."""

    args: list[str]
    returncode: int
    stdout: str
    stderr: str
    json_data: Optional[dict[str, Any]]
    duration_s: float
    expect_json: bool = False

    @property
    def status(self) -> str:
        """Top-level MCP/CLI status string (e.g. 'OK' or 'ERROR'), or empty."""
        if not isinstance(self.json_data, dict):
            return ""
        top = self.json_data.get("status")
        if isinstance(top, str) and top:
            return top
        plugin = self.json_data.get("plugin")
        if isinstance(plugin, dict):
            plugin_status = plugin.get("status")
            if isinstance(plugin_status, str):
                return plugin_status
        return ""

    @property
    def data(self) -> dict[str, Any]:
        """Structured ``data`` payload dictionary, or empty dict if absent."""
        if not isinstance(self.json_data, dict):
            return {}
        top_data = self.json_data.get("data")
        if isinstance(top_data, dict):
            return top_data
        plugin = self.json_data.get("plugin")
        if isinstance(plugin, dict):
            plugin_data = plugin.get("data")
            if isinstance(plugin_data, dict):
                return plugin_data
        return {}

    @property
    def ok(self) -> bool:
        """Return True when exit code is 0 and structured JSON reports success."""
        if self.returncode != 0:
            return False
        if self.json_data is None:
            return not self.expect_json
        if self.status != "OK":
            return False
        data_status = self.data.get("status")
        if isinstance(data_status, str) and data_status in ("failed", "canceled", "unknown"):
            return False
        return True

    @property
    def error_code(self) -> str:
        """Return structured errorCode when present, else empty string."""
        if not isinstance(self.json_data, dict):
            return ""
        for container in (self.json_data, self.data, self.json_data.get("plugin")):
            if isinstance(container, dict):
                code = container.get("errorCode")
                if isinstance(code, str) and code:
                    return code
        return ""

    @property
    def message(self) -> str:
        """Return the most specific diagnostic/status message available."""
        if isinstance(self.json_data, dict):
            data_msg = self.data.get("message")
            if isinstance(data_msg, str) and data_msg:
                return data_msg
            top_msg = self.json_data.get("message")
            if isinstance(top_msg, str) and top_msg:
                return top_msg
            plugin = self.json_data.get("plugin")
            if isinstance(plugin, dict):
                plugin_msg = plugin.get("message")
                if isinstance(plugin_msg, str) and plugin_msg:
                    return plugin_msg
        return self.stderr.strip() or self.stdout.strip()

    @property
    def is_compile_success(self) -> Optional[bool]:
        """Return ``data.isCompileSuccess`` if present as a boolean, else None."""
        val = self.data.get("isCompileSuccess")
        return val if isinstance(val, bool) else None

    @property
    def is_deploy_success(self) -> Optional[bool]:
        """Return ``data.isDeploySuccess`` if present as a boolean, else None."""
        val = self.data.get("isDeploySuccess")
        return val if isinstance(val, bool) else None


class JuggClient:
    """High-level wrapper for running Jugg CLI subcommands against an IsolatedWorker."""

    def __init__(
        self,
        worker: IsolatedWorker,
        project_dir: Optional[Union[Path, str]] = None,
        default_serial: Optional[str] = None,
    ) -> None:
        self.worker = worker
        self.project_dir: Optional[Path] = Path(project_dir) if project_dir is not None else None
        self.default_serial: Optional[str] = default_serial

    def _build_command_and_env(
        self,
        subcommand: str,
        cmd_args: Sequence[str],
        *,
        console: Optional[str] = "json",
        project_dir: Any = _UNSET,
        serial: Any = _UNSET,
        runtime: Optional[str] = None,
        if_compiling: Optional[str] = None,
        env_overrides: Optional[dict[str, str]] = None,
        use_config_env: bool = False,
    ) -> tuple[list[str], dict[str, str]]:
        cmd: list[str] = [sys.executable, str(self.worker.ctx.cli_script)]

        merged_env_overrides: dict[str, str] = {}
        if use_config_env:
            merged_env_overrides["JUGG_CONFIG"] = str(self.worker.config_path)
        else:
            cmd.extend(["--config", str(self.worker.config_path)])

        if env_overrides:
            merged_env_overrides.update(env_overrides)
        env = self.worker.build_isolated_env(merged_env_overrides)

        if console is not None:
            cmd.append(f"--console={console}")

        if project_dir is _UNSET:
            effective_project_dir = (
                None if subcommand in _GLOBAL_ONLY_SUBCOMMANDS else self.project_dir
            )
        else:
            effective_project_dir = Path(project_dir) if project_dir is not None else None
        if effective_project_dir is not None:
            cmd.extend(["--project-dir", str(effective_project_dir)])

        if serial is _UNSET:
            effective_serial = (
                self.default_serial if subcommand in _DEVICE_SUBCOMMANDS else None
            )
        else:
            effective_serial = serial
        if effective_serial:
            cmd.extend(["--serial", str(effective_serial)])

        if runtime is not None:
            cmd.extend(["--runtime", runtime])
        if if_compiling is not None:
            cmd.extend(["--if-compiling", if_compiling])

        cmd.append(subcommand)
        cmd.extend(str(a) for a in cmd_args)
        return cmd, env

    def run(
        self,
        subcommand: str,
        *cmd_args: str,
        console: Optional[str] = "json",
        project_dir: Any = _UNSET,
        serial: Any = _UNSET,
        runtime: Optional[str] = None,
        if_compiling: Optional[str] = None,
        stdin_text: Optional[str] = None,
        timeout: int = 180,
        env_overrides: Optional[dict[str, str]] = None,
        cwd: Optional[Union[Path, str]] = None,
        use_config_env: bool = False,
    ) -> CliResult:
        """Execute a Jugg CLI subcommand synchronously and return a CliResult."""
        cmd, env = self._build_command_and_env(
            subcommand,
            cmd_args,
            console=console,
            project_dir=project_dir,
            serial=serial,
            runtime=runtime,
            if_compiling=if_compiling,
            env_overrides=env_overrides,
            use_config_env=use_config_env,
        )
        effective_cwd = str(cwd) if cwd is not None else None
        start = time.monotonic()
        completed = subprocess.run(
            cmd,
            input=stdin_text,
            capture_output=True,
            text=True,
            timeout=timeout,
            env=env,
            cwd=effective_cwd,
        )
        duration_s = time.monotonic() - start
        expect_json = console == "json"
        json_data = _parse_json_stdout(completed.stdout) if expect_json else None
        return CliResult(
            args=cmd,
            returncode=completed.returncode,
            stdout=completed.stdout,
            stderr=completed.stderr,
            json_data=json_data,
            duration_s=duration_s,
            expect_json=expect_json,
        )

    def spawn(
        self,
        subcommand: str,
        *cmd_args: str,
        console: Optional[str] = "json",
        project_dir: Any = _UNSET,
        serial: Any = _UNSET,
        runtime: Optional[str] = None,
        if_compiling: Optional[str] = None,
        env_overrides: Optional[dict[str, str]] = None,
        cwd: Optional[Union[Path, str]] = None,
        use_config_env: bool = False,
        stdin: Any = subprocess.PIPE,
    ) -> subprocess.Popen:
        """Start a Jugg CLI subcommand asynchronously and return its Popen handle."""
        cmd, env = self._build_command_and_env(
            subcommand,
            cmd_args,
            console=console,
            project_dir=project_dir,
            serial=serial,
            runtime=runtime,
            if_compiling=if_compiling,
            env_overrides=env_overrides,
            use_config_env=use_config_env,
        )
        effective_cwd = str(cwd) if cwd is not None else None
        return subprocess.Popen(
            cmd,
            stdin=stdin,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=env,
            cwd=effective_cwd,
        )

    def version(self, **kwargs: Any) -> CliResult:
        return self.run("version", **kwargs)

    def cache(self, *args: str, **kwargs: Any) -> CliResult:
        return self.run("cache", *args, **kwargs)

    def export_apk(self, *args: str, **kwargs: Any) -> CliResult:
        return self.run("export-apk", *args, **kwargs)

    def status(
        self,
        refresh_changes: Optional[bool] = None,
        full_info: Optional[bool] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = []
        if refresh_changes is not None:
            args.extend(["--refresh-changes", _bool_str(refresh_changes)])
        if full_info is not None:
            args.extend(["--full-info", _bool_str(full_info)])
        return self.run("status", *args, **kwargs)

    def settings(self, *args: str, **kwargs: Any) -> CliResult:
        return self.run("settings", *args, **kwargs)

    def compile(self, **kwargs: Any) -> CliResult:
        return self.run("compile", **kwargs)

    def deploy(self, always_restart_app: Optional[bool] = None, **kwargs: Any) -> CliResult:
        args: list[str] = []
        if always_restart_app is not None:
            args.extend(["--always-restart-app", _bool_str(always_restart_app)])
        return self.run("deploy", *args, **kwargs)

    def gradle_build(self, **kwargs: Any) -> CliResult:
        return self.run("gradle-build", **kwargs)

    def clean_reinstall(self, **kwargs: Any) -> CliResult:
        return self.run("clean-reinstall", **kwargs)

    def restart(self, **kwargs: Any) -> CliResult:
        return self.run("restart", **kwargs)

    def stop(self, **kwargs: Any) -> CliResult:
        return self.run("stop", **kwargs)

    def devices(self, **kwargs: Any) -> CliResult:
        return self.run("devices", **kwargs)

    def layout_dump(
        self,
        *,
        mode: Optional[str] = None,
        root_layout: Optional[str] = None,
        include_gone: bool = False,
        all_windows: bool = False,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = []
        if mode is not None:
            args.extend(["--mode", mode])
        if root_layout is not None:
            args.extend(["--root-layout", root_layout])
        if include_gone:
            args.append("--include-gone")
        if all_windows:
            args.append("--all-windows")
        return self.run("layout-dump", *args, **kwargs)

    def view_locate(
        self,
        *,
        text: Optional[str] = None,
        resource_id: Optional[str] = None,
        content_desc: Optional[str] = None,
        class_name: Optional[str] = None,
        visible_only: Optional[bool] = None,
        max_results: Optional[int] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = []
        if text is not None:
            args.extend(["--text", text])
        if resource_id is not None:
            args.extend(["--resource-id", resource_id])
        if content_desc is not None:
            args.extend(["--content-desc", content_desc])
        if class_name is not None:
            args.extend(["--class-name", class_name])
        if visible_only is not None:
            args.extend(["--visible-only", _bool_str(visible_only)])
        if max_results is not None:
            args.extend(["--max-results", str(max_results)])
        return self.run("view-locate", *args, **kwargs)

    def view_inspect(
        self,
        *expressions: str,
        text: Optional[str] = None,
        resource_id: Optional[str] = None,
        content_desc: Optional[str] = None,
        class_name: Optional[str] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = []
        if text is not None:
            args.extend(["--text", text])
        if resource_id is not None:
            args.extend(["--resource-id", resource_id])
        if content_desc is not None:
            args.extend(["--content-desc", content_desc])
        if class_name is not None:
            args.extend(["--class-name", class_name])
        args.extend(expressions)
        return self.run("view-inspect", *args, **kwargs)

    def tap(
        self,
        *,
        action: Optional[str] = None,
        x: Optional[Union[int, float]] = None,
        y: Optional[Union[int, float]] = None,
        unit: Optional[str] = None,
        end_x: Optional[Union[int, float]] = None,
        end_y: Optional[Union[int, float]] = None,
        x_percent: Optional[Union[int, float]] = None,
        y_percent: Optional[Union[int, float]] = None,
        end_x_percent: Optional[Union[int, float]] = None,
        end_y_percent: Optional[Union[int, float]] = None,
        text: Optional[str] = None,
        resource_id: Optional[str] = None,
        content_desc: Optional[str] = None,
        class_name: Optional[str] = None,
        duration: Optional[int] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = []
        option_pairs = (
            ("--action", action),
            ("--unit", unit),
            ("--x", x),
            ("--y", y),
            ("--end-x", end_x),
            ("--end-y", end_y),
            ("--x-percent", x_percent),
            ("--y-percent", y_percent),
            ("--end-x-percent", end_x_percent),
            ("--end-y-percent", end_y_percent),
            ("--text", text),
            ("--resource-id", resource_id),
            ("--content-desc", content_desc),
            ("--class-name", class_name),
            ("--duration", duration),
        )
        for flag, value in option_pairs:
            if value is not None:
                args.extend([flag, str(value)])
        return self.run("tap", *args, **kwargs)

    def activity_stack(self, **kwargs: Any) -> CliResult:
        return self.run("activity-stack", **kwargs)

    def wait_logs(
        self,
        marker: str,
        *,
        tags: Optional[Union[str, Sequence[str]]] = None,
        timeout_ms: Optional[int] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = ["--marker", marker]
        if tags is not None:
            tag_value = tags if isinstance(tags, str) else ",".join(tags)
            args.extend(["--tags", tag_value])
        if timeout_ms is not None:
            args.extend(["--timeout-ms", str(timeout_ms)])
        return self.run("wait-logs", *args, **kwargs)

    def instrument(
        self,
        source_path: str,
        *,
        test_class: Optional[str] = None,
        method: Optional[str] = None,
        runner: Optional[str] = None,
        extras: Optional[str] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = ["--source-path", source_path]
        if test_class is not None:
            args.extend(["--class", test_class])
        if method is not None:
            args.extend(["--method", method])
        if runner is not None:
            args.extend(["--runner", runner])
        if extras is not None:
            args.extend(["--extras", extras])
        return self.run("instrument", *args, **kwargs)

    def remote_command(
        self,
        command: str,
        reason: str,
        *,
        confirm: Optional[bool] = None,
        timeout_seconds: Optional[int] = None,
        **kwargs: Any,
    ) -> CliResult:
        args: list[str] = ["--command", command, "--reason", reason]
        if confirm is not None:
            args.extend(["--confirm", _bool_str(confirm)])
        if timeout_seconds is not None:
            args.extend(["--timeout-seconds", str(timeout_seconds)])
        return self.run("remote-command", *args, **kwargs)

    def report(self, stdin_text: str = "n\n", **kwargs: Any) -> CliResult:
        kwargs.setdefault("console", "plain")
        return self.run("report", stdin_text=stdin_text, **kwargs)
