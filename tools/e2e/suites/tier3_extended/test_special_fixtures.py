"""Tier 3 E2E suite: special project fixtures (spaces/Unicode path, product flavors, native SO)."""

from __future__ import annotations

import os
from pathlib import Path
import re
import sys
from typing import Dict, List, Optional, Tuple
import uuid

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
    launch_probe_and_read_snapshot,
    resolve_tier2_device,
)

KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
MAIN_STRINGS_XML_REL = "app/src/main/res/values/strings.xml"
PRO_STRINGS_XML_REL = "app/src/pro/res/values/strings.xml"
NATIVE_CPP_REL = "app/src/nativeFixture/cpp/e2e_native.cpp"

NATIVE_ACTIVITY = (
    "com.example.myapplication/com.sickworm.jugg.demo.testcase.e2e.E2eNativeActivity"
)
NATIVE_LOG_TAG = "JUGG_E2E_NATIVE"

# Unicode subdirectory name with spaces and CJK characters, written with ASCII escapes.
UNICODE_PROJECT_SUBDIR = "demo \u7a7a\u683c \u6d4b\u8bd5"

_KEY_VALUE_RE = re.compile(r"(?:^|\s)([a-zA-Z_][a-zA-Z0-9_]*)=")
_VERSION_PREFIX_RE = re.compile(r"^(\d+(?:\.\d+)*)")
_LAST_UPDATE_TIME_RE = re.compile(r"\blastUpdateTime=([^\r\n]+)")
_MIN_CMAKE_VERSION = (3, 18, 1)


def _unescape_java_properties_value(raw: str) -> str:
    """Unescape backslash-escaped characters in a Java .properties value (e.g. Windows sdk.dir)."""
    out: List[str] = []
    i = 0
    n = len(raw)
    while i < n:
        ch = raw[i]
        if ch == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            if nxt in ("\\", ":", "=", " ", "\t"):
                out.append(nxt)
                i += 2
                continue
        out.append(ch)
        i += 1
    return "".join(out)


def _parse_version_tuple(name: str) -> Optional[Tuple[int, ...]]:
    """Parse a leading dot-separated numeric version prefix into an integer tuple."""
    match = _VERSION_PREFIX_RE.match(name.strip())
    if match is None:
        return None
    return tuple(int(part) for part in match.group(1).split("."))


def _compare_version_tuples(a: Tuple[int, ...], b: Tuple[int, ...]) -> int:
    """Compare two numeric version tuples with zero-padding for differing lengths."""
    max_len = max(len(a), len(b))
    for idx in range(max_len):
        va = a[idx] if idx < len(a) else 0
        vb = b[idx] if idx < len(b) else 0
        if va < vb:
            return -1
        if va > vb:
            return 1
    return 0


def _read_last_update_time(device: AdbDevice, package: str = APP_PACKAGE) -> str:
    """Read ``lastUpdateTime`` from ``dumpsys package <package>``."""
    proc = device.shell(f"dumpsys package {package}", timeout=20, check=True)
    match = _LAST_UPDATE_TIME_RE.search(proc.stdout)
    if match is None:
        raise RuntimeError(
            f"Could not find lastUpdateTime in dumpsys package {package} output"
        )
    return match.group(1).strip()


def _resolve_sdk_candidates(repo_root: Path) -> List[Path]:
    """Return candidate Android SDK directories in priority order."""
    candidates: List[Path] = []
    local_props = repo_root / "android_demo_project" / "local.properties"
    if local_props.is_file():
        for raw_line in local_props.read_text(encoding="utf-8", errors="replace").splitlines():
            line = raw_line.strip()
            if line.startswith("sdk.dir="):
                raw_val = _unescape_java_properties_value(line[len("sdk.dir="):].strip())
                if raw_val:
                    candidates.append(Path(raw_val))
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        env_val = os.environ.get(env_key, "").strip()
        if env_val:
            candidates.append(Path(env_val))
    home = Path.home()
    candidates.append(home / "Library" / "Android" / "sdk")
    candidates.append(home / "Android" / "Sdk")
    local_app_data = os.environ.get("LOCALAPPDATA", "").strip()
    if local_app_data:
        candidates.append(Path(local_app_data) / "Android" / "Sdk")

    deduped: List[Path] = []
    seen = set()
    for candidate in candidates:
        key = str(candidate)
        if key not in seen:
            seen.add(key)
            deduped.append(candidate)
    return deduped


def _has_android_ndk_and_cmake(repo_root: Path) -> Tuple[bool, str]:
    """Check whether both an Android NDK and a CMake (>= 3.18.1) installation exist under the SDK."""
    for sdk_root in _resolve_sdk_candidates(repo_root):
        if not sdk_root.is_dir():
            continue
        ndk_dir = sdk_root / "ndk"
        cmake_dir = sdk_root / "cmake"
        ndk_versions: List[Tuple[Tuple[int, ...], str]] = []
        if ndk_dir.is_dir():
            for child in ndk_dir.iterdir():
                if child.is_dir() and (child / "source.properties").is_file():
                    ver = _parse_version_tuple(child.name)
                    if ver is not None:
                        ndk_versions.append((ver, child.name))
        ndk_versions.sort(key=lambda item: (item[0], item[1]))

        cmake_versions: List[Tuple[Tuple[int, ...], str]] = []
        if cmake_dir.is_dir():
            for child in cmake_dir.iterdir():
                if child.is_dir() and (child / "bin").is_dir():
                    ver = _parse_version_tuple(child.name)
                    if ver is not None and _compare_version_tuples(ver, _MIN_CMAKE_VERSION) >= 0:
                        cmake_versions.append((ver, child.name))
        cmake_versions.sort(key=lambda item: (item[0], item[1]))

        if ndk_versions and cmake_versions:
            return (
                True,
                f"Found NDK {ndk_versions[-1][1]} and CMake {cmake_versions[-1][1]} under {sdk_root}",
            )
    return False, "Android NDK or CMake (>= 3.18.1) not found under Android SDK"


def _parse_native_snapshot(log_line: str) -> Dict[str, str]:
    """Parse a ``NATIVE_SNAPSHOT key=value ...`` logcat line into a dictionary."""
    marker = "NATIVE_SNAPSHOT"
    idx = log_line.find(marker)
    if idx < 0:
        raise ValueError(f"Log line does not contain {marker!r}: {log_line!r}")

    payload = log_line[idx + len(marker):].strip()
    matches = list(_KEY_VALUE_RE.finditer(payload))
    if not matches:
        raise ValueError(f"No key=value pairs found in NATIVE_SNAPSHOT payload: {payload!r}")

    parsed: Dict[str, str] = {}
    for pos, match in enumerate(matches):
        key = match.group(1)
        val_start = match.end()
        val_end = matches[pos + 1].start() if pos + 1 < len(matches) else len(payload)
        parsed[key] = payload[val_start:val_end].strip()
    return parsed


def _launch_native_and_read_snapshot(
    device: AdbDevice,
    timeout: float = 20.0,
) -> Dict[str, str]:
    """Launch ``E2eNativeActivity`` with a unique nonce and parse its ``NATIVE_SNAPSHOT``."""
    device.wake_and_unlock()
    nonce = uuid.uuid4().hex[:8]
    device.start_activity(
        NATIVE_ACTIVITY,
        extras={"e2e_nonce": nonce},
        wait=True,
        single_top=True,
        check=True,
    )
    pattern = re.compile(rf"NATIVE_SNAPSHOT\b.*\bnonce={re.escape(nonce)}\b")
    line = device.wait_for_log(pattern, tag=NATIVE_LOG_TAG, timeout=timeout)
    return _parse_native_snapshot(line)


class TestSpecialFixturesE2e(E2eTestCase):
    """Verify spaces/Unicode project paths, product flavors, and native SO hot update."""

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

    def test_01_spaces_and_unicode_project_path(self) -> None:
        """Verify baseline gradle-build and incremental deploy under a path with spaces and CJK."""
        ws = self.create_demo_workspace(subdir_name=UNICODE_PROJECT_SUBDIR)
        self.assertIn(" ", str(ws.project_dir))
        self.assertIn("\u7a7a\u683c", str(ws.project_dir))

        worker = self.create_worker(name="special_unicode_path")
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=self.device.serial,
        )

        self.device.uninstall(APP_PACKAGE)
        baseline = client.gradle_build(timeout=600)
        self.assert_cli_ok(baseline, "spaces+unicode baseline gradle-build")
        self.assertIs(baseline.is_compile_success, True, f"baseline={baseline.json_data}")
        self.assertIs(baseline.is_deploy_success, True, f"baseline={baseline.json_data}")

        snap_baseline = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_baseline.get("kotlin"), "kotlin_v1", f"snap={snap_baseline}")
        self.assertEqual(snap_baseline.get("string"), "string_v1", f"snap={snap_baseline}")

        ws.replace_text(
            KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_v1"',
            'fun getValue(): String = "kotlin_unicode_v2"',
        )
        ws.replace_text(
            MAIN_STRINGS_XML_REL,
            '<string name="e2e_probe_string">string_v1</string>',
            '<string name="e2e_probe_string">string_unicode_v2</string>',
        )

        deploy_res = client.deploy(timeout=240)
        assert_incremental_deploy_ok(
            self,
            deploy_res,
            expected_filenames=("E2eKotlinProbe.kt", "strings.xml"),
            context="spaces+unicode incremental deploy",
        )

        snap_updated = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(snap_updated.get("kotlin"), "kotlin_unicode_v2", f"snap={snap_updated}")
        self.assertEqual(snap_updated.get("string"), "string_unicode_v2", f"snap={snap_updated}")

    def test_02_product_flavor_baseline_and_incremental_deploy(self) -> None:
        """Verify proDebug flavor baseline and flavor resource incremental deploy."""
        ws = self.create_demo_workspace()
        ws.append_text("gradle.properties", "\njuggFlavorFixture=true\n")
        ws.commit("Enable product flavor fixture")

        # Configure CliRunConfiguration for proDebug (demo relocates buildDir to build/app).
        rc_helper = CliRunConfigurationHelper(ws.project_dir)
        pro_compile_cmd = (
            "gradlew.bat :app:assembleProDebug"
            if sys.platform == "win32"
            else "./gradlew :app:assembleProDebug"
        )
        pro_cfg = rc_helper.default_config(
            module_name="app",
            variant="proDebug",
            compile_command=pro_compile_cmd,
            output_apk_name="build/app/outputs/apk/pro/debug/*.apk",
            name="app proDebug",
        )
        rc_helper.save_and_select(pro_cfg)

        worker = self.create_worker(name="special_product_flavor")
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=self.device.serial,
        )

        self.device.uninstall(APP_PACKAGE)
        baseline = client.gradle_build(timeout=600)
        self.assert_cli_ok(baseline, "proDebug baseline gradle-build")
        self.assertIs(baseline.is_compile_success, True, f"baseline={baseline.json_data}")
        self.assertIs(baseline.is_deploy_success, True, f"baseline={baseline.json_data}")

        snap_baseline = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(
            snap_baseline.get("string"),
            "pro_flavor_string_v1",
            f"Expected pro flavor string resource on device, got {snap_baseline}",
        )
        self.assertEqual(snap_baseline.get("kotlin"), "kotlin_v1", f"snap={snap_baseline}")

        ws.replace_text(
            PRO_STRINGS_XML_REL,
            '<string name="e2e_probe_string">pro_flavor_string_v1</string>',
            '<string name="e2e_probe_string">pro_flavor_string_v2</string>',
        )
        ws.replace_text(
            KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_v1"',
            'fun getValue(): String = "kotlin_pro_v2"',
        )

        deploy_res = client.deploy(timeout=240)
        assert_incremental_deploy_ok(
            self,
            deploy_res,
            expected_filenames=("strings.xml", "E2eKotlinProbe.kt"),
            context="proDebug flavor incremental deploy",
        )

        snap_updated = launch_probe_and_read_snapshot(self.device)
        self.assertEqual(
            snap_updated.get("string"),
            "pro_flavor_string_v2",
            f"Expected updated pro flavor string on device, got {snap_updated}",
        )
        self.assertEqual(
            snap_updated.get("kotlin"),
            "kotlin_pro_v2",
            f"Expected updated Kotlin value on device, got {snap_updated}",
        )

    def test_03_native_so_hot_update_and_disable_reinstall(self) -> None:
        """Verify C++/CMake native SO hot update and clean reinstall after disabling the setting."""
        sdk_proc = self.device.shell("getprop ro.build.version.sdk", timeout=15, check=False)
        sdk_raw = sdk_proc.stdout.strip()
        if sdk_raw.isdigit() and int(sdk_raw) < 26:
            self.skipTest(
                f"Native sandbox SO hot update requires Android API >= 26, device is API {sdk_raw}"
            )

        available, reason = _has_android_ndk_and_cmake(self.e2e_ctx.repo_root)
        if not available:
            self.skipTest(reason)

        ws = self.create_demo_workspace()
        ws.append_text("gradle.properties", "\njuggNativeFixture=true\n")
        ws.commit("Enable native C++/SO fixture")

        worker = self.create_worker(name="special_native_so")
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=self.device.serial,
        )

        enable_res = client.settings(
            "set",
            "isEnableNativeSandboxDeploy",
            "true",
            "--confirm",
            "true",
            timeout=60,
        )
        self.assert_cli_ok(enable_res, "enable isEnableNativeSandboxDeploy")

        self.device.uninstall(APP_PACKAGE)
        baseline = client.gradle_build(timeout=600)
        self.assert_cli_ok(baseline, "native fixture baseline gradle-build")
        self.assertIs(baseline.is_compile_success, True, f"baseline={baseline.json_data}")
        self.assertIs(baseline.is_deploy_success, True, f"baseline={baseline.json_data}")

        snap_v1 = _launch_native_and_read_snapshot(self.device)
        self.assertEqual(snap_v1.get("value"), "native_v1", f"snap_v1={snap_v1}")
        update_time_before_hot = _read_last_update_time(self.device)

        # Edit C++ source and verify incremental external CMake build + native sandbox hot update.
        ws.replace_text(
            NATIVE_CPP_REL,
            'return env->NewStringUTF("native_v1");',
            'return env->NewStringUTF("native_v2");',
        )
        hot_deploy = client.deploy(timeout=300)
        assert_incremental_deploy_ok(
            self,
            hot_deploy,
            context="native SO incremental hot update",
        )

        update_time_after_hot = _read_last_update_time(self.device)
        self.assertEqual(
            update_time_after_hot,
            update_time_before_hot,
            f"Expected lastUpdateTime to remain unchanged during native sandbox hot update "
            f"(before={update_time_before_hot!r}, after={update_time_after_hot!r})",
        )
        overlay_check = self.device.shell(
            f"run-as {APP_PACKAGE} find code_cache/.overlay -name libe2e_native.so",
            timeout=15,
            check=False,
        )
        self.assertEqual(
            overlay_check.returncode,
            0,
            f"Failed to inspect native overlay directory: rc={overlay_check.returncode}, "
            f"stdout={overlay_check.stdout!r}, stderr={overlay_check.stderr!r}",
        )
        self.assertIn(
            "libe2e_native.so",
            overlay_check.stdout,
            f"Expected staged libe2e_native.so under code_cache/.overlay, got: {overlay_check.stdout!r}",
        )

        snap_v2 = _launch_native_and_read_snapshot(self.device)
        self.assertEqual(
            snap_v2.get("value"),
            "native_v2",
            f"Expected hot-updated native value on device, got {snap_v2}",
        )

        # Disable native sandbox deploy, restore C++ value to native_v1, and verify clean reinstall
        # replaces the baseline APK without leaving the stale native_v2 sandbox patch active.
        disable_res = client.settings(
            "set",
            "isEnableNativeSandboxDeploy",
            "false",
            "--confirm",
            "true",
            timeout=60,
        )
        self.assert_cli_ok(disable_res, "disable isEnableNativeSandboxDeploy")

        ws.replace_text(
            NATIVE_CPP_REL,
            'return env->NewStringUTF("native_v2");',
            'return env->NewStringUTF("native_v1");',
        )
        reinstall_res = client.deploy(timeout=600)
        self.assert_cli_ok(reinstall_res, "deploy after disabling isEnableNativeSandboxDeploy")
        self.assertIs(reinstall_res.is_compile_success, True, f"reinstall={reinstall_res.json_data}")
        self.assertIs(reinstall_res.is_deploy_success, True, f"reinstall={reinstall_res.json_data}")
        self.assertIn(
            "Gradle build completed",
            reinstall_res.message,
            f"Expected full Gradle rebuild & reinstall message after disabling native sandbox deploy: "
            f"{reinstall_res.json_data}",
        )
        run_result = reinstall_res.data.get("runResult")
        if isinstance(run_result, dict):
            self.assertIs(
                run_result.get("isGradleCompile"),
                True,
                f"Expected isGradleCompile=True after disabling native sandbox deploy: "
                f"{reinstall_res.json_data}",
            )

        update_time_after_reinstall = _read_last_update_time(self.device)
        self.assertNotEqual(
            update_time_after_reinstall,
            update_time_before_hot,
            f"Expected lastUpdateTime to change after full APK reinstall "
            f"(before={update_time_before_hot!r}, after={update_time_after_reinstall!r})",
        )
        overlay_after = self.device.shell(
            f"run-as {APP_PACKAGE} sh -c 'if [ -d code_cache/.overlay ]; then "
            "find code_cache/.overlay -name libe2e_native.so; fi'",
            timeout=15,
            check=False,
        )
        self.assertEqual(
            overlay_after.returncode,
            0,
            f"Failed to check code_cache/.overlay after reinstall: rc={overlay_after.returncode}, "
            f"stdout={overlay_after.stdout!r}, stderr={overlay_after.stderr!r}",
        )
        self.assertNotIn(
            "libe2e_native.so",
            overlay_after.stdout,
            f"Expected libe2e_native.so to be removed from code_cache/.overlay after reinstall, "
            f"got: {overlay_after.stdout!r}",
        )

        snap_after_disable = _launch_native_and_read_snapshot(self.device)
        self.assertEqual(
            snap_after_disable.get("value"),
            "native_v1",
            f"Expected clean reinstalled native_v1 without stale native_v2 patch, got {snap_after_disable}",
        )
