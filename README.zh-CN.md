<p align="left">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

# Jugg

<p align="left">
  <a href="https://trendshift.io/repositories/210028?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-210028" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/trendshift/repositories/210028/daily?language=Java" alt="tencentmusic%2Fjugg | Trendshift" width="250" height="55"/></a>
</p>

> 大规模 Android 工程，3 秒看到修改效果。

**Life is short, Jugg it! 人生苦短，Jugg 一下。**

Jugg 是腾讯音乐技术团队开源的 Android 秒级增量编译与部署工具，同时提供 **独立 CLI + AI Agent Skills（无需 IDE）** 与 **Android Studio / IntelliJ IDEA 插件** 两种使用形态。它复用最近一次 Gradle 构建留下的可信产物，只编译本轮变化及其影响范围，再将代码和资源快速部署到设备。少量日常修改通常可以在 3 秒内看到效果。

Jugg 不修改 Gradle 脚本，也不要求工程接入 SDK。你可以直接通过 AI 编程助手或终端运行 `jugg` 完成「修改 -> 增量编译 -> 部署 -> 验证」闭环，也可以在 Android Studio 中使用与原生 App Run Configuration 并存的 Jugg Run Configuration；需要原生 Gradle 流程时可随时切回，当工程变化超出增量路径的处理范围时，Jugg 也会自动回退 Gradle 构建并重新建立基线。

- [一键安装 CLI 与 Agent Skills](#快速开始)
- [JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34099-jugg)
- [下载最新稳定版](https://github.com/tencentmusic/jugg/releases/latest)
- [技术方案介绍](https://juejin.cn/post/7680996030843125796)
- [观看演示视频](https://www.bilibili.com/video/BV1W3411C7PU/)
- [Jugg Wiki](https://tencentmusic.github.io/jugg/zh/)

## 社区交流

加入 Jugg 微信交流群，交流使用经验和问题排查。（一群已满 200 人）

<p align="center">
  <img src="./docs/images/wechat-group.jpg" alt="Jugg 微信交流群二维码" width="360">
</p>

## Jugg 方案介绍

Gradle 和 AGP 负责生成完整、可信的 Android 构建产物，但 Gradle 启动、Configuration 和 Task 编排的固定开销不会随着修改量减少。大型工程中，即使只修改一行代码或一个资源文件，也可能需要等待较长时间才能看到结果。

Jugg 不替代 Gradle，而是在一次完整构建之后复用 APK、Class、依赖和生成源码等产物，建立增量编译基线。后续 Run 会绕过与本轮修改无关的 Gradle 工作，直接完成变化识别、影响分析、增量编译和设备部署。修改构建脚本、依赖或其他影响基线的内容时，Jugg 会按需回到 Gradle 路径。

Jugg 于 2021 年开始研发，2023 年在腾讯音乐内部发布。开源前已用于全民 K 歌、QQ 音乐、JOOX、WeSing、酷狗音乐、酷狗直播、QQ 浏览器、央视频等大型 Android 工程，所有工程均使用同一套通用实现，没有业务定制逻辑。

开源发布前累计验证数据：

- **10+** 个大型 Android 工程
- **80 万+** 次增量编译
- **3.6 万+** 小时编译等待节省

> 开源后，Jugg 不再采集工程使用统计。

## 一次 Jugg Run 如何完成

1. **复用基线**：读取最近一次完整 Gradle 构建生成的 APK、Class、依赖和工程信息。
2. **识别变化**：结合 IDE 文件事件与 Git 状态，确定本轮真正变化的源码、资源和工程文件。
3. **增量编译**：直接调用 Java、Kotlin、D8 和定制 AAPT2 等工具，只生成本轮需要的增量产物。
4. **扩散影响**：分析调用、继承、常量内联和方法签名等影响，自动补充必须重新编译的源码。
5. **部署变更**：根据修改类型和设备状态，在热重载、热修复、增量 APK 更新或重新安装之间选择合适策略。
6. **保存状态**：部署成功后保存增量产物与变更记录，作为下一次 Run 的起点。

Jugg 的速度来自只处理必要输入；结果的可信度来自影响扩散、Gradle 回退和部署状态恢复。

## 能力范围

| 领域 | 已支持能力 |
|---|---|
| 源码与资源 | Java、Kotlin、Java/Kotlin 混编、Compose、KMP、Compose Multiplatform、res、assets、Manifest、native `.so` |
| Android 工程 | DataBinding、ViewBinding、已适配的注解处理器、依赖增量编译、Release 增量编译、AabResGuard、自定义编译器 |
| 部署 | 热重载、热修复、增量 APK、多 APK、多设备、Dynamic Feature、兼容部署与失败恢复 |
| Android Test | Application / Library Android Test、Test Results UI、Logcat 归因 |
| 自动化 | Jugg CLI、MCP、Agent Skills、构建部署、设备与运行时查询、UI 自动化、远端诊断 |

更完整的支持条件和行为边界请查看 [兼容范围](https://tencentmusic.github.io/jugg/zh/reference/compatibility)。

## 已验证兼容范围

| 环境 | 范围 |
|---|---|
| Android Studio | 2021（Bumblebee）至今 |
| IntelliJ IDEA | 2021.1.3 至 2025.1 Beta |
| Android Gradle Plugin | 3.4 至 9.1 |
| Gradle | 5.4.1 至 9.2.1 |
| Kotlin | 1.3 至 2.2 |
| Android | 8 至 16 |

未列出的版本不代表一定不可用，但可能存在尚未覆盖的兼容差异。遇到明确问题请提交 [Issue](https://github.com/tencentmusic/jugg/issues)。

## 快速开始

### 方式一：独立安装 CLI 与 AI Agent Skills（推荐，无需 IDE）

环境要求：Python 3.7+ 和 JDK 11+。一条命令即可安装 `jugg` 独立 CLI，并自动为本机已安装的 AI 编程助手（Codex、Claude Code、Gemini / Anti-gravity、CodeBuddy、Cursor）配置 skills 和 hooks：

**macOS / Linux：**

```shell
curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
```

**Windows (PowerShell)：**

```powershell
$env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
```

**或者直接将下面这段 Prompt 发给你的 AI 编程助手自动完成安装：**

```text
请帮我安装 Jugg CLI 并配置本机已安装 AI 编程助手的 skills 和 hooks：
1. 根据当前操作系统执行官方安装脚本（需要 Python 3.7+ 和 JDK 11+）：
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. 确保 ~/.local/bin（Windows 下为 %USERPROFILE%\.jugg\bin）已加入 PATH。
3. 执行 `jugg version` 和 `jugg install-skills --list` 验证安装结果并汇总输出。
```

> 默认优先选择最新的 `4.0+` 稳定版 GitHub Release；在稳定版尚未发布 `4.0+` 时，自动回退到 `canary-nightly`。可通过 `--channel canary|dev` 或 `--version <ver>`（Windows 下设置 `$env:JUGG_CHANNEL` / `$env:JUGG_VERSION`）显式指定；若只需安装 CLI，去掉 `--install-skills` 即可。

安装完成后，在任意 Android 工程目录下直接运行：

```shell
jugg status
jugg compile   # 首次无基线时自动执行 Gradle 建立基线，后续秒级增量编译
jugg deploy    # 热更或部署改动到已连接设备
```

### 方式二：安装 Android Studio / IntelliJ IDEA 插件

1. 在 Android Studio 中打开 **Settings/Preferences -> Plugins -> Marketplace**，搜索 `Jugg` 并安装；也可从 [Releases](https://github.com/tencentmusic/jugg/releases/latest) 下载 ZIP，通过 **Install Plugin from Disk...** 安装。
2. 打开现有 Android 工程，创建或选择 Jugg Run Configuration。
3. 首次 Run 通过 Gradle 建立可信基线；之后修改源码或资源，再次点击 Run 查看增量结果。

详细步骤见 [开始接入](https://tencentmusic.github.io/jugg/zh/onboarding/)。

## AI Agent Skill 与 CLI

Jugg 提供 `jugg-android-dev-loop` Agent Skill 和 `jugg` CLI，让 AI 编码助手、终端用户及脚本使用与 IDE 插件相同的构建、部署、测试、运行时检查和 UI 自动化能力。Skill 引导 Agent 完成完整的 **修改 -> 增量编译 -> 部署 -> 验证 -> 继续迭代** 工作流；CLI 则封装本地 Jugg MCP 服务，负责工程发现、异步任务轮询和稳定的终端输出。

安装器支持 Codex、Claude Code、Gemini（配置目录存在时包含 Anti-gravity）、CodeBuddy 和 Cursor：

- **独立安装（无需 IDE）**：直接执行上方一键安装命令并附带 `--install-skills`（或装完 CLI 后运行 `jugg install-skills`）。
- **在 Android Studio 中安装**：打开 Search Everywhere 执行 `Install Jugg CLI`，或选择 **Jugg 面板 -> More Options -> Tools -> Install Jugg CLI**，勾选需要的 Agent Skills、CLI 和可选 hooks。

常用命令：

```shell
jugg status
jugg compile
jugg deploy
jugg instrument --source-path app/src/androidTest/java/com/example/FooTest.kt
jugg layout-dump
```

工程在 Android Studio 中打开并完成初始化时，CLI 使用 IDEA Runtime；未打开 IDE 时自动通过 Standalone Runtime 完成编译与部署。安装细节、输出模式和工作流边界见 [CLI 使用指南](https://tencentmusic.github.io/jugg/zh/guide/cli) 与 [Agent Skills](https://tencentmusic.github.io/jugg/zh/capabilities/tools/agent-skills)。

## 网络与诊断隐私

标准 `buildPlugin` 产物不包含预设的 Jugg 后端配置，不自动连接 Jugg 后台；主动执行 **Check updates** 时可查询 JetBrains Marketplace 和 GitHub。用户仍可自行配置 Custom Server。

问题报告仅从脱敏白名单中收集诊断文件；上传前会展示准确的目标地址和文件列表，也可以只保存到本地而不发起网络请求。

## 项目结构

| 模块 | 职责 |
|---|---|
| `idea` | IDE 插件入口、运行配置、任务编排和 UI |
| `main` | 增量编译、部署、项目模型、Gradle 与 MCP 核心逻辑 |
| `deploy_compat` | 不同 Android Studio 版本的部署 API 兼容层 |
| `platform_compat` | 供核心逻辑编译使用的平台 API 兼容桩 |
| `jvmti_agent` | JVMTI Agent 与 App 运行时能力 |
| `aapt2-inclink` | AAPT2 增量链接工具资源 |
| `custom_compilers` | 自定义编译器示例 |

## 构建项目

```shell
# 构建插件，产物位于 idea/build/distributions
./gradlew buildPlugin
```

## 安全

若发现 Jugg 的安全漏洞，请按 [SECURITY.zh-CN.md](SECURITY.zh-CN.md) 私下报告，不要提交公开 Issue。

## 开发

```shell
# 启动用于开发和调试的 IDE
./gradlew runIde
```

如何反馈问题、搭建环境和提交 Pull Request，见 [CONTRIBUTING.zh-CN.md](CONTRIBUTING.zh-CN.md)。

## License

Jugg 使用 [MIT License](LICENSE) 开源。
