"""Data-driven incremental test spec and base E2eTestCase for unittest suites."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Optional, Sequence, Tuple, Union
import unittest

from .artifacts import ArtifactCollector
from .context import E2eRuntimeContext, get_runtime_context
from .jugg_client import CliResult, JuggClient
from .worker import IsolatedWorker
from .workspace import ProjectWorkspace

EditAction = Union[
    Callable[[ProjectWorkspace], None],
    Tuple[str, str],
    Tuple[str, str, str],
]


@dataclass
class IncrementalCaseSpec:
    """Declarative specification for one incremental compile/deploy case on a shared baseline.

    Each item in ``edits`` may be:
      - ``callable(workspace)``: arbitrary mutation function
      - ``(rel_path, content)``: write/overwrite file text
      - ``(rel_path, old, new)``: replace substring inside file text
    """

    name: str
    edits: Sequence[EditAction]
    expect_compile_ok: bool = True
    expect_deploy_ok: Optional[bool] = None
    verify_fn: Optional[Callable[..., None]] = None
    always_restart_app: Optional[bool] = None
    expected_error_substring: Optional[str] = None
    tags: tuple[str, ...] = ()

    def apply_edits(self, workspace: ProjectWorkspace) -> None:
        """Apply all declared source/resource edits to ``workspace`` in order."""
        for edit in self.edits:
            if callable(edit):
                edit(workspace)
            elif isinstance(edit, tuple) and len(edit) == 2:
                rel_path, content = edit
                workspace.write_text(rel_path, content)
            elif isinstance(edit, tuple) and len(edit) == 3:
                rel_path, old, new = edit
                workspace.replace_text(rel_path, old, new)
            else:
                raise TypeError(f"Unsupported edit entry in IncrementalCaseSpec '{self.name}': {edit!r}")


class E2eTestCase(unittest.TestCase):
    """Base unittest.TestCase providing isolated workers, workspaces, and failure artifacts."""

    def setUp(self) -> None:
        super().setUp()
        self.e2e_ctx: E2eRuntimeContext = get_runtime_context()
        self._e2e_workers: list[IsolatedWorker] = []
        self._e2e_workspaces: list[ProjectWorkspace] = []
        self._e2e_devices: list[Any] = []
        self._e2e_extra_texts: dict[str, str] = {}
        self._e2e_artifacts_collected = False

    def create_worker(
        self,
        *,
        mode: Optional[str] = None,
        port_range: Optional[tuple[int, int]] = None,
        port_width: int = 10,
        launcher: Optional[Path] = None,
        runtime: str = "standalone",
        keep_dir: Optional[bool] = None,
        name: Optional[str] = None,
    ) -> IsolatedWorker:
        """Create and register an IsolatedWorker automatically cleaned up after the test."""
        worker = IsolatedWorker(
            ctx=self.e2e_ctx,
            mode=mode,
            port_range=port_range,
            port_width=port_width,
            launcher=launcher,
            runtime=runtime,
            keep_dir=keep_dir,
            name=name or self._testMethodName,
        )
        self._e2e_workers.append(worker)
        self.addCleanup(worker.close)
        return worker

    def create_client(
        self,
        worker: IsolatedWorker,
        project_dir: Optional[Union[Path, str]] = None,
        default_serial: Optional[str] = None,
    ) -> JuggClient:
        """Create a JuggClient bound to ``worker`` and default serial from runtime context."""
        serial = default_serial if default_serial is not None else self.e2e_ctx.serial_for_worker()
        return JuggClient(worker, project_dir=project_dir, default_serial=serial)

    def create_demo_workspace(
        self,
        *,
        subdir_name: Optional[str] = None,
        init_git: bool = True,
        keep_dir: Optional[bool] = None,
    ) -> ProjectWorkspace:
        """Create and register an isolated copy of ``android_demo_project``."""
        ws = ProjectWorkspace.from_demo_project(
            repo_root=self.e2e_ctx.repo_root,
            subdir_name=subdir_name,
            init_git=init_git,
            keep_dir=self.e2e_ctx.keep_artifacts if keep_dir is None else keep_dir,
        )
        self._e2e_workspaces.append(ws)
        self.addCleanup(ws.close)
        return ws

    def create_minimal_workspace(
        self,
        name: str = "minimal_project",
        *,
        with_settings: bool = True,
        with_gradlew: bool = True,
        with_android_app: bool = False,
        init_git: bool = True,
        keep_dir: Optional[bool] = None,
    ) -> ProjectWorkspace:
        """Create and register a lightweight Gradle/Android fixture workspace."""
        ws = ProjectWorkspace.create_minimal_gradle_project(
            name=name,
            repo_root=self.e2e_ctx.repo_root,
            with_settings=with_settings,
            with_gradlew=with_gradlew,
            with_android_app=with_android_app,
            init_git=init_git,
            keep_dir=self.e2e_ctx.keep_artifacts if keep_dir is None else keep_dir,
        )
        self._e2e_workspaces.append(ws)
        self.addCleanup(ws.close)
        return ws

    def record_artifact_text(self, name: str, content: str) -> None:
        """Attach diagnostic text to be written if the test fails or keep_artifacts is set."""
        self._e2e_extra_texts[name] = content

    def assert_cli_ok(self, result: CliResult, context: str = "") -> None:
        """Assert that a CliResult succeeded, attaching full stdout/stderr on failure."""
        if not result.ok:
            prefix = f"{context}: " if context else ""
            self.record_artifact_text(
                "failed_cli_result.txt",
                f"args: {result.args}\nreturncode: {result.returncode}\n"
                f"duration_s: {result.duration_s:.2f}\n\nSTDOUT:\n{result.stdout}\n\n"
                f"STDERR:\n{result.stderr}\n",
            )
            self.fail(
                f"{prefix}CLI command failed (rc={result.returncode}, status={result.status!r}, "
                f"message={result.message!r})\nSTDOUT: {result.stdout}\nSTDERR: {result.stderr}"
            )

    def _did_test_fail(self) -> bool:
        outcome = getattr(self, "_outcome", None)
        if outcome is None:
            return False
        success = getattr(outcome, "success", True)
        if not success:
            return True
        # Compatibility check for Python 3.7-3.10 _Outcome.errors list.
        errors = getattr(outcome, "errors", None)
        if errors:
            return any(exc_info is not None for _, exc_info in errors)
        return False

    def _collect_artifacts_if_needed(self) -> None:
        if self._e2e_artifacts_collected:
            return
        self._e2e_artifacts_collected = True
        if not self._did_test_fail() and not self.e2e_ctx.keep_artifacts:
            return
        collector = ArtifactCollector(self.e2e_ctx.artifacts_dir)
        test_id = self.id()
        primary_project = self._e2e_workspaces[0].project_dir if self._e2e_workspaces else None
        primary_device = self._e2e_devices[0] if self._e2e_devices else getattr(self, "device", None)
        if primary_device is not None and not hasattr(primary_device, "capture_diagnostics"):
            primary_device = None
        if not self._e2e_workers:
            if primary_project is not None or primary_device is not None or self._e2e_extra_texts:
                collector.collect(
                    test_id,
                    project_dir=primary_project,
                    device=primary_device,
                    extra_texts=self._e2e_extra_texts or None,
                )
            return
        for idx, worker in enumerate(self._e2e_workers):
            suffix = None if len(self._e2e_workers) == 1 else f"w{idx}"
            collector.collect(
                test_id,
                worker=worker,
                project_dir=primary_project,
                device=primary_device if idx == 0 else None,
                extra_texts=self._e2e_extra_texts if idx == 0 else None,
                subdir_suffix=suffix,
            )

    def doCleanups(self) -> bool:
        """Collect failure artifacts before LIFO cleanup tears down workers/workspaces."""
        try:
            self._collect_artifacts_if_needed()
        except Exception:
            pass
        return super().doCleanups()
