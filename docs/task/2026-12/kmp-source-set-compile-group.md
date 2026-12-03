# 修复同目录 KMP 源集的增量编译分组

## 问题
#84：AGP 9 的 Android KMP 库新增同工程 KMP 依赖后，依赖排序把 `commonMain` 排到了 `commonTest`（或同根目录其他模块）后面。多个源集共享 Gradle 模块根目录，增量编译按目录分组、取排序中的第一个配置，导致误用错误源集的依赖。

## 修复
1. `BaseCompiler` 改为两步解析目标编译模块：优先按 `(name, normalizedRootPath)` 在 `modulesWithOrder` 中精确匹配文件所属的源集模块；仅当精确匹配失败（过期的 `ChangedFile.module`）时，再在同根目录且 `isAndroidTestModule` 一致的候选中兜底（单候选直接命中，多候选按 `sourceDirs + kotlinCommonSourceDirs` 最长路径前缀匹配），避免强绑定 `commonMain` 命名假设。
2. `ModulePathMergePolicy` 补充识别 `.commonTest`、`.jvmTest`、`.androidUnitTest`、`.androidHostTest` 为 `JvmTest`，在 IDE 模块采集和合并阶段跳过这些 KMP 单元测试源集。

## 验证
- 回归测试：`BaseCompilerTest`（覆盖同根 `commonMain`/`androidMain`/`commonTest` 依赖排序变化、无 `commonMain` 的多源集共享根目录、stale 模块多候选按 `sourceDirs` 兜底）与 `ModulePathMergePolicyTest`（覆盖 KMP 单元测试源集过滤及 `resolveIdeModuleName` 不误对齐 `.commonTest`）、`ModuleApkBelongsUtilsAndroidTestTest`、`JuggProjectInfoMerger*Test`、`CompileContextManagerAndroidTestFilterTest` 均通过，`:idea:compileKotlin` 编译通过。
- 端到端真机验证：使用 #84 同一份 `2.3-agp9` Demo（含 `:kmpCompose` 依赖 `:probeRoute`），在 Android Studio Sync 并全量构建后，修改 `CommonPlatformHelper.kt` 调用 `ToyRoute.path()`，日志确认 `commonTest` 已被过滤、增量编译精确命中 `kmpCompose.commonMain`、`Jugg HOT_RELOAD SUCCESSFUL`。
