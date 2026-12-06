# Task Plan: Fix `ApkFileModifier` JDK 11 `ZipException` when copying unmodified `DEFLATED` APK entries

## Goal

Fix `ApkFileModifier.insertFileUnderJvm14()` so copying unmodified `DEFLATED` APK entries whose local file headers carry a concrete `compressedSize` (no bit-3 data descriptor) succeeds on JDK 11 hosts (Android Studio Chipmunk–Flamingo and Standalone CLI on JDK 11) instead of throwing `java.util.zip.ZipException: invalid entry compressed size`.

## Scope

- `main/src/main/java/com/sickworm/intellij/jugg/apk/ApkFileModifier.kt`
- `main/src/test/java/com/sickworm/intellij/jugg/apk/ApkFileModifierStreamTest.kt`
- `docs/task/2026-12/apk-modifier-jdk11-deflated-csize.md`

## Root Cause & Approach

- **Root Cause**: Commit `dc045bc3e` replaced Apache Ant's `ZipEntry`/`ZipOutputStream` with `java.util.zip.ZipEntry`/`ZipOutputStream`. When copying unmodified entries in `ApkFileModifier.insertFileUnderJvm14()`, `newApkStream.putNextEntry(ZipEntry(entry))` copied the non-negative `size`, `compressedSize`, and `crc` fields read from the input APK's local file header (standard for APKs produced by AGP `zipflinger`, `aapt2`, and `zipalign`, which omit bit-3 data descriptors). On JDK 11 (prior to JDK-8253952 `csizeSet` tracking), `ZipOutputStream.putNextEntry()` leaves `flag = 0` when all three fields are non-negative, and `closeEntry()` asserts `e.csize == def.getBytesWritten()`, throwing `ZipException: invalid entry compressed size` whenever JDK's default-level `Deflater` produces a different compressed byte count.
- **Minimal Fix**: In `ApkFileModifier.insertFileUnderJvm14()`, reset `compressedSize = -1L` on the copied `ZipEntry` whenever `method != ZipEntry.STORED` (matching the existing `replaceFile != null` branch), while preserving `size`, `compressedSize`, and `crc` intact for `STORED` entries.
- **Test Alignment**: Add an L1 regression test in `ApkFileModifierStreamTest` that builds a ZIP with an unmodified `DEFLATED` entry without a bit-3 data descriptor (compressed at `Deflater.NO_COMPRESSION` so its `csize` differs from default level 6) alongside an unmodified `STORED` entry and a file-backed replacement. Also update the existing `file replacement inherits compression methods in a mixed update` assertion in `ApkFileModifierStreamTest` so it checks `ZipEntry.STORED` on JVM >= 14 and `ZipEntry.DEFLATED` on JVM < 14, matching `ApkFileModifier.kt`'s `storeNewEntries = jvmVersion[0] >= 14` contract.

## TDD Verification

- **RED (JDK 11 — before production fix)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/azul-11.0.26/Contents/Home \
      ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.apk.ApkFileModifierStreamTest.unmodified deflated entry without data descriptor is preserved when recompressed' --no-daemon
    ```
  - Result: FAILED with `java.util.zip.ZipException: invalid entry compressed size (expected 3973 but got 56 bytes)` at `java.util.zip.ZipOutputStream.closeEntry(ZipOutputStream.java:269)` called from `ApkFileModifier.insertFileUnderJvm14(ApkFileModifier.kt:215)`.
- **GREEN (JDK 11 — after production fix)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/azul-11.0.26/Contents/Home \
      ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.apk.ApkFileModifierStreamTest' --no-daemon
    ```
  - Result: PASSED (`6/6` tests in `ApkFileModifierStreamTest`, 0 failures, 0 errors, 0 skipped).
- **GREEN (JDK 17 — regression & cross-module compilation)**:
  - Command:
    ```bash
    JAVA_HOME=/Users/wormchen/Library/Java/JavaVirtualMachines/jbr-17.0.12/Contents/Home \
      ./gradlew :main:test --tests 'com.sickworm.intellij.jugg.apk.*Test' :main:compileKotlin :idea:compileKotlin :cmd_line:compileKotlin --no-daemon
    ```
  - Result: PASSED (`24/24` tests across all 7 `com.sickworm.intellij.jugg.apk.*Test` suites, plus `:main:compileKotlin`, `:idea:compileKotlin`, and `:cmd_line:compileKotlin`).

## Remaining Work

None.
