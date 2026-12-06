# Fix `CliRunConfiguration` Custom APK Scripts and `remoteSyncExcludePatterns` Contract Drift

## Goal

Restore full contract parity between IDEA (`JuggRunConfigurationOptions`) and Standalone (`CliRunConfiguration` / `StandaloneConfigurationRunner`) for:

1. Custom APK signing and installation script configuration (`enableCustomApkInstallScript`, `customApkInstallScript`, `enableCustomApkSignScript`, `customApkSignScript`), including backward-compatible deserialization of older schema v1 JSON profiles and forwarding into `DeployOptions` during Standalone deploys.
2. `remoteSyncExcludePatterns` parsing, normalization, and validation in `CliRunConfiguration.toCompileOptions()`, using the shared `parseRemoteSyncExcludePatterns()` parser identically to IDEA.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfiguration.kt`
- `idea/src/main/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationManager.kt`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneConfigurationRunner.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CliRunConfigurationTest.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/project/runtime/IdeaCliRunConfigurationFlowTest.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRunReportingTest.kt`

## Root Cause & Approach

### Root Cause

1. **Dropped custom APK script fields**: `CliRunConfiguration` omitted `enableCustomApkInstallScript`, `customApkInstallScript`, `enableCustomApkSignScript`, and `customApkSignScript`, `IdeaCliRunConfigurationManager` dropped them in both `withRemoteOptions` and `applyTo`, and `StandaloneConfigurationRunner.deploy()` did not forward `customApkInstallScript` or `customApkSignScript` into `DeployOptions`. As a result, Standalone silently fell back to default keystore signing and `pm install` instead of executing custom signing scripts or failing closed via `IDeployHost.runCustomApkInstall`.
2. **Divergent exclude-pattern parsing**: `CliRunConfiguration.toCompileOptions()` split `remoteSyncExcludePatterns` only on `';'` regardless of `isRemoteSyncExcludePatternsCustomized`, breaking IDEA's newline/comma-separated patterns and `#` comments and bypassing quote, Windows-absolute-path, and `..` parent-traversal sanitization in `parseRemoteSyncExcludePatterns()`.
3. **Backward-compatible JSON deserialization**: Because `CliRunConfiguration` had no no-arg constructor, Gson instantiated it via `Unsafe`, which would leave newly added non-null `String` fields as `null` when loading older schema v1 JSON files lacking those keys.

### Minimal Fix

1. Add `enableCustomApkInstallScript`, `customApkInstallScript`, `enableCustomApkSignScript`, and `customApkSignScript` with safe defaults to `CliRunConfiguration`, wire them in `CliRunConfigurationGenerator.fromCompileOptions()` and `CliRunConfiguration.toCompileOptions()`, and register a Gson `InstanceCreator<CliRunConfiguration>` in `CliRunConfigurationSerializer` so older schema v1 JSON without those keys initializes optional fields to Kotlin defaults while preserving schema version validation (`schemaVersion = 0`).
2. Update `CliRunConfiguration.toCompileOptions()` to mirror `JuggRunConfigurationOptions.toCompileOptions()`: call `parseRemoteSyncExcludePatterns(remoteSyncExcludePatterns)` when `isRemoteSyncExcludePatternsCustomized` is true, and return `emptyList()` otherwise.
3. Copy all four custom APK script fields in `IdeaCliRunConfigurationManager.withRemoteOptions()` and `CliRunConfiguration.applyTo()`.
4. Pass `options: JuggGradleCompileOptions` into `StandaloneConfigurationRunner.deploy()` and forward enabled `customApkInstallScript` and `customApkSignScript` into `DeployOptions(...)` identically to `JuggRunningTask`.

## TDD Verification

### Phase A — RED (before production edits)

- `./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' --no-daemon`
  - Failed: `customized remote sync exclude patterns parse newlines commas comments and normalize separators` (`AssertionError`), `customized remote sync exclude patterns reject unsafe entries and ignore them when uncustomized` (`AssertionError`), `custom apk install and sign scripts round trip through json and compile options` (`AssertionError`).
- `./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' --no-daemon`
  - Failed: `idea import and edit sync custom apk scripts and multiline exclude patterns to shared profile` (`AssertionError`), `created configuration applies custom apk script defaults to idea options` (`AssertionError`).
- `./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' --no-daemon`
  - Failed: `standalone forwards enabled custom apk sign and install scripts to deploy options` (`ComparisonFailure`), `standalone rejects invalid customized remote sync exclude patterns before compile` (`AssertionError`).

### Phase B — GREEN (after production edits)

- `./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationTest' --tests 'com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptionsTest' --no-daemon` -> Passed (`CliRunConfigurationTest`: 21/21, `JuggGradleCompileOptionsTest`: 25 passed, 1 skipped on macOS, 0 failed).
- `./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.project.runtime.IdeaCliRunConfigurationFlowTest' --no-daemon` -> Passed (34/34).
- `./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' --no-daemon` -> Passed (12/12).
- `./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon` -> `BUILD SUCCESSFUL`.

## Remaining Work

None. All scoped contract drift items and regression tests are complete and verified.
