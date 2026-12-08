"""Tier 1 E2E tests for standalone daemon lifecycle, multi-project routing, and config contracts."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from typing import Any
import unittest
import urllib.error
import urllib.request

from tools.e2e.harness import CliRunConfigurationHelper, E2eTestCase, IsolatedWorker


def _canonical_path(path: Path) -> str:
    return os.path.realpath(str(path))


def _norm_case(path_str: str) -> str:
    norm = os.path.normpath(path_str)
    if sys.platform in ("darwin", "win32"):
        return norm.lower()
    return norm


def _expected_project_log_dir(worker: IsolatedWorker, project_dir: Path) -> Path:
    resolved = Path(_canonical_path(project_dir))
    digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
    return worker.jugg_root_dir / "log" / f"{resolved.name}_{digest}" / "standlone_cli"


def _mcp_list_projects(worker: IsolatedWorker, timeout: float = 10.0) -> list[dict[str, Any]]:
    """Query the isolated daemon's MCP list-projects tool directly over loopback HTTP."""
    candidate_ports: list[int] = []
    port_cache = worker.cache_dir / "port"
    if port_cache.is_file():
        raw = port_cache.read_text(encoding="utf-8").strip()
        if raw.isdigit():
            cached = int(raw)
            if worker.port_range[0] <= cached <= worker.port_range[1]:
                candidate_ports.append(cached)
    for port in range(worker.port_range[0], worker.port_range[1] + 1):
        if port not in candidate_ports:
            candidate_ports.append(port)

    body = json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {"name": "list-projects", "arguments": {}},
    }).encode("utf-8")

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    last_error: Any = None
    for port in candidate_ports:
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}/jugg-mcp",
            data=body,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with opener.open(req, timeout=timeout) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
        except (OSError, urllib.error.URLError, ValueError) as exc:
            last_error = exc
            continue
        result = payload.get("result")
        if isinstance(result, dict):
            structured = result.get("structuredContent")
            if isinstance(structured, dict) and structured.get("status") == "OK":
                data = structured.get("data", {})
                projects = data.get("projects")
                if isinstance(projects, list):
                    return projects
    raise AssertionError(
        f"Unable to query list-projects on isolated worker ports {worker.port_range_str}: {last_error}"
    )


class TestLifecycleAndRoutingE2e(E2eTestCase):
    """Verify daemon lifecycle, routing, project discovery, concurrency, and config isolation."""

    def test_version_json_structure_and_stop_semantics(self) -> None:
        worker = self.create_worker(name="version_stop")
        ws = self.create_minimal_workspace("proj_stop", with_gradlew=False)
        client = self.create_client(worker)

        version_res = client.version(timeout=90)
        self.assert_cli_ok(version_res, "jugg version")
        self.assertIsInstance(version_res.json_data, dict)
        assert version_res.json_data is not None

        self.assertIsInstance(version_res.json_data.get("cliVersion"), str)
        self.assertTrue(bool(version_res.json_data["cliVersion"].strip()))

        plugin = version_res.json_data.get("plugin")
        self.assertIsInstance(plugin, dict)
        assert isinstance(plugin, dict)
        self.assertEqual(plugin.get("status"), "OK")
        plugin_data = plugin.get("data")
        self.assertIsInstance(plugin_data, dict)
        assert isinstance(plugin_data, dict)
        self.assertEqual(plugin_data.get("runtimeType"), "standalone")
        self.assertIsInstance(plugin_data.get("runtimeVersion"), str)
        self.assertTrue(bool(plugin_data["runtimeVersion"].strip()))
        self.assertIsInstance(plugin_data.get("pluginVersion"), str)
        self.assertTrue(bool(plugin_data["pluginVersion"].strip()))
        capabilities = plugin_data.get("capabilities")
        self.assertIsInstance(capabilities, list)
        self.assertIn("version", capabilities)
        self.assertIn("status", capabilities)
        self.assertIn("settings", capabilities)

        # Register a project so the daemon is actively serving project requests.
        status_res = client.status(project_dir=ws.project_dir, timeout=60)
        self.assert_cli_ok(status_res, "status before stop")
        self.assertEqual(len(worker.list_active_lease_pids()), 1)

        # --runtime idea stop must fail with non-zero exit code without stopping standalone.
        idea_stop = client.stop(runtime="idea", timeout=30)
        self.assertNotEqual(
            idea_stop.returncode,
            0,
            "Expected `--runtime idea stop` to fail with non-zero exit code",
        )
        self.assertEqual(
            len(worker.list_active_lease_pids()),
            1,
            "Failed `--runtime idea stop` must not stop the standalone daemon",
        )

        # stop with --project-dir still stops all daemons in this isolated root.
        stop_res = client.stop(project_dir=ws.project_dir, timeout=30)
        self.assert_cli_ok(stop_res, "jugg --project-dir ... stop")
        self.assertEqual(stop_res.data.get("scope"), "all")
        self.assertEqual(worker.list_active_lease_pids(), [])

    def test_multi_project_single_daemon_isolation(self) -> None:
        worker = self.create_worker(name="multi_project")
        ws_a = self.create_minimal_workspace("project_alpha", with_gradlew=False)
        ws_b = self.create_minimal_workspace("project_beta", with_gradlew=False)

        # Give each project a distinct run configuration so status executionType reflects routing.
        CliRunConfigurationHelper(ws_a.project_dir).save_and_select({
            "moduleName": "app",
            "variant": "debug",
            "isRemoteCompile": False,
        })
        CliRunConfigurationHelper(ws_b.project_dir).configure_remote_ssh(
            host="127.0.0.1",
            user="e2e-user",
            remote_sync_path="/tmp/remote-beta",
        )

        client = self.create_client(worker)

        status_a = client.status(project_dir=ws_a.project_dir, timeout=90)
        self.assert_cli_ok(status_a, "status project A")
        self.assertEqual(status_a.data.get("executionType"), "local")

        status_b = client.status(project_dir=ws_b.project_dir, timeout=60)
        self.assert_cli_ok(status_b, "status project B")
        self.assertEqual(status_b.data.get("executionType"), "remote")

        # Only a single standalone daemon PID should serve both projects.
        active_pids = worker.list_active_lease_pids()
        self.assertEqual(
            len(active_pids),
            1,
            f"Expected single daemon serving projects A and B, got PIDs {active_pids}",
        )

        # Verify list-projects reports both exact canonical projectDirs.
        projects = _mcp_list_projects(worker)
        registered_dirs = {_norm_case(p["projectDir"]) for p in projects}
        self.assertIn(_norm_case(_canonical_path(ws_a.project_dir)), registered_dirs)
        self.assertIn(_norm_case(_canonical_path(ws_b.project_dir)), registered_dirs)
        self.assertEqual(len(projects), 2)

        # Verify distinct per-project log directories exist under worker.jugg_root_dir / "log".
        log_dir_a = _expected_project_log_dir(worker, ws_a.project_dir)
        log_dir_b = _expected_project_log_dir(worker, ws_b.project_dir)
        self.assertNotEqual(log_dir_a, log_dir_b)
        self.assertTrue(log_dir_a.is_dir(), f"Expected project A log dir at {log_dir_a}")
        self.assertTrue(log_dir_b.is_dir(), f"Expected project B log dir at {log_dir_b}")
        self.assertGreater(len(list(log_dir_a.iterdir())), 0)
        self.assertGreater(len(list(log_dir_b.iterdir())), 0)

    def test_nested_project_and_subdirectory_discovery(self) -> None:
        worker = self.create_worker(name="nested_discovery")
        ws_parent = self.create_minimal_workspace("parent_proj", with_gradlew=False)
        ws_a = self.create_minimal_workspace("sub_target_proj", with_gradlew=False, with_android_app=True)

        # Create a nested child Gradle project C inside parent Gradle project P.
        child_dir = ws_parent.project_dir / "nested_child"
        child_dir.mkdir(parents=True, exist_ok=True)
        (child_dir / "settings.gradle").write_text("rootProject.name = 'nested_child'\n", encoding="utf-8")
        (child_dir / "build.gradle").write_text("// Nested child Gradle project\n", encoding="utf-8")

        CliRunConfigurationHelper(ws_parent.project_dir).save_and_select({
            "moduleName": "app",
            "variant": "debug",
            "isRemoteCompile": False,
        })
        CliRunConfigurationHelper(child_dir).configure_remote_ssh(
            host="127.0.0.1",
            user="nested-user",
            remote_sync_path="/tmp/nested-child",
        )

        deep_subdir = ws_a.project_dir / "app" / "src" / "main" / "java" / "com" / "example" / "minimal" / "deep" / "sub"
        deep_subdir.mkdir(parents=True, exist_ok=True)

        client = self.create_client(worker)

        # Invoking status from nested child C without --project-dir must resolve C, not parent P.
        child_status = client.status(project_dir=None, cwd=child_dir, timeout=90)
        self.assert_cli_ok(child_status, "status from nested child project C")
        self.assertEqual(child_status.data.get("executionType"), "remote")

        projects_after_child = _mcp_list_projects(worker)
        dirs_after_child = {_norm_case(p["projectDir"]) for p in projects_after_child}
        self.assertIn(_norm_case(_canonical_path(child_dir)), dirs_after_child)
        self.assertNotIn(_norm_case(_canonical_path(ws_parent.project_dir)), dirs_after_child)

        # Invoking status from a deep subdirectory of A without --project-dir must resolve A.
        sub_status = client.status(project_dir=None, cwd=deep_subdir, timeout=60)
        self.assert_cli_ok(sub_status, "status from deep subdirectory of A")

        projects_after_sub = _mcp_list_projects(worker)
        dirs_after_sub = {_norm_case(p["projectDir"]) for p in projects_after_sub}
        self.assertIn(_norm_case(_canonical_path(ws_a.project_dir)), dirs_after_sub)
        self.assertNotIn(_norm_case(_canonical_path(deep_subdir)), dirs_after_sub)

    def test_non_project_directory_help_and_zero_project_settings(self) -> None:
        worker = self.create_worker(name="non_project_dir")
        non_project_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-nonproj-")).resolve()
        self.addCleanup(lambda: shutil.rmtree(str(non_project_dir), ignore_errors=True))

        cli_script = str(worker.ctx.cli_script)
        isolated_env = worker.build_isolated_env()

        # --help and `help status` must succeed locally without starting a daemon.
        help_top = subprocess.run(
            [sys.executable, cli_script, "--config", str(worker.config_path), "--help"],
            cwd=str(non_project_dir),
            env=isolated_env,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(help_top.returncode, 0, f"--help failed: {help_top.stderr}")
        self.assertIn("Usage: jugg", help_top.stderr + help_top.stdout)
        self.assertEqual(worker.list_active_lease_pids(), [])

        help_status = subprocess.run(
            [sys.executable, cli_script, "--config", str(worker.config_path), "help", "status"],
            cwd=str(non_project_dir),
            env=isolated_env,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(help_status.returncode, 0, f"help status failed: {help_status.stderr}")
        self.assertIn("status", help_status.stderr + help_status.stdout)
        self.assertEqual(worker.list_active_lease_pids(), [])

        # `settings list` from a non-project dir starts a zero-project daemon and never creates <cwd>/build/jugg.
        client = self.create_client(worker)
        settings_res = client.settings("list", project_dir=None, cwd=non_project_dir, timeout=90)
        self.assert_cli_ok(settings_res, "settings list from non-project dir")
        self.assertIsInstance(settings_res.data.get("items"), list)
        self.assertGreater(len(settings_res.data["items"]), 0)

        self.assertEqual(len(worker.list_active_lease_pids()), 1)
        self.assertEqual(_mcp_list_projects(worker), [])
        self.assertFalse(
            (non_project_dir / "build" / "jugg").exists(),
            f"settings list must not create {non_project_dir / 'build' / 'jugg'}",
        )

    def test_concurrent_first_launch_race(self) -> None:
        worker = self.create_worker(name="concurrent_launch")
        self.assertEqual(worker.list_active_lease_pids(), [])

        client = self.create_client(worker)
        proc_a = client.spawn("version", console="json")
        proc_b = client.spawn("version", console="json")

        try:
            out_a, err_a = proc_a.communicate(timeout=120)
            out_b, err_b = proc_b.communicate(timeout=120)
        finally:
            for proc in (proc_a, proc_b):
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()

        self.assertEqual(
            proc_a.returncode,
            0,
            f"Concurrent launch A failed (rc={proc_a.returncode}):\nSTDOUT: {out_a}\nSTDERR: {err_a}",
        )
        self.assertEqual(
            proc_b.returncode,
            0,
            f"Concurrent launch B failed (rc={proc_b.returncode}):\nSTDOUT: {out_b}\nSTDERR: {err_b}",
        )

        json_a = json.loads(out_a)
        json_b = json.loads(out_b)
        self.assertEqual(json_a.get("plugin", {}).get("status"), "OK")
        self.assertEqual(json_b.get("plugin", {}).get("status"), "OK")
        self.assertEqual(json_a.get("plugin", {}).get("data", {}).get("runtimeType"), "standalone")
        self.assertEqual(json_b.get("plugin", {}).get("data", {}).get("runtimeType"), "standalone")

        active_pids = worker.list_active_lease_pids()
        self.assertEqual(
            len(active_pids),
            1,
            f"Concurrent first launches must converge on 1 daemon lease, found {active_pids}",
        )

    def test_config_env_precedence_and_error_contracts(self) -> None:
        worker = self.create_worker(name="config_contracts")
        client = self.create_client(worker)

        # 1. JUGG_CONFIG env var works when --config is omitted.
        env_version = client.version(use_config_env=True, timeout=90)
        self.assert_cli_ok(env_version, "version via JUGG_CONFIG")
        self.assertEqual(env_version.data.get("runtimeType"), "standalone")
        self.assertEqual(len(worker.list_active_lease_pids()), 1)

        # 2. Explicit --config overrides JUGG_CONFIG (even when JUGG_CONFIG points to a broken file).
        bad_config_path = worker.base_dir / "bad_unknown_key.json"
        bad_config_path.write_text(
            json.dumps({
                "juggRootDir": str(worker.jugg_root_dir),
                "portRange": worker.port_range_str,
                "unknownIsolationKey": True,
            }),
            encoding="utf-8",
        )
        override_version = client.version(
            use_config_env=False,
            env_overrides={"JUGG_CONFIG": str(bad_config_path)},
            timeout=30,
        )
        self.assert_cli_ok(override_version, "explicit --config overrides JUGG_CONFIG")

        # 3. Unknown key in config JSON fails fast with non-zero exit code.
        bad_proc = subprocess.run(
            [
                sys.executable,
                str(worker.ctx.cli_script),
                "--config",
                str(bad_config_path),
                "--console=json",
                "version",
            ],
            env=worker.build_isolated_env(),
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertNotEqual(bad_proc.returncode, 0, "Unknown config key must fail fast")
        self.assertIn("Unknown config key", bad_proc.stderr)

        # 4. Non-existent --project-dir fails cleanly without HTTP 500 or creating the directory.
        missing_project_dir = worker.base_dir / "non_existent_project_dir"
        self.assertFalse(missing_project_dir.exists())

        missing_json = client.status(project_dir=missing_project_dir, console="json", timeout=30)
        self.assertFalse(missing_json.ok, "status on non-existent --project-dir must not succeed")
        self.assertEqual(missing_json.status, "ERROR")
        self.assertEqual(missing_json.error_code, "PROJECT_NOT_INITIALIZED")
        combined_json = missing_json.stdout + "\n" + missing_json.stderr
        self.assertNotIn("HTTP 500", combined_json)
        self.assertNotIn("Internal Server Error", combined_json)
        self.assertFalse(
            missing_project_dir.exists(),
            "Non-existent --project-dir must not be created on disk",
        )

        missing_plain = client.status(project_dir=missing_project_dir, console="plain", timeout=30)
        self.assertNotEqual(
            missing_plain.returncode,
            0,
            "Plain-mode status on non-existent --project-dir must exit non-zero",
        )
        combined_plain = missing_plain.stdout + "\n" + missing_plain.stderr
        self.assertNotIn("HTTP 500", combined_plain)
        self.assertNotIn("Internal Server Error", combined_plain)
        self.assertFalse(missing_project_dir.exists())

    def test_parent_workspace_unique_child_auto_resolution_and_ambiguity(self) -> None:
        """Verify parent workspace resolves a unique child (depth <= 2), ignores depth 3, and fails on ambiguity."""
        # Register temp dir cleanups BEFORE create_worker so LIFO teardown stops the daemon first.
        parent_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-parent-ws-")).resolve()
        deep_only_parent = Path(tempfile.mkdtemp(prefix="jugg-e2e-deep-only-")).resolve()
        self.addCleanup(shutil.rmtree, str(parent_dir), True)
        self.addCleanup(shutil.rmtree, str(deep_only_parent), True)
        worker = self.create_worker(name="parent_unique_child")

        # Positive setup: parent_dir has NO settings.gradle, 1 valid child at depth 2,
        # plus 1 decoy project at depth 3 (beyond max_depth=2, must not be discovered or trigger ambiguity).
        child_one = parent_dir / "repo_a" / "android_one"
        child_one.mkdir(parents=True, exist_ok=True)
        (child_one / "settings.gradle").write_text("rootProject.name = 'android_one'\n", encoding="utf-8")
        (child_one / "build.gradle").write_text("// Child Android project 1\n", encoding="utf-8")
        CliRunConfigurationHelper(child_one).configure_remote_ssh(
            host="127.0.0.1",
            user="parent-route-user",
            remote_sync_path="/tmp/parent-route-one",
        )

        depth3_decoy = parent_dir / "lvl1" / "lvl2" / "depth3_decoy"
        depth3_decoy.mkdir(parents=True, exist_ok=True)
        (depth3_decoy / "settings.gradle").write_text("rootProject.name = 'depth3_decoy'\n", encoding="utf-8")
        (depth3_decoy / "build.gradle").write_text("// Depth-3 decoy project\n", encoding="utf-8")

        client = self.create_client(worker)

        # 1. Positive: invoking `jugg status` from parent_dir without --project-dir auto-resolves child_one.
        status_unique = client.status(project_dir=None, cwd=parent_dir, timeout=90)
        self.assert_cli_ok(status_unique, "status from parent workspace with unique depth-2 child")
        self.assertEqual(
            status_unique.data.get("executionType"),
            "remote",
            f"Expected unique child run config (remote), got {status_unique.json_data}",
        )
        registered = {_norm_case(p["projectDir"]) for p in _mcp_list_projects(worker)}
        self.assertIn(_norm_case(_canonical_path(child_one)), registered)
        self.assertNotIn(_norm_case(_canonical_path(parent_dir)), registered)
        self.assertNotIn(_norm_case(_canonical_path(depth3_decoy)), registered)
        self.assertFalse(
            (parent_dir / "build" / "jugg").exists(),
            f"Parent workspace must not receive build/jugg: {parent_dir / 'build' / 'jugg'}",
        )
        self.assertFalse(
            (depth3_decoy / "build" / "jugg").exists(),
            f"Depth-3 decoy project must not be initialized: {depth3_decoy / 'build' / 'jugg'}",
        )

        # 2a. Negative (disk scan ambiguity): add a 2nd child at depth 1 and stop daemon so
        # resolution scans disk; parent status must fail loudly listing both depth<=2 candidates.
        child_two = parent_dir / "android_two"
        child_two.mkdir(parents=True, exist_ok=True)
        (child_two / "settings.gradle.kts").write_text('rootProject.name = "android_two"\n', encoding="utf-8")
        (child_two / "build.gradle").write_text("// Child Android project 2\n", encoding="utf-8")
        CliRunConfigurationHelper(child_two).save_and_select({
            "moduleName": "app",
            "variant": "debug",
            "isRemoteCompile": False,
        })

        stop_res = worker.stop(timeout=30)
        self.assertEqual(stop_res.returncode, 0, f"stop before ambiguity check failed: {stop_res.stderr}")
        self.assertEqual(worker.list_active_lease_pids(), [])

        ambiguous_disk = client.status(project_dir=None, cwd=parent_dir, console="plain", timeout=60)
        self.assertNotEqual(
            ambiguous_disk.returncode,
            0,
            f"Expected ambiguity failure with 2 child projects, got rc=0 stdout={ambiguous_disk.stdout!r}",
        )
        disk_err = ambiguous_disk.stderr + "\n" + ambiguous_disk.stdout
        self.assertIn("Multiple Android/Gradle projects found under", disk_err)
        self.assertIn(child_one.name, disk_err)
        self.assertIn(child_two.name, disk_err)
        self.assertNotIn(
            depth3_decoy.name,
            disk_err,
            f"Depth-3 project must not appear in ambiguity candidates:\n{disk_err}",
        )
        self.assertEqual(
            worker.list_active_lease_pids(),
            [],
            "Ambiguous parent status must fail before spawning a standalone daemon",
        )
        self.assertFalse((parent_dir / "build" / "jugg").exists())

        # 2b. Endpoint precedence & endpoint-only ambiguity (decoupled from disk scan):
        # (a) With both child_one and child_two on disk, registering ONLY child_one on the daemon
        #     lets unique running endpoint win over the two on-disk candidates.
        self.assert_cli_ok(client.status(project_dir=child_one, timeout=90), "explicit status child_one")
        endpoint_wins = client.status(project_dir=None, cwd=parent_dir, timeout=60)
        self.assert_cli_ok(
            endpoint_wins,
            "unique running endpoint child_one must take precedence over two on-disk children",
        )
        self.assertEqual(
            endpoint_wins.data.get("executionType"),
            "remote",
            f"Expected unique running endpoint child_one (remote), got {endpoint_wins.json_data}",
        )

        # (b) Register depth3_decoy (invisible to disk max_depth=2 scan) alongside child_one;
        #     ambiguity must now come from _child_projects_in_endpoints() and list depth3_decoy.
        self.assert_cli_ok(client.status(project_dir=depth3_decoy, timeout=60), "explicit status depth3_decoy")

        ambiguous_endpoint = client.status(project_dir=None, cwd=parent_dir, console="plain", timeout=60)
        self.assertNotEqual(
            ambiguous_endpoint.returncode,
            0,
            f"Expected endpoint ambiguity failure when child_one and depth3_decoy are registered: "
            f"{ambiguous_endpoint.stdout!r}",
        )
        endpoint_err = ambiguous_endpoint.stderr + "\n" + ambiguous_endpoint.stdout
        self.assertIn("Multiple Android/Gradle projects found under", endpoint_err)
        self.assertIn(child_one.name, endpoint_err)
        self.assertIn(
            depth3_decoy.name,
            endpoint_err,
            f"Expected depth3_decoy in endpoint ambiguity candidates:\n{endpoint_err}",
        )

        # 3. Boundary (depth-3 only parent): a project nested at depth 3 must never be auto-discovered;
        #    status must fall back to registering deep_only_parent itself as a regular directory.
        deep_only_child = deep_only_parent / "d1" / "d2" / "too_deep_project"
        deep_only_child.mkdir(parents=True, exist_ok=True)
        (deep_only_child / "settings.gradle").write_text("rootProject.name = 'too_deep_project'\n", encoding="utf-8")
        (deep_only_child / "build.gradle").write_text("// Depth-3 only child\n", encoding="utf-8")

        deep_res = client.status(project_dir=None, cwd=deep_only_parent, timeout=60)
        self.assert_cli_ok(deep_res, "status from parent with only depth-3 child")
        registered_after_deep = {_norm_case(p["projectDir"]) for p in _mcp_list_projects(worker)}
        self.assertIn(
            _norm_case(_canonical_path(deep_only_parent)),
            registered_after_deep,
            f"Expected status to fall back to deep_only_parent when only depth-3 child exists: {registered_after_deep}",
        )
        self.assertNotIn(
            _norm_case(_canonical_path(deep_only_child)),
            registered_after_deep,
            f"Depth-3 project must not be discovered from parent workspace: {registered_after_deep}",
        )
        self.assertFalse(
            (deep_only_child / "build" / "jugg").exists(),
            f"Depth-3 project must not be initialized: {deep_only_child / 'build' / 'jugg'}",
        )


if __name__ == "__main__":
    unittest.main()
