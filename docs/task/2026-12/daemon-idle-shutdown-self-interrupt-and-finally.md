# Fix standalone daemon idle-shutdown self-interruption and close cleanup

## Goal

Fix two coupled lifecycle bugs in standalone daemon shutdown (`M5-01` / `FIX-27`):
1. `DaemonIdleTimer.close()` called `scheduler.shutdownNow()` on the timer thread itself when triggered by `onIdle()` (`JuggDaemon::close`), self-interrupting subsequent shutdown cleanup (`McpLocalServer.stop()`, `StandaloneProjectRegistry.close()`, and `NoLockRotatingFileHandler.close()`).
2. `JuggDaemon.close()` lacked `try/finally` around `processLease?.close()` and `stoppedLatch.countDown()`, allowing any cleanup exception (including the `InterruptedException` thrown by `NoLockRotatingFileHandler.awaitQueueDrain()` during normal idle shutdown) to skip lease release and leave `JuggDaemon.awaitTermination()` blocked permanently as a zombie process.

## Scope

- Production:
  - `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/DaemonIdleTimer.kt`
  - `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemon.kt`
- Tests:
  - `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/DaemonIdleTimerTest.kt`
  - `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeTest.kt`

## Root Cause & Approach

1. **`DaemonIdleTimer.kt`**:
   - Root cause: `DaemonIdleTimer.checkIdle()` invokes `onIdle()` (`JuggDaemon::close`) on the `"jugg-standalone-idle"` worker thread. `JuggDaemon.close()` immediately calls `idleTimer.close()`, which executed `scheduler.shutdownNow()`, interrupting the currently running worker thread itself. `sun.net.httpserver.ServerImpl.stop(0)` then encountered `InterruptedException` in `dispatcherThread.join()` and re-asserted the interrupt flag, carrying it into `registry.close()` where `NoLockRotatingFileHandler.awaitQueueDrain()` (`queue.put(...)`) threw `InterruptedException`.
   - Fix: Synchronize `start()`/`close()` lifecycle transitions, store the `ScheduledFuture<*>`, cancel it with `mayInterruptIfRunning = false`, and call `scheduler.shutdown()` instead of `scheduler.shutdownNow()`. This stops future ticks and terminates idle workers promptly without interrupting an actively executing `onIdle()` callback on the timer thread.

2. **`JuggDaemon.kt`**:
   - Root cause: `JuggDaemon.close()` transitioned `stopped` from `false` to `true` via CAS and then called `idleTimer.close()`, `McpLocalServer.stop()`, `registry.close()`, `processLease?.close()`, and `stoppedLatch.countDown()` sequentially with no exception isolation or `finally`. Any exception in `registry.close()` aborted before releasing `processLease` and counting down `stoppedLatch`; on idle shutdown `ScheduledFutureTask` silently swallowed the exception and subsequent shutdown-hook `close()` calls returned early because `stopped` was already `true`.
   - Fix: Mark `processLease` `@Volatile` for cross-thread publication, run `idleTimer.close()`, `McpLocalServer.stop()`, `registry.close()`, and `processLease?.close()` inside independent `runCatching` blocks, guarantee `processLease?.close()` and `stoppedLatch.countDown()` in nested `finally` blocks, and rethrow any first collected `Throwable` with remaining failures attached via `addSuppressed`.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --no-daemon \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.DaemonIdleTimerTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.daemon idle timeout*' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.daemon close releases*' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest.daemon idle shutdown releases*'
```

Result: **4 failed / 8 run**:
- `DaemonIdleTimerTest > closing timer from idle callback does not self-interrupt callback thread`: `AssertionError: timer.close() on the idle callback thread must not self-interrupt`
- `StandaloneRuntimeTest > daemon idle timeout stops server releases lease and does not self-interrupt registry close`: `AssertionError: daemon.awaitTermination() should return after idle shutdown` (self-interrupt caused `NoLockRotatingFileHandler.close()` to throw `InterruptedException` even on normal idle exit, skipping `stoppedLatch.countDown()`)
- `StandaloneRuntimeTest > daemon close releases lease and unblocks awaitTermination when registry close throws`: `AssertionError: processLease must still be released when registry.close() throws`
- `StandaloneRuntimeTest > daemon idle shutdown releases lease and unblocks awaitTermination when registry close throws`: `AssertionError: daemon.awaitTermination() must not hang when idle shutdown hits a registry.close() failure`

### Green (after production fix)

Commands:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:test --no-daemon \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.DaemonIdleTimerTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRunReportingTest' \
  --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest'

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew :cmd_line:compileKotlin :idea:compileKotlin --no-daemon
```

Result: **BUILD SUCCESSFUL** — 38/38 tests passed (`DaemonIdleTimerTest`: 5/5, `StandaloneRuntimeTest`: 21/21, `StandaloneRunReportingTest`: 9/9, `CmdLineDistributionArchitectureTest`: 3/3) and both `:cmd_line:compileKotlin` and `:idea:compileKotlin` succeeded.

## Remaining Work

None. Changes are strictly scoped to `DaemonIdleTimer` and `JuggDaemon.close()`; startup logger and partial `start()` cleanup remain tracked separately under `M5-02`.
