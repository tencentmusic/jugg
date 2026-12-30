---
title: CLI commands
description: Summarizes the global options, public subcommands, and commonly used options of the jugg CLI.
status: active
tags:
  - reference
  - cli
---

# CLI commands

This page is a quick reference for `jugg` CLI commands and options. It does not explain when to use the CLI. See [Jugg CLI](../capabilities/tools/cli.md) for its scope and usage recommendations, and [CLI guide](../guide/cli.md) for step-by-step instructions.

## Command syntax

```bash
jugg [--console=plain|rich|json] [--project-dir <path>] [--serial <adbSerial>] [--if-compiling wait|interrupt] <subcommand> [options]
jugg help <subcommand>
```

## Global options

| Option | Description |
|---|---|
| `--console=plain` | Plain-text output without a spinner. This is the default when the Python script is run directly. |
| `--console=rich` | Spinner output for interactive terminals. This is the default for the shell wrapper. |
| `--console=json` | Outputs MCP `structuredContent` JSON for scripts and Agents. |
| `--project-dir <path>` | Specifies the MCP `projectDir` directly and skips automatic matching against the current directory. |
| `--serial <adbSerial>` | Selects an online device for commands that support targeting. Reports accept this option for compatibility but ignore its value. |
| `--if-compiling wait` | Waits for an existing compilation to finish before triggering a compile-related command. This is the default. |
| `--if-compiling interrupt` | Triggers a new task without waiting for the old task and uses the server-side interruption semantics. |

Camel-case global options such as `--projectDir` and `--ifCompiling` are normalized to kebab-case.

## Public subcommands

| Subcommand | Purpose |
|---|---|
| `settings` | Lists, reads, sets, or resets global settings. |
| `run-config` | Lists, inspects, selects, creates, updates, or deletes project run configurations (including remote compile). |
| `cache` | Copies a compilation baseline from another local checkout, or saves, restores, lists, and drops bounded cache snapshots. |
| `export-apk` | Writes compiled incremental outputs into baseline APK(s) and re-signs them into an output directory. |
| `version` | Displays the CLI version and plugin version. |
| `compile` | Runs Jugg compilation without deployment. |
| `deploy` | Compiles and deploys. |
| `gradle-build` | Forces a Gradle build, then continues with installation/startup. |
| `clean-reinstall` | Clears app data and reinstalls the APK. |
| `restart` | Restarts the target app. |
| `instrument` | Runs tests from an androidTest source file anchor. |
| `status` | Shows device, fallback, uncompiled file, and androidTest baseline status. |
| `layout-dump` | Exports interaction/ui sparse JSON. |
| `view-locate` | Finds an element by text, resource id, or content-desc. |
| `view-inspect` | Reads read-only View properties through reflection, including getters, Kotlin properties, and public fields. |
| `tap` | Performs a tap, long-press, or swipe. |
| `devices` | Lists connected devices. |
| `activity-stack` | Shows the Activity stack. |
| `remote-command` | Runs one non-interactive command in the remote project directory without exposing SSH credentials; requires explicit user authorization (`--confirm true`). |
| `report` | Prepares a diagnostic bundle, uploads it after confirmation, and returns a Report ID. |
| `wait-logs` | Waits for an app log marker, crash, or timeout. |

## Global settings

```bash
jugg settings list
jugg settings get maxCompileSourceModules
jugg settings set maxCompileSourceModules 30
jugg settings set isEmbeddedToApk true --confirm true
jugg settings reset isEnableBackupClasspath --confirm true
```

`jugg settings` also lists settings. Keys use the exact camelCase names shown by list. Values are parsed using each setting's type: strict booleans, integers, strings, record JSON arrays, or a compile-template JSON object. Invalid values fail without saving. Runtime capabilities shown as read-only cannot be changed.

Settings are global and persist in `~/.jugg/settings.json`, shared by Android Studio and standalone using the same settings root. Runtime selection is automatic; `--runtime` only chooses the process handling the request. These commands work without an open project or connected device. `--project-dir` is a routing hint; `--serial` and `--if-compiling` are rejected.

List includes key, value, and description. Get includes key/value; set/reset include key, previousValue, value, and changed. Guarded changes return `CONFIRMATION_REQUIRED` with the same prompt as Android Studio. Review it, then retry with explicit `--confirm true`; missing or false confirmation saves nothing. JSON failures exit nonzero. Template passwords and environment values are redacted in output, and redacted placeholders cannot be saved.

Changing Backup classpath invalidates each project's old baseline before its next operation. Explicit device compatibility changes schedule reinstall. See [Configuration](./configuration.md) for storage and settings meanings.

## Project run configurations

```bash
jugg run-config
jugg run-config list
jugg run-config get [--target <name|uuid>]
jugg run-config fields
jugg run-config select <name|uuid>
jugg run-config create "app remote" --from "app debug" --select --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev
jugg run-config set isRemoteCompile false
jugg run-config set --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev --password-env JUGG_REMOTE_PWD
jugg run-config set --unset remoteSyncExcludePatterns
jugg run-config set --reset-remote
jugg run-config delete "app remote"
```

`jugg run-config` defaults to `list`. It manages project-level run configurations (build command, output APK pattern, androidTest toggle, custom APK install/sign scripts, and remote compilation settings) on both Android Studio and standalone runtimes. Use `jugg run-config fields` to inspect exact camelCase keys, types, defaults, and sensitive markers. No `--confirm true` is required; `--serial` and `--if-compiling` are rejected. Mutations are rejected while compilation is running. `delete` refuses to remove the last remaining configuration and switches current to the first remaining configuration when deleting the active one.

To keep SSH credentials out of shell history and agent transcripts, the CLI rejects plaintext `remoteSshPassword` in `set <key> <value>`, `--set`, and `--json`. Leave `remoteSshPassword` empty to use `~/.ssh` keys, pass a key path via `--ssh-key <path>`, or provide a password locally via `--password-env <ENV_VAR>`, `--password-stdin`, `--password-prompt` (TTY only), or `--file <local-json>` (which also accepts Android Studio's `Copy config` JSON format). Output redacts `remoteSshPassword` and `environmentVariables` to `<redacted>` and rejects writing `<redacted>` back.

## Compilation cache reuse and snapshots

```bash
jugg cache copy --from <source-project-dir>
jugg cache save [--name <name>]
jugg cache restore [--name <name>]
jugg cache list [--all]
jugg cache drop <id>
```

- `copy --from <path>` initializes the target Standalone project and performs eligible worktree Run Configuration migration before checking compatibility, then copies an existing full-build baseline from another local checkout or Git worktree into the current project's private Jugg cache (`build/jugg/`) without modifying the target's Gradle `build/` directory, overwriting an already-ready baseline, or copying SSH/install/signing credentials. Initialization failures return `PROJECT_NOT_INITIALIZED`.
- `save` and `restore` manage bounded per-project snapshots stored under `<globalRoot>/cache-snapshots/` (a main Git checkout and its linked Git worktrees share one repository snapshot pool and named `--name` slots; standalone Google `repo --reference` checkouts keep separate pools and share snapshots read-only). Omitting `--name` uses the current Git branch (or `detached/<commit>`) and compile-command slot, and `restore` without `--name` prefers the snapshot matching the currently selected run configuration. All snapshots (named or default) follow uniform LRU eviction when quotas are exceeded.
- Both `copy` and `save` capture the current incremental outputs. If the source runtime stopped before deployment, Jugg may lack the complete list of compiled files and reject the export with `sourceInvalid`. Finish the intended deployment or rebuild the source baseline before retrying. Gradle commands containing suspected credentials also block export.
- `list` shows snapshots across the current project's main checkout and linked Git worktrees, including snapshots saved in a temporary linked worktree that was later removed (`--all` lists all projects and removed standalone directories, showing each snapshot's originating checkout path and marking `[missing]` when removed); `drop <id>` removes a snapshot by the exact immutable ID reported by `list`.
- `--serial` and `--if-compiling` are rejected for `cache`.
- `maxCacheSnapshotsPerProject` defaults to `5` snapshots per project (shared across a main Git checkout and its linked Git worktrees). `maxCacheSnapshotSizeGiB` defaults to `10` GiB of logical file sizes across all projects. Both accept positive integers. Lowering a limit keeps existing snapshots. When the per-project count limit is reached or already-stored snapshots exceed `maxCacheSnapshotSizeGiB`, the next save evicts the least recently used idle snapshots in that project back within the limits (never evicting snapshots actively in use or an incoming recovery target). If that is insufficient, the save fails with `quotaExceeded`. `cacheBackupOnCompileCommandChange` (`ask` default, `auto`, or `never`) controls interactive IDE backup behavior before a Git branch or compile-command switch overwrites the active baseline and does not trigger implicit backups in CLI/MCP runs. See [Branch and worktree cache snapshots](../guide/cache-snapshots.md) for the Android Studio UI workflow.

## Multiple-device behavior

- `compile`, `status`, and `devices` do not require a unique device.
- `deploy`, `clean-reinstall`, and `instrument` target all selected devices when `--serial` is omitted.
- `restart` restarts all selected devices when `--serial` is omitted.
- Single-device UI, Activity stack, and log-wait operations return `MULTIPLE_DEVICE` when several target devices are available. Use `--serial` to select one.
- `report` accepts but ignores `--serial`; the diagnostic bundle collects error logs from all target devices on a best-effort basis.

## Compilation and deployment

```bash
jugg compile
jugg deploy --always-restart-app false
jugg gradle-build
jugg clean-reinstall
jugg export-apk [--output-dir <path>]
jugg restart
```

| Command | Common options | Description |
|---|---|---|
| `compile` | None | Compiles without deployment. |
| `deploy` | `--always-restart-app <true|false>` | `false` allows HOT RELOAD when the requirements are met. |
| `gradle-build` | None | Forces a Gradle build and outputs a log summary if it fails. |
| `clean-reinstall` | None | Recovers from inconsistencies between local history and the installed state on the device. |
| `export-apk` | `--output-dir <path>` | Exports compiled incremental results into re-signed `jugg_inc_*.apk` file(s) (defaults to `<projectDir>/build/jugg/export_apk`); rejects `--serial` and `--if-compiling`. |
| `restart` | None | Restarts the app on all target devices when no serial is specified. |

> [!IMPORTANT]
> Check both `isCompileSuccess` and `isDeploySuccess` for the final state of `deploy` or `gradle-build`. Successful compilation does not mean that deployment succeeded.

A successful `deploy` message shows `Deployed files (total: N)` and the files successfully deployed in this invocation, including files compiled earlier and deployed now. N is 0 when no files were deployed. The two success flags indicate successful workflow completion, including runs with no changes. A `compile` message lists files successfully compiled in the current invocation.

## Android Test

```bash
jugg instrument --source-path app/src/androidTest/java/example/FooTest.kt
jugg instrument --source-path app/src/androidTest/java/example/FooTest.kt --class example.FooTest --method testLogin
```

| Option | Description |
|---|---|
| `--source-path` / `--sourcePath` | Required. Used to resolve the module and Test APK. |
| `--class` | Test class. May be omitted for a file that contains a single class. |
| `--method` | Test method. The class must already be uniquely identified. |
| `--runner` | Instrumentation runner override. |
| `--extras` | Semicolon-separated `k=v;k2=v2` arguments. |

Legacy entry points and aliases such as `--package`, `--testsRegex`, `--regex`, `--clazz`, `--instrumentationRunner`, and `-e` are not supported.

## Status and devices

```bash
jugg status --refresh-changes true
jugg devices
jugg activity-stack
```

| Command | Common options | Description |
|---|---|---|
| `status` | `--refresh-changes <true|false>` | Whether to refresh git-tracked changed files first. |
| `devices` | None | Returns the device list and marks the selected device. |
| `activity-stack` | None | Returns the top Activity and Activity stack. |

## UI tools

```bash
jugg layout-dump --mode interaction
jugg layout-dump --mode ui --include-gone --all-windows
jugg view-locate --resource-id login_button
jugg view-inspect --text 登录 getText() isEnabled()
jugg view-inspect --resource-id bubble_container layoutParams.leftMargin getLayoutParams().getMarginStart()
jugg tap --resource-id login_button
jugg tap --x-percent 50 --y-percent 80
jugg tap --action swipe --unit px --x 500 --y 1600 --end-x 500 --end-y 300 --duration 300
```

| Command | Common options |
|---|---|
| `layout-dump` | `--mode`, `--root-layout`, `--include-gone`, `--all-windows` |
| `view-locate` | `--text`, `--resource-id`, `--content-desc` |
| `view-inspect` | `--text`, `--resource-id`, `--content-desc`, `--class-name`, read-only expressions |
| `tap` | `--action`, coordinate options with `--unit dp\|px`, percentage options, element selector, `--duration` |

`layout-dump` defaults to interaction, which prunes an interaction summary; ui preserves the captured tree for layout validation and reconstruction references. The mode does not change other filters. See [MCP tools](./mcp-tools.md) for exact output meanings.

The `tap` mode priority is coordinate > percent > element. `swipe` supports only coordinate or percentage mode, not element mode.

## Logs and remote troubleshooting

```bash
jugg wait-logs --marker "LoginSuccess" --tags Activity,Repository --timeout-ms 30000
jugg remote-command --command "ls -la build/outputs" --reason "Need to inspect remote Gradle build output" --confirm true
jugg report
```

| Command | Options | Description |
|---|---|---|
| `wait-logs` | `--marker`, `--tags`, `--timeout-ms` | Waits for a log marker, crash, or timeout. |
| `remote-command` | `--command`, `--reason`, `--confirm`, `--timeout-seconds` | Runs one non-interactive command in the remote project directory without exposing SSH credentials; requires explicit user authorization before passing `--confirm true` (never auto-confirm). |
| `report` | None | Shows the diagnostic bundle and uploads it after confirmation. A device serial does not filter report logs. |

## Related pages

- [MCP tools](./mcp-tools.md)
- [Log files](./log-files.md)
- [CLI guide](../guide/cli.md)
