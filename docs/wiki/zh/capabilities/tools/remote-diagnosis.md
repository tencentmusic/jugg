---
title: 远端诊断
description: 说明何时在不暴露 SSH 凭据的前提下，在配置的远端项目目录中执行非交互式诊断命令。
status: active
tags:
  - capability
  - tools
  - diagnosis
---

# 远端诊断

远端诊断用于在本地日志和 Jugg CLI 结果不足以定位问题时，在配置的远端项目目录中执行一条非交互式 shell 命令。它通过 Jugg 已配置的 SSH 会话运行，不暴露 SSH 凭据，且同时支持 Android Studio 与 Standalone 运行时。它不是默认调试入口，只有在需要远端构建环境上下文时才使用。

## 适用场景

| 场景 | 当前支持情况 | 生效方式 |
|---|---|---|
| 远端 Gradle 构建失败，CLI 日志仍不足以判断根因 | 支持 | 使用 `remote-command` 在不暴露 SSH 凭据的情况下排查远端项目目录 |
| 多次 `compile` / `deploy` 修复重试后仍失败，并且 `gradle-build` 也无法给出足够信息 | 支持 | 说明命令和原因并获得用户明确批准后，使用 `remote-command --confirm true` 执行 |
| 普通本地编译错误 | 不支持 / 不作为首选 | 本地项目会在请求确认前被拒绝；先读 `detail`、`compile_latest.log` 和状态字段 |
| 未经用户授权自动执行远端命令 | 不支持 | 未传 `--confirm true` 时返回 `CONFIRMATION_REQUIRED`，Agent 严禁自动确认 |

## 命令格式

```text
jugg remote-command --command "ls -la build/outputs" --reason "deploy fails after retries and gradle-build detail is insufficient"
jugg remote-command --command "ls -la build/outputs" --reason "deploy fails after retries and gradle-build detail is insufficient" --confirm true
```

`--command` 和 `--reason` 均为必填项，可选参数 `--timeout-seconds` 取值范围为 `5..600`（默认 `120`）。调用方应先完成本地可见证据收集，例如命令返回的 `detail`、日志路径、`status`、设备状态和失败阶段。未传 `--confirm true` 时，Jugg 会返回 `CONFIRMATION_REQUIRED`，并附带脱敏后的目标（`user@ip:port`）、远端项目路径、命令和原因；必须先征得用户明确同意，再使用 `--confirm true` 重新执行。

## Agent 升级流程

```text
compile / deploy 失败
  -> 读取 detail 和完整日志
  -> 修正可判断的问题并重试
  -> 仍失败时尝试 gradle-build
  -> 远端构建或环境信息不足
  -> 展示具体命令与原因，等待用户显式授权
  -> 仅在用户批准后，使用 --confirm true 执行 remote-command
```

远端诊断的目标是补齐本地看不到的环境证据，而不是绕过已有的 Jugg 编译、部署和日志判断；已配置的 SSH 密码会从采集的输出中脱敏。

## 输出如何使用

`remote-command` 返回退出码、脱敏目标、远端项目路径以及有界的 stdout/stderr 详情（超长时附带日志产物路径）用于继续排查。它不代表问题已经被修复，也不替代构建命令的终态判断。

## 相关页面

- [构建与部署](./cli-build-deploy.md)
- [运行时与设备](./cli-runtime-device.md)
- [Jugg CLI](./cli.md)
