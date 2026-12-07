#!/usr/bin/env python3
"""Standalone CLI E2E test runner for Jugg.

Discovers unittest suites under tools/e2e/suites/ (or tools/e2e/tests/ for --tier harness),
supports filtering, parallel sharding, rebuild hooks, isolated artifact collection,
and standard JUnit XML reporting using Python 3.7+ stdlib only.
"""

from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import asdict, dataclass
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
from typing import Iterable, Optional, Sequence
import unittest
import xml.etree.ElementTree as ET

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from tools.e2e.harness.context import (
    E2eRuntimeContext,
    default_dist_launcher,
    find_latest_bundle_zip,
    set_runtime_context,
)

TIER_DIRECTORIES: dict[str, tuple[Path, ...]] = {
    "harness": (REPO_ROOT / "tools" / "e2e" / "tests",),
    "1": (REPO_ROOT / "tools" / "e2e" / "suites" / "tier1_no_device",),
    "2": (REPO_ROOT / "tools" / "e2e" / "suites" / "tier2_device_core",),
    "3": (REPO_ROOT / "tools" / "e2e" / "suites" / "tier3_extended",),
    "all": (
        REPO_ROOT / "tools" / "e2e" / "suites" / "tier1_no_device",
        REPO_ROOT / "tools" / "e2e" / "suites" / "tier2_device_core",
        REPO_ROOT / "tools" / "e2e" / "suites" / "tier3_extended",
    ),
}


@dataclass
class TestCaseRecord:
    """Normalized outcome of one executed unittest TestCase for JUnit XML output."""

    classname: str
    name: str
    test_id: str
    duration_s: float
    outcome: str  # "passed" | "failure" | "error" | "skipped"
    message: str = ""
    details: str = ""
    error_type: str = ""


class RecordingTestResult(unittest.TextTestResult):
    """TextTestResult subclass that records per-test timing and structured outcomes."""

    def __init__(self, stream, descriptions: bool, verbosity: int) -> None:
        super().__init__(stream, descriptions, verbosity)
        self.records: list[TestCaseRecord] = []
        self._start_times: dict[str, float] = {}

    def startTest(self, test: unittest.TestCase) -> None:
        self._start_times[test.id()] = time.monotonic()
        super().startTest(test)

    def stopTest(self, test: unittest.TestCase) -> None:
        self._start_times.pop(test.id(), None)
        super().stopTest(test)

    def _elapsed(self, test: unittest.TestCase, *, pop: bool = True) -> float:
        started = self._start_times.pop(test.id(), None) if pop else self._start_times.get(test.id())
        if started is None:
            return 0.0
        return max(0.0, time.monotonic() - started)

    @staticmethod
    def _split_id(test: unittest.TestCase) -> tuple[str, str]:
        test_id = test.id()
        # Handle unittest _ErrorHolder IDs such as "setUpClass (pkg.mod.TestCls)".
        holder_match = re.match(r"^([^.\s(]+)\s+\((.+)\)$", test_id)
        if holder_match:
            return holder_match.group(2), holder_match.group(1)
        # Handle regular tests and _SubTest IDs such as "pkg.Cls.test_fn (file='ABC.java')".
        head, sep, tail = test_id.partition(" ")
        if "." in head:
            classname, name = head.rsplit(".", 1)
            return classname, f"{name}{sep}{tail}" if sep else name
        if "." in test_id:
            classname, name = test_id.rsplit(".", 1)
            return classname, name
        return test.__class__.__name__, test_id

    @staticmethod
    def _extract_exc_summary(err) -> tuple[str, str]:
        exc_type, exc_val, _ = err
        type_name = exc_type.__name__ if exc_type is not None else "Exception"
        msg = str(exc_val) if exc_val is not None else type_name
        first_line = msg.splitlines()[0] if msg else type_name
        return type_name, first_line

    def addSuccess(self, test: unittest.TestCase) -> None:
        super().addSuccess(test)
        classname, name = self._split_id(test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="passed",
        ))

    def addFailure(self, test: unittest.TestCase, err) -> None:
        super().addFailure(test, err)
        classname, name = self._split_id(test)
        err_type, msg = self._extract_exc_summary(err)
        details = self._exc_info_to_string(err, test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="failure",
            message=msg,
            details=details,
            error_type=err_type,
        ))

    def addError(self, test: unittest.TestCase, err) -> None:
        super().addError(test, err)
        classname, name = self._split_id(test)
        err_type, msg = self._extract_exc_summary(err)
        details = self._exc_info_to_string(err, test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="error",
            message=msg,
            details=details,
            error_type=err_type,
        ))

    def addSkip(self, test: unittest.TestCase, reason: str) -> None:
        super().addSkip(test, reason)
        classname, name = self._split_id(test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="skipped",
            message=reason,
        ))

    def addExpectedFailure(self, test: unittest.TestCase, err) -> None:
        super().addExpectedFailure(test, err)
        classname, name = self._split_id(test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="passed",
            message="expected failure",
        ))

    def addUnexpectedSuccess(self, test: unittest.TestCase) -> None:
        super().addUnexpectedSuccess(test)
        classname, name = self._split_id(test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=test.id(),
            duration_s=self._elapsed(test),
            outcome="failure",
            message="unexpected success",
            error_type="UnexpectedSuccess",
        ))

    def addSubTest(self, test: unittest.TestCase, subtest: unittest.TestCase, err) -> None:
        super().addSubTest(test, subtest, err)
        if err is None:
            return
        outcome = "failure" if issubclass(err[0], test.failureException) else "error"
        classname, name = self._split_id(subtest)
        err_type, msg = self._extract_exc_summary(err)
        details = self._exc_info_to_string(err, test)
        self.records.append(TestCaseRecord(
            classname=classname,
            name=name,
            test_id=subtest.id(),
            duration_s=self._elapsed(test, pop=False),
            outcome=outcome,
            message=msg,
            details=details,
            error_type=err_type,
        ))


def _indent_xml(elem: ET.Element, level: int = 0) -> None:
    """In-place pretty indentation compatible with Python 3.7+."""
    indent = "\n" + "  " * level
    if len(elem):
        if not elem.text or not elem.text.strip():
            elem.text = indent + "  "
        if not elem.tail or not elem.tail.strip():
            elem.tail = indent
        for child in elem:
            _indent_xml(child, level + 1)
        if not elem[-1].tail or not elem[-1].tail.strip():
            elem[-1].tail = indent
    else:
        if level and (not elem.tail or not elem.tail.strip()):
            elem.tail = indent


def write_junit_xml(
    path: Path,
    records: Sequence[TestCaseRecord],
    *,
    suite_name: str = "jugg-e2e",
) -> Path:
    """Write standard JUnit XML report from a sequence of TestCaseRecord entries."""
    total = len(records)
    failures = sum(1 for r in records if r.outcome == "failure")
    errors = sum(1 for r in records if r.outcome == "error")
    skipped = sum(1 for r in records if r.outcome == "skipped")
    total_time = sum(r.duration_s for r in records)

    testsuite = ET.Element(
        "testsuite",
        attrib={
            "name": suite_name,
            "tests": str(total),
            "failures": str(failures),
            "errors": str(errors),
            "skipped": str(skipped),
            "time": f"{total_time:.3f}",
        },
    )

    for rec in records:
        tc = ET.SubElement(
            testsuite,
            "testcase",
            attrib={
                "classname": rec.classname,
                "name": rec.name,
                "time": f"{rec.duration_s:.3f}",
            },
        )
        if rec.outcome == "failure":
            child = ET.SubElement(
                tc,
                "failure",
                attrib={
                    "message": rec.message or "test failed",
                    "type": rec.error_type or "AssertionError",
                },
            )
            child.text = rec.details or rec.message
        elif rec.outcome == "error":
            child = ET.SubElement(
                tc,
                "error",
                attrib={
                    "message": rec.message or "test error",
                    "type": rec.error_type or "Exception",
                },
            )
            child.text = rec.details or rec.message
        elif rec.outcome == "skipped":
            ET.SubElement(
                tc,
                "skipped",
                attrib={"message": rec.message or "skipped"},
            )

    _indent_xml(testsuite)
    out_path = Path(path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(testsuite).write(str(out_path), encoding="utf-8", xml_declaration=True)
    return out_path


def _flatten_suite(suite: unittest.TestSuite) -> list[unittest.TestCase]:
    cases: list[unittest.TestCase] = []
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            cases.extend(_flatten_suite(item))
        else:
            cases.append(item)
    return cases


def _matches_suite(test: unittest.TestCase, suite_filters: Sequence[str]) -> bool:
    if not suite_filters:
        return True
    module_name = test.__class__.__module__
    module_leaf = module_name.rsplit(".", 1)[-1]
    stripped_leaf = module_leaf[5:] if module_leaf.startswith("test_") else module_leaf
    for raw in suite_filters:
        token = raw.strip()
        if token.endswith(".py"):
            token = token[:-3]
        token_no_prefix = token[5:] if token.startswith("test_") else token
        if token in (module_name, module_leaf, stripped_leaf):
            return True
        if token_no_prefix in (module_leaf, stripped_leaf):
            return True
        if module_name.endswith("." + token):
            return True
    return False


def _matches_filter(test_id: str, pattern: Optional[str]) -> bool:
    if not pattern:
        return True
    try:
        return re.search(pattern, test_id, re.IGNORECASE) is not None
    except re.error:
        return pattern.lower() in test_id.lower()


def discover_tests(
    *,
    tier: str,
    suites: Sequence[str] = (),
    filter_pattern: Optional[str] = None,
    allowed_test_ids: Optional[set[str]] = None,
) -> list[unittest.TestCase]:
    """Discover and filter unittest TestCases for the requested tier."""
    loader = unittest.TestLoader()
    discovered: list[unittest.TestCase] = []
    for tier_dir in TIER_DIRECTORIES[tier]:
        if not tier_dir.is_dir():
            continue
        suite = loader.discover(
            start_dir=str(tier_dir),
            pattern="test_*.py",
            top_level_dir=str(REPO_ROOT),
        )
        discovered.extend(_flatten_suite(suite))

    filtered: list[unittest.TestCase] = []
    for case in discovered:
        test_id = case.id()
        if not _matches_suite(case, suites):
            continue
        if not _matches_filter(test_id, filter_pattern):
            continue
        if allowed_test_ids is not None and test_id not in allowed_test_ids:
            continue
        filtered.append(case)
    return filtered


def parse_serials(raw_serials: Optional[Sequence[str]]) -> list[str]:
    """Parse repeatable and/or comma-separated --serial flags."""
    if not raw_serials:
        return []
    result: list[str] = []
    for entry in raw_serials:
        for part in entry.split(","):
            cleaned = part.strip()
            if cleaned and cleaned not in result:
                result.append(cleaned)
    return result


def rebuild_artifacts(mode: str, repo_root: Path = REPO_ROOT) -> None:
    """Build :cmd_line:installDist or :cmd_line:standaloneBundle before running tests."""
    gradlew = repo_root / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    task = ":cmd_line:installDist" if mode == "dist" else ":cmd_line:standaloneBundle"
    print(f"[e2e] Rebuilding standalone artifacts via {gradlew.name} {task} ...", flush=True)
    subprocess.run([str(gradlew), task], cwd=str(repo_root), check=True)


def _run_in_process(
    cases: Sequence[unittest.TestCase],
    *,
    verbose: bool,
) -> list[TestCaseRecord]:
    suite = unittest.TestSuite(cases)
    runner = unittest.TextTestRunner(
        stream=sys.stderr,
        verbosity=2 if verbose else 1,
        resultclass=RecordingTestResult,
    )
    result = runner.run(suite)
    assert isinstance(result, RecordingTestResult)
    return result.records


def _run_parallel_workers(
    cases: Sequence[unittest.TestCase],
    args: argparse.Namespace,
) -> list[TestCaseRecord]:
    # Group by test class so class-scoped Gradle baselines stay in one worker.
    groups: dict[str, list[str]] = defaultdict(list)
    for case in cases:
        class_key = f"{case.__class__.__module__}.{case.__class__.__qualname__}"
        groups[class_key].append(case.id())

    worker_count = min(args.workers, len(groups))
    buckets: list[list[str]] = [[] for _ in range(worker_count)]
    sorted_groups = sorted(groups.values(), key=len, reverse=True)
    for group_ids in sorted_groups:
        smallest_bucket = min(buckets, key=len)
        smallest_bucket.extend(group_ids)

    coord_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-shards-"))
    procs: list[tuple[int, subprocess.Popen, Path]] = []
    try:
        for worker_idx, test_ids in enumerate(buckets):
            if not test_ids:
                continue
            ids_file = coord_dir / f"worker_{worker_idx}_ids.json"
            records_file = coord_dir / f"worker_{worker_idx}_records.json"
            ids_file.write_text(json.dumps(test_ids), encoding="utf-8")

            cmd = [
                sys.executable,
                str(Path(__file__).resolve()),
                "--tier", args.tier,
                "--mode", args.mode,
                "--workers", "1",
                "--artifacts-dir", str(args.artifacts_dir),
                "--_worker-id", str(worker_idx),
                "--_test-ids-file", str(ids_file),
                "--_records-json", str(records_file),
            ]
            for suite_name in args.suite or ():
                cmd.extend(["--suite", suite_name])
            if args.filter:
                cmd.extend(["--filter", args.filter])
            for serial in args.serial or ():
                cmd.extend(["--serial", serial])
            if args.keep_artifacts:
                cmd.append("--keep-artifacts")
            if args.verbose:
                cmd.append("--verbose")

            proc = subprocess.Popen(cmd, cwd=str(REPO_ROOT))
            procs.append((worker_idx, proc, records_file))

        merged_records: list[TestCaseRecord] = []
        for worker_idx, proc, records_file in procs:
            rc = proc.wait()
            worker_records: list[TestCaseRecord] = []
            if records_file.is_file():
                try:
                    raw = json.loads(records_file.read_text(encoding="utf-8"))
                    for item in raw:
                        worker_records.append(TestCaseRecord(**item))
                except (OSError, ValueError, TypeError) as exc:
                    worker_records.append(TestCaseRecord(
                        classname="tools.e2e.run_e2e",
                        name=f"worker_{worker_idx}",
                        test_id=f"tools.e2e.run_e2e.worker_{worker_idx}",
                        duration_s=0.0,
                        outcome="error",
                        message=f"Worker {worker_idx} produced unreadable records: {exc}",
                        error_type="WorkerProcessError",
                    ))
                merged_records.extend(worker_records)
            if rc != 0:
                has_recorded_failure = any(
                    r.outcome in ("failure", "error") for r in worker_records
                )
                if not has_recorded_failure:
                    merged_records.append(TestCaseRecord(
                        classname="tools.e2e.run_e2e",
                        name=f"worker_{worker_idx}",
                        test_id=f"tools.e2e.run_e2e.worker_{worker_idx}",
                        duration_s=0.0,
                        outcome="error",
                        message=(
                            f"Worker {worker_idx} exited with code {rc} "
                            + (
                                "with no recorded failures or errors"
                                if worker_records
                                else "without producing records"
                            )
                        ),
                        error_type="WorkerProcessError",
                    ))
        return merged_records
    finally:
        for _, proc, _ in procs:
            if proc.poll() is None:
                try:
                    proc.terminate()
                except OSError:
                    pass
        for _, proc, _ in procs:
            if proc.poll() is None:
                try:
                    proc.wait(timeout=5.0)
                except subprocess.TimeoutExpired:
                    try:
                        proc.kill()
                    except OSError:
                        pass
                    try:
                        proc.wait(timeout=5.0)
                    except subprocess.TimeoutExpired:
                        pass
        shutil.rmtree(str(coord_dir), ignore_errors=True)


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run Jugg Standalone CLI E2E test suites with isolated workers.",
    )
    parser.add_argument(
        "--tier",
        choices=("harness", "1", "2", "3", "all"),
        default="1",
        help="Suite tier to run (default: 1).",
    )
    parser.add_argument(
        "--suite",
        action="append",
        default=[],
        help="Restrict to matching suite module name(s); repeatable.",
    )
    parser.add_argument(
        "--filter",
        default=None,
        help="Substring or regex filter matched against full test IDs.",
    )
    parser.add_argument(
        "--mode",
        choices=("dist", "bundle"),
        default="dist",
        help="Standalone launch mode: fast installDist or installed bundle zip (default: dist).",
    )
    parser.add_argument(
        "--rebuild",
        action="store_true",
        help="Rebuild :cmd_line:installDist (dist) or :cmd_line:standaloneBundle (bundle) first.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=1,
        help="Number of parallel test shard workers (default: 1).",
    )
    parser.add_argument(
        "--serial",
        action="append",
        default=[],
        help="Target adb device serial(s), comma-separated or repeatable.",
    )
    parser.add_argument(
        "--junit-xml",
        default=None,
        help="Write standard JUnit XML report to this path.",
    )
    parser.add_argument(
        "--artifacts-dir",
        default=str(Path(tempfile.gettempdir()) / "jugg-e2e-artifacts"),
        help="Directory where failure/diagnostic artifacts are saved.",
    )
    parser.add_argument(
        "--keep-artifacts",
        action="store_true",
        help="Preserve worker/workspace directories and collect artifacts even on passing tests.",
    )
    parser.add_argument(
        "--verbose",
        "-v",
        action="store_true",
        help="Enable verbose per-test output.",
    )
    # Internal flags used by parent runner when spawning parallel worker shards.
    parser.add_argument("--_worker-id", type=int, default=0, help=argparse.SUPPRESS)
    parser.add_argument("--_test-ids-file", default=None, help=argparse.SUPPRESS)
    parser.add_argument("--_records-json", default=None, help=argparse.SUPPRESS)
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.workers < 1:
        print("ERROR: --workers must be >= 1", file=sys.stderr)
        return 2

    if args.rebuild:
        rebuild_artifacts(args.mode, REPO_ROOT)

    serials = parse_serials(args.serial)
    ctx = E2eRuntimeContext(
        repo_root=REPO_ROOT,
        mode=args.mode,
        dist_launcher=default_dist_launcher(REPO_ROOT),
        bundle_zip=find_latest_bundle_zip(REPO_ROOT),
        serials=serials,
        artifacts_dir=Path(args.artifacts_dir),
        keep_artifacts=args.keep_artifacts,
        verbose=args.verbose,
        worker_id=args._worker_id,
    )
    set_runtime_context(ctx)

    allowed_ids: Optional[set[str]] = None
    if args._test_ids_file:
        allowed_ids = set(json.loads(Path(args._test_ids_file).read_text(encoding="utf-8")))

    cases = discover_tests(
        tier=args.tier,
        suites=args.suite,
        filter_pattern=args.filter,
        allowed_test_ids=allowed_ids,
    )
    if not cases:
        print(
            f"ERROR: 0 tests matched (tier={args.tier}, suite={args.suite}, filter={args.filter!r}).",
            file=sys.stderr,
        )
        return 2

    if args.workers > 1 and len(cases) > 1:
        records = _run_parallel_workers(cases, args)
    else:
        records = _run_in_process(cases, verbose=args.verbose)

    if args._records_json:
        out_records = Path(args._records_json)
        out_records.parent.mkdir(parents=True, exist_ok=True)
        out_records.write_text(
            json.dumps([asdict(r) for r in records]),
            encoding="utf-8",
        )

    if args.junit_xml:
        write_junit_xml(Path(args.junit_xml), records, suite_name=f"jugg-e2e-{args.tier}")

    failures = sum(1 for r in records if r.outcome == "failure")
    errors = sum(1 for r in records if r.outcome == "error")
    skipped = sum(1 for r in records if r.outcome == "skipped")
    passed = sum(1 for r in records if r.outcome == "passed")
    total_time = sum(r.duration_s for r in records)

    if not args._records_json:
        print(
            f"[e2e] Summary: total={len(records)} passed={passed} "
            f"failures={failures} errors={errors} skipped={skipped} time={total_time:.2f}s",
            file=sys.stderr,
        )

    return 0 if (len(records) > 0 and failures == 0 and errors == 0) else 1


if __name__ == "__main__":
    sys.exit(main())
