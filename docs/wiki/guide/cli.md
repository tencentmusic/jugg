---
title: 'CLI guide: incremental builds and deployment'
description: 'Practical guide to Jugg CLI: second-level terminal incremental builds, everyday deployment hot reload, parameter mapping, and AI Agent automation.'
status: active
tags:
  - guide
  - cli
  - build-tools
---

# CLI

The Jugg CLI provides a unified command-line interface to invoke Jugg's bypass incremental compilation and instant hot reload capabilities from your terminal, CI scripts, or AI Coding Agents. When the project is open in Android Studio, the CLI communicates with the IDE daemon; when Android Studio is not open, it automatically starts and uses the standalone runtime so you can compile, deploy, test, and inspect UI without opening an IDE.

## 1. Install Jugg CLI and Agent Skills

### Option A: One-line standalone install (Recommended, no IDE required)

Requires Python 3.7+ and JDK 11+:

```bash
# macOS / Linux (installs CLI + AI Agent skills and hooks)
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
```

```powershell
# Windows PowerShell (installs CLI + AI Agent skills and hooks)
$env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

To install only the CLI, omit `--install-skills` (or `$env:JUGG_INSTALL_SKILLS="1"`), and run `jugg install-skills` later whenever you want to configure AI agents. To also install the plugin into detected Android Studio installations in the same step, add `--install-ide` (or `$env:JUGG_INSTALL_IDE="1"` on Windows). See [Installation](../onboarding/installation.md) for `--channel`, `--version`, `--ide-dir`, and mirror options.

### Option B: Install from Android Studio

1. Press `Shift` twice in Android Studio to open **Search Everywhere**.
2. Type and select `Install Jugg CLI`.
3. In the setup modal, check the components you need:
   - **Install CLI to `$PATH`**: Symlinks the executable `jugg` command into your system PATH (e.g., `~/.jugg/bin`).
   - **Currently installed agents**: Automatically registers the `jugg-android-dev-loop` skill with AI assistants like Claude Code, Codex, and Anti-gravity.
   - **Install agent hooks**: Prompts agents to run incremental verification whenever Android source files are modified.
4. Click **Install** to complete the environment setup.

Open any terminal and run `jugg version` to confirm that the installation succeeded.

## 2. Output modes: Interactive terminal vs. script parsing (--console)

The CLI supports three output modes tailored for human developers and machine consumers:

```bash
# Human-operated terminal (color spinner and dynamic progress animation)
jugg --console=rich status

# AI Agent and plain log output (clean line-by-line output without escape sequences)
jugg --console=plain compile

# Automated script consumption (stdout outputs structured JSON only)
jugg --console=json status
```

| Mode | Target User | Key Characteristics |
|---|---|---|
| `rich` | Human interactive terminal | Features spinners, color highlights, and formatted status tables |
| `plain` | AI Agents and CI runners | Clean text stream without terminal escape characters, context-friendly |
| `json` | Scripts and automation tools | Strict structured JSON on stdout, perfect for `jq` or script assertions |

> [!TIP]
> When writing shell scripts or setting up automation pipelines, always use `--console=json` to reliably extract `isCompileSuccess` and `isDeploySuccess`.

## 3. Practical recipes for everyday workflows (Quick Recipes)

Here are the four most common everyday development workflows and their CLI commands:

### Recipe A: Hot reload code changes in seconds (jugg deploy)
After modifying Java, Kotlin source files or XML layouts, trigger a bypass deploy directly from your terminal:

```bash
# Incrementally compile and hot swap changes to connected device (typically 1–3s)
jugg deploy

# Force an app restart when modifying Activity declarations or class signatures
jugg deploy --always-restart-app true
```

### Recipe B: Rapid syntax and incremental compile check (jugg compile)
Verify whether your changes compile without packaging APKs or pushing to a device:

```bash
jugg compile
```

This returns compilation diagnostics and error line numbers in about 1 second—an ideal syntax check while coding.

### Recipe C: Inspect build status and pending files (jugg status)
Check incremental baseline readiness, pending uncompiled files, and connected devices:

```bash
jugg status
```

### Recipe D: Safe rebuild and data reset
When modifying `build.gradle` dependencies or when you want to verify against a fresh install:

```bash
# Trigger a full Gradle build, reinstall, and launch
jugg gradle-build

# Clear app internal sandbox data and reinstall APK
jugg clean-reinstall
```

When installation fails because the APK has a lower `versionCode` than the installed app, the CLI automatically uninstalls and reinstalls the app, deleting its data. This applies to both IDEA and standalone runtimes. The CLI does not enable `adb install -d` by default and has no command-line option to select a downgrade policy. To choose **Allow downgrade** and keep app data, use a manual IDE Run or Debug. `clean-reinstall` continues to clear data explicitly. For the IDE's downgrade choices and custom-script boundary, see [APK update and installation](../concepts/apk-update-and-install.md#installing-an-older-version).

### Recipe E: Change global settings

```bash
jugg settings list
jugg settings set maxCompileSourceModules 30
```

Review the returned prompt before retrying a guarded edit with `--confirm true`. No project or device is required. See [Global settings](../reference/cli-commands.md#global-settings).

### Recipe F: Reuse baselines across Git worktrees and branches (`jugg cache`)

```bash
# Copy an existing compilation baseline from another local checkout/worktree
jugg cache copy --from /path/to/main-worktree

# Save the current branch baseline before switching branches
jugg cache save
jugg cache save --name release-base

# Inspect saved snapshots and remove unwanted entries
jugg cache list
jugg cache drop <snapshot-id>
```

When you switch back to a branch with a saved snapshot and run `jugg compile` or `jugg deploy`, Jugg automatically tries once to restore the matching snapshot before falling back to Gradle. Snapshots saved in a linked Git worktree share the main checkout's snapshot pool, named slots (`--name`), and `maxCacheSnapshotsPerProject` limit, remaining visible in `jugg cache list` and restorable even after a temporary worktree is removed (`jugg cache list --all` still shows the originating worktree path and marks `[missing]` if removed). All saved snapshots follow uniform LRU eviction when quotas are exceeded; adjust quotas with `jugg settings set maxCacheSnapshotsPerProject <N>` and `jugg settings set maxCacheSnapshotSizeGiB <GiB>`. For the Android Studio switch-backup prompts, Control Panel snapshot manager, and worktree setup flow, see [Branch and worktree cache snapshots](./cache-snapshots.md). See also [Compilation cache reuse and snapshots](../reference/cli-commands.md#compilation-cache-reuse-and-snapshots).

### Recipe G: Export an installable incremental APK (`jugg export-apk`)

```bash
# Compile pending changes first, then export to the default directory (build/jugg/export_apk)
jugg compile
jugg export-apk

# Or export to a specific directory
jugg export-apk --output-dir ./exported_apks
```

No connected device or open IDE is required. See [Export an incremental APK](./export-incremental-apk.md) for prerequisites and limitations.

## 4. Multi-project and cross-directory calls (--project-dir)

When run from the project root or any subfolder, the CLI automatically matches the active project in Android Studio, or initializes the standalone runtime for that project when Android Studio is not open.

To execute from outside the project directory, specify the absolute path explicitly:

```bash
jugg --project-dir /path/to/android/project deploy
```

> [!NOTE]
> Flag names support both kebab-case and camelCase (e.g., `--project-dir` and `--projectDir` are equivalent).

## 5. Concurrency and interrupt strategies (--if-compiling)

If a previously triggered compile task is still running, control the queue behavior with:

```bash
# Default behavior: wait for the previous task to finish before starting
jugg --if-compiling wait deploy

# Interrupt strategy: immediately cancel the running compile and start fresh
jugg --if-compiling interrupt deploy
```

## 6. AI Agent integration best practices

When pairing with AI coding agents (such as Claude Code, Codex, Cursor, or Anti-gravity):

1. **Default to compile checks**: Instruct the agent to run `jugg --console=plain compile` first to catch compiler and type errors.
2. **Restrict automatic deployment**: Require explicit user intent before letting the agent call `jugg deploy` or device-level UI inspection.
3. **Verify both compile and deploy**: In script validations, check both `isCompileSuccess` and `isDeploySuccess` to prevent offline device errors from masking deployment failures.

## 7. Troubleshooting common CLI issues

| Symptom | Probable Cause | Recommended Resolution |
|---|---|---|
| **`CLI cannot find project`** | Command ran outside an Android project directory (or IDE project has not finished Sync) | Run from the Android project root/subfolder, or pass `--project-dir` |
| **`Port connection refused`** | Neither the standalone runtime nor the IDE daemon is reachable (default scan range `12320–12329`) | Check JDK 11+ / `JAVA_HOME` for standalone startup, or verify Android Studio and the Jugg plugin are running |
| **Command hangs in waiting state** | A previous background build task is stalled | Run `jugg status` to inspect state; use `--if-compiling interrupt` if needed |
| **Windows: Python not found** | Python 3.7+ is not present in system PATH | Verify `python3 --version` and ensure Python is added to environment PATH |

---

## Next steps

- 📖 **[Jugg CLI Command Reference](../reference/cli-commands.md)**: Explore all 16 subcommands and advanced parameters
- 🚀 **[Everyday Run and Hot Reload Guide](../guide/run.md)**: Understand hot swap and compatibility deployment
- 🤖 **[Agent Skills Integration](../capabilities/tools/agent-skills.md)**: Master automated agent-driven workflows with Jugg
