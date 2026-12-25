"""Isolated project workspace management and source-mutation helpers."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
from typing import Optional, Sequence, Union

from .context import DEFAULT_REPO_ROOT

_EXCLUDED_DIR_NAMES = frozenset({
    "build",
    ".gradle",
    ".idea",
    ".kotlin",
    "__pycache__",
    ".git",
})
_EXCLUDED_FILE_NAMES = frozenset({
    ".DS_Store",
    "local.properties",
})


def _resolve_android_sdk_dir(repo_root: Path) -> Optional[str]:
    """Resolve Android SDK directory from demo local.properties or environment."""
    demo_local_props = repo_root / "android_demo_project" / "local.properties"
    if demo_local_props.is_file():
        for raw_line in demo_local_props.read_text(encoding="utf-8", errors="replace").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or line.startswith("!"):
                continue
            if line.startswith("sdk.dir="):
                value = line[len("sdk.dir="):].strip()
                if value:
                    return value
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        env_val = os.environ.get(env_key, "").strip()
        if env_val and Path(env_val).is_dir():
            return env_val
    mac_default = Path.home() / "Library" / "Android" / "sdk"
    if mac_default.is_dir():
        return str(mac_default)
    return None


def _format_properties_path(raw_path: str) -> str:
    if sys.platform == "win32":
        return raw_path.replace("\\", "\\\\").replace(":", "\\:")
    return raw_path


def _copy_demo_tree(src: Path, dst: Path) -> None:
    """Copy a project directory tree while excluding build/cache/IDE artifacts."""
    def _ignore(directory: str, names: list[str]) -> set[str]:
        ignored: set[str] = set()
        for name in names:
            if name in _EXCLUDED_FILE_NAMES:
                ignored.add(name)
                continue
            full = os.path.join(directory, name)
            if name in _EXCLUDED_DIR_NAMES and os.path.isdir(full):
                ignored.add(name)
        return ignored

    shutil.copytree(str(src), str(dst), ignore=_ignore, symlinks=False)


def _run_git(project_dir: Path, *args: str) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["GIT_TERMINAL_PROMPT"] = "0"
    return subprocess.run(
        ["git", *args],
        cwd=str(project_dir),
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )


class ProjectWorkspace:
    """Isolated temporary Android/Gradle project workspace with Git-backed restore."""

    def __init__(
        self,
        *,
        base_dir: Path,
        project_dir: Path,
        has_git: bool,
        keep_dir: bool = False,
        owns_base_dir: bool = True,
    ) -> None:
        self.base_dir = Path(base_dir).resolve()
        self.project_dir = Path(project_dir).resolve()
        self.has_git = has_git
        self.keep_dir = keep_dir
        self._owns_base_dir = owns_base_dir
        self._closed = False
        self.initial_commit: Optional[str] = None
        if self.has_git:
            self.initial_commit = _run_git(self.project_dir, "rev-parse", "HEAD").stdout.strip()

    @classmethod
    def from_demo_project(
        cls,
        *,
        repo_root: Optional[Path] = None,
        subdir_name: Optional[str] = None,
        init_git: bool = True,
        keep_dir: bool = False,
        base_dir: Optional[Path] = None,
        enable_gradle_build_cache: bool = True,
    ) -> ProjectWorkspace:
        """Create an isolated copy of ``android_demo_project`` ready for E2E runs."""
        root = DEFAULT_REPO_ROOT if repo_root is None else Path(repo_root).resolve()
        demo_src = root / "android_demo_project"
        if not demo_src.is_dir():
            raise FileNotFoundError(f"Demo project not found: {demo_src}")

        owns_base_dir = base_dir is None
        if base_dir is None:
            resolved_base = Path(tempfile.mkdtemp(prefix="jugg-e2e-ws-")).resolve()
        else:
            resolved_base = Path(base_dir).resolve()
            resolved_base.mkdir(parents=True, exist_ok=True)

        target_name = subdir_name if subdir_name is not None else "android_demo_project"
        project_dir = resolved_base / target_name
        try:
            _copy_demo_tree(demo_src, project_dir)
            gradlew = project_dir / "gradlew"
            if gradlew.is_file() and sys.platform != "win32":
                gradlew.chmod(gradlew.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

            if enable_gradle_build_cache:
                gradle_props = project_dir / "gradle.properties"
                if gradle_props.is_file():
                    props_text = gradle_props.read_text(encoding="utf-8", errors="replace")
                    if "org.gradle.caching=" not in props_text:
                        suffix = "" if props_text.endswith("\n") else "\n"
                        gradle_props.write_text(
                            props_text
                            + suffix
                            + "\n# Reuse local Gradle build cache across isolated E2E workspaces.\n"
                            + "org.gradle.caching=true\n",
                            encoding="utf-8",
                        )

            sdk_dir = _resolve_android_sdk_dir(root)
            if sdk_dir:
                (project_dir / "local.properties").write_text(
                    f"sdk.dir={_format_properties_path(sdk_dir)}\n",
                    encoding="utf-8",
                )

            if init_git:
                cls._init_git_repo(project_dir)
                # Exclude Gradle buildSrc build outputs from git status so buildSrc.jar created
                # during a full build never triggers a spurious build-file fallback on later runs.
                exclude_file = project_dir / ".git" / "info" / "exclude"
                if exclude_file.parent.is_dir():
                    with exclude_file.open("a", encoding="utf-8") as fp:
                        fp.write("\nbuildSrc/build/\n")

            return cls(
                base_dir=resolved_base,
                project_dir=project_dir,
                has_git=init_git,
                keep_dir=keep_dir,
                owns_base_dir=owns_base_dir,
            )
        except Exception:
            if owns_base_dir and not keep_dir:
                shutil.rmtree(str(resolved_base), ignore_errors=True)
            raise

    @classmethod
    def create_minimal_gradle_project(
        cls,
        name: str = "minimal_project",
        *,
        repo_root: Optional[Path] = None,
        with_settings: bool = True,
        with_gradlew: bool = True,
        with_android_app: bool = False,
        init_git: bool = True,
        keep_dir: bool = False,
        base_dir: Optional[Path] = None,
    ) -> ProjectWorkspace:
        """Create a lightweight Gradle/Android or plain directory fixture for fast tests."""
        root = DEFAULT_REPO_ROOT if repo_root is None else Path(repo_root).resolve()
        owns_base_dir = base_dir is None
        if base_dir is None:
            resolved_base = Path(tempfile.mkdtemp(prefix="jugg-e2e-min-")).resolve()
        else:
            resolved_base = Path(base_dir).resolve()
            resolved_base.mkdir(parents=True, exist_ok=True)

        project_dir = resolved_base / name
        try:
            project_dir.mkdir(parents=True, exist_ok=True)
            (project_dir / ".gitignore").write_text(
                "local.properties\n.gradle/\nbuild/\n**/build/\n.idea/\n",
                encoding="utf-8",
            )
            if with_settings:
                settings_lines = [f"rootProject.name = '{name}'"]
                if with_android_app:
                    settings_lines.insert(0, "include ':app'")
                (project_dir / "settings.gradle").write_text(
                    "\n".join(settings_lines) + "\n",
                    encoding="utf-8",
                )
                (project_dir / "build.gradle").write_text(
                    "// Minimal E2E fixture build script\n",
                    encoding="utf-8",
                )

            if with_gradlew:
                demo_src = root / "android_demo_project"
                for fname in ("gradlew", "gradlew.bat"):
                    src_file = demo_src / fname
                    if src_file.is_file():
                        dst_file = project_dir / fname
                        shutil.copy2(str(src_file), str(dst_file))
                        if fname == "gradlew" and sys.platform != "win32":
                            dst_file.chmod(dst_file.stat().st_mode | stat.S_IXUSR)
                wrapper_src = demo_src / "gradle" / "wrapper"
                if wrapper_src.is_dir():
                    shutil.copytree(str(wrapper_src), str(project_dir / "gradle" / "wrapper"))

            if with_android_app:
                app_dir = project_dir / "app"
                java_dir = app_dir / "src" / "main" / "java" / "com" / "example" / "minimal"
                java_dir.mkdir(parents=True, exist_ok=True)
                (app_dir / "build.gradle").write_text(
                    "plugins {\n    id 'com.android.application'\n}\n",
                    encoding="utf-8",
                )
                (app_dir / "src" / "main" / "AndroidManifest.xml").write_text(
                    '<manifest package="com.example.minimal" />\n',
                    encoding="utf-8",
                )
                (java_dir / "MainActivity.kt").write_text(
                    "package com.example.minimal\n\nclass MainActivity\n",
                    encoding="utf-8",
                )

            sdk_dir = _resolve_android_sdk_dir(root)
            if sdk_dir:
                (project_dir / "local.properties").write_text(
                    f"sdk.dir={_format_properties_path(sdk_dir)}\n",
                    encoding="utf-8",
                )

            if init_git:
                cls._init_git_repo(project_dir)
                # Exclude Gradle buildSrc build outputs from git status so buildSrc.jar created
                # during a full build never triggers a spurious build-file fallback on later runs.
                exclude_file = project_dir / ".git" / "info" / "exclude"
                if exclude_file.parent.is_dir():
                    with exclude_file.open("a", encoding="utf-8") as fp:
                        fp.write("\nbuildSrc/build/\n")

            return cls(
                base_dir=resolved_base,
                project_dir=project_dir,
                has_git=init_git,
                keep_dir=keep_dir,
                owns_base_dir=owns_base_dir,
            )
        except Exception:
            if owns_base_dir and not keep_dir:
                shutil.rmtree(str(resolved_base), ignore_errors=True)
            raise

    @staticmethod
    def _init_git_repo(project_dir: Path) -> None:
        _run_git(project_dir, "init", "-q")
        _run_git(project_dir, "config", "user.name", "Jugg E2E")
        _run_git(project_dir, "config", "user.email", "e2e@jugg.local")
        _run_git(project_dir, "config", "core.autocrlf", "false")
        _run_git(project_dir, "add", "-A")
        _run_git(
            project_dir,
            "-c",
            "commit.gpgsign=false",
            "commit",
            "-q",
            "--allow-empty",
            "-m",
            "Initial E2E fixture",
        )

    def commit(self, message: str, paths: Optional[Sequence[Union[str, Path]]] = None) -> None:
        """Stage ``paths`` (or all files when None) and commit with gpgsign disabled."""
        if not self.has_git:
            raise RuntimeError("commit() requires a Git-initialized workspace")
        if paths:
            _run_git(self.project_dir, "add", "--", *[str(p) for p in paths])
        else:
            _run_git(self.project_dir, "add", "-A")
        _run_git(
            self.project_dir,
            "-c",
            "commit.gpgsign=false",
            "commit",
            "-q",
            "-m",
            message,
        )

    def path(self, rel_path: Union[str, Path]) -> Path:
        """Resolve a relative path inside this workspace."""
        candidate = Path(rel_path)
        if candidate.is_absolute():
            return candidate
        return self.project_dir / candidate

    def exists(self, rel_path: Union[str, Path]) -> bool:
        """Return True if the file or directory exists inside this workspace."""
        return self.path(rel_path).exists()

    def read_text(self, rel_path: Union[str, Path], encoding: str = "utf-8") -> str:
        """Read UTF-8 text from a file inside this workspace."""
        return self.path(rel_path).read_text(encoding=encoding)

    def write_text(self, rel_path: Union[str, Path], content: str, encoding: str = "utf-8") -> Path:
        """Write text to a file inside this workspace, creating parent dirs as needed."""
        target = self.path(rel_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding=encoding)
        return target

    def replace_text(
        self,
        rel_path: Union[str, Path],
        old: str,
        new: str,
        *,
        count: int = -1,
        encoding: str = "utf-8",
    ) -> Path:
        """Replace ``old`` with ``new`` in a workspace file; raise ValueError if absent."""
        target = self.path(rel_path)
        original = target.read_text(encoding=encoding)
        if old not in original:
            raise ValueError(f"Pattern {old!r} not found in {target}")
        updated = original.replace(old, new) if count < 0 else original.replace(old, new, count)
        target.write_text(updated, encoding=encoding)
        return target

    def append_text(self, rel_path: Union[str, Path], content: str, encoding: str = "utf-8") -> Path:
        """Append text to an existing or new workspace file."""
        target = self.path(rel_path)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open("a", encoding=encoding) as fp:
            fp.write(content)
        return target

    def delete_file(self, rel_path: Union[str, Path], *, missing_ok: bool = False) -> None:
        """Delete a file inside this workspace."""
        target = self.path(rel_path)
        if not target.exists():
            if missing_ok:
                return
            raise FileNotFoundError(f"Workspace file not found: {target}")
        if target.is_dir():
            shutil.rmtree(str(target))
        else:
            target.unlink()

    def restore_sources(self) -> None:
        """Revert tracked mutations and delete untracked files while preserving Jugg baselines.

        Preserves ``build/jugg``, ``.gradle/jugg``, and ``local.properties`` so incremental
        compilation caches remain reusable across test cases on the same baseline.
        """
        if not self.has_git:
            raise RuntimeError("restore_sources() requires a Git-initialized workspace")
        _run_git(self.project_dir, "reset", "-q", "HEAD", "--", ".")
        _run_git(self.project_dir, "checkout", "--", ".")
        _run_git(
            self.project_dir,
            "clean",
            "-fd",
            "-e",
            "build/jugg",
            "-e",
            ".gradle/jugg",
            "-e",
            "local.properties",
        )

    def close(self) -> None:
        """Delete the temporary workspace directory unless ``keep_dir`` is True."""
        if self._closed:
            return
        self._closed = True
        if self._owns_base_dir and not self.keep_dir:
            shutil.rmtree(str(self.base_dir), ignore_errors=True)

    def __enter__(self) -> ProjectWorkspace:
        return self

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.close()
