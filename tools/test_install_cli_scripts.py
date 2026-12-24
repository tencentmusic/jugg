#!/usr/bin/env python3
"""Tests for the GitHub-hosted Jugg CLI installation scripts."""

from __future__ import annotations

import hashlib
import http.server
import io
import json
import os
import shutil
import socketserver
import subprocess
import tempfile
import threading
import unittest
import zipfile
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
INSTALL_SH = REPO_ROOT / "docs" / "wiki" / "public" / "install.sh"
INSTALL_PS1 = REPO_ROOT / "docs" / "wiki" / "public" / "install.ps1"


def build_fake_plugin_zip(version: str) -> bytes:
    """Create a realistic plugin ZIP with a delta standalone bundle and shared lib JAR."""
    shared_jar_bytes = f"fake-shared-jar-{version}".encode("utf-8")
    shared_hash = hashlib.sha256(shared_jar_bytes).hexdigest()
    unique_jar_bytes = f"fake-unique-jar-{version}".encode("utf-8")
    unique_hash = hashlib.sha256(unique_jar_bytes).hexdigest()
    bootstrap_bytes = f"fake-bootstrap-{version}".encode("utf-8")
    bootstrap_hash = hashlib.sha256(bootstrap_bytes).hexdigest()

    shared_target_name = f"shared-{shared_hash}.jar"
    unique_target_name = f"unique-{unique_hash}.jar"
    bootstrap_name = "standalone-bootstrap.jar"

    manifest = {
        "schemaVersion": 1,
        "runtimeApiVersion": 1,
        "bootstrapApiVersion": 1,
        "targetVersion": version,
        "releaseBuildId": f"test-build-{version}",
        "releaseChannel": "canary" if "canary" in version else ("dev" if "dev" in version else "stable"),
        "managedBy": "external",
        "jarFileNames": [shared_target_name, unique_target_name],
        "jarSha256": {
            shared_target_name: shared_hash,
            unique_target_name: unique_hash,
        },
        "bootstrapFileNames": [bootstrap_name],
        "bootstrapSha256": {
            bootstrap_name: bootstrap_hash,
        },
    }

    fake_install_sh = (
        "#!/bin/sh\n"
        "set -eu\n"
        'DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)\n'
        'test -f "$DIR/jars/' + shared_target_name + '"\n'
        'test -f "$DIR/jars/' + unique_target_name + '"\n'
        'test -f "$DIR/bootstrap/' + bootstrap_name + '"\n'
        'mkdir -p "$HOME/.jugg/bin"\n'
        'printf "%s\\n" "$*" > "$HOME/.jugg/install_sh_args.txt"\n'
        'printf "%s\\n" "${JAVA_TOOL_OPTIONS:-}" > "$HOME/.jugg/java_tool_options.txt"\n'
        'cat <<\'EOF\' > "$HOME/.jugg/bin/jugg"\n'
        "#!/bin/sh\n"
        'if [ "${1:-}" = "install-skills" ]; then\n'
        "  shift\n"
        '  printf "%s\\n" "$*" > "$HOME/.jugg/install_skills_args.txt"\n'
        '  printf "%s\\n" "${JAVA_TOOL_OPTIONS:-}" > "$HOME/.jugg/install_skills_java_opts.txt"\n'
        '  echo "mock-install-skills-ok"\n'
        "  exit 0\n"
        "fi\n"
        'echo "jugg ' + version + '"\n'
        "EOF\n"
        'chmod +x "$HOME/.jugg/bin/jugg"\n'
    )

    inner_buf = io.BytesIO()
    with zipfile.ZipFile(inner_buf, "w", compression=zipfile.ZIP_DEFLATED) as inner:
        inner.writestr("standalone_bundle_manifest.json", json.dumps(manifest))
        inner.writestr(f"jars/{unique_target_name}", unique_jar_bytes)
        inner.writestr(f"bootstrap/{bootstrap_name}", bootstrap_bytes)
        inner.writestr("install.sh", fake_install_sh)
        inner.writestr("install.cmd", "@echo off\r\nexit /b 0\r\n")

    plugin_jar_buf = io.BytesIO()
    with zipfile.ZipFile(plugin_jar_buf, "w", compression=zipfile.ZIP_DEFLATED) as plugin_jar:
        plugin_jar.writestr(
            "META-INF/plugin.xml",
            (
                '<idea-plugin require-restart="true">\n'
                "  <id>com.sickworm.jugg</id>\n"
                "  <name>Jugg</name>\n"
                '  <idea-version since-build="211.7628.21" />\n'
                "</idea-plugin>\n"
            ),
        )

    outer_buf = io.BytesIO()
    with zipfile.ZipFile(outer_buf, "w", compression=zipfile.ZIP_DEFLATED) as outer:
        outer.writestr(f"jugg/standalone/jugg-standalone-{version}.zip", inner_buf.getvalue())
        outer.writestr("jugg/lib/shared.jar", shared_jar_bytes)
        outer.writestr("jugg/lib/jugg-plugin.jar", plugin_jar_buf.getvalue())
    return outer_buf.getvalue()


class _MockGitHubServer:
    def __init__(
        self,
        latest_tag: str,
        assets: dict[str, bytes],
        latest_redirect_path: str | None = None,
    ) -> None:
        self.latest_tag = latest_tag
        self.assets = assets
        self.latest_redirect_path = latest_redirect_path
        self.requests: list[tuple[str, str]] = []
        self._server: socketserver.TCPServer | None = None
        self._thread: threading.Thread | None = None

    @property
    def base_url(self) -> str:
        assert self._server is not None
        host, port = self._server.server_address
        return f"http://{host}:{port}"

    def __enter__(self) -> "_MockGitHubServer":
        parent = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: object) -> None:
                return

            def _handle(self, send_body: bool) -> None:
                parent.requests.append((self.command, self.path))
                target_redirect = (
                    parent.latest_redirect_path
                    if parent.latest_redirect_path is not None
                    else f"/tencentmusic/jugg/releases/tag/{parent.latest_tag}"
                )
                if self.path == "/tencentmusic/jugg/releases/latest":
                    self.send_response(302)
                    self.send_header("Location", f"{parent.base_url}{target_redirect}")
                    self.end_headers()
                    return
                if self.path == target_redirect:
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html")
                    self.end_headers()
                    if send_body:
                        self.wfile.write(b"<html>release</html>")
                    return
                if self.path in parent.assets:
                    data = parent.assets[self.path]
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    if send_body:
                        self.wfile.write(data)
                    return
                self.send_response(404)
                self.end_headers()

            def do_HEAD(self) -> None:
                self._handle(send_body=False)

            def do_GET(self) -> None:
                self._handle(send_body=True)

        socketserver.TCPServer.allow_reuse_address = True
        self._server = socketserver.TCPServer(("127.0.0.1", 0), Handler)
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
        self._thread.start()
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
        if self._thread is not None:
            self._thread.join(timeout=5)


class InstallCliScriptsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp_dir = Path(tempfile.mkdtemp(prefix="jugg-install-script-test-"))
        self.fake_home = self.temp_dir / "home"
        self.fake_bin = self.temp_dir / "bin"
        self.fake_home.mkdir()
        self.fake_bin.mkdir()
        fake_java = self.fake_bin / "java"
        fake_java.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
        fake_java.chmod(0o755)

    def tearDown(self) -> None:
        shutil.rmtree(self.temp_dir, ignore_errors=True)

    def _run_install_sh(
        self,
        args: list[str],
        extra_env: dict[str, str],
    ) -> subprocess.CompletedProcess[str]:
        env = os.environ.copy()
        env["HOME"] = str(self.fake_home)
        env["PATH"] = f"{self.fake_bin}:{env.get('PATH', '')}"
        env.pop("JAVA_HOME", None)
        for key in (
            "JUGG_GITHUB_BASE",
            "JUGG_GITHUB_REPO",
            "JUGG_CHANNEL",
            "JUGG_VERSION",
            "JUGG_DOWNLOAD_URL",
            "JUGG_SHA256_URL",
            "JUGG_INSTALL_SKILLS",
            "JUGG_INSTALL_IDE",
            "JUGG_IDE_DIR",
            "JUGG_INCLUDE_IDEA",
        ):
            env.pop(key, None)
        env.update(extra_env)
        return subprocess.run(
            ["/bin/sh", str(INSTALL_SH), *args],
            env=env,
            text=True,
            capture_output=True,
            timeout=30,
        )

    def test_posix_script_passes_shell_syntax_check(self) -> None:
        self.assertTrue(INSTALL_SH.is_file(), f"Missing {INSTALL_SH}")
        proc = subprocess.run(["/bin/sh", "-n", str(INSTALL_SH)], text=True, capture_output=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_canary_channel_installs_and_forwards_install_skills_args(self) -> None:
        canary_zip = build_fake_plugin_zip("4.0.8-canary.20261218.30")
        canary_sha = hashlib.sha256(canary_zip).hexdigest()
        assets = {
            "/tencentmusic/jugg/releases/download/canary-nightly/jugg-canary-nightly.zip": canary_zip,
            "/tencentmusic/jugg/releases/download/canary-nightly/jugg-canary-nightly.zip.sha256": (
                f"{canary_sha}  jugg-canary-nightly.zip\n".encode("utf-8")
            ),
        }
        with _MockGitHubServer(latest_tag="4.0.8", assets=assets) as server:
            proc = self._run_install_sh(
                ["--channel", "canary", "--install-skills", "--agents", "claude,codex", "--no-hooks"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("canary-nightly", proc.stdout)
            self.assertIn("4.0.8-canary.20261218.30", proc.stdout)

        symlink_path = self.fake_home / ".local" / "bin" / "jugg"
        self.assertTrue(symlink_path.is_symlink())
        self.assertIn(
            f"-Duser.home={self.fake_home}",
            (self.fake_home / ".jugg" / "java_tool_options.txt").read_text(encoding="utf-8"),
        )
        self.assertEqual(
            (self.fake_home / ".jugg" / "install_skills_args.txt").read_text(encoding="utf-8").strip(),
            "--agents claude,codex --no-hooks",
        )
        self.assertIn(
            f"-Duser.home={self.fake_home}",
            (self.fake_home / ".jugg" / "install_skills_java_opts.txt").read_text(encoding="utf-8"),
        )

    def test_default_stable_channel_selects_latest_release(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.8-release")
        stable_sha = hashlib.sha256(stable_zip).hexdigest()
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.8/jugg-4.0.8-release.zip": stable_zip,
            "/tencentmusic/jugg/releases/download/4.0.8/jugg-4.0.8-release.zip.sha256": (
                f"{stable_sha}  jugg-4.0.8-release.zip\n".encode("utf-8")
            ),
        }
        with _MockGitHubServer(latest_tag="4.0.8", assets=assets) as server:
            proc = self._run_install_sh([], {"JUGG_GITHUB_BASE": server.base_url})
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("4.0.8-release", proc.stdout)
            self.assertIn("Next step: run 'jugg install-skills'", proc.stdout)
            self.assertFalse((self.fake_home / ".jugg" / "install_skills_args.txt").exists())

    def test_default_stable_channel_fails_when_latest_stable_is_below_4(self) -> None:
        with _MockGitHubServer(latest_tag="3.6.11", assets={}) as server:
            proc = self._run_install_sh(
                [],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("3.6.11", proc.stderr)
            self.assertIn("--channel canary", proc.stderr)

    def test_explicit_version_supports_v_prefixed_tag_and_rejects_old_major(self) -> None:
        stable_zip = build_fake_plugin_zip("4.1.0-release")
        assets = {
            "/tencentmusic/jugg/releases/download/v4.1.0/jugg-4.1.0-release.zip": stable_zip,
        }
        with _MockGitHubServer(latest_tag="3.6.11", assets=assets) as server:
            proc = self._run_install_sh(
                ["--version", "4.1.0", "--managed-by=external"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("4.1.0-release", proc.stdout)
            self.assertEqual(
                (self.fake_home / ".jugg" / "install_sh_args.txt").read_text(encoding="utf-8").strip(),
                "--managed-by=external",
            )

            old_proc = self._run_install_sh(
                ["--version", "3.6.11"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertNotEqual(old_proc.returncode, 0)
            self.assertIn("4.0+", old_proc.stderr)

    def test_sha256_mismatch_aborts_before_install(self) -> None:
        dev_zip = build_fake_plugin_zip("4.0.7-dev.20261217.110")
        assets = {
            "/tencentmusic/jugg/releases/download/dev-latest/jugg-dev.zip": dev_zip,
            "/tencentmusic/jugg/releases/download/dev-latest/jugg-dev.zip.sha256": (
                b"0000000000000000000000000000000000000000000000000000000000000000  jugg-dev.zip\n"
            ),
        }
        with _MockGitHubServer(latest_tag="3.6.11", assets=assets) as server:
            proc = self._run_install_sh(
                ["--channel", "dev"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("SHA-256", proc.stderr)
            self.assertFalse((self.fake_home / ".jugg" / "bin" / "jugg").exists())

    def test_piped_stdin_install_skills_without_trailing_args_succeeds(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.8-release")
        stable_sha = hashlib.sha256(stable_zip).hexdigest()
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.8/jugg-4.0.8-release.zip": stable_zip,
            "/tencentmusic/jugg/releases/download/4.0.8/jugg-4.0.8-release.zip.sha256": (
                f"{stable_sha}  jugg-4.0.8-release.zip\n".encode("utf-8")
            ),
        }
        with _MockGitHubServer(latest_tag="4.0.8", assets=assets) as server:
            env = os.environ.copy()
            env["HOME"] = str(self.fake_home)
            env["PATH"] = f"{self.fake_bin}:{env.get('PATH', '')}"
            env.pop("JAVA_HOME", None)
            env["JUGG_GITHUB_BASE"] = server.base_url
            proc = subprocess.run(
                ["/bin/sh", "-s", "--", "--install-skills"],
                input=INSTALL_SH.read_text(encoding="utf-8"),
                env=env,
                text=True,
                capture_output=True,
                timeout=30,
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("mock-install-skills-ok", proc.stdout)
            self.assertEqual(
                (self.fake_home / ".jugg" / "install_skills_args.txt").read_text(encoding="utf-8").strip(),
                "",
            )

    def test_non_release_tag_redirect_is_rejected_for_stable_channel(self) -> None:
        with _MockGitHubServer(
            latest_tag="3.6.11",
            assets={},
            latest_redirect_path="/portal/login",
        ) as server:
            proc = self._run_install_sh(
                ["--channel", "stable"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("failed to resolve latest stable release", proc.stderr)
            self.assertNotIn("login does not include", proc.stderr)

    def test_explicit_sha256_url_404_fails_instead_of_skipping(self) -> None:
        dev_zip = build_fake_plugin_zip("4.0.7-dev.20261217.111")
        assets = {
            "/tencentmusic/jugg/releases/download/dev-latest/jugg-dev.zip": dev_zip,
        }
        with _MockGitHubServer(latest_tag="3.6.11", assets=assets) as server:
            proc = self._run_install_sh(
                ["--channel", "dev"],
                {
                    "JUGG_GITHUB_BASE": server.base_url,
                    "JUGG_SHA256_URL": f"{server.base_url}/missing.sha256",
                },
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("required SHA-256 checksum", proc.stderr)
            self.assertFalse((self.fake_home / ".jugg" / "bin" / "jugg").exists())

    def test_missing_jugg_binary_after_bundle_install_fails(self) -> None:
        inner_buf = io.BytesIO()
        manifest = {
            "schemaVersion": 1,
            "targetVersion": "4.0.7-release",
            "jarFileNames": [],
            "jarSha256": {},
            "bootstrapFileNames": [],
            "bootstrapSha256": {},
        }
        with zipfile.ZipFile(inner_buf, "w", compression=zipfile.ZIP_DEFLATED) as inner:
            inner.writestr("standalone_bundle_manifest.json", json.dumps(manifest))
            inner.writestr("install.sh", "#!/bin/sh\nexit 0\n")
        outer_buf = io.BytesIO()
        with zipfile.ZipFile(outer_buf, "w", compression=zipfile.ZIP_DEFLATED) as outer:
            outer.writestr("jugg/standalone/jugg-standalone-4.0.7-release.zip", inner_buf.getvalue())
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.7/jugg-4.0.7-release.zip": outer_buf.getvalue(),
        }
        with _MockGitHubServer(latest_tag="4.0.7", assets=assets) as server:
            proc = self._run_install_sh(
                ["--install-skills"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("without creating executable", proc.stderr)

    def _expected_default_ide_dirs(self, vendor: str, data_dir: str) -> tuple[Path, Path]:
        if os.uname().sysname == "Darwin":
            config_dir = self.fake_home / "Library" / "Application Support" / vendor / data_dir
            plugins_dir = config_dir / "plugins"
            return config_dir, plugins_dir
        config_dir = self.fake_home / ".config" / vendor / data_dir
        plugins_dir = self.fake_home / ".local" / "share" / vendor / data_dir
        return config_dir, plugins_dir

    def test_install_ide_fresh_and_flag_ordering_with_install_skills(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        stable_sha = hashlib.sha256(stable_zip).hexdigest()
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip.sha256": (
                f"{stable_sha}  jugg-4.0.9-release.zip\n".encode("utf-8")
            ),
        }
        ide_config_dir = self.temp_dir / "ide_config"
        ide_plugins_dir = ide_config_dir / "plugins"
        ide_plugins_dir.mkdir(parents=True)
        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                [
                    "--install-skills",
                    "--agents",
                    "claude,codex",
                    "--install-ide",
                    "--ide-dir",
                    str(ide_plugins_dir),
                ],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("IDE plugin installation summary", proc.stdout)
            self.assertIn("installed", proc.stdout)

        self.assertEqual(
            (self.fake_home / ".jugg" / "install_skills_args.txt").read_text(encoding="utf-8").strip(),
            "--agents claude,codex",
        )
        self.assertTrue((ide_plugins_dir / "jugg" / "lib" / "shared.jar").is_file())
        self.assertTrue((ide_plugins_dir / "jugg" / "standalone" / "jugg-standalone-4.0.9-release.zip").is_file())
        self.assertEqual(list(ide_plugins_dir.glob(".jugg-install-tmp-*")), [])

    def test_install_ide_updates_stopped_ide_atomically_and_warns_if_disabled(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
        }
        ide_config_dir = self.temp_dir / "stopped_ide"
        ide_plugins_dir = ide_config_dir / "plugins"
        old_jugg_lib = ide_plugins_dir / "jugg" / "lib"
        old_jugg_lib.mkdir(parents=True)
        (old_jugg_lib / "stale-old.jar").write_bytes(b"old")
        # Stale lock file pointing to a dead PID should not falsely mark the IDE as running.
        (ide_config_dir / ".lock").write_text("99999999\n", encoding="utf-8")
        (ide_config_dir / "disabled_plugins.txt").write_text("com.sickworm.jugg\n", encoding="utf-8")

        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                ["--install-ide", "--ide-dir", str(ide_plugins_dir)],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("updated", proc.stdout)
            self.assertIn("disabled_plugins.txt", proc.stdout + proc.stderr)

        self.assertFalse((ide_plugins_dir / "jugg" / "lib" / "stale-old.jar").exists())
        self.assertTrue((ide_plugins_dir / "jugg" / "lib" / "shared.jar").is_file())
        self.assertEqual(list(ide_plugins_dir.glob(".jugg-backup-*")), [])

    def test_install_ide_skips_running_ide_with_existing_plugin_and_saves_zip(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
        }
        ide_config_dir = self.temp_dir / "running_ide_existing"
        ide_plugins_dir = ide_config_dir / "plugins"
        old_jugg_lib = ide_plugins_dir / "jugg" / "lib"
        old_jugg_lib.mkdir(parents=True)
        (old_jugg_lib / "active-old.jar").write_bytes(b"in-use")
        (ide_config_dir / ".lock").write_text(f"{os.getpid()}\n", encoding="utf-8")

        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                ["--install-ide", "--ide-dir", str(ide_plugins_dir)],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("skipped", proc.stdout)
            self.assertIn("running", proc.stdout.lower())

        self.assertTrue((ide_plugins_dir / "jugg" / "lib" / "active-old.jar").is_file())
        self.assertFalse((ide_plugins_dir / "jugg" / "lib" / "shared.jar").exists())
        saved_zip = self.fake_home / ".jugg" / "downloads" / "jugg-4.0.9-release.zip"
        self.assertTrue(saved_zip.is_file(), f"Expected saved zip at {saved_zip}")
        self.assertEqual(
            hashlib.sha256(saved_zip.read_bytes()).hexdigest(),
            hashlib.sha256(stable_zip).hexdigest(),
        )

    def test_install_ide_fresh_install_allowed_when_ide_is_running(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
        }
        ide_config_dir = self.temp_dir / "running_ide_fresh"
        ide_plugins_dir = ide_config_dir / "plugins"
        ide_plugins_dir.mkdir(parents=True)
        (ide_config_dir / ".lock").write_text(f"{os.getpid()}\n", encoding="utf-8")

        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                ["--install-ide", "--ide-dir", str(ide_plugins_dir)],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("installed", proc.stdout)
            self.assertIn("restart required", proc.stdout.lower())

        self.assertTrue((ide_plugins_dir / "jugg" / "lib" / "shared.jar").is_file())

    def test_install_ide_resolves_app_bundle_custom_plugins_path_and_since_build(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
        }
        compatible_app = self.temp_dir / "Android Studio Custom.app"
        compatible_res = compatible_app / "Contents" / "Resources"
        compatible_res.mkdir(parents=True)
        (compatible_res / "product-info.json").write_text(
            json.dumps(
                {
                    "name": "Android Studio",
                    "productCode": "AI",
                    "productVendor": "Google",
                    "dataDirectoryName": "AndroidStudio2026.9.1",
                    "buildNumber": "262.10968.63",
                }
            ),
            encoding="utf-8",
        )
        config_dir, _ = self._expected_default_ide_dirs("Google", "AndroidStudio2026.9.1")
        config_dir.mkdir(parents=True)
        custom_plugins_dir = self.temp_dir / "custom_plugins"
        (config_dir / "idea.properties").write_text(
            f"idea.plugins.path={custom_plugins_dir.as_posix()}\n",
            encoding="utf-8",
        )

        old_app = self.temp_dir / "Android Studio Old.app"
        old_res = old_app / "Contents" / "Resources"
        old_res.mkdir(parents=True)
        (old_res / "product-info.json").write_text(
            json.dumps(
                {
                    "name": "Android Studio",
                    "productCode": "AI",
                    "productVendor": "Google",
                    "dataDirectoryName": "AndroidStudio2020.3",
                    "buildNumber": "203.7717.56",
                }
            ),
            encoding="utf-8",
        )

        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                [
                    "--install-ide",
                    "--ide-dir",
                    str(compatible_app),
                    "--ide-dir",
                    str(old_app),
                ],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("AndroidStudio2026.9.1", proc.stdout)
            self.assertIn("incompatible", proc.stdout.lower())

        self.assertTrue((custom_plugins_dir / "jugg" / "lib" / "shared.jar").is_file())
        _, old_plugins_dir = self._expected_default_ide_dirs("Google", "AndroidStudio2020.3")
        self.assertFalse((old_plugins_dir / "jugg").exists())

    def test_install_ide_auto_discovers_user_android_studio_without_ide_dir(self) -> None:
        stable_zip = build_fake_plugin_zip("4.0.9-release")
        assets = {
            "/tencentmusic/jugg/releases/download/4.0.9/jugg-4.0.9-release.zip": stable_zip,
        }
        if os.uname().sysname == "Darwin":
            app_root = self.fake_home / "Applications" / "Android Studio Auto.app"
            product_info_path = app_root / "Contents" / "Resources" / "product-info.json"
        else:
            app_root = self.fake_home / "android-studio-auto"
            product_info_path = app_root / "product-info.json"
        product_info_path.parent.mkdir(parents=True)
        product_info_path.write_text(
            json.dumps(
                {
                    "name": "Android Studio",
                    "productCode": "AI",
                    "productVendor": "Google",
                    "dataDirectoryName": "AndroidStudio2026.9.2",
                    "buildNumber": "262.10968.63",
                }
            ),
            encoding="utf-8",
        )
        config_dir, plugins_dir = self._expected_default_ide_dirs("Google", "AndroidStudio2026.9.2")
        config_dir.mkdir(parents=True)

        with _MockGitHubServer(latest_tag="4.0.9", assets=assets) as server:
            proc = self._run_install_sh(
                ["--install-ide"],
                {"JUGG_GITHUB_BASE": server.base_url},
            )
            self.assertEqual(proc.returncode, 0, f"stdout:\n{proc.stdout}\nstderr:\n{proc.stderr}")
            self.assertIn("AndroidStudio2026.9.2", proc.stdout)
            self.assertIn("installed", proc.stdout)

        self.assertTrue((plugins_dir / "jugg" / "lib" / "shared.jar").is_file())

    def test_powershell_script_has_matching_channel_and_verification_contract(self) -> None:
        self.assertTrue(INSTALL_PS1.is_file(), f"Missing {INSTALL_PS1}")
        content = INSTALL_PS1.read_text(encoding="utf-8")
        for required_token in (
            "SecurityProtocolType]::Tls12",
            "WindowsApps",
            "ProgressPreference",
            "/releases/tag/",
            "JUGG_GITHUB_BASE",
            "JUGG_CHANNEL",
            "JUGG_VERSION",
            "JUGG_INSTALL_SKILLS",
            "JUGG_INSTALL_IDE",
            "JUGG_IDE_DIR",
            "JUGG_INCLUDE_IDEA",
            "releases/latest",
            "canary-nightly/jugg-canary-nightly.zip",
            "dev-latest/jugg-dev.zip",
            "standalone_bundle_manifest.json",
            "product-info.json",
            "disabled_plugins.txt",
            "install.cmd",
            "install-skills",
        ):
            self.assertIn(required_token, content, f"Missing expected token in install.ps1: {required_token}")


if __name__ == "__main__":
    unittest.main()
