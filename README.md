<p align="left">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a>
</p>

# Jugg

<p align="left">
  <a href="https://trendshift.io/repositories/210028?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-210028" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/trendshift/repositories/210028/daily?language=Java" alt="tencentmusic%2Fjugg | Trendshift" width="250" height="55"/></a>
</p>

> See changes in 3 seconds—even in large Android codebases.  
> **Life is short, Jugg it!**

Jugg is an open-source incremental build and deployment tool from the Tencent Music engineering team, available as a **standalone CLI + AI Agent Skills** (no IDE required) and an **Android Studio / IntelliJ IDEA plugin**. Reusing trusted outputs from the latest Gradle build, it compiles only current changes and their impact to deploy typical day-to-day changes to a device in seconds—powering both IDE workflows and AI agent edit-compile-deploy-verify loops. With zero Gradle script edits or SDK integration, you can switch back to native Gradle anytime; changes outside the incremental path automatically fall back to Gradle and refresh the baseline.

[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34099-jugg) · [Latest release](https://github.com/tencentmusic/jugg/releases/latest) · [Technical overview](https://juejin.cn/post/7680996030843125796) · [Demo](https://www.bilibili.com/video/BV1W3411C7PU/) · [Jugg Wiki](https://tencentmusic.github.io/jugg/)

## Community

Join the Jugg WeChat group to discuss usage and troubleshooting.

<p align="center">
  <img src="./docs/images/wechat-group.jpg" alt="Jugg WeChat group QR code" width="240">
</p>

## Quick start

### Option 1: One-line install — CLI, AI Agent Skills & Android Studio plugin (Recommended)

Paste this prompt directly to your AI coding agent:

```text
Install Jugg (CLI, AI agent skills/hooks, and the Android Studio plugin if installed):
1. Run the official installer (requires Python 3.7+ and JDK 11+):
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. Ensure ~/.local/bin (or %USERPROFILE%\.jugg\bin on Windows) is on PATH.
3. Verify with `jugg version` and `jugg install-skills --list`.
4. Summarize what was installed (CLI, skills/hooks, and detected Android Studio plugin status). If a running Android Studio needs a restart for the plugin to take effect—or was skipped because an older Jugg plugin is already loaded—ask me whether you should restart Android Studio (or close it to finish updating the plugin) instead of restarting it automatically.
```

This single download installs the standalone `jugg` CLI, configures skills and hooks for your installed AI coding agents (Codex, Claude Code, Gemini / Anti-gravity, CodeBuddy, and Cursor), and automatically installs the Jugg plugin into detected Android Studio installations (or skips IDE setup cleanly if no Android Studio is installed; omit `--install-ide` / `JUGG_INSTALL_IDE` for CLI-only). See the [CLI guide](https://tencentmusic.github.io/jugg/guide/cli) and [Agent Skills](https://tencentmusic.github.io/jugg/capabilities/tools/agent-skills) for details.

### Option 2: Manual Android Studio / IntelliJ IDEA plugin install (Marketplace / Disk)

1. Install **Jugg** from **Settings/Preferences -> Plugins -> Marketplace** (or install a ZIP from [Releases](https://github.com/tencentmusic/jugg/releases/latest)).
2. Create or select a **Jugg Run Configuration** (alongside the native App Run Configuration); the first Run establishes a Gradle baseline, and subsequent Runs compile and deploy incrementally.
3. To install CLI & Agent Skills from the IDE, run `Install Jugg CLI` via Search Everywhere (or **Jugg panel -> More Options -> Tools -> Install Jugg CLI**).

See [Getting started](https://tencentmusic.github.io/jugg/onboarding/) for the complete setup guide.

## How it works

```text
Gradle baseline -> Detect changes & impact -> Incremental compile -> Hot/incremental deploy (or fallback to Gradle)
```

Jugg does not replace Gradle—after a baseline build, it skips unrelated Gradle startup and configuration overhead by invoking Java, Kotlin, D8, and a customized AAPT2 directly on changed files and affected callers, subclasses, and inlined constants, then selects hot reload, hot fix, incremental APK, or reinstall and saves state for the next Run. See [How Jugg works](https://tencentmusic.github.io/jugg/concepts/how-jugg-works) for details.

**Battle-tested before open sourcing** across **10+** large Android codebases at Tencent Music (WeSing, QQ Music, JOOX, Kugou Music, Kugou Live, QQ Browser, Yangshipin, etc.): **800,000+** incremental compilations and **36,000+** hours of build waiting time saved (usage statistics are no longer collected after open sourcing).

## Capabilities

| Area | Supported capabilities |
|---|---|
| Source and resources | Java, Kotlin, mixed Java/Kotlin, Compose, KMP, Compose Multiplatform, `res`, assets, Manifest, native `.so` files |
| Android projects | DataBinding, ViewBinding, supported annotation processors, incremental dependency compilation, incremental builds for release variants, AabResGuard, custom compilers |
| Deployment | Hot reload, hot fix, incremental APKs, multiple APKs, multiple devices, Dynamic Feature, compatibility deployment, and failure recovery |
| Android Test | Application / Library Android Test, Test Results UI, and Logcat attribution |
| Automation | Jugg CLI, MCP, Agent Skills, build and deployment, device and runtime queries, UI automation, and remote diagnostics |

See the [compatibility reference](https://tencentmusic.github.io/jugg/reference/compatibility) for detailed requirements and behavior boundaries.

## Verified compatibility

| Environment | Supported range |
|---|---|
| Android Studio | 2021 (Bumblebee) to Rabbit 3 (2026.2.3) stable; Stingray 1 (Canary 2 verified) |
| IntelliJ IDEA | 2021.1.3 to 2025.1 Beta |
| Android Gradle Plugin | 3.4 to 9.5 |
| Gradle | 5.4.1 to 9.6.1 |
| Kotlin | 1.3 to 2.3 |
| Android | 8 to 17 |

Versions outside these ranges may still work, but they can contain compatibility differences that have not yet been covered. Please open an [Issue](https://github.com/tencentmusic/jugg/issues) when you encounter a reproducible problem.

## Unsupported scope & boundaries

Jugg accelerates everyday local development and debugging and does not replace full Gradle builds. The following scenarios are unsupported or outside the incremental path:

- **Non-goals**: Not for production store releases or release packaging ([release incremental compilation](https://tencentmusic.github.io/jugg/capabilities/compile/release-compile) is experimental and intended for temporary local debugging only); non-Gradle build systems and non-Android targets (such as iOS, Desktop, or HarmonyOS NEXT) are not supported.
- **Devices & runtime**: Devices below Android 8.0 are not supported; Android 8–10 use [compatible hot-fix deployment](https://tencentmusic.github.io/jugg/guide/compat-device) (restarts the app after each deploy); [Hot Reload (Apply Changes)](https://tencentmusic.github.io/jugg/capabilities/deploy/hot-reload) requires Android 11+.
- **Annotation processors**: [Built-in support](https://tencentmusic.github.io/jugg/capabilities/compile/annotation-processors) currently covers only DataBinding, ViewBinding, ARouter, Kuikly, ButterKnife, and Moshi; other annotation processors (such as Room and Hilt) are not supported by default—non-annotation edits still take effect, while annotation-generated code does not update. [Fall back to Gradle](https://tencentmusic.github.io/jugg/guide/downgrade-gradle) manually or extend via a [custom compiler](https://tencentmusic.github.io/jugg/guide/custom-compiler).
- **Bytecode instrumentation**: Bytecode instrumentation is not supported—compilation succeeds, but deployed bytecode omits instrumented changes. [Fall back to Gradle](https://tencentmusic.github.io/jugg/guide/downgrade-gradle) manually or extend via a [custom compiler](https://tencentmusic.github.io/jugg/guide/custom-compiler).
- **Build configuration changes**: Edits to Gradle scripts, dependencies, variants, or source sets, as well as relying on custom Gradle task side effects, [automatically fall back to a Gradle build](https://tencentmusic.github.io/jugg/capabilities/compile/gradle-fallback) to rebuild the baseline.
- **Deletions are ignored**: Deleting resources, `.so` files, or Manifest entries does not trigger a fallback and is ignored. Old artifacts remain in the installed APK (usually harmless unless testing specific reflection scenarios). Run a full Gradle build manually when complete removal is needed; edits to core [Manifest](https://tencentmusic.github.io/jugg/capabilities/compile/manifest) metadata (such as package name or version) also require a full build to take effect.
- **Android Test**: Incremental compilation of dedicated [Android Test](https://tencentmusic.github.io/jugg/guide/android-test) resources and step-by-step debugging are not currently supported.

See [Limits](https://tencentmusic.github.io/jugg/reference/limits) and [Supported packaging methods](https://tencentmusic.github.io/jugg/troubleshooting/supported-packaging) for details.

## Privacy, security & contributing

- **Privacy & network**: Standard `buildPlugin` builds contain no preset backend and never contact one automatically (a Custom Server can still be configured); explicit **Check updates** queries JetBrains Marketplace and GitHub. Issue reports collect only allowlisted, privacy-redacted diagnostics, preview destinations and files before upload, and can be saved locally.
- **Build & develop**: Run `./gradlew buildPlugin` (output: `idea/build/distributions`) or `./gradlew runIde`. See [CONTRIBUTING.md](CONTRIBUTING.md) for prerequisites, repository layout, and PR guidelines.
- **Security**: Report vulnerabilities privately per [SECURITY.md](SECURITY.md) instead of opening a public issue.

## License

Jugg is open source under the [MIT License](LICENSE).
