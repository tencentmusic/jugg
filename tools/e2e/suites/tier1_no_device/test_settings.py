"""Tier 1 E2E tests for global `jugg settings` CLI/MCP operations and guards."""

from __future__ import annotations

import json
from typing import Any, Optional
import unittest

from tools.e2e.harness import E2eTestCase, IsolatedWorker, JuggClient, get_runtime_context


class TestSettingsE2e(E2eTestCase):
    """Verify `jugg settings` list/get/set/reset, persistence, confirmation, redaction, and guards."""

    worker: Optional[IsolatedWorker] = None
    client: Optional[JuggClient] = None

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls.worker = IsolatedWorker(ctx=get_runtime_context(), name="tier1_settings")
        cls.client = JuggClient(cls.worker)

    @classmethod
    def tearDownClass(cls) -> None:
        try:
            if cls.worker is not None:
                try:
                    cls.worker.stop(timeout=30)
                finally:
                    cls.worker.close()
        finally:
            cls.worker = None
            cls.client = None
            super().tearDownClass()

    def setUp(self) -> None:
        super().setUp()
        assert self.worker is not None and self.client is not None
        # Register shared worker for failure artifact collection without closing it between tests.
        self._e2e_workers.append(self.worker)

    def _get_value(self, key: str, timeout: int = 90) -> Any:
        assert self.client is not None
        res = self.client.settings("get", key, timeout=timeout)
        self.assert_cli_ok(res, f"settings get {key}")
        self.assertEqual(res.data.get("key"), key)
        return res.data.get("value")

    def _assert_settings_error(self, *args: str, expected_code: Optional[str] = None, **kwargs: Any):
        assert self.client is not None
        res = self.client.settings(*args, timeout=30, **kwargs)
        self.assertNotEqual(
            res.returncode,
            0,
            f"Expected `settings {' '.join(args)}` to fail, got rc=0 stdout={res.stdout!r}",
        )
        if expected_code is not None:
            self.assertEqual(
                res.error_code,
                expected_code,
                f"Expected errorCode={expected_code!r}, got {res.error_code!r} (stdout={res.stdout!r})",
            )
        return res

    def test_settings_default_and_list_items_shape(self) -> None:
        assert self.client is not None

        no_args_res = self.client.settings(timeout=90)
        self.assert_cli_ok(no_args_res, "settings (no args -> list)")

        list_res = self.client.settings("list", timeout=30)
        self.assert_cli_ok(list_res, "settings list")

        for label, result in (("no-args", no_args_res), ("list", list_res)):
            items = result.data.get("items")
            self.assertIsInstance(items, list, f"{label} items must be a list")
            self.assertGreater(len(items), 0, f"{label} items must not be empty")
            for item in items:
                self.assertIsInstance(item, dict)
                self.assertIn("key", item)
                self.assertIn("value", item)
                self.assertIn("description", item)
                self.assertIsInstance(item["key"], str)
                self.assertIsInstance(item["description"], str)
                self.assertTrue(bool(item["description"].strip()))

        keys_default = [item["key"] for item in no_args_res.data["items"]]
        keys_list = [item["key"] for item in list_res.data["items"]]
        self.assertEqual(keys_default, keys_list)
        for required_key in (
            "compileOnSave",
            "serverUrl",
            "isEnableBackupClasspath",
            "isEmbeddedToApk",
            "maxCompileSourceModules",
            "defaultCompileSettings",
            "isEnableInjectGradleCompile",
        ):
            self.assertIn(required_key, keys_list)

    def test_compile_on_save_set_persistence_and_reset(self) -> None:
        assert self.worker is not None and self.client is not None
        self.addCleanup(lambda: self.client and self.client.settings("reset", "compileOnSave", timeout=60))

        self.assertIs(self._get_value("compileOnSave"), False)

        # Toggle to non-default true so daemon restart genuinely verifies disk persistence.
        set_true = self.client.settings("set", "compileOnSave", "true", timeout=30)
        self.assert_cli_ok(set_true, "settings set compileOnSave true")
        self.assertIs(set_true.data.get("value"), True)
        self.assertIs(set_true.data.get("changed"), True)

        stop_res = self.worker.stop(timeout=30)
        self.assertEqual(stop_res.returncode, 0, f"stop failed: {stop_res.stderr}")
        self.assertEqual(self.worker.list_active_lease_pids(), [])

        # Restart daemon via settings get and confirm persisted value survived restart.
        self.assertIs(self._get_value("compileOnSave", timeout=90), True)

        # Set explicitly to false and verify persistence across restart as well.
        set_false = self.client.settings("set", "compileOnSave", "false", timeout=30)
        self.assert_cli_ok(set_false, "settings set compileOnSave false")
        self.assertIs(set_false.data.get("value"), False)
        self.assertIs(self._get_value("compileOnSave"), False)

        # Flip back to true and verify reset restores the default (false).
        self.assert_cli_ok(
            self.client.settings("set", "compileOnSave", "true", timeout=30),
            "settings set compileOnSave true before reset",
        )
        reset_res = self.client.settings("reset", "compileOnSave", timeout=30)
        self.assert_cli_ok(reset_res, "settings reset compileOnSave")
        self.assertIs(reset_res.data.get("value"), False)
        self.assertIs(self._get_value("compileOnSave"), False)

    def test_nullable_server_url_confirmation_persistence_and_reset(self) -> None:
        assert self.worker is not None and self.client is not None

        def _restore_server_fields() -> None:
            assert self.worker is not None
            if self.client is not None and self.worker.list_active_lease_pids():
                try:
                    res = self.client.settings("reset", "serverUrl", timeout=30)
                    if res.ok:
                        return
                except Exception:
                    pass
            if self.worker.settings_file.is_file():
                try:
                    raw = json.loads(self.worker.settings_file.read_text(encoding="utf-8"))
                    if isinstance(raw, dict):
                        raw.pop("serverUrl", None)
                        raw.pop("serverExpireTimeMill", None)
                        raw.pop("inheritedServerRulesJson", None)
                        self.worker.settings_file.write_text(json.dumps(raw), encoding="utf-8")
                except (OSError, ValueError):
                    pass

        self.addCleanup(_restore_server_fields)

        # Default serverUrl is None/null and serverExpireTimeMill is 0.
        self.assertIsNone(self._get_value("serverUrl"))
        self.assertEqual(self._get_value("serverExpireTimeMill"), 0)

        # Setting a custom serverUrl requires explicit confirmation.
        self._assert_settings_error(
            "set",
            "serverUrl",
            "http://127.0.0.1:18080",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIsNone(self._get_value("serverUrl"))

        # Confirming persists the custom URL and marks serverExpireTimeMill = -1.
        set_url = self.client.settings(
            "set",
            "serverUrl",
            "http://127.0.0.1:18080",
            "--confirm",
            "true",
            timeout=30,
        )
        self.assert_cli_ok(set_url, "settings set serverUrl with --confirm true")
        self.assertEqual(set_url.data.get("value"), "http://127.0.0.1:18080")
        self.assertEqual(self._get_value("serverUrl"), "http://127.0.0.1:18080")
        self.assertEqual(self._get_value("serverExpireTimeMill"), -1)

        # Verify persistence across daemon stop + restart.
        stop_res = self.worker.stop(timeout=30)
        self.assertEqual(stop_res.returncode, 0, f"stop failed: {stop_res.stderr}")
        self.assertEqual(self.worker.list_active_lease_pids(), [])
        self.assertEqual(self._get_value("serverUrl", timeout=90), "http://127.0.0.1:18080")
        self.assertEqual(self._get_value("serverExpireTimeMill"), -1)

        # Setting serverUrl to null leaves custom server mode (serverExpireTimeMill >= 0).
        # Note: JuggServerChooser.automaticSettings() keeps the previous snapshot URL when no
        # embedded automatic server is reachable (serverExpireTimeMill == 0), and replaces it
        # with the selected URL when an automatic server is available (serverExpireTimeMill > 0).
        set_null = self.client.settings("set", "serverUrl", "null", timeout=30)
        self.assert_cli_ok(set_null, "settings set serverUrl null")
        self.assertIs(set_null.data.get("changed"), True)
        expire_after_null = self._get_value("serverExpireTimeMill")
        self.assertIsInstance(expire_after_null, int)
        self.assertGreaterEqual(expire_after_null, 0)
        url_after_null = self._get_value("serverUrl")
        if expire_after_null > 0:
            self.assertNotEqual(url_after_null, "http://127.0.0.1:18080")
        else:
            self.assertIn(url_after_null, (None, "http://127.0.0.1:18080"))

        # Re-set a custom URL with --confirm true so `reset serverUrl` is genuinely exercised
        # from an active custom-server state rather than an already-automatic state.
        second_custom_url = "http://127.0.0.1:18081"
        set_url_again = self.client.settings(
            "set",
            "serverUrl",
            second_custom_url,
            "--confirm",
            "true",
            timeout=30,
        )
        self.assert_cli_ok(set_url_again, "settings set second custom serverUrl before reset")
        self.assertEqual(self._get_value("serverUrl"), second_custom_url)
        self.assertEqual(self._get_value("serverExpireTimeMill"), -1)

        reset_res = self.client.settings("reset", "serverUrl", timeout=30)
        self.assert_cli_ok(reset_res, "settings reset serverUrl")
        self.assertIs(reset_res.data.get("changed"), True)
        expire_after_reset = self._get_value("serverExpireTimeMill")
        self.assertIsInstance(expire_after_reset, int)
        self.assertGreaterEqual(expire_after_reset, 0)
        url_after_reset = self._get_value("serverUrl")
        if expire_after_reset > 0:
            self.assertNotEqual(url_after_reset, second_custom_url)
        else:
            self.assertIn(url_after_reset, (None, second_custom_url))

    def test_confirmation_gate_for_backup_classpath_and_embedded_to_apk(self) -> None:
        assert self.client is not None
        self.addCleanup(
            lambda: self.client
            and self.client.settings("reset", "isEnableBackupClasspath", "--confirm", "true", timeout=30)
        )
        self.addCleanup(
            lambda: self.client and self.client.settings("reset", "isEmbeddedToApk", timeout=30)
        )

        # 1. isEnableBackupClasspath: requires confirmation without --confirm and with --confirm false.
        self.assertIs(self._get_value("isEnableBackupClasspath"), False)
        no_confirm_backup = self._assert_settings_error(
            "set",
            "isEnableBackupClasspath",
            "true",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIn("confirmation", no_confirm_backup.data)
        self.assertIs(self._get_value("isEnableBackupClasspath"), False)

        self._assert_settings_error(
            "set",
            "isEnableBackupClasspath",
            "true",
            "--confirm",
            "false",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIs(self._get_value("isEnableBackupClasspath"), False)

        confirm_backup = self.client.settings(
            "set", "isEnableBackupClasspath", "true", "--confirm", "true", timeout=30
        )
        self.assert_cli_ok(confirm_backup, "set isEnableBackupClasspath --confirm true")
        self.assertIs(confirm_backup.data.get("value"), True)
        self.assertIs(self._get_value("isEnableBackupClasspath"), True)

        # Resetting isEnableBackupClasspath also requires confirmation.
        self._assert_settings_error(
            "reset",
            "isEnableBackupClasspath",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIs(self._get_value("isEnableBackupClasspath"), True)

        reset_backup = self.client.settings(
            "reset", "isEnableBackupClasspath", "--confirm", "true", timeout=30
        )
        self.assert_cli_ok(reset_backup, "reset isEnableBackupClasspath --confirm true")
        self.assertIs(reset_backup.data.get("value"), False)
        self.assertIs(self._get_value("isEnableBackupClasspath"), False)

        # 2. isEmbeddedToApk: enabling requires confirmation; reset restores default.
        self.assertIs(self._get_value("isEmbeddedToApk"), False)
        self._assert_settings_error(
            "set",
            "isEmbeddedToApk",
            "true",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIs(self._get_value("isEmbeddedToApk"), False)

        self._assert_settings_error(
            "set",
            "isEmbeddedToApk",
            "true",
            "--confirm",
            "false",
            expected_code="CONFIRMATION_REQUIRED",
        )
        self.assertIs(self._get_value("isEmbeddedToApk"), False)

        confirm_embed = self.client.settings(
            "set", "isEmbeddedToApk", "true", "--confirm", "true", timeout=30
        )
        self.assert_cli_ok(confirm_embed, "set isEmbeddedToApk --confirm true")
        self.assertIs(confirm_embed.data.get("value"), True)
        self.assertIs(self._get_value("isEmbeddedToApk"), True)

        reset_embed = self.client.settings("reset", "isEmbeddedToApk", timeout=30)
        self.assert_cli_ok(reset_embed, "reset isEmbeddedToApk")
        self.assertIs(reset_embed.data.get("value"), False)
        self.assertIs(self._get_value("isEmbeddedToApk"), False)

    def test_secret_redaction_in_default_compile_settings(self) -> None:
        assert self.client is not None
        self.addCleanup(
            lambda: self.client and self.client.settings("reset", "defaultCompileSettings", timeout=30)
        )

        secret_password = "e2e-ssh-secret-password-98765"
        secret_env = "JUGG_SECRET_TOKEN=super-private-value-43210"
        payload = json.dumps({
            "remoteSshPassword": secret_password,
            "environmentVariables": secret_env,
        })

        set_res = self.client.settings("set", "defaultCompileSettings", payload, timeout=30)
        self.assert_cli_ok(set_res, "set defaultCompileSettings with secrets")
        self.assertNotIn(secret_password, set_res.stdout + set_res.stderr)
        self.assertNotIn(secret_env, set_res.stdout + set_res.stderr)
        set_val = set_res.data.get("value", {})
        self.assertEqual(set_val.get("remoteSshPassword"), "<redacted>")
        self.assertEqual(set_val.get("environmentVariables"), "<redacted>")

        # Subsequent `get` must show <redacted> and never expose raw secrets.
        get_res = self.client.settings("get", "defaultCompileSettings", timeout=30)
        self.assert_cli_ok(get_res, "get defaultCompileSettings")
        self.assertNotIn(secret_password, get_res.stdout + get_res.stderr)
        self.assertNotIn(secret_env, get_res.stdout + get_res.stderr)
        get_val = get_res.data.get("value", {})
        self.assertEqual(get_val.get("remoteSshPassword"), "<redacted>")
        self.assertEqual(get_val.get("environmentVariables"), "<redacted>")

        # Subsequent `list` must also redact secrets.
        list_res = self.client.settings("list", timeout=30)
        self.assert_cli_ok(list_res, "list settings with redacted secrets")
        self.assertNotIn(secret_password, list_res.stdout + list_res.stderr)
        self.assertNotIn(secret_env, list_res.stdout + list_res.stderr)
        matched = [
            item for item in list_res.data.get("items", [])
            if item.get("key") == "defaultCompileSettings"
        ]
        self.assertEqual(len(matched), 1)
        self.assertEqual(matched[0]["value"].get("remoteSshPassword"), "<redacted>")
        self.assertEqual(matched[0]["value"].get("environmentVariables"), "<redacted>")

        # Writing `<redacted>` back must fail with non-zero exit code and preserve existing secrets.
        self._assert_settings_error(
            "set",
            "defaultCompileSettings",
            json.dumps({"remoteSshPassword": "<redacted>"}),
            expected_code="INVALID_PARAMS",
        )
        self._assert_settings_error(
            "set",
            "defaultCompileSettings",
            json.dumps({"environmentVariables": "<redacted>"}),
            expected_code="INVALID_PARAMS",
        )

        after_invalid = self._get_value("defaultCompileSettings")
        self.assertEqual(after_invalid.get("remoteSshPassword"), "<redacted>")
        self.assertEqual(after_invalid.get("environmentVariables"), "<redacted>")

        # Reset restores default secrets (empty password, null environmentVariables).
        reset_res = self.client.settings("reset", "defaultCompileSettings", timeout=30)
        self.assert_cli_ok(reset_res, "reset defaultCompileSettings")
        reset_val = reset_res.data.get("value", {})
        self.assertEqual(reset_val.get("remoteSshPassword"), "")
        self.assertIsNone(reset_val.get("environmentVariables"))

    def test_invalid_inputs_and_cli_guards_preserve_settings(self) -> None:
        assert self.worker is not None and self.client is not None
        self.addCleanup(
            lambda: self.client and self.client.settings("reset", "maxCompileSourceModules", timeout=30)
        )

        # Write a sentinel value so we can verify none of the rejected operations mutate settings.json.
        set_sentinel = self.client.settings("set", "maxCompileSourceModules", "33", timeout=30)
        self.assert_cli_ok(set_sentinel, "set sentinel maxCompileSourceModules=33")
        self.assertEqual(self._get_value("maxCompileSourceModules"), 33)
        self.assertTrue(self.worker.settings_file.is_file())
        snapshot_before = self.worker.settings_file.read_text(encoding="utf-8")

        # 1. Unknown setting key.
        self._assert_settings_error("get", "nonExistentSettingKey", expected_code="INVALID_PARAMS")
        self._assert_settings_error("set", "nonExistentSettingKey", "true", expected_code="INVALID_PARAMS")

        # 2. Read-only setting key.
        self._assert_settings_error("set", "isEnableInjectGradleCompile", "false", expected_code="INVALID_PARAMS")
        self._assert_settings_error("reset", "isEnableInjectGradleCompile", expected_code="INVALID_PARAMS")

        # 3. Invalid boolean values.
        self._assert_settings_error("set", "compileOnSave", "TRUE", expected_code="INVALID_PARAMS")
        self._assert_settings_error("set", "compileOnSave", "1", expected_code="INVALID_PARAMS")

        # 4. Invalid positive integer values for maxCompileSourceModules.
        self._assert_settings_error("set", "maxCompileSourceModules", "0", expected_code="INVALID_PARAMS")
        self._assert_settings_error("set", "maxCompileSourceModules", "-5", expected_code="INVALID_PARAMS")
        self._assert_settings_error("set", "maxCompileSourceModules", "notAnInt", expected_code="INVALID_PARAMS")

        # 5. Malformed JSON for defaultCompileSettings.
        self._assert_settings_error("set", "defaultCompileSettings", "{not-valid-json", expected_code="INVALID_PARAMS")

        # 6. CLI guards: settings rejects --serial and --if-compiling.
        serial_res = self.client.settings("list", serial="emulator-5554", timeout=30)
        self.assertNotEqual(serial_res.returncode, 0, "settings with --serial must fail")
        self.assertIn("--serial", serial_res.stderr)

        if_compiling_res = self.client.settings("list", if_compiling="interrupt", timeout=30)
        self.assertNotEqual(if_compiling_res.returncode, 0, "settings with --if-compiling must fail")
        self.assertIn("--if-compiling", if_compiling_res.stderr)

        # Existing settings must remain completely unchanged.
        self.assertEqual(self._get_value("maxCompileSourceModules"), 33)
        self.assertEqual(self.worker.settings_file.read_text(encoding="utf-8"), snapshot_before)


if __name__ == "__main__":
    unittest.main()
