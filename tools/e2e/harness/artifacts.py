"""Diagnostic artifact collector for E2E test failures and post-mortem debugging."""

from __future__ import annotations

import json
from pathlib import Path
import re
import shutil
from typing import Any, Optional, Union

from .worker import IsolatedWorker


def sanitize_test_name(test_name: str) -> str:
    """Convert a unittest test ID into a safe, readable directory name."""
    cleaned = re.sub(r"[^A-Za-z0-9._-]+", "_", test_name).strip("._")
    if not cleaned:
        return "unknown_test"
    if len(cleaned) > 140:
        cleaned = cleaned[-140:]
    return cleaned


def _copy_if_file(src: Path, dst: Path) -> bool:
    if not src.is_file():
        return False
    try:
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(str(src), str(dst))
        return True
    except OSError:
        return False


class ArtifactCollector:
    """Collects worker configs, settings, startup logs, compile logs, and extra text blobs."""

    def __init__(self, base_dir: Union[Path, str]) -> None:
        self.base_dir = Path(base_dir)

    def collect(
        self,
        test_name: str,
        *,
        worker: Optional[IsolatedWorker] = None,
        project_dir: Optional[Union[Path, str]] = None,
        device: Optional[Any] = None,
        extra_texts: Optional[dict[str, str]] = None,
        extra_files: Optional[dict[str, Union[Path, str]]] = None,
        subdir_suffix: Optional[str] = None,
    ) -> Path:
        """Collect available artifacts into ``<base_dir>/<safe_test_name>/``."""
        dir_name = sanitize_test_name(test_name)
        if subdir_suffix:
            dir_name = f"{dir_name}_{sanitize_test_name(subdir_suffix)}"
        out_dir = self.base_dir / dir_name
        out_dir.mkdir(parents=True, exist_ok=True)

        if worker is not None:
            _copy_if_file(worker.config_path, out_dir / "worker.json")
            _copy_if_file(worker.settings_file, out_dir / "settings.json")

            log_root = worker.jugg_root_dir / "log"
            if log_root.is_dir():
                for pattern in ("standalone_startup*.log", "compile_latest.log"):
                    for log_file in sorted(log_root.rglob(pattern)):
                        if not log_file.is_file():
                            continue
                        rel = log_file.relative_to(log_root)
                        _copy_if_file(log_file, out_dir / "jugg_root_logs" / rel)

            if worker.cache_dir.is_dir():
                for cache_log in sorted(worker.cache_dir.glob("standalone_startup*.log")):
                    _copy_if_file(cache_log, out_dir / "cache_logs" / cache_log.name)

            try:
                leases = worker.read_lease_entries()
                (out_dir / "leases.json").write_text(
                    json.dumps(leases, indent=2) + "\n",
                    encoding="utf-8",
                )
            except OSError:
                pass

        if project_dir is not None:
            proj = Path(project_dir)
            if not _copy_if_file(
                proj / "build" / "jugg" / "log" / "standlone_cli" / "compile_latest.log",
                out_dir / "project_compile_latest.log",
            ):
                _copy_if_file(
                    proj / "build" / "jugg" / "log" / "compile_latest.log",
                    out_dir / "project_compile_latest.log",
                )
            _copy_if_file(
                proj / "build" / "jugg" / "config" / "current_run_configuration.json",
                out_dir / "current_run_configuration.json",
            )

        if device is not None and hasattr(device, "capture_diagnostics"):
            try:
                diag_text = str(device.capture_diagnostics())
                (out_dir / "device_diagnostics.txt").write_text(
                    diag_text,
                    encoding="utf-8",
                    errors="replace",
                )
            except Exception:
                pass

        if extra_texts:
            for name, content in extra_texts.items():
                safe_file = sanitize_test_name(name)
                if "." not in safe_file:
                    safe_file = f"{safe_file}.txt"
                target = out_dir / safe_file
                try:
                    target.write_text(content, encoding="utf-8", errors="replace")
                except OSError:
                    pass

        if extra_files:
            for name, src_path in extra_files.items():
                _copy_if_file(Path(src_path), out_dir / sanitize_test_name(name))

        return out_dir
