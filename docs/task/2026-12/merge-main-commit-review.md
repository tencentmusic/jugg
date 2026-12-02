# Main integration review

**Purpose:** Merge local main into develop/4.0 and audit every incoming commit.
**Decision:** Preserve develop APIs and version 4.0.6 while integrating all incoming behavior and release facts.
**Impact:** Fourteen commits integrated; legacy knowledge additions move into the maintained English knowledge base.

合并前 HEAD：`4f961333d1e5c8a0fafb2d2a8e89f0cba4fc7c6d`。本地 main：`195abde34dbf8385f8107c904eef144ac46ede82`。未 fetch 或 push。

## Subagent 逐提交审查

| Commit | 核对结论 |
|---|---|
| `18589cc78` [bugfix][wiki] fix Vite vulnerabilities in the wiki toolchain | 内容完整保留 |
| `99579e0d5` [bugfix][compat] fix hot reload failing on added methods in Quail and newer Android Studio | 当前分支已有等效实现，保留当前 API 适配 |
| `846bb7e04` [optimize][deploy] downgrade installer phase failure log to debug | 内容完整保留 |
| `e09a72560` [bugfix][compat] fix push-overlay-only deploy still attaching agent in Quail and newer Android Studio | 当前分支已有等效实现，保留当前 API 适配 |
| `e3b0df70b` [bugfix][compile] fix incremental style edits not taking effect when overriding baseline styles | 修复保留；同时保留当前 fixture 和 main 两轮资源修改回归 |
| `7b2a92be8` [test][test suite] fix FakeGitManager compilation after IGitManager update | 当前分支已有等效实现，保留当前 API 适配 |
| `1320a8cfb` [bugfix][compile] fix missing bridge methods when adding interface default methods | 内容完整保留 |
| `ca14db7d7` [feature][compile] support incremental recovery for multi-git projects without root git | 内容完整保留 |
| `8c350c343` [bugfix][compile] fix hidden framework APIs unresolved for library modules | 内容完整保留 |
| `6c8f8f91b` [optimize][project] skip non-jar runtime artifacts for library modules | 内容完整保留 |
| `22b48e1e2` [optimize][deploy] persist deploy history crc cache for faster recovery with large untracked directories | 内容完整保留 |
| `c73df26d1` [docs] update wechat-group.jpg | 内容完整保留 |
| `cdf17534f` [docs][docs] add Trendshift badge to README | 内容完整保留 |
| `195abde34` [other] update version to 3.6.10 | 保留 4.0.6 版本；双语 YAML 保留 3.6.10，HTML 补齐六条更新 |

## 冲突与适配

Quail 保留当前 DTO、Arch 和 ByteString 转换，以及 structural redefinition、variable reinitialization 和 push-only overlay 实现。测试保留 project.info 包名；新增 MCP 测试传入当前 registry/arguments；Git detector 测试采用当前 Logger。样式回归共用现有 dump helpers。

## English-first 审查

| Incoming Chinese item | Classification | English landing / exception | Unresolved facts |
|---|---|---|---|
| change_log/change_log_cn.html | Localization | change_log/change_log.html 同步六条新增 | 无 |
| change_log/change_log_rc_cn.yaml | Localization | change_log/change_log_rc.yaml 同步版本条目 | 无 |
| docs/ai_knowledge/02_compile_source.md | Current product facts | docs/ai/02_compile_source.md；核对 class 回写和 staging 接口发现实现 | 无 |
| docs/ai_knowledge/04_engineering_ide.md | Current product facts | docs/ai/04_engineering_ide.md；核对 DeployHistoryDb 和 MCP 基线判定 | 无 |
| docs/ai_knowledge/04_engineering_project.md | Current product facts | docs/ai/04_engineering_project.md；核对 runtime JAR 采集实现 | 无 |
| docs/task/2026-11/wiki-vite-security.md | Historical task | 保留原文并补英文 Purpose / Decision / Impact | 无 |

旧知识库路径保持删除，独有事实已经迁移；中文诊断和有意义测试输入按例外保留。用户 Wiki 操作契约未变化，无需新增页面。

## 验证

不新增测试框架；复用现有行为回归与编译证据验证集成。Subagent 静态逐提交核对通过，两处遗漏已补齐。初次测试编译暴露 MCP 参数和 Logger 引用迁移问题，已修正。最终运行结果见后续记录。

最终 `:idea:compileKotlin` 与六个定向测试 owner（DeployHistoryDbCrcCacheTest、BaseCompileContextModuleDependenciesTest、LibraryTestApkBuildHistoryTest、ListProjectsMcpToolActionTest、ReadProjectInfoScriptContentTest、GitFileChangesDetectorTest）通过。测试计数：[57, 0, 0, 1]（tests / failures / errors / skipped）。

DeployHistoryManagerTest 首次因缺 ANDROID_HOME 失败；补齐环境后，其 demo assemble 子进程阻塞于输出写入（线程栈证据位于 /tmp/jugg-demo-wrapper-stack.txt），已停止该轮。该 owner、真实 IDE/设备、样式与默认接口的 demo 集成回归未完成，不据此声称运行时验证通过。

最终候选 English-first 检查仅剩两份本地化 changelog 与两份任务档案；本记录按 Task record 豁免，包含英文摘要，无新增待定事实。`git diff --cached --check` 通过。最终合并提交再次运行相同检查。
