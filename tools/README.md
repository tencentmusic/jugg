# Tools

## knowledge_base_scenario.py

Run a local agent test without the AI knowledge base:

```bash
python3 tools/knowledge_base_scenario.py remove
python3 tools/knowledge_base_scenario.py recover
```

`remove` removes the mandatory AI workflow and all `docs/ai` references from
`AGENTS.md`, then deletes `docs/ai`. It requires both targets to be clean,
including untracked and ignored files. Changes remain unstaged; do not commit
the scenario deletions. Other development rules remain in `AGENTS.md`.

`recover` runs `git checkout -- AGENTS.md docs/ai`, restoring tracked files from
the index and discarding working-tree edits in those paths. Run it before
resuming normal development. Both commands locate the repository from the script
path and can be invoked from any working directory.

## layout-dump-viewer.html

Open `tools/layout-dump-viewer.html` in a modern desktop browser, then choose,
drop, or paste a Jugg `layout-dump` JSON file in `ui` or `interaction` mode.
The viewer is a self-contained local page with no build step, server, network
dependencies, or uploads.

- Select a node in the wireframe or tree to inspect its bounds, size, attributes,
  and original JSON. Search by text, id, class name, or content description.
- Drag the canvas to pan; scroll to zoom. With the canvas focused, use `+` / `-`
  to zoom, arrow keys to pan, and `0` to fit the current view.
- Click again at the same position, or Alt-click, to choose among overlapping
  nodes. Candidates use output-tree depth and order, not Android drawing order.
- Use the window selector for multi-window files. Focus a subtree, temporarily
  hide a branch, or restore hidden branches to reduce clutter. These actions
  only change the viewer state.
- Enable hidden or offscreen content when needed. **Locate node** also reveals
  the selected branch and its bounds. Missing or zero-area bounds remain
  inspectable in the tree without a rectangle.

Coordinates use the file's declared bounds unit without density conversion.
Text and image placeholders only illustrate layout; the viewer does not
reconstruct fonts, images, ancestor clipping, or actual occlusion. The `ui`
tree preserves the captured structure; `interaction` can prune containers and
promote children. A `jugg_details` child is an omission notice, not a control;
the viewer cannot recover omitted descendants. Review the footer for
`truncated`, warnings, node diagnostics, and unknown units. Subtree roots do
not establish the owning window's viewport.

## fetch_github_issue.py

`fetch_github_issue.py` reads a GitHub Issue through the read-only GitHub REST
API. It does not use MCP, modify the Issue, or store credentials.

Basic usage:

```bash
python3 tools/fetch_github_issue.py \
  https://github.com/tencentmusic/jugg/issues/37
```

The default output is Markdown and includes the Issue body, all comments, labels,
state, and detected Jugg Report IDs. Use `--json` for structured output or
`--no-comments` when only the Issue body is needed.

If an unauthenticated GitHub API request is rate-limited with HTTP 403/429, the
script automatically reads GitHub's public Issue page and its embedded
structured data instead.

For public Issues, no token is normally required. For private repositories or
GitHub API rate limits, set a GitHub personal access token in the environment:

```bash
export GITHUB_TOKEN="<your-token>"
python3 tools/fetch_github_issue.py \
  https://github.com/tencentmusic/jugg/issues/37
```

Do not put the token in the command line, repository files, Issue body, or chat
messages. The script only reads `GITHUB_TOKEN` at runtime.

## collect_jugg_scene.command

`collect_jugg_scene.command` collects a local Jugg troubleshooting scene into one
folder. It is intended for on-site extraction when a user machine has useful
`build/jugg` state but you do not want to manually pick files one by one.

Double-click the script on macOS, input the Android project directory, then use
the generated `jugg_scene_*` folder beside the script. Finder opens the folder
after collection. Git Bash or WSL can run the same script on Windows.

To collect a scene on a user's machine that does not have this repository,
send `tools/collect_jugg_scene_prompt.md` as-is. The user pastes the whole file
into their Android project's coding agent. The agent downloads
`tools/collect_jugg_scene.command` from the public GitHub repository, runs it
with `--output-root` on the desktop and `--zip`, then the user sends back the
revealed `jugg_scene_*.zip`.

Command-line usage:

```bash
tools/collect_jugg_scene.command /path/to/android/project
tools/collect_jugg_scene.command /path/to/android/project --package-name com.example.app
tools/collect_jugg_scene.command /path/to/android/project --device-serial emulator-5554
tools/collect_jugg_scene.command /path/to/android/project --skip-adb --no-open
tools/collect_jugg_scene.command /path/to/android/project --output-root /tmp/jugg-scenes
tools/collect_jugg_scene.command /path/to/android/project --output-root ~/Desktop --zip
```

Collected content:

- `build/jugg/log`: compile and logcat logs.
- `build/jugg/database`: project info, compile context, deploy history and other state.
- `build/jugg/build/staging`: staged overlay or dex outputs.
- `build/jugg/build/compiled`: compiled outputs when present.
- `build/jugg/classpath`: classpath inventory, mapping-like text files, and all
  discovered `R.jar` candidates with path, size, mtime, and SHA-256 metadata.
- APK files under `build/jugg/classpath/apk`; copied by default.
- Git metadata and optional `adb devices`, crash buffer, and logcat tail snapshots.
- ADB resolution metadata in `meta/adb_resolution.txt`. The collector checks
  `PATH`, Android SDK environment variables, project `local.properties`, and
  standard SDK directories on macOS, Linux, and Windows so double-click or Git
  Bash launches can still find ADB.
- ADB device selection metadata in `meta/adb_targets.txt`; when multiple online
  devices are connected, each device is collected under `device/devices/<serial>`.
  Pass `--device-serial` or set `ANDROID_SERIAL` to collect only one device.
- Device APK paths and pulled device APK files when a package name can be
  inferred from Jugg project info or is passed by `--package-name`.
- Device direct overlay dex files from `run-as <package> code_cache/.overlay`.
- Device overlay inventory plus every `resource.ap_`, `resources.arsc`,
  `.jugg_compat_deploy_enable`, and overlay `id` file found under
  `run-as <package> code_cache/.overlay`.
- APK consistency diagnostics in `device/apk_consistency.txt`, based on exact
  sha256 matches between local APK files and pulled device APK files.

## e2e/ (Standalone CLI E2E Suite)

`tools/e2e/run_e2e.py` runs isolated real-process E2E suites against Jugg's
standalone CLI and daemon using Python 3.7+ standard library `unittest` (no
third-party pip dependencies). Every worker uses an isolated `jugg --config`
file with a dedicated `juggRootDir`, `processLeaseDir`, and loopback port range
outside `12320..12329`, leaving the developer's `~/.jugg` and running Android
Studio untouched.

Tiers (`--tier`):

- `harness`: Harness unit tests and real-process isolation smoke (`tools/e2e/tests/`).
- `1`: No-device standalone suite (`tools/e2e/suites/tier1_no_device/`).
- `2`: Single-emulator core deploy/UI/instrument/release/report suite (`tools/e2e/suites/tier2_device_core/`).
- `3`: Extended matrix — special fixtures, multi-device, Kotlin/AGP versions, hooks, remote compile, fault injection and idle timeout (`tools/e2e/suites/tier3_extended/`).
- `all`: Runs Tiers 1, 2, and 3 in sequential device-pool-aware stages.

Common CLI invocations:

```bash
# Harness self-tests
python3 tools/e2e/run_e2e.py --tier harness --verbose

# Tier 1 no-device suite with 2 parallel workers and JUnit XML output
python3 tools/e2e/run_e2e.py --tier 1 --workers 2 --junit-xml /tmp/jugg-tier1.xml --verbose

# Tier 2 single-device suite (auto-selects/boots an emulator, or targets explicit serials)
python3 tools/e2e/run_e2e.py --tier 2 --serial emulator-5554 --verbose

# Parallel Tier 2 across two emulators (each worker gets one disjoint --serial)
python3 tools/e2e/run_e2e.py --tier 2 --workers 2 --serial emulator-5554,emulator-5556

# List matched tests and planned stages without running them
python3 tools/e2e/run_e2e.py --tier all --list

# Run a single suite module or test regex, rebuilding :cmd_line:installDist first
python3 tools/e2e/run_e2e.py --tier 1 --suite test_settings --filter test_settings_default --rebuild
```

Key flags:

- `--tier {harness,1,2,3,all}`: Suite tier to run (default `1`).
- `--suite <name[,name...]>`: Restrict to matching suite module name(s), comma-separated or repeatable.
- `--filter <pattern>`: Substring or regex matched against full test IDs.
- `--list`: Print planned stages/lanes and matched test IDs without rebuilding or running tests.
- `--mode {dist,bundle}`: Launch via `:cmd_line:installDist` (default) or installed `:cmd_line:standaloneBundle` ZIP.
- `--rebuild`: Build `:cmd_line:installDist` (and `:cmd_line:standaloneBundle` when `--mode bundle` or `--tier` is `1`/`all`) first.
- `--workers <N>`: Parallel worker shards (default `1`). `no_device` classes shard up to `N`; `single_device` classes cap concurrency at `max(1, len(serials))` with disjoint `--serial` per worker; `test_multi_device` always runs alone in a final sequential stage.
- `--serial <serial[,serial...]>`: Target ADB device serial(s), repeatable or comma-separated.
- `--junit-xml <path>`: Write merged standard JUnit XML report.
- `--artifacts-dir <dir>` / `--keep-artifacts`: Configure diagnostic artifact output directory and preserve artifacts on passing tests.
- `--verbose` / `-v`: Enable verbose per-test output.

Independent Gradle forwarding tasks (`group = 'verification'`, intentionally NOT
wired into `:cmd_line:test` or `check`):

```bash
./gradlew :cmd_line:e2eHarness
./gradlew :cmd_line:e2eTier1 -Pe2eWorkers=2 -Pe2eVerbose
./gradlew :cmd_line:e2eTier2 -Pe2eSerial=emulator-5554
./gradlew :cmd_line:e2eTier3 -Pe2eSuite=test_fault_injection_and_idle
./gradlew :cmd_line:e2eAll -Pe2eWorkers=2 -Pe2eSerial=emulator-5554,emulator-5556
```

Supported Gradle forwarding properties: `-Pe2ePython` (explicit Python 3.7+
executable path), `-Pe2eWorkers`, `-Pe2eSerial`, `-Pe2eFilter`, `-Pe2eSuite`
(comma-separated), `-Pe2eMode`, `-Pe2eJunitXml` (defaults to
`cmd_line/build/test-results/e2e/<taskName>.xml`), and `-Pe2eVerbose`.

## Legacy IDE MCP Debug Scripts (`mcp_e2e.sh`, `mcp_viewhierarchy_e2e.sh`)

`tools/mcp_e2e.sh` and `tools/mcp_viewhierarchy_e2e.sh` are legacy manual shell
debug scripts that probe an already-running IDE MCP server on ports
`12320..12329`. They are superseded by `tools/e2e/run_e2e.py` for automated
standalone CLI E2E verification.
