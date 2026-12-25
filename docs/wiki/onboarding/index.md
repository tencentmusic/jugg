---
title: Get started
description: Understand Jugg's bypass incremental build mechanics in 30 seconds, then install the standalone CLI & Agent Skills or Android Studio plugin.
status: active
tags:
  - onboarding
  - quickstart
---

# Get started

Jugg provides fast incremental compilation and instant hot reload for Android projects, dramatically cutting down the time spent waiting for full Gradle builds during everyday development. It works both as a **standalone CLI + AI Agent Skills** (no Android Studio required) and as an **Android Studio plugin**, without modifying project code, `build.gradle` scripts, or integrating any SDK. Small code and resource changes typically become visible on your connected test device within 3 seconds.

In Android Studio, the Jugg Run Configuration and the native App Run Configuration coexist independently—switch back to the native App configuration whenever you want a standard Gradle run. From a terminal or AI coding assistant, `jugg` automatically reuses an initialized IDEA runtime when Android Studio is open, or runs through the standalone runtime when it is not.

## Development efficiency comparison

| Dimension | Native Android Studio (Gradle Run) | Jugg Bypass Incremental Build |
|---|---|---|
| **Feedback latency** | Typically 1–3 minutes (longer for large codebases) | **Typically 1–3 seconds** |
| **Build mechanism** | Executes full Gradle task graph | Bypasses Gradle, reuses baseline build outputs |
| **Intrusiveness** | Depends on Gradle build scripts | **Zero intrusiveness**: no Gradle edits, no SDK |
| **Safety fallback** | None | **Automatic Gradle fallback** when changes exceed incremental scope |

## Choose your onboarding path

### Path A: One-line install — CLI, AI Agent Skills & Android Studio plugin (Recommended)

Install the standalone `jugg` CLI, skills and hooks for your installed AI coding assistants (Codex, Claude Code, Gemini / Anti-gravity, CodeBuddy, Cursor, and universal `~/.agents` skills-only), and the plugin for detected Android Studio installations in one step (cleanly skips IDE setup when Android Studio is not installed):

```bash
# macOS / Linux
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
```

```powershell
# Windows (PowerShell)
$env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

Then run `jugg compile` or `jugg deploy` inside your Android project (the first run establishes a Gradle baseline if none exists yet), or restart Android Studio to use the Jugg Run Configuration. See [Installation](./installation.md) for CLI-only options, release channels, mirrors, and an AI Agent setup prompt.

### Path B: Android Studio plugin

1. **[Install Jugg plugin](./installation.md)**: Install from JetBrains Marketplace or disk in Android Studio, and confirm that `jugg:app` appears in the run configuration dropdown.
2. **[First run and establish baseline](./first-run.md)**: Select the Jugg configuration and click Run once to capture Gradle build outputs and establish an incremental baseline.

## Capabilities and packaging navigation

Explore how Jugg works in different scenarios:

| Topic | Description | Page |
|---|---|---|
| **Everyday development** | Running and hot-reloading after changing Java/Kotlin/XML code | [Run the app](../guide/run.md) |
| **Supported packaging** | Support for AabResGuard, Dynamic Features, release obfuscation, etc. | [Supported packaging methods](../troubleshooting/supported-packaging.md) |
| **Incremental compilation internals** | Class impact analysis and D8 incremental dex pipelines | [Incremental compilation overview](../concepts/incremental-compile/) |
| **Fallback boundaries & limits** | Scenarios that trigger automatic fallback to full Gradle | [Limits](../reference/limits.md) |
| **Remote build acceleration** | Offloading compilation workloads to dedicated remote Linux machines | [Remote Gradle](../guide/remote-gradle.md) |

## When something goes wrong

Quickly diagnose issues by symptom without reading through all docs:

- **Compilation errors** (source, resource, or generated code errors): See [Compilation failed](../troubleshooting/compile-failed.md).
- **Changes not applied** (run succeeded but device shows old code): See [Changes not applied](../troubleshooting/changes-not-applied.md).
- **App cannot run** (installation, launch, or debugger connection failed): See [App cannot run](../troubleshooting/app-cannot-run.md).
- **Runtime crashes** (app crashes immediately after deployment): See [Runtime crash](../troubleshooting/runtime-crash.md).
- **Diagnostic reports**: Use [Report an issue](../guide/report-issue.md) to export diagnostics and attach an Issue ID.

---

## Next steps

Now that you understand the core workflow, install the CLI or plugin:

👉 **[Go to Installation](./installation.md)**
