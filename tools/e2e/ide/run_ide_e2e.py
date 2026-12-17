#!/usr/bin/env python3
"""CLI runner for Jugg isolated Android Studio E2E suites.

Examples:
    python3 tools/e2e/ide/run_ide_e2e.py --list
    python3 tools/e2e/ide/run_ide_e2e.py --suite upgrade --serial emulator-5554
    python3 tools/e2e/ide/run_ide_e2e.py --suite all \\
        --studio-app "/Applications/Android Studio Rabbit 2.app" \\
        --plugin-zip idea/build/distributions/jugg-4.0.6-SNAPSHOT.zip \\
        --prev-plugin-zip /path/to/jugg-3.6.11-release.zip \\
        --junit-xml build/test-results/ide-e2e.xml
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import os
from pathlib import Path
import sys
import tempfile
import time
import unittest
from typing import Dict, Iterable, List, Optional, Sequence
import xml.etree.ElementTree as ET

REPO_ROOT = Path(__file__).resolve().parents[3]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.e2e.ide.ide_harness import (  # noqa: E402
    DEFAULT_STUDIO_APP,
    IdeE2eConfig,
    find_latest_plugin_zip,
    set_ide_e2e_config,
)

SUITE_MODULES: Dict[str, str] = {
    "upgrade": "tools.e2e.ide.test_ide_upgrade_routing_handoff",
    "deploy": "tools.e2e.ide.test_ide_deploy_debug_downgrade",
    "migration": "tools.e2e.ide.test_ide_global_migration",
    "cache": "tools.e2e.ide.test_ide_cache_recovery",
}
ORDERED_SUITE_KEYS = ("upgrade", "deploy", "migration", "cache")


@dataclass
class CaseOutcome:
    """Recorded outcome of a single unittest test case for JUnit XML output."""

    classname: str
    name: str
    duration_s: float
    status: str  # passed | failed | error | skipped
    message: str = ""
    details: str = ""


class RecordingTestResult(unittest.TextTestResult):
    """TextTestResult subclass that records per-case timings and statuses for JUnit XML."""

    def __init__(self, stream, descriptions: bool, verbosity: int) -> None:
        super().__init__(stream, descriptions, verbosity)
        self.outcomes: List[CaseOutcome] = []
        self._start_times: Dict[str, float] = {}

    def startTest(self, test: unittest.TestCase) -> None:
        self._start_times[test.id()] = time.monotonic()
        super().startTest(test)

    def _elapsed(self, test: unittest.TestCase) -> float:
        started = self._start_times.pop(test.id(), None)
        return max(0.0, time.monotonic() - started) if started is not None else 0.0

    @staticmethod
    def _split_id(test: unittest.TestCase) -> tuple[str, str]:
        full = test.id()
        if "." in full:
            classname, name = full.rsplit(".", 1)
            return classname, name
        return test.__class__.__name__, full

    def addSuccess(self, test: unittest.TestCase) -> None:
        super().addSuccess(test)
        cls_name, method_name = self._split_id(test)
        self.outcomes.append(CaseOutcome(cls_name, method_name, self._elapsed(test), "passed"))

    def addFailure(self, test: unittest.TestCase, err) -> None:
        super().addFailure(test, err)
        cls_name, method_name = self._split_id(test)
        details = self._exc_info_to_string(err, test)
        msg = str(err[1]) if err and len(err) > 1 else "Assertion failed"
        self.outcomes.append(
            CaseOutcome(cls_name, method_name, self._elapsed(test), "failed", msg, details)
        )

    def addError(self, test: unittest.TestCase, err) -> None:
        super().addError(test, err)
        cls_name, method_name = self._split_id(test)
        details = self._exc_info_to_string(err, test)
        msg = str(err[1]) if err and len(err) > 1 else "Error"
        self.outcomes.append(
            CaseOutcome(cls_name, method_name, self._elapsed(test), "error", msg, details)
        )

    def addSkip(self, test: unittest.TestCase, reason: str) -> None:
        super().addSkip(test, reason)
        cls_name, method_name = self._split_id(test)
        self.outcomes.append(
            CaseOutcome(cls_name, method_name, self._elapsed(test), "skipped", reason)
        )


def _iter_test_cases(suite: unittest.TestSuite) -> Iterable[unittest.TestCase]:
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from _iter_test_cases(item)
        else:
            yield item


def _resolve_module_names(raw_suites: Sequence[str]) -> List[str]:
    if not raw_suites:
        return [SUITE_MODULES[k] for k in ORDERED_SUITE_KEYS]
    resolved: List[str] = []
    for raw in raw_suites:
        for token in raw.split(","):
            key = token.strip()
            if not key:
                continue
            if key == "all":
                for ordered_key in ORDERED_SUITE_KEYS:
                    mod = SUITE_MODULES[ordered_key]
                    if mod not in resolved:
                        resolved.append(mod)
            elif key in SUITE_MODULES:
                mod = SUITE_MODULES[key]
                if mod not in resolved:
                    resolved.append(mod)
            else:
                # Allow passing a full module name or filename stem.
                candidate = key[:-3] if key.endswith(".py") else key
                if "." not in candidate:
                    candidate = f"tools.e2e.ide.{candidate}"
                if candidate not in resolved:
                    resolved.append(candidate)
    return resolved


def _discover_suite(
    module_names: Sequence[str],
    filter_text: Optional[str] = None,
) -> unittest.TestSuite:
    loader = unittest.TestLoader()
    filtered = unittest.TestSuite()
    for mod_name in module_names:
        loaded = loader.loadTestsFromName(mod_name)
        for case in _iter_test_cases(loaded):
            if filter_text and filter_text not in case.id():
                continue
            filtered.addTest(case)
    return filtered


def _write_junit_xml(
    xml_path: Path,
    outcomes: Sequence[CaseOutcome],
    total_duration_s: float,
) -> None:
    xml_path.parent.mkdir(parents=True, exist_ok=True)
    failures = sum(1 for o in outcomes if o.status == "failed")
    errors = sum(1 for o in outcomes if o.status == "error")
    skipped = sum(1 for o in outcomes if o.status == "skipped")

    suite_el = ET.Element(
        "testsuite",
        attrib={
            "name": "jugg-ide-e2e",
            "tests": str(len(outcomes)),
            "failures": str(failures),
            "errors": str(errors),
            "skipped": str(skipped),
            "time": f"{total_duration_s:.3f}",
        },
    )
    for outcome in outcomes:
        tc = ET.SubElement(
            suite_el,
            "testcase",
            attrib={
                "classname": outcome.classname,
                "name": outcome.name,
                "time": f"{outcome.duration_s:.3f}",
            },
        )
        if outcome.status == "failed":
            el = ET.SubElement(tc, "failure", attrib={"message": outcome.message})
            el.text = outcome.details
        elif outcome.status == "error":
            el = ET.SubElement(tc, "error", attrib={"message": outcome.message})
            el.text = outcome.details
        elif outcome.status == "skipped":
            ET.SubElement(tc, "skipped", attrib={"message": outcome.message})

    tree = ET.ElementTree(suite_el)
    tree.write(str(xml_path), encoding="utf-8", xml_declaration=True)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run Jugg isolated Android Studio E2E test suites."
    )
    parser.add_argument(
        "--studio-app",
        default=os.environ.get("JUGG_IDE_E2E_STUDIO_APP", str(DEFAULT_STUDIO_APP)),
        help=f"Path to Android Studio .app bundle or executable (default: {DEFAULT_STUDIO_APP})",
    )
    parser.add_argument(
        "--plugin-zip",
        default=os.environ.get("JUGG_IDE_E2E_PLUGIN_ZIP", ""),
        help="Path to Jugg plugin ZIP (default: newest idea/build/distributions/jugg-*.zip)",
    )
    parser.add_argument(
        "--prev-plugin-zip",
        default=os.environ.get("JUGG_IDE_E2E_PREV_PLUGIN_ZIP", ""),
        help="Optional previous Jugg plugin ZIP (e.g. 3.6.11) for INS-01 upgrade verification",
    )
    parser.add_argument(
        "--serial",
        default=os.environ.get("JUGG_IDE_E2E_SERIAL", ""),
        help="Target ADB device/emulator serial (default: reuse/boot AVD)",
    )
    parser.add_argument(
        "--suite",
        action="append",
        default=[],
        help="Suite(s) to run: all, upgrade, deploy, migration, or module name (repeatable/comma-separated)",
    )
    parser.add_argument(
        "--filter",
        default="",
        help="Optional substring filter matched against full unittest test IDs",
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="List discovered test IDs without starting Android Studio or touching devices",
    )
    parser.add_argument(
        "--junit-xml",
        default="",
        help="Write JUnit XML report to the given path",
    )
    parser.add_argument(
        "--artifacts-dir",
        default=str(Path(tempfile.gettempdir()) / "jugg-ide-e2e-artifacts"),
        help="Directory for failure logs and diagnostic artifacts",
    )
    parser.add_argument(
        "--keep-artifacts",
        action="store_true",
        help="Keep temporary isolated Studio directories and project workspaces after run",
    )
    parser.add_argument(
        "--verbose",
        "-v",
        action="store_true",
        help="Enable verbose unittest output",
    )
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    module_names = _resolve_module_names(args.suite)
    suite = _discover_suite(module_names, filter_text=args.filter or None)
    cases = list(_iter_test_cases(suite))

    if args.list:
        for case in cases:
            print(case.id())
        print(f"\nTotal: {len(cases)} IDE E2E test(s)")
        return 0

    if not cases:
        print("No IDE E2E tests matched the requested --suite / --filter.", file=sys.stderr)
        return 2

    plugin_zip = (
        Path(args.plugin_zip).resolve()
        if args.plugin_zip.strip()
        else find_latest_plugin_zip(REPO_ROOT)
    )
    prev_plugin_zip = (
        Path(args.prev_plugin_zip).resolve() if args.prev_plugin_zip.strip() else None
    )
    cfg = IdeE2eConfig(
        repo_root=REPO_ROOT,
        studio_app=Path(args.studio_app),
        plugin_zip=plugin_zip,
        prev_plugin_zip=prev_plugin_zip,
        serial=args.serial.strip() or None,
        artifacts_dir=Path(args.artifacts_dir),
        keep_artifacts=bool(args.keep_artifacts),
        verbose=bool(args.verbose),
    )
    cfg.require_studio_app()
    cfg.require_plugin_zip()
    if cfg.prev_plugin_zip is not None and not cfg.prev_plugin_zip.is_file():
        raise FileNotFoundError(f"Previous plugin ZIP not found: {cfg.prev_plugin_zip}")

    set_ide_e2e_config(cfg)
    runner = unittest.TextTestRunner(
        verbosity=2 if args.verbose else 1,
        resultclass=RecordingTestResult,
    )
    start_ts = time.monotonic()
    result = runner.run(suite)
    elapsed_s = time.monotonic() - start_ts

    if args.junit_xml.strip() and isinstance(result, RecordingTestResult):
        _write_junit_xml(Path(args.junit_xml), result.outcomes, elapsed_s)

    return 0 if result.wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main())
