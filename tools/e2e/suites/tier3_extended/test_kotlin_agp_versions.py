"""Tier 3 E2E suite: multi-version Kotlin and AGP compatibility matrix (no device required)."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from typing import Optional

from tools.e2e.harness import E2eTestCase

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"
E2E_KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
E2E_KOTLIN_PROBE_DEX_REL = (
    "build/jugg/build/staging/classes/"
    "com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.dex"
)
STRINGS_XML_REL = "app/src/main/res/values/strings.xml"
COMPLETE_FLAG_REL = Path("build") / "jugg" / "database" / "compile_context.db" / "complete_flag"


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


class TestKotlinAgpVersionsE2e(E2eTestCase):
    """Verify no-device baseline and incremental compile across Kotlin/AGP version profiles."""

    def _run_profile_baseline_and_incremental(
        self,
        profile: str,
        *,
        expected_kotlin_version: str,
        expected_agp_version: str,
    ) -> None:
        if shutil.which("bash") is None:
            self.skipTest("bash is required to execute switch-kotlin-version.sh")
        java_major = _detect_java_major_version()
        if java_major is not None and java_major < 17:
            self.skipTest(
                f"AGP {expected_agp_version} requires JDK 17+, host JDK is {java_major}"
            )

        safe_tag = re.sub(r"[^A-Za-z0-9]+", "_", profile).strip("_")
        ws = self.create_demo_workspace()
        worker = self.create_worker(name=f"kotlin_{safe_tag}")
        client = self.create_client(
            worker,
            project_dir=ws.project_dir,
            default_serial=NO_DEVICE_SERIAL,
        )

        switcher = ws.path("switch-kotlin-version.sh")
        self.assertTrue(switcher.is_file(), f"Missing version switcher script: {switcher}")
        switch_proc = subprocess.run(
            ["bash", str(switcher), profile],
            cwd=str(ws.project_dir),
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )
        self.assertEqual(
            switch_proc.returncode,
            0,
            f"switch-kotlin-version.sh {profile} failed (rc={switch_proc.returncode}):\n"
            f"STDOUT:\n{switch_proc.stdout}\nSTDERR:\n{switch_proc.stderr}",
        )

        # Remove switcher backup dir before committing so Git baseline stays clean.
        backup_dir = ws.path(".kotlin-version-backup")
        if backup_dir.exists():
            shutil.rmtree(str(backup_dir))

        gradle_props = ws.read_text("gradle.properties")
        self.assertIn(f"kotlinVersion={expected_kotlin_version}", gradle_props)
        self.assertIn(f"agpVersion={expected_agp_version}", gradle_props)

        ws.commit(f"Switch demo project to profile {profile}")

        # Establish no-device Gradle baseline for the switched Kotlin/AGP profile.
        baseline = client.gradle_build(
            serial=NO_DEVICE_SERIAL,
            env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
            timeout=900,
        )
        self.record_artifact_text(
            f"{safe_tag}_gradle_build.txt",
            f"rc={baseline.returncode}\nSTDOUT:\n{baseline.stdout}\nSTDERR:\n{baseline.stderr}\n",
        )
        self.assertIs(
            baseline.is_compile_success,
            True,
            f"[{profile}] Baseline gradle-build failed to compile: "
            f"rc={baseline.returncode}, message={baseline.message!r}\n"
            f"STDOUT:\n{baseline.stdout}\nSTDERR:\n{baseline.stderr}",
        )
        self.assertTrue(
            (ws.project_dir / COMPLETE_FLAG_REL).is_file(),
            f"[{profile}] Missing complete_flag after baseline gradle-build",
        )

        status = client.status(refresh_changes=True, timeout=60)
        self.assert_cli_ok(status, f"[{profile}] post-baseline status")
        self.assertIs(status.data.get("hasBeenFullCompiled"), True, f"[{profile}] status={status.json_data}")
        self.assertEqual(
            status.data.get("pendingModifiedFiles", {}).get("total"),
            0,
            f"[{profile}] Expected zero pending files right after baseline: {status.json_data}",
        )

        # Apply both Kotlin source and XML string edits and verify true incremental compilation.
        new_kotlin_token = f"kotlin_{safe_tag}_v2"
        new_string_token = f"string_{safe_tag}_v2"
        ws.replace_text(
            E2E_KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_v1"',
            f'fun getValue(): String = "{new_kotlin_token}"',
        )
        ws.replace_text(
            STRINGS_XML_REL,
            '<string name="e2e_probe_string">string_v1</string>',
            f'<string name="e2e_probe_string">{new_string_token}</string>',
        )

        refresh = client.status(refresh_changes=True, timeout=60)
        self.assert_cli_ok(refresh, f"[{profile}] pre-compile status refresh")
        self.assertGreaterEqual(
            refresh.data.get("pendingModifiedFiles", {}).get("total", 0),
            2,
            f"[{profile}] Expected at least 2 pending modified files: {refresh.json_data}",
        )

        compile_res = client.compile(timeout=240)
        self.assert_cli_ok(compile_res, f"[{profile}] incremental compile")
        self.assertIs(
            compile_res.is_compile_success,
            True,
            f"[{profile}] Expected isCompileSuccess=True: {compile_res.json_data}",
        )
        self.assertNotIn(
            "Gradle build completed",
            compile_res.message,
            f"[{profile}] Unexpected fallback to full Gradle build: {compile_res.json_data}",
        )
        run_result = compile_res.data.get("runResult")
        if isinstance(run_result, dict):
            self.assertIs(
                run_result.get("isGradleCompile"),
                False,
                f"[{profile}] Expected isGradleCompile=False: {compile_res.json_data}",
            )
        self.assertIn("E2eKotlinProbe.kt", compile_res.message)
        self.assertIn("strings.xml", compile_res.message)

        probe_dex = ws.path(E2E_KOTLIN_PROBE_DEX_REL)
        self.assertTrue(
            probe_dex.is_file(),
            f"[{profile}] Expected staged E2eKotlinProbe.dex at {probe_dex}",
        )
        # Compose compiler plugins with Live Literals enabled (e.g. Kotlin 2.1) hoist string
        # literals out of E2eKotlinProbe.dex into sibling LiveLiterals$E2eKotlinProbeKt.dex.
        candidate_dex_files = [probe_dex]
        live_literals_dex = probe_dex.parent / "LiveLiterals$E2eKotlinProbeKt.dex"
        if live_literals_dex.is_file():
            candidate_dex_files.append(live_literals_dex)
        token_bytes = new_kotlin_token.encode("utf-8")
        self.assertTrue(
            any(token_bytes in dex_file.read_bytes() for dex_file in candidate_dex_files),
            f"[{profile}] Expected updated string bytes {new_kotlin_token!r} inside "
            f"{[str(p) for p in candidate_dex_files]}",
        )

    def test_kotlin_2_1_baseline_and_incremental_compile(self) -> None:
        """Verify Kotlin 2.1.0 + AGP 8.0.2 baseline and incremental Kotlin/resource compile."""
        self._run_profile_baseline_and_incremental(
            "2.1",
            expected_kotlin_version="2.1.0",
            expected_agp_version="8.0.2",
        )

    def test_kotlin_2_3_baseline_and_incremental_compile(self) -> None:
        """Verify Kotlin 2.3.20 + AGP 8.13.2 baseline and incremental Kotlin/resource compile."""
        self._run_profile_baseline_and_incremental(
            "2.3",
            expected_kotlin_version="2.3.20",
            expected_agp_version="8.13.2",
        )

    def test_kotlin_2_3_agp9_baseline_and_incremental_compile(self) -> None:
        """Verify Kotlin 2.3.0 + AGP 9.0.0 Built-in Kotlin baseline and incremental compile."""
        self._run_profile_baseline_and_incremental(
            "2.3-agp9",
            expected_kotlin_version="2.3.0",
            expected_agp_version="9.0.0",
        )
