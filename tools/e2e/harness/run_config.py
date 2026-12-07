"""Helper for reading and writing Jugg CliRunConfiguration schema v1 files."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import time
from typing import Any, Optional, Union
import uuid

SCHEMA_VERSION = 1

_KNOWN_FIELDS = frozenset({
    "schemaVersion",
    "id",
    "name",
    "generatedBy",
    "generatedAt",
    "moduleName",
    "variant",
    "buildTarget",
    "compileCommand",
    "outputApkName",
    "isRemoteCompile",
    "isSyncAllProjects",
    "remoteSshUser",
    "remoteSshPassword",
    "remoteSshIp",
    "remoteSshPort",
    "localToRemoteIftConfigName",
    "localToRemoteSyncPath",
    "remoteSyncPath",
    "remoteToLocalIftConfigName",
    "remoteToLocalSyncPath",
    "httpProxyIp",
    "httpProxyPort",
    "syncMode",
    "environmentVariables",
    "remoteSyncExcludePatterns",
    "isRemoteSyncExcludePatternsCustomized",
    "enableCustomApkInstallScript",
    "customApkInstallScript",
    "enableCustomApkSignScript",
    "customApkSignScript",
})


def _upper_camel(text: str) -> str:
    if not text:
        return text
    return text[0].upper() + text[1:]


def _variant_output_dir(variant: str) -> str:
    match = re.match(r"^(.*?)(Debug|Release)$", variant)
    if match:
        flavor = match.group(1)
        build_type = match.group(2).lower()
        return f"{flavor}/{build_type}" if flavor else build_type
    return variant


def _atomic_write_json(target: Path, payload: dict[str, Any]) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp_file = target.parent / f".{target.name}.{uuid.uuid4().hex}.tmp"
    try:
        tmp_file.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
        os.replace(str(tmp_file), str(target))
    finally:
        if tmp_file.exists():
            try:
                tmp_file.unlink()
            except OSError:
                pass


class CliRunConfigurationHelper:
    """Read/write helper for ``build/jugg/config/run_configurations/`` (schema v1)."""

    SCHEMA_VERSION = SCHEMA_VERSION

    def __init__(self, project_dir: Union[Path, str]) -> None:
        self.project_dir = Path(project_dir).resolve()
        self.config_dir = self.project_dir / "build" / "jugg" / "config"
        self.run_configurations_dir = self.config_dir / "run_configurations"
        self.current_pointer_file = self.config_dir / "current_run_configuration.json"

    @staticmethod
    def default_config(
        *,
        module_name: str = "app",
        variant: str = "debug",
        build_target: str = "APP",
        compile_command: Optional[str] = None,
        output_apk_name: Optional[str] = None,
        config_id: Optional[str] = None,
        name: Optional[str] = None,
        generated_by: str = "e2e-harness",
    ) -> dict[str, Any]:
        """Return a complete CliRunConfiguration schema v1 dictionary with exact defaults."""
        resolved_id = str(uuid.UUID(config_id)) if config_id is not None else str(uuid.uuid4())
        cap_variant = _upper_camel(variant)
        module_prefix = f":{module_name.replace('.', ':')}:" if module_name else ""
        if compile_command is None:
            if build_target == "ANDROID_TEST":
                compile_command = (
                    f"./gradlew {module_prefix}assemble{cap_variant} "
                    f"{module_prefix}assemble{cap_variant}AndroidTest"
                )
            else:
                compile_command = f"./gradlew {module_prefix}assemble{cap_variant}"
        if output_apk_name is None:
            module_dir = f"{module_name.replace('.', '/')}/" if module_name else ""
            output_apk_name = f"{module_dir}build/outputs/apk/{_variant_output_dir(variant)}/*.apk"

        return {
            "schemaVersion": SCHEMA_VERSION,
            "id": resolved_id,
            "name": name if name is not None else f"{module_name} {variant}",
            "generatedBy": generated_by,
            "generatedAt": int(time.time() * 1000),
            "moduleName": module_name,
            "variant": variant,
            "buildTarget": build_target,
            "compileCommand": compile_command,
            "outputApkName": output_apk_name,
            "isRemoteCompile": False,
            "isSyncAllProjects": False,
            "remoteSshUser": "",
            "remoteSshPassword": "",
            "remoteSshIp": "",
            "remoteSshPort": 0,
            "localToRemoteIftConfigName": "",
            "localToRemoteSyncPath": "",
            "remoteSyncPath": "",
            "remoteToLocalIftConfigName": "",
            "remoteToLocalSyncPath": "",
            "httpProxyIp": "",
            "httpProxyPort": 0,
            "syncMode": "iFt",
            "environmentVariables": "",
            "remoteSyncExcludePatterns": "",
            "isRemoteSyncExcludePatternsCustomized": False,
            "enableCustomApkInstallScript": False,
            "customApkInstallScript": "",
            "enableCustomApkSignScript": False,
            "customApkSignScript": "",
        }

    def load_pointer(self) -> Optional[str]:
        """Read ``current_run_configuration.json`` and return the selected UUID, or None."""
        if not self.current_pointer_file.is_file():
            return None
        payload = json.loads(self.current_pointer_file.read_text(encoding="utf-8"))
        if payload.get("schemaVersion") != SCHEMA_VERSION:
            raise ValueError(
                f"Unsupported run configuration pointer schema: {payload.get('schemaVersion')}"
            )
        config_id = payload.get("configId")
        if not isinstance(config_id, str):
            raise ValueError("Missing configId in current_run_configuration.json")
        uuid.UUID(config_id)
        return config_id

    def load_by_id(self, config_id: str) -> Optional[dict[str, Any]]:
        """Load one configuration JSON by UUID, or return None if absent."""
        uuid.UUID(config_id)
        config_file = self.run_configurations_dir / f"{config_id}.json"
        if not config_file.is_file():
            return None
        payload = json.loads(config_file.read_text(encoding="utf-8"))
        if payload.get("schemaVersion") != SCHEMA_VERSION:
            raise ValueError(
                f"Unsupported run configuration schema: {payload.get('schemaVersion')}"
            )
        uuid.UUID(payload["id"])
        return payload

    def load_current(self) -> Optional[dict[str, Any]]:
        """Load the currently selected CliRunConfiguration, or None if not initialized."""
        config_id = self.load_pointer()
        if config_id is None:
            return None
        return self.load_by_id(config_id)

    def save_and_select(self, config_dict: dict[str, Any]) -> dict[str, Any]:
        """Validate, normalize, save ``<uuid>.json``, and point current_run_configuration.json at it."""
        unknown = sorted(k for k in config_dict if k not in _KNOWN_FIELDS)
        if unknown:
            raise ValueError(f"Unknown CliRunConfiguration field(s): {', '.join(unknown)}")

        merged = self.default_config()
        merged.update(config_dict)
        merged["schemaVersion"] = SCHEMA_VERSION
        merged["id"] = str(uuid.UUID(str(merged["id"])))
        if merged["buildTarget"] not in ("APP", "ANDROID_TEST"):
            raise ValueError(f"Invalid buildTarget: {merged['buildTarget']!r}")
        if not isinstance(merged["generatedAt"], int):
            merged["generatedAt"] = int(time.time() * 1000)

        config_id = merged["id"]
        target_file = self.run_configurations_dir / f"{config_id}.json"
        _atomic_write_json(target_file, merged)
        _atomic_write_json(
            self.current_pointer_file,
            {"schemaVersion": SCHEMA_VERSION, "configId": config_id},
        )
        return merged

    def update_current(self, **fields: Any) -> dict[str, Any]:
        """Patch fields on the current run configuration (creating a default if missing)."""
        current = self.load_current()
        if current is None:
            current = self.default_config()
        current.update(fields)
        current["generatedAt"] = int(time.time() * 1000)
        return self.save_and_select(current)

    def switch_to_android_test(
        self,
        *,
        module_name: str = "app",
        variant: str = "debug",
        compile_command: Optional[str] = None,
        output_apk_name: Optional[str] = None,
    ) -> dict[str, Any]:
        """Switch the active configuration to ``BuildTarget.ANDROID_TEST``."""
        template = self.default_config(
            module_name=module_name,
            variant=variant,
            build_target="ANDROID_TEST",
            compile_command=compile_command,
            output_apk_name=output_apk_name,
            name=f"{module_name} {variant} androidTest",
        )
        current = self.load_current()
        if current is not None:
            template["id"] = current["id"]
        return self.save_and_select(template)

    def switch_to_release(
        self,
        *,
        module_name: str = "app",
        variant: str = "release",
        compile_command: Optional[str] = None,
        output_apk_name: Optional[str] = None,
    ) -> dict[str, Any]:
        """Switch the active configuration to the release APP variant."""
        template = self.default_config(
            module_name=module_name,
            variant=variant,
            build_target="APP",
            compile_command=compile_command,
            output_apk_name=output_apk_name,
            name=f"{module_name} {variant}",
        )
        current = self.load_current()
        if current is not None:
            template["id"] = current["id"]
        return self.save_and_select(template)

    def configure_custom_sign_script(
        self,
        script_path: Union[str, Path],
        *,
        enabled: bool = True,
    ) -> dict[str, Any]:
        """Enable or disable the project-local custom APK signing script."""
        return self.update_current(
            enableCustomApkSignScript=enabled,
            customApkSignScript=str(script_path),
        )

    def configure_custom_install_script(
        self,
        script_path: Union[str, Path],
        *,
        enabled: bool = True,
    ) -> dict[str, Any]:
        """Enable or disable the project-local custom APK installation script."""
        return self.update_current(
            enableCustomApkInstallScript=enabled,
            customApkInstallScript=str(script_path),
        )

    def configure_remote_ssh(
        self,
        *,
        host: str,
        user: str,
        port: int = 22,
        password: str = "",
        remote_sync_path: str = "",
        local_to_remote_sync_path: str = "",
        remote_to_local_sync_path: str = "",
        sync_mode: str = "rsync",
        enabled: bool = True,
        **extra: Any,
    ) -> dict[str, Any]:
        """Configure remote SSH compile fields on the active run configuration."""
        fields: dict[str, Any] = {
            "isRemoteCompile": enabled,
            "remoteSshIp": host,
            "remoteSshUser": user,
            "remoteSshPort": port,
            "remoteSshPassword": password,
            "remoteSyncPath": remote_sync_path,
            "localToRemoteSyncPath": local_to_remote_sync_path,
            "remoteToLocalSyncPath": remote_to_local_sync_path,
            "syncMode": sync_mode,
        }
        fields.update(extra)
        return self.update_current(**fields)
