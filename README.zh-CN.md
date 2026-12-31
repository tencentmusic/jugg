<p align="left">
  <a href="./README.md">English</a> | <strong>简体中文</strong>
</p>

# Jugg

<p align="left">
  <a href="https://trendshift.io/repositories/210028?utm_source=trendshift-badge&amp;utm_medium=badge&amp;utm_campaign=badge-trendshift-210028" target="_blank" rel="noopener noreferrer"><img src="https://trendshift.io/api/badge/trendshift/repositories/210028/daily?language=Java" alt="tencentmusic%2Fjugg | Trendshift" width="250" height="55"/></a>
</p>

> 大规模 Android 工程，3 秒看到修改效果。  
> **Life is short, Jugg it! 人生苦短，Jugg 一下。**

Jugg 是腾讯音乐技术团队开源的 Android 秒级增量编译与部署工具，同时提供 **独立 CLI + AI Agent Skills（无需 IDE）** 与 **Android Studio / IntelliJ IDEA 插件** 两种形态。它复用最近一次 Gradle 构建的可信产物，只编译本轮变化及受影响范围，让日常小改动秒级部署到设备，完整支撑 IDE 开发与 AI Agent「修改→编译→部署→验证」闭环。不改 Gradle 脚本、不接 SDK，可随时切回原生 Gradle；超出增量范围时自动回退 Gradle 并重建基线。

[JetBrains Marketplace](https://plugins.jetbrains.com/plugin/34099-jugg) · [最新稳定版](https://github.com/tencentmusic/jugg/releases/latest) · [技术方案介绍](https://juejin.cn/post/7680996030843125796) · [演示视频](https://www.bilibili.com/video/BV1W3411C7PU/) · [Jugg Wiki](https://tencentmusic.github.io/jugg/zh/)

## 社区交流

加入 Jugg 微信交流群，交流使用经验和问题排查。（一群已满 200 人）

<p align="center">
  <img src="./docs/images/wechat-group.jpg" alt="Jugg 微信交流群二维码" width="240">
</p>

## 快速开始

### 方式一：一键安装 CLI、AI Agent Skills 与 Android Studio 插件（推荐）

直接将下面这段 Prompt 发给你的 AI 编程助手即可完成安装：

```text
请帮我安装 Jugg（包含 CLI、本机已安装 AI 编程助手的 skills/hooks，以及检测到的 Android Studio 插件）：
1. 根据当前操作系统执行官方安装脚本（需要 Python 3.7+ 和 JDK 11+）：
   - macOS / Linux: curl -fsSL https://tencentmusic.github.io/jugg/install.sh | sh -s -- --install-skills --install-ide
   - Windows (PowerShell): $env:JUGG_INSTALL_SKILLS="1"; $env:JUGG_INSTALL_IDE="1"; irm https://tencentmusic.github.io/jugg/install.ps1 | iex
2. 确保 ~/.local/bin（Windows 下为 %USERPROFILE%\.jugg\bin）已加入 PATH。
3. 执行 `jugg version` 和 `jugg install-skills --list` 验证安装结果。
4. 汇总 CLI、skills/hooks 以及 Android Studio 插件的安装状态；如果有正在运行的 Android Studio 需要重启才能生效（或因已加载旧版 Jugg 而跳过升级），请先询问我是否需要帮你重启 Android Studio（或关闭后补齐升级），不要未经确认直接重启。
```

该命令只需下载一次发行包，即可同时完成独立 `jugg` CLI 安装、AI 编程助手 skills/hooks 配置（支持 Codex、Claude Code、Gemini / Anti-gravity、CodeBuddy 和 Cursor），并自动为本机检测到的 Android Studio 安装插件（未安装 Android Studio 时自动跳过；若仅需 CLI 可去掉 `--install-ide` / `JUGG_INSTALL_IDE`）。详情见 [CLI 使用指南](https://tencentmusic.github.io/jugg/zh/guide/cli) 与 [Agent Skills](https://tencentmusic.github.io/jugg/zh/capabilities/tools/agent-skills)。

### 方式二：手动安装 Android Studio / IntelliJ IDEA 插件（Marketplace / 本地包）

1. 在 **Settings/Preferences -> Plugins -> Marketplace** 搜索 `Jugg` 安装（或从 [Releases](https://github.com/tencentmusic/jugg/releases/latest) 下载 ZIP 本地安装）。
2. 创建或选择 **Jugg Run Configuration**（与原生 App Run Configuration 并存），首次 Run 通过 Gradle 建立基线，后续修改源码或资源直接秒级增量编译部署。
3. 如需在 IDE 中安装 CLI 与 Agent Skills，可通过 Search Everywhere 执行 `Install Jugg CLI`（或 **Jugg 面板 -> More Options -> Tools -> Install Jugg CLI**）。

详细步骤见 [开始接入](https://tencentmusic.github.io/jugg/zh/onboarding/)。

## 工作原理

```text
Gradle 基线 -> 识别变化与影响扩散 -> 增量编译 -> 热更/增量部署（必要时回退 Gradle）
```

Jugg 不替代 Gradle，而是在一次完整构建后绕过无关的 Gradle 启动与配置开销，直接调用 Java、Kotlin、D8 和定制 AAPT2 编译本轮改动及受影响的调用方、子类与内联常量，按变更类型与设备状态选择热重载、热修复、增量 APK 或重装，并保存状态供下一次 Run 复用。详见 [Jugg 如何工作](https://tencentmusic.github.io/jugg/zh/concepts/how-jugg-works)。

**开源前内部实践数据**：已在腾讯音乐等 **10+** 个大型 Android 工程（全民 K 歌、QQ 音乐、JOOX、WeSing、酷狗音乐、酷狗直播、QQ 浏览器、央视频等）通用验证，累计 **80 万+** 次增量编译、节省 **3.6 万+** 小时构建等待（开源后不再采集工程使用统计）。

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
| Android Studio | 2021（Bumblebee）至 Rabbit 3（2026.2.3）稳定版；Stingray 1（已验证 Canary 2） |
| IntelliJ IDEA | 2021.1.3 至 2025.1 Beta |
| Android Gradle Plugin | 3.4 至 9.5 |
| Gradle | 5.4.1 至 9.6.1 |
| Kotlin | 1.3 至 2.3 |
| Android | 8 至 17 |

未列出的版本不代表一定不可用，但可能存在尚未覆盖的兼容差异。遇到明确问题请提交 [Issue](https://github.com/tencentmusic/jugg/issues)。

## 不支持范围与边界

Jugg 用于加速日常本地开发调试，不替代完整的 Gradle 构建流程。以下场景暂不支持或不走增量生效：

- **非目标场景**：不用于正式商店发布与 Release 打包（[Release 增量编译](https://tencentmusic.github.io/jugg/zh/capabilities/compile/release-compile)为实验性能力，仅适合临时本地调试）；不支持非 Gradle 构建系统，及 iOS、Desktop、HarmonyOS NEXT 等非 Android 目标。
- **设备与运行时**：不支持 Android 8.0 以下设备；Android 8–10 走[兼容热修复部署](https://tencentmusic.github.io/jugg/zh/guide/compat-device)（每次部署后重启）；Android 11 才支持[热重载（Apply Changes）](https://tencentmusic.github.io/jugg/zh/capabilities/deploy/hot-reload)。
- **注解处理器**：目前仅[内置支持](https://tencentmusic.github.io/jugg/zh/capabilities/compile/annotation-processors) DataBinding、ViewBinding、ARouter、Kuikly、ButterKnife、Moshi；其他注解处理器（如 Room、Hilt 等）默认不支持，表现为非注解改动可生效，但注解生成的代码不会变化。需[主动降级 Gradle](https://tencentmusic.github.io/jugg/zh/guide/downgrade-gradle)，或通过[自定义编译器](https://tencentmusic.github.io/jugg/zh/guide/custom-compiler)扩展。
- **字节码插桩**：不支持任何字节码插桩，具体表现为编译成功，但部署的字节码会丢失插桩改动。需[主动降级 Gradle](https://tencentmusic.github.io/jugg/zh/guide/downgrade-gradle)，或通过[自定义编译器](https://tencentmusic.github.io/jugg/zh/guide/custom-compiler)扩展。
- **构建配置变更**：修改 Gradle 脚本、依赖、变体或 SourceSet，以及依赖自定义 Gradle Task 副作用，会[自动降级为 Gradle 构建](https://tencentmusic.github.io/jugg/zh/capabilities/compile/gradle-fallback)重建基线。
- **忽略删除操作**：删除资源、`.so` 或 Manifest 节点不会触发降级，会被忽略。旧内容仍保留在已安装 APK 中（但通常无害，除非需要测试特定反射场景）。如需要彻底移除，需要主动进行一次完整 Gradle 构建；另修改 [Manifest 基础信息](https://tencentmusic.github.io/jugg/zh/capabilities/compile/manifest)（如包名、版本等）需完整构建生效。
- **Android Test**：暂不支持 [Android Test](https://tencentmusic.github.io/jugg/zh/guide/android-test) 专用资源增量编译和单步调试。

完整边界与回退条件见 [限制与边界](https://tencentmusic.github.io/jugg/zh/reference/limits) 和 [支持打包方式](https://tencentmusic.github.io/jugg/zh/troubleshooting/supported-packaging)。

## 隐私、安全与参与贡献

- **网络与诊断隐私**：标准 `buildPlugin` 产物无预设后端、不自动连接后台（用户仍可自行配置 Custom Server）；主动执行 **Check updates** 时查询 JetBrains Marketplace 与 GitHub。问题报告仅采集脱敏白名单诊断文件，上传前展示目标地址与文件清单，也可仅本地保存。
- **构建与开发**：运行 `./gradlew buildPlugin`（产物位于 `idea/build/distributions`）或 `./gradlew runIde`。环境要求、仓库目录与 PR 规范见 [CONTRIBUTING.zh-CN.md](CONTRIBUTING.zh-CN.md)。
- **安全**：安全漏洞请按 [SECURITY.zh-CN.md](SECURITY.zh-CN.md) 私下报告，不要提交公开 Issue。

## License

Jugg 使用 [MIT License](LICENSE) 开源。
