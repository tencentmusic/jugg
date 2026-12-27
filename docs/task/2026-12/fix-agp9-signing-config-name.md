# Fix Missing `signingConfigName` When Resigning APK on AGP 9

**Purpose**: Resolve incremental APK resigning failures (`Unable to update APK, signing config not found.`) on AGP 9 projects and eliminate the misleading Run console appearance of hanging at `Resigning APK...`.
**Decision**: Resolve each variant's `signingConfigName` from the Android DSL (`buildType` > `productFlavors` > `defaultConfig`) inside `GradleVariantCollector.registerAndroidComponentsVariants`, and log a `warn` message in `IncrementalDeployHelper.updateApk` when signing config validation fails.
**Impact**: AGP 9 projects with `signingConfigs` bound in DSL now populate `Variant.signingConfigName` in `gradle_project_infos.json`, enabling incremental APK resigning (e.g. manifest/resource edits) without failing or appearing hung.

## Trigger Conditions

All of the following conditions occur together:
1. The Android project uses **AGP 9.x** (verified on AGP 9.5.2 + Gradle 9.9.2), where legacy `android.applicationVariants` has been removed and `GradleProjectInfoReader` falls back to `GradleVariantCollector` (`androidComponents.onVariants`).
2. An incremental compile modifies files that require APK resigning and reinstallation (e.g. `AndroidManifest.xml` or `resources.arsc`), entering `JuggDeployerHelper` -> `IncrementalDeployHelper.updateApk`.
3. `JuggSettings.isAutoFallbackToGradleWhenDeployError` is `false` (default in IDE).

## Root Cause

1. `GradleVariantCollector.registerAndroidComponentsVariants` hardcoded `signingConfigName = null` for every collected variant, even though `GradleProjectInfoReader.readSigningConfigs` successfully read `android.signingConfigs` (`[debug, release]`).
2. During APK resigning, `BaseCompileContext.resolveModuleSigningConfig` matched `it.configName == variant.signingConfigName`, which always returned `null` and triggered `Unable to update APK, signing config not found.`.
3. `IncrementalDeployHelper.updateApk` returned `false to failedReason` without calling `logger.warn`, and `JuggRunningTask` only logged the deploy failure at `FINE`/`DEBUG` level, leaving `INFO: Resigning APK...` as the last visible console line.

## Changes

- `main/.../gradle/script/GradleVariantCollector.kt`: Add `resolveVariantSigningConfigName(project, variantInfo)` using AGP DSL precedence (`buildType.signingConfig.name` > `productFlavors[].signingConfig.name` > `defaultConfig.signingConfig.name`), keeping Kotlin DSL 1.4 compatibility (`allWarningsAsErrors=true`, no trailing commas). Library modules without `signingConfig` stay `null`.
- `main/.../compiler/IncrementalDeployHelper.kt`: Log `logger.warn(it)` before returning `false to it` when `validateSigningConfig(signingConfig)` fails.
- `main/.../gradle/script/GradleVariantCollectorTest.kt`: Add L1 unit tests covering `buildType` / `productFlavors` / `defaultConfig` precedence and library modules.
- `main/.../gradle/script/ReadProjectInfoGradle9CompatTest.kt`: Add `signingConfigName` assertions for AGP 9 app and library variants.
- `docs/ai/04_engineering_project.md`: Document AGP 9 `signingConfigName` DSL resolution precedence.

## Verification

- `./gradlew :main:test --tests "com.sickworm.intellij.jugg.gradle.script.GradleVariantCollectorTest" --rerun-tasks` (JDK 17, PASS)
- `./gradlew :idea:compileKotlin` (JDK 17, PASS)
- Inspected generated `main/build/resources/main/gradle/readProjectInfo.gradle.kts` and ran `ReadProjectInfoScriptContentTest` syntax checks.
- Verified on real AGP 9.5.2 project (`habao-android/cusk`) via Canary build: re-collecting `gradle_project_infos.json` populated `signingConfigName` and incremental APK resigning + reinstall succeeded.
