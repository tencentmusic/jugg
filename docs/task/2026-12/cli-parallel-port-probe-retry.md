# CLI Parallel Port Probe Retry (`M8-08`)

## Goal

Fix `discover_runtime_endpoints()` in `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py` so its single short retry pass:
1. Retries only ports whose initial probe failed with a retryable error (`not result.ok and result.retryable`), never re-probing `connection refused` / `ECONNREFUSED` or other non-retryable ports.
2. Executes the retry pass concurrently via `_scan_ports(retry_ports)` instead of sequentially probing ports in a `for` loop.

## Scope

- `docs/skills/jugg-android-dev-loop/scripts/py/jugglib.py`
- `docs/skills/jugg-android-dev-loop/tests/test_jugglib.py`
- `docs/task/2026-12/cli-parallel-port-probe-retry.md`

## Root Cause & Approach

Commit `7c3a8d960` converted the initial scan in `discover_runtime_endpoints()` to parallel `_scan_ports(range(12320, 12330))` so slow Windows probes do not linearly consume the 60-second standalone startup budget. However, the retry branch still checked `if any(result.retryable for result in results.values()):` and then looped sequentially over `range(12320, 12330)`, calling `_probe_port(port)` for every non-OK port—including non-retryable `connection refused` ports.

This violated `docs/ai/08_cli_tools_list.md` §3.3 ("Only timeout, HTTP 5xx, or unexpected probe exceptions get one short retry; plain connection refusal does not") and reintroduced sequential multi-second delays per poll iteration whenever even one port returned a transient retryable error.

Minimal fix in `discover_runtime_endpoints()`:
- Collect `retry_ports = [port for port, result in results.items() if not result.ok and result.retryable]`.
- When `retry_ports` is non-empty, sleep `0.2` seconds and call `results.update(_scan_ports(retry_ports))`, preserving port insertion order and running retry probes concurrently only for retryable ports.

## TDD Verification

### Phase A — RED (before production change)

Command:
```bash
python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py -k "test_discover_runtime_endpoints_" -v
```

Result: `FAILED (failures=1, errors=1)`
- `test_discover_runtime_endpoints_does_not_retry_connection_refused_ports`: `AssertionError` — ports `12322..12329` (`ECONNREFUSED` / `ConnectionRefusedError`) were probed twice (`2`) instead of once (`1`).
- `test_discover_runtime_endpoints_retries_retryable_ports_in_parallel`: `threading.BrokenBarrierError` at `jugglib.py:300` (`result = _probe_port(port)`), proving retry probes executed sequentially rather than concurrently.

### Phase B — GREEN (after minimal fix)

Commands:
```bash
python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_jugglib.py -v
python3 -m unittest docs/skills/jugg-android-dev-loop/tests/test_cmd_settings.py docs/skills/jugg-android-dev-loop/tests/test_cmd_status.py docs/skills/jugg-android-dev-loop/tests/test_cmd_version.py
python3 -m unittest discover -s docs/skills/jugg-android-dev-loop/scripts/py -p 'test_*.py'
python3 tools/check_python_compat.py --target jugg_cli
```

Result:
- `test_jugglib.py`: `Ran 104 tests in 1.003s — OK` (including both new regression tests; 30x concurrency stress loop passed).
- Adjacent CLI tests: `Ran 9 tests — OK` and `Ran 35 tests — OK`.
- `check_python_compat.py --target jugg_cli`: exited `0` (AST syntax compatibility verified for Python 3.7+).

## Remaining Work

- Coordinate `CLI_VERSION` (`cmd_version.py`) and `SKILL.md` version/date bumps (per `docs/ai/08_cli_tools_list.md` §3.7) when consolidating CLI bugfix PRs onto the release branch.
