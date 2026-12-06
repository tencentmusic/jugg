# Standalone Full-Build Remote & Backup Classpath Sync (`M5-06` / FIX-29)

## Goal

Bring `StandaloneProjectServices.initAfterFullBuild()` to parity with `JuggManager.initIncrementalCompileAfterFullBuild()` so that after a standalone full Gradle build:

1. Remote builds wait for pending remote project-info initialization (`gradleProjectInfoManager.waitForRemoteInitUpdate()`), fetch the remote classpath (`compilerHelper.fetchClasspath(...)`), and copy synced generated sources back locally (`CopyGeneratedSourceHelper.copy(...)`).
2. Local builds with `JuggSettings.finalIsEnableBackupClasspath` enabled fetch and persist the backed-up classpath instead of silently ignoring `isEnableBackupClasspath`.
3. Failed or cancelled remote project-info waits and remote classpath fetches abort initialization cleanly without wiping `compileRootDir` or committing a broken local-only incremental baseline.

## Scope

- Production fix: `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectServices.kt`
- Regression tests: `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`
- No public API, protocol, or documentation architecture changes.

## Root Cause & Approach

### Root Cause

`StandaloneProjectServices.initAfterFullBuild()` unconditionally deleted `compileRootDir`, called `compileContextManager.updateCompileContextAfterLocalFetch(...)`, and committed local `projectInfo.modules` directly into `deployHistoryManager.reInitAfterFullCompiled(...)`. Unlike `JuggManager.initIncrementalCompileAfterFullBuild()`, it omitted:

- `gradleProjectInfoManager.waitForRemoteInitUpdate()` for remote builds;
- `compilerHelper.fetchClasspath(isRemoteCompile, projectInfo, null, scope)` when `isRemoteCompile || JuggSettings.finalIsEnableBackupClasspath`;
- `copyGeneratedSourceHelper.copy(projectInfo.modules)` for remote builds.

Because `JuggCompilerHelper.gradleCompile()` fetches only APKs for remote builds, follow-up standalone incremental compiles after a remote `gradle-build` ran against missing local classpaths and missing remote generated sources, and enabling `JuggSettings.isEnableBackupClasspath` in standalone was silently a no-op.

### Approach

Mirror `JuggManager.initIncrementalCompileAfterFullBuild()` inside `StandaloneProjectServices`:

1. Add a `CopyGeneratedSourceHelper(taskRunnerManager, logger)` instance on `StandaloneProjectServices`.
2. In `initAfterFullBuild()`, branch on `options.isRemoteCompile`: run `updateCompileContextAfterLocalFetch(options.buildTarget)` for local builds, or `waitForRemoteInitUpdate()` for remote builds (returning early if cancelled/closed).
3. When `isRemoteCompile || JuggSettings.finalIsEnableBackupClasspath`, invoke `compilerHelper.fetchClasspath(isRemoteCompile, projectInfo, null, scope)` (containment for thrown exceptions matches IDEA's `runTaskSafe` boundary):
   - If `backupProjectInfo == null` on a remote build, log a warning and return early without deleting `compileRootDir` or committing a broken local-only baseline.
   - If `backupProjectInfo == null` on a local build, log a warning and fall back to the local classpath.
   - Otherwise, replace `projectInfo` with `backupProjectInfo`.
4. Delete `pathManager.compileRootDir` only after the remote wait and classpath fetch succeed, commit `reInitAfterFullCompiled(...)` with the effective `projectInfo.modules`, copy remote generated sources via `copyGeneratedSourceHelper.copy(projectInfo.modules)` when `isRemoteCompile`, and run `initCompile(...)`.

## TDD Verification

### Phase A — RED (Before Production Fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.initAfterFullBuild*' --no-daemon
```

Result: 3 tests completed, 3 failed:

1. `initAfterFullBuild backs up local classpath when isEnableBackupClasspath is enabled` — `AssertionError: Expected local classpath backup file at .../build/jugg/classpath/root/backup-classpath-project/app/build/intermediates/javac/debug/classes/com/example/App.class`
2. `initAfterFullBuild waits for remote init fetches classpath and copies generated sources locally` — `AssertionError: Expected remote client to fetch classpath expected:<1> but was:<0>`
3. `initAfterFullBuild does not commit local baseline when remote init wait or classpath fetch fails` — `WantedButNotInvoked: gradleProjectInfoLocalFetchManager.waitForRemoteInitUpdate()`

### Phase B — GREEN (After Production Fix)

Commands:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' \
  :cmd_line:compileKotlin :idea:compileKotlin --no-daemon

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :cmd_line:test \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.SettingsCompileFlowTest' --no-daemon
```

Result:

- `StandaloneRuntimeTest`: 21 passed, 0 failed, 0 skipped
- `StandaloneRunReportingTest`: 9 passed, 0 failed, 0 skipped
- `SettingsCompileFlowTest`: 1 passed, 0 failed, 0 skipped (verified real rsync classpath backup under `android_demo_project/build/jugg/classpath/root/` followed by real incremental compile)
- `:cmd_line:compileKotlin` and `:idea:compileKotlin`: passed

## Remaining Work

None.
