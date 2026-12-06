# Standalone Full Gradle Build With Missing Project Model

## Goal

Prevent standalone full Gradle builds, local project-info refreshes, and custom-config refreshes from crashing with `IllegalStateException("Project model is unavailable")` before Gradle runs when `build/jugg/config/current_run_configuration.json` exists without `build/jugg/database/project_infos.db/gradle_project_infos.json` (for example after an IDEA-to-Standalone handoff before the first Jugg build, or after a deleted/schema-invalidated Gradle snapshot).

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/compiler/context/CompileContextManager.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/compiler/JuggCompilerHelper.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/project/dependency/GradleProjectInfoLocalFetchManager.kt`
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/project/info/ProjectModelSourceTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/project/info/ProjectModelFlowTest.kt`
  - `idea/src/test/java/com/sickworm/intellij/jugg/compiler/JuggCompileHelperTest.kt`
  - `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

### Root Cause

When `current_run_configuration.json` is already present, `StandaloneProjectInitializer.initialize()` returns early without regenerating `gradle_project_infos.json`. Four pre-Gradle call sites then called strict project-model getters on `CompileContextManager`, backed by `GradleProjectModelSource`, which returns `projectInfo = null` whenever `gradle_project_infos.json` is absent:

1. `JuggCompilerHelper.gradleCompile()` (`JuggCompilerHelper.kt:267`) called `compileContextManager.ensureInitProjectInfo()` before invoking Gradle.
2. `JuggCompilerHelper.withLibraryTestApkHistory()` (`JuggCompilerHelper.kt:335`) called `compileContextManager.getProjectInfo()` directly for `BuildTarget.ANDROID_TEST`.
3. `GradleProjectInfoLocalFetchManager.runUpdateIfNeeded()` (`:117`) and `update()` (`:225`) called `compileContextManager.ensureInitProjectInfo()` before running Gradle to regenerate `gradle_project_infos.json`.
4. `CompileContextManager.updateCustomClasspath()` (`CompileContextManager.kt:142-148`) threw `IllegalStateException("Project model is unavailable")` during `ProjectCustomConfigManager.refresh()` when `moduleCustomConfigs` was non-empty and no snapshot existed yet, aborting `ProjectCustomConfigManager.apply()` before `customCompilerManager.updateCustomCompilers()`.

### Minimal Fix

- `CompileContextManager`:
  - Added `ensureInitProjectInfoIfAvailable(): Boolean` and `getProjectInfoOrNull(): JuggProjectInfo?` backed by shared `loadProjectInfoOrNull()`.
  - Preserved strict `IllegalStateException("Project model is unavailable")` semantics in `ensureInitProjectInfo()`, `getProjectInfo()`, and `loadProjectInfo()` for incremental compilation and post-build callers that require a loaded model.
  - Updated `updateCustomClasspath()` to record `this.moduleCustomConfigs` and return without throwing when no project model is available yet; `applyCustomClasspath()` automatically applies the saved configs once a snapshot loads.
- `JuggCompilerHelper`:
  - Switched `gradleCompile()` to `compileContextManager.ensureInitProjectInfoIfAvailable()`.
  - Switched `withLibraryTestApkHistory()` to `compileContextManager.getProjectInfoOrNull() ?: return options`.
- `GradleProjectInfoLocalFetchManager`:
  - Switched `runUpdateIfNeeded()` and `update()` to `compileContextManager.ensureInitProjectInfoIfAvailable()`, retaining invalid-snapshot validation/cleanup without crashing when absent.

## TDD Verification

### Red (Before Production Fix)

- `:main:test`:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelSourceTest.updateCustomClasspath_withoutGradleSnapshot_defersApplicationUntilModelLoads' --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelFlowTest.localFetch_withoutGradleSnapshot_runsGradleFetchWithoutUnavailableModelCrash' --no-daemon
  ```
  - Failed (2/2): `java.lang.IllegalStateException: Project model is unavailable` at `CompileContextManager.updateCustomClasspath(CompileContextManager.kt:148)` and `CompileContextManager.loadProjectInfo(CompileContextManager.kt:168)` via `GradleProjectInfoLocalFetchManager.runUpdateIfNeeded(GradleProjectInfoLocalFetchManager.kt:117)`.
- `:idea:test`:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.compiler.JuggCompileHelperTest.gradleCompile_withoutGradleSnapshot_proceedsToGradleForAppAndAndroidTest' --no-daemon
  ```
  - Failed (1/1): `java.lang.IllegalStateException: Project model is unavailable` at `CompileContextManager.loadProjectInfo(CompileContextManager.kt:168)` via `JuggCompilerHelper.gradleCompile(JuggCompilerHelper.kt:267)`.
- `:cmd_line:test`:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.standalone full build invokes gradle when run configuration exists without gradle project info' --no-daemon
  ```
  - Failed (1/1): `java.lang.AssertionError: Expected APP full build to invoke Gradle instead of crashing with: Project model is unavailable`.

### Green (After Production Fix)

- `:main:test`:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelSourceTest' --tests 'com.sickworm.intellij.jugg.project.info.ProjectModelFlowTest' --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigurationFlowTest' --no-daemon
  ```
  - Passed (8/8: `ProjectModelSourceTest` 3/3, `ProjectModelFlowTest` 2/2, `ProjectCustomConfigurationFlowTest` 3/3).
- `:idea:test`:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.compiler.JuggCompileHelperTest' --tests 'com.sickworm.intellij.jugg.compiler.context.CompileContextManagerBuildPathInfoTest' --tests 'com.sickworm.intellij.jugg.compiler.context.CompileContextManagerAndroidTestFilterTest' --tests 'com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManagerTest' --no-daemon
  ```
  - Passed (69/69: `JuggCompileHelperTest` 53/53, `CompileContextManagerBuildPathInfoTest` 4/4, `CompileContextManagerAndroidTestFilterTest` 6/6, `GradleProjectInfoLocalFetchManagerTest` 6/6).
- `:cmd_line:test` + cross-module compile check:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
  ```
  - Passed (`StandaloneRuntimeTest` 19/19; `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin` succeeded).

## Remaining Work

- None. Code, regression tests, and task plan are complete for `FIX-06` (`M2-01`).
