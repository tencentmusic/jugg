"""Tier 1 E2E suite: Gradle baseline, incremental compile matrix, console output, and concurrency."""

from __future__ import annotations

import json
import os
from pathlib import Path
import select
import signal
import subprocess
import sys
import time
from typing import Optional, Sequence
import zipfile

from tools.e2e.harness import (
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    E2eTestCase,
    IncrementalCaseSpec,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"

ABC_JAVA_REL = "app/src/main/java/com/example/myapplication/ABC.java"
MAIN_ACTIVITY_REL = "app/src/main/java/com/example/myapplication/MainActivity.kt"
STRINGS_XML_REL = "app/src/main/res/values/strings.xml"
DB_LAYOUT_REL = "app/src/main/res/layout/activity_data_binding_kotlin_demo.xml"
DB_ACTIVITY_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/databinding/"
    "DataBindingKotlinDemoActivity.kt"
)
MOSHI_USER_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/ksp/User.kt"
LIB1_PARENT_MODEL_REL = "library1/src/main/java/com/example/library1/issue75/ParentModel.java"
APP_ISSUE75_PROBE_REL = "app/src/main/java/com/example/myapplication/issue75/Issue75Probe.kt"


def _run_git(project_dir: Path, *args: str) -> None:
    env = os.environ.copy()
    env.setdefault("GIT_TERMINAL_PROMPT", "0")
    subprocess.run(
        ["git", *args],
        cwd=str(project_dir),
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )


def _seed_cross_module_constref(workspace: ProjectWorkspace) -> None:
    """Add a library1 compile-time constant referenced by app and commit it into the fixture."""
    workspace.replace_text(
        LIB1_PARENT_MODEL_REL,
        "public class ParentModel implements Parcelable {\n",
        "public class ParentModel implements Parcelable {\n"
        '    public static final String E2E_CROSS_MODULE_CONST = "const_v1";\n',
    )
    workspace.replace_text(
        APP_ISSUE75_PROBE_REL,
        "package com.example.myapplication.issue75\n\n",
        "package com.example.myapplication.issue75\n\n"
        "import com.example.library1.issue75.ParentModel\n\n",
    )
    workspace.replace_text(
        APP_ISSUE75_PROBE_REL,
        "    return value.title\n",
        "    return value.title + ParentModel.E2E_CROSS_MODULE_CONST\n",
    )
    _run_git(workspace.project_dir, "add", LIB1_PARENT_MODEL_REL, APP_ISSUE75_PROBE_REL)
    _run_git(workspace.project_dir, "commit", "-q", "-m", "Seed cross-module constref fixture")


def _cleanup_proc(proc: Optional[subprocess.Popen], timeout_s: float = 30.0) -> tuple[Optional[int], str, str]:
    """Wait for a spawned subprocess to exit, force-killing on timeout to avoid orphan processes."""
    if proc is None:
        return None, "", ""
    try:
        stdout, stderr = proc.communicate(timeout=timeout_s)
        return proc.returncode, stdout or "", stderr or ""
    except subprocess.TimeoutExpired:
        proc.kill()
        stdout, stderr = proc.communicate(timeout=10.0)
        return proc.returncode, stdout or "", stderr or ""


def _parse_json_output(stdout: str) -> Optional[dict]:
    text = stdout.strip()
    if not text:
        return None
    try:
        parsed = json.loads(text)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _find_apksigner() -> Optional[Path]:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        default_mac_sdk = Path.home() / "Library" / "Android" / "sdk"
        if default_mac_sdk.is_dir():
            sdk = str(default_mac_sdk)
    if not sdk:
        return None
    build_tools = Path(sdk) / "build-tools"
    if not build_tools.is_dir():
        return None
    exe_name = "apksigner.bat" if sys.platform == "win32" else "apksigner"
    candidates = [
        version_dir / exe_name
        for version_dir in sorted(build_tools.iterdir(), reverse=True)
        if version_dir.is_dir() and (version_dir / exe_name).is_file()
    ]
    return candidates[0] if candidates else None


class TestCompileAndCli(E2eTestCase):
    """Verify no-device gradle-build, incremental compile matrix, console modes, and concurrency."""

    workspace: ProjectWorkspace
    minimal_workspace: ProjectWorkspace
    worker: IsolatedWorker
    client: JuggClient
    minimal_client: JuggClient
    baseline_gradle_result: CliResult

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        ctx = get_runtime_context()
        cls.workspace = ProjectWorkspace.from_demo_project(
            repo_root=ctx.repo_root,
            keep_dir=ctx.keep_artifacts,
        )
        cls.minimal_workspace = None  # type: ignore[assignment]
        cls.worker = None  # type: ignore[assignment]
        try:
            _seed_cross_module_constref(cls.workspace)

            cls.minimal_workspace = ProjectWorkspace.create_minimal_gradle_project(
                name="concurrent_project_b",
                repo_root=ctx.repo_root,
                with_android_app=True,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(ctx=ctx, name="tier1_compile_and_cli")
            cls.client = JuggClient(cls.worker, project_dir=cls.workspace.project_dir)
            cls.minimal_client = JuggClient(
                cls.worker,
                project_dir=cls.minimal_workspace.project_dir,
            )

            # Establish one full Gradle baseline with explicit no-device isolation.
            cls.baseline_gradle_result = cls.client.gradle_build(
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=600,
            )
            if cls.baseline_gradle_result.is_compile_success is not True:
                raise RuntimeError(
                    "Baseline gradle-build did not compile APK in setUpClass: "
                    f"rc={cls.baseline_gradle_result.returncode}, "
                    f"message={cls.baseline_gradle_result.message!r}\n"
                    f"STDOUT:\n{cls.baseline_gradle_result.stdout}\n"
                    f"STDERR:\n{cls.baseline_gradle_result.stderr}"
                )

            # Pre-register Project B on the shared daemon so concurrent status checks
            # measure lock isolation rather than first-time project registration.
            reg = cls.minimal_client.status(
                refresh_changes=False,
                timeout=60,
            )
            if not reg.ok:
                raise RuntimeError(
                    f"Failed to register minimal workspace on shared daemon: {reg.stdout}\n{reg.stderr}"
                )
        except Exception:
            try:
                ArtifactCollector(ctx.artifacts_dir).collect(
                    f"{cls.__module__}.{cls.__name__}.setUpClass",
                    worker=cls.worker,
                    project_dir=cls.workspace.project_dir,
                )
            except Exception:
                pass
            if cls.worker is not None:
                cls.worker.close()
            if cls.minimal_workspace is not None:
                cls.minimal_workspace.close()
            cls.workspace.close()
            raise

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if getattr(cls, "worker", None) is not None:
                cls.worker.close()
        finally:
            try:
                if getattr(cls, "minimal_workspace", None) is not None:
                    cls.minimal_workspace.close()
            finally:
                if getattr(cls, "workspace", None) is not None:
                    cls.workspace.close()
                super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        self._e2e_workers.append(self.worker)
        self._e2e_workspaces.append(self.workspace)

    def _assert_incremental_compile_ok(
        self,
        result: CliResult,
        *,
        expected_filenames: Sequence[str] = (),
        context: str = "",
    ) -> None:
        self.assert_cli_ok(result, context)
        self.assertIs(
            result.is_compile_success,
            True,
            f"{context}: expected isCompileSuccess=True, got {result.json_data}",
        )
        self.assertNotIn(
            "Gradle build completed",
            result.message,
            f"{context}: unexpected fallback to full Gradle build: {result.json_data}",
        )
        run_result = result.data.get("runResult")
        if isinstance(run_result, dict):
            self.assertIs(
                run_result.get("isGradleCompile"),
                False,
                f"{context}: expected incremental compile (isGradleCompile=False): {result.json_data}",
            )
        if expected_filenames:
            self.assertIn(
                "Compiled files (total:",
                result.message,
                f"{context}: expected compiled files summary in message: {result.message!r}",
            )
            for fname in expected_filenames:
                self.assertIn(
                    fname,
                    result.message,
                    f"{context}: expected {fname!r} in message {result.message!r}",
                )

    def _wait_for_compiling_state(
        self,
        *,
        expected: bool,
        timeout_s: float = 30.0,
        interval_s: float = 0.25,
    ) -> CliResult:
        deadline = time.monotonic() + timeout_s
        last: Optional[CliResult] = None
        while True:
            result = self.client.status(
                refresh_changes=False,
                timeout=40,
            )
            self.assert_cli_ok(result, "status poll for isCompiling")
            last = result
            if bool(result.data.get("isCompiling")) == expected:
                return result
            if time.monotonic() >= deadline:
                return last
            time.sleep(interval_s)

    def _enable_delayed_gradle_command(self, delay_seconds: int) -> dict:
        """Temporarily prefix compileCommand with a cross-platform sleep so gradle-build crosses the 25s soft timeout."""
        helper = CliRunConfigurationHelper(self.workspace.project_dir)
        current = helper.load_current()
        if current is None:
            raise RuntimeError("Missing current_run_configuration.json after baseline build")
        original = dict(current)
        base_cmd = str(current.get("compileCommand", ""))
        delayed_cmd = (
            f'"{sys.executable}" -c "import time;time.sleep({int(delay_seconds)})" && {base_cmd}'
        )
        helper.update_current(compileCommand=delayed_cmd)
        return original

    def _restore_run_configuration(self, original: Optional[dict]) -> None:
        if original is None:
            return
        helper = CliRunConfigurationHelper(self.workspace.project_dir)
        helper.save_and_select(original)

    def test_01_no_device_gradle_build_terminal_contract(self) -> None:
        """Verify no-device gradle-build compiles APK, persists baseline, and reports deploy failure."""
        res = self.baseline_gradle_result
        self.assertIsNotNone(res.json_data, f"Expected JSON output from gradle-build: {res.stdout}")
        self.assertIs(res.is_compile_success, True, f"Expected compile success: {res.json_data}")
        self.assertIs(res.is_deploy_success, False, f"Expected deploy failure without device: {res.json_data}")
        self.assertFalse(res.ok, f"Expected overall gradle-build failure without device: {res.json_data}")
        self.assertEqual(res.data.get("status"), "failed")

        complete_flag = (
            self.workspace.project_dir
            / "build"
            / "jugg"
            / "database"
            / "compile_context.db"
            / "complete_flag"
        )
        self.assertTrue(complete_flag.is_file(), f"Missing persisted baseline flag: {complete_flag}")

        status = self.client.status(refresh_changes=True, timeout=60)
        self.assert_cli_ok(status, "post-baseline status")
        self.assertIs(status.data.get("hasBeenFullCompiled"), True)
        self.assertIs(status.data.get("needFallback"), False)
        self.assertIs(status.data.get("hasDevice"), False)

    def test_02_incremental_compile_matrix(self) -> None:
        """Verify Java, Kotlin, XML, DataBinding, KSP Moshi, and cross-module constref incremental builds."""
        cases = (
            IncrementalCaseSpec(
                name="java_method_body",
                edits=(
                    (
                        ABC_JAVA_REL,
                        'System.out.println("haha7");',
                        'System.out.println("haha7_e2e");',
                    ),
                ),
                tags=("ABC.java",),
            ),
            IncrementalCaseSpec(
                name="kotlin_method_body",
                edits=(
                    (
                        MAIN_ACTIVITY_REL,
                        "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)",
                        'Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER + "_e2e")',
                    ),
                ),
                tags=("MainActivity.kt",),
            ),
            IncrementalCaseSpec(
                name="xml_string_resource",
                edits=(
                    (
                        STRINGS_XML_REL,
                        "<string name=\"app_name\">My Application</string>",
                        "<string name=\"app_name\">My Application E2E</string>",
                    ),
                ),
                tags=("strings.xml",),
            ),
            IncrementalCaseSpec(
                name="databinding_layout_and_source",
                edits=(
                    (
                        DB_LAYOUT_REL,
                        'android:padding="16dp"',
                        'android:padding="20dp"',
                    ),
                    (
                        DB_ACTIVITY_REL,
                        'binding.user = User("John", 44)',
                        'binding.user = User("John E2E", 45)',
                    ),
                ),
                tags=("activity_data_binding_kotlin_demo.xml", "DataBindingKotlinDemoActivity.kt"),
            ),
            IncrementalCaseSpec(
                name="ksp_moshi_source",
                edits=(
                    (
                        MOSHI_USER_REL,
                        "    val profile: UserProfile? = null\n)",
                        '    val profile: UserProfile? = null,\n    val e2eTag: String = "e2e"\n)',
                    ),
                ),
                verify_fn=lambda ws: self.assertTrue(
                    ws.exists(
                        "build/jugg/build/staging/classes/"
                        "com/sickworm/jugg/demo/testcase/ksp/UserJsonAdapter.dex"
                    ),
                    "Expected KSP Moshi to stage UserJsonAdapter.dex incrementally",
                ),
                tags=("MoshiDemoActivity.kt",),
            ),
            IncrementalCaseSpec(
                name="cross_module_constref",
                edits=(
                    (
                        LIB1_PARENT_MODEL_REL,
                        'E2E_CROSS_MODULE_CONST = "const_v1";',
                        'E2E_CROSS_MODULE_CONST = "const_v2";',
                    ),
                ),
                verify_fn=self._verify_cross_module_constref,
                tags=("Issue75Probe.kt",),
            ),
        )

        for spec in cases:
            with self.subTest(case=spec.name):
                try:
                    if spec.name == "cross_module_constref":
                        self._wait_for_constref_full_scan(timeout_s=60.0)
                    spec.apply_edits(self.workspace)
                    refresh = self.client.status(
                        refresh_changes=True,
                        timeout=60,
                    )
                    self.assert_cli_ok(refresh, f"{spec.name} status refresh")

                    result = self.client.compile(timeout=180)
                    self._assert_incremental_compile_ok(
                        result,
                        expected_filenames=spec.tags,
                        context=spec.name,
                    )
                    if spec.verify_fn is not None:
                        spec.verify_fn(self.workspace)
                finally:
                    self.workspace.restore_sources()

        # Sync restored sources incrementally, then restart the daemon so in-memory
        # unacknowledged constref diffs (which normally clear on deploy commit) do not
        # trigger extra consumer recompiles in subsequent compile-only tests.
        self.client.status(refresh_changes=True, timeout=60)
        sync_res = self.client.compile(timeout=180)
        self._assert_incremental_compile_ok(sync_res, context="post-matrix sync")
        stop_res = self.worker.stop(timeout=30)
        self.assertEqual(stop_res.returncode, 0, f"post-matrix stop failed: {stop_res.stderr}")
        restarted = self.client.status(
            refresh_changes=True,
            env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            timeout=120,
        )
        self.assert_cli_ok(restarted, "post-matrix daemon restart status")
        rereg = self.minimal_client.status(refresh_changes=False, timeout=60)
        self.assert_cli_ok(rereg, "post-matrix minimal workspace re-register")

    def _wait_for_constref_full_scan(self, timeout_s: float = 60.0) -> None:
        """Wait until ConstRefEngine finishes its deferred initial full scan."""
        marker = "ConstRefEngine full scan progress, final=true"
        deadline = time.monotonic() + timeout_s
        while True:
            log_candidates: list[Path] = []
            logs_root = self.worker.jugg_root_dir / "log"
            if logs_root.is_dir():
                log_candidates.extend(logs_root.rglob("compile_latest.log"))
            project_log = self.workspace.project_dir / "build" / "jugg" / "log" / "compile_latest.log"
            if project_log.is_file():
                log_candidates.append(project_log)
            for log_path in log_candidates:
                try:
                    if marker in log_path.read_text(encoding="utf-8", errors="replace"):
                        return
                except OSError:
                    continue
            if time.monotonic() >= deadline:
                self.fail(
                    f"Timed out after {timeout_s:.0f}s waiting for ConstRefEngine initial full scan "
                    f"({marker!r}) in {[str(p) for p in log_candidates]}"
                )
            time.sleep(0.5)

    def _verify_cross_module_constref(self, ws: ProjectWorkspace) -> None:
        parent_dex = ws.path(
            "build/jugg/build/staging/classes/"
            "com/example/library1/issue75/ParentModel.dex"
        )
        self.assertTrue(
            parent_dex.is_file(),
            f"Expected modified constant producer to be staged at {parent_dex}",
        )
        self.assertIn(
            b"const_v2",
            parent_dex.read_bytes(),
            f"Expected updated constant value 'const_v2' inside {parent_dex}",
        )
        probe_dex = ws.path(
            "build/jugg/build/staging/classes/"
            "com/example/myapplication/issue75/Issue75ProbeKt.dex"
        )
        self.assertTrue(
            probe_dex.is_file(),
            f"Expected cross-module constref consumer to be staged at {probe_dex}",
        )
        self.assertIn(
            b"const_v2",
            probe_dex.read_bytes(),
            f"Expected updated constant value 'const_v2' inside {probe_dex}",
        )

    def test_03_syntax_error_failure_and_recovery(self) -> None:
        """Verify syntax error fails compile with diagnostics and restoring recovers incrementally."""
        try:
            self.workspace.replace_text(
                MAIN_ACTIVITY_REL,
                "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)",
                "val brokenSyntax: Int = ;;;",
            )
            self.client.status(refresh_changes=True, timeout=60)
            failed = self.client.compile(timeout=180)

            self.assertFalse(failed.ok, f"Expected syntax error compile to fail: {failed.json_data}")
            self.assertIs(failed.is_compile_success, False, f"Expected isCompileSuccess=False: {failed.json_data}")
            self.assertEqual(failed.data.get("status"), "failed")
            detail = failed.data.get("detail") or failed.message
            self.assertTrue(
                isinstance(detail, str) and len(detail.strip()) > 0,
                f"Expected non-empty diagnostic detail on syntax failure: {failed.json_data}",
            )

            # Calling Git refresh (`status --refresh-changes`) while the broken file is unchanged
            # must preserve failed-compile tracking instead of dropping it or reporting no-op.
            refreshed = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refreshed, "status refresh after failed syntax compile")
            retry_failed = self.client.compile(timeout=180)
            self.assertFalse(
                retry_failed.ok,
                f"Expected retry compile after Git refresh to keep failing: {retry_failed.json_data}",
            )
            self.assertIs(
                retry_failed.is_compile_success,
                False,
                f"Expected isCompileSuccess=False on unfixed retry: {retry_failed.json_data}",
            )
            self.assertNotIn(
                "No pending file changes",
                retry_failed.message,
                f"Git refresh must not drop failed compile state into no-op: {retry_failed.json_data}",
            )
        finally:
            self.workspace.restore_sources()

        self.client.status(refresh_changes=True, timeout=60)
        recovered = self.client.compile(timeout=180)
        self._assert_incremental_compile_ok(
            recovered,
            expected_filenames=("MainActivity.kt",),
            context="syntax error recovery",
        )

    def test_04_console_output_contracts(self) -> None:
        """Verify --console=json produces pure JSON and plain/rich exit cleanly."""
        json_status = self.client.status(
            refresh_changes=False,
            console="json",
            timeout=60,
        )
        self.assertEqual(json_status.returncode, 0, f"stderr={json_status.stderr}")
        parsed_status = json.loads(json_status.stdout)
        self.assertIsInstance(parsed_status, dict)
        self.assertEqual(parsed_status.get("status"), "OK")

        json_compile = self.client.compile(console="json", timeout=180)
        self.assertEqual(json_compile.returncode, 0, f"stderr={json_compile.stderr}")
        parsed_compile = json.loads(json_compile.stdout)
        self.assertIsInstance(parsed_compile, dict)
        self.assertEqual(parsed_compile.get("status"), "OK")

        for mode in ("plain", "rich"):
            with self.subTest(console=mode):
                st = self.client.status(
                    refresh_changes=False,
                    console=mode,
                    timeout=60,
                )
                self.assertEqual(st.returncode, 0, f"status --console={mode} failed: {st.stderr}")
                self.assertIn("hasBeenFullCompiled: true", st.stdout)

                cp = self.client.compile(console=mode, timeout=180)
                self.assertEqual(cp.returncode, 0, f"compile --console={mode} failed: {cp.stderr}")
                self.assertIn("status: OK", cp.stdout)

    def test_05_if_compiling_interrupt_and_subsequent_compile(self) -> None:
        """Verify --if-compiling interrupt cancels an active build and leaves the project healthy."""
        bg_proc: Optional[subprocess.Popen] = None
        original_cfg: Optional[dict] = None
        try:
            # Delay exceeds CompileJobManager's 25s soft timeout so the build enters async polling
            # while still running, without mutating build outputs before interruption.
            original_cfg = self._enable_delayed_gradle_command(32)
            bg_proc = self.client.spawn(
                "gradle-build",
                console="json",
                serial=NO_DEVICE_SERIAL,
                if_compiling="interrupt",
            )
            # While Project A is inside the initial 25s soft-timeout window, Project B must not block.
            time.sleep(1.5)
            snap_b = self.minimal_client.status(refresh_changes=False, timeout=15)
            self.assert_cli_ok(snap_b, "concurrent status on Project B during interrupt setup")
            self.assertLess(snap_b.duration_s, 5.0, f"Project B status blocked for {snap_b.duration_s:.2f}s")
            self.assertIs(snap_b.data.get("isCompiling"), False)

            # Wait until gradle-build crosses the 25s soft timeout and exposes isCompiling=True.
            active_status = self._wait_for_compiling_state(expected=True, timeout_s=50.0)
            self.assertIs(
                active_status.data.get("isCompiling"),
                True,
                f"Background gradle-build did not enter isCompiling=True: {active_status.json_data}",
            )

            # Restore the original compileCommand before interrupting so incremental compile matches baseline.
            self._restore_run_configuration(original_cfg)
            original_cfg = None

            interrupt_res = self.client.compile(if_compiling="interrupt", timeout=180)
            self.assert_cli_ok(interrupt_res, "compile --if-compiling interrupt")
            self.assertIs(interrupt_res.is_compile_success, True)

            bg_rc, bg_out, bg_err = _cleanup_proc(bg_proc, timeout_s=120.0)
            bg_proc = None
            bg_json = _parse_json_output(bg_out)
            self.assertIsNotNone(
                bg_json,
                f"Expected JSON from interrupted background gradle-build (rc={bg_rc}): "
                f"out={bg_out!r} err={bg_err!r}",
            )
            assert bg_json is not None
            self.assertEqual(
                bg_json.get("data", {}).get("status"),
                "canceled",
                f"Expected interrupted background gradle-build status 'canceled': {bg_json}",
            )

            idle = self._wait_for_compiling_state(expected=False, timeout_s=60.0)
            self.assertIs(idle.data.get("isCompiling"), False)

            # Confirm the project remains healthy for a subsequent incremental compile.
            self.workspace.replace_text(
                ABC_JAVA_REL,
                'System.out.println("haha7");',
                'System.out.println("haha7_after_interrupt");',
            )
            self.client.status(refresh_changes=True, timeout=60)
            followup = self.client.compile(timeout=180)
            self._assert_incremental_compile_ok(
                followup,
                expected_filenames=("ABC.java",),
                context="post-interrupt incremental compile",
            )
            abc_dex = self.workspace.path(
                "build/jugg/build/staging/classes/com/example/myapplication/ABC.dex"
            )
            self.assertTrue(
                abc_dex.is_file(),
                f"Expected post-interrupt incremental compile to stage {abc_dex}",
            )
            self.assertIn(
                b"haha7_after_interrupt",
                abc_dex.read_bytes(),
                f"Expected updated string 'haha7_after_interrupt' inside {abc_dex}",
            )
        finally:
            self._restore_run_configuration(original_cfg)
            _cleanup_proc(bg_proc, timeout_s=30.0)
            self.workspace.restore_sources()
            self._wait_for_compiling_state(expected=False, timeout_s=60.0)

    # Tail tests (test_06 / test_07): test_06 completes a delayed gradle-build that updates
    # persisted FullBuildInfo.compileCommand, so incremental compile tests must stay before test_06.
    def test_06_concurrent_status_and_if_compiling_wait(self) -> None:
        """Verify status returns promptly during active builds and --if-compiling wait serializes."""
        bg_proc: Optional[subprocess.Popen] = None
        wait_proc: Optional[subprocess.Popen] = None
        original_cfg: Optional[dict] = None
        try:
            # 16s pre-delay + ~18s Gradle build reliably crosses the 25s soft timeout while finishing promptly.
            original_cfg = self._enable_delayed_gradle_command(16)
            bg_proc = self.client.spawn(
                "gradle-build",
                console="json",
                serial=NO_DEVICE_SERIAL,
                if_compiling="interrupt",
            )
            # Project B on the same daemon must respond promptly while Project A is compiling.
            time.sleep(1.5)
            snap_b = self.minimal_client.status(refresh_changes=False, timeout=15)
            self.assert_cli_ok(snap_b, "concurrent status on Project B")
            self.assertLess(snap_b.duration_s, 5.0, f"Project B status blocked for {snap_b.duration_s:.2f}s")
            self.assertIs(snap_b.data.get("isCompiling"), False)

            # Wait until Project A crosses the 25s soft timeout and enters async polling.
            active_status = self._wait_for_compiling_state(expected=True, timeout_s=50.0)
            self.assertIs(
                active_status.data.get("isCompiling"),
                True,
                f"Background gradle-build did not enter isCompiling=True: {active_status.json_data}",
            )

            # Read-only status snapshot on Project A must return without waiting for build completion.
            snap_a = self.client.status(refresh_changes=False, timeout=15)
            self.assert_cli_ok(snap_a, "concurrent status on Project A")
            self.assertLess(snap_a.duration_s, 8.0, f"Project A status blocked for {snap_a.duration_s:.2f}s")
            self.assertIs(snap_a.data.get("isCompiling"), True)

            # Spawn compile with --if-compiling wait while gradle-build is still active.
            wait_proc = self.client.spawn(
                "compile",
                console="json",
                if_compiling="wait",
            )

            bg_rc, bg_out, bg_err = _cleanup_proc(bg_proc, timeout_s=300.0)
            bg_proc = None
            wait_rc, wait_out, wait_err = _cleanup_proc(wait_proc, timeout_s=180.0)
            wait_proc = None

            bg_json = _parse_json_output(bg_out)
            self.assertIsNotNone(bg_json, f"Expected JSON from background gradle-build: out={bg_out} err={bg_err}")
            bg_data = bg_json.get("data", {}) if isinstance(bg_json, dict) else {}
            self.assertNotEqual(
                bg_data.get("status"),
                "canceled",
                f"--if-compiling wait must not cancel the active gradle-build: {bg_json}",
            )
            self.assertIs(
                bg_data.get("isCompileSuccess"),
                True,
                f"Expected background gradle-build compile success: {bg_json}",
            )

            self.assertEqual(wait_rc, 0, f"--if-compiling wait exited {wait_rc}: out={wait_out} err={wait_err}")
            wait_json = _parse_json_output(wait_out)
            self.assertIsNotNone(wait_json, f"Expected JSON from waiting compile: out={wait_out} err={wait_err}")
            assert wait_json is not None
            self.assertEqual(wait_json.get("status"), "OK", f"wait compile failed: {wait_json}")
            self.assertEqual(wait_json.get("data", {}).get("status"), "success", f"wait compile failed: {wait_json}")
        finally:
            self._restore_run_configuration(original_cfg)
            _cleanup_proc(wait_proc, timeout_s=15.0)
            _cleanup_proc(bg_proc, timeout_s=30.0)
            self._wait_for_compiling_state(expected=False, timeout_s=60.0)

    def test_07_sigint_exits_130_without_traceback(self) -> None:
        """Verify Ctrl-C (SIGINT) during compile wait exits 130 cleanly with no Python traceback."""
        if sys.platform == "win32":
            self.skipTest("POSIX SIGINT test is Unix-specific")

        bg_proc: Optional[subprocess.Popen] = None
        wait_proc: Optional[subprocess.Popen] = None
        original_cfg: Optional[dict] = None
        try:
            # Delay ensures gradle-build crosses the 25s soft timeout and remains active while
            # wait_proc connects and prints its waiting progress line.
            original_cfg = self._enable_delayed_gradle_command(30)
            bg_proc = self.client.spawn(
                "gradle-build",
                console="json",
                serial=NO_DEVICE_SERIAL,
                if_compiling="interrupt",
            )
            active_status = self._wait_for_compiling_state(expected=True, timeout_s=50.0)
            self.assertIs(
                active_status.data.get("isCompiling"),
                True,
                f"Background gradle-build did not enter isCompiling=True: {active_status.json_data}",
            )
            self.assertIsNone(
                bg_proc.poll(),
                "Background gradle-build exited before waiting compile could be spawned",
            )

            wait_proc = self.client.spawn(
                "compile",
                console="plain",
                if_compiling="wait",
                env_overrides={"PYTHONUNBUFFERED": "1"},
            )
            # Wait with select() until compile_call emits its initial progress line inside the
            # try/except KeyboardInterrupt block so SIGINT hits the CLI handler without hanging.
            assert wait_proc.stderr is not None
            if hasattr(select, "select") and sys.platform != "win32":
                ready, _, _ = select.select([wait_proc.stderr], [], [], 15.0)
                self.assertTrue(
                    bool(ready),
                    "Timed out waiting for compile --if-compiling wait stderr progress output",
                )
            first_err_line = wait_proc.stderr.readline()
            self.assertTrue(
                wait_proc.poll() is None,
                f"Expected waiting compile subprocess to remain running; stderr line={first_err_line!r}",
            )
            time.sleep(0.3)
            wait_proc.send_signal(signal.SIGINT)

            rc, out, rest_err = _cleanup_proc(wait_proc, timeout_s=15.0)
            wait_proc = None
            full_err = first_err_line + rest_err

            self.assertEqual(
                rc,
                130,
                f"Expected SIGINT exit code 130, got {rc}.\nSTDOUT:\n{out}\nSTDERR:\n{full_err}",
            )
            self.assertNotIn("Traceback", full_err, f"Unexpected Python traceback on stderr:\n{full_err}")
            self.assertNotIn("Traceback", out, f"Unexpected Python traceback on stdout:\n{out}")

            # Restore run config, cleanly stop the delayed background build, and confirm recovery.
            self._restore_run_configuration(original_cfg)
            original_cfg = None
            stop_res = self.worker.stop(timeout=30)
            self.assertEqual(
                stop_res.returncode,
                0,
                f"jugg stop after SIGINT failed: stdout={stop_res.stdout}\nstderr={stop_res.stderr}",
            )
            _cleanup_proc(bg_proc, timeout_s=30.0)
            bg_proc = None

            after_status = self.client.status(
                refresh_changes=True,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=120,
            )
            self.assert_cli_ok(after_status, "status after SIGINT recovery")
            self.assertIs(after_status.data.get("isCompiling"), False)
        finally:
            self._restore_run_configuration(original_cfg)
            _cleanup_proc(wait_proc, timeout_s=15.0)
            _cleanup_proc(bg_proc, timeout_s=30.0)
            if self.worker.list_active_lease_pids():
                self._wait_for_compiling_state(expected=False, timeout_s=60.0)

    def test_08_rich_progress_updates_promptly_without_double_ellipsis(self) -> None:
        """Verify gradle-build streams real Gradle progress well under 30s without double ellipsis."""
        cmd, env = self.client._build_command_and_env(
            "gradle-build",
            (),
            console="rich" if sys.platform != "win32" else "plain",
            serial=NO_DEVICE_SERIAL,
            if_compiling="interrupt",
            env_overrides={"PYTHONUNBUFFERED": "1"},
        )
        proc: Optional[subprocess.Popen] = None
        master_fd: Optional[int] = None
        slave_fd: Optional[int] = None
        started_at = time.monotonic()
        first_server_indicator_s: Optional[float] = None
        chunks: list[str] = []
        server_markers = ("Start gradle compiling...", "Configured ", "Executed :")
        gradle_detail_markers = ("Configured ", "Executed :")

        try:
            if sys.platform != "win32":
                import pty

                master_fd, slave_fd = pty.openpty()
                proc = subprocess.Popen(
                    cmd,
                    cwd=str(self.workspace.project_dir),
                    env=env,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=slave_fd,
                )
                os.close(slave_fd)
                slave_fd = None

                deadline = started_at + 240.0
                while time.monotonic() < deadline:
                    ready, _, _ = select.select([master_fd], [], [], 0.2)
                    if ready:
                        try:
                            data = os.read(master_fd, 4096)
                        except OSError:
                            break
                        if not data:
                            break
                        text = data.decode("utf-8", errors="replace")
                        chunks.append(text)
                        if first_server_indicator_s is None:
                            joined = "".join(chunks)
                            if any(marker in joined for marker in server_markers):
                                first_server_indicator_s = time.monotonic() - started_at
                    elif proc.poll() is not None:
                        break
                proc.communicate(timeout=30.0)
            else:
                proc = subprocess.Popen(
                    cmd,
                    cwd=str(self.workspace.project_dir),
                    env=env,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                assert proc.stderr is not None
                for line in proc.stderr:
                    chunks.append(line)
                    if first_server_indicator_s is None and any(marker in line for marker in server_markers):
                        first_server_indicator_s = time.monotonic() - started_at
                proc.communicate(timeout=30.0)
            proc = None
        finally:
            if slave_fd is not None:
                try:
                    os.close(slave_fd)
                except OSError:
                    pass
            if master_fd is not None:
                try:
                    os.close(master_fd)
                except OSError:
                    pass
            _cleanup_proc(proc, timeout_s=30.0)
            self._wait_for_compiling_state(expected=False, timeout_s=60.0)

        captured_stderr = "".join(chunks)
        self.assertIsNotNone(
            first_server_indicator_s,
            f"Expected server progress indicator during gradle-build; captured stderr:\n{captured_stderr[-2000:]}",
        )
        assert first_server_indicator_s is not None
        # Keep the budget well under the old 25s soft-timeout + 5s poll delay
        # while tolerating concurrent Gradle startup jitter on shared CI runners.
        self.assertLess(
            first_server_indicator_s,
            20.0,
            f"Server progress took too long ({first_server_indicator_s:.2f}s); captured:\n{captured_stderr[-2000:]}",
        )
        self.assertNotIn(
            "......",
            captured_stderr,
            f"Found duplicate ellipsis in spinner output:\n{captured_stderr[-2000:]}",
        )
        if sys.platform != "win32":
            self.assertTrue(
                any(marker in captured_stderr for marker in gradle_detail_markers),
                f"Expected live Gradle phase/task progress beyond 'Start gradle compiling...'; "
                f"captured:\n{captured_stderr[-2000:]}",
            )

    def test_09_export_apk_end_to_end_and_guards(self) -> None:
        """Verify export-apk guards, default/custom outputDir, DEX content, and apksigner verify."""
        # 1. Version advertises export-apk capability in standalone runtime.
        version_result = self.client.version(console="json")
        self.assertTrue(version_result.ok, repr(version_result))
        plugin_data = (version_result.json_data or {}).get("plugin", {}).get("data", {})
        self.assertIn("export-apk", plugin_data.get("capabilities") or [])

        # 2. Unbuilt project without full Gradle baseline returns NO_DEPLOY_BASELINE.
        no_baseline = self.minimal_client.export_apk(console="json")
        self.assertFalse(no_baseline.ok, repr(no_baseline))
        self.assertEqual(no_baseline.error_code, "NO_DEPLOY_BASELINE", repr(no_baseline))
        self.assertEqual(no_baseline.data.get("reason"), "noBaseline", repr(no_baseline))

        marker = "E2E_EXPORT_APK_MARKER_V1"
        original_abc = self.workspace.read_text(ABC_JAVA_REL)
        custom_out_rel = "CustomExportOut"
        existing_file = self.workspace.project_dir / "not_a_dir_export.txt"
        try:
            # 3. Uncompiled edit must block export-apk with uncompiledFiles.
            self.workspace.replace_text(ABC_JAVA_REL, '"haha7"', f'"{marker}"')
            uncompiled = self.client.export_apk(console="json")
            self.assertFalse(uncompiled.ok, repr(uncompiled))
            self.assertEqual(uncompiled.data.get("reason"), "uncompiledFiles", repr(uncompiled))
            uncompiled_paths = uncompiled.data.get("uncompiledFiles") or []
            self.assertTrue(
                any(Path(p).name == "ABC.java" for p in uncompiled_paths),
                f"Expected ABC.java in uncompiledFiles={uncompiled_paths}",
            )

            # 4. Compile incremental edit, then export to default directory.
            compile_res = self.client.compile(console="json")
            self.assertTrue(compile_res.ok, repr(compile_res))
            self.assertIs(compile_res.is_compile_success, True, repr(compile_res))

            default_export = self.client.export_apk(console="json")
            self.assertTrue(default_export.ok, repr(default_export))
            expected_default_dir = (self.workspace.project_dir / "build" / "jugg" / "export_apk").resolve()
            self.assertEqual(Path(default_export.data["outputDir"]).resolve(), expected_default_dir)
            apk_files = [Path(p) for p in default_export.data.get("apkFiles") or []]
            self.assertGreaterEqual(len(apk_files), 1, repr(default_export))
            self.assertEqual(default_export.data.get("exportedCount"), len(apk_files))
            self.assertGreaterEqual(default_export.data.get("incrementalItemCount", 0), 1)
            self.assertEqual(list(expected_default_dir.glob(".tmp_jugg_inc_*.apk")), [])

            exported_apk = apk_files[0]
            self.assertTrue(exported_apk.is_file(), f"Exported APK missing: {exported_apk}")
            self.assertTrue(exported_apk.name.startswith("jugg_inc_"), exported_apk.name)
            with zipfile.ZipFile(exported_apk) as zf:
                dex_entry = "assets/jugg_/com.example.myapplication.ABC.dex"
                self.assertIn(dex_entry, zf.namelist())
                self.assertIn(marker.encode("utf-8"), zf.read(dex_entry))

            apksigner = _find_apksigner()
            self.assertIsNotNone(apksigner, "Android SDK apksigner not found for signature verification")
            verify = subprocess.run(
                [str(apksigner), "verify", "--verbose", str(exported_apk)],
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(
                verify.returncode,
                0,
                f"apksigner verify failed:\nSTDOUT:\n{verify.stdout}\nSTDERR:\n{verify.stderr}",
            )

            # 5. Export to custom relative --output-dir.
            custom_export = self.client.export_apk(
                "--output-dir",
                custom_out_rel,
                console="json",
                cwd=self.workspace.project_dir,
            )
            self.assertTrue(custom_export.ok, repr(custom_export))
            expected_custom_dir = (self.workspace.project_dir / custom_out_rel).resolve()
            self.assertEqual(Path(custom_export.data["outputDir"]).resolve(), expected_custom_dir)
            custom_apk = Path((custom_export.data.get("apkFiles") or [])[0])
            self.assertTrue(custom_apk.is_file(), f"Custom exported APK missing: {custom_apk}")
            self.assertEqual(custom_apk.parent.resolve(), expected_custom_dir)

            # 6. Reject existing regular file as --output-dir.
            existing_file.write_text("occupied", encoding="utf-8")
            invalid_dir = self.client.export_apk(
                "--output-dir",
                str(existing_file),
                console="json",
            )
            self.assertFalse(invalid_dir.ok, repr(invalid_dir))
            self.assertEqual(invalid_dir.error_code, "INVALID_PARAMS", repr(invalid_dir))
            self.assertEqual(invalid_dir.data.get("reason"), "invalidOutputDir", repr(invalid_dir))
        finally:
            self.workspace.write_text(ABC_JAVA_REL, original_abc)
            if existing_file.exists():
                existing_file.unlink()
            self.client.compile(console="json")
