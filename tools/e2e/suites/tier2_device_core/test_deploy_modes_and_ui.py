"""Tier 2 E2E suite: deploy modes, UI inspection/interaction, wait-logs, settings, and downgrade."""

from __future__ import annotations

import json
from pathlib import Path
import subprocess
import sys
import time
from typing import Optional, Tuple

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
    DeviceManager,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    MCP_TEST_ACTIVITY,
    PROBE_ACTIVITY,
    PROBE_LOG_TAG,
    assert_incremental_deploy_ok,
    launch_probe_and_read_snapshot,
    read_next_probe_snapshot,
    resolve_tier2_device,
    wait_device_clock_past,
)

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
APP_BUILD_GRADLE_REL = "app/build.gradle"


def _cleanup_proc(
    proc: Optional[subprocess.Popen],
    timeout_s: float = 35.0,
) -> Tuple[Optional[int], str, str]:
    """Wait for an asynchronous CLI subprocess to finish, killing on timeout."""
    if proc is None:
        return None, "", ""
    try:
        stdout, stderr = proc.communicate(timeout=timeout_s)
        return proc.returncode, stdout or "", stderr or ""
    except subprocess.TimeoutExpired:
        proc.kill()
        stdout, stderr = proc.communicate(timeout=10.0)
        return proc.returncode, stdout or "", stderr or ""


class TestDeployModesAndUi(E2eTestCase):
    """Verify devices, activity-stack, UI tools, wait-logs, hot-reload vs restart, settings, and downgrade."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    baseline_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        cls.workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
            cls.device.uninstall(APP_PACKAGE)
            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_deploy_modes_and_ui")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )

            cls.baseline_result = cls.client.gradle_build(timeout=600)
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.is_deploy_success is not True
            ):
                raise RuntimeError(
                    "Baseline gradle-build failed in setUpClass: "
                    f"rc={cls.baseline_result.returncode}, "
                    f"message={cls.baseline_result.message!r}\n"
                    f"STDOUT:\n{cls.baseline_result.stdout}\n"
                    f"STDERR:\n{cls.baseline_result.stderr}"
                )
        except BaseException:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=(
                        cls.workspace.project_dir if cls.workspace is not None else None
                    ),
                )
            except Exception:
                pass
            try:
                if cls.worker is not None:
                    try:
                        cls.worker.stop(timeout=30)
                    finally:
                        cls.worker.close()
            finally:
                try:
                    if cls.workspace is not None:
                        cls.workspace.close()
                finally:
                    if cls.device_manager is not None:
                        cls.device_manager.stop_started_emulators()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if getattr(cls, "worker", None) is not None:
                try:
                    cls.worker.stop(timeout=30)
                finally:
                    cls.worker.close()
        finally:
            try:
                if getattr(cls, "workspace", None) is not None:
                    cls.workspace.close()
            finally:
                try:
                    if getattr(cls, "device_manager", None) is not None:
                        cls.device_manager.stop_started_emulators()
                finally:
                    super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def _restore_and_sync_baseline(self, context: str) -> None:
        exc_in_flight = sys.exc_info()[0] is not None
        try:
            self.workspace.restore_sources()
            refresh = self.client.status(refresh_changes=True, timeout=60)
            if not exc_in_flight:
                self.assert_cli_ok(refresh, f"{context}: post-restore status")
            res = self.client.deploy(timeout=240)
            if not exc_in_flight:
                assert_incremental_deploy_ok(
                    self,
                    res,
                    allow_noop=True,
                    context=f"{context}: restore sync",
                )
        except Exception:
            if not exc_in_flight:
                raise

    def _extract_inspect_value(self, result: CliResult, expr: str) -> str:
        self.assert_cli_ok(result, f"view-inspect {expr}")
        values = result.data.get("values")
        self.assertIsInstance(values, list, f"Expected values list in {result.json_data}")
        for item in values:
            if isinstance(item, dict) and item.get("expression") == expr:
                self.assertNotIn(
                    "error",
                    item,
                    f"Unexpected error evaluating {expr!r}: {item}",
                )
                return str(item.get("value", ""))
        self.fail(f"Expression {expr!r} missing from view-inspect result: {result.json_data}")
        return ""

    def _wait_top_activity_contains(
        self,
        fragment: str,
        timeout_s: float = 15.0,
    ) -> CliResult:
        deadline = time.monotonic() + timeout_s
        last: Optional[CliResult] = None
        while True:
            res = self.client.activity_stack(timeout=30)
            last = res
            if res.ok:
                top = str(res.data.get("topActivity", ""))
                if fragment in top:
                    return res
            if time.monotonic() >= deadline:
                self.fail(
                    f"Timed out waiting for topActivity containing {fragment!r}; "
                    f"last={last.json_data if last else None}"
                )
            time.sleep(0.5)

    def test_01_devices_and_activity_stack(self) -> None:
        """Verify `jugg devices` reports the emulator online and `jugg activity-stack` tracks top Activity."""
        devices_res = self.client.devices(timeout=60)
        self.assert_cli_ok(devices_res, "jugg devices")
        devices_list = devices_res.data.get("devices")
        self.assertIsInstance(devices_list, list)
        matching = [
            d for d in devices_list
            if isinstance(d, dict) and d.get("serial") == self.device.serial
        ]
        self.assertEqual(
            len(matching),
            1,
            f"Expected target serial {self.device.serial!r} in devices list: {devices_list}",
        )
        self.assertIs(matching[0].get("isOnline"), True)

        launch_probe_and_read_snapshot(self.device)
        stack_res = self._wait_top_activity_contains("E2eProbeActivity")
        top_activity = str(stack_res.data.get("topActivity", ""))
        self.assertIn("E2eProbeActivity", top_activity)
        activities = stack_res.data.get("activities")
        self.assertIsInstance(activities, list)
        self.assertGreater(len(activities), 0)
        self.assertIn("E2eProbeActivity", str(activities[0]))
        dump_file = Path(str(stack_res.data.get("dumpFile", "")))
        self.assertTrue(dump_file.is_file(), f"Missing activity-stack dumpFile: {stack_res.json_data}")

    def test_02_ui_layout_dump_locate_inspect_and_tap(self) -> None:
        """Verify layout-dump modes, view-locate options, view-inspect, element/coord tap, and swipe."""
        self.device.wake_and_unlock()
        self.device.start_activity(MCP_TEST_ACTIVITY, wait=True, check=True)
        self._wait_top_activity_contains("McpTestActivity")

        # 1. layout-dump variants.
        for label, dump_kwargs, expected_mode in (
            ("default_interaction", {}, "interaction"),
            ("ui_mode", {"mode": "ui"}, "ui"),
            ("ui_include_gone", {"mode": "ui", "include_gone": True}, "ui"),
            ("all_windows", {"all_windows": True}, "interaction"),
        ):
            with self.subTest(layout_dump=label):
                dump_res = self.client.layout_dump(timeout=30, **dump_kwargs)
                self.assert_cli_ok(dump_res, f"layout-dump {label}")
                file_path = Path(str(dump_res.data.get("file", "")))
                self.assertTrue(file_path.is_file(), f"Missing layout-dump file for {label}: {dump_res.json_data}")
                parsed = json.loads(file_path.read_text(encoding="utf-8"))
                self.assertIsInstance(parsed, dict)
                self.assertEqual(parsed.get("mode"), expected_mode)
                self.assertIn("windows", parsed)

        # 2. view-locate: unique match has top-level bounds.
        unique_loc = self.client.view_locate(text="Unique MCP Target", timeout=30)
        self.assert_cli_ok(unique_loc, "view-locate unique")
        self.assertEqual(unique_loc.data.get("matchCount"), 1)
        self.assertIn("bounds", unique_loc.data)
        self.assertIn("position", unique_loc.data)
        self.assertIn("size", unique_loc.data)

        # 3. view-locate: multi-match omits top-level bounds and honors --max-results.
        multi_loc = self.client.view_locate(text="Repeat Tap Target", timeout=30)
        self.assert_cli_ok(multi_loc, "view-locate multi")
        self.assertEqual(multi_loc.data.get("matchCount"), 2)
        self.assertNotIn("bounds", multi_loc.data)

        max1_loc = self.client.view_locate(
            text="Repeat Tap Target",
            max_results=1,
            timeout=30,
        )
        self.assert_cli_ok(max1_loc, "view-locate max-results=1")
        self.assertEqual(max1_loc.data.get("matchCount"), 2)
        self.assertEqual(max1_loc.data.get("returnedCount"), 1)
        self.assertIs(max1_loc.data.get("truncated"), True)

        # 4. view-locate: --visible-only false exposes invisible button.
        vis_true = self.client.view_locate(
            text="Visibility Tap Target",
            visible_only=True,
            timeout=30,
        )
        self.assert_cli_ok(vis_true, "view-locate visible-only=true")
        self.assertEqual(vis_true.data.get("matchCount"), 1)

        vis_false = self.client.view_locate(
            text="Visibility Tap Target",
            visible_only=False,
            timeout=30,
        )
        self.assert_cli_ok(vis_false, "view-locate visible-only=false")
        self.assertEqual(vis_false.data.get("matchCount"), 2)

        # 5. view-inspect: evaluate read-only expressions.
        inspect_res = self.client.view_inspect(
            "text",
            "visibility",
            "isEnabled",
            resource_id="btn_mcp_unique_text",
            timeout=30,
        )
        self.assertEqual(self._extract_inspect_value(inspect_res, "text"), "Unique MCP Target")
        self.assertEqual(self._extract_inspect_value(inspect_res, "visibility"), "0")
        self.assertEqual(self._extract_inspect_value(inspect_res, "isEnabled"), "true")

        # 6. tap element mode -> verify tv_mcp_action_state updates.
        tap_elem = self.client.tap(text="Unique MCP Target", timeout=30)
        self.assert_cli_ok(tap_elem, "tap element mode")
        state_after_elem = self.client.view_inspect(
            "text",
            resource_id="tv_mcp_action_state",
            timeout=30,
        )
        self.assertEqual(
            self._extract_inspect_value(state_after_elem, "text"),
            "Clicked: Unique MCP Target",
        )

        # 7. tap coordinate mode (--x --y --unit px) on btn_mcp_resource_target.
        res_loc = self.client.view_locate(resource_id="btn_mcp_resource_target", timeout=30)
        self.assert_cli_ok(res_loc, "locate btn_mcp_resource_target")
        bounds = res_loc.data.get("bounds")
        self.assertIsInstance(bounds, list)
        self.assertEqual(len(bounds), 4)
        density = float(inspect_res.data.get("density") or 1.0)
        center_px_x = int(round(((float(bounds[0]) + float(bounds[2])) / 2.0) * density))
        center_px_y = int(round(((float(bounds[1]) + float(bounds[3])) / 2.0) * density))

        tap_coord = self.client.tap(x=center_px_x, y=center_px_y, unit="px", timeout=30)
        self.assert_cli_ok(tap_coord, "tap coordinate mode px")
        state_after_coord = self.client.view_inspect(
            "text",
            resource_id="tv_mcp_action_state",
            timeout=30,
        )
        self.assertEqual(
            self._extract_inspect_value(state_after_coord, "text"),
            "Clicked: Resource Tap Target",
        )

        # 8. tap swipe mode with percent coordinates.
        swipe_res = self.client.tap(
            action="swipe",
            x_percent=0.5,
            y_percent=0.75,
            end_x_percent=0.5,
            end_y_percent=0.25,
            duration=300,
            timeout=30,
        )
        self.assert_cli_ok(swipe_res, "tap swipe percent mode")

    def test_03_wait_logs_marker_timeout_and_crash(self) -> None:
        """Verify `wait-logs` stops on marker match, timeout, and triggered app crash."""
        # Reset deploy/restart timestamp baseline so wait-logs inspects fresh logs.
        restart_res = self.client.restart(timeout=60)
        self.assert_cli_ok(restart_res, "restart before wait-logs")
        wait_device_clock_past(self.device, time.time())

        # 1. Marker match.
        self.device.wake_and_unlock()
        self.device.start_activity(PROBE_ACTIVITY, wait=True, check=True)
        marker_res = self.client.wait_logs(
            "PROBE_SNAPSHOT",
            tags=PROBE_LOG_TAG,
            timeout_ms=15000,
            timeout=30,
        )
        self.assert_cli_ok(marker_res, "wait-logs marker match")
        self.assertEqual(
            marker_res.data.get("stopReason"),
            "marker",
            f"Expected stopReason='marker', got {marker_res.json_data}",
        )
        self.assertIn("PROBE_SNAPSHOT", str(marker_res.data.get("logs", "")))

        # 2. Timeout without matching marker.
        timeout_res = self.client.wait_logs(
            "NEVER_EMITTED_XYZ_999",
            tags=PROBE_LOG_TAG,
            timeout_ms=3000,
            timeout=20,
        )
        self.assert_cli_ok(timeout_res, "wait-logs timeout")
        self.assertEqual(
            timeout_res.data.get("stopReason"),
            "timeout",
            f"Expected stopReason='timeout', got {timeout_res.json_data}",
        )

        # 3. Crash detection while wait-logs is listening.
        # Project-scoped MCP calls serialize behind an active blocking wait-logs call,
        # and element-mode tap wraps performClick() inside the ViewHierarchy handler.
        # Locate btn_e2e_crash beforehand and simulate a user touch via `adb shell input tap`
        # while wait-logs streams logcat so Android dispatches a real uncaught crash.
        self.assert_cli_ok(self.client.restart(timeout=60), "restart before crash wait-logs")
        wait_device_clock_past(self.device, time.time())
        # Force-stop so MainActivity is not left underneath E2eProbeActivity in the task
        # stack (otherwise Android auto-respawns MainActivity immediately after the crash).
        self.device.force_stop(APP_PACKAGE)
        launch_probe_and_read_snapshot(self.device)
        self._wait_top_activity_contains("E2eProbeActivity")

        crash_btn_loc = self.client.view_locate(resource_id="btn_e2e_crash", timeout=30)
        self.assert_cli_ok(crash_btn_loc, "locate btn_e2e_crash")
        crash_bounds = crash_btn_loc.data.get("bounds")
        self.assertIsInstance(crash_bounds, list)
        self.assertEqual(len(crash_bounds), 4)
        crash_inspect = self.client.view_inspect("text", resource_id="btn_e2e_crash", timeout=30)
        self.assert_cli_ok(crash_inspect, "inspect btn_e2e_crash density")
        crash_density = float(crash_inspect.data.get("density") or 1.0)
        crash_px_x = int(
            round(((float(crash_bounds[0]) + float(crash_bounds[2])) / 2.0) * crash_density)
        )
        crash_px_y = int(
            round(((float(crash_bounds[1]) + float(crash_bounds[3])) / 2.0) * crash_density)
        )

        proc: Optional[subprocess.Popen] = None
        try:
            proc = self.client.spawn(
                "wait-logs",
                "--marker",
                "NEVER_EMITTED_CRASH_GUARD_999",
                "--timeout-ms",
                "20000",
            )
            # Give wait-logs time to attach its streaming logcat reader.
            time.sleep(2.0)

            tap_proc = self.device.shell(
                ["input", "tap", str(crash_px_x), str(crash_px_y)],
                timeout=15,
                check=False,
            )
            self.record_artifact_text(
                "crash_tap_result.txt",
                f"rc={tap_proc.returncode}\nstdout={tap_proc.stdout}\nstderr={tap_proc.stderr}\n",
            )

            rc, stdout, stderr = _cleanup_proc(proc, timeout_s=30.0)
            proc = None
            self.assertEqual(rc, 0, f"wait-logs crash exited {rc}: stdout={stdout}\nstderr={stderr}")
            parsed = json.loads(stdout)
            data = parsed.get("data") if isinstance(parsed, dict) else {}
            self.assertEqual(
                data.get("stopReason"),
                "crash",
                f"Expected wait-logs stopReason='crash', got {parsed}",
            )
            self.assertIn(
                "IllegalStateException",
                str(data.get("logs", "")),
                f"Expected crash exception in wait-logs output: {parsed}",
            )
        finally:
            if proc is not None:
                _cleanup_proc(proc, timeout_s=10.0)

    def test_04_hot_reload_vs_always_restart_and_restart_and_clean_reinstall(self) -> None:
        """Verify deploy always-restart false vs true, `jugg restart`, and `jugg clean-reinstall`."""
        try:
            # Start from clean app state (pref=0, mem=0).
            clean_start = self.client.clean_reinstall(timeout=240)
            self.assert_cli_ok(clean_start, "initial clean-reinstall")

            snap0 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap0.get("mem"), "0")
            self.assertEqual(snap0.get("pref"), "0")

            # Increment counters once -> mem=1, pref=1.
            self.assert_cli_ok(
                self.client.tap(resource_id="btn_e2e_increment", timeout=30),
                "tap btn_e2e_increment #1",
            )
            snap1 = read_next_probe_snapshot(self.device, prev_snapshot=snap0)
            self.assertEqual(snap1.get("mem"), "1")
            self.assertEqual(snap1.get("pref"), "1")
            pid1 = int(snap1["pid"])

            # Deploy Java body edit with --always-restart-app false (hot-reload eligible).
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_hot_v2";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "hot-reload status",
            )
            hot_res = self.client.deploy(always_restart_app=False, timeout=240)
            assert_incremental_deploy_ok(
                self,
                hot_res,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy --always-restart-app false",
            )

            # Re-render probe state; hot-reload preserves the same process (pid1) and mem counter.
            snap_hot = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_hot.get("java"), "java_hot_v2")
            self.assertEqual(snap_hot.get("pref"), "1")
            pid_after_hot = int(snap_hot["pid"])
            self.assertEqual(
                pid_after_hot,
                pid1,
                f"Expected --always-restart-app false to keep process PID {pid1}, got snapshot={snap_hot}",
            )
            self.assertEqual(
                int(snap_hot["mem"]),
                1,
                f"Expected in-memory counter mem=1 preserved on hot reload: {snap_hot}",
            )

            # Deploy another Java edit with --always-restart-app true -> forces new PID and mem=0.
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_hot_v2";',
                'return "java_restart_v3";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "always-restart status",
            )
            restart_deploy = self.client.deploy(always_restart_app=True, timeout=240)
            assert_incremental_deploy_ok(
                self,
                restart_deploy,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy --always-restart-app true",
            )

            snap_restart_deploy = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_restart_deploy.get("java"), "java_restart_v3")
            self.assertEqual(snap_restart_deploy.get("mem"), "0")
            self.assertEqual(snap_restart_deploy.get("pref"), "1")
            pid_after_restart_deploy = int(snap_restart_deploy["pid"])
            self.assertNotEqual(
                pid_after_restart_deploy,
                pid_after_hot,
                "Expected --always-restart-app true to launch a new process PID",
            )

            # Increment to pref=2, then invoke `jugg restart` -> new PID, mem=0, pref=2 preserved.
            self.assert_cli_ok(
                self.client.tap(resource_id="btn_e2e_increment", timeout=30),
                "tap btn_e2e_increment #2",
            )
            snap_pref2 = read_next_probe_snapshot(self.device, prev_snapshot=snap_restart_deploy)
            self.assertEqual(snap_pref2.get("pref"), "2")
            pid_before_restart_cmd = int(snap_pref2["pid"])

            restart_cmd = self.client.restart(timeout=60)
            self.assert_cli_ok(restart_cmd, "jugg restart")
            snap_after_restart_cmd = launch_probe_and_read_snapshot(self.device)
            self.assertNotEqual(
                int(snap_after_restart_cmd["pid"]),
                pid_before_restart_cmd,
                "Expected `jugg restart` to launch a new process PID",
            )
            self.assertEqual(snap_after_restart_cmd.get("mem"), "0")
            self.assertEqual(snap_after_restart_cmd.get("pref"), "2")

            # Invoke `jugg clean-reinstall` -> clears SharedPreferences (pref=0).
            clean_end = self.client.clean_reinstall(timeout=240)
            self.assert_cli_ok(clean_end, "jugg clean-reinstall")
            self.assertIs(clean_end.is_deploy_success, True)
            snap_clean = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_clean.get("pref"), "0")
            self.assertEqual(snap_clean.get("mem"), "0")
        finally:
            self._restore_and_sync_baseline("test_04_deploy_modes")

    def test_05_quick_deploy_settings_toggle(self) -> None:
        """Verify toggling `isEnableDirectOverlayDeploy` succeeds in both modes and resets cleanly."""
        self.addCleanup(
            lambda: self.client.settings("reset", "isEnableDirectOverlayDeploy", timeout=30)
        )
        try:
            # Mode 1: disable direct overlay quick deploy.
            set_false = self.client.settings(
                "set",
                "isEnableDirectOverlayDeploy",
                "false",
                timeout=30,
            )
            self.assert_cli_ok(set_false, "settings set isEnableDirectOverlayDeploy false")
            self.assertIs(set_false.data.get("value"), False)

            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_quick_off";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "quick deploy off status",
            )
            res_off = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_off,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy with isEnableDirectOverlayDeploy=false",
            )
            snap_off = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_off.get("java"), "java_quick_off")

            # Mode 2: re-enable direct overlay quick deploy.
            set_true = self.client.settings(
                "set",
                "isEnableDirectOverlayDeploy",
                "true",
                timeout=30,
            )
            self.assert_cli_ok(set_true, "settings set isEnableDirectOverlayDeploy true")
            self.assertIs(set_true.data.get("value"), True)

            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_quick_off";',
                'return "java_quick_on";',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "quick deploy on status",
            )
            res_on = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_on,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy with isEnableDirectOverlayDeploy=true",
            )
            snap_on = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_on.get("java"), "java_quick_on")

            # Reset setting back to default.
            reset_res = self.client.settings(
                "reset",
                "isEnableDirectOverlayDeploy",
                timeout=30,
            )
            self.assert_cli_ok(reset_res, "settings reset isEnableDirectOverlayDeploy")
        finally:
            self._restore_and_sync_baseline("test_05_settings_toggle")

    def test_06_version_downgrade_auto_reinstall(self) -> None:
        """Verify CLI gradle-build automatically authorizes uninstall+reinstall on versionCode downgrade."""
        try:
            # Bump versionCode from 1 -> 2 and install via gradle-build.
            self.workspace.replace_text(
                APP_BUILD_GRADLE_REL,
                "versionCode 1",
                "versionCode 2",
                count=1,
            )
            upgrade_res = self.client.gradle_build(timeout=600)
            self.assert_cli_ok(upgrade_res, "gradle-build versionCode 2")
            self.assertIs(upgrade_res.is_compile_success, True)
            self.assertIs(upgrade_res.is_deploy_success, True)
            self.assertEqual(
                self.device.get_version_code(APP_PACKAGE),
                2,
                "Expected installed versionCode to be 2 after upgrade build",
            )

            # Persist pref=1 so we can prove auto uninstall+reinstall clears app data on downgrade.
            snap_v2_init = launch_probe_and_read_snapshot(self.device)
            self.assert_cli_ok(
                self.client.tap(resource_id="btn_e2e_increment", timeout=30),
                "tap btn_e2e_increment on versionCode 2",
            )
            snap_v2 = read_next_probe_snapshot(self.device, prev_snapshot=snap_v2_init)
            self.assertEqual(snap_v2.get("pref"), "1")

            # Restore versionCode back to 1 and run gradle-build -> must auto uninstall+reinstall.
            self.workspace.restore_sources()
            downgrade_res = self.client.gradle_build(timeout=600)
            self.assert_cli_ok(downgrade_res, "gradle-build versionCode 1 downgrade")
            self.assertIs(downgrade_res.is_compile_success, True)
            self.assertIs(downgrade_res.is_deploy_success, True)
            self.assertEqual(
                self.device.get_version_code(APP_PACKAGE),
                1,
                "Expected installed versionCode to be 1 after auto downgrade reinstall",
            )

            snap_v1 = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap_v1.get("pref"),
                "0",
                f"Expected app data cleared (pref=0) by auto downgrade reinstall: {snap_v1}",
            )
        finally:
            self.workspace.restore_sources()
