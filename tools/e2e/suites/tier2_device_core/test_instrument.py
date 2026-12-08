"""Tier 2 E2E suite: app and library androidTest instrumentation flows."""

from __future__ import annotations

from pathlib import Path
from typing import Optional

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    DeviceManager,
    E2eTestCase,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    assert_incremental_deploy_ok,
    launch_probe_and_read_snapshot,
    resolve_tier2_device,
)

APP_LOGIC_TEST_REL = (
    "app/src/androidTest/java/com/example/myapplication/AppLogicInstrumentedTest.kt"
)
APP_UI_TEST_REL = (
    "app/src/androidTest/java/com/example/myapplication/AppUiInstrumentedTest.kt"
)
LIBRARY1_LOGIC_TEST_REL = (
    "library1/src/androidTest/java/com/example/library1/Library1LogicInstrumentedTest.kt"
)
JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"


class TestInstrumentE2e(E2eTestCase):
    """Verify androidTest baseline gating, targeted/extras runs, incremental edits, and library backfill."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    run_config: CliRunConfigurationHelper
    android_test_baseline_ready: bool = False

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        cls.workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        cls.android_test_baseline_ready = False
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
            cls.device.uninstall(APP_PACKAGE)
            cls.device.uninstall(f"{APP_PACKAGE}.test")
            cls.device.uninstall("com.example.library1.test")

            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )

            # Align library1 lifecycle-viewmodel-ktx with lifecycle-viewmodel 2.4.0 inside the
            # isolated workspace so :library1:assembleDebugAndroidTest passes
            # checkDebugAndroidTestDuplicateClasses during lazy Library Test APK backfill.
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

            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_instrument")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )
            cls.run_config = CliRunConfigurationHelper(cls.workspace.project_dir)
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

    def _assert_cli_failed(self, result: CliResult, context: str) -> None:
        """Assert that a CliResult failed (either non-zero exit code or structured error)."""
        self.assertFalse(
            result.ok,
            f"{context}: expected CLI command to fail, got ok result: "
            f"rc={result.returncode}, json={result.json_data}, stdout={result.stdout!r}",
        )

    def _assert_instrument_incremental_ok(
        self,
        result: CliResult,
        context: str,
    ) -> None:
        """Assert that an instrumentation run succeeded incrementally without Gradle fallback."""
        self.assert_cli_ok(result, context)
        self.assertIs(
            result.is_compile_success,
            True,
            f"{context}: expected isCompileSuccess=True, got {result.json_data}",
        )
        self.assertIs(
            result.is_deploy_success,
            True,
            f"{context}: expected isDeploySuccess=True, got {result.json_data}",
        )
        self.assertNotIn(
            "Gradle build completed",
            result.message,
            f"{context}: unexpected full Gradle fallback: {result.json_data}",
        )
        run_result = result.data.get("runResult")
        self.assertIsInstance(
            run_result,
            dict,
            f"{context}: expected dict runResult in instrument response: {result.json_data}",
        )
        assert isinstance(run_result, dict)
        self.assertIs(
            run_result.get("isGradleCompile"),
            False,
            f"{context}: expected incremental compile (isGradleCompile=False): {result.json_data}",
        )

    def _ensure_android_test_baseline(self) -> None:
        """Build the ANDROID_TEST baseline once per test class so any test runs standalone via --filter."""
        if type(self).android_test_baseline_ready:
            return
        self.run_config.switch_to_android_test(
            module_name="app",
            variant="debug",
            compile_command="./gradlew :app:assembleDebug :app:assembleDebugAndroidTest",
            output_apk_name="build/app/outputs/apk/debug/*.apk",
        )
        baseline = self.client.gradle_build(timeout=600)
        self.assert_cli_ok(baseline, "ANDROID_TEST baseline gradle-build")
        self.assertIs(
            baseline.is_compile_success,
            True,
            f"Expected isCompileSuccess=True for ANDROID_TEST baseline: {baseline.json_data}",
        )
        self.assertIs(
            baseline.is_deploy_success,
            True,
            f"Expected isDeploySuccess=True for ANDROID_TEST baseline: {baseline.json_data}",
        )
        type(self).android_test_baseline_ready = True

    def test_01_instrument_requires_android_test_baseline(self) -> None:
        """Before an ANDROID_TEST baseline exists, instrument rejects with INVALID_PARAMS."""
        status = self.client.status(timeout=180)
        self.assert_cli_ok(status, "pre-baseline status")
        self.assertIs(
            status.data.get("enabledAndroidTest"),
            False,
            f"Expected enabledAndroidTest=False before ANDROID_TEST baseline: {status.json_data}",
        )

        res = self.client.instrument(
            APP_LOGIC_TEST_REL,
            method="targetContextUsesAppPackage",
            timeout=120,
        )
        self._assert_cli_failed(res, "instrument without ANDROID_TEST baseline")
        self.assertEqual(
            res.error_code,
            "INVALID_PARAMS",
            f"Expected INVALID_PARAMS when enabledAndroidTest=false: {res.json_data}",
        )
        self.assertIn(
            "enabledAndroidTest=false",
            res.message,
            f"Expected enabledAndroidTest=false guidance in message: {res.message!r}",
        )

    def test_02_enable_android_test_baseline_and_run_app_tests(self) -> None:
        """Build an ANDROID_TEST baseline and run app instrumented tests with method and extras."""
        self._ensure_android_test_baseline()

        status = self.client.status(timeout=60)
        self.assert_cli_ok(status, "post-ANDROID_TEST status")
        self.assertIs(
            status.data.get("enabledAndroidTest"),
            True,
            f"Expected enabledAndroidTest=True after ANDROID_TEST baseline: {status.json_data}",
        )

        # Run a whole app test class without --method filter (all methods pass without extras).
        whole_class_res = self.client.instrument(
            APP_UI_TEST_REL,
            timeout=300,
        )
        self._assert_instrument_incremental_ok(
            whole_class_res,
            "whole-class AppUiInstrumentedTest run",
        )

        # Run targeted --method on AppLogicInstrumentedTest.kt.
        method_res = self.client.instrument(
            APP_LOGIC_TEST_REL,
            method="targetContextUsesAppPackage",
            timeout=300,
        )
        self._assert_instrument_incremental_ok(
            method_res,
            "targeted method AppLogicInstrumentedTest.targetContextUsesAppPackage",
        )

        # Run targeted --method with --extras and verify extras reach InstrumentationRegistry.
        extras_res = self.client.instrument(
            APP_LOGIC_TEST_REL,
            method="extrasReceivesBenchmarkModeAndTimeout",
            extras="benchmark_mode=true;timeout=5000;e2eKey=e2eVal",
            timeout=300,
        )
        self._assert_instrument_incremental_ok(
            extras_res,
            "targeted method with --extras",
        )

    def test_03_incremental_android_test_edit_failure_and_recovery(self) -> None:
        """Incremental androidTest edit reports real test failure and recovers on passing edit."""
        self._ensure_android_test_baseline()
        try:
            # Mutate AppLogicInstrumentedTest.kt so targetContextUsesAppPackage fails on device.
            self.workspace.replace_text(
                APP_LOGIC_TEST_REL,
                'assertEquals("com.example.myapplication", context.packageName)',
                'assertEquals("com.example.wrong.package", context.packageName)',
            )
            refresh_fail = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh_fail, "refresh before failing instrument")

            fail_res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method="targetContextUsesAppPackage",
                timeout=300,
            )
            self._assert_cli_failed(fail_res, "failing androidTest assertion")
            self.assertIs(
                fail_res.is_compile_success,
                True,
                f"Expected compilation to succeed before test failure: {fail_res.json_data}",
            )
            self.assertIs(
                fail_res.is_deploy_success,
                False,
                f"Expected isDeploySuccess=False when instrumentation test fails: {fail_res.json_data}",
            )

            # Edit AppLogicInstrumentedTest.kt to fix the assertion and assert an extra value.
            self.workspace.replace_text(
                APP_LOGIC_TEST_REL,
                'assertEquals("com.example.wrong.package", context.packageName)',
                (
                    'assertEquals("com.example.myapplication", context.packageName)\n'
                    '        assertEquals("e2eVal", InstrumentationRegistry.getArguments().getString("e2eKey"))'
                ),
            )
            refresh_pass = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh_pass, "refresh before passing recovery instrument")

            pass_res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method="targetContextUsesAppPackage",
                extras="e2eKey=e2eVal",
                timeout=300,
            )
            self._assert_instrument_incremental_ok(
                pass_res,
                "incremental recovery androidTest with updated assertion",
            )
        finally:
            self.workspace.restore_sources()
            self.client.status(refresh_changes=True, timeout=60)

    def test_03b_incremental_added_android_test_method_runs_updated_test_apk(self) -> None:
        """Adding a new @Test method to AppLogicInstrumentedTest runs incrementally and logs its marker."""
        self._ensure_android_test_baseline()
        marker = "JUGG_ANDROID_TEST_INCREMENTAL_MARKER_V2"
        new_method = "incrementalAndroidTestMarker"
        try:
            self.workspace.replace_text(
                APP_LOGIC_TEST_REL,
                '        assertEquals("smoke;regression", args.getString("tags"))\n    }\n}',
                (
                    '        assertEquals("smoke;regression", args.getString("tags"))\n'
                    "    }\n\n"
                    "    @Test\n"
                    f"    fun {new_method}() {{\n"
                    f'        Log.i("AppLogicInstrumentedTest", "{marker}")\n'
                    "    }\n"
                    "}"
                ),
            )
            refresh = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh, "refresh before added androidTest method run")

            self.device.logcat_clear()
            res = self.client.instrument(
                APP_LOGIC_TEST_REL,
                method=new_method,
                timeout=300,
            )
            self._assert_instrument_incremental_ok(
                res,
                "incremental run of newly added androidTest method",
            )
            logcat = self.device.logcat_dump(tag="AppLogicInstrumentedTest", lines=200)
            self.assertIn(
                marker,
                logcat,
                f"Updated androidTest marker {marker!r} not found in device logcat:\n{logcat}",
            )
        finally:
            self.workspace.restore_sources()
            self.client.status(refresh_changes=True, timeout=60)

    def test_04_library_android_test_backfill_and_subsequent_app_deploy(self) -> None:
        """Library androidTest triggers lazy Test APK backfill and leaves normal app deploy healthy."""
        self._ensure_android_test_baseline()
        # Run whole Library1LogicInstrumentedTest.kt to verify library Test APK backfill.
        lib_res = self.client.instrument(
            LIBRARY1_LOGIC_TEST_REL,
            timeout=480,
        )
        self.assert_cli_ok(lib_res, "library1 androidTest backfill and execution")
        self.assertIs(
            lib_res.is_compile_success,
            True,
            f"Expected isCompileSuccess=True for library1 instrument: {lib_res.json_data}",
        )
        self.assertIs(
            lib_res.is_deploy_success,
            True,
            f"Expected isDeploySuccess=True for library1 instrument: {lib_res.json_data}",
        )
        self.assertTrue(
            self.device.is_installed("com.example.library1.test"),
            "Expected com.example.library1.test to be installed after library1 androidTest backfill",
        )

        # Verify normal app incremental deploy still succeeds and updates runtime state on device.
        try:
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_after_instrument";',
            )
            refresh = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh, "refresh after E2eJavaProbe edit")

            deploy_res = self.client.deploy(timeout=300)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("E2eJavaProbe.java",),
                context="app deploy after library1 instrument",
            )
            snapshot = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snapshot.get("java"),
                "java_after_instrument",
                f"Expected updated E2eJavaProbe value on device, got {snapshot}",
            )
        finally:
            self.workspace.restore_sources()
            self.client.status(refresh_changes=True, timeout=60)

    def _resolve_log_dir(self, result: CliResult) -> Path:
        log_path_raw = str(result.data.get("logPath") or "").strip()
        if log_path_raw:
            return Path(log_path_raw).parent
        return self.workspace.project_dir / "build" / "jugg" / "log"

    @staticmethod
    def _snapshot_compile_log_offsets(log_dir: Path) -> dict[Path, int]:
        offsets: dict[Path, int] = {}
        if not log_dir.is_dir():
            return offsets
        for path in log_dir.glob("compile_*.log"):
            try:
                resolved = path.resolve()
                if resolved.is_file() and resolved not in offsets:
                    offsets[resolved] = resolved.stat().st_size
            except OSError:
                continue
        return offsets

    @staticmethod
    def _read_compile_logs_since(log_dir: Path, before_offsets: dict[Path, int]) -> str:
        if not log_dir.is_dir():
            return ""
        seen: set[Path] = set()
        real_files: list[Path] = []
        for path in log_dir.glob("compile_*.log"):
            try:
                resolved = path.resolve()
                if resolved.is_file() and resolved not in seen:
                    seen.add(resolved)
                    real_files.append(resolved)
            except OSError:
                continue
        real_files.sort(key=lambda p: p.stat().st_mtime)
        chunks: list[str] = []
        for resolved in real_files:
            start = before_offsets.get(resolved, 0)
            data = resolved.read_bytes()
            if len(data) > start:
                chunks.append(data[start:].decode("utf-8", errors="replace"))
        return "\n".join(chunks)

    def test_05_app_run_with_android_test_enabled_uses_normal_no_change_flow(self) -> None:
        """App deploy with enabledAndroidTest=true uses normal no-change fallback instead of androidTest shortcut."""
        self._ensure_android_test_baseline()
        self.addCleanup(
            lambda: self.client.settings("reset", "isConfirmFallbackWhenNoFileChanges", timeout=30)
        )
        set_res = self.client.settings(
            "set",
            "isConfirmFallbackWhenNoFileChanges",
            "false",
            timeout=30,
        )
        self.assert_cli_ok(set_res, "disable isConfirmFallbackWhenNoFileChanges")
        self.assertIs(set_res.data.get("value"), False)

        # Ensure workspace is clean and flush any restored files so hasRun is established with 0 pending changes.
        self.workspace.restore_sources()
        self.assert_cli_ok(
            self.client.status(refresh_changes=True, timeout=60),
            "refresh before first app deploy",
        )
        first_app_deploy = self.client.deploy(timeout=300)
        assert_incremental_deploy_ok(
            self,
            first_app_deploy,
            allow_noop=True,
            context="first app deploy to establish hasRun under ANDROID_TEST target",
        )

        # Verify an androidTest run with no file changes still takes the direct-deploy shortcut.
        inst_noop = self.client.instrument(
            APP_LOGIC_TEST_REL,
            method="targetContextUsesAppPackage",
            timeout=300,
        )
        self._assert_instrument_incremental_ok(
            inst_noop,
            "no-change androidTest run should still deploy directly",
        )

        # Snapshot log offsets before the second app deploy because Gradle fallback calls
        # JuggLogger.resetLatestCompileLog(), rotating pre-fallback lines into the previous log file.
        log_dir = self._resolve_log_dir(inst_noop)
        before_offsets = self._snapshot_compile_log_offsets(log_dir)

        # Now run an app deploy with no file changes: must fall back to Gradle via normal no-change flow.
        second_app_deploy = self.client.deploy(timeout=600)
        self.assert_cli_ok(second_app_deploy, "second no-change app deploy fallback")
        self.assertIs(
            second_app_deploy.is_compile_success,
            True,
            f"Expected compile success on fallback deploy: {second_app_deploy.json_data}",
        )
        self.assertIs(
            second_app_deploy.is_deploy_success,
            True,
            f"Expected deploy success on fallback deploy: {second_app_deploy.json_data}",
        )
        run_result = second_app_deploy.data.get("runResult")
        self.assertIsInstance(
            run_result,
            dict,
            f"Expected runResult dict in fallback deploy response: {second_app_deploy.json_data}",
        )
        assert isinstance(run_result, dict)
        self.assertIs(
            run_result.get("isGradleCompile"),
            True,
            f"Expected no-change app deploy to fall back to Gradle (isGradleCompile=True): "
            f"{second_app_deploy.json_data}",
        )
        project_log = self._read_compile_logs_since(log_dir, before_offsets)
        self.assertIn(
            "No file changes. will fallback to gradle compile.",
            project_log,
            f"Expected normal no-change fallback log in compile log:\n{project_log}",
        )
        self.assertNotIn(
            "No file changes for androidTest, but current run should deploy directly.",
            project_log,
            f"App deploy must not take androidTest no-change shortcut:\n{project_log}",
        )
