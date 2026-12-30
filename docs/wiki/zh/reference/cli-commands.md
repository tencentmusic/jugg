---
title: CLI 命令
description: 汇总 jugg CLI 的全局参数、公开子命令和常用参数。
status: active
tags:
  - reference
  - cli
---

# CLI 命令

本页是 `jugg` CLI 的命令和参数速查。它不说明 CLI 适合哪些场景；能力范围和使用建议见 [Jugg CLI](../capabilities/tools/cli.md)，按步骤使用见 [CLI 使用指南](../guide/cli.md)。

## 命令格式

```bash
jugg [--console=plain|rich|json] [--project-dir <path>] [--serial <adbSerial>] [--if-compiling wait|interrupt] <subcommand> [options]
jugg help <subcommand>
```

## 全局参数

| 参数 | 说明 |
|---|---|
| `--console=plain` | 纯文本输出，不显示 spinner。直接运行 Python 脚本时默认使用。 |
| `--console=rich` | 面向人工终端的 spinner 输出。shell wrapper 默认使用。 |
| `--console=json` | 输出 MCP `structuredContent` JSON，适合脚本和 Agent。 |
| `--project-dir <path>` | 直接指定 MCP `projectDir`，跳过当前目录自动匹配。 |
| `--serial <adbSerial>` | 为支持定向的设备命令指定在线设备。问题报告兼容该参数但忽略其值。 |
| `--if-compiling wait` | compile 类命令触发前等待已有编译结束，默认值。 |
| `--if-compiling interrupt` | 不等待旧任务，直接触发新任务并沿用服务端中断语义。 |

`--projectDir`、`--ifCompiling` 这类 camelCase 全局参数会被归一化为 kebab-case。

## 公开子命令

| 子命令 | 用途 |
|---|---|
| `settings` | 列出、读取、设置或重置全局设置。 |
| `run-config` | 列出、查看、切换、新增、修改或删除项目级运行配置（含远程编译设置）。 |
| `cache` | 从其他本地目录复制编译基线，或保存、恢复、查看、删除有界编译缓存快照。 |
| `export-apk` | 将已编译的增量结果写入基线 APK 并重新签名导出到目标目录。 |
| `version` | 显示 CLI 版本和插件版本。 |
| `compile` | 仅执行 Jugg 编译，不部署。 |
| `deploy` | 编译并部署。 |
| `gradle-build` | 强制 Gradle 构建，并继续安装/启动。 |
| `clean-reinstall` | 清数据并重装 APK。 |
| `restart` | 重启目标 App。 |
| `instrument` | 从 androidTest 源文件锚点运行测试。 |
| `status` | 查看设备、fallback、未编译文件和 androidTest baseline 状态。 |
| `layout-dump` | 导出 interaction/ui 稀疏 JSON。 |
| `view-locate` | 通过文本、resource id 或 content-desc 查找元素位置。 |
| `view-inspect` | 反射读取 View 只读属性，含 getter、Kotlin property 和 public 字段。 |
| `tap` | 执行 tap、long-press 或 swipe。 |
| `devices` | 列出已连接设备。 |
| `activity-stack` | 查看 Activity 栈。 |
| `remote-command` | 在不暴露 SSH 凭据的情况下于远端项目目录执行单条非交互式命令；需要用户显式授权（`--confirm true`）。 |
| `report` | 生成诊断包，确认后上传并返回 Report ID。 |
| `wait-logs` | 等待 App 日志 marker、crash 或 timeout。 |

## 全局设置

```bash
jugg settings list
jugg settings get maxCompileSourceModules
jugg settings set maxCompileSourceModules 30
jugg settings set isEmbeddedToApk true --confirm true
jugg settings reset isEnableBackupClasspath --confirm true
```

`jugg settings` 也会列出设置。key 使用 list 显示的原始 camelCase 名称。value 按各设置的实际类型解析：严格布尔值、整数、字符串、记录 JSON 数组或编译模板 JSON 对象。非法值报错且不保存。标为只读的运行能力不能修改。

设置是全局的，持久化在 `~/.jugg/settings.json`；使用相同设置根目录的 Android Studio 与 standalone 共用它。Runtime 自动选择；`--runtime` 仅选择处理请求的进程。这些命令无需打开项目或连接设备。`--project-dir` 仅作为路由提示；`--serial` 和 `--if-compiling` 会被拒绝。

list 包含 key、value 和 description。get 包含 key/value；set/reset 包含 key、previousValue、value 和 changed。需确认的修改返回 `CONFIRMATION_REQUIRED`，提示与 Android Studio 相同。阅读后，显式传入 `--confirm true` 重试；缺失或为 false 时不保存。JSON 模式下失败退出码非零。模板密码和环境变量值在输出中脱敏，脱敏占位符不能保存。

修改 Backup classpath 会在各项目下一次操作前使旧基线失效。显式修改设备兼容设置会安排重新安装。配置含义与存储位置见[配置参考](./configuration.md)。

## 项目运行配置

```bash
jugg run-config
jugg run-config list
jugg run-config get [--target <name|uuid>]
jugg run-config fields
jugg run-config select <name|uuid>
jugg run-config create "app remote" --from "app debug" --select --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev
jugg run-config set isRemoteCompile false
jugg run-config set --set isRemoteCompile=true --set remoteSshIp=10.0.0.1 --set remoteSshPort=22 --set remoteSshUser=dev --password-env JUGG_REMOTE_PWD
jugg run-config set --unset remoteSyncExcludePatterns
jugg run-config set --reset-remote
jugg run-config delete "app remote"
```

`jugg run-config` 无参数时等价于 `list`，用于在 Android Studio 与 standalone 运行时中管理项目级运行配置（构建命令、输出 APK 规则、androidTest 开关、自定义 APK 安装/签名脚本以及远程编译配置）。执行 `jugg run-config fields` 可查看全部 camelCase 字段名、类型、默认值与敏感标记。修改无需 `--confirm true`；拒绝 `--serial` 和 `--if-compiling`；编译运行期间拒绝写入/切换/删除。`delete` 禁止删除最后 1 份配置，删除当前生效配置时会自动切换到剩余首个配置。

为避免 SSH 密码落入 shell 历史或 Agent 对话上下文，CLI 会在 `set <key> <value>`、`--set` 和 `--json` 中拒绝明文 `remoteSshPassword`。建议留空以自动使用 `~/.ssh` 密钥，或通过 `--ssh-key <path>` 指定私钥路径；确需密码认证时，请在本地终端使用 `--password-env <ENV_VAR>`、`--password-stdin`、`--password-prompt`（仅 TTY）或 `--file <local-json>`（兼容 Android Studio 的 `Copy config` JSON 格式）。输出始终将 `remoteSshPassword` 和 `environmentVariables` 脱敏为 `<redacted>`，且拒绝将 `<redacted>` 写回。

## 编译缓存复用与快照

```bash
jugg cache copy --from <source-project-dir>
jugg cache save [--name <name>]
jugg cache restore [--name <name>]
jugg cache list [--all]
jugg cache drop <id>
```

- `copy --from <path>` 会先初始化 Standalone 目标项目，并在兼容性检查前执行符合条件的 worktree Run Configuration 迁移，然后从同机其他本地检出目录或 Git worktree 复制已有全量编译基线到当前项目的私有 Jugg 缓存目录（`build/jugg/`）。不改写目标工程的 Gradle `build/` 目录、不覆盖已有可用基线，也不复制 SSH、安装脚本或正式签名凭据。初始化失败时返回 `PROJECT_NOT_INITIALIZED`。
- `save` 与 `restore` 管理保存在 `<globalRoot>/cache-snapshots/` 下的有配额单项目快照（同一仓库的主 Git 检出目录及其 linked Git worktree 共享同一个仓库快照池与 `--name` 命名槽位；独立的 Google `repo --reference` 工作区保持各自独立的快照池并支持只读共享）。省略 `--name` 时按当前 Git 分支（或游离 `HEAD` 的 `detached/<commit>`）与编译命令槽位存取，且无参 `restore` 优先匹配当前选中运行配置的快照。所有快照（含命名快照）超限时统一按 LRU 自动淘汰。
- `copy` 和 `save` 都保留当前的增量编译产物。如果源工程的运行进程在部署前退出，Jugg 可能无法确认完整的已编译文件列表，此时会拒绝导出并返回 `sourceInvalid`。完成原计划的部署或重新构建源工程基线后再试。Gradle 命令中含有疑似凭据时也会阻止导出。
- `list` 查看当前项目跨越主检出目录与 linked Git worktree 的快照列表，包括来源临时 linked worktree 随后已被删除的快照（`--all` 列出全部项目及已删除的独立工程目录，展示每份快照的来源检出目录路径，并在目录已移除时标记 `[missing]`）；`drop <id>` 按 `list` 返回的不可变 ID 精确删除快照。
- `cache` 拒绝 `--serial` 和 `--if-compiling` 参数。
- `maxCacheSnapshotsPerProject` 默认限制每个项目保存 `5` 份快照（由主 Git 检出目录及其 linked Git worktree 共享）。`maxCacheSnapshotSizeGiB` 默认限制所有项目的文件逻辑大小合计为 `10` GiB。两项设置均接受正整数。调低限额时保留已有快照。当项目快照数达到上限或已有快照总大小超过 `maxCacheSnapshotSizeGiB` 时，下一次保存按最近使用时间优先淘汰同项目中最旧的空闲快照将其降回限额以内（不淘汰正在使用中的快照或即将恢复的目标快照）。若仍无法满足限额，保存失败并返回 `quotaExceeded`。`cacheBackupOnCompileCommandChange`（默认 `ask`，可选 `auto` / `never`）控制 IDE 切换 Git 分支或编译命令覆写活动基线前的交互备份行为，CLI / MCP 不会隐式备份。Android Studio 界面操作见 [分支与 worktree 缓存快照](../guide/cache-snapshots.md)。

## 多设备行为

- `compile`、`status`、`devices` 不要求唯一设备。
- `deploy`、`clean-reinstall`、`instrument` 未传 `--serial` 时处理全部目标设备。
- `restart` 未传 `--serial` 时重启全部目标设备。
- UI、Activity 栈和日志等待等单设备操作发现多个目标设备时返回 `MULTIPLE_DEVICE`，需要通过 `--serial` 指定设备。
- `report` 兼容但忽略 `--serial`，诊断包会尽力收集全部目标设备的错误日志。

## 编译和部署

```bash
jugg compile
jugg deploy --always-restart-app false
jugg gradle-build
jugg clean-reinstall
jugg export-apk [--output-dir <path>]
jugg restart
```

| 命令 | 常用参数 | 说明 |
|---|---|---|
| `compile` | 无 | 只编译，不做部署。 |
| `deploy` | `--always-restart-app <true|false>` | `false` 允许满足条件时走 HOT RELOAD。 |
| `gradle-build` | 无 | 强制 Gradle 构建，失败时会输出日志摘要。 |
| `clean-reinstall` | 无 | 用于本地历史、设备安装状态不一致时恢复。 |
| `export-apk` | `--output-dir <path>` | 将已编译的增量结果导出并重签为 `jugg_inc_*.apk`（默认 `<projectDir>/build/jugg/export_apk`）；拒绝 `--serial` 和 `--if-compiling`。 |
| `restart` | 无 | 重启 App；未指定 serial 时处理全部目标设备。 |

> [!IMPORTANT]
> `deploy`、`gradle-build` 的终态需要同时看 `isCompileSuccess` 和 `isDeploySuccess`。编译成功不等于部署成功。

`deploy` 的成功消息显示 `Deployed files (total: N)` 和本轮成功部署的文件；此前已编译、本轮才部署的文件也计入。无文件下发时 N 为 0。两个成功字段表示流程正常完成，无改动也可成功；`compile` 的消息则显示本轮实际成功编译的文件。

## Android Test

```bash
jugg instrument --source-path app/src/androidTest/java/example/FooTest.kt
jugg instrument --source-path app/src/androidTest/java/example/FooTest.kt --class example.FooTest --method testLogin
```

| 参数 | 说明 |
|---|---|
| `--source-path` / `--sourcePath` | 必填，用于解析 module 与 Test APK。 |
| `--class` | 测试类；单 class 文件可省略。 |
| `--method` | 测试方法；需要已唯一确定 class。 |
| `--runner` | instrumentation runner override。 |
| `--extras` | 分号分隔的 `k=v;k2=v2` 参数。 |

不支持 `--package`、`--testsRegex`、`--regex`、`--clazz`、`--instrumentationRunner`、`-e` 等旧入口或别名。

## 状态和设备

```bash
jugg status --refresh-changes true
jugg devices
jugg activity-stack
```

| 命令 | 常用参数 | 说明 |
|---|---|---|
| `status` | `--refresh-changes <true|false>` | 是否先刷新 git-tracked changed files。 |
| `devices` | 无 | 返回设备列表并标记 selected。 |
| `activity-stack` | 无 | 返回 top activity 和 activity 栈。 |

## UI 工具

```bash
jugg layout-dump --mode interaction
jugg layout-dump --mode ui --include-gone --all-windows
jugg view-locate --resource-id login_button
jugg view-inspect --text 登录 getText() isEnabled()
jugg view-inspect --resource-id bubble_container layoutParams.leftMargin getLayoutParams().getMarginStart()
jugg tap --resource-id login_button
jugg tap --x-percent 50 --y-percent 80
jugg tap --action swipe --unit px --x 500 --y 1600 --end-x 500 --end-y 300 --duration 300
```

| 命令 | 常用参数 |
|---|---|
| `layout-dump` | `--mode`、`--root-layout`、`--include-gone`、`--all-windows` |
| `view-locate` | `--text`、`--resource-id`、`--content-desc` |
| `view-inspect` | `--text`、`--resource-id`、`--content-desc`、`--class-name`、只读表达式 |
| `tap` | `--action`、坐标参数和 `--unit dp\|px`、百分比参数、元素 selector、`--duration` |

`layout-dump` 默认 interaction，裁剪交互摘要；ui 保留已采集树，用于布局验证及辅助还原。mode 不改变其他筛选参数，精确输出含义见 [MCP 工具](./mcp-tools.md)。

`tap` 的模式优先级是 coordinate > percent > element。`swipe` 只支持坐标或百分比模式，不支持元素模式。

## 日志和远端排障

```bash
jugg wait-logs --marker "LoginSuccess" --tags Activity,Repository --timeout-ms 30000
jugg remote-command --command "ls -la build/outputs" --reason "Need to inspect remote Gradle build output" --confirm true
jugg report
```

| 命令 | 参数 | 说明 |
|---|---|---|
| `wait-logs` | `--marker`、`--tags`、`--timeout-ms` | 等待日志 marker、crash 或 timeout。 |
| `remote-command` | `--command`、`--reason`、`--confirm`、`--timeout-seconds` | 在不暴露 SSH 凭据的前提下于远端项目目录执行单条非交互式命令；传入 `--confirm true` 前必须先获用户明确批准（严禁自动确认）。 |
| `report` | 无 | 展示诊断包内容，确认后上传；设备 serial 不会过滤报告日志。 |

## 相关页面

- [MCP 工具](./mcp-tools.md)
- [日志文件](./log-files.md)
- [CLI 使用指南](../guide/cli.md)
