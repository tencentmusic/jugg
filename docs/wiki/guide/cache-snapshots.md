---
title: Branch and worktree cache snapshots
description: Learn how Android Studio backs up, restores, and manages Jugg compilation cache snapshots across Git branches, build variants, and Git worktrees.
status: active
tags:
  - guide
  - cache
  - worktree
  - branch
---

# Branch and worktree cache snapshots

Switching Git branches, changing compile commands or build variants, or opening a new Git worktree normally invalidates Jugg's active compilation baseline and triggers a full Gradle build. In Android Studio, Jugg lets you back up and manage bounded compilation cache snapshots from the Jugg Control Panel, prompts or automatically saves the active baseline before a switch overwrites it, and automatically restores a matching snapshot—including snapshots saved in trusted sibling worktrees—before falling back to Gradle.

## Back up before switching branches or compile commands

When you switch Git branches or change the compile command (for example, switching build variants, flavors, or environment arguments) and click **Jugg Run**, the new target usually cannot reuse the active baseline in `build/jugg/`. Before fallback confirmation dialogs, automatic snapshot recovery, or a full Gradle build overwrites the current baseline, Jugg can save the active baseline as a snapshot.

You can control this behavior under `Jugg Running Panel > Settings > Cache snapshots > Back up cache when switching branch or compile command`:

| Mode | Behavior in Android Studio |
|---|---|
| `Ask` (default) | Prompts with `Back up Jugg cache before switching`, showing the branch change (`branchA → branchB`) and/or a highlighted diff between the `Previous` and `New` compile commands. |
| `Auto` | Saves the active baseline automatically with a modal progress dialog before switching. |
| `Never` | Skips switch backup and proceeds directly to recovery or fallback. |

In `Ask` mode, choose one of the following actions in the dialog:

| Action | Result |
|---|---|
| `Back up` | Saves the active baseline under the previous branch (or compile-command slot) with a modal progress dialog, then continues the run. |
| `Don't back up` | Skips saving this time and continues the run. |
| `Cancel` | Cancels the current run without modifying the active baseline. |
| `Manage snapshots…` | Shown when saving will evict older snapshots or when quota is full (`Back up` is replaced by `Manage snapshots…` and `Skip backup` when active snapshots occupy the full quota). Opens the Cache snapshots manager so you can delete older snapshots or raise limits without canceling the run; closing it re-evaluates the prompt. |
| `Remember my choice (can be changed in Settings)` | Persists `Back up` as `Auto` or `Don't back up` as `Never`. |

Switch backup behavior boundaries:

- Cross-branch backups are attributed to the active baseline's original branch, not the branch you just checked out.
- Same-branch `git pull` or new commits do not trigger the switch backup prompt.
- In `Ask` mode, if the exact same full-build baseline is already backed up (even after ordinary incremental source or resource deployments), Jugg skips prompting again.
- In `Auto` mode, if saving automatically evicts the oldest snapshot, Jugg posts a `Jugg cache backed up` notification with `Manage snapshots` and `Settings` actions. If the snapshot quota is full and nothing idle can be evicted, Jugg skips the backup and posts a `Jugg cache backup skipped` warning notification with the same actions.
- Explicit Force Gradle runs (`(Jugg) Fallback to Gradle compile` or checking `Clean Gradle cache on fallback`) skip switch backup. CLI and MCP runs never perform implicit switch backups.

## Automatic snapshot restore on Jugg Run

Whenever a normal Jugg Run or Debug would otherwise prompt for or fall back to Gradle, Jugg silently checks whether a compatible saved snapshot already exists for the current `HEAD` commit (including detached `HEAD`) or branch, build target, compile command, and settings revisions.

```text
Click Jugg Run after switching branch, variant, or opening a sibling worktree
  -> Optional switch backup of the previous active baseline (IDE only)
  -> Silently search matching snapshots in this repository's snapshot pool (main checkout + linked worktrees) and trusted repo --reference checkouts
  -> Compatible snapshot found: show modal progress dialog ("Restoring Jugg cache...")
  -> Restore into build/jugg/ without touching Gradle build/
  -> Re-verify incremental readiness
       -> Ready: continue incremental compilation and deployment
       -> Not ready: roll back cleanly and keep the original Gradle fallback decision
```

Automatic snapshot recovery is skipped for explicit Force Gradle runs, `jugg status`, and device-only failures.

## Back up and manage snapshots in Jugg Control Panel

Open the `Jugg Running Panel` tool window on the right side of Android Studio (or via `Tools > Open Jugg control panel`), switch to `Settings`, and scroll to `Cache snapshots`.

### Configure backup policy and quotas

- **`Back up cache when switching branch or compile command`**: choose `Ask`, `Auto`, or `Never`.
- **`Maximum cache snapshots per project`**: default `5` snapshots per project (shared across a main Git checkout and its linked Git worktrees; standalone Google `repo --reference` checkouts count separately).
- **`Maximum cache snapshot size (GiB)`**: default `10` GiB of logical file sizes across all projects.

These settings are stored globally in `~/.jugg/settings.json` and shared with the Jugg CLI.

### Save the current baseline manually

1. Under `Cache snapshots`, click `Back up now…` (or click `Save current…` inside the Cache snapshots manager).
2. In the `Back up cache snapshot` / `Save cache snapshot` dialog, optionally enter a custom name, or leave it blank to save under the current branch (or `detached/<commit>`) and compile-command slot.
3. Review the live quota preview below the input field:
   - Updating an existing slot or saving within limits enables `Save`.
   - When saving will evict the oldest snapshot due to count or size limits, the dialog names the snapshot(s) to be removed, changes the button to `Save and replace`, and offers `Manage snapshots…`.
   - When the baseline cannot be exported or active snapshots fill the quota, `Save` is disabled and the dialog explains the reason.
4. Click `Save` or `Save and replace`. Jugg exports the snapshot in the background and notifies you when finished.

### Inspect, adjust limits, or delete snapshots

Click `Manage…` under `Cache snapshots` to open the `Cache snapshots` manager dialog:

- **Summary header**: shows `This project: X/Y`, total snapshots across repositories, and actual disk usage calculated asynchronously against the global GiB limit, plus `Open snapshots folder`.
- **Inline quota controls**: adjust `Max per project` and `Max total (GiB)` directly without leaving the dialog; changes apply immediately to global settings.
- **Filter and refresh**: filter snapshots by repository, branch, variant, or custom name, click `Save current…` to back up the current project, or click `Refresh` to reload inventory and recalculate sizes. (`Save current…` is disabled when the manager is opened mid-run from a switch-backup dialog.)
- **Per-snapshot details and actions**: each row shows the repository name, snapshot title (name, branch, or `detached@<commit>`), module, variant, build target, last used time, originating checkout path, and status badges:
  - `[Current]`: belongs to the currently open project (including snapshots saved in the main checkout or any linked Git worktree of the same repository).
  - `[Next to evict]`: the oldest snapshot in the current project's shared pool that will be removed first when the per-project limit is reached.
  - `[Repo missing]`: the checkout or worktree directory that originally saved the snapshot no longer exists on disk (snapshots from a removed temporary linked worktree remain usable and stay in the repository's quota pool).
- Hover a row to inspect the full repository path, branch, compile command, and immutable snapshot ID. Click `Open folder` to reveal the snapshot directory in your system file manager, or click `Delete` to confirm and remove an unused snapshot.

## Reuse configuration and cache in a new Git worktree

Jugg supports linked Git worktrees and Google `repo --reference` checkouts sharing the same repository.

### Automatic Run Configuration migration

When you open and initialize a newly created linked Git worktree or Google `repo --reference` checkout in Android Studio for the first time, Jugg automatically detects existing Jugg Run Configurations from sibling checkouts of the same repository (including Android Test, custom Gradle commands, APK paths, custom install/sign scripts, and remote compile settings) and performs a one-time migration.

After migration, Android Studio shows an `Imported Jugg run configurations` notification with an `Edit configurations` action. Subsequent edits stay independent per worktree, and running Gradle `clean` does not re-trigger migration.

### Reuse a compilation baseline in a new worktree

You have two ways to seed a new worktree without waiting for an initial full Gradle build:

1. **In Android Studio (through saved snapshots)**:
   - In an existing checkout that already has a ready baseline, open `Jugg Running Panel > Settings > Cache snapshots` and click `Back up now…` (skip this step if you already have a saved snapshot for that branch or commit).
   - Open the new worktree in Android Studio on the matching commit or branch, confirm the migrated Jugg Run Configuration is selected, and click **Run**.
   - Jugg automatically finds the compatible snapshot saved in the sibling worktree, restores it into the new worktree's `build/jugg/`, and proceeds with incremental compilation.
2. **Directly from an unsaved active worktree cache (CLI)**:
   - Android Studio currently does not provide a dedicated UI button to copy directly from another checkout's active cache or to manually restore a specific snapshot by name.
   - To copy an existing active baseline directly from another local checkout (without modifying the target's Gradle `build/` directory), or to restore a specific snapshot manually, use the CLI from the new worktree:

```bash
# Copy an existing baseline from another local checkout or worktree
jugg cache copy --from /path/to/main-worktree

# Manually restore a saved snapshot (omit --name to match the current branch/run config)
jugg cache restore [--name <name>]
```

If the source checkout's active cache is busy or has incompatible uncommitted additions, `jugg cache copy --from` automatically falls back to a compatible saved snapshot from that source checkout. See [CLI guide](./cli.md#recipe-f-reuse-baselines-across-git-worktrees-and-branches-jugg-cache) and [CLI commands](../reference/cli-commands.md#compilation-cache-reuse-and-snapshots).

Snapshots saved in a linked Git worktree belong to the same repository snapshot pool as the main checkout: `jugg cache list` and the IDE manager list them together across the main checkout and all linked worktrees, named slots (`--name`) and the `maxCacheSnapshotsPerProject` limit are shared across the repository's worktrees, and snapshots remain visible and restorable even after you remove a temporary worktree (`jugg cache list --all` and the IDE manager still display the originating worktree path, marking `[missing]` or `Repo missing` when removed). Standalone Google `repo --reference` checkouts keep separate per-project snapshot pools while still supporting read-only cross-checkout restore.

## Quota, eviction, and export boundaries

- **Uniform LRU eviction**: all saved snapshots (both named and default branch slots) follow uniform least-recently-used eviction when per-project count or global size limits are exceeded. Lowering a limit keeps existing snapshots until the next save.
- **Active snapshot protection**: snapshots currently in use by a running operation or targeted by an incoming automatic recovery are never evicted or deleted while active.
- **Unfinished incremental compiles**: both `Back up now…` and `jugg cache copy` capture current incremental outputs. If the source runtime stopped before deployment and Jugg cannot certify the complete list of compiled files, export is rejected until you finish the deployment or rebuild the baseline.
- **Credential safety**: Gradle commands containing suspected credentials block snapshot export, and cross-worktree cache copy/restore never copies SSH, install, or signing credentials.

## Related pages

- [Jugg Control Panel](./control-panel.md)
- [Run configurations and build variants](./run-configuration.md)
- [Fall back to Gradle compilation](./downgrade-gradle.md)
- [CLI](./cli.md)
- [Gradle fallback and baseline rebuild](../concepts/gradle-fallback-baseline.md)
- [CLI commands](../reference/cli-commands.md)
- [Configuration](../reference/configuration.md)
