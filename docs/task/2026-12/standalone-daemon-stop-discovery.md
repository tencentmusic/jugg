# Standalone Daemon Discovery & Stop Across Windows, Zero-Project Daemons, and Custom Roots

## Goal

Fix standalone daemon discovery and termination across all four stoppers (`StandaloneBootstrap`, `JuggProcessLease`, `StandaloneRuntimeInstaller`, and `JuggCliAutoUpdater`) so that:

1. Stopping standalone daemons works on Windows despite OpenJDK `ProcessHandle.Info.arguments()` always returning `Optional.empty()` (JDK-8176725).
2. `jugg stop` (`StandaloneBootstrap --stop-all`) stops zero-project standalone daemons (e.g. started by `jugg settings` / `jugg version`) while continuing to spare `--verify` and `--stop-all` control invocations.
3. Custom-root daemons configured via `~/.juggdir` (without an explicit `-Djugg.root.dir=` argument) are discovered and stopped consistently across all platforms.
4. Probing process leases never drops the current process's own POSIX `fcntl` file locks or recreates deleted `.lock` files.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/JuggProcessLease.kt`
- `cmd_line/standalone_bootstrap/src/main/java/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java`
- `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeInstaller.kt`
- `main/src/main/java/com/sickworm/intellij/jugg/ai/skills/JuggCliAutoUpdater.kt`
- Regression tests:
  - `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/JuggProcessLeaseTest.kt`
  - `cmd_line/standalone_bootstrap/src/test/java/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrapTest.java`
  - `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneRuntimeInstallerTest.kt`
  - `main/src/test/java/com/sickworm/intellij/jugg/ai/skills/JuggCliAutoUpdaterIdleStandaloneTest.kt`

## Root Cause & Approach

### Root Cause

1. **Broken Windows discovery (`M5-03`, `M1-02`, `M8-06`, `SEAM-10`)**: All four standalone daemon scanners relied exclusively on `ProcessHandle.Info.arguments()`, which always returns `Optional.empty()` on Windows in OpenJDK 11–21 (JDK-8176725). Even though `JuggDaemon` already acquires `JuggProcessLease.acquire("standalone")` storing `type`, `pid`, and canonical `rootDir` in `~/.jugg-instances/*.lock`, none of the four stoppers consulted those leases.
2. **Zero-project daemons ignored (`M5-04`, `M8-12`, `SEAM-03`)**: `StandaloneBootstrap.isStandaloneDaemon` required `hasProjectDir(arguments)`, causing `jugg stop` to ignore zero-project daemons launched via `launch_standalone("")` even after they lazily registered projects.
3. **Custom-root `~/.juggdir` mismatch (`M1-02`, `M8-06`, `M8-12`)**: Argv fallbacks defaulted to `JuggGlobalPathManager.preferredRootDir` (`~/.jugg`) instead of `JuggGlobalPathManager.configuredRootDir`, missing custom-root daemons started without `-Djugg.root.dir=`, and `StandaloneRuntimeInstaller` / `JuggCliAutoUpdater` / `JuggProcessLease` did not exclude `--verify` / `--stop-all` control invocations or normalize path case consistently on macOS/Windows.

### Approach

- **Primary cross-platform lease discovery**: Discover live `"standalone"` daemon PIDs from `~/.jugg-instances/*.lock` matching the canonical target root (case-insensitive on macOS/Windows), deduplicated by PID and excluding self.
  - In `JuggProcessLease`, track active in-process leases in memory so `liveProcesses()` never opens/closes a probe FD on the current process's own lock files (preserving POSIX `fcntl` kernel locks) and open external `.lock` files via `FileChannel.open(..., READ, WRITE)` without `CREATE`.
  - In `StandaloneBootstrap.java` (Java 11 compatible, zero new dependencies), read live `"standalone"` leases from `JuggGlobalPathManager.INSTANCE.getProcessLeaseDir()` using the same non-creating `FileChannel` probe.
  - In `StandaloneRuntimeInstaller.stopRunningDaemons()`, delegate directly to `JuggProcessLease.stopStandaloneProcesses(juggRootDir)`.
  - In `JuggCliAutoUpdater.findStandaloneDaemons()`, union `JuggProcessLease.liveProcesses("standalone", targetRoot)` with the process scan (preserving existing host-pinned `JuggProcessLease` binary API for IDEA hot updates).
- **Fallback argv + `commandLine()` scan**: Keep process-table discovery unioned with leases for pre-lease daemons: extract `info.arguments()` when non-empty, else quote-tokenize `info.commandLine()`; match `StandaloneBootstrap` main class without requiring `--project-dir`; exclude `--stop-all` and `--verify`; resolve missing `-Djugg.root.dir=` via `JuggGlobalPathManager.configuredRootDir`; compare canonical paths with macOS/Windows case folding.

## TDD Verification

### Red (Before Production Changes)

Commands:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew --no-daemon --continue \
  :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest' \
             --tests 'com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdaterIdleStandaloneTest' \
  :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest'

JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew --no-daemon \
  :cmd_line:standalone_bootstrap:test --tests 'com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrapTest'
```

Observed failures (7/7 new regression tests failed):
- `StandaloneBootstrapTest.stopAllStopsZeroProjectStandaloneDaemons`: `AssertionError: expected:<[4366]> but was:<[]>`
- `StandaloneBootstrapTest.stopAllStopsLeaseBackedDaemonsWithoutBootstrapArguments`: `AssertionError: Expected stopped PID in output, got: No Jugg standalone Runtime is running.`
- `JuggProcessLeaseTest.stopStandaloneProcessesStopsLeaseBackedDaemonWithoutBootstrapArguments`: `AssertionError: Lease-backed standalone daemon should be stopped`
- `JuggProcessLeaseTest.stopStandaloneProcessesMatchesConfiguredCustomRootAndSparesControlInvocations`: `AssertionError: Custom-root standalone daemon without -Djugg.root.dir should be stopped`
- `StandaloneRuntimeInstallerTest.install stops lease-backed daemon without bootstrap arguments and spares control invocations`: `AssertionError: Lease-backed daemon should be stopped on install`
- `JuggCliAutoUpdaterIdleStandaloneTest.isStandaloneDaemon_matchesWindowsCommandLineAndConfiguredRootAndExcludesControl`: `AssertionError` at line 154 (empty `arguments()` with Windows `commandLine()` returned `false`)
- `JuggCliAutoUpdaterIdleStandaloneTest.findStandaloneDaemons_discoversLeaseBackedDaemonWithoutBootstrapArguments`: `AssertionError: expected:<[3280]> but was:<[]>`

### Green (After Production Changes)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew --no-daemon \
  :cmd_line:standalone_bootstrap:test --tests 'com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrapTest' \
  :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest' \
             --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest' \
             --tests 'com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdaterIdleStandaloneTest' \
  :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' \
                 --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin :cmd_line:standalone_bootstrap:compileJava
```

Result: **BUILD SUCCESSFUL** — 31/31 tests passed (`StandaloneBootstrapTest` 7/7, `JuggProcessLeaseTest` 3/3, `JuggDirectoryMigrationTest` 4/4, `JuggCliAutoUpdaterIdleStandaloneTest` 7/7, `StandaloneRuntimeInstallerTest` 7/7, `CmdLineDistributionArchitectureTest` 3/3 including Java 11 bytecode verification on `standalone-bootstrap.jar`), and all 4 module compile tasks succeeded.

## Remaining Work

None. All four standalone daemon discovery/stop paths and their targeted regression suites are aligned and verified.

## Pre-merge review follow-up

### Caught Defects

Pre-merge review identified two concurrency/cleanup defects in `main/src/main/java/com/sickworm/intellij/jugg/project/runtime/JuggProcessLease.kt`:

1. **POSIX `fcntl` probe race window during `acquire()`**: `acquire()` previously opened `RandomAccessFile`, acquired the byte-0 `FileLock`, and wrote metadata *before* inserting the canonical file path into `activeLeases`. A concurrent thread calling `liveProcesses()` in that window bypassed `activeLeases`, opened and closed a second FD on the same inode, and silently released the newly acquired POSIX kernel lock.
2. **Non-idempotent and exception-unsafe `close()`**: `close()` previously computed `file.canonicalFile` outside any `try/finally` block (risking skipped lock/FD/file/`activeLeases` cleanup on `IOException`) and unconditionally called `lock.release()` without `AtomicBoolean` idempotency or `lock.isValid`, throwing `ClosedChannelException` on a second `close()`.

### Minimal Fix

Aligned `JuggProcessLease.kt` lifecycle mechanics with `#94` while preserving all `#98` discovery/robustness improvements (`catch (_: IOException)`, `pathKey()`, `MAX_LEASE_METADATA_BYTES`, and lease-first daemon stop discovery):

- Canonicalize the lease file path once up front (`File(dir.canonicalFile, "$pid-${UUID.randomUUID()}.lock")`) and pre-register `activeLeases[file]` **before** opening `RandomAccessFile(file, "rw")`, cleaning up `lock` -> `handle` -> `file.delete()` -> `activeLeases.remove(file)` via nested `try/finally` with suppressed errors if acquisition fails.
- Store the canonical `file` in `JuggProcessLease` and guard `close()` with `AtomicBoolean`, `lock.isValid`, and nested `try/finally` (`lock.release()` -> `handle.close()` -> `file.delete()` -> `activeLeases.remove(file)`).
- Guard `file.canonicalFile` lookup in `liveProcesses()` with `runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }`.

### Red -> Green Verification

- **Red (before fix)**:
  `JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew --no-daemon :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest'`
  - `closeIsIdempotentAndRemovesLease` failed with `java.nio.channels.ClosedChannelException` at `JuggProcessLease.close(JuggProcessLease.kt:26)`.
  - `liveProcessesDoesNotReleaseKernelLockDuringConcurrentAcquire` failed with `AssertionError: Kernel lease lock was released during concurrent acquire/probe: unlocked=2/40`.
- **Green (after fix)**:
  ```bash
  JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home ./gradlew --no-daemon \
    :cmd_line:standalone_bootstrap:test --tests 'com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrapTest' \
    :main:test --tests 'com.sickworm.intellij.jugg.project.runtime.JuggProcessLeaseTest' \
               --tests 'com.sickworm.intellij.jugg.project.runtime.JuggDirectoryMigrationTest' \
               --tests 'com.sickworm.intellij.jugg.ai.skills.JuggCliAutoUpdaterIdleStandaloneTest' \
    :cmd_line:test --tests 'com.sickworm.intellij.jugg.cmdline.standalone.StandaloneRuntimeInstallerTest' \
                   --tests 'com.sickworm.intellij.jugg.cmdline.CmdLineDistributionArchitectureTest' \
    :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin :cmd_line:standalone_bootstrap:compileJava
  ```
  Result: **BUILD SUCCESSFUL** — 33/33 tests passed (`StandaloneBootstrapTest` 7/7, `JuggProcessLeaseTest` 5/5, `JuggDirectoryMigrationTest` 4/4, `JuggCliAutoUpdaterIdleStandaloneTest` 7/7, `StandaloneRuntimeInstallerTest` 7/7, `CmdLineDistributionArchitectureTest` 3/3) and all 4 module compile tasks succeeded; `JuggProcessLeaseTest` also passed a clean `--rerun-tasks` rerun (5/5).
