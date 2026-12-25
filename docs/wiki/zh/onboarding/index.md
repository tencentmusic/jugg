---
title: 快速开始
description: 30 秒了解 Jugg 旁路增量构建机制，完成独立 CLI 与 Agent Skills 或 Android Studio 插件安装。
status: active
tags:
  - onboarding
  - quickstart
---

# 快速开始

Jugg 为 Android 工程提供快速增量编译与即时热更能力，大幅减少日常编码调试时的完整 Gradle 构建耗时。它同时支持 **独立 CLI + AI Agent Skills（无需 Android Studio）** 与 **Android Studio 插件** 两种使用方式，无需修改工程代码或 `build.gradle` 脚本，也无需引入任何 SDK。少量代码与资源修改通常可在 3 秒内生效到测试设备。

在 Android Studio 中，Jugg Run Configuration 与原生 App Run Configuration 相互独立共存，随时可切回原生配置执行标准 Gradle 构建。在终端或 AI 编程助手中运行 `jugg` 时，若 Android Studio 已打开目标工程会自动复用 IDEA Runtime，未打开 IDE 时自动通过 Standalone Runtime 执行。

## 开发效率对比

| 评估维度 | 原生 Android Studio (Gradle Run) | Jugg 旁路增量构建 |
|---|---|---|
| **代码/资源修改生效耗时** | 常见耗时 1 ~ 3 分钟（大工程更久） | **通常 1 ~ 3 秒** |
| **构建机制** | 触发完整 Gradle 任务流水线 | 旁路增量编译，复用已有构建基线 |
| **工程侵入性** | 默认依赖原生 Gradle 脚本 | **零侵入**：不改 Gradle、不加 SDK |
| **失败兜底** | 无 | 超出增量范围时**自动回退 Gradle** 并刷新基线 |

## 选择你的接入方式

### 路径 A：一键安装 CLI、AI Agent Skills 与 Android Studio 插件（推荐）

一条命令安装独立 `jugg` CLI，为本机已安装的 AI 编程助手（Codex、Claude Code、Gemini / Anti-gravity、CodeBuddy、Cursor 及通用 `~/.agents` 仅 skills 目录）配置 skills 和 hooks，并自动为检测到的 Android Studio 安装插件（未安装 Android Studio 时自动跳过）：

```bash
# macOS / Linux
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
```

```powershell
# Windows (PowerShell)
$env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

随后在 Android 工程目录下运行 `jugg compile` 或 `jugg deploy`（若尚未建立基线，首次会自动通过 Gradle 建立），或重启 Android Studio 使用 Jugg 运行配置。仅装 CLI、通道选择、镜像加速与 AI Agent 安装 Prompt 见 [安装](./installation.md)。

### 路径 B：安装 Android Studio 插件

1. **[安装 Jugg 插件](./installation.md)**：通过 JetBrains Marketplace 或本地 ZIP 安装到 Android Studio，确认运行配置下拉列表自动生成 `jugg:app`。
2. **[首次运行与建立基线](./first-run.md)**：选中 Jugg 配置点击 Run，跑通一次以自动捕获 Gradle 产物并建立增量基线。

## 核心能力与打包机制导航

深入了解 Jugg 如何在不同场景下工作：

| 关注主题 | 核心说明 | 入口 |
|---|---|---|
| **日常开发运行** | 日常修改 Java/Kotlin/XML 代码后的运行与热更方式 | [运行 App](../guide/run.md) |
| **支持的打包方式** | AabResGuard、Dynamic Feature、混淆增量等支持情况 | [支持哪些打包方式](../troubleshooting/supported-packaging.md) |
| **增量编译原理** | 深入理解 Class 影响分析与 D8 增量 dex 机制 | [增量编译概览](../concepts/incremental-compile/) |
| **回退边界与限制** | 哪些场景会自动回退至完整 Gradle 构建 | [限制说明](../reference/limits.md) |
| **远端编译加速** | 配合远端独立 Linux 构建机分担编译压力 | [远端 Gradle](../guide/remote-gradle.md) |

## 遇到问题时

按常见现象直接定位排查，无需从头翻阅全文：

- **编译报错**（源码/资源/生成代码异常）：查看 [编译失败排查](../troubleshooting/compile-failed.md)。
- **改动未生效**（运行显示成功但界面是旧代码）：查看 [改动没有生效](../troubleshooting/changes-not-applied.md)。
- **App 无法运行**（无法安装、启动或断点未连接）：查看 [无法安装、启动或进入 Debug](../troubleshooting/app-cannot-run.md)。
- **运行时崩溃**（部署后 App 出现闪退）：查看 [部署后 App 崩溃](../troubleshooting/runtime-crash.md)。
- **日志反馈**：通过 [报告问题](../guide/report-issue.md) 导出完整诊断日志并提交 Issue。

---

## 下一步指引

完成概念了解后，立即开始安装 CLI 或插件：

👉 **[前往安装](./installation.md)**
