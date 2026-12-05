# Prevent POSIX fcntl Self-Lock Release When Probing Lock Files

## Goal

Prevent Jugg lock probes (`JuggProcessLease.liveProcesses`, `ExecutionLockManager` / `ExecutionFileLockSupport.isHeld`, and `JuggCliAutoUpdater.isProjectLockHeld`) from opening and closing a second file descriptor on lock files held by the current JVM process, which silently releases kernel `fcntl` file locks on macOS and Linux.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/JuggProcessLease.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/ExecutionLockManager.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/skills/JuggCliAutoUpdater.kt`
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/JuggProcessLeaseTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/ProjectExecutionLockTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/skills/JuggCliAutoUpdaterIdleStandaloneTest.kt`

Note on `JuggProcessLease` directory location: `JuggProcessLease.acquire` and `liveProcesses` intentionally keep lease files under `JuggGlobalPathManager.processLeaseDir` (`~/.jugg-instances`) and filter by `root.canonicalPath` in lock metadata, because `JuggGlobalDirectoryMigration` requires the fixed lease directory to remain outside the moved global root tree (`docs/ai/05_utilities.md`).

## Root Cause & Approach

### Root Cause

1. On POSIX systems (macOS/Linux), Java NIO `FileChannel.lock()`/`tryLock()` uses `fcntl(F_SETLK)` record locks. POSIX specifies that closing **any** file descriptor referring to the same inode in the same process immediately releases **all** `fcntl` locks held by that process on that inode.
2. `JuggProcessLease.liveProcesses`, `ExecutionFileLockSupport.isHeld` (used by `FileExecutionLockManager.readProjectLockOwner`), and `JuggCliAutoUpdater.isProjectLockHeld` all probed `.lock` files by opening a second `RandomAccessFile(file, "rw")`, attempting `tryLock()`, catching `OverlappingFileLockException`, and closing the second FD via `.use {}` — silently releasing the current JVM's own kernel `fcntl` lock for other OS processes.
3. Opening probes with `RandomAccessFile(file, "rw")` also recreated deleted or missing `.lock` files (and `ExecutionFileLockSupport.isHeld` called `mkdirs()`), leaving 0-byte lock files behind.
4. `JuggProcessLease.close()` lacked nested `try/finally` and idempotency guards, leaking the underlying handle and `.lock` file if `lock.release()` failed (or throwing `ClosedChannelException` on duplicate close).
5. `RuntimeSharedExecutionFileLock.acquireLease` closed and reopened the `FileChannel` between `tryAcquireFileLock` and `acquireFileLock`, risking releasing another classloader's in-JVM `fcntl` lock on `OverlappingFileLockException`.

### Minimal Fix

- **`JuggProcessLease.kt`**:
  - Track in-process leases in a `ConcurrentHashMap<File, ActiveLease>` keyed by canonical lock file, registered before creating/locking the file in `acquire` and removed in the outermost `finally` of `close()` (and on `acquire` failure).
  - In `liveProcesses(type, root)`, resolve active in-process leases directly from memory without opening a second FD; for external files, open via `FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)` (no `CREATE`) and handle `NoSuchFileException` as not live.
  - Make `JuggProcessLease.close()` idempotent with `AtomicBoolean` and wrap `lock.release()`, `handle.close()`, `file.delete()`, and `activeLeases.remove(file)` in nested `try/finally` preserving suppressed exceptions.
- **`ExecutionLockManager.kt`**:
  - Expose `internal fun isExecutionLockHeld(lockFile: File): Boolean` backed by `ExecutionFileLockSupport.isHeld`.
  - In `ExecutionFileLockSupport.isHeld`, check in-JVM `jvmLocks` and `runtimePermits` first, return `false` when `!canonicalLockFile.isFile`, acquire non-blocking `jvmLock` + `runtimePermit` around the external probe so a concurrent in-JVM lock acquisition cannot overlap with probe FD close, and probe external files via `FileChannel.open(..., READ, WRITE)` catching `NoSuchFileException`.
  - In `RuntimeSharedExecutionFileLock.acquireLease`, keep the same open `FileChannel` when `tryAcquireFileLock` returns `null` instead of closing and reopening it before calling `acquireFileLock`.
- **`JuggCliAutoUpdater.kt`**:
  - Delegate `isProjectLockHeld(projectDir)` directly to `isExecutionLockHeld(File(projectDir, "build/jugg/runtime.lock"))`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --no-daemon \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectExecutionLockTest' \
  --tests 'com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdaterIdleStandaloneTest' \
  --rerun-tasks --continue
```

Result: **24 tests completed, 6 failed** (all 6 new regression tests failed for the expected root causes):
- `JuggProcessLeaseTest.liveProcessesDoesNotReleaseCurrentProcessKernelLock`: `AssertionError: Kernel lease lock was released by in-process probe expected:<[81659]> but was:<[]>`
- `JuggProcessLeaseTest.liveProcessesDoesNotRecreateMissingLockTarget`: `AssertionError: Probing a vanished lease file must not recreate it`
- `JuggProcessLeaseTest.closeIsIdempotentAndRemovesLease`: `ClosedChannelException` at `JuggProcessLease.close(JuggProcessLease.kt:16)`
- `ProjectExecutionLockTest.reading project lock owner does not release current process kernel lock`: `AssertionError: Child process acquired lock while parent still held it`
- `ProjectExecutionLockTest.reading project lock owner clears stale metadata without creating lock file`: `AssertionError: Probing missing lock file must not create runtime.lock`
- `JuggCliAutoUpdaterIdleStandaloneTest.isProjectLockHeld_doesNotReleaseCurrentProcessKernelLock`: `AssertionError: Child process acquired lock after isProjectLockHeld probe`

### Green (after production fix)

Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --no-daemon \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.ProjectExecutionLockTest' \
  --tests 'com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdaterIdleStandaloneTest' \
  --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest'

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --no-daemon \
  --tests 'com.sickworm.intellij.jugg.project.runtime.TaskRunnerManagerTest'

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Result: **BUILD SUCCESSFUL**
- `JuggProcessLeaseTest`: 4/4 passed
- `ProjectExecutionLockTest`: 14/14 passed
- `JuggCliAutoUpdaterIdleStandaloneTest`: 6/6 passed
- `JuggDirectoryMigrationTest`: 4/4 passed
- `TaskRunnerManagerTest`: 21/21 passed
- `:main:compileKotlin`, `:idea:compileKotlin`, `:cmd_line:compileKotlin`: passed

## Remaining Work

None.
