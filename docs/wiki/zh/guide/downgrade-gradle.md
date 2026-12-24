---
title: 降级 Gradle 编译
description: 说明无文件变化运行、主动点击降级按钮、依赖变化弹窗和源码过多确认框中，什么时候让 Jugg 改走 Gradle 编译。
status: active
tags:
  - guide
  - gradle
  - fallback
---

# 降级 Gradle 编译

Jugg 默认先尝试增量。当当前修改需要完整 Gradle 链路确认，或者你想刷新一次完整构建基线时，可以让本轮改走 Gradle 编译。它会更慢，但结果更接近原生 Android Studio Run。

## 无文件变化时运行

没有保存的新改动时再次点击 Jugg Run，Jugg 可能弹出确认框，询问是否继续用 Gradle 编译。

| 选择 | 结果 |
|---|---|
| Yes | 本轮改走 Gradle 编译，完成后安装并启动 App |
| No | 取消本轮运行 |
| Just clean reinstall APK | 清理 App 数据并重装 APK |
| Export incremental APK | 导出当前已经编译过的增量 APK |

这个场景常见于两种情况：你确实想刷新基线，或者只是误点了一次 Run。误点时选 No 即可。

## 主动点击降级按钮

如果你明确要完整 Gradle 构建，可以点击 IDE 里的 `(Jugg) Fallback to Gradle compile`。终端或 Agent 场景可以执行：

```bash
jugg gradle-build
```

适合主动降级的情况：

- 刚切分支或拉取了大量代码（如果已为目标分支或兄弟 worktree 保存缓存快照，直接运行 Jugg Run 可自动恢复；见 [分支与 worktree 缓存快照](./cache-snapshots.md)）。
- 改了 Gradle 插件、依赖、source set、Manifest placeholder。
- 怀疑本轮增量结果不对，需要用 Gradle 对照。
- 删除了类、资源或 Manifest 节点，要确认旧内容已经消失。

Gradle 成功后，Jugg 会重新读取 APK、classpath、mapping 和资源基线。后续小改动仍然可以继续 Jugg Run。

无文件变化的回退确认框和主动降级确认框中，可以勾选 `Clean Gradle cache on fallback`。本轮会先执行 Gradle `clean`，再执行原构建任务，并禁用 Gradle build cache、强制重新执行任务。该选择只对本轮生效，不修改保存的运行配置。

清理范围由工程的 `clean` 任务决定；位于该范围之外的生成器缓存需要按工程提供的方式清理。清理后重建的耗时取决于各工具可复用的中间产物。

## 取消已经开始的 Gradle 编译

如果确认弹窗还没有关闭，选择 `No` 或直接关闭弹窗即可取消本轮运行。

如果 Gradle 已经开始，在 Run tool window 中点击 Stop。停止操作只影响本轮构建；下次点击 Jugg Run 时，Jugg 仍会重新判断能否增量。未完成的 Gradle 产物不会作为新的完整构建基线，后续需要时会再次执行 Gradle 构建。

## build 文件变化弹窗

修改 `build.gradle`、`settings.gradle` 或依赖声明后，Jugg 可能展示依赖变化确认框。如果同时有过多源码变化，Jugg 会先询问是否继续大规模增量；只有选择 `Continue incremental compile` 后，才继续展示 build 文件变化。

| 选择 | 什么时候选 |
|---|---|
| Fallback to Gradle | 不确定依赖变化影响，或改了插件、variant、source set |
| Find out changed Libraries | 只改了依赖版本，并且想让 Jugg 尝试依赖库增量 |
| Ignore build changes | 确认 build 文件变化和当前 APK 无关 |
| 关闭弹窗 | 取消本轮运行 |

不确定时选 Fallback to Gradle。这里多花一点时间，通常比带着不准的基线继续增量更省事。

## 源码变化过多弹窗

一次修改覆盖的源码文件或模块过多，或者这次修改需要继续编译的受影响文件过多时，Jugg 可能弹出确认框。增量编译这些文件通常比完整 Gradle 更慢，所以默认仍走 Gradle。

| 选择 | 结果 |
|---|---|
| Fallback to Gradle | 本轮改走完整构建。按钮立刻可点 |
| Continue incremental compile | 仅本轮继续增量。按钮会先倒计时 2 秒 |
| 关闭弹窗 | 取消本轮运行 |

MCP、CLI 和状态查询不会弹出这张确认框，会直接改走 Gradle。

## 相关页面

- [运行 App](./run.md)
- [分支与 worktree 缓存快照](./cache-snapshots.md)
- [导出增量 APK](./export-incremental-apk.md)
- [清理数据](./clean-data.md)
- [Gradle 回退与基线重建](../concepts/gradle-fallback-baseline.md)
- [Gradle 回退](../capabilities/compile/gradle-fallback.md)
- [编译失败](../troubleshooting/compile-failed.md)
- [改动没有生效](../troubleshooting/changes-not-applied.md)
