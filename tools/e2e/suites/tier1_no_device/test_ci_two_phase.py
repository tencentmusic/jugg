"""Tier 1 E2E suite: real-process two-phase IDE-free CI commands (CmdLine)."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from typing import Any, Optional
import unittest
import zipfile

from tools.e2e.harness import (
    E2eTestCase,
    ProjectWorkspace,
)
from tools.e2e.harness.worker import _AMBIENT_JUGG_ENV_KEYS
from tools.e2e.harness.workspace import _resolve_android_sdk_dir

E2E_KOTLIN_PROBE_REL = "app/src/main/java/com/sickworm/jugg/demo/testcase/e2e/E2eKotlinProbe.kt"
APP_BUILD_GRADLE_REL = "app/build.gradle"
DEBUG_APK_REL = "build/app/outputs/apk/debug/app-debug.apk"
_WINDOWS_CMD_QUOTE_CHARS = frozenset(" \t&<>()@^|,;=!")


def _quote_windows_cmd_arg(arg: str) -> str:
    """Quote one argument for cmd.exe so key=value tokens are never split on '='."""
    if arg and not any(ch in _WINDOWS_CMD_QUOTE_CHARS for ch in arg) and '"' not in arg:
        return arg
    quoted = subprocess.list2cmdline([arg])
    if quoted.startswith('"') and quoted.endswith('"'):
        return quoted
    trailing_backslashes = len(arg) - len(arg.rstrip("\\"))
    return '"' + quoted + ("\\" * trailing_backslashes) + '"'


def _cmd_line_launcher(repo_root: Path) -> Path:
    exe = "cmd_line.bat" if sys.platform == "win32" else "cmd_line"
    return repo_root / "cmd_line" / "build" / "install" / "cmd_line" / "bin" / exe


def _run_git(project_dir: Path, *args: str) -> str:
    env = os.environ.copy()
    env["GIT_TERMINAL_PROMPT"] = "0"
    completed = subprocess.run(
        ["git", *args],
        cwd=str(project_dir),
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    return completed.stdout.strip()


def _resolve_java_home() -> Optional[str]:
    env_java_home = os.environ.get("JAVA_HOME", "").strip()
    if env_java_home and Path(env_java_home).is_dir():
        return env_java_home
    java_exe = shutil.which("java")
    if not java_exe:
        return None
    try:
        proc = subprocess.run(
            [java_exe, "-XshowSettings:properties", "-version"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        for line in (proc.stderr + "\n" + proc.stdout).splitlines():
            stripped = line.strip()
            if stripped.startswith("java.home = "):
                candidate = stripped[len("java.home = "):].strip()
                if candidate and Path(candidate).is_dir():
                    return candidate
    except OSError:
        pass
    resolved = Path(java_exe).resolve()
    if resolved.parent.name == "bin" and resolved.parent.parent.is_dir():
        return str(resolved.parent.parent)
    return None


def _inspect_apk_zip(apk_path: Path) -> dict[str, Any]:
    """Validate APK ZIP integrity and inspect root classes*.dex and assets/jugg_/*.dex entries."""
    with zipfile.ZipFile(str(apk_path), "r") as zf:
        bad_member = zf.testzip()
        if bad_member is not None:
            raise AssertionError(f"Corrupt ZIP entry {bad_member!r} in APK: {apk_path}")
        names = zf.namelist()
        root_dex_entries = [
            name for name in names
            if "/" not in name and name.startswith("classes") and name.endswith(".dex")
        ]
        root_dex_bytes = b"".join(zf.read(name) for name in root_dex_entries)
        incremental_dex_entries = [
            name for name in names
            if name.startswith("assets/jugg_/") and name.endswith(".dex")
        ]
        incremental_dex_chunks: list[bytes] = []
        incremental_dex_sizes: dict[str, int] = {}
        for name in incremental_dex_entries:
            payload = zf.read(name)
            incremental_dex_chunks.append(payload)
            incremental_dex_sizes[name] = len(payload)
    return {
        "entries": names,
        "root_dex_entries": root_dex_entries,
        "root_dex_bytes": root_dex_bytes,
        "incremental_dex_entries": incremental_dex_entries,
        "incremental_dex_sizes": incremental_dex_sizes,
        "incremental_dex_bytes": b"".join(incremental_dex_chunks),
    }


class TestCiTwoPhaseCmdLineE2e(E2eTestCase):
    """Verify CmdLine findNearestBaseCommit, getChangedFiles, buildGradleBase, and buildIncrementalApk."""

    def _build_ci_env(self, jugg_root_dir: Path, project_dir: Path) -> dict[str, str]:
        env = os.environ.copy()
        for key in _AMBIENT_JUGG_ENV_KEYS:
            env.pop(key, None)
        env["JUGG_ROOT_DIR"] = str(jugg_root_dir)
        env["JUGG_PROCESS_LEASE_DIR"] = str(jugg_root_dir / "instances")

        java_home = _resolve_java_home()
        if not java_home:
            raise RuntimeError("Unable to resolve JAVA_HOME for CmdLine CI test")
        env["JAVA_HOME"] = java_home

        android_home = (
            os.environ.get("ANDROID_HOME", "").strip()
            or os.environ.get("ANDROID_SDK_ROOT", "").strip()
            or (_resolve_android_sdk_dir(self.e2e_ctx.repo_root) or "")
        )
        if not android_home or not Path(android_home).is_dir():
            local_props = project_dir / "local.properties"
            if local_props.is_file():
                for line in local_props.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.strip().startswith("sdk.dir="):
                        android_home = line.strip()[len("sdk.dir="):].strip()
                        break
        if not android_home or not Path(android_home).is_dir():
            raise RuntimeError("Unable to resolve ANDROID_HOME for CmdLine CI test")
        env["ANDROID_HOME"] = android_home
        return env

    def _run_cmdline(
        self,
        launcher: Path,
        command: str,
        params: dict[str, object],
        *,
        env: dict[str, str],
        cwd: Path,
        timeout: int = 300,
    ) -> subprocess.CompletedProcess:
        args = [str(launcher), f"cmd={command}"]
        for key, value in params.items():
            args.append(f"{key}={value}")
        if sys.platform == "win32" and launcher.suffix.lower() in (".bat", ".cmd"):
            inner = " ".join(_quote_windows_cmd_arg(arg) for arg in args)
            cmd: object = f'cmd /d /s /c "{inner}"'
        else:
            cmd = args
        return subprocess.run(
            cmd,  # type: ignore[arg-type]
            cwd=str(cwd),
            env=env,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )

    def test_two_phase_ci_build_incremental_apk_and_negative_guards(self) -> None:
        """Exercise full CI two-phase pipeline plus dirty-baseline reuse and invalid changedFiles rejections."""
        launcher = _cmd_line_launcher(self.e2e_ctx.repo_root)
        self.assertTrue(
            launcher.is_file(),
            f"Expected CmdLine launcher at {launcher}; build with `./gradlew :cmd_line:installDist`",
        )

        ws: ProjectWorkspace = self.create_demo_workspace(init_git=True)
        work_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-ci-two-phase-")).resolve()
        self.addCleanup(shutil.rmtree, str(work_dir), True)

        isolated_jugg_root = work_dir / "jugg_root"
        isolated_jugg_root.mkdir(parents=True, exist_ok=True)
        ci_env = self._build_ci_env(isolated_jugg_root, ws.project_dir)

        # Create commit history: older_commit -> base_commit -> target_commit.
        older_commit = _run_git(ws.project_dir, "rev-parse", "HEAD")
        ws.write_text("CI_BASE_MARKER.txt", "baseline commit marker\n")
        ws.commit("Prepare CI baseline commit", paths=["CI_BASE_MARKER.txt"])
        base_commit = _run_git(ws.project_dir, "rev-parse", "HEAD")
        self.assertNotEqual(base_commit, older_commit)

        # 1. Phase 1: buildGradleBase at base_commit.
        base_apk_dir = work_dir / "base_apk_out"
        base_res = self._run_cmdline(
            launcher,
            "buildGradleBase",
            {
                "baseBuildProjectDir": ws.project_dir,
                "gradleCompileTask": "assembleDebug",
                "gradleOutputApkPath": DEBUG_APK_REL,
                "outputApkDir": base_apk_dir,
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=600,
        )
        self.record_artifact_text(
            "ci_buildGradleBase.log",
            f"rc={base_res.returncode}\nSTDOUT:\n{base_res.stdout}\nSTDERR:\n{base_res.stderr}\n",
        )
        self.assertEqual(
            base_res.returncode,
            0,
            f"buildGradleBase failed (rc={base_res.returncode}):\n"
            f"STDOUT:\n{base_res.stdout}\nSTDERR:\n{base_res.stderr}",
        )
        self.assertIn("Jugg cmdline exit. result: true", base_res.stdout)

        inc_marker = "ci_two_phase_inc_v2"
        inc_marker_bytes = inc_marker.encode("utf-8")

        base_apks = sorted(base_apk_dir.glob("*.apk"))
        self.assertGreaterEqual(len(base_apks), 1, f"Expected baseline APK in {base_apk_dir}")
        base_info = _inspect_apk_zip(base_apks[0])
        self.assertIn("AndroidManifest.xml", base_info["entries"])
        self.assertIn("resources.arsc", base_info["entries"])
        self.assertTrue(
            bool(base_info["root_dex_entries"]),
            f"Baseline APK missing root classes*.dex entries: {base_info['entries'][:20]}",
        )
        self.assertTrue(
            b"kotlin_v1" in base_info["root_dex_bytes"],
            f"Baseline APK root DEX missing b'kotlin_v1'; "
            f"root_dex_entries={base_info['root_dex_entries']}, "
            f"total_bytes={len(base_info['root_dex_bytes'])}",
        )
        self.assertFalse(
            inc_marker_bytes in base_info["root_dex_bytes"]
            or inc_marker_bytes in base_info["incremental_dex_bytes"],
            f"Baseline APK must not already contain incremental marker {inc_marker!r}",
        )
        self.assertEqual(
            base_info["incremental_dex_entries"],
            [],
            f"Baseline APK must not contain assets/jugg_/*.dex: {base_info['incremental_dex_entries']}",
        )

        base_jugg_dir = ws.project_dir / "build" / "jugg"
        history_file = base_jugg_dir / "database" / "deploy_history.db" / "deploy_history.json"
        self.assertTrue(history_file.is_file(), f"Missing baseline deploy_history.json: {history_file}")
        history_data = json.loads(history_file.read_text(encoding="utf-8"))
        self.assertEqual(history_data.get("fullCompileGitCommitHash"), base_commit)

        # Archive an untouched baseline snapshot for independent phase-2 copies,
        # then remove the in-project build/jugg dir so Phase 2 must rely strictly on baseBuildJuggRootDir.
        archived_baseline = work_dir / "archived_baseline_jugg"
        shutil.copytree(str(base_jugg_dir), str(archived_baseline))
        self.assertFalse((archived_baseline / ".dirty").exists())
        shutil.rmtree(str(base_jugg_dir))
        self.assertFalse(
            base_jugg_dir.exists(),
            f"Expected in-project build/jugg to be removed before Phase 2: {base_jugg_dir}",
        )

        # 2. Commit a Kotlin source change on top of base_commit.
        ws.replace_text(
            E2E_KOTLIN_PROBE_REL,
            'fun getValue(): String = "kotlin_v1"',
            f'fun getValue(): String = "{inc_marker}"',
        )
        ws.commit("CI incremental Kotlin change", paths=[E2E_KOTLIN_PROBE_REL])
        target_commit = _run_git(ws.project_dir, "rev-parse", "HEAD")
        self.assertNotEqual(target_commit, base_commit)

        # 3. findNearestBaseCommit: positive nearest selection + negative unmatched candidate.
        nearest_candidates = work_dir / "candidates.json"
        nearest_output = work_dir / "nearest_result.json"
        nearest_candidates.write_text(
            json.dumps([older_commit, base_commit]),
            encoding="utf-8",
        )
        nearest_res = self._run_cmdline(
            launcher,
            "findNearestBaseCommit",
            {
                "projectDir": ws.project_dir,
                "targetCommit": target_commit,
                "candidateCommitsFile": nearest_candidates,
                "output": nearest_output,
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=60,
        )
        self.assertEqual(
            nearest_res.returncode,
            0,
            f"findNearestBaseCommit failed: stdout={nearest_res.stdout}\nstderr={nearest_res.stderr}",
        )
        self.assertTrue(nearest_output.is_file(), f"Missing output JSON: {nearest_output}")
        nearest_doc = json.loads(nearest_output.read_text(encoding="utf-8"))
        self.assertEqual(nearest_doc.get("matchedCommit"), base_commit)
        self.assertEqual(nearest_doc.get("matchedDistance"), 1)
        self.assertEqual(nearest_doc.get("resolvedTargetCommit"), target_commit)
        self.assertEqual(nearest_doc.get("matchStrategy"), "first-parent")

        unmatched_candidates = work_dir / "unmatched_candidates.json"
        unmatched_output = work_dir / "unmatched_result.json"
        unmatched_candidates.write_text(json.dumps(["0" * 40]), encoding="utf-8")
        unmatched_res = self._run_cmdline(
            launcher,
            "findNearestBaseCommit",
            {
                "projectDir": ws.project_dir,
                "targetCommit": target_commit,
                "candidateCommitsFile": unmatched_candidates,
                "output": unmatched_output,
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=60,
        )
        self.assertNotEqual(
            unmatched_res.returncode,
            0,
            f"Expected findNearestBaseCommit with no matching ancestor to exit non-zero: {unmatched_res.stdout}",
        )
        self.assertTrue(unmatched_output.is_file())
        self.assertIsNone(json.loads(unmatched_output.read_text(encoding="utf-8")).get("matchedCommit"))

        # 4. getChangedFiles: classify diff using an isolated baseline copy without marking it dirty.
        inspect_baseline = work_dir / "baseline_copy_inspect"
        shutil.copytree(str(archived_baseline), str(inspect_baseline))
        changed_files_output = work_dir / "changed_files.json"
        changes_res = self._run_cmdline(
            launcher,
            "getChangedFiles",
            {
                "sourceProjectDir": ws.project_dir,
                "baseBuildJuggRootDir": inspect_baseline,
                "baseCommit": base_commit,
                "targetCommit": target_commit,
                "output": changed_files_output,
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=120,
        )
        self.assertEqual(
            changes_res.returncode,
            0,
            f"getChangedFiles failed: stdout={changes_res.stdout}\nstderr={changes_res.stderr}",
        )
        self.assertFalse(
            (inspect_baseline / ".dirty").exists(),
            "getChangedFiles must not consume or mark the baseline copy .dirty",
        )
        changes_doc = json.loads(changed_files_output.read_text(encoding="utf-8"))
        self.assertEqual(changes_doc.get("resolvedBaseCommit"), base_commit)
        self.assertEqual(changes_doc.get("resolvedTargetCommit"), target_commit)
        self.assertTrue(bool(changes_doc.get("repositories")))

        probe_abs = ws.path(E2E_KOTLIN_PROBE_REL).resolve()
        changed_entries = changes_doc.get("files", [])
        self.assertEqual(len(changed_entries), 1, f"Expected 1 changed file, got {changed_entries}")
        self.assertEqual(Path(changed_entries[0]["file"]).resolve(), probe_abs)
        self.assertEqual(changed_entries[0].get("type"), "Kotlin")
        self.assertTrue(bool(changed_entries[0].get("module")))
        self.assertTrue(bool(changed_entries[0].get("gitRoot")))

        # 5. Phase 2 Positive: buildIncrementalApk on a clean baseline copy -> real valid incremental APK.
        clean_baseline_copy = work_dir / "baseline_copy_incremental"
        shutil.copytree(str(archived_baseline), str(clean_baseline_copy))
        inc_apk_dir = work_dir / "inc_apk_out"

        inc_res = self._run_cmdline(
            launcher,
            "buildIncrementalApk",
            {
                "sourceProjectDir": ws.project_dir,
                "baseBuildJuggRootDir": clean_baseline_copy,
                "outputApkDir": inc_apk_dir,
                "changedFiles": str(probe_abs),
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=300,
        )
        self.record_artifact_text(
            "ci_buildIncrementalApk.log",
            f"rc={inc_res.returncode}\nSTDOUT:\n{inc_res.stdout}\nSTDERR:\n{inc_res.stderr}\n",
        )
        self.assertEqual(
            inc_res.returncode,
            0,
            f"buildIncrementalApk failed (rc={inc_res.returncode}):\n"
            f"STDOUT:\n{inc_res.stdout}\nSTDERR:\n{inc_res.stderr}",
        )
        self.assertIn("Jugg cmdline exit. result: true", inc_res.stdout)
        self.assertTrue(
            (clean_baseline_copy / ".dirty").is_file(),
            f"Expected buildIncrementalApk to mark consumed baseline .dirty: {clean_baseline_copy / '.dirty'}",
        )

        inc_apks = sorted(inc_apk_dir.glob("*.apk"))
        self.assertGreaterEqual(len(inc_apks), 1, f"Expected incremental APK in {inc_apk_dir}")
        inc_apk = inc_apks[0]
        self.assertGreater(inc_apk.stat().st_size, 0)
        inc_info = _inspect_apk_zip(inc_apk)
        self.assertIn("AndroidManifest.xml", inc_info["entries"])
        self.assertIn("resources.arsc", inc_info["entries"])
        self.assertTrue(
            bool(inc_info["root_dex_entries"]),
            f"Incremental APK missing baseline root classes*.dex entries: {inc_info['entries'][:20]}",
        )
        self.assertTrue(
            bool(inc_info["incremental_dex_entries"]),
            f"Incremental APK missing assets/jugg_/*.dex entries; "
            f"assets entries={[n for n in inc_info['entries'] if n.startswith('assets/')][:20]}",
        )
        self.assertTrue(
            all(size > 0 for size in inc_info["incremental_dex_sizes"].values()),
            f"Incremental APK contains empty assets/jugg_/*.dex entry: {inc_info['incremental_dex_sizes']}",
        )
        self.assertTrue(
            inc_marker_bytes in inc_info["incremental_dex_bytes"],
            f"Incremental APK assets/jugg_/*.dex does not contain updated string marker {inc_marker!r}; "
            f"incremental_dex_sizes={inc_info['incremental_dex_sizes']}, "
            f"total_bytes={len(inc_info['incremental_dex_bytes'])}",
        )
        has_v1_sig = any(n.startswith("META-INF/") and n.endswith(".SF") for n in inc_info["entries"])
        has_v2_sig = b"APK Sig Block 42" in inc_apk.read_bytes()
        self.assertTrue(
            has_v1_sig or has_v2_sig,
            f"Expected signed incremental APK (v1 .SF or v2+ signing block) at {inc_apk}",
        )

        # 6. Negative 1: reusing the SAME consumed/dirty baseline copy must be explicitly rejected.
        dirty_retry_apk_dir = work_dir / "dirty_retry_apk_out"
        dirty_retry_res = self._run_cmdline(
            launcher,
            "buildIncrementalApk",
            {
                "sourceProjectDir": ws.project_dir,
                "baseBuildJuggRootDir": clean_baseline_copy,
                "outputApkDir": dirty_retry_apk_dir,
                "changedFiles": str(probe_abs),
            },
            env=ci_env,
            cwd=ws.project_dir,
            timeout=120,
        )
        dirty_output = dirty_retry_res.stdout + "\n" + dirty_retry_res.stderr
        self.assertNotEqual(
            dirty_retry_res.returncode,
            0,
            f"Expected reusing consumed .dirty baseline copy to fail, got rc=0:\n{dirty_output}",
        )
        self.assertIn("Jugg cmdline exit. result: false", dirty_output)
        self.assertTrue(
            ".dirty" in dirty_output or "compiled before" in dirty_output.lower(),
            f"Expected .dirty/compiled-before diagnostic when reusing dirty baseline:\n{dirty_output}",
        )
        self.assertEqual(
            list(dirty_retry_apk_dir.glob("*.apk")) if dirty_retry_apk_dir.exists() else [],
            [],
            f"Dirty baseline rejection must not produce any APK in {dirty_retry_apk_dir}",
        )

        # 7. Negative 2: invalid changedFiles (missing, out-of-project, build.gradle) must fail with no APK.
        outside_file = work_dir / "outside_repo" / "ExternalSource.kt"
        outside_file.parent.mkdir(parents=True, exist_ok=True)
        outside_file.write_text("package outside\n\nclass ExternalSource\n", encoding="utf-8")

        missing_file = ws.project_dir / "app" / "src" / "main" / "java" / "DoesNotExist.kt"
        build_gradle_file = ws.path(APP_BUILD_GRADLE_REL).resolve()
        self.assertTrue(build_gradle_file.is_file())

        negative_inputs = (
            ("missing_file", missing_file, ("not exists",)),
            ("outside_project", outside_file, ("outside project",)),
            ("build_gradle", build_gradle_file, ("build file",)),
        )
        for label, bad_path, expected_tokens in negative_inputs:
            with self.subTest(invalid_changed_file=label):
                fresh_copy = work_dir / f"baseline_copy_neg_{label}"
                shutil.copytree(str(archived_baseline), str(fresh_copy))
                neg_apk_dir = work_dir / f"neg_apk_out_{label}"

                neg_res = self._run_cmdline(
                    launcher,
                    "buildIncrementalApk",
                    {
                        "sourceProjectDir": ws.project_dir,
                        "baseBuildJuggRootDir": fresh_copy,
                        "outputApkDir": neg_apk_dir,
                        "changedFiles": str(bad_path),
                    },
                    env=ci_env,
                    cwd=ws.project_dir,
                    timeout=180,
                )
                neg_output = neg_res.stdout + "\n" + neg_res.stderr
                self.assertNotEqual(
                    neg_res.returncode,
                    0,
                    f"Expected buildIncrementalApk to reject {label} ({bad_path}), got rc=0:\n{neg_output}",
                )
                self.assertIn("Jugg cmdline exit. result: false", neg_output)
                self.assertTrue(
                    any(tok in neg_output.lower() for tok in expected_tokens),
                    f"Expected {expected_tokens} in error output for {label}:\n{neg_output}",
                )
                self.assertEqual(
                    list(neg_apk_dir.glob("*.apk")) if neg_apk_dir.exists() else [],
                    [],
                    f"Rejected {label} build must not emit a fake APK in {neg_apk_dir}",
                )
                self.assertFalse(
                    (fresh_copy / ".dirty").exists(),
                    f"Input validation failure ({label}) must fail before consuming baseline .dirty",
                )


if __name__ == "__main__":
    unittest.main()
