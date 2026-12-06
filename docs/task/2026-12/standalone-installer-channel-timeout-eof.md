# Standalone Installer Channel Write Timeout and Mid-Payload EOF Recovery

## Goal

Fix two P1 socket-state corruption and recovery bugs (`M4-03`, Sub-claims 1 & 2) in `deploy_compat/standalone_deployer`'s `AdbInstallerChannel` and `AdbInstaller`:

1. Close and evict the cached daemon socket when a write times out (`TimeoutException`), preventing `DeployRetryHandler`'s immediate retry from reusing a half-written socket and corrupting protocol framing.
2. Fail fast with `EOFException` when `AdbInstallerChannel.read()` encounters EOF before filling the requested buffer, preventing mid-payload truncation from throwing uncaught `IllegalStateException` inside `unwrap()` and bypassing channel close, reset, and one-shot retry.

## Scope

- `deploy_compat/standalone_deployer/src/main/java/com/android/tools/deployer/AdbInstallerChannel.java`
- `deploy_compat/standalone_deployer/src/main/java/com/android/tools/deployer/AdbInstaller.java`
- `deploy_compat/standalone_deployer/src/test/java/com/android/tools/deployer/AdbInstallerChannelTest.kt`
- `docs/task/2026-12/standalone-installer-channel-timeout-eof.md`

Out of scope: Sub-claim 3 (teardown channel map cleanup) was pruned as P2 during review.

## Root Cause & Approach

1. **Write timeout kept a half-written daemon socket cached:**
   - `AdbInstallerChannel.writeRequest()` only caught `IOException` and did not close the socket when `write()` threw `TimeoutException` after a partial frame write.
   - `AdbInstaller.sendInstallerRequest()` caught `TimeoutException` and threw `IOException("Device '<name>' timed out")` without calling `AdbInstallerChannelManager.reset(...)`. Because `DeployRetryHandler` retries on `"IOException occurred"`, the retry reused the still-open half-written daemon socket and corrupted protocol framing.
   - **Fix:** Catch `TimeoutException` in `AdbInstallerChannel.writeRequest()`, close the channel, and rethrow; in `AdbInstaller.sendInstallerRequest()`, reset the cached channel via `AdbInstallerChannelManager.reset(this.adb, this.logger)` (suppressing any reset `IOException` onto the timeout `IOException`) before throwing.
2. **Mid-payload EOF caused uncaught `IllegalStateException` in `unwrap()`:**
   - `AdbInstallerChannel.read()` broke out of its read loop on `read == -1` while `buffer.remaining() > 0`, returning a truncated zero-padded `ByteBuffer`.
   - When EOF occurred during `bufferPayload`, `unwrap()` caught `InvalidProtocolBufferException` and threw uncaught `IllegalStateException`, skipping `this.close()` and bypassing `AdbInstaller`'s `response == null` reset/prepare/retry path. When EOF occurred during `bufferSize`, `responseSize` resolved to `0` and returned an empty `InstallerResponse`.
   - **Fix:** In `AdbInstallerChannel.read()`, when `read == -1` while `buffer.remaining() != 0`, close the channel and throw `EOFException`. Because `EOFException` is an `IOException`, `readResponse()` catches it, closes the channel, and returns `null`, allowing `AdbInstaller` to reset, re-prepare, and retry cleanly.

## TDD Verification

### Red (before production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :deploy_compat:standalone_deployer:test \
  --tests 'com.android.tools.deployer.AdbInstallerChannelTest' --no-daemon
```

Result: 7 tests completed, 6 failed (`readResponse succeeds on chunked payload when stream ends right after final byte` passed):
- `writeRequest closes channel when socket write times out`: `AssertionError` (`channel.isClosed` was `false`)
- `writeRequest closes channel when write deadline has already expired`: `AssertionError` (`channel.isClosed` was `false`)
- `sendInstallerRequest resets cached daemon channel on write timeout so next call opens fresh socket`: `AssertionError` (`timedOutSocket.isOpen` remained `true`)
- `readResponse closes channel and returns null on mid-payload EOF instead of throwing IllegalStateException`: uncaught `IllegalStateException` caused by `InvalidProtocolBufferException`
- `readResponse closes channel and returns null on mid-size-header EOF`: `AssertionError` (returned non-null empty `InstallerResponse`)
- `sendInstallerRequest resets channel and retries cleanly after mid-payload EOF`: uncaught `IllegalStateException` caused by `InvalidProtocolBufferException`

### Green (after production fix)

Command:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :deploy_compat:standalone_deployer:test \
  --tests 'com.android.tools.deployer.AdbInstallerChannelTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' \
  :cmd_line:compileKotlin --no-daemon
```

Result: `BUILD SUCCESSFUL` — `AdbInstallerChannelTest` 7/7 passed, `StandaloneDeployerArchitectureTest` 5/5 passed (Java 11 bytecode compatibility and source manifest checks), `:cmd_line:compileKotlin` succeeded.

Additional regression check across all non-device unit tests in `:deploy_compat:standalone_deployer`:
```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :deploy_compat:standalone_deployer:test \
  --tests 'com.android.tools.deployer.AdbInstallerChannelTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerArchitectureTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneApplyChangesExecutorTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResourceTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.StandaloneDeviceOperationsTest' \
  --tests 'com.sickworm.intellij.jugg.deploy.run.DeployApiTypesTest' \
  :cmd_line:compileKotlin --no-daemon
```
Result: `BUILD SUCCESSFUL` — 23/23 tests passed across all 6 test classes.

## Remaining Work

None.
