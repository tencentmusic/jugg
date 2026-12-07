"""Tier 1 E2E tests for Jugg standalone bundle installation, tamper rejection, and reinstall."""

from __future__ import annotations

import json
import time
import unittest

from tools.e2e.harness import E2eTestCase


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


if __name__ == "__main__":
    unittest.main()
