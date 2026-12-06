# Fix `JuggRunningTask` Pre-Lock Cleanup and Queued Task Cancellation

## Goal
Ensure `JuggRunningTask.run()` always completes its terminal lifecycle (`compileUiHandler.onEnd(...)`, `isRunning = false`, `stop(indicator)`, and `controlPanelController?.refresh()`) even when lock acquisition, log listener setup, or runtime owner recovery fails, and ensure queued tasks waiting for the project write lock report `isRunning = true` so `cancelCurrentTask()` can cleanly cancel them.

## Scope
- `idea/src/main/java/com/sickworm/intellij/jugg/ide/logic/JuggRunningTask.kt`
- `idea/src/test/java/com/sickworm/intellij/jugg/ide/logic/JuggRunningTaskTest.kt`

## Root Cause & Approach
1. **Unprotected pre-`runLocked` setup**: `taskRunnerManager.runProjectWriteLocked("Run Jugg")`, `JuggLogger.recreateLogFileIfDeleted(project)`, `JuggLogger.listenProjectLog(project, loggerListener)`, `projectCustomConfigManager.refresh()`, and `recoverAfterRuntimeOwnerChange()` ran outside `runLocked`'s `try/catch/finally`. Any exception in those steps skipped `compileUiHandler.onEnd(...)` (hanging `JuggConfigurationRunner.runFirstConfigurationWithSpec` MCP callers forever on `waitLock.wait()`), left `SimpleProcessHandler` undetached, and bypassed `stop(indicator)` / `onFinishListener`.
2. **Queued cancellation race**: `isRunning = true` and indicator attachment only executed after acquiring `runProjectWriteLocked`. While a task waited for the project write lock, `JuggConfigurationRunner.cancelCurrentTask()` saw `isRunning == false` and launched a second task concurrently instead of canceling the queued task.
3. **Minimal fix**:
   - Mark `isRunning` as `@Volatile` and guard `isRunning` / `onFinishListener` transitions with a private `lifecycleLock`, setting `isRunning = true` and attaching the progress indicator before calling `runProjectWriteLocked("Run Jugg")`.
   - Wrap the full `run(indicator)` lifecycle (including lock acquisition) in an outer `try/catch/finally` that guarantees `compileUiHandler.onEnd(...)` (at most once) and `stop(indicator)` (indicator stop, process detach, `isRunning = false`, Control Panel refresh, and `onFinishListener` invocation).
   - Move `JuggLogger.recreateLogFileIfDeleted`, `JuggLogger.listenProjectLog`, `projectCustomConfigManager.refresh`, and `recoverAfterRuntimeOwnerChange` inside `runLocked`'s `try/catch/finally`, check `processHandler.isCanceled || indicator.isCanceled` immediately upon entering the lock to abort canceled queued tasks cleanly before recovery/compile, guard `dependencyChangeManager.onEndBuilding` and `statusManager.setHasRun` by `hasStartedBuilding`, and safely guard `JuggLogger.stopListenProjectLog`.

## TDD Verification
### Phase A — RED (on unmodified `JuggRunningTask.kt`)
Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.JuggRunningTaskTest' --no-daemon
```
Result: **28 tests completed, 4 failed** (the 4 new regression tests failed for the exact root-cause reasons):
- `recovery exception still calls onEnd detaches process and resets running state`: uncaught `java.lang.IllegalStateException: recovery failed` at `JuggRunningTask.kt:135`
- `project lock acquisition failure still calls onEnd detaches process and resets running state`: uncaught `java.io.FileNotFoundException: .../build/jugg/runtime.lock (Is a directory)` at `JuggRunningTask.kt:124`
- `log listener setup failure still calls onEnd detaches process and resets running state`: uncaught `java.lang.IllegalAccessException: project [...] not registered` at `JuggRunningTask.kt:132`
- `queued task waiting for project lock reports running and aborts cleanly when canceled`: `java.lang.AssertionError: Queued task waiting for project lock must report isRunning=true`

### Phase B — GREEN (after fix)
Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.JuggRunningTaskTest' --no-daemon
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.ide.logic.*' :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```
Results:
- `JuggRunningTaskTest`: **28/28 passed** (0 failed, 0 skipped)
- `com.sickworm.intellij.jugg.ide.logic.*`: **137/137 passed** across all 15 test classes (0 failed, 0 skipped)
- `:idea:compileKotlin` and `:cmd_line:compileKotlin`: **BUILD SUCCESSFUL**

## Remaining Work
None.
