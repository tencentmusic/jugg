---
title: Configuration
description: Summarizes the meaning of Jugg run configuration, global settings, project directories, and remote configuration.
status: active
tags:
  - reference
  - configuration
---

# Configuration

This page is a quick reference for configuration meanings and storage locations. It covers Android Studio Run Configuration, IDE-wide settings, one-time CLI/MCP parameters, project-level directories, and user-level directories. It does not explain where to click each button. See [Advanced options](../guide/advanced-options.md) for infrequently used actions under More Options.

Users normally need to change configuration only through the Jugg UI or CLI parameters. Manually editing cache files is not recommended.

## Run Configuration options

| Option | Meaning |
|---|---|
| Always restart app after deployment | Forces an app restart after deployment. When disabled, HOT RELOAD is allowed if the requirements are met. |
| Confirm fallback when no file changes | Requests confirmation before falling back to Gradle when no file changes are detected. |
| Auto fallback to Gradle when deploy error | Automatically attempts a Gradle fallback after a deployment error. |
| Embedded to APK | Runtime option that embeds specific artifacts into the APK. |
| Android Test / enableAndroidTest | Initializes the current baseline for an androidTest target. |

UI labels may vary slightly between Android Studio versions, but the current Run Configuration display defines their meaning.

When initializing a newly created linked Git worktree or Google `repo --reference` checkout for the first time, Jugg automatically detects existing Run Configurations from sibling checkouts of the same repository (including Android Test, custom Gradle commands, APK paths, custom scripts, and remote settings) and performs a one-time migration. Subsequent edits remain independent per worktree, and unrelated new projects are unaffected.

## Global behavior switches

| Setting | Default | Description |
|---|---|---|
| Compile on save | Off | Automatically compiles detected file changes in Android Studio; standalone does not consume it. |
| Deploy on save | Off | Persisted preference with no current runtime consumer. |
| Check checksum when file changes | On | Verifies checksums when files change to reduce unnecessary incremental work. |
| Compatible deployment mode | On | Enables a compatibility deployment strategy for HarmonyOS, HyperOS, low-API devices, and similar environments. |
| Direct overlay deploy | On | Enables the fast overlay deployment path that does not require the app process to be running. |
| Use project Kotlin compiler | On | Prefers the project's Kotlin compiler. |
| Backup classpath | Off by default | Saves a classpath backup. Not available on Windows. |
| Ignore wont compile modules | Off | Ignores modules that will not participate in compilation. |
| Const-ref tasks | On | Enables constant-reference scanning, analysis, and impact queries. |
| Back up cache when switching branch or compile command (`cacheBackupOnCompileCommandChange`) | `ask` | Controls whether Android Studio backs up the active baseline before a Git branch or compile-command switch overwrites it (`ask`, `auto`, or `never`). CLI and MCP never back up implicitly. |
| Maximum cache snapshots per project (`maxCacheSnapshotsPerProject`) | `5` | Maximum number of saved compilation cache snapshots per project before LRU eviction (shared across a main Git checkout and its linked Git worktrees). |
| Maximum cache snapshot size (`maxCacheSnapshotSizeGiB`) | `10` GiB | Maximum logical size in GiB across all saved compilation cache snapshots in the global root. |

Configurable settings persist in `~/.jugg/settings.json` and are shared by Android Studio and standalone using the same root. Use the Settings page or `jugg settings`; [CLI commands](./cli-commands.md#global-settings) describes types and confirmation. The list also includes read-only capabilities. Source-module and source-file-point limits are persisted settings; CI accepts large change sets without overwriting them.

## CLI / MCP parameters

Compile/deploy call parameters affect the current call. The `settings` command explicitly changes persisted global settings.

| Parameter | Entry point | Description |
|---|---|---|
| `projectDir` | MCP / CLI | Absolute path to the target project. |
| `--project-dir` | CLI | Overrides automatic project matching. |
| `alwaysRestartApp` / `--always-restart-app` | `deploy` | Controls whether the current deployment forces an app restart. |
| `waitAppReadyAfterSuccess` | MCP | Whether to wait for the app to become ready after successful compilation or deployment. The CLI does not currently expose this parameter. |
| `refreshChanges` / `--refresh-changes` | `status` | Whether to refresh git-tracked changed files before querying status. |
| `--if-compiling` | CLI | Waits or interrupts when a compilation is already running. |

## Project-level directories

All paths are relative to the project root by default.

| Path | Purpose |
|---|---|
| `build/jugg/log/` | Main Jugg logs. |
| `build/jugg/build/staging/` | Staging output for the current incremental compilation. |
| `build/jugg/database/project_infos.db/` | IDE / Gradle project information snapshots. |
| `build/jugg/database/compile_context.db/` | Classpath, module information, and full build information. |
| `build/jugg/database/deploy_history.db/` | Deployment history and recovery information. |
| `build/jugg/database/deploy_cache.db` | Apply Changes–style deployment snapshot (incremental-chain checkpoint). |
| `build/jugg/classpath/` | Classpath, APK, library backup, and embedded APK caches. |
| `build/jugg/config/custom_compilers/` | Custom compiler configuration directory. |
| `build/jugg/mcp_fetch/` | Artifact cache for MCP tools. |
| `.gradle/jugg/readProjectInfo.gradle.kts` | Script injected by Jugg for Gradle to read the project model. |
| `.gradle/jugg/jugg-runtime.jar` | Gradle-side runtime JAR. |
| `.gradle/jugg/run_configuration_init.json` | Local initialization marker preventing repeated worktree Run Configuration migration after Gradle clean. |

## User-level directories

| Path | Purpose |
|---|---|
| `~/.jugg/settings.json` | Global settings shared by Android Studio and standalone. |
| `~/.jugg/cache-snapshots/` | Bounded compilation cache snapshots shared across branches, linked Git worktrees of the same repository, and trusted `repo --reference` sibling checkouts under the active global root. |
| `~/.jugg/resources/` | Built-in Jugg tools and runtime resources. Standalone Deployer keeps one automatically refreshed copy here, while AAPT2 uses its own versioned tool file. |
| `~/.jugg/const_ref/` | Cross-project constant-reference cache. |
| `~/.jugg/library_test_build_records/` | Library androidTest build history. |
| `~/.cache/jugg/port` | CLI MCP port cache. |
| `~/.cache/jugg/` | CLI cache root, which can be overridden with `JUGG_CACHE_DIR`. |

## Remote configuration

Jugg remote configuration includes the server URL, expiration time, remote compilation diff directory, and SSH troubleshooting information. Remote compilation output and diffs are stored by default in:

```text
build/jugg/tmp/diff/
```

If remote compilation results and local state are inconsistent, first check the full log described in [Log files](./log-files.md) and the artifacts in `tmp/diff`.

## Related pages

- [Branch and worktree cache snapshots](../guide/cache-snapshots.md)
- [CLI commands](./cli-commands.md)
- [MCP tools](./mcp-tools.md)
- [Log files](./log-files.md)
- [Limits](./limits.md)
