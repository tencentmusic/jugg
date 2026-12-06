# Prevent Swing EDT freeze and deadlock in `JuggManager.applyFileSelection`

## Goal

Ensure confirming file changes in the non-modal `FileChangeManagerDialog` never blocks the Swing EDT or triggers an AB-BA deadlock when another task (such as `JuggRunningTask`, background initialization, or an external standalone runtime) holds the project write lock.

## Scope

- Production fix: `idea/src/main/java/com/sickworm/intellij/jugg/JuggManager.kt` (`applyFileSelection`)
- Regression test: `idea/src/test/java/com/sickworm/intellij/jugg/manager/JuggManagerFullBuildFlowTest.kt`

## Root Cause & Approach

- **Root cause**: `FileChangeManagerDialog` is non-modal (`isModal = false`), and clicking **Confirm** invokes `doOKAction()` synchronously on the Swing EDT (`FileChangeManagerDialog.doOKAction` -> `JuggControlPanelController.applyFileSelection` -> `JuggManager.applyFileSelection`). During the `main` -> `develop/4.0` merge (`c3d0852f1`), `JuggManager.applyFileSelection` replaced its brief `synchronized(fileChangeLock)` guard with blocking `taskRunnerManager.runProjectWriteLocked("Update selected files")`.
- Because `JuggRunningTask` and project initialization hold the project write lock for their entire execution — and `JuggRunningTask` opens confirmation dialogs via `invokeAndWait` on the EDT — calling `applyFileSelection` while a task runs freezes the Swing EDT, breaks the busy-state rejection message in `FileChangeManagerDialog`, and can permanently AB-BA deadlock the IDE.
- **Minimal fix**: Switch `JuggManager.applyFileSelection` to non-blocking `taskRunnerManager.tryRunProjectWriteLocked("Update selected files") { ... } ?: false`. If the project write lock is held locally or by another runtime, `applyFileSelection` returns `false` immediately so `FileChangeManagerDialog` displays `"Wait for the current Jugg task to finish before confirming."` without blocking the EDT. When unlocked, normal selection application and compiler reset behavior is preserved.

## TDD Verification

- **RED** (before production fix):
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.manager.JuggManagerFullBuildFlowTest.applyFileSelection_returnsFalseWithoutBlockingEdtWhileProjectWriteLockIsHeld' --no-daemon
    ```
  - Result: FAILED — `java.lang.AssertionError: applyFileSelection blocked the EDT while the project write lock was held` (`Caused by: java.util.concurrent.TimeoutException`).
- **GREEN** (after production fix):
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:compileKotlin :idea:test --tests 'com.sickworm.intellij.jugg.manager.JuggManagerFullBuildFlowTest' --tests 'com.sickworm.intellij.jugg.ide.ui.JuggControlPanelControllerTest' --tests 'com.sickworm.intellij.jugg.manager.JuggManagerRunConfigurationSyncTest' --no-daemon
    ```
  - Result: PASSED — `BUILD SUCCESSFUL` (16/16 tests passed: `JuggManagerFullBuildFlowTest` 4/4, `JuggControlPanelControllerTest` 7/7, `JuggManagerRunConfigurationSyncTest` 5/5).

## Remaining Work

None.
