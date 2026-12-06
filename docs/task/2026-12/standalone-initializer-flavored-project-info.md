# Standalone project initializer flavored project info and wrapper repair

## Goal

Fix standalone first-run initialization (`M5-07` / `FIX-30`, P1) so `StandaloneProjectInitializer.fetchProjectInfo()` works on product-flavored Android projects (and projects with custom build types) and repairs missing, non-executable, or CRLF-corrupted Gradle Wrapper scripts when `gradle/wrapper/gradle-wrapper.properties` exists.

## Scope

- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectInitializer.kt`
- `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectInitializerTest.kt`
- `docs/task/2026-12/standalone-initializer-flavored-project-info.md`

## Root Cause & Approach

### Root Cause
1. `StandaloneProjectInitializer.fetchProjectInfo()` hardcoded `"$wrapper assembleDebug --dry-run --no-daemon"`. On Android projects using `productFlavors` (where `assembleDebug` does not exist, e.g. only `assembleFreeDebug`/`assemblePaidDebug`), Gradle fails task resolution with `Task 'assembleDebug' not found in root project` before `gradle.taskGraph.whenReady` executes, so `readProjectInfo.gradle.kts` never runs and `gradle_project_infos.json` is never written.
2. `fetchProjectInfo()` invoked the wrapper directly without calling `GradleWrapperRepairer`, causing first-run initialization to fail when `gradle/wrapper/gradle-wrapper.properties` is present but `gradlew` / `gradlew.bat` / `gradle-wrapper.jar` are missing, `gradlew` lacks execute permission, or `gradlew` has CRLF line endings on POSIX hosts.

### Minimal Fix
- Replace `"$wrapper assembleDebug --dry-run --no-daemon"` with `"$wrapper help --dry-run --no-daemon --no-configure-on-demand"`.
  - `help` is built into every Gradle project regardless of flavors or build types.
  - `--no-configure-on-demand` ensures all subprojects are evaluated even when `org.gradle.configureondemand=true` is configured.
  - `--dry-run` triggers `gradle.taskGraph.whenReady` with `gradle.startParameter.isDryRun == true`, executing `GradleProjectInfoReaderManager.readAndSave()`, where `guessBuildVariant` selects the default debug variant (e.g. `freeDebug`) and `CliRunConfigurationGenerator.generate(projectInfo)` generates `./gradlew :app:assembleFreeDebug`.
- Invoke `GradleWrapperRepairer(logger).repairIfNeeded(pathManager.projectDir, compileCommand, normalizeGradlewLineEndings = !isWindows)` before running `CmdExecutor`.

## TDD Verification

### Phase A — RED (before production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneProjectInitializerTest' --no-daemon --rerun-tasks
```
Observed failures (`3 tests completed, 3 failed`):
- `initialize fetches flavored project info with help dry-run instead of assembleDebug`: invoked `./gradlew assembleDebug --dry-run --no-daemon ...`, exited `1` with `Task 'assembleDebug' not found in root project.`, failed at `StandaloneProjectInitializerTest.kt:44` (`Unable to read Gradle project information. Check the compile log for details.`).
- `initialize repairs CRLF and non-executable gradlew when wrapper properties exist`: exited `126` (`/bin/bash: ./gradlew: Permission denied`), failed at `StandaloneProjectInitializerTest.kt:92`.
- `initialize fills missing wrapper launch files when wrapper properties exist`: exited `127` (`/bin/bash: ./gradlew: No such file or directory`), failed at `StandaloneProjectInitializerTest.kt:116` (`Expected missing gradlew to be repaired`).

### Phase B — GREEN (after production fix)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneProjectInitializerTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  :cmd_line:compileKotlin :idea:compileKotlin --no-daemon
```
Observed result (`BUILD SUCCESSFUL`):
- `StandaloneProjectInitializerTest`: 3/3 passed (`0` failed, `0` skipped).
- `StandaloneRuntimeTest`: 18/18 passed (`0` failed, `0` skipped).
- `:cmd_line:compileKotlin` and `:idea:compileKotlin`: passed.

## Remaining Work

None.
