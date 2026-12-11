"""Tier 2 E2E suite: core incremental deploy flow and device-side runtime truth."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import sys
import tempfile
import time
from typing import Callable, Dict, List, Optional, Tuple

from tools.e2e.harness import (
    AdbDevice,
    ArtifactCollector,
    CliResult,
    CliRunConfigurationHelper,
    DeviceManager,
    E2eTestCase,
    IncrementalCaseSpec,
    IsolatedWorker,
    JuggClient,
    ProjectWorkspace,
    get_runtime_context,
)
from tools.e2e.suites.tier2_device_core._helpers import (
    APP_PACKAGE,
    MAIN_ACTIVITY,
    assert_incremental_compile_ok,
    assert_incremental_deploy_ok,
    dump_uiautomator_xml,
    launch_probe_and_read_snapshot,
    resolve_tier2_device,
    wait_for_constref_full_scan,
)

JAVA_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eJavaProbe.java"
KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
DYNAMIC_HELPER_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eDynamicHelper.kt"
)
TEMP_DELETE_HELPER_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eTempDeleteHelper.kt"
)
LIB_CONST_REL = "library1/src/main/java/com/sickworm/jugg/demo/lib/E2eLibConst.java"

STRINGS_XML_REL = "app/src/main/res/values/strings.xml"
COLORS_XML_REL = "app/src/main/res/values/colors.xml"
DIMENS_XML_REL = "app/src/main/res/values/dimens.xml"
ASSET_PROBE_REL = "app/src/main/assets/e2e_probe.txt"
LAYOUT_PROBE_REL = "app/src/main/res/layout/activity_e2e_probe.xml"
MANIFEST_REL = "app/src/main/AndroidManifest.xml"

DB_ACTIVITY_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/databinding/"
    "DataBindingKotlinDemoActivity.kt"
)
DB_LAYOUT_REL = "app/src/main/res/layout/activity_data_binding_kotlin_demo.xml"
INCREMENTAL_BINDING_ADAPTERS_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/databinding/"
    "IncrementalBindingAdapters.kt"
)
INCREMENTAL_SETTER_STORE_LAYOUT_REL = (
    "app/src/main/res/layout/activity_data_binding_incremental_setter_store.xml"
)
MULTI_ROOT_DB_MAIN_LAYOUT_REL = (
    "app/src/main/res/layout/activity_data_binding_multi_root.xml"
)
MULTI_ROOT_DB_DEBUG_PEER_REL = (
    "app/src/debug/res/layout/data_binding_multi_root_peer.xml"
)
MOSHI_USER_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/ksp/User.kt"
MOSHI_ACTIVITY_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/ksp/MoshiDemoActivity.kt"
)
BUTTERKNIFE_ACTIVITY_REL = (
    "app/src/main/java/com/sickworm/jugg/demo/testcase/butterknife/"
    "ButterKnifeDemoActivity.java"
)
KMP_COMPOSE_STRINGS_REL = (
    "kmpCompose/src/commonMain/composeResources/values/strings.xml"
)

DB_ACTIVITY_COMPONENT = (
    "com.example.myapplication/"
    "com.sickworm.jugg.demo.testcase.databinding.DataBindingKotlinDemoActivity"
)
MULTI_ROOT_DB_ACTIVITY_COMPONENT = (
    "com.example.myapplication/"
    "com.sickworm.jugg.demo.testcase.databinding.MultiRootDataBindingActivity"
)
MOSHI_ACTIVITY_COMPONENT = (
    "com.example.myapplication/"
    "com.sickworm.jugg.demo.testcase.ksp.MoshiDemoActivity"
)
BUTTERKNIFE_ACTIVITY_COMPONENT = (
    "com.example.myapplication/"
    "com.sickworm.jugg.demo.testcase.butterknife.ButterKnifeDemoActivity"
)
STYLE_MERGE_PROBE_COMPONENT = (
    "com.example.myapplication/"
    "com.sickworm.jugg.demo.testcase.style.StyleMergeProbeActivity"
)
STYLE_PROBE_LOG_TAG = "StyleMergeProbe"
STYLE_PROBE_FRAMEWORK_REL = "app/src/main/res/values/style_probe_framework.xml"
STYLE_PROBE_LOCAL_REL = "app/src/main/res/values/style_probe_local.xml"
STYLE_PROBE_PARENT_REL = "app/src/main/res/values/style_probe_parent.xml"
_STYLE_SUMMARY_RE = re.compile(
    r"(1 Framework item|2 Local item|3 Delete item|4 Remove parent|5 Configuration):\s*"
    r"color=([^,]+),\s*size=([^,]+),\s*token=(\S+)"
)


def _build_path_without_adb(shim_root: Path) -> str:
    """Return a PATH string with every directory containing ``adb`` excluded or shimmed.

    When a PATH directory contains ``adb`` alongside essential system binaries (such as
    ``java``, ``git``, or ``sh``), a symlink shim directory excluding only ``adb`` is
    created under ``shim_root`` so subprocesses can still launch the JVM and Gradle.
    """
    adb_names = {"adb", "adb.exe"}
    essential_tools = ("java", "java.exe", "git", "git.exe", "sh", "python3", "python")
    kept_entries: List[str] = []
    raw_path = os.environ.get("PATH", "")
    shim_idx = 0

    for raw_entry in raw_path.split(os.pathsep):
        if not raw_entry:
            continue
        entry_dir = Path(raw_entry)
        if not entry_dir.is_dir():
            kept_entries.append(raw_entry)
            continue
        has_adb = any((entry_dir / name).exists() for name in adb_names)
        if not has_adb:
            kept_entries.append(raw_entry)
            continue
        has_essential = any((entry_dir / tool).exists() for tool in essential_tools)
        if not has_essential:
            # Typical Android SDK platform-tools directory: drop completely.
            continue
        shim_dir = shim_root / f"bin_{shim_idx}"
        shim_idx += 1
        shim_dir.mkdir(parents=True, exist_ok=True)
        try:
            for child in entry_dir.iterdir():
                if child.name.lower() in adb_names:
                    continue
                target_link = shim_dir / child.name
                if not target_link.exists():
                    try:
                        os.symlink(str(child), str(target_link))
                    except OSError:
                        pass
            kept_entries.append(str(shim_dir))
        except OSError:
            continue
    return os.pathsep.join(kept_entries)


def _collect_project_diagnostic_text(result: CliResult, project_dir: Path) -> str:
    """Collect diagnostics strictly scoped to ``result`` and ``project_dir`` (never cross-project logs)."""
    chunks: List[str] = [
        result.message,
        str(result.data.get("detail") or ""),
    ]
    log_path_raw = str(result.data.get("logPath") or "").strip()
    if log_path_raw:
        log_path = Path(log_path_raw)
        if log_path.is_file():
            try:
                chunks.append(log_path.read_text(encoding="utf-8", errors="replace"))
            except OSError:
                pass
    proj_logs = project_dir / "build" / "jugg" / "log"
    if proj_logs.is_dir():
        for log_path in sorted(proj_logs.rglob("*.log")):
            try:
                chunks.append(log_path.read_text(encoding="utf-8", errors="replace"))
            except OSError:
                continue
    return "\n".join(chunks)


class TestDeployCoreFlow(E2eTestCase):
    """Verify full baseline install and incremental code/resource/annotation/recovery deploys."""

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
            # Uninstall any pre-existing app to verify clean first install during baseline.
            cls.device.uninstall(APP_PACKAGE)
            cls.workspace = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            cls.worker = IsolatedWorker(ctx=ctx, name="tier2_deploy_core_flow")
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
        """Restore workspace sources and deploy incrementally back to baseline."""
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

    def test_01_baseline_probe_values_on_device(self) -> None:
        """Verify clean first-install baseline probe values on the target emulator."""
        self.assertTrue(
            self.device.is_installed(APP_PACKAGE),
            f"Expected {APP_PACKAGE} to be installed after setUpClass gradle-build",
        )
        snap = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap.get("java"), "java_v1", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("kotlin"), "kotlin_v1", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("string"), "string_v1", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("color"), "#FF112233", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("dimen"), "16dp", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("asset"), "asset_v1", f"Unexpected snapshot: {snap}")
        self.assertEqual(snap.get("constref"), "lib_const_v1", f"Unexpected snapshot: {snap}")

    def test_02_incremental_code_deploy_matrix(self) -> None:
        """Verify Java, Kotlin, new helper class, and cross-module constref incremental deploys."""

        def _verify_probe(field: str, expected: str) -> Callable[[ProjectWorkspace], None]:
            def _check(_ws: ProjectWorkspace) -> None:
                snap = launch_probe_and_read_snapshot(self.device)
                self.assertEqual(
                    snap.get(field),
                    expected,
                    f"Expected probe {field}={expected!r}, got snapshot={snap}",
                )

            return _check

        cases: Tuple[IncrementalCaseSpec, ...] = (
            IncrementalCaseSpec(
                name="java_method_body",
                edits=((JAVA_PROBE_REL, 'return "java_v1";', 'return "java_v2";'),),
                verify_fn=_verify_probe("java", "java_v2"),
                tags=("E2eJavaProbe.java",),
            ),
            IncrementalCaseSpec(
                name="kotlin_method_body",
                edits=((KOTLIN_PROBE_REL, '"kotlin_v1"', '"kotlin_v2"'),),
                verify_fn=_verify_probe("kotlin", "kotlin_v2"),
                tags=("E2eKotlinProbe.kt",),
            ),
            IncrementalCaseSpec(
                name="new_helper_class_and_method",
                edits=(
                    (
                        DYNAMIC_HELPER_REL,
                        "package com.sickworm.jugg.demo.testcase.e2e\n\n"
                        "object E2eDynamicHelper {\n"
                        '    fun value(): String = "kotlin_new_cls_v2"\n'
                        "}\n",
                    ),
                    (
                        KOTLIN_PROBE_REL,
                        'fun getValue(): String = "kotlin_v1"',
                        "fun getValue(): String = E2eDynamicHelper.value()",
                    ),
                ),
                verify_fn=_verify_probe("kotlin", "kotlin_new_cls_v2"),
                tags=("E2eDynamicHelper.kt", "E2eKotlinProbe.kt"),
            ),
            IncrementalCaseSpec(
                name="cross_module_constref",
                edits=(
                    (
                        LIB_CONST_REL,
                        'public static final String VALUE = "lib_const_v1";',
                        'public static final String VALUE = "lib_const_v2";',
                    ),
                ),
                verify_fn=_verify_probe("constref", "lib_const_v2"),
                tags=("E2eLibConst.java",),
            ),
        )

        for spec in cases:
            with self.subTest(case=spec.name):
                try:
                    if spec.name == "cross_module_constref":
                        wait_for_constref_full_scan(self.worker, self.workspace, timeout_s=60.0)
                    spec.apply_edits(self.workspace)
                    refresh = self.client.status(refresh_changes=True, timeout=60)
                    self.assert_cli_ok(refresh, f"{spec.name} status refresh")

                    res = self.client.deploy(timeout=240)
                    assert_incremental_deploy_ok(
                        self,
                        res,
                        expected_filenames=spec.tags,
                        context=spec.name,
                    )
                    if spec.verify_fn is not None:
                        spec.verify_fn(self.workspace)
                finally:
                    self._restore_and_sync_baseline(spec.name)

    def test_03_compile_only_does_not_deploy_until_deploy(self) -> None:
        """Verify `jugg compile` leaves device unchanged until `jugg deploy` runs."""
        try:
            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_compile_only";',
            )
            refresh = self.client.status(refresh_changes=True, timeout=60)
            self.assert_cli_ok(refresh, "compile-only status refresh")

            compile_res = self.client.compile(timeout=180)
            assert_incremental_compile_ok(
                self,
                compile_res,
                expected_filenames=("E2eJavaProbe.java",),
                context="compile-only step",
            )

            before_deploy = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                before_deploy.get("java"),
                "java_v1",
                f"Device must still serve baseline value after compile-only: {before_deploy}",
            )

            deploy_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("E2eJavaProbe.java",),
                context="deploy after compile-only",
            )

            after_deploy = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                after_deploy.get("java"),
                "java_compile_only",
                f"Device should serve newly deployed value: {after_deploy}",
            )

            # Verify LastChangedDeployRegistry records the changed file and reports it on a no-op deploy.
            noop_deploy = self.client.deploy(timeout=120)
            assert_incremental_deploy_ok(
                self,
                noop_deploy,
                allow_noop=True,
                context="no-op deploy reporting last changed deployment snapshot",
            )
            self.assertIn(
                "Last successful deployment with file changes:",
                noop_deploy.message,
                f"Expected LastChangedDeployRegistry summary in no-op deploy message: {noop_deploy.message!r}",
            )
            self.assertIn(
                "E2eJavaProbe.java",
                noop_deploy.message,
                f"Expected E2eJavaProbe.java in last changed deployment snapshot: {noop_deploy.message!r}",
            )
        finally:
            self._restore_and_sync_baseline("test_03_compile_only")

    def test_04_incremental_resource_asset_manifest_matrix(self) -> None:
        """Verify strings, colors, dimens, assets, layout XML, and AndroidManifest incremental deploys."""

        def _verify_probe(field: str, expected: str) -> Callable[[ProjectWorkspace], None]:
            def _check(_ws: ProjectWorkspace) -> None:
                snap = launch_probe_and_read_snapshot(self.device)
                self.assertEqual(
                    snap.get(field),
                    expected,
                    f"Expected probe {field}={expected!r}, got snapshot={snap}",
                )

            return _check

        def _verify_layout_edit(_ws: ProjectWorkspace) -> None:
            launch_probe_and_read_snapshot(self.device)
            loc = self.client.view_locate(text="Increment Counters V2", timeout=30)
            self.assert_cli_ok(loc, "view-locate updated layout button")
            self.assertEqual(loc.data.get("matchCount"), 1, f"Unexpected locate: {loc.json_data}")

            dump = self.client.layout_dump(mode="interaction", timeout=30)
            self.assert_cli_ok(dump, "layout-dump updated layout")
            dump_path = Path(str(dump.data.get("file", "")))
            self.assertTrue(dump_path.is_file(), f"Missing layout-dump file: {dump.json_data}")
            dump_text = dump_path.read_text(encoding="utf-8")
            self.assertIn("Increment Counters V2", dump_text)

        def _verify_manifest_edit(_ws: ProjectWorkspace) -> None:
            launch_probe_and_read_snapshot(self.device)
            loc = self.client.view_locate(text="E2E Probe V2", timeout=30)
            if loc.ok and loc.data.get("matchCount", 0) >= 1:
                return
            # Fallback check on package manager activity label if theme hides ActionBar title.
            dumpsys = self.device.shell(["dumpsys", "package", APP_PACKAGE], timeout=20)
            self.assertEqual(dumpsys.returncode, 0, f"dumpsys package failed: {dumpsys.stderr}")
            self.assertIn(
                "E2E Probe V2",
                dumpsys.stdout,
                f"Expected updated manifest label in UI or dumpsys package; locate={loc.json_data}",
            )

        cases: Tuple[IncrementalCaseSpec, ...] = (
            IncrementalCaseSpec(
                name="strings_xml",
                edits=(
                    (
                        STRINGS_XML_REL,
                        '<string name="e2e_probe_string">string_v1</string>',
                        '<string name="e2e_probe_string">string_v2</string>',
                    ),
                ),
                verify_fn=_verify_probe("string", "string_v2"),
                tags=("strings.xml",),
            ),
            IncrementalCaseSpec(
                name="colors_xml",
                edits=(
                    (
                        COLORS_XML_REL,
                        '<color name="e2e_probe_color">#FF112233</color>',
                        '<color name="e2e_probe_color">#FF445566</color>',
                    ),
                ),
                verify_fn=_verify_probe("color", "#FF445566"),
                tags=("colors.xml",),
            ),
            IncrementalCaseSpec(
                name="dimens_xml",
                edits=(
                    (
                        DIMENS_XML_REL,
                        '<dimen name="e2e_probe_dimen">16dp</dimen>',
                        '<dimen name="e2e_probe_dimen">24dp</dimen>',
                    ),
                ),
                verify_fn=_verify_probe("dimen", "24dp"),
                tags=("dimens.xml",),
            ),
            IncrementalCaseSpec(
                name="asset_file",
                edits=((ASSET_PROBE_REL, "asset_v2\n"),),
                verify_fn=_verify_probe("asset", "asset_v2"),
                tags=("e2e_probe.txt",),
            ),
            IncrementalCaseSpec(
                name="layout_xml",
                edits=(
                    (
                        LAYOUT_PROBE_REL,
                        'android:text="Increment Counters"',
                        'android:text="Increment Counters V2"',
                    ),
                ),
                verify_fn=_verify_layout_edit,
                tags=("activity_e2e_probe.xml",),
            ),
            IncrementalCaseSpec(
                name="android_manifest",
                edits=(
                    (
                        MANIFEST_REL,
                        'android:label="@string/e2e_probe_label"',
                        'android:label="E2E Probe V2"',
                    ),
                ),
                verify_fn=_verify_manifest_edit,
                tags=("AndroidManifest.xml",),
            ),
        )

        for spec in cases:
            with self.subTest(case=spec.name):
                try:
                    spec.apply_edits(self.workspace)
                    refresh = self.client.status(refresh_changes=True, timeout=60)
                    self.assert_cli_ok(refresh, f"{spec.name} status refresh")

                    res = self.client.deploy(timeout=240)
                    assert_incremental_deploy_ok(
                        self,
                        res,
                        expected_filenames=spec.tags,
                        context=spec.name,
                    )
                    if spec.verify_fn is not None:
                        spec.verify_fn(self.workspace)
                finally:
                    self._restore_and_sync_baseline(spec.name)

    def test_05_databinding_compose_ksp_apt_incremental_deploy(self) -> None:
        """Verify DataBinding, KSP Moshi, APT ButterKnife, and KMP Compose incremental deploys."""
        with self.subTest(case="databinding"):
            try:
                self.workspace.replace_text(
                    DB_LAYOUT_REL,
                    'android:padding="16dp"',
                    'android:padding="20dp"',
                )
                self.workspace.replace_text(
                    DB_ACTIVITY_REL,
                    'binding.user = User("John", 44)',
                    'binding.user = User("John E2E", 45)',
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "databinding status",
                )
                res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    res,
                    expected_filenames=(
                        "activity_data_binding_kotlin_demo.xml",
                        "DataBindingKotlinDemoActivity.kt",
                    ),
                    context="databinding incremental deploy",
                )

                self.device.wake_and_unlock()
                self.device.start_activity(DB_ACTIVITY_COMPONENT, wait=True, check=True)
                self._wait_top_activity_contains("DataBindingKotlinDemoActivity")

                loc_name = self.client.view_locate(text="John E2E", timeout=30)
                self.assert_cli_ok(loc_name, "databinding locate name")
                self.assertEqual(loc_name.data.get("matchCount"), 1)

                loc_age = self.client.view_locate(text="45", timeout=30)
                self.assert_cli_ok(loc_age, "databinding locate age")
                self.assertEqual(loc_age.data.get("matchCount"), 1)
            finally:
                self._restore_and_sync_baseline("databinding")

        with self.subTest(case="ksp_moshi"):
            try:
                self.workspace.replace_text(
                    MOSHI_USER_REL,
                    "    val profile: UserProfile? = null\n)",
                    '    val profile: UserProfile? = null,\n'
                    '    val e2eTag: String = "moshi_e2e_v2"\n)',
                )
                self.workspace.replace_text(
                    MOSHI_ACTIVITY_REL,
                    'userName = "John Doe",',
                    'userName = "John Moshi E2E",',
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "ksp_moshi status",
                )
                res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    res,
                    expected_filenames=("User.kt", "MoshiDemoActivity.kt"),
                    context="ksp_moshi incremental deploy",
                )

                self.device.wake_and_unlock()
                self.device.start_activity(MOSHI_ACTIVITY_COMPONENT, wait=True, check=True)
                self._wait_top_activity_contains("MoshiDemoActivity")

                tap_res = self.client.tap(resource_id="btn_serialize", timeout=30)
                self.assert_cli_ok(tap_res, "ksp_moshi tap btn_serialize")

                inspect_res = self.client.view_inspect(
                    "text",
                    resource_id="tv_json_output",
                    timeout=30,
                )
                output_text = self._extract_inspect_value(inspect_res, "text")
                self.assertIn("John Moshi E2E", output_text)
                self.assertIn("moshi_e2e_v2", output_text)
            finally:
                self._restore_and_sync_baseline("ksp_moshi")

        with self.subTest(case="apt_butterknife"):
            try:
                self.workspace.replace_text(
                    BUTTERKNIFE_ACTIVITY_REL,
                    'title.setText("Java binding: " + inheritedLabel);',
                    'title.setText("Java binding E2E: " + inheritedLabel);',
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "apt_butterknife status",
                )
                res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    res,
                    expected_filenames=("ButterKnifeDemoActivity.java",),
                    context="apt_butterknife incremental deploy",
                )

                self.device.wake_and_unlock()
                self.device.start_activity(BUTTERKNIFE_ACTIVITY_COMPONENT, wait=True, check=True)
                self._wait_top_activity_contains("ButterKnifeDemoActivity")

                inspect_before = self.client.view_inspect(
                    "text",
                    resource_id="butterknife_java_title",
                    timeout=30,
                )
                title_text = self._extract_inspect_value(inspect_before, "text")
                self.assertTrue(
                    title_text.startswith("Java binding E2E:"),
                    f"Expected updated ButterKnife title text, got {title_text!r}",
                )

                tap_res = self.client.tap(resource_id="butterknife_java_title", timeout=30)
                self.assert_cli_ok(tap_res, "apt_butterknife tap title")

                inspect_after = self.client.view_inspect(
                    "text",
                    resource_id="butterknife_java_title",
                    timeout=30,
                )
                self.assertEqual(
                    self._extract_inspect_value(inspect_after, "text"),
                    "Java listener updated",
                )
            finally:
                self._restore_and_sync_baseline("apt_butterknife")

        with self.subTest(case="kmp_compose_resource"):
            try:
                self.workspace.replace_text(
                    KMP_COMPOSE_STRINGS_REL,
                    '<string name="baseline_title">Baseline title</string>',
                    '<string name="baseline_title">Baseline title E2E</string>',
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "kmp_compose_resource status",
                )
                res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    res,
                    expected_filenames=("strings.xml",),
                    context="kmp_compose_resource incremental deploy",
                )

                abi = self.device.shell(
                    "getprop ro.product.cpu.abi",
                    timeout=15,
                    check=True,
                ).stdout.strip()
                self.assertTrue(abi, "Expected non-empty ro.product.cpu.abi from device")
                if abi not in ("arm64-v8a", "armeabi-v7a"):
                    # jvmti_agent bundles only ARM ABIs (armeabi-v7a/arm64-v8a), so its
                    # ClassLoader#getResource hook cannot load on non-ARM emulators to serve
                    # legacy Compose 1.6.0 APK-root overlays at runtime. Still verify the
                    # updated overlay content arrived at the hook's expected sandbox path.
                    overlay_proc = self.device.shell(
                        f"run-as {APP_PACKAGE} cat code_cache/.overlay/base.apk/values/strings.xml",
                        timeout=15,
                        check=False,
                    )
                    self.assertEqual(
                        overlay_proc.returncode,
                        0,
                        f"Expected values/strings.xml overlay under code_cache/.overlay/base.apk "
                        f"on non-ARM device ({abi}): rc={overlay_proc.returncode}, "
                        f"stdout={overlay_proc.stdout!r}, stderr={overlay_proc.stderr!r}",
                    )
                    self.assertIn(
                        "Baseline title E2E",
                        overlay_proc.stdout,
                        f"Expected updated legacy Compose strings.xml overlay on non-ARM device "
                        f"({abi}), got: {overlay_proc.stdout!r}",
                    )
                else:
                    # KmpComposeResourceDemoActivity is non-exported; launch it via MainActivity button.
                    self.device.wake_and_unlock()
                    self.device.force_stop(APP_PACKAGE)
                    self.device.start_activity(MAIN_ACTIVITY, wait=True, check=True)
                    self._wait_top_activity_contains("MainActivity")

                    tap_res = self.client.tap(
                        resource_id="btn_kmp_compose_resource_demo",
                        timeout=30,
                    )
                    self.assert_cli_ok(tap_res, "tap btn_kmp_compose_resource_demo")
                    self._wait_top_activity_contains("KmpComposeResourceDemoActivity")

                    # The demo app bundles Compose 1.2 without CompositionDataKt (required by
                    # Dragonfly Compose extraction), so observe the rendered Compose text via
                    # Android's Accessibility hierarchy (uiautomator dump).
                    deadline = time.monotonic() + 15.0
                    last_xml = ""
                    while True:
                        last_xml = dump_uiautomator_xml(self.device)
                        if 'text="Baseline title E2E"' in last_xml:
                            break
                        if time.monotonic() >= deadline:
                            visible_texts = [
                                t for t in re.findall(r'text="([^"]*)"', last_xml) if t
                            ]
                            self.fail(
                                "Expected updated KMP Compose string 'Baseline title E2E' "
                                f"in uiautomator dump; texts={visible_texts!r}, "
                                f"snippet={last_xml[:2000]}"
                            )
                        time.sleep(0.5)
            finally:
                self._restore_and_sync_baseline("kmp_compose_resource")

    def test_05b_databinding_incremental_setter_store_and_multi_root_deploy(self) -> None:
        """Verify incremental DataBinding @BindingAdapter setter-store and cross-resource-root layout deploy."""
        with self.subTest(case="databinding_incremental_setter_store"):
            try:
                self.workspace.write_text(
                    INCREMENTAL_BINDING_ADAPTERS_REL,
                    "package com.sickworm.jugg.demo.testcase.databinding\n\n"
                    "import android.view.View\n"
                    "import androidx.databinding.BindingAdapter\n\n"
                    "object IncrementalBindingAdapters {\n\n"
                    "    @JvmStatic\n"
                    '    @BindingAdapter("juggIncrementalVisibility")\n'
                    "    fun setIncrementalVisibility(view: View, visible: Boolean) {\n"
                    "        view.visibility = if (visible) View.VISIBLE else View.GONE\n"
                    "    }\n"
                    "}\n",
                )
                self.workspace.write_text(
                    INCREMENTAL_SETTER_STORE_LAYOUT_REL,
                    '<?xml version="1.0" encoding="utf-8"?>\n'
                    '<layout xmlns:android="http://schemas.android.com/apk/res/android"\n'
                    '    xmlns:app="http://schemas.android.com/apk/res-auto">\n\n'
                    "    <data>\n"
                    "        <variable\n"
                    '            name="visible"\n'
                    '            type="boolean" />\n'
                    "    </data>\n\n"
                    "    <androidx.appcompat.widget.AppCompatTextView\n"
                    '        android:layout_width="wrap_content"\n'
                    '        android:layout_height="wrap_content"\n'
                    '        android:text="Incremental setter store"\n'
                    '        app:juggIncrementalVisibility="@{visible}" />\n'
                    "</layout>\n",
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "databinding setter-store status",
                )
                compile_res = self.client.compile(timeout=240)
                assert_incremental_compile_ok(
                    self,
                    compile_res,
                    expected_filenames=(
                        "IncrementalBindingAdapters.kt",
                        "activity_data_binding_incremental_setter_store.xml",
                    ),
                    context="databinding setter-store compile",
                )
                staging_root = self.workspace.path("build/jugg/build/staging")
                self.assertTrue(
                    (
                        staging_root
                        / "classes/com/sickworm/jugg/demo/testcase/databinding/IncrementalBindingAdapters.dex"
                    ).is_file(),
                    "Expected IncrementalBindingAdapters.dex in staging",
                )
                self.assertTrue(
                    (
                        staging_root
                        / "classes/com/example/myapplication/databinding/ActivityDataBindingIncrementalSetterStoreBindingImpl.dex"
                    ).is_file(),
                    "Expected ActivityDataBindingIncrementalSetterStoreBindingImpl.dex in staging",
                )
                overlay_hits = list(
                    staging_root.rglob("activity_data_binding_incremental_setter_store.xml")
                )
                self.assertTrue(
                    overlay_hits,
                    f"Expected staged layout overlay for incremental setter store under {staging_root}",
                )

                deploy_res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    deploy_res,
                    expected_filenames=(
                        "IncrementalBindingAdapters.kt",
                        "activity_data_binding_incremental_setter_store.xml",
                    ),
                    context="databinding setter-store deploy",
                )
            finally:
                self._restore_and_sync_baseline("databinding_incremental_setter_store")

        with self.subTest(case="databinding_across_resource_roots"):
            try:
                self.workspace.replace_text(
                    MULTI_ROOT_DB_MAIN_LAYOUT_REL,
                    "com.sickworm.jugg.demo.sdk.SdkConstraintLayout",
                    "androidx.constraintlayout.widget.ConstraintLayout",
                )
                self.workspace.replace_text(
                    MULTI_ROOT_DB_DEBUG_PEER_REL,
                    "baseline",
                    "changed",
                )
                self.assert_cli_ok(
                    self.client.status(refresh_changes=True, timeout=60),
                    "multi-root databinding status",
                )
                deploy_res = self.client.deploy(timeout=240)
                assert_incremental_deploy_ok(
                    self,
                    deploy_res,
                    expected_filenames=(
                        "activity_data_binding_multi_root.xml",
                        "data_binding_multi_root_peer.xml",
                    ),
                    context="multi-root databinding deploy",
                )

                self.device.logcat_clear()
                self.device.wake_and_unlock()
                self.device.start_activity(
                    MULTI_ROOT_DB_ACTIVITY_COMPONENT,
                    wait=True,
                    check=True,
                )
                self._wait_top_activity_contains("MultiRootDataBindingActivity")

                dump_res = self.client.layout_dump(mode="ui", timeout=30)
                self.assert_cli_ok(dump_res, "layout-dump MultiRootDataBindingActivity")
                dump_path = Path(str(dump_res.data.get("file", "")))
                self.assertTrue(dump_path.is_file(), f"Missing layout-dump file: {dump_res.json_data}")
                dump_text = dump_path.read_text(encoding="utf-8")
                self.assertIn(
                    "ConstraintLayout",
                    dump_text,
                    f"Expected ConstraintLayout in MultiRootDataBindingActivity hierarchy:\n{dump_text}",
                )
                self.assertNotIn(
                    "SdkConstraintLayout",
                    dump_text,
                    f"Did not expect stale SdkConstraintLayout in hierarchy:\n{dump_text}",
                )
                runtime_log = self.device.logcat_dump(tag="AndroidRuntime", lines=200)
                self.assertNotIn(
                    "ClassCastException",
                    runtime_log,
                    f"Unexpected ClassCastException in AndroidRuntime logcat:\n{runtime_log}",
                )
            finally:
                self._restore_and_sync_baseline("databinding_across_resource_roots")

    def test_06_syntax_error_and_bad_resource_recovery(self) -> None:
        """Verify syntax and invalid resource errors fail cleanly and recover incrementally."""
        # Part A: Kotlin syntax error.
        try:
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                "fun getValue(): String = ;;;",
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "syntax error status",
            )
            failed = self.client.deploy(timeout=240)
            self.assertFalse(failed.ok, f"Expected syntax error deploy to fail: {failed.json_data}")
            self.assertIs(
                failed.is_compile_success,
                False,
                f"Expected isCompileSuccess=False: {failed.json_data}",
            )

            still_old = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                still_old.get("kotlin"),
                "kotlin_v1",
                f"Device should still serve previous value after compile failure: {still_old}",
            )

            self.workspace.restore_sources()
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                '"kotlin_v1"',
                '"kotlin_recovered"',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "syntax recovery status",
            )
            recovered = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                recovered,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="syntax error recovery deploy",
            )
            snap = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap.get("kotlin"), "kotlin_recovered")
        finally:
            self._restore_and_sync_baseline("syntax_error_recovery")

        # Part B: Invalid resource reference in layout XML.
        try:
            self.workspace.replace_text(
                LAYOUT_PROBE_REL,
                'android:text="@string/e2e_probe_string"',
                'android:text="@string/nonexistent_e2e_missing_str"',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "bad resource status",
            )
            failed_res = self.client.deploy(timeout=240)
            self.assertFalse(
                failed_res.ok,
                f"Expected invalid resource deploy to fail: {failed_res.json_data}",
            )
            self.assertIs(
                failed_res.is_compile_success,
                False,
                f"Expected isCompileSuccess=False on bad resource: {failed_res.json_data}",
            )

            self.workspace.restore_sources()
            self.workspace.replace_text(
                STRINGS_XML_REL,
                '<string name="e2e_probe_string">string_v1</string>',
                '<string name="e2e_probe_string">string_recovered</string>',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "bad resource recovery status",
            )
            recovered_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                recovered_res,
                expected_filenames=("strings.xml",),
                context="bad resource recovery deploy",
            )
            snap_res = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_res.get("string"), "string_recovered")
        finally:
            self._restore_and_sync_baseline("bad_resource_recovery")

    def test_07_uninstall_reinstall_without_source_changes(self) -> None:
        """Verify Jugg detects an uninstalled package and reinstalls the APK with no source edits."""
        self.device.uninstall(APP_PACKAGE)
        self.assertFalse(
            self.device.is_installed(APP_PACKAGE),
            f"Expected {APP_PACKAGE} to be uninstalled before deploy",
        )

        res = self.client.deploy(timeout=240)
        assert_incremental_deploy_ok(
            self,
            res,
            allow_noop=True,
            context="deploy after manual uninstall",
        )
        self.assertTrue(
            self.device.is_installed(APP_PACKAGE),
            f"Expected {APP_PACKAGE} to be reinstalled by deploy",
        )

        snap = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap.get("java"), "java_v1")
        self.assertEqual(snap.get("kotlin"), "kotlin_v1")

    def test_08_deleted_source_boundary_and_clean_reinstall(self) -> None:
        """Verify adding, deploying, deleting a helper class, and clean-reinstall leave clean state."""
        try:
            self.workspace.write_text(
                TEMP_DELETE_HELPER_REL,
                "package com.sickworm.jugg.demo.testcase.e2e\n\n"
                "object E2eTempDeleteHelper {\n"
                '    fun value(): String = "temp_delete_v1"\n'
                "}\n",
            )
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                'fun getValue(): String = "kotlin_v1"',
                "fun getValue(): String = E2eTempDeleteHelper.value()",
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "temp helper status",
            )
            add_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                add_res,
                expected_filenames=("E2eTempDeleteHelper.kt", "E2eKotlinProbe.kt"),
                context="add temp helper deploy",
            )
            snap_added = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_added.get("kotlin"), "temp_delete_v1")

            # Delete the added helper and revert caller to baseline.
            self.workspace.delete_file(TEMP_DELETE_HELPER_REL)
            self.workspace.replace_text(
                KOTLIN_PROBE_REL,
                "fun getValue(): String = E2eTempDeleteHelper.value()",
                'fun getValue(): String = "kotlin_v1"',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "post-delete status",
            )
            del_res = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                del_res,
                expected_filenames=("E2eKotlinProbe.kt",),
                context="post-delete incremental deploy",
            )
            snap_reverted = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_reverted.get("kotlin"), "kotlin_v1")

            # Run clean-reinstall to ensure clean APK without stale overlay or persisted data.
            reinstall_res = self.client.clean_reinstall(timeout=240)
            self.assert_cli_ok(reinstall_res, "clean-reinstall after deleted source")
            self.assertIs(
                reinstall_res.is_deploy_success,
                True,
                f"Expected isDeploySuccess=True from clean-reinstall: {reinstall_res.json_data}",
            )

            snap_clean = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(snap_clean.get("kotlin"), "kotlin_v1")
            self.assertEqual(snap_clean.get("java"), "java_v1")
            self.assertEqual(snap_clean.get("pref"), "0")
        finally:
            self.workspace.restore_sources()

    def _launch_style_probe_and_read_values(self) -> Dict[str, Dict[str, str]]:
        """Launch StyleMergeProbeActivity fresh and parse all rendered style summaries."""
        self.device.wake_and_unlock()
        self.device.force_stop(APP_PACKAGE)
        self.device.logcat_clear()
        self.device.start_activity(STYLE_MERGE_PROBE_COMPONENT, wait=True, check=True)
        self._wait_top_activity_contains("StyleMergeProbeActivity")
        self.device.wait_for_log("5 Configuration:", tag=STYLE_PROBE_LOG_TAG, timeout=15.0)
        dump = self.device.logcat_dump(tag=STYLE_PROBE_LOG_TAG, lines=200)
        parsed: Dict[str, Dict[str, str]] = {}
        for line in dump.splitlines():
            match = _STYLE_SUMMARY_RE.search(line)
            if match:
                parsed[match.group(1)] = {
                    "color": match.group(2).strip(),
                    "size": match.group(3).strip(),
                    "token": match.group(4).strip(),
                    "raw": match.group(0).strip(),
                }
        self.assertIn(
            "1 Framework item",
            parsed,
            f"Missing StyleProbeFramework summary in logcat:\n{dump}",
        )
        self.assertIn(
            "2 Local item",
            parsed,
            f"Missing StyleProbeLocal summary in logcat:\n{dump}",
        )
        self.assertIn(
            "4 Remove parent",
            parsed,
            f"Missing StyleProbeParentRemoval summary in logcat:\n{dump}",
        )
        return parsed

    def test_09_style_override_baseline_multi_round_and_restore(self) -> None:
        """RES-02b: Verify incremental style overrides replace baseline items/parent across rounds and restore."""
        try:
            # 1. Confirm baseline style values rendered on device before any edit.
            base = self._launch_style_probe_and_read_values()
            self.assertEqual(base["1 Framework item"]["color"], "#FFFF0000", f"base={base}")
            self.assertEqual(base["1 Framework item"]["token"], "10", f"base={base}")
            self.assertEqual(base["2 Local item"]["color"], "#FF008800", f"base={base}")
            self.assertEqual(base["2 Local item"]["token"], "101", f"base={base}")
            self.assertEqual(base["4 Remove parent"]["color"], "#FF008800", f"base={base}")
            self.assertEqual(base["4 Remove parent"]["token"], "10", f"base={base}")

            loc_base = self.client.view_locate(text=base["1 Framework item"]["raw"], timeout=30)
            self.assert_cli_ok(loc_base, "view-locate baseline style probe TextView")
            self.assertEqual(loc_base.data.get("matchCount"), 1)

            # 2. Round 1: override framework item, local custom attr item, and remove style parent.
            self.workspace.replace_text(
                STYLE_PROBE_FRAMEWORK_REL,
                '<item name="android:textColor">#FFFF0000</item>',
                '<item name="android:textColor">#FF0000FF</item>',
            )
            self.workspace.replace_text(
                STYLE_PROBE_LOCAL_REL,
                '<item name="styleProbeToken">101</item>',
                '<item name="styleProbeToken">202</item>',
            )
            self.workspace.replace_text(
                STYLE_PROBE_PARENT_REL,
                '<style name="StyleProbeParentRemoval" parent="StyleProbeBase">',
                '<style name="StyleProbeParentRemoval">',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "style override round 1 status",
            )
            res_r1 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r1,
                expected_filenames=(
                    "style_probe_framework.xml",
                    "style_probe_local.xml",
                    "style_probe_parent.xml",
                ),
                context="style override round 1 deploy",
            )

            r1 = self._launch_style_probe_and_read_values()
            self.assertEqual(
                r1["1 Framework item"]["color"],
                "#FF0000FF",
                f"Expected StyleProbeFramework color overridden to #FF0000FF (not stale #FFFF0000): {r1}",
            )
            self.assertEqual(
                r1["1 Framework item"]["token"],
                "10",
                f"Expected StyleProbeFramework to keep inherited parent token=10: {r1}",
            )
            self.assertEqual(
                r1["2 Local item"]["token"],
                "202",
                f"Expected StyleProbeLocal token overridden to 202 (not stale 101): {r1}",
            )
            self.assertEqual(
                r1["4 Remove parent"]["color"],
                "unset",
                f"Expected StyleProbeParentRemoval color unset after removing parent: {r1}",
            )
            self.assertEqual(
                r1["4 Remove parent"]["token"],
                "unset",
                f"Expected StyleProbeParentRemoval token unset after removing parent: {r1}",
            )

            # Confirm live UI reflects the new summary and no longer shows the stale baseline text.
            loc_r1 = self.client.view_locate(text=r1["1 Framework item"]["raw"], timeout=30)
            self.assert_cli_ok(loc_r1, "view-locate round 1 style summary")
            self.assertEqual(loc_r1.data.get("matchCount"), 1)
            loc_stale = self.client.view_locate(text=base["1 Framework item"]["raw"], timeout=30)
            self.assertFalse(
                loc_stale.ok,
                f"Stale baseline style summary should no longer exist on screen: {loc_stale.json_data}",
            )
            self.assertEqual(
                loc_stale.error_code,
                "ELEMENT_NOT_FOUND",
                f"Expected ELEMENT_NOT_FOUND for stale baseline style summary: {loc_stale.json_data}",
            )

            # 3. Round 2: consecutive override on the same style items must cleanly replace Round 1.
            self.workspace.replace_text(
                STYLE_PROBE_FRAMEWORK_REL,
                '<item name="android:textColor">#FF0000FF</item>',
                '<item name="android:textColor">#FF00CC66</item>',
            )
            self.workspace.replace_text(
                STYLE_PROBE_LOCAL_REL,
                '<item name="styleProbeToken">202</item>',
                '<item name="styleProbeToken">303</item>',
            )
            self.assert_cli_ok(
                self.client.status(refresh_changes=True, timeout=60),
                "style override round 2 status",
            )
            res_r2 = self.client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                res_r2,
                expected_filenames=("style_probe_framework.xml", "style_probe_local.xml"),
                context="style override round 2 deploy",
            )

            r2 = self._launch_style_probe_and_read_values()
            self.assertEqual(
                r2["1 Framework item"]["color"],
                "#FF00CC66",
                f"Expected round 2 StyleProbeFramework color=#FF00CC66 (replacing #FF0000FF): {r2}",
            )
            self.assertEqual(
                r2["2 Local item"]["token"],
                "303",
                f"Expected round 2 StyleProbeLocal token=303 (replacing 202): {r2}",
            )

            # 4. Restore sources and verify original baseline style values return on device.
            self._restore_and_sync_baseline("test_09_style_override_restore_check")
            restored = self._launch_style_probe_and_read_values()
            self.assertEqual(restored["1 Framework item"]["color"], "#FFFF0000", f"restored={restored}")
            self.assertEqual(restored["2 Local item"]["token"], "101", f"restored={restored}")
            self.assertEqual(restored["4 Remove parent"]["color"], "#FF008800", f"restored={restored}")
            self.assertEqual(restored["4 Remove parent"]["token"], "10", f"restored={restored}")
        finally:
            self._restore_and_sync_baseline("test_09_style_override")

    def test_10_sdk_resolution_via_local_properties_without_env_or_adb_in_path(self) -> None:
        """INS-09: Verify standalone compile/deploy succeeds solely via local.properties sdk.dir and fails clearly without it."""
        ctx = get_runtime_context()
        self.assertTrue(
            self.workspace.exists("local.properties"),
            "Expected baseline workspace to contain local.properties",
        )
        local_props_text = self.workspace.read_text("local.properties")
        self.assertIn("sdk.dir=", local_props_text, f"Unexpected local.properties: {local_props_text!r}")

        shim_root = Path(tempfile.mkdtemp(prefix="jugg-e2e-noadb-path-")).resolve()
        sanitized_path = _build_path_without_adb(shim_root)
        self.assertIsNone(
            shutil.which("adb", path=sanitized_path),
            f"adb must be absent from sanitized PATH: {sanitized_path}",
        )

        sdk_worker: Optional[IsolatedWorker] = None
        bad_missing_ws: Optional[ProjectWorkspace] = None
        bad_corrupt_ws: Optional[ProjectWorkspace] = None
        try:
            # Release runtime.lock held by the class worker before opening the same workspace
            # with a clean-environment worker lacking ANDROID_HOME, ANDROID_SDK_ROOT, and PATH adb.
            self.worker.stop(timeout=30)

            sdk_worker = IsolatedWorker(
                ctx=ctx,
                name="tier2_ins09_local_props_only",
                extra_env={
                    "ANDROID_HOME": None,
                    "ANDROID_SDK_ROOT": None,
                    "PATH": sanitized_path,
                },
            )
            sdk_client = JuggClient(
                sdk_worker,
                project_dir=self.workspace.project_dir,
                default_serial=self.device.serial,
            )

            # Positive case: devices + incremental compile/deploy succeed using only local.properties sdk.dir.
            dev_res = sdk_client.devices(timeout=60)
            self.assert_cli_ok(dev_res, "INS-09 devices via local.properties")
            listed = dev_res.data.get("devices")
            self.assertIsInstance(listed, list)
            matching = [
                d for d in listed
                if isinstance(d, dict) and d.get("serial") == self.device.serial and d.get("isOnline") is True
            ]
            self.assertEqual(
                len(matching),
                1,
                f"Expected online device {self.device.serial!r} resolved via local.properties: {dev_res.json_data}",
            )

            self.workspace.replace_text(
                JAVA_PROBE_REL,
                'return "java_v1";',
                'return "java_local_props_only";',
            )
            self.assert_cli_ok(
                sdk_client.status(refresh_changes=True, timeout=60),
                "INS-09 status refresh",
            )
            deploy_res = sdk_client.deploy(timeout=240)
            assert_incremental_deploy_ok(
                self,
                deploy_res,
                expected_filenames=("E2eJavaProbe.java",),
                context="INS-09 deploy via local.properties only",
            )

            snap = launch_probe_and_read_snapshot(self.device)
            self.assertEqual(
                snap.get("java"),
                "java_local_props_only",
                f"Expected device to reflect incremental deploy using local.properties SDK: {snap}",
            )

            # Negative case 1: missing local.properties + no SDK env + no PATH adb -> clear SDK/ADB error.
            bad_missing_ws = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            bad_missing_ws.delete_file("local.properties", missing_ok=True)
            CliRunConfigurationHelper(bad_missing_ws.project_dir).save_and_select(
                CliRunConfigurationHelper.default_config(
                    output_apk_name="build/app/outputs/apk/debug/*.apk",
                )
            )

            missing_dev = sdk_client.devices(
                project_dir=bad_missing_ws.project_dir,
                serial=self.device.serial,
                timeout=60,
            )
            self.assertFalse(
                missing_dev.ok,
                f"Expected devices to fail when SDK env and local.properties are absent: {missing_dev.json_data}",
            )
            self.assertEqual(
                missing_dev.error_code,
                "NO_DEVICE",
                f"Expected NO_DEVICE when adb cannot be located: {missing_dev.json_data}",
            )

            missing_build = sdk_client.gradle_build(
                project_dir=bad_missing_ws.project_dir,
                serial=self.device.serial,
                timeout=180,
            )
            self.assertFalse(
                missing_build.ok,
                f"Expected gradle-build to fail when SDK is missing: {missing_build.json_data}",
            )
            self.assertIs(
                missing_build.is_compile_success,
                False,
                f"Expected isCompileSuccess=False without SDK: {missing_build.json_data}",
            )
            missing_diag = _collect_project_diagnostic_text(
                missing_build,
                bad_missing_ws.project_dir,
            ).lower()
            self.assertTrue(
                any(
                    token in missing_diag
                    for token in (
                        "sdk location not found",
                        "sdk.dir",
                        "android_home",
                        "adb executable not found",
                    )
                ),
                f"Expected explicit missing-SDK diagnostic, got:\n{missing_diag[:3000]}",
            )

            # Negative case 2: corrupted local.properties pointing to a nonexistent SDK directory.
            bad_corrupt_ws = ProjectWorkspace.from_demo_project(
                repo_root=ctx.repo_root,
                keep_dir=ctx.keep_artifacts,
            )
            bad_corrupt_ws.write_text(
                "local.properties",
                "sdk.dir=/nonexistent/jugg-e2e-missing-android-sdk\n",
            )
            CliRunConfigurationHelper(bad_corrupt_ws.project_dir).save_and_select(
                CliRunConfigurationHelper.default_config(
                    output_apk_name="build/app/outputs/apk/debug/*.apk",
                )
            )

            corrupt_dev = sdk_client.devices(
                project_dir=bad_corrupt_ws.project_dir,
                serial=self.device.serial,
                timeout=60,
            )
            self.assertFalse(
                corrupt_dev.ok,
                f"Expected devices to fail with invalid local.properties sdk.dir: {corrupt_dev.json_data}",
            )
            self.assertEqual(
                corrupt_dev.error_code,
                "NO_DEVICE",
                f"Expected NO_DEVICE when local.properties sdk.dir is invalid: {corrupt_dev.json_data}",
            )

            corrupt_build = sdk_client.gradle_build(
                project_dir=bad_corrupt_ws.project_dir,
                serial=self.device.serial,
                timeout=180,
            )
            self.assertFalse(
                corrupt_build.ok,
                f"Expected gradle-build to fail with invalid local.properties sdk.dir: {corrupt_build.json_data}",
            )
            self.assertIs(
                corrupt_build.is_compile_success,
                False,
                f"Expected isCompileSuccess=False with invalid sdk.dir: {corrupt_build.json_data}",
            )
            corrupt_diag = _collect_project_diagnostic_text(
                corrupt_build,
                bad_corrupt_ws.project_dir,
            ).lower()
            self.assertTrue(
                any(
                    token in corrupt_diag
                    for token in (
                        "does not exist",
                        "jugg-e2e-missing-android-sdk",
                        "sdk location not found",
                        "adb executable not found",
                    )
                ),
                f"Expected explicit invalid-SDK-path diagnostic, got:\n{corrupt_diag[:3000]}",
            )

            # Daemon must stay alive and responsive after missing/corrupt SDK errors.
            self.assertTrue(
                sdk_worker.list_active_lease_pids(),
                "Expected isolated daemon to remain alive after missing-SDK errors",
            )
        finally:
            try:
                for ws in (bad_missing_ws, bad_corrupt_ws):
                    if ws is not None:
                        try:
                            ws.close()
                        except Exception:
                            pass
            finally:
                try:
                    if sdk_worker is not None:
                        try:
                            sdk_worker.stop(timeout=30)
                        except Exception:
                            pass
                        finally:
                            sdk_worker.close()
                finally:
                    try:
                        shutil.rmtree(str(shim_root), ignore_errors=True)
                    finally:
                        self._restore_and_sync_baseline("test_10_sdk_local_props")
