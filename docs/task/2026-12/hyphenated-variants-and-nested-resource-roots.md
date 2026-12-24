# 修复连字符变体配置生成与源码目录内嵌套资源监听

> **Purpose**: Fix automatic Jugg run configuration creation/switching for AGP build variants containing hyphens (`-`, e.g. `api-devDebug`) and fix change detection for Android `resourceDirs`/`assetsDirs` nested inside `sourceDirs` (observed in report `849d45ea`).
> **Decision**: Expand the single-task variant regexes in `IdeaCliRunConfigurationManager`, `CliRunConfigurationGenerator`, and `LibraryTestApkBuildHistory` from `[A-Za-z0-9_]*` to `[A-Za-z0-9_-]*` while keeping strict single-task anchoring; update `FileChangesHandler.checkSource()` to pre-normalize declared roots with segment-level `Path.startsWith` and resolve overlapping roots by deepest match first (favoring `.java`/`.kt` on equal-depth shared roots and falling through on unsupported extensions).
> **Impact**: Projects with hyphenated product flavors now auto-create and sync Jugg run configurations and androidTest replay tasks; modules with co-located `res`/`assets` directories inside `src/main/java` now detect resource/asset edits without sibling prefix collisions or breaking external native-source fallthrough.

## 背景与根因（Report `849d45ea`）

1. **带连字符 `-` 的 Flavor 无法自动生成 Jugg Run Configuration**：
   - 用户工程（`MiaoHui`）的 3 个 App 模块（`:launcher:channel`、`:launcher:dev`、`:launcher:rel`）当前 Active Variant 均为 `api-devDebug`，Android Studio 返回的建议命令为 `./gradlew :launcher:dev:assembleApi-devDebug`。
   - `IdeaCliRunConfigurationManager.generatedCommand()` 与 `CliRunConfigurationGenerator.generatedIdentity()` 使用 `([A-Z][A-Za-z0-9_]*)` 匹配变体后缀（延续自 `#125` 对下划线变体的修复），拒绝了 `-`，导致 3 条建议全部被丢弃；且首次同步时尚未做全量 Gradle 构建，IDE 模型中模块 `moduleType` 为 `Unknown`，回退逻辑随之跳过。
   - `LibraryTestApkBuildHistory.GRADLE_ANDROID_TEST_ASSEMBLE_TASK` 存在同源的 `[A-Za-z0-9_]*` 遗漏。
2. **源码目录内嵌套 `res`/`assets` 改动被静默忽略**：
   - 用户 `ui.impl` 模块的 107/108 个 `resourceDirs` 位于 `ui/impl/src/main/java/.../res` 内。
   - `FileChangesHandler.checkSource()` 先按 `sourceDirs` 匹配，命中后遇到非 `.java`/`.kt` 后缀即直接 `return null`，从未进入 `resourceDirs`/`assetsDirs` 分支；且后两者此前仍使用原始字符串 `file.path.startsWith(it.path)`，存在同前缀目录（如 `res` 与 `response`/`res_backup`）误匹配风险。

## 修改范围

- 变体连字符支持：
  - `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationManager.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfiguration.kt`
  - `main/src/main/java/com/sickworm/intellij/jugg/deploy/instrument/LibraryTestApkBuildHistory.kt`
- 嵌套资源/资产根匹配：
  - `main/src/main/java/com/sickworm/intellij/jugg/project/change/FileChangesHandler.kt`
- 自动化测试：
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfigurationTest.kt`（L1）
  - `main/src/test/java/com/sickworm/intellij/jugg/deploy/instrument/LibraryTestApkBuildHistoryTest.kt`（L1）
  - `idea/src/test/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationFlowTest.kt`（L2）
  - `idea/src/test/java/com/sickworm/intellij/jugg/project/change/FileChangesHandlerSourceRootsTest.kt`（L1）

## TDD 验证记录

### Red（修复前）

```bash
./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.instrument.LibraryTestApkBuildHistoryTest' \
  :idea:test \
  --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' \
  --tests 'com.sickworm.intellij.jugg.project.change.FileChangesHandlerSourceRootsTest' \
  --continue --no-daemon
```

- `:main:test`：32 tests, 2 failed（`CliRunConfigurationTest` 与 `LibraryTestApkBuildHistoryTest` 新增连字符变体用例均失败）。
- `:idea:test`：59 tests, 4 failed（`IdeaCliRunConfigurationFlowTest` 2 个连字符用例 + `FileChangesHandlerSourceRootsTest` 2 个嵌套/重叠根用例均失败）。

### Green（修复后）

```bash
./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.instrument.LibraryTestApkBuildHistoryTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.DeployHistoryManagerTest' \
  :idea:test \
  --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' \
  --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' \
  --tests 'com.sickworm.intellij.jugg.project.change.FileChangesHandlerSourceRootsTest' \
  --tests 'com.sickworm.intellij.jugg.project.change.FileChangesHandlerTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

- `BUILD SUCCESSFUL`（共 135 个测试全绿，0 失败，0 跳过）：
  - `CliRunConfigurationTest`：24/24
  - `LibraryTestApkBuildHistoryTest`：8/8
  - `DeployHistoryManagerTest`：11/11
  - `IdeaCliRunConfigurationFlowTest`：56/56
  - `JuggManagerRunConfigurationSyncTest`：5/5
  - `FileChangesHandlerSourceRootsTest`：3/3
  - `FileChangesHandlerTest`：28/28
