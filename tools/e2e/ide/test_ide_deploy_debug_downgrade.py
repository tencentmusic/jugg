"""IDE E2E Suite 2: Run/Hot-Reload, Java Debugger Attach, Downgrade, Threshold, Custom Install, AndroidTest.

Covers:
- FLOW-01b / FLOW-08b / DEV-05b: IDE target="run" baseline + incremental deploy; adding a new
  method on Android Studio Rabbit with alwaysRestartApp=false hot-reloads with unchanged PID.
- FLOW-11: target="run", method="debug" establishes a real Java debugger session on both first
  and incremental runs (verified via live ART VM android.os.Debug.isDebuggerConnected()==true,
  JuggDebugSessionManager "Debugger attached." log count, XDebuggerManager service, and live
  resume out of Waiting-for-Debugger — with zero adblib-incompatible adb forward dependency).
- DEV-02b: Version downgrade with data preservation via "Allow downgrade" (ConfirmResult.POSITIVE ->
  PromptAction.ALLOW_DOWNGRADE) plus CANCEL negative verifying version and SharedPreferences stay intact.
- FLOW-12b: Low maxCompileSourceFilePoints threshold triggers TooManyChangesConfirmDialog; CANCEL
  aborts without Gradle fallback, then confirming "Fallback to Gradle" recovers cleanly.
- DEP-02b: Custom APK install script success (marker + device install) and non-zero failure
  (exit code 42 faithfully surfaced).
- TEST-04a: App & Library JuggAndroidTestRunConfiguration execution verified via real device
  TestRunner logcat (started/finished/failed + AssertionError details).
"""

from __future__ import annotations

from pathlib import Path
import threading
import time
import unittest
from typing import Dict, Optional

from tools.e2e.harness import (
    AdbDevice,
    DeviceManager,
    ProjectWorkspace,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    launch_probe_and_read_snapshot,
)
from tools.e2e.ide.ide_harness import (
    IdeE2eConfig,
    IsolatedStudioInstance,
    get_ide_e2e_config,
    make_executable,
    pin_workspace_gradle_jdk17,
    read_combined_jugg_logs,
    write_idea_android_test_run_config,
    write_idea_jugg_run_config,
)

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
APP_BUILD_GRADLE_REL = "app/build.gradle"
APP_LOGIC_TEST_REL = (
    "app/src/androidTest/java/com/example/myapplication/AppLogicInstrumentedTest.kt"
)
LIB1_LOGIC_TEST_REL = (
    "library1/src/androidTest/java/com/example/library1/Library1LogicInstrumentedTest.kt"
)
_CLEAN_JAVA_PROBE_TEMPLATE = """\
package com.sickworm.jugg.demo.testcase.e2e;

/**
 * Lightweight Java probe fixture for incremental Java compile/deploy E2E tests.
 */
public final class E2eJavaProbe {
    private E2eJavaProbe() {
    }

    __BODY__
}
"""
_CLEAN_KOTLIN_PROBE_TEMPLATE = """\
package com.sickworm.jugg.demo.testcase.e2e

import com.sickworm.jugg.demo.lib.E2eLibConst

/**
 * Lightweight Kotlin probe fixture for incremental Kotlin compile/deploy E2E tests.
 */
object E2eKotlinProbe {
    __BODY__
}

/**
 * Consumer of cross-module compile-time constant in library1 for const-ref E2E tests.
 */
object E2eConstRefConsumer {
    fun getValue(): String = E2eLibConst.VALUE
}
"""


class TestIdeDeployDebugDowngrade(unittest.TestCase):
    """Isolated Android Studio E2E suite for deploy, debug, downgrade, threshold, scripts, and androidTest."""

    config: IdeE2eConfig
    device: AdbDevice
    device_manager: Optional[DeviceManager] = None
    workspace: Optional[ProjectWorkspace] = None
    studio: Optional[IsolatedStudioInstance] = None
    install_ok_marker: Path
    install_fail_marker: Path

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.config = get_ide_e2e_config()
        cls.device_manager = DeviceManager()
        cls.workspace = None
        cls.studio = None

        try:
            if cls.config.serial:
                cls.device = cls.device_manager.ensure_online_device(
                    preferred_serial=cls.config.serial
                )
            else:
                cls.device = cls.device_manager.ensure_online_device(allow_physical=False)
            cls.device.wake_and_unlock()
            cls.device.uninstall(APP_PACKAGE)
            cls.device.uninstall(f"{APP_PACKAGE}.test")
            cls.device.uninstall("com.example.library1.test")

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=cls.config.repo_root,
                keep_dir=cls.config.keep_artifacts,
            )
            pin_workspace_gradle_jdk17(cls.workspace)

            # Align library1 lifecycle-viewmodel-ktx with lifecycle-viewmodel 2.4.0 so
            # :library1:assembleDebugAndroidTest passes duplicate-class checks (same as Tier 2).
            cls.workspace.replace_text(
                "library1/build.gradle",
                "    implementation 'androidx.lifecycle:lifecycle-viewmodel-compose:2.4.0'",
                (
                    "    implementation 'androidx.lifecycle:lifecycle-viewmodel-compose:2.4.0'\n"
                    "    implementation 'androidx.lifecycle:lifecycle-viewmodel-ktx:2.4.0'"
                ),
            )
            cls.workspace.commit(
                "e2e fixture: align library1 androidTest lifecycle-viewmodel-ktx",
                paths=("library1/build.gradle",),
            )

            # Create custom APK install scripts & marker files for DEP-02b.
            cls.install_ok_marker = cls.workspace.base_dir / "custom_install_ok.marker"
            cls.install_fail_marker = cls.workspace.base_dir / "custom_install_fail.marker"

            ok_script = cls.workspace.path("scripts/e2e_custom_install_ok.sh")
            ok_script.parent.mkdir(parents=True, exist_ok=True)
            ok_script.write_text(
                "#!/bin/sh\n"
                "set -eu\n"
                'APK="$1"\n'
                'SERIAL="$2"\n'
                f'printf "%s|%s\\n" "$APK" "$SERIAL" > "{cls.install_ok_marker}"\n'
                'adb -s "$SERIAL" install -r -g -d "$APK"\n',
                encoding="utf-8",
            )
            make_executable(ok_script)

            fail_script = cls.workspace.path("scripts/e2e_custom_install_fail.sh")
            fail_script.write_text(
                "#!/bin/sh\n"
                'APK="$1"\n'
                'SERIAL="$2"\n'
                f'printf "FAILED|%s|%s\\n" "$APK" "$SERIAL" > "{cls.install_fail_marker}"\n'
                'echo "E2E_CUSTOM_INSTALL_BOOM" >&2\n'
                "exit 42\n",
                encoding="utf-8",
            )
            make_executable(fail_script)

            # Pre-register IDEA RunConfigurations used across Suite 2.
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_app",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
            )
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_custom_install_ok",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                options={
                    "enableCustomApkInstallScript": True,
                    "customApkInstallScript": str(ok_script),
                },
            )
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_custom_install_fail",
                compile_command="./gradlew :app:assembleDebug",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                options={
                    "enableCustomApkInstallScript": True,
                    "customApkInstallScript": str(fail_script),
                },
            )
            write_idea_jugg_run_config(
                cls.workspace.project_dir,
                name="jugg_e2e_app_androidtest",
                compile_command="./gradlew :app:assembleDebug :app:assembleDebugAndroidTest",
                output_apk_name="build/app/outputs/apk/debug/*.apk",
                options={"enableAndroidTest": True},
            )
            write_idea_android_test_run_config(
                cls.workspace.project_dir,
                name="JuggTest_App_Logic",
                source_path=str(cls.workspace.path(APP_LOGIC_TEST_REL)),
                test_class="com.example.myapplication.AppLogicInstrumentedTest",
                test_method="targetContextUsesAppPackage",
                app_run_configuration_name="jugg_e2e_app_androidtest",
            )
            write_idea_android_test_run_config(
                cls.workspace.project_dir,
                name="JuggTest_Lib_Logic",
                source_path=str(cls.workspace.path(LIB1_LOGIC_TEST_REL)),
                test_class="com.example.library1.Library1LogicInstrumentedTest",
                test_method="demoUsersKeepExpectedValues",
                app_run_configuration_name="jugg_e2e_app_androidtest",
            )

            cls.studio = IsolatedStudioInstance(
                config=cls.config,
                plugin_zip=cls.config.require_plugin_zip(),
                name="suite2_deploy_debug",
                allowed_serials=[cls.device.serial],
            )
            cls.studio.start(
                cls.workspace.project_dir,
                wait_e2e=True,
                wait_mcp=True,
                wait_device=True,
                device_serial=cls.device.serial,
                timeout=240.0,
            )
            cls.studio.client.sync_event("SUCCEEDED")
        except BaseException:
            cls._cleanup_all(collect_label="suite2_setUpClass_failure")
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

    def _write_java_probe(self, body: str) -> None:
        """Write deterministic ``E2eJavaProbe.java`` contents and sync IDE file changes."""
        assert self.workspace is not None
        assert self.studio is not None
        content = _CLEAN_JAVA_PROBE_TEMPLATE.replace("    __BODY__", body)
        self.workspace.write_text(JAVA_PROBE_REL, content)
        self.studio.client.refresh_file_changes()

    def _restore_clean_java_probe(self) -> None:
        """Reset ``E2eJavaProbe.java`` to the clean ``java_v1`` baseline."""
        self._write_java_probe(
            '    public static String getValue() {\n'
            '        return "java_v1";\n'
            '    }'
        )

    def _write_kotlin_probe(self, body: str) -> None:
        """Write deterministic ``E2eKotlinProbe.kt`` contents and sync IDE file changes."""
        assert self.workspace is not None
        assert self.studio is not None
        content = _CLEAN_KOTLIN_PROBE_TEMPLATE.replace("    __BODY__", body)
        self.workspace.write_text(KOTLIN_PROBE_REL, content)
        self.studio.client.refresh_file_changes()

    def _restore_clean_kotlin_probe(self) -> None:
        """Reset ``E2eKotlinProbe.kt`` to the clean ``kotlin_v1`` baseline."""
        self._write_kotlin_probe('    fun getValue(): String = "kotlin_v1"')

    def _set_force_gradle_next_time(self, label: str) -> None:
        """Set ``ForceGradleCompileHelper.isForceGradleCompileNextTime = true`` via exact bytecode setter."""
        assert self.studio is not None
        self.studio.client.invoke(
            "com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper",
            "setForceGradleCompileNextTime",
            [True],
            include_project_dir=False,
            edt=True,
        ).raise_for_error(f"ForceGradleCompileHelper.setForceGradleCompileNextTime(true) ({label})")

    def _increment_probe_counters_on_device(self) -> Dict[str, str]:
        """Launch E2eProbeActivity, tap Increment Counters button, and return updated snapshot."""
        assert self.studio is not None
        assert self.workspace is not None
        before = launch_probe_and_read_snapshot(self.device)
        before_pref = int(before.get("pref", "0"))
        cli = self.studio.make_cli_client(
            project_dir=self.workspace.project_dir,
            default_serial=self.device.serial,
            runtime="idea",
        )
        tap_res = cli.tap(resource_id="btn_e2e_increment", timeout=30)
        self.assertTrue(tap_res.ok, f"Failed to tap btn_e2e_increment: {tap_res.json_data}")
        time.sleep(0.5)
        after = launch_probe_and_read_snapshot(self.device)
        self.assertGreater(
            int(after.get("pref", "0")),
            before_pref,
            f"Expected pref counter to increment after tapping button: before={before}, after={after}",
        )
        return after

    def _assert_live_debugger_attached(
        self,
        *,
        prev_attach_log_count: int,
        expected_probe_prefix: str,
        label: str,
    ) -> int:
        """Verify Java debugger session is genuinely attached inside both IDE and live ART VM."""
        assert self.studio is not None
        assert self.workspace is not None

        # 1. Confirm XDebuggerManager project service is active in the IDE.
        xdbg = self.studio.client.invoke(
            "manager",
            "project.getServiceByClassName",
            ["com.intellij.xdebugger.XDebuggerManager"],
            edt=True,
        )
        xdbg_val = xdbg.raise_for_error(f"{label}: query XDebuggerManager")
        self.assertIsNotNone(xdbg_val, f"{label}: XDebuggerManager service returned null")

        # 2. Poll JuggDebugSessionManager logs for "Debugger attached." advancing with zero errors.
        deadline = time.monotonic() + 45.0
        attach_count = prev_attach_log_count
        while time.monotonic() < deadline:
            logs = read_combined_jugg_logs(self.workspace.project_dir, self.studio)
            self.assertNotIn(
                "Jugg Debug attach failed",
                logs,
                f"{label}: JuggDebugSessionManager reported attach failure!",
            )
            attach_count = logs.count("Debugger attached.")
            if attach_count > prev_attach_log_count:
                break
            time.sleep(0.5)

        self.assertGreater(
            attach_count,
            prev_attach_log_count,
            f"{label}: Expected JuggDebugSessionManager 'Debugger attached.' log to advance "
            f"(prev={prev_attach_log_count}, current={attach_count})",
        )

        # 3. Ground truth inside Android ART VM: app resumed past Waiting-for-Debugger AND
        #    android.os.Debug.isDebuggerConnected() returned true!
        snap = launch_probe_and_read_snapshot(self.device, timeout=30.0)
        self.assertEqual(
            snap.get("kotlin"),
            f"{expected_probe_prefix}|dbg=true",
            f"{label}: Expected live ART VM android.os.Debug.isDebuggerConnected()==true, got {snap}",
        )
        return attach_count

    def test_01_flow01b_flow08b_dev05b_run_baseline_and_add_method_hot_reload(self) -> None:
        """FLOW-01b / FLOW-08b / DEV-05b: Baseline Run + add-method hot reload with unchanged PID."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)

        # Ensure clean baseline sources before running test_01.
        self._restore_clean_java_probe()
        self._restore_clean_kotlin_probe()

        # Ensure hot reload mode (alwaysRestartAppAfterDeployment=false).
        client.panel_update_setting("ALWAYS_RESTART", False)
        snap_settings = client.panel_snapshot().get("settings", {})
        self.assertIs(snap_settings.get("alwaysRestartAppAfterDeployment"), False)

        try:
            # Baseline full run via target="run", method="run".
            prev_id = client.latest_run_id()
            ran_name = client.run_configuration("run", "jugg_e2e_app")
            self.assertEqual(ran_name, "jugg_e2e_app")
            base_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(
                base_summary.get("status"),
                "SUCCEEDED",
                f"FLOW-01b baseline IDE Run failed: {base_summary}",
            )

            # Seed in-memory & persistent counters and capture PID before hot reload.
            before_snap = self._increment_probe_counters_on_device()
            self.assertEqual(before_snap.get("java"), "java_v1")
            pid_before = int(before_snap["pid"])
            mem_before = int(before_snap["mem"])
            self.assertGreaterEqual(mem_before, 1)

            # DEV-05b / FLOW-08b: Add a brand-new method to E2eJavaProbe (aligned with DEV-05a;
            # avoids Compose compiler synthetic $stable field diff on Kotlin classes) and hot-reload.
            self._write_java_probe(
                '    public static String getValue() {\n'
                '        return addedMethodValue();\n'
                '    }\n\n'
                '    private static String addedMethodValue() {\n'
                '        return "java_added_method_v2";\n'
                '    }'
            )
            prev_id = client.latest_run_id()
            client.run_configuration("run", "jugg_e2e_app")
            inc_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=180.0)
            self.assertEqual(
                inc_summary.get("status"),
                "SUCCEEDED",
                f"DEV-05b add-method incremental Run failed: {inc_summary}",
            )
            self.assertEqual(
                inc_summary.get("compileMode"),
                "INCREMENTAL",
                f"DEV-05b expected INCREMENTAL compileMode, got {inc_summary}",
            )
            if inc_summary.get("deployType") is not None:
                self.assertEqual(
                    inc_summary.get("deployType"),
                    "HOT_RELOAD",
                    f"DEV-05b expected HOT_RELOAD deployType, got {inc_summary}",
                )

            # Strong assertion: new method output active on device AND process PID unchanged!
            after_snap = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                after_snap.get("java"),
                "java_added_method_v2",
                f"DEV-05b: Expected added method return value on device, got {after_snap}",
            )
            self.assertEqual(
                int(after_snap["pid"]),
                pid_before,
                f"DEV-05b: Expected PID to stay unchanged across add-method hot reload "
                f"(before={pid_before}, after={after_snap['pid']})",
            )
            self.assertGreaterEqual(
                int(after_snap["mem"]),
                mem_before,
                f"DEV-05b: Expected in-memory counter to survive hot reload: {after_snap}",
            )
        finally:
            self._restore_clean_java_probe()
            self._restore_clean_kotlin_probe()

    def test_02_flow11_debug_session_first_and_incremental(self) -> None:
        """FLOW-11: target='run', method='debug' attaches real Java debugger on first & incremental runs."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)

        logs_before = read_combined_jugg_logs(self.workspace.project_dir, self.studio)
        attach_count = logs_before.count("Debugger attached.")

        try:
            # Start independently from clean kotlin_v1 baseline (zero coupling to test_01):
            # emit live android.os.Debug.isDebuggerConnected() so the ART VM itself proves attach.
            self._write_kotlin_probe(
                '    fun getValue(): String = "kotlin_debug_v1|dbg=" + '
                "android.os.Debug.isDebuggerConnected()"
            )

            # 1. First Debug run.
            prev_id = client.latest_run_id()
            cfg_name = client.run_configuration("debug", "jugg_e2e_app")
            self.assertEqual(cfg_name, "jugg_e2e_app")
            first_debug = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(
                first_debug.get("status"),
                "SUCCEEDED",
                f"FLOW-11 first Debug run failed: {first_debug}",
            )
            attach_count = self._assert_live_debugger_attached(
                prev_attach_log_count=attach_count,
                expected_probe_prefix="kotlin_debug_v1",
                label="FLOW-11 first debug",
            )

            # Cleanly disconnect the first JDWP debug session before launching the second incremental
            # Debug run so old DebuggerSession teardown never races am start -D -S.
            self.device.force_stop(APP_PACKAGE)
            time.sleep(1.5)

            # 2. Incremental Debug run after editing Kotlin source.
            self._write_kotlin_probe(
                '    fun getValue(): String = "kotlin_debug_inc_v2|dbg=" + '
                "android.os.Debug.isDebuggerConnected()"
            )
            prev_id = client.latest_run_id()
            client.run_configuration("debug", "jugg_e2e_app")
            inc_debug = client.wait_for_run_completion(prev_task_id=prev_id, timeout=180.0)
            self.assertEqual(
                inc_debug.get("status"),
                "SUCCEEDED",
                f"FLOW-11 incremental Debug run failed: {inc_debug}",
            )
            self.assertEqual(
                inc_debug.get("compileMode"),
                "INCREMENTAL",
                f"FLOW-11 expected INCREMENTAL compileMode on second debug run, got {inc_debug}",
            )
            self._assert_live_debugger_attached(
                prev_attach_log_count=attach_count,
                expected_probe_prefix="kotlin_debug_inc_v2",
                label="FLOW-11 incremental debug",
            )
        finally:
            self.device.force_stop(APP_PACKAGE)
            time.sleep(0.5)
            self._restore_clean_kotlin_probe()

    def test_03_dev02b_version_downgrade_keep_data_and_cancel_negative(self) -> None:
        """DEV-02b: Version downgrade keeps SharedPreferences with Allow downgrade; CANCEL leaves version intact."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)

        # Disable auto-fallback on deploy error so CANCEL is never masked by an automatic retry.
        client.panel_update_setting("AUTO_FALLBACK", False)

        # Verify synchronous CommonConfirmDialog short-circuit with dialogResult="CANCEL" first.
        prev_runs_count = len(client.panel_snapshot().get("recentRuns") or [])
        client.full_gradle_build(dialog_result="CANCEL")
        time.sleep(1.5)
        snap_canceled_sync = client.panel_snapshot()
        self.assertIsNone(
            snap_canceled_sync.get("currentTask"),
            "Synchronous dialogResult=CANCEL on fullGradleBuild must not start a task",
        )
        self.assertEqual(
            len(snap_canceled_sync.get("recentRuns") or []),
            prev_runs_count,
            "Synchronous dialogResult=CANCEL must not add a run",
        )

        try:
            # Step 1: Bump versionCode 1 -> 10 and install via explicit full Gradle run on jugg_e2e_app.
            self.workspace.replace_text(APP_BUILD_GRADLE_REL, "versionCode 1", "versionCode 10")
            client.refresh_file_changes()
            self._set_force_gradle_next_time("DEV-02b v10")
            prev_id = client.latest_run_id()
            client.run_configuration("run", "jugg_e2e_app")
            v10_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
            self.assertEqual(
                v10_summary.get("status"),
                "SUCCEEDED",
                f"DEV-02b v10 install failed: {v10_summary}",
            )
            self.assertEqual(self.device.get_version_code(APP_PACKAGE), 10)

            # Step 2: Persist pref counter on device (pref >= 1).
            pref_snap = self._increment_probe_counters_on_device()
            expected_pref = int(pref_snap["pref"])
            self.assertGreaterEqual(expected_pref, 1)

            # Step 3: Downgrade source versionCode 10 -> 5.
            self.workspace.replace_text(APP_BUILD_GRADLE_REL, "versionCode 10", "versionCode 5")
            client.refresh_file_changes()

            # Step 4 (Negative): Cancel "Install older APK" modal -> v10 and pref stay untouched.
            cancel_error: list = []

            def _cancel_downgrade_modal() -> None:
                try:
                    client.cancel_active_dialog(
                        expected_title_substr="Install older APK",
                        timeout=300.0,
                    )
                except BaseException as exc:
                    cancel_error.append(exc)

            def _abort_on_cancel_err() -> None:
                if cancel_error:
                    raise cancel_error[0]

            self._set_force_gradle_next_time("DEV-02b v5 cancel")
            prev_id = client.latest_run_id()
            cancel_thread = threading.Thread(target=_cancel_downgrade_modal, daemon=True)
            cancel_thread.start()
            client.run_configuration("run", "jugg_e2e_app")
            cancel_summary = client.wait_for_run_completion(
                prev_task_id=prev_id,
                timeout=360.0,
                on_poll=_abort_on_cancel_err,
            )
            cancel_thread.join(timeout=15.0)
            if cancel_error:
                raise cancel_error[0]

            self.assertIn(
                cancel_summary.get("status"),
                ("FAILED", "CANCELED"),
                f"DEV-02b negative: canceling downgrade dialog must not succeed: {cancel_summary}",
            )
            self.assertEqual(
                self.device.get_version_code(APP_PACKAGE),
                10,
                "DEV-02b negative: versionCode must remain 10 after canceling downgrade",
            )
            snap_after_cancel = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                int(snap_after_cancel["pref"]),
                expected_pref,
                "DEV-02b negative: SharedPreferences must stay untouched after cancel",
            )

            # Step 5 (Positive): Click "Allow downgrade" (ConfirmResult.POSITIVE -> PromptAction.ALLOW_DOWNGRADE).
            confirm_error: list = []
            clicked_button: list = []

            def _confirm_allow_downgrade_modal() -> None:
                try:
                    btn = client.click_active_dialog_default_button(
                        expected_title_substr="Install older APK",
                        expected_button_text="Allow downgrade",
                        timeout=300.0,
                    )
                    clicked_button.append(btn)
                except BaseException as exc:
                    confirm_error.append(exc)

            def _abort_on_confirm_err() -> None:
                if confirm_error:
                    raise confirm_error[0]

            self._set_force_gradle_next_time("DEV-02b v5 allow downgrade")
            prev_id = client.latest_run_id()
            confirm_thread = threading.Thread(target=_confirm_allow_downgrade_modal, daemon=True)
            confirm_thread.start()
            client.run_configuration("run", "jugg_e2e_app")
            downgrade_summary = client.wait_for_run_completion(
                prev_task_id=prev_id,
                timeout=360.0,
                on_poll=_abort_on_confirm_err,
            )
            confirm_thread.join(timeout=15.0)
            if confirm_error:
                raise confirm_error[0]

            self.assertTrue(
                clicked_button and "allow downgrade" in clicked_button[0].lower(),
                f"DEV-02b: Expected to click 'Allow downgrade' button, got {clicked_button}",
            )
            self.assertEqual(
                downgrade_summary.get("status"),
                "SUCCEEDED",
                f"DEV-02b Allow downgrade run failed: {downgrade_summary}",
            )
            self.assertEqual(
                self.device.get_version_code(APP_PACKAGE),
                5,
                "DEV-02b: Expected device versionCode to downgrade to 5",
            )
            snap_after_downgrade = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                int(snap_after_downgrade["pref"]),
                expected_pref,
                f"DEV-02b: Allow downgrade MUST preserve SharedPreferences "
                f"(expected pref={expected_pref}, got {snap_after_downgrade})",
            )
        finally:
            # Dismiss any lingering modal dialog first so EDT and JuggRunningTask never stay blocked
            # and cascade-timeout subsequent tests in this suite.
            if client.dismiss_any_active_modal_dialogs() > 0:
                settle_deadline = time.monotonic() + 15.0
                while time.monotonic() < settle_deadline:
                    if client.panel_snapshot().get("currentTask") is None:
                        break
                    time.sleep(0.5)
            content = self.workspace.read_text(APP_BUILD_GRADLE_REL)
            for ver in ("versionCode 10", "versionCode 5"):
                if ver in content:
                    self.workspace.replace_text(APP_BUILD_GRADLE_REL, ver, "versionCode 1")
                    break
            # Uninstall v5 so subsequent versionCode=1 baseline install does not prompt downgrade.
            self.device.uninstall(APP_PACKAGE)
            client.refresh_file_changes()

    def test_04_flow12b_too_many_changes_cancel_and_confirm_fallback(self) -> None:
        """FLOW-12b: Low file-point threshold triggers TooManyChangesConfirmDialog (CANCEL then FALLBACK)."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)

        # Ensure clean kotlin_v1 baseline before testing incremental threshold.
        self._restore_clean_kotlin_probe()
        self._set_force_gradle_next_time("FLOW-12b baseline")
        prev_id = client.latest_run_id()
        client.run_configuration("run", "jugg_e2e_app")
        restore_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
        self.assertEqual(restore_summary.get("status"), "SUCCEEDED")

        try:
            # Kotlin file counts 3 points; threshold 2 forces TooManyChangesConfirmDialog on 1 Kotlin edit.
            client.panel_update_setting("CONFIRM_FALLBACK_WHEN_TOO_MANY_CHANGES", True)
            client.invoke(
                "com.sickworm.intellij.jugg.ide.bean.JuggSettings",
                "setMaxCompileSourceFilePoints",
                [2],
                include_project_dir=False,
                edt=True,
            ).raise_for_error("JuggSettings.setMaxCompileSourceFilePoints(2)")

            self._write_kotlin_probe('    fun getValue(): String = "kotlin_threshold_v4"')

            # Negative: Cancel TooManyChangesConfirmDialog -> pre-compile cancel emits USER_ACTION +
            # terminal COMPILE CANCELED events (by design, JuggControlPanelModel does not append a
            # recentRuns entry because onCompileStarted() never ran), and device still runs kotlin_v1.
            cancel_err: list = []

            def _cancel_too_many() -> None:
                try:
                    client.cancel_active_dialog(
                        expected_title_substr="Too many changes",
                        timeout=120.0,
                    )
                except BaseException as exc:
                    cancel_err.append(exc)

            snap_before_cancel = client.panel_snapshot()
            prev_runs_count = len(snap_before_cancel.get("recentRuns") or [])
            prev_max_event_id = max(
                (
                    int(e.get("id", 0))
                    for e in (snap_before_cancel.get("recentEvents") or [])
                    if isinstance(e, dict)
                ),
                default=0,
            )

            t_cancel = threading.Thread(target=_cancel_too_many, daemon=True)
            t_cancel.start()
            client.run_configuration("run", "jugg_e2e_app")
            t_cancel.join(timeout=135.0)
            self.assertFalse(
                t_cancel.is_alive(),
                "FLOW-12b negative: modal-cancel thread did not finish within 135s",
            )
            if cancel_err:
                raise cancel_err[0]

            # Poll until JuggRunningTask emits its terminal CANCELED event and returns idle.
            cancel_deadline = time.monotonic() + 60.0
            new_events = []
            cancel_snap = {}
            while time.monotonic() < cancel_deadline:
                cancel_snap = client.panel_snapshot()
                new_events = [
                    e
                    for e in (cancel_snap.get("recentEvents") or [])
                    if isinstance(e, dict) and int(e.get("id", 0)) > prev_max_event_id
                ]
                has_user_action_cancel = any(
                    e.get("category") == "USER_ACTION"
                    and e.get("status") == "CANCELED"
                    and "too many changes" in f"{e.get('title', '')} {e.get('detail', '')}".lower()
                    for e in new_events
                )
                has_compile_terminal_cancel = any(
                    e.get("category") == "COMPILE"
                    and e.get("status") == "CANCELED"
                    and (e.get("isTaskTerminal") is True or e.get("phase") == "COMPLETED")
                    for e in new_events
                )
                if (
                    has_user_action_cancel
                    and has_compile_terminal_cancel
                    and cancel_snap.get("currentTask") is None
                ):
                    break
                time.sleep(0.5)

            self.assertIsNone(
                cancel_snap.get("currentTask"),
                f"FLOW-12b negative: expected currentTask to return None after cancel: {cancel_snap}",
            )
            self.assertTrue(
                any(
                    e.get("category") == "USER_ACTION"
                    and e.get("status") == "CANCELED"
                    and "too many changes" in f"{e.get('title', '')} {e.get('detail', '')}".lower()
                    for e in new_events
                ),
                f"FLOW-12b negative: expected USER_ACTION 'Too many changes' CANCELED event, got {new_events}",
            )
            self.assertTrue(
                any(
                    e.get("category") == "COMPILE"
                    and e.get("status") == "CANCELED"
                    and (e.get("isTaskTerminal") is True or e.get("phase") == "COMPLETED")
                    for e in new_events
                ),
                f"FLOW-12b negative: expected terminal COMPILE CANCELED event, got {new_events}",
            )
            self.assertEqual(
                len(cancel_snap.get("recentRuns") or []),
                prev_runs_count,
                f"FLOW-12b negative: pre-compile cancel must not append a recentRuns record: {cancel_snap.get('recentRuns')}",
            )
            snap_still_old = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap_still_old.get("kotlin"),
                "kotlin_v1",
                "FLOW-12b negative: device must still run old code after canceling fallback",
            )

            # Positive: Confirm "Fallback to Gradle" -> full Gradle build succeeds and updates device.
            confirm_err: list = []

            def _confirm_too_many() -> None:
                try:
                    client.click_active_dialog_default_button(
                        expected_title_substr="Too many changes",
                        expected_button_text="Fallback to Gradle",
                        timeout=120.0,
                    )
                except BaseException as exc:
                    confirm_err.append(exc)

            def _abort_on_too_many_confirm_err() -> None:
                if confirm_err:
                    raise confirm_err[0]

            prev_id = client.latest_run_id()
            t_confirm = threading.Thread(target=_confirm_too_many, daemon=True)
            t_confirm.start()
            client.run_configuration("run", "jugg_e2e_app")
            fallback_summary = client.wait_for_run_completion(
                prev_task_id=prev_id,
                timeout=360.0,
                on_poll=_abort_on_too_many_confirm_err,
            )
            t_confirm.join(timeout=15.0)
            if confirm_err:
                raise confirm_err[0]

            self.assertEqual(
                fallback_summary.get("status"),
                "SUCCEEDED",
                f"FLOW-12b confirmed fallback failed: {fallback_summary}",
            )
            self.assertEqual(
                fallback_summary.get("compileMode"),
                "GRADLE",
                f"FLOW-12b expected GRADLE compileMode after confirming fallback: {fallback_summary}",
            )
            snap_updated = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_updated.get("kotlin"), "kotlin_threshold_v4")
        finally:
            if client.dismiss_any_active_modal_dialogs() > 0:
                settle_deadline = time.monotonic() + 15.0
                while time.monotonic() < settle_deadline:
                    if client.panel_snapshot().get("currentTask") is None:
                        break
                    time.sleep(0.5)
            client.invoke(
                "com.sickworm.intellij.jugg.ide.bean.JuggSettings",
                "setMaxCompileSourceFilePoints",
                [180],
                include_project_dir=False,
                edt=True,
            )
            self._restore_clean_kotlin_probe()

    def test_05_dep02b_custom_apk_install_script_success_and_failure(self) -> None:
        """DEP-02b: Custom APK install script non-zero failure reporting + success marker & install."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)
        self._restore_clean_kotlin_probe()

        for marker in (self.install_ok_marker, self.install_fail_marker):
            if marker.exists():
                marker.unlink()

        # Negative: Script exits 42 -> must fail and surface exit code 42.
        self._set_force_gradle_next_time("DEP-02b fail script")
        prev_id = client.latest_run_id()
        client.run_configuration("run", "jugg_e2e_custom_install_fail")
        fail_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)

        self.assertTrue(
            self.install_fail_marker.is_file(),
            "DEP-02b negative: custom install fail script was never invoked!",
        )
        self.assertEqual(
            fail_summary.get("status"),
            "FAILED",
            f"DEP-02b negative: non-zero install script must fail the run: {fail_summary}",
        )
        combined_fail_logs = (
            str(fail_summary.get("failureReason") or "")
            + "\n"
            + read_combined_jugg_logs(self.workspace.project_dir, self.studio)
        )
        self.assertIn(
            "exit code 42",
            combined_fail_logs,
            f"DEP-02b negative: expected 'exit code 42' in failure reason/logs: {fail_summary}",
        )

        # Positive: Uninstall app first so we prove the custom script itself installs the APK.
        self.device.uninstall(APP_PACKAGE)
        self.assertFalse(self.device.is_installed(APP_PACKAGE))

        self._set_force_gradle_next_time("DEP-02b ok script")
        prev_id = client.latest_run_id()
        client.run_configuration("run", "jugg_e2e_custom_install_ok")
        ok_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)

        self.assertEqual(
            ok_summary.get("status"),
            "SUCCEEDED",
            f"DEP-02b custom install ok script failed: {ok_summary}",
        )
        self.assertTrue(
            self.install_ok_marker.is_file(),
            "DEP-02b: custom install ok script did not write marker file",
        )
        marker_text = self.install_ok_marker.read_text(encoding="utf-8").strip()
        self.assertIn(".apk|", marker_text, f"DEP-02b: unexpected marker content: {marker_text!r}")
        self.assertIn(
            self.device.serial,
            marker_text,
            f"DEP-02b: expected device serial {self.device.serial} in marker: {marker_text!r}",
        )
        self.assertTrue(self.device.is_installed(APP_PACKAGE))
        snap_ok = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_ok.get("kotlin"), "kotlin_v1")

    def test_06_test04a_android_test_run_configuration_app_lib_pass_and_fail(self) -> None:
        """TEST-04a: App & Library JuggAndroidTestRunConfiguration PASS and FAIL verified via device TestRunner logcat."""
        assert self.studio is not None
        assert self.workspace is not None
        client = self.studio.client
        client.wait_for_device_ready(serial=self.device.serial)
        client.panel_update_setting("AUTO_FALLBACK", False)

        # 1. App androidTest PASS (verified via Control Panel completion AND device TestRunner logcat).
        self.device.logcat_clear()
        prev_id = client.latest_run_id()
        ran_app_test = client.run_configuration("run", "JuggTest_App_Logic")
        self.assertEqual(ran_app_test, "JuggTest_App_Logic")
        app_test_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
        self.assertEqual(
            app_test_summary.get("status"),
            "SUCCEEDED",
            f"TEST-04a App androidTest PASS run failed: {app_test_summary}",
        )
        app_runner_log = self.device.logcat_dump(tag="TestRunner", lines=500)
        self.assertIn(
            "started: targetContextUsesAppPackage",
            app_runner_log,
            f"TEST-04a: missing started marker in device TestRunner logcat:\n{app_runner_log}",
        )
        self.assertIn(
            "finished: targetContextUsesAppPackage",
            app_runner_log,
            f"TEST-04a: missing finished marker in device TestRunner logcat:\n{app_runner_log}",
        )
        self.assertNotIn(
            "failed: targetContextUsesAppPackage",
            app_runner_log,
            f"TEST-04a: unexpected failure in App TestRunner logcat:\n{app_runner_log}",
        )

        # 2. Library androidTest PASS (exercises library Test APK backfill + device TestRunner).
        self.device.logcat_clear()
        prev_id = client.latest_run_id()
        ran_lib_test = client.run_configuration("run", "JuggTest_Lib_Logic")
        self.assertEqual(ran_lib_test, "JuggTest_Lib_Logic")
        lib_test_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=360.0)
        self.assertEqual(
            lib_test_summary.get("status"),
            "SUCCEEDED",
            f"TEST-04a Library androidTest PASS run failed: {lib_test_summary}",
        )
        lib_runner_log = self.device.logcat_dump(tag="TestRunner", lines=500)
        self.assertIn(
            "started: demoUsersKeepExpectedValues",
            lib_runner_log,
            f"TEST-04a: missing started marker in Library TestRunner logcat:\n{lib_runner_log}",
        )
        self.assertIn(
            "finished: demoUsersKeepExpectedValues",
            lib_runner_log,
            f"TEST-04a: missing finished marker in Library TestRunner logcat:\n{lib_runner_log}",
        )
        self.assertNotIn(
            "failed: demoUsersKeepExpectedValues",
            lib_runner_log,
            f"TEST-04a: unexpected failure in Library TestRunner logcat:\n{lib_runner_log}",
        )

        # 3. Negative: Mutate AppLogicInstrumentedTest assertion to fail -> verify incremental compile,
        #    FAILED status, AND real device TestRunner stack with AssertionError/WRONG_PACKAGE_E2E.
        try:
            self.workspace.replace_text(
                APP_LOGIC_TEST_REL,
                'assertEquals("com.example.myapplication", context.packageName)',
                'assertEquals("com.example.WRONG_PACKAGE_E2E", context.packageName)',
            )
            client.refresh_file_changes()
            self.device.logcat_clear()
            prev_id = client.latest_run_id()
            client.run_configuration("run", "JuggTest_App_Logic")
            fail_test_summary = client.wait_for_run_completion(prev_task_id=prev_id, timeout=240.0)
            self.assertEqual(
                fail_test_summary.get("status"),
                "FAILED",
                f"TEST-04a negative: failing androidTest MUST report FAILED, got {fail_test_summary}",
            )
            self.assertEqual(
                fail_test_summary.get("compileMode"),
                "INCREMENTAL",
                f"TEST-04a negative: expected INCREMENTAL compileMode on edited test file, got {fail_test_summary}",
            )
            fail_runner_log = self.device.logcat_dump(tag="TestRunner", lines=500)
            self.assertIn(
                "failed: targetContextUsesAppPackage",
                fail_runner_log,
                f"TEST-04a negative: missing 'failed:' in device TestRunner logcat:\n{fail_runner_log}",
            )
            self.assertTrue(
                ("AssertionError" in fail_runner_log) or ("ComparisonFailure" in fail_runner_log),
                f"TEST-04a negative: expected AssertionError/ComparisonFailure in TestRunner logcat:\n{fail_runner_log}",
            )
            # JUnit 4 ComparisonFailure wraps differing substrings in brackets, e.g.
            # expected:<com.example.[WRONG_PACKAGE_E2E]> but was:<com.example.[myapplication]>.
            self.assertIn(
                "WRONG_PACKAGE_E2E",
                fail_runner_log,
                f"TEST-04a negative: expected mismatch marker 'WRONG_PACKAGE_E2E' in TestRunner logcat:\n{fail_runner_log}",
            )
        finally:
            content = self.workspace.read_text(APP_LOGIC_TEST_REL)
            if "com.example.WRONG_PACKAGE_E2E" in content:
                self.workspace.replace_text(
                    APP_LOGIC_TEST_REL,
                    'assertEquals("com.example.WRONG_PACKAGE_E2E", context.packageName)',
                    'assertEquals("com.example.myapplication", context.packageName)',
                )
                client.refresh_file_changes()
