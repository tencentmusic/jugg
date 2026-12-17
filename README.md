<p align="left">
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a>
</p>

# Jugg

<p align="left">
  <a href="https://trendshift.io/repositories/210028?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-210028" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/trendshift/repositories/210028/daily?language=Java" alt="tencentmusic%2Fjugg | Trendshift" width="250" height="55"/></a>
</p>

> See changes in 3 seconds—even in large Android codebases.

**Life is short, Jugg it!**

Jugg is an open-source incremental build and deployment tool from the Tencent Music engineering team, designed to bring changes in large Android codebases on screen within seconds. Available both as a **standalone CLI + AI Agent Skills** (no IDE required) and as an **Android Studio / IntelliJ IDEA plugin**, it reuses trusted outputs from the latest Gradle build, compiles only the current changes and the code affected by them, and quickly deploys code and resources to a device. Small day-to-day changes can typically become visible within 3 seconds.

Jugg requires no Gradle script edits and no SDK integration. You can drive the full edit -> compile -> deploy -> verify loop directly from an AI coding agent or terminal with `jugg`, or use the Jugg Run Configuration inside Android Studio alongside the native App Run Configuration. Switch back to the native Gradle flow at any time; when a project change falls outside the incremental path, Jugg automatically falls back to Gradle and establishes a new baseline.

- [Install CLI & Agent Skills (One-Line Script)](#quick-start)
- [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34099-jugg)
- [Download the latest stable release](https://github.com/tencentmusic/jugg/releases/latest)
- [Technical overview](https://juejin.cn/post/7680996030843125796)
- [Watch the demo](https://www.bilibili.com/video/BV1W3411C7PU/)
- [Jugg Wiki](https://tencentmusic.github.io/jugg/)

## Community

Join the Jugg WeChat group to discuss usage and troubleshooting.

<p align="center">
  <img src="./docs/images/wechat-group.jpg" alt="Jugg WeChat group QR code" width="360">
</p>

## How Jugg works

Gradle and AGP produce complete, trusted Android build outputs, but the fixed cost of Gradle startup, configuration, and task orchestration does not shrink with the size of a change. In a large codebase, changing a single line of code or one resource file can still require a long wait before the result becomes visible.

Jugg does not replace Gradle. After a full build, it reuses the generated APKs, classes, dependencies, and generated sources to establish an incremental compilation baseline. Subsequent runs skip Gradle work unrelated to the current change and directly perform change detection, impact analysis, incremental compilation, and device deployment. Changes to build scripts, dependencies, or other baseline inputs cause Jugg to return to the Gradle path when necessary.

Development of Jugg began in 2021, and it was released internally at Tencent Music in 2023. Before becoming open source, it was used in large Android codebases including WeSing, QQ Music, JOOX, Kugou Music, Kugou Live, QQ Browser, and Yangshipin. Every project used the same general-purpose implementation without business-specific customization.

Validation data collected before the open-source release:

- **10+** large Android codebases
- **800,000+** incremental compilations
- **36,000+** hours of build waiting time saved

> Jugg no longer collects project usage statistics after becoming open source.

## What happens during a Jugg Run

1. **Reuse the baseline**: Read the APKs, classes, dependencies, and project information produced by the latest full Gradle build.
2. **Detect changes**: Combine IDE file events with Git status to identify the source, resource, and project files that actually changed.
3. **Compile incrementally**: Invoke Java, Kotlin, D8, and Jugg's customized AAPT2 directly to produce only the required incremental outputs.
4. **Propagate impact**: Analyze calls, inheritance, inlined constants, and method signatures to automatically recompile affected source files.
5. **Deploy changes**: Select hot reload, hot fix, incremental APK update, or reinstallation according to the change type and device state.
6. **Save state**: After a successful deployment, save incremental outputs and change records as the starting point for the next Run.

Jugg is fast because it processes only the necessary inputs. Impact propagation, Gradle fallback, and deployment state recovery keep the result reliable.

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
| Android Studio | 2021 (Bumblebee) to present |
| IntelliJ IDEA | 2021.1.3 to 2025.1 Beta |
| Android Gradle Plugin | 3.4 to 9.1 |
| Gradle | 5.4.1 to 9.2.1 |
| Kotlin | 1.3 to 2.2 |
| Android | 8 to 16 |

Versions outside these ranges may still work, but they can contain compatibility differences that have not yet been covered. Please open an [Issue](https://github.com/tencentmusic/jugg/issues) when you encounter a reproducible problem.

## Quick start

### Option 1: Standalone CLI & AI Agent Skills (Recommended, no IDE required)

Requires Python 3.7+ and JDK 11+. Installs the `jugg` standalone CLI along with skills and hooks for installed AI coding assistants (Codex, Claude Code, Gemini / Anti-gravity, CodeBuddy, Cursor):

**macOS / Linux:**

```shell
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
```

**Windows (PowerShell):**

```powershell
$env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

**Or paste this prompt directly to your AI coding agent:**

```text
Install Jugg CLI and configure skills/hooks for my installed AI coding agents:
1. Run the official installer (requires Python 3.7+ and JDK 11+):
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. Ensure ~/.local/bin (or %USERPROFILE%\.jugg\bin on Windows) is on PATH.
3. Verify with `jugg version` and `jugg install-skills --list` and summarize the result.
```

> By default, the installer selects the latest `4.0+` stable GitHub release and automatically falls back to `canary-nightly` while the latest stable release is `< 4.0`. Pass `--channel canary|dev` or `--version <ver>` (`$env:JUGG_CHANNEL` / `$env:JUGG_VERSION` on Windows) to override. Omit `--install-skills` if you only want the CLI.

Then run inside any Android project:

```shell
jugg status
jugg compile   # first run establishes a Gradle baseline if needed; later runs compile incrementally
jugg deploy    # hot-swap or deploy changes to a connected device
```

### Option 2: Android Studio / IntelliJ IDEA plugin

1. In Android Studio, open **Settings/Preferences -> Plugins -> Marketplace**, search for `Jugg`, and install it. Alternatively, download a ZIP from [Releases](https://github.com/tencentmusic/jugg/releases/latest) and use **Install Plugin from Disk...**.
2. Open an existing Android project and create or select a Jugg Run Configuration.
3. The first Run uses Gradle to establish a trusted baseline. After that, modify source code or resources and click Run again to see the incremental result.

See [Getting started](https://tencentmusic.github.io/jugg/onboarding/) for the complete setup guide.

## AI Agent Skill and CLI

Jugg provides the `jugg-android-dev-loop` Agent Skill and the `jugg` CLI so AI coding assistants, terminal users, and scripts can use the same build, deployment, testing, runtime inspection, and UI automation capabilities as the IDE plugin. The Skill guides an agent through the complete **edit -> incremental compile -> deploy -> verify -> iterate** workflow, while the CLI wraps the local Jugg MCP service with project discovery, asynchronous task polling, and stable terminal output.

The installer supports Codex, Claude Code, Gemini (including Anti-gravity when its configuration directory exists), CodeBuddy, and Cursor:

- **Standalone (no IDE required)**: run the one-line installer above with `--install-skills` (or run `jugg install-skills` anytime after installing CLI).
- **From Android Studio**: open Search Everywhere and run `Install Jugg CLI`, or select **Jugg panel -> More Options -> Tools -> Install Jugg CLI**, then choose the Agent Skills, CLI, and optional hooks to install.

Common commands:

```shell
jugg status
jugg compile
jugg deploy
jugg instrument --source-path app/src/androidTest/java/com/example/FooTest.kt
jugg layout-dump
```

The CLI uses the initialized IDEA runtime while the project is open in Android Studio, and automatically runs on the standalone runtime when Android Studio is not open. See the [CLI guide](https://tencentmusic.github.io/jugg/guide/cli) and [Agent Skills](https://tencentmusic.github.io/jugg/capabilities/tools/agent-skills) for installation details, command modes, and workflow boundaries.

## Network and diagnostic privacy

The standard `buildPlugin` artifact contains no predefined Jugg backend configuration and does not automatically contact a Jugg backend. The explicit **Check updates** action can query JetBrains Marketplace and GitHub. Users can still configure a Custom Server.

Issue reports collect only privacy-redacted diagnostic files from an explicit allowlist. Before upload, Jugg shows the exact destination and file list. Reports can also be saved locally without sending a network request.

## Project structure

| Module | Responsibility |
|---|---|
| `idea` | IDE plugin entry points, Run Configurations, task orchestration, and UI |
| `main` | Core incremental compilation, deployment, project model, Gradle, and MCP logic |
| `deploy_compat` | Deployment API compatibility across Android Studio versions |
| `platform_compat` | Platform API compatibility stubs used to compile the core logic |
| `jvmti_agent` | JVMTI Agent and app runtime capabilities |
| `aapt2-inclink` | AAPT2 incremental linking tool resources |
| `custom_compilers` | Custom compiler examples |

## Build the project

```shell
# Build the plugin. Output: idea/build/distributions
./gradlew buildPlugin
```

## Security

To report a vulnerability in Jugg, see [SECURITY.md](SECURITY.md). Do not open a public issue.

## Development

```shell
# Start an IDE instance for development and debugging
./gradlew runIde
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for how to report issues, set up the project, and send pull requests.

## License

Jugg is open source under the [MIT License](LICENSE).
