"""Public exports for the Jugg Standalone CLI E2E harness."""

from __future__ import annotations

from .artifacts import ArtifactCollector, sanitize_test_name
from .case_spec import E2eTestCase, IncrementalCaseSpec
from .context import (
    DEFAULT_JUGG_PORT_MAX,
    DEFAULT_JUGG_PORT_MIN,
    DEFAULT_REPO_ROOT,
    E2eRuntimeContext,
    PortRangeAllocator,
    default_dist_launcher,
    default_runtime_context,
    find_latest_bundle_zip,
    get_port_allocator,
    get_runtime_context,
    set_runtime_context,
)
from .device import (
    AdbDevice,
    DeviceManager,
    EmulatorHandle,
    find_adb,
    find_emulator,
    list_avds,
    list_devices,
    list_online_devices,
    parse_adb_devices,
    parse_avd_list,
    parse_pidof,
    parse_version_code,
)
from .jugg_client import CliResult, JuggClient
from .mock_server import MockJuggServer, RecordedRequest
from .run_config import CliRunConfigurationHelper
from .worker import IsolatedWorker
from .workspace import ProjectWorkspace

__all__ = [
    "AdbDevice",
    "ArtifactCollector",
    "CliResult",
    "CliRunConfigurationHelper",
    "DEFAULT_JUGG_PORT_MAX",
    "DEFAULT_JUGG_PORT_MIN",
    "DEFAULT_REPO_ROOT",
    "DeviceManager",
    "E2eRuntimeContext",
    "E2eTestCase",
    "EmulatorHandle",
    "IncrementalCaseSpec",
    "IsolatedWorker",
    "JuggClient",
    "MockJuggServer",
    "PortRangeAllocator",
    "ProjectWorkspace",
    "RecordedRequest",
    "default_dist_launcher",
    "default_runtime_context",
    "find_adb",
    "find_emulator",
    "find_latest_bundle_zip",
    "get_port_allocator",
    "get_runtime_context",
    "list_avds",
    "list_devices",
    "list_online_devices",
    "parse_adb_devices",
    "parse_avd_list",
    "parse_pidof",
    "parse_version_code",
    "sanitize_test_name",
    "set_runtime_context",
]
