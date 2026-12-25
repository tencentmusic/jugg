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
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from typing import Dict, List, Mapping, Optional, Sequence, Tuple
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

LANE_NO_DEVICE = "no_device"
LANE_SINGLE_DEVICE = "single_device"
LANE_EXCLUSIVE_MULTI_DEVICE = "exclusive_multi_device"

_NO_DEVICE_TIER3_MODULES: Tuple[str, ...] = (
    "tier3_extended.test_fault_injection_and_idle",
    "tier3_extended.test_hooks_and_remote",
    "tier3_extended.test_kotlin_agp_versions",
)
_SINGLE_DEVICE_TIER3_MODULES: Tuple[str, ...] = (
    "tier3_extended.test_hilt_and_split_fixtures",
    "tier3_extended.test_kmp_compose_runtime",
    "tier3_extended.test_special_fixtures",
)
_EXCLUSIVE_MULTI_DEVICE_MODULES: Tuple[str, ...] = (
    "tier3_extended.test_multi_device",
)


@dataclass(frozen=True)
class WorkerShardPlan:
    """Assignment for one shard worker within an execution stage."""

    worker_id: int
    lane: str
    test_ids: Tuple[str, ...]
    serials: Tuple[str, ...] = ()


@dataclass(frozen=True)
class ExecutionStagePlan:
    """Sequential execution stage whose worker shards run concurrently."""

    lane: str
    shards: Tuple[WorkerShardPlan, ...]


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
    normalized = parse_suites(suite_filters)
    if not normalized:
        return True
    module_name = test.__class__.__module__
    module_leaf = module_name.rsplit(".", 1)[-1]
    stripped_leaf = module_leaf[5:] if module_leaf.startswith("test_") else module_leaf
    for token in normalized:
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


def parse_suites(raw_suites: Optional[Sequence[str]]) -> list[str]:
    """Parse repeatable and/or comma-separated --suite flags."""
    if not raw_suites:
        return []
    result: list[str] = []
    for entry in raw_suites:
        for part in entry.split(","):
            cleaned = part.strip()
            if cleaned and cleaned not in result:
                result.append(cleaned)
    return result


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


def resolve_rebuild_tasks(mode: str, tier: str) -> Tuple[str, ...]:
    """Return Gradle tasks required to rebuild standalone artifacts for ``mode`` and ``tier``."""
    if mode == "bundle" or tier in ("1", "all"):
        return (":cmd_line:installDist", ":cmd_line:standaloneBundle")
    return (":cmd_line:installDist",)


def rebuild_artifacts(
    mode: str,
    tier: str = "1",
    repo_root: Path = REPO_ROOT,
) -> None:
    """Build required standalone Gradle tasks before running tests."""
    gradlew = repo_root / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    tasks = resolve_rebuild_tasks(mode, tier)
    print(
        f"[e2e] Rebuilding standalone artifacts via {gradlew.name} {' '.join(tasks)} ...",
        flush=True,
    )
    subprocess.run([str(gradlew), *tasks], cwd=str(repo_root), check=True)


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


def _matches_module_prefix(name: str, prefix: str) -> bool:
    return name == prefix or name.startswith(prefix + ".")


def classify_test_lane(module_or_class_name: str) -> str:
    """Classify a test module or class key into its device-concurrency lane.

    Lanes:
      - ``no_device``: freely parallelizable up to ``--workers N``.
      - ``single_device``: parallelizable only across distinct ``--serial`` values
        (max concurrency = ``max(1, len(serials))``), one disjoint serial per worker.
      - ``exclusive_multi_device``: always runs alone in its own sequential stage.
    """
    name = module_or_class_name.strip()
    if _matches_module_prefix(name, "tools.e2e.tests"):
        return LANE_NO_DEVICE

    rel = name
    suite_prefix = "tools.e2e.suites."
    if rel.startswith(suite_prefix):
        rel = rel[len(suite_prefix):]

    if _matches_module_prefix(rel, "tier1_no_device"):
        return LANE_NO_DEVICE
    if _matches_module_prefix(rel, "tier2_device_core"):
        return LANE_SINGLE_DEVICE

    for prefix in _EXCLUSIVE_MULTI_DEVICE_MODULES:
        if _matches_module_prefix(rel, prefix):
            return LANE_EXCLUSIVE_MULTI_DEVICE
    for prefix in _NO_DEVICE_TIER3_MODULES:
        if _matches_module_prefix(rel, prefix):
            return LANE_NO_DEVICE
    for prefix in _SINGLE_DEVICE_TIER3_MODULES:
        if _matches_module_prefix(rel, prefix):
            return LANE_SINGLE_DEVICE

    # Default conservatively to single_device so unclassified suites never share a device concurrently.
    return LANE_SINGLE_DEVICE


def group_cases_by_class(cases: Sequence[unittest.TestCase]) -> Dict[str, List[str]]:
    """Group TestCase IDs by fully-qualified class name so class-scoped baselines stay together."""
    groups: Dict[str, List[str]] = defaultdict(list)
    for case in cases:
        class_key = f"{case.__class__.__module__}.{case.__class__.__qualname__}"
        groups[class_key].append(case.id())
    return dict(groups)


def _pack_groups_into_buckets(
    groups: Sequence[Tuple[str, Sequence[str]]],
    bucket_count: int,
) -> List[List[str]]:
    """Greedy LPT bin-packing keeping each test class intact in a single worker bucket."""
    if bucket_count < 1 or not groups:
        return []
    buckets: List[List[str]] = [[] for _ in range(bucket_count)]
    ordered = sorted(groups, key=lambda item: (-len(item[1]), item[0]))
    for _, test_ids in ordered:
        smallest = min(buckets, key=len)
        smallest.extend(test_ids)
    return [bucket for bucket in buckets if bucket]


def select_shard_cases(
    cases: Sequence[unittest.TestCase],
    *,
    shard_index: int,
    shard_count: int,
) -> List[unittest.TestCase]:
    """Select one deterministic class-preserving static shard from ``cases``.

    Uses greedy LPT packing over test classes so every class keeps its shared baseline
    together and newly added suites are automatically distributed across CI matrix shards.
    """
    if shard_count < 1:
        raise ValueError(f"shard_count must be >= 1, got {shard_count}")
    if shard_index < 0 or shard_index >= shard_count:
        raise ValueError(
            f"shard_index must be in [0, {shard_count - 1}], got {shard_index}"
        )
    if shard_count == 1:
        return list(cases)

    class_groups = group_cases_by_class(cases)
    buckets: List[List[str]] = [[] for _ in range(shard_count)]
    ordered = sorted(class_groups.items(), key=lambda item: (-len(item[1]), item[0]))
    for _, test_ids in ordered:
        smallest = min(buckets, key=len)
        smallest.extend(test_ids)
    selected_ids = set(buckets[shard_index])
    return [case for case in cases if case.id() in selected_ids]


def plan_execution_stages(
    class_groups: Mapping[str, Sequence[str]],
    *,
    workers: int,
    serials: Sequence[str] = (),
) -> List[ExecutionStagePlan]:
    """Plan device-pool-aware sequential stages and per-stage parallel worker shards.

    Scheduling rules:
      1. ``no_device`` classes shard freely up to ``min(workers, len(groups))``.
      2. ``single_device`` classes shard up to ``min(workers, max(1, len(serials)), len(groups))``;
         when serials are supplied, each worker gets one disjoint ``--serial``.
      3. ``exclusive_multi_device`` classes always run in a final exclusive single-worker stage
         receiving all configured ``serials``.
    """
    if workers < 1:
        raise ValueError(f"workers must be >= 1, got {workers}")

    unique_serials = parse_serials(serials)

    by_lane: Dict[str, List[Tuple[str, List[str]]]] = {
        LANE_NO_DEVICE: [],
        LANE_SINGLE_DEVICE: [],
        LANE_EXCLUSIVE_MULTI_DEVICE: [],
    }
    for class_key, raw_ids in class_groups.items():
        ids = list(raw_ids)
        if not ids:
            continue
        lane = classify_test_lane(class_key)
        by_lane[lane].append((class_key, ids))

    stages: List[ExecutionStagePlan] = []
    next_worker_id = 0

    no_device_groups = by_lane[LANE_NO_DEVICE]
    if no_device_groups:
        shard_count = min(workers, len(no_device_groups))
        buckets = _pack_groups_into_buckets(no_device_groups, shard_count)
        shards: List[WorkerShardPlan] = []
        for bucket in buckets:
            shards.append(WorkerShardPlan(
                worker_id=next_worker_id,
                lane=LANE_NO_DEVICE,
                test_ids=tuple(bucket),
                serials=(),
            ))
            next_worker_id += 1
        stages.append(ExecutionStagePlan(lane=LANE_NO_DEVICE, shards=tuple(shards)))

    single_device_groups = by_lane[LANE_SINGLE_DEVICE]
    if single_device_groups:
        max_device_workers = max(1, len(unique_serials))
        shard_count = min(workers, max_device_workers, len(single_device_groups))
        buckets = _pack_groups_into_buckets(single_device_groups, shard_count)
        shards = []
        for idx, bucket in enumerate(buckets):
            assigned_serials = (unique_serials[idx],) if unique_serials else ()
            shards.append(WorkerShardPlan(
                worker_id=next_worker_id,
                lane=LANE_SINGLE_DEVICE,
                test_ids=tuple(bucket),
                serials=assigned_serials,
            ))
            next_worker_id += 1
        stages.append(ExecutionStagePlan(lane=LANE_SINGLE_DEVICE, shards=tuple(shards)))

    exclusive_groups = by_lane[LANE_EXCLUSIVE_MULTI_DEVICE]
    if exclusive_groups:
        exclusive_ids: List[str] = []
        for _, ids in sorted(exclusive_groups, key=lambda item: item[0]):
            exclusive_ids.extend(ids)
        shard = WorkerShardPlan(
            worker_id=next_worker_id,
            lane=LANE_EXCLUSIVE_MULTI_DEVICE,
            test_ids=tuple(exclusive_ids),
            serials=tuple(unique_serials),
        )
        next_worker_id += 1
        stages.append(ExecutionStagePlan(lane=LANE_EXCLUSIVE_MULTI_DEVICE, shards=(shard,)))

    return stages


def _build_worker_command(
    shard: WorkerShardPlan,
    args: argparse.Namespace,
    ids_file: Path,
    records_file: Path,
) -> List[str]:
    """Build the child subprocess command for one planned worker shard."""
    cmd: List[str] = [
        sys.executable,
        str(Path(__file__).resolve()),
        "--tier", args.tier,
        "--mode", args.mode,
        "--workers", "1",
        "--artifacts-dir", str(args.artifacts_dir),
        "--_worker-id", str(shard.worker_id),
        "--_test-ids-file", str(ids_file),
        "--_records-json", str(records_file),
    ]
    for suite_name in parse_suites(args.suite):
        cmd.extend(["--suite", suite_name])
    if args.filter:
        cmd.extend(["--filter", args.filter])
    for serial in shard.serials:
        cmd.extend(["--serial", serial])
    if args.keep_artifacts:
        cmd.append("--keep-artifacts")
    if args.verbose:
        cmd.append("--verbose")
    return cmd


def _terminate_procs(procs: Sequence[Tuple[int, subprocess.Popen, Path]]) -> None:
    for _, proc, _ in procs:
        if proc.poll() is None:
            try:
                proc.terminate()
            except OSError:
                pass
    deadline = time.monotonic() + 12.0
    for _, proc, _ in procs:
        if proc.poll() is None:
            remaining = max(0.0, deadline - time.monotonic())
            try:
                proc.wait(timeout=remaining)
            except subprocess.TimeoutExpired:
                try:
                    proc.kill()
                except OSError:
                    pass
                try:
                    proc.wait(timeout=5.0)
                except subprocess.TimeoutExpired:
                    pass


def _run_stage_shards(
    stage: ExecutionStagePlan,
    args: argparse.Namespace,
    coord_dir: Path,
) -> List[TestCaseRecord]:
    procs: List[Tuple[int, subprocess.Popen, Path]] = []
    assigned_counts: Dict[int, int] = {}
    try:
        for shard in stage.shards:
            if not shard.test_ids:
                continue
            ids_file = coord_dir / f"worker_{shard.worker_id}_ids.json"
            records_file = coord_dir / f"worker_{shard.worker_id}_records.json"
            ids_file.write_text(json.dumps(list(shard.test_ids)), encoding="utf-8")

            cmd = _build_worker_command(shard, args, ids_file, records_file)
            proc = subprocess.Popen(cmd, cwd=str(REPO_ROOT))
            procs.append((shard.worker_id, proc, records_file))
            assigned_counts[shard.worker_id] = len(shard.test_ids)

        stage_records: List[TestCaseRecord] = []
        for worker_idx, proc, records_file in procs:
            rc = proc.wait()
            assigned_count = assigned_counts.get(worker_idx, 0)
            worker_records: List[TestCaseRecord] = []
            records_file_exists = records_file.is_file()
            if records_file_exists:
                try:
                    raw = json.loads(records_file.read_text(encoding="utf-8"))
                    if not isinstance(raw, list):
                        raise TypeError(f"Expected JSON list, got {type(raw).__name__}")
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
                stage_records.extend(worker_records)
            if rc != 0:
                has_recorded_failure = any(
                    r.outcome in ("failure", "error") for r in worker_records
                )
                if not has_recorded_failure:
                    stage_records.append(TestCaseRecord(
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
            elif assigned_count > 0 and not worker_records:
                reason = (
                    "produced 0 test records"
                    if records_file_exists
                    else "without producing records"
                )
                stage_records.append(TestCaseRecord(
                    classname="tools.e2e.run_e2e",
                    name=f"worker_{worker_idx}",
                    test_id=f"tools.e2e.run_e2e.worker_{worker_idx}",
                    duration_s=0.0,
                    outcome="error",
                    message=(
                        f"Worker {worker_idx} exited with code 0 {reason} "
                        f"despite {assigned_count} assigned test(s)"
                    ),
                    error_type="WorkerProcessError",
                ))
        return stage_records
    finally:
        _terminate_procs(procs)


def _run_execution_stages(
    stages: Sequence[ExecutionStagePlan],
    args: argparse.Namespace,
) -> List[TestCaseRecord]:
    coord_dir = Path(tempfile.mkdtemp(prefix="jugg-e2e-shards-"))
    merged_records: List[TestCaseRecord] = []
    try:
        total_stages = len(stages)
        for stage_idx, stage in enumerate(stages, start=1):
            total_tests = sum(len(s.test_ids) for s in stage.shards)
            serial_desc = ""
            assigned = [",".join(s.serials) for s in stage.shards if s.serials]
            if assigned:
                serial_desc = f" serials=[{'; '.join(assigned)}]"
            print(
                f"[e2e] Stage {stage_idx}/{total_stages} ({stage.lane}): "
                f"{len(stage.shards)} worker(s), {total_tests} test(s){serial_desc}",
                file=sys.stderr,
                flush=True,
            )
            merged_records.extend(_run_stage_shards(stage, args, coord_dir))
        return merged_records
    finally:
        shutil.rmtree(str(coord_dir), ignore_errors=True)


def _print_test_plan(
    stages: Sequence[ExecutionStagePlan],
    *,
    total_cases: int,
    tier: str,
) -> None:
    """Print planned execution stages/lanes and matched test IDs to stdout."""
    total_stages = len(stages)
    for stage_idx, stage in enumerate(stages, start=1):
        stage_tests = sum(len(shard.test_ids) for shard in stage.shards)
        serial_desc = ""
        assigned = [",".join(shard.serials) for shard in stage.shards if shard.serials]
        if assigned:
            serial_desc = f" serials=[{'; '.join(assigned)}]"
        print(
            f"[Stage {stage_idx}/{total_stages}] lane={stage.lane} "
            f"workers={len(stage.shards)} tests={stage_tests}{serial_desc}"
        )
        for shard in stage.shards:
            for test_id in shard.test_ids:
                print(f"  {test_id}")
    print(f"Total: {total_cases} test(s) across {total_stages} stage(s) (tier={tier})")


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
        help="Restrict to matching suite module name(s), comma-separated or repeatable.",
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
        help=(
            "Rebuild :cmd_line:installDist (and :cmd_line:standaloneBundle when "
            "--mode=bundle or --tier is 1/all) first."
        ),
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=1,
        help="Number of parallel test shard workers (default: 1).",
    )
    parser.add_argument(
        "--shard-index",
        type=int,
        default=None,
        help="0-based static shard index for cross-runner CI sharding (requires --shard-count).",
    )
    parser.add_argument(
        "--shard-count",
        type=int,
        default=1,
        help="Total number of static cross-runner shards (default: 1).",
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
        "--list",
        action="store_true",
        help="List matched suites and test IDs without running them.",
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


def _handle_sigterm(signum: int, _frame: object) -> None:
    raise KeyboardInterrupt(f"Received signal {signum}")


def main(argv: Optional[Sequence[str]] = None) -> int:
    prev_sigterm = None
    if hasattr(signal, "SIGTERM"):
        try:
            prev_sigterm = signal.signal(signal.SIGTERM, _handle_sigterm)
        except ValueError:
            prev_sigterm = None
    try:
        parser = build_arg_parser()
        args = parser.parse_args(argv)
        if args.workers < 1:
            print("ERROR: --workers must be >= 1", file=sys.stderr)
            return 2
        if args.shard_count < 1:
            print("ERROR: --shard-count must be >= 1", file=sys.stderr)
            return 2
        if args.shard_count > 1 and args.shard_index is None:
            print("ERROR: --shard-index is required when --shard-count > 1", file=sys.stderr)
            return 2
        if args.shard_index is not None and not (0 <= args.shard_index < args.shard_count):
            print(
                f"ERROR: --shard-index must be in [0, {args.shard_count - 1}], got {args.shard_index}",
                file=sys.stderr,
            )
            return 2

        suites = parse_suites(args.suite)
        args.suite = suites
        serials = parse_serials(args.serial)

        allowed_ids: Optional[set[str]] = None
        if args._test_ids_file:
            allowed_ids = set(json.loads(Path(args._test_ids_file).read_text(encoding="utf-8")))

        cases = discover_tests(
            tier=args.tier,
            suites=suites,
            filter_pattern=args.filter,
            allowed_test_ids=allowed_ids,
        )
        if not cases:
            print(
                f"ERROR: 0 tests matched (tier={args.tier}, suite={suites}, filter={args.filter!r}).",
                file=sys.stderr,
            )
            return 2

        if args.shard_count > 1 and not args._test_ids_file:
            assert args.shard_index is not None
            total_before_shard = len(cases)
            cases = select_shard_cases(
                cases,
                shard_index=args.shard_index,
                shard_count=args.shard_count,
            )
            if not cases:
                if args.junit_xml:
                    write_junit_xml(Path(args.junit_xml), [], suite_name=f"jugg-e2e-{args.tier}")
                print(
                    f"[e2e] Shard {args.shard_index + 1}/{args.shard_count}: "
                    f"0 of {total_before_shard} test(s) assigned; skipping.",
                    file=sys.stderr,
                )
                return 0

        if args.list:
            stages = plan_execution_stages(
                group_cases_by_class(cases),
                workers=args.workers,
                serials=serials,
            )
            _print_test_plan(stages, total_cases=len(cases), tier=args.tier)
            return 0

        if args.rebuild:
            rebuild_artifacts(args.mode, args.tier, REPO_ROOT)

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

        run_started = time.monotonic()
        if args._test_ids_file or args.workers == 1 or len(cases) <= 1:
            records = _run_in_process(cases, verbose=args.verbose)
        else:
            stages = plan_execution_stages(
                group_cases_by_class(cases),
                workers=args.workers,
                serials=serials,
            )
            if len(stages) == 1 and len(stages[0].shards) == 1:
                ctx.serials = list(stages[0].shards[0].serials)
                records = _run_in_process(cases, verbose=args.verbose)
            else:
                records = _run_execution_stages(stages, args)
        wall_time = max(0.0, time.monotonic() - run_started)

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
                f"failures={failures} errors={errors} skipped={skipped} "
                f"time={total_time:.2f}s wall={wall_time:.2f}s",
                file=sys.stderr,
            )

        return 0 if (len(records) > 0 and failures == 0 and errors == 0) else 1
    finally:
        if prev_sigterm is not None:
            try:
                signal.signal(signal.SIGTERM, prev_sigterm)
            except ValueError:
                pass


if __name__ == "__main__":
    sys.exit(main())
