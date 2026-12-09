"""Tier 2 E2E suite: app and library androidTest instrumentation flows."""

from __future__ import annotations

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
