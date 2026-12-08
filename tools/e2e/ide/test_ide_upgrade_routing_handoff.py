"""IDE E2E Suite 1: Upgrade, RunConfig Sync, Routing, Handoff, Settings, MCP, and Remote Guard.

Covers:
- INS-01: Plugin upgrade from previous release (3.6.11 -> 4.0.6) preserving RunConfigs, or explicit
  skip record after cold-start verification when JUGG_IDE_E2E_PREV_PLUGIN_ZIP is not supplied.
- INS-02: Embedded Standalone Bundle installation via StandaloneBundleInstallService.install().
- CFG-01 / CFG-05b / CFG-08b: First-sync RunConfig generation from empty .idea/runConfigurations,
  custom config persistence to CliRunConfigurationStore reused by Standalone, and Sync + Run
  concurrency/cancellation safety.
- ROUTE-01 / ROUTE-02 / ROUTE-03 / ROUTE-05b: IDEA+Standalone coexistence (IDEA preferred),
  explicit --runtime switching, nested independent subproject isolation (via cwd without
  --project-dir), close-IDE fallback to Standalone, negative --runtime idea failure while IDE is
  stopped, and reopen-IDE return.
- STATE-01 / STATE-02 / LANG-04b: IDEA V1 -> Standalone V2 (with DataBinding mutation verified on
  device) -> IDEA V3 handoff with ownership-switch log assertions; Standalone full build followed
  by direct IDEA incremental deploy.
- SET-01b / MCP-01b / REM-02b: Real-time bidirectional CLI <-> IDE Control Panel settings sync;
  direct /jugg-mcp 21-tool surface without ssh-info; remote-command local rejection and
  CONFIRMATION_REQUIRED gate.
"""

from __future__ import annotations

import json
from pathlib import Path
import re
import shutil
import sys
import tempfile
import time
import unittest
from typing import Any, Dict, List, Optional, Tuple, Union

from tools.e2e.harness import (
    AdbDevice,
    CliRunConfigurationHelper,
    DeviceManager,
    JuggClient,
    ProjectWorkspace,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    dump_uiautomator_xml,
    launch_probe_and_read_snapshot,
)
from tools.e2e.ide.ide_harness import (
    IdeE2eConfig,
    IsolatedStudioInstance,
    assert_e2e_server_security_contract,
    get_ide_e2e_config,
    make_executable,
    pin_workspace_gradle_jdk17,
    read_combined_jugg_logs,
    write_idea_jugg_run_config,
)

KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
DB_KOTLIN_ACTIVITY_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/databinding/DataBindingKotlinDemoActivity.kt"
)
DB_KOTLIN_LAYOUT_REL = "app/src/main/res/layout/activity_data_binding_kotlin_demo.xml"
DB_KOTLIN_COMPONENT = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.databinding.DataBindingKotlinDemoActivity"
)


def _norm_project_path(path: Union[Path, str]) -> str:
    """Normalize a project path for comparison matching Jugg's ``ProjectDirNormalizer``."""
    resolved = str(Path(path).resolve())
    return resolved.lower() if sys.platform in ("darwin", "win32") else resolved


def _extract_mcp_structured(resp: Dict[str, Any]) -> Dict[str, Any]:
    """Extract the tool result envelope from a raw JSON-RPC ``tools/call`` response."""
    result = resp.get("result")
    if not isinstance(result, dict):
        return {}
    structured = result.get("structuredContent")
    if isinstance(structured, dict):
        return structured
    content = result.get("content") or []
    if content and isinstance(content[0], dict) and isinstance(content[0].get("text"), str):
        try:
            parsed = json.loads(content[0]["text"])
            if isinstance(parsed, dict):
                return parsed
        except ValueError:
            pass
    return {}


class TestIdeUpgradeRoutingHandoff(unittest.TestCase):
    """Isolated Android Studio E2E suite for upgrade, sync, routing, handoff, MCP, and settings."""

    config: IdeE2eConfig
    device: AdbDevice
    device_manager: Optional[DeviceManager] = None
    workspace: Optional[ProjectWorkspace] = None
    nested_workspace: Optional[ProjectWorkspace] = None
    studio: Optional[IsolatedStudioInstance] = None
    _baseline_established: bool = False
    _bundle_installed: bool = False
    _saved_custom_exclude: str = "e2e_custom_exclude/**,*.tmp_e2e"
    _saved_custom_env: str = "JUGG_E2E_CUSTOM_ENV=ide_shared_value"
    _saved_custom_sign_script: str = ""

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.config = get_ide_e2e_config()
        cls.device_manager = DeviceManager()
        cls.workspace = None
        cls.nested_workspace = None
        cls.studio = None
        cls._baseline_established = False
        cls._bundle_installed = False

        try:
            if cls.config.serial:
                cls.device = cls.device_manager.ensure_online_device(
                    preferred_serial=cls.config.serial
                )
            else:
                cls.device = cls.device_manager.ensure_online_device(allow_physical=False)
            cls.device.wake_and_unlock()
            cls.device.uninstall(APP_PACKAGE)

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=cls.config.repo_root,
                keep_dir=cls.config.keep_artifacts,
            )
            pin_workspace_gradle_jdk17(cls.workspace)

            # Prepare a harmless project-local custom sign script for CFG-05b config persistence
            # (written later after CFG-01 verifies auto-generation from empty .idea/runConfigurations).
            sign_script = cls.workspace.path("scripts/e2e_cfg05b_sign_noop.sh")
            sign_script.parent.mkdir(parents=True, exist_ok=True)
            sign_script.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            make_executable(sign_script)
            cls._saved_custom_sign_script = str(sign_script)

            # Start isolated Studio (keep .idea/runConfigurations empty for CFG-01 unless INS-01
            # explicitly tests 3.6.11 -> 4.0.6 upgrade with prev_plugin_zip).
            initial_zip = cls.config.prev_plugin_zip or cls.config.require_plugin_zip()
            cls.studio = IsolatedStudioInstance(
                config=cls.config,
                plugin_zip=initial_zip,
                name="suite1_upgrade_routing",
                allowed_serials=[cls.device.serial],
            )
            if cls.config.prev_plugin_zip is not None:
                write_idea_jugg_run_config(
                    cls.workspace.project_dir,
                    name="jugg_legacy_3611",
                    compile_command="./gradlew :app:assembleDebug",
                    output_apk_name="build/app/outputs/apk/debug/*.apk",
                )
            else:
                cls.studio.start(
                    cls.workspace.project_dir,
                    wait_e2e=True,
                    wait_mcp=True,
                    wait_device=True,
                    device_serial=cls.device.serial,
                )
        except BaseException:
            cls._cleanup_all(collect_label="setUpClass_failure")
            raise

    @classmethod
    def _cleanup_all(cls, collect_label: Optional[str] = None) -> None:
        if collect_label and cls.studio is not None:
            try:
                cls.studio.collect_logs(cls.config.artifacts_dir / collect_label)
            except Exception:
                pass
        try:
            if cls.studio is not None:
                cls.studio.close()
        finally:
            try:
                if cls.nested_workspace is not None:
                    cls.nested_workspace.close()
            finally:
                try:
                    if cls.workspace is not None:
                        cls.workspace.close()
                finally:
                    if cls.device_manager is not None:
                        cls.device_manager.stop_started_emulators()

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            cls._cleanup_all()
        finally:
            super().tearDownClass()

    def _ensure_current_studio_running(self) -> IsolatedStudioInstance:
        assert self.studio is not None
        assert self.workspace is not None
        if not self.studio.is_running():
            current_zip = self.config.require_plugin_zip()
            if self.studio.plugin_zip != current_zip:
                self.studio.swap_plugin_zip(current_zip)
            self.studio.start(
                self.workspace.project_dir,
                wait_e2e=True,
                wait_mcp=True,
                wait_device=True,
                device_serial=self.device.serial,
            )
        return self.studio

    def _cli(
        self,
        *,
        runtime: Optional[str] = None,
        project_dir: Optional[Path] = None,
        use_installed_launcher: bool = False,
    ) -> JuggClient:
        assert self.studio is not None
        assert self.workspace is not None
        launcher = self.studio.installed_standalone_launcher if use_installed_launcher else None
        return self.studio.make_cli_client(
            project_dir=project_dir or self.workspace.project_dir,
            default_serial=self.device.serial,
            runtime=runtime,
            launcher=launcher,
        )

    def _assert_incremental_deploy_cli_ok(self, res: Any, label: str) -> None:
        self.assertTrue(
            res.ok,
            f"{label}: expected CLI ok, got rc={res.returncode}, json={res.json_data}, stderr={res.stderr!r}",
        )
        self.assertIs(res.is_compile_success, True, f"{label}: isCompileSuccess!=True: {res.json_data}")
        self.assertIs(res.is_deploy_success, True, f"{label}: isDeploySuccess!=True: {res.json_data}")
        run_result = res.data.get("runResult")
        self.assertIsInstance(run_result, dict, f"{label}: missing runResult: {res.json_data}")
        self.assertIs(
            run_result.get("isGradleCompile"),
            False,
            f"{label}: expected incremental deploy (isGradleCompile=False), got: {res.json_data}",
        )
        self.assertNotIn("Gradle build completed", res.message, f"{label}: unexpected Gradle fallback")

    def _ensure_embedded_bundle_installed(self) -> None:
        studio = self._ensure_current_studio_running()
        if not self.__class__._bundle_installed:
            studio.client.invoke(
                "com.sickworm.intellij.jugg.ide.logic.StandaloneBundleInstallService",
                "install",
                [],
                include_project_dir=False,
                edt=False,
                timeout=180.0,
            ).raise_for_error("StandaloneBundleInstallService.install")
            self.__class__._bundle_installed = True

    def _wait_for_auto_run_config(
        self,
        studio: IsolatedStudioInstance,
        *,
        timeout: float = 180.0,
    ) -> Tuple[str, Optional[Dict[str, Any]]]:
        """Wait for IDEA Sync to auto-generate a Jugg RunConfig and CLI current_run_configuration.json.

        On cold starts (e.g. --filter skipping test_01), Android Studio's initial background Gradle
        Sync may still be populating AndroidModel when the first SyncEvent.SUCCEEDED fires; re-emitting
        SyncEvent.SUCCEEDED periodically ensures tryCreateRunConfigurations() succeeds once ready.
        """
        assert self.workspace is not None
        rc_helper = CliRunConfigurationHelper(self.workspace.project_dir)
        deadline = time.monotonic() + float(timeout)
        # Give natural GradleSyncListener a 10s observation window before re-emitting SyncEvent.SUCCEEDED.
        last_sync_emit = time.monotonic()
        panel_cfg_name = ""
        current_cli_cfg: Optional[Dict[str, Any]] = None
        while time.monotonic() < deadline:
            now = time.monotonic()
            if (now - last_sync_emit) >= 10.0:
                studio.client.sync_event("SUCCEEDED")
                last_sync_emit = now
            studio.client.panel_refresh()
            snap = studio.client.panel_snapshot()
            panel_cfg_name = str(snap.get("context", {}).get("configuration") or "")
            current_cli_cfg = rc_helper.load_current()
            if panel_cfg_name and current_cli_cfg is not None:
                return panel_cfg_name, current_cli_cfg
            time.sleep(1.5)
        return panel_cfg_name, current_cli_cfg

    def _find_saved_cli_config_by_name(
        self,
        rc_helper: CliRunConfigurationHelper,
        name: str,
    ) -> Optional[Dict[str, Any]]:
        if not rc_helper.run_configurations_dir.is_dir():
            return None
        for cfg_file in rc_helper.run_configurations_dir.glob("*.json"):
            try:
                data = json.loads(cfg_file.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            if data.get("name") == name:
                return data
        return None

    def test_01_ins01_upgrade_or_cold_start_and_security_contract(self) -> None:
        """INS-01: Verify 3.6.11 -> 4.0.6 upgrade preserving RunConfigs, plus E2E security checks."""
        assert self.studio is not None
        assert self.workspace is not None

        if self.config.prev_plugin_zip is None:
            studio = self._ensure_current_studio_running()
            assert_e2e_server_security_contract(studio.client)
            snap = studio.client.panel_snapshot()
            self.assertIn("context", snap)
            self.assertIn("settings", snap)
            self.skipTest(
                "INS-01 upgrade path skipped because JUGG_IDE_E2E_PREV_PLUGIN_ZIP / "
                "--prev-plugin-zip was not provided (4.0.6 cold start and IdeE2eServer "
                "security contract verified)."
            )

        # Phase 1: Boot isolated Studio with previous plugin ZIP (e.g., 3.6.11).
        # Older releases (3.6.11) predate IdeE2eServer and -Djugg.mcp.port.range, so verify
        # plugin load and project Jugg initialization directly via isolated idea.log / build/jugg.
        self.studio.start(self.workspace.project_dir, wait_e2e=False, wait_mcp=False, timeout=240.0)
        idea_log_path = self.studio.ide_log_dir / "idea.log"
        jugg_build_dir = self.workspace.project_dir / "build" / "jugg"
        plugin_ver_re = re.compile(r"Loaded custom plugins:[^\n]*?\bJugg\s*\(([^)]+)\)")
        deadline = time.monotonic() + 180.0
        prev_version = ""
        plugin_loaded_at: Optional[float] = None
        jugg_initialized = False

        while time.monotonic() < deadline:
            if self.studio.process is not None:
                rc = self.studio.process.poll()
                if rc is not None:
                    raise RuntimeError(
                        f"INS-01 Phase 1 previous plugin Studio exited prematurely (rc={rc}).\n"
                        f"{self.studio._diagnostic_tail()}"
                    )
            if idea_log_path.is_file():
                log_text = idea_log_path.read_text(encoding="utf-8", errors="replace")
                if not prev_version:
                    match = plugin_ver_re.search(log_text)
                    if match:
                        prev_version = match.group(1).strip()
                        plugin_loaded_at = time.monotonic()
                if prev_version:
                    has_init_marker = (
                        "Start jugg finished." in log_text
                        or "Jugg init complete" in log_text
                        or jugg_build_dir.is_dir()
                    )
                    has_jugg_activity = (
                        "JuggManager" in log_text
                        or "JuggInitializer" in log_text
                        or "com.sickworm.intellij.jugg" in log_text
                    )
                    elapsed_since_load = (
                        time.monotonic() - plugin_loaded_at if plugin_loaded_at is not None else 0.0
                    )
                    if has_init_marker or (has_jugg_activity and elapsed_since_load >= 20.0):
                        jugg_initialized = True
                        break
            time.sleep(1.0)

        self.assertTrue(
            prev_version,
            f"INS-01 Phase 1: did not observe 'Loaded custom plugins: ... Jugg (<version>)' in {idea_log_path}",
        )
        self.assertTrue(
            jugg_initialized,
            f"INS-01 Phase 1: previous Jugg ({prev_version}) did not initialize project within timeout.\n"
            f"{self.studio._diagnostic_tail()}",
        )
        time.sleep(2.0)

        # Phase 2: Stop old Studio, swap to current 4.0.6 plugin ZIP, restart.
        self.studio.stop(timeout=45.0)
        self.studio.swap_plugin_zip(self.config.require_plugin_zip())
        self.studio.start(
            self.workspace.project_dir,
            wait_e2e=True,
            wait_mcp=True,
            wait_device=True,
            device_serial=self.device.serial,
            timeout=240.0,
        )

        # Verify IdeE2eServer negative security contract on the upgraded 4.0.6 instance.
        assert_e2e_server_security_contract(self.studio.client)

        assert self.studio.active_mcp_port is not None
        new_ver_resp = self.studio.client.mcp_jsonrpc(
            self.studio.active_mcp_port,
            "tools/call",
            {"name": "version", "arguments": {}},
        )
        new_data = _extract_mcp_structured(new_ver_resp).get("data", {})
        new_version = str(new_data.get("pluginVersion", ""))
        self.assertTrue(new_version, f"Expected non-empty upgraded pluginVersion, got {new_ver_resp}")
        self.assertNotEqual(
            prev_version,
            new_version,
            f"Expected pluginVersion to change across upgrade ({prev_version} -> {new_version})",
        )

        # Verify the legacy RunConfig survived the upgrade and executes cleanly via target="run".
        self.studio.client.wait_for_device_ready(serial=self.device.serial)
        prev_task_id = self.studio.client.latest_run_id()
        selected_name = self.studio.client.run_configuration("run", "jugg_legacy_3611")
        self.assertEqual(selected_name, "jugg_legacy_3611")
        summary = self.studio.client.wait_for_run_completion(prev_task_id=prev_task_id, timeout=360.0)
        self.assertEqual(
            summary.get("status"),
            "SUCCEEDED",
            f"INS-01 upgraded run via preserved legacy config failed: {summary}",
        )
        snap_dev = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_dev.get("kotlin"), "kotlin_v1")
        self.__class__._baseline_established = True

    def test_02_cfg01_cfg05b_cfg08b_sync_runconfig_and_concurrency(self) -> None:
        """CFG-01 / CFG-05b / CFG-08b: Auto RunConfig from empty dir, shared custom config, Sync+Run safety."""
        studio = self._ensure_current_studio_running()
        assert self.workspace is not None
        rc_helper = CliRunConfigurationHelper(self.workspace.project_dir)

        # --- CFG-01: Verify auto-generation on first Sync with empty .idea/runConfigurations ---
        rc_dir = self.workspace.project_dir / ".idea" / "runConfigurations"
        if self.config.prev_plugin_zip is None:
            existing_xmls = list(rc_dir.glob("*.xml")) if rc_dir.is_dir() else []
            self.assertEqual(
                existing_xmls,
                [],
                f"CFG-01 precondition failed: expected empty .idea/runConfigurations, found {existing_xmls}",
            )

        panel_cfg_name, current_cli_cfg = self._wait_for_auto_run_config(studio, timeout=180.0)

        self.assertTrue(
            panel_cfg_name,
            "CFG-01: Expected non-empty auto-generated RunConfiguration in Control Panel after Sync SUCCEEDED",
        )
        self.assertIsNotNone(
            current_cli_cfg,
            "CFG-01: Expected build/jugg/config/current_run_configuration.json to be generated",
        )
        assert current_cli_cfg is not None
        self.assertIn(
            current_cli_cfg.get("generatedBy"),
            ("idea", "gradle-project-info"),
            f"CFG-01: Unexpected generatedBy value: {current_cli_cfg}",
        )
        self.assertIn("assemble", str(current_cli_cfg.get("compileCommand", "")))

        # --- CFG-05b: Add custom shared RunConfig AFTER CFG-01 and verify import to CliRunConfigurationStore ---
        # Note: IntelliJ BaseState XmlSerializer uses "remoteSyncExcludePatternsCustomized" (without "is").
        write_idea_jugg_run_config(
            self.workspace.project_dir,
            name="jugg_e2e_custom_shared",
            compile_command="./gradlew :app:assembleDebug",
            output_apk_name="build/app/outputs/apk/debug/*.apk",
            options={
                "remoteSyncExcludePatterns": self._saved_custom_exclude,
                "remoteSyncExcludePatternsCustomized": True,
                "environmentVariables": self._saved_custom_env,
                "enableCustomApkSignScript": False,
                "customApkSignScript": self._saved_custom_sign_script,
            },
        )
        studio.client.sync_vfs()
        studio.client.sync_event("SUCCEEDED")
        saved_custom: Optional[Dict[str, Any]] = None
        import_deadline = time.monotonic() + 20.0
        while time.monotonic() < import_deadline:
            saved_custom = self._find_saved_cli_config_by_name(rc_helper, "jugg_e2e_custom_shared")
            if saved_custom is not None:
                break
            time.sleep(1.0)

        if saved_custom is None:
            # If IntelliJ SchemeManager deferred loading the new .idea/runConfigurations XML,
            # restart Studio once so RunManager loads it and IdeaCliRunConfigurationManager imports it.
            studio.stop(timeout=45.0)
            studio.start(
                self.workspace.project_dir,
                wait_e2e=True,
                wait_mcp=True,
                wait_device=True,
                device_serial=self.device.serial,
                timeout=240.0,
            )
            studio.client.sync_event("SUCCEEDED")
            reload_deadline = time.monotonic() + 30.0
            while time.monotonic() < reload_deadline:
                saved_custom = self._find_saved_cli_config_by_name(
                    rc_helper, "jugg_e2e_custom_shared"
                )
                if saved_custom is not None:
                    break
                time.sleep(1.0)

        self.assertIsNotNone(
            saved_custom,
            "CFG-05b: Expected jugg_e2e_custom_shared to be imported into CliRunConfigurationStore",
        )
        assert saved_custom is not None
        self.assertEqual(saved_custom.get("remoteSyncExcludePatterns"), self._saved_custom_exclude)
        self.assertIs(saved_custom.get("isRemoteSyncExcludePatternsCustomized"), True)
        self.assertEqual(saved_custom.get("environmentVariables"), self._saved_custom_env)
        self.assertEqual(saved_custom.get("customApkSignScript"), self._saved_custom_sign_script)

        # --- CFG-08b: Sync STARTED concurrent with target="run" + overlapping run cancellation ---
        studio.client.wait_for_device_ready(serial=self.device.serial)
        prev_task_id = studio.client.latest_run_id()
        prev_ids = {
            r.get("taskId")
            for r in (studio.client.panel_snapshot().get("recentRuns") or [])
            if isinstance(r, dict) and r.get("taskId")
        }

        studio.client.sync_event("STARTED")
        first_name = studio.client.run_configuration("run", "jugg_e2e_custom_shared")
        self.assertEqual(first_name, "jugg_e2e_custom_shared")
        time.sleep(0.5)
        studio.client.sync_event("SUCCEEDED")
        second_name = studio.client.run_configuration("run", "jugg_e2e_custom_shared")
        self.assertEqual(second_name, "jugg_e2e_custom_shared")

        summary = studio.client.wait_for_run_completion(prev_task_id=prev_task_id, timeout=360.0)
        # Task #1 is canceled by Task #2; if we observed Task #1's terminal CANCELED event before
        # Task #2 finished, continue waiting for the replacement run to complete.
        if summary.get("status") == "CANCELED":
            canceled_id = summary.get("taskId")
            summary = studio.client.wait_for_run_completion(
                prev_task_id=canceled_id,
                timeout=360.0,
            )
        final_snap = studio.client.wait_for_idle(timeout=180.0)
        self.assertIsNone(
            final_snap.get("currentTask"),
            "CFG-08b: Expected currentTask to return to None without deadlock",
        )
        self.assertNotEqual(
            summary.get("taskId"),
            prev_task_id,
            f"CFG-08b: wait_for_run_completion returned stale taskId={prev_task_id}",
        )
        self.assertEqual(
            summary.get("status"),
            "SUCCEEDED",
            f"CFG-08b: Expected final concurrent run to SUCCEED, got {summary}",
        )
        new_runs: List[Dict[str, Any]] = [
            r
            for r in (final_snap.get("recentRuns") or [])
            if isinstance(r, dict) and r.get("taskId") not in prev_ids
        ]
        self.assertTrue(
            any(r.get("status") == "SUCCEEDED" for r in new_runs),
            f"CFG-08b: Expected a newly created SUCCEEDED run after sync/cancel sequence, got {new_runs}",
        )
        dev_snap = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(dev_snap.get("kotlin"), "kotlin_v1")
        self.__class__._baseline_established = True

    def test_03_ins02_mcp01b_set01b_rem02b_bundle_mcp_settings_remote(self) -> None:
        """INS-02 / MCP-01b / SET-01b / REM-02b: Bundle install, MCP 21 tools, settings sync, remote guard."""
        studio = self._ensure_current_studio_running()
        assert self.workspace is not None

        # INS-02: Install embedded Standalone Bundle into isolated jugg_root_dir.
        self._ensure_embedded_bundle_installed()
        self.assertTrue(
            studio.installed_standalone_launcher.is_file(),
            f"INS-02: Expected installed launcher at {studio.installed_standalone_launcher}",
        )
        manifest_path = studio.jugg_root_dir / "hot_update" / "standalone_load_manifest.json"
        self.assertTrue(manifest_path.is_file(), f"INS-02: Missing manifest {manifest_path}")
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertEqual(manifest.get("managedBy"), "idea")

        # MCP-01b: Direct /jugg-mcp check — 21 capabilities, NO ssh-info, negative unknown tool call.
        assert studio.active_mcp_port is not None
        ver_resp = studio.client.mcp_jsonrpc(
            studio.active_mcp_port,
            "tools/call",
            {"name": "version", "arguments": {}},
        )
        ver_structured = _extract_mcp_structured(ver_resp)
        ver_data = ver_structured.get("data", {})
        self.assertEqual(ver_data.get("runtimeType"), "idea")
        capabilities = ver_data.get("capabilities")
        self.assertIsInstance(capabilities, list)
        assert isinstance(capabilities, list)
        self.assertEqual(
            len(capabilities),
            21,
            f"MCP-01b: Expected exactly 21 capabilities on IDEA /jugg-mcp, got {len(capabilities)}: {capabilities}",
        )
        self.assertNotIn("ssh-info", capabilities, "MCP-01b: ssh-info must NOT be exposed")

        tools_list_resp = studio.client.mcp_jsonrpc(studio.active_mcp_port, "tools/list", {})
        listed_names = [
            t.get("name")
            for t in (tools_list_resp.get("result", {}).get("tools") or [])
            if isinstance(t, dict)
        ]
        self.assertEqual(len(listed_names), 21, f"MCP-01b: tools/list mismatch: {listed_names}")
        self.assertNotIn("ssh-info", listed_names, "MCP-01b: ssh-info must NOT be in tools/list")

        # Negative: calling unregistered ssh-info must return JSON-RPC error or tool ERROR.
        ssh_info_resp = studio.client.mcp_jsonrpc(
            studio.active_mcp_port,
            "tools/call",
            {"name": "ssh-info", "arguments": {}},
        )
        has_rpc_error = "error" in ssh_info_resp
        has_tool_error = bool(ssh_info_resp.get("result", {}).get("isError")) or (
            _extract_mcp_structured(ssh_info_resp).get("status") == "ERROR"
        )
        self.assertTrue(
            has_rpc_error or has_tool_error,
            f"MCP-01b negative: expected ssh-info invocation to fail, got {ssh_info_resp}",
        )

        # SET-01b: Bidirectional CLI settings <-> IDE Control Panel model.snapshot sync.
        cli_idea = self._cli(runtime="idea", use_installed_launcher=True)
        set_true = cli_idea.settings("set", "isAlwaysRestartAppAfterDeployment", "true")
        self.assertTrue(set_true.ok, f"SET-01b CLI set true failed: {set_true.json_data}")
        studio.client.panel_refresh_settings()
        snap_after_cli = studio.client.panel_snapshot()
        self.assertIs(
            snap_after_cli.get("settings", {}).get("alwaysRestartAppAfterDeployment"),
            True,
            f"SET-01b: IDE snapshot did not reflect CLI settings set=true: {snap_after_cli.get('settings')}",
        )

        # Reverse direction: IDE panel.updateSetting -> CLI settings get.
        studio.client.panel_update_setting("ALWAYS_RESTART", False)
        get_after_ide = cli_idea.settings("get", "isAlwaysRestartAppAfterDeployment")
        self.assertTrue(get_after_ide.ok, f"SET-01b CLI get failed: {get_after_ide.json_data}")
        self.assertIs(
            get_after_ide.data.get("value"),
            False,
            f"SET-01b: CLI settings get did not reflect IDE toggle=false: {get_after_ide.json_data}",
        )

        # Negative: unknown setting key must be rejected.
        bad_setting = cli_idea.settings("set", "nonExistentJuggSettingKey", "true")
        self.assertFalse(
            bad_setting.ok,
            f"SET-01b negative: expected unknown setting key to fail, got {bad_setting.json_data}",
        )

        # REM-02b (Negative 1): Local RunConfig rejects remote-command.
        # Ensure a local RunConfig exists when test_03 runs standalone via --filter.
        _, current_cli_cfg = self._wait_for_auto_run_config(studio, timeout=180.0)
        self.assertIsNotNone(
            current_cli_cfg,
            "REM-02b precondition: expected local Jugg RunConfig before checking local remote-command reject",
        )
        local_remote_res = cli_idea.remote_command("echo hello", "e2e local reject check")
        self.assertFalse(
            local_remote_res.ok,
            f"REM-02b negative: local config must reject remote-command, got {local_remote_res.json_data}",
        )
        self.assertIn(
            "not remote",
            local_remote_res.message.lower(),
            f"REM-02b: expected 'not remote' reason, got {local_remote_res.message!r}",
        )

        # REM-02b (Negative 2): Remote RunConfig without confirm=true returns CONFIRMATION_REQUIRED.
        self._verify_ide_remote_confirmation_required()

    def _verify_ide_remote_confirmation_required(self) -> None:
        """REM-02b: Verify IDEA rejects remote-command without confirm=true with CONFIRMATION_REQUIRED."""
        # Never run two isolated Android Studio Rabbit instances concurrently on macOS:
        # stop cls.studio first so remote_studio starts cleanly as the sole isolated IDE instance.
        if self.studio is not None and self.studio.is_running():
            self.studio.stop(timeout=45.0)

        remote_ws = ProjectWorkspace.create_minimal_gradle_project(
            name="ide_remote_guard_proj",
            repo_root=self.config.repo_root,
            with_android_app=True,
            init_git=True,
            keep_dir=self.config.keep_artifacts,
        )
        remote_studio: Optional[IsolatedStudioInstance] = None
        try:
            # Note: IntelliJ BaseState XmlSerializer strips "is" prefix -> "remoteCompile".
            write_idea_jugg_run_config(
                remote_ws.project_dir,
                name="jugg_remote_only",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                options={
                    "remoteCompile": True,
                    "remoteSshUser": "e2e_user",
                    "remoteSshIp": "127.0.0.1",
                    "remoteSshPort": 22222,
                    "remoteSyncPath": "/tmp/jugg_remote_dummy",
                    "localToRemoteSyncPath": str(remote_ws.project_dir),
                    "remoteToLocalSyncPath": str(remote_ws.project_dir / "build"),
                    "syncMode": "rsync_simple",
                },
            )
            remote_studio = IsolatedStudioInstance(
                config=self.config,
                plugin_zip=self.config.require_plugin_zip(),
                name="suite1_rem02b",
                allowed_serials=[self.device.serial],
            )
            remote_studio.start(remote_ws.project_dir, wait_e2e=True, wait_mcp=True, timeout=240.0)
            remote_cli = remote_studio.make_cli_client(
                project_dir=remote_ws.project_dir,
                runtime="idea",
            )
            res = remote_cli.remote_command("echo should_require_confirm", "e2e confirm gate")
            self.assertFalse(
                res.ok,
                f"REM-02b negative: expected remote-command without confirm to fail, got {res.json_data}",
            )
            self.assertEqual(
                res.error_code,
                "CONFIRMATION_REQUIRED",
                f"REM-02b: expected errorCode=CONFIRMATION_REQUIRED on IDEA, got {res.json_data}",
            )
            req_arg = res.data.get("requiredArgument")
            self.assertEqual(
                req_arg,
                {"confirm": True},
                f"REM-02b: expected requiredArgument={{confirm: true}}, got {res.json_data}",
            )
        finally:
            if remote_studio is not None:
                remote_studio.close()
            remote_ws.close()

    def test_04_route_01_02_03_05b_state_01_02_lang04b_handoff(self) -> None:
        """ROUTE-01/02/03/05b, STATE-01/02, LANG-04b, CFG-05b reuse: Full IDE <-> Standalone handoff."""
        studio = self._ensure_current_studio_running()
        assert self.workspace is not None
        self._ensure_embedded_bundle_installed()
        # Ensure a Jugg RunConfig is ready even when test_04 runs standalone via --filter.
        _, current_cli_cfg = self._wait_for_auto_run_config(studio, timeout=180.0)
        self.assertIsNotNone(
            current_cli_cfg,
            "test_04 precondition: expected Jugg RunConfig before establishing STATE-01 baseline",
        )

        # Independent --config files per client (no clobbering across auto / idea / standalone).
        cli_auto = self._cli(runtime=None, use_installed_launcher=True)
        cli_idea = self._cli(runtime="idea", use_installed_launcher=True)
        cli_sa = self._cli(runtime="standalone", use_installed_launcher=True)

        # Always establish an independent Gradle baseline for the active clean configuration so
        # earlier tests (e.g. test_02 switching RunConfig) cannot force V1 to fall back to Gradle.
        base_res = cli_auto.gradle_build(timeout=360)
        self.assertTrue(base_res.ok, f"STATE-01 baseline gradle-build failed: {base_res.json_data}")
        self.__class__._baseline_established = True

        try:
            # --- STATE-01 Step 1: IDEA deploys V1 ---
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                'fun getValue(): String = "kotlin_ide_v1"',
            )
            v1_res = cli_auto.deploy(timeout=180)
            self._assert_incremental_deploy_cli_ok(v1_res, "STATE-01 V1 via auto->IDEA")
            snap_v1 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_v1.get("kotlin"), "kotlin_ide_v1")

            # --- ROUTE-01 / ROUTE-02: Start Standalone daemon alongside IDEA ---
            sa_status = cli_sa.status(timeout=90)
            self.assertTrue(sa_status.ok, f"ROUTE-02 --runtime standalone status failed: {sa_status.json_data}")
            self.assertTrue(
                studio.active_lease_pids("standalone"),
                "Expected live standalone process lease alongside IDEA",
            )
            self.assertTrue(
                studio.active_lease_pids("idea"),
                "Expected live idea process lease alongside Standalone",
            )

            # ROUTE-01: With both IDEA and Standalone alive (even after cli_sa.status() wrote
            # Standalone's port to <cacheDir>/port), auto-routing MUST prefer IDEA:
            # 1) Project-scoped version (pass project_dir explicitly because JuggClient omits
            #    --project-dir for 'version', and otherwise jugglib resolves caller cwd=jugg_f2
            #    as an unowned Gradle project and intentionally falls back to Standalone).
            auto_ver = cli_auto.version(project_dir=self.workspace.project_dir, timeout=30)
            self.assertTrue(auto_ver.ok, f"ROUTE-01 auto version (project-scoped) failed: {auto_ver.json_data}")
            self.assertEqual(
                auto_ver.data.get("runtimeType"),
                "idea",
                f"ROUTE-01: project-scoped auto-routing must prioritize IDEA when both runtimes coexist: {auto_ver.json_data}",
            )
            # 2) Global version outside any Gradle project directory must ALSO prefer IDEA.
            with tempfile.TemporaryDirectory(prefix="jugg_e2e_nongradle_") as non_gradle_cwd:
                auto_ver_global = cli_auto.version(project_dir=None, cwd=non_gradle_cwd, timeout=30)
                self.assertTrue(
                    auto_ver_global.ok,
                    f"ROUTE-01 auto version (non-Gradle global cwd) failed: {auto_ver_global.json_data}",
                )
                self.assertEqual(
                    auto_ver_global.data.get("runtimeType"),
                    "idea",
                    f"ROUTE-01: global auto version outside Gradle dir must prioritize IDEA: {auto_ver_global.json_data}",
                )
            # 3) Project-scoped auto status routes cleanly to IDEA while Standalone is alive.
            auto_status = cli_auto.status(timeout=60)
            self.assertTrue(auto_status.ok, f"ROUTE-01 auto status failed: {auto_status.json_data}")
            self.assertIs(
                auto_status.data.get("hasBeenFullCompiled"),
                True,
                f"ROUTE-01: expected parent project hasBeenFullCompiled=True, got {auto_status.json_data}",
            )

            # ROUTE-02: Explicit --runtime standalone / idea switches deterministically.
            sa_ver = cli_sa.version(project_dir=self.workspace.project_dir, timeout=30)
            self.assertTrue(sa_ver.ok)
            self.assertEqual(sa_ver.data.get("runtimeType"), "standalone")
            idea_ver = cli_idea.version(project_dir=self.workspace.project_dir, timeout=30)
            self.assertTrue(idea_ver.ok)
            self.assertEqual(idea_ver.data.get("runtimeType"), "idea")

            # ROUTE-03: Nested independent Gradle subproject invoked via cwd (NO --project-dir!)
            # must NOT be mis-captured by parent IDEA (exercises allow_parent_project=False).
            self.__class__.nested_workspace = ProjectWorkspace.create_minimal_gradle_project(
                name="nested_independent_app",
                repo_root=self.config.repo_root,
                with_android_app=True,
                init_git=True,
                base_dir=self.workspace.project_dir,
                keep_dir=self.config.keep_artifacts,
            )
            nested_dir = self.__class__.nested_workspace.project_dir
            try:
                nested_status = cli_auto.status(project_dir=None, cwd=nested_dir, timeout=60)
                self.assertTrue(
                    nested_status.ok,
                    f"ROUTE-03: nested project status (via cwd without --project-dir) failed: {nested_status.json_data}",
                )
                # `jugg status` has no projectDir field; verify nested project state differs from
                # compiled parent (hasBeenFullCompiled=False), auto-version routes to standalone,
                # and list-projects registers nested_dir on Standalone only (never on parent IDEA).
                self.assertIs(
                    nested_status.data.get("hasBeenFullCompiled"),
                    False,
                    f"ROUTE-03: nested uncompiled subproject must report hasBeenFullCompiled=False "
                    f"(not parent's compiled state): {nested_status.json_data}",
                )
                nested_ver = cli_auto.version(project_dir=None, cwd=nested_dir, timeout=30)
                self.assertTrue(nested_ver.ok, f"ROUTE-03 nested auto version failed: {nested_ver.json_data}")
                self.assertEqual(
                    nested_ver.data.get("runtimeType"),
                    "standalone",
                    f"ROUTE-03: nested subproject must route to standalone, not parent IDEA: {nested_ver.json_data}",
                )

                assert studio.active_mcp_port is not None
                nested_norm = _norm_project_path(nested_dir)
                idea_projects_resp = studio.client.mcp_jsonrpc(
                    studio.active_mcp_port,
                    "tools/call",
                    {"name": "list-projects", "arguments": {}},
                )
                idea_projects = [
                    _norm_project_path(item["projectDir"])
                    for item in (_extract_mcp_structured(idea_projects_resp).get("data", {}).get("projects") or [])
                    if isinstance(item, dict) and item.get("projectDir")
                ]
                self.assertNotIn(
                    nested_norm,
                    idea_projects,
                    f"ROUTE-03: parent IDEA must NOT register nested subproject {nested_dir}: {idea_projects}",
                )

                sa_projects: Optional[List[str]] = None
                start_p, end_p = studio.mcp_port_range
                for port in range(start_p, end_p + 1):
                    if port == studio.active_mcp_port:
                        continue
                    try:
                        v_resp = studio.client.mcp_jsonrpc(
                            port,
                            "tools/call",
                            {"name": "version", "arguments": {}},
                            timeout=3.0,
                        )
                        if _extract_mcp_structured(v_resp).get("data", {}).get("runtimeType") == "standalone":
                            lp_resp = studio.client.mcp_jsonrpc(
                                port,
                                "tools/call",
                                {"name": "list-projects", "arguments": {}},
                                timeout=5.0,
                            )
                            sa_projects = [
                                _norm_project_path(item["projectDir"])
                                for item in (_extract_mcp_structured(lp_resp).get("data", {}).get("projects") or [])
                                if isinstance(item, dict) and item.get("projectDir")
                            ]
                            break
                    except Exception:
                        continue
                self.assertIsNotNone(
                    sa_projects,
                    f"ROUTE-03: could not locate live Standalone MCP port in {studio.mcp_port_range}",
                )
                assert sa_projects is not None
                self.assertIn(
                    nested_norm,
                    sa_projects,
                    f"ROUTE-03: Standalone list-projects must contain nested subproject {nested_dir}: {sa_projects}",
                )
            finally:
                # Remove nested subproject dir from parent repo before STATE-01 V2 so untracked
                # nested build.gradle/settings.gradle never trigger a build-file fallback.
                if self.__class__.nested_workspace is not None:
                    self.__class__.nested_workspace.close()
                    self.__class__.nested_workspace = None
                shutil.rmtree(str(nested_dir), ignore_errors=True)

            # --- ROUTE-05b + CFG-05b + STATE-01 Step 2 + LANG-04b: Close IDE -> Standalone takeover ---
            studio.stop(timeout=45.0)
            self.assertFalse(studio.is_running(), "Expected isolated Android Studio to be stopped")

            # Negative (ROUTE-05b): --runtime idea MUST fail explicitly while IDE is closed.
            idea_while_closed = cli_idea.status(timeout=30)
            self.assertFalse(
                idea_while_closed.ok,
                f"ROUTE-05b negative: --runtime idea must fail when IDE is stopped, got {idea_while_closed.json_data}",
            )

            # CFG-05b: Confirm IDEA-saved RunConfig remains readable on disk for Standalone.
            rc_helper = CliRunConfigurationHelper(self.workspace.project_dir)
            saved_after_close = rc_helper.load_current()
            self.assertIsNotNone(saved_after_close, "CFG-05b: current RunConfig missing after IDE close")

            # Mutate Kotlin probe (V2) AND DataBinding activity/layout (LANG-04b).
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_ide_v1"',
                'fun getValue(): String = "kotlin_standalone_v2"',
            )
            self.workspace.replace_text(
                DB_KOTLIN_ACTIVITY_REL,
                'binding.user = User("John", 44)',
                'binding.user = User("StandaloneDB_V2", 55)',
            )
            self.workspace.replace_text(
                DB_KOTLIN_LAYOUT_REL,
                'android:text="@{user.name}"',
                'android:text="@{`DB:` + user.name}"',
            )

            # Auto-routed deploy (NO --runtime flag) MUST seamlessly switch to Standalone.
            auto_ver_closed = cli_auto.version(project_dir=self.workspace.project_dir, timeout=30)
            self.assertTrue(auto_ver_closed.ok)
            self.assertEqual(auto_ver_closed.data.get("runtimeType"), "standalone")

            v2_res = cli_auto.deploy(timeout=240)
            self._assert_incremental_deploy_cli_ok(v2_res, "STATE-01 V2 + LANG-04b via Standalone")

            # Real device verification for BOTH probe and DataBinding UI!
            snap_v2 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_v2.get("kotlin"), "kotlin_standalone_v2")
            self.device.start_activity(DB_KOTLIN_COMPONENT, wait=True, check=True)
            time.sleep(1.0)
            db_ui_xml = dump_uiautomator_xml(self.device)
            self.assertIn(
                "DB:StandaloneDB_V2",
                db_ui_xml,
                "LANG-04b: Expected updated DataBinding text 'DB:StandaloneDB_V2' on device UI",
            )
            self.assertIn(
                "55",
                db_ui_xml,
                "LANG-04b: Expected updated DataBinding age '55' on device UI",
            )

            # --- ROUTE-05b resume + STATE-01 Step 3: Reopen IDE -> return to IDEA -> deploy V3 ---
            studio.start(
                self.workspace.project_dir,
                wait_e2e=True,
                wait_mcp=True,
                wait_device=True,
                device_serial=self.device.serial,
                timeout=240.0,
            )
            auto_ver_reopened = cli_auto.version(project_dir=self.workspace.project_dir, timeout=30)
            self.assertTrue(auto_ver_reopened.ok)
            self.assertEqual(
                auto_ver_reopened.data.get("runtimeType"),
                "idea",
                f"ROUTE-05b: auto-routing must return to IDEA after reopening IDE: {auto_ver_reopened.json_data}",
            )

            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_standalone_v2"',
                'fun getValue(): String = "kotlin_ide_v3"',
            )
            v3_res = cli_auto.deploy(timeout=180)
            self._assert_incremental_deploy_cli_ok(v3_res, "STATE-01 V3 back on IDEA")
            snap_v3 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_v3.get("kotlin"), "kotlin_ide_v3")

            # On a freshly restarted IDEA process, startup recoverDeployContext() consumes the
            # ownership change and recovers from disk (JuggManager.kt:398-431) without Gradle fallback.
            logs_after_v3 = read_combined_jugg_logs(self.workspace.project_dir, studio)
            self.assertIn(
                "Deploy history recover successfully",
                logs_after_v3,
                "STATE-01: Expected startup disk recovery log 'Deploy history recover successfully' in Jugg logs",
            )

            # --- STATE-02: Standalone full gradle-build -> live IDEA direct incremental deploy ---
            sa_full = cli_sa.gradle_build(timeout=360)
            self.assertTrue(sa_full.ok, f"STATE-02 Standalone gradle-build failed: {sa_full.json_data}")

            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_ide_after_sa_full";',
            )
            ownership_marker = (
                "Recovering project state after runtime ownership changed: standalone -> idea"
            )
            prev_switch_count = read_combined_jugg_logs(
                self.workspace.project_dir, studio
            ).count(ownership_marker)

            ide_inc = cli_idea.deploy(timeout=180)
            self._assert_incremental_deploy_cli_ok(
                ide_inc,
                "STATE-02 IDEA incremental deploy after Standalone full build",
            )
            # In an already-running IDEA, taking ownership back from Standalone invokes
            # JuggManager.recoverAfterRuntimeOwnerChange() (JuggManager.kt:434-452).
            logs_after_state02 = read_combined_jugg_logs(self.workspace.project_dir, studio)
            self.assertGreater(
                logs_after_state02.count(ownership_marker),
                prev_switch_count,
                f"STATE-02: Expected live IDEA ownership switch log {ownership_marker!r} "
                f"to advance after cli_idea.deploy() (prev={prev_switch_count})",
            )
            snap_state02 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_state02.get("java"), "java_ide_after_sa_full")
            self.assertEqual(snap_state02.get("kotlin"), "kotlin_ide_v3")
        finally:
            self.workspace.restore_sources()
