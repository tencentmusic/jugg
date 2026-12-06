# Fix `LoggerPrintStream` thread safety, UTF-8 decoding, and bounded throttling (`M1-04`)

## Goal

Fix three correctness and stability defects in `LoggerPrintStream` (installed globally on `System.out` and `System.err` by the standalone daemon):

1. Unsynchronized overrides of `PrintStream.write`/`flush`/`close` concurrently mutating a shared `StringBuilder`.
2. Corruption of multi-byte UTF-8 sequences written byte-by-byte via `write(int)` or split across `write(byte[], off, len)` chunk boundaries.
3. Unbounded growth of `lastPublishedAt` and `suppressed` maps when distinct ADB tracking failure lines occur over time.

## Scope

- Production: `main/src/main/java/com/sickworm/intellij/jugg/logger/LoggerPrintStream.kt`
- Regression tests: `main/src/test/java/com/sickworm/intellij/jugg/logger/LoggerPrintStreamTest.kt`
- Task plan: `docs/task/2026-12/logger-print-stream-utf8-thread-safety.md`

## Root Cause & Approach

- **Concurrency race**: `java.io.PrintStream` synchronizes `write`, `flush`, `close`, and `print`/`println` on `this`, but `LoggerPrintStream` overrode `write(ByteArray, Int, Int)`, `write(Int)`, `flush()`, and `close()` without `@Synchronized`, exposing the shared `StringBuilder` and `adbFailureActive` flag to concurrent mutation.
  - **Fix**: Mark all four overridden methods `@Synchronized` (locking `this`, matching `PrintStream`'s monitor).
- **UTF-8 corruption**: `write(Int)` cast raw bytes directly to UTF-16 `Char`, `write(ByteArray, Int, Int)` decoded each chunk independently with `String(..., UTF_8)`, and the `PrintStream(OutputStream)` super constructor defaulted to the JVM default charset rather than UTF-8.
  - **Fix**: Pass `StandardCharsets.UTF_8` to `PrintStream(NOOP_OUTPUT_STREAM, false, StandardCharsets.UTF_8)` and buffer raw bytes in a `ByteArrayOutputStream` until `'\n'` (`0x0A`) or `flush()`, then decode the complete buffered bytes as UTF-8 once (stripping trailing `'\r'` on newline and releasing oversized buffers after flush).
- **Unbounded map retention**: `lastPublishedAt` and `suppressed` retained every distinct ADB error message forever.
  - **Fix**: Consolidate both maps into a single insertion-ordered `LinkedHashMap<String, ThrottleState>` guarded by `this`, using `System.nanoTime()` and pruning expired entries and capping size at 256 entries so both timestamp and suppression counts stay strictly bounded.

## TDD Verification

### Red (before production fix)

Command:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.logger.LoggerPrintStreamTest' --no-daemon
```

Result: **4 of 5 tests failed** (baseline recovery test passed):

- `preserves multi-byte UTF-8 characters written byte by byte`: corrupted to Latin-1/halfwidth mojibake (`expected:<[中文日志🔥, 尾部刷新✅]> but was:<[ä¸­..., ￥ﾰﾾ...]>`).
- `preserves multi-byte UTF-8 characters split across byte array writes`: corrupted with replacement characters (`expected:<[中文路径/测试🚀完成]> but was:<[文路径/试🚀完成]>`).
- `handles concurrent writes flushes and println calls without exceptions or corrupted lines`: threw multiple `StringIndexOutOfBoundsException` and `ArrayIndexOutOfBoundsException` exceptions (`start 0, end 18, length 0`, `arraycopy: length -2 is negative`).
- `bounds throttled ADB failure tracking for distinct messages`: old key `#0` remained retained after 1,000 distinct keys (`expected:<[DeviceMonitor error #0, DeviceMonitor error #0]> but was:<[DeviceMonitor error #0]>`).

### Green (after production fix)

Commands:

```bash
JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
  ./gradlew :main:test \
  --tests 'com.sickworm.intellij.jugg.logger.LoggerPrintStreamTest' \
  --tests 'com.sickworm.intellij.jugg.logger.FileLoggerTest' \
  :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
```

Result: **BUILD SUCCESSFUL** — `LoggerPrintStreamTest` (5/5 passed), `FileLoggerTest` (18/18 passed), and cross-module compilation (`:main`, `:idea`, `:cmd_line`) succeeded with zero warnings on modified files.

## Remaining Work

None. All three defects in `M1-04` are resolved and verified with L1 regression tests.
