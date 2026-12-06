# WatchServiceFileChangeMonitor new-subdirectory scan, key reset, and close race fix

## Goal

Fix three P1 defects (`M1-05` / `FIX-11`) in `WatchServiceFileChangeMonitor`:
1. Emit regular files created immediately inside newly created subdirectories on non-native directory-tree watch platforms (macOS/Linux OpenJDK).
2. Ensure transient or unreadable subdirectories never abort `processKey` before `key.reset()`, preventing permanent watch stalls on parent directories.
3. Prevent post-`close()` races between `watchThread` calling `scheduleFlush()` and `scheduler.shutdownNow()`.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/change/WatchServiceFileChangeMonitor.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/project/change/WatchServiceFileChangeMonitorTest.kt`
- `docs/task/2026-12/watch-service-new-subdir-and-reset.md`

## Root Cause & Approach

1. **Missed files in newly created subdirectories**: On macOS/Linux OpenJDK, `ExtendedWatchEventModifier.FILE_TREE` throws `UnsupportedOperationException`, so `WatchServiceFileChangeMonitor` watches directories recursively in `directory-tree` mode. When a new directory and files inside it are created together (e.g., `mkdir -p newpkg/subpkg && write NewClass.kt`), `registerTree(path)` registered the new directories after the file already existed and never emitted regular files found inside the new subtree.
   - **Fix**: Rewrote `registerTree(start, emitExistingFiles = false)` as an iterative breadth-first traversal that registers each directory *before* listing its entries (closing any concurrent creation window) and emits non-ignored regular files via `recordChanged` when `emitExistingFiles = true` (used on `ENTRY_CREATE` in `processKey`, while initial `startListen` keeps `emitExistingFiles = false`).
2. **Permanent `WatchKey` stall on `IOException`**: `registerTree` previously used `SimpleFileVisitor` without overriding `visitFileFailed` or catching `IOException` around `dir.register(...)`, and `processKey` called `key.reset()` outside a `finally` block. A disappearing or unreadable (`chmod 000`) subdirectory threw `IOException` out of `processKey` before `key.reset()`, leaving the parent `WatchKey` permanently signaled and unqueued.
   - **Fix**: Wrapped `key.reset()` (and `watchDirectories.remove(key)` on invalid key) in `processKey`'s `finally` block, and handled per-subdirectory `IOException` / `DirectoryIteratorException` / `ClosedWatchServiceException` inside `registerTree` (skipping non-root directories with debug logging while still propagating `rootPath` startup errors).
3. **`close()` vs `scheduleFlush()` race**: `close()` previously cancelled `flushFuture` unsynchronized and called `scheduler.shutdownNow()` before stopping `watchThread`, allowing in-flight `recordChanged`/`recordDeleted` calls to invoke `scheduler.schedule(...)` on a terminated executor (`RejectedExecutionException`).
   - **Fix**: Guarded `recordChanged`, `recordDeleted`, and `scheduleFlush` with `if (closed.get()) return` under `synchronized(this)`, stopped `watchService` and interrupted `watchThread` first, cancelled `flushFuture` under `synchronized(this)` before `flushChanges()`, and shut down `scheduler` in `finally` after the synchronized barrier.

## TDD Verification

- **Environment note**: Standard OpenJDK 17 (`corretto-17.0.17`) was used for live `WatchService` execution because it exercises `PollingWatchService` (`mode=directory-tree`, matching standard macOS/Linux non-native recursive watch), whereas JBR's `MacOSXWatchService` FSEvents stream does not receive callbacks in the sandboxed shell environment. Cross-module compilation was verified under `jbr-17.0.12`.
- **Phase A — RED (before production fix)**:
  - Command:
    `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/corretto-17.0.17/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitorTest' --no-daemon`
  - Result: 5 tests run, 3 failed (2 pre-existing passed, 3 new regression tests failed):
    - `watch service should report files created inside newly created subdirectories`: `AssertionError: Expected newly created nested file to be reported, got [.../app/src/main, .../app/src/main/newpkg]`
    - `watch service should keep watching parent directory when new subdirectory cannot be read`: `AssertionError: Expected parent directory to remain watched after unreadable subdirectory, warnings=[(Process WatchService event failed, java.nio.file.AccessDeniedException: .../app/src/main/unreadable_dir)]`
    - `watch service should close cleanly while processing active events without rejected execution`: `AssertionError: Expected clean close without warnings or RejectedExecutionException, got [(Process WatchService event failed, java.util.concurrent.RejectedExecutionException: ...)]`
- **Phase B — GREEN (after production fix)**:
  - Targeted package suite:
    `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/corretto-17.0.17/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.*' --no-daemon`
  - Result: **24/24 passed** (`WatchServiceFileChangeMonitorTest`: 5/5, `FileChangeManagerTest`: 6/6, `GitFileChangesDetectorTest`: 13/13).
  - Cross-module compile check:
    `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon`
  - Result: **BUILD SUCCESSFUL**.

## Pre-merge review follow-up

- **Caught defect**: `registerTree` previously caught and silently skipped all `IOException` / `DirectoryIteratorException` errors for non-root directories. When FD/inotify exhaustion (`EMFILE` / `ENOSPC`) occurred on a subdirectory during `startListen()`, the error was swallowed instead of propagating to `FileChangeManager.start()`, breaking `fe1b4931e`'s Git polling fallback and leaking already-registered `WatchService` file descriptors. At runtime (`ENTRY_CREATE`), a watch-limit `IOException` was also silently skipped without reconciling via overflow.
- **Minimal fix**:
  - Narrowed silent per-subdirectory skipping in `WatchServiceFileChangeMonitor.registerTree` to explicit transient/permission exceptions (`NoSuchFileException`, `AccessDeniedException`, `NotDirectoryException`, including when wrapped in `DirectoryIteratorException`).
  - For any other `IOException` (such as `EMFILE` / `ENOSPC`):
    - During initial startup registration (`!emitExistingFiles` or `path == rootPath`): propagate the exception out of `registerTree` and close `WatchServiceFileChangeMonitor` inside `startListen()`'s failure handler so file descriptors and scheduler resources are released immediately and `FileChangeManager.start()` falls back to Git polling.
    - During runtime `ENTRY_CREATE` (`emitExistingFiles == true`): log a warning, trigger `listener?.onOverflow()` for Git reconciliation, and return cleanly from `registerTree` so `processKey`'s `finally { key.reset() }` still keeps the parent watch alive.
- **TDD Verification**:
  - **Phase A — RED (before follow-up fix)**:
    - Command: `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/corretto-17.0.17/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitorTest' --no-daemon`
    - Result: 8 tests run, 3 failed (the 3 new regression tests):
      - `watch service startup should propagate non-transient register IOException and close watcher for git fallback`: `AssertionError: Expected startup to propagate EMFILE IOException instead of swallowing it`
      - `watch service startup should propagate non-transient directory scan and iterator IOException`: `AssertionError: Expected startup to propagate directory scan EMFILE IOException`
      - `watch service should trigger overflow and keep watching parent when new subdirectory hits watch limit`: `AssertionError: Expected runtime watch-limit IOException to trigger overflow reconcile, warnings=[]`
  - **Phase B — GREEN (after follow-up fix)**:
    - Live WatchService + package suite (`corretto-17.0.17`):
      `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/corretto-17.0.17/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.*' --no-daemon` -> **27/27 passed** (`WatchServiceFileChangeMonitorTest`: 8/8, `FileChangeManagerTest`: 6/6, `GitFileChangesDetectorTest`: 13/13).
    - Startup/manager/git tests on JBR (`jbr-17.0.12`):
      `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.project.change.FileChangeManagerTest' --tests 'com.sickworm.intellij.jugg.project.change.GitFileChangesDetectorTest' --tests 'com.sickworm.intellij.jugg.project.change.WatchServiceFileChangeMonitorTest.watch service startup*' --no-daemon` -> **BUILD SUCCESSFUL**.
    - Cross-module compilation (`jbr-17.0.12`):
      `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon` -> **BUILD SUCCESSFUL**.

## Remaining Work

None. All scoped fixes, pre-merge review follow-up, unit tests, and cross-module compilation checks are complete.
