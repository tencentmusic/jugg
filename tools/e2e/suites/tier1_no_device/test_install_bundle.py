"""Tier 1 E2E tests for Jugg standalone bundle installation, tamper rejection, and reinstall."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import unittest

from tools.e2e.harness import E2eTestCase

NO_DEVICE_SERIAL = "nonexistent-e2e-serial-000"


class TestInstallBundleE2e(E2eTestCase):
    """Verify standalone bundle install, tamper rejection, and daemon-stopping reinstall."""

    def test_installed_bundle_version_settings_and_stop(self) -> None:
        worker = self.create_worker(mode="bundle", name="bundle_basic")
        self.assertTrue(
            worker.installed_launcher_path.is_file(),
            f"Expected installed bundle launcher at {worker.installed_launcher_path}",
        )
        active_manifest = worker.jugg_root_dir / "hot_update" / "standalone_load_manifest.json"
        self.assertTrue(
            active_manifest.is_file(),
            f"Expected active bundle manifest at {active_manifest}",
        )

        client = self.create_client(worker)

        version_res = client.version(timeout=90)
        self.assert_cli_ok(version_res, "bundle jugg version")
        self.assertIsInstance(version_res.json_data, dict)
        assert version_res.json_data is not None

        cli_version = version_res.json_data.get("cliVersion")
        self.assertIsInstance(cli_version, str)
        self.assertTrue(bool(cli_version and cli_version.strip()))

        plugin = version_res.json_data.get("plugin")
        self.assertIsInstance(plugin, dict)
        assert isinstance(plugin, dict)
        self.assertEqual(plugin.get("status"), "OK")
        plugin_data = plugin.get("data")
        self.assertIsInstance(plugin_data, dict)
        assert isinstance(plugin_data, dict)
        self.assertEqual(plugin_data.get("runtimeType"), "standalone")
        runtime_version = plugin_data.get("runtimeVersion")
        self.assertIsInstance(runtime_version, str)
        self.assertTrue(bool(runtime_version and runtime_version.strip()))

        settings_res = client.settings("list", timeout=30)
        self.assert_cli_ok(settings_res, "bundle jugg settings list")
        items = settings_res.data.get("items")
        self.assertIsInstance(items, list)
        self.assertGreater(len(items), 0)

        active_pids = worker.list_active_lease_pids()
        self.assertEqual(
            len(active_pids),
            1,
            f"Expected exactly 1 active bundle daemon PID before stop, got {active_pids}",
        )

        stop_res = client.stop(timeout=30)
        self.assert_cli_ok(stop_res, "bundle jugg stop")
        self.assertEqual(
            worker.list_active_lease_pids(),
            [],
            f"Expected zero active lease PIDs after stop, got {worker.read_lease_entries()}",
        )

    def test_tampered_bundle_rejected_and_preserves_working_runtime(self) -> None:
        worker = self.create_worker(mode="bundle", name="bundle_tamper")
        client = self.create_client(worker)

        manifest_path = worker.jugg_root_dir / "hot_update" / "standalone_load_manifest.json"
        original_manifest = manifest_path.read_text(encoding="utf-8")

        before_res = client.version(timeout=90)
        self.assert_cli_ok(before_res, "pre-tamper bundle version")

        # Tamper case 1: corrupt a bootstrap JAR payload so SHA-256 verification fails.
        tampered_jar_stage = worker.unpack_bundle()
        stage_manifest = json.loads(
            (tampered_jar_stage / "standalone_bundle_manifest.json").read_text(encoding="utf-8")
        )
        bootstrap_files = stage_manifest.get("bootstrapFileNames", [])
        self.assertGreater(len(bootstrap_files), 0, "Bundle manifest must list bootstrap JARs")
        target_bootstrap_jar = tampered_jar_stage / "bootstrap" / bootstrap_files[0]
        self.assertTrue(target_bootstrap_jar.is_file())
        with target_bootstrap_jar.open("ab") as fp:
            fp.write(b"tampered-bytes")

        jar_install_res = worker.install_bundle(bundle_dir=tampered_jar_stage, check=False)
        self.assertNotEqual(
            jar_install_res.returncode,
            0,
            f"Expected tampered JAR bundle install to fail, stdout={jar_install_res.stdout!r}",
        )
        jar_output = f"{jar_install_res.stdout}\n{jar_install_res.stderr}".lower()
        self.assertTrue(
            any(tok in jar_output for tok in ("sha-256", "sha256", "checksum", "hash", "verify", "corrupt")),
            f"Expected integrity/checksum failure message for tampered JAR, got:\n{jar_output}",
        )

        # Tamper case 2: corrupt a runtime JAR checksum in standalone_bundle_manifest.json.
        tampered_manifest_stage = worker.unpack_bundle()
        manifest_file = tampered_manifest_stage / "standalone_bundle_manifest.json"
        manifest_obj = json.loads(manifest_file.read_text(encoding="utf-8"))
        jar_sha256 = manifest_obj.get("jarSha256", {})
        self.assertGreater(len(jar_sha256), 0, "Bundle manifest must include jarSha256 entries")
        first_jar = sorted(jar_sha256.keys())[0]
        orig_hash = jar_sha256[first_jar]
        flipped_prefix = "0" if not orig_hash.startswith("0") else "1"
        jar_sha256[first_jar] = flipped_prefix + orig_hash[1:]
        manifest_file.write_text(json.dumps(manifest_obj), encoding="utf-8")

        manifest_install_res = worker.install_bundle(bundle_dir=tampered_manifest_stage, check=False)
        self.assertNotEqual(
            manifest_install_res.returncode,
            0,
            "Expected bundle install with tampered manifest checksum to fail",
        )
        manifest_output = f"{manifest_install_res.stdout}\n{manifest_install_res.stderr}".lower()
        self.assertTrue(
            any(tok in manifest_output for tok in ("sha-256", "sha256", "checksum", "hash", "verify", "corrupt")),
            f"Expected integrity/checksum failure message for tampered manifest, got:\n{manifest_output}",
        )

        # Existing active manifest and running runtime must remain healthy.
        self.assertEqual(manifest_path.read_text(encoding="utf-8"), original_manifest)
        after_res = client.version(timeout=60)
        self.assert_cli_ok(after_res, "post-tamper existing runtime version")
        self.assertEqual(after_res.data.get("runtimeType"), "standalone")
        runtime_version = after_res.data.get("runtimeVersion")
        self.assertIsInstance(runtime_version, str)
        self.assertTrue(bool(runtime_version and runtime_version.strip()))

        stop_res = client.stop(timeout=30)
        self.assert_cli_ok(stop_res, "post-tamper bundle stop")
        self.assertEqual(worker.list_active_lease_pids(), [])

    def test_reinstall_stops_old_daemon_and_serves_new_requests(self) -> None:
        worker = self.create_worker(mode="bundle", name="bundle_reinstall")
        client = self.create_client(worker)

        first_version = client.version(timeout=90)
        self.assert_cli_ok(first_version, "initial bundle version")
        old_pids = worker.list_active_lease_pids()
        self.assertEqual(
            len(old_pids),
            1,
            f"Expected 1 active daemon PID before reinstall, got {old_pids}",
        )
        old_pid = old_pids[0]

        reinstall_res = worker.install_bundle(check=False)
        self.assertEqual(
            reinstall_res.returncode,
            0,
            f"Bundle reinstall failed (rc={reinstall_res.returncode}):\n"
            f"STDOUT:\n{reinstall_res.stdout}\nSTDERR:\n{reinstall_res.stderr}",
        )

        deadline = time.monotonic() + 5.0
        while worker.list_active_lease_pids() and time.monotonic() < deadline:
            time.sleep(0.1)

        self.assertNotIn(
            old_pid,
            worker.list_active_lease_pids(),
            f"Expected old daemon PID {old_pid} to be stopped by reinstall",
        )
        self.assertEqual(
            worker.list_active_lease_pids(),
            [],
            f"Expected no active daemons immediately after reinstall, got {worker.read_lease_entries()}",
        )

        second_version = client.version(timeout=90)
        self.assert_cli_ok(second_version, "post-reinstall version")
        self.assertEqual(second_version.data.get("runtimeType"), "standalone")

        new_pids = worker.list_active_lease_pids()
        self.assertEqual(len(new_pids), 1)
        self.assertNotEqual(
            new_pids[0],
            old_pid,
            f"Expected a fresh daemon PID after reinstall, got same PID {old_pid}",
        )

        stop_res = client.stop(timeout=30)
        self.assert_cli_ok(stop_res, "post-reinstall stop")
        self.assertEqual(worker.list_active_lease_pids(), [])

    def test_posix_low_nofile_bundle_launch_and_startup_failure_diagnostics(self) -> None:
        """Verify POSIX low RLIMIT_NOFILE bundle launch raises limit, and startup failure logs cleanly without leaks."""
        if sys.platform == "win32":
            self.skipTest("POSIX RLIMIT_NOFILE launcher test requires a POSIX platform")

        import resource

        # Tier 1 requires :cmd_line:standaloneBundle; let create_worker(mode="bundle") fail loudly if absent.
        worker = self.create_worker(mode="bundle", name="posix_nofile_bundle")
        self.assertTrue(
            worker.installed_launcher_path.is_file(),
            f"Expected installed bundle launcher at {worker.installed_launcher_path}",
        )
        ws = self.create_minimal_workspace(
            name="posix_nofile_proj",
            with_gradlew=False,
            with_android_app=True,
        )
        client = self.create_client(worker, project_dir=ws.project_dir, default_serial=NO_DEVICE_SERIAL)

        parent_soft_before, parent_hard_before = resource.getrlimit(resource.RLIMIT_NOFILE)
        low_soft = min(parent_soft_before, 256) if parent_soft_before != resource.RLIM_INFINITY else 256

        def _lower_child_nofile() -> None:
            resource.setrlimit(resource.RLIMIT_NOFILE, (low_soft, parent_hard_before))

        try:
            # 1. Positive: spawn `jugg version` with a lowered RLIMIT_NOFILE soft limit in the child only.
            version_cmd = [
                sys.executable,
                str(worker.ctx.cli_script),
                "--config",
                str(worker.config_path),
                "--console=json",
                "version",
            ]
            version_proc = subprocess.run(
                version_cmd,
                env=worker.build_isolated_env(),
                capture_output=True,
                text=True,
                timeout=120,
                preexec_fn=_lower_child_nofile,
            )
            self.assertEqual(
                resource.getrlimit(resource.RLIMIT_NOFILE),
                (parent_soft_before, parent_hard_before),
                "Child preexec_fn must never mutate the parent test process RLIMIT_NOFILE",
            )
            self.assertEqual(
                version_proc.returncode,
                0,
                f"Expected bundle `version` to succeed under low RLIMIT_NOFILE ({low_soft}): "
                f"rc={version_proc.returncode}\nSTDOUT:\n{version_proc.stdout}\nSTDERR:\n{version_proc.stderr}",
            )
            version_json = json.loads(version_proc.stdout)
            self.assertIsInstance(version_json, dict)
            plugin_data = version_json.get("plugin", {}).get("data", {})
            self.assertEqual(plugin_data.get("runtimeType"), "standalone")

            # Verify the installed bundle launcher actually raised and logged the open-file soft limit.
            startup_log = worker.cache_dir / "standalone_startup.0.log"
            self.assertTrue(
                startup_log.is_file(),
                f"Expected zero-project startup diagnostic log at {startup_log}",
            )
            startup_log_text = startup_log.read_text(encoding="utf-8", errors="replace")
            self.record_artifact_text("posix_nofile_startup.log", startup_log_text)
            nofile_match = re.search(r"Jugg standalone max open files:\s*(\S+)", startup_log_text)
            self.assertIsNotNone(
                nofile_match,
                f"Expected bundle launcher open-file log line in {startup_log}:\n{startup_log_text}",
            )
            assert nofile_match is not None
            reported_limit = nofile_match.group(1).strip()
            if reported_limit != "unlimited":
                self.assertTrue(
                    reported_limit.isdigit(),
                    f"Unexpected reported max open files token: {reported_limit!r}",
                )
                reported_val = int(reported_limit)
                if parent_hard_before == resource.RLIM_INFINITY or parent_hard_before > low_soft:
                    self.assertGreater(
                        reported_val,
                        low_soft,
                        f"Expected bundle launcher to raise soft limit above {low_soft}, got {reported_val}",
                    )
                else:
                    self.assertGreaterEqual(reported_val, low_soft)

            # Follow-up `status` against the running bundle daemon must also succeed cleanly.
            status_res = client.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            )
            self.assert_cli_ok(status_res, "status after low-RLIMIT_NOFILE bundle launch")
            self.assertEqual(len(worker.list_active_lease_pids()), 1)

            # Stop the healthy daemon before injecting the startup failure.
            stop_res = worker.stop(timeout=30)
            self.assertEqual(stop_res.returncode, 0, f"stop before fault injection failed: {stop_res.stderr}")
            self.assertEqual(worker.list_active_lease_pids(), [])

            # 2. Negative: force deterministic bundle launcher failure (missing JAVA_HOME and empty PATH).
            empty_bin = worker.base_dir / "empty_bin"
            empty_bin.mkdir(parents=True, exist_ok=True)
            missing_java_home = worker.base_dir / "missing_java_home"

            failed_version = client.version(
                env_overrides={
                    "JAVA_HOME": str(missing_java_home),
                    "PATH": str(empty_bin),
                },
                timeout=60,
            )
            self.assertNotEqual(
                failed_version.returncode,
                0,
                f"Expected startup failure with missing JAVA_HOME/PATH, got rc=0 stdout={failed_version.stdout!r}",
            )
            self.record_artifact_text(
                "startup_failure_stderr.txt",
                f"STDOUT:\n{failed_version.stdout}\nSTDERR:\n{failed_version.stderr}\n",
            )
            log_path_match = re.search(r"Full startup log:\s*(.+)", failed_version.stderr)
            self.assertIsNotNone(
                log_path_match,
                f"Expected stderr to include diagnostic 'Full startup log: <path>':\n{failed_version.stderr}",
            )
            assert log_path_match is not None
            diag_log_path = Path(log_path_match.group(1).strip())
            self.assertTrue(
                diag_log_path.is_file(),
                f"Diagnostic startup log referenced by stderr does not exist: {diag_log_path}",
            )
            diag_log_resolved = diag_log_path.resolve()
            worker_base_resolved = worker.base_dir.resolve()
            self.assertTrue(
                str(diag_log_resolved).startswith(str(worker_base_resolved) + os.sep),
                f"Expected diagnostic startup log inside isolated worker base_dir "
                f"{worker_base_resolved}, got {diag_log_resolved}",
            )
            diag_log_text = diag_log_path.read_text(encoding="utf-8", errors="replace")
            self.assertIn("launcher_diagnostics=", diag_log_text)
            self.assertIn(
                "Java was not found",
                diag_log_text,
                f"Expected missing-Java root cause in diagnostic log {diag_log_path}:\n{diag_log_text}",
            )

            # Verify zero zombie daemons and zero active/locked leases remain after failed startup.
            self.assertEqual(
                worker.list_active_lease_pids(),
                [],
                f"Failed startup must not leave active daemon leases: {worker.read_lease_entries()}",
            )
            locked_entries = [e for e in worker.read_lease_entries() if e.get("locked")]
            self.assertEqual(
                locked_entries,
                [],
                f"Failed startup must not leave locked lease files: {locked_entries}",
            )

            # 3. Recovery: restoring normal environment allows clean standalone startup again.
            recovered_version = client.version(timeout=90)
            self.assert_cli_ok(recovered_version, "bundle version recovery after fixing JAVA_HOME/PATH")
            self.assertEqual(recovered_version.data.get("runtimeType"), "standalone")
            self.assertEqual(len(worker.list_active_lease_pids()), 1)

            recovered_status = client.status(
                refresh_changes=False,
                serial=NO_DEVICE_SERIAL,
                env_overrides={"ANDROID_SERIAL": NO_DEVICE_SERIAL},
                timeout=60,
            )
            self.assert_cli_ok(recovered_status, "status recovery after fixing JAVA_HOME/PATH")
        finally:
            try:
                worker.stop(timeout=30)
            except Exception:
                pass


if __name__ == "__main__":
    unittest.main()
