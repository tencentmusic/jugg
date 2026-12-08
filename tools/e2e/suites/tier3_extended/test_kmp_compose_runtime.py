"""Tier 3 E2E suite: Kotlin 2.1 KMP Compose resources and expect/actual runtime freshness."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import Dict, Optional
import unittest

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
    MAIN_ACTIVITY,
    assert_incremental_deploy_ok,
    resolve_tier2_device,
)

MAIN_ACTIVITY_REL = "app/src/main/java/com/example/myapplication/MainActivity.kt"
COMPOSE_RES_EXTENDED_STRINGS_REL = (
    "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml"
)
KMP_COMMON_LABEL_REL = (
    "kmpCompose/src/commonMain/kotlin/com/sickworm/jugg/demo/kmp/PlatformLabel.kt"
)
KMP_ACTUAL_LABEL_REL = (
    "kmpCompose/src/androidMain/kotlin/com/sickworm/jugg/demo/kmp/PlatformLabel.android.kt"
)
KMP_LOG_TAG = "KmpComposeFlow"


def _detect_java_major_version() -> Optional[int]:
    """Detect the major JDK version used by JAVA_HOME or PATH java."""
    java_home = os.environ.get("JAVA_HOME", "").strip()
    java_exe = "java.exe" if sys.platform == "win32" else "java"
    java_bin = str(Path(java_home) / "bin" / java_exe) if java_home else java_exe
    try:
        proc = subprocess.run(
            [java_bin, "-version"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
    except OSError:
        return None
    output = (proc.stderr or "") + "\n" + (proc.stdout or "")
    match = re.search(r'version\s+"(\d+)(?:\.(\d+))?', output)
    if not match:
        return None
    major = int(match.group(1))
    if major == 1 and match.group(2):
        return int(match.group(2))
    return major


def _inject_kmp_runtime_probes(source: str) -> str:
    """Inject Compose-resource and expect/actual runtime probes into MainActivity.onCreate."""
    probe = (
        "kotlin.concurrent.thread {\n"
        "            val snapshot = kotlinx.coroutines.runBlocking {\n"
        "                com.sickworm.jugg.demo.kmp.KmpComposeAndroidResourceCase.runtimeSnapshot()\n"
        "            }\n"
        f'            Log.i("{KMP_LOG_TAG}", "[JUGG_KMP] $snapshot")\n'
        "        }\n"
        "        Log.i(\n"
        f'            "{KMP_LOG_TAG}",\n'
        '            "[JUGG_KMP_BUSINESS] ${com.sickworm.jugg.demo.kmp.platformMarker()}|" +\n'
        "                com.sickworm.jugg.demo.kmp.platformLabel(),\n"
        "        )"
    )
    benchmark = "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)"
    if benchmark not in source:
        raise RuntimeError("Could not find benchmark marker in MainActivity.kt")
    return source.replace(benchmark, f"{benchmark}\n        {probe}", 1)


def _snapshot_compile_log_offsets(log_dir: Path) -> Dict[Path, int]:
    offsets: Dict[Path, int] = {}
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


def _read_compile_logs_since(log_dir: Path, before_offsets: Dict[Path, int]) -> str:
    if not log_dir.is_dir():
        return ""
    seen = set()
    real_files = []
    for path in log_dir.glob("compile_*.log"):
        try:
            resolved = path.resolve()
            if resolved.is_file() and resolved not in seen:
                seen.add(resolved)
                real_files.append(resolved)
        except OSError:
            continue
    real_files.sort(key=lambda p: p.stat().st_mtime)
    chunks = []
    for resolved in real_files:
        start = before_offsets.get(resolved, 0)
        data = resolved.read_bytes()
        if len(data) > start:
            chunks.append(data[start:].decode("utf-8", errors="replace"))
    return "\n".join(chunks)


class TestKmpComposeRuntimeE2e(E2eTestCase):
    """Verify Kotlin 2.1 KMP Compose resource freshness and expect/actual incremental runtime updates."""

    device: AdbDevice
    device_manager: Optional[DeviceManager]
    workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    baseline_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        if shutil.which("bash") is None:
            raise unittest.SkipTest("bash is required to execute switch-kotlin-version.sh")
        java_major = _detect_java_major_version()
        if java_major is not None and java_major < 17:
            raise unittest.SkipTest(
                f"AGP 8.0.2 (Kotlin 2.1 profile) requires JDK 17+, host JDK is {java_major}"
            )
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

            switcher = cls.workspace.path("switch-kotlin-version.sh")
            switch_proc = subprocess.run(
                ["bash", str(switcher), "2.1"],
                cwd=str(cls.workspace.project_dir),
                capture_output=True,
                text=True,
                timeout=60,
                check=False,
            )
            if switch_proc.returncode != 0:
                raise RuntimeError(
                    f"switch-kotlin-version.sh 2.1 failed (rc={switch_proc.returncode}):\n"
                    f"STDOUT:\n{switch_proc.stdout}\nSTDERR:\n{switch_proc.stderr}"
                )
            backup_dir = cls.workspace.path(".kotlin-version-backup")
            if backup_dir.exists():
                shutil.rmtree(str(backup_dir))

            main_src = cls.workspace.read_text(MAIN_ACTIVITY_REL)
            cls.workspace.write_text(MAIN_ACTIVITY_REL, _inject_kmp_runtime_probes(main_src))
            cls.workspace.commit(
                "e2e fixture: switch to Kotlin 2.1 + AGP 8.0.2 and inject KMP runtime probes"
            )

            cls.worker = IsolatedWorker(ctx=ctx, name="tier3_kmp_compose_runtime")
            cls.client = JuggClient(
                cls.worker,
                project_dir=cls.workspace.project_dir,
                default_serial=cls.device.serial,
            )

            cls.device.logcat_clear()
            cls.baseline_result = cls.client.gradle_build(timeout=900)
            if (
                not cls.baseline_result.ok
                or cls.baseline_result.is_compile_success is not True
                or cls.baseline_result.is_deploy_success is not True
            ):
                raise RuntimeError(
                    "KMP Compose Kotlin 2.1 baseline gradle-build failed in setUpClass: "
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

    def _resolve_log_dir(self, result: CliResult) -> Path:
        log_path_raw = str(result.data.get("logPath") or "").strip()
        if log_path_raw:
            return Path(log_path_raw).parent
        return self.workspace.project_dir / "build" / "jugg" / "log"

    def _assert_no_compose_gradle_tasks(self, compile_log: str, context: str) -> None:
        for forbidden in ("./gradlew", "generateComposeResClass", "generateResourceAccessors"):
            self.assertNotIn(
                forbidden,
                compile_log,
                f"{context}: unexpected {forbidden!r} in incremental compile log:\n{compile_log}",
            )

    def _launch_main_and_wait_kmp_log(self, expected_substring: str, timeout: float = 20.0) -> str:
        self.device.wake_and_unlock()
        self.device.force_stop(APP_PACKAGE)
        self.device.logcat_clear()
        self.device.start_activity(MAIN_ACTIVITY, wait=True, check=True)
        return self.device.wait_for_log(
            re.escape(expected_substring),
            tag=KMP_LOG_TAG,
            timeout=timeout,
        )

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

    def test_01_compose_resources_extended_runtime_freshness(self) -> None:
        """Consume baseline composeResourcesExtended values first, then verify incremental runtime update."""
        try:
            baseline_line = self._launch_main_and_wait_kmp_log("|Android baseline title")
            self.assertIn(
                "[JUGG_KMP]",
                baseline_line,
                f"Baseline Compose resources not consumed before incremental deploy: {baseline_line}",
            )

            self.workspace.replace_text(
                COMPOSE_RES_EXTENDED_STRINGS_REL,
                "Baseline title",
                "Runtime common",
            )
            self.workspace.replace_text(
                COMPOSE_RES_EXTENDED_STRINGS_REL,
                "Android baseline title",
                "Runtime android",
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "composeResourcesExtended status refresh",
            )

            log_dir = self._resolve_log_dir(self.baseline_result)
            before_offsets = _snapshot_compile_log_offsets(log_dir)
            deploy_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("strings.xml",),
                context="composeResourcesExtended incremental deploy",
            )
            self._assert_no_compose_gradle_tasks(
                _read_compile_logs_since(log_dir, before_offsets),
                "composeResourcesExtended incremental deploy",
            )

            updated_line = self._launch_main_and_wait_kmp_log("|Runtime android")
            self.assertIn(
                "[JUGG_KMP]",
                updated_line,
                f"Updated Compose resources were not consumed after cached baseline: {updated_line}",
            )
            self.assertIn("Runtime common", updated_line)
        finally:
            self._restore_and_sync_baseline("test_01_compose_resources_extended")

    def test_02_kmp_business_expect_actual_runtime_updates(self) -> None:
        """Verify incremental updates to KMP commonMain expect and androidMain actual sources at runtime."""
        try:
            baseline_line = self._launch_main_and_wait_kmp_log("[JUGG_KMP_BUSINESS]")
            self.assertIn(
                "common:baseline|Android",
                baseline_line,
                f"Unexpected baseline KMP expect/actual log: {baseline_line}",
            )

            log_dir = self._resolve_log_dir(self.baseline_result)

            # Round 1: edit commonMain source (PlatformLabel.kt).
            self.workspace.replace_text(KMP_COMMON_LABEL_REL, ":baseline", ":runtime common")
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "KMP commonMain status refresh",
            )
            before_r1 = _snapshot_compile_log_offsets(log_dir)
            res_r1 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r1,
                expected_filenames=("PlatformLabel.kt",),
                context="KMP commonMain incremental deploy",
            )
            self._assert_no_compose_gradle_tasks(
                _read_compile_logs_since(log_dir, before_r1),
                "KMP commonMain incremental deploy",
            )

            line_r1 = self._launch_main_and_wait_kmp_log("[JUGG_KMP_BUSINESS] common:runtime common|Android")
            self.assertIn("common:runtime common|Android", line_r1)

            # Round 2: edit androidMain actual source (PlatformLabel.android.kt).
            self.workspace.replace_text(KMP_ACTUAL_LABEL_REL, '"Android"', '"Runtime Android"')
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "KMP androidMain actual status refresh",
            )
            before_r2 = _snapshot_compile_log_offsets(log_dir)
            res_r2 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r2,
                expected_filenames=("PlatformLabel.android.kt",),
                context="KMP androidMain actual incremental deploy",
            )
            self._assert_no_compose_gradle_tasks(
                _read_compile_logs_since(log_dir, before_r2),
                "KMP androidMain actual incremental deploy",
            )

            line_r2 = self._launch_main_and_wait_kmp_log(
                "[JUGG_KMP_BUSINESS] common:runtime common|Runtime Android"
            )
            self.assertIn("common:runtime common|Runtime Android", line_r2)
        finally:
            self._restore_and_sync_baseline("test_02_kmp_business_expect_actual")
