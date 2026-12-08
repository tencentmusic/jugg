"""Tier 3 E2E suite: Hilt Android entry-point injection and dynamic-feature SplitClassLoader fixtures."""

from __future__ import annotations

import re
import sys
from typing import Optional

from tools.e2e.harness import (
    AdbDevice,
    CliRunConfigurationHelper,
    DeviceManager,
    E2eTestCase,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    assert_incremental_deploy_ok,
    resolve_tier2_device,
)

HILT_ACTIVITY_REL = "app/src/hilt/java/com/sickworm/jugg/demo/testcase/hilt/HiltTestActivity.kt"
HILT_RECEIVER_REL = "app/src/hilt/java/com/sickworm/jugg/demo/testcase/hilt/HiltTestReceiver.kt"
HILT_ACTIVITY_COMPONENT = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.hilt.HiltTestActivity"
)
HILT_RECEIVER_COMPONENT = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.hilt.HiltTestReceiver"
)
HILT_RECEIVER_ACTION = "com.example.myapplication.HILT_TEST"
HILT_LOG_TAG = "HiltFlow"

MAIN_ACTIVITY_REL = "app/src/main/java/com/example/myapplication/MainActivity.kt"
SPLIT_LOG_TAG = "JuggSplitClassLoader"
SPLIT_SUCCESS_MARKER = "[JUGG_SPLIT] split classloader ready"
SPLIT_OUTPUT_APKS = (
    "build/app/outputs/apk/debug/*.apk;"
    "build/split_classloader_feature/outputs/apk/debug/*.apk"
)


def _add_split_runtime_probe(source: str) -> str:
    benchmark = "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)"
    if benchmark not in source:
        raise RuntimeError("Could not locate benchmark log line in MainActivity.kt")
    source_with_probe = source.replace(benchmark, f"{benchmark}\n        runSplitClassLoaderProbe()", 1)
    trimmed = source_with_probe.rstrip()
    if not trimmed.endswith("}"):
        raise RuntimeError("Unexpected MainActivity.kt closing brace format")
    return trimmed[:-1] + (
        "\n"
        "    private fun runSplitClassLoaderProbe() {\n"
        "        try {\n"
        "            val value = com.sickworm.jugg.demo.testcase.splitclassloader.BaseGiftStorage()\n"
        "                .get()\n"
        "                .blockingGet()\n"
        "            val classLoader = com.sickworm.jugg.demo.testcase.splitclassloader.BaseGiftStorage::class.java.classLoader\n"
        f'            Log.i("{SPLIT_LOG_TAG}", "[JUGG_SPLIT] $value ${{classLoader.javaClass.name}}")\n'
        "        } catch (error: Throwable) {\n"
        f'            Log.e("{SPLIT_LOG_TAG}", "[JUGG_SPLIT] failed", error)\n'
        "        }\n"
        "    }\n"
        "}\n"
    )


def _add_isolated_split_classloader_probe(source: str) -> str:
    benchmark = "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)"
    if benchmark not in source:
        raise RuntimeError("Could not locate benchmark log line in MainActivity.kt")
    probe = (
        f'Log.i("{SPLIT_LOG_TAG}", '
        '"[JUGG_SPLIT] ${applicationContext.javaClass.classLoader}")'
    )
    return source.replace(benchmark, f"{benchmark}\n        {probe}", 1)


class TestHiltFixtureE2e(E2eTestCase):
    """Verify Hilt Activity and BroadcastReceiver injection survives repeated incremental updates."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
        except BaseException:
            if cls.device_manager is not None:
                try:
                    cls.device_manager.stop_started_emulators()
                except Exception:
                    pass
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if cls.device_manager is not None:
                try:
                    cls.device_manager.stop_started_emulators()
                except Exception:
                    pass
        finally:
            super().tearDownClass()

    def _assert_hilt_activity_marker(self, expected: str) -> None:
        self.device.wake_and_unlock()
        self.device.logcat_clear()
        self.device.start_activity(HILT_ACTIVITY_COMPONENT, wait=True, check=True)
        line = self.device.wait_for_log(re.escape(expected), tag=HILT_LOG_TAG, timeout=20.0)
        self.assertIn(expected, line)

    def _assert_hilt_receiver_marker(self, expected: str) -> None:
        self.device.logcat_clear()
        proc = self.device.shell(
            [
                "am",
                "broadcast",
                "-a",
                HILT_RECEIVER_ACTION,
                "-n",
                HILT_RECEIVER_COMPONENT,
            ],
            timeout=20,
            check=True,
        )
        self.assertEqual(proc.returncode, 0, f"am broadcast failed: {proc.stdout}\n{proc.stderr}")
        line = self.device.wait_for_log(re.escape(expected), tag=HILT_LOG_TAG, timeout=20.0)
        self.assertIn(expected, line)

    def test_01_preserves_activity_and_receiver_injection_after_incremental_updates(self) -> None:
        """Verify baseline, first incremental Activity+Receiver update, and second Activity hot-reload."""
        ws = self.create_demo_workspace()
        ws.append_text("gradle.properties", "\njuggHiltFixture=true\n")
        ws.commit("Enable Hilt fixture")

        worker = self.create_worker(name="tier3_hilt_fixture")
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=self.device.serial,
        )

        self.device.uninstall(APP_PACKAGE)
        baseline = client.gradle_build(timeout=600)
        self.assert_cli_ok(baseline, "Hilt fixture baseline gradle-build")
        self.assertIs(baseline.is_compile_success, True, f"baseline={baseline.json_data}")
        self.assertIs(baseline.is_deploy_success, True, f"baseline={baseline.json_data}")

        self._assert_hilt_activity_marker("activity:baseline:injected")
        self._assert_hilt_receiver_marker("receiver:baseline:injected")

        # Round 1: update both HiltTestActivity and HiltTestReceiver incrementally.
        ws.replace_text(
            HILT_ACTIVITY_REL,
            'Log.i("HiltFlow", "activity:baseline:${value.text}")',
            'Log.i("HiltFlow", "activity:updated:${value.text}")',
        )
        ws.replace_text(
            HILT_RECEIVER_REL,
            'Log.i("HiltFlow", "receiver:baseline:${value.text}")',
            'Log.i("HiltFlow", "receiver:updated:${value.text}")',
        )
        self.assert_cli_ok(
            client.status(refresh_changes=True, timeout=60),
            "Hilt round 1 status refresh",
        )
        round1 = client.deploy(timeout=240)
        assert_incremental_deploy_ok(
            self,
            round1,
            expected_filenames=("HiltTestActivity.kt", "HiltTestReceiver.kt"),
            context="Hilt round 1 incremental deploy",
        )
        self._assert_hilt_activity_marker("activity:updated:injected")
        self._assert_hilt_receiver_marker("receiver:updated:injected")

        # Round 2: second incremental update to HiltTestActivity (hot-reload path).
        ws.replace_text(
            HILT_ACTIVITY_REL,
            'Log.i("HiltFlow", "activity:updated:${value.text}")',
            'Log.i("HiltFlow", "activity:second:${value.text}")',
        )
        self.assert_cli_ok(
            client.status(refresh_changes=True, timeout=60),
            "Hilt round 2 status refresh",
        )
        round2 = client.deploy(always_restart_app=False, timeout=240)
        assert_incremental_deploy_ok(
            self,
            round2,
            expected_filenames=("HiltTestActivity.kt",),
            context="Hilt round 2 incremental deploy",
        )
        self._assert_hilt_activity_marker("activity:second:injected")


class TestSplitClassLoaderFixtureE2e(E2eTestCase):
    """Verify AndroidNClassLoader split-APK loading and isolatedSplits preservation."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.device_manager = None
        try:
            cls.device, cls.device_manager = resolve_tier2_device(ctx)
        except BaseException:
            if cls.device_manager is not None:
                try:
                    cls.device_manager.stop_started_emulators()
                except Exception:
                    pass
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if cls.device_manager is not None:
                try:
                    cls.device_manager.stop_started_emulators()
                except Exception:
                    pass
        finally:
            super().tearDownClass()

    def _force_android_n_classloader_on_next_launch(self) -> None:
        self.device.shell(
            ["run-as", APP_PACKAGE, "rm", "-f", "code_cache/.no_need_fix_dex_path_list"],
            timeout=15,
            check=True,
        )
        self.device.shell(
            ["run-as", APP_PACKAGE, "touch", "code_cache/.need_fix_dex_path_list"],
            timeout=15,
            check=True,
        )

    def _restore_split_runtime_state(self) -> None:
        self.device.force_stop(APP_PACKAGE)
        self.device.shell(
            [
                "run-as",
                APP_PACKAGE,
                "rm",
                "-f",
                "code_cache/.need_fix_dex_path_list",
                "code_cache/.no_need_fix_dex_path_list",
            ],
            timeout=15,
            check=False,
        )
        self.device.shell(
            ["run-as", APP_PACKAGE, "touch", "code_cache/.no_need_fix_dex_path_list"],
            timeout=15,
            check=False,
        )

    def _run_split_classloader_case(self, *, isolated_splits: bool) -> str:
        ws = self.create_demo_workspace()
        props = "\njuggSplitClassLoaderFixture=true\n"
        if isolated_splits:
            props += "juggIsolatedSplitClassLoaderFixture=true\n"
        ws.append_text("gradle.properties", props)
        ws.commit(
            "Enable isolated SplitClassLoader fixture"
            if isolated_splits
            else "Enable SplitClassLoader fixture"
        )

        gradlew = "gradlew.bat" if sys.platform == "win32" else "./gradlew"
        rc_helper = CliRunConfigurationHelper(ws.project_dir)
        cfg = rc_helper.default_config(
            module_name="app",
            variant="debug",
            compile_command=f"{gradlew} :app:assembleDebug :split_classloader_feature:assembleDebug",
            output_apk_name=SPLIT_OUTPUT_APKS,
            name="app splitDebug",
        )
        rc_helper.save_and_select(cfg)

        worker_name = (
            "tier3_isolated_split_classloader" if isolated_splits else "tier3_split_classloader"
        )
        worker = self.create_worker(name=worker_name)
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=self.device.serial,
        )

        try:
            self.device.uninstall(APP_PACKAGE)
            self.device.shell(["rm", "-rf", "/data/local/tmp/jugg"], timeout=15, check=False)

            baseline = client.gradle_build(timeout=600)
            self.assert_cli_ok(baseline, f"{worker_name} baseline gradle-build")
            self.assertIs(baseline.is_compile_success, True, f"baseline={baseline.json_data}")
            self.assertIs(baseline.is_deploy_success, True, f"baseline={baseline.json_data}")

            pm_paths = self.device.shell(["pm", "path", APP_PACKAGE], timeout=15, check=True)
            installed_apks = [
                line.strip() for line in pm_paths.stdout.splitlines() if line.startswith("package:")
            ]
            self.assertEqual(
                len(installed_apks),
                2,
                f"Expected base and feature split APKs installed, got: {installed_apks}",
            )

            if isolated_splits:
                merged_manifest = ws.read_text(
                    "build/app/intermediates/merged_manifest/debug/AndroidManifest.xml"
                )
                self.assertIn(
                    'android:isolatedSplits="true"',
                    merged_manifest,
                    f"Expected android:isolatedSplits=\"true\" in merged manifest:\n{merged_manifest}",
                )

            self._force_android_n_classloader_on_next_launch()

            main_src = ws.read_text(MAIN_ACTIVITY_REL)
            patched = (
                _add_isolated_split_classloader_probe(main_src)
                if isolated_splits
                else _add_split_runtime_probe(main_src)
            )
            ws.write_text(MAIN_ACTIVITY_REL, patched)
            self.assert_cli_ok(
                client.status(refresh_changes=True, timeout=60),
                f"{worker_name} status refresh",
            )

            self.device.logcat_clear()
            deploy_res = client.deploy(always_restart_app=True, timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("MainActivity.kt",),
                context=f"{worker_name} incremental deploy",
            )

            self.device.wait_for_log(r"\[JUGG_SPLIT\]", tag=SPLIT_LOG_TAG, timeout=20.0)
            return self.device.logcat_dump(tag=SPLIT_LOG_TAG, lines=200)
        finally:
            self._restore_split_runtime_state()

    def test_01_hotfix_keeps_installed_split_types_in_one_classloader(self) -> None:
        """Verify AndroidNClassLoader keeps base and installed split feature types in one ClassLoader."""
        logcat = self._run_split_classloader_case(isolated_splits=False)
        self.assertIn(SPLIT_SUCCESS_MARKER, logcat, f"Unexpected split logcat:\n{logcat}")
        self.assertIn(
            "com.sickworm.intellij.jugg.hotfix.AndroidNClassLoader",
            logcat,
            f"Expected AndroidNClassLoader in split logcat:\n{logcat}",
        )
        self.assertNotIn("[JUGG_SPLIT] failed", logcat, f"Split probe failed:\n{logcat}")

    def test_02_hotfix_does_not_flatten_isolated_splits(self) -> None:
        """Verify AndroidNClassLoader does not flatten isolatedSplits feature APK into base ClassLoader."""
        logcat = self._run_split_classloader_case(isolated_splits=True)
        self.assertIn(
            "com.sickworm.intellij.jugg.hotfix.AndroidNClassLoader",
            logcat,
            f"Expected AndroidNClassLoader in isolated split logcat:\n{logcat}",
        )
        self.assertNotIn(
            "split_split_classloader_feature.apk",
            logcat,
            f"Isolated split APK must not be flattened into base ClassLoader:\n{logcat}",
        )
        self.assertNotIn("[JUGG_SPLIT] failed", logcat, f"Isolated split probe failed:\n{logcat}")
