# Jugg CLI Commands and MCP Mapping

> Last verified: 2026-12-25
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope and Source Owners

`jugg` is a Python MCP client (`jugg` -> MCP -> IDEA/Standalone), except local-launcher `stop` and `install-skills`. `list-projects` and `get-compile-status` are internal MCP tools, not CLI commands.

> **CI out of scope**: IDE-free CI (`CmdLine`, `BuildGradleBaseCommand`, `BuildIncrementalApkCommand`, `CiProjectInfo`, `cmd_line/src/demo/jugg_ci/build.py`) is outside CLI scope; see `04_engineering_compat.md#5-ide-free-ci-commands` only when CI is requested.

- `[Owners]` `docs/skills/jugg-android-dev-loop/scripts/{jugg.py,py/help_registry.py,py/jugglib.py,py/jugg_paths.py,py/cmd/cmd_*.py}`; `docs/skills/hooks/{hook_common,edit,command,stop}.py`; `JuggCliAutoUpdater.kt` + `SKILL.md`.

## 2. Public Command Index (23 Commands)

Run `jugg --help` / `jugg <cmd> --help` (`help_registry.py`, offline) for flags. Kebab-case accepts camelCase where defined; omitted flags are omitted from MCP payloads. MCP semantics live in `08_mcp_tools_list.md`.

| Command | MCP / Host | CLI delta / gotcha |
|---|---|---|
| `settings` | Global MCP | Empty = `list`; camelCase keys; `--confirm true\|false`; rejects `--serial`/`--if-compiling`. |
| `run-config` | MCP | Empty = `list`; rejects `--serial`, `--if-compiling`, plaintext `remoteSshPassword` (use key/env/stdin/prompt/file/unset). |
| `cache` | MCP | `copy --from`, `save [--name]`, `restore [--name \| --id]`, `list [--all]`, `drop <id>`; resolves `--from` vs CWD -> absolute `sourceProjectDir`; rejects `--serial`/`--if-compiling`. |
| `version` | Global MCP | No `projectDir`; JSON wraps `{cliVersion, plugin: structuredContent}`. |
| `install-skills` | Local launcher | `JuggSkillsSetupService` without daemon; `--serial`/`--if-compiling`/`--runtime idea` fail; `agents` (alias `.agents`) targets `~/.agents/skills/` (skills only, skipped in `auto` when dedicated clients exist unless already installed). |
| `stop` | Local launcher | Stops **all** standalone daemons under active Jugg root (keeps history/logs); `--project-dir` ignored; `--runtime idea` fails. |
| `compile` | MCP | Async-polled; ignores `--serial`. |
| `deploy`, `gradle-build`, `clean-reinstall` | MCP | Async-polled; omits `waitAppReadyAfterSuccess`. |
| `restart` | MCP | Omits `waitAppReadyAfterSuccess`; succeeds after force-stop without launch/HOME Activity. |
| `instrument` | MCP | Async-polled; needs `--source-path` + `enabledAndroidTest=true`; rejects legacy `--package`/`--testPackage`/`--testsRegex`/`--regex`/`--clazz`/`--instrumentationRunner`/`-e`. |
| `status` | MCP | Nonblocking read-only snapshot if lock busy; `isCompiling` is Runtime-local. |
| `layout-dump` | MCP | Sparse JSON (`interaction` default, `ui` full tree), inline ≤ 16 KiB (`08_mcp_layout_verify_design.md`). |
| `tap` | MCP | Absolute `--x`/`--y` **require explicit `--unit dp\|px`** (`--unit` alone fails); use `dp` for `view-locate` or dump `units.bounds`. |
| `view-locate`, `view-inspect`, `devices`, `activity-stack`, `wait-logs` | MCP | Direct wrappers (`view-inspect`: positional `expressions[]`; `wait-logs`: Java regex `--marker`). |
| `exec` | MCP | Immediate (`--code`/`--file`/`-` stdin, raw code preserved without `normalize_args`) or JVMTI breakpoint probes (`--at` [+ `--vars` or `--code`], `--max-hits`, `--poll`, `--list`, `--clear [probeId]`); mutually exclusive modes; optional `--lang`, `--import`, `--thread` (immediate only), `--allow-write`, `--depth`, `--timeout-ms` (immediate only). |
| `remote-command` | MCP | Rejects local projects before confirm; explicit user auth for `--confirm true`; ignores `--serial`. |
| `report` | `report-prepare` -> `report-upload` | Always prompts interactively even under `--console=json` (Enter/`y`/`yes` uploads; else/EOF keeps ZIP; no `--yes`; ignores `--serial`). |

- `[Global flags]` Before subcommand: `--console=plain|rich|json` (direct `jugg.py` -> `plain`, wrappers -> `rich`), `--project-dir`/`--projectDir`, `--serial`, `--runtime idea|standalone`, `--if-compiling`/`--ifCompiling` `wait|interrupt`, `--config PATH`/`JUGG_CONFIG` (`--config` wins, overrides ambient `JUGG_*`, propagates root/ports/leases to daemons/`stop`; `--runtime` overrides `config.runtime`; see `06_e2e_testing.md`).

## 3. Routing, Polling, and Hook Pitfalls

- `[Parent/child routing]` Nearest upward `settings.gradle(.kts)` first. Without one or `--project-dir`, checks running Runtimes (IDEA first) for a unique child under CWD, else scans depth ≤ 2 for a unique child `settings.gradle(.kts)` (fails if ambiguous).
- `[IDEA vs Standalone ownership]` Auto-selection requires exact ownership of that Gradle root so a parent IDEA project never captures an independent nested project; explicit `--project-dir` allows longest-prefix match to an initialized parent. IDEA beats Standalone unless `--runtime` forces Host; else reuses/launches Standalone. Port stays fixed per call; `JUGG_PORT_CACHE`/`JUGG_CACHE_DIR` prioritize probing only; macOS matching is case-folded.
- `[settings routing]` Prefers a supported Runtime owning candidate project, then any supported Runtime, else starts zero-project Standalone (`~/.cache/jugg/standalone_startup.log`); never registers CWD.
- `[Discovery & port scan]` Parallel probe `12320..12329` (`version` + `list-projects`), capping `jugglib._scan_ports` threads at `min(len(port_list), 32)` for wide `portRange`; 1 retry on timeout/5xx (not ECONNREFUSED). `cmd_remote_command` passes `timeout = timeoutSeconds + 60` so CLI HTTP outlives the server watchdog.
- `[Launch lock]` `<globalRoot>/locks/standalone.launch.lock` (`JUGG_STANDALONE_LAUNCH_LOCK`; 75s lock / 60s launch / 60s init; launcher `<globalRoot>/standalone/bin/jugg-standalone(.bat)` via `JUGG_STANDALONE_LAUNCHER`).
- `[Paths & hook gate]` `jugg_paths.py` resolves `~/.juggdir` (fallback `~/.jugg`). Log: `build/jugg/log/standlone_cli/standalone_startup.log`. `JUGG_CALLER=hook` launches/registers only if `build/jugg/database/compile_context.db/complete_flag` exists.
- `[--serial & targetDevices]` Injected only into the 14 device tools + `report-prepare`; overrides IDEA selection or `ANDROID_SERIAL` for this call only; resolved targets appear in `targetDevices` (`[{serial, name, api}]`).
- `[Polling & downgrade]` `--if-compiling wait` (default, CLI-only) polls `status.isCompiling` every 5s; `interrupt` triggers immediately. Triggers send `_meta.softTimeoutMs=1000`, poll `get-compile-status(jobId, waitTimeoutMs=5000)` keeping `logPath`. Check `isCompileSuccess`, `isDeploySuccess`, `data.status`. Downgrade auto-authorizes uninstall+reinstall (clears data; no `adb install -d`). Ctrl-C exits `130`.
- `[Structured fields vs detail]` **Never drop structured fields (`runResult`, `isCompileSuccess`, `isDeploySuccess`, `targetDevices`) when omitting `detail` on success**: success emits `message`/`logPath` + structured fields without `detail`; only failure/cancel with diagnostics emits `detail`/`detailLength`/`detailTruncated`.
- `[Hook discovery]` `hook_common.discover_available_projects` uses `compile_context.db/complete_flag` as sole Jugg marker (pruning children on root match, else scanning <= 2 non-hidden levels); `read_status_snapshot` passes `--full-info true` so 20-file truncation cannot fool Stop hook.
- `[Hook sessionWriteFiles]` Stores canonical full paths (via `base_cwds`), matched with `os.path.normcase` against `status.data.files` (out-of-project edits skip unless in `status`; `lastWriteTimeMs > lastCompileTimeMs + 999` covers 1s precision).
- `[Hook guards]` Skip when `hasBeenFullCompiled=false`; `executionType=remote` blocks first raw Gradle command even without session writes (`executionType` is configured Gradle fallback host, not incremental/adb host).
- `[Cursor / Antigravity hooks]` Cursor Claude imports check `cursor_version`: if `~/.cursor/hooks.json` owns that event (`--client cursor` + standard matcher/script), imported Claude emits `{}`; else shares `~/.cursor/session`. Antigravity shares `hook_state_cwd`: `edit.py` records affected Gradle roots, `command.py` falls back to them (filtering by path refs), `stop.py` checks them after session writes.
- `[Stop hook wire protocols]` `docs/skills/hooks/stop.py` diverges per client: Claude blocks via `stderr + exit 2` (`stdout` loops); Codex/Claude retry-release warnings require JSON `stdout` `systemMessage + exit 0` (`stderr` is hidden); CodeBuddy uses `stopReason + exit 2`; Cursor/Antigravity use JSON + `exit 0`.
- `[Pre-compile policy]` Direct `gradle-build` before first compile only for this change's unsupported generation/inputs, confirmed instrumentation dependency of recompiled files, or confirmed policy limits—not merely a declared plugin/processor (Kuikly append-only, Moshi KSP1-only, Hilt reuses baseline).

## 4. CLI and Skill Version Rules

- `[Python 3.7+]` `docs/skills/python_compat.json` checked via `tools/check_python_compat.py --target jugg_cli` (`--strict-runtime` needs `python3.7`); wrappers try `python3` -> `python` -> `py -3`.
- `[CLI_VERSION vs SKILL.md version:]` `CLI_VERSION` (`cmd_version.py`) is CLI version; `JuggCliAutoUpdater` compares bundled `docs-skills.zip` `SKILL.md` `version:` vs `~/.jugg/skills/jugg-android-dev-loop/SKILL.md` to update `~/.jugg/bin`, hooks, and skills. **Always bump BOTH `CLI_VERSION` AND `SKILL.md` `version` + `date`** on any CLI, help, hook, or skill edit.

## 5. Related

`08_mcp_tools_list.md`, `08_mcp_design.md`, `06_e2e_testing.md`, `06_android_test.md`.
