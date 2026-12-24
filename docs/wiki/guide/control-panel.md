---
title: Jugg Control Panel
description: View live status, recent runs, structured logs, quick actions, and settings in the Jugg Control Panel.
status: active
tags:
  - guide
  - control-panel
  - logs
---

# Jugg Control Panel

The Jugg Control Panel brings the current stage of a run, pending files, recent results, and common recovery actions into one project-level tool window. Use it when Run output is too long, when you need to compare several runs, or when you want to quickly determine whether the project has an incremental baseline.

## One Run output cannot show continuous state

The Run tool window is better for the complete text output of one task, but everyday diagnostics often require answers to several questions at once:

- Is the current task in change detection, compilation, deployment, or launch?
- Which files are still pending?
- Did recent runs use incremental compilation, Gradle, Hot Reload, Hot Fix, or installation?
- Does the current project have a usable incremental baseline?

The Control Panel maintains the current IDE session state from structured events, so recent results remain visible after you switch Run tabs.

## Open the panel

Projects with a runnable Jugg configuration show the `Jugg Running Panel` tool window on the right side of Android Studio. You can also open it from `Tools > Open Jugg control panel`.

Entry points in the Run Configuration that require settings open the Settings page directly, so you do not need to search through two windows.

## Overview

Overview combines the following information:

| Area | Contents |
|---|---|
| Run status | Current task stage, stage progress, and elapsed time |
| Changed files | Pending files, their modules and file types; double-click a file to open it |
| Quick actions | Gradle build, clear Jugg, restart the app, clear data and reinstall, report an issue, check for updates, install CLI/Skill |
| This session | Counts of successful compilations, Hot Reloads, Hot Fixes, and installations in this session |
| Recent runs | Compilation mode, deployment mode, elapsed time, failure reason, and related files for recent runs |

`Hot reload baseline is ready` means the project has a baseline that can continue incremental work. `Full Gradle build required` means you should complete a full build first.

## Manage pending files manually

Click `Manage...` next to Changed files to open File change manager. When the list is empty, you can also click `Manual add...` below `No pending changes`.

1. Search by the module or file name shown in the list. Clicking file text selects the row; clicking its checkbox changes the checked state. Current pending files are checked by default.
2. Click `Refresh` to check Git changes again. Refreshing and searching preserve your checkbox edits.
3. Click `Confirm` to update Changed files, then click Run as usual. Canceling the dialog discards your checkbox edits. Double-clicking file text opens the file while keeping the dialog open and preserving unconfirmed checkbox edits.

The gray time after each file name shows how long ago the file was last modified, such as `0 min`, `5 min`, or `1h`. It is calculated when the dialog opens or you refresh manually, without periodic updates.

Candidates include only files already received by Jugg in the current session that have not been deleted, ordered by their latest admission. The list starts accumulating again after an IDE restart or plugin reload. Checking a file manually requests processing again without adding whitespace and keeps it pending through Git checks for restored content. Wait until any running compilation or deployment finishes before confirming.

Unchecking a compiled file that has not been deployed discards the current staged outputs and recompiles the remaining retained files. Content already deployed to the app stays in place. Build configuration files still follow the existing Gradle fallback rules.

## Logs

The Logs page shows Jugg's structured core events and supports filtering by source, level, current task, and keyword.

- Sources include IDE and CLI / MCP. Jugg business clicks and confirmation dialogs are recorded as User Action.
- Levels include Info, Warn, and Error.
- `Current task` keeps only compile/deploy task events, not click records.
- `Follow` automatically follows new events.
- Select an event to copy it for an issue report.

After you click Quick Actions, Jugg toolbar/menu actions, or a compile confirmation dialog, the Logs page shows the matching User Action. The same text is also written to `build/jugg/log/compile_latest.log` with the fixed prefix `[UserAction]`. The Last Deploy timeline on Overview shows only the current run and does not list these clicks.

When a run falls back to Gradle, Logs shows `Fallback to gradle compile. Reason: ...` on the current task. The same line is written to the Run window and `compile_latest.log`.

Structured logs help identify the stage quickly, but they do not replace full logs. To inspect Gradle output, exception stacks, or lower-level deployment details, open `build/jugg/log/compile_latest.log`.

## Settings

The Settings page lets you adjust common runtime behavior:

- Whether to confirm Gradle fallback when no files have changed.
- Whether to always restart the app after deployment.
- Whether to enable Quick deploy.
- Whether to fall back to Gradle automatically after deployment fails.
- Whether to embed changes in the APK.
- Whether to use the project's Kotlin compiler.
- Whether to back up the classpath.

Settings share their descriptions and confirmations with `jugg settings`. They apply globally across projects. Backup classpath changes invalidate each project’s old baseline before its next operation; device compatibility changes schedule reinstall. See [CLI commands](../reference/cli-commands.md#global-settings).

Under `Cache snapshots`, you can configure branch/command-switch backup behavior and snapshot quotas, click `Back up now…` to manually save the current baseline (optionally under a custom slot name, previewing slot replacement, LRU eviction, or quota limits before export), or click `Manage…` to open the Cache snapshots manager. The manager displays current-project slot usage alongside total size across repositories (with repository path, branch or detached commit, variant, and a `Next to evict` indicator when the project limit is reached), lets you adjust per-project and total size limits inline, calculates actual snapshot folder sizes asynchronously, and lets you save the current baseline (`Save current…`), open snapshot directories in the system file manager, or delete unused snapshots safely. For branch-switch prompts, automatic snapshot restore, and Git worktree workflows in Android Studio, see [Branch and worktree cache snapshots](./cache-snapshots.md).

You can also install the CLI and Agent Skills, check for updates, or run `Clear Jugg build` to reinitialize the project.

> [!WARNING]
> `Clear Jugg build` deletes project-level Jugg build data. Use it when the cache is clearly corrupted or the baseline cannot be recovered, not as a routine cleanup action.

## Session boundaries

Recent runs, session counts, and structured events primarily describe the current Android Studio session. After an IDE restart, an empty Recent runs list does not mean Jugg has never run. Project-level caches still retain the persistent compilation context and deployment history.

## Related pages

- [Run an app](./run.md)
- [Run configurations and build variants](./run-configuration.md)
- [Branch and worktree cache snapshots](./cache-snapshots.md)
- [Report an issue](./report-issue.md)
- [Log files reference](../reference/log-files.md)
