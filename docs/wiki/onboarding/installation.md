---
title: Installation
description: Install Jugg standalone CLI and AI Agent Skills with one command, or install the Android Studio plugin and verify Jugg Run Configuration.
status: active
tags:
  - onboarding
  - installation
---

# Installation

Jugg can be installed either as a **standalone CLI + AI Agent Skills** (no Android Studio required) or as an **Android Studio plugin**. Neither option modifies your project code or `build.gradle` scripts.

## Environment requirements & compatibility matrix

Before installing, ensure your development environment meets the following requirements:

| Item | Minimum Requirement | Supported / Recommended Versions |
|---|---|---|
| **Operating System** | macOS / Linux / Windows | macOS (Apple Silicon / Intel), Linux, Windows 10/11 |
| **Java Development Kit** | JDK 11+ | JDK 17 / JDK 21 |
| **Python (for CLI & Agent hooks)** | Python 3.7+ | Python 3.9+ (`python3`, `python`, or `py -3` on Windows) |
| **Android Studio (optional for CLI)** | Android Studio Bumblebee (2021.1.1)+ | Bumblebee through Rabbit |
| **Gradle / AGP** | AGP 3.4+ | AGP 3.4–9.1; Gradle 5.4.1–9.2.1 |
| **Target Test Device** | Android 8.0 (API 26)+ | Physical devices or emulators with USB debugging enabled |

---

## 1. One-line install: CLI, AI Agent Skills & Android Studio plugin (Recommended)

The one-line installer downloads a Jugg 4.0+ distribution from GitHub Releases, extracts the standalone runtime to `~/.jugg/`, links `jugg` onto your PATH, optionally configures `jugg-android-dev-loop` skills and hooks for installed AI coding assistants (Codex, Claude Code, Gemini / Anti-gravity, CodeBuddy, Cursor, and universal `~/.agents` skills-only directory), and with `--install-ide` (`JUGG_INSTALL_IDE=1` on Windows) reuses the same downloaded archive to install the plugin into detected Android Studio installations.

### macOS / Linux

```bash
# Install Jugg CLI + AI Agent skills/hooks + detected Android Studio plugin
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide

# Install CLI + AI Agent skills/hooks only (no IDE plugin)
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills

# Or install CLI only
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh
```

### Windows (PowerShell)

```powershell
# Install Jugg CLI + AI Agent skills/hooks + detected Android Studio plugin
$env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# Install CLI + AI Agent skills/hooks only (no IDE plugin)
$env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# Or install CLI only
irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

### Or let your AI coding agent install it

Paste this prompt into Claude Code, Codex, Anti-gravity, Cursor, or CodeBuddy:

```text
Install Jugg (CLI, AI agent skills/hooks, and the Android Studio plugin if installed):
1. Run the official installer (requires Python 3.7+ and JDK 11+):
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. Ensure ~/.local/bin (or %USERPROFILE%\.jugg\bin on Windows) is on PATH.
3. Verify with `jugg version` and `jugg install-skills --list`.
4. Summarize what was installed (CLI, skills/hooks, and detected Android Studio plugin status). If a running Android Studio needs a restart for the plugin to take effect—or was skipped because an older Jugg plugin is already loaded—ask me whether you should restart Android Studio (or close it to finish updating the plugin) instead of restarting it automatically.
```

### Release channel selection and options

| Option / Env var | Behavior |
|---|---|
| Default (`--channel stable`) | Resolves GitHub `releases/latest` (via redirect, without GitHub REST API rate limits) and installs the latest `4.0+` stable release. |
| `--channel canary` (`JUGG_CHANNEL=canary`) | Installs the rolling `canary-nightly` build (potentially unverified prerelease). |
| `--channel dev` (`JUGG_CHANNEL=dev`) | Installs the rolling `dev-latest` build from `main` (unverified). |
| `--version <ver>` (`JUGG_VERSION=<ver>`) | Installs a specific `4.0+` tagged release (for example `4.0.8`). |
| `--install-skills [args...]` (`JUGG_INSTALL_SKILLS=1`) | Runs `jugg install-skills` after installation; non-installer flags (such as `--agents claude,codex --no-hooks` or `--agents agents` for universal `~/.agents` skills-only) are forwarded. On Windows, pass extra arguments via `JUGG_INSTALL_SKILLS_ARGS`. |
| `--install-ide` (`JUGG_INSTALL_IDE=1`) | Reuses the downloaded release ZIP to install the Jugg plugin into detected compatible Android Studio installation(s) (cleanly skips if no Android Studio is installed). Fresh installs work even while Android Studio is running (restart IDE to load); if an older Jugg plugin is already loaded in a running IDE, the script skips overwriting it and saves the ZIP to `~/.jugg/downloads/` for safe manual or post-close installation. |
| `--ide-dir <path>` (`JUGG_IDE_DIR`) | Installs the IDE plugin to a specific IDE plugins directory or IDE application path (repeatable on POSIX, `;`-separated on Windows; implies `--install-ide`). |
| `--include-idea` (`JUGG_INCLUDE_IDEA=1`) | Also includes detected IntelliJ IDEA installations during `--install-ide` auto-discovery. |
| `JUGG_GITHUB_BASE` | Replaces `https://github.com` with a custom mirror prefix when direct GitHub access is slow. |

### Verify the CLI installation

Open a terminal (or reload your shell if `~/.local/bin` was just added to `PATH`) and run:

```bash
jugg version
jugg install-skills --list
```

---

## 2. Install the Android Studio plugin

If you also want Android Studio Run Configurations, the Jugg Control Panel, and IDE Debug attach, install the plugin alongside or instead of the standalone installer.

### Download or install from Marketplace

- **JetBrains Marketplace (recommended)**: Open **Settings/Preferences -> Plugins -> Marketplace**, search for `Jugg`, and click **Install**.
- **[Latest stable release](https://github.com/tencentmusic/jugg/releases/latest)**: Download the `.zip` archive from GitHub Releases for manual offline installation.
- **[Latest Canary build](https://github.com/tencentmusic/jugg/releases/download/canary-nightly/jugg-canary-nightly.zip)**: Built when a maintainer manually runs the workflow; may be unverified and includes recent experimental features.

> [!NOTE]
> If your organization uses an internal distribution portal, follow your team's versioning and staged rollout policy.

### Install from disk in Android Studio

1. Open Android Studio.
2. Open Settings:
   - macOS: `Android Studio -> Settings...` (or `Preferences...`, shortcut `Cmd + ,`)
   - Windows / Linux: `File -> Settings...` (shortcut `Ctrl + Alt + S`)
3. In the left navigation tree, select **Plugins**.
4. Click the gear icon ⚙️ at the top and select **Install Plugin from Disk...**.
5. Select the downloaded `jugg-*.zip` plugin package.
6. Click **OK**, then click **Restart IDE** when prompted to restart Android Studio.

### Confirm the run configuration

After Android Studio restarts and the background Gradle Sync finishes, open the run configuration dropdown in the top toolbar. You should see an entry like:

```text
jugg:app
```

Here, `app` corresponds to your primary Android Application module. If your project contains multiple App modules, Jugg automatically creates a `jugg:<moduleName>` configuration for each runnable module.

If no Jugg configuration appears, check the following points:

| Symptom | Diagnostic and Resolution |
|---|---|
| **Gradle Sync in progress** | Check bottom-right status bar; wait until Sync finishes completely |
| **Native App Configuration** | Ensure a runnable native App Run Configuration exists in the project |
| **IDE Restart** | Ensure Android Studio was fully restarted after installing the zip |
| **Reload Project** | Try `File -> Invalidate Caches / Restart` to reload the project |

### Optional: Adjust compile command and parameters

Most projects automatically infer the correct Gradle build task and APK output path after Sync. If you need to fine-tune settings for custom build variants, select **Edit Configurations...** from the run configuration dropdown:

| Parameter | Default & Purpose |
|---|---|
| **Compile command** | Gradle command used to build the initial baseline APK (e.g. `:app:assembleDebug`) |
| **Output APK name** | Destination APK artifact path, matching the output of the compile command |

---

## Next steps

Once the CLI or plugin is installed, establish your first build baseline:

- 👉 **[Proceed to First run and establish baseline](./first-run.md)**
- 📖 **[Read the CLI guide](../guide/cli.md)**
