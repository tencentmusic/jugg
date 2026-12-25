---
title: 安装
description: 通过一条命令安装 Jugg 独立 CLI 与 AI Agent Skills，或安装 Android Studio 插件并验证 Jugg Run Configuration。
status: active
tags:
  - onboarding
  - installation
---

# 安装

Jugg 支持以 **独立 CLI + AI Agent Skills（无需 Android Studio）** 或 **Android Studio 插件** 两种方式安装。无论哪种方式，均无需修改工程现有代码或 `build.gradle` 配置。

## 环境准备与兼容性要求

在安装前，请确认你的本地开发环境符合以下要求：

| 项目 | 最低要求 | 推荐与支持版本 |
|---|---|---|
| **操作系统** | macOS / Linux / Windows | macOS (Apple Silicon / Intel), Linux, Windows 10/11 |
| **Java 开发环境** | JDK 11+ | JDK 17 / JDK 21 |
| **Python（CLI 与 Agent hooks）** | Python 3.7+ | Python 3.9+（`python3`、`python`，Windows 下亦支持 `py -3`） |
| **Android Studio（CLI 模式下可选）** | Android Studio Bumblebee (2021.1.1)+ | Bumblebee 至 Rabbit |
| **Gradle / AGP** | AGP 3.4+ | AGP 3.4–9.1; Gradle 5.4.1–9.2.1 |
| **目标测试设备** | Android 8.0 (API 26)+ | 物理机或模拟器均可，开启 USB 调试 |

---

## 1. 一键安装 CLI、AI Agent Skills 与 Android Studio 插件（推荐）

一键安装脚本会从 GitHub Releases 下载 Jugg 4.0+ 发行包，解压独立运行时到 `~/.jugg/`，将 `jugg` 链接到 PATH，可选地为本机已安装的 AI 编程助手（Codex、Claude Code、Gemini / Anti-gravity、CodeBuddy、Cursor 以及通用的 `~/.agents` 仅 skills 目录）配置 `jugg-android-dev-loop` skills 与 hooks，并在带上 `--install-ide`（Windows 下为 `JUGG_INSTALL_IDE=1`）时直接复用同一份已下载的发行包为本机检测到的 Android Studio 安装插件。

### macOS / Linux

```bash
# 安装 Jugg CLI + AI Agent skills/hooks + 检测到的 Android Studio 插件
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide

# 仅安装 CLI + AI Agent skills/hooks（不安装 IDE 插件）
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills

# 或仅安装 CLI
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh
```

### Windows (PowerShell)

```powershell
# 安装 Jugg CLI + AI Agent skills/hooks + 检测到的 Android Studio 插件
$env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# 仅安装 CLI + AI Agent skills/hooks（不安装 IDE 插件）
$env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex

# 或仅安装 CLI
irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

### 或者让 AI 编程助手帮你自动安装

直接将下面这段 Prompt 粘贴给 Claude Code、Codex、Anti-gravity、Cursor 或 CodeBuddy：

```text
请帮我安装 Jugg（包含 CLI、本机已安装 AI 编程助手的 skills/hooks，以及检测到的 Android Studio 插件）：
1. 根据当前操作系统执行官方安装脚本（需要 Python 3.7+ 和 JDK 11+）：
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. 确保 ~/.local/bin（Windows 下为 %USERPROFILE%\.jugg\bin）已加入 PATH。
3. 执行 `jugg version` 和 `jugg install-skills --list` 验证安装结果。
4. 汇总 CLI、skills/hooks 以及 Android Studio 插件的安装状态；如果有正在运行的 Android Studio 需要重启才能生效（或因已加载旧版 Jugg 而跳过升级），请先询问我是否需要帮你重启 Android Studio（或关闭后补齐升级），不要未经确认直接重启。
```

### 版本通道选择与参数说明

| 参数 / 环境变量 | 行为说明 |
|---|---|
| 默认（`--channel stable`） | 通过重定向解析 GitHub `releases/latest`（不消耗 GitHub REST API 限流配额），安装最新的 `4.0+` 稳定版。 |
| `--channel canary`（`JUGG_CHANNEL=canary`） | 安装滚动 `canary-nightly` 构建（可能未经完整验证的预览版）。 |
| `--channel dev`（`JUGG_CHANNEL=dev`） | 安装 `main` 分支滚动 `dev-latest` 构建（未验证）。 |
| `--version <ver>`（`JUGG_VERSION=<ver>`） | 安装指定的 `4.0+` 正式发布版本（如 `4.0.8`）。 |
| `--install-skills [args...]`（`JUGG_INSTALL_SKILLS=1`） | 安装完成后执行 `jugg install-skills`，其余非安装脚本参数（如 `--agents claude,codex --no-hooks` 或面向通用 `~/.agents` 仅 skills 目录的 `--agents agents`）原样透传。Windows 下可通过 `JUGG_INSTALL_SKILLS_ARGS` 传递额外参数。 |
| `--install-ide`（`JUGG_INSTALL_IDE=1`） | 复用已下载的发行包为本机检测到的兼容 Android Studio 安装插件（未安装 Android Studio 时自动跳过）。首次安装即使 Android Studio 正在运行也可安全完成（重启 IDE 后生效）；若运行中的 IDE 已加载旧版 Jugg，脚本会跳过原地覆盖并将 ZIP 保存至 `~/.jugg/downloads/` 供关闭 IDE 后重跑或本地安装。 |
| `--ide-dir <path>`（`JUGG_IDE_DIR`） | 指定 IDE 插件目录或 IDE 应用安装路径（POSIX 下可重复传参，Windows 下用 `;` 分隔；隐式启用 `--install-ide`）。 |
| `--include-idea`（`JUGG_INCLUDE_IDEA=1`） | 在 `--install-ide` 自动检测时一并纳入本机已安装的 IntelliJ IDEA。 |
| `JUGG_GITHUB_BASE` | 将默认的 `https://github.com` 替换为自定义镜像前缀，用于直连 GitHub 较慢的环境。 |

### 验证 CLI 安装

打开终端（若刚将 `~/.local/bin` 加入 `PATH`，先重新加载 shell）并执行：

```bash
jugg version
jugg install-skills --list
```

---

## 2. 安装 Android Studio 插件

如果你同时需要 Android Studio 运行配置、Jugg 控制面板和 IDE Debug 附加，可以配合或单独安装 IDE 插件。

### 从 Marketplace 安装或下载插件包

- **JetBrains Marketplace（推荐）**：打开 **Settings/Preferences -> Plugins -> Marketplace**，搜索 `Jugg` 并点击 **Install**。
- **[最新稳定版 Releases](https://github.com/tencentmusic/jugg/releases/latest)**：从 GitHub Releases 下载 `.zip` 包用于手动离线安装。
- **[最新 Canary 构建](https://github.com/tencentmusic/jugg/releases/download/canary-nightly/jugg-canary-nightly.zip)**：由维护者手动触发构建，可能未经完整验证，包含最新实验性功能。

> [!NOTE]
> 企业内网或特定团队如果部署了内部私有分发渠道，优先遵循团队内部版本指引。

### 在 Android Studio 中本地安装

1. 打开 Android Studio。
2. 打开设置面板：
   - macOS: `Android Studio -> Settings...`（或 `Preferences...`，快捷键 `Cmd + ,`）
   - Windows / Linux: `File -> Settings...`（快捷键 `Ctrl + Alt + S`）
3. 在左侧导航中选择 **Plugins**。
4. 点击顶部齿轮图标 ⚙️，在下拉菜单中选择 **Install Plugin from Disk...**。
5. 选择下载的 `jugg-*.zip` 插件压缩包。
6. 点击 **OK**，并在弹出提示框中点击 **Restart IDE** 重启 Android Studio。

### 验证 Jugg 运行配置生成

IDE 重启并等待底部的 Gradle Sync 完成后，打开顶部工具栏的运行配置下拉框，确认自动出现了类似如下命名的运行配置：

```text
jugg:app
```

其中 `app` 为当前主 Android Application 模块名。如果工程包含多个 App 模块，Jugg 会分别为每个可运行模块生成对应的 `jugg:<moduleName>` 配置。

如果未自动生成 Jugg 运行配置，按以下顺序排查：

| 排查点 | 检查与处理方式 |
|---|---|
| **Gradle Sync 状态** | 确认右下角 Sync 是否仍在进行，待其全部完成 |
| **原生 App 配置** | 确认工程本身是否存在可运行的原生 App Run Configuration |
| **重启确认** | 确认安装插件后已完整重启 IDE |
| **重新加载工程** | 尝试 `File -> Invalidate Caches / Restart` 重新加载工程 |

### 可选：调整编译命令与参数

绝大多数工程在 Sync 后能自动推导正确的 Gradle 构建任务与 APK 产物路径。如需针对自定义 build variant 进行微调，可点击运行配置下拉框选择 **Edit Configurations...**：

| 配置项 | 默认推导与作用 |
|---|---|
| **Compile command** | 用于首次建立基线的 Gradle 命令（如 `:app:assembleDebug`） |
| **Output APK name** | 目标构建产物 APK 路径，应与编译命令产物一致 |

---

## 下一步指引

完成 CLI 或插件安装后，即可开始首次运行建立构建基线：

- 👉 **[前往首次运行与建立基线](./first-run.md)**
- 📖 **[阅读 CLI 使用指南](../guide/cli.md)**
