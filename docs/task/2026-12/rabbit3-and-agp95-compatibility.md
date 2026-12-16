# Android Studio Rabbit 3 (2026.2.3) 与 AGP 9.5 兼容性核对与修复

**Purpose** — Verify Jugg compatibility with Android Studio Rabbit 3 (2026.2.3) Stable and Android Gradle Plugin 9.5 (AGP 9.5.3 + Gradle 9.6.1), and fix any discovered regressions.

**Decision** — Keep `RabbitAsDeployerCompat` for Android Studio Rabbit 3 without adding a new compat module (all deployer, ADB, debugger, Sync, and installer ABIs remain backward-compatible with Rabbit 2, and all 6 isolated IDE E2E tests pass). Fix a Gradle 9 (Groovy 4) serialization bug discovered during AGP 9.5 verification by exposing standard `getUseCompose()` / `getUseViewBinding()` / `getUseDataBinding()` JavaBean getters on `ModuleInfo` and regenerating `readProjectInfo.gradle.kts`.

**Impact** — Restores `isUseCompose`, `isUseViewBinding`, and `isUseDataBinding` persistence in `gradle_project_infos.json` across Gradle 9+ / AGP 9+ projects (including AGP 9.5.3 + Gradle 9.6.1), adds an L2 AGP 9.5.3 + Gradle 9.6.1 regression test in `ReadProjectInfoGradle9CompatTest`, and updates `docs/ai/04_engineering_project.md` and bilingual Wiki compatibility pages.

## 1. Android Studio Rabbit 3 (2026.2.3) 兼容核对

### 发行包元数据

- **Release / Channel**: Android Studio Rabbit 3 (`2026.2.3`) Stable
- **Architecture**: macOS ARM (`aarch64`)
- **Official Source**: `https://edgedl.me.gvt1.com/android/studio/install/2026.2.3.6/android-studio-rabbit3-mac_arm.dmg`
- **SHA-256**: `7516e96e286a2b8921f3b8626fd2737cdae74bb046f9118515988b3d071d5d14` (与官方公布值一致)
- **Product Code**: `AI`
- **API Build**: `262.10968.63`
- **Full Build**: `262.10968.63.2623.17128235`
- **Data Directory**: `AndroidStudio2026.2.3`
- **Bundled JBR**: Java 25 (`25.0.4.1`)

### ABI 与适配层核对

- `AsDeployerCompat` 路由：`262.10968.63.2623.17128235` 低于 Stingray 门槛 `263.7307.200.2631.16977666`，高于 Rabbit 基线 `262.9437.185`，按预期选择 `RabbitAsDeployerCompat`。
- 使用 Rabbit 3 自带 JBR 25 的 `javap` 对比 Rabbit 3 与本机 Rabbit 2 (`AI-262.10968.63.2622.16840690`)：
  - `AdbClient`、`DexComparator`、`DexComparator$ChangedClasses`、`model.DexClass`、`OptimisticApkInstaller`、`OverlayDiffer`、`AdbLibApplicationService`、`DeployableToDevice`、`AndroidDebugger`、`AndroidJavaDebugger`、`DeploymentTargetDevicesService`、`DeploymentApplicationService`、`LaunchUtils`、`StudioPathManager`、`GradleSyncState`、`IdeInfo` 签名完全一致。
  - `DeviceHolder` 仅新增 `DeviceHolder(ConnectedDevice)` 重载，原有 `DeviceHolder(IDevice, Optional<ConnectedDevice>)` 构造器完整保留。
  - `GradleProjectPathKt` 仅新增带 `EntityStorage` 的重载，原有 `getGradleProjectPath(Module)` 保持兼容。
  - `v_rabbit`（4 个类引用）和 `v_quail`（66 个类引用）对 Rabbit 3 类路径 0 缺失；`plugins/android/resources/installer/` 四套 ABI（`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`）完整。

### 隔离 IDE 运行时实测

- 打包 `idea/build/distributions/jugg-4.0.7-release.zip`，在隔离配置/系统/插件/日志目录与 `Pixel_6` (API 35) 模拟器上运行 `tools/e2e/ide/run_ide_e2e.py --suite deploy`（清除终端代理环境变量，避免触发 Studio 的 `ProxySettingsDialog` 模态弹窗）：
- **6/6 全部通过**（总耗时 387.7s）：
  1. `test_01_flow01b_flow08b_dev05b_run_baseline_and_add_method_hot_reload`：基线 Run 安装启动 + Java 新增方法增量热更且进程 PID 不变。
  2. `test_02_flow11_debug_session_first_and_incremental`：首次与增量 Debug Run 均成功附加 Java 调试器（ART VM `Debug.isDebuggerConnected() == true`）。
  3. `test_03_dev02b_version_downgrade_keep_data_and_cancel_negative`：降级保留数据与取消分支均正常。
  4. `test_04_flow12b_too_many_changes_cancel_and_confirm_fallback`：变更阈值弹窗取消与确认回退 Gradle 均正常。
  5. `test_05_dep02b_custom_apk_install_script_success_and_failure`：自定义安装脚本成功与失败退出码透传均正常。
  6. `test_06_test04a_android_test_run_configuration_app_lib_pass_and_fail`：App 与 Library 的 `JuggAndroidTestRunConfiguration` 通过/失败均正常。

## 2. AGP 9.5 (9.5.3 + Gradle 9.6.1) 兼容核对与 Groovy 4 修复

### 发现的真实问题

在 `android_demo_project` 切换 `2.3-agp9` 并升级到 **AGP 9.5.3 + Gradle 9.6.1** 实测基线与增量编译后，审计 `build/jugg/database/project_infos.db/gradle_project_infos.json` 发现：`app` 模块启用了 `buildFeatures { compose true; viewBinding true; dataBinding true }`，但序列化产物中完全缺失 `useCompose`、`useViewBinding`、`useDataBinding`，导致读取后三项全部为 `null`。

根因：Gradle 9 内置 **Groovy 4**（如 Gradle 9.6.1 使用 Groovy 4.0.32）。Groovy 4 不再将装箱类型返回值的 `Boolean isXxx()` 方法识别为 JavaBean 属性（仅识别基本类型 `boolean isXxx()`），而 `ModuleInfo` 中 `isUseCompose` / `isUseViewBinding` / `isUseDataBinding` 类型为 `Boolean?`，因此被 `ProjectInfoSerializerInGradle` 的 `JsonBuilder` 静默跳过，影响 Gradle 9 / AGP 9 项目的 DataBinding / ViewBinding 增量判断与 Compose 注解处理判断。

### 修复方案

- 在 `main/src/main/java/com/sickworm/intellij/jugg/project/info/JuggProjectInfo.kt` 的 `ModuleInfo` 类体中补充标准 JavaBean getter：`getUseCompose()`、`getUseViewBinding()`、`getUseDataBinding()`，并重新生成 `main/src/main/resources/gradle/readProjectInfo.gradle.kts`。
- 该改动同时兼容 Groovy 3（Gradle 5–8）与 Groovy 4（Gradle 9+），均输出 `useCompose` / `useViewBinding` / `useDataBinding` 且尊重 `excludeNulls()`，由 `ProjectInfoSerializer` 现有别名映射还原回 `isUse*` 字段，不改变 Kotlin ABI 与 Gson 字段布局，也不影响 Kotlin 1.3（Gradle 5.4.1）脚本语法。

### 回归与端到端验证

1. **TDD 先失败后通过**：在 `ReadProjectInfoGradle9CompatTest` 新增 `generatedScript_shouldPreserveBuildFeaturesAndInjectManifestOnAgp95`（真实 Gradle 9.6.1 + AGP 9.5.3）：修复前在 `isUseViewBinding` 断言失败（`expected:<true> but was:<null>`），修复后通过（同时验证 `variants`、`isUseDataBinding == true`、`isUseCompose == false`、`agpR8Classpath` 与 `androidComponents` Manifest 注入）。
2. **跨版本初始化脚本回归**：
   - `ReadProjectInfoScriptContentTest`（L1 静态语法守卫）：PASS
   - `ProjectInfoSerializerInGradleAndroidTestTest`（L1 Groovy 3 序列化往返）：PASS
   - `ReadProjectInfoGradle5CompatTest`、`ReadProjectInfoGradle6CompatTest`、`ReadProjectInfoGradle7CompatTest.generatedScript_shouldCollectProjectInfoWithWarningsAsErrors`、`ReadProjectInfoGradle9CompatTest.generatedScript_shouldCollectProjectInfoWithWarningsAsErrors`：ALL PASS
   - `:idea:compileKotlin`、`:idea:buildPlugin`（含 `:idea:verifyThirdPartyCompliance`、`:idea:verifyEmbeddedStandaloneBundle`）：ALL PASS
3. **AGP 9.5.3 + Gradle 9.6.1 隔离端到端复测**：基线 `gradle-build` 后确认 `gradle_project_infos.json` 保留 `useCompose=true, useViewBinding=true, useDataBinding=true`；修改 Kotlin、Java、`strings.xml`、DataBinding layout、ViewBinding layout 共 5 个文件后纯增量编译成功，产出并 stage `E2eKotlinProbe.dex`、`E2eJavaProbe.dex`、`ActivityDataBindingJavaDemoBindingImpl.dex`、`DataBinderMapperImpl_Inc_1.dex`、`ActivityViewBindingIncludeBinding.dex` 等全部预期产物。
