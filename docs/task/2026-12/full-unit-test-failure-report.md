# 全量单元测试失败调研报告（2026-12-06）

> **Purpose**: Record the full JVM unit test run timings and confirmed failure cases on `develop/4.0` so the next session can directly investigate and fix each failure without re-running the entire 43-minute suite.
> **Decision**: Categorize all confirmed failures into 3 groups—Code/Fixture regressions (6 cases), Local environment issues (4 cases), and macOS WatchService timing flakiness (1 test class)—while filtering out earlier disk-full and concurrent-run false positives.
> **Impact**: Provides exact reproduction commands, stack/log evidence, and investigation entry points for `:main:test` and `:idea:test`; no production or test code is modified by this report.

---

## 1. 执行基线与耗时总览

- **测试日期**：2026-12-06
- **代码基线**：`develop/4.0`（复跑校验完成时 `HEAD` 为 `08abe00c6`）
- **运行环境**：macOS / OpenJDK `JBR-17.0.12` / Android NDK `27.0.12077973` / `JUGG_TEST_SKIP_DEVICE=true`（跳过真机与模拟器测试）
- **总计范围**：Gradle 全部 9 个含测试源码的任务，共 **3,633** 个用例（跳过 **23** 个）
- **纯测试任务累计耗时**：**2,564.14s（42m 44s）**

| Gradle 测试任务 | 状态 | 墙钟耗时 | 用例数 | 跳过 | 确认失败 |
|---|---|---:|---:|---:|---:|
| `:main:test` | **FAILED** | **1601.99s** (26m 42s) | 2,153 | 20 | **3 稳定 + 1 抖动类** |
| `:idea:test` | **FAILED** | **779.50s** (13m 00s) | 1,068 | 1 | **7**（代码/Fixture 3 + 环境 4） |
| `:cmd_line:test` | PASSED | 172.55s (2m 53s) | 65 | 1 | 0 |
| `:cmd_line:standalone_bootstrap:test` | PASSED | 2.76s | 5 | 0 | 0 |
| `:deploy_compat:standalone_deployer:test` | PASSED | 2.28s | 17 | 1 | 0 |
| `:jvmti_agent:testDebugUnitTest` | PASSED | 2.03s | 158 | 0 | 0 |
| `:jvmti_agent:testReleaseUnitTest` | PASSED | 1.99s | 158 | 0 | 0 |
| `:deploy_compat:v_narwhal_feature:test` | PASSED | 0.59s | 3 | 0 | 0 |
| `:platform_compat:base_api:test` | PASSED | 0.44s | 6 | 0 | 0 |
| 其余 15 个无测试源码子模块 | SKIPPED (`NO-SOURCE`) | < 0.01s/个 | 0 | 0 | 0 |

---

## 2. 确认失败清单（供下一会话逐项调研修复）

### 分类 A：代码 / Demo Fixture 稳定失败（6 个用例，高优先级）

#### A1. Kuikly APT 重写 `KuiklyCoreEntry` 未触发（4 个用例，`:main` 与 `:idea` 同源）

- **失败用例**：
  1. `:main:test` — `com.sickworm.intellij.jugg.compiler.SourceCompileTest#juggAptRetry_shouldTrackAndRollbackChangedKuiklyEntry`（`main/src/test/java/com/sickworm/intellij/jugg/compiler/SourceCompileTest.kt:130`）
  2. `:main:test` — `com.sickworm.intellij.jugg.compiler.SourceCompileTest#juggAptRetry_shouldKeepChangedKuiklyEntryWhenOtherKotlinFileFails`（`main/src/test/java/com/sickworm/intellij/jugg/compiler/SourceCompileTest.kt:215`）
  3. `:idea:test` — `com.sickworm.intellij.jugg.manager.JuggCompilerTest#testKotlinPageShouldRewriteKuiklyGeneratedEntry`（`idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggCompilerTest.kt:600`）
  4. `:idea:test` — `com.sickworm.intellij.jugg.manager.JuggCompilerTest#testKotlinPageShouldCompileGeneratedEntryAfterUnrelatedFailureFixed`（`idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggCompilerTest.kt:600`）
- **报错摘要**：
  - `SourceCompileTest`: `java.lang.AssertionError: KuiklyCoreEntry should be tracked as changed after JuggApt rewrites it.` / `KuiklyCoreEntry should be tracked after JuggApt rewrites it.`
  - `JuggCompilerTest`: `Expected generated entry dex exists: .../staging/classes/com/example/myapplication/generated/KuiklyCoreEntry.dex`
- **关键日志证据**：
  - `[KuiklyPageJuggAptProcessor] No page registrations found in compile files, skip process.`
  - 历史日志中亦出现 `[KuiklyPageJuggAptProcessor] No KuiklyCoreEntry generated file found, skip.`
- **复现命令**：
  ```bash
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.compiler.SourceCompileTest.juggAptRetry_*' --no-daemon
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.manager.JuggCompilerTest.testKotlinPageShould*' --no-daemon
  ```
- **调研入口**：`docs/ai/02_compile_annotations.md`、`KuiklyPageJuggAptProcessor`、`JuggAptCompiler` 以及 `android_demo_project` 基准产物中 `KuiklyCoreEntry` 生成路径。

---

#### A2. ROM 隐藏 API 编译重试恢复失败（1 个用例）

- **失败用例**：
  - `:main:test` — `com.sickworm.intellij.jugg.compiler.SourceCompileTest#romHiddenApi_shouldRecoverWhenSdkAndroidJarShadowsFrameworkJar`（`main/src/test/java/com/sickworm/intellij/jugg/compiler/SourceCompileTest.kt:253`）
- **报错摘要**：
  - `java.lang.AssertionError: Compile should recover by retrying once with the SDK android.jar last.`
- **复现命令**：
  ```bash
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.compiler.SourceCompileTest.romHiddenApi_shouldRecoverWhenSdkAndroidJarShadowsFrameworkJar' --no-daemon
  ```
- **调研入口**：`docs/ai/06_testing.md` §6.5、`docs/ai/02_compile_source.md`、`FrameworkJarDetector`、Demo fixture `android_demo_project/app/src/main/java/com/sickworm/jugg/demo/testcase/romhiddenapi/RomHiddenApiChild.kt` 与 `android_demo_project/app/romlibs/`。

---

#### A3. Kotlin 2.3 + AGP 9 Built-in Kotlin Demo 全量编译失败（1 个用例）

- **失败用例**：
  - `:idea:test` — `com.sickworm.intellij.jugg.compile.KotlinCompileTest#kotlin23Agp9BuiltInFullDemoCompile`（`idea/src/test/java/com/sickworm/intellij/jugg/compile/KotlinCompileTest.kt:176`，耗时 59.27s）
- **报错摘要**：
  - `java.lang.IllegalStateException: assembleDebug failed, see log for details`
- **关键日志证据**：
  - `:app:compileDebugKotlin FAILED`：
    - `DemoAnnotatedService.kt:3:20` / `5:2`: `Unresolved reference 'annotation'` / `'DemoService'`
    - `KotlinBindings.kt:4:8` / `5:8` / `10:12` / `13:6`: `Unresolved reference 'butterknife'` / `'BV'` / `'OnClick'`
    - `CrossModuleDataBindingActivity.kt:31:38`: `Unresolved reference 'common_toolbar'`
- **复现命令**：
  ```bash
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.compile.KotlinCompileTest.kotlin23Agp9BuiltInFullDemoCompile' --no-daemon
  ```
- **调研入口**：`GradleBuildHelper.switchKotlinVersion("2.3-agp9")` 对应的 `android_demo_project` Gradle 配置（AGP 9 built-in Kotlin 下 APT/KAPT/DataBinding/ButterKnife 与新加入的 demo testcase 兼容性）。

---

### 分类 B：本机环境配置导致的失败（4 个用例，中优先级，需评估测试自身环境隔离）

#### B1. `ProjectInfoSerializerInGradleTest` 子进程缺少 `JAVA_HOME`（3 个用例）

- **失败用例**：
  1. `:idea:test` — `com.sickworm.intellij.jugg.gradle.script.ProjectInfoSerializerInGradleTest#testGenerate`（`idea/src/test/java/com/sickworm/intellij/jugg/gradle/script/ProjectInfoSerializerInGradleTest.kt:48`）
  2. `:idea:test` — `com.sickworm.intellij.jugg.gradle.script.ProjectInfoSerializerInGradleTest#collects Kotlin common source directories from Android compilation`（`idea/src/test/java/com/sickworm/intellij/jugg/gradle/script/ProjectInfoSerializerInGradleTest.kt:55`）
  3. `:idea:test` — `com.sickworm.intellij.jugg.gradle.script.ProjectInfoSerializerInGradleTest#collects AGP R8 classpath from Android plugin`（`idea/src/test/java/com/sickworm/intellij/jugg/gradle/script/ProjectInfoSerializerInGradleTest.kt:79`）
- **报错摘要**：
  - `testGenerate`: `gradleProjectInfoFile.exists()` 为 `false`；后两条抛出 `IllegalStateException: Gradle project info was not generated`
- **关键日志证据**：
  - `GradleProjectInfoLocalFetchManager` 执行 `cd ".../android_demo_project" && ./gradlew :app:assembleDebug --dry-run --no-daemon ...` 时子进程输出：
    `ERROR: JAVA_HOME is not set and no 'java' command could be found in your PATH.`
- **复现命令**：
  ```bash
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.gradle.script.ProjectInfoSerializerInGradleTest' --no-daemon
  ```
- **调研入口**：检查测试环境或 `GradleProjectInfoLocalFetchManager` / `CmdExecutor` 启动 `./gradlew` 时是否未透传当前 JVM 的 `java.home` 作为 `JAVA_HOME`（可对照 `docs/task/2026-12/standalone-bundle-install-ide-java-home.md` 的思路）。

---

#### B2. `KmpComposeFlowReproTest` 受本机全局 `~/.gradle/init.d/cache-cleanup.gradle` 影响（1 个类级失败）

- **失败用例**：
  - `:idea:test` — `com.sickworm.intellij.jugg.manager.KmpComposeFlowReproTest#classMethod`（`@BeforeClass prepareFixture`，`idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggCompilerTest.kt:615-678`）
- **报错摘要**：
  - `java.lang.IllegalStateException: KMP Compose fixture assemble failed`
- **关键日志证据**：
  - `Initialization script '/Users/wormchen/.gradle/init.d/cache-cleanup.gradle' line: 12`
  - `Could not get unknown property 'buildCache' for object of type org.gradle.api.internal.cache.DefaultCacheConfigurations.`
  - 原因：本机 `~/.gradle/init.d/cache-cleanup.gradle` 对 `GradleVersion >= 8.0` 调用了 `settings.caches.buildCache`，而该测试切换到 Kotlin 2.1 profile 使用的 Gradle 8.x 版本未暴露 `buildCache` 属性（`buildCache` 在更高 Gradle 8.x 中才引入）。
- **复现命令**：
  ```bash
  ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.manager.KmpComposeFlowReproTest' --no-daemon
  ```
- **调研入口**：确认需修复本机 `~/.gradle/init.d/cache-cleanup.gradle` 版本判断，并评估测试 fixture 启动 Gradle 时是否需要隔离用户级 `GRADLE_USER_HOME` / `init.d`。

---

### 分类 C：macOS 时序抖动测试类（1 个类）

#### C1. `WatchServiceFileChangeMonitorTest` 事件等待超时抖动

- **失败位置**：
  - `:main:test` — `com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitorTest`（`main/src/test/java/com/sickworm/intellij/jugg/project/change/WatchServiceFileChangeMonitorTest.kt`）
- **观测现象**：
  - 首次全量跑失败 **2** 个用例：`watch service should ignore generated directories`、`watch service should report create rename and delete`。
  - 独立重跑失败 **5** 个用例：`watch service should trigger overflow and keep watching parent when new subdirectory hits watch limit`、`watch service should report create rename and delete`、`watch service should report files created inside newly created subdirectories`、`watch service should close cleanly while processing active events without rejected execution`、`watch service should keep watching parent directory when new subdirectory cannot be read`（同时首次失败的 `ignore generated directories` 在独立重跑中通过）。
  - 报错均为 3s–8s 等待期内回调集合为空（例如 `await(3_000)` 断言失败、`got []`、`warnings=[]`），符合 macOS JDK `PollingWatchService` 默认 2s/10s 轮询周期高于测试等待窗口导致的时序抖动。
- **复现命令**：
  ```bash
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitorTest' --no-daemon
  ```
- **调研入口**：`main/src/main/java/com/sickworm/intellij/jugg/project/change/WatchServiceFileChangeMonitor.kt`、`WatchServiceFileChangeMonitorTest.kt`、`docs/task/2026-12/watch-service-new-subdir-and-reset.md`。

---

## 3. 耗时 Top 10 测试类（供性能参考）

| 排名 | 耗时 | 模块 | 测试类 | 用例数 |
|---:|---:|---|---|---:|
| 1 | **383.16s** | `:main:test` | `com.sickworm.intellij.jugg.deploy.DeployHistoryManagerTest` | 10 |
| 2 | **179.13s** | `:main:test` | `com.sickworm.intellij.jugg.gradle.script.ReadProjectInfoGradle9CompatTest` | 16 |
| 3 | **126.43s** | `:main:test` | `com.sickworm.intellij.jugg.deploy.data.DeployDataGeneratorReleaseTest` | 5 |
| 4 | **117.33s** | `:cmd_line:test` | `com.sickworm.intellij.jugg.cmdline.CmdLineTest` | 7 |
| 5 | **110.38s** | `:main:test` | `com.sickworm.intellij.jugg.compiler.source.apt.ARouterJuggAptProcessorTest` | 77 |
| 6 | **76.11s** | `:main:test` | `com.sickworm.intellij.jugg.deploy.data.DeployDataGeneratorTest` | 29 |
| 7 | **56.03s** | `:main:test` | `com.sickworm.intellij.jugg.gradle.script.ReadProjectInfoGradle7CompatTest` | 10 |
| 8 | **54.22s** | `:main:test` | `com.sickworm.intellij.jugg.ai.mcp.actions.TapMcpToolActionTest` | 35 |
| 9 | **43.22s** | `:cmd_line:test` | `com.sickworm.intellij.jugg.cmdline.standalone.SettingsCompileFlowTest` | 1 |
| 10 | **38.18s** | `:main:test` | `com.sickworm.intellij.jugg.gradle.script.ReadProjectInfoGradle6CompatTest` | 2 |

---

## 4. 已排除的误报说明

以下两类首轮异常在清理磁盘与消除同工作区并发 Gradle 进程后复跑均已 **100% 通过**，下一会话无需重复排查：
- **磁盘空间不足误报**：`FileChangesHandlerSourceRootsTest`、`FileChangesHandlerTest`、`TopLevelFlowTest`（`RequiresDeviceRule` 正常跳过）。
- **并发构建类加载/进程冲突误报**：`DataBindingCompileTest`（17/17）、`DataBindingCompileFallbackTest`（17/17）、`AndroidManifestCompilerTest`（10/10）、`ApkFileModifierTest`（6/6）、`CompileConsistencyTest`、`JuggDeployerHelperDeployTest`、`JuggDeployerHelperRecoverTest`、`IdeaPlatformApiTest`、`StandaloneBundleInstallServiceTest`、`JuggHotUpdateClassLoaderArchitectureTest`，以及 `JuggCompilerTest` 除上述 2 个 Kuikly 用例外的其余 21 个用例。
